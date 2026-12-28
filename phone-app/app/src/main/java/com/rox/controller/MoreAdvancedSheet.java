package com.rox.controller;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Focused secondary bottom sheets for the zero-scroll More tab:
 * - Advanced sheet (Bloatware Scanner, Learned Voice Shortcuts, Update TV Launcher & tvd,
 *   Undo / Rollback Setup, TV Health & Quick Fixes, About & Open Source, and opt-in diagnostics)
 * - Setup & Pairing sheet (Setup Wizard, Change IP, Find TV, Quick HDMI, Simple Mode, Haptics, Unpair)
 * - Reusable hosted-view sheet (AI Voice Assistant settings & TV Health & Quick Fixes)
 */
final class MoreAdvancedSheet {

    interface AdvancedCallbacks {
        int learnedCount();
        boolean hasRollback();
        boolean tvUpdateAvailable();
        String tvUpdateLabel();
        void openBloatScanner();
        void openLearnedShortcuts();
        void openTvUpdater();
        void openUndo();
        void openHealth();
        void openAbout();
        void receiveFiles(boolean start);
        void watchdog(Boolean desired, java.util.function.Consumer<WatchdogUiState> done);
    }

    interface SetupPairingCallbacks {
        String connectionSummary();
        String quickHdmiSummary();
        boolean simpleMode();
        boolean hapticsEnabled();
        void openSetupWizard();
        void changeIp();
        void findTv();
        void editQuickHdmi();
        void toggleSimpleMode(boolean on);
        void toggleHaptics(boolean on);
        void unpair();
    }

    private MoreAdvancedSheet() {}

    static void showAdvanced(MainActivity activity, UiKit.Colors colors, PhoneDiagnostics diagnostics, AdvancedCallbacks cb) {
        if (activity == null || activity.isFinishing() || cb == null) return;
        bindAdvanced(activity, newSheetDialog(activity), colors, diagnostics, cb);
    }

    private static void bindAdvanced(MainActivity activity, Dialog d, UiKit.Colors colors,
                                     PhoneDiagnostics diagnostics, AdvancedCallbacks cb) {
        LinearLayout root = sheetRoot(activity, colors, "Advanced", null, d);
        Runnable refresh = () -> bindAdvanced(activity, d, activity.palette(), diagnostics, cb);
        ScrollView sv = new ScrollView(activity) {
            @Override protected void onConfigurationChanged(android.content.res.Configuration config) {
                super.onConfigurationChanged(config);
                post(() -> {
                    if (isAttachedToWindow() && activity.palette() != colors) refresh.run();
                });
            }
        };
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        LinearLayout appearance = new LinearLayout(activity);
        appearance.setOrientation(LinearLayout.VERTICAL);
        appearance.setBackground(UiKit.shape(activity, colors.surfaceLow, 22));
        int pad = dp(activity, 14);
        appearance.setPadding(pad, pad, pad, pad);
        TextView heading = new TextView(activity);
        heading.setText("Appearance");
        heading.setTextSize(16);
        heading.setTypeface(UiKit.sansBold());
        heading.setTextColor(colors.onSurface);
        appearance.addView(heading);
        appearance.addView(AppearanceControls.create(activity, refresh));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(activity, 10), 0, dp(activity, 12));
        list.addView(appearance, lp);

        addRow(activity, colors, list, "Receive Files on TV", "LocalSend · Approve each transfer on the TV",
                "Open", colors.primaryContainer, colors.onPrimaryContainer, 18, 6, () -> {
                    d.dismiss();
                    RoxTheme.alert(activity).setTitle("Receive Files on TV")
                            .setMessage("Start LocalSend on a trusted network. Transfers use unencrypted HTTP. Accept or decline on the TV.")
                            .setNegativeButton("Cancel", null)
                            .setNeutralButton("Stop", (dialog, which) -> cb.receiveFiles(false))
                            .setPositiveButton("Start", (dialog, which) -> cb.receiveFiles(true)).show();
                });

        bindWatchdogRow(activity, colors, list, cb, d);

