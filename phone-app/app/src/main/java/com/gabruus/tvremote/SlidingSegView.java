package com.gabruus.tvremote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Material 3 Expressive sliding pill segmented control.
 * One real capsule indicator glides smoothly between segments on a damped spring
 * with subtle horizontal stretch mid-flight — never swaps static backgrounds.
 */
final class SlidingSegView extends View {
    interface OnSelect {
        void onSelect(int index);
    }

    private final String[] labels;
    private final OnSelect listener;
    private final float dp;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();
    private final RectF pillRect = new RectF();

    private final int activeTextColor;
    private final int inactiveTextColor;

    private int selected;
    private float pillPos;
    private float pillStretch;
    private ValueAnimator anim;
    private final float textSp;
    private final float padPx;

    SlidingSegView(Context c, String[] labels, int trackColor, int pillColor,
                   int activeTextColor, int inactiveTextColor, float textSp, float padDp, OnSelect listener) {
        super(c);
        this.labels = labels;
        this.activeTextColor = activeTextColor;
        this.inactiveTextColor = inactiveTextColor;
        this.textSp = textSp;
        this.listener = listener;
        this.dp = c.getResources().getDisplayMetrics().density;
        this.padPx = padDp * dp;

        trackPaint.setColor(trackColor);
        pillPaint.setColor(pillColor);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(textSp * c.getResources().getDisplayMetrics().scaledDensity);
        textPaint.setTypeface(UiKit.sansBold());
    }

    int getSelectedIndex() { return selected; }

    void setSelectedIndex(int idx, boolean animate) {
        idx = Math.max(0, Math.min(labels.length - 1, idx));
        if (idx == selected && (!animate || (anim != null && anim.isRunning()) || Math.abs(pillPos - idx) < 0.01f)) return;
        selected = idx;
        if (anim != null) anim.cancel();
        if (!animate || UiKit.motionReduced(getContext())) {
            pillPos = idx;
            pillStretch = 0f;
            invalidate();
            return;
        }
        final float start = pillPos;
        final float target = idx;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(360);
        anim.setInterpolator(new UiKit.JellyInterpolator(5.1f, 10.6f));
        anim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            pillPos = start + (target - start) * f;
            // Subtle squash-and-stretch width bloom mid-flight, settling cleanly at 0
            pillStretch = (float) Math.sin(Math.min(1f, a.getAnimatedFraction()) * Math.PI) * 5.5f * dp;
            invalidate();
        });
        anim.start();
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || labels.length == 0) return;
        float r = h / 2f;
        trackRect.set(0, 0, w, h);
        cv.drawRoundRect(trackRect, r, r, trackPaint);

        float innerW = w - padPx * 2f;
        float segW = innerW / labels.length;
        float left = padPx + pillPos * segW - pillStretch;
        float right = left + segW + pillStretch * 2f;
        left = Math.max(padPx, left);
        right = Math.min(w - padPx, right);
        float pr = (h - padPx * 2f) / 2f;
        pillRect.set(left, padPx, right, h - padPx);
        cv.drawRoundRect(pillRect, pr, pr, pillPaint);

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float cy = h / 2f - (fm.ascent + fm.descent) / 2f;
        for (int i = 0; i < labels.length; i++) {
            float cx = padPx + segW * (i + 0.5f);
            float dist = Math.abs(pillPos - i);
            float blend = Math.max(0f, 1f - dist);
            textPaint.setColor(blendColor(inactiveTextColor, activeTextColor, blend));
            cv.drawText(labels[i], cx, cy, textPaint);
        }
    }

    private static int blendColor(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int g = Math.round(((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bl = Math.round((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return (0xFF << 24) | (r << 16) | (g << 8) | bl;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP && getWidth() > 0) {
            float innerW = getWidth() - padPx * 2f;
            int idx = (int) Math.floor((e.getX() - padPx) / (innerW / labels.length));
            idx = Math.max(0, Math.min(labels.length - 1, idx));
            if (idx != selected) {
                setSelectedIndex(idx, true);
                if (listener != null) listener.onSelect(idx);
            }
            return true;
        }
        return e.getActionMasked() == MotionEvent.ACTION_DOWN || super.onTouchEvent(e);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (anim != null) anim.cancel();
    }
}
