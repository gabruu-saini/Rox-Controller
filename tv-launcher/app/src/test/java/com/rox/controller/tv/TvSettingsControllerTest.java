package com.rox.controller.tv;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TvSettingsControllerTest {

    private static final class FakeStore implements TvSettingsStore {
        int api = 34;
        boolean writeSecure = true;
        boolean writeSystem = true;
        boolean localAdb = true;
        boolean hdmiInputs = true;
        boolean hdmiCec = true;
        int volume = 5;
        int maxVolume = 15;
        boolean muted = false;
        final Map<String, String> global = new HashMap<>();
        final Map<String, String> secure = new HashMap<>();
        final Map<String, String> system = new HashMap<>();
        final List<HdmiInput> inputs = new ArrayList<>(Arrays.asList(
                new HdmiInput("HDMI 1", true),
                new HdmiInput("HDMI 2", false)));
        final List<AppInfo> apps = new ArrayList<>(Arrays.asList(
                new AppInfo("com.example.userapp", "User App", false),
                new AppInfo("com.google.android.youtube.tv", "YouTube", true),
                new AppInfo("com.rox.controller.tv", "Rox Controller", false)));
        String lastSwitched = "";
        String lastLaunched = "";
        String lastStopped = "";
        String lastUninstalled = "";
        boolean cachesCleared = false;
        boolean slept = false;
        boolean rebooted = false;

        @Override public int apiVersion() { return api; }
        @Override public boolean canWriteSecureSettings() { return writeSecure; }
        @Override public boolean canWriteSettings() { return writeSystem; }
        @Override public boolean hasLocalAdb() { return localAdb; }
        @Override public boolean hasHdmiInputs() { return hdmiInputs; }
        @Override public boolean hasHdmiCec() { return hdmiCec; }

        @Override public String getGlobal(String key) { return global.getOrDefault(key, ""); }
        @Override public boolean putGlobal(String key, String value) { global.put(key, value); return true; }
        @Override public String getSecure(String key) { return secure.getOrDefault(key, ""); }
        @Override public boolean putSecure(String key, String value) { secure.put(key, value); return true; }
        @Override public String getSystem(String key) { return system.getOrDefault(key, ""); }
        @Override public boolean putSystem(String key, String value) { system.put(key, value); return true; }

        @Override public int getVolume() { return volume; }
        @Override public int getMaxVolume() { return maxVolume; }
        @Override public boolean isMuted() { return muted; }
        @Override public boolean setVolume(int value) { volume = value; return true; }
        @Override public boolean setMuted(boolean m) { muted = m; return true; }

        @Override public List<HdmiInput> listHdmiInputs() { return inputs; }
        @Override public boolean switchHdmiInput(String label) {
            for (HdmiInput i : inputs) {
                if (i.label.equalsIgnoreCase(label)) {
                    lastSwitched = i.label;
                    return true;
                }
            }
            return false;
        }

        @Override public List<AppInfo> listApps() { return apps; }
        @Override public boolean hasApp(String pkg) {
            for (AppInfo a : apps) if (a.pkg.equals(pkg)) return true;
            return false;
        }
        @Override public boolean isSystemApp(String pkg) {
            for (AppInfo a : apps) if (a.pkg.equals(pkg)) return a.isSystem;
            return true;
        }
        @Override public boolean launchApp(String pkg) { lastLaunched = pkg; return true; }
        @Override public boolean forceStopApp(String pkg) { lastStopped = pkg; return true; }
        @Override public boolean clearCaches() { cachesCleared = true; return true; }
        @Override public boolean uninstallUserApp(String pkg) { lastUninstalled = pkg; return true; }
        @Override public boolean sleepNow() { slept = true; return true; }
        @Override public boolean reboot() { rebooted = true; return true; }
    }

    @Test
    public void openPathsNeverIncludeSettingsRoutes() {
        assertFalse(PhoneServer.isOpenPath("/api/settings"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/capabilities"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/state"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/audio"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/display"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/hdmi"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/network"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/system"));
        assertFalse(PhoneServer.isOpenPath("/api/settings/apps"));
        assertTrue(PhoneServer.isOpenPath("/api/pair/otp"));
    }

    @Test
    public void capabilitiesAndPermissionGatingEnforced() throws Exception {
        FakeStore store = new FakeStore();
        store.writeSecure = false;
        store.writeSystem = false;
        store.localAdb = false;
        store.hdmiCec = false;
        TvSettingsController ctrl = new TvSettingsController(store);

        TvSettingsController.Reply caps = ctrl.handle("GET", "/api/settings/capabilities", null);
        assertEquals(200, caps.httpCode);
        assertTrue(caps.body.optBoolean("hasAudio"));
        assertFalse(caps.body.optBoolean("hasBrightness"));
        assertFalse(caps.body.optBoolean("hasDisplayControls"));
        assertFalse(caps.body.optBoolean("hasHdmiCec"));
        assertFalse(caps.body.optBoolean("hasSystemPower"));
        assertFalse(caps.body.optBoolean("hasAppManagement"));

        // With injected engine port, brightness is advertised even with zero permissions.
        final int[] lastSet = {-1};
        final int[] calls = {0};
        BrightnessPolicy.Port port = new BrightnessPolicy.Port() {
            private int p = 100;
            @Override public BrightnessPolicy.Snapshot snapshot() {
                return new BrightnessPolicy.Snapshot(p,
                        p == 100 ? BrightnessPolicy.Scope.OFF : BrightnessPolicy.Scope.LAUNCHER,
                        BrightnessPolicy.Hardware.UNAVAILABLE, null, calls[0] + 1,
                        BrightnessPolicy.launcherAlpha(p));
            }
            @Override public BrightnessPolicy.Result setPercent(int percent, boolean fromRemote) {
                p = percent;
                lastSet[0] = percent;
                calls[0]++;
                return BrightnessPolicy.Result.ok(snapshot());
            }
            @Override public BrightnessPolicy.Result reset(boolean fromRemote) {
                p = 100;
                calls[0]++;
                return BrightnessPolicy.Result.ok(snapshot());
            }
        };
        TvSettingsController withEngine = new TvSettingsController(store, port);
        TvSettingsController.Reply caps2 = withEngine.handle("GET", "/api/settings/capabilities", null);
        assertTrue(caps2.body.optBoolean("hasBrightness"));
        assertTrue(caps2.body.optBoolean("hasDisplayControls"));
        assertEquals(1, caps2.body.optInt("brightnessApi"));
        assertEquals(400, withEngine.handle("POST", "/api/settings/display",
                new JSONObject().put("brightness", 128).put("fontScale", 1.0)).httpCode);
        assertEquals(400, withEngine.handle("POST", "/api/settings/display",
                new JSONObject().put("brightness", "128")).httpCode);
        assertEquals(0, calls[0]);
        TvSettingsController.Reply okB = withEngine.handle("POST", "/api/settings/display",
                new JSONObject().put("brightness", 128));
        assertEquals(200, okB.httpCode);
        assertEquals(1, calls[0]);
        assertEquals(50, lastSet[0]);
        assertEquals(128, okB.body.getInt("brightness"));
        assertEquals(50, okB.body.getJSONObject("brightnessState").getInt("percent"));
        assertFalse(store.system.containsKey("screen_brightness"));

        assertEquals(403, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("animScale", 0.5)).httpCode);
        assertEquals(403, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "opportunistic")).httpCode);
        assertEquals(403, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("action", "reboot")).httpCode);
        assertEquals(403, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "clear_cache")).httpCode);
        assertEquals(405, ctrl.handle("POST", "/api/settings/capabilities", null).httpCode);
        assertEquals(405, ctrl.handle("GET", "/api/settings/audio", null).httpCode);
    }

    @Test
    public void allowlistsAndValidationRejectUnsafeInputs() throws Exception {
        FakeStore store = new FakeStore();
        TvSettingsController ctrl = new TvSettingsController(store);

        // Display allowlists
        assertEquals(400, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("screenTimeoutMs", 12345)).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("screenTimeoutMs", 300_000)).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("fontScale", 2.5)).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("fontScale", 1.15)).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("animScale", 2.0)).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/display",
                new JSONObject().put("animScale", 0.5)).httpCode);
        assertEquals("0.5", store.global.get("window_animation_scale"));
        assertEquals("0.5", store.global.get("transition_animation_scale"));
        assertEquals("0.5", store.global.get("animator_duration_scale"));

        // Private DNS RFC hostname validation
        assertEquals(400, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "hostname").put("privateDnsSpecifier", "1.1.1.1")).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "hostname").put("privateDnsSpecifier", "dns.example.com;id")).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "hostname").put("privateDnsSpecifier", "")).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "hostname").put("privateDnsSpecifier", "dns.adguard-dns.com")).httpCode);
        assertEquals("hostname", store.global.get("private_dns_mode"));
        assertEquals("dns.adguard-dns.com", store.global.get("private_dns_specifier"));
        assertEquals(200, ctrl.handle("POST", "/api/settings/network",
                new JSONObject().put("privateDnsMode", "off")).httpCode);
        assertEquals("off", store.global.get("private_dns_mode"));
        assertEquals("", store.global.get("private_dns_specifier"));

        // Device name validation
        assertEquals(400, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("deviceName", "Bad;Name$1")).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("deviceName", "")).httpCode);
        assertEquals(400, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("deviceName", "A".repeat(49))).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("deviceName", "Living Room TV")).httpCode);
        assertEquals("Living Room TV", store.global.get("device_name"));
    }

    @Test
    public void appGuardsProtectSystemAndRoxPackages() throws Exception {
        FakeStore store = new FakeStore();
        TvSettingsController ctrl = new TvSettingsController(store);

        // Invalid package regex
        assertEquals(400, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "uninstall").put("pkg", "com.bad;rm")).httpCode);
        assertEquals(404, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "uninstall").put("pkg", "com.missing.app")).httpCode);

        // Protected package cannot be uninstalled or force-stopped
        assertEquals(403, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "uninstall").put("pkg", "com.rox.controller.tv")).httpCode);
        assertEquals(403, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "force_stop").put("pkg", "com.rox.controller.tv")).httpCode);

        // System app cannot be uninstalled, but can be force-stopped & launched
        assertEquals(403, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "uninstall").put("pkg", "com.google.android.youtube.tv")).httpCode);
        assertEquals(200, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "force_stop").put("pkg", "com.google.android.youtube.tv")).httpCode);
        assertEquals("com.google.android.youtube.tv", store.lastStopped);
        assertEquals(200, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "launch").put("pkg", "com.google.android.youtube.tv")).httpCode);
        assertEquals("com.google.android.youtube.tv", store.lastLaunched);

        // User app can be uninstalled + cache cleared
        assertEquals(200, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "uninstall").put("pkg", "com.example.userapp")).httpCode);
        assertEquals("com.example.userapp", store.lastUninstalled);
        assertEquals(200, ctrl.handle("POST", "/api/settings/apps",
                new JSONObject().put("action", "clear_cache")).httpCode);
        assertTrue(store.cachesCleared);

        // State JSON reports separate isSystem & protected flags
        TvSettingsController.Reply st = ctrl.handle("GET", "/api/settings/state", null);
        JSONArray apps = st.body.getJSONArray("apps");
        assertEquals(3, apps.length());
        assertFalse(apps.getJSONObject(0).getBoolean("isSystem"));
        assertFalse(apps.getJSONObject(0).getBoolean("protected"));
        assertTrue(apps.getJSONObject(1).getBoolean("isSystem"));
        assertFalse(apps.getJSONObject(1).getBoolean("protected"));
        assertFalse(apps.getJSONObject(2).getBoolean("isSystem"));
        assertTrue(apps.getJSONObject(2).getBoolean("protected"));
    }

    @Test
    public void audioHdmiAndPowerRoutesWorkAndRejectBadMethods() throws Exception {
        FakeStore store = new FakeStore();
        TvSettingsController ctrl = new TvSettingsController(store);

        assertEquals(200, ctrl.handle("POST", "/api/settings/audio",
                new JSONObject().put("volume", 99).put("muted", true).put("uiSounds", false)).httpCode);
        assertEquals(15, store.volume); // clamped to maxVolume
        assertTrue(store.muted);
        assertEquals("0", store.system.get("sound_effects_enabled"));

        assertEquals(200, ctrl.handle("POST", "/api/settings/hdmi",
                new JSONObject().put("switchInput", "HDMI 1").put("cecEnabled", false)).httpCode);
        assertEquals("HDMI 1", store.lastSwitched);
        assertEquals("0", store.global.get("hdmi_control_enabled"));
        assertEquals(404, ctrl.handle("POST", "/api/settings/hdmi",
                new JSONObject().put("switchInput", "HDMI 9")).httpCode);

        assertEquals(200, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("action", "sleep")).httpCode);
        assertTrue(store.slept);
        assertEquals(200, ctrl.handle("POST", "/api/settings/system",
                new JSONObject().put("action", "reboot")).httpCode);
        assertTrue(store.rebooted);
    }
}
