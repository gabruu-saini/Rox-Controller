package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

/**
 * Full-screen edge-aura wake animation for Rox Controller (inspired by Android's edge glow,
 * styled in Rox's own warm coral / amber / ivory / electric-sky palette).
 *
 * Pure GPU-accelerated strokes & translucent wave fills (no BlurMaskFilter software fallback).
 * Respects reduced-motion settings automatically.
 */
final class RoxAuraView extends View {
    static final int HIDDEN = 0;
    static final int LISTENING = 1;
    static final int THINKING = 2;
    static final int DONE = 3;

    // Distinct Rox brand spectrum (coral LED + warm amber + soft ivory + crisp sky)
    private static final int[] AURA_COLORS = {
        0xFFFF4B3A, // Rox Coral
        0xFFFF9E3D, // Warm Amber
        0xFFF2F0EC, // Soft Ivory
        0xFF4F9EFF, // Electric Sky
        0xFFFF6B57, // Coral-Rose bridge
        0xFFFF4B3A, // Seamless wrap
    };
    private static final float[] AURA_POS = {0f, 0.22f, 0.44f, 0.68f, 0.86f, 1f};

    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.23f, 1f, 0.32f, 1f);

    private final float dp;
    private final RectF frameRect = new RectF();
    private final Path wavePath = new Path();
    private final Matrix gradMatrix = new Matrix();

    private final Paint outerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint midGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coreRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint[] wavePaints = new Paint[3];

    private SweepGradient sweepShader;
    private LinearGradient waveShaderBack;
    private LinearGradient waveShaderMid;
    private LinearGradient waveShaderFront;
    private int shaderW;
    private int shaderH;

    private int state = HIDDEN;
    private float intensity;
    private float angleDeg;
    private float wavePhase;
    private float rmsTarget;
    private float rmsSmooth;
    private boolean reduced;

    private ValueAnimator spinTicker;
    private ValueAnimator fadeAnim;

    RoxAuraView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        reduced = UiKit.motionReduced(c);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(GONE);

        outerGlowPaint.setStyle(Paint.Style.STROKE);
        midGlowPaint.setStyle(Paint.Style.STROKE);
        coreRimPaint.setStyle(Paint.Style.STROKE);

        for (int i = 0; i < 3; i++) {
            wavePaints[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            wavePaints[i].setStyle(Paint.Style.FILL);
        }
    }

    void setState(int newState) {
        reduced = UiKit.motionReduced(getContext());
        if (state == newState && newState != HIDDEN) return;
        state = newState;

        if (fadeAnim != null) {
            fadeAnim.cancel();
            fadeAnim = null;
        }

        if (newState == HIDDEN) {
            stopSpin();
            intensity = 0f;
            setVisibility(GONE);
            return;
        }

        setVisibility(VISIBLE);
        if (newState == LISTENING || newState == THINKING) {
            startSpin();
            float startVal = Math.max(intensity, 0.02f);
            setScaleX(reduced ? 1f : 0.985f + 0.015f * startVal);
            setScaleY(reduced ? 1f : 0.985f + 0.015f * startVal);
            fadeAnim = ValueAnimator.ofFloat(startVal, 1f);
            fadeAnim.setDuration(reduced ? 180L : 320L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                intensity = (float) a.getAnimatedValue();
                if (!reduced) {
                    float s = 0.985f + 0.015f * intensity;
                    setScaleX(s);
                    setScaleY(s);
                }
                invalidate();
            });
            fadeAnim.start();
        } else if (newState == DONE) {
            // Warm settle pulse then ease cleanly out to GONE (zero lingering GPU draw).
            final float startVal = Math.max(intensity, 0.65f);
            fadeAnim = ValueAnimator.ofFloat(1f, 0f);
            fadeAnim.setDuration(reduced ? 200L : 460L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                float rem = (float) a.getAnimatedValue();
                intensity = startVal * rem;
                if (!reduced) {
                    float s = 1f + (1f - rem) * 0.012f;
                    setScaleX(s);
                    setScaleY(s);
                }
                invalidate();
                if (rem <= 0.001f) {
                    stopSpin();
                    state = HIDDEN;
                    setScaleX(1f);
                    setScaleY(1f);
                    setVisibility(GONE);
                }
            });
            fadeAnim.start();
        }
        invalidate();
    }

    void setRms(float rmsDb) {
        float norm = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 10f));
        rmsTarget = norm;
    }

    private void startSpin() {
        if (reduced || spinTicker != null) return;
        spinTicker = ValueAnimator.ofFloat(0f, 1f);
        spinTicker.setDuration(3600L);
        spinTicker.setRepeatCount(ValueAnimator.INFINITE);
        spinTicker.setInterpolator(new LinearInterpolator());
        spinTicker.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            private float lastFrac;

            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                float frac = a.getAnimatedFraction();
                float df = frac - lastFrac;
                if (df < 0f) df += 1f;
                lastFrac = frac;
                float speed = (state == THINKING) ? 2.15f : 1.0f;
                angleDeg = (angleDeg + df * 360f * speed) % 360f;
                wavePhase = (float) ((wavePhase + df * Math.PI * 2.0 * (state == THINKING ? 2.6 : 1.5)) % (Math.PI * 2.0));
                float target = (state == LISTENING) ? rmsTarget : 0.12f;
                rmsSmooth += (target - rmsSmooth) * 0.22f;
                invalidate();
            }
        });
        spinTicker.start();
    }

    private void stopSpin() {
        if (spinTicker != null) {
            spinTicker.cancel();
            spinTicker = null;
        }
        rmsSmooth = 0f;
        rmsTarget = 0f;
    }

    private void ensureShaders(int w, int h) {
        if (sweepShader != null && w == shaderW && h == shaderH) return;
        shaderW = w;
        shaderH = h;
        sweepShader = new SweepGradient(w / 2f, h / 2f, AURA_COLORS, AURA_POS);
        outerGlowPaint.setShader(sweepShader);
        midGlowPaint.setShader(sweepShader);
        coreRimPaint.setShader(sweepShader);

        waveShaderBack = new LinearGradient(0f, h, w, h,
                new int[]{0x52FF4B3A, 0x45FF9E3D, 0x4A4F9EFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        waveShaderMid = new LinearGradient(0f, h, w, h,
                new int[]{0x6EFF9E3D, 0x5CE8E5DE, 0x6EFF4B3A}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
        waveShaderFront = new LinearGradient(0f, h, w, h,
                new int[]{0x994F9EFF, 0xA8F2F0EC, 0xB8FF4B3A}, new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        wavePaints[0].setShader(waveShaderBack);
        wavePaints[1].setShader(waveShaderMid);
        wavePaints[2].setShader(waveShaderFront);
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || intensity <= 0.005f) return;

        ensureShaders(w, h);
        float corner = 40f * dp;

        if (reduced) {
            int alpha = Math.round(intensity * 130f);
            outerGlowPaint.setShader(null);
            outerGlowPaint.setColor(Color.argb(alpha / 3, 255, 75, 58));
            outerGlowPaint.setStrokeWidth(16f * dp);
            frameRect.set(4f * dp, 4f * dp, w - 4f * dp, h - 4f * dp);
            cv.drawRoundRect(frameRect, corner, corner, outerGlowPaint);
            coreRimPaint.setShader(null);
            coreRimPaint.setColor(Color.argb(alpha, 255, 75, 58));
            coreRimPaint.setStrokeWidth(3f * dp);
            frameRect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp);
            cv.drawRoundRect(frameRect, corner, corner, coreRimPaint);
            return;
        }

        // Rotate perimeter gradient smoothly around screen center
        gradMatrix.setRotate(angleDeg, w / 2f, h / 2f);
        sweepShader.setLocalMatrix(gradMatrix);
        outerGlowPaint.setShader(sweepShader);
        midGlowPaint.setShader(sweepShader);
        coreRimPaint.setShader(sweepShader);

        float amp = (state == LISTENING) ? Math.max(rmsSmooth, 0.14f) : 0.16f;
        float glowBoost = 1f + amp * 0.42f;

        // 3 layered edge strokes (outer bloom -> mid halo -> crisp glass rim)
        outerGlowPaint.setAlpha(Math.round(intensity * 62f));
        outerGlowPaint.setStrokeWidth(26f * dp * glowBoost);
        frameRect.set(3f * dp, 3f * dp, w - 3f * dp, h - 3f * dp);
        cv.drawRoundRect(frameRect, corner, corner, outerGlowPaint);

        midGlowPaint.setAlpha(Math.round(intensity * 112f));
        midGlowPaint.setStrokeWidth(10f * dp * glowBoost);
        frameRect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp);
        cv.drawRoundRect(frameRect, corner, corner, midGlowPaint);

        coreRimPaint.setAlpha(Math.round(intensity * 215f));
        coreRimPaint.setStrokeWidth(2.8f * dp);
        frameRect.set(1.5f * dp, 1.5f * dp, w - 1.5f * dp, h - 1.5f * dp);
        cv.drawRoundRect(frameRect, corner, corner, coreRimPaint);

        // Bottom harmonic voice silk ribbon (3 phase-offset waves reacting to mic RMS, kept translucent above buttons)
        float baseHeight = (state == THINKING ? 20f : (24f + amp * 34f)) * dp * intensity;
        drawWave(cv, w, h, baseHeight * 1.15f, 12f * dp * (0.45f + amp), 1.4f, wavePhase, wavePaints[0], Math.round(intensity * 95f));
        drawWave(cv, w, h, baseHeight * 0.85f, 9f * dp * (0.5f + amp), 2.1f, wavePhase + 1.8f, wavePaints[1], Math.round(intensity * 115f));
        drawWave(cv, w, h, baseHeight * 0.55f, 6f * dp * (0.55f + amp), 2.8f, -wavePhase * 1.25f + 0.7f, wavePaints[2], Math.round(intensity * 135f));
    }

    private void drawWave(Canvas cv, int w, int h, float height, float ripple, float freq,
                          float phase, Paint p, int alpha) {
        wavePath.reset();
        wavePath.moveTo(0f, h);
        int steps = 20;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float x = t * w;
            // Arch highest in the center, tapering smoothly into the rounded bottom corners
            float env = (float) Math.sin(t * Math.PI);
            float osc = (float) Math.sin(t * Math.PI * 2.0 * freq + phase);
            float y = h - (height * (0.35f + 0.65f * env) + ripple * env * osc);
            wavePath.lineTo(x, y);
        }
        wavePath.lineTo(w, h);
        wavePath.close();
        p.setAlpha(alpha);
        cv.drawPath(wavePath, p);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopSpin();
        if (fadeAnim != null) {
            fadeAnim.cancel();
            fadeAnim = null;
        }
    }
}
