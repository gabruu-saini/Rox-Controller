package com.rox.controller;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Upgraded Rox Now Playing bar shared by both Full Mode and Simple Mode.
 * - App-tinted squircle badge with animated 3-bar equalizer when playing
 * - Bold marquee title + app/artist subtitle
 * - Prev / Play-Pause / Next transport controls (plus optional compact Mic button in Simple Mode)
 * - Subtle bottom accent shimmer hairline while actively playing (zero fake progress percentages)
 * - Helpful idle state in Simple Mode so voice control stays 1 tap away after replacing "Speak to TV"
 */
final class NowPlayingCard extends FrameLayout {
    interface Listener {
        void onPlayPause();
        void onPrev();
        void onNext();
        void onCardTap(boolean active, String pkg, String appLabel);
        void onMicTap();
    }

    private final float dp;
    private final UiKit.Colors colors;
    private final boolean alwaysShowIdle;
    private final boolean showInlineMic;
    private final Listener listener;

    private final LinearLayout row;
    private final FrameLayout badge;
    private final EqBarsView eqBars;
    private final UiKit.IconView badgeIcon;
    private final TextView titleTv;
    private final TextView subTv;
    private final LinearLayout controlsBox;
    private final FrameLayout prevBtn;
    private final FrameLayout playBtn;
    private final UiKit.IconView playIcon;
    private final FrameLayout nextBtn;
    private final FrameLayout micBtn;
    private final ShimmerLineView shimmerLine;

    private boolean active;
    private boolean playing;
    private String curPkg = "";
    private String curApp = "";
    private String curTitle = "";
    private int accentColor;

    NowPlayingCard(Context c, UiKit.Colors colors, boolean alwaysShowIdle, boolean showInlineMic, Listener listener) {
        super(c);
        this.dp = c.getResources().getDisplayMetrics().density;
        this.colors = colors;
        this.alwaysShowIdle = alwaysShowIdle;
        this.showInlineMic = showInlineMic;
        this.listener = listener;
        this.accentColor = 0xFFFF4B3A;

        setClipChildren(true);
        setClipToOutline(true);
        applyCardSurface(false, colors.surfaceContainer, 0x00000000);

        row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(11), dp(9), dp(9), dp(11));

        // Left app/equalizer/mic badge
        badge = new FrameLayout(c);
        eqBars = new EqBarsView(c);
        eqBars.setVisibility(GONE);
        badge.addView(eqBars, new LayoutParams(dp(20), dp(18), Gravity.CENTER));
        badgeIcon = new UiKit.IconView(c, UiKit.IconView.MIC, colors.onPrimaryContainer);
        badge.addView(badgeIcon, new LayoutParams(dp(18), dp(18), Gravity.CENTER));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        bLp.rightMargin = dp(11);
        row.addView(badge, bLp);

        // Center clickable metadata (opens TV app when active, or launches Rox voice when idle)
        LinearLayout meta = new LinearLayout(c);
        meta.setOrientation(LinearLayout.VERTICAL);
        titleTv = new TextView(c);
        titleTv.setTextColor(colors.onSurface);
        titleTv.setTextSize(14.5f);
        titleTv.setTypeface(UiKit.sansBold());
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        titleTv.setMarqueeRepeatLimit(-1);
        titleTv.setSelected(true);
        meta.addView(titleTv);

