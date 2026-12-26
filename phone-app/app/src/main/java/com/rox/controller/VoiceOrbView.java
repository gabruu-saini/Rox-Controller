package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Fluid Rox-branded voice orb harmonized with RoxAuraView:
 * - IDLE: calm tonal disc with a theme-colored hairline ring
 * - LISTENING: rotating coral/amber/ivory/azure halo swelling dynamically with live mic RMS
 * - THINKING: sleek faster comet halo + 3 elastic bouncing dots in phase
 * - DONE: crisp spring settle with checkmark
 */
final class VoiceOrbView extends View {
    static final int IDLE = 0;
    static final int LISTENING = 1;
    static final int THINKING = 2;
    static final int DONE = 3;

    private static final int[] RING_COLORS = {
        0xFFFF4B3A, 0xFFFF9E3D, 0xFFFFF4E8, 0xFF4C9EFF, 0xFFE8436A, 0xFFFF4B3A,
    };
    private static final float[] RING_POS = {0f, 0.22f, 0.42f, 0.64f, 0.84f, 1f};

    private final float dp;
    private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint midPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix gradMatrix = new Matrix();

    private SweepGradient ringShader;
    private float shaderSize;

    private int state = IDLE;
    private float phase;
    private float angleDeg;
    private float rmsTarget;
    private float rmsSmooth;
    private ValueAnimator ticker;

    VoiceOrbView(Context c, UiKit.Colors colors) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        setContentDescription("Voice assistant");
        outerPaint.setColor(colors.primary);
        midPaint.setColor(colors.tertiaryContainer);
        haloStroke.setStyle(Paint.Style.STROKE);
        haloStroke.setColor(colors.primary);
        haloStroke.setStrokeWidth(2.8f * dp);
        corePaint.setColor(colors.surfaceHigh);
        dotPaint.setColor(colors.onSurface);
        checkPaint.setColor(colors.onSurface);
        checkPaint.setStyle(Paint.Style.STROKE);
        checkPaint.setStrokeCap(Paint.Cap.ROUND);
        checkPaint.setStrokeJoin(Paint.Join.ROUND);
        checkPaint.setStrokeWidth(2.6f * dp);
    }

    void setState(int newState) {
        if (state == newState) return;
        state = newState;
        setContentDescription(state == LISTENING ? "Stop listening"
                : state == THINKING ? "Thinking" : "Voice assistant");
        if (state == DONE) {
            UiKit.jellyPop(this, 0.82f, 0.82f, 380);
        } else if (state == LISTENING) {
            UiKit.jellyPop(this, 0.88f, 0.88f, 340);
        }
        updateTicker();
        invalidate();
    }

    void setRms(float rmsDb) {
        rmsTarget = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 11f));
    }

    private void updateTicker() {
        boolean needLoop = (state == LISTENING || state == THINKING) && !UiKit.motionReduced(getContext());
        if (needLoop && ticker == null) {
            ticker = ValueAnimator.ofFloat(0f, 1f);
            ticker.setDuration(1400L);
            ticker.setRepeatCount(ValueAnimator.INFINITE);
            ticker.setInterpolator(new LinearInterpolator());
            ticker.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                private float lastFrac;

                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    float frac = a.getAnimatedFraction();
                    float df = frac - lastFrac;
                    if (df < 0f) df += 1f;
                    lastFrac = frac;
                    phase = (float) (frac * Math.PI * 2.0);
                    angleDeg = (angleDeg + df * (state == THINKING ? 320f : 160f)) % 360f;
                    rmsSmooth += (rmsTarget - rmsSmooth) * 0.25f;
                    invalidate();
                }
            });
            ticker.start();
        } else if (!needLoop && ticker != null) {
            ticker.cancel();
            ticker = null;
            rmsSmooth = 0f;
        }
    }

    private void ensureRingShader(float cx, float cy) {
        float key = cx + cy;
        if (ringShader != null && Math.abs(key - shaderSize) < 0.5f) return;
        shaderSize = key;
        ringShader = new SweepGradient(cx, cy, RING_COLORS, RING_POS);
        haloStroke.setShader(ringShader);
    }

    @Override
    protected void onDraw(Canvas cv) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float base = Math.min(cx, cy) * 0.55f;
        if (base <= 0) return;

        if (state == IDLE) {
            haloStroke.setShader(null);
        } else {
            ensureRingShader(cx, cy);
            gradMatrix.setRotate(angleDeg, cx, cy);
            ringShader.setLocalMatrix(gradMatrix);
            haloStroke.setShader(ringShader);
        }

        if (state == LISTENING) {
            float breathe = (float) (0.5 + 0.5 * Math.sin(phase));
            float amp = Math.max(rmsSmooth, breathe * 0.36f);
            outerPaint.setAlpha(Math.round(40f + amp * 55f));
            midPaint.setAlpha(Math.round(55f + amp * 75f));
            cv.drawCircle(cx, cy, base * (1.30f + amp * 0.48f), outerPaint);
            cv.drawCircle(cx, cy, base * (1.10f + amp * 0.28f), midPaint);
            haloStroke.setAlpha(240);
            haloStroke.setStrokeWidth((2.8f + amp * 1.4f) * dp);
            cv.drawCircle(cx, cy, base * (1.03f + amp * 0.08f), haloStroke);
        } else if (state == THINKING) {
            float pulse = (float) (0.5 + 0.5 * Math.sin(phase * 1.5f));
            outerPaint.setAlpha(Math.round(45f + pulse * 40f));
            cv.drawCircle(cx, cy, base * (1.14f + pulse * 0.16f), outerPaint);
            haloStroke.setAlpha(255);
            haloStroke.setStrokeWidth(3.0f * dp);
            cv.drawCircle(cx, cy, base * 1.04f, haloStroke);
        } else if (state == DONE) {
            haloStroke.setAlpha(220);
            haloStroke.setStrokeWidth(2.8f * dp);
            cv.drawCircle(cx, cy, base * 1.02f, haloStroke);
        } else {
            haloStroke.setAlpha(190);
            haloStroke.setStrokeWidth(1.6f * dp);
            cv.drawCircle(cx, cy, base * 1.01f, haloStroke);
        }

        cv.drawCircle(cx, cy, base, corePaint);

        if (state == THINKING) {
            float gap = 8.5f * dp;
            for (int i = -1; i <= 1; i++) {
                float hop = (float) Math.sin(phase * 2.0 - i * 0.85) * 4.0f * dp;
                cv.drawCircle(cx + i * gap, cy + hop, 2.7f * dp, dotPaint);
            }
        } else if (state == DONE) {
            float s = 6.5f * dp;
            cv.drawLine(cx - s, cy + 1f * dp, cx - s * 0.25f, cy + s * 0.72f, checkPaint);
            cv.drawLine(cx - s * 0.25f, cy + s * 0.72f, cx + s * 1.05f, cy - s * 0.65f, checkPaint);
        } else {
            float w = 3.6f * dp, h = 6.2f * dp;
            cv.drawRoundRect(cx - w, cy - h - 1.5f * dp, cx + w, cy + h - 3.5f * dp, w, w, dotPaint);
            cv.drawLine(cx, cy + h - 2.2f * dp, cx, cy + h + 2.5f * dp, checkPaint);
            cv.drawLine(cx - 4f * dp, cy + h + 2.5f * dp, cx + 4f * dp, cy + h + 2.5f * dp, checkPaint);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
    }
}
