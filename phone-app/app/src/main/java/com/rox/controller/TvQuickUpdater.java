package com.rox.controller;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * Dedicated TV-only companion updater (updates {@code tvd} + {@code RoxControllerTV.apk} via {@code -r}
 * and re-grants overlay/settings permissions). Strictly preserves TV {@code RuntimeConfig},
 * pairing tokens, and phone {@code ai_provider}.
 */
final class TvQuickUpdater {
    interface ProgressListener {
        void onProgress(String detail, int percent);
    }

    static final class UpdateResult {
        final boolean ok;
        final String version;
        final String tvdAsset;
        final String source;
        final String message;

        UpdateResult(boolean ok, String version, String tvdAsset, String source, String message) {
            this.ok = ok;
            this.version = version == null ? "" : version;
            this.tvdAsset = tvdAsset == null ? "" : tvdAsset;
            this.source = source == null ? "" : source;
            this.message = message == null ? "" : message;
        }
    }

    /** Pure-Java seam enabling unit tests to assert RuntimeConfig/pairing/aiProvider preservation. */
    interface Ops {
        void connect() throws IOException;
        String readAbi() throws IOException;
        TvArtifacts fetchArtifacts(String tvdAssetName, ProgressListener progress) throws IOException;
        void deployTvd(String tvdAssetName, Object tvdFile, ProgressListener progress) throws IOException;
        String installLauncher(Object apkFile, String fallbackVersion, ProgressListener progress) throws IOException;
        void restartLauncher(ProgressListener progress);
        void close();
    }

    static final class TvArtifacts {
        final Object apkFile;
        final Object tvdFile;
        final String version;
        final String source;

        TvArtifacts(Object apkFile, Object tvdFile, String version, String source) {
            this.apkFile = apkFile;
            this.tvdFile = tvdFile;
            this.version = version == null ? "" : version;
            this.source = source == null ? "" : source;
        }
    }

    /** Pure-Java TV-only update flow (never writes RuntimeConfig, pairing tokens, or ai_provider). */
    static UpdateResult runUpdate(Ops ops, ProgressListener progress) {
        try {
            if (progress != null) progress.onProgress("Connecting to TV over ADB…", 10);
            ops.connect();

            if (progress != null) progress.onProgress("Checking TV architecture…", 22);
            String abi = ops.readAbi();
            if (abi == null) abi = "";
            String tvdAsset = TvProvisioner.resolveTvdBinaryName(abi);
            boolean skipTvd = tvdAsset == null || tvdAsset.isEmpty();

            if (progress != null) progress.onProgress("Fetching verified TV update…", 35);
            TvArtifacts bundle = ops.fetchArtifacts(skipTvd ? "" : tvdAsset, progress);
            if (bundle == null || bundle.apkFile == null) {
                return new UpdateResult(false, "", "", "",
                        "Could not locate verified TV update files. Check network or rebuild bundle.");
            }

            if (!skipTvd && bundle.tvdFile != null) {
                if (progress != null) progress.onProgress("Updating native TV daemon (" + tvdAsset + ")…", 58);
                ops.deployTvd(tvdAsset, bundle.tvdFile, progress);
            }

            if (progress != null) progress.onProgress("Installing Rox TV Launcher (in-place)…", 78);
            String installedVer = ops.installLauncher(bundle.apkFile, bundle.version, progress);

            if (progress != null) progress.onProgress("Restarting TV Launcher…", 92);
            ops.restartLauncher(progress);

            String summary = "TV updated"
                    + (installedVer.isEmpty() ? "" : " to v" + installedVer)
                    + (skipTvd ? " (x86/emulator mode — ARM tvd skipped)" : " + tvd")
                    + ". Layout, pairings & AI provider preserved.";
            return new UpdateResult(true, installedVer, skipTvd ? "" : tvdAsset, bundle.source, summary);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "ADB connection failed." : e.getMessage().trim();
            if (msg.toLowerCase(java.util.Locale.US).contains("connect")
                    || msg.toLowerCase(java.util.Locale.US).contains("refused")
                    || msg.toLowerCase(java.util.Locale.US).contains("timeout")) {
                msg = "Couldn't reach TV ADB (" + msg
                        + "). Enable Network/Wireless Debugging on TV, then retry.";
            }
            return new UpdateResult(false, "", "", "", msg);
        } catch (Throwable t) {
            return new UpdateResult(false, "", "", "",
                    t.getMessage() == null ? "TV update failed." : t.getMessage());
        } finally {
            try {
                ops.close();
            } catch (Throwable ignored) {
            }
        }
    }

