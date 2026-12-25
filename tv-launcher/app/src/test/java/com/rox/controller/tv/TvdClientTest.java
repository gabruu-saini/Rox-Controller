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
}
