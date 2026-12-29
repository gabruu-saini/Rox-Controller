package com.rox.controller;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.MotionEvent;
import android.view.View;

/** Shared Android components; all colors come from the resolved appearance. */
final class UiKit {
    static final class Colors extends RoxTheme {
        Colors(Context c) {
            this(c, Appearance.load(c));
        }

        private Colors(Context c, Appearance a) {
            super(a.style, a.mode.isDark(c.getResources().getConfiguration().uiMode), a.finish,
                    (id, fallback) -> {
                        if (Build.VERSION.SDK_INT < 31) return fallback;
                        try {
                            return c.getColor(id);
                        } catch (android.content.res.Resources.NotFoundException missingTone) {
                            return fallback;
                        }
                    });
        }
    }

    private UiKit() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static Typeface sansMedium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    static Typeface sansBold() {
        return Typeface.create("sans-serif", Typeface.BOLD);
    }

    static Colors colors(Context c) {
        return c instanceof MainActivity main ? main.palette() : new Colors(c);
    }

    static GradientDrawable shape(Context c, int fill, float radiusDp) {
        return shapeRadii(c, fill, radiusDp, radiusDp);
    }

    static GradientDrawable shapeRadii(Context c, int fill, float topDp, float bottomDp) {
        Colors colors = colors(c);
        return colors.shapeFor(c, fill, topDp, bottomDp);
    }

    static GradientDrawable outlined(Context c, int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable gd = shape(c, fill, radiusDp);
        gd.setStroke(Math.max(1, dp(c, strokeDp)), strokeColor);
        return gd;
    }

    static RippleDrawable ripple(Context c, int fill, float radiusDp, int rippleColor) {
        GradientDrawable base = shape(c, fill, radiusDp);
        GradientDrawable mask = shape(c, Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask);
    }

    static RippleDrawable rippleRadii(Context c, int fill, float topDp, float bottomDp, int rippleColor) {
        GradientDrawable base = shapeRadii(c, fill, topDp, bottomDp);
        GradientDrawable mask = shapeRadii(c, Color.WHITE, topDp, bottomDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask);
    }

    static RippleDrawable rippleOutlined(Context c, int fill, float radiusDp, int strokeColor, float strokeDp, int rippleColor) {
        GradientDrawable base = outlined(c, fill, radiusDp, strokeColor, strokeDp);
        GradientDrawable mask = shape(c, Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask);
    }

    static final class JellyInterpolator implements android.view.animation.Interpolator {
        private final float damping;
        private final float freq;
        JellyInterpolator(float damping, float freq) {
            this.damping = damping;
            this.freq = freq;
        }
        @Override
        public float getInterpolation(float t) {
            if (t <= 0f) return 0f;
            if (t >= 1f) return 1f;
            return (float) (1.0 - Math.exp(-damping * t) * Math.cos(freq * t));
        }
    }

    static boolean motionReduced(Context c) {
        try {
            return android.provider.Settings.Global.getFloat(
                    c.getContentResolver(), android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) <= 0.01f;
        } catch (Exception e) {
            return false;
        }
    }

