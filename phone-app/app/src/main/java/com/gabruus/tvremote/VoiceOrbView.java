package com.gabruus.tvremote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Clean, tonal Material You voice state indicator (zero cheesy neon/rainbow glow):
 * - IDLE: calm inner disc
 * - LISTENING: audio-reactive concentric rings pulsing with mic RMS
 * - THINKING: 3 elastic bouncing dots in phase
 * - DONE: crisp spring settle
 */
final class VoiceOrbView extends View {
    static final int IDLE = 0;
    static final int LISTENING = 1;
    static final int THINKING = 2;
    static final int DONE = 3;

    private final float dp;
    private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint midPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int state = IDLE;
    private float phase;
    private float rmsTarget;
    private float rmsSmooth;
    private ValueAnimator ticker;

    VoiceOrbView(Context c, UiKit.Colors colors) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        outerPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x26));
        midPaint.setColor(UiKit.Colors.applyAlpha(colors.primary, 0x45));
        corePaint.setColor(colors.primaryContainer);
        dotPaint.setColor(colors.onPrimaryContainer);
        checkPaint.setColor(colors.onPrimaryContainer);
        checkPaint.setStyle(Paint.Style.STROKE);
        checkPaint.setStrokeCap(Paint.Cap.ROUND);
        checkPaint.setStrokeJoin(Paint.Join.ROUND);
        checkPaint.setStrokeWidth(2.6f * dp);
    }

    void setState(int newState) {
        if (state == newState) return;
        state = newState;
        if (state == DONE) {
            UiKit.jellyPop(this, 0.84f, 0.84f, 360);
        } else if (state == LISTENING) {
            UiKit.jellyPop(this, 0.90f, 0.90f, 320);
        }
        updateTicker();
        invalidate();
    }

    void setRms(float rmsDb) {
        // Android SpeechRecognizer emits roughly -2..10 dB
        float norm = Math.max(0f, Math.min(1f, (rmsDb + 2f) / 11f));
        rmsTarget = norm;
    }

    private void updateTicker() {
        boolean needLoop = (state == LISTENING || state == THINKING) && !UiKit.motionReduced(getContext());
        if (needLoop && ticker == null) {
            ticker = ValueAnimator.ofFloat(0f, 1f);
            ticker.setDuration(1400);
            ticker.setRepeatCount(ValueAnimator.INFINITE);
            ticker.setInterpolator(new LinearInterpolator());
            ticker.addUpdateListener(a -> {
                phase = (float) (a.getAnimatedFraction() * Math.PI * 2.0);
                rmsSmooth += (rmsTarget - rmsSmooth) * 0.25f;
                invalidate();
            });
            ticker.start();
        } else if (!needLoop && ticker != null) {
            ticker.cancel();
            ticker = null;
            rmsSmooth = 0f;
        }
    }

    @Override
    protected void onDraw(Canvas cv) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float base = Math.min(cx, cy) * 0.56f;
        if (base <= 0) return;

        if (state == LISTENING) {
            float breathe = (float) (0.5 + 0.5 * Math.sin(phase));
            float amp = Math.max(rmsSmooth, breathe * 0.35f);
            cv.drawCircle(cx, cy, base * (1.28f + amp * 0.48f), outerPaint);
            cv.drawCircle(cx, cy, base * (1.08f + amp * 0.26f), midPaint);
        } else if (state == THINKING) {
            float pulse = (float) (0.5 + 0.5 * Math.sin(phase * 1.5f));
            cv.drawCircle(cx, cy, base * (1.10f + pulse * 0.14f), outerPaint);
        }

        cv.drawCircle(cx, cy, base, corePaint);

        if (state == THINKING) {
            float gap = 8.5f * dp;
            for (int i = -1; i <= 1; i++) {
                float hop = (float) Math.sin(phase * 2.0 - i * 0.85) * 3.8f * dp;
                cv.drawCircle(cx + i * gap, cy + hop, 2.7f * dp, dotPaint);
            }
        } else if (state == DONE) {
            float s = 6.5f * dp;
            cv.drawLine(cx - s, cy + 1f * dp, cx - s * 0.25f, cy + s * 0.72f, checkPaint);
            cv.drawLine(cx - s * 0.25f, cy + s * 0.72f, cx + s * 1.05f, cy - s * 0.65f, checkPaint);
        } else {
            // Crisp minimal mic capsule silhouette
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
