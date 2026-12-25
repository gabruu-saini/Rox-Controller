package com.rox.controller;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Local, privacy-first learned voice shortcut store (pure-Java core with injectable {@link Storage}).
 * <p>
 * Rules:
 * - Hardcoded Tier 0 ({@code AiAssistant.tryLocal}) always takes precedence.
 * - Requires 3 identical verified successes before promoting a candidate into Tier 0.
 * - Single atomic safe action only; strict anti-poisoning filter; zero secrets/PII.
 * - Bounded {@code MAX_ENTRIES = 100}, {@code MAX_CANDIDATES = 40}, {@code MAX_FILE_BYTES = 64 KB}, LRU eviction.
 * - Self-heals on missing app or runtime failure; prunes TV-specific entries on {@code forgetLocal()}.
 */
final class LearnedPlaybookStore {
    static final int SCHEMA_VERSION = 1;
    static final int REQUIRED_CONFIRMATIONS = 3;
    static final int MAX_ENTRIES = 100;
    static final int MAX_CANDIDATES = 40;
    static final int MAX_FILE_BYTES = 64 * 1024;
    static final long CANDIDATE_TTL_MS = 30L * 24L * 60L * 60L * 1000L;
    static final int MAX_BEST_RESULTS = 5;

    static final String FILE_NAME = "learned_playbooks.json";

