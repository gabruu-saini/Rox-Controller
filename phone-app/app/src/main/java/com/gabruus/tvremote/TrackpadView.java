package com.gabruus.tvremote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

/**
 * Material 3 Expressive tonal trackpad: flat tonal surface, subtle directional ticks,
 * dynamic primary feedback ripple on swipe/tap (zero fake neon/glass borders).
 */
final class TrackpadView extends View {
    interface Listener {
        void onKey(String key);
    }

    private final Listener listener;
    private final UiKit.Colors colors;
    private final float stepPx;
    private final float dp;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint touchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bgRect = new RectF();
    private final Path arrowPath = new Path();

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

        bgPaint.setColor(colors.surfaceContainer);
        touchPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x28));

        tickPaint.setColor(UiKit.Colors.applyAlpha(colors.onSurfaceVariant, 0x45));
        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeWidth(3.0f * dp);
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.6f * dp);

        hintPaint.setColor(colors.onSurfaceMuted);
        hintPaint.setTextSize(12.5f * dp);
        hintPaint.setTypeface(UiKit.sansMedium());
        hintPaint.setTextAlign(Paint.Align.CENTER);
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        float r = 34f * dp;
        bgRect.set(0, 0, w, h);
        cv.drawRoundRect(bgRect, r, r, bgPaint);

        // Subtle tactile anchor dots
        float cy = h * 0.46f;
        cv.drawCircle(w / 2f, h * 0.14f, 2.5f * dp, tickPaint);
        cv.drawCircle(w / 2f, h * 0.78f, 2.5f * dp, tickPaint);
        cv.drawCircle(w * 0.11f, cy, 2.5f * dp, tickPaint);
        cv.drawCircle(w * 0.89f, cy, 2.5f * dp, tickPaint);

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
                arrowPaint.setColor(Color.argb(alpha, Color.red(colors.onSurface), Color.green(colors.onSurface), Color.blue(colors.onSurface)));
                arrowPath.reset();
                float s = 17f * dp;
                arrowPath.moveTo(-s, s * 0.45f);
                arrowPath.lineTo(0, -s * 0.55f);
                arrowPath.lineTo(s, s * 0.45f);
                cv.drawPath(arrowPath, arrowPaint);
            }
            cv.restore();
        }

        cv.drawText("Swipe to move · Tap for OK", w / 2f, h - 18f * dp, hintPaint);
    }

    private void flash(String dir) {
        if (flashAnim != null) flashAnim.cancel();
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
