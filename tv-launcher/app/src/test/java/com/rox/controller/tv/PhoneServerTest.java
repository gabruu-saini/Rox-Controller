package com.rox.controller.tv;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PhoneServerTest {

    @Test
    public void parseFocusedPkgHandlesCurrentFocusAndFocusedAppFallback() {
        String winFocus = "  mCurrentFocus=Window{1f1a590 u0 com.rox.controller.tv/com.rox.controller.tv.HomeActivity}\n";
        assertEquals("com.rox.controller.tv", PhoneServer.parseFocusedPkg(winFocus));

        String winFallback = "  mCurrentFocus=null\n"
                + "  mFocusedApp=ActivityRecord{141826687 u0 com.plexapp.android/.MainActivityDefault t8}\n";
        assertEquals("com.plexapp.android", PhoneServer.parseFocusedPkg(winFallback));

        assertEquals("", PhoneServer.parseFocusedPkg("  mCurrentFocus=null\n"));
        assertEquals("", PhoneServer.parseFocusedPkg(""));
    }

    @Test
    public void shortResourceIdFiltersObfuscatedAndTruncates() {
        assertEquals("", PhoneServer.shortResourceId("com.android.vending:id/0_resource_name_obfuscated"));
        assertEquals("", PhoneServer.shortResourceId("0_resource_name_obfuscated"));
        assertEquals("", PhoneServer.shortResourceId("  "));
        assertEquals("homeUrlInput", PhoneServer.shortResourceId("net.mrowser:id/homeUrlInput"));
        assertEquals("very_long_resource_identifier_na",
                PhoneServer.shortResourceId("com.example:id/very_long_resource_identifier_name_over_32"));
    }

    @Test
    public void parseOverlaySpecValidatesModeBoundsAndSanitizesText() {
        assertNull(PhoneServer.parseOverlaySpec("bogus", "t", "d", "50", "x"));
        assertNull(PhoneServer.parseOverlaySpec("", "t", "d", "50", "x"));

        StatusOverlay.Spec setup = PhoneServer.parseOverlaySpec(
                " SETUP ",
                "Rox\n\tSetup  " + "A".repeat(80),
                "Configuring\r\n" + "B".repeat(120),
                "145",
                "ignored");
        assertNotNull(setup);
        assertEquals("setup", setup.mode);
        assertEquals(48, setup.title.length());
        assertEquals(96, setup.detail.length());
        assertEquals(100, setup.pct);

        StatusOverlay.Spec setupLow = PhoneServer.parseOverlaySpec("setup", "Title", "Detail", "-12", "");
        assertNotNull(setupLow);
        assertEquals(0, setupLow.pct);

        StatusOverlay.Spec setupBadPct = PhoneServer.parseOverlaySpec("setup", "Title", "Detail", "abc", "");
        assertNotNull(setupBadPct);
        assertEquals(-1, setupBadPct.pct);

        StatusOverlay.Spec ai = PhoneServer.parseOverlaySpec("ai", "", "", "", "  Thinking\n\u0007 " + "X".repeat(100));
        assertNotNull(ai);
        assertEquals("ai", ai.mode);
        assertEquals(64, ai.text.length());
        assertEquals("Thinking X", ai.text.substring(0, 10));

        StatusOverlay.Spec clr = PhoneServer.parseOverlaySpec("clear", "", "", "", "");
        assertNotNull(clr);
        assertEquals("clear", clr.mode);
    }

    @Test
    public void extractAuthTokenDualAcceptsAndFallsThroughOnEmpty() {
        Map<String, String> h1 = new HashMap<>();
        h1.put("x-rox-token", "rox");
        h1.put("x-token", "legacy");
        Map<String, String> q = new HashMap<>();
        q.put("t", "query");
        assertEquals("rox", PhoneServer.extractAuthToken(h1, q));

        Map<String, String> h2 = new HashMap<>();
        h2.put("x-rox-token", "");
        h2.put("x-token", "legacy");
        assertEquals("legacy", PhoneServer.extractAuthToken(h2, q));

        Map<String, String> h3 = new HashMap<>();
        h3.put("x-rox-token", "");
        h3.put("x-token", "");
        assertEquals("query", PhoneServer.extractAuthToken(h3, q));

        Map<String, String> qEmpty = new HashMap<>();
        qEmpty.put("t", "");
        assertNull(PhoneServer.extractAuthToken(h3, qEmpty));
    }

    @Test
    public void containsTokenConstantTimeMatchesExactValuesOnly() {
        Set<String> tokens = new HashSet<>(Arrays.asList("alpha-111", "beta-222"));
        assertTrue(PhoneServer.containsTokenConstantTime(tokens, "alpha-111"));
        assertTrue(PhoneServer.containsTokenConstantTime(tokens, "beta-222"));
        assertFalse(PhoneServer.containsTokenConstantTime(tokens, "alpha-112"));
        assertFalse(PhoneServer.containsTokenConstantTime(tokens, ""));
        assertFalse(PhoneServer.containsTokenConstantTime(tokens, null));
    }

    @Test
    public void qrOtpExpirySingleUseAndRateLimits() {
        QrOtpManager mgr = new QrOtpManager();
        long t0 = 1_000_000L;

        // Single-use & exact match
        String otp1 = mgr.generate(t0);
        assertEquals(22, otp1.length()); // 128-bit base64url no padding
        assertEquals(QrOtpManager.Result.OK, mgr.verifyAndConsume(otp1, "10.0.0.1", t0 + 10_000L));
        // Replaying the same OTP immediately fails
        assertEquals(QrOtpManager.Result.EXPIRED, mgr.verifyAndConsume(otp1, "10.0.0.1", t0 + 11_000L));

        // 120s TTL expiry
        String otp2 = mgr.generate(t0 + 20_000L);
        assertEquals(QrOtpManager.Result.EXPIRED,
                mgr.verifyAndConsume(otp2, "10.0.0.2", t0 + 20_000L + QrOtpManager.TTL_MS));

        // Per-IP rate limit lockout (5 fails -> RATE_LIMITED)
        QrOtpManager ipMgr = new QrOtpManager();
        String ipOtp = ipMgr.generate(t0);
        for (int i = 0; i < QrOtpManager.MAX_IP_FAILS - 1; i++) {
            assertEquals(QrOtpManager.Result.INVALID, ipMgr.verifyAndConsume("wrong-" + i, "192.168.1.10", t0 + 100L));
        }
        assertEquals(QrOtpManager.Result.RATE_LIMITED, ipMgr.verifyAndConsume("wrong-final", "192.168.1.10", t0 + 100L));
        // Even valid OTP from locked IP stays blocked during window
        assertEquals(QrOtpManager.Result.RATE_LIMITED, ipMgr.verifyAndConsume(ipOtp, "192.168.1.10", t0 + 200L));
        // Different IP can still succeed before global cap
        assertEquals(QrOtpManager.Result.OK, ipMgr.verifyAndConsume(ipOtp, "192.168.1.11", t0 + 200L));

        // Global rate limit lockout (15 fails across distinct IPs -> RATE_LIMITED)
        QrOtpManager gMgr = new QrOtpManager();
        String gOtp = gMgr.generate(t0);
        for (int i = 0; i < QrOtpManager.MAX_GLOBAL_FAILS - 1; i++) {
            assertEquals(QrOtpManager.Result.INVALID, gMgr.verifyAndConsume("bad", "10.0.0." + (i + 1), t0 + 100L));
        }
        assertEquals(QrOtpManager.Result.RATE_LIMITED, gMgr.verifyAndConsume("bad", "10.0.0.99", t0 + 100L));
        assertEquals(QrOtpManager.Result.RATE_LIMITED, gMgr.verifyAndConsume(gOtp, "10.0.0.200", t0 + 200L));
    }

    @Test
    public void isSafeWebUrlAllowsOnlyCleanHttpAndHttps() {
        assertTrue(PhoneServer.isSafeWebUrl("https://example.com/article"));
        assertTrue(PhoneServer.isSafeWebUrl("http://docs.example.org/guide"));
        assertTrue(PhoneServer.isSafeWebUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s"));
        assertTrue(PhoneServer.isSafeWebUrl("https://example.com/path?a=1&b=2"));
        assertFalse(PhoneServer.isSafeWebUrl("file:///etc/passwd"));
        assertFalse(PhoneServer.isSafeWebUrl("javascript:alert(1)"));
        assertFalse(PhoneServer.isSafeWebUrl("intent://foo"));
        assertFalse(PhoneServer.isSafeWebUrl("content://foo"));
        assertFalse(PhoneServer.isSafeWebUrl("data:text/plain,hi"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a;id"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a&&b"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a\\b"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a|cat"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/`id`"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/$HOME"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/<tag>"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a\"b"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a'b"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a\nb"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a\u0000b"));
        assertFalse(PhoneServer.isSafeWebUrl("https://example.com/a b"));
        assertFalse(PhoneServer.isSafeWebUrl(""));
    }

    @Test
    public void parseWatchdogBodyUsesStrictGrammar() {
        assertEquals(Boolean.TRUE, PhoneServer.parseWatchdogBody("{\"enabled\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals(Boolean.FALSE, PhoneServer.parseWatchdogBody(" { \"enabled\" : false }\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody(null));
        assertNull(PhoneServer.parseWatchdogBody("".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":\"true\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":null}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":true,\"extra\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":true,\"enabled\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertNull(PhoneServer.parseWatchdogBody("{\"enabled\":true} x".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertFalse(PhoneServer.isOpenPath("/api/watchdog"));
        assertFalse(PhoneServer.isOpenPath("/internal/watchdog"));
        assertFalse(PhoneServer.isOpenPath("/internal/watchdog-consent"));
        assertFalse(PhoneServer.isOpenPath("/internal/storage/destinations"));
        assertFalse(PhoneServer.isOpenPath("/internal/storage/save"));
        assertFalse(PhoneServer.isOpenPath("/api/brightness"));
        assertFalse(PhoneServer.isOpenPath("/internal/brightness"));
        assertFalse(PhoneServer.isOpenPath("/internal/brightness/overlay"));
    }

    @Test
    public void legacyBrightnessQueryValidationAndNoShellHelper() throws Exception {
        Map<String, String> okQ = new HashMap<>();
        okQ.put("key", "brightness");
        okQ.put("value", "128");
        Map<String, Integer> okC = new HashMap<>();
        okC.put("key", 1);
        okC.put("value", 1);
        assertTrue(PhoneServer.isLegacyBrightnessQueryValid(true, okC, okQ));
        assertFalse(PhoneServer.isLegacyBrightnessQueryValid(false, okC, okQ));

        Map<String, Integer> dupC = new HashMap<>(okC);
        dupC.put("value", 2);
        assertFalse(PhoneServer.isLegacyBrightnessQueryValid(true, dupC, okQ));

        Map<String, String> extraQ = new HashMap<>(okQ);
        extraQ.put("extra", "1");
        Map<String, Integer> extraC = new HashMap<>(okC);
        extraC.put("extra", 1);
        assertFalse(PhoneServer.isLegacyBrightnessQueryValid(true, extraC, extraQ));

        Map<String, String> badVal = new HashMap<>(okQ);
        badVal.put("value", "012");
        assertFalse(PhoneServer.isLegacyBrightnessQueryValid(true, okC, badVal));

        assertTrue(PhoneServer.describeBrightnessMessage(
                new BrightnessPolicy.Snapshot(50, BrightnessPolicy.Scope.DEFERRED,
                        BrightnessPolicy.Hardware.UNAVAILABLE, null, 1, 96)).contains("Applies on Rox Home"));

        String src = new String(java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/com/rox/controller/tv/PhoneServer.java")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertFalse("Old shell helper must be deleted", src.contains("brightnessWithFallback"));
        assertFalse("No shell screen_brightness write", src.contains("settings put system screen_brightness"));
        assertTrue(src.contains("\"roxStudio\", true"));
    }

    @Test
    public void lifecycleGateBlocksDelayedBootBindAfterStop() {
        PhoneServer.LifecycleGate gate = new PhoneServer.LifecycleGate();
        int gen = gate.startGen();
        boolean[] bound = {false};
        boolean[] cleared = {false};
        assertFalse(gate.isStopped());
        gate.stop(() -> cleared[0] = true);
        assertTrue(cleared[0]);
        assertTrue(gate.isStopped());
        assertFalse(gate.runIfActive(gen, () -> bound[0] = true));
        assertFalse("Delayed boot task must not re-bind after stop()", bound[0]);
    }
}
