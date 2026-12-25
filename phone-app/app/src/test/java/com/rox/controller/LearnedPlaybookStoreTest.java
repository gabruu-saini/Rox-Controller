package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LearnedPlaybookStoreTest {

    private static final class MemStorage implements LearnedPlaybookStore.Storage {
        String data = "";
        @Override public String read() { return data; }
        @Override public void write(String json) { data = json; }
    }

    private static AiAssistant.Plan aiSingle(JSONObject action, String reply, String lang) {
        return new AiAssistant.Plan(reply, lang, new JSONArray().put(action), true, false, "Fast AI", null);
    }

    private static Set<String> apps(String... pkgs) {
        return new HashSet<>(Arrays.asList(pkgs));
    }

    @Test
    public void normalizationPreservesIndicCombiningMarksAndStripsLeadingWakeWord() {
        assertEquals("open plex", LearnedPlaybookStore.normalize("Hey Rox, Open Plex!"));
        assertEquals("play lo-fi on youtube", LearnedPlaybookStore.normalize("oye rox   play lo-fi on youtub"));
        // Devanagari & Gurmukhi matras (\p{M}) must remain intact
        String hi = LearnedPlaybookStore.normalize("हिंदी सिनेमा खोलो");
        assertTrue(hi.contains("ि") && hi.contains("ी") && hi.contains("ो"));
        String pa = LearnedPlaybookStore.normalize("ਪੰਜਾਬੀ ਗਾਣੇ ਚਲਾਓ");
        assertTrue(pa.contains("ਾ") && pa.contains("ੇ"));
        // Too short rejected
        assertEquals("", LearnedPlaybookStore.normalize("hi"));
        // Distinct intents do NOT collapse
        assertFalse(LearnedPlaybookStore.normalize("play kalyani on youtube")
                .equals(LearnedPlaybookStore.normalize("play kalyani on spotify")));
    }

    @Test
    public void requiresThreeIdenticalVerifiedHitsToPromoteAndResetsOnMismatch() throws Exception {
        MemStorage mem = new MemStorage();
        AtomicLong now = new AtomicLong(1_000_000L);
        LearnedPlaybookStore store = new LearnedPlaybookStore(mem, now::get);
        Set<String> installed = apps("com.plexapp.android", "com.netflix.ninja");

        JSONObject openPlex = new JSONObject().put("type", "open_app").put("app", "com.plexapp.android");
        JSONObject openNetflix = new JSONObject().put("type", "open_app").put("app", "com.netflix.ninja");

        // Hit 1 -> pending (1)
        assertFalse(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                installed, Collections.emptySet(), false, true));
        assertEquals(1, store.candidateConfirmCount("movie hub"));
        assertNull(store.match("movie hub", installed));

        // Hit 2 -> pending (2)
        assertFalse(store.observeVerifiedSuccess("Hey Rox movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                installed, Collections.emptySet(), false, true));
        assertEquals(2, store.candidateConfirmCount("movie hub"));
        assertNull(store.match("movie hub", installed));

        // Mismatch resets candidate to 1
        assertFalse(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openNetflix, "Opening Netflix.", "en"),
                false, "[open_app:com.netflix.ninja -> ok]", "Opening Netflix.",
                installed, Collections.emptySet(), false, true));
        assertEquals(1, store.candidateConfirmCount("movie hub"));

        // 3 identical hits promote on 3rd
        assertFalse(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                installed, Collections.emptySet(), false, true));
        assertFalse(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                installed, Collections.emptySet(), false, true));
        assertTrue(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                installed, Collections.emptySet(), false, true));

        LearnedPlaybookStore.Entry hit = store.match("movie hub", installed);
        assertNotNull(hit);
        assertEquals("Instant · Learned", hit.toPlan().modelBadge);

        // Reload from serialized storage preserves entry
        LearnedPlaybookStore reloaded = new LearnedPlaybookStore(mem, now::get);
        assertEquals(1, reloaded.entryCount());
    }

    @Test
    public void nBestPrefersHardcodedTier0AcrossAllFiveCandidatesThenLearned() throws Exception {
        MemStorage mem = new MemStorage();
        LearnedPlaybookStore store = new LearnedPlaybookStore(mem, () -> 1_000L);
        Set<String> installed = apps("com.plexapp.android");
        JSONObject openPlex = new JSONObject().put("type", "open_app").put("app", "com.plexapp.android");
        for (int i = 0; i < 3; i++) {
            store.observeVerifiedSuccess("cinema app", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                    false, "[open_app:com.plexapp.android -> ok]", "Opening Plex.",
                    installed, Collections.emptySet(), false, true);
        }

        // Candidate #1 matches learned, candidate #3 matches hardcoded tryLocal -> tryLocal MUST win!
        AiAssistant.Plan hard = new AiAssistant.Plan("Home.", "en", new JSONArray().put(new JSONObject().put("type", "home")), false, false, "", null);
        LearnedPlaybookStore.NBestDecision d1 = store.resolveNBest(
                Arrays.asList("cinema app", "gibberish", "go home"),
                installed,
                u -> "go home".equals(u) ? hard : null);
        assertEquals(LearnedPlaybookStore.NBestSource.TIER0_LOCAL, d1.source);
        assertEquals("go home", d1.utterance);

        // Candidate #1 misses, candidate #4 hits learned
        LearnedPlaybookStore.NBestDecision d2 = store.resolveNBest(
                Arrays.asList("sin ema", "cinnamon", "sum app", "cinema app"),
                installed,
                u -> null);
        assertEquals(LearnedPlaybookStore.NBestSource.LEARNED, d2.source);
        assertEquals("cinema app", d2.utterance);

        // None hit -> AI fallback uses candidate #1
        LearnedPlaybookStore.NBestDecision d3 = store.resolveNBest(
                Arrays.asList("unknown one", "unknown two"),
                installed,
                u -> null);
        assertEquals(LearnedPlaybookStore.NBestSource.AI_FALLBACK, d3.source);
        assertEquals("unknown one", d3.utterance);
    }

    @Test
    public void antiPoisoningRejectsForbiddenActionsContextFailuresAndUnverifiedRuns() throws Exception {
        MemStorage mem = new MemStorage();
        LearnedPlaybookStore store = new LearnedPlaybookStore(mem, () -> 1_000L);
        Set<String> installed = apps("com.plexapp.android");

        // All strictly excluded action types
        String[] forbidden = {
                "{\"type\":\"tap\",\"x\":100,\"y\":200}",
                "{\"type\":\"get_screen\"}",
                "{\"type\":\"key\",\"key\":\"down\",\"n\":1}",
                "{\"type\":\"type\",\"text\":\"secret\"}",
                "{\"type\":\"wait_ms\",\"ms\":500}",
                "{\"type\":\"fix\",\"action\":\"caches\"}",
                "{\"type\":\"confirm_reboot\"}",
                "{\"type\":\"health\"}",
                "{\"type\":\"now_playing\"}",
                "{\"type\":\"home\"}",
                "{\"type\":\"volume_delta\",\"delta\":5}",
                "{\"type\":\"mute\",\"value\":true}",
                "{\"type\":\"youtube_url\",\"url\":\"https://youtu.be/dQw4w9WgXcQ\"}"
        };
        for (String fj : forbidden) {
            store.observeVerifiedSuccess("safe phrase", 0, aiSingle(new JSONObject(fj), "Done.", "en"),
                    false, "[ok]", "Done.", installed, Collections.emptySet(), true, true);
        }
        assertEquals(0, store.candidateConfirmCount("safe phrase"));

        // Pronouns, relative commands, compound conjunctions
        JSONObject yt = new JSONObject().put("type", "play_youtube").put("query", "jazz");
        for (String bad : new String[]{"play it", "next", "volume up", "open plex and mute", "agla", "ਯੂਟਿਊਬ ਅਤੇ ਬੈਕ"}) {
            assertFalse(LearnedPlaybookStore.isEligibleUtterance(LearnedPlaybookStore.normalize(bad)));
            store.observeVerifiedSuccess(bad, 0, aiSingle(yt, "Playing.", "en"),
                    false, "[play_youtube -> ok]", "Playing.", installed, Collections.emptySet(), true, true);
        }

        // Loop > 0, hadFailure, "-> err", "unconfirmed", unverified open_app
        assertFalse(store.observeVerifiedSuccess("jazz vibes", 1, aiSingle(yt, "Playing.", "en"),
                false, "[play_youtube -> ok]", "Playing.", installed, Collections.emptySet(), false, true));
        assertFalse(store.observeVerifiedSuccess("jazz vibes", 0, aiSingle(yt, "Playing.", "en"),
                true, "[play_youtube -> ok]", "Playing.", installed, Collections.emptySet(), false, true));
        assertFalse(store.observeVerifiedSuccess("jazz vibes", 0, aiSingle(yt, "Playing.", "en"),
                false, "[play_spotify -> err:http_404]", "Playing.", installed, Collections.emptySet(), false, true));
        assertFalse(store.observeVerifiedSuccess("jazz vibes", 0, aiSingle(yt, "Playback unconfirmed.", "en"),
                false, "[play_youtube -> ok]", "Playback unconfirmed.", installed, Collections.emptySet(), false, true));
        JSONObject openPlex = new JSONObject().put("type", "open_app").put("app", "com.plexapp.android");
        assertFalse(store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening.", "en"),
                false, "[open_app -> ok]", "Opening.", installed, Collections.emptySet(), false, false));
        assertEquals(0, store.candidateConfirmCount("jazz vibes"));
        assertEquals(0, store.candidateConfirmCount("movie hub"));
    }

    @Test
    public void evictionSizeCapSelfHealAndForgetLocalPrune() throws Exception {
        MemStorage mem = new MemStorage();
        AtomicLong now = new AtomicLong(10_000L);
        LearnedPlaybookStore store = new LearnedPlaybookStore(mem, now::get);
        Set<String> installed = apps("com.plexapp.android");

        // Promote 105 entries -> capped at MAX_ENTRIES = 100 and <= 64 KB
        for (int i = 0; i < 105; i++) {
            now.addAndGet(100L);
            String phrase = "custom shortcut " + i;
            JSONObject yt = new JSONObject().put("type", "play_youtube").put("query", "track " + i);
            for (int h = 0; h < 3; h++) {
                store.observeVerifiedSuccess(phrase, 0, aiSingle(yt, "Playing " + i, "en"),
                        false, "[play_youtube -> ok]", "Playing " + i, installed, Collections.emptySet(), false, true);
            }
        }
        assertTrue(store.entryCount() <= LearnedPlaybookStore.MAX_ENTRIES);
        assertTrue(mem.data.getBytes(StandardCharsets.UTF_8).length <= LearnedPlaybookStore.MAX_FILE_BYTES);

        // Missing app on current TV self-heals
        store.clearAll();
        JSONObject openPlex = new JSONObject().put("type", "open_app").put("app", "com.plexapp.android");
        for (int h = 0; h < 3; h++) {
            store.observeVerifiedSuccess("movie hub", 0, aiSingle(openPlex, "Opening Plex.", "en"),
                    false, "[open_app -> ok]", "Opening Plex.", installed, Collections.emptySet(), false, true);
        }
        assertNull(store.match("movie hub", apps("com.other.tvapp")));
        assertEquals(0, store.entryCount());

        // Execution failure self-heals
        JSONObject yt = new JSONObject().put("type", "play_youtube").put("query", "rain");
        for (int h = 0; h < 3; h++) {
            store.observeVerifiedSuccess("sleep rain", 0, aiSingle(yt, "Playing rain.", "en"),
                    false, "[play_youtube -> ok]", "Playing rain.", installed, Collections.emptySet(), false, true);
        }
        LearnedPlaybookStore.Entry e = store.match("sleep rain", installed);
        assertNotNull(e);
        assertTrue(store.recordFailure(e.key));
        assertNull(store.match("sleep rain", installed));

        // forgetLocal() prunes open_input / tune_channel while keeping non-TV-specific shortcuts
        JSONObject inp = new JSONObject().put("type", "open_input").put("name", "HDMI 1");
        JSONObject ch = new JSONObject().put("type", "tune_channel").put("number", 101).put("name", "News");
        for (int h = 0; h < 3; h++) {
            store.observeVerifiedSuccess("sleep rain", 0, aiSingle(yt, "Playing rain.", "en"),
                    false, "[play_youtube -> ok]", "Playing rain.", installed, apps("HDMI 1"), true, true);
            store.observeVerifiedSuccess("game console", 0, aiSingle(inp, "Switching.", "en"),
                    false, "[open_input -> ok]", "Switching.", installed, apps("HDMI 1"), true, true);
            store.observeVerifiedSuccess("news channel", 0, aiSingle(ch, "Tuning.", "en"),
                    false, "[tune_channel -> ok]", "Tuning.", installed, apps("HDMI 1"), true, true);
        }
        assertEquals(3, store.entryCount());
        assertEquals(2, store.pruneTvSpecific());
        assertEquals(1, store.entryCount());
        assertNotNull(store.match("sleep rain", installed));
    }
}
