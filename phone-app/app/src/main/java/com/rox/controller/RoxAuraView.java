package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.Build;
import android.view.RoundedCorner;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

/**
 * Flagship edge-aura wake animation for Rox Controller.
 *
 * Inspired by Android's Gemini wake bloom + Apple Intelligence's fluid edge glow,
 * mathematically built around an Inigo Quilez rounded-box SDF (sdRoundBox) in an
 * Android 13+ AGSL RuntimeShader with domain-warped iridescent plasma and
 * premultiplied exponential bloom — zero external libraries, 120 Hz GPU native.
 *
 * Styled in Rox's own Coral / Molten Amber / Pearl Ivory / Electric Azure / Rose palette.
 * Gracefully falls back to layered GPU SweepGradient strokes on Android 8-12 and
 * static soft edge tint when reduced motion is enabled.
 */
final class RoxAuraView extends View {
    static final int HIDDEN = 0;
    static final int STANDBY = 1;
    static final int WAKE_BURST = 2;
    static final int LISTENING = 3;
    static final int THINKING = 4;
    static final int DONE = 5;

    // Canonical AGSL (premultiplied alpha output!). Avoids dynamic array indexing & defines.
    private static final String AGSL_SRC =
        "uniform float2 iRes;\n" +
        "uniform float iTime;\n" +
        "uniform float iCorner;\n" +
        "uniform float iIntensity;\n" +
        "uniform float iBurst;\n" +
        "uniform float iAmp;\n" +
        "uniform float iMode;\n" + // 1=standby, 2=wake_burst, 3=listening, 4=thinking, 5=done
        "uniform float iDp;\n" +
        "\n" +
        "float sdRoundBox(float2 p, float2 b, float r) {\n" +
        "    float2 q = abs(p) - b + r;\n" +
        "    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n" +
        "}\n" +
        "\n" +
        "half3 roxPalette(float t) {\n" +
        "    float s = fract(t);\n" +
        "    half3 c0 = half3(1.00, 0.294, 0.227);\n" + // #FF4B3A Rox Coral
        "    half3 c1 = half3(1.00, 0.620, 0.239);\n" + // #FF9E3D Molten Amber
        "    half3 c2 = half3(1.00, 0.957, 0.910);\n" + // #FFF4E8 Pearl Ivory
        "    half3 c3 = half3(0.298, 0.620, 1.00);\n" + // #4C9EFF Electric Azure
        "    half3 c4 = half3(0.910, 0.263, 0.416);\n" + // #E8436A Rose-Coral bridge
        "    if (s < 0.22) return mix(c0, c1, s / 0.22);\n" +
        "    if (s < 0.42) return mix(c1, c2, (s - 0.22) / 0.20);\n" +
        "    if (s < 0.64) return mix(c2, c3, (s - 0.42) / 0.22);\n" +
        "    if (s < 0.84) return mix(c3, c4, (s - 0.64) / 0.20);\n" +
        "    return mix(c4, c0, (s - 0.84) / 0.16);\n" +
        "}\n" +
        "\n" +
        "half4 main(float2 frag) {\n" +
        "    float2 uv = frag / iRes;\n" +
        "    float2 p = frag - 0.5 * iRes;\n" +
        "    float edgeDist = max(0.0, -sdRoundBox(p, 0.5 * iRes, iCorner));\n" +
        "    float angle = atan(p.y, p.x + 0.0001) / 6.2831853;\n" +
        "\n" +
        "    // Domain-warped organic flow along the bezel\n" +
        "    float warp1 = 0.08 * sin(uv.y * 6.0 + iTime * 1.15) + 0.06 * cos(uv.x * 5.0 - iTime * 0.9);\n" +
        "    float warp2 = 0.05 * sin((uv.x + uv.y) * 7.5 - iTime * 1.6);\n" +
        "    float speed = (iMode > 3.5 && iMode < 4.5) ? 0.42 : (iMode > 1.5 && iMode < 2.5 ? 0.52 : 0.20);\n" +
        "    half3 baseCol = roxPalette(angle + iTime * speed + warp1 + warp2);\n" +
        "\n" +
        "    // STANDBY: whisper-subtle living aurora hairline along bottom center glass edge\n" +
        "    if (iMode < 1.5) {\n" +
        "        float bx = (uv.x - 0.5) / 0.34;\n" +
        "        float hMask = exp(-bx * bx * 2.2);\n" +
        "        float yDist = iRes.y - frag.y;\n" +
        "        float breath = 0.58 + 0.42 * sin(iTime * 2.2);\n" +
        "        float core = exp(-yDist / (2.3 * iDp)) * 0.90;\n" +
        "        float halo = exp(-yDist / (11.0 * iDp)) * 0.36 * breath;\n" +
        "        float a = clamp((core + halo) * hMask * iIntensity, 0.0, 0.92);\n" +
        "        half3 col = roxPalette(uv.x * 0.72 + iTime * 0.14);\n" +
        "        col = mix(col, half3(1.0, 0.97, 0.94), half(core * 0.45));\n" +
        "        return half4(col * half(a), half(a));\n" +
        "    }\n" +
        "\n" +
        "    // Bottom liquid voice pool (swells organically with live mic RMS)\n" +
        "    float poolSpreadX = 0.56;\n" +
        "    float poolDx = (uv.x - 0.5) / poolSpreadX;\n" +
        "    float poolDy = (1.0 - uv.y) / (0.045 + 0.065 * iAmp);\n" +
        "    float pool = exp(-(poolDx * poolDx * 1.4 + poolDy * poolDy * 1.6));\n" +
        "    float poolWave = 0.72 + 0.28 * sin(uv.x * 11.0 - iTime * 3.1 + 1.3 * sin(uv.x * 5.0 + iTime));\n" +
        "    pool *= poolWave * (iMode > 3.5 && iMode < 4.5 ? 0.38 : 0.78 + 0.45 * iAmp);\n" +
        "\n" +
        "    // Inner crisp OLED rim + organic exponential bloom inward\n" +
        "    float bloomW = (18.0 + 34.0 * iAmp) * iDp;\n" +
        "    if (iMode > 1.5 && iMode < 2.5) bloomW *= 1.35;\n" +
        "    if (iMode > 3.5 && iMode < 4.5) bloomW *= 0.85;\n" +
        "    float rim = exp(-edgeDist / (2.4 * iDp));\n" +
        "    float mid = exp(-edgeDist / (9.5 * iDp)) * 0.65;\n" +
        "    float bloom = exp(-edgeDist / bloomW) * (0.40 + 0.26 * iAmp);\n" +
        "\n" +
        "    // WAKE_BURST: dual symmetric wavefront racing bottom -> top bezel with pearl crest\n" +
        "    float sweepMask = 1.0;\n" +
        "    float crest = 0.0;\n" +
        "    if (iMode > 1.5 && iMode < 2.5) {\n" +
        "        float frontY = 1.0 - iBurst;\n" +
        "        float waveDist = uv.y - frontY;\n" +
        "        sweepMask = smoothstep(-0.08, 0.14, waveDist);\n" +
        "        float cBand = (uv.y - frontY) / 0.09;\n" +
        "        crest = exp(-cBand * cBand) * exp(-edgeDist / (18.0 * iDp)) * (1.0 - 0.35 * iBurst);\n" +
        "    }\n" +
        "\n" +
        "    // THINKING: smooth bright comet sweeping gracefully around the perimeter\n" +
        "    float comet = 0.0;\n" +
        "    if (iMode > 3.5 && iMode < 4.5) {\n" +
        "        float cAng = fract(angle - iTime * 0.72);\n" +
        "        float dAng = min(cAng, 1.0 - cAng);\n" +
        "        comet = exp(-dAng * dAng * 42.0) * exp(-edgeDist / (14.0 * iDp));\n" +
        "    }\n" +
        "\n" +
        "    float rimEnergy = (rim * 0.96 + mid + bloom) * sweepMask;\n" +
        "    float totalA = clamp((rimEnergy + pool * 0.72 + crest * 0.95 + comet * 0.85) * iIntensity, 0.0, 0.96);\n" +
        "    half3 finalCol = mix(baseCol, half3(1.0, 0.97, 0.94), half(clamp(rim * 0.42 + crest * 0.88 + comet * 0.70, 0.0, 0.95)));\n" +
        "    // Premultiplied alpha (required by Android RuntimeShader!)\n" +
        "    return half4(finalCol * half(totalA), half(totalA));\n" +
        "}\n";

