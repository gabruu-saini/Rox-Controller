package com.rox.controller;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fail-closed HTTPS downloader (GitHub host allowlist + redirects), constant-time SHA-256
 * verifier, startup orphan sweep, and pure-Android {@link PackageInstaller} session installer
 * (zero AndroidX {@code FileProvider} deps) with idempotent receiver/timeout cleanup.
 */
final class ApkUpdateInstaller {
    private static final int MAX_APK_BYTES = 25 * 1024 * 1024;
    private static final int MAX_SUMS_BYTES = 256 * 1024;
    private static final int MAX_REDIRECTS = 5;
    static final long INSTALL_CALLBACK_TIMEOUT_MS = 120_000L;
    private static volatile InstallSessionHandle activeHandle;

    static void cancelActiveSession() {
        InstallSessionHandle h = activeHandle;
        activeHandle = null;
        if (h != null) h.cancel();
    }

    interface ProgressCb {
        void onProgress(String label, int percent);
    }

    interface InstallCallback {
        void onStatus(boolean ok, String message);
    }

    /** Idempotent cleanup handle for an active {@link PackageInstaller} broadcast receiver. */
    static final class InstallSessionHandle {
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final Runnable cleanup;

        InstallSessionHandle(Runnable cleanup) {
            this.cleanup = cleanup;
        }

        boolean finishOnce() {
            if (finished.compareAndSet(false, true)) {
                cleanup.run();
                return true;
            }
            return false;
        }

        void cancel() {
            finishOnce();
        }
    }

    /** Pure-Java seam for handling {@link PackageInstaller#STATUS_PENDING_USER_ACTION}. */
    static boolean shouldAbortOnPendingUserAction(Object confirmIntent) {
        return confirmIntent == null;
    }

    /** Enforces HTTPS strictly on {@code github.com}, {@code api.github.com}, or {@code *.githubusercontent.com}. */
    static boolean isAllowedUpdateUrl(String urlStr) {
        return TvProvisioner.isAllowedGitHubUrl(urlStr);
    }

    /** Sweeps stale APK files from {@code cacheDir/updates/}. Returns number of deleted files. */
    static int cleanupStaleUpdates(Context context) {
        if (context == null) return 0;
        return cleanupStaleUpdatesInDir(new File(context.getCacheDir(), "updates"));
    }

    static int cleanupStaleUpdatesInDir(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int deleted = 0;
        for (File f : files) {
            if (f != null && f.isFile()) {
                try {
                    if (f.delete()) deleted++;
                } catch (Throwable ignored) {
                }
            }
        }
        return deleted;
    }

    private ApkUpdateInstaller() {}

