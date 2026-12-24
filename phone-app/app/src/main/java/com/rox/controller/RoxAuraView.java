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
 * States:
 * - HIDDEN: invisible, zero animations
 * - STANDBY: whisper-subtle breathing bottom edge hairline while hands-free "Hey Rox" is armed
 * - WAKE_BURST: energetic bottom-to-top edge sweep on wake-word trigger so you know instantly Rox woke up
 * - LISTENING: rotating perimeter glow + 3 translucent voice-reactive silk waves
 * - THINKING: faster perimeter comet sweep + calmer bottom ribbon
 * - DONE: warm settle pulse fading smoothly out to HIDDEN
 *
 * Pure GPU-accelerated strokes & translucent wave fills (no BlurMaskFilter software fallback).
 * Respects reduced-motion settings automatically.
 */
final class RoxAuraView extends View {
    static final int HIDDEN = 0;
    static final int STANDBY = 1;
    static final int WAKE_BURST = 2;
    static final int LISTENING = 3;
    static final int THINKING = 4;
    static final int DONE = 5;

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
    private final Paint standbyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint[] wavePaints = new Paint[3];

    private SweepGradient sweepShader;
    private LinearGradient standbyShader;
    private LinearGradient waveShaderBack;
    private LinearGradient waveShaderMid;
    private LinearGradient waveShaderFront;
    private int shaderW;
    private int shaderH;

    private int state = HIDDEN;
    private float intensity;
    private float burstProgress; // 0..1 bottom-to-top rise on WAKE_BURST
    private float angleDeg;
    private float wavePhase;
    private float standbyPhase;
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
        standbyPaint.setStyle(Paint.Style.FILL);

        for (int i = 0; i < 3; i++) {
            wavePaints[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            wavePaints[i].setStyle(Paint.Style.FILL);
        }
    }

    int getState() {
        return state;
    }

    void setState(int newState) {
        reduced = UiKit.motionReduced(getContext());
        if (state == newState && newState != HIDDEN && newState != WAKE_BURST) return;
        state = newState;

        if (fadeAnim != null) {
            fadeAnim.cancel();
            fadeAnim = null;
        }

        if (newState == HIDDEN) {
            stopSpin();
            intensity = 0f;
            burstProgress = 0f;
            setScaleX(1f);
            setScaleY(1f);
            setVisibility(GONE);
            return;
        }

        setVisibility(VISIBLE);
        if (newState == STANDBY) {
            burstProgress = 0f;
            setScaleX(1f);
            setScaleY(1f);
            intensity = 1f;
            if (!reduced) startSpin();
            else stopSpin();
            invalidate();
            return;
        }

        if (newState == WAKE_BURST) {
            startSpin();
            burstProgress = 0f;
            float startVal = Math.max(intensity, 0.2f);
            setScaleX(reduced ? 1f : 0.985f);
            setScaleY(reduced ? 1f : 0.985f);
            fadeAnim = ValueAnimator.ofFloat(0f, 1f);
            fadeAnim.setDuration(reduced ? 200L : 420L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                float t = (float) a.getAnimatedValue();
                burstProgress = t;
                intensity = Math.min(1f, startVal + (1f - startVal) * Math.min(1f, t * 1.4f));
                if (!reduced) {
                    float s = 0.985f + 0.015f * t;
                    setScaleX(s);
                    setScaleY(s);
                }
                invalidate();
            });
            fadeAnim.start();
            return;
        }

