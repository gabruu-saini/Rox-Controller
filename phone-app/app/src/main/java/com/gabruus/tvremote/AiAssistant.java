package com.gabruus.tvremote;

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
 * Smart 2-tier voice AI agent for Living Room TV:
 * - Tier 0 (offline, <5 ms): direct apps, CCTV, Fastway channels (446), volume, media, sleep timer, YouTube/Spotify launch.
 * - Tier 1 (fast, ~1.3 s): gemini-3.1-flash-lite -> gemini-flash-lite-latest -> gemini-3.1-flash-lite-preview.
 * - Tier 2 (smart, ~2.0 s): gemini-3-flash-preview for multi-step, screen-aware UI navigation, Punjabi/Hindi/Hinglish, and retries.
 * Supports multi-turn context, ReAct screen-observation follow-ups, and per-phone API keys (never hardcoded).
 */
final class AiAssistant {
    private static final String[] TIER1_MODELS = {
        "gemini-3.1-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.1-flash-lite-preview",
        "gemini-3-flash-preview"
    };
    private static final String[] TIER2_MODELS = {
        "gemini-3-flash-preview",
        "gemini-3.1-flash-lite",
        "gemini-flash-lite-latest"
    };

    static final class Plan {
        final String reply;
        final String lang; // "en", "hi", "pa", "hinglish"
        final JSONArray actions;
        final boolean fromAi;
        final boolean usedTier2;
        final String error;

        Plan(String reply, String lang, JSONArray actions, boolean fromAi, boolean usedTier2, String error) {
            this.reply = reply;
            this.lang = lang != null ? lang : "en";
            this.actions = actions != null ? actions : new JSONArray();
            this.fromAi = fromAi;
            this.usedTier2 = usedTier2;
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

    static Plan plan(String rawText, String apiKey, List<ChannelRef> channels,
                     boolean isFastway, String tvStateSummary, JSONArray history,
                     String screenObservation) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) return new Plan("Tell me what to do on the TV.", "en", null, false, false, null);

        // If continuing a ReAct screen-reading loop, skip offline matcher and call Tier 2 directly
        if (screenObservation == null) {
            Plan local = tryLocal(text, channels, isFastway);
            if (local != null) return local;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new Plan(
                "Add your Gemini API key in More → AI Voice Assistant for full smart TV control in English, Hindi & Punjabi.",
                "en", null, false, false, "no_key"
            );
        }

        boolean smart = (screenObservation != null) || isComplexCommand(text, history != null && history.length() > 0);
        return callGemini(text, apiKey.trim(), channels, isFastway, tvStateSummary, history, screenObservation, smart);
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

