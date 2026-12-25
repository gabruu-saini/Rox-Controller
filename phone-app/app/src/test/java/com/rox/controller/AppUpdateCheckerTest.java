package com.rox.controller;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AppUpdateCheckerTest {

    private static final class FakePrefs implements AppUpdateChecker.Prefs {
        final Map<String, Object> map = new HashMap<>();

        @Override public long getLong(String k, long def) { return (Long) map.getOrDefault(k, def); }
        @Override public void putLong(String k, long v) { map.put(k, v); }
        @Override public String getString(String k, String def) { return (String) map.getOrDefault(k, def); }
        @Override public void putString(String k, String v) { map.put(k, v); }
        @Override public boolean getBoolean(String k, boolean def) { return (Boolean) map.getOrDefault(k, def); }
        @Override public void putBoolean(String k, boolean v) { map.put(k, v); }
    }

    @Test
    public void semverComparisonHandlesLeadingVMultiDigitAndMalformed() {
        assertEquals(Integer.valueOf(-1), AppUpdateChecker.compareSemver("0.11.0", "0.12.0"));
        assertEquals(Integer.valueOf(-1), AppUpdateChecker.compareSemver("0.10.7", "0.11.0"));
        assertEquals(Integer.valueOf(1), AppUpdateChecker.compareSemver("v1.0.0", "0.14.0"));
        assertEquals(Integer.valueOf(0), AppUpdateChecker.compareSemver("v0.12.0", "0.12.0"));
        assertEquals(Integer.valueOf(0), AppUpdateChecker.compareSemver("0.12.0-subpr4", "0.12.0"));
        assertEquals(Integer.valueOf(1), AppUpdateChecker.compareSemver("0.12.10", "0.12.2"));
        assertNull(AppUpdateChecker.compareSemver("nightly", "0.12.0"));
        assertFalse(AppUpdateChecker.isNewer("invalid", "0.11.0"));
    }

    @Test
    public void parsesWhatsNewAndBulletFallback() {
        String withWhatsNew = "## What's New\n"
                + "- ⚡ **Faster remote** (`abc1234`)\n"
                + "- 🔐 Encrypted credentials\n\n"
                + "## Technical Changelog\n"
                + "- Internal refactor (deadbeef)\n";
        AppUpdateChecker.ReleaseNotes n1 = AppUpdateChecker.parseReleaseNotes(withWhatsNew);
        assertTrue(n1.friendlySummary.contains("Faster remote"));
        assertTrue(n1.friendlySummary.contains("Encrypted credentials"));
        assertFalse(n1.friendlySummary.contains("abc1234"));
        assertFalse(n1.friendlySummary.contains("Internal refactor"));
        assertTrue(n1.fullDetails.contains("Technical Changelog"));

        String noWhatsNew = "### Changes\n"
                + "- Added QR pairing (1234567)\n"
                + "- Added **TV Settings** dialog\n"
                + "- Hardened auth\n"
                + "- Improved latency\n"
                + "- Extra fifth bullet\n";
        AppUpdateChecker.ReleaseNotes n2 = AppUpdateChecker.parseReleaseNotes(noWhatsNew);
        assertTrue(n2.friendlySummary.contains("Added QR pairing"));
        assertFalse(n2.friendlySummary.contains("1234567"));
        assertFalse(n2.friendlySummary.contains("Extra fifth bullet"));
        assertTrue(n2.fullDetails.contains("Extra fifth bullet"));
    }

    @Test
    public void releaseJsonIgnoresDraftsPrereleasesAndHttpAssets() {
        String draftJson = "{\"draft\":true,\"tag_name\":\"v0.12.0\",\"assets\":[]}";
        assertNull(AppUpdateChecker.parseReleaseJson(draftJson));

        String preJson = "{\"prerelease\":true,\"tag_name\":\"v0.12.0-rc1\",\"assets\":[]}";
        assertNull(AppUpdateChecker.parseReleaseJson(preJson));

        String validJson = "{"
                + "\"tag_name\":\"v0.12.0\","
                + "\"html_url\":\"https://github.com/gabruu-saini/Rox-Controller/releases/tag/v0.12.0\","
                + "\"body\":\"## What's New\\n- ✨ Big update\","
                + "\"assets\":["
                + "  {\"name\":\"RoxController-v0.12.0.apk\",\"browser_download_url\":\"http://insecure.example/a.apk\"},"
                + "  {\"name\":\"RoxControllerTV-v0.12.0.apk\",\"browser_download_url\":\"https://example.com/tv.apk\"},"
                + "  {\"name\":\"RoxController-v0.12.0.apk\",\"browser_download_url\":\"https://example.com/phone.apk\"},"
                + "  {\"name\":\"SHA256SUMS.txt\",\"browser_download_url\":\"https://example.com/SHA256SUMS.txt\"}"
                + "]}";
        AppUpdateChecker.ReleaseInfo info = AppUpdateChecker.parseReleaseJson(validJson);
        assertNotNull(info);
        assertEquals("v0.12.0", info.tagName);
        assertEquals("RoxController-v0.12.0.apk", info.apkName);
        assertEquals("https://example.com/phone.apk", info.apkUrl);
        assertEquals("https://example.com/SHA256SUMS.txt", info.sha256SumsUrl);
    }

    @Test
    public void sha256VerificationFailsClosedOnMismatchOrMissingEntry() throws Exception {
        byte[] payload = "rox-verified-apk-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b & 0xff));

        String sums = hex + "  RoxController-v0.12.0.apk\n"
                + "0".repeat(64) + "  RoxControllerTV-v0.12.0.apk\n";
        assertEquals(hex.toString(), AppUpdateChecker.parseExpectedSha256(sums, "RoxController-v0.12.0.apk"));
        assertTrue(AppUpdateChecker.verifySha256ConstantTime(digest, hex.toString()));

        // Tampered byte fails closed
        byte[] tampered = digest.clone();
        tampered[0] ^= 0x01;
        assertFalse(AppUpdateChecker.verifySha256ConstantTime(tampered, hex.toString()));

        // Missing file entry or missing SHA256SUMS fails closed
        assertNull(AppUpdateChecker.parseExpectedSha256(sums, "Missing.apk"));
        assertNull(AppUpdateChecker.parseExpectedSha256("", "RoxController-v0.12.0.apk"));
        assertFalse(AppUpdateChecker.verifySha256ConstantTime(digest, "not-a-hash"));
    }

    @Test
    public void throttleIgnoreOnceAndIgnoreForeverBehaveCorrectly() {
        String sampleRelease = "{\"tag_name\":\"v0.12.0\",\"body\":\"## What's New\\n- ✨ New\",\"assets\":[]}";
        FakePrefs prefs = new FakePrefs();
        AtomicLong now = new AtomicLong(1_000_000_000L);
        AtomicInteger calls = new AtomicInteger(0);
        AppUpdateChecker checker = new AppUpdateChecker(url -> {
            calls.incrementAndGet();
            return sampleRelease;
        }, now::get, prefs);

        // First startup check hits network
        AppUpdateChecker.CheckResult r1 = checker.checkForUpdate("0.11.0", false);
        assertEquals(AppUpdateChecker.Status.UPDATE_AVAILABLE, r1.status);
        assertEquals(1, calls.get());

        // Within 24h: throttled (zero extra network calls)
        now.addAndGet(60_000L);
        AppUpdateChecker.CheckResult r2 = checker.checkForUpdate("0.11.0", false);
        assertEquals(AppUpdateChecker.Status.THROTTLED, r2.status);
        assertEquals(1, calls.get());

        // After 24h, Not Now ignores v0.12.0 on auto-check
        checker.ignoreOnce("v0.12.0");
        now.addAndGet(AppUpdateChecker.CHECK_INTERVAL_MS + 1L);
        AppUpdateChecker.CheckResult r3 = checker.checkForUpdate("0.11.0", false);
        assertEquals(AppUpdateChecker.Status.IGNORED_VERSION, r3.status);
        assertEquals(2, calls.get());

        // Manual check bypasses both throttle and ignored version
        AppUpdateChecker.CheckResult r4 = checker.checkForUpdate("0.11.0", true);
        assertEquals(AppUpdateChecker.Status.UPDATE_AVAILABLE, r4.status);
        assertEquals(3, calls.get());

        // Don't ask again blocks automatic checks with ZERO network calls
        checker.setIgnoreForever(true);
        now.addAndGet(AppUpdateChecker.CHECK_INTERVAL_MS * 2L);
        AppUpdateChecker.CheckResult r5 = checker.checkForUpdate("0.11.0", false);
        assertEquals(AppUpdateChecker.Status.MUTED_FOREVER, r5.status);
        assertEquals(3, calls.get());

        // Manual check still works even while muted forever
        AppUpdateChecker.CheckResult r6 = checker.checkForUpdate("0.11.0", true);
        assertEquals(AppUpdateChecker.Status.UPDATE_AVAILABLE, r6.status);
        assertEquals(4, calls.get());
    }

    @Test
    public void detectsTvLauncherOutdatedOnlyWhenBehind() {
        assertTrue(AppUpdateChecker.isTvOutdated("0.11.0", "0.12.0"));
        assertTrue(AppUpdateChecker.isTvOutdated("0.10.7", "0.11.0"));
        assertFalse(AppUpdateChecker.isTvOutdated("0.12.0", "0.12.0"));
        assertFalse(AppUpdateChecker.isTvOutdated("0.13.0", "0.12.0"));
        assertFalse(AppUpdateChecker.isTvOutdated("", "0.12.0"));
        assertFalse(AppUpdateChecker.isTvOutdated(null, "0.12.0"));
        assertFalse(AppUpdateChecker.isTvOutdated("unknown", "0.12.0"));
    }
}
