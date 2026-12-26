package com.rox.controller;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.view.MotionEvent;
import android.view.View;

/**
 * Tonal or frosted D-pad with a separate emphasized OK disc.
 */
final class DpadView extends View {
    interface Listener {
        void onKey(String key);
    }

    private final Listener listener;
    private final UiKit.Colors colors;
    private final float dp;

    private final GradientDrawable ring;
    private final Paint activeSlice = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint okText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();

    private String pressedZone;

    DpadView(Context c, UiKit.Colors colors, Listener listener) {
        super(c);
        this.colors = colors;
        this.listener = listener;
        dp = c.getResources().getDisplayMetrics().density;

        ring = UiKit.shape(c, colors.surfaceContainer, 0);
        ring.setShape(GradientDrawable.OVAL);
        setContentDescription("Directional pad · Tap center for OK");
        activeSlice.setColor(colors.surfaceHighest);

        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeWidth(2.8f * dp);
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);
        arrowPaint.setColor(colors.onSurface);

        okText.setTextAlign(Paint.Align.CENTER);
        okText.setTypeface(UiKit.sansBold());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        float radius = Math.min(w, h) * 0.45f;
        okText.setTextSize(Math.min(17f * getResources().getDisplayMetrics().scaledDensity, radius * 0.4f));
        ring.setBounds(Math.round(w / 2f - radius), Math.round(h / 2f - radius),
                Math.round(w / 2f + radius), Math.round(h / 2f + radius));
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        float outerR = Math.min(w, h) * 0.45f;
        float innerR = outerR * 0.41f;

        ring.draw(cv);

        if (pressedZone != null && !"ok".equals(pressedZone)) {
            float start = -135f;
            if ("right".equals(pressedZone)) start = -45f;
            else if ("down".equals(pressedZone)) start = 45f;
            else if ("left".equals(pressedZone)) start = 135f;
            cv.drawArc(cx - outerR, cy - outerR, cx + outerR, cy + outerR, start, 90f, true, activeSlice);
        }

        // Tactile tonal center OK button
        boolean okDown = "ok".equals(pressedZone);
        centerFill.setColor(okDown ? colors.primary : colors.primaryContainer);
        cv.drawCircle(cx, cy, okDown ? innerR * 0.94f : innerR, centerFill);

        // Arrows
        float off = outerR * 0.70f;
        float s = 9f * dp;
        drawArrow(cv, cx, cy - off, s, 0);
        drawArrow(cv, cx + off, cy, s, 90);
        drawArrow(cv, cx, cy + off, s, 180);
        drawArrow(cv, cx - off, cy, s, 270);

        okText.setColor(okDown ? colors.onPrimary : colors.onPrimaryContainer);
        cv.drawText("OK", cx, cy - (okText.ascent() + okText.descent()) / 2f, okText);
    }

    private void drawArrow(Canvas cv, float x, float y, float s, float deg) {
        cv.save();
        cv.translate(x, y);
        cv.rotate(deg);
        arrowPath.reset();
        arrowPath.moveTo(-s, s * 0.45f);
        arrowPath.lineTo(0, -s * 0.5f);
        arrowPath.lineTo(s, s * 0.45f);
        cv.drawPath(arrowPath, arrowPaint);
        cv.restore();
    }

    private String zoneFor(float x, float y) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float outerR = Math.min(getWidth(), getHeight()) * 0.45f;
        float innerR = outerR * 0.41f;
        float dx = x - cx, dy = y - cy;
        float d = (float) Math.hypot(dx, dy);
        if (d > outerR * 1.15f) return null;
        if (d <= innerR) return "ok";
        if (Math.abs(dx) > Math.abs(dy)) return dx > 0 ? "right" : "left";
        return dy > 0 ? "down" : "up";
    }

    private void applyWobble(String zone) {
        if (UiKit.motionReduced(getContext())) return;
        animate().cancel();
        if (zone == null) {
            animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(440).setInterpolator(new UiKit.JellyInterpolator(4.6f, 12.5f)).start();
            return;
        }
        float shift = 6.5f * dp;
        float tx = 0f, ty = 0f, sx = 1f, sy = 1f;
        switch (zone) {
            case "up": ty = -shift; sx = 1.02f; sy = 0.96f; break;
            case "down": ty = shift; sx = 1.02f; sy = 0.96f; break;
            case "left": tx = -shift; sx = 0.96f; sy = 1.02f; break;
            case "right": tx = shift; sx = 0.96f; sy = 1.02f; break;
            case "ok": sx = 0.95f; sy = 0.95f; break;
        }
        animate().translationX(tx).translationY(ty).scaleX(sx).scaleY(sy)
                .setDuration(85).setInterpolator(new android.view.animation.DecelerateInterpolator(2f)).start();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressedZone = zoneFor(e.getX(), e.getY());
                applyWobble(pressedZone);
                invalidate();
                return pressedZone != null;
            case MotionEvent.ACTION_MOVE:
                String z = zoneFor(e.getX(), e.getY());
                if ((pressedZone == null && z != null) || (pressedZone != null && !pressedZone.equals(z))) {
                    pressedZone = z;
                    applyWobble(pressedZone);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                String fire = pressedZone;
                pressedZone = null;
                applyWobble(null);
                invalidate();
                if (fire != null) listener.onKey(fire);
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressedZone = null;
                applyWobble(null);
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }
}
