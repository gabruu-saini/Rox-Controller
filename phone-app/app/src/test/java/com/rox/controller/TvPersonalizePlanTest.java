package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests covering {@link TvPersonalizePlan}, {@link TvAiPlanner},
 * {@link TvProfile}, and {@link TvBackupStore} safety and failsafe invariants.
 */
public class TvPersonalizePlanTest {

    private static TvProfile sampleLowRamTv() {
        List<TvProfile.AppItem> apps = Arrays.asList(
                new TvProfile.AppItem("com.google.android.youtube.tv", "YouTube", false, true),
                new TvProfile.AppItem("in.startv.hotstar", "JioHotstar", false, true),
                new TvProfile.AppItem("com.amazon.amazonvideo.livingroom", "Prime Video", false, true),
                new TvProfile.AppItem("com.netflix.ninja", "Netflix", false, true),
                new TvProfile.AppItem("com.spotify.tv.android", "Spotify", false, true),
                new TvProfile.AppItem("com.fastway.iptv", "Fastway", false, true),
                new TvProfile.AppItem("com.rox.controller.tv", "Rox TV Home", false, true),
                new TvProfile.AppItem("com.google.android.tvlauncher", "Android TV Home", true, true),
                new TvProfile.AppItem("com.mitv.dream", "Mi Dream", true, true),
                new TvProfile.AppItem("com.android.gallery3d", "Gallery", true, true),
                new TvProfile.AppItem("com.xiaomi.mitv.advertise", "Mi Ads", true, true),
                new TvProfile.AppItem("com.xiaomi.statistic", "Mi Telemetry", true, true),
                new TvProfile.AppItem("com.android.printspooler", "Print Spooler", true, true),
                new TvProfile.AppItem("com.android.systemui", "System UI", true, true),
                new TvProfile.AppItem("com.android.tv.settings", "Settings", true, true),
                new TvProfile.AppItem("com.google.android.gms", "Google Play services", true, true),
                new TvProfile.AppItem("com.mitv.livetv", "Live TV", true, true),
                new TvProfile.AppItem("com.disabled.app", "Disabled App", false, false)
        );
        return new TvProfile(
                "192.168.1.50",
                "MiTV-AXSO0",
                "Xiaomi",
                "armeabi-v7a",
                30,
                "11",
                1014,
                320,
                1400,
                "com.google.android.tvlauncher",
                apps,
                Arrays.asList("HDMI 1", "HDMI 2", "CCTV Viewer (NVR)"),
                1.0f, 1.0f, 1.0f,
                "opportunistic", ""
        );
    }

    @Test
    public void testShellInjectionRejectedInPkgGreetingDnsAndUnknownKeys() throws Exception {
        TvProfile profile = sampleLowRamTv();
        TvAiPlanner.UserPrefs prefs = new TvAiPlanner.UserPrefs(
                "family", "Gabru", "en", 4, true, 30, true, true, true, "", "");

        JSONObject raw = new JSONObject()
                .put("summary", "Optimized TV\nwith clean layout")
                .put("greeting_name", "Gabru; rm -rf / $(id) `whoami` | &&")
                .put("shell", "reboot -p")
                .put("raw_adb", "rm -rf /data")
                .put("dock_packages", new JSONArray()
                        .put("com.google.android.youtube.tv")
                        .put("com.evil.pkg;reboot")
                        .put("$(whoami).app"))
                .put("hidden_packages", new JSONArray()
                        .put("com.mitv.dream")
                        .put("com.bad|pipe"))
                .put("enable_ad_block_dns", true)
                .put("private_dns_host", "evil.attacker.com; id")
                .put("quick_hdmi_input", "HDMI 1; reboot")
                .put("quick_hdmi_name", "NVR;!")
                .put("disable_candidates", new JSONArray()
                        .put(new JSONObject()
                                .put("pkg", "com.xiaomi.statistic;id")
                                .put("label", "Bad")
                                .put("enabled", true)
                                .put("risk", "low")));

        TvPersonalizePlan plan = TvPersonalizePlan.validateAndSanitize(raw, profile, prefs);

        // Greeting contains zero shell metacharacters or control characters
        assertFalse(plan.greetingName.contains(";"));
        assertFalse(plan.greetingName.contains("/"));
        assertFalse(plan.greetingName.contains("$"));
        assertFalse(plan.greetingName.contains("`"));
        assertFalse(plan.greetingName.contains("|"));
        assertFalse(plan.greetingName.contains("&"));
        assertTrue(plan.greetingName.startsWith("Gabru"));

        // Dock & hidden keep only valid installed apps
        assertEquals(Collections.singletonList("com.google.android.youtube.tv"), plan.dockPackages);
        assertEquals(Collections.singletonList("com.mitv.dream"), plan.hiddenPackages);

        // Disallowed DNS rejected cleanly
        assertFalse(plan.enableAdBlockDns);
        assertEquals("", plan.privateDnsHost);

        // Invalid HDMI rejected, name sanitized
        assertEquals("", plan.quickHdmiInput);
        assertEquals("NVR", plan.quickHdmiName);

        // Injected disable candidate dropped
        assertTrue(plan.disableCandidates.isEmpty());

        // Unknown keys recorded transparently
        assertTrue(plan.rejectedNotes.size() >= 4);
    }