    private static final Pattern NON_CONTENT_CHARS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}\\s+\\-]");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern SECRET_LIKE = Pattern.compile(
            "(?i)(AIza[0-9A-Za-z_-]{12,}|sk-[A-Za-z0-9_-]{12,}|gsk_[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{12,}|bearer\\s+\\S+|token\\s*=|password|rox://|-----BEGIN)");

    private static final Set<String> SAFE_ACTION_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "open_app", "open_input", "tune_channel", "play_youtube", "play_spotify",
            "play_media", "setting", "volume"
    )));

    private static final Set<String> SAFE_SETTING_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "sleep_timer", "wifi_settings", "bt_settings", "display_settings",
            "sound_settings", "app_settings", "settings", "brightness"
    )));

    private static final Set<String> BLOCKED_EXACT = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "next", "previous", "prev", "back", "select", "ok", "enter", "confirm",
            "up", "down", "left", "right", "menu", "home", "skip", "forward", "rewind",
            "pause", "resume", "stop", "play", "play it", "that one", "this one", "it",
            "more", "again", "same", "louder", "softer", "quieter",
            "volume up", "volume down", "mute", "unmute", "ch up", "ch down",
            "channel up", "channel down", "agla", "pichla", "piche", "aage", "ruk", "roko",
            "ਅਗਲਾ", "ਪਿਛਲਾ", "ਪਿੱਛੇ", "ਰੋਕੋ", "अगला", "पिछला", "पीछे", "रोको"
    )));

    private static final Set<String> BLOCKED_CONJUNCTIONS_AND_PRONOUNS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "and", "then", "after", "before", "aur", "phir", "fer", "te",
            "it", "that", "this", "other", "more", "again", "same",
            "louder", "softer", "quieter", "usko", "isko", "woh", "yeh",
            "और", "फिर", "बाद", "ਤੇ", "ਅਤੇ", "ਫਿਰ", "ਬਾਅਦ"
    )));

    interface Storage {
        String read();
        void write(String json);
    }

    interface Clock {
        long nowMs();
    }

    interface LocalMatcher {
        AiAssistant.Plan match(String utterance);
    }

    enum NBestSource {
        TIER0_LOCAL,
        LEARNED,
        AI_FALLBACK
    }

    static final class NBestDecision {
        final NBestSource source;
        final String utterance;
        final AiAssistant.Plan plan;
        final Entry learnedEntry;

        NBestDecision(NBestSource source, String utterance, AiAssistant.Plan plan, Entry learnedEntry) {
            this.source = source;
            this.utterance = utterance;
            this.plan = plan;
            this.learnedEntry = learnedEntry;
        }
    }

    static final class Entry {
        final String key;
        final String display;
        final String lang;
        final String actionJson;
        final String reply;
        int confirmCount;
        int hitCount;
        long createdAt;
        long lastUsedAt;

        Entry(String key, String display, String lang, String actionJson, String reply,
              int confirmCount, int hitCount, long createdAt, long lastUsedAt) {
            this.key = key;
            this.display = display;
            this.lang = lang;
            this.actionJson = actionJson;
            this.reply = reply;
            this.confirmCount = confirmCount;
            this.hitCount = hitCount;
            this.createdAt = createdAt;
            this.lastUsedAt = lastUsedAt;
        }

        JSONObject actionObject() {
            try {
                return new JSONObject(actionJson);
            } catch (Exception e) {
                return null;
            }
        }

        String actionType() {
            JSONObject o = actionObject();
            return o == null ? "" : o.optString("type", "");
        }

        String actionSummary() {
            return describeAction(actionObject());
        }

        AiAssistant.Plan toPlan() {
            JSONArray arr = new JSONArray();
            JSONObject a = actionObject();
            if (a != null) arr.put(a);
            return new AiAssistant.Plan(reply, lang, arr, false, false, "Instant · Learned", null);
        }
    }

    private final Storage storage;
    private final Clock clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<String, Entry> candidates = new LinkedHashMap<>();

    LearnedPlaybookStore(Context context) {
        this(new AndroidAtomicStorage(new File(context.getFilesDir(), FILE_NAME)), System::currentTimeMillis);
    }

    LearnedPlaybookStore(Storage storage, Clock clock) {
        this.storage = storage;
        this.clock = clock;
        load();
    }

    /** Normalizes utterance safely (NFC, strips leading wake word, preserves Indic combining marks). */
    static String normalize(String raw) {
        if (raw == null) return "";
        String s = Normalizer.normalize(raw, Normalizer.Form.NFC).trim();
        s = WakeWordEngine.stripLeadingWakeWord(s);
        s = s.toLowerCase(Locale.ROOT);
        s = NON_CONTENT_CHARS.matcher(s).replaceAll(" ");
        s = MULTI_SPACE.matcher(s).replaceAll(" ").trim();
        if (s.isEmpty()) return "";
        String[] tokens = s.split(" ");
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < tokens.length; i++) {
            String tok = normalizeTypo(tokens[i]);
            if (i > 0) out.append(' ');
            out.append(tok);
        }
        String res = out.toString().trim();
        if (res.length() < 3 || res.length() > 96) return "";
        return res;
    }

    private static String normalizeTypo(String t) {
        switch (t) {
            case "paly":
            case "plsy":
            case "ply":
                return "play";
            case "spotfy":
            case "spotyfy":
            case "spotifi":
                return "spotify";
            case "youtub":
            case "utube":
            case "youtbe":
                return "youtube";
            case "hotsar":
            case "hotstarr":
                return "hotstar";
            case "channle":
            case "chanel":
                return "channel";
            default:
                return t;
        }
    }

    static boolean isEligibleUtterance(String normalized) {
        if (normalized == null || normalized.isEmpty()) return false;
        if (SECRET_LIKE.matcher(normalized).find()) return false;
        if (BLOCKED_EXACT.contains(normalized)) return false;
        String[] toks = normalized.split(" ");
        for (String tok : toks) {
            if (BLOCKED_CONJUNCTIONS_AND_PRONOUNS.contains(tok)) return false;
        }
        if (normalized.contains("that one") || normalized.contains("this one")
                || normalized.contains("next one") || normalized.contains("previous one")
                || normalized.contains("stop that") || normalized.contains("play it")
                || normalized.contains("volume up") || normalized.contains("volume down")) {
            return false;
        }
        return true;
    }

    static boolean isSafeAction(
            JSONObject action,
            Set<String> cachedAppPkgs,
            Set<String> cachedInputNames,
            boolean hasFastway) {
        if (action == null) return false;
        String type = action.optString("type", "").trim();
        if (!SAFE_ACTION_TYPES.contains(type)) return false;
        switch (type) {
            case "open_app": {
                String app = action.optString("app", "").trim();
                if (app.isEmpty() || SECRET_LIKE.matcher(app).find()) return false;
                return cachedAppPkgs != null && !cachedAppPkgs.isEmpty()
                        && containsIgnoreCase(cachedAppPkgs, app);
            }
            case "open_input": {
                String name = action.optString("name", "").trim();
                if (name.isEmpty()) return false;
                if (cachedInputNames != null && !cachedInputNames.isEmpty()) {
                    return containsIgnoreCase(cachedInputNames, name);
                }
                return true;
            }
            case "tune_channel":
                return hasFastway && action.optInt("number", 0) > 0;
            case "play_youtube": {
                String q = action.optString("query", "").trim();
                return !q.isEmpty() && q.length() <= 160 && !SECRET_LIKE.matcher(q).find();
            }
            case "play_spotify": {
                String q = action.optString("query", "").trim();
                String uri = action.optString("uri", "").trim();
                return (!q.isEmpty() || !uri.isEmpty())
                        && !SECRET_LIKE.matcher(q + " " + uri).find();
            }
            case "play_media": {
                String app = action.optString("app", "").trim();
                String q = action.optString("query", "").trim();
                return !app.isEmpty() && !q.isEmpty() && !SECRET_LIKE.matcher(q).find();
            }
            case "setting": {
                String key = action.optString("key", "").trim();
                return SAFE_SETTING_KEYS.contains(key);
            }
            case "volume": {
                int v = action.optInt("value", -1);
                return v >= 0 && v <= 50;
            }
            default:
                return false;
        }
    }

    static String canonicalActionJson(JSONObject action) {
        if (action == null) return "";
        String type = action.optString("type", "").trim();
        JSONObject out = new JSONObject();
        try {
            out.put("type", type);
            switch (type) {
                case "open_app":
                    out.put("app", action.optString("app", "").trim().toLowerCase(Locale.ROOT));
                    break;
                case "open_input":
                    out.put("name", action.optString("name", "").trim());
                    break;
                case "tune_channel":
                    out.put("number", action.optInt("number", 0));
                    String chName = action.optString("name", "").trim();
                    if (!chName.isEmpty()) out.put("name", chName);
                    break;
                case "play_youtube":
                    out.put("query", action.optString("query", "").trim());
                    break;
                case "play_spotify":
                    if (action.has("query")) out.put("query", action.optString("query", "").trim());
                    if (action.has("uri")) out.put("uri", action.optString("uri", "").trim());
                    if (action.has("kind")) out.put("kind", action.optString("kind", "song").trim());
                    out.put("autoPlay", action.optBoolean("autoPlay", true));
                    break;
                case "play_media":
                    out.put("app", action.optString("app", "").trim().toLowerCase(Locale.ROOT));
                    out.put("query", action.optString("query", "").trim());
                    break;
                case "setting":
                    out.put("key", action.optString("key", "").trim());
                    String val = action.optString("value", "").trim();
                    if (!val.isEmpty()) out.put("value", val);
                    break;
                case "volume":
                    out.put("value", action.optInt("value", 0));
                    break;
                default:
                    return "";
            }
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String describeAction(JSONObject action) {
        if (action == null) return "Unknown action";
        String type = action.optString("type", "");
        switch (type) {
            case "open_app": return "Open app: " + action.optString("app", "");
            case "open_input": return "Switch input: " + action.optString("name", "");
            case "tune_channel": {
                int n = action.optInt("number", 0);
                String name = action.optString("name", "");
                return name.isEmpty() ? ("Channel " + n) : ("Channel " + n + " (" + name + ")");
            }
            case "play_youtube": return "YouTube: " + action.optString("query", "");
            case "play_spotify": {
                String q = action.optString("query", "");
                return "Spotify: " + (q.isEmpty() ? action.optString("uri", "") : q);
            }
            case "play_media": return action.optString("app", "Media") + ": " + action.optString("query", "");
            case "setting": {
                String k = action.optString("key", "");
                String v = action.optString("value", "");
                return v.isEmpty() ? ("Setting: " + k) : ("Setting: " + k + " = " + v);
            }
            case "volume": return "Volume → " + action.optInt("value", 0);
            default: return type;
        }
    }

    /**
     * Evaluates top-5 N-best STT candidates:
     * 1) Checks ALL candidates against hardcoded Tier 0 ({@code localMatcher}) first.
     * 2) Checks ALL candidates against promoted {@link LearnedPlaybookStore} entries next.
     * 3) Falls back to candidate #1 for Tier 1/2 LLM.
     */
    synchronized NBestDecision resolveNBest(
            List<String> rawCandidates,
            Set<String> cachedAppPkgs,
            LocalMatcher localMatcher) {
        List<String> capped = new ArrayList<>();
        if (rawCandidates != null) {
            for (String s : rawCandidates) {
                if (s != null && !s.trim().isEmpty()) {
                    capped.add(s.trim());
                    if (capped.size() >= MAX_BEST_RESULTS) break;
                }
            }
        }
        if (capped.isEmpty()) {
            return new NBestDecision(NBestSource.AI_FALLBACK, "", null, null);
        }
        if (localMatcher != null) {
            for (String cand : capped) {
                AiAssistant.Plan p = localMatcher.match(cand);
                if (p != null) {
                    return new NBestDecision(NBestSource.TIER0_LOCAL, cand, p, null);
                }
            }
        }
        for (String cand : capped) {
            Entry hit = match(cand, cachedAppPkgs);
            if (hit != null) {
                return new NBestDecision(NBestSource.LEARNED, cand, hit.toPlan(), hit);
            }
        }
        return new NBestDecision(NBestSource.AI_FALLBACK, capped.get(0), null, null);
    }

    /** Looks up a promoted entry. Self-heals and deletes if an open_app target is missing from current TV. */
    synchronized Entry match(String rawUtterance, Set<String> cachedAppPkgs) {
        String norm = normalize(rawUtterance);
        if (norm.isEmpty()) return null;
        String key = "global|" + norm;
        Entry e = entries.get(key);
        if (e == null) return null;

        JSONObject action = e.actionObject();
        if (action == null) {
            entries.remove(key);
            save();
            return null;
        }
        if ("open_app".equals(action.optString("type", ""))) {
            String app = action.optString("app", "").trim();
            if (cachedAppPkgs != null && !cachedAppPkgs.isEmpty() && !containsIgnoreCase(cachedAppPkgs, app)) {
                // Multi-TV self-heal: target app not installed on current TV
                entries.remove(key);
                save();
                return null;
            }
        }
        e.hitCount++;
        e.lastUsedAt = clock.nowMs();
        save();
        return e;
    }

    /**
     * Records one verified AI execution. Promotes candidate → Tier 0 entry ONLY on 3rd identical hit.
     * Returns true if a shortcut was promoted on this call.
     */
    synchronized boolean observeVerifiedSuccess(
            String rawUtterance,
            int loopIndex,
            AiAssistant.Plan plan,
            boolean hadFailure,
            String fullTrace,
            String finalReply,
            Set<String> cachedAppPkgs,
            Set<String> cachedInputNames,
            boolean hasFastway,
            boolean openAppVerifiedRunning) {
        if (loopIndex != 0 || plan == null || !plan.fromAi || plan.error != null) return false;
        if (hadFailure) return false;
        String trace = fullTrace == null ? "" : fullTrace;
        if (trace.contains("-> err") || trace.toLowerCase(Locale.ROOT).contains("unconfirmed")) return false;
        String reply = finalReply == null ? "" : finalReply.trim();
        String replyLow = reply.toLowerCase(Locale.ROOT);
        if (reply.isEmpty()
                || replyLow.contains("couldn't")
                || replyLow.contains("failed")
                || replyLow.contains("unconfirmed")
                || replyLow.contains("http_404")
                || replyLow.contains("update tv launcher")
                || replyLow.contains("needs the updated tv launcher")
                || SECRET_LIKE.matcher(reply).find()) {
            return false;
        }

        JSONArray safeActions = AiAssistant.validateActions(plan.actions);
        if (safeActions.length() != 1) return false;
        JSONObject action = safeActions.optJSONObject(0);
        if (!isSafeAction(action, cachedAppPkgs, cachedInputNames, hasFastway)) return false;
        if ("open_app".equals(action.optString("type", "")) && !openAppVerifiedRunning) return false;

        String norm = normalize(rawUtterance);
        if (!isEligibleUtterance(norm)) return false;
        String canonical = canonicalActionJson(action);
        if (canonical.isEmpty()) return false;

        String key = "global|" + norm;
        long now = clock.nowMs();
        String cleanReply = truncate(reply, 120);
        String cleanDisplay = truncate(norm, 80);

        // Existing promoted entry: reinforce or reset if action changed
        Entry existing = entries.get(key);
        if (existing != null) {
            if (existing.actionJson.equals(canonical)) {
                existing.hitCount++;
                existing.lastUsedAt = now;
                save();
                return false;
            }
            entries.remove(key);
        }

        Entry cand = candidates.get(key);
        if (cand != null && cand.actionJson.equals(canonical)) {
            cand.confirmCount++;
            cand.hitCount++;
            cand.lastUsedAt = now;
            if (cand.confirmCount >= REQUIRED_CONFIRMATIONS) {
                candidates.remove(key);
                entries.put(key, new Entry(
                        key, cleanDisplay, plan.lang, canonical, cleanReply,
                        cand.confirmCount, cand.hitCount, cand.createdAt, now));
                evictAndTrim();
                save();
                return true;
            }
            save();
            return false;
        }

        candidates.put(key, new Entry(
                key, cleanDisplay, plan.lang, canonical, cleanReply,
                1, 1, now, now));
        evictAndTrim();
        save();
        return false;
    }

    /** Self-heals by immediately deleting a learned shortcut after an execution failure. */
    synchronized boolean recordFailure(String key) {
        if (key == null || key.isEmpty()) return false;
        Entry removed = entries.remove(key);
        if (removed != null) {
            save();
            return true;
        }
        return false;
    }

    /** Prunes TV-specific shortcuts (HDMI inputs & Fastway channels) when unpairing/switching TVs. */
    synchronized int pruneTvSpecific() {
        int removed = 0;
        for (Map<String, Entry> map : Arrays.asList(entries, candidates)) {
            Iterator<Map.Entry<String, Entry>> it = map.entrySet().iterator();
            while (it.hasNext()) {
                String t = it.next().getValue().actionType();
                if ("open_input".equals(t) || "tune_channel".equals(t)) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) save();
        return removed;
    }

    synchronized boolean deleteEntry(String key) {
        if (key == null || key.isEmpty()) return false;
        boolean changed = entries.remove(key) != null;
        if (changed) save();
        return changed;
    }

    synchronized void clearAll() {
        entries.clear();
        candidates.clear();
        save();
    }

    synchronized List<Entry> listEntries() {
        List<Entry> out = new ArrayList<>(entries.values());
        out.sort((a, b) -> {
            int c = Integer.compare(b.hitCount, a.hitCount);
            return c != 0 ? c : Long.compare(b.lastUsedAt, a.lastUsedAt);
        });
        return out;
    }

    synchronized int entryCount() {
        return entries.size();
    }

    synchronized int candidateConfirmCount(String rawUtterance) {
        String norm = normalize(rawUtterance);
        if (norm.isEmpty()) return 0;
        Entry c = candidates.get("global|" + norm);
        return c == null ? 0 : c.confirmCount;
    }

    private void load() {
        entries.clear();
        candidates.clear();
        String raw = storage.read();
        if (raw == null || raw.trim().isEmpty()) return;
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) return;
        try {
            JSONObject root = new JSONObject(raw);
            if (root.optInt("schemaVersion", 0) != SCHEMA_VERSION) return;
            long now = clock.nowMs();
            loadArray(root.optJSONArray("entries"), entries, false, now);
            loadArray(root.optJSONArray("candidates"), candidates, true, now);
            evictAndTrim();
        } catch (Exception ignored) {
            entries.clear();
            candidates.clear();
        }
    }

    private static void loadArray(JSONArray arr, Map<String, Entry> target, boolean expireOld, long now) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String key = o.optString("key", "").trim();
            String display = o.optString("display", "").trim();
            String lang = o.optString("lang", "en").trim();
            JSONObject action = o.optJSONObject("action");
            String reply = o.optString("reply", "").trim();
            int confirms = Math.max(1, o.optInt("confirmCount", 1));
            int hits = Math.max(1, o.optInt("hitCount", confirms));
            long created = o.optLong("createdAt", now);
            long lastUsed = o.optLong("lastUsedAt", created);
            if (key.isEmpty() || display.isEmpty() || action == null) continue;
            if (SECRET_LIKE.matcher(display + " " + reply + " " + action).find()) continue;
            if (expireOld && (now - lastUsed) > CANDIDATE_TTL_MS) continue;
            String canon = canonicalActionJson(action);
            if (canon.isEmpty()) continue;
            target.put(key, new Entry(key, display, lang, canon, reply, confirms, hits, created, lastUsed));
        }
    }

    private void evictAndTrim() {
        long now = clock.nowMs();
        candidates.entrySet().removeIf(en -> (now - en.getValue().lastUsedAt) > CANDIDATE_TTL_MS);
        evictMapToCap(entries, MAX_ENTRIES);
        evictMapToCap(candidates, MAX_CANDIDATES);
        // Enforce hard 64 KB cap by dropping oldest candidates first, then LRU entries.
        while (serializeJson().getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
            if (!candidates.isEmpty()) {
                removeLru(candidates);
            } else if (!entries.isEmpty()) {
                removeLru(entries);
            } else {
                break;
            }
        }
    }

    private static void evictMapToCap(Map<String, Entry> map, int cap) {
        while (map.size() > cap) {
            removeLru(map);
        }
    }

    private static void removeLru(Map<String, Entry> map) {
        Entry victim = null;
        for (Entry e : map.values()) {
            if (victim == null || compareEvictionOrder(e, victim) < 0) {
                victim = e;
            }
        }
        if (victim != null) map.remove(victim.key);
    }

    private static int compareEvictionOrder(Entry a, Entry b) {
        int c = Long.compare(a.lastUsedAt, b.lastUsedAt);
        if (c != 0) return c;
        c = Integer.compare(a.hitCount, b.hitCount);
        if (c != 0) return c;
        return Long.compare(a.createdAt, b.createdAt);
    }

    private String serializeJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", SCHEMA_VERSION);
            root.put("updatedAt", clock.nowMs());
            root.put("entries", toJsonArray(entries));
            root.put("candidates", toJsonArray(candidates));
            return root.toString();
        } catch (Exception e) {
            return "{\"schemaVersion\":1,\"entries\":[],\"candidates\":[]}";
        }
    }

    private static JSONArray toJsonArray(Map<String, Entry> map) throws Exception {
        JSONArray arr = new JSONArray();
        for (Entry e : map.values()) {
            JSONObject o = new JSONObject();
            o.put("key", e.key);
            o.put("display", e.display);
            o.put("lang", e.lang);
            o.put("action", new JSONObject(e.actionJson));
            o.put("reply", e.reply);
            o.put("confirmCount", e.confirmCount);
            o.put("hitCount", e.hitCount);
            o.put("createdAt", e.createdAt);
            o.put("lastUsedAt", e.lastUsedAt);
            arr.put(o);
        }
        return arr;
    }

    private void save() {
        storage.write(serializeJson());
    }

    private static boolean containsIgnoreCase(Set<String> set, String needle) {
        for (String s : set) {
            if (s != null && s.equalsIgnoreCase(needle)) return true;
        }
        return false;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max).trim();
    }

    private static final class AndroidAtomicStorage implements Storage {
        private final AtomicFile file;

        AndroidAtomicStorage(File target) {
            this.file = new AtomicFile(target);
        }

        @Override
        public String read() {
            try {
                if (!file.getBaseFile().exists()) return "";
                byte[] bytes = file.readFully();
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                return "";
            }
        }

        @Override
        public void write(String json) {
            FileOutputStream fos = null;
            try {
                fos = file.startWrite();
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                file.finishWrite(fos);
            } catch (IOException e) {
                if (fos != null) file.failWrite(fos);
            }
        }
    }
}
