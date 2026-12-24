package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-provider 2-tier voice AI agent for Rox Controller:
 * - Tier 0 (offline, <5 ms): instant local matcher for apps, CCTV, Fastway channels, volume, media, sleep timer, routines.
 * - Cloud providers (per-phone API keys in SharedPreferences — never hardcoded):
 *     gemini | openai | anthropic | groq | openrouter
 * - Offline Local AI (BYO GPU/RAM rig):
 *     ollama (any OpenAI-compatible local server: Ollama, LM Studio, llama.cpp, vLLM)
 * - Tier-0-only: none
 */
final class AiAssistant {
    static final String PROV_GEMINI = "gemini";
    static final String PROV_OPENAI = "openai";
    static final String PROV_ANTHROPIC = "anthropic";
    static final String PROV_GROQ = "groq";
    static final String PROV_OPENROUTER = "openrouter";
    static final String PROV_OLLAMA = "ollama";
    static final String PROV_NONE = "none";

    static final class ProviderMeta {
        final String id;
        final String label;
        final String shortLabel;
        final String keyHint;
        final String defaultModelFast;
        final String defaultModelSmart;
        final boolean needsKey;
        final boolean isLocal;

        ProviderMeta(String id, String label, String shortLabel, String keyHint,
                     String defaultModelFast, String defaultModelSmart,
                     boolean needsKey, boolean isLocal) {
            this.id = id;
            this.label = label;
            this.shortLabel = shortLabel;
            this.keyHint = keyHint;
            this.defaultModelFast = defaultModelFast;
            this.defaultModelSmart = defaultModelSmart;
            this.needsKey = needsKey;
            this.isLocal = isLocal;
        }
    }

    static final ProviderMeta[] PROVIDERS = {
        new ProviderMeta(PROV_GEMINI, "Google Gemini", "Gemini", "Paste Gemini API key…",
                "gemini-3.1-flash-lite", "gemini-3-flash-preview", true, false),
        new ProviderMeta(PROV_OPENAI, "OpenAI (GPT)", "OpenAI", "Paste OpenAI API key (sk-…)…",
                "gpt-4o-mini", "gpt-4o", true, false),
        new ProviderMeta(PROV_ANTHROPIC, "Anthropic Claude", "Claude", "Paste Anthropic API key (sk-ant-…)…",
                "claude-haiku-4-5-20251001", "claude-sonnet-4-5-20250929", true, false),
        new ProviderMeta(PROV_GROQ, "Groq (Llama Fast)", "Groq", "Paste Groq API key (gsk_…)…",
                "llama-3.1-8b-instant", "llama-3.3-70b-versatile", true, false),
        new ProviderMeta(PROV_OPENROUTER, "OpenRouter", "OpenRouter", "Paste OpenRouter key (sk-or-…)…",
                "google/gemini-2.5-flash-lite", "anthropic/claude-sonnet-4.5", true, false),
        new ProviderMeta(PROV_OLLAMA, "Offline Local AI (Ollama / LM Studio)", "Local AI", "Optional API token…",
                "qwen2.5:7b", "qwen2.5:7b", false, true),
        new ProviderMeta(PROV_NONE, "Built-in Instant Commands Only", "Offline", "",
                "", "", false, false),
    };

    static ProviderMeta metaFor(String id) {
        if (id != null) {
            for (ProviderMeta m : PROVIDERS) if (m.id.equals(id)) return m;
        }
        return PROVIDERS[0];
    }

    static final class Config {
        final String provider;
        final String apiKey;
        final String customModel;
        final String localUrl;

        Config(String provider, String apiKey, String customModel, String localUrl) {
            this.provider = provider == null || provider.isEmpty() ? PROV_GEMINI : provider;
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.customModel = customModel == null ? "" : customModel.trim();
            this.localUrl = (localUrl == null || localUrl.trim().isEmpty())
                    ? "http://192.168.1.100:11434/v1/chat/completions" : localUrl.trim();
        }

        boolean isReady() {
            ProviderMeta m = metaFor(provider);
            if (PROV_NONE.equals(provider)) return false;
            if (m.isLocal) return !localUrl.isEmpty();
            return !apiKey.isEmpty();
        }
    }

    private static final String[] GEMINI_TIER1_MODELS = {
        "gemini-3.1-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.1-flash-lite-preview",
        "gemini-3-flash-preview"
    };
    private static final String[] GEMINI_TIER2_MODELS = {
        "gemini-3-flash-preview",
        "gemini-3.1-flash-lite",
        "gemini-flash-lite-latest"
    };

    static final class RawResult {
        final boolean ok;
        final String text;
        final String providerBadge;
        final String error;

        RawResult(boolean ok, String text, String providerBadge, String error) {
            this.ok = ok;
            this.text = text == null ? "" : text;
            this.providerBadge = providerBadge == null ? "" : providerBadge;
            this.error = error;
        }
    }

    static final class Plan {
        final String reply;
        final String lang; // "en", "hi", "pa", "hinglish"
        final JSONArray actions;
        final boolean fromAi;
        final boolean usedTier2;
        final String modelBadge;
        final String error;

        Plan(String reply, String lang, JSONArray actions, boolean fromAi,
             boolean usedTier2, String modelBadge, String error) {
            this.reply = reply;
            this.lang = lang != null ? lang : "en";
            this.actions = actions != null ? actions : new JSONArray();
            this.fromAi = fromAi;
            this.usedTier2 = usedTier2;
            this.modelBadge = modelBadge == null ? "" : modelBadge;
            this.error = error;
        }
    }

    static final class ChannelRef {
        final int num;
        final String name;
        final String genre;
        ChannelRef(int num, String name, String genre) {
            this.num = num;
            this.name = name;
            this.genre = genre;
        }
    }

    private AiAssistant() {}

