package com.rox.controller;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * Friendly two-tier update dialog: clean "What's New" summary by default,
 * expandable "More Details" technical changelog, "Don't ask again" mute toggle,
 * fail-closed SHA-256 verified install, and optional 1-tap TV Launcher update prompt.
 */
final class AppUpdateDialog {
    private final Activity activity;
    private final UiKit.Colors colors;
    private final AppUpdateChecker checker;
    private final ExecutorService netPool;
    private final boolean hapticsEnabled;
    private final String tvOutdatedVersion;
    private final String targetTvVersion;
    private final Runnable onUpdateTv;

    private AppUpdateDialog(
            Activity activity,
            UiKit.Colors colors,
            AppUpdateChecker checker,
            ExecutorService netPool,
            boolean hapticsEnabled,
            String tvOutdatedVersion,
            String targetTvVersion,
            Runnable onUpdateTv) {
        this.activity = activity;
        this.colors = colors;
        this.checker = checker;
        this.netPool = netPool;
        this.hapticsEnabled = hapticsEnabled;
        this.tvOutdatedVersion = tvOutdatedVersion;
        this.targetTvVersion = targetTvVersion;
        this.onUpdateTv = onUpdateTv;
    }

    static void showUpdateAvailable(
            Activity activity,
            UiKit.Colors colors,
            AppUpdateChecker checker,
            ExecutorService netPool,
            boolean hapticsEnabled,
            AppUpdateChecker.ReleaseInfo release,
            String tvOutdatedVersion,
            String targetTvVersion,
            Runnable onUpdateTv) {
        if (activity.isFinishing() || activity.isDestroyed() || release == null) return;
        new AppUpdateDialog(activity, colors, checker, netPool, hapticsEnabled,
                tvOutdatedVersion, targetTvVersion, onUpdateTv).openUpdate(release);
    }

    static void showStatusDialog(
            Activity activity,
            UiKit.Colors colors,
            AppUpdateChecker checker,
            String title,
            String body,
            String tvOutdatedVersion,
            String targetTvVersion,
            Runnable onUpdateTv) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Dialog d = makeDialog(activity, colors);
        LinearLayout card = makeCard(activity, colors);

        TextView t = text(activity, title, 18, colors.onSurface, true);
        card.addView(t);

        TextView b = text(activity, body, 13.5f, colors.onSurfaceVariant, false);
        b.setPadding(0, dp(activity, 8), 0, 0);
        card.addView(b);

        if (tvOutdatedVersion != null && !tvOutdatedVersion.isEmpty() && onUpdateTv != null) {
            card.addView(makeTvUpdateBox(activity, colors, d, tvOutdatedVersion, targetTvVersion, onUpdateTv));
        }

        if (checker.isIgnoredForever()) {
            TextView muteInfo = text(activity,
                    "Automatic startup update checks are currently muted.",
                    12.5f, colors.warningFg, false);
            muteInfo.setPadding(0, dp(activity, 10), 0, 0);
            card.addView(muteInfo);

            TextView reenable = pill(activity, "Re-enable Auto Checks",
                    colors.secondaryContainer, colors.onSecondaryContainer, 14, 10);
            reenable.setGravity(Gravity.CENTER);
            reenable.setOnClickListener(v -> {
                checker.setIgnoreForever(false);
                d.dismiss();
            });
            LinearLayout.LayoutParams lp = matchWrap();
            lp.topMargin = dp(activity, 10);
            card.addView(reenable, lp);
        }

