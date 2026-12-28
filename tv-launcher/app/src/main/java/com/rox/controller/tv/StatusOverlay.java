package com.rox.controller.tv;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight, non-focusable, zero-blur TV status overlays for setup progress and active AI turns.
 * Uses FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN so it never steals focus
 * from or blocks ADB debugging or Play Protect dialogs.
 */
final class StatusOverlay {
    static final String MODE_SETUP = "setup";
    static final String MODE_AI = "ai";
    static final String MODE_CLEAR = "clear";

    private static final long SETUP_WATCHDOG_MS = 45_000L;
    private static final long AI_WATCHDOG_MS = 6_000L;

    static final class Spec {
        final String mode;
        final String title;
        final String detail;
        final int pct; // 0..100, or -1 to hide bar
        final String text;

        Spec(String mode, String title, String detail, int pct, String text) {
            this.mode = mode;
            this.title = title;
            this.detail = detail;
            this.pct = pct;
            this.text = text;
        }
    }

    private final Context c;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable watchdog = this::clearOnMain;

    private View root;
    private String activeMode = "";
    private TextView setupTitle;
    private TextView setupDetail;
    private ProgressBar setupBar;
    private TextView aiPillText;

    StatusOverlay(Context c) {
        this.c = c.getApplicationContext();
        this.wm = (WindowManager) this.c.getSystemService(Context.WINDOW_SERVICE);
    }

    static boolean canShow(Context c) {
        return c != null && Settings.canDrawOverlays(c);
    }

    boolean show(final Spec spec) {
        if (spec == null || MODE_CLEAR.equals(spec.mode)) {
            clear();
            return false;
        }
        if (wm == null || !canShow(c)) {
            return false;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return showOnMain(spec);
        }
        final AtomicBoolean shown = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        main.post(() -> {
            try {
                shown.set(showOnMain(spec));
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return shown.get();
    }

    void clear() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearOnMain();
        } else {
            main.post(this::clearOnMain);
        }
    }

    private boolean showOnMain(Spec spec) {
        main.removeCallbacks(watchdog);
        if (!canShow(c)) {
            clearOnMain();
            return false;
        }
        try {
            if (MODE_SETUP.equals(spec.mode)) {
                BrightnessEngine.get(c).setBlocker(BrightnessEngine.Blocker.STATUS, true);
                if (!MODE_SETUP.equals(activeMode) || root == null) {
                    clearOnMain();
                    BrightnessEngine.get(c).setBlocker(BrightnessEngine.Blocker.STATUS, true);
                    attachSetupView();
                }
                setupTitle.setText(spec.title.isEmpty() ? "Rox Setup" : spec.title);
                if (spec.detail.isEmpty()) {
                    setupDetail.setVisibility(View.GONE);
                } else {
                    setupDetail.setText(spec.detail);
                    setupDetail.setVisibility(View.VISIBLE);
                }
                if (spec.pct >= 0) {
                    setupBar.setProgress(Math.max(0, Math.min(100, spec.pct)));
                    setupBar.setVisibility(View.VISIBLE);
                } else {
                    setupBar.setVisibility(View.GONE);
                }
                main.postDelayed(watchdog, SETUP_WATCHDOG_MS);
                return true;
            }
            if (MODE_AI.equals(spec.mode)) {
                BrightnessEngine.get(c).setBlocker(BrightnessEngine.Blocker.STATUS, true);
                if (!MODE_AI.equals(activeMode) || root == null) {
                    clearOnMain();
                    BrightnessEngine.get(c).setBlocker(BrightnessEngine.Blocker.STATUS, true);
                    attachAiPill();
                }
                String label = spec.text.isEmpty() ? "Thinking…" : spec.text;
                aiPillText.setText("✦ Rox AI · " + label);
                main.postDelayed(watchdog, AI_WATCHDOG_MS);
                return true;
            }
        } catch (Throwable ignored) {
            clearOnMain();
            return false;
        }
        return false;
    }

    private void attachSetupView() {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6141418);
        bg.setCornerRadius(Ui.dp(c, 16));
        bg.setStroke(Math.max(1, Ui.dp(c, 1)), 0x2EFFFFFF);
        card.setBackground(bg);
        int hp = Ui.dp(c, 18);
        int vp = Ui.dp(c, 14);
        card.setPadding(hp, vp, hp, vp);

        setupTitle = new TextView(c);
        setupTitle.setTextColor(Color.WHITE);
        setupTitle.setTextSize(16);
        setupTitle.setTypeface(null, Typeface.BOLD);
        setupTitle.setSingleLine(true);
        setupTitle.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(setupTitle);

        setupDetail = new TextView(c);
        setupDetail.setTextColor(0xCCD4D4DC);
        setupDetail.setTextSize(12.5f);
        setupDetail.setSingleLine(true);
        setupDetail.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = Ui.dp(c, 3);
        card.addView(setupDetail, dlp);

        setupBar = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        setupBar.setMax(100);
        setupBar.setProgressTintList(ColorStateList.valueOf(0xFF7C9EFF));
        setupBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x38FFFFFF));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 6));
        blp.topMargin = Ui.dp(c, 10);
        card.addView(setupBar, blp);

        WindowManager.LayoutParams lp = baseParams(Ui.dp(c, 420), WindowManager.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = Ui.dp(c, 48);

        wm.addView(card, lp);
        root = card;
        activeMode = MODE_SETUP;
    }

    private void attachAiPill() {
        LinearLayout pill = new LinearLayout(c);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE61C1C1E);
        bg.setCornerRadius(Ui.dp(c, 999));
        bg.setStroke(Math.max(1, Ui.dp(c, 1)), 0x2EFFFFFF);
        pill.setBackground(bg);
        pill.setPadding(Ui.dp(c, 14), Ui.dp(c, 8), Ui.dp(c, 14), Ui.dp(c, 8));

        aiPillText = new TextView(c);
        aiPillText.setTextColor(Color.WHITE);
        aiPillText.setTextSize(13);
        aiPillText.setTypeface(null, Typeface.BOLD);
        aiPillText.setSingleLine(true);
        aiPillText.setMaxWidth(Ui.dp(c, 320));
        aiPillText.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(aiPillText);

        WindowManager.LayoutParams lp = baseParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.x = Ui.dp(c, 28);
        lp.y = Ui.dp(c, 24);

        wm.addView(pill, lp);
        root = pill;
        activeMode = MODE_AI;
    }

    private static WindowManager.LayoutParams baseParams(int width, int height) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width,
                height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        return lp;
    }

    private void clearOnMain() {
        main.removeCallbacks(watchdog);
        if (root != null && wm != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
            }
        }
        root = null;
        setupTitle = null;
        setupDetail = null;
        setupBar = null;
        aiPillText = null;
        activeMode = "";
        BrightnessEngine.get(c).setBlocker(BrightnessEngine.Blocker.STATUS, false);
    }
}