    @Test
    public void testProtectedPackagesNeverDisabled() throws Exception {
        TvProfile profile = sampleLowRamTv();
        TvAiPlanner.UserPrefs prefs = new TvAiPlanner.UserPrefs(
                "speed", "Home", "en", 4, false, 30, false, true, false, "", "");

        String[] forbidden = {
                "android",
                "android.ext.services",
                "com.android.server.telecom",
                "com.android.systemui",
                "com.android.settings",
                "com.android.tv.settings",
                "com.android.shell",
                "com.android.packageinstaller",
                "com.google.android.packageinstaller",
                "com.android.permissioncontroller",
                "com.google.android.permissioncontroller",
                "com.android.providers.settings",
                "com.google.android.gms",
                "com.google.android.gsf",
                "com.android.vending",
                "com.google.android.tv.remote.service",
                "com.google.android.inputmethod.latin",
                "com.android.inputmethod.latin",
                "com.android.bluetooth",
                "com.android.networkstack.inprocess",
                "com.android.wifi.resources",
                "com.android.keychain",
                "com.android.certinstaller",
                "com.android.webview",
                "com.google.android.webview",
                "com.android.externalstorage",
                "com.android.tv.livetv",
                "com.mitv.livetv",
                "com.xiaomi.mitv.tvplayer",
                "com.rox.controller.tv",
                "com.rox.controller"
        };
        for (String pkg : forbidden) {
            assertTrue("Expected protected: " + pkg, TvPersonalizePlan.isProtectedPackage(pkg, profile));
        }

        // Active non-stock homePkg must also be protected
        TvProfile customHomeProfile = new TvProfile(
                "192.168.1.50", "TV", "Acme", "arm64-v8a", 31, "12", 2048, 800, 3000,
                "com.custom.home",
                Arrays.asList(
                        new TvProfile.AppItem("com.custom.home", "Custom Home", true, true),
                        new TvProfile.AppItem("com.rox.controller.tv", "Rox TV Home", false, true)
                ),
                Collections.emptyList(), 1.0f, 1.0f, 1.0f, "opportunistic", ""
        );
        assertTrue(TvPersonalizePlan.isProtectedPackage("com.custom.home", customHomeProfile));

        // Stock launcher protected when Rox TV Launcher is NOT installed
        TvProfile noRoxProfile = new TvProfile(
                "192.168.1.50", "TV", "Acme", "arm64-v8a", 31, "12", 2048, 800, 3000,
                "com.google.android.tvlauncher",
                Collections.singletonList(
                        new TvProfile.AppItem("com.google.android.tvlauncher", "Android TV Home", true, true)
                ),
                Collections.emptyList(), 1.0f, 1.0f, 1.0f, "opportunistic", ""
        );
        assertTrue(TvPersonalizePlan.isProtectedPackage("com.google.android.tvlauncher", noRoxProfile));

        // Stock launchers and active HOME are ALWAYS protected even when Rox TV Launcher is installed.
        JSONArray cands = new JSONArray()
                .put(new JSONObject().put("pkg", "com.android.systemui").put("enabled", true))
                .put(new JSONObject().put("pkg", "com.google.android.gms").put("enabled", true))
                .put(new JSONObject().put("pkg", "com.rox.controller.tv").put("enabled", true))
                .put(new JSONObject().put("pkg", "com.android.tv.settings").put("enabled", true))
                .put(new JSONObject().put("pkg", "com.mitv.livetv").put("enabled", true))
                .put(new JSONObject().put("pkg", "android").put("enabled", true))
                .put(new JSONObject().put("pkg", "com.google.android.tvlauncher").put("enabled", true).put("risk", "low"))
                .put(new JSONObject().put("pkg", "com.xiaomi.mitv.advertise").put("enabled", true).put("risk", "low"));

        JSONObject raw = new JSONObject()
                .put("dock_packages", new JSONArray().put("com.google.android.youtube.tv"))
                .put("disable_candidates", cands);

        TvPersonalizePlan plan = TvPersonalizePlan.validateAndSanitize(raw, profile, prefs);
        assertEquals(1, plan.disableCandidates.size());

        TvPersonalizePlan.DisableCandidate ads = plan.disableCandidates.get(0);
        assertEquals("com.xiaomi.mitv.advertise", ads.pkg);
        assertTrue(ads.enabled);
    }

