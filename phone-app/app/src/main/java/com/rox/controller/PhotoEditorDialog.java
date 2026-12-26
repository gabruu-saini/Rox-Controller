package com.rox.controller;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;

/**
 * Full-screen 16:9 photo framing editor. The preview matte matches the exported JPEG.
 */
final class PhotoEditorDialog extends Dialog {
    interface Callback {
        void onSend(byte[] crop1280x720, byte[] originalMax2048);
        void onCancel();
    }

    private final Bitmap source;
    private final String counterText;
    private final boolean isReplace;
    private final boolean keepOriginal;
    private final Callback callback;
    private final UiKit.Colors colors;

    private CropView cropView;
    private SeekBar zoomBar;
    private TextView sendBtn;

    PhotoEditorDialog(Context c, UiKit.Colors colors, Bitmap source, String counterText, boolean isReplace, boolean keepOriginal, Callback cb) {
        super(c, RoxTheme.fullscreenTheme(c));
        this.colors = colors;
        this.source = source;
        this.counterText = counterText;
        this.isReplace = isReplace;
        this.keepOriginal = keepOriginal;
        this.callback = cb;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        if (w != null) {
            RoxTheme.applyBars(w, colors);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(colors.surface));
        }
        Context c = getContext();
        int pad = UiKit.dp(c, 16);

        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(RoxTheme.backdrop(colors));
        root.setPadding(pad, UiKit.dp(c, 28), pad, UiKit.dp(c, 28));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sb = insets.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(pad, Math.max(UiKit.dp(c, 16), sb.top + UiKit.dp(c, 10)), pad, sb.bottom + UiKit.dp(c, 18));
            }
            return insets;
        });

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView cancel = pillButton(c, isReplace ? "Cancel" : "Skip", colors.surfaceHigh, colors.onSurface);
        cancel.setOnClickListener(v -> {
            dismiss();
            callback.onCancel();
        });
        top.addView(cancel);

        TextView count = new TextView(c);
        count.setText(counterText);
        count.setTextColor(colors.onSurfaceVariant);
        count.setTextSize(14);
        count.setTypeface(UiKit.sansMedium());
        count.setGravity(Gravity.CENTER);
        top.addView(count, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendBtn = pillButton(c, isReplace ? "Save" : "Send to TV", colors.primary, colors.onPrimary);
        sendBtn.setOnClickListener(v -> {
            sendBtn.setEnabled(false);
            sendBtn.setAlpha(0.6f);
            byte[] crop = cropView.renderJpeg(88);
            byte[] orig = keepOriginal ? null : encodeOriginal(source);
            dismiss();
            callback.onSend(crop, orig);
        });
        top.addView(sendBtn);
        root.addView(top);

        FrameLayout stage = new FrameLayout(c);
        cropView = new CropView(c, source, colors);
        stage.addView(cropView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(c);
        hint.setText("Drag to move · Pinch or slide to zoom\nKeep faces outside the dashed TV guides");
        hint.setTextColor(colors.onSurfaceVariant);
        hint.setTextSize(13.5f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, UiKit.dp(c, 12), 0, UiKit.dp(c, 12));
        root.addView(hint);

        zoomBar = new SeekBar(c);
        zoomBar.setContentDescription("Photo zoom");
        zoomBar.setMax(200);
        zoomBar.setProgress(0);
        zoomBar.setProgressTintList(android.content.res.ColorStateList.valueOf(colors.primary));
        zoomBar.setThumbTintList(android.content.res.ColorStateList.valueOf(colors.primary));
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) cropView.setZoom(1f + (p / 100f));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        cropView.onZoomChanged = z -> zoomBar.setProgress(Math.round((z - 1f) * 100f));
        root.addView(zoomBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(c, 48)));

        setContentView(root);
    }

    private TextView pillButton(Context c, String label, int bg, int fg) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(14.5f);
        tv.setTypeface(UiKit.sansMedium());
        tv.setMinHeight(UiKit.dp(c, 48));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(UiKit.dp(c, 20), UiKit.dp(c, 11), UiKit.dp(c, 20), UiKit.dp(c, 11));
        tv.setBackground(UiKit.ripple(c, bg, 99, colors.ripple));
        return tv;
    }

    private static byte[] encodeOriginal(Bitmap src) {
        int max = Math.max(src.getWidth(), src.getHeight());
        Bitmap target = src;
        if (max > 2048) {
            float k = 2048f / max;
            target = Bitmap.createScaledBitmap(src, Math.round(src.getWidth() * k), Math.round(src.getHeight() * k), true);
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        target.compress(Bitmap.CompressFormat.JPEG, 85, bo);
        if (target != src) target.recycle();
        return bo.toByteArray();
    }

    interface ZoomListener { void onZoom(float z); }

    private static final class CropView extends View {
        private final Bitmap img;
        private float zoom = 1f;
        private float ox, oy;
        private boolean initialized;
        private float lastX, lastY;
        private final ScaleGestureDetector scaleDetector;
        private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelBackdrop = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp;
        ZoomListener onZoomChanged;

        CropView(Context c, Bitmap img, UiKit.Colors colors) {
            super(c);
            this.img = img;
            dp = c.getResources().getDisplayMetrics().density;
            guidePaint.setStyle(Paint.Style.STROKE);
            guidePaint.setColor(colors.onSurface);
            guidePaint.setShadowLayer(2 * dp, 0, 0, colors.surface);
            guidePaint.setStrokeWidth(Math.max(1f, dp));
            guidePaint.setPathEffect(new DashPathEffect(new float[]{6 * dp, 4 * dp}, 0));

            labelBackdrop.setColor(colors.surface);
            labelPaint.setColor(colors.onSurface);
            labelPaint.setTextSize(10f * dp);
            labelPaint.setTypeface(UiKit.sansMedium());

            scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    setZoomAt(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                    if (onZoomChanged != null) onZoomChanged.onZoom(zoom);
                    return true;
                }
            });
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec);
            setMeasuredDimension(w, Math.round(w * 9f / 16f));
        }

        private float baseScale() {
            return Math.max(1280f / img.getWidth(), 720f / img.getHeight());
        }

        private void ensureInit() {
            if (initialized) return;
            float s = baseScale() * zoom;
            ox = (1280f - img.getWidth() * s) / 2f;
            oy = Math.min(0f, (720f - img.getHeight() * s) * 0.35f);
            clamp();
            initialized = true;
        }

        private void clamp() {
            float s = baseScale() * zoom;
            float w = img.getWidth() * s;
            float h = img.getHeight() * s;
            ox = Math.min(0f, Math.max(1280f - w, ox));
            oy = Math.min(0f, Math.max(720f - h, oy));
        }

        void setZoom(float z) {
            setZoomAt(z, getWidth() / 2f, getHeight() / 2f);
        }

        private void setZoomAt(float z, float vx, float vy) {
            if (getWidth() <= 0 || getHeight() <= 0) return;
            ensureInit();
            float cx = vx * 1280f / getWidth();
            float cy = vy * 720f / getHeight();
            float old = baseScale() * zoom;
            zoom = Math.max(1f, Math.min(3f, z));
            float s = baseScale() * zoom;
            ox = cx - (cx - ox) * (s / old);
            oy = cy - (cy - oy) * (s / old);
            clamp();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            ensureInit();
            cv.save();
            cv.scale(getWidth() / 1280f, getHeight() / 720f);
            cv.drawColor(Color.BLACK);
            float s = baseScale() * zoom;
            cv.drawBitmap(img, null, new RectF(ox, oy, ox + img.getWidth() * s, oy + img.getHeight() * s), imgPaint);
            cv.restore();

            drawGuide(cv, 0.04f, 0.07f, 0.22f, 0.27f, "clock");
            drawGuide(cv, 0.61f, 0.07f, 0.36f, 0.30f, "buttons");
            drawGuide(cv, 0.04f, 0.75f, 0.92f, 0.21f, "apps");
        }

        private void drawGuide(Canvas cv, float lx, float ly, float lw, float lh, String text) {
            float w = getWidth(), h = getHeight();
            RectF r = new RectF(lx * w, ly * h, (lx + lw) * w, (ly + lh) * h);
            cv.drawRoundRect(r, 8 * dp, 8 * dp, guidePaint);
            cv.drawRoundRect(r.left + 2 * dp, r.top + 2 * dp,
                    r.left + labelPaint.measureText(text) + 10 * dp, r.top + 17 * dp,
                    5 * dp, 5 * dp, labelBackdrop);
            cv.drawText(text, r.left + 6 * dp, r.top + 13 * dp, labelPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            scaleDetector.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastX = e.getX();
                    lastY = e.getY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!scaleDetector.isInProgress() && e.getPointerCount() == 1 && getWidth() > 0 && getHeight() > 0) {
                        ox += (e.getX() - lastX) * 1280f / getWidth();
                        oy += (e.getY() - lastY) * 720f / getHeight();
                        clamp();
                        invalidate();
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                    return true;
            }
            return true;
        }

        byte[] renderJpeg(int quality) {
            ensureInit();
            Bitmap out = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(out);
            cv.drawColor(Color.BLACK);
            float s = baseScale() * zoom;
            cv.drawBitmap(img, null, new RectF(ox, oy, ox + img.getWidth() * s, oy + img.getHeight() * s), imgPaint);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, quality, bo);
            out.recycle();
            return bo.toByteArray();
        }
    }
}