    private static Plan tryLocal(String raw, List<ChannelRef> channels, boolean isFastway) {
        String q = raw.toLowerCase(Locale.US).replaceAll("[^a-z0-9\\s+\\-]", " ").replaceAll("\\s+", " ").trim();
        if (q.isEmpty()) return null;
        // Skip offline matcher if input is Gurmukhi / Devanagari (let Gemini understand & reply in Punjabi/Hindi!)
        String lang = detectLangCode(raw);
        if ("pa".equals(lang) || "hi".equals(lang)) return null;

        q = q.replaceAll("\\b(paly|plsy|ply)\\b", "play")
             .replaceAll("\\b(spotfy|spotyfy|spotifi)\\b", "spotify")
             .replaceAll("\\b(youtub|utube|youtbe)\\b", "youtube")
             .replaceAll("\\b(hotsar|hotstarr)\\b", "hotstar")
             .replaceAll("\\b(channle|chanel)\\b", "channel");

        try {
            // Compound / multi-step -> send to Tier 2 Gemini
            if (q.matches(".*\\b(and|then|aur|phir|fer|after|also|setting|settings|wifi|bluetooth|brightness|click|tap)\\b.*")) {
                return null;
            }

            // Routines
            if (q.matches(".*\\b(movie mode|cinema mode)\\b.*")) {
                JSONArray arr = new JSONArray()
                        .put(new JSONObject().put("type", "fix").put("action", "kill"))
                        .put(new JSONObject().put("type", "volume").put("value", 20));
                return new Plan("Movie mode ready. Closed background apps and set volume to 20.", "en", arr, false, false, null);
            }
            if (q.matches(".*\\b(good night|bedtime|night mode)\\b.*")) {
                JSONArray arr = new JSONArray()
                        .put(new JSONObject().put("type", "volume").put("value", 6))
                        .put(new JSONObject().put("type", "setting").put("key", "sleep_timer").put("value", "30"));
                return new Plan("Good night. Volume lowered to 6 and sleep timer set for 30 minutes.", "en", arr, false, false, null);
            }

            // Sleep timer: "turn off tv in 30 minutes", "sleep timer 15 min", "cancel sleep timer"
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

            // Reboot (always confirm!)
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

            // Direct media playback: "play <song/video> on spotify / youtube / hotstar / prime"
            Matcher playOn = Pattern.compile("^(?:play|search|find|listen to|put on|watch|start) (.+?) (?:on|in|from|via) (spotify|youtube|hotstar|jiohotstar|prime video|prime|netflix)(?: app| tv| please)?$").matcher(q);
            if (playOn.matches()) {
                String mediaQ = playOn.group(1).replaceFirst("^(the song|song|track|music|video|movie|show) ", "").trim();
                String app = playOn.group(2);
                if (!mediaQ.isEmpty()) {
                    if (app.contains("spotify")) {
                        return single("Playing " + mediaQ + " on Spotify.", "en",
                                new JSONObject().put("type", "play_spotify").put("query", mediaQ));
                    } else if (app.contains("youtube")) {
                        return single("Playing " + mediaQ + " on YouTube.", "en",
                                new JSONObject().put("type", "play_youtube").put("query", mediaQ));
                    } else {
                        return single("Opening " + mediaQ + " on " + app + ".", "en",
                                new JSONObject().put("type", "play_media").put("app", app).put("query", mediaQ));
                    }
                }
            }

            // Inputs / CCTV
            if (q.matches("^(open |switch to |show |go to |put |play )?(cctv|camera|cameras|nvr|hdmi ?3|security camera)( on tv| please)?$")) {
                return single("Opening CCTV Viewer.", "en", new JSONObject().put("type", "open_input").put("name", "CCTV Viewer (NVR)"));
            }
            Matcher hm = Pattern.compile("^(?:open |switch to |show |go to )?hdmi ?([123])$").matcher(q);
            if (hm.matches()) {
                String n = hm.group(1);
                String name = "3".equals(n) ? "CCTV Viewer (NVR)" : "HDMI " + n;
                return single("Switching to " + name + ".", "en", new JSONObject().put("type", "open_input").put("name", name));
            }

            // Keys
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

            // Volume / Mute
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

            // Apps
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

            // Channel number
            Matcher chNum = Pattern.compile("^(?:open |put |put on |go to |tune to |switch to |play )?(?:channel|ch|no|number) (\\d{1,4})(?: please)?$").matcher(q);
            if (chNum.matches()) {
                int num = Integer.parseInt(chNum.group(1));
                ChannelRef found = findChannelByNum(channels, num);
                String name = found != null ? found.name : "Channel " + num;
                return single("Tuning to " + name + ", channel " + num + ".", "en",
                        new JSONObject().put("type", "tune_channel").put("number", num).put("name", name));
            }

            // Channel name match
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

            // Generic "play <song/video>" -> instant YouTube auto-play!
            Matcher playAny = Pattern.compile("^(?:play|listen to|watch) (?:the song |song |track |music |video )?(.{3,})$").matcher(q);
            if (playAny.matches()) {
                String mediaQ = playAny.group(1).replaceFirst(" (please|on tv)$", "").trim();
                if (!mediaQ.matches("^(pause|resume|music|tv|video|movie)$")) {
                    return single("Playing " + mediaQ + " on YouTube.", "en",
                            new JSONObject().put("type", "play_youtube").put("query", mediaQ));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static ChannelRef findChannelByNum(List<ChannelRef> list, int num) {
        if (list == null) return null;
        for (ChannelRef c : list) if (c.num == num) return c;
        return null;
    }

    private static ChannelRef findChannelByName(List<ChannelRef> list, String needle) {
        if (list == null) return null;
        String n = needle.toLowerCase(Locale.US).replaceAll("\\s+", " ").trim();
        for (ChannelRef c : list) {
            if (c.name.toLowerCase(Locale.US).equals(n)) return c;
        }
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
        JSONArray arr = new JSONArray();
        arr.put(action);
        return new Plan(reply, lang, arr, false, false, null);
    }

    // ------------------------------------------------------------ Tier 1 & 2: Gemini 2-tier ReAct planner

    private static Plan callGemini(String userText, String apiKey, List<ChannelRef> channels,
                                   boolean isFastway, String tvStateSummary, JSONArray history,
                                   String screenObservation, boolean useTier2) {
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

        String systemPrompt =
            "You are Rox, the fast smart voice assistant for a Xiaomi Android TV (1280x720) in Punjab, India. "
            + "Fluently understand English, Hindi, Hinglish, and Punjabi (Gurmukhi or Romanized). Fix spelling/voice typos automatically (e.g. 'chema Y' -> 'Cheema Y'). "
            + "Reply ONLY with valid JSON: "
            + "{\"reply\":\"short natural spoken reply matching the user's language (max 16 words)\",\"lang\":\"en|hi|pa|hinglish\",\"actions\":[...]}. "
            + "Available actions:\n"
            + "- {\"type\":\"open_app\",\"app\":\"prime|hotstar|youtube|spotify|vzy|fastway|live tv|vlc|netflix\"}\n"
            + "- {\"type\":\"open_input\",\"name\":\"CCTV Viewer (NVR)|HDMI1|HDMI2\"}\n"
            + "- {\"type\":\"tune_channel\",\"number\":88,\"name\":\"PTC Punjabi\"} (auto-launches Fastway if needed)\n"
            + "- {\"type\":\"play_youtube\",\"query\":\"song/video artist\"} (auto-plays exact video immediately)\n"
            + "- {\"type\":\"play_spotify\",\"query\":\"song artist\"} (opens Spotify search & attempts to auto-tap top match)\n"
            + "- {\"type\":\"play_media\",\"app\":\"hotstar|prime|netflix\",\"query\":\"title\"}\n"
            + "- {\"type\":\"youtube_url\",\"url\":\"https://youtu.be/...\"}\n"
            + "- {\"type\":\"volume\",\"value\":0-50}\n"
            + "- {\"type\":\"volume_delta\",\"delta\":-5}\n"
            + "- {\"type\":\"mute\",\"mute\":true|false}\n"
            + "- {\"type\":\"key\",\"k\":\"up|down|left|right|ok|back|home|menu|playpause|rewind|forward|chup|chdown|backspace|enter\",\"n\":1-10}\n"
            + "- {\"type\":\"type\",\"text\":\"printable ASCII text\"}\n"
            + "- {\"type\":\"home\"}\n"
            + "- {\"type\":\"get_screen\"} (reads current TV UI elements with x,y bounds so you can tap ANY button!)\n"
            + "- {\"type\":\"tap\",\"x\":640,\"y\":360} (taps TV screen coordinate)\n"
            + "- {\"type\":\"setting\",\"key\":\"sleep_timer|sleep_now|wake|bluetooth|brightness|wifi_settings|bt_settings|display_settings|sound_settings|app_settings|settings\",\"value\":\"30|1|0|180\"}\n"
            + "- {\"type\":\"fix\",\"action\":\"caches|kill|restart_launcher\"}\n"
            + "- {\"type\":\"confirm_reboot\"} (NEVER reboot without confirm_reboot)\n"
            + "- {\"type\":\"health\"}\n"
            + "- {\"type\":\"now_playing\"}\n"
            + "- {\"type\":\"wait_ms\",\"ms\":500-3000}\n"
            + "Live TV state: " + (tvStateSummary != null ? tvStateSummary : ("Fastway open=" + isFastway + ", vol range 0..50")) + ". "
            + "Known Fastway channels: " + chHint;

        JSONArray contents = new JSONArray();
        try {
            if (history != null) {
                int start = Math.max(0, history.length() - 6);
                for (int i = start; i < history.length(); i++) {
                    contents.put(history.getJSONObject(i));
                }
            }
            String userMsg = userText;
            if (screenObservation != null) {
                userMsg += "\n[Current TV screen observation]: " + screenObservation
                        + "\nChoose the exact tap/key action to finish the user's request, or reply if done.";
            }
            contents.put(new JSONObject().put("role", "user")
                    .put("parts", new JSONArray().put(new JSONObject().put("text", userMsg))));
        } catch (Exception e) {
            return new Plan("Couldn't build AI request.", "en", null, true, useTier2, e.getMessage());
        }

        JSONObject payload = new JSONObject();
        try {
            payload.put("systemInstruction", new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", systemPrompt))));
            payload.put("contents", contents);
            payload.put("generationConfig", new JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.15)
                    .put("maxOutputTokens", 420));
        } catch (Exception e) {
            return new Plan("Couldn't build AI request.", "en", null, true, useTier2, e.getMessage());
        }

        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        String[] chain = useTier2 ? TIER2_MODELS : TIER1_MODELS;
        String lastErr = "AI unavailable";

        for (String model : chain) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + apiKey);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(9000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }
                int code = conn.getResponseCode();
                InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String respStr = is == null ? "" : new String(readAll(is), StandardCharsets.UTF_8);
                if (code != 200) {
                    lastErr = "HTTP " + code;
                    if (code == 400 || code == 401 || code == 403) {
                        return new Plan("Check your Gemini API key in More → AI Voice Assistant.", "en", null, true, useTier2, lastErr);
                    }
                    continue;
                }
                JSONObject root = new JSONObject(respStr);
                JSONArray cands = root.optJSONArray("candidates");
                if (cands == null || cands.length() == 0) continue;
                JSONArray parts = cands.getJSONObject(0).getJSONObject("content").optJSONArray("parts");
                if (parts == null || parts.length() == 0) continue;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    sb.append(parts.getJSONObject(i).optString("text", ""));
                }
                String jsonTxt = extractJsonObject(sb.toString());
                if (jsonTxt == null) continue;
                JSONObject out = new JSONObject(jsonTxt);
                String reply = out.optString("reply", "Done!");
                String lang = out.optString("lang", detectLangCode(reply));
                JSONArray actions = out.optJSONArray("actions");
                boolean isT2 = "gemini-3-flash-preview".equals(model);
                return new Plan(reply, lang, actions, true, isT2, null);
            } catch (Exception e) {
                lastErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return new Plan("Couldn't reach Gemini right now. Try again in a moment.", "en", null, true, useTier2, lastErr);
    }

    private static String extractJsonObject(String raw) {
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
