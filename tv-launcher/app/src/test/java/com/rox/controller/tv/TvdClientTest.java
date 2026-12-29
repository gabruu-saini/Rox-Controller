package com.rox.controller.tv;

import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TvdClientTest {

    @Test
    public void probeParsesVersionAndShellOpsAndFallsBackWhenOffline() {
        TvdClient online = new TvdClient(8080, "sec", (m, p, b, s, port) ->
                new TvdClient.HttpResp(200, "{\"ok\":true,\"version\":\"0.13.0\",\"shellOps\":true}"), 0);
        TvdClient.PingInfo info = online.probe(true);
        assertTrue(info.reachable);
        assertTrue(info.shellOps);
        assertEquals("0.13.0", info.version);
        assertEquals("0.13.0", online.tvdVersion());
        assertTrue(AndroidTvSettingsStore.computeHasLocalAdb(online.hasShellOps(), false));

        TvdClient offline = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            throw new IOException("connection refused");
        }, 0);
        assertFalse(offline.isReachable());
        assertFalse(offline.hasShellOps());
        assertEquals("", offline.tvdVersion());
        assertFalse(offline.forceStop("com.netflix.ninja").handled);
        assertFalse(AndroidTvSettingsStore.computeHasLocalAdb(false, false));
        assertTrue(AndroidTvSettingsStore.computeHasLocalAdb(false, true));
    }

    @Test
    public void fallsBackOn404AndOlderTvdButPreserves400And403Rejections() {
        // Older v0.12.0 tvd without shellOps flag
        TvdClient legacy = new TvdClient(8080, "sec", (m, p, b, s, port) ->
                new TvdClient.HttpResp(200, "{\"ok\":true,\"daemon\":\"tvd\"}"), 0);
        assertFalse(legacy.hasShellOps());
        assertFalse(legacy.trimCaches().handled);

        // New ping, but 404 on internal route -> triggers ADB fallback
        TvdClient missingRoute = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"version\":\"0.13.0\",\"shellOps\":true}");
            }
            return new TvdClient.HttpResp(404, "not found");
        }, 0);
        assertFalse(missingRoute.forceStop("com.netflix.ninja").handled);
        assertFalse(missingRoute.dumpsys("media_session").handled);

        // Policy rejection 403/400 -> handled=true, ok=false (no ADB bypass!)
        TvdClient policy = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"version\":\"0.13.0\",\"shellOps\":true}");
            }
            if ("/internal/force-stop".equals(p)) {
                return new TvdClient.HttpResp(403, "{\"ok\":false,\"error\":\"protected\"}");
            }
            return new TvdClient.HttpResp(400, "{\"ok\":false,\"error\":\"bad\"}");
        }, 0);
        TvdClient.Result r403 = policy.forceStop("android");
        assertTrue(r403.handled);
        assertFalse(r403.ok);
        assertEquals(403, r403.code);

        TvdClient.Result r400 = policy.power("wipe");
        assertTrue(r400.handled);
        assertFalse(r400.ok);
        assertEquals(400, r400.code);
    }

    @Test
    public void ioErrorOnActionMarksDownAndFallsBack() {
        AtomicInteger calls = new AtomicInteger();
        TvdClient flaky = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            calls.incrementAndGet();
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"version\":\"0.13.0\",\"shellOps\":true}");
            }
            throw new IOException("socket reset");
        }, 60_000L);
        TvdClient.Result res = flaky.trimCaches();
        assertFalse(res.handled);
        assertEquals("", flaky.tvdVersion());
        assertEquals(2, calls.get());
    }

    @Test
    public void killOneValidationEnforcesProtectedAndValidPackageNames() {
        assertEquals(400, PhoneServer.validateKillOnePackage(""));
        assertEquals(403, PhoneServer.validateKillOnePackage("android"));
        assertEquals(400, PhoneServer.validateKillOnePackage("com.bad;rm"));
        assertEquals(403, PhoneServer.validateKillOnePackage("com.rox.controller.tv"));
        assertEquals(403, PhoneServer.validateKillOnePackage("com.rox.controller"));
        assertEquals(403, PhoneServer.validateKillOnePackage("com.android.systemui"));
        assertEquals(403, PhoneServer.validateKillOnePackage("com.google.android.gms"));
        assertEquals(0, PhoneServer.validateKillOnePackage("com.netflix.ninja"));
        assertEquals(0, PhoneServer.validateKillOnePackage("in.startv.hotstar"));
    }

    @Test
    public void strictCapabilitiesAndHybridGateForWatchdogAndStorage() {
        TvdClient capClient = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"tvd\",\"version\":\"0.14.0\",\"shellOps\":true,\"homeWatchdog\":true,\"storageSave\":true}");
            }
            if ("/internal/watchdog".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"enabled\":false,\"active\":false,\"status\":\"off\"}");
            }
            if ("/internal/storage/destinations".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"destinations\":[\"download\",\"pictures\"]}");
            }
            return new TvdClient.HttpResp(404, "not found");
        }, (path, headers, len, body, port, tracker) -> {
            assertEquals("/internal/storage/save", path);
            assertEquals("download", headers.get("X-Rox-Destination"));
            assertEquals("6c616b652e6a7067", headers.get("X-Rox-Filename-Hex"));
            assertEquals(3L, len);
            return new TvdClient.HttpResp(200, "{\"ok\":true,\"destination\":\"download\",\"name\":\"lake.jpg\",\"bytes\":3}");
        }, 0);

        // Before hybrid mode is activated, new feature calls stay unhandled.
        assertFalse(capClient.getWatchdog().handled);
        assertFalse(capClient.storageDestinations().handled);

        capClient.setHybridActive(true);
        TvdClient.PingInfo info = capClient.probe(true);
        assertTrue(info.validDaemon);
        assertTrue(info.homeWatchdog);
        assertTrue(info.storageSave);
        assertTrue(capClient.getWatchdog().ok);
        assertTrue(capClient.storageDestinations().ok);
        TvdClient.Result saved = capClient.saveStorage("download", "lake.jpg", 3,
                new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}), null);
        assertTrue(saved.ok);

        // Wrong daemon identity or string flags must never enable capabilities.
        TvdClient bogus = new TvdClient(8080, "sec", (m, p, b, s, port) ->
                new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"other\",\"homeWatchdog\":\"true\",\"storageSave\":true}"), 0);
        bogus.setHybridActive(true);
        assertFalse(bogus.probe(true).homeWatchdog);
        assertFalse(bogus.probe(true).storageSave);
        assertFalse(bogus.getWatchdog().handled);

        // Uncertain upload marks down and preserves uncertain flag.
        TvdClient uncertain = new TvdClient(8080, "sec", (m, p, b, s, port) ->
                new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"tvd\",\"homeWatchdog\":false,\"storageSave\":true}"),
                (path, headers, len, body, port, tracker) -> new TvdClient.HttpResp(-1, "", true), 60_000L);
        uncertain.setHybridActive(true);
        TvdClient.Result ur = uncertain.saveStorage("download", "a.jpg", 1,
                new java.io.ByteArrayInputStream(new byte[]{7}), null);
        assertTrue(ur.handled);
        assertFalse(ur.ok);
        assertTrue(ur.uncertain);
        assertEquals("", uncertain.tvdVersion());
    }

    @Test
    public void brightnessV1StrictPingAndUncertainTransportHandling() {
        TvdClient old = new TvdClient(8080, "sec", (m, p, b, s, port) ->
                new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"tvd\",\"shellOps\":true,\"brightnessV1\":\"true\"}"), 0);
        old.setHybridActive(true);
        assertFalse(old.hasBrightnessV1());
        assertFalse(old.setBrightness(128).handled);
        assertFalse(old.resetBrightness().handled);
        assertFalse(old.grantBrightnessOverlay().handled);

        TvdClient good = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            assertEquals("sec", s);
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200,
                        "{\"ok\":true,\"daemon\":\"tvd\",\"version\":\"0.14.0\",\"shellOps\":true,\"brightnessV1\":true}");
            }
            if ("/internal/brightness".equals(p)) {
                if ("{\"value\":128}".equals(b)) {
                    return new TvdClient.HttpResp(200, "{\"ok\":true,\"value\":128,\"systemValue\":192,\"mode\":0}");
                }
                if ("{\"reset\":true}".equals(b)) {
                    return new TvdClient.HttpResp(200, "{\"ok\":true,\"released\":true}");
                }
            }
            if ("/internal/brightness/overlay".equals(p) && "{\"allow\":true}".equals(b)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true}");
            }
            return new TvdClient.HttpResp(400, "{\"ok\":false,\"error\":\"bad\"}");
        }, 0);
        good.setHybridActive(true);
        assertTrue(good.hasBrightnessV1());
        assertTrue(good.setBrightness(128).ok);
        assertTrue(good.resetBrightness().ok);
        assertTrue(good.grantBrightnessOverlay().ok);

        // Wrong systemValue or mode must become uncertain
        TvdClient badReply = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"daemon\":\"tvd\",\"brightnessV1\":true}");
            }
            return new TvdClient.HttpResp(200, "{\"ok\":true,\"value\":128,\"systemValue\":50,\"mode\":1}");
        }, 0);
        badReply.setHybridActive(true);
        TvdClient.Result br = badReply.setBrightness(128);
        assertTrue(br.handled);
        assertFalse(br.ok);
        assertTrue(br.uncertain);

        // IOException on mutating brightness RPC returns uncertain and marks down
        TvdClient ioErr = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"daemon\":\"tvd\",\"brightnessV1\":true}");
            }
            throw new IOException("timeout");
        }, 60_000L);
        ioErr.setHybridActive(true);
        TvdClient.Result ir = ioErr.setBrightness(128);
        assertTrue(ir.handled && ir.uncertain && !ir.ok);

        // Non-blocking cached getter never triggers transport probe.
        AtomicInteger probeCalls = new AtomicInteger();
        TvdClient cached = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            probeCalls.incrementAndGet();
            return new TvdClient.HttpResp(200, "{\"ok\":true,\"daemon\":\"tvd\",\"version\":\"0.14.0\",\"brightnessV1\":true}");
        }, 0);
        cached.setHybridActive(true);
        assertFalse(cached.hasBrightnessV1Cached());
        assertEquals(0, probeCalls.get());
        assertTrue(cached.probe(true).brightnessV1);
        assertTrue(cached.hasBrightnessV1Cached());
        assertEquals(1, probeCalls.get());

        // HTTP 503 uncertain preserves code=503, uncertain=true, and keeps daemon marked reachable.
        TvdClient u503 = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            if ("/internal/ping".equals(p)) {
                return new TvdClient.HttpResp(200, "{\"ok\":true,\"daemon\":\"tvd\",\"version\":\"0.14.0\",\"brightnessV1\":true}");
            }
            if ("{\"value\":128}".equals(b)) {
                return new TvdClient.HttpResp(503, "{\"ok\":false,\"error\":\"uncertain\"}");
            }
            return new TvdClient.HttpResp(503, "{\"ok\":false,\"error\":\"busy\"}");
        }, 60_000L);
        u503.setHybridActive(true);
        TvdClient.Result r503u = u503.setBrightness(128);
        assertTrue(r503u.handled);
        assertFalse(r503u.ok);
        assertEquals(503, r503u.code);
        assertTrue(r503u.uncertain);
        assertEquals("0.14.0", u503.tvdVersion());
        TvdClient.Result r503b = u503.setBrightness(100);
        assertEquals(503, r503b.code);
        assertFalse(r503b.uncertain);
    }

    @Test
    public void malformedHttpStatusParsingAndUncheckedProbeExceptionHandledCleanly() throws Exception {
        for (String raw : new String[]{
                "HTTP/1.1 ABC OK\r\n\r\n{}",
                "HTTP/1.1\r\n\r\n{}",
                "HTTP/1.1 999 BAD\r\n\r\n{}",
                "HTTP/1.1 099 LOW\r\n\r\n{}",
                "HTTP/1.1 +200 OK\r\n\r\n{}",
                "HTTP/1.1 0200 OK\r\n\r\n{}",
                "HTTP/1.1 -200 OK\r\n\r\n{}",
                "HTTP/1.1 \u0662\u0660\u0660 OK\r\n\r\n{}",
                "HTTP/1.1 20 OK\r\n\r\n{}",
                "HTTP/1.1 +20 OK\r\n\r\n{}"
        }) {
            java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(
                    raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            boolean threwIo = false;
            try {
                TvdClient.readBoundedHttpResp(in, 4096);
            } catch (IOException expected) {
                threwIo = true;
            }
            assertTrue("Expected IOException for malformed status: " + raw, threwIo);
        }

        java.io.ByteArrayInputStream okIn = new java.io.ByteArrayInputStream(
                "HTTP/1.1 200 OK\r\n\r\n{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        TvdClient.HttpResp ok = TvdClient.readBoundedHttpResp(okIn, 4096);
        assertEquals(200, ok.code);
        assertEquals("{\"ok\":true}", ok.body);

        TvdClient unchecked = new TvdClient(8080, "sec", (m, p, b, s, port) -> {
            throw new NumberFormatException("malformed status code");
        }, 0);
        unchecked.setHybridActive(true);
        TvdClient.PingInfo info = unchecked.probe(true);
        assertFalse(info.reachable);
        assertEquals(0, info.status);
        assertFalse(unchecked.hasBrightnessV1());
    }
}