        if (newState == LISTENING || newState == THINKING) {
            burstProgress = 1f;
            startSpin();
            float startVal = Math.max(intensity, 0.05f);
            setScaleX(reduced ? 1f : 0.985f + 0.015f * startVal);
            setScaleY(reduced ? 1f : 0.985f + 0.015f * startVal);
            fadeAnim = ValueAnimator.ofFloat(startVal, 1f);
            fadeAnim.setDuration(reduced ? 180L : 300L);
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
            final float startVal = Math.max(intensity, 0.72f);
            fadeAnim = ValueAnimator.ofFloat(1f, 0f);
            fadeAnim.setDuration(reduced ? 200L : 520L);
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
                    burstProgress = 0f;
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
                float speed = (state == THINKING || state == WAKE_BURST) ? 2.25f : (state == STANDBY ? 0.5f : 1.0f);
                angleDeg = (angleDeg + df * 360f * speed) % 360f;
                standbyPhase = (float) ((standbyPhase + df * Math.PI * 2.0) % (Math.PI * 2.0));
                wavePhase = (float) ((wavePhase + df * Math.PI * 2.0 * (state == THINKING ? 2.6 : 1.6)) % (Math.PI * 2.0));
                float target = (state == LISTENING) ? rmsTarget : (state == WAKE_BURST ? 0.65f : 0.14f);
                rmsSmooth += (target - rmsSmooth) * 0.24f;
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

        standbyShader = new LinearGradient(0f, h, w, h,
                new int[]{0x00FF4B3A, 0x80FF4B3A, 0x99FF9E3D, 0x704F9EFF, 0x004F9EFF},
                new float[]{0f, 0.25f, 0.5f, 0.75f, 1f}, Shader.TileMode.CLAMP);
        standbyPaint.setShader(standbyShader);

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

        if (state == STANDBY) {
            float breath = reduced ? 0.55f : (float) (0.35 + 0.65 * (0.5 + 0.5 * Math.sin(standbyPhase * 1.4)));
            float barH = (2.6f + breath * 1.4f) * dp;
            standbyPaint.setAlpha(Math.round(70f + breath * 95f));
            frameRect.set(w * 0.16f, h - barH - 2f * dp, w * 0.84f, h - 1.5f * dp);
            cv.drawRoundRect(frameRect, barH, barH, standbyPaint);
            return;
        }

        float corner = 40f * dp;
        if (reduced) {
            int alpha = Math.round(intensity * 145f);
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

        gradMatrix.setRotate(angleDeg, w / 2f, h / 2f);
        sweepShader.setLocalMatrix(gradMatrix);
        outerGlowPaint.setShader(sweepShader);
        midGlowPaint.setShader(sweepShader);
        coreRimPaint.setShader(sweepShader);

        float amp = (state == LISTENING) ? Math.max(rmsSmooth, 0.14f)
                : (state == WAKE_BURST ? (0.45f + 0.55f * (float) Math.sin(burstProgress * Math.PI)) : 0.16f);
        float glowBoost = 1f + amp * 0.48f;

        // During WAKE_BURST, sweep the edge glow rapidly upward from bottom glass edge to top corners
        boolean clipping = (state == WAKE_BURST && burstProgress < 0.99f);
        if (clipping) {
            cv.save();
            float topY = h * (1f - burstProgress);
            cv.clipRect(0f, topY, w, h);
        }

        outerGlowPaint.setAlpha(Math.round(intensity * (state == WAKE_BURST ? 95f : 66f)));
        outerGlowPaint.setStrokeWidth(26f * dp * glowBoost);
        frameRect.set(3f * dp, 3f * dp, w - 3f * dp, h - 3f * dp);
        cv.drawRoundRect(frameRect, corner, corner, outerGlowPaint);

        midGlowPaint.setAlpha(Math.round(intensity * (state == WAKE_BURST ? 150f : 118f)));
        midGlowPaint.setStrokeWidth(10f * dp * glowBoost);
        frameRect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp);
        cv.drawRoundRect(frameRect, corner, corner, midGlowPaint);

        coreRimPaint.setAlpha(Math.round(intensity * 230f));
        coreRimPaint.setStrokeWidth((state == WAKE_BURST ? 3.8f : 2.8f) * dp);
        frameRect.set(1.5f * dp, 1.5f * dp, w - 1.5f * dp, h - 1.5f * dp);
        cv.drawRoundRect(frameRect, corner, corner, coreRimPaint);

        if (clipping) {
            cv.restore();
        }

        float baseHeight = (state == THINKING ? 20f : (24f + amp * 36f)) * dp * intensity;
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
