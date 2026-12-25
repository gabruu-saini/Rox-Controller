package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.*;

public class DiagnosticRedactorTest {
    private static final String CANARY = "NotRealForDiagnostics0123456789";
    private static final String MAC = "02:ab:CD:45:67:89";

    private static void checkBoth(String value) throws Exception {
        DiagnosticLog log = new DiagnosticLog();
        log.event(value);
        String json = DiagnosticRedactor.redact(new JSONObject().put("sample", value)
                .put("version", "0.13.1").toString());
        assertEquals("0.13.1", new JSONObject(json).getString("version"));
        assertFalse(json.contains(CANARY));
        assertFalse(log.report().contains(CANARY));
        assertTrue(log.report().contains("<REDACTED>"));
    }

    @Test public void scrubsAuthHeadersPreferencesAndQueryValues() throws Exception {
        for (String field : new String[]{"X-Rox-Token", "X-Token", "X-Tvd-Secret", "x-api-key",
                "TVD_SECRET", "token", "apiKey", "gemini_key", "ai_key_gemini", "password", "adb_keys"}) {
            checkBoth(field + ": " + CANARY);
            checkBoth(field + "=" + CANARY);
            JSONObject source = new JSONObject().put(field, "with spaces \"quoted\" " + CANARY);
            assertEquals("<REDACTED>", new JSONObject(DiagnosticRedactor.redact(source.toString())).getString(field));
        }
        checkBoth("Authorization: Bearer " + CANARY);
        checkBoth("bearer " + CANARY);
        checkBoth("/api?t=" + CANARY + "&key=" + CANARY + "&otp=" + CANARY);
        checkBoth("rox://pair?host=" + CANARY + "&otp=000000");
    }

    @Test public void providerKeysAndCiphertext() throws Exception {
        for (String prefix : new String[]{"AIza", "sk-ant-", "sk-or-", "gsk_", "sk-", "ghp_", String.join("", "github_", "pat_"), "enc:v1:"}) {
            checkBoth(String.join("", prefix, CANARY));
        }
    }

    @Test public void multilinePrivateMaterialAndAdbBlobs() throws Exception {
        String pem = String.join("", "-----BEGIN ", "RSA PRIVATE KEY-----\n", CANARY,
                "\n-----END ", "RSA PRIVATE KEY-----");
        checkBoth(pem);
        checkBoth(String.join("", "-----BEGIN ", "PRIVATE KEY-----\n", CANARY, "\n-----END ", "PRIVATE KEY-----"));
        assertEquals("before <REDACTED> after", DiagnosticRedactor.redact("before " + pem + " after"));
        String adb = "Q".repeat(600) + CANARY + "== test@example";
        checkBoth(adb);
        assertFalse(DiagnosticRedactor.redact(adb).contains("test@example"));
    }

    @Test public void privateRangesAndMacDoNotBreakSemver() throws Exception {
        for (String prefix : new String[]{"192.168", "10.0", "172.16", "172.31", "169.254"}) {
            String address = String.join(".", prefix, "12", "34");
            String sample = "0.13.0 " + address + ":8080 " + MAC + " 0.13.1";
            String expected = "0.13.0 <REDACTED_IP>:8080 <REDACTED_MAC> 0.13.1";
            DiagnosticLog log = new DiagnosticLog();
            log.event(sample);
            assertTrue(log.report().contains(expected));
            String json = DiagnosticRedactor.redact(new JSONObject().put("sample", sample).toString());
            assertEquals(expected, new JSONObject(json).getString("sample"));
        }
        for (String prefix : new String[]{"172.15", "172.32"}) {
            String address = String.join(".", prefix, "12", "34");
            assertEquals(address, DiagnosticRedactor.redact(address));
        }
    }