        // 1. Bloatware Scanner
        addRow(activity, colors, list,
                "Bloatware Scanner",
                "AI-assisted scan · toggles default OFF · reversible Undo",
                "Scan", colors.primaryContainer, colors.onPrimaryContainer, 6, 6,
                () -> { d.dismiss(); cb.openBloatScanner(); });

        // 2. Learned Voice Shortcuts
        int n = cb.learnedCount();
        addRow(activity, colors, list,
                "Learned Voice Shortcuts",
                n == 0 ? "Auto-learns after 3 verified uses · offline"
                        : (n + " shortcut" + (n == 1 ? "" : "s") + " saved locally · offline"),
                "Manage", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> { d.dismiss(); cb.openLearnedShortcuts(); });

        // 3. Update TV Launcher & tvd (conditional update-available highlight)
        boolean upd = cb.tvUpdateAvailable();
        String updSub = upd ? cb.tvUpdateLabel() : "TV launcher & daemon are up to date";
        addRow(activity, colors, list,
                upd ? "Update TV Launcher & tvd  •" : "Update TV Launcher & tvd",
                updSub,
                upd ? "Update" : "Check",
                upd ? colors.primary : colors.surfaceHigh,
                upd ? colors.onPrimary : colors.onSurface,
                6, 6,
                () -> { d.dismiss(); cb.openTvUpdater(); });

        // 4. Undo / Rollback Setup
        boolean hasUndo = cb.hasRollback();
        addRow(activity, colors, list,
                "Undo / Rollback Setup",
                hasUndo ? "Restore launcher, animations, DNS & disabled apps"
                        : "No rollback snapshot saved yet",
                hasUndo ? "Undo" : "None",
                hasUndo ? colors.errorContainer : colors.surfaceHigh,
                hasUndo ? colors.error : colors.onSurfaceMuted,
                6, 6,
                () -> { d.dismiss(); cb.openUndo(); });

        // 5. TV Health & Quick Fixes
        addRow(activity, colors, list,
                "TV Health & Quick Fixes",
                "RAM, storage, running apps, clear caches & reboot",
                "Open", colors.secondaryContainer, colors.onSecondaryContainer, 6, 6,
                () -> { d.dismiss(); cb.openHealth(); });

        // 6. About & Open Source
        addRow(activity, colors, list,
                "About & Open Source",
                "MIT license · Rox Controller v" + BuildConfig.VERSION_NAME,
                "Open", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> { d.dismiss(); cb.openAbout(); });