    /** Squash-and-stretch jelly spring feedback on press/release (composite scaleX/scaleY only). */
    static void attachExpressivePress(View v) {
        boolean glass = colors(v.getContext()).glass;
        final JellyInterpolator jelly = new JellyInterpolator(5.2f, 11.5f);
        v.setOnTouchListener((view, e) -> {
            if (motionReduced(view.getContext())) return false;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                view.animate().cancel();
                view.animate()
                        .scaleX(glass ? .975f : 1.045f)
                        .scaleY(glass ? .965f : 0.89f)
                        .setDuration(75)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator(2f))
                        .start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                view.animate().cancel();
                view.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(420)
                        .setInterpolator(jelly)
                        .start();
            }
            return false;
        });
    }

    /** One-shot jelly pop (e.g., tab pill, mode switch, icon tap). Never starts from scale(0). */
    static void jellyPop(View v, float startScaleX, float startScaleY, long durationMs) {
        if (motionReduced(v.getContext())) return;
        v.animate().cancel();
        v.setScaleX(startScaleX);
        v.setScaleY(startScaleY);
        v.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(durationMs)
                .setInterpolator(new JellyInterpolator(4.8f, 11.0f))
                .start();
    }

    /** Subtle playful hop (e.g., active navigation icon). */
    static void jellyHop(View v, float offsetDp) {
        if (motionReduced(v.getContext())) return;
        v.animate().cancel();
        v.setTranslationY(-dp(v.getContext(), offsetDp));
        v.animate()
                .translationY(0f)
                .setDuration(380)
                .setInterpolator(new JellyInterpolator(4.5f, 12.0f))
                .start();
    }

    /** Smooth entrance for tabs / staggered cards (scale >= 0.94 + opacity). */
    static void jellyEnter(View v, long delayMs, float translateDp) {
        v.animate().cancel();
        if (motionReduced(v.getContext())) {
            v.setAlpha(1f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setTranslationY(0f);
            return;
        }
        v.setAlpha(0f);
        v.setScaleX(0.94f);
        v.setScaleY(0.94f);
        v.setTranslationY(dp(v.getContext(), translateDp));
        v.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setStartDelay(delayMs)
                .setDuration(340)
                .setInterpolator(new JellyInterpolator(5.5f, 10.5f))
                .start();
    }

    /** Crisp jiggly swap between two sibling views (e.g., 123 Numpad <-> circular D-Pad). */
    static void jellySwap(View out, View in, float slideDir) {
        if (out == in) return;
        out.animate().cancel();
        in.animate().cancel();
        if (motionReduced(in.getContext())) {
            out.setVisibility(View.GONE);
            out.setAlpha(1f); out.setScaleX(1f); out.setScaleY(1f); out.setTranslationX(0f);
            in.setVisibility(View.VISIBLE);
            in.setAlpha(1f); in.setScaleX(1f); in.setScaleY(1f); in.setTranslationX(0f);
            return;
        }
        float dx = dp(in.getContext(), 18f) * slideDir;
        out.animate()
                .alpha(0f)
                .scaleX(0.92f)
                .scaleY(0.92f)
                .translationX(-dx * 0.6f)
                .setDuration(120)
                .withEndAction(() -> {
                    out.setVisibility(View.GONE);
                    out.setAlpha(1f);
                    out.setScaleX(1f);
                    out.setScaleY(1f);
                    out.setTranslationX(0f);
                })
                .start();

        in.setVisibility(View.VISIBLE);
        in.setAlpha(0f);
        in.setScaleX(0.91f);
        in.setScaleY(0.91f);
        in.setTranslationX(dx);
        in.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationX(0f)
                .setStartDelay(55)
                .setDuration(380)
                .setInterpolator(new JellyInterpolator(4.7f, 11.2f))
                .start();
    }

    @SuppressWarnings("deprecation")
    static void haptic(Context c, boolean enabled, boolean strong) {
        if (!enabled) return;
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 29) {
                v.vibrate(VibrationEffect.createPredefined(
                        strong ? VibrationEffect.EFFECT_CLICK : VibrationEffect.EFFECT_TICK));
            } else {
                v.vibrate(strong ? 18 : 8);
            }
        } catch (Exception ignored) {
        }
    }

    static boolean isHdmi3(String label) {
        if (label == null) return false;
        String n = label.toLowerCase(java.util.Locale.US).replace(" ", "");
        return n.equals("hdmi3") || n.contains("cctv") || n.contains("nvr");
    }

    static String formatInputLabel(String raw) {
        return isHdmi3(raw) ? "CCTV Viewer (NVR)" : raw;
    }

    /** Crisp Material-style vector icons rendered natively. */
    static final class IconView extends View {
        static final String BACK = "back";
        static final String HOME = "home";
        static final String MENU = "menu";
        static final String REW = "rew";
        static final String PREV = "prev";
        static final String PLAY = "play";
        static final String PAUSE = "pause";
        static final String PLAYPAUSE = "playpause";
        static final String NEXT = "next";
        static final String FWD = "fwd";
        static final String VOLDOWN = "voldown";
        static final String MUTE = "mute";
        static final String VOLUP = "volup";
        static final String SPEAKER = "speaker";
        static final String SUN = "sun";
        static final String DEL = "del";
        static final String REMOTE = "remote";
        static final String APPS = "apps";
        static final String PHOTOS = "photos";
        static final String MORE = "more";
        static final String REFRESH = "refresh";
        static final String CCTV = "cctv";
        static final String MIC = "mic";
        static final String KEYBOARD = "keyboard";
        static final String CLOSE = "close";
        static final String SEND = "send";
        static final String STAR = "star";
        static final String STAR_FILLED = "star_filled";
        static final String LIST = "list";
        static final String POWER = "power";
        static final String HDMI = "hdmi";
        static final String GAME = "game";
        static final String BOX = "box";
        static final String PC = "pc";

        void setIconAndTint(String newIcon, int color) {
            stroke.setColor(color);
            fill.setColor(color);
            this.icon = newIcon;
            invalidate();
        }

        private String icon;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconView(Context c, String icon, int tint) {
            super(c);
            this.icon = icon;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setColor(tint);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(tint);
        }

        void setTint(int color) {
            stroke.setColor(color);
            fill.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas cv) {
            float s = Math.min(getWidth(), getHeight());
            if (s <= 0) return;
            float ox = (getWidth() - s) / 2f;
            float oy = (getHeight() - s) / 2f;
            cv.save();
            cv.translate(ox, oy);
            float u = s / 24f;
            stroke.setStrokeWidth(Math.max(1.8f, 1.9f * u));
            Path p = new Path();
            switch (icon) {
                case BACK:
                    p.moveTo(15 * u, 5.5f * u);
                    p.lineTo(8.5f * u, 12 * u);
                    p.lineTo(15 * u, 18.5f * u);
                    cv.drawPath(p, stroke);
                    break;
                case HOME:
                    p.moveTo(3.5f * u, 11 * u);
                    p.lineTo(12 * u, 3.8f * u);
                    p.lineTo(20.5f * u, 11 * u);
                    p.moveTo(6 * u, 9.5f * u);
                    p.lineTo(6 * u, 19.5f * u);
                    p.lineTo(18 * u, 19.5f * u);
                    p.lineTo(18 * u, 9.5f * u);
                    cv.drawPath(p, stroke);
                    break;
                case MENU:
                    cv.drawLine(4.5f * u, 7 * u, 19.5f * u, 7 * u, stroke);
                    cv.drawLine(4.5f * u, 12 * u, 19.5f * u, 12 * u, stroke);
                    cv.drawLine(4.5f * u, 17 * u, 19.5f * u, 17 * u, stroke);
                    break;
                case PREV:
                    cv.drawRoundRect(new RectF(5.2f * u, 6 * u, 7.6f * u, 18 * u), 0.9f * u, 0.9f * u, fill);
                    p.moveTo(18.5f * u, 6 * u);
                    p.lineTo(9.2f * u, 12 * u);
                    p.lineTo(18.5f * u, 18 * u);
                    p.close();
                    cv.drawPath(p, fill);
                    break;
                case NEXT:
                    p.moveTo(5.5f * u, 6 * u);
                    p.lineTo(14.8f * u, 12 * u);
                    p.lineTo(5.5f * u, 18 * u);
                    p.close();
                    cv.drawPath(p, fill);
                    cv.drawRoundRect(new RectF(16.4f * u, 6 * u, 18.8f * u, 18 * u), 0.9f * u, 0.9f * u, fill);
                    break;
                case PLAY:
                    p.moveTo(7 * u, 5.2f * u);
                    p.lineTo(19 * u, 12 * u);
                    p.lineTo(7 * u, 18.8f * u);
                    p.close();
                    cv.drawPath(p, fill);
                    break;
                case PAUSE:
                    cv.drawRoundRect(new RectF(6.5f * u, 5.5f * u, 10.2f * u, 18.5f * u), 1.3f * u, 1.3f * u, fill);
                    cv.drawRoundRect(new RectF(13.8f * u, 5.5f * u, 17.5f * u, 18.5f * u), 1.3f * u, 1.3f * u, fill);
                    break;
                case PLAYPAUSE:
                    p.moveTo(4.5f * u, 6 * u);
                    p.lineTo(12.2f * u, 12 * u);
                    p.lineTo(4.5f * u, 18 * u);
                    p.close();
                    cv.drawPath(p, fill);
                    cv.drawRoundRect(new RectF(14.5f * u, 6 * u, 17 * u, 18 * u), u, u, fill);
                    cv.drawRoundRect(new RectF(18.6f * u, 6 * u, 21.1f * u, 18 * u), u, u, fill);
                    break;
                case REW:
                    p.moveTo(12 * u, 6.5f * u);
                    p.lineTo(4 * u, 12 * u);
                    p.lineTo(12 * u, 17.5f * u);
                    p.close();
                    p.moveTo(20 * u, 6.5f * u);
                    p.lineTo(12 * u, 12 * u);
                    p.lineTo(20 * u, 17.5f * u);
                    p.close();
                    cv.drawPath(p, fill);
                    break;
                case FWD:
                    p.moveTo(4 * u, 6.5f * u);
                    p.lineTo(12 * u, 12 * u);
                    p.lineTo(4 * u, 17.5f * u);
                    p.close();
                    p.moveTo(12 * u, 6.5f * u);
                    p.lineTo(20 * u, 12 * u);
                    p.lineTo(12 * u, 17.5f * u);
                    p.close();
                    cv.drawPath(p, fill);
                    break;
                case VOLDOWN:
                    drawSpeaker(cv, p, u);
                    cv.drawLine(16.2f * u, 12 * u, 20.4f * u, 12 * u, stroke);
                    break;
                case VOLUP:
                    drawSpeaker(cv, p, u);
                    cv.drawLine(16.2f * u, 12 * u, 20.6f * u, 12 * u, stroke);
                    cv.drawLine(18.4f * u, 9.8f * u, 18.4f * u, 14.2f * u, stroke);
                    break;
                case SPEAKER:
                    cv.save();
                    cv.translate(3.6f * u, 0f);
                    drawSpeaker(cv, p, u);
                    cv.restore();
                    break;
                case MUTE:
                    drawSpeaker(cv, p, u);
                    cv.drawLine(16.2f * u, 9.5f * u, 20.6f * u, 14.5f * u, stroke);
                    cv.drawLine(20.6f * u, 9.5f * u, 16.2f * u, 14.5f * u, stroke);
                    break;
                case SUN:
                    cv.drawCircle(12 * u, 12 * u, 4 * u, stroke);
                    for (int i = 0; i < 8; i++) {
                        double ang = i * (Math.PI / 4.0);
                        float c = (float) Math.cos(ang);
                        float sn = (float) Math.sin(ang);
                        cv.drawLine((12 + 7 * c) * u, (12 + 7 * sn) * u,
                                (12 + 10 * c) * u, (12 + 10 * sn) * u, stroke);
                    }
                    break;
                case DEL:
                    p.moveTo(21 * u, 6 * u);
                    p.lineTo(9 * u, 6 * u);
                    p.lineTo(3.5f * u, 12 * u);
                    p.lineTo(9 * u, 18 * u);
                    p.lineTo(21 * u, 18 * u);
                    p.close();
                    cv.drawPath(p, stroke);
                    cv.drawLine(12 * u, 9.5f * u, 17 * u, 14.5f * u, stroke);
                    cv.drawLine(17 * u, 9.5f * u, 12 * u, 14.5f * u, stroke);
                    break;
                case REMOTE:
                    cv.drawRoundRect(new RectF(6.5f * u, 2.5f * u, 17.5f * u, 21.5f * u), 3.6f * u, 3.6f * u, stroke);
                    cv.drawCircle(12 * u, 8.6f * u, 2.5f * u, stroke);
                    cv.drawLine(9.8f * u, 15 * u, 14.2f * u, 15 * u, stroke);
                    cv.drawLine(9.8f * u, 18 * u, 14.2f * u, 18 * u, stroke);
                    break;
                case APPS:
                    float r = 2 * u;
                    cv.drawRoundRect(new RectF(3.5f * u, 3.5f * u, 10.5f * u, 10.5f * u), r, r, stroke);
                    cv.drawRoundRect(new RectF(13.5f * u, 3.5f * u, 20.5f * u, 10.5f * u), r, r, stroke);
                    cv.drawRoundRect(new RectF(3.5f * u, 13.5f * u, 10.5f * u, 20.5f * u), r, r, stroke);
                    cv.drawRoundRect(new RectF(13.5f * u, 13.5f * u, 20.5f * u, 20.5f * u), r, r, stroke);
                    break;
                case PHOTOS:
                    cv.drawRoundRect(new RectF(3 * u, 5 * u, 21 * u, 19 * u), 2.8f * u, 2.8f * u, stroke);
                    p.moveTo(3.5f * u, 15.8f * u);
                    p.lineTo(8.5f * u, 11 * u);
                    p.lineTo(12.8f * u, 14.8f * u);
                    p.lineTo(15.6f * u, 12.2f * u);
                    p.lineTo(20.5f * u, 16.5f * u);
                    cv.drawPath(p, stroke);
                    cv.drawCircle(15.8f * u, 9.2f * u, 1.3f * u, fill);
                    break;
                case MORE:
                    cv.drawCircle(6 * u, 12 * u, 1.7f * u, fill);
                    cv.drawCircle(12 * u, 12 * u, 1.7f * u, fill);
                    cv.drawCircle(18 * u, 12 * u, 1.7f * u, fill);
                    break;
                case REFRESH:
                    cv.drawArc(new RectF(4.5f * u, 4.5f * u, 19.5f * u, 19.5f * u), 35, 290, false, stroke);
                    p.moveTo(15.5f * u, 3.8f * u);
                    p.lineTo(19.5f * u, 5.2f * u);
                    p.lineTo(17.5f * u, 9 * u);
                    cv.drawPath(p, stroke);
                    break;
                case CCTV:
                    cv.drawRoundRect(new RectF(2.5f * u, 6.5f * u, 15.5f * u, 17.5f * u), 2.4f * u, 2.4f * u, stroke);
                    p.moveTo(15.5f * u, 10 * u);
                    p.lineTo(21.2f * u, 7.2f * u);
                    p.lineTo(21.2f * u, 16.8f * u);
                    p.lineTo(15.5f * u, 14 * u);
                    cv.drawPath(p, stroke);
                    break;
                case MIC:
                    cv.drawRoundRect(new RectF(9 * u, 3 * u, 15 * u, 13 * u), 3 * u, 3 * u, stroke);
                    cv.drawArc(new RectF(5.5f * u, 8 * u, 18.5f * u, 17.5f * u), 0, 180, false, stroke);
                    cv.drawLine(12 * u, 17.5f * u, 12 * u, 21 * u, stroke);
                    cv.drawLine(8.8f * u, 21 * u, 15.2f * u, 21 * u, stroke);
                    break;
                case KEYBOARD:
                    cv.drawRoundRect(new RectF(2.5f * u, 6 * u, 21.5f * u, 18 * u), 2.2f * u, 2.2f * u, stroke);
                    cv.drawCircle(6.8f * u, 10 * u, 0.9f * u, fill);
                    cv.drawCircle(10.3f * u, 10 * u, 0.9f * u, fill);
                    cv.drawCircle(13.7f * u, 10 * u, 0.9f * u, fill);
                    cv.drawCircle(17.2f * u, 10 * u, 0.9f * u, fill);
                    cv.drawLine(7.5f * u, 14.3f * u, 16.5f * u, 14.3f * u, stroke);
                    break;
                case CLOSE:
                    cv.drawLine(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u, stroke);
                    cv.drawLine(17.5f * u, 6.5f * u, 6.5f * u, 17.5f * u, stroke);
                    break;
                case SEND:
                    p.moveTo(4 * u, 12 * u);
                    p.lineTo(19.5f * u, 12 * u);
                    p.moveTo(13.5f * u, 6.2f * u);
                    p.lineTo(19.8f * u, 12 * u);
                    p.lineTo(13.5f * u, 17.8f * u);
                    cv.drawPath(p, stroke);
                    break;
                case STAR:
                case STAR_FILLED:
                    for (int i = 0; i < 10; i++) {
                        double ang = Math.toRadians(-90 + i * 36);
                        float rad = (i % 2 == 0) ? 9.2f * u : 4.2f * u;
                        float sx = 12 * u + (float) (Math.cos(ang) * rad);
                        float sy = 12.2f * u + (float) (Math.sin(ang) * rad);
                        if (i == 0) p.moveTo(sx, sy);
                        else p.lineTo(sx, sy);
                    }
                    p.close();
                    cv.drawPath(p, STAR_FILLED.equals(icon) ? fill : stroke);
                    break;
                case LIST:
                    cv.drawLine(8 * u, 7 * u, 20 * u, 7 * u, stroke);
                    cv.drawLine(8 * u, 12 * u, 20 * u, 12 * u, stroke);
                    cv.drawLine(8 * u, 17 * u, 20 * u, 17 * u, stroke);
                    cv.drawCircle(4.4f * u, 7 * u, 1.1f * u, fill);
                    cv.drawCircle(4.4f * u, 12 * u, 1.1f * u, fill);
                    cv.drawCircle(4.4f * u, 17 * u, 1.1f * u, fill);
                    break;
                case POWER:
                    cv.drawArc(new RectF(5f * u, 5.5f * u, 19f * u, 19.5f * u), -50f, 280f, false, stroke);
                    cv.drawLine(12 * u, 3.8f * u, 12 * u, 11.2f * u, stroke);
                    break;
                case HDMI:
                    p.moveTo(4 * u, 7.5f * u);
                    p.lineTo(20 * u, 7.5f * u);
                    p.lineTo(20 * u, 13.5f * u);
                    p.lineTo(17.2f * u, 16.8f * u);
                    p.lineTo(6.8f * u, 16.8f * u);
                    p.lineTo(4 * u, 13.5f * u);
                    p.close();
                    cv.drawPath(p, stroke);
                    cv.drawLine(8 * u, 12 * u, 16 * u, 12 * u, stroke);
                    break;
                case GAME:
                    cv.drawRoundRect(new RectF(3.2f * u, 6.8f * u, 20.8f * u, 17.5f * u), 5f * u, 5f * u, stroke);
                    cv.drawLine(7.2f * u, 12.1f * u, 10.6f * u, 12.1f * u, stroke);
                    cv.drawLine(8.9f * u, 10.4f * u, 8.9f * u, 13.8f * u, stroke);
                    cv.drawCircle(15.2f * u, 11f * u, 1.05f * u, fill);
                    cv.drawCircle(17.3f * u, 13.1f * u, 1.05f * u, fill);
                    break;
                case BOX:
                    cv.drawRoundRect(new RectF(3.5f * u, 7.5f * u, 20.5f * u, 16.5f * u), 2.5f * u, 2.5f * u, stroke);
                    cv.drawCircle(16.6f * u, 12 * u, 1.25f * u, fill);
                    cv.drawLine(7f * u, 12 * u, 11.5f * u, 12 * u, stroke);
                    break;
                case PC:
                    cv.drawRoundRect(new RectF(3.5f * u, 4.8f * u, 20.5f * u, 15.6f * u), 2f * u, 2f * u, stroke);
                    cv.drawLine(12 * u, 15.6f * u, 12 * u, 19.2f * u, stroke);
                    cv.drawLine(8.2f * u, 19.2f * u, 15.8f * u, 19.2f * u, stroke);
                    break;
            }
            cv.restore();
        }

        private void drawSpeaker(Canvas cv, Path p, float u) {
            p.moveTo(4 * u, 9.5f * u);
            p.lineTo(7.8f * u, 9.5f * u);
            p.lineTo(12.8f * u, 5.5f * u);
            p.lineTo(12.8f * u, 18.5f * u);
            p.lineTo(7.8f * u, 14.5f * u);
            p.lineTo(4 * u, 14.5f * u);
            p.close();
            cv.drawPath(p, stroke);
        }
    }

    /** Crisp vector canvas view matching docs/logo.svg (zero bitmap bloat, zero onDraw allocations). */
    static final class RoxLogoView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bezelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint lineCutPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ledPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF outer = new RectF();
        private final RectF bezel = new RectF();

        RoxLogoView(Context c) {
            super(c);
            Colors palette = colors(c);
            bgPaint.setColor(palette.onSurface);
            bezelPaint.setStyle(Paint.Style.STROKE);
            bezelPaint.setColor(palette.surface);
            fgPaint.setColor(palette.surface);
            cutPaint.setColor(palette.onSurface);
            cutPaint.setStyle(Paint.Style.FILL);
            lineCutPaint.setColor(palette.onSurface);
            lineCutPaint.setStyle(Paint.Style.STROKE);
            lineCutPaint.setStrokeCap(Paint.Cap.ROUND);
            ledPaint.setColor(palette.errorContainer);
        }

        @Override
        protected void onDraw(Canvas cv) {
            float s = Math.min(getWidth(), getHeight());
            if (s <= 0) return;
            float ox = (getWidth() - s) / 2f;
            float oy = (getHeight() - s) / 2f;
            float u = s / 512f;

            outer.set(ox, oy, ox + s, oy + s);
            cv.drawRoundRect(outer, 112f * u, 112f * u, bgPaint);

            bezelPaint.setStrokeWidth(24f * u);
            bezel.set(ox + 96f * u, oy + 96f * u, ox + 416f * u, oy + 416f * u);
            cv.drawRoundRect(bezel, 68f * u, 68f * u, bezelPaint);

            float cx = ox + 256f * u, cy = oy + 256f * u;
            cv.drawCircle(cx, cy, 102f * u, fgPaint);
            cv.drawCircle(cx, cy, 56f * u, cutPaint);

            lineCutPaint.setStrokeWidth(14f * u);
            cv.drawLine(ox + 176f * u, oy + 176f * u, ox + 336f * u, oy + 336f * u, lineCutPaint);
            cv.drawLine(ox + 336f * u, oy + 176f * u, ox + 176f * u, oy + 336f * u, lineCutPaint);

            cv.drawCircle(cx, cy, 39f * u, fgPaint);
            cv.drawCircle(ox + 354f * u, oy + 158f * u, 19f * u, ledPaint);
        }
    }
}
