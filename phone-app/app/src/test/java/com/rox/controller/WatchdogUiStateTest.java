package com.rox.controller;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class WatchdogUiStateTest {
    @Test public void mapsActiveOffFallbackPendingAndErrors() throws Exception {
        WatchdogUiState unreach = WatchdogUiState.from(new TvApi.ApiResponse(0, null, "refused"));
        assertFalse(unreach.canChange);
        assertEquals("Can’t reach TV", unreach.badge);

        WatchdogUiState oldTv = WatchdogUiState.from(new TvApi.ApiResponse(404, new JSONObject(), null));
        assertFalse(oldTv.canChange);
        assertEquals("Update the TV launcher", oldTv.badge);

        WatchdogUiState unauth = WatchdogUiState.from(new TvApi.ApiResponse(401, new JSONObject(), null));
        assertFalse(unauth.canChange);
        assertEquals("Pair the TV first", unauth.badge);

        WatchdogUiState fbOff = WatchdogUiState.from(new TvApi.ApiResponse(200, new JSONObject()
                .put("ok", true).put("enabled", false).put("active", false)
                .put("status", "tvd_unavailable_fallback"), null));
        assertFalse(fbOff.checked);
        assertFalse(fbOff.canChange);
        assertEquals(WatchdogUiState.FALLBACK_MSG, fbOff.badge);

        // Saved ON while tvd absent keeps toggle enabled so user can revoke consent!
        WatchdogUiState fbOn = WatchdogUiState.from(new TvApi.ApiResponse(200, new JSONObject()
                .put("ok", true).put("enabled", true).put("active", false)
                .put("status", "tvd_unavailable_fallback"), null));
        assertTrue(fbOn.checked);
        assertTrue(fbOn.canChange);
        assertEquals(WatchdogUiState.FALLBACK_MSG, fbOn.badge);

        WatchdogUiState activeUnsup = WatchdogUiState.from(new TvApi.ApiResponse(200, new JSONObject()
                .put("ok", true).put("enabled", true).put("active", true)
                .put("status", "active").put("last_check", JSONObject.NULL)
                .put("restores_count", 1).put("last_result", "home_restored")
                .put("home", "ok").put("auto_start", "unsupported"), null));
        assertTrue(activeUnsup.checked);
        assertTrue(activeUnsup.canChange);
        assertEquals("Active · Auto-start unsupported", activeUnsup.badge);
        assertTrue(activeUnsup.detail.contains("Never"));
        assertTrue(activeUnsup.detail.contains("Repairs: 1"));

        WatchdogUiState pending = WatchdogUiState.from(new TvApi.ApiResponse(503, new JSONObject()
                .put("ok", false).put("enabled", false).put("active", false)
                .put("status", "sync_pending"), null));
        assertEquals("Sync pending", pending.badge);
        assertTrue(pending.canChange);

        // Malformed enabled flag rejected cleanly.
        WatchdogUiState malformed = WatchdogUiState.from(new TvApi.ApiResponse(200, new JSONObject()
                .put("ok", true).put("enabled", "yes"), null));
        assertFalse(malformed.canChange);
        assertEquals("Check failed", malformed.badge);
    }
}
