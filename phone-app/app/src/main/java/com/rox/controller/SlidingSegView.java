package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

/**
 * Sliding pill segmented control with a tonal or frosted track.
 * One real capsule indicator glides smoothly between segments on a damped spring
 * with subtle horizontal stretch mid-flight — never swaps static backgrounds.
 */
final class SlidingSegView extends View {
    interface OnSelect {
        void onSelect(int index);
    }

    private final String[] labels;
    private final String[] visibleLabels;
    private final OnSelect listener;
    private final float dp;

    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pillRect = new RectF();
    private final Path pillOutline = new Path();

    private int activeTextColor;
    private int inactiveTextColor;

    private int selected;
    private float pillPos;
    private float pillStretch;
    private ValueAnimator anim;
    private final float padPx;

    SlidingSegView(Context c, String[] labels, int trackColor, int pillColor,
                   int activeTextColor, int inactiveTextColor, float textSp, float padDp, OnSelect listener) {
        super(c);
        this.labels = labels;
        this.visibleLabels = labels.clone();
        this.listener = listener;
        this.dp = c.getResources().getDisplayMetrics().density;
        this.padPx = padDp * dp;

        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeWidth(dp);
        setColors(trackColor, pillColor, activeTextColor, inactiveTextColor);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(textSp * c.getResources().getDisplayMetrics().scaledDensity);
        textPaint.setTypeface(UiKit.sansBold());
        setContentDescription(labels[selected]);
        // Keyboard and accessibility clicks advance without requiring touch coordinates.
        setOnClickListener(v -> select((selected + 1) % labels.length));
    }

    void setColors(int trackColor, int pillColor, int activeTextColor, int inactiveTextColor) {
        UiKit.Colors colors = UiKit.colors(getContext());
        setBackground(UiKit.shape(getContext(), trackColor, 100));
        pillPaint.setColor(pillColor);
        edgePaint.setColor(colors.glass ? colors.edge : android.graphics.Color.TRANSPARENT);
        this.activeTextColor = activeTextColor;
        this.inactiveTextColor = inactiveTextColor;
        invalidate();
    }

    private void select(int idx) {
        if (idx == selected) return;
        setSelectedIndex(idx, true);
        if (listener != null) listener.onSelect(idx);
    }

    int getSelectedIndex() { return selected; }

    void setSelectedIndex(int idx, boolean animate) {
        idx = Math.max(0, Math.min(labels.length - 1, idx));
        if (idx == selected && (!animate || (anim != null && anim.isRunning()) || Math.abs(pillPos - idx) < 0.01f)) return;
        selected = idx;
        setContentDescription(labels[idx]);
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
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        float available = Math.max(0, (w - 2 * padPx) / labels.length - 8 * dp);
        for (int i = 0; i < labels.length; i++) {
            visibleLabels[i] = TextUtils.ellipsize(labels[i], textPaint, available, TextUtils.TruncateAt.END).toString();
        }
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || labels.length == 0) return;
        float innerW = w - padPx * 2f;
        float segW = innerW / labels.length;
        float left = padPx + pillPos * segW - pillStretch;
        float right = left + segW + pillStretch * 2f;
        left = Math.max(padPx, left);
        right = Math.min(w - padPx, right);
        float pr = (h - padPx * 2f) / 2f;
        pillRect.set(left, padPx, right, h - padPx);
        pillOutline.reset();
        pillOutline.addRoundRect(pillRect, pr, pr, Path.Direction.CW);
        cv.drawPath(pillOutline, pillPaint);
        if (edgePaint.getAlpha() > 0) cv.drawPath(pillOutline, edgePaint);

        // The moving pill may cross a glyph. Clip each ink to its own background
        // instead of blending through gray, which loses contrast mid-transition.
        float cy = h / 2f - (textPaint.ascent() + textPaint.descent()) / 2f;
        cv.save();
        cv.clipOutPath(pillOutline);
        drawLabels(cv, segW, cy, inactiveTextColor);
        cv.restore();
        cv.save();
        cv.clipPath(pillOutline);
        drawLabels(cv, segW, cy, activeTextColor);
        cv.restore();
    }

    private void drawLabels(Canvas cv, float segW, float cy, int color) {
        textPaint.setColor(color);
        for (int i = 0; i < labels.length; i++) {
            cv.drawText(visibleLabels[i], padPx + segW * (i + 0.5f), cy, textPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP && getWidth() > 0) {
            float innerW = getWidth() - padPx * 2f;
            int idx = (int) Math.floor((e.getX() - padPx) / (innerW / labels.length));
            idx = Math.max(0, Math.min(labels.length - 1, idx));
            select(idx);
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
