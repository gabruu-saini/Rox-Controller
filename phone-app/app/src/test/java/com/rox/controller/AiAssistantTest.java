package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests covering Phase 1 AI Brain Upgrades in {@link AiAssistant} and {@link TvAiPlanner}.
 */
public class AiAssistantTest {

    @Test
    public void testDynamicGroundingAndConditionalFastwayOmission() {
        List<AiAssistant.AppRef> manyApps = new ArrayList<>();
        manyApps.add(new AiAssistant.AppRef("Play Store", "com.android.vending"));
        manyApps.add(new AiAssistant.AppRef("Settings", "com.android.tv.settings"));
        for (int i = 0; i < 35; i++) {
            manyApps.add(new AiAssistant.AppRef("App" + i, "com.example.app" + i));
        }
        List<AiAssistant.ChannelRef> channels = Collections.singletonList(
                new AiAssistant.ChannelRef(88, "PTC Punjabi", "Punjabi"));

        // When Fastway is NOT installed, channels and tune_channel must be omitted
        AiAssistant.TvContext noFwCtx = new AiAssistant.TvContext(
                manyApps,
                Arrays.asList("HDMI 1", "HDMI 2"),
                false, false, false,
                "vol=12/50, muted=false, playback=paused, title=Sample, artist=ArtistX, sleep_timer_min=20");
        String promptNoFw = AiAssistant.buildSystemPrompt("open play store", channels, noFwCtx);
        assertTrue(promptNoFw.contains("Play Store(com.android.vending)"));
        assertTrue(promptNoFw.contains("Settings(com.android.tv.settings)"));
        assertTrue(promptNoFw.contains("HDMI 1|HDMI 2"));
        assertTrue(promptNoFw.contains("playback=paused"));
        assertTrue(promptNoFw.contains("sleep_timer_min=20"));
        assertFalse("Should omit tune_channel when Fastway not installed", promptNoFw.contains("\"type\":\"tune_channel\""));
        assertFalse("Should omit Fastway channel list when Fastway not installed", promptNoFw.contains("Known Fastway channels"));
        assertFalse("Should cap installed apps at 30", promptNoFw.contains("com.example.app34"));
        assertTrue("Should include 30th app (index 27 after 2 explicit)", promptNoFw.contains("com.example.app27"));
        assertFalse("Should omit hardcoded CCTV when TV reports actual inputs", promptNoFw.contains("CCTV Viewer (NVR)"));
        assertTrue("Should include multilingual few-shot examples", promptNoFw.contains("Examples:"));

        // When Fastway IS installed, channels and tune_channel must be attached
        AiAssistant.TvContext fwCtx = new AiAssistant.TvContext(
                Collections.singletonList(new AiAssistant.AppRef("Fastway", "com.fastway.fastwaylivetv")),
                Collections.emptyList(),
                true, true, false,
                "vol=10/50, fastway=true");
        String promptFw = AiAssistant.buildSystemPrompt("play ptc punjabi", channels, fwCtx);
        assertTrue(promptFw.contains("\"type\":\"tune_channel\""));
        assertTrue(promptFw.contains("88:PTC Punjabi"));
        assertTrue(promptFw.contains("CCTV Viewer (NVR)|HDMI1|HDMI2")); // fallback inputs when empty
    }

