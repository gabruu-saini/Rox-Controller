package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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

    private static final int GEMINI_TIER1_TIMEOUT_MS = 6000;
    private static final int GEMINI_TIER2_TIMEOUT_MS = 10000;
    private static final int SETUP_READ_TIMEOUT_MS = 15000;
    private static final int TRANSIENT_RETRY_BACKOFF_MS = 500;
    private static final int MAX_PROMPT_APPS = 30;
    private static final int MAX_VALIDATED_ACTIONS = 8;

    private static final Set<String> ALLOWED_ACTION_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "open_app", "open_input", "tune_channel", "play_youtube", "play_spotify", "play_media",
            "youtube_url", "volume", "volume_delta", "mute", "key", "type", "home",
            "get_screen", "tap", "setting", "fix", "confirm_reboot", "health", "now_playing", "wait_ms"
    )));

    private static final Set<String> ALLOWED_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "up", "down", "left", "right", "ok", "back", "home", "menu",
            "playpause", "next", "prev", "stop", "rewind", "forward",
            "chup", "chdown", "backspace", "enter"
    )));

    private static final Set<String> ALLOWED_SETTINGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "sleep_timer", "sleep_now", "wake", "bluetooth", "brightness",
            "wifi_settings", "bt_settings", "display_settings", "sound_settings",
            "app_settings", "settings"
    )));

    private static final Set<String> ALLOWED_FIXES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "caches", "kill", "restart_launcher"
    )));

    private static final Set<String> ALLOWED_SPOTIFY_KINDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "song", "playlist", "album", "artist", "podcast"
    )));

    private static final Set<String> ALLOWED_LANGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "en", "hi", "pa", "hinglish"
    )));

    /** Grounded TV app entry passed to the LLM prompt. */
    static final class AppRef {
        final String label;
        final String pkg;

        AppRef(String label, String pkg) {
            this.label = label == null ? "" : label.trim();
            this.pkg = pkg == null ? "" : pkg.trim();
        }
    }

    /** Dynamic runtime TV context injected into the system prompt. */
    static final class TvContext {
        final List<AppRef> installedApps;
        final List<String> hdmiInputs;
        final boolean hasFastway;
        final boolean isFastwayOpen;
        final boolean isSpotifyOpen;
        final String stateSummary;
        final int screenWidth;
        final int screenHeight;
        final String playbookHint;

        TvContext(List<AppRef> installedApps, List<String> hdmiInputs,
                  boolean hasFastway, boolean isFastwayOpen, boolean isSpotifyOpen,
                  String stateSummary) {
            this(installedApps, hdmiInputs, hasFastway, isFastwayOpen, isSpotifyOpen,
                    stateSummary, 1280, 720, "");
        }

        TvContext(List<AppRef> installedApps, List<String> hdmiInputs,
                  boolean hasFastway, boolean isFastwayOpen, boolean isSpotifyOpen,
                  String stateSummary, int screenWidth, int screenHeight, String playbookHint) {
            this.installedApps = installedApps == null ? Collections.emptyList() : installedApps;
            this.hdmiInputs = hdmiInputs == null ? Collections.emptyList() : hdmiInputs;
            this.hasFastway = hasFastway;
            this.isFastwayOpen = isFastwayOpen;
            this.isSpotifyOpen = isSpotifyOpen;
            this.stateSummary = stateSummary;
            this.screenWidth = screenWidth > 0 ? screenWidth : 1280;
            this.screenHeight = screenHeight > 0 ? screenHeight : 720;
            this.playbookHint = playbookHint == null ? "" : playbookHint.trim();
        }
    }

    static final class TestResult {
        final boolean ok;
        final long latencyMs;
        final String model;
        final String error;

        TestResult(boolean ok, long latencyMs, String model, String error) {
            this.ok = ok;
            this.latencyMs = Math.max(0L, latencyMs);
            this.model = model == null ? "" : model;
            this.error = error == null ? "" : error;
        }
    }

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
        boolean hasFw = isFastway || (channels != null && !channels.isEmpty());
        TvContext ctx = new TvContext(Collections.emptyList(), Collections.emptyList(),
                hasFw, isFastway, isSpotify, tvStateSummary);
        return plan(rawText, cfg, channels, ctx, history, screenObservation, null);
    }

    static Plan plan(String rawText, Config cfg, List<ChannelRef> channels,
                     TvContext tvCtx, JSONArray history,
                     String screenObservation, String actionFeedback) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) return new Plan("Tell me what to do on the TV.", "en", null, false, false, "", null);

        boolean isFastway = tvCtx != null && tvCtx.isFastwayOpen;
        boolean isSpotify = tvCtx != null && tvCtx.isSpotifyOpen;

        // If continuing a ReAct screen-reading or self-correction loop, skip offline matcher and call AI directly.
        if (screenObservation == null && (actionFeedback == null || actionFeedback.trim().isEmpty())) {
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

        boolean smart = shouldUseTier2(text, history != null && history.length() > 0, screenObservation, actionFeedback);
        String systemPrompt = buildSystemPrompt(text, channels, tvCtx);
        StringBuilder userBuilder = new StringBuilder(text);
        if (actionFeedback != null && !actionFeedback.trim().isEmpty()) {
            userBuilder.append("\n[Previous step result]: ").append(actionFeedback.trim());
        }
        if (screenObservation != null) {
            boolean unreadable = screenObservation.contains("\"unreadable_screen\":true");
            userBuilder.append("\n[Current TV screen observation]: ").append(screenObservation);
            if (unreadable) {
                userBuilder.append("\nScreen is protected or unreadable (DRM/OpenGL). Do NOT call get_screen again; use App hint / D-pad keys or explain clearly if unavailable.");
            } else {
                userBuilder.append("\nChoose the exact tap/key action to finish the user's request, or reply if done.");
            }
        } else if (actionFeedback != null && !actionFeedback.trim().isEmpty()) {
            userBuilder.append("\nSelf-correct with an alternative safe action or explain clearly if unavailable.");
        }
        String userMsg = userBuilder.toString();

        switch (cfg.provider) {
            case PROV_OPENAI:
                return callOpenAiCompat("https://api.openai.com/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, false, true, true);
            case PROV_GROQ:
                return callOpenAiCompat("https://api.groq.com/openai/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, false, true, true);
            case PROV_OPENROUTER:
                return callOpenAiCompat("https://openrouter.ai/api/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, smart ? meta.defaultModelSmart : meta.defaultModelFast),
                        systemPrompt, history, userMsg, meta.shortLabel, smart, true, false, true);
            case PROV_OLLAMA: {
                String endpoint = normalizeLocalEndpoint(cfg.localUrl);
                return callOpenAiCompat(endpoint,
                        cfg.apiKey,
                        pickModel(cfg.customModel, meta.defaultModelFast),
                        systemPrompt, history, userMsg, "Local AI", smart, false, false, false);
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

    static TestResult testConnection(Config cfg) {
        if (cfg == null || PROV_NONE.equals(cfg.provider)) {
            return new TestResult(false, 0L, "", "No AI provider selected (Offline mode).");
        }
        ProviderMeta meta = metaFor(cfg.provider);
        if (meta.needsKey && cfg.apiKey.isEmpty()) {
            return new TestResult(false, 0L, "", "Add an API key for " + meta.label + " first.");
        }
        if (meta.isLocal) {
            String u = cfg.localUrl == null ? "" : cfg.localUrl.trim().toLowerCase(Locale.US);
            if (!u.startsWith("http://") && !u.startsWith("https://")) {
                return new TestResult(false, 0L, "", "Local AI URL must start with http:// or https://");
            }
        }
        String sys = "Reply with OK only.";
        String usr = "Reply OK";
        int maxTokens = 16;
        int timeoutMs = 8000;
        String usedModel = pickModel(cfg.customModel, meta.defaultModelFast);
        long t0 = System.nanoTime();
        RawResult res;
        switch (cfg.provider) {
            case PROV_OPENAI:
                res = callOpenAiCompatRaw("https://api.openai.com/v1/chat/completions",
                        cfg.apiKey, usedModel, sys, null, usr, meta.shortLabel,
                        false, false, false, maxTokens, timeoutMs);
                break;
            case PROV_GROQ:
                res = callOpenAiCompatRaw("https://api.groq.com/openai/v1/chat/completions",
                        cfg.apiKey, usedModel, sys, null, usr, meta.shortLabel,
                        false, false, false, maxTokens, timeoutMs);
                break;
            case PROV_OPENROUTER:
                res = callOpenAiCompatRaw("https://openrouter.ai/api/v1/chat/completions",
                        cfg.apiKey, usedModel, sys, null, usr, meta.shortLabel,
                        true, false, false, maxTokens, timeoutMs);
                break;
            case PROV_OLLAMA:
                res = callOpenAiCompatRaw(normalizeLocalEndpoint(cfg.localUrl),
                        cfg.apiKey, usedModel, sys, null, usr, "Local AI",
                        false, false, false, maxTokens, timeoutMs);
                break;
            case PROV_ANTHROPIC:
                res = callAnthropicRaw(cfg.apiKey, usedModel, sys, null, usr, false, maxTokens, timeoutMs, false);
                break;
            case PROV_GEMINI:
            default: {
                String[] chain = geminiModelChain(cfg.customModel, false);
                usedModel = chain[0];
                res = callGeminiPlainText(cfg.apiKey, cfg.customModel, sys, usr, maxTokens, timeoutMs);
                if (res.ok && res.providerBadge != null && !res.providerBadge.isEmpty()) {
                    usedModel = res.providerBadge;
                }
                break;
            }
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        if (res.ok && !res.text.trim().isEmpty()) {
            return new TestResult(true, elapsedMs, usedModel, "");
        }
        String err = (res.error != null && !res.error.trim().isEmpty()) ? res.error.trim() : "Empty response";
        return new TestResult(false, elapsedMs, usedModel, err);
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
        int readTimeoutMs = SETUP_READ_TIMEOUT_MS;

        switch (cfg.provider) {
            case PROV_OPENAI:
                return callOpenAiCompatRaw("https://api.openai.com/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, false, true, true, tokens, readTimeoutMs);
            case PROV_GROQ:
                return callOpenAiCompatRaw("https://api.groq.com/openai/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, false, true, true, tokens, readTimeoutMs);
            case PROV_OPENROUTER:
                return callOpenAiCompatRaw("https://openrouter.ai/api/v1/chat/completions",
                        cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, meta.shortLabel, true, false, true, tokens, readTimeoutMs);
            case PROV_OLLAMA: {
                String endpoint = normalizeLocalEndpoint(cfg.localUrl);
                return callOpenAiCompatRaw(endpoint,
                        cfg.apiKey,
                        pickModel(cfg.customModel, meta.defaultModelFast),
                        sys, null, usr, "Local AI", false, false, false, tokens, readTimeoutMs);
            }
            case PROV_ANTHROPIC:
                return callAnthropicRaw(cfg.apiKey,
                        pickModel(cfg.customModel, useTier2 ? meta.defaultModelSmart : meta.defaultModelFast),
                        sys, null, usr, useTier2, tokens, readTimeoutMs, true);
            case PROV_GEMINI:
            default:
                return callGeminiRaw(cfg.apiKey, cfg.customModel, sys, null, usr, useTier2, tokens, readTimeoutMs);
        }
    }

    static String speechLocaleForVoiceLang(String voiceLang) {
        if (voiceLang == null) return "en-IN";
        switch (voiceLang.trim().toLowerCase(Locale.US)) {
            case "hi":
                return "hi-IN";
            case "pa":
                return "pa-IN";
            case "hinglish":
            case "en":
            default:
                return "en-IN";
        }
    }

    static String formatHistoryModelTurn(String replyText, String actionTrace) {
        String r = sanitizeInline(replyText == null ? "" : replyText, 180);
        String t = actionTrace == null ? "" : sanitizeInline(actionTrace, 220);
        if (t.isEmpty()) return r;
        return r + "\n[Actions: " + t + "]";
    }

    static void appendHistoryEntry(JSONArray history, String userText, String replyText, String actionTrace) {
        if (history == null) return;
        try {
            String modelTurn = formatHistoryModelTurn(replyText, actionTrace);
            history.put(new JSONObject().put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userText == null ? "" : userText))));
            history.put(new JSONObject().put("role", "model")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", modelTurn))));
            while (history.length() > 6) history.remove(0);
        } catch (Exception ignored) {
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

    static boolean shouldUseTier2(String raw, boolean hasHistory,
                                  String screenObservation, String actionFeedback) {
        boolean hasFeedback = actionFeedback != null && !actionFeedback.trim().isEmpty();
        boolean feedbackHasError = hasFeedback && actionFeedback.contains("-> err");
        if (feedbackHasError) return true;
        if (screenObservation != null) return false;
        if (hasFeedback) return true;
        return isComplexCommand(raw, hasHistory);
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

    static Plan tryLocal(String raw, List<ChannelRef> channels, boolean isFastway, boolean isSpotify) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String lang = detectLangCode(raw);
        if ("pa".equals(lang) || "hi".equals(lang)) {
            return tryLocalIndic(raw.trim(), lang, isSpotify);
        }
        String q = raw.toLowerCase(Locale.US).replaceAll("[^a-z0-9\\s+\\-]", " ").replaceAll("\\s+", " ").trim();
        if (q.isEmpty()) return null;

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

    private static Plan tryLocalIndic(String raw, String lang, boolean isSpotify) {
        String s = raw.replaceAll("[।,.!?\"'`]", " ").replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) return null;
        // Let compound / multi-step Indic commands go to the LLM.
        if (containsAny(s, "और", "फिर", "ਤੇ", "ਅਤੇ", "ਫਿਰ", "ਬਾਅਦ", "बाद")) {
            return null;
        }
        try {
            boolean isPa = "pa".equals(lang);
            boolean hasVolNoun = containsAny(s, "आवाज़", "आवाज", "वॉल्यूम", "साउंड", "ਅਵਾਜ਼", "ਅਵਾਜ", "ਆਵਾਜ਼", "ਆਵਾਜ", "ਵਾਲੀਅਮ", "ਸਾਊਂਡ");
            if (containsAny(s, "अनम्यूट", "ਅਨਮਿਊਟ")
                    || (hasVolNoun && containsAny(s, "खोल", "चालू", "ऑन", "ਖੋਲ੍ਹ", "ਖੋਲ", "ਚਾਲੂ", "ਆਨ"))) {
                return single(isPa ? "ਅਵਾਜ਼ ਚਾਲੂ ਕਰ ਦਿੱਤੀ ਹੈ।" : "आवाज़ चालू कर दी है।", lang,
                        new JSONObject().put("type", "mute").put("mute", false));
            }
            if (containsAny(s, "म्यूट", "चुप", "ਮਿਊਟ", "ਚੁੱਪ")
                    || (hasVolNoun && containsAny(s, "बंद", "ਬੰਦ"))) {
                return single(isPa ? "ਟੀਵੀ ਮਿਊਟ ਕਰ ਦਿੱਤਾ ਹੈ।" : "टीवी म्यूट कर दिया है।", lang,
                        new JSONObject().put("type", "mute").put("mute", true));
            }
            if (hasVolNoun && containsAny(s, "बढ़ा", "तेज़", "तेज", "ज्यादा", "ज़्यादा", "ऊंची", "ऊँचा",
                    "ਵਧਾ", "ਤੇਜ਼", "ਤੇਜ", "ਜ਼ਿਆਦਾ", "ਜਿਆਦਾ", "ਉੱਚੀ")) {
                return single(isPa ? "ਅਵਾਜ਼ ਵਧਾ ਰਿਹਾ ਹਾਂ।" : "आवाज़ बढ़ा रहा हूँ।", lang,
                        new JSONObject().put("type", "volume_delta").put("delta", 5));
            }
            if (hasVolNoun && containsAny(s, "कम", "धीमी", "धीमे", "घटा", "ਨੀਵੀਂ", "ਘਟਾ", "ਘੱਟ", "ਹੌਲੀ")) {
                return single(isPa ? "ਅਵਾਜ਼ ਘਟਾ ਰਿਹਾ ਹਾਂ।" : "आवाज़ कम कर रहा हूँ।", lang,
                        new JSONObject().put("type", "volume_delta").put("delta", -5));
            }
            if (containsAny(s, "अगला गाना", "अगला सॉन्ग", "नेक्स्ट", "स्किप", "ਅਗਲਾ ਗਾਣਾ", "ਅਗਲਾ ਸਾਂਗ", "ਨੈਕਸਟ", "ਸਕਿਪ")) {
                return single(isPa ? "ਅਗਲਾ ਗਾਣਾ ਲਗਾ ਰਿਹਾ ਹਾਂ।" : "अगला गाना चला रहा हूँ।", lang,
                        new JSONObject().put("type", "key").put("k", "next").put("n", 1));
            }
            if (containsAny(s, "पिछला गाना", "पिछला सॉन्ग", "ਪਿਛਲਾ ਗਾਣਾ", "ਪਿਛਲਾ ਸਾਂਗ")) {
                return single(isPa ? "ਪਿਛਲਾ ਗਾਣਾ ਲਗਾ ਰਿਹਾ ਹਾਂ।" : "पिछला गाना चला रहा हूँ।", lang,
                        new JSONObject().put("type", "key").put("k", "prev").put("n", 1));
            }
            if (containsAny(s, "होम", "मेन स्क्रीन", "ਹੋਮ", "ਮੇਨ ਸਕਰੀਨ", "ਘਰ")) {
                return single(isPa ? "ਹੋਮ ਸਕਰੀਨ ਖੋਲ੍ਹ ਰਿਹਾ ਹਾਂ।" : "होम स्क्रीन खोल रहा हूँ।", lang,
                        new JSONObject().put("type", "home"));
            }
            if (containsAny(s, "बैक", "पीछे", "वापस", "ਬੈਕ", "ਪਿੱਛੇ", "ਵਾਪਸ")) {
                return single(isPa ? "ਪਿੱਛੇ ਜਾ ਰਿਹਾ ਹਾਂ।" : "पीछे जा रहा हूँ।", lang,
                        new JSONObject().put("type", "key").put("k", "back").put("n", 1));
            }
            if (containsAny(s, "पॉज़", "पॉज", "रोको", "रुको", "प्ले", "ਪੌਜ਼", "ਪੌਜ", "ਰੋਕੋ", "ਰੁਕੋ", "ਪਲੇ")) {
                return single(isPa ? "ਪਲੇਅ/ਪੌਜ਼ ਕਰ ਰਿਹਾ ਹਾਂ।" : "प्ले/पॉज़ कर रहा हूँ।", lang,
                        new JSONObject().put("type", "key").put("k", isSpotify ? "ok" : "playpause").put("n", 1));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static Plan single(String reply, String lang, JSONObject action) {
        return new Plan(reply, lang, new JSONArray().put(action), false, false, "Instant", null);
    }

    // ------------------------------------------------------------ Shared prompt builder

    static String buildSystemPrompt(String userText, List<ChannelRef> channels,
                                      boolean isFastway, String tvStateSummary) {
        boolean hasFw = isFastway || (channels != null && !channels.isEmpty());
        return buildSystemPrompt(userText, channels, new TvContext(
                Collections.emptyList(), Collections.emptyList(), hasFw, isFastway, false, tvStateSummary));
    }

    static String buildSystemPrompt(String userText, List<ChannelRef> channels, TvContext tvCtx) {
        String safeUser = userText == null ? "" : userText;
        boolean hasApps = tvCtx != null && !tvCtx.installedApps.isEmpty();
        boolean hasInputs = tvCtx != null && !tvCtx.hdmiInputs.isEmpty();
        boolean hasFastway = tvCtx != null && tvCtx.hasFastway && channels != null && !channels.isEmpty();
        boolean fwOpen = tvCtx != null && tvCtx.isFastwayOpen;

        StringBuilder appList = new StringBuilder();
        if (hasApps) {
            int count = 0;
            for (AppRef app : tvCtx.installedApps) {
                if (app == null || (app.pkg.isEmpty() && app.label.isEmpty())) continue;
                if (count > 0) appList.append(", ");
                appList.append(app.label.isEmpty() ? app.pkg : app.label);
                if (!app.pkg.isEmpty() && !app.pkg.equals(app.label)) {
                    appList.append('(').append(app.pkg).append(')');
                }
                count++;
                if (count >= MAX_PROMPT_APPS) break;
            }
        }
        String appSchemaHint = appList.length() > 0
                ? appList.toString()
                : "prime|hotstar|youtube|spotify|vzy|fastway|live tv|vlc|netflix";

        StringBuilder inputList = new StringBuilder();
        if (hasInputs) {
            for (int i = 0; i < Math.min(12, tvCtx.hdmiInputs.size()); i++) {
                String inp = tvCtx.hdmiInputs.get(i);
                if (inp == null || inp.trim().isEmpty()) continue;
                if (inputList.length() > 0) inputList.append('|');
                inputList.append(inp.trim());
            }
        }
        String inputSchemaHint = inputList.length() > 0 ? inputList.toString() : "CCTV Viewer (NVR)|HDMI1|HDMI2";

        StringBuilder chHint = new StringBuilder();
        if (hasFastway) {
            String lower = safeUser.toLowerCase(Locale.US);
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

        int resW = (tvCtx != null && tvCtx.screenWidth > 0) ? tvCtx.screenWidth : 1280;
        int resH = (tvCtx != null && tvCtx.screenHeight > 0) ? tvCtx.screenHeight : 720;
        StringBuilder sb = new StringBuilder();
        sb.append("You are Rox, the fast smart voice assistant for an Android TV (")
          .append(resW).append('x').append(resH).append("). ")
          .append("Fluently understand English, Hindi, Hinglish, and Punjabi (Gurmukhi or Romanized). Fix spelling/voice typos automatically. ")
          .append("Reply ONLY with valid JSON: ")
          .append("{\"reply\":\"short natural spoken reply matching the user's language (max 16 words)\",\"lang\":\"en|hi|pa|hinglish\",\"actions\":[...]}.\n")
          .append("Available actions:\n")
          .append("- {\"type\":\"open_app\",\"app\":\"<pkg or exact installed app label>\"}\n")
          .append("- {\"type\":\"open_input\",\"name\":\"").append(inputSchemaHint).append("\"}\n");
        if (hasFastway) {
            sb.append("- {\"type\":\"tune_channel\",\"number\":88,\"name\":\"PTC Punjabi\"}\n");
        }
        sb.append("- {\"type\":\"play_youtube\",\"query\":\"song/video artist\"}\n")
          .append("- {\"type\":\"play_spotify\",\"query\":\"name artist\",\"kind\":\"song|playlist|album|artist|podcast\",\"autoPlay\":true}\n")
          .append("- {\"type\":\"play_spotify\",\"uri\":\"spotify:collection:tracks\",\"query\":\"Liked Songs\",\"kind\":\"playlist\",\"autoPlay\":true}\n")
          .append("- {\"type\":\"play_media\",\"app\":\"hotstar|prime|netflix|vzy|youtube\",\"query\":\"title\"}\n")
          .append("- {\"type\":\"youtube_url\",\"url\":\"https://youtu.be/...\"}\n")
          .append("- {\"type\":\"volume\",\"value\":0-50}\n")
          .append("- {\"type\":\"volume_delta\",\"delta\":-5}\n")
          .append("- {\"type\":\"mute\",\"mute\":true|false}\n")
          .append("- {\"type\":\"key\",\"k\":\"up|down|left|right|ok|back|home|menu|playpause|next|prev|stop|rewind|forward|chup|chdown|backspace|enter\",\"n\":1-10}\n")
          .append("- {\"type\":\"type\",\"text\":\"printable ASCII text\"}\n")
          .append("- {\"type\":\"home\"}\n")
          .append("- {\"type\":\"get_screen\"}\n")
          .append("- {\"type\":\"tap\",\"x\":640,\"y\":360}\n")
          .append("- {\"type\":\"setting\",\"key\":\"sleep_timer|sleep_now|wake|bluetooth|brightness|wifi_settings|bt_settings|display_settings|sound_settings|app_settings|settings\",\"value\":\"30|1|0|180\"}\n")
          .append("- {\"type\":\"fix\",\"action\":\"caches|kill|restart_launcher\"}\n")
          .append("- {\"type\":\"confirm_reboot\"}\n")
          .append("- {\"type\":\"health\"}\n")
          .append("- {\"type\":\"now_playing\"}\n")
          .append("- {\"type\":\"wait_ms\",\"ms\":500-3000}\n")
          .append("Installed TV apps: ").append(appSchemaHint).append(".\n")
          .append("Spotify routing: include 'playlist', 'album', or 'podcast' in query & set kind when requested; set autoPlay:false only for 'search/find'. ")
          .append("Prefer play_spotify for music/playlists/albums/podcasts/liked songs when Spotify is mentioned or open; prefer play_youtube for videos/trailers. ")
          .append("When using open_app, prefer an exact package name or label from Installed TV apps (or App hint if matched by alias).\n")
          .append("Examples:\n")
          .append("U: Open Settings -> {\"reply\":\"Opening Settings.\",\"lang\":\"en\",\"actions\":[{\"type\":\"open_app\",\"app\":\"com.android.tv.settings\"}]}\n")
          .append("U: Awaz 15 kar do aur YouTube pe trailer chalao -> {\"reply\":\"Volume 15 karke YouTube trailer chala raha hoon.\",\"lang\":\"hinglish\",\"actions\":[{\"type\":\"volume\",\"value\":15},{\"type\":\"play_youtube\",\"query\":\"latest movie trailer\"}]}\n")
          .append("U: ਅਵਾਜ਼ ਥੋੜ੍ਹੀ ਵਧਾ ਦਿਓ -> {\"reply\":\"ਅਵਾਜ਼ ਵਧਾ ਰਿਹਾ ਹਾਂ।\",\"lang\":\"pa\",\"actions\":[{\"type\":\"volume_delta\",\"delta\":5}]}\n")
          .append("U (after [open_app:youtube -> ok]): Actually go back and check RAM -> {\"reply\":\"Going back and checking TV memory.\",\"lang\":\"en\",\"actions\":[{\"type\":\"key\",\"k\":\"back\",\"n\":1},{\"type\":\"health\"}]}\n")
          .append("Live TV state: ")
          .append(tvCtx != null && tvCtx.stateSummary != null ? tvCtx.stateSummary : ("Fastway open=" + fwOpen + ", vol range 0..50"))
          .append(".");
        if (tvCtx != null && !tvCtx.playbookHint.isEmpty()) {
            sb.append(" App hint: ").append(tvCtx.playbookHint).append('.');
        }
        if (hasFastway && chHint.length() > 0) {
            sb.append(" Known Fastway channels: ").append(chHint);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ Provider 1: Google Gemini

    private static Plan callGemini(String apiKey, String customModel, String systemPrompt,
                                   JSONArray history, String userMsg, boolean useTier2) {
        byte[] schemaBody = buildGeminiBody(systemPrompt, history, userMsg, 420, true);
        byte[] plainBody = buildGeminiBody(systemPrompt, history, userMsg, 420, false);
        if (plainBody == null) {
            return new Plan("Couldn't build AI request.", "en", null, true, useTier2, "Gemini", "build_error");
        }
        String[] chain = geminiModelChain(customModel, useTier2);
        String lastErr = "AI unavailable";
        int readTimeoutMs = useTier2 ? GEMINI_TIER2_TIMEOUT_MS : GEMINI_TIER1_TIMEOUT_MS;

        for (String model : chain) {
            boolean isT2 = useTier2 || "gemini-3-flash-preview".equals(model);
            String badge = isT2 ? "Gemini Flash" : "Gemini Lite";
            RawResult res = schemaBody != null
                    ? postGeminiOnce(apiKey, model, schemaBody, badge, readTimeoutMs)
                    : postGeminiOnce(apiKey, model, plainBody, badge, readTimeoutMs);
            // Graceful fallback to responseMimeType: application/json when an endpoint/model rejects responseSchema.
            if (!res.ok && schemaBody != null && "HTTP 400".equals(res.error)) {
                res = postGeminiOnce(apiKey, model, plainBody, badge, readTimeoutMs);
            }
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
        byte[] body = buildGeminiBody(systemPrompt, history, userMsg, maxTokens, false);
        if (body == null) {
            return new RawResult(false, "", "Gemini", "build_error");
        }
        String[] chain = geminiModelChain(customModel, useTier2);
        String lastErr = "AI unavailable";
        for (String model : chain) {
            boolean isT2 = useTier2 || "gemini-3-flash-preview".equals(model);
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

    private static JSONObject buildGeminiActionSchema() {
        try {
            JSONArray actionTypes = new JSONArray();
            for (String t : ALLOWED_ACTION_TYPES) actionTypes.put(t);
            JSONArray langs = new JSONArray();
            for (String l : ALLOWED_LANGS) langs.put(l);

            JSONObject actionProps = new JSONObject()
                    .put("type", new JSONObject().put("type", "STRING").put("enum", actionTypes))
                    .put("app", new JSONObject().put("type", "STRING"))
                    .put("name", new JSONObject().put("type", "STRING"))
                    .put("number", new JSONObject().put("type", "INTEGER"))
                    .put("query", new JSONObject().put("type", "STRING"))
                    .put("kind", new JSONObject().put("type", "STRING"))
                    .put("uri", new JSONObject().put("type", "STRING"))
                    .put("autoPlay", new JSONObject().put("type", "BOOLEAN"))
                    .put("url", new JSONObject().put("type", "STRING"))
                    .put("value", new JSONObject().put("type", "STRING"))
                    .put("delta", new JSONObject().put("type", "INTEGER"))
                    .put("mute", new JSONObject().put("type", "BOOLEAN"))
                    .put("k", new JSONObject().put("type", "STRING"))
                    .put("n", new JSONObject().put("type", "INTEGER"))
                    .put("text", new JSONObject().put("type", "STRING"))
                    .put("x", new JSONObject().put("type", "INTEGER"))
                    .put("y", new JSONObject().put("type", "INTEGER"))
                    .put("key", new JSONObject().put("type", "STRING"))
                    .put("action", new JSONObject().put("type", "STRING"))
                    .put("ms", new JSONObject().put("type", "INTEGER"));

            JSONObject actionItem = new JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", actionProps)
                    .put("required", new JSONArray().put("type"));

            JSONObject rootProps = new JSONObject()
                    .put("reply", new JSONObject().put("type", "STRING"))
                    .put("lang", new JSONObject().put("type", "STRING").put("enum", langs))
                    .put("actions", new JSONObject().put("type", "ARRAY").put("items", actionItem));

            return new JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", rootProps)
                    .put("required", new JSONArray().put("reply").put("lang").put("actions"));
        } catch (Exception e) {
            return null;
        }
    }

    private static RawResult callGeminiPlainText(String apiKey, String customModel, String systemPrompt,
                                                 String userMsg, int maxTokens, int readTimeoutMs) {
        byte[] body = buildGeminiBody(systemPrompt, null, userMsg, maxTokens, false, false);
        if (body == null) {
            return new RawResult(false, "", "", "build_error");
        }
        String[] chain = geminiModelChain(customModel, false);
        String lastErr = "AI unavailable";
        for (String model : chain) {
            RawResult res = postGeminiOnce(apiKey, model, body, model, readTimeoutMs);
            if (res.ok && !res.text.trim().isEmpty()) return res;
            lastErr = res.error != null ? res.error : lastErr;
            if ("HTTP 400".equals(res.error) || "HTTP 401".equals(res.error) || "HTTP 403".equals(res.error)) {
                return new RawResult(false, "", model, lastErr);
            }
        }
        return new RawResult(false, "", chain[0], lastErr);
    }

    private static byte[] buildGeminiBody(String systemPrompt, JSONArray history, String userMsg,
                                          int maxTokens, boolean withSchema) {
        return buildGeminiBody(systemPrompt, history, userMsg, maxTokens, withSchema, true);
    }

    private static byte[] buildGeminiBody(String systemPrompt, JSONArray history, String userMsg,
                                          int maxTokens, boolean withSchema, boolean jsonMode) {
        try {
            JSONArray contents = new JSONArray();
            if (history != null) {
                int start = Math.max(0, history.length() - 6);
                for (int i = start; i < history.length(); i++) contents.put(history.getJSONObject(i));
            }
            contents.put(new JSONObject().put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
            JSONObject genCfg = new JSONObject()
                    .put("temperature", 0.15)
                    .put("maxOutputTokens", maxTokens);
            if (jsonMode) {
                genCfg.put("responseMimeType", "application/json");
                if (withSchema) {
                    JSONObject schema = buildGeminiActionSchema();
                    if (schema != null) genCfg.put("responseSchema", schema);
                }
            }
            JSONObject payload = new JSONObject();
            payload.put("systemInstruction", new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            payload.put("contents", contents);
            payload.put("generationConfig", genCfg);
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
                                         boolean forceJsonObj, boolean retryTransient) {
        RawResult res = callOpenAiCompatRaw(endpoint, apiKey, model, systemPrompt, history, userMsg,
                badge, isOpenRouter, forceJsonObj, retryTransient, 420, 12000);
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
                                                 boolean retryTransient, int maxTokens, int readTimeoutMs) {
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
            int maxAttempts = retryTransient ? 2 : 1;
            RawResult last = new RawResult(false, "", badge, "AI unavailable");
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                HttpURLConnection conn = null;
                try {
                    conn = openPost(new URL(endpoint), body, apiKey, isOpenRouter, readTimeoutMs);
                    int code = conn.getResponseCode();
                    String respStr = readResp(conn, code);
                    if (code != 200) {
                        last = new RawResult(false, "", badge, "HTTP " + code);
                        if (retryTransient && attempt == 0 && isTransientHttpCode(code)) {
                            sleepQuietly(TRANSIENT_RETRY_BACKOFF_MS);
                            continue;
                        }
                        return last;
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
            }
            return last;
        } catch (Exception e) {
            return new RawResult(false, "", badge, e.getMessage());
        }
    }

    // ------------------------------------------------------------ Provider 6: Anthropic Claude

    private static Plan callAnthropic(String apiKey, String model, String systemPrompt,
                                      JSONArray history, String userMsg, boolean useTier2) {
        RawResult res = callAnthropicRaw(apiKey, model, systemPrompt, history, userMsg, useTier2, 420, 10000, true);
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
                                              int maxTokens, int readTimeoutMs, boolean retryTransient) {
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

            int maxAttempts = retryTransient ? 2 : 1;
            RawResult last = new RawResult(false, "", "Claude", "AI unavailable");
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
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
                        last = new RawResult(false, "", "Claude", "HTTP " + code);
                        if (retryTransient && attempt == 0 && isTransientHttpCode(code)) {
                            sleepQuietly(TRANSIENT_RETRY_BACKOFF_MS);
                            continue;
                        }
                        return last;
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
            }
            return last;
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

    static boolean isTransientHttpCode(int code) {
        return code == 429 || (code >= 500 && code < 600);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Client-side validator dropping unknown action types and clamping/sanitizing all parameters. */
    static JSONArray validateActions(JSONArray raw) {
        JSONArray out = new JSONArray();
        if (raw == null) return out;
        for (int i = 0; i < raw.length() && out.length() < MAX_VALIDATED_ACTIONS; i++) {
            JSONObject src = raw.optJSONObject(i);
            if (src == null) continue;
            String type = src.optString("type", "").trim().toLowerCase(Locale.US);
            if ("youtube_search".equals(type)) type = "play_youtube";
            if (!ALLOWED_ACTION_TYPES.contains(type)) continue;
            try {
                JSONObject clean = new JSONObject().put("type", type);
                switch (type) {
                    case "open_app": {
                        String app = sanitizeInline(src.optString("app", ""), 128);
                        if (app.isEmpty()) continue;
                        clean.put("app", app);
                        break;
                    }
                    case "open_input": {
                        String name = sanitizeInline(src.optString("name", ""), 64);
                        if (name.isEmpty()) continue;
                        clean.put("name", name);
                        break;
                    }
                    case "tune_channel": {
                        int num = src.optInt("number", -1);
                        if (num <= 0) continue;
                        clean.put("number", Math.min(9999, num));
                        String name = sanitizeInline(src.optString("name", ""), 64);
                        if (!name.isEmpty()) clean.put("name", name);
                        break;
                    }
                    case "play_youtube": {
                        String q = sanitizeInline(src.optString("query", ""), 160);
                        if (q.isEmpty()) continue;
                        clean.put("query", q);
                        break;
                    }
                    case "play_spotify": {
                        String q = sanitizeInline(src.optString("query", ""), 160);
                        String uri = sanitizeInline(src.optString("uri", ""), 160);
                        if (q.isEmpty() && uri.isEmpty()) continue;
                        String kind = src.optString("kind", "song").trim().toLowerCase(Locale.US);
                        if (!ALLOWED_SPOTIFY_KINDS.contains(kind)) kind = "song";
                        if (!q.isEmpty()) clean.put("query", q);
                        if (!uri.isEmpty()) clean.put("uri", uri);
                        clean.put("kind", kind);
                        clean.put("autoPlay", src.optBoolean("autoPlay", true));
                        break;
                    }
                    case "play_media": {
                        String app = sanitizeInline(src.optString("app", ""), 64);
                        String q = sanitizeInline(src.optString("query", ""), 160);
                        if (app.isEmpty() || q.isEmpty()) continue;
                        clean.put("app", app).put("query", q);
                        break;
                    }
                    case "youtube_url": {
                        String url = sanitizeInline(src.optString("url", ""), 512);
                        if (!url.startsWith("https://") && !url.startsWith("http://")) continue;
                        clean.put("url", url);
                        break;
                    }
                    case "volume": {
                        int v = Math.max(0, Math.min(50, src.optInt("value", 10)));
                        clean.put("value", v);
                        break;
                    }
                    case "volume_delta": {
                        int d = Math.max(-50, Math.min(50, src.optInt("delta", 5)));
                        if (d == 0) continue;
                        clean.put("delta", d);
                        break;
                    }
                    case "mute":
                        clean.put("mute", src.optBoolean("mute", true));
                        break;
                    case "key": {
                        String k = src.optString("k", "").trim().toLowerCase(Locale.US);
                        if (!ALLOWED_KEYS.contains(k)) continue;
                        int n = Math.max(1, Math.min(10, src.optInt("n", 1)));
                        clean.put("k", k).put("n", n);
                        break;
                    }
                    case "type": {
                        String txt = sanitizeInline(src.optString("text", ""), 200);
                        if (txt.isEmpty()) continue;
                        clean.put("text", txt);
                        break;
                    }
                    case "tap": {
                        int x = src.optInt("x", -1);
                        int y = src.optInt("y", -1);
                        if (x < 0 || y < 0) continue;
                        clean.put("x", Math.min(3840, x)).put("y", Math.min(2160, y));
                        break;
                    }
                    case "setting": {
                        String key = src.optString("key", "").trim().toLowerCase(Locale.US);
                        if (!ALLOWED_SETTINGS.contains(key)) continue;
                        String val = sanitizeInline(src.optString("value", "1"), 32);
                        if ("sleep_timer".equals(key)) {
                            int mins = 0;
                            try { mins = Integer.parseInt(val); } catch (NumberFormatException ignored) {}
                            val = String.valueOf(Math.max(0, Math.min(240, mins)));
                        } else if ("brightness".equals(key)) {
                            int b = 128;
                            try { b = Integer.parseInt(val); } catch (NumberFormatException ignored) {}
                            val = String.valueOf(Math.max(10, Math.min(255, b)));
                        }
                        clean.put("key", key).put("value", val);
                        break;
                    }
                    case "fix": {
                        String act = src.optString("action", "").trim().toLowerCase(Locale.US);
                        if (!ALLOWED_FIXES.contains(act)) continue;
                        clean.put("action", act);
                        break;
                    }
                    case "wait_ms": {
                        int ms = Math.max(100, Math.min(3500, src.optInt("ms", 800)));
                        clean.put("ms", ms);
                        break;
                    }
                    case "home":
                    case "get_screen":
                    case "confirm_reboot":
                    case "health":
                    case "now_playing":
                    default:
                        break;
                }
                out.put(clean);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static String sanitizeInline(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F) sb.append(' ');
            else sb.append(ch);
        }
        String s = sb.toString().replaceAll("\\s+", " ").trim();
        return s.length() > maxLen ? s.substring(0, maxLen).trim() : s;
    }

    private static Plan parsePlanText(String raw, boolean fromAi, boolean usedTier2, String badge) {
        String jsonTxt = extractJsonObject(raw);
        if (jsonTxt == null) return null;
        try {
            JSONObject out = new JSONObject(jsonTxt);
            String reply = sanitizeInline(out.optString("reply", "Done!"), 200);
            if (reply.isEmpty()) reply = "Done!";
            String lang = out.optString("lang", detectLangCode(reply)).trim().toLowerCase(Locale.US);
            if (!ALLOWED_LANGS.contains(lang)) lang = detectLangCode(reply);
            JSONArray actions = validateActions(out.optJSONArray("actions"));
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