    static void show(
            Activity activity,
            UiKit.Colors colors,
            SharedPreferences prefs,
            ExecutorService pool,
            String targetTvVersion,
            String targetTvdVersion,
            Runnable onUpdated) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog d = new Dialog(activity, RoxTheme.sheetTheme(activity));
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
            w.setLayout((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.92f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.shape(activity, colors.surfaceContainer, 24));
        int p = UiKit.dp(activity, 20);
        card.setPadding(p, p, p, p);

        TextView title = new TextView(activity);
        title.setText("Update TV Companion");
        title.setTextSize(18);
        title.setTextColor(colors.onSurface);
        title.setTypeface(UiKit.sansBold());
        card.addView(title);

        String targetLabel = (targetTvVersion == null || targetTvVersion.isEmpty())
                ? "latest"
                : "v" + targetTvVersion;
        if (targetTvdVersion != null && !targetTvdVersion.isEmpty()
                && !targetTvdVersion.equals(targetTvVersion)) {
            targetLabel += " (tvd v" + targetTvdVersion + ")";
        }
        TextView sub = new TextView(activity);
        sub.setText("In-place upgrade to " + targetLabel
                + ". Keeps your TV dock layout, pairings, DNS & AI provider intact.");
        sub.setTextSize(12.5f);
        sub.setTextColor(colors.onSurfaceVariant);
        sub.setPadding(0, UiKit.dp(activity, 6), 0, UiKit.dp(activity, 14));
        card.addView(sub);

        TextView statusTv = new TextView(activity);
        statusTv.setText("Preparing TV-only update…");
        statusTv.setTextSize(13);
        statusTv.setTextColor(colors.onSurface);
        card.addView(statusTv);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(ColorStateList.valueOf(colors.primary));
        bar.setMax(100);
        bar.setProgress(5);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = UiKit.dp(activity, 8);
        card.addView(bar, bLp);

        LinearLayout btns = new LinearLayout(activity);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, UiKit.dp(activity, 16), 0, 0);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("Close");
        closeBtn.setMinHeight(UiKit.dp(activity, 48));
        closeBtn.setTextColor(colors.onSurface);
        closeBtn.setTextSize(13.5f);
        closeBtn.setTypeface(UiKit.sansMedium());
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 10),
                UiKit.dp(activity, 14), UiKit.dp(activity, 10));
        closeBtn.setBackground(UiKit.ripple(activity, colors.surfaceHigh, 99, colors.ripple));
        closeBtn.setOnClickListener(v -> d.dismiss());

        TextView retryBtn = new TextView(activity);
        retryBtn.setText("Retry");
        retryBtn.setMinHeight(UiKit.dp(activity, 48));
        retryBtn.setTextColor(colors.onPrimary);
        retryBtn.setTextSize(13.5f);
        retryBtn.setTypeface(UiKit.sansMedium());
        retryBtn.setGravity(Gravity.CENTER);
        retryBtn.setPadding(UiKit.dp(activity, 14), UiKit.dp(activity, 10),
                UiKit.dp(activity, 14), UiKit.dp(activity, 10));
        retryBtn.setBackground(UiKit.ripple(activity, colors.primary, 99, colors.ripple));
        retryBtn.setVisibility(android.view.View.GONE);

        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btns.addView(closeBtn, cLp);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.leftMargin = UiKit.dp(activity, 8);
        btns.addView(retryBtn, rLp);
        card.addView(btns);

        d.setContentView(card);
        d.show();

        final Handler main = new Handler(Looper.getMainLooper());
        final Runnable startUpdate = () -> {
            retryBtn.setVisibility(android.view.View.GONE);
            statusTv.setTextColor(colors.onSurface);
            statusTv.setText("Connecting to TV over ADB…");
            bar.setProgress(8);
            String host = prefs.getString("host", prefs.getString("tv_ip", ""));
            int port = prefs.getInt("adb_port", AdbTransport.DEFAULT_PORT);
            String tlsHost = prefs.getString("adb_tls_host", "");
            if (host == null || host.trim().isEmpty()) {
                statusTv.setTextColor(colors.error);
                statusTv.setText("No saved TV IP found. Run Setup Wizard once to pair this TV.");
                return;
            }
            final String cleanHost = host.trim();
            final boolean useTls = port != AdbTransport.DEFAULT_PORT && cleanHost.equals(tlsHost);
            final Context appCtx = activity.getApplicationContext();

            try {
                pool.execute(() -> {
                    Ops ops = createAndroidOps(appCtx, cleanHost, port, useTls);
                    UpdateResult res = runUpdate(ops, (detail, pct) ->
                            main.post(() -> {
                                if (!d.isShowing()) return;
                                statusTv.setText(detail);
                                bar.setProgress(pct);
                            }));
                    main.post(() -> {
                        if (!d.isShowing()) return;
                        bar.setProgress(res.ok ? 100 : bar.getProgress());
                        statusTv.setText(res.message);
                        statusTv.setTextColor(res.ok ? colors.green : colors.error);
                        if (res.ok) {
                            if (onUpdated != null) onUpdated.run();
                        } else {
                            retryBtn.setVisibility(android.view.View.VISIBLE);
                        }
                    });
                });
            } catch (RejectedExecutionException ignored) {
            }
        };
        retryBtn.setOnClickListener(v -> startUpdate.run());
        startUpdate.run();
    }

    private static Ops createAndroidOps(Context appCtx, String host, int port, boolean useTls) {
        final AdbTransport adb = useTls
                ? AdbTransport.createTls(appCtx, host, port)
                : AdbTransport.createDefault(appCtx, host, port);
        final TvProvisioner prov = new TvProvisioner(appCtx);
        return new Ops() {
            @Override
            public void connect() throws IOException {
                adb.connect(5_000, 20_000);
            }

            @Override
            public String readAbi() throws IOException {
                AdbTransport.ShellResult res = adb.shell("getprop ro.product.cpu.abi");
                return res.output == null ? "" : res.output.trim();
            }

            @Override
            public TvArtifacts fetchArtifacts(String tvdAssetName, ProgressListener progress) throws IOException {
                try {
                    TvProvisioner.ArtifactBundle b = prov.resolveArtifacts(
                            appCtx,
                            tvdAssetName,
                            new TvProvisioner.ProgressListener() {
                                @Override
                                public void onStep(int stepIdx, int totalSteps, String title, String detail, int percent) {
                                    if (progress != null) progress.onProgress(detail, Math.min(55, 30 + percent / 4));
                                }

                                @Override
                                public void onLog(String line) {
                                    if (progress != null && line != null && !line.trim().isEmpty()) {
                                        progress.onProgress(line.trim(), 45);
                                    }
                                }
                            });
                    return new TvArtifacts(b.apkFile, b.tvdFile, b.version, b.source);
                } catch (TvProvisioner.CancelledException e) {
                    throw new IOException("Update cancelled.", e);
                }
            }

            @Override
            public void deployTvd(String tvdAssetName, Object tvdFile, ProgressListener progress) throws IOException {
                prov.deployTvd(adb, (java.io.File) tvdFile, wrapProgress(progress, 60));
            }

            @Override
            public String installLauncher(Object apkFile, String fallbackVersion, ProgressListener progress)
                    throws IOException {
                return prov.installLauncher(adb, (java.io.File) apkFile, fallbackVersion, wrapProgress(progress, 80));
            }

            @Override
            public void restartLauncher(ProgressListener progress) {
                prov.amStartLauncher(adb, wrapProgress(progress, 94));
            }

            private TvProvisioner.ProgressListener wrapProgress(ProgressListener progress, int defaultPct) {
                return new TvProvisioner.ProgressListener() {
                    @Override
                    public void onStep(int stepIdx, int totalSteps, String title, String detail, int percent) {
                        if (progress != null) progress.onProgress(detail, defaultPct);
                    }

                    @Override
                    public void onLog(String line) {
                        if (progress != null && line != null && !line.trim().isEmpty()) {
                            progress.onProgress(line.trim(), defaultPct);
                        }
                    }
                };
            }

            @Override
            public void close() {
                try {
                    adb.close();
                } catch (Exception ignored) {
                }
            }
        };
    }

    private TvQuickUpdater() {}
}