    @Test
    public void testValidateActionsDropsUnknownAndClampsBounds() throws Exception {
        JSONArray raw = new JSONArray()
                .put(new JSONObject().put("type", "exec_shell").put("cmd", "rm -rf /"))
                .put(new JSONObject().put("type", "volume").put("value", 99))
                .put(new JSONObject().put("type", "volume_delta").put("delta", 0))
                .put(new JSONObject().put("type", "key").put("k", "down").put("n", 99))
                .put(new JSONObject().put("type", "key").put("k", "power_nuke").put("n", 1))
                .put(new JSONObject().put("type", "youtube_search").put("query", "lofi\nbeats"))
                .put(new JSONObject().put("type", "youtube_url").put("url", "file:///etc/passwd"))
                .put(new JSONObject().put("type", "tap").put("x", -10).put("y", 200))
                .put(new JSONObject().put("type", "setting").put("key", "sleep_timer").put("value", "999"))
                .put(new JSONObject().put("type", "setting").put("key", "brightness").put("value", "1"))
                .put(new JSONObject().put("type", "setting").put("key", "factory_reset").put("value", "1"))
                .put(new JSONObject().put("type", "fix").put("action", "wipe_data"))
                .put(new JSONObject().put("type", "wait_ms").put("ms", 99999))
                .put(new JSONObject().put("type", "open_app").put("app", "com.android.vending"))
                .put(new JSONObject().put("type", "home"))
                .put(new JSONObject().put("type", "health"));

        JSONArray valid = AiAssistant.validateActions(raw);
        assertEquals(8, valid.length()); // capped at MAX_VALIDATED_ACTIONS = 8

        assertEquals("volume", valid.getJSONObject(0).getString("type"));
        assertEquals(50, valid.getJSONObject(0).getInt("value"));

        assertEquals("key", valid.getJSONObject(1).getString("type"));
        assertEquals("down", valid.getJSONObject(1).getString("k"));
        assertEquals(10, valid.getJSONObject(1).getInt("n"));

        assertEquals("play_youtube", valid.getJSONObject(2).getString("type"));
        assertEquals("lofi beats", valid.getJSONObject(2).getString("query"));

        assertEquals("setting", valid.getJSONObject(3).getString("type"));
        assertEquals("sleep_timer", valid.getJSONObject(3).getString("key"));
        assertEquals("240", valid.getJSONObject(3).getString("value"));

        assertEquals("setting", valid.getJSONObject(4).getString("type"));
        assertEquals("brightness", valid.getJSONObject(4).getString("key"));
        assertEquals("10", valid.getJSONObject(4).getString("value"));

        assertEquals("wait_ms", valid.getJSONObject(5).getString("type"));
        assertEquals(3500, valid.getJSONObject(5).getInt("ms"));

        assertEquals("open_app", valid.getJSONObject(6).getString("type"));
        assertEquals("com.android.vending", valid.getJSONObject(6).getString("app"));

        assertEquals("home", valid.getJSONObject(7).getString("type"));
    }

    @Test
    public void testActionAwareHistoryAndSpeechLocaleMapping() throws Exception {
        JSONArray history = new JSONArray();
        AiAssistant.appendHistoryEntry(history, "Open YouTube", "Opening YouTube.", "[open_app:youtube -> ok]");
        AiAssistant.appendHistoryEntry(history, "Click top", "Tap failed.", "[tap:640,360 -> err:timeout]");
        AiAssistant.appendHistoryEntry(history, "Go home", "Going Home.", "[home -> ok]");
        AiAssistant.appendHistoryEntry(history, "Turn down", "Lowering volume.", "[volume_delta:-5 -> ok]");

        assertEquals(6, history.length()); // max 6 entries (3 turn pairs)
        String firstModel = history.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("text");
        assertTrue(firstModel.contains("[Actions: [tap:640,360 -> err:timeout]]"));
        String lastModel = history.getJSONObject(5).getJSONArray("parts").getJSONObject(0).getString("text");
        assertTrue(lastModel.contains("[Actions: [volume_delta:-5 -> ok]]"));

        assertEquals("en-IN", AiAssistant.speechLocaleForVoiceLang("en"));
        assertEquals("hi-IN", AiAssistant.speechLocaleForVoiceLang("hi"));
        assertEquals("pa-IN", AiAssistant.speechLocaleForVoiceLang("pa"));
        assertEquals("en-IN", AiAssistant.speechLocaleForVoiceLang("hinglish"));
        assertEquals("en-IN", AiAssistant.speechLocaleForVoiceLang(null));
    }