    @Test
    public void testBoundsClampingAndUninstalledDockStripped() throws Exception {
        TvProfile profile = sampleLowRamTv();
        JSONObject raw = new JSONObject()
                .put("greeting_name", "A very long family TV greeting name exceeding limit")
                .put("columns", 99)
                .put("dock_columns", 1)
                .put("wallpaper_seconds", 2)
                .put("anim_scale", 0.6)
                .put("voice_lang", "klingon")
                .put("dock_packages", new JSONArray()
                        .put("com.google.android.youtube.tv")
                        .put("com.google.android.youtube.tv") // duplicate
                        .put("com.not.installed.app")
                        .put("com.disabled.app")
                        .put("com.rox.controller.tv")
                        .put("in.startv.hotstar"))
                .put("hidden_packages", new JSONArray()
                        .put("com.google.android.youtube.tv") // in dock -> excluded
                        .put("com.mitv.dream")
                        .put("com.not.installed.app")
                        .put("com.rox.controller.tv"));

        TvPersonalizePlan plan = TvPersonalizePlan.validateAndSanitize(raw, profile, null);
        assertEquals(TvPersonalizePlan.MAX_COLUMNS, plan.columns);
        assertEquals(TvPersonalizePlan.MIN_DOCK_COLUMNS, plan.dockColumns);
        assertEquals(TvPersonalizePlan.MIN_WALLPAPER_SECONDS, plan.wallpaperSeconds);
        assertEquals(0.5f, plan.animScale, 0.001f);
        assertEquals("en", plan.voiceLang);
        assertTrue(plan.greetingName.length() <= TvPersonalizePlan.MAX_GREETING_LEN);
        assertEquals(Arrays.asList("com.google.android.youtube.tv", "in.startv.hotstar"), plan.dockPackages);
        assertEquals(Collections.singletonList("com.mitv.dream"), plan.hiddenPackages);

        JSONObject cfg = plan.toLauncherConfigJson();
        assertEquals(1, cfg.getInt("version"));
        assertEquals(plan.columns, cfg.getInt("columns"));
        assertEquals(plan.dockColumns, cfg.getInt("dock_columns"));
        assertEquals(plan.wallpaperSeconds, cfg.getInt("wallpaper_seconds"));
        assertEquals(2, cfg.getJSONArray("dock_packages").length());
        assertEquals(1, cfg.getJSONArray("hidden_packages").length());
    }

    @Test
    public void testMarkdownFencedAiJsonExtraction() throws Exception {
        String fenced = "Sure! Here is your plan:\n```json\n"
                + "{\"summary\":\"Cinema layout\",\"columns\":4,\"dock_columns\":5,"
                + "\"dock_packages\":[\"com.netflix.ninja\",\"com.google.android.youtube.tv\"],"
                + "\"enable_ad_block_dns\":true,\"private_dns_host\":\"dns.adguard-dns.com\","
                + "\"anim_scale\":0.5,\"voice_lang\":\"hinglish\"}\n```";
        String extracted = AiAssistant.extractJsonObject(fenced);
        assertNotNull(extracted);
        JSONObject obj = new JSONObject(extracted);
        TvAiPlanner.UserPrefs prefs = new TvAiPlanner.UserPrefs(
                "cinema", "Saini", "hinglish", 4, true, 60, true, false, true, "HDMI 1", "PS5");
        TvPersonalizePlan plan = TvPersonalizePlan.validateAndSanitize(obj, sampleLowRamTv(), prefs, "ai:gemini-lite");
        assertEquals("ai:gemini-lite", plan.source);
        assertEquals("dns.adguard-dns.com", plan.privateDnsHost);
        assertTrue(plan.enableAdBlockDns);
        assertEquals("hinglish", plan.voiceLang);
        assertEquals(0.5f, plan.animScale, 0.001f);
        assertEquals("HDMI 1", plan.quickHdmiInput);
        assertEquals("PS5", plan.quickHdmiName);
    }

    @Test
    public void testOfflineHeuristicFallbackLowRamTv() {
        TvProfile lowRam = sampleLowRamTv(); // 1014 MB RAM
        TvAiPlanner.UserPrefs prefs = new TvAiPlanner.UserPrefs(
                "family", "Saini Home", "pa", 4, true, 30, true, true, true, "CCTV Viewer (NVR)", "CCTV");

        // Null AI config
        TvPersonalizePlan p1 = TvAiPlanner.plan(null, lowRam, prefs);
        assertEquals("heuristic", p1.source);
        assertEquals(0.5f, p1.animScale, 0.001f);
        assertTrue(p1.trimCaches);
        assertTrue(p1.enableAdBlockDns);
        assertEquals(TvPersonalizePlan.DNS_ADGUARD, p1.privateDnsHost);
        assertEquals("pa", p1.voiceLang);
        assertEquals("CCTV Viewer (NVR)", p1.quickHdmiInput);
        assertEquals("CCTV", p1.quickHdmiName);
        assertFalse(p1.dockPackages.isEmpty());
        assertEquals("com.google.android.youtube.tv", p1.dockPackages.get(0));
        assertTrue(p1.hiddenPackages.contains("com.mitv.dream"));
        assertTrue(p1.hiddenPackages.contains("com.android.gallery3d"));
        assertTrue(p1.hiddenPackages.contains("com.google.android.tvlauncher"));

        // Verify bloat candidates only include safe non-protected apps and zero stock launchers
        boolean sawAds = false;
        for (TvPersonalizePlan.DisableCandidate c : p1.disableCandidates) {
            assertFalse(TvPersonalizePlan.isProtectedPackage(c.pkg, lowRam));
            assertFalse(TvPersonalizePlan.isStockLauncherPackage(c.pkg));
            if ("com.xiaomi.mitv.advertise".equals(c.pkg)) {
                sawAds = true;
                assertTrue(c.enabled);
            }
        }
        assertTrue(sawAds);

        // PROV_NONE & empty-key Gemini config both fall back cleanly
        TvPersonalizePlan p2 = TvAiPlanner.plan(new AiAssistant.Config(AiAssistant.PROV_NONE, "", "", ""), lowRam, prefs);
        assertEquals("heuristic", p2.source);
        TvPersonalizePlan p3 = TvAiPlanner.plan(new AiAssistant.Config(AiAssistant.PROV_GEMINI, "", "", ""), lowRam, prefs);
        assertEquals("heuristic", p3.source);

        // Speed preset sets animScale = 0.0f and disables wallpaper
        TvAiPlanner.UserPrefs speedPrefs = new TvAiPlanner.UserPrefs(
                "speed", "Fast", "en", 5, true, 30, true, false, false, "", "");
        TvPersonalizePlan pSpeed = TvAiPlanner.buildHeuristicPlan(lowRam, speedPrefs, "test");
        assertEquals(0.0f, pSpeed.animScale, 0.001f);
        assertFalse(pSpeed.useWallpaper);
        assertTrue(pSpeed.trimCaches);
        assertTrue(pSpeed.disableCandidates.isEmpty());
    }