        addRow(activity, colors, list, "Export TV Config", "Preview a redacted settings summary",
                "Preview", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> { d.dismiss(); diagnostics.exportConfig(); });
        addRow(activity, colors, list, "Report a Bug", "Review logs and an optional screenshot",
                "Preview", colors.surfaceHigh, colors.onSurface, 6, diagnostics.shakeAvailable() ? 6 : 18,
                () -> { d.dismiss(); diagnostics.reportBug(); });
        if (diagnostics.shakeAvailable()) {
            addSwitchRow(activity, colors, list, "Shake to Report Bug",
                    "Opens a preview only while Rox is in use",
                    diagnostics.shakeEnabled(), 6, 18, diagnostics::setShakeEnabled);
        }

        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        presentSheet(activity, d, root, 0.85f);
    }

    private static void bindWatchdogRow(MainActivity activity, UiKit.Colors colors,
                                        LinearLayout list, AdvancedCallbacks cb, Dialog d) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 48));
        row.setBackground(UiKit.shapeRadii(activity, colors.surfaceLow, 6, 6));
        row.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 12), dp(activity, 10));

        LinearLayout txt = new LinearLayout(activity);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText("Keep Rox as Home");
        title.setTextColor(colors.onSurface);
        title.setTextSize(14.5f);
        title.setTypeface(UiKit.sansMedium());
        txt.addView(title);

        TextView badge = new TextView(activity);
        badge.setTextSize(11.5f);
        badge.setTypeface(UiKit.sansMedium());
        badge.setTextColor(colors.onSurfaceVariant);
        txt.addView(badge);

        TextView detail = new TextView(activity);
        detail.setTextSize(11f);
        detail.setTextColor(colors.onSurfaceMuted);
        detail.setSingleLine(false);
        txt.addView(detail);
        row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(activity);
        RoxTheme.styleSwitch(sw);
        sw.setContentDescription("Keep Rox as Home");
        sw.setMinWidth(dp(activity, 48));
        sw.setMinHeight(dp(activity, 48));
        row.addView(sw);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 2);
        list.addView(row, lp);

        final int[] gen = {0};
        final Runnable[] periodic = new Runnable[1];
        final android.widget.CompoundButton.OnCheckedChangeListener[] listenerRef = new android.widget.CompoundButton.OnCheckedChangeListener[1];

        java.util.function.Consumer<WatchdogUiState> render = st -> {
            if (st == null || !d.isShowing() || activity.isFinishing()) return;
            sw.setOnCheckedChangeListener(null);
            sw.setChecked(st.checked);
            sw.setEnabled(st.canChange);
            row.setEnabled(st.canChange);
            badge.setText(st.badge);
            detail.setText(st.detail);
            row.setContentDescription("Keep Rox as Home. " + st.badge + ". " + st.detail);
            sw.setOnCheckedChangeListener(listenerRef[0]);
        };

        listenerRef[0] = (btn, checked) -> {
            int myGen = ++gen[0];
            sw.setEnabled(false);
            row.setEnabled(false);
            badge.setText("Updating…");
            cb.watchdog(checked, st -> {
                if (myGen == gen[0]) render.accept(st);
            });
        };

        row.setOnClickListener(v -> {
            if (sw.isEnabled()) sw.toggle();
        });

        render.accept(WatchdogUiState.loading());

        Runnable poll = () -> {
            int myGen = gen[0];
            cb.watchdog(null, st -> {
                if (myGen == gen[0]) render.accept(st);
            });
        };
        periodic[0] = new Runnable() {
            @Override public void run() {
                if (!d.isShowing() || !row.isAttachedToWindow()) return;
                poll.run();
                row.postDelayed(this, 45_000L);
            }
        };
        row.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                row.removeCallbacks(periodic[0]);
                row.postDelayed(periodic[0], 45_000L);
            }
            @Override public void onViewDetachedFromWindow(View v) {
                gen[0]++;
                row.removeCallbacks(periodic[0]);
            }
        });
        poll.run();
    }

    static void showSetupPairing(Activity activity, UiKit.Colors colors, SetupPairingCallbacks cb) {
        if (activity == null || activity.isFinishing() || cb == null) return;
        Dialog d = newSheetDialog(activity);
        LinearLayout root = sheetRoot(activity, colors, "Setup & Pairing", cb.connectionSummary(), d);

        ScrollView sv = new ScrollView(activity);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);

        addRow(activity, colors, list,
                "Setup Wizard",
                "One-tap ADB TV install, AI personalization & badges",
                "Open", colors.primaryContainer, colors.onPrimaryContainer, 18, 6,
                () -> { d.dismiss(); cb.openSetupWizard(); });

        // IP row
        LinearLayout ipCard = new LinearLayout(activity);
        ipCard.setOrientation(LinearLayout.HORIZONTAL);
        ipCard.setBackground(UiKit.shapeRadii(activity, colors.surfaceLow, 6, 6));
        ipCard.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        TextView chgBtn = pill(activity, "Change IP", colors.surfaceHigh, colors.onSurface, 13f, 10);
        chgBtn.setMinHeight(dp(activity, 48));
        chgBtn.setOnClickListener(v -> { d.dismiss(); cb.changeIp(); });
        TextView findBtn = pill(activity, "Find TV", colors.secondaryContainer, colors.onSecondaryContainer, 13f, 10);
        findBtn.setMinHeight(dp(activity, 48));
        findBtn.setOnClickListener(v -> { d.dismiss(); cb.findTv(); });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.rightMargin = dp(activity, 8);
        ipCard.addView(chgBtn, cLp);
        ipCard.addView(findBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams ipcLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ipcLp.topMargin = dp(activity, 2);
        list.addView(ipCard, ipcLp);

        addRow(activity, colors, list,
                "Quick HDMI Toggle",
                cb.quickHdmiSummary(),
                "Edit", colors.surfaceHigh, colors.onSurface, 6, 6,
                () -> { d.dismiss(); cb.editQuickHdmi(); });

        addSwitchRow(activity, colors, list,
                "Simple mode",
                "Large labeled buttons for easy daily use",
                cb.simpleMode(), 6, 6,
                cb::toggleSimpleMode);

        addSwitchRow(activity, colors, list,
                "Haptic feedback",
                "Subtle vibration on remote taps",
                cb.hapticsEnabled(), 6, 18,
                cb::toggleHaptics);

        TextView unpairBtn = pill(activity, "Unpair this phone", colors.errorContainer, colors.error, 14f, 12);
        unpairBtn.setMinHeight(dp(activity, 48));
        unpairBtn.setOnClickListener(v -> { d.dismiss(); cb.unpair(); });
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        upLp.topMargin = dp(activity, 12);
        list.addView(unpairBtn, upLp);

        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        presentSheet(activity, d, root, 0.85f);
    }

    static Dialog showHostedView(Activity activity, UiKit.Colors colors, String title, String subtitle,
                                 View content, Runnable onOpen) {
        if (activity == null || activity.isFinishing() || content == null) return null;
        if (content.getParent() instanceof ViewGroup) {
            ((ViewGroup) content.getParent()).removeView(content);
        }
        Dialog d = newSheetDialog(activity);
        d.setOnDismissListener(ignored -> {
            if (content.getParent() instanceof ViewGroup) {
                ((ViewGroup) content.getParent()).removeView(content);
            }
        });
        LinearLayout root = sheetRoot(activity, colors, title, subtitle, d);
        ScrollView sv = new ScrollView(activity);
        sv.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        presentSheet(activity, d, root, 0.88f);
        if (onOpen != null) onOpen.run();
        return d;
    }

    static LinearLayout buildCompactMoreRow(Activity activity, UiKit.Colors colors,
                                            String title, String subtitle,
                                            String badgeText, int badgeBg, int badgeFg,
                                            int topRadius, int bottomRadius,
                                            Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 48));
        row.setBackground(colors.glass
                ? UiKit.ripple(activity, colors.surfaceContainer, 22, colors.ripple)
                : UiKit.rippleRadii(activity, colors.surfaceContainer, topRadius, bottomRadius, colors.ripple));
        row.setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 14), dp(activity, 12));

        LinearLayout txt = new LinearLayout(activity);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextColor(colors.onSurface);
        t.setTextSize(15f);
        t.setTypeface(UiKit.sansMedium());
        txt.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(activity);
            s.setText(subtitle);
            s.setTextColor(colors.onSurfaceVariant);
            s.setTextSize(12f);
            s.setMaxLines(1);
            s.setEllipsize(android.text.TextUtils.TruncateAt.END);
            txt.addView(s);
        }
        row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView b = pill(activity, badgeText, badgeBg, badgeFg, 12f, 7);
            b.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));

            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bLp.leftMargin = dp(activity, 8);
            row.addView(b, bLp);
        }
        if (colors.glass) UiKit.attachExpressivePress(row);
        row.setOnClickListener(v -> { if (onClick != null) onClick.run(); });
        return row;
    }

    private static void addRow(Activity activity, UiKit.Colors colors, LinearLayout list,
                               String title, String sub, String btnText,
                               int btnBg, int btnFg, int topR, int botR, Runnable action) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 48));
        row.setBackground(UiKit.rippleRadii(activity, colors.surfaceLow, topR, botR, colors.ripple));
        row.setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 12), dp(activity, 11));

        LinearLayout txt = new LinearLayout(activity);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextColor(colors.onSurface);
        t.setTextSize(14.5f);
        t.setTypeface(UiKit.sansMedium());
        txt.addView(t);

        TextView s = new TextView(activity);
        s.setText(sub);
        s.setTextColor(colors.onSurfaceVariant);
        s.setTextSize(11.5f);
        txt.addView(s);
        row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btn = pill(activity, btnText, btnBg, btnFg, 12f, 7);
        btn.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));

        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.leftMargin = dp(activity, 8);
        row.addView(btn, bLp);
        row.setOnClickListener(v -> action.run());

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 2);
        list.addView(row, lp);
    }

    private static void addSwitchRow(Activity activity, UiKit.Colors colors, LinearLayout list,
                                     String title, String sub, boolean initial,
                                     int topR, int botR, java.util.function.Consumer<Boolean> onToggle) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(activity, 48));
        row.setBackground(UiKit.shapeRadii(activity, colors.surfaceLow, topR, botR));
        row.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 12), dp(activity, 10));

        LinearLayout txt = new LinearLayout(activity);
        txt.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextColor(colors.onSurface);
        t.setTextSize(14.5f);
        t.setTypeface(UiKit.sansMedium());
        txt.addView(t);
        TextView s = new TextView(activity);
        s.setText(sub);
        s.setTextColor(colors.onSurfaceVariant);
        s.setTextSize(11.5f);
        txt.addView(s);
        row.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(activity);
        RoxTheme.styleSwitch(sw);
        sw.setContentDescription(title);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((b, c) -> onToggle.accept(c));
        row.addView(sw);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 2);
        list.addView(row, lp);
    }

    private static Dialog newSheetDialog(Activity activity) {
        return new Dialog(activity, RoxTheme.sheetTheme(activity));
    }

    private static LinearLayout sheetRoot(Activity activity, UiKit.Colors colors,
                                          String title, String subtitle, Dialog d) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        // Use an opaque backing so text behind a sheet never bleeds through its cards.
        if (colors.glass) {
            AmbientBackdrop mesh = new AmbientBackdrop(colors);
            float r = dp(activity, 24);
            mesh.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            root.setBackground(mesh);
        } else {
            root.setBackground(UiKit.shapeRadii(activity, colors.surfaceContainer, 24, 0));
        }
        root.setPadding(dp(activity, 16), dp(activity, 16), dp(activity, 16), dp(activity, 20));

        LinearLayout head = new LinearLayout(activity);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(activity);
        t.setText(title);
        t.setTextColor(colors.onSurface);
        t.setTextSize(18f);
        t.setTypeface(UiKit.sansBold());
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new TextView(activity);
        close.setText("✕");
        close.setContentDescription("Close");
        close.setTextColor(colors.onSurfaceVariant);
        close.setTextSize(16f);
        close.setGravity(Gravity.CENTER);
        close.setBackground(UiKit.ripple(activity, colors.surfaceHigh, 99, colors.ripple));
        close.setOnClickListener(v -> d.dismiss());
        head.addView(close, new LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48)));
        root.addView(head);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(activity);
            sub.setText(subtitle);
            sub.setTextColor(colors.onSurfaceVariant);
            sub.setTextSize(12f);
            sub.setPadding(0, dp(activity, 3), 0, dp(activity, 12));
            root.addView(sub);
        }
        return root;
    }

    private static void presentSheet(Activity activity, Dialog d, View root, float maxHeightFraction) {
        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            int maxH = (int) (activity.getResources().getDisplayMetrics().heightPixels * maxHeightFraction);
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams lp = w.getAttributes();
            if (lp != null) {
                root.measure(
                        View.MeasureSpec.makeMeasureSpec(activity.getResources().getDisplayMetrics().widthPixels, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                if (root.getMeasuredHeight() > maxH) {
                    w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, maxH);
                }
            }
        }
        if (!d.isShowing()) d.show();
        RoxTheme.applyBars(w, new UiKit.Colors(activity));
    }

    private static TextView pill(Activity activity, String text, int bg, int fg, float textSp, int padV) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(textSp);
        tv.setTypeface(UiKit.sansBold());
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(UiKit.ripple(activity, bg, 99, UiKit.colors(activity).ripple));
        tv.setPadding(dp(activity, 14), dp(activity, padV), dp(activity, 14), dp(activity, padV));
        return tv;
    }

    private static int dp(Activity activity, float v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