    @Test
    public void testOfflineIndicCommandsHindiAndPunjabi() throws Exception {
        // Devanagari (Hindi)
        AiAssistant.Plan hiVolUp = AiAssistant.tryLocal("आवाज़ बढ़ाओ", null, false, false);
        assertNotNull(hiVolUp);
        assertEquals("hi", hiVolUp.lang);
        assertEquals("volume_delta", hiVolUp.actions.getJSONObject(0).getString("type"));
        assertEquals(5, hiVolUp.actions.getJSONObject(0).getInt("delta"));

        AiAssistant.Plan hiMute = AiAssistant.tryLocal("आवाज बंद करो", null, false, false);
        assertNotNull(hiMute);
        assertTrue(hiMute.actions.getJSONObject(0).getBoolean("mute"));

        AiAssistant.Plan hiHome = AiAssistant.tryLocal("होम जाओ", null, false, false);
        assertNotNull(hiHome);
        assertEquals("home", hiHome.actions.getJSONObject(0).getString("type"));

        AiAssistant.Plan hiCompound = AiAssistant.tryLocal("आवाज़ बढ़ाओ और यूट्यूब खोलो", null, false, false);
        assertNull("Compound Hindi command must escalate to LLM", hiCompound);

        // Gurmukhi (Punjabi)
        AiAssistant.Plan paVolDown = AiAssistant.tryLocal("ਅਵਾਜ਼ ਘੱਟ ਕਰੋ", null, false, false);
        assertNotNull(paVolDown);
        assertEquals("pa", paVolDown.lang);
        assertEquals(-5, paVolDown.actions.getJSONObject(0).getInt("delta"));

        AiAssistant.Plan paUnmute = AiAssistant.tryLocal("ਅਵਾਜ਼ ਚਾਲੂ ਕਰੋ", null, false, false);
        assertNotNull(paUnmute);
        assertFalse(paUnmute.actions.getJSONObject(0).getBoolean("mute"));

        AiAssistant.Plan paBack = AiAssistant.tryLocal("ਪਿੱਛੇ ਜਾਓ", null, false, false);
        assertNotNull(paBack);
        assertEquals("back", paBack.actions.getJSONObject(0).getString("k"));

        AiAssistant.Plan paNext = AiAssistant.tryLocal("ਅਗਲਾ ਗਾਣਾ", null, false, false);
        assertNotNull(paNext);
        assertEquals("next", paNext.actions.getJSONObject(0).getString("k"));

        AiAssistant.Plan paPause = AiAssistant.tryLocal("ਰੋਕੋ", null, false, false);
        assertNotNull(paPause);
        assertEquals("playpause", paPause.actions.getJSONObject(0).getString("k"));

        AiAssistant.Plan paCompound = AiAssistant.tryLocal("ਅਵਾਜ਼ ਵਧਾਓ ਅਤੇ ਹੋਮ ਜਾਓ", null, false, false);
        assertNull("Compound Punjabi command must escalate to LLM", paCompound);
    }