    @Test
    public void testProfileAndRollbackSnapshotJsonRoundTrip() throws Exception {
        TvProfile profile = sampleLowRamTv();
        TvProfile restoredProfile = TvProfile.fromJson(profile.toJson());
        assertNotNull(restoredProfile);
        assertEquals(profile.host, restoredProfile.host);
        assertEquals(profile.model, restoredProfile.model);
        assertEquals(profile.ramTotalMb, restoredProfile.ramTotalMb);
        assertEquals(profile.apps.size(), restoredProfile.apps.size());
        assertEquals(profile.hdmiInputs, restoredProfile.hdmiInputs);
        assertEquals("JioHotstar", restoredProfile.appLabel("in.startv.hotstar"));
        assertTrue(restoredProfile.hasInstalled("com.netflix.ninja"));
        assertFalse(restoredProfile.hasEnabledApp("com.disabled.app"));

        TvPersonalizePlan plan = TvAiPlanner.buildHeuristicPlan(
                profile,
                new TvAiPlanner.UserPrefs("family", "Home", "en", 4, true, 30, true, true, true, "HDMI 1", "PS5"),
                "offline"
        );
        String exported = TvBackupStore.exportProfileJson(profile, plan);
        TvPersonalizePlan imported = TvBackupStore.importPlanJson(exported, profile);
        assertNotNull(imported);
        assertEquals(plan.dockPackages, imported.dockPackages);
        assertEquals(plan.privateDnsHost, imported.privateDnsHost);
        assertNull(TvBackupStore.importPlanJson("{bad json", profile));

        TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                1700000000000L,
                "192.168.1.50",
                "MiTV-AXSO0",
                plan.toLauncherConfigJson(),
                true,
                1.0f, 1.0f, 0.5f,
                "hostname",
                TvPersonalizePlan.DNS_ADGUARD,
                Arrays.asList("com.xiaomi.mitv.advertise", "com.bad;rm -rf /"),
                "HDMI 1",
                "PS5"
        );
        TvBackupStore.RollbackSnapshot roundTripped = TvBackupStore.RollbackSnapshot.fromJson(snap.toJson());
        assertNotNull(roundTripped);
        assertEquals(1700000000000L, roundTripped.timestampMs);
        assertEquals("192.168.1.50", roundTripped.tvHost);
        assertTrue(roundTripped.hadPreviousLauncherOverride);
        assertNotNull(roundTripped.previousLauncherConfig);
        assertEquals(0.5f, roundTripped.prevAnimAnimator, 0.001f);
        assertEquals("hostname", roundTripped.prevDnsMode);
        assertEquals(TvPersonalizePlan.DNS_ADGUARD, roundTripped.prevDnsSpecifier);
        assertEquals(Collections.singletonList("com.xiaomi.mitv.advertise"), roundTripped.disabledPackages);
    }

    @Test
    public void testBuildApplyAndUndoCommandsStrictlySafe() {
        TvProfile profile = sampleLowRamTv();
        List<TvPersonalizePlan.DisableCandidate> cands = Arrays.asList(
                new TvPersonalizePlan.DisableCandidate("com.xiaomi.mitv.advertise", "Ads", "Bloat", true, "low"),
                new TvPersonalizePlan.DisableCandidate("com.android.systemui", "SysUI", "Bad", true, "low"),
                new TvPersonalizePlan.DisableCandidate("com.rox.controller.tv", "Rox", "Bad", true, "low"),
                new TvPersonalizePlan.DisableCandidate("com.evil.pkg;reboot", "Evil", "Bad", true, "low"),
                new TvPersonalizePlan.DisableCandidate("com.google.android.tvlauncher", "Stock", "Manual", false, "medium")
        );
        TvPersonalizePlan plan = new TvPersonalizePlan(
                "heuristic", "test", "Home", 4, 6,
                Collections.singletonList("com.google.android.youtube.tv"),
                Collections.emptyList(),
                true, true, 30, 0.5f, true,
                true, TvPersonalizePlan.DNS_ADGUARD,
                "HDMI 1", "PS5", "en",
                cands, Collections.emptyList()
        );

        TvProvisioner.HomeState homes = new TvProvisioner.HomeState(
                "com.google.android.tvlauncher/.MainActivity",
                Arrays.asList("com.google.android.tvlauncher/.MainActivity", "com.rox.controller.tv/.HomeActivity"),
                Collections.singletonList("com.google.android.tvlauncher"));
        // Overload without inventory must exclude disable operations.
        assertFalse(TvBackupStore.buildApplyCommands(plan, profile)
                .contains("pm disable-user --user 0 com.xiaomi.mitv.advertise"));
        List<String> applyCmds = TvBackupStore.buildApplyCommands(plan, profile, homes);
        assertTrue(applyCmds.contains("settings put global window_animation_scale 0.5"));
        assertTrue(applyCmds.contains("settings put global transition_animation_scale 0.5"));
        assertTrue(applyCmds.contains("settings put global animator_duration_scale 0.5"));
        assertTrue(applyCmds.contains("pm trim-caches 999G"));
        assertTrue(applyCmds.contains("settings put global private_dns_mode hostname"));
        assertTrue(applyCmds.contains("settings put global private_dns_specifier dns.adguard-dns.com"));
        assertTrue(applyCmds.contains("pm disable-user --user 0 com.xiaomi.mitv.advertise"));

        for (String cmd : applyCmds) {
            assertTrue("Unsafe command: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
            assertFalse(cmd.contains("systemui"));
            assertFalse(cmd.contains("com.rox.controller.tv"));
            assertFalse(cmd.contains("com.evil.pkg"));
            assertFalse(cmd.contains("tvlauncher"));
        }

        // Undo commands restore previous scales, DNS, and re-enable packages safely
        TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                1L, "192.168.1.50", "MiTV", null, false,
                1.0f, 1.0f, 1.0f,
                "hostname", "evil.dns;reboot",
                Arrays.asList("com.xiaomi.mitv.advertise", "com.bad|cmd"),
                "", ""
        );
        List<String> undoCmds = TvBackupStore.buildUndoCommands(snap);
        assertTrue(undoCmds.contains("settings put global window_animation_scale 1.0"));
        assertTrue(undoCmds.contains("settings put global private_dns_mode opportunistic"));
        assertTrue(undoCmds.contains("settings delete global private_dns_specifier"));
        assertTrue(undoCmds.contains("pm enable --user 0 com.xiaomi.mitv.advertise"));
        for (String cmd : undoCmds) {
            assertTrue("Unsafe undo command: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
            assertFalse(cmd.contains("evil.dns"));
            assertFalse(cmd.contains("com.bad"));
        }
    }

    @Test
    public void testUndoCommandsHandleEmptyAndOffPrivateDns() {
        TvBackupStore.RollbackSnapshot emptyDnsSnap = new TvBackupStore.RollbackSnapshot(
                2L, "192.168.1.50", "MiTV", null, false,
                0.5f, 0.5f, 0.5f,
                "", "",
                Collections.emptyList(),
                "", ""
        );
        List<String> emptyCmds = TvBackupStore.buildUndoCommands(emptyDnsSnap);
        assertTrue(emptyCmds.contains("settings put global private_dns_mode opportunistic"));
        assertTrue(emptyCmds.contains("settings delete global private_dns_specifier"));
        for (String cmd : emptyCmds) {
            assertTrue("Unsafe empty-DNS undo command: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
        }

        TvBackupStore.RollbackSnapshot offDnsSnap = new TvBackupStore.RollbackSnapshot(
                3L, "192.168.1.50", "MiTV", null, false,
                1.0f, 1.0f, 1.0f,
                "off", "",
                Collections.emptyList(),
                "", ""
        );
        List<String> offCmds = TvBackupStore.buildUndoCommands(offDnsSnap);
        assertTrue(offCmds.contains("settings put global private_dns_mode off"));
        assertTrue(offCmds.contains("settings delete global private_dns_specifier"));
        for (String cmd : offCmds) {
            assertTrue("Unsafe off-DNS undo command: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
        }
    }

    @Test
    public void testParseEndpointHostPortAndFallbacks() {
        AdbTransport.Endpoint ep1 = AdbTransport.parseEndpoint("10.0.2.2:15555", 5555);
        assertEquals("10.0.2.2", ep1.host);
        assertEquals(15555, ep1.port);

        AdbTransport.Endpoint ep2 = AdbTransport.parseEndpoint("192.168.1.6", 5555);
        assertEquals("192.168.1.6", ep2.host);
        assertEquals(5555, ep2.port);

        AdbTransport.Endpoint ep3 = AdbTransport.parseEndpoint("http://10.0.2.2:15555/api/health", 5555);
        assertEquals("10.0.2.2", ep3.host);
        assertEquals(15555, ep3.port);

        AdbTransport.Endpoint ep4 = AdbTransport.parseEndpoint("[::1]:15555", 5555);
        assertEquals("::1", ep4.host);
        assertEquals(15555, ep4.port);

        AdbTransport.Endpoint ep5 = AdbTransport.parseEndpoint("192.168.1.6:99999", 5555);
        assertEquals("192.168.1.6:99999", ep5.host);
        assertEquals(5555, ep5.port);

        AdbTransport.Endpoint ep6 = AdbTransport.parseEndpoint("192.168.1.6", 0);
        assertEquals("192.168.1.6", ep6.host);
        assertEquals(5555, ep6.port);

        AdbTransport.Endpoint ep7 = AdbTransport.parseEndpoint("192.168.1.6", 39411);
        assertEquals("192.168.1.6", ep7.host);
        assertEquals(39411, ep7.port);
    }

    @Test
    public void testRollbackSnapshotV2RoundTripAndHomeOrdering() {
        TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                1700000000123L,
                "10.0.2.2",
                15555,
                "sdk_google_atv64_x86_64",
                null,
                false,
                1.0f, 1.0f, 1.0f,
                "opportunistic",
                "",
                Arrays.asList("com.xiaomi.mitv.advertise", "com.google.android.tvlauncher"),
                "HDMI 1",
                "PS5",
                "com.google.android.tvlauncher/.MainActivity",
                Arrays.asList("com.google.android.tvlauncher", "com.google.android.leanbacklauncher", "com.rox.controller.tv")
        );
        JSONObject json = snap.toJson();
        assertEquals(2, json.optInt("schema_version"));
        assertEquals(15555, json.optInt("tv_port"));
        assertEquals("com.google.android.tvlauncher/.MainActivity", json.optString("prev_home_activity"));

        TvBackupStore.RollbackSnapshot rt = TvBackupStore.RollbackSnapshot.fromJson(json);
        assertNotNull(rt);
        assertEquals(15555, rt.tvPort);
        assertEquals("com.google.android.tvlauncher/.MainActivity", rt.prevHomeActivity);
        assertEquals(3, rt.prevHomePackages.size());

        List<String> undoCmds = TvBackupStore.buildUndoCommands(rt);
        int enableStockIdx = undoCmds.indexOf("pm enable --user 0 com.google.android.tvlauncher");
        int enableLeanbackIdx = undoCmds.indexOf("pm enable --user 0 com.google.android.leanbacklauncher");
        int setHomeIdx = undoCmds.indexOf("cmd package set-home-activity com.google.android.tvlauncher/.MainActivity");
        assertTrue("Expected pm enable for tvlauncher", enableStockIdx >= 0);
        assertTrue("Expected pm enable for leanbacklauncher", enableLeanbackIdx >= 0);
        assertTrue("Expected set-home-activity restore", setHomeIdx >= 0);
        assertTrue("pm enable must precede set-home-activity", enableStockIdx < setHomeIdx);
        assertTrue("leanback pm enable must precede set-home-activity", enableLeanbackIdx < setHomeIdx);
        assertFalse("Must not emit pm enable for com.rox.controller.tv as competing home",
                undoCmds.contains("pm enable --user 0 com.rox.controller.tv"));
        for (String cmd : undoCmds) {
            assertTrue("Unsafe undo command: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
        }
    }

    @Test
    public void testRestorableHomePackagesAndProtection() {
        assertTrue(TvPersonalizePlan.isRestorableHomePackage("com.google.android.tvlauncher"));
        assertTrue(TvPersonalizePlan.isRestorableHomePackage("com.google.android.leanbacklauncher"));
        assertTrue(TvPersonalizePlan.isRestorableHomePackage("com.google.android.apps.tv.launcherx"));
        assertTrue(TvPersonalizePlan.isRestorableHomePackage("com.mitv.tvhome.atv"));
        assertTrue(TvPersonalizePlan.isRestorableHomePackage("com.mitv.tvhome"));

        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.android.tv.settings"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.google.android.tv.remote.service"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.google.android.gms"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.rox.controller.tv"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.rox.controller"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.google.android.tvinput.hdmi"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.vendor.input.tv"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.android.settings.fallbackhome"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage("com.bad;reboot"));
        assertFalse(TvPersonalizePlan.isRestorableHomePackage(""));
    }

    @Test
    public void testProvisionerHomeParsingAndX86Abi() {
        String resolveOut = "priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "com.google.android.tvlauncher/.MainActivity\n";
        assertEquals("com.google.android.tvlauncher/.MainActivity", TvProvisioner.parseHomeComponent(resolveOut));
        assertEquals("com.google.android.tvlauncher", TvProvisioner.parseHomePackage(resolveOut));

        String queryOut = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.google.android.tvlauncher/.MainActivity\n"
                + "  Activity #1:\n"
                + "    priority=-1000 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.android.tv.settings/.system.FallbackHome\n";
        assertEquals(Arrays.asList(
                "com.google.android.tvlauncher/.MainActivity",
                "com.android.tv.settings/.system.FallbackHome"
        ), TvProvisioner.parseHomeActivities(queryOut));

        // Android 16 style: query-activities succeeds on first call without invoking fallback
        java.util.List<String> callsPrimary = new java.util.ArrayList<>();
        List<String> primaryRes = TvProvisioner.queryHomeActivitiesWithFallback(cmd -> {
            callsPrimary.add(cmd);
            return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd) ? queryOut : "";
        });
        assertEquals(Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), callsPrimary);
        assertEquals(2, primaryRes.size());

        // Android 9 / MiTV4I style: query-activities returns empty/error, falls back to query-intent-activities
        String android9Out = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.mitv.tvhome.atv/.MainActivity\n"
                + "  Activity #1:\n"
                + "    priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.rox.controller.tv/.HomeActivity\n";
        java.util.List<String> callsFallback = new java.util.ArrayList<>();
        List<String> fallbackRes = TvProvisioner.queryHomeActivitiesWithFallback(cmd -> {
            callsFallback.add(cmd);
            if (TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)) {
                return "Unknown command: query-activities";
            }
            if (TvProvisioner.CMD_QUERY_HOME_INTENT_FALLBACK.equals(cmd)) {
                return android9Out;
            }
            return "";
        });
        assertEquals(Arrays.asList(
                TvProvisioner.CMD_QUERY_HOME_PRIMARY,
                TvProvisioner.CMD_QUERY_HOME_INTENT_FALLBACK
        ), callsFallback);
        assertEquals(Arrays.asList(
                "com.mitv.tvhome.atv/.MainActivity",
                "com.rox.controller.tv/.HomeActivity"
        ), fallbackRes);

        assertTrue(TvProvisioner.isX86Abi("x86_64"));
        assertTrue(TvProvisioner.isX86Abi("x86"));
        assertFalse(TvProvisioner.isX86Abi("armeabi-v7a"));
        assertFalse(TvProvisioner.isX86Abi("arm64-v8a"));
    }

    @Test
    public void testOptionalAppDefaultsLowStorageAndKodiAbiResolution() throws Exception {
        // Default profile (1400 MB free): both install_mrowser and install_kodi default to true
        TvProfile normalTv = sampleLowRamTv();
        TvPersonalizePlan pNormal = TvAiPlanner.buildHeuristicPlan(normalTv, TvAiPlanner.UserPrefs.defaults(), "ok");
        assertTrue(pNormal.installMrowser);
        assertTrue(pNormal.installKodi);

        // Low storage TV (< 250 MB free): install_kodi auto-unchecked, install_mrowser stays on
        TvProfile lowStorage = new TvProfile(
                "192.168.1.50", "MiTV-8GB", "Xiaomi", "armeabi-v7a", 28, "9",
                1024, 300, 180, "com.google.android.tvlauncher",
                Collections.singletonList(new TvProfile.AppItem("com.google.android.youtube.tv", "YouTube", false, true)),
                Collections.emptyList(), 1.0f, 1.0f, 1.0f, "opportunistic", "");
        TvPersonalizePlan pLow = TvAiPlanner.buildHeuristicPlan(lowStorage, TvAiPlanner.UserPrefs.defaults(), "low");
        assertTrue(pLow.installMrowser);
        assertFalse("Kodi should auto-disable below 250 MB free", pLow.installKodi);
        assertTrue(pLow.summary.toLowerCase(java.util.Locale.US).contains("kodi"));

        // Manual override in JSON still respected
        JSONObject overrideObj = new JSONObject()
                .put("install_mrowser", false)
                .put("install_kodi", true);
        TvPersonalizePlan pOverride = TvPersonalizePlan.validateAndSanitize(overrideObj, lowStorage, TvAiPlanner.UserPrefs.defaults());
        assertFalse(pOverride.installMrowser);
        assertTrue(pOverride.installKodi);

        // Plan round-trip preserves toggles
        TvPersonalizePlan rtPlan = TvPersonalizePlan.fromJson(pOverride.toJson());
        assertNotNull(rtPlan);
        assertFalse(rtPlan.installMrowser);
        assertTrue(rtPlan.installKodi);

        // Kodi ABI directory mapping
        assertEquals("https://mirrors.kodi.tv/releases/android/arm64-v8a/",
                TvProvisioner.resolveKodiDirectoryUrl("arm64-v8a", "arm64-v8a,armeabi-v7a"));
        assertEquals("https://mirrors.kodi.tv/releases/android/arm/",
                TvProvisioner.resolveKodiDirectoryUrl("armeabi-v7a", "armeabi-v7a"));
        assertEquals("https://mirrors.kodi.tv/releases/android/arm64-v8a/",
                TvProvisioner.resolveKodiDirectoryUrl("x86_64", "x86_64,arm64-v8a"));
        assertEquals("https://mirrors.kodi.tv/releases/android/x86/",
                TvProvisioner.resolveKodiDirectoryUrl("x86_64", "x86_64,x86"));
        assertEquals("https://mirrors.kodi.tv/releases/android/x86/",
                TvProvisioner.resolveKodiDirectoryUrl("x86", "x86"));

        // Kodi HTML parser skips RC/beta/alpha/nightly and picks highest stable
        String html = "<a href=\"kodi-22.0-Piers_rc2-arm64-v8a.apk\">rc2</a>"
                + "<a href=\"kodi-22.0-Piers_beta1-arm64-v8a.apk\">b1</a>"
                + "<a href=\"kodi-21.3-Omega-arm64-v8a.apk\">21.3</a>"
                + "<a href=\"kodi-21.2-Omega-arm64-v8a.apk\">21.2</a>"
                + "<a href=\"kodi-20.5-Nexus-arm64-v8a.apk\">20.5</a>";
        assertEquals("https://mirrors.kodi.tv/releases/android/arm64-v8a/kodi-21.3-Omega-arm64-v8a.apk",
                TvProvisioner.parseLatestStableKodiApkUrl(
                        "https://mirrors.kodi.tv/releases/android/arm64-v8a/", html));
        assertTrue(TvProvisioner.isAllowedHttpsUrl("https://mirror.umd.edu/xbmc/releases/android/arm64-v8a/kodi.apk"));
        assertFalse(TvProvisioner.isAllowedHttpsUrl("http://mirror.umd.edu/kodi.apk"));
        assertFalse(TvProvisioner.isAllowedHttpsUrl("https://127.0.0.1/kodi.apk"));
    }

    @Test
    public void testRollbackSnapshotOptionalAppsAndBackwardCompatibility() throws Exception {
        // Snapshot v2 round-trip with newly installed optional apps & previous default browser
        TvBackupStore.RollbackSnapshot snap = new TvBackupStore.RollbackSnapshot(
                1700000000555L, "10.0.2.2", 15555, "TV",
                null, false, 1f, 1f, 1f, "opportunistic", "",
                Collections.emptyList(), "", "",
                "com.google.android.tvlauncher/.MainActivity",
                Collections.singletonList("com.google.android.tvlauncher"),
                Arrays.asList("net.mrowser", "org.xbmc.kodi", "com.evil.notallowed", "net.mrowser"),
                "com.google.android.tvbrowser"
        );
        JSONObject json = snap.toJson();
        TvBackupStore.RollbackSnapshot rt = TvBackupStore.RollbackSnapshot.fromJson(json);
        assertNotNull(rt);
        assertEquals(Arrays.asList("net.mrowser", "org.xbmc.kodi"), rt.installedOptionalPackages);
        assertEquals("com.google.android.tvbrowser", rt.prevDefaultBrowser);

        List<String> undo = TvBackupStore.buildUndoCommands(rt);
        int restoreBrowserIdx = undo.indexOf("cmd role add-role-holder android.app.role.BROWSER com.google.android.tvbrowser");
        int uninstallMrowserIdx = undo.indexOf("pm uninstall net.mrowser");
        int uninstallKodiIdx = undo.indexOf("pm uninstall org.xbmc.kodi");
        assertTrue("Expected restore browser role", restoreBrowserIdx >= 0);
        assertTrue("Expected uninstall net.mrowser", uninstallMrowserIdx >= 0);
        assertTrue("Expected uninstall org.xbmc.kodi", uninstallKodiIdx >= 0);
        assertTrue("Restore browser must precede uninstall net.mrowser", restoreBrowserIdx < uninstallMrowserIdx);
        assertFalse("Must never uninstall non-allowlisted package", undo.contains("pm uninstall com.evil.notallowed"));
        for (String cmd : undo) {
            assertTrue("Unsafe undo cmd: " + cmd, TvBackupStore.isSafeShellCommand(cmd));
        }

        // Empty prevDefaultBrowser removes net.mrowser role holder before uninstall
        TvBackupStore.RollbackSnapshot snapNoPrev = new TvBackupStore.RollbackSnapshot(
                2L, "10.0.2.2", 15555, "TV",
                null, false, 1f, 1f, 1f, "opportunistic", "",
                Collections.emptyList(), "", "",
                "", Collections.emptyList(),
                Collections.singletonList("net.mrowser"),
                ""
        );
        List<String> undoNoPrev = TvBackupStore.buildUndoCommands(snapNoPrev);
        assertTrue(undoNoPrev.contains("cmd role remove-role-holder android.app.role.BROWSER net.mrowser"));
        assertTrue(undoNoPrev.contains("pm uninstall net.mrowser"));

        // Backward compatibility: older snapshot JSON missing installed_optional_packages & prev_default_browser
        JSONObject oldJson = new JSONObject()
                .put("schema_version", 1)
                .put("timestamp_ms", 123L)
                .put("tv_host", "192.168.1.6")
                .put("prev_dns_mode", "opportunistic");
        TvBackupStore.RollbackSnapshot oldRt = TvBackupStore.RollbackSnapshot.fromJson(oldJson);
        assertNotNull(oldRt);
        assertTrue(oldRt.installedOptionalPackages.isEmpty());
        assertEquals("", oldRt.prevDefaultBrowser);
        List<String> oldUndo = TvBackupStore.buildUndoCommands(oldRt);
        for (String cmd : oldUndo) {
            assertFalse("Old snapshot must never emit pm uninstall", cmd.startsWith("pm uninstall "));
        }
    }
}