        subTv = new TextView(c);
        subTv.setTextColor(colors.onSurfaceVariant);
        subTv.setTextSize(12f);
        subTv.setTypeface(UiKit.sansMedium());
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setPadding(0, dp(1), 0, 0);
        meta.addView(subTv);
        row.addView(meta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Make badge + text area open the active app / voice cleanly
        OnClickListener cardClick = v -> {
            UiKit.jellyPop(this, 0.97f, 0.97f, 220);
            listener.onCardTap(active, curPkg, curApp);
        };
        badge.setOnClickListener(cardClick);
        meta.setOnClickListener(cardClick);

        // Compact Prev / Play-Pause / Next cluster
        controlsBox = new LinearLayout(c);
        controlsBox.setOrientation(LinearLayout.HORIZONTAL);
        controlsBox.setGravity(Gravity.CENTER_VERTICAL);

        prevBtn = makeMiniBtn(c, UiKit.IconView.PREV, colors.onSurfaceVariant, 34, 16, listener::onPrev);
        playBtn = new FrameLayout(c);
        playIcon = new UiKit.IconView(c, UiKit.IconView.PLAY, colors.onPrimary);
        playBtn.addView(playIcon, new LayoutParams(dp(18), dp(18), Gravity.CENTER));
        playBtn.setOnClickListener(v -> {
            UiKit.jellyPop(playBtn, 0.82f, 0.82f, 280);
            setPlayingOptimistic(!playing);
            listener.onPlayPause();
        });
        UiKit.attachExpressivePress(playBtn);
        nextBtn = makeMiniBtn(c, UiKit.IconView.NEXT, colors.onSurfaceVariant, 34, 16, listener::onNext);

        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        pvLp.leftMargin = dp(4);
        controlsBox.addView(prevBtn, pvLp);

        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        plLp.leftMargin = dp(4);
        plLp.rightMargin = dp(4);
        controlsBox.addView(playBtn, plLp);

        controlsBox.addView(nextBtn, new LinearLayout.LayoutParams(dp(34), dp(34)));
        row.addView(controlsBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (showInlineMic) {
            micBtn = new FrameLayout(c);
            micBtn.setBackground(UiKit.ripple(c, colors.primaryContainer, 19, 0x26FFFFFF));
            micBtn.addView(new UiKit.IconView(c, UiKit.IconView.MIC, colors.onPrimaryContainer),
                    new LayoutParams(dp(17), dp(17), Gravity.CENTER));
            micBtn.setOnClickListener(v -> {
                UiKit.jellyPop(micBtn, 0.84f, 0.84f, 260);
                listener.onMicTap();
            });
            UiKit.attachExpressivePress(micBtn);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(dp(36), dp(36));
            mLp.leftMargin = dp(6);
            row.addView(micBtn, mLp);
        } else {
            micBtn = null;
        }

        addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Sleek bottom accent shimmer bar while actively playing
        shimmerLine = new ShimmerLineView(c);
        LayoutParams sLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM);
        addView(shimmerLine, sLp);

        renderIdle();
        if (!alwaysShowIdle) setVisibility(GONE);
    }