    @Test
    public void testTvAiPlannerEscalatesToTier2OnMalformedJsonAndEmptyDock() {
        TvProfile profile = new TvProfile(
                "10.0.2.2", "TV", "Google", "x86_64", 36, "16", 2048, 900, 4000,
                "com.google.android.tvlauncher",
                Arrays.asList(
                        new TvProfile.AppItem("com.google.android.youtube.tv", "YouTube", false, true),
                        new TvProfile.AppItem("com.rox.controller.tv", "Rox TV Home", false, true)
                ),
                Collections.singletonList("HDMI 1"), 1f, 1f, 1f, "opportunistic", ""
        );
        AiAssistant.Config cfg = new AiAssistant.Config(AiAssistant.PROV_GEMINI, "dummy-key", "", "");
        TvAiPlanner.UserPrefs prefs = TvAiPlanner.UserPrefs.defaults();

        // Case 1: Malformed JSON on Tier 1 -> retries once on Tier 2 -> succeeds
        List<Boolean> tiers1 = new ArrayList<>();
        TvPersonalizePlan p1 = TvAiPlanner.plan(cfg, profile, prefs, (c, sys, usr, t2, max) -> {
            tiers1.add(t2);
            if (!t2) {
                return new AiAssistant.RawResult(true, "not json at all", "Gemini Lite", null);
            }
            return new AiAssistant.RawResult(true,
                    "{\"summary\":\"Fixed\",\"columns\":4,\"dock_columns\":4,\"dock_packages\":[\"com.google.android.youtube.tv\"]}",
                    "Gemini Flash", null);
        });
        assertEquals(Arrays.asList(false, true), tiers1);
        assertTrue(p1.source.startsWith("ai:"));
        assertEquals(Collections.singletonList("com.google.android.youtube.tv"), p1.dockPackages);

        // Case 2: Empty dock on Tier 1 -> retries once on Tier 2 -> still empty -> heuristic fallback
        List<Boolean> tiers2 = new ArrayList<>();
        TvPersonalizePlan p2 = TvAiPlanner.plan(cfg, profile, prefs, (c, sys, usr, t2, max) -> {
            tiers2.add(t2);
            return new AiAssistant.RawResult(true,
                    "{\"summary\":\"Empty\",\"columns\":4,\"dock_columns\":4,\"dock_packages\":[]}",
                    t2 ? "Gemini Flash" : "Gemini Lite", null);
        });
        assertEquals(Arrays.asList(false, true), tiers2);
        assertEquals("heuristic", p2.source);
        assertFalse(p2.dockPackages.isEmpty());
    }

    @Test
    public void testTransientHttpCodes() {
        assertTrue(AiAssistant.isTransientHttpCode(429));
        assertTrue(AiAssistant.isTransientHttpCode(500));
        assertTrue(AiAssistant.isTransientHttpCode(503));
        assertFalse(AiAssistant.isTransientHttpCode(400));
        assertFalse(AiAssistant.isTransientHttpCode(401));
        assertFalse(AiAssistant.isTransientHttpCode(403));
        assertFalse(AiAssistant.isTransientHttpCode(404));
    }

    @Test
    public void testDynamicResolutionAndPlaybookInjectionInPrompt() {
        AiAssistant.TvContext ctx1080 = new AiAssistant.TvContext(
                Collections.singletonList(new AiAssistant.AppRef("Play Store", "com.android.vending")),
                Collections.singletonList("HDMI 1"),
                false, false, false,
                "vol=10/50",
                1920, 1080,
                "com.android.vending: Search icon is near the top bar.");
        String prompt = AiAssistant.buildSystemPrompt("find youtube", Collections.emptyList(), ctx1080);
        assertTrue(prompt.contains("(1920x1080)"));
        assertFalse(prompt.contains("(1280x720)"));
        assertTrue(prompt.contains("App hint: com.android.vending: Search icon is near the top bar."));

        AiAssistant.TvContext ctxDefault = new AiAssistant.TvContext(
                Collections.emptyList(), Collections.emptyList(), false, false, false,
                "vol=10/50", 0, 0, "");
        String promptDef = AiAssistant.buildSystemPrompt("hi", Collections.emptyList(), ctxDefault);
        assertTrue(promptDef.contains("(1280x720)"));
        assertFalse(promptDef.contains("App hint:"));
    }

    @Test
    public void testCompactUiObsPreservesIdAndCapsAt45() throws Exception {
        JSONArray nodes = new JSONArray();
        nodes.put(new JSONObject().put("id", "search_orb").put("x", 150).put("y", 90).put("c", true));
        for (int i = 0; i < 55; i++) {
            nodes.put(new JSONObject().put("t", "Item " + i).put("x", 100 + i).put("y", 200).put("c", true));
        }
        JSONObject raw = new JSONObject()
                .put("pkg", "com.android.vending")
                .put("width", 1920)
                .put("height", 1080)
                .put("nodes", nodes);

        String compact = MainActivity.compactUiObs(raw);
        JSONObject parsed = new JSONObject(compact);
        assertEquals(1920, parsed.getInt("width"));
        assertEquals(1080, parsed.getInt("height"));
        JSONArray outNodes = parsed.getJSONArray("nodes");
        assertEquals(45, outNodes.length());
        assertEquals("search_orb", outNodes.getJSONObject(0).getString("id"));
        assertFalse(outNodes.getJSONObject(0).has("t"));
        assertTrue(outNodes.getJSONObject(0).getBoolean("c"));
    }

