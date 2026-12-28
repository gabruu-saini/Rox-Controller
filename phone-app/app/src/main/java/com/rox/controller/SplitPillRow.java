package com.rox.controller;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Morphing 56 dp split pill housing TV Volume (left) and TV Brightness (right) in the same
 * vertical slot on the full Remote tab. Zero added height, zero extra allocation per frame.
 */
final class SplitPillRow extends LinearLayout {
    interface Callbacks {
        void onMuteClick();
        void onBrightnessExpanded();
        void onBrightnessReset();
        void onBrightnessStartDrag();
        void onBrightnessProgress(int percent, boolean fromUser, boolean dragging);
        void onBrightnessStopDrag(int percent);
        void onHaptic();
    }

    private final SplitPillState state;
    private final UiKit.Colors colors;
    private final Callbacks callbacks;
    private final int collapsedPx, gapPx;
    private final long doubleTapSuppressMs;

    final FrameLayout volShell, brightShell;
    final FrameLayout volMuteBtn, brightBtn;
    final UiKit.IconView volMuteIcon, brightIcon;
    final LinearLayout volDetail, brightDetail;
    final SeekBar volSeek, brightSeek;
    final TextView volValText, brightValText;

    private final GlassSurface volGlass, brightGlass;
    private final int[] widthScratch = new int[2];
    private ValueAnimator animator;
    private boolean brightDragging;
    private boolean brightKnown;
    private boolean lastMuted;
    private int lastVol;
    private int lastBright = 100;
    private int lastMeasuredWidth;