    // The active animation uses the same brand spectrum as the AGSL shader.
    // The reduced-motion static outline uses the current theme's accent.
    private static final int[] AURA_COLORS = {
        0xFFFF4B3A, 0xFFFF9E3D, 0xFFFFF4E8, 0xFF4C9EFF, 0xFFE8436A, 0xFFFF4B3A,
    };
    private static final float[] AURA_POS = {0f, 0.22f, 0.42f, 0.64f, 0.84f, 1f};

    // Critically damped fluid ease-out (from Apple/Emil curve tokens)
    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.22f, 1f, 0.36f, 1f);

    private final float dp;
    private final int staticAccent;
    private final Paint shaderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF frameRect = new RectF();
    private final Path wavePath = new Path();
    private final Matrix gradMatrix = new Matrix();

    private final Paint outerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint midGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coreRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint standbyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint[] wavePaints = new Paint[3];

    private Object runtimeShaderObj; // android.graphics.RuntimeShader on API 33+ (avoids VerifyError on older SDKs)
    private boolean agslReady;
    private SweepGradient sweepShader;
    private LinearGradient standbyShader;
    private LinearGradient waveShaderBack;
    private LinearGradient waveShaderMid;
    private LinearGradient waveShaderFront;
    private int shaderW;
    private int shaderH;
    private float cornerRadiusPx;

    private int state = HIDDEN;
    private float intensity;
    private float burstProgress;
    private float timeSec;
    private float angleDeg;
    private float wavePhase;
    private float rmsTarget;
    private float rmsSmooth;
    private boolean reduced;

    private ValueAnimator ticker;
    private ValueAnimator fadeAnim;

    RoxAuraView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        staticAccent = new UiKit.Colors(c).primary;
        cornerRadiusPx = 40f * dp;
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

        if (Build.VERSION.SDK_INT >= 33) {
            agslReady = AgslHelper.tryInit(this);
        }
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 31 && insets != null) {
            RoundedCorner tl = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT);
            RoundedCorner bl = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT);
            int r = 0;
            if (bl != null && bl.getRadius() > 0) r = bl.getRadius();
            else if (tl != null && tl.getRadius() > 0) r = tl.getRadius();
            if (r > 0) cornerRadiusPx = Math.max(18f * dp, r);
        }
        return super.onApplyWindowInsets(insets);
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
            stopLoop();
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
            if (!reduced) startLoop();
            else stopLoop();
            invalidate();
            return;
        }

        if (newState == WAKE_BURST) {
            startLoop();
            burstProgress = 0f;
            final float startVal = Math.max(intensity, 0.25f);
            setScaleX(reduced ? 1f : 0.985f);
            setScaleY(reduced ? 1f : 0.985f);
            fadeAnim = ValueAnimator.ofFloat(0f, 1f);
            fadeAnim.setDuration(reduced ? 200L : 520L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                float t = (float) a.getAnimatedValue();
                burstProgress = t;
                intensity = Math.min(1f, startVal + (1f - startVal) * Math.min(1f, t * 1.65f));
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
            startLoop();
            final float startVal = Math.max(intensity, 0.08f);
            setScaleX(reduced ? 1f : 0.988f + 0.012f * startVal);
            setScaleY(reduced ? 1f : 0.988f + 0.012f * startVal);
            fadeAnim = ValueAnimator.ofFloat(startVal, 1f);
            fadeAnim.setDuration(reduced ? 180L : 300L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                intensity = (float) a.getAnimatedValue();
                if (!reduced) {
                    float s = 0.988f + 0.012f * intensity;
                    setScaleX(s);
                    setScaleY(s);
                }
                invalidate();
            });
            fadeAnim.start();
        } else if (newState == DONE) {
            final float startVal = Math.max(intensity, 0.78f);
            fadeAnim = ValueAnimator.ofFloat(1f, 0f);
            fadeAnim.setDuration(reduced ? 200L : 560L);
            fadeAnim.setInterpolator(EASE_OUT);
            fadeAnim.addUpdateListener(a -> {
                float rem = (float) a.getAnimatedValue();
                intensity = startVal * rem;
                if (!reduced) {
                    float s = 1f + (1f - rem) * 0.014f;
                    setScaleX(s);
                    setScaleY(s);
                }
                invalidate();
                if (rem <= 0.001f) {
                    stopLoop();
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
        rmsTarget = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 10f));
    }

    private void startLoop() {
        if (reduced || ticker != null) return;
        ticker = ValueAnimator.ofFloat(0f, 1f);
        ticker.setDuration(1000L);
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
                timeSec += df;
                float speed = (state == THINKING || state == WAKE_BURST) ? 2.2f : (state == STANDBY ? 0.45f : 1.0f);
                angleDeg = (angleDeg + df * 100f * speed) % 360f;
                wavePhase = (float) ((wavePhase + df * Math.PI * 2.0 * (state == THINKING ? 2.0 : 1.1)) % (Math.PI * 2.0));
                float target = (state == LISTENING) ? rmsTarget
                        : (state == WAKE_BURST ? (0.45f + 0.55f * (float) Math.sin(burstProgress * Math.PI)) : 0.14f);
                rmsSmooth += (target - rmsSmooth) * 0.25f;
                invalidate();
            }
        });
        ticker.start();
    }

    private void stopLoop() {
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
        rmsSmooth = 0f;
        rmsTarget = 0f;
    }

    private void ensureFallbackShaders(int w, int h) {
        if (sweepShader != null && w == shaderW && h == shaderH) return;
        shaderW = w;
        shaderH = h;
        sweepShader = new SweepGradient(w / 2f, h / 2f, AURA_COLORS, AURA_POS);
        standbyShader = new LinearGradient(0f, h, w, h,
                new int[]{0x00FF4B3A, 0x8CFF4B3A, 0xAAFF9E3D, 0x804C9EFF, 0x004C9EFF},
                new float[]{0f, 0.25f, 0.5f, 0.75f, 1f}, Shader.TileMode.CLAMP);
        standbyPaint.setShader(standbyShader);
        waveShaderBack = new LinearGradient(0f, h, w, h,
                new int[]{0x52FF4B3A, 0x45FF9E3D, 0x4A4C9EFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        waveShaderMid = new LinearGradient(0f, h, w, h,
                new int[]{0x6EFF9E3D, 0x5CFFF4E8, 0x6EFF4B3A}, new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
        waveShaderFront = new LinearGradient(0f, h, w, h,
                new int[]{0x994C9EFF, 0xA8FFF4E8, 0xB8FF4B3A}, new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        wavePaints[0].setShader(waveShaderBack);
        wavePaints[1].setShader(waveShaderMid);
        wavePaints[2].setShader(waveShaderFront);
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || intensity <= 0.005f) return;

        if (reduced) {
            int alpha = Math.round(intensity * (state == STANDBY ? 85f : 150f));
            outerGlowPaint.setShader(null);
            outerGlowPaint.setColor(UiKit.Colors.applyAlpha(staticAccent, alpha / 3));
            outerGlowPaint.setStrokeWidth(16f * dp);
            frameRect.set(4f * dp, 4f * dp, w - 4f * dp, h - 4f * dp);
            cv.drawRoundRect(frameRect, cornerRadiusPx, cornerRadiusPx, outerGlowPaint);
            coreRimPaint.setShader(null);
            coreRimPaint.setColor(UiKit.Colors.applyAlpha(staticAccent, alpha));
            coreRimPaint.setStrokeWidth(2.6f * dp);
            frameRect.set(1.5f * dp, 1.5f * dp, w - 1.5f * dp, h - 1.5f * dp);
            cv.drawRoundRect(frameRect, cornerRadiusPx, cornerRadiusPx, coreRimPaint);
            return;
        }

        if (agslReady && Build.VERSION.SDK_INT >= 33) {
            AgslHelper.draw(this, cv, w, h);
            return;
        }

        // Smooth GPU SweepGradient fallback for Android 8-12
        ensureFallbackShaders(w, h);
        if (state == STANDBY) {
            float breath = (float) (0.35 + 0.65 * (0.5 + 0.5 * Math.sin(timeSec * 2.1)));
            float barH = (2.6f + breath * 1.4f) * dp;
            standbyPaint.setAlpha(Math.round(75f + breath * 95f));
            frameRect.set(w * 0.16f, h - barH - 2f * dp, w * 0.84f, h - 1.5f * dp);
            cv.drawRoundRect(frameRect, barH, barH, standbyPaint);
            return;
        }

        gradMatrix.setRotate(angleDeg, w / 2f, h / 2f);
        sweepShader.setLocalMatrix(gradMatrix);
        outerGlowPaint.setShader(sweepShader);
        midGlowPaint.setShader(sweepShader);
        coreRimPaint.setShader(sweepShader);

        float amp = (state == LISTENING) ? Math.max(rmsSmooth, 0.14f) : 0.35f;
        float glowBoost = 1f + amp * 0.45f;
        boolean clipping = (state == WAKE_BURST && burstProgress < 0.99f);
        if (clipping) {
            cv.save();
            cv.clipRect(0f, h * (1f - burstProgress), w, h);
        }
        outerGlowPaint.setAlpha(Math.round(intensity * 78f));
        outerGlowPaint.setStrokeWidth(26f * dp * glowBoost);
        frameRect.set(3f * dp, 3f * dp, w - 3f * dp, h - 3f * dp);
        cv.drawRoundRect(frameRect, cornerRadiusPx, cornerRadiusPx, outerGlowPaint);
        midGlowPaint.setAlpha(Math.round(intensity * 130f));
        midGlowPaint.setStrokeWidth(10f * dp * glowBoost);
        frameRect.set(2f * dp, 2f * dp, w - 2f * dp, h - 2f * dp);
        cv.drawRoundRect(frameRect, cornerRadiusPx, cornerRadiusPx, midGlowPaint);
        coreRimPaint.setAlpha(Math.round(intensity * 230f));
        coreRimPaint.setStrokeWidth(3f * dp);
        frameRect.set(1.5f * dp, 1.5f * dp, w - 1.5f * dp, h - 1.5f * dp);
        cv.drawRoundRect(frameRect, cornerRadiusPx, cornerRadiusPx, coreRimPaint);
        if (clipping) cv.restore();

        float baseH = (20f + amp * 32f) * dp * intensity;
        drawFallbackWave(cv, w, h, baseH * 1.15f, 11f * dp * (0.45f + amp), 1.4f, wavePhase, wavePaints[0], Math.round(intensity * 90f));
        drawFallbackWave(cv, w, h, baseH * 0.85f, 8f * dp * (0.5f + amp), 2.1f, wavePhase + 1.8f, wavePaints[1], Math.round(intensity * 110f));
        drawFallbackWave(cv, w, h, baseH * 0.55f, 5f * dp * (0.55f + amp), 2.8f, -wavePhase * 1.25f + 0.7f, wavePaints[2], Math.round(intensity * 130f));
    }

    private void drawFallbackWave(Canvas cv, int w, int h, float height, float ripple, float freq,
                                  float phase, Paint p, int alpha) {
        wavePath.reset();
        wavePath.moveTo(0f, h);
        int steps = 20;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float env = (float) Math.sin(t * Math.PI);
            float osc = (float) Math.sin(t * Math.PI * 2.0 * freq + phase);
            wavePath.lineTo(t * w, h - (height * (0.35f + 0.65f * env) + ripple * env * osc));
        }
        wavePath.lineTo(w, h);
        wavePath.close();
        p.setAlpha(alpha);
        cv.drawPath(wavePath, p);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopLoop();
        if (fadeAnim != null) {
            fadeAnim.cancel();
            fadeAnim = null;
        }
    }

    /** Isolated API 33+ helper so older Android versions never attempt to verify RuntimeShader bytecode. */
    private static final class AgslHelper {
        static boolean tryInit(RoxAuraView v) {
            try {
                RuntimeShader sh = new RuntimeShader(AGSL_SRC);
                v.runtimeShaderObj = sh;
                v.shaderPaint.setShader(sh);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        static void draw(RoxAuraView v, Canvas cv, int w, int h) {
            RuntimeShader sh = (RuntimeShader) v.runtimeShaderObj;
            sh.setFloatUniform("iRes", w, h);
            sh.setFloatUniform("iTime", v.timeSec);
            sh.setFloatUniform("iCorner", v.cornerRadiusPx);
            sh.setFloatUniform("iIntensity", v.intensity);
            sh.setFloatUniform("iBurst", v.burstProgress);
            sh.setFloatUniform("iAmp", Math.max(0f, Math.min(1f, v.rmsSmooth)));
            sh.setFloatUniform("iMode", (float) v.state);
            sh.setFloatUniform("iDp", v.dp);
            cv.drawRect(0f, 0f, w, h, v.shaderPaint);
        }
    }
}