        TextView close = pill(activity, "Close", colors.surfaceHigh, colors.onSurface, 14, 10);
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> d.dismiss());
        LinearLayout.LayoutParams cLp = matchWrap();
        cLp.topMargin = dp(activity, 10);
        card.addView(close, cLp);

        d.setContentView(card);
        d.show();
    }

    private void openUpdate(AppUpdateChecker.ReleaseInfo release) {
        Dialog d = makeDialog(activity, colors);
        ScrollView sv = new ScrollView(activity);
        LinearLayout card = makeCard(activity, colors);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = text(activity, "Update Available", 19, colors.onSurface, true);
        top.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = pill(activity, release.tagName, colors.primaryContainer, colors.onPrimaryContainer, 10, 4);
        badge.setTextSize(12);
        top.addView(badge);
        card.addView(top);

        TextView sub = text(activity, "Installed: v" + BuildConfig.VERSION_NAME + " · SHA-256 verified install",
                12, colors.onSurfaceMuted, false);
        sub.setPadding(0, dp(activity, 4), 0, 0);
        card.addView(sub);

        TextView wnLabel = text(activity, "What's New", 13.5f, colors.primary, true);
        wnLabel.setPadding(0, dp(activity, 14), 0, dp(activity, 6));
        card.addView(wnLabel);

        TextView summaryTv = text(activity, release.notes.friendlySummary, 13.5f, colors.onSurface, false);
        summaryTv.setLineSpacing(dp(activity, 2), 1.1f);
        card.addView(summaryTv);

        TextView detailsToggle = text(activity, "More Details  ▾", 12.5f, colors.primary, true);
        detailsToggle.setPadding(0, dp(activity, 12), 0, dp(activity, 4));
        card.addView(detailsToggle);

        TextView detailsTv = text(activity, release.notes.fullDetails, 11.5f, colors.onSurfaceVariant, false);
        detailsTv.setBackground(UiKit.shape(activity, colors.surfaceLow, 12));
        detailsTv.setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10));
        detailsTv.setVisibility(View.GONE);
        card.addView(detailsTv, matchWrap());

        final boolean[] expanded = {false};
        detailsToggle.setOnClickListener(v -> {
            expanded[0] = !expanded[0];
            detailsToggle.setText(expanded[0] ? "Hide Details  ▴" : "More Details  ▾");
            detailsTv.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
        });

        if (tvOutdatedVersion != null && !tvOutdatedVersion.isEmpty() && onUpdateTv != null) {
            card.addView(makeTvUpdateBox(activity, colors, d, tvOutdatedVersion, targetTvVersion, onUpdateTv));
        }

        CheckBox dontAskCb = new CheckBox(activity);
        dontAskCb.setText("Don't ask again");
        dontAskCb.setTextColor(colors.onSurfaceVariant);
        dontAskCb.setTextSize(12.5f);
        dontAskCb.setChecked(checker.isIgnoredForever());
        LinearLayout.LayoutParams cbLp = matchWrap();
        cbLp.topMargin = dp(activity, 12);
        card.addView(dontAskCb, cbLp);

        LinearLayout progressWrap = new LinearLayout(activity);
        progressWrap.setOrientation(LinearLayout.VERTICAL);
        progressWrap.setVisibility(View.GONE);
        progressWrap.setPadding(0, dp(activity, 10), 0, 0);
        TextView progLabel = text(activity, "", 12, colors.onSurfaceVariant, false);
        ProgressBar progBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progBar.setMax(100);
        progressWrap.addView(progLabel);
        progressWrap.addView(progBar, matchWrap());
        card.addView(progressWrap, matchWrap());

        LinearLayout btns = new LinearLayout(activity);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(activity, 14), 0, 0);

        TextView notNowBtn = pill(activity, "Not Now", colors.surfaceHigh, colors.onSurface, 14, 11);
        notNowBtn.setGravity(Gravity.CENTER);
        notNowBtn.setOnClickListener(v -> {
            if (dontAskCb.isChecked()) {
                checker.setIgnoreForever(true);
            } else {
                checker.ignoreOnce(release.tagName);
            }
            d.dismiss();
        });

        TextView installBtn = pill(activity, "Install Update", colors.primary, colors.onPrimary, 14, 11);
        installBtn.setGravity(Gravity.CENTER);
        installBtn.setOnClickListener(v -> {
            UiKit.haptic(activity, hapticsEnabled, true);
            if (!ApkUpdateInstaller.canRequestInstalls(activity)) {
                progressWrap.setVisibility(View.VISIBLE);
                progLabel.setText("Allow 'Install unknown apps' for Rox Controller, then tap Install Update again.");
                progLabel.setTextColor(colors.warningFg);
                ApkUpdateInstaller.openInstallPermissionSettings(activity);
                return;
            }
            if (netPool.isShutdown()) {
                progressWrap.setVisibility(View.VISIBLE);
                progLabel.setText("Unable to start update right now. Reopen app and try again.");
                progLabel.setTextColor(colors.error);
                return;
            }
            installBtn.setEnabled(false);
            installBtn.setAlpha(0.6f);
            notNowBtn.setEnabled(false);
            progressWrap.setVisibility(View.VISIBLE);
            progLabel.setTextColor(colors.onSurfaceVariant);
            progLabel.setText("Preparing verified download…");
            progBar.setProgress(0);

            try {
                netPool.execute(() -> {
                    try {
                        File apk = ApkUpdateInstaller.downloadAndVerify(activity, release, (lbl, pct) ->
                                activity.runOnUiThread(() -> {
                                    if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) return;
                                    progLabel.setText(lbl);
                                    progBar.setProgress(pct);
                                }));
                        activity.runOnUiThread(() -> {
                            if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) {
                                ApkUpdateInstaller.safeDelete(apk);
                                return;
                            }
                            progLabel.setText("Verified ✓ Opening Android installer…");
                            progBar.setProgress(100);
                            ApkUpdateInstaller.installViaSession(activity, apk, (ok, msg) ->
                                    activity.runOnUiThread(() -> {
                                        if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) return;
                                        progLabel.setText(msg);
                                        progLabel.setTextColor(ok ? colors.green : colors.error);
                                        installBtn.setEnabled(!ok);
                                        installBtn.setAlpha(ok ? 0.6f : 1f);
                                        notNowBtn.setEnabled(true);
                                        if (ok) d.dismiss();
                                    }));
                        });
                    } catch (Exception e) {
                        String msg = e.getMessage() == null ? "Update download failed." : e.getMessage();
                        activity.runOnUiThread(() -> {
                            if (activity.isFinishing() || activity.isDestroyed() || !d.isShowing()) return;
                            progLabel.setText(msg);
                            progLabel.setTextColor(colors.error);
                            installBtn.setEnabled(true);
                            installBtn.setAlpha(1f);
                            notNowBtn.setEnabled(true);
                        });
                    }
                });
            } catch (RejectedExecutionException ignored) {
                installBtn.setEnabled(true);
                installBtn.setAlpha(1f);
                notNowBtn.setEnabled(true);
            }
        });

        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.rightMargin = dp(activity, 8);
        btns.addView(notNowBtn, b1);
        btns.addView(installBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        card.addView(btns);

        sv.addView(card);
        d.setContentView(sv);
        d.show();
    }

    private static View makeTvUpdateBox(
            Activity activity,
            UiKit.Colors colors,
            Dialog parent,
            String tvVer,
            String targetVer,
            Runnable onUpdateTv) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(UiKit.outlined(activity, colors.surfaceLow, 14, colors.outlineVariant, 1));
        box.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        TextView msg = text(activity,
                "TV Launcher v" + tvVer + " is behind (target v" + targetVer + ").",
                12.5f, colors.onSurface, false);
        box.addView(msg);
        TextView btn = pill(activity, "Update TV Launcher",
                colors.secondaryContainer, colors.onSecondaryContainer, 12, 8);
        btn.setGravity(Gravity.CENTER);
        btn.setOnClickListener(v -> {
            parent.dismiss();
            onUpdateTv.run();
        });
        LinearLayout.LayoutParams bLp = matchWrap();
        bLp.topMargin = dp(activity, 8);
        box.addView(btn, bLp);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(activity, 12);
        return box;
    }

    private static Dialog makeDialog(Activity activity, UiKit.Colors colors) {
        Dialog d = new Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.setLayout((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.92f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return d;
    }

    private static LinearLayout makeCard(Activity activity, UiKit.Colors colors) {
        LinearLayout c = new LinearLayout(activity);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(UiKit.shape(activity, colors.surfaceContainer, 24));
        c.setPadding(dp(activity, 20), dp(activity, 18), dp(activity, 20), dp(activity, 18));
        return c;
    }

    private static TextView text(Activity a, String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(a);
        tv.setText(s);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(UiKit.sansBold());
        return tv;
    }

    private static TextView pill(Activity a, String s, int bg, int fg, float hPad, float vPad) {
        TextView tv = new TextView(a);
        tv.setText(s);
        tv.setTextColor(fg);
        tv.setTextSize(13);
        tv.setTypeface(UiKit.sansMedium());
        tv.setPadding(dp(a, hPad), dp(a, vPad), dp(a, hPad), dp(a, vPad));
        tv.setBackground(UiKit.ripple(a, bg, 99, 0x26FFFFFF));
        return tv;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static int dp(Activity a, float v) {
        return UiKit.dp(a, v);
    }
}
