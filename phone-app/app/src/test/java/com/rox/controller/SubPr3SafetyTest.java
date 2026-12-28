package com.rox.controller;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SubPr3SafetyTest {

    private static final String[] EXTENDED_PROTECTED = {
            "com.google.android.katniss",
            "com.google.android.apps.mediashell",
            "com.google.android.tts",
            "com.xiaomi.mitv.settings",
            "com.android.dynsystem",
            "com.vendor.foo.tvinput",
            "com.vendor.input.switcher",
            "com.oem.tv.remote.service",
            "com.android.tv.settings.fallbackhome"
    };

    private static TvProfile sampleProfile(List<TvProfile.AppItem> apps) {
        return new TvProfile(
                "10.0.2.2", "Test TV", "Acme", "arm64-v8a", 34, "14",
                2048, 900, 1024, "com.google.android.tvlauncher",
                apps, Collections.singletonList("HDMI 1"),
                1.0f, 1.0f, 1.0f, "opportunistic", "");
    }

    @Test
    public void extendedProtectedBlocklistEnforcedAcrossAllFourLayers() throws Exception {
        List<TvProfile.AppItem> apps = Arrays.asList(
                new TvProfile.AppItem("com.google.android.katniss", "Assistant", true, true),
                new TvProfile.AppItem("com.google.android.apps.mediashell", "Cast", true, true),
                new TvProfile.AppItem("com.google.android.tts", "TTS", true, true),
                new TvProfile.AppItem("com.xiaomi.mitv.settings", "Mi Settings", true, true),
                new TvProfile.AppItem("com.android.dynsystem", "DynSystem", true, true),
                new TvProfile.AppItem("com.vendor.foo.tvinput", "TV Input", true, true),
                new TvProfile.AppItem("com.vendor.input.switcher", "Input Switch", true, true),
                new TvProfile.AppItem("com.oem.tv.remote.service", "Remote Svc", true, true),
                new TvProfile.AppItem("com.android.tv.settings.fallbackhome", "Fallback", true, true),
                new TvProfile.AppItem("com.xiaomi.mitv.advertise", "Mi Ads", true, true)
        );
        TvProfile profile = sampleProfile(apps);

        // Layer 1: Pre-prompt filter omits every protected package.
        List<TvProfile.AppItem> promptCandidates = TvBloatScanner.filterCandidatesForPrompt(apps, profile);
        assertEquals(1, promptCandidates.size());
        assertEquals("com.xiaomi.mitv.advertise", promptCandidates.get(0).pkg);

        for (String pkg : EXTENDED_PROTECTED) {
            assertTrue("Expected protected: " + pkg, TvPersonalizePlan.isProtectedPackage(pkg));
        }

        // Layer 2: Post-AI clamp forces any protected package returned by AI to LOCKED + selected=false.
        String maliciousAiJson = "{\"items\":["
                + "{\"pkg\":\"com.google.android.katniss\",\"category\":\"safe_to_disable\",\"reason\":\"safe\"},"
                + "{\"pkg\":\"com.vendor.foo.tvinput\",\"category\":\"safe_to_disable\",\"reason\":\"safe\"},"
                + "{\"pkg\":\"com.xiaomi.mitv.settings\",\"category\":\"caution\",\"reason\":\"ok\"},"
                + "{\"pkg\":\"com.xiaomi.mitv.advertise\",\"category\":\"safe_to_disable\",\"reason\":\"ad service\"}"
                + "]}";
        Set<String> allowed = new LinkedHashSet<>(Collections.singletonList("com.xiaomi.mitv.advertise"));
        Map<String, TvProfile.AppItem> meta = new LinkedHashMap<>();
        for (TvProfile.AppItem a : apps) meta.put(a.pkg, a);
        Map<String, TvBloatScanner.ScanItem> parsed =
                TvBloatScanner.parseAiClassification(maliciousAiJson, allowed, meta, profile);
        assertNotNull(parsed);
        assertEquals(TvBloatScanner.Category.LOCKED, parsed.get("com.google.android.katniss").category);
        assertTrue(parsed.get("com.google.android.katniss").locked);
        assertEquals(TvBloatScanner.Category.LOCKED, parsed.get("com.vendor.foo.tvinput").category);
        assertEquals(TvBloatScanner.Category.LOCKED, parsed.get("com.xiaomi.mitv.settings").category);
        assertEquals(TvBloatScanner.Category.SAFE_TO_DISABLE, parsed.get("com.xiaomi.mitv.advertise").category);
        assertFalse(parsed.get("com.xiaomi.mitv.advertise").selected); // default OFF

        // Layer 3: UI model refuses selecting locked items.
        TvBloatScanner.ScanItem lockedItem = parsed.get("com.google.android.katniss");
        lockedItem.setSelected(true);
        assertFalse(lockedItem.selected);

        // Layer 4: Pre-shell guard rejects protected packages and fails closed without HOME inventory.
        TvBloatScanner.ScanItem forced = new TvBloatScanner.ScanItem(
                "com.android.dynsystem", "DynSystem", "test",
                TvBloatScanner.Category.SAFE_TO_DISABLE, true, true, false, false);
        forced.selected = true;
        TvBloatScanner.ScanItem valid = parsed.get("com.xiaomi.mitv.advertise");
        valid.setSelected(true);
        assertTrue(TvBloatScanner.buildDisableCommands(Arrays.asList(lockedItem, forced, valid), profile).isEmpty());
        TvProvisioner.HomeState homes = new TvProvisioner.HomeState(
                "com.google.android.tvlauncher/.MainActivity",
                Arrays.asList("com.google.android.tvlauncher/.MainActivity", "com.rox.controller.tv/.HomeActivity"),
                Collections.singletonList("com.google.android.tvlauncher"));
        List<String> cmds = TvBloatScanner.buildDisableCommands(
                Arrays.asList(lockedItem, forced, valid), profile, homes);
        assertEquals(Collections.singletonList("pm disable-user --user 0 com.xiaomi.mitv.advertise"), cmds);
    }

    @Test
    public void listInstalledAppsFallbackKeepsDisabledUserAppsNonSystem() {
        String e3 = "package:com.netflix.ninja\n";
        String es = "package:com.android.systemui\n";
        String allDisabled = "package:com.example.userapp\npackage:com.xiaomi.mitv.advertise\n";
        String allUser = "package:com.netflix.ninja\npackage:com.example.userapp\n";
        String allSys = "package:com.android.systemui\npackage:com.xiaomi.mitv.advertise\n";

        TvProvisioner.ClassifiedPackages cls =
                TvProvisioner.classifyPackages(e3, es, "", "", allDisabled, allUser, allSys);
        assertTrue(cls.disabledUser.contains("com.example.userapp"));
        assertFalse(cls.disabledSys.contains("com.example.userapp"));
        assertTrue(cls.disabledSys.contains("com.xiaomi.mitv.advertise"));
        assertFalse(cls.disabledUser.contains("com.xiaomi.mitv.advertise"));
        assertTrue(cls.enabledUser.contains("com.netflix.ninja"));
        assertTrue(cls.enabledSys.contains("com.android.systemui"));
    }

    @Test
    public void rollbackSnapshotV2MergePreservesHomeOptionalAppsAndBrowser() throws Exception {
        JSONObject prevCfg = new JSONObject().put("columns", 4);
        TvBackupStore.RollbackSnapshot existing = new TvBackupStore.RollbackSnapshot(
                123456L, "10.0.2.2", 15555, "MiTV4I",
                prevCfg, true, 0.5f, 0.5f, 0.5f,
                "hostname", "dns.adguard-dns.com",
                Collections.singletonList("com.xiaomi.mitv.advertise"),
                "HDMI 1", "CCTV",
                "com.google.android.tvlauncher/.MainActivity",
                Collections.singletonList("com.google.android.tvlauncher"),
                Arrays.asList(TvPersonalizePlan.MROWSER_PKG, TvPersonalizePlan.KODI_PKG),
                "com.android.chrome");

        TvBackupStore.RollbackSnapshot merged = TvBackupStore.mergeDisabledPackages(
                existing,
                Arrays.asList("com.xiaomi.mitv.advertise", "com.miui.analytics"),
                "10.0.2.2", 15555, "MiTV4I", 999999L);
        TvBackupStore.RollbackSnapshot roundTripped = TvBackupStore.RollbackSnapshot.fromJson(merged.toJson());
        assertNotNull(roundTripped);
        assertEquals(2, roundTripped.toJson().getInt("schema_version"));
        assertEquals(Arrays.asList("com.xiaomi.mitv.advertise", "com.miui.analytics"), roundTripped.disabledPackages);
        assertEquals("com.google.android.tvlauncher/.MainActivity", roundTripped.prevHomeActivity);
        assertEquals(Collections.singletonList("com.google.android.tvlauncher"), roundTripped.prevHomePackages);
        assertEquals(Arrays.asList(TvPersonalizePlan.MROWSER_PKG, TvPersonalizePlan.KODI_PKG),
                roundTripped.installedOptionalPackages);
        assertEquals("com.android.chrome", roundTripped.prevDefaultBrowser);
        assertEquals("hostname", roundTripped.prevDnsMode);
        assertEquals("dns.adguard-dns.com", roundTripped.prevDnsSpecifier);
        assertEquals(0.5f, roundTripped.prevAnimWindow, 0.001f);
        assertTrue(roundTripped.hadPreviousLauncherOverride);
        assertEquals(123456L, roundTripped.timestampMs);
    }

    @Test
    public void appPlaybookStoreBadgesCoverAllFourteenAppsWithoutDrift() throws Exception {
        String raw = new String(
                Files.readAllBytes(Paths.get("src/main/assets/app_playbooks.json")),
                StandardCharsets.UTF_8);
        Map<String, AppPlaybookStore.Entry> map = AppPlaybookStore.parsePlaybooksJson(raw);
        assertEquals(14, map.size());
        for (String pkg : map.keySet()) {
            assertTrue(AppPlaybookStore.hasPlaybook(pkg, map));
            assertEquals("Full AI", AppPlaybookStore.resolveAiBadge(true, false));
        }
        assertEquals("Launch & D-Pad", AppPlaybookStore.resolveAiBadge(true, true));
        assertEquals("Launch & D-Pad", AppPlaybookStore.resolveAiBadge(false, false));
        assertEquals("Launch & D-Pad", AppPlaybookStore.resolveAiBadge(false, true));
        assertFalse(AppPlaybookStore.hasPlaybook("com.unknown.randomapp", map));
        assertEquals("Full AI", AppPlaybookStore.badgeFor("net.mrowser", map));
        assertEquals("Launch & D-Pad", AppPlaybookStore.badgeFor("org.xbmc.kodi", map));
        assertEquals("Launch & D-Pad", AppPlaybookStore.badgeFor("com.unknown.randomapp", map));
    }

    @Test
    public void optionalApkSpaceGuardAndHashPolicyWorkFailClosed() throws Exception {
        assertNotNull(TvProvisioner.checkOptionalApkSpace(0, TvProvisioner.EST_MROWSER_INSTALL_MB, "mrowser"));
        assertNotNull(TvProvisioner.checkOptionalApkSpace(160, TvProvisioner.EST_MROWSER_INSTALL_MB, "mrowser"));
        assertNull(TvProvisioner.checkOptionalApkSpace(165, TvProvisioner.EST_MROWSER_INSTALL_MB, "mrowser"));
        assertNotNull(TvProvisioner.checkOptionalApkSpace(249, TvProvisioner.EST_KODI_INSTALL_MB, "Kodi"));
        assertNull(TvProvisioner.checkOptionalApkSpace(250, TvProvisioner.EST_KODI_INSTALL_MB, "Kodi"));

        String hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String badHash = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
        JSONObject assetWithDigest = new JSONObject().put("digest", "sha256:" + hash.toUpperCase());
        assertEquals(hash, TvProvisioner.parseGitHubAssetDigestSha256(assetWithDigest));
        assertEquals(hash, TvProvisioner.resolveExpectedSha256(assetWithDigest, Collections.emptyMap(), "app-release.apk"));
        assertTrue(TvProvisioner.verifySha256ConstantTime(hash, hash));
        assertFalse(TvProvisioner.verifySha256ConstantTime(hash, badHash));
        assertFalse(TvProvisioner.verifySha256ConstantTime("", hash));
        assertEquals(TvProvisioner.BADGE_HASH_VERIFIED, TvProvisioner.evaluateHashBadge(hash));
        assertEquals(TvProvisioner.BADGE_HASH_UNVERIFIED, TvProvisioner.evaluateHashBadge(""));

        String html = "<a href=\"kodi-21.2-Omega-arm64-v8a.apk\">apk</a>"
                + "<a href=\"kodi-21.2-Omega-arm64-v8a.apk.sha256\">sha</a>";
        assertEquals("https://mirrors.kodi.tv/releases/android/arm64-v8a/kodi-21.2-Omega-arm64-v8a.apk.sha256",
                TvProvisioner.parseOptionalChecksumLink(
                        "https://mirrors.kodi.tv/releases/android/arm64-v8a/", html,
                        "kodi-21.2-Omega-arm64-v8a.apk"));
        assertNull(TvProvisioner.parseOptionalChecksumLink(
                "https://mirrors.kodi.tv/releases/android/arm64-v8a/",
                "<a href=\"kodi-21.2-Omega-arm64-v8a.apk\">apk</a>",
                "kodi-21.2-Omega-arm64-v8a.apk"));
    }

    @Test
    public void bloatScannerRejectsInjectionFallsBackOfflineAndDefaultsOff() {
        List<TvProfile.AppItem> apps = Arrays.asList(
                new TvProfile.AppItem("com.xiaomi.mitv.advertise", "Mi Ads", true, true),
                new TvProfile.AppItem("com.xiaomi.mipicks", "GetApps", true, true),
                new TvProfile.AppItem("com.google.android.gms", "GMS", true, true),
                new TvProfile.AppItem("com.unknown.syshelper", "Helper", true, true)
        );
        TvProfile profile = sampleProfile(apps);

        // Offline fallback (no AI key) uses TvAiPlanner.KNOWN_BLOAT_PACKAGES
        TvBloatScanner.ScanReport offline = TvBloatScanner.scan(
                apps, profile, new AiAssistant.Config(AiAssistant.PROV_NONE, "", "", ""), null);
        assertFalse(offline.usedAi);
        boolean sawAds = false, sawGmsLocked = false, sawPickCaution = false;
        for (TvBloatScanner.ScanItem i : offline.items) {
            assertFalse("Every toggle must default OFF: " + i.pkg, i.selected);
            if ("com.xiaomi.mitv.advertise".equals(i.pkg)) {
                sawAds = (i.category == TvBloatScanner.Category.SAFE_TO_DISABLE);
            } else if ("com.xiaomi.mipicks".equals(i.pkg)) {
                sawPickCaution = (i.category == TvBloatScanner.Category.CAUTION);
            } else if ("com.google.android.gms".equals(i.pkg)) {
                sawGmsLocked = i.locked && i.category == TvBloatScanner.Category.LOCKED;
            }
        }
        assertTrue(sawAds && sawPickCaution && sawGmsLocked);

        // AI returning malformed JSON falls back safely to offline heuristic
        AiAssistant.Config cfg = new AiAssistant.Config(AiAssistant.PROV_GEMINI, "dummy-test-placeholder", "", "");
        TvBloatScanner.ScanReport badJson = TvBloatScanner.scan(
                apps, profile, cfg,
                (c, s, u, t, m) -> new AiAssistant.RawResult(true, "not valid json", "gemini", null));
        assertFalse(badJson.usedAi);

        // AI emitting shell command inside reason is sanitized and unknown packages are dropped
        String shellAi = "{\"items\":["
                + "{\"pkg\":\"com.unknown.notinstalled\",\"category\":\"safe_to_disable\",\"reason\":\"rm -rf /\"},"
                + "{\"pkg\":\"com.xiaomi.mitv.advertise\",\"category\":\"safe_to_disable\",\"reason\":\"pm disable-user x; rm -rf /\"}"
                + "]}";
        TvBloatScanner.ScanReport aiReport = TvBloatScanner.scan(
                apps, profile, cfg,
                (c, s, u, t, m) -> new AiAssistant.RawResult(true, shellAi, "gemini", null));
        assertTrue(aiReport.usedAi);
        for (TvBloatScanner.ScanItem i : aiReport.items) {
            assertFalse("com.unknown.notinstalled".equals(i.pkg));
            assertFalse(i.selected);
            if ("com.xiaomi.mitv.advertise".equals(i.pkg)) {
                assertFalse(TvBloatScanner.looksUnsafeShellText(i.reason));
            }
        }
    }

    @Test
    public void mayDisableFailsClosedOnHomeStockOrMissingInventory() {
        List<TvProfile.AppItem> apps = Arrays.asList(
                new TvProfile.AppItem("com.google.android.tvlauncher", "Stock", true, true),
                new TvProfile.AppItem("com.custom.oem.home", "OEM Home", true, true),
                new TvProfile.AppItem("com.rox.controller.tv", "Rox", false, true),
                new TvProfile.AppItem("com.xiaomi.mitv.advertise", "Ads", true, true)
        );
        TvProfile profile = sampleProfile(apps);
        TvProvisioner.HomeState complete = new TvProvisioner.HomeState(
                "com.custom.oem.home/.Main",
                Arrays.asList("com.custom.oem.home/.Main", "com.rox.controller.tv/.HomeActivity"),
                Collections.singletonList("com.custom.oem.home"));

        assertTrue(TvProvisioner.mayDisable("com.xiaomi.mitv.advertise", complete, profile));
        assertFalse(TvProvisioner.mayDisable("com.google.android.tvlauncher", complete, profile));
        assertFalse(TvProvisioner.mayDisable("com.custom.oem.home", complete, profile));
        assertFalse(TvProvisioner.mayDisable("com.rox.controller.tv", complete, profile));
        // Absent, empty, or invalid/incomplete inventory fails closed even for non-HOME bloatware.
        assertFalse(TvProvisioner.mayDisable("com.xiaomi.mitv.advertise", null, profile));
        assertFalse(TvProvisioner.mayDisable("com.xiaomi.mitv.advertise",
                new TvProvisioner.HomeState("", Collections.emptyList(), Collections.emptyList()), profile));
        assertFalse(TvProvisioner.mayDisable("com.xiaomi.mitv.advertise",
                new TvProvisioner.HomeState(
                        "com.custom.oem.home/.Main",
                        Arrays.asList("com.custom.oem.home/.Main", "com.rox.controller.tv/.HomeActivity"),
                        Collections.singletonList("com.custom.oem.home"),
                        false),
                profile));
        // Malformed entry inside HomeState fails closed even if inventoryComplete is true.
        assertFalse(TvProvisioner.mayDisable("com.xiaomi.mitv.advertise",
                new TvProvisioner.HomeState(
                        "com.custom.oem.home/.Main",
                        Arrays.asList("com.custom.oem.home/.Main", "com.other.home/bad component"),
                        Collections.emptyList(),
                        true),
                profile));
    }

    @Test
    public void malformedOrPartialHomeInventoryFailsClosedAcrossScannerAndBackupStore() {
        List<TvProfile.AppItem> apps = Arrays.asList(
                new TvProfile.AppItem("com.google.android.tvlauncher", "Stock", true, true),
                new TvProfile.AppItem("com.custom.oem.home", "OEM Home", true, true),
                new TvProfile.AppItem("com.rox.controller.tv", "Rox", false, true),
                new TvProfile.AppItem("com.xiaomi.mitv.advertise", "Ads", true, true)
        );
        TvProfile profile = sampleProfile(apps);

        // 1) Malformed / truncated / count-mismatched HOME activity outputs fail closed.
        String truncatedLine = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.google.android.tvlauncher/.MainActivity\n"
                + "  Activity #1:\n"
                + "    com.custom.oem.home/.MainAct...\n";
        TvProvisioner.HomeQueryResult rTrunc = TvProvisioner.parseHomeActivitiesStrict(truncatedLine);
        assertFalse(rTrunc.valid);
        assertTrue(rTrunc.sawPartialOrCorrupt);
        assertTrue(rTrunc.components.isEmpty());

        String countMismatch = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.google.android.tvlauncher/.MainActivity\n";
        TvProvisioner.HomeQueryResult rMismatch = TvProvisioner.parseHomeActivitiesStrict(countMismatch);
        assertFalse(rMismatch.valid);
        assertTrue(rMismatch.sawPartialOrCorrupt);

        String danglingHeader = "1 activity found:\n"
                + "  Activity #0:\n"
                + "    com.google.android.tvlauncher/.MainActivity\n"
                + "  Activity #1:\n";
        assertFalse(TvProvisioner.parseHomeActivitiesStrict(danglingHeader).valid);

        String badPriority = "1 activity found:\n"
                + "  Activity #0:\n"
                + "    priority=2 prefer\n"
                + "    com.google.android.tvlauncher/.MainActivity\n";
        assertFalse(TvProvisioner.parseHomeActivitiesStrict(badPriority).valid);

        String extraGarbage = "com.google.android.tvlauncher/.MainActivity\nunexpected trailing line\n";
        TvProvisioner.HomeQueryResult rGarbage = TvProvisioner.parseHomeActivitiesStrict(extraGarbage);
        assertFalse(rGarbage.valid);
        assertTrue(rGarbage.sawPartialOrCorrupt);

        // Partial/corrupt primary output must NOT fall back to a secondary command.
        java.util.List<String> calls = new java.util.ArrayList<>();
        TvProvisioner.HomeQueryResult noFallback = TvProvisioner.queryHomeActivitiesStrictWithFallback(cmd -> {
            calls.add(cmd);
            return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)
                    ? truncatedLine
                    : "com.google.android.tvlauncher/.MainActivity\n";
        });
        assertFalse(noFallback.valid);
        assertEquals(Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), calls);

        // Null runner output (transport failure / oversized truncation) fails closed immediately.
        assertFalse(TvProvisioner.queryHomeActivitiesStrictWithFallback(cmd -> null).valid);

        // Malformed resolve-activity output fails closed.
        assertFalse(TvProvisioner.parseHomeComponentStrict(
                "priority=2 preferredOrder=0\ncom.google.android.tvlauncher/.MainActivity\ngarbage\n").valid);
        assertFalse(TvProvisioner.parseHomeComponentStrict(
                "com.google.android.tvlauncher/.MainActivity\ncom.custom.oem.home/.Main\n").valid);
        assertTrue(TvProvisioner.parseHomeComponentStrict(
                "priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                        + "com.custom.oem.home/.Main\n").valid);

        // 2) Scanner and BackupStore deny disabling on invalid inventory and exclude all HOME/stock launchers.
        TvBloatScanner.ScanItem oemHome = new TvBloatScanner.ScanItem(
                "com.custom.oem.home", "OEM Home", "test",
                TvBloatScanner.Category.SAFE_TO_DISABLE, true, true, false, false);
        oemHome.selected = true;
        TvBloatScanner.ScanItem stockHome = new TvBloatScanner.ScanItem(
                "com.google.android.tvlauncher", "Stock", "test",
                TvBloatScanner.Category.SAFE_TO_DISABLE, true, true, false, false);
        stockHome.selected = true;
        TvBloatScanner.ScanItem bloat = new TvBloatScanner.ScanItem(
                "com.xiaomi.mitv.advertise", "Mi Ads", "ads",
                TvBloatScanner.Category.SAFE_TO_DISABLE, true, true, false, false);
        bloat.selected = true;

        TvProvisioner.HomeState invalidHomes = new TvProvisioner.HomeState(
                "com.custom.oem.home/.Main",
                Collections.singletonList("com.custom.oem.home/.Main"),
                Collections.singletonList("com.custom.oem.home"),
                false);
        TvProvisioner.HomeState validHomes = new TvProvisioner.HomeState(
                "com.custom.oem.home/.Main",
                Arrays.asList("com.custom.oem.home/.Main", "com.rox.controller.tv/.HomeActivity"),
                Collections.singletonList("com.custom.oem.home"),
                true);

        assertTrue(TvBloatScanner.buildDisableCommands(Arrays.asList(oemHome, stockHome, bloat), profile, null).isEmpty());
        assertTrue(TvBloatScanner.buildDisableCommands(Arrays.asList(oemHome, stockHome, bloat), profile, invalidHomes).isEmpty());
        assertEquals(
                Collections.singletonList("pm disable-user --user 0 com.xiaomi.mitv.advertise"),
                TvBloatScanner.buildDisableCommands(Arrays.asList(oemHome, stockHome, bloat), profile, validHomes));

        TvPersonalizePlan plan = new TvPersonalizePlan(
                "heuristic", "test", "Home", 4, 6,
                Collections.emptyList(), Collections.emptyList(),
                true, true, 30, 0.5f, true, false, "", "", "", "en",
                Arrays.asList(
                        new TvPersonalizePlan.DisableCandidate("com.custom.oem.home", "OEM Home", "test", true, "low"),
                        new TvPersonalizePlan.DisableCandidate("com.google.android.tvlauncher", "Stock", "test", true, "low"),
                        new TvPersonalizePlan.DisableCandidate("com.xiaomi.mitv.advertise", "Mi Ads", "ads", true, "low")),
                Collections.emptyList());
        for (String cmd : TvBackupStore.buildApplyCommands(plan, profile, invalidHomes)) {
            assertFalse("Invalid inventory must block all pm disable-user commands: " + cmd,
                    cmd.startsWith("pm disable-user"));
        }
        List<String> validApply = TvBackupStore.buildApplyCommands(plan, profile, validHomes);
        assertTrue(validApply.contains("pm disable-user --user 0 com.xiaomi.mitv.advertise"));
        assertFalse(validApply.contains("pm disable-user --user 0 com.custom.oem.home"));
        assertFalse(validApply.contains("pm disable-user --user 0 com.google.android.tvlauncher"));
    }

    @Test
    public void homeInventoryFallbackStrictlyBlocksCorruptNonZeroAndUtf8Oversized() {
        // (a) Standalone "Activity #0:" and malformed component lines mark sawPartialOrCorrupt and block fallback.
        String standaloneHeader = "  Activity #0:\n";
        TvProvisioner.HomeQueryResult hdrParsed = TvProvisioner.parseHomeActivitiesStrict(standaloneHeader);
        assertFalse(hdrParsed.valid);
        assertTrue(hdrParsed.sawPartialOrCorrupt);
        java.util.List<String> hdrCalls = new java.util.ArrayList<>();
        TvProvisioner.HomeQueryResult hdrRes = TvProvisioner.queryHomeActivitiesStrictWithFallback(cmd -> {
            hdrCalls.add(cmd);
            return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)
                    ? standaloneHeader
                    : "com.google.android.tvlauncher/.MainActivity\n";
        });
        assertFalse(hdrRes.valid);
        assertEquals(Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), hdrCalls);

        String malformedComp = "com.google.android.tvlauncher/bad..component\n";
        assertTrue(TvProvisioner.parseHomeComponentStrict(malformedComp).sawPartialOrCorrupt);
        java.util.List<String> compCalls = new java.util.ArrayList<>();
        TvProvisioner.HomeComponentResult compRes = TvProvisioner.resolveHomeComponentStrictWithFallback(cmd -> {
            compCalls.add(cmd);
            return TvProvisioner.CMD_RESOLVE_HOME_PRIMARY.equals(cmd)
                    ? malformedComp
                    : "com.google.android.tvlauncher/.MainActivity\n";
        });
        assertFalse(compRes.valid);
        assertEquals(Collections.singletonList(TvProvisioner.CMD_RESOLVE_HOME_PRIMARY), compCalls);

        // (b) Non-zero exits with partial stdout, partial stderr, mixed unavailable+partial, or empty output block fallback.
        for (AdbTransport.ShellResult badExit : Arrays.asList(
                new AdbTransport.ShellResult(1, "  Activity #0:\n", ""),
                new AdbTransport.ShellResult(255, "", "com.google.android.tvlauncher/.MainActivity\n"),
                new AdbTransport.ShellResult(127, "  Activity #0:\n", "/system/bin/sh: cmd: not found\n"),
                new AdbTransport.ShellResult(255, "Unknown command: query-activities\nActivity #0:\n", ""),
                new AdbTransport.ShellResult(1, "", "")
        )) {
            java.util.List<String> exitCalls = new java.util.ArrayList<>();
            TvProvisioner.HomeQueryResult res = TvProvisioner.queryHomeActivitiesFromShell(cmd -> {
                exitCalls.add(cmd);
                return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)
                        ? badExit
                        : new AdbTransport.ShellResult(0, "com.google.android.tvlauncher/.MainActivity\n", "");
            });
            assertFalse("Expected fail-closed for " + badExit, res.valid);
            assertEquals("Unexpected fallback for " + badExit,
                    Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), exitCalls);
        }

        // (c) Multi-byte UTF-8 exceeding 65,536 bytes while under 65,536 UTF-16 chars fails closed.
        StringBuilder multibyte = new StringBuilder(22_000);
        for (int i = 0; i < 22_000; i++) multibyte.append('\u4E2D'); // 3 UTF-8 bytes per UTF-16 char => 66,000 B
        String overBytes = multibyte.toString();
        assertTrue(overBytes.length() < TvProvisioner.MAX_HOME_OUTPUT_BYTES);
        assertTrue(overBytes.getBytes(StandardCharsets.UTF_8).length > TvProvisioner.MAX_HOME_OUTPUT_BYTES);
        assertTrue(TvProvisioner.exceedsHomeOutputByteLimit(overBytes));
        assertFalse(TvProvisioner.parseHomeActivitiesStrict(overBytes).valid);
        assertFalse(TvProvisioner.parseHomeComponentStrict(overBytes).valid);
        java.util.List<String> mbCalls = new java.util.ArrayList<>();
        assertFalse(TvProvisioner.queryHomeActivitiesFromShell(cmd -> {
            mbCalls.add(cmd);
            return new AdbTransport.ShellResult(0, overBytes, "");
        }).valid);
        assertEquals(Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), mbCalls);

        // Combined stdout + stderr > 65,536 UTF-8 bytes fails closed even when BOTH halves
        // consist exclusively of individually valid HOME_CMD_UNAVAILABLE_LINE diagnostics under 65,536 B.
        String validDiagLine = "Unknown command: query-activities\n"; // 34 UTF-8 bytes
        StringBuilder halfValidBuf = new StringBuilder(34_000);
        for (int i = 0; i < 1_000; i++) halfValidBuf.append(validDiagLine); // 34,000 B each => 68,000 B combined
        String halfValid = halfValidBuf.toString();
        assertTrue(halfValid.getBytes(StandardCharsets.UTF_8).length < TvProvisioner.MAX_HOME_OUTPUT_BYTES);
        assertTrue(halfValid.getBytes(StandardCharsets.UTF_8).length * 2 > TvProvisioner.MAX_HOME_OUTPUT_BYTES);
        assertTrue(TvProvisioner.isConfirmedCommandUnavailable(halfValid, ""));
        assertTrue(TvProvisioner.isConfirmedCommandUnavailable("", halfValid));
        assertFalse(TvProvisioner.isConfirmedCommandUnavailable(halfValid, halfValid));
        java.util.List<String> combinedCapCalls = new java.util.ArrayList<>();
        assertFalse(TvProvisioner.queryHomeActivitiesFromShell(cmd -> {
            combinedCapCalls.add(cmd);
            return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)
                    ? new AdbTransport.ShellResult(255, halfValid, halfValid)
                    : new AdbTransport.ShellResult(0, "com.google.android.tvlauncher/.MainActivity\n", "");
        }).valid);
        assertEquals(Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), combinedCapCalls);

        // Bare "Unknown command" and unrelated command names must NOT trigger fallback.
        for (String badDiag : Arrays.asList(
                "Unknown command\n",
                "Unknown command.\n",
                "Error: unknown command\n",
                "Unknown command: foo\n",
                "Error: unknown command 'foo'\n",
                "Error: unknown command 'package'\n",
                "Unknown command: list-packages\n",
                "Unknown command: 'resolve-activity\n"
        )) {
            assertFalse("Unexpected match for: " + badDiag,
                    TvProvisioner.isConfirmedCommandUnavailable(badDiag, ""));
            java.util.List<String> qCalls = new java.util.ArrayList<>();
            assertFalse(TvProvisioner.queryHomeActivitiesFromShell(cmd -> {
                qCalls.add(cmd);
                return TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)
                        ? new AdbTransport.ShellResult(255, "", badDiag)
                        : new AdbTransport.ShellResult(0, "com.google.android.tvlauncher/.MainActivity\n", "");
            }).valid);
            assertEquals("Unexpected query fallback for: " + badDiag,
                    Collections.singletonList(TvProvisioner.CMD_QUERY_HOME_PRIMARY), qCalls);

            java.util.List<String> rCalls = new java.util.ArrayList<>();
            assertFalse(TvProvisioner.resolveHomeComponentFromShell(cmd -> {
                rCalls.add(cmd);
                return TvProvisioner.CMD_RESOLVE_HOME_PRIMARY.equals(cmd)
                        ? new AdbTransport.ShellResult(255, badDiag, "")
                        : new AdbTransport.ShellResult(0, "com.google.android.tvlauncher/.MainActivity\n", "");
            }).valid);
            assertEquals("Unexpected resolve fallback for: " + badDiag,
                    Collections.singletonList(TvProvisioner.CMD_RESOLVE_HOME_PRIMARY), rCalls);
        }

        // (d) Confirmed command unavailability on stdout/stderr still falls back cleanly.
        String validListing = "2 activities found:\n"
                + "  Activity #0:\n"
                + "    priority=2 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.google.android.tvlauncher/.MainActivity\n"
                + "  Activity #1:\n"
                + "    priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true\n"
                + "    com.rox.controller.tv/.HomeActivity\n";
        java.util.List<String> fbCalls = new java.util.ArrayList<>();
        TvProvisioner.HomeQueryResult fbOk = TvProvisioner.queryHomeActivitiesFromShell(cmd -> {
            fbCalls.add(cmd);
            if (TvProvisioner.CMD_QUERY_HOME_PRIMARY.equals(cmd)) {
                return new AdbTransport.ShellResult(127, "", "/system/bin/sh: cmd: not found\n");
            }
            if (TvProvisioner.CMD_QUERY_HOME_INTENT_FALLBACK.equals(cmd)) {
                return new AdbTransport.ShellResult(255, "", "Unknown command: query-intent-activities\n");
            }
            return new AdbTransport.ShellResult(0, validListing, "");
        });
        assertTrue(fbOk.valid);
        assertEquals(Arrays.asList(
                TvProvisioner.CMD_QUERY_HOME_PRIMARY,
                TvProvisioner.CMD_QUERY_HOME_INTENT_FALLBACK,
                TvProvisioner.CMD_QUERY_HOME_PM_FALLBACK
        ), fbCalls);
        assertEquals(Arrays.asList(
                "com.google.android.tvlauncher/.MainActivity",
                "com.rox.controller.tv/.HomeActivity"
        ), fbOk.components);

        java.util.List<String> resolveFbCalls = new java.util.ArrayList<>();
        TvProvisioner.HomeComponentResult resolveOk = TvProvisioner.resolveHomeComponentFromShell(cmd -> {
            resolveFbCalls.add(cmd);
            if (TvProvisioner.CMD_RESOLVE_HOME_PRIMARY.equals(cmd)) {
                return new AdbTransport.ShellResult(1, "Error: unknown command 'resolve-activity'\n", "");
            }
            return new AdbTransport.ShellResult(0, "com.google.android.tvlauncher/.MainActivity\n", "");
        });
        assertTrue(resolveOk.valid);
        assertEquals("com.google.android.tvlauncher/.MainActivity", resolveOk.component);
        assertEquals(Arrays.asList(
                TvProvisioner.CMD_RESOLVE_HOME_PRIMARY,
                TvProvisioner.CMD_RESOLVE_HOME_PM_FALLBACK
        ), resolveFbCalls);
    }
}