    @Test
    public void testAppPlaybookStoreForegroundOnlyLookup() {
        String json = "{\"version\":1,\"playbooks\":{"
                + "\"com.rox.controller.tv\":{\"aliases\":[\"rox launcher\"],\"hint\":\"Dock row holds pinned apps.\"},"
                + "\"com.android.vending\":{\"aliases\":[\"play store\",\"google play\"],\"hint\":\"Search icon is top bar.\"}"
                + "}}";
        java.util.Map<String, AppPlaybookStore.Entry> map = AppPlaybookStore.parsePlaybooksJson(json);
        assertEquals(2, map.size());

        // Foreground exact match
        String fgHint = AppPlaybookStore.hintFor("com.android.vending", "click search", map);
        assertTrue(fgHint.contains("com.android.vending"));

        // Explicit alias mention in command when on another screen
        String aliasHint = AppPlaybookStore.hintFor("com.rox.controller.tv", "open something", map);
        assertTrue(aliasHint.contains("com.rox.controller.tv"));
        String mentionHint = AppPlaybookStore.hintFor("com.other.app", "open play store", map);
        assertTrue(mentionHint.contains("com.android.vending"));

        // Unrelated foreground + unrelated command -> empty (zero extra prompt tokens)
        assertEquals("", AppPlaybookStore.hintFor("com.other.app", "turn volume up", map));
    }