    @Test public void snapshotExportsOnlyTypedAllowlistAndCounts() throws Exception {
        JSONObject state = new JSONObject().put("version", "0.13.0").put("tvdVersion", "0.13.1")
                .put("token", CANARY).put("apps", new JSONArray()
                        .put(new JSONObject().put("pkg", "app.full").put("label", CANARY))
                        .put(new JSONObject().put("pkg", "app.blind")));
        JSONObject config = new JSONObject().put("columns", 4).put("dock_columns", 5)
                .put("use_wallpaper", true).put("wallpaper_seconds", CANARY)
                .put("dock_packages", new JSONArray().put(CANARY)).put("greeting_name", CANARY);
        TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                1, CANARY, "Test TV", config, true, 1f, 1f, 1f, "hostname", CANARY,
                Collections.singletonList("app.disabled"), CANARY, CANARY);
        String text = TvConfigExport.snapshot(state, config, 34, snap, "app.full"::equals);
        assertFalse(text.contains(CANARY));
        assertFalse(text.contains("app."));
        JSONObject out = new JSONObject(text);
        assertEquals(1, out.getInt("schema_version"));
        assertEquals("Test TV", out.getJSONObject("tv").getString("model"));
        assertEquals(34, out.getJSONObject("tv").getInt("android_api"));
        assertEquals("0.13.0", out.getJSONObject("tv").getString("launcher_version"));
        assertEquals("0.13.1", out.getJSONObject("tv").getString("tvd_version"));
        assertEquals(1, out.getJSONObject("launcher").getInt("dock_count"));
        assertEquals(1, out.getJSONObject("rollback").getInt("disabled_packages_recorded"));
        assertEquals(1, out.getJSONObject("ai").getInt("full_ai_count"));
        assertEquals(1, out.getJSONObject("ai").getInt("launch_and_dpad_count"));
    }

    @Test public void untrustedTvMetadataCannotBypassTheExportFilter() throws Exception {
        JSONObject state = new JSONObject().put("version", CANARY).put("tvdVersion", MAC);
        String address = String.join(".", "192", "168", "12", "34");
        for (String model : new String[]{address, MAC, String.join("", "ghp_", CANARY), "token=" + CANARY}) {
            TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                    1, "", model, null, false, 1f, 1f, 1f, "", "", Collections.emptyList(), "", "");
            String json = TvConfigExport.snapshot(state, null, 0, snap, p -> false);
            assertFalse(json.contains(address));
            assertFalse(json.contains(MAC));
            assertFalse(json.contains(CANARY));
            assertEquals("unknown", new JSONObject(json).getJSONObject("tv").getString("launcher_version"));
        }
    }

    @Test public void numericJsonSecretsAndEscapedPairLinksRemainValidJson() throws Exception {
        JSONObject source = new JSONObject().put("token", 12345).put("password", false);
        JSONObject safe = new JSONObject(DiagnosticRedactor.redact(source.toString()));
        assertEquals("<REDACTED>", safe.getString("token"));
        assertEquals("<REDACTED>", safe.getString("password"));
        String escaped = "rox:" + "\\/\\/" + "pair?host=" + CANARY;
        assertEquals("<REDACTED>", DiagnosticRedactor.redact(escaped));
    }

    @Test public void offlineExportDoesNotInventState() throws Exception {
        JSONObject out = new JSONObject(TvConfigExport.snapshot(null, null, 0, null, p -> true));
        assertTrue(out.getJSONObject("tv").isNull("android_api"));
        assertTrue(out.getJSONObject("tv").isNull("model"));
        assertFalse(out.getJSONObject("rollback").getBoolean("available"));
        assertFalse(out.getJSONObject("launcher").getBoolean("available"));
        assertFalse(out.getJSONObject("ai").getBoolean("apps_known"));
    }

    @Test public void ringIsBoundedAndDoesNotStoreRawMetadata() {
        DiagnosticLog log = new DiagnosticLog();
        log.versions(CANARY, "0.13.1");
        for (int i = 0; i < 60; i++) log.event("event=" + i + " password=" + CANARY);
        String text = log.report();
        assertFalse(text.contains(CANARY));
        assertTrue(text.contains("0.13.1"));
        assertFalse(text.contains("event=19 "));
        assertTrue(text.contains("event=20 "));
        assertTrue(text.contains("event=59 "));
    }
}