    static Plan plan(String rawText, Config cfg, List<ChannelRef> channels,
                     boolean isFastway, String tvStateSummary, JSONArray history,
                     String screenObservation) {
        return plan(rawText, cfg, channels, isFastway, false, tvStateSummary, history, screenObservation);
    }

    static Plan plan(String rawText, Config cfg, List<ChannelRef> channels,
                     boolean isFastway, boolean isSpotify, String tvStateSummary, JSONArray history,
                     String screenObservation) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) return new Plan("Tell me what to do on the TV.", "en", null, false, false, "", null);

        // If continuing a ReAct screen-reading loop, skip offline matcher and call AI directly
        if (screenObservation == null) {
            Plan local = tryLocal(text, channels, isFastway, isSpotify);
            if (local != null) return local;
        }

        if (cfg == null || PROV_NONE.equals(cfg.provider)) {
            return new Plan(
                "Offline matcher handles apps, CCTV, channels, volume, sleep timer & routines. Pick an AI provider in More → AI Voice Assistant for full smart TV control.",
                "en", null, false, false, "Offline", "no_provider"
            );
        }

        ProviderMeta meta = metaFor(cfg.provider);
        if (meta.needsKey && cfg.apiKey.isEmpty()) {
            return new Plan(
                "Add your " + meta.label + " key in More → AI Voice Assistant for full smart TV control in English, Hindi & Punjabi.",
                "en", null, false, false, "No Key", "no_key"
            );
        }

        boolean smart = (screenObservation != null) || isComplexCommand(text, history != null && history.length() > 0);
        String systemPrompt = buildSystemPrompt(text, channels, isFastway, tvStateSummary);
        String userMsg = screenObservation == null ? text
                : (text + "\n[Current TV screen observation]: " + screenObservation
                        + "\nChoose the exact tap/key action to finish the user's request, or reply if done.");

        switch (cfg.provider) {
            case PROV_OPENAI:
                return callOpenAiCompat("https://api.openai.com/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, false, true);
            case PROV_GROQ:
                return callOpenAiCompat("https://api.groq.com/openai/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, false, true);
            case PROV_OPENROUTER:
                return callOpenAiCompat("https://openrouter.ai/api/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, true, false);
            case PROV_OLLAMA: {
                String endpoint = normalizeLocalEndpoint(cfg.localUrl);
                return callOpenAiCompat(endpoint,
                        cfg.apiKey,
                        pickModel(cfg.customModel, meta.defaultModelFast),
                        systemPrompt, history, userMsg, "Local AI", smart, false, false);
            }
            case PROV_ANTHROPIC:
                return callAnthropic(cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, smart);
            case PROV_GEMINI:
            default:
                return callGemini(cfg.apiKey, cfg.customModel, systemPrompt, history, userMsg, smart);
        }
    }

    static RawResult callJsonPrompt(Config cfg, String systemPrompt, String userPrompt,
                                    boolean useTier2, int maxTokens) {
        if (cfg == null || PROV_NONE.equals(cfg.provider)) {
            return new RawResult(false, "", "Offline", "no_provider");
        }
        ProviderMeta meta = metaFor(cfg.provider);
        if (meta.needsKey && cfg.apiKey.isEmpty()) {
            return new RawResult(false, "", "No Key", "no_key");
        }
        String sys = systemPrompt == null ? "" : systemPrompt;
        String usr = userPrompt == null ? "" : userPrompt;
        int tokens = Math.max(128, Math.min(4096, maxTokens));
        int readTimeoutMs = 18000;

        switch (cfg.provider) {
            case PROV_OPENAI:
                return callOpenAiCompatRaw("https://api.openai.com/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, false, true, tokens, readTimeoutMs);
            case PROV_GROQ:
                return callOpenAiCompatRaw("https://api.groq.com/openai/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, false, true, tokens, readTimeoutMs);
            case PROV_OPENROUTER:
                return callOpenAiCompatRaw("https://openrouter.ai/api/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, true, false, tokens, readTimeoutMs);
            case PROV_OLLAMA: {
                String endpoint = normalizeLocalEndpoint(cfg.localUrl);
                return callOpenAiCompatRaw(endpoint,
                        cfg.apiKey,
                        pickModel(cfg.customModel, meta.defaultModelFast),
                        sys, null, usr, "Local AI", false, false, tokens, readTimeoutMs);
            }
            case PROV_ANTHROPIC:
                return callAnthropicRaw(cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, useTier2, tokens, readTimeoutMs);
            case PROV_GEMINI:
            default:
                return callGeminiRaw(cfg.apiKey, cfg.customModel, sys, null, usr, useTier2, tokens, readTimeoutMs);
        }
    }

    private static String pickModel(String custom, String fallback) {
        return (custom != null && !custom.trim().isEmpty()) ? custom.trim() : fallback;
    }

    private static String normalizeLocalEndpoint(String raw) {
        String u = raw.trim().replaceAll("/+$", "");
        if (u.endsWith("/chat/completions")) return u;
        if (u.endsWith("/v1")) return u + "/chat/completions";
        return u + "/v1/chat/completions";
    }

    private static boolean isComplexCommand(String raw, boolean hasHistory) {
        String q = raw.toLowerCase(Locale.US);
        if (q.length() > 55) return true;
        if (q.matches(".*\\b(and|then|after|before|aur|phir|fer|te|also|if|but|second|third|first|click|tap|setting|settings|wifi|wi-fi|bluetooth|brightness|sleep in|timer|because|why|recommend|suggest|movie mode|morning mode|bedtime|night mode)\\b.*")) {
            return true;
        }
        if (hasHistory && q.matches(".*\\b(it|that|this|more|again|louder|softer|quieter|next one|previous one|other|cancel|stop that)\\b.*")) {
            return true;
        }
        return false;
    }

    static String detectLangCode(String text) {
        if (text == null) return "en";
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x0A00 && ch <= 0x0A7F) return "pa"; // Gurmukhi
            if (ch >= 0x0900 && ch <= 0x097F) return "hi"; // Devanagari
        }
        String l = text.toLowerCase(Locale.US);
        if (l.matches(".*\\b(kardo|karo|chalao|chala|laga|lagao|awaz|band|kholo|de|nu|da|di|te|haan|theek|thoda|kam|zyada|piche|aage|hai|ho|raha)\\b.*")) {
            return "hinglish";
        }
        return "en";
    }

    // ------------------------------------------------------------ Tier 0: Instant offline matcher

    private static Plan tryLocal(String raw, List<ChannelRef> channels, boolean isFastway, boolean isSpotify) {
        String q = raw.toLowerCase(Locale.US).replaceAll("[^a-z0-9\\s+\\-]", " ").replaceAll("\\s+", " ").trim();
        if (q.isEmpty()) return null;
        String lang = detectLangCode(raw);
        if ("pa".equals(lang) || "hi".equals(lang)) return null;

        q = q.replaceAll("\\b(paly|plsy|ply)\\b", "play")
             .replaceAll("\\b(spotfy|spotyfy|spotifi)\\b", "spotify")
             .replaceAll("\\b(youtub|utube|youtbe)\\b", "youtube")
             .replaceAll("\\b(hotsar|hotstarr)\\b", "hotstar")
             .replaceAll("\\b(channle|chanel)\\b", "channel");

        try {
            if (q.matches(".*\\b(and|then|aur|phir|fer|after|also|setting|settings|wifi|bluetooth|brightness|click|tap)\\b.*")) {
                return null;
            }
            if (q.matches(".*\\b(movie mode|cinema mode)\\b.*")) {
                JSONArray arr = new JSONArray()
                        .put(new JSONObject().put("type", "fix").put("action", "kill"))
                        .put(new JSONObject().put("type", "volume").put("value", 20));
                return new Plan("Movie mode ready. Closed background apps and set volume to 20.", "en", arr, false, false, "Instant", null);
            }
            if (q.matches(".*\\b(good night|bedtime|night mode)\\b.*")) {
                JSONArray arr = new JSONArray()
                        .put(new JSONObject().put("type", "volume").put("value", 6))
                        .put(new JSONObject().put("type", "setting").put("key", "sleep_timer").put("value", "30"));
                return new Plan("Good night. Volume lowered to 6 and sleep timer set for 30 minutes.", "en", arr, false, false, "Instant", null);
            }
            if (q.matches(".*\\b(cancel|stop|off) sleep timer\\b.*")) {
                return single("Sleep timer cancelled.", "en",
                        new JSONObject().put("type", "setting").put("key", "sleep_timer").put("value", "0"));
            }
            Matcher sleepM = Pattern.compile(".*\\b(?:sleep|turn off|switch off|power off)(?: the)?(?: tv)?(?: in| after)? (\\d{1,3}) ?(?:min|mins|minute|minutes|hr|hour|hours)\\b.*").matcher(q);
            if (sleepM.matches()) {
                int n = Integer.parseInt(sleepM.group(1));
                if (q.contains("hr") || q.contains("hour")) n *= 60;
                return single("TV will sleep in " + n + " minutes.", "en",
                        new JSONObject().put("type", "setting").put("key", "sleep_timer").put("value", String.valueOf(n)));
            }
            if (q.matches("^(sleep|turn off tv|tv off|switch off tv|put tv to sleep)$")) {
                return single("Putting the TV to sleep.", "en",
                        new JSONObject().put("type", "setting").put("key", "sleep_now").put("value", "1"));
            }
            if (q.matches("^(wake|wake up tv|turn on tv|wake tv)$")) {
                return single("Waking the TV.", "en",
                        new JSONObject().put("type", "setting").put("key", "wake").put("value", "1"));
            }
            if (q.matches(".*\\b(reboot|restart tv|restart the tv|power cycle)\\b.*")) {
                return single("Confirm before restarting the TV.", "en",
                        new JSONObject().put("type", "confirm_reboot"));
            }
            if (q.matches(".*\\b(restart home|restart launcher|fix home|home stuck)\\b.*")) {
                return single("Restarting TV Home.", "en",
                        new JSONObject().put("type", "fix").put("action", "restart_launcher"));
            }
            if (q.matches(".*\\b(clear cache|clear caches|clean cache|clean tv|optimize tv|speed up tv|free space)\\b.*")) {
                return single("Clearing TV app caches.", "en",
                        new JSONObject().put("type", "fix").put("action", "caches"));
            }
            if (q.matches(".*\\b(close apps|close all apps|kill apps|stop background apps|close background apps)\\b.*")) {
                return single("Closing background apps.", "en",
                        new JSONObject().put("type", "fix").put("action", "kill"));
            }
            if (q.matches(".*\\b(ram|memory|storage|health|status|tv health)\\b.*")) {
                return single("Checking TV health…", "en", new JSONObject().put("type", "health"));
            }
            if (q.matches(".*\\b(what s playing|whats playing|what is playing|now playing|current song|current video)\\b.*")) {
                return single("Checking what's playing…", "en", new JSONObject().put("type", "now_playing"));
            }

            // Media transport (next / prev / stop) before generic play regex
            if (q.matches("^(next|next song|next track|skip|skip song|skip track|skip this|agla gaana|agla song)$")) {
                return single("Skipping to next track.", "en", new JSONObject().put("type", "key").put("k", "next").put("n", 1));
            }
            if (q.matches("^(prev|previous|previous song|previous track|last song|prev track|pichla gaana|pichla song)$")) {
                return single("Going to previous track.", "en", new JSONObject().put("type", "key").put("k", "prev").put("n", 1));
            }
            if (q.matches("^(stop music|stop song|stop playback|stop audio|gaana band|music band)$")) {
                return single("Stopping playback.", "en", new JSONObject().put("type", "key").put("k", "stop").put("n", 1));
            }
            if (q.matches("^(hit play|press play|start playing|play this|play it)$")) {
                return single("Starting playback.", "en",
                        new JSONObject().put("type", "key").put("k", isSpotify ? "ok" : "playpause").put("n", 1));
            }
            if (q.matches("^(?:play |open |put on |listen to )?(?:my )?(?:liked songs|liked music|favourite songs|favorite songs|saved songs)(?: on spotify| please)?$")) {
                return single("Opening your Liked Songs on Spotify.", "en",
                        new JSONObject().put("type", "play_spotify")
                                .put("uri", "spotify:collection:tracks")
                                .put("query", "Liked Songs")
                                .put("kind", "playlist")
                                .put("autoPlay", true));
            }

            Matcher playOn = Pattern.compile("^(play|search|find|listen to|put on|watch|start) (.+?) (?:on|in|from|via) (spotify|youtube|hotstar|jiohotstar|prime video|prime|netflix|vzy)(?: app| tv| please)?$").matcher(q);
            if (playOn.matches()) {
                String verb = playOn.group(1);
                boolean autoPlay = !verb.equals("search") && !verb.equals("find");
                String mediaQ = playOn.group(2).replaceFirst("^(the song|song|track|music|video|movie|show|the) ", "").trim();
                String app = playOn.group(3);
                if (!mediaQ.isEmpty()) {
                    if (app.contains("spotify")) {
                        String kind = detectSpotifyKind(mediaQ);
                        return single((autoPlay ? "Playing " : "Searching ") + mediaQ + " on Spotify.", "en",
                                new JSONObject().put("type", "play_spotify")
                                        .put("query", mediaQ)
                                        .put("kind", kind)
                                        .put("autoPlay", autoPlay));
                    } else if (app.contains("youtube")) {
                        return single((autoPlay ? "Playing " : "Searching ") + mediaQ + " on YouTube.", "en",
                                new JSONObject().put("type", autoPlay ? "play_youtube" : "play_media")
                                        .put("app", "youtube")
                                        .put("query", mediaQ));
                    } else {
                        return single("Opening " + mediaQ + " on " + app + ".", "en",
                                new JSONObject().put("type", "play_media").put("app", app).put("query", mediaQ));
                    }
                }
            }

            if (q.matches("^(open |switch to |show |go to |put |play )?(cctv|camera|cameras|nvr|hdmi ?3|security camera)( on tv| please)?$")) {
                return single("Opening CCTV Viewer.", "en", new JSONObject().put("type", "open_input").put("name", "CCTV Viewer (NVR)"));
            }
            Matcher hm = Pattern.compile("^(?:open |switch to |show |go to )?hdmi ?([123])$").matcher(q);
            if (hm.matches()) {
                String n = hm.group(1);
                String name = "3".equals(n) ? "CCTV Viewer (NVR)" : "HDMI " + n;
                return single("Switching to " + name + ".", "en", new JSONObject().put("type", "open_input").put("name", name));
            }
            if (q.matches("^(go )?(home|tv home|main screen|exit to home)( please)?$")) {
                return single("Going Home.", "en", new JSONObject().put("type", "home"));
            }
            if (q.matches("^(go )?(back|piche)( please)?$")) {
                return single("Going back.", "en", new JSONObject().put("type", "key").put("k", "back").put("n", 1));
            }
            if (q.matches("^(open )?menu$")) {
                return single("Opening menu.", "en", new JSONObject().put("type", "key").put("k", "menu").put("n", 1));
            }
            if (q.matches("^(pause|play|resume|play pause|stop playing|ruk|roko)( it| video| movie| song| tv)?$")) {
                return single("Toggling play/pause.", "en", new JSONObject().put("type", "key").put("k", "playpause").put("n", 1));
            }
            if (q.matches("^(next channel|channel up|ch up|agla channel)$")) {
                return single("Next channel.", "en", new JSONObject().put("type", "key").put("k", "chup").put("n", 1));
            }
            if (q.matches("^(previous channel|prev channel|channel down|ch down|pichla channel)$")) {
                return single("Previous channel.", "en", new JSONObject().put("type", "key").put("k", "chdown").put("n", 1));
            }
            if (q.matches("^(forward|fast forward|skip forward|aage)$")) {
                return single("Skipping forward.", "en", new JSONObject().put("type", "key").put("k", "forward").put("n", 1));
            }
            if (q.matches("^(rewind|skip back|go back a bit)$")) {
                return single("Rewinding.", "en", new JSONObject().put("type", "key").put("k", "rewind").put("n", 1));
            }
            if (q.matches("^(press |select |click )?(ok|enter|select|confirm)$")) {
                return single("Pressed OK.", "en", new JSONObject().put("type", "key").put("k", "ok").put("n", 1));
            }
            if (q.matches("^(unmute|sound on|turn sound on|awaz on|awaz kholo)( tv| please)?$")) {
                return single("Unmuted.", "en", new JSONObject().put("type", "mute").put("mute", false));
            }
            if (q.matches("^(mute|silence|sound off|quiet|turn off sound|awaz band|chup)( tv| please)?$")) {
                return single("Muted.", "en", new JSONObject().put("type", "mute").put("mute", true));
            }
            Matcher volNum = Pattern.compile("^(?:set |turn |make |put )?(?:the )?(?:tv )?(?:volume|vol|sound|awaz)(?: to| at| on)? (\\d{1,2})(?: percent|%)?$").matcher(q);
            if (volNum.matches()) {
                int v = Math.max(0, Math.min(50, Integer.parseInt(volNum.group(1))));
                return single("Volume set to " + v + ".", "en", new JSONObject().put("type", "volume").put("value", v));
            }
            if (q.matches("^(volume up|vol up|louder|turn up|turn it up|increase volume|raise volume|awaz badhao|awaz teez|awaz zyada)$")) {
                return single("Turning volume up.", "en", new JSONObject().put("type", "volume_delta").put("delta", 5));
            }
            if (q.matches("^(volume down|vol down|quieter|softer|turn down|turn it down|decrease volume|lower volume|awaz kam|awaz dheere|awaz ghat)$")) {
                return single("Turning volume down.", "en", new JSONObject().put("type", "volume_delta").put("delta", -5));
            }

            String[][] appMap = {
                {"youtube", "YouTube"}, {"fastway", "Fastway"}, {"vzy", "VZY"},
                {"hotstar", "JioHotstar"}, {"jiohotstar", "JioHotstar"},
                {"prime", "Prime Video"}, {"prime video", "Prime Video"}, {"amazon prime", "Prime Video"},
                {"spotify", "Spotify"}, {"vlc", "VLC"}, {"live tv", "Live TV"}, {"netflix", "Netflix"}
            };
            for (String[] pair : appMap) {
                String k = pair[0], label = pair[1];
                if (q.equals(k) || q.matches("^(open|launch|start|play|go to|put on|run|kholo) (the )?" + Pattern.quote(k) + "( app| tv| please)?$")) {
                    return single("Opening " + label + ".", "en", new JSONObject().put("type", "open_app").put("app", k));
                }
            }

            Matcher chNum = Pattern.compile("^(?:open |put |put on |go to |tune to |switch to |play )?(?:channel|ch|no|number) (\\d{1,4})(?: please)?$").matcher(q);
            if (chNum.matches()) {
                int num = Integer.parseInt(chNum.group(1));
                ChannelRef found = findChannelByNum(channels, num);
                String name = found != null ? found.name : "Channel " + num;
                return single("Tuning to " + name + ", channel " + num + ".", "en",
                        new JSONObject().put("type", "tune_channel").put("number", num).put("name", name));
            }
            if (channels != null && !channels.isEmpty()) {
                String stripped = q.replaceFirst("^(open|put on|put|switch to|play|show|go to|tune to|watch|laga do|lagao|chalao) (the )?", "")
                        .replaceFirst(" (channel|on fastway|on tv|please)$", "").trim();
                boolean hasVerb = !stripped.equals(q) || isFastway;
                if (hasVerb && stripped.length() >= 3) {
                    ChannelRef best = findChannelByName(channels, stripped);
                    if (best != null) {
                        return single("Tuning to " + best.name + ", channel " + best.num + ".", "en",
                                new JSONObject().put("type", "tune_channel").put("number", best.num).put("name", best.name));
                    }
                }
            }
            Matcher playAny = Pattern.compile("^(?:play|listen to|watch) (?:the song |song |track |music |video )?(.{3,})$").matcher(q);
            if (playAny.matches()) {
                String mediaQ = playAny.group(1).replaceFirst(" (please|on tv)$", "").trim();
                if (!mediaQ.matches("^(pause|resume|music|tv|video|movie)$")) {
                    String spKind = detectSpotifyKind(mediaQ);
                    boolean explicitAudioEntity = !"song".equals(spKind)
                            && mediaQ.matches(".*\\b(playlist|album|podcast|show|mix|discography)\\b.*");
                    boolean forceYoutube = mediaQ.matches(".*\\b(video|trailer|vlog|tutorial|match|highlights|review|live)\\b.*");
                    if ((explicitAudioEntity || isSpotify) && !forceYoutube) {
                        return single("Playing " + mediaQ + " on Spotify.", "en",
                                new JSONObject().put("type", "play_spotify")
                                        .put("query", mediaQ)
                                        .put("kind", spKind)
                                        .put("autoPlay", true));
                    }
                    return single("Playing " + mediaQ + " on YouTube.", "en",
                            new JSONObject().put("type", "play_youtube").put("query", mediaQ));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String detectSpotifyKind(String query) {
        String s = query == null ? "" : query.toLowerCase(Locale.US);
        if (s.contains("playlist") || s.contains("mix") || s.contains("liked songs")) return "playlist";
        if (s.contains("album") || s.contains("ep ")) return "album";
        if (s.contains("podcast") || s.contains("episode") || s.contains("show")) return "podcast";
        if (s.matches("^songs? (by|of) .*") || s.contains("discography") || s.contains("artist")) return "artist";
        return "song";
    }

    private static ChannelRef findChannelByNum(List<ChannelRef> list, int num) {
        if (list == null) return null;
        for (ChannelRef c : list) if (c.num == num) return c;
        return null;
    }

    private static ChannelRef findChannelByName(List<ChannelRef> list, String needle) {
        if (list == null) return null;
        String n = needle.toLowerCase(Locale.US).replaceAll("\\s+", " ").trim();
        for (ChannelRef c : list) if (c.name.toLowerCase(Locale.US).equals(n)) return c;
        if (n.length() >= 4) {
            ChannelRef hit = null;
            int hits = 0;
            for (ChannelRef c : list) {
                String cn = c.name.toLowerCase(Locale.US).replaceAll("[^a-z0-9 ]", "").trim();
                if (cn.equals(n)) return c;
                if (cn.startsWith(n)) {
                    hit = c;
                    hits++;
                }
            }
            if (hits == 1) return hit;
        }
        return null;
    }

    private static Plan single(String reply, String lang, JSONObject action) {
        return new Plan(reply, lang, new JSONArray().put(action), false, false, "Instant", null);
    }

    // ------------------------------------------------------------ Shared prompt builder

    private static String buildSystemPrompt(String userText, List<ChannelRef> channels,
                                              boolean isFastway, String tvStateSummary) {
        StringBuilder chHint = new StringBuilder();
        if (channels != null && !channels.isEmpty()) {
            String lower = userText.toLowerCase(Locale.US);
            int added = 0;
            for (ChannelRef c : channels) {
                String cn = c.name.toLowerCase(Locale.US);
                boolean match = false;
                for (String tok : lower.split("\\s+")) {
                    if (tok.length() >= 3 && (cn.contains(tok) || c.genre.toLowerCase(Locale.US).contains(tok))) {
                        match = true;
                        break;
                    }
                }
                if (match && added < 25) {
                    chHint.append(c.num).append(':').append(c.name).append(", ");
                    added++;
                }
            }
            int[] staples = {1, 5, 7, 9, 13, 70, 71, 76, 88, 96, 98, 99, 112, 114, 122, 450, 456, 522, 526, 531, 801};
            for (int st : staples) {
                ChannelRef c = findChannelByNum(channels, st);
                if (c != null && added < 42) {
                    chHint.append(c.num).append(':').append(c.name).append(", ");
                    added++;
                }
            }
        }

        return "You are Rox, the fast smart voice assistant for an Android TV (1280x720). "
            + "Fluently understand English, Hindi, Hinglish, and Punjabi (Gurmukhi or Romanized). Fix spelling/voice typos automatically. "
            + "Reply ONLY with valid JSON: "
            + "{\"reply\":\"short natural spoken reply matching the user's language (max 16 words)\",\"lang\":\"en|hi|pa|hinglish\",\"actions\":[...]}. "
            + "Available actions:\n"
            + "- {\"type\":\"open_app\",\"app\":\"prime|hotstar|youtube|spotify|vzy|fastway|live tv|vlc|netflix\"}\n"
            + "- {\"type\":\"open_input\",\"name\":\"CCTV Viewer (NVR)|HDMI1|HDMI2\"}\n"
            + "- {\"type\":\"tune_channel\",\"number\":88,\"name\":\"PTC Punjabi\"}\n"
            + "- {\"type\":\"play_youtube\",\"query\":\"song/video artist\"}\n"
            + "- {\"type\":\"play_spotify\",\"query\":\"name artist\",\"kind\":\"song|playlist|album|artist|podcast\",\"autoPlay\":true}\n"
            + "- {\"type\":\"play_spotify\",\"uri\":\"spotify:collection:tracks\",\"query\":\"Liked Songs\",\"kind\":\"playlist\",\"autoPlay\":true}\n"
            + "- {\"type\":\"play_media\",\"app\":\"hotstar|prime|netflix|vzy|youtube\",\"query\":\"title\"}\n"
            + "- {\"type\":\"youtube_url\",\"url\":\"https://youtu.be/...\"}\n"
            + "- {\"type\":\"volume\",\"value\":0-50}\n"
            + "- {\"type\":\"volume_delta\",\"delta\":-5}\n"
            + "- {\"type\":\"mute\",\"mute\":true|false}\n"
            + "- {\"type\":\"key\",\"k\":\"up|down|left|right|ok|back|home|menu|playpause|next|prev|stop|rewind|forward|chup|chdown|backspace|enter\",\"n\":1-10}\n"
            + "- {\"type\":\"type\",\"text\":\"printable ASCII text\"}\n"
            + "- {\"type\":\"home\"}\n"
            + "- {\"type\":\"get_screen\"}\n"
            + "- {\"type\":\"tap\",\"x\":640,\"y\":360}\n"
            + "- {\"type\":\"setting\",\"key\":\"sleep_timer|sleep_now|wake|bluetooth|brightness|wifi_settings|bt_settings|display_settings|sound_settings|app_settings|settings\",\"value\":\"30|1|0|180\"}\n"
            + "- {\"type\":\"fix\",\"action\":\"caches|kill|restart_launcher\"}\n"
            + "- {\"type\":\"confirm_reboot\"}\n"
            + "- {\"type\":\"health\"}\n"
            + "- {\"type\":\"now_playing\"}\n"
            + "- {\"type\":\"wait_ms\",\"ms\":500-3000}\n"
            + "Spotify routing: include 'playlist', 'album', or 'podcast' in query & set kind when requested; set autoPlay:false only for 'search/find'. "
            + "Use 'next'/'prev'/'stop' for skip/previous/stop track ('agla gaana', 'pichla gaana'). "
            + "Prefer play_spotify for music/playlists/albums/podcasts/liked songs when Spotify is mentioned or open; prefer play_youtube for videos/trailers. "
            + "Live TV state: " + (tvStateSummary != null ? tvStateSummary : ("Fastway open=" + isFastway + ", vol range 0..50")) + ". "
            + "Known Fastway channels: " + chHint;
    }

    // ------------------------------------------------------------ Provider 1: Google Gemini

    private static Plan callGemini(String apiKey, String customModel, String systemPrompt,
                                   JSONArray history, String userMsg, boolean useTier2) {
        byte[] body = buildGeminiBody(systemPrompt, history, userMsg, 420);
        if (body == null) {
            return new Plan("Couldn't build AI request.", "en", null, true, useTier2, "Gemini", "build_error");
        }
        String[] chain = geminiModelChain(customModel, useTier2);
        String lastErr = "AI unavailable";

        for (String model : chain) {
            boolean isT2 = "gemini-3-flash-preview".equals(model);
            String badge = isT2 ? "Gemini Flash" : "Gemini Lite";
            RawResult res = postGeminiOnce(apiKey, model, body, badge, 12000);
            if (!res.ok) {
                lastErr = res.error != null ? res.error : lastErr;
                if ("HTTP 400".equals(res.error) || "HTTP 401".equals(res.error) || "HTTP 403".equals(res.error)) {
                    return new Plan("Check your Gemini API key in More → AI Voice Assistant.", "en", null, true, useTier2, "Gemini", lastErr);
                }
                continue;
            }
            Plan parsed = parsePlanText(res.text, true, isT2, badge);
            if (parsed != null) return parsed;
        }
        return new Plan("Couldn't reach Gemini right now. Try again in a moment.", "en", null, true, useTier2, "Gemini", lastErr);
    }

    private static RawResult callGeminiRaw(String apiKey, String customModel, String systemPrompt,
                                           JSONArray history, String userMsg, boolean useTier2,
                                           int maxTokens, int readTimeoutMs) {
        byte[] body = buildGeminiBody(systemPrompt, history, userMsg, maxTokens);
        if (body == null) {
            return new RawResult(false, "", "Gemini", "build_error");
        }
        String[] chain = geminiModelChain(customModel, useTier2);
        String lastErr = "AI unavailable";
        for (String model : chain) {
            boolean isT2 = "gemini-3-flash-preview".equals(model);
            String badge = isT2 ? "Gemini Flash" : "Gemini Lite";
            RawResult res = postGeminiOnce(apiKey, model, body, badge, readTimeoutMs);
            if (res.ok && !res.text.trim().isEmpty()) return res;
            lastErr = res.error != null ? res.error : lastErr;
            if ("HTTP 400".equals(res.error) || "HTTP 401".equals(res.error) || "HTTP 403".equals(res.error)) {
                return new RawResult(false, "", "Gemini", lastErr);
            }
        }
        return new RawResult(false, "", "Gemini", lastErr);
    }

    private static String[] geminiModelChain(String customModel, boolean useTier2) {
        return (customModel != null && !customModel.trim().isEmpty())
                ? new String[]{customModel.trim()}
                : (useTier2 ? GEMINI_TIER2_MODELS : GEMINI_TIER1_MODELS);
    }

    private static byte[] buildGeminiBody(String systemPrompt, JSONArray history, String userMsg, int maxTokens) {
        try {
            JSONArray contents = new JSONArray();
            if (history != null) {
                int start = Math.max(0, history.length() - 6);
                for (int i = start; i < history.length(); i++) contents.put(history.getJSONObject(i));
            }
            contents.put(new JSONObject().put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
            JSONObject payload = new JSONObject();
            payload.put("systemInstruction", new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            payload.put("contents", contents);
            payload.put("generationConfig", new JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.15)
                    .put("maxOutputTokens", maxTokens));
            return payload.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static RawResult postGeminiOnce(String apiKey, String model, byte[] body, String badge, int readTimeoutMs) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey);
            conn = openPost(url, body, null, false, readTimeoutMs);
            int code = conn.getResponseCode();
            String respStr = readResp(conn, code);
            if (code != 200) {
                return new RawResult(false, "", "Gemini", "HTTP " + code);
            }
            JSONObject root = new JSONObject(respStr);
            JSONArray cands = root.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) {
                return new RawResult(false, "", badge, "empty");
            }
            JSONArray parts = cands.getJSONObject(0).getJSONObject("content").optJSONArray("parts");
            if (parts == null || parts.length() == 0) {
                return new RawResult(false, "", badge, "empty");
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) sb.append(parts.getJSONObject(i).optString("text", ""));
            return new RawResult(true, sb.toString(), badge, null);
        } catch (Exception e) {
            String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new RawResult(false, "", "Gemini", err);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ------------------------------------------------------------ Providers 2-5: OpenAI-compatible (OpenAI, Groq, OpenRouter, Ollama/Local)

    private static Plan callOpenAiCompat(String endpoint, String apiKey, String model,
                                         String systemPrompt, JSONArray history, String userMsg,
                                         String badge, boolean useTier2, boolean isOpenRouter,
                                         boolean forceJsonObj) {
        RawResult res = callOpenAiCompatRaw(endpoint, apiKey, model, systemPrompt, history, userMsg,
                badge, isOpenRouter, forceJsonObj, 420, 12000);
        if (res.ok) {
            Plan parsed = parsePlanText(res.text, true, useTier2, badge);
            if (parsed != null) return parsed;
            return new Plan("Couldn't parse " + badge + " reply as TV command JSON.", "en", null, true, useTier2, badge, "bad_json");
        }
        String err = res.error == null ? "" : res.error;
        if ("HTTP 401".equals(err) || "HTTP 403".equals(err)) {
            return new Plan("Check your " + badge + " API key in More → AI Voice Assistant.", "en", null, true, useTier2, badge, err);
        }
        if (err.startsWith("HTTP ")) {
            return new Plan(badge + " returned " + err + ". Check model/endpoint settings.", "en", null, true, useTier2, badge, err);
        }
        if ("empty".equals(err)) {
            return new Plan(badge + " returned an empty response.", "en", null, true, useTier2, badge, "empty");
        }
        String msg = "Local AI".equals(badge)
                ? "Can't reach local AI server. Is your RAM-heavy PC/Mac rig awake on Wi-Fi?"
                : "Couldn't reach " + badge + " right now. Try again in a moment.";
        return new Plan(msg, "en", null, true, useTier2, badge, err);
    }

    private static RawResult callOpenAiCompatRaw(String endpoint, String apiKey, String model,
                                                 String systemPrompt, JSONArray history, String userMsg,
                                                 String badge, boolean isOpenRouter, boolean forceJsonObj,
                                                 int maxTokens, int readTimeoutMs) {
        JSONArray messages = new JSONArray();
        try {
            messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
            if (history != null) {
                int start = Math.max(0, history.length() - 6);
                for (int i = start; i < history.length(); i++) {
                    JSONObject turn = history.getJSONObject(i);
                    String role = "model".equals(turn.optString("role")) ? "assistant" : "user";
                    JSONArray parts = turn.optJSONArray("parts");
                    String txt = (parts != null && parts.length() > 0)
                            ? parts.getJSONObject(0).optString("text", "") : "";
                    if (!txt.isEmpty()) messages.put(new JSONObject().put("role", role).put("content", txt));
                }
            }
            messages.put(new JSONObject().put("role", "user").put("content", userMsg));

            JSONObject payload = new JSONObject()
                    .put("model", model)
                    .put("messages", messages)
                    .put("temperature", 0.15)
                    .put("max_tokens", maxTokens);
            if (forceJsonObj) {
                payload.put("response_format", new JSONObject().put("type", "json_object"));
            }

            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            HttpURLConnection conn = null;
            try {
                conn = openPost(new URL(endpoint), body, apiKey, isOpenRouter, readTimeoutMs);
                int code = conn.getResponseCode();
                String respStr = readResp(conn, code);
                if (code != 200) {
                    return new RawResult(false, "", badge, "HTTP " + code);
                }
                JSONObject root = new JSONObject(respStr);
                JSONArray choices = root.optJSONArray("choices");
                if (choices == null || choices.length() == 0) {
                    return new RawResult(false, "", badge, "empty");
                }
                String txt = choices.getJSONObject(0).getJSONObject("message").optString("content", "");
                return new RawResult(true, txt, badge, null);
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception e) {
            return new RawResult(false, "", badge, e.getMessage());
        }
    }

    // ------------------------------------------------------------ Provider 6: Anthropic Claude

    private static Plan callAnthropic(String apiKey, String model, String systemPrompt,
                                      JSONArray history, String userMsg, boolean useTier2) {
        RawResult res = callAnthropicRaw(apiKey, model, systemPrompt, history, userMsg, useTier2, 420, 10000);
        if (res.ok) {
            Plan parsed = parsePlanText(res.text, true, useTier2, res.providerBadge);
            if (parsed != null) return parsed;
            return new Plan("Couldn't parse Claude reply as TV command JSON.", "en", null, true, useTier2, "Claude", "bad_json");
        }
        String err = res.error == null ? "" : res.error;
        if ("HTTP 401".equals(err) || "HTTP 403".equals(err)) {
            return new Plan("Check your Claude API key in More → AI Voice Assistant.", "en", null, true, useTier2, "Claude", err);
        }
        if (err.startsWith("HTTP ")) {
            return new Plan("Claude returned " + err + ". Check model/key settings.", "en", null, true, useTier2, "Claude", err);
        }
        return new Plan("Couldn't reach Claude right now. Try again in a moment.", "en", null, true, useTier2, "Claude", err);
    }

    private static RawResult callAnthropicRaw(String apiKey, String model, String systemPrompt,
                                              JSONArray history, String userMsg, boolean useTier2,
                                              int maxTokens, int readTimeoutMs) {
        JSONArray messages = new JSONArray();
        try {
            if (history != null) {
                int start = Math.max(0, history.length() - 6);
                for (int i = start; i < history.length(); i++) {
                    JSONObject turn = history.getJSONObject(i);
                    String role = "model".equals(turn.optString("role")) ? "assistant" : "user";
                    JSONArray parts = turn.optJSONArray("parts");
                    String txt = (parts != null && parts.length() > 0)
                            ? parts.getJSONObject(0).optString("text", "") : "";
                    if (!txt.isEmpty()) messages.put(new JSONObject().put("role", role).put("content", txt));
                }
            }
            messages.put(new JSONObject().put("role", "user").put("content", userMsg));

            JSONObject payload = new JSONObject()
                    .put("model", model)
                    .put("max_tokens", maxTokens)
                    .put("temperature", 0.15)
                    .put("system", systemPrompt)
                    .put("messages", messages);
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);

            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL("https://api.anthropic.com/v1/messages").openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(readTimeoutMs);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("x-api-key", apiKey);
                conn.setRequestProperty("anthropic-version", "2023-06-01");
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) { os.write(body); }

                int code = conn.getResponseCode();
                String respStr = readResp(conn, code);
                if (code != 200) {
                    return new RawResult(false, "", "Claude", "HTTP " + code);
                }
                JSONObject root = new JSONObject(respStr);
                JSONArray content = root.optJSONArray("content");
                StringBuilder sb = new StringBuilder();
                if (content != null) {
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject blk = content.getJSONObject(i);
                        if ("text".equals(blk.optString("type"))) sb.append(blk.optString("text", ""));
                    }
                }
                return new RawResult(true, sb.toString(), useTier2 ? "Claude Sonnet" : "Claude Haiku", null);
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Exception e) {
            return new RawResult(false, "", "Claude", e.getMessage());
        }
    }

    // ------------------------------------------------------------ HTTP & JSON helpers

    private static HttpURLConnection openPost(URL url, byte[] body, String bearerToken, boolean isOpenRouter,
                                              int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(4500);
        conn.setReadTimeout(readTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (bearerToken != null && !bearerToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
        }
        if (isOpenRouter) {
            conn.setRequestProperty("HTTP-Referer", "https://github.com/gabruu-saini/Rox-Controller");
            conn.setRequestProperty("X-Title", "Rox Controller");
        }
        conn.setFixedLengthStreamingMode(body.length);
        try (OutputStream os = conn.getOutputStream()) { os.write(body); }
        return conn;
    }

    private static String readResp(HttpURLConnection conn, int code) throws Exception {
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        return is == null ? "" : new String(readAll(is), StandardCharsets.UTF_8);
    }

    private static Plan parsePlanText(String raw, boolean fromAi, boolean usedTier2, String badge) {
        String jsonTxt = extractJsonObject(raw);
        if (jsonTxt == null) return null;
        try {
            JSONObject out = new JSONObject(jsonTxt);
            String reply = out.optString("reply", "Done!");
            String lang = out.optString("lang", detectLangCode(reply));
            JSONArray actions = out.optJSONArray("actions");
            return new Plan(reply, lang, actions, fromAi, usedTier2, badge, null);
        } catch (Exception e) {
            return null;
        }
    }

    static String extractJsonObject(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("```(?:json)?", "").replace("```", "").trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) return s.substring(start, end + 1);
        return null;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = in; ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }
}
