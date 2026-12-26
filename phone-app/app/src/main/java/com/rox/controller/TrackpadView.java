package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;

/**
 * Swipe pad with a passive direction guide that yields to live gesture feedback.
 */
final class TrackpadView extends View {
    interface Listener {
        void onKey(String key);
    }

    private final Listener listener;
    private final UiKit.Colors colors;
    private final float stepPx;
    private final float dp;

    private final Paint touchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Hint hint;
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private static final String HINT = "Swipe to move · Tap for OK";

    private float x0, y0, lastX, lastY, ax, ay, touchX, touchY;
    private long t0;
    private int steps;
    private String axis;
    private boolean touching;

    private float flashAlpha;
    private float flashScale = 1f;
    private float flashDeg;
    private boolean flashOk;
    private ValueAnimator flashAnim;

    TrackpadView(Context c, UiKit.Colors colors, Listener listener) {
        super(c);
        this.colors = colors;
        this.listener = listener;
        dp = c.getResources().getDisplayMetrics().density;
        stepPx = 44f * dp;

        setBackground(UiKit.shape(c, colors.surfaceContainer, colors.glass ? 24 : 28));
        setClipToOutline(true);
        setContentDescription(HINT);
        touchPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x28));

        guidePaint.setStyle(Paint.Style.STROKE);
        guidePaint.setStrokeWidth(2f * dp);
        guidePaint.setStrokeCap(Paint.Cap.ROUND);
        guidePaint.setStrokeJoin(Paint.Join.ROUND);
        guidePaint.setColor(colors.onSurfaceMuted);
        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeWidth(3.0f * dp);
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.6f * dp);

        hint = new Hint(c, colors.onSurfaceMuted, HINT);
    }

    /** Both gesture pads wrap their instructions at larger system font sizes. */
    static final class Hint {
        private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final String text;
        private final int inset;
        private StaticLayout layout;

        Hint(Context context, int color, String text) {
            this.text = text;
            inset = UiKit.dp(context, 14);
            paint.setColor(color);
            paint.setTextSize(13f * context.getResources().getDisplayMetrics().scaledDensity);
            paint.setTypeface(UiKit.sansMedium());
        }

        void resize(int width) {
            layout = StaticLayout.Builder.obtain(text, 0, text.length(), paint,
                            Math.max(1, width - 2 * inset))
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .build();
        }

        float top(float height) {
            return Math.max(0, height - inset - layout.getHeight());
        }

        void draw(Canvas cv, float height) {
            cv.save();
            cv.translate(inset, top(height));
            layout.draw(cv);
            cv.restore();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        hint.resize(w);
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        float cy = hint.top(h) / 2f;
        float reach = Math.min(60f * dp, Math.min(cy, w / 2f) * 0.57f);
        if (!touching && flashAlpha <= 0.01f && reach >= 24f * dp) {
            cv.save();
            cv.translate(w / 2f, cy);
            guidePaint.setColor(colors.primary);
            cv.drawCircle(0, 0, reach * 0.35f, guidePaint);
            guidePaint.setColor(colors.onSurfaceMuted);
            float s = reach * 0.15f;
            arrowPath.reset();
            arrowPath.moveTo(-s, -reach + s / 2f);
            arrowPath.lineTo(0, -reach - s / 2f);
            arrowPath.lineTo(s, -reach + s / 2f);
            for (int i = 0; i < 4; i++) {
                cv.drawPath(arrowPath, guidePaint);
                cv.rotate(90f);
            }
            cv.restore();
        }

        if (touching) {
            cv.drawCircle(touchX, touchY, 34f * dp, touchPaint);
        }

        if (flashAlpha > 0.01f) {
            int alpha = Math.round(flashAlpha * 240);
            cv.save();
            cv.translate(w / 2f, cy);
            cv.scale(flashScale, flashScale);
            if (flashOk) {
                ringPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, alpha));
                cv.drawCircle(0, 0, 26f * dp, ringPaint);
            } else {
                cv.rotate(flashDeg);
                arrowPaint.setColor(UiKit.Colors.applyAlpha(colors.onSurface, alpha));
                arrowPath.reset();
                float s = 17f * dp;
                arrowPath.moveTo(-s, s * 0.45f);
                arrowPath.lineTo(0, -s * 0.55f);
                arrowPath.lineTo(s, s * 0.45f);
                cv.drawPath(arrowPath, arrowPaint);
            }
            cv.restore();
        }

        hint.draw(cv, h);
    }

    private void flash(String dir) {
        if (flashAnim != null) flashAnim.cancel();
        if (UiKit.motionReduced(getContext())) {
            flashAlpha = 0f;
            return;
        }
        flashOk = "ok".equals(dir);
        switch (dir) {
            case "up": flashDeg = 0; break;
            case "right": flashDeg = 90; break;
            case "down": flashDeg = 180; break;
            case "left": flashDeg = 270; break;
        }
        flashAnim = ValueAnimator.ofFloat(0f, 1f);
        flashAnim.setDuration(260);
        flashAnim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            flashAlpha = 1f - f;
            flashScale = 1f + 0.25f * f;
            invalidate();
        });
        flashAnim.start();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                touching = true;
                x0 = lastX = touchX = e.getX();
                y0 = lastY = touchY = e.getY();
                ax = ay = 0f;
                steps = 0;
                axis = null;
                t0 = SystemClock.uptimeMillis();
                if (!UiKit.motionReduced(getContext())) {
                    animate().cancel();
                    animate().scaleX(0.985f).scaleY(0.985f).setDuration(90).start();
                }
                invalidate();
                return true;

            case MotionEvent.ACTION_MOVE:
                touchX = e.getX();
                touchY = e.getY();
                ax += touchX - lastX;
                ay += touchY - lastY;
                lastX = touchX;
                lastY = touchY;
                if (!UiKit.motionReduced(getContext())) {
                    float maxPull = 9f * dp;
                    float pullX = (float) Math.tanh((touchX - x0) / (110f * dp)) * maxPull;
                    float pullY = (float) Math.tanh((touchY - y0) / (110f * dp)) * maxPull;
                    setTranslationX(pullX);
                    setTranslationY(pullY);
                }
                if (axis == null && Math.hypot(ax, ay) > 12f * dp) {
                    axis = Math.abs(ax) > Math.abs(ay) ? "x" : "y";
                }
                if ("x".equals(axis) && Math.abs(ay) > stepPx * 1.4f && Math.abs(ay) > Math.abs(ax) * 2f) {
                    axis = "y";
                    ax = 0f;
                } else if ("y".equals(axis) && Math.abs(ax) > stepPx * 1.4f && Math.abs(ax) > Math.abs(ay) * 2f) {
                    axis = "x";
                    ay = 0f;
                }
                while ("x".equals(axis) && Math.abs(ax) >= stepPx) {
                    String d = ax > 0 ? "right" : "left";
                    listener.onKey(d);
                    flash(d);
                    ax -= Math.signum(ax) * stepPx;
                    steps++;
                }
                while ("y".equals(axis) && Math.abs(ay) >= stepPx) {
                    String d = ay > 0 ? "down" : "up";
                    listener.onKey(d);
                    flash(d);
                    ay -= Math.signum(ay) * stepPx;
                    steps++;
                }
                invalidate();
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                float dx = lastX - x0, dy = lastY - y0;
                float dist = (float) Math.hypot(dx, dy);
                long dt = SystemClock.uptimeMillis() - t0;
                if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    if (dist < 10f * dp && dt < 400) {
                        listener.onKey("ok");
                        flash("ok");
                    } else if (steps == 0 && dist >= 18f * dp) {
                        String d = Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? "right" : "left") : (dy > 0 ? "down" : "up");
                        listener.onKey(d);
                        flash(d);
                    }
                }
                if (!UiKit.motionReduced(getContext())) {
                    animate().cancel();
                    animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                            .setDuration(460).setInterpolator(new UiKit.JellyInterpolator(4.5f, 12.0f)).start();
                }
                touching = false;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
