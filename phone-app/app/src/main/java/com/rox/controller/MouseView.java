package com.rox.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

/**
 * Low-latency virtual mouse trackpad driving /dev/uhid on the TV:
 * 1-finger drag moves cursor smoothly, tap = left click, 2-finger vertical drag = scroll wheel.
 */
final class MouseView extends View {
    interface Listener {
        void onMove(int dx, int dy);
        void onWheel(int w);
        void onClick(int btn); // 1 = left, 2 = right/back
    }

    private final Listener listener;
    private final float dp;
    private final Paint emblemPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TrackpadView.Hint hint;
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final String HINT = "Drag cursor · Tap click · 2-finger scroll";

    private float lastX, lastY, x0, y0, accX, accY, accW;
    private float touchX, touchY;
    private boolean touching;
    private boolean twoFinger;
    private long t0;
    private long lastFlush;
    private int clickFlash;

    MouseView(Context c, UiKit.Colors colors, Listener listener) {
        super(c);
        this.listener = listener;
        dp = c.getResources().getDisplayMetrics().density;

        setBackground(UiKit.shape(c, colors.surfaceContainer, colors.glass ? 24 : 28));
        setClipToOutline(true);
        setContentDescription(HINT);
        emblemPaint.setStyle(Paint.Style.STROKE);
        emblemPaint.setStrokeCap(Paint.Cap.ROUND);
        emblemPaint.setStrokeWidth(2f * dp);
        emblemPaint.setColor(colors.onSurfaceMuted);
        dotPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x38));
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.4f * dp);
        ringPaint.setColor(colors.primary);

        hint = new TrackpadView.Hint(c, colors.onSurfaceMuted, HINT);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        hint.resize(w);
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        if (touching) {
            cv.drawCircle(touchX, touchY, (twoFinger ? 26f : 32f) * dp, dotPaint);
        } else if (clickFlash > 0) {
            cv.drawCircle(touchX, touchY, 18f * dp, ringPaint);
        } else if (hint.top(h) > 74 * dp) {
            float x = w / 2f, y = hint.top(h) / 2f;
            cv.drawRoundRect(x - 18 * dp, y - 27 * dp, x + 18 * dp, y + 27 * dp,
                    18 * dp, 18 * dp, emblemPaint);
            cv.drawLine(x, y - 16 * dp, x, y - 6 * dp, ringPaint);
        }
        hint.draw(cv, h);
    }

    private void flushMove(boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastFlush < 18) return; // ~55 Hz coalesced updates
        int dx = Math.round(accX);
        int dy = Math.round(accY);
        int w = Math.round(accW);
        if (dx != 0 || dy != 0) {
            accX -= dx;
            accY -= dy;
            listener.onMove(dx, dy);
            lastFlush = now;
        } else if (w != 0) {
            accW -= w;
            listener.onWheel(w);
            lastFlush = now;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                touching = true;
                twoFinger = false;
                x0 = lastX = touchX = e.getX();
                y0 = lastY = touchY = e.getY();
                accX = accY = accW = 0f;
                t0 = SystemClock.uptimeMillis();
                lastFlush = 0;
                if (!UiKit.motionReduced(getContext())) {
                    animate().cancel();
                    animate().scaleX(0.985f).scaleY(0.985f).setDuration(90).start();
                }
                invalidate();
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                twoFinger = e.getPointerCount() >= 2;
                lastY = (e.getY(0) + e.getY(1)) / 2f;
                return true;

            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() >= 2) {
                    twoFinger = true;
                    float cy = (e.getY(0) + e.getY(1)) / 2f;
                    accW += -(cy - lastY) / (18f * dp);
                    lastY = cy;
                    touchY = cy;
                    flushMove(false);
                } else if (!twoFinger) {
                    float nx = e.getX(), ny = e.getY();
                    float gain = 1.65f / dp; // crisp speed tuned for 1280×720 TV
                    accX += (nx - lastX) * gain * 1.4f;
                    accY += (ny - lastY) * gain * 1.4f;
                    lastX = touchX = nx;
                    lastY = touchY = ny;
                    flushMove(false);
                }
                invalidate();
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                flushMove(true);
                float dist = (float) Math.hypot(lastX - x0, lastY - y0);
                long dt = SystemClock.uptimeMillis() - t0;
                if (action == MotionEvent.ACTION_UP && !twoFinger && dist < 10f * dp && dt < 280) {
                    listener.onClick(1);
                    clickFlash = 1;
                    postDelayed(() -> { clickFlash = 0; invalidate(); }, 160);
                }
                touching = false;
                twoFinger = false;
                if (!UiKit.motionReduced(getContext())) {
                    animate().cancel();
                    animate().scaleX(1f).scaleY(1f)
                            .setDuration(420)
                            .setInterpolator(new UiKit.JellyInterpolator(4.6f, 11.8f))
                            .start();
                }
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