    private FrameLayout makeMiniBtn(Context c, String icon, int tint, int sizeDp, int iconDp, Runnable onTap) {
        FrameLayout f = new FrameLayout(c);
        f.setBackground(UiKit.ripple(c, colors.surfaceHigh, sizeDp / 2f, 0x26FFFFFF));
        f.addView(new UiKit.IconView(c, icon, tint), new LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER));
        f.setOnClickListener(v -> {
            UiKit.jellyPop(f, 0.84f, 0.84f, 240);
            onTap.run();
        });
        UiKit.attachExpressivePress(f);
        return f;
    }

    private int dp(float v) {
        return Math.round(v * dp);
    }

    private void applyCardSurface(boolean isActive, int bg, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(22));
        if (isActive && stroke != 0) {
            d.setStroke(Math.max(1, dp(1)), stroke);
        }
        setBackground(d);
    }

    private static int accentFor(String pkg, String app) {
        String s = ((pkg == null ? "" : pkg) + " " + (app == null ? "" : app)).toLowerCase(java.util.Locale.US);
        if (s.contains("spotify")) return 0xFF1DB954;
        if (s.contains("youtube")) return 0xFFFF4E45;
        if (s.contains("hotstar")) return 0xFF3D8BFF;
        if (s.contains("prime") || s.contains("amazon")) return 0xFF00A8E1;
        if (s.contains("netflix")) return 0xFFE50914;
        return 0xFFFF4B3A; // Rox Coral default
    }

    private static int applyAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    void updateState(boolean isActive, boolean isPlaying, String pkg, String app, String title, String artist) {
        boolean wasVisible = getVisibility() == VISIBLE;
        if (!isActive || title == null || title.trim().isEmpty()) {
            active = false;
            playing = false;
            curPkg = "";
            curApp = "";
            curTitle = "";
            if (alwaysShowIdle) {
                renderIdle();
                setVisibility(VISIBLE);
            } else {
                eqBars.setPlaying(false);
                shimmerLine.setActive(false, accentColor);
                setVisibility(GONE);
            }
            return;
        }

        active = true;
        playing = isPlaying;
        curPkg = pkg == null ? "" : pkg;
        curApp = app == null ? "" : app;
        curTitle = title.trim();
        accentColor = accentFor(curPkg, curApp);

        applyCardSurface(true, colors.surfaceContainer, applyAlpha(accentColor, isPlaying ? 0x55 : 0x26));
        badge.setBackground(UiKit.shape(getContext(), applyAlpha(accentColor, 0x28), 14));
        badgeIcon.setVisibility(GONE);
        eqBars.setVisibility(VISIBLE);
        eqBars.setColor(accentColor);
        eqBars.setPlaying(isPlaying);

        titleTv.setText(curTitle);
        String sub = (artist == null || artist.isEmpty()) ? curApp
                : (curApp.isEmpty() ? artist : curApp + " · " + artist);
        if (!isPlaying && !sub.isEmpty()) sub = "Paused · " + sub;
        else if (!isPlaying) sub = "Paused";
        subTv.setText(sub);
        subTv.setVisibility(sub.isEmpty() ? GONE : VISIBLE);

        controlsBox.setVisibility(VISIBLE);
        if (micBtn != null) micBtn.setVisibility(VISIBLE);
        refreshPlayButton();
        shimmerLine.setActive(isPlaying, accentColor);

        setVisibility(VISIBLE);
        if (!wasVisible && !alwaysShowIdle) {
            UiKit.jellyEnter(this, 0, 12f);
        }
    }

    private void renderIdle() {
        applyCardSurface(false, colors.surfaceContainer, applyAlpha(0xFFFF4B3A, 0x2E));
        badge.setBackground(UiKit.shape(getContext(), 0x24FF4B3A, 14));
        eqBars.setVisibility(GONE);
        eqBars.setPlaying(false);
        badgeIcon.setVisibility(VISIBLE);
        badgeIcon.setIconAndTint(UiKit.IconView.MIC, 0xFFFF4B3A);
        titleTv.setText("Nothing playing on TV");
        subTv.setText("Tap to speak to Rox · \"Hey Rox\" ready");
        subTv.setVisibility(VISIBLE);
        controlsBox.setVisibility(GONE);
        if (micBtn != null) micBtn.setVisibility(GONE);
        shimmerLine.setActive(false, 0xFFFF4B3A);
    }

    private void setPlayingOptimistic(boolean nextPlaying) {
        playing = nextPlaying;
        eqBars.setPlaying(nextPlaying);
        shimmerLine.setActive(nextPlaying, accentColor);
        refreshPlayButton();
    }

    private void refreshPlayButton() {
        int bg = playing ? accentColor : colors.surfaceHigh;
        int fg = playing ? ((Color.luminance(accentColor) > 0.55f) ? 0xFF111113 : 0xFFFFFFFF) : colors.onSurface;
        playBtn.setBackground(UiKit.ripple(getContext(), bg, 20, 0x33FFFFFF));
        playIcon.setIconAndTint(playing ? UiKit.IconView.PAUSE : UiKit.IconView.PLAY, fg);
    }

    String getCurrentTitle() {
        return curTitle;
    }

    boolean isMediaActive() {
        return active;
    }

    boolean isPlaying() {
        return playing;
    }

    void pauseAnimations() {
        eqBars.setPlaying(false);
        shimmerLine.setActive(false, accentColor);
    }

    void resumeAnimationsIfNeeded() {
        if (active && playing && getVisibility() == VISIBLE) {
            eqBars.setPlaying(true);
            shimmerLine.setActive(true, accentColor);
        }
    }

    /** Crisp 3-bar audio equalizer that gently dances while actively playing. */
    private static final class EqBarsView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float phase;
        private boolean playing;
        private ValueAnimator anim;

        EqBarsView(Context c) {
            super(c);
            p.setColor(0xFF1DB954);
        }

        void setColor(int col) {
            p.setColor(col);
            invalidate();
        }

        void setPlaying(boolean play) {
            if (playing == play) return;
            playing = play;
            if (play && !UiKit.motionReduced(getContext())) {
                if (anim == null) {
                    anim = ValueAnimator.ofFloat(0f, 1f);
                    anim.setDuration(900L);
                    anim.setRepeatCount(ValueAnimator.INFINITE);
                    anim.setInterpolator(new LinearInterpolator());
                    anim.addUpdateListener(a -> {
                        phase = (float) (a.getAnimatedFraction() * Math.PI * 2.0);
                        invalidate();
                    });
                    anim.start();
                }
            } else {
                if (anim != null) {
                    anim.cancel();
                    anim = null;
                }
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float bw = w * 0.20f;
            float gap = (w - bw * 3f) / 2f;
            float[] seeds = {0f, 2.05f, 4.1f};
            for (int i = 0; i < 3; i++) {
                float frac = playing ? (0.30f + 0.68f * (float) (0.5 + 0.5 * Math.sin(phase * 1.4 + seeds[i])))
                        : (i == 1 ? 0.52f : 0.30f);
                float bh = Math.max(bw, h * frac);
                float x = i * (bw + gap);
                r.set(x, h - bh, x + bw, h);
                cv.drawRoundRect(r, bw / 2f, bw / 2f, p);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }
    }

    /** Sleek 3dp accent shimmer bar along the bottom edge of the card while playing. */
    private static final class ShimmerLineView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean active;
        private int color = 0xFFFF4B3A;
        private float shift;
        private LinearGradient shader;
        private int shaderW;
        private int shaderColor;
        private ValueAnimator anim;

        ShimmerLineView(Context c) {
            super(c);
        }

        void setActive(boolean on, int col) {
            boolean changed = (active != on) || (color != col);
            active = on;
            color = col;
            if (!changed) return;
            shader = null;
            if (on && !UiKit.motionReduced(getContext())) {
                if (anim == null) {
                    anim = ValueAnimator.ofFloat(-0.4f, 1.4f);
                    anim.setDuration(2400L);
                    anim.setRepeatCount(ValueAnimator.INFINITE);
                    anim.setInterpolator(new LinearInterpolator());
                    anim.addUpdateListener(a -> {
                        shift = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    anim.start();
                }
            } else {
                if (anim != null) {
                    anim.cancel();
                    anim = null;
                }
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (!active) return;
            if (UiKit.motionReduced(getContext())) {
                p.setShader(null);
                p.setColor(applyAlpha(color, 0x99));
                cv.drawRect(0f, 0f, w, h, p);
                return;
            }
            if (shader == null || w != shaderW || color != shaderColor) {
                shaderW = w;
                shaderColor = color;
                shader = new LinearGradient(0f, 0f, w * 0.45f, 0f,
                        new int[]{applyAlpha(color, 0x26), color, applyAlpha(0xFFFFFFFF, 0xCC), color, applyAlpha(color, 0x26)},
                        new float[]{0f, 0.35f, 0.5f, 0.65f, 1f}, Shader.TileMode.CLAMP);
                p.setShader(shader);
            }
            float tx = shift * w - w * 0.225f;
            p.setColor(applyAlpha(color, 0x33));
            cv.save();
            p.setShader(null);
            cv.drawRect(0f, 0f, w, h, p);
            p.setShader(shader);
            cv.translate(tx, 0f);
            cv.drawRect(-tx, 0f, w - tx, h, p);
            cv.restore();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }
    }
}
