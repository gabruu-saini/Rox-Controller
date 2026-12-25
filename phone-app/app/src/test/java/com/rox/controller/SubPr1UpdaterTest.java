package com.rox.controller;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SubPr1UpdaterTest {

    @Test
    public void allowedUpdateUrlRestrictsToGitHubHttpsHosts() {
        assertTrue(ApkUpdateInstaller.isAllowedUpdateUrl(
                "https://github.com/gabruu-saini/Rox-Controller/releases/download/v0.13.0/RoxController-v0.13.0.apk"));
        assertTrue(ApkUpdateInstaller.isAllowedUpdateUrl(
                "https://api.github.com/repos/gabruu-saini/Rox-Controller/releases/latest"));
        assertTrue(ApkUpdateInstaller.isAllowedUpdateUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-123"));
        assertTrue(ApkUpdateInstaller.isAllowedUpdateUrl(
                "https://release-assets.githubusercontent.com/asset.apk"));

        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl("http://github.com/a.apk"));
        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl("https://evil.example/RoxController.apk"));
        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl("https://github.com.evil.example/a.apk"));
        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl("https://localhost/a.apk"));
        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl(""));
        assertFalse(ApkUpdateInstaller.isAllowedUpdateUrl(null));
    }

    @Test
    public void pendingUserActionNullAbortsAndCleanupHandleIsIdempotent() {
        assertTrue(ApkUpdateInstaller.shouldAbortOnPendingUserAction(null));
        assertFalse(ApkUpdateInstaller.shouldAbortOnPendingUserAction(new Object()));

        AtomicInteger runs = new AtomicInteger();
        ApkUpdateInstaller.InstallSessionHandle h = new ApkUpdateInstaller.InstallSessionHandle(runs::incrementAndGet);
        assertTrue(h.finishOnce());
        assertFalse(h.finishOnce());
        h.cancel();
        assertEquals(1, runs.get());
    }

    @Test
    public void cleanupStaleUpdatesDeletesOnlyFilesInCacheDir() throws Exception {
        File dir = Files.createTempDirectory("rox-upd-test").toFile();
        try {
            File f1 = new File(dir, "RoxController-v0.12.0.apk");
            File f2 = new File(dir, "partial.tmp");
            assertTrue(f1.createNewFile());
            assertTrue(f2.createNewFile());
            int deleted = ApkUpdateInstaller.cleanupStaleUpdatesInDir(dir);
            assertEquals(2, deleted);
            assertFalse(f1.exists());
            assertFalse(f2.exists());
            assertEquals(0, ApkUpdateInstaller.cleanupStaleUpdatesInDir(new File(dir, "missing")));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    @Test
    public void tvdVersionBehindDetectionHandlesActiveAndFallbackModes() {
        assertTrue(AppUpdateChecker.isTvdOutdated("0.12.0", "0.13.0"));
        assertFalse(AppUpdateChecker.isTvdOutdated("0.13.0", "0.13.0"));
        assertFalse(AppUpdateChecker.isTvdOutdated("0.14.0", "0.13.0"));
        // Empty tvdVersion (x86_64 emulator / pure-Java fallback) must not nag
        assertFalse(AppUpdateChecker.isTvdOutdated("", "0.13.0"));
        assertFalse(AppUpdateChecker.isTvdOutdated(null, "0.13.0"));

        // Combined check triggers if either APK or active tvd is behind
        assertTrue(AppUpdateChecker.isTvOrTvdOutdated("0.12.0", "0.12.0", "0.11.0", "0.13.0"));
        assertTrue(AppUpdateChecker.isTvOrTvdOutdated("0.12.0", "0.13.0", "", "0.13.0"));
        assertFalse(AppUpdateChecker.isTvOrTvdOutdated("0.13.0", "0.13.0", "", "0.13.0"));
        assertFalse(AppUpdateChecker.isTvOrTvdOutdated("0.13.0", "0.13.0", "0.13.0", "0.13.0"));
    }

    @Test
    public void quickUpdaterDeploysArmTvdAndSkipsOnX86WithoutTouchingConfigOrAiProvider() {
        List<String> armOps = new ArrayList<>();
        TvQuickUpdater.UpdateResult armRes = TvQuickUpdater.runUpdate(new TvQuickUpdater.Ops() {
            @Override public void connect() { armOps.add("connect"); }
            @Override public String readAbi() { return "armeabi-v7a"; }
            @Override public TvQuickUpdater.TvArtifacts fetchArtifacts(String tvd, TvQuickUpdater.ProgressListener p) {
                armOps.add("fetch:" + tvd);
                return new TvQuickUpdater.TvArtifacts(new Object(), new Object(), "0.13.0", "bundled");
            }
            @Override public void deployTvd(String tvd, Object f, TvQuickUpdater.ProgressListener p) {
                armOps.add("deploy:" + tvd);
            }
            @Override public String installLauncher(Object f, String ver, TvQuickUpdater.ProgressListener p) {
                armOps.add("install:" + ver);
                return "0.13.0";
            }
            @Override public void restartLauncher(TvQuickUpdater.ProgressListener p) { armOps.add("restart"); }
            @Override public void close() { armOps.add("close"); }
        }, null);
        assertTrue(armRes.ok);
        assertEquals("0.13.0", armRes.version);
        assertEquals("tvd-armv7", armRes.tvdAsset);
        assertEquals(List.of("connect", "fetch:tvd-armv7", "deploy:tvd-armv7", "install:0.13.0", "restart", "close"), armOps);

        List<String> x86Ops = new ArrayList<>();
        TvQuickUpdater.UpdateResult x86Res = TvQuickUpdater.runUpdate(new TvQuickUpdater.Ops() {
            @Override public void connect() { x86Ops.add("connect"); }
            @Override public String readAbi() { return "x86_64"; }
            @Override public TvQuickUpdater.TvArtifacts fetchArtifacts(String tvd, TvQuickUpdater.ProgressListener p) {
                x86Ops.add("fetch:" + tvd);
                return new TvQuickUpdater.TvArtifacts(new Object(), null, "0.13.0", "bundled");
            }
            @Override public void deployTvd(String tvd, Object f, TvQuickUpdater.ProgressListener p) {
                x86Ops.add("deploy:" + tvd);
            }
            @Override public String installLauncher(Object f, String ver, TvQuickUpdater.ProgressListener p) {
                x86Ops.add("install:" + ver);
                return "0.13.0";
            }
            @Override public void restartLauncher(TvQuickUpdater.ProgressListener p) { x86Ops.add("restart"); }
            @Override public void close() { x86Ops.add("close"); }
        }, null);
        assertTrue(x86Res.ok);
        assertEquals("", x86Res.tvdAsset);
        assertEquals(List.of("connect", "fetch:", "install:0.13.0", "restart", "close"), x86Ops);

        TvQuickUpdater.UpdateResult errRes = TvQuickUpdater.runUpdate(new TvQuickUpdater.Ops() {
            @Override public void connect() throws IOException { throw new IOException("connection refused"); }
            @Override public String readAbi() { return ""; }
            @Override public TvQuickUpdater.TvArtifacts fetchArtifacts(String tvd, TvQuickUpdater.ProgressListener p) { return null; }
            @Override public void deployTvd(String tvd, Object f, TvQuickUpdater.ProgressListener p) {}
            @Override public String installLauncher(Object f, String ver, TvQuickUpdater.ProgressListener p) { return ""; }
            @Override public void restartLauncher(TvQuickUpdater.ProgressListener p) {}
            @Override public void close() {}
        }, null);
        assertFalse(errRes.ok);
        assertTrue(errRes.message.contains("Enable Network/Wireless Debugging"));
    }
}