    @Test
    public void testAppPlaybookAliasLookupAndLengthCap() throws Exception {
        java.nio.file.Path asset = java.nio.file.Paths.get("src/main/assets/app_playbooks.json");
        String raw = new String(java.nio.file.Files.readAllBytes(asset), java.nio.charset.StandardCharsets.UTF_8);
        java.util.Map<String, AppPlaybookStore.Entry> map = AppPlaybookStore.parsePlaybooksJson(raw);
        assertEquals(14, map.size());

        // Every formatted hint must stay strictly <= 350 chars
        for (AppPlaybookStore.Entry e : map.values()) {
            assertTrue("Hint too long for " + e.pkg + ": " + e.formattedHint.length(),
                    e.formattedHint.length() <= AppPlaybookStore.MAX_HINT_CHARS);
        }

        // Alias match in userText overrides Rox Launcher foreground
        String browserHint = AppPlaybookStore.hintFor("com.rox.controller.tv", "open browser", map);
        assertTrue(browserHint.startsWith("net.mrowser "));
        String filesHint = AppPlaybookStore.hintFor("com.rox.controller.tv", "open file explorer", map);
        assertTrue(filesHint.startsWith("org.xbmc.kodi "));
        String filesShort = AppPlaybookStore.hintFor("com.rox.controller.tv", "show my files", map);
        assertTrue(filesShort.startsWith("org.xbmc.kodi "));

        // Word-boundary prevents "profiles" from matching "files"
        String profilesHint = AppPlaybookStore.hintFor("com.sonyliv", "switch profiles", map);
        assertTrue(profilesHint.startsWith("com.sonyliv "));

        // Longest alias match picks YouTube Music over YouTube
        String ytmHint = AppPlaybookStore.hintFor("com.rox.controller.tv", "open youtube music", map);
        assertTrue(ytmHint.startsWith("com.google.android.youtube.tvmusic "));
        String ytHint = AppPlaybookStore.hintFor("com.rox.controller.tv", "open youtube", map);
        assertTrue(ytHint.startsWith("com.google.android.youtube.tv "));

        // Oversized fields are clamped to <= MAX_HINT_CHARS
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 600; i++) huge.append('x');
        String hugeJson = "{\"version\":2,\"playbooks\":{\"com.example.big\":{\"name\":\"Big\",\"aliases\":[\"big\"],"
                + "\"nav_style\":\"left_rail\",\"ui_dump_reliable\":true,"
                + "\"search_flow\":\"" + huge + "\",\"navigation_hints\":\"" + huge + "\"}}}";
        java.util.Map<String, AppPlaybookStore.Entry> bigMap = AppPlaybookStore.parsePlaybooksJson(hugeJson);
        assertEquals(AppPlaybookStore.MAX_HINT_CHARS,
                AppPlaybookStore.hintFor("com.example.big", "hi", bigMap).length());
    }

    @Test
    public void testDynamicQuickChipsAndNoHardcodedPersonalStrings() throws Exception {
        JSONArray richApps = new JSONArray()
                .put(new JSONObject().put("pkg", "com.google.android.youtube.tv").put("label", "YouTube"))
                .put(new JSONObject().put("pkg", "com.spotify.tv.android").put("label", "Spotify"))
                .put(new JSONObject().put("pkg", "net.mrowser").put("label", "mrowser"))
                .put(new JSONObject().put("pkg", "org.xbmc.kodi").put("label", "Kodi"));
        List<String> richChips = MainActivity.buildQuickChips(richApps, true, true);
        assertTrue(richChips.contains("Open YouTube"));
        assertTrue(richChips.contains("Open Spotify"));
        assertTrue(richChips.contains("Open browser"));
        assertTrue(richChips.contains("Open file explorer"));
        assertTrue(richChips.contains("Check TV RAM"));
        assertTrue(richChips.size() <= 7);

        // Minimal stock TV: falls back to universal commands with zero personal artist/channel strings
        List<String> minChips = MainActivity.buildQuickChips(new JSONArray(), false, false);
        assertTrue(minChips.contains("Check TV RAM"));
        assertTrue(minChips.contains("Turn volume up"));
        assertTrue(minChips.contains("Movie mode"));
        assertTrue(minChips.contains("Sleep in 30 min"));
        for (List<String> list : Arrays.asList(richChips, minChips)) {
            for (String chip : list) {
                String lower = chip.toLowerCase(java.util.Locale.US);
                assertFalse(lower.contains("cheema"));
                assertFalse(lower.contains("tutor"));
                assertFalse(lower.contains("punjabi 101"));
                assertFalse(lower.contains("pogo"));
            }
        }
    }

    @Test
    public void testConnectionValidationRejectsEmptyOrInvalidConfigs() {
        AiAssistant.TestResult rNull = AiAssistant.testConnection(null);
        assertFalse(rNull.ok);
        assertFalse(rNull.error.isEmpty());

        AiAssistant.TestResult rNone = AiAssistant.testConnection(
                new AiAssistant.Config(AiAssistant.PROV_NONE, "", "", ""));
        assertFalse(rNone.ok);
        assertTrue(rNone.error.toLowerCase(java.util.Locale.US).contains("offline"));

        AiAssistant.TestResult rEmptyKey = AiAssistant.testConnection(
                new AiAssistant.Config(AiAssistant.PROV_GEMINI, "", "", ""));
        assertFalse(rEmptyKey.ok);
        assertTrue(rEmptyKey.error.toLowerCase(java.util.Locale.US).contains("api key"));

        AiAssistant.TestResult rBadUrl = AiAssistant.testConnection(
                new AiAssistant.Config(AiAssistant.PROV_OLLAMA, "", "", "ftp://127.0.0.1:9"));
        assertFalse(rBadUrl.ok);
        assertTrue(rBadUrl.error.contains("http"));

        // Unreachable local server fails cleanly with non-empty error
        AiAssistant.TestResult rDeadLocal = AiAssistant.testConnection(
                new AiAssistant.Config(AiAssistant.PROV_OLLAMA, "", "qwen2.5:7b", "http://127.0.0.1:1/v1/chat/completions"));
        assertFalse(rDeadLocal.ok);
        assertFalse(rDeadLocal.error.isEmpty());
    }

    @Test
    public void testRecoverableInstallDropDetection() {
        assertTrue(TvProvisioner.isRecoverableInstallDrop(new java.io.EOFException("eof")));
        assertTrue(TvProvisioner.isRecoverableInstallDrop(new java.net.SocketTimeoutException("timeout")));
        assertTrue(TvProvisioner.isRecoverableInstallDrop(
                new java.io.IOException("ADB connection dropped during APK install")));
        assertFalse(TvProvisioner.isRecoverableInstallDrop(
                new java.io.IOException("INSTALL_FAILED_INSUFFICIENT_STORAGE")));
    }

    @Test
    public void testShouldUseTier2Routing() {
        // Screen observation turns must stay on Tier 1 (fast flash-lite) unless an action failed
        assertFalse(AiAssistant.shouldUseTier2("tap search", false, "{\"nodes\":[]}", null));
        assertFalse(AiAssistant.shouldUseTier2("Read the TV screen and tap Search", false,
                "{\"pkg\":\"com.spotify.tv.android\",\"nodes\":[{\"t\":\"Search\"}]}", "[get_screen -> ok]"));

        // Action-failure retries escalate to Tier 2
        assertTrue(AiAssistant.shouldUseTier2("tap search", false, null, "[tap:640,360 -> err:timeout]"));
        assertTrue(AiAssistant.shouldUseTier2("tap search", false, "{\"nodes\":[]}", "[tap:640,360 -> err:timeout]"));
        assertTrue(AiAssistant.shouldUseTier2("tap search", false, null, "previous step failed"));

        // Without observation/feedback, follow command complexity
        assertFalse(AiAssistant.shouldUseTier2("open youtube", false, null, null));
        assertTrue(AiAssistant.shouldUseTier2("Read the TV screen and tap Search", false, null, null));
    }

    @Test
    public void testUnreadableScreenShortCircuitHelpers() throws Exception {
        assertTrue(MainActivity.isScreenUnreadable(null));

        JSONObject secure = new JSONObject()
                .put("pkg", "com.amazon.avod")
                .put("secure", true)
                .put("width", 1920)
                .put("height", 1080)
                .put("nodes", new JSONArray());
        assertTrue(MainActivity.isScreenUnreadable(secure));
        JSONObject secureObs = new JSONObject(MainActivity.compactUiObs(secure));
        assertTrue(secureObs.getBoolean("unreadable_screen"));
        assertTrue(secureObs.getBoolean("secure"));
        assertEquals("com.amazon.avod", secureObs.getString("pkg"));
        assertEquals(1920, secureObs.getInt("width"));

        JSONObject sparse = new JSONObject()
                .put("pkg", "org.xbmc.kodi")
                .put("width", 1920)
                .put("height", 1080)
                .put("nodes", new JSONArray().put(new JSONObject().put("t", "only_one")));
        assertTrue(MainActivity.isScreenUnreadable(sparse));
        JSONObject sparseObs = new JSONObject(MainActivity.compactUiObs(sparse));
        assertTrue(sparseObs.getBoolean("unreadable_screen"));
        assertEquals("sparse_nodes", sparseObs.getString("reason"));

        JSONObject normal = new JSONObject()
                .put("pkg", "com.spotify.tv.android")
                .put("nodes", new JSONArray()
                        .put(new JSONObject().put("t", "Search").put("x", 100).put("y", 100))
                        .put(new JSONObject().put("t", "Home").put("x", 100).put("y", 200)));
        assertFalse(MainActivity.isScreenUnreadable(normal));
        JSONObject normalObs = new JSONObject(MainActivity.compactUiObs(normal));
        assertFalse(normalObs.has("unreadable_screen"));
        assertEquals(2, normalObs.getJSONArray("nodes").length());
    }
}