    static boolean canRequestInstalls(Context context) {
        try {
            return context.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void openInstallPermissionSettings(Activity activity) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Downloads {@code SHA256SUMS.txt} and the release APK over HTTPS (GitHub-only allowlist)
     * into {@code cacheDir/updates/}, verifies SHA-256 in constant time via {@link MessageDigest#isEqual},
     * and deletes the temporary APK immediately on any failure (fail closed).
     */
    static File downloadAndVerify(
            Context context,
            AppUpdateChecker.ReleaseInfo info,
            ProgressCb progress) throws IOException {
        if (info == null || info.apkUrl.isEmpty() || info.apkName.isEmpty()) {
            throw new IOException("Release is missing a verified HTTPS APK asset.");
        }
        if (info.sha256SumsUrl.isEmpty()) {
            throw new IOException("SHA256SUMS.txt missing from release — refusing unverified install.");
        }
        if (!isAllowedUpdateUrl(info.apkUrl) || !isAllowedUpdateUrl(info.sha256SumsUrl)) {
            throw new IOException("Refusing untrusted update download URL.");
        }

        if (progress != null) progress.onProgress("Fetching SHA256SUMS.txt…", 5);
        String sumsTxt = downloadText(info.sha256SumsUrl);
        String expectedHex = AppUpdateChecker.parseExpectedSha256(sumsTxt, info.apkName);
        if (expectedHex == null) {
            throw new IOException("No SHA-256 entry for " + info.apkName + " in SHA256SUMS.txt — aborting.");
        }

        File dir = new File(context.getCacheDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Unable to create update cache directory.");
        }
        File outFile = new File(dir, sanitizeFilename(info.apkName));
        boolean verified = false;
        try {
            if (progress != null) progress.onProgress("Downloading " + info.apkName + "…", 15);
            byte[] actualDigest = downloadFileAndHash(info.apkUrl, outFile, progress);
            if (progress != null) progress.onProgress("Verifying SHA-256…", 95);
            if (!AppUpdateChecker.verifySha256ConstantTime(actualDigest, expectedHex)) {
                throw new IOException("SHA-256 verification failed! Downloaded APK was deleted.");
            }
            verified = true;
            return outFile;
        } finally {
            if (!verified) {
                safeDelete(outFile);
            }
        }
    }

    /** Commits a verified APK using {@link PackageInstaller.Session} (API 26–34). */
    static InstallSessionHandle installViaSession(Activity activity, File apkFile, InstallCallback cb) {
        if (apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
            if (cb != null) cb.onStatus(false, "Verified APK file is missing.");
            return new InstallSessionHandle(() -> {});
        }
        Context app = activity.getApplicationContext();
        String action = app.getPackageName() + ".ACTION_UPDATE_INSTALL_STATUS";
        Handler timeoutHandler = new Handler(Looper.getMainLooper());
        final BroadcastReceiver[] receiverRef = new BroadcastReceiver[1];
        final Runnable[] timeoutRef = new Runnable[1];

        final InstallSessionHandle handle = new InstallSessionHandle(() -> {
            if (timeoutRef[0] != null) {
                timeoutHandler.removeCallbacks(timeoutRef[0]);
            }
            if (receiverRef[0] != null) {
                try {
                    app.unregisterReceiver(receiverRef[0]);
                } catch (Throwable ignored) {
                }
            }
            activeHandle = null;
            safeDelete(apkFile);
        });
        InstallSessionHandle prev = activeHandle;
        if (prev != null) prev.cancel();
        activeHandle = handle;

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (shouldAbortOnPendingUserAction(confirm)) {
                        if (handle.finishOnce() && cb != null) {
                            cb.onStatus(false, "Installer confirmation prompt was unavailable.");
                        }
                        return;
                    }
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        app.startActivity(confirm);
                    } catch (Throwable t) {
                        if (handle.finishOnce() && cb != null) {
                            cb.onStatus(false, "Could not open installer prompt.");
                        }
                    }
                    return;
                }
                boolean first = handle.finishOnce();
                if (!first) return;
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    if (cb != null) cb.onStatus(true, "Update installed.");
                } else {
                    String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    if (cb != null) cb.onStatus(false, msg == null || msg.isEmpty() ? "Install cancelled or failed." : msg);
                }
            }
        };
        receiverRef[0] = receiver;
        timeoutRef[0] = () -> {
            if (handle.finishOnce() && cb != null) {
                cb.onStatus(false, "Install timed out waiting for confirmation.");
            }
        };

        PackageInstaller pi = null;
        int sessionId = -1;
        boolean committed = false;
        try {
            IntentFilter filter = new IntentFilter(action);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            timeoutHandler.postDelayed(timeoutRef[0], INSTALL_CALLBACK_TIMEOUT_MS);

            pi = app.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setSize(apkFile.length());
            params.setAppPackageName(app.getPackageName());
            sessionId = pi.createSession(params);
            try (PackageInstaller.Session session = pi.openSession(sessionId)) {
                try (InputStream in = new FileInputStream(apkFile);
                     OutputStream out = session.openWrite("rox_update.apk", 0, apkFile.length())) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    session.fsync(out);
                }
                Intent statusIntent = new Intent(action).setPackage(app.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent sender = PendingIntent.getBroadcast(app, sessionId, statusIntent, flags);
                session.commit(sender.getIntentSender());
                committed = true;
            }
        } catch (Throwable t) {
            if (!committed && pi != null && sessionId >= 0) {
                try {
                    pi.abandonSession(sessionId);
                } catch (Throwable ignored) {
                }
            }
            if (handle.finishOnce() && cb != null) {
                cb.onStatus(false, t.getMessage() == null ? "Install failed" : t.getMessage());
            }
        }
        return handle;
    }

    private static String downloadText(String urlStr) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = openHttpsGitHub(urlStr, 6_000, 10_000);
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("SHA256SUMS.txt returned HTTP " + code);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_SUMS_BYTES) throw new IOException("SHA256SUMS.txt too large");
                    bo.write(buf, 0, n);
                }
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] downloadFileAndHash(String urlStr, File dst, ProgressCb progress) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = openHttpsGitHub(urlStr, 8_000, 25_000);
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("APK download returned HTTP " + code);
            long contentLen = conn.getContentLengthLong();
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                long total = 0;
                int lastPct = 15;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_APK_BYTES) throw new IOException("APK exceeds safe size limit");
                    sha.update(buf, 0, n);
                    out.write(buf, 0, n);
                    if (progress != null && contentLen > 0) {
                        int pct = 15 + (int) Math.min(78, (total * 78L) / contentLen);
                        if (pct >= lastPct + 5) {
                            lastPct = pct;
                            progress.onProgress("Downloading update… " + pct + "%", pct);
                        }
                    }
                }
                if (total <= 0) throw new IOException("Downloaded APK is empty");
            }
            return sha.digest();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Download failed: " + e.getMessage(), e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection openHttpsGitHub(String urlStr, int connMs, int readMs) throws IOException {
        String current = urlStr;
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            if (!isAllowedUpdateUrl(current)) {
                throw new IOException("Refusing untrusted update URL host");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connMs);
            conn.setReadTimeout(readMs);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", "RoxController/" + BuildConfig.VERSION_NAME);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Redirect missing Location header");
                }
                URL next = new URL(new URL(current), loc.trim());
                current = next.toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects while downloading update");
    }

    private static String sanitizeFilename(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static void safeDelete(File f) {
        try {
            if (f != null && f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }
}