    SplitPillRow(Context ctx, UiKit.Colors colors, int initialSide,
                 int initialVolMax, Callbacks callbacks) {
        super(ctx);
        this.colors = colors;
        this.callbacks = callbacks;
        this.state = new SplitPillState(initialSide);
        this.collapsedPx = UiKit.dp(ctx, SplitPillState.COLLAPSED_DP);
        this.gapPx = UiKit.dp(ctx, SplitPillState.GAP_DP);
        this.doubleTapSuppressMs = ViewConfiguration.getDoubleTapTimeout();

        setOrientation(HORIZONTAL);
        setBaselineAligned(false);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setClipChildren(false);

        int heightPx = UiKit.dp(ctx, SplitPillState.HEIGHT_DP);

        // Left pill: Volume
        volShell = new FrameLayout(ctx);
        Drawable volBg = UiKit.shape(ctx, colors.surfaceContainer, 99);
        volGlass = volBg instanceof GlassSurface gs ? gs : null;
        volShell.setBackground(volBg);
        volShell.setClipChildren(true);
        volShell.setClipToOutline(true);

        volMuteBtn = new FrameLayout(ctx);
        volMuteBtn.setBackground(UiKit.ripple(ctx, colors.surfaceHigh, 24, colors.ripple));
        volMuteIcon = new UiKit.IconView(ctx, UiKit.IconView.SPEAKER, colors.onSurface);
        volMuteIcon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        volMuteBtn.addView(volMuteIcon, new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), Gravity.CENTER));
        volMuteBtn.setOnClickListener(v -> onSideButtonClick(SplitPillState.SIDE_VOLUME));
        UiKit.attachExpressivePress(volMuteBtn);
        FrameLayout.LayoutParams vBtnLp = new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 48), UiKit.dp(ctx, 48), Gravity.START | Gravity.CENTER_VERTICAL);
        vBtnLp.setMargins(UiKit.dp(ctx, 4), 0, 0, 0);
        volShell.addView(volMuteBtn, vBtnLp);

        volDetail = new LinearLayout(ctx);
        volDetail.setOrientation(HORIZONTAL);
        volDetail.setGravity(Gravity.CENTER_VERTICAL);
        volSeek = new SeekBar(ctx);
        volSeek.setContentDescription("TV volume");
        volSeek.setMax(Math.max(1, initialVolMax));
        volSeek.setSplitTrack(false);
        volSeek.setPadding(UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 4), 0);
        volDetail.addView(volSeek, new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 48), 1f));

        volValText = new TextView(ctx);
        volValText.setText("—");
        volValText.setTextColor(colors.onSurfaceVariant);
        volValText.setTextSize(12.5f);
        volValText.setTypeface(UiKit.sansMedium());
        volValText.setSingleLine(true);
        volValText.setGravity(Gravity.CENTER);
        volValText.setMinWidth(UiKit.dp(ctx, 26));
        volValText.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        volDetail.addView(volValText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams vdLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 48), Gravity.CENTER_VERTICAL);
        vdLp.leftMargin = UiKit.dp(ctx, 56);
        vdLp.rightMargin = UiKit.dp(ctx, 8);
        volShell.addView(volDetail, vdLp);

        LayoutParams leftLp = new LayoutParams(collapsedPx, heightPx);
        leftLp.rightMargin = gapPx;
        addView(volShell, leftLp);

        // Right pill: Brightness
        brightShell = new FrameLayout(ctx);
        Drawable brightBg = UiKit.shape(ctx, colors.surfaceContainer, 99);
        brightGlass = brightBg instanceof GlassSurface gs ? gs : null;
        brightShell.setBackground(brightBg);
        brightShell.setClipChildren(true);
        brightShell.setClipToOutline(true);

        brightDetail = new LinearLayout(ctx);
        brightDetail.setOrientation(HORIZONTAL);
        brightDetail.setGravity(Gravity.CENTER_VERTICAL);
        brightValText = new TextView(ctx);
        brightValText.setText("—");
        brightValText.setTextColor(colors.onSurfaceVariant);
        brightValText.setTextSize(12.5f);
        brightValText.setTypeface(UiKit.sansMedium());
        brightValText.setSingleLine(true);
        brightValText.setGravity(Gravity.CENTER);
        brightValText.setMinWidth(UiKit.dp(ctx, 40));
        brightValText.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        brightDetail.addView(brightValText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        brightSeek = new SeekBar(ctx);
        brightSeek.setContentDescription("TV brightness");
        brightSeek.setMax(100);
        brightSeek.setProgress(100);
        brightSeek.setSplitTrack(false);
        brightSeek.setPadding(UiKit.dp(ctx, 4), 0, UiKit.dp(ctx, 4), 0);
        brightSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                lastBright = progress;
                brightValText.setText(progress + "%");
                if (Build.VERSION.SDK_INT >= 30) {
                    sb.setStateDescription(progress + "%");
                }
                if (fromUser) {
                    callbacks.onBrightnessProgress(progress, true, brightDragging);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                brightDragging = true;
                state.setDragging(true);
                callbacks.onBrightnessStartDrag();
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                brightDragging = false;
                state.setDragging(false);
                callbacks.onBrightnessStopDrag(sb.getProgress());
                callbacks.onHaptic();
            }
        });
        brightDetail.addView(brightSeek, new LinearLayout.LayoutParams(0, UiKit.dp(ctx, 48), 1f));
        FrameLayout.LayoutParams bdLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 48), Gravity.CENTER_VERTICAL);
        bdLp.leftMargin = UiKit.dp(ctx, 8);
        bdLp.rightMargin = UiKit.dp(ctx, 56);
        brightShell.addView(brightDetail, bdLp);

        brightBtn = new FrameLayout(ctx);
        brightBtn.setBackground(UiKit.ripple(ctx, colors.surfaceHigh, 24, colors.ripple));
        brightIcon = new UiKit.IconView(ctx, UiKit.IconView.SUN, colors.onSurface);
        brightIcon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        brightBtn.addView(brightIcon, new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 20), UiKit.dp(ctx, 20), Gravity.CENTER));
        brightBtn.setOnClickListener(v -> onSideButtonClick(SplitPillState.SIDE_BRIGHTNESS));
        UiKit.attachExpressivePress(brightBtn);
        FrameLayout.LayoutParams bBtnLp = new FrameLayout.LayoutParams(
                UiKit.dp(ctx, 48), UiKit.dp(ctx, 48), Gravity.END | Gravity.CENTER_VERTICAL);
        bBtnLp.setMargins(0, 0, UiKit.dp(ctx, 4), 0);
        brightShell.addView(brightBtn, bBtnLp);

        addView(brightShell, new LayoutParams(collapsedPx, heightPx));

        updateSemantics();
        applyGeometry(lastMeasuredWidth, state.fraction(), true);
    }

    int selectedSide() {
        return state.target();
    }

    void setVolumeDragging(boolean dragging) {
        state.setDragging(dragging || brightDragging);
    }

    void updateVolumeSemantics(int vol, boolean muted) {
        this.lastVol = vol;
        this.lastMuted = muted;
        if (Build.VERSION.SDK_INT >= 30 && volSeek != null) {
            volSeek.setStateDescription(muted ? "Muted" : String.valueOf(vol));
        }
        updateSemantics();
    }

    void updateBrightnessState(int percent, boolean known) {
        this.brightKnown = known;
        this.lastBright = percent;
        if (!brightDragging && brightSeek.getProgress() != percent) {
            brightSeek.setProgress(percent);
        }
        brightValText.setText(known ? (percent + "%") : "—");
        if (Build.VERSION.SDK_INT >= 30) {
            brightSeek.setStateDescription(known ? (percent + "%") : "Unknown");
        }
        updateSemantics();
    }

    void settle() {
        cancelAnimator();
        state.snap(state.target());
        setGlassResizing(false);
        applyGeometry(getWidth() > 0 ? getWidth() : lastMeasuredWidth, state.fraction(), true);
        updateSemantics();
    }

    private void onSideButtonClick(int side) {
        long now = SystemClock.uptimeMillis();
        if (state.canTriggerActiveAction(side, now)) {
            if (side == SplitPillState.SIDE_VOLUME) callbacks.onMuteClick();
            else callbacks.onBrightnessReset();
            return;
        }
        boolean focusInside = hasFocus();
        if (!state.requestSide(side, now, doubleTapSuppressMs)) return;
        callbacks.onHaptic();
        if (side == SplitPillState.SIDE_BRIGHTNESS) {
            callbacks.onBrightnessExpanded();
        }
        startMorph(state.generation(), focusInside);
    }

    private void startMorph(long gen, boolean moveFocusIfInside) {
        cancelAnimator();
        boolean canAnimate = isAttachedToWindow() && getWidth() > 0
                && !UiKit.motionReduced(getContext())
                && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled());
        int duration = SplitPillState.durationMs(state.fraction(), state.target());
        if (!canAnimate || duration <= 0) {
            state.finish(gen);
            setGlassResizing(false);
            applyGeometry(getWidth() > 0 ? getWidth() : lastMeasuredWidth, state.fraction(), true);
            updateSemantics();
            if (moveFocusIfInside) focusActiveControl();
            return;
        }
        setGlassResizing(true);
        ValueAnimator va = ValueAnimator.ofFloat(state.fraction(), state.target());
        va.setDuration(duration);
        va.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        va.addUpdateListener(a -> {
            if (!state.applyFrame(gen, (float) a.getAnimatedValue())) return;
            applyGeometry(getWidth(), state.fraction(), false);
        });
        va.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override public void onAnimationCancel(Animator animation) {
                cancelled = true;
                if (state.cancel(gen)) {
                    setGlassResizing(false);
                }
            }
            @Override public void onAnimationEnd(Animator animation) {
                if (cancelled) return;
                if (!state.finish(gen)) return;
                setGlassResizing(false);
                applyGeometry(getWidth(), state.fraction(), true);
                updateSemantics();
                if (moveFocusIfInside) focusActiveControl();
            }
        });
        animator = va;
        va.start();
    }

    private void cancelAnimator() {
        ValueAnimator va = animator;
        animator = null;
        if (va != null) {
            va.removeAllUpdateListeners();
            va.removeAllListeners();
            va.cancel();
        }
    }

    private void setGlassResizing(boolean resizing) {
        if (volGlass != null) volGlass.setResizing(resizing);
        if (brightGlass != null) brightGlass.setResizing(resizing);
        if (!resizing) {
            if (volGlass != null) volGlass.invalidateSelf();
            if (brightGlass != null) brightGlass.invalidateSelf();
        }
    }

    private void applyGeometry(int totalW, float f, boolean settled) {
        if (totalW > 0) {
            SplitPillState.widthsPx(totalW, collapsedPx, gapPx, f, widthScratch);
            ViewGroup.LayoutParams lLp = volShell.getLayoutParams();
            ViewGroup.LayoutParams rLp = brightShell.getLayoutParams();
            if (lLp.width != widthScratch[0] || rLp.width != widthScratch[1]) {
                lLp.width = widthScratch[0];
                rLp.width = widthScratch[1];
                volShell.setLayoutParams(lLp);
                brightShell.setLayoutParams(rLp);
            }
        }
        float vAlpha = SplitPillState.volumeDetailAlpha(f);
        float bAlpha = SplitPillState.brightnessDetailAlpha(f);
        boolean showVol = vAlpha > 0.01f && (!settled || state.target() == SplitPillState.SIDE_VOLUME);
        boolean showBright = bAlpha > 0.01f && (!settled || state.target() == SplitPillState.SIDE_BRIGHTNESS);
        volDetail.setAlpha(showVol ? vAlpha : 0f);
        volDetail.setVisibility(showVol ? VISIBLE : INVISIBLE);
        volDetail.setEnabled(settled && showVol);
        volSeek.setEnabled(settled && showVol);
        volDetail.setImportantForAccessibility((settled && showVol)
                ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        brightDetail.setAlpha(showBright ? bAlpha : 0f);
        brightDetail.setVisibility(showBright ? VISIBLE : INVISIBLE);
        brightDetail.setEnabled(settled && showBright);
        brightSeek.setEnabled(settled && showBright);
        brightDetail.setImportantForAccessibility((settled && showBright)
                ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    }

    private void updateSemantics() {
        boolean volActive = state.target() == SplitPillState.SIDE_VOLUME;
        volMuteBtn.setContentDescription(volActive
                ? (lastMuted ? "Unmute TV" : "Mute TV")
                : (lastMuted ? "Show TV volume, muted" : "Show TV volume, level " + lastVol));
        brightBtn.setContentDescription(volActive
                ? "Show TV brightness"
                : "Reset TV brightness to clear");
    }

    private void focusActiveControl() {
        View target = state.target() == SplitPillState.SIDE_VOLUME ? volMuteBtn : brightBtn;
        target.requestFocus();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && w != oldw) {
            lastMeasuredWidth = w;
            cancelAnimator();
            state.snap(state.target());
            setGlassResizing(false);
            applyGeometry(w, state.fraction(), true);
            updateSemantics();
        }
    }

    @Override protected void onDetachedFromWindow() {
        settle();
        super.onDetachedFromWindow();
    }

    RippleDrawable volumeMuteBackground(int fill) {
        return UiKit.ripple(getContext(), fill, 24, colors.ripple);
    }
}
