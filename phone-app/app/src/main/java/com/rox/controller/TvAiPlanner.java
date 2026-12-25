package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * AI-assisted Android TV setup planner with deterministic offline heuristic fallback.
 *
 * Calls the user's configured {@link AiAssistant.Config} via {@link AiAssistant#callJsonPrompt}
 * using a compact privacy-respecting prompt (capped at 80 apps), and strictly validates every
 * field through {@link TvPersonalizePlan#validateAndSanitize}. If AI is unconfigured, offline,
 * fails, returns invalid JSON, or returns an empty dock, gracefully falls back to
 * {@link #buildHeuristicPlan(TvProfile, UserPrefs, String)}.
 */
final class TvAiPlanner {

    static final String PRESET_MINIMAL = "minimal";
    static final String PRESET_FAMILY = "family";
    static final String PRESET_CINEMA = "cinema";
    static final String PRESET_SPEED = "speed";

    @FunctionalInterface
    interface JsonCaller {
        AiAssistant.RawResult call(AiAssistant.Config cfg, String sysPrompt, String usrPrompt,
                                   boolean useTier2, int maxTokens);
    }

    private static final int MAX_PROMPT_APPS = 80;
    private static final int PLAN_MAX_TOKENS = 900;

    private static final Set<String> ALLOWED_PRESETS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            PRESET_MINIMAL, PRESET_FAMILY, PRESET_CINEMA, PRESET_SPEED
    )));

    private static final String[] PREFERRED_STREAMING_FAMILY = {
            "youtube", "hotstar", "prime", "netflix", "spotify", "vzy",
            "fastway", "vlc", "kodi", "sonyliv", "zee5", "jiocinema"
    };

    private static final String[] PREFERRED_STREAMING_CINEMA = {
            "netflix", "prime", "hotstar", "jiocinema", "sonyliv", "zee5",
            "youtube", "kodi", "vlc", "spotify", "vzy", "fastway"
    };

    private static final String[] NOISY_HIDDEN_HELPERS = {
            "com.mitv.dream",
            "com.android.gallery3d",
            TvPersonalizePlan.STOCK_TV_LAUNCHER,
            TvPersonalizePlan.STOCK_GOOGLE_TV_LAUNCHERX
    };

    private static final Map<String, String[]> KNOWN_BLOAT_PACKAGES = new HashMap<>();

    static {
        // { risk ("low"|"medium"), reason }
        KNOWN_BLOAT_PACKAGES.put("com.xiaomi.mitv.advertise", new String[]{"low", "Manufacturer ad service"});
        KNOWN_BLOAT_PACKAGES.put("com.xiaomi.statistic", new String[]{"low", "Background telemetry service"});
        KNOWN_BLOAT_PACKAGES.put("com.miui.analytics", new String[]{"low", "Analytics collector"});
        KNOWN_BLOAT_PACKAGES.put("com.miui.daemon", new String[]{"low", "Background analytics daemon"});
        KNOWN_BLOAT_PACKAGES.put("com.miui.hybrid", new String[]{"low", "Unused quick-app framework"});
        KNOWN_BLOAT_PACKAGES.put("com.android.printspooler", new String[]{"low", "Printing service unused on TV"});
        KNOWN_BLOAT_PACKAGES.put("com.android.bips", new String[]{"low", "Built-in print service unused on TV"});
        KNOWN_BLOAT_PACKAGES.put("com.android.retaildemo", new String[]{"low", "Store demo mode"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.feedback", new String[]{"low", "Background feedback reporter"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.tvrecommendations", new String[]{"low", "Stock launcher recommendation row"});
        KNOWN_BLOAT_PACKAGES.put("com.android.dreams.basic", new String[]{"low", "Basic screensaver helper"});
        KNOWN_BLOAT_PACKAGES.put("com.android.dreams.phototable", new String[]{"low", "Photo screensaver helper"});
        KNOWN_BLOAT_PACKAGES.put("com.mitv.dream", new String[]{"low", "Stock Xiaomi screensaver"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.apps.tv.dreamx", new String[]{"low", "Ambient screensaver service"});
        KNOWN_BLOAT_PACKAGES.put("com.mitv.gallery", new String[]{"medium", "Stock gallery app"});
        KNOWN_BLOAT_PACKAGES.put("com.xiaomi.mipicks", new String[]{"medium", "Duplicate Xiaomi app store"});
        KNOWN_BLOAT_PACKAGES.put("com.xiaomi.mitv.appstore", new String[]{"medium", "Duplicate Xiaomi app store"});
        KNOWN_BLOAT_PACKAGES.put("com.xiaomi.mitv.upgrade", new String[]{"medium", "OEM updater (keep if you want OTA)"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.play.games", new String[]{"medium", "Play Games (rarely used on TV)"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.videos", new String[]{"medium", "Google Play Movies / TV app"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.music", new String[]{"medium", "Legacy Google Play Music stub"});
        KNOWN_BLOAT_PACKAGES.put("com.google.android.marvin.talkback", new String[]{"medium", "Accessibility reader (keep if needed)"});
        KNOWN_BLOAT_PACKAGES.put(TvPersonalizePlan.STOCK_TV_LAUNCHER,
                new String[]{"medium", "Stock Android TV launcher (only after Rox TV Launcher is default)"});
        KNOWN_BLOAT_PACKAGES.put(TvPersonalizePlan.STOCK_GOOGLE_TV_LAUNCHERX,
                new String[]{"medium", "Stock Google TV launcher (only after Rox TV Launcher is default)"});
    }

    static final class UserPrefs {
        final String preset; // "minimal"|"family"|"cinema"|"speed"
        final String greetingName;
        final String voiceLang; // "en"|"hi"|"pa"|"hinglish"
        final int columns; // 3..6
        final boolean useWallpaper;
        final int wallpaperSeconds; // 10..300
        final boolean showRecentlyWatched;
        final boolean optimizeDebloat;
        final boolean adBlockDns;
        final String quickHdmiInput;
        final String quickHdmiName;

        UserPrefs(String preset, String greetingName, String voiceLang, int columns,
                  boolean useWallpaper, int wallpaperSeconds, boolean showRecentlyWatched,
                  boolean optimizeDebloat, boolean adBlockDns,
                  String quickHdmiInput, String quickHdmiName) {
            this.preset = normalizePreset(preset);
            this.greetingName = TvPersonalizePlan.sanitizeGreeting(greetingName);
            this.voiceLang = TvPersonalizePlan.normalizeVoiceLang(voiceLang);
            this.columns = TvPersonalizePlan.clampInt(columns, TvPersonalizePlan.MIN_COLUMNS, TvPersonalizePlan.MAX_COLUMNS);
            this.useWallpaper = useWallpaper;
            this.wallpaperSeconds = TvPersonalizePlan.clampInt(wallpaperSeconds,
                    TvPersonalizePlan.MIN_WALLPAPER_SECONDS, TvPersonalizePlan.MAX_WALLPAPER_SECONDS);
            this.showRecentlyWatched = showRecentlyWatched;
            this.optimizeDebloat = optimizeDebloat;
            this.adBlockDns = adBlockDns;
            this.quickHdmiInput = quickHdmiInput == null ? "" : quickHdmiInput.trim();
            this.quickHdmiName = TvPersonalizePlan.sanitizeHdmiName(quickHdmiName);
        }

        static UserPrefs defaults() {
            return new UserPrefs(PRESET_FAMILY, "", "en", 4, true, 30, true, false, false, "", "");
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("preset", preset);
                obj.put("greeting_name", greetingName);
                obj.put("voice_lang", voiceLang);
                obj.put("columns", columns);
                obj.put("use_wallpaper", useWallpaper);
                obj.put("wallpaper_seconds", wallpaperSeconds);
                obj.put("show_recently_watched", showRecentlyWatched);
                obj.put("optimize_debloat", optimizeDebloat);
                obj.put("ad_block_dns", adBlockDns);
                obj.put("quick_hdmi_input", quickHdmiInput);
                obj.put("quick_hdmi_name", quickHdmiName);
            } catch (JSONException ignored) {
            }
            return obj;
        }

        static UserPrefs fromJson(JSONObject obj) {
            if (obj == null) return defaults();
            return new UserPrefs(
                    obj.optString("preset", PRESET_FAMILY),
                    obj.optString("greeting_name", ""),
                    obj.optString("voice_lang", "en"),
                    obj.optInt("columns", 4),
                    obj.optBoolean("use_wallpaper", true),
                    obj.optInt("wallpaper_seconds", 30),
                    obj.optBoolean("show_recently_watched", true),
                    obj.optBoolean("optimize_debloat", false),
                    obj.optBoolean("ad_block_dns", false),
                    obj.optString("quick_hdmi_input", ""),
                    obj.optString("quick_hdmi_name", "")
            );
        }

        private static String normalizePreset(String raw) {
            if (raw == null) return PRESET_FAMILY;
            String p = raw.trim().toLowerCase(Locale.US);
            return ALLOWED_PRESETS.contains(p) ? p : PRESET_FAMILY;
        }
    }

    private TvAiPlanner() {}

    /** Package-private single-source-of-truth lookup into offline known bloatware entries. */
    static String[] lookupKnownBloat(String pkg) {
        if (pkg == null) return null;
        String[] entry = KNOWN_BLOAT_PACKAGES.get(pkg.trim());
        return entry == null ? null : new String[]{entry[0], entry[1]};
    }

    static TvPersonalizePlan plan(AiAssistant.Config aiCfg, TvProfile profile, UserPrefs prefs) {
        return plan(aiCfg, profile, prefs, AiAssistant::callJsonPrompt);
    }

    static TvPersonalizePlan plan(AiAssistant.Config aiCfg, TvProfile profile, UserPrefs prefs,
                                  JsonCaller caller) {
        UserPrefs safePrefs = prefs != null ? prefs : UserPrefs.defaults();
        if (aiCfg == null || !aiCfg.isReady()) {
            String note = (aiCfg == null || AiAssistant.PROV_NONE.equals(aiCfg.provider))
                    ? "Offline smart preset (no AI provider)"
                    : "Offline smart preset (API key missing)";
            return buildHeuristicPlan(profile, safePrefs, note);
        }

        JsonCaller safeCaller = caller != null ? caller : AiAssistant::callJsonPrompt;
        String sysPrompt = buildSystemPrompt();
        String usrPrompt = buildUserPrompt(profile, safePrefs);
        boolean needDock = profile != null && hasAnyCandidateDockApp(profile);

        // Attempt 1 (Tier 1 fast model); on malformed JSON or empty dock, escalate once to Tier 2.
        String fallbackReason = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean useTier2 = (attempt == 1);
            String promptForAttempt = useTier2
                    ? (usrPrompt + "\n[Retry note]: Previous response had " + fallbackReason
                            + ". Return ONLY valid JSON matching the schema with a non-empty dock_packages array from enabled apps.")
                    : usrPrompt;
            AiAssistant.RawResult res = safeCaller.call(aiCfg, sysPrompt, promptForAttempt, useTier2, PLAN_MAX_TOKENS);
            if (res == null || !res.ok || res.text.trim().isEmpty()) {
                String err = (res != null && res.error != null && !res.error.isEmpty()) ? res.error : "empty";
                return buildHeuristicPlan(profile, safePrefs, "AI unavailable (" + err + ") — used offline preset");
            }

            String jsonTxt = AiAssistant.extractJsonObject(res.text);
            if (jsonTxt == null) {
                fallbackReason = "non-JSON output";
                if (!useTier2) continue;
                return buildHeuristicPlan(profile, safePrefs, "AI reply was not JSON — used offline preset");
            }

            final JSONObject rawJson;
            try {
                rawJson = new JSONObject(jsonTxt);
            } catch (JSONException e) {
                fallbackReason = "invalid JSON syntax";
                if (!useTier2) continue;
                return buildHeuristicPlan(profile, safePrefs, "AI JSON parse failed — used offline preset");
            }

            String sourceTag = "ai:" + normalizeSourceTag(res.providerBadge, aiCfg.provider);
            TvPersonalizePlan validated = TvPersonalizePlan.validateAndSanitize(rawJson, profile, safePrefs, sourceTag);
            if (needDock && validated.dockPackages.isEmpty()) {
                fallbackReason = "empty dock_packages";
                if (!useTier2) continue;
                return buildHeuristicPlan(profile, safePrefs, "AI returned empty dock — used offline preset");
            }
            return validated;
        }
        return buildHeuristicPlan(profile, safePrefs, "AI unavailable — used offline preset");
    }

    static TvPersonalizePlan buildHeuristicPlan(TvProfile profile, UserPrefs prefs, String note) {
        UserPrefs p = prefs != null ? prefs : UserPrefs.defaults();
        boolean lowRam = profile != null && profile.isLowRam();
        boolean lowStorage = profile != null && profile.storageFreeMb > 0 && profile.storageFreeMb < 1024;

        int columns = p.columns;
        int dockColumns;
        int maxDock;
        boolean showRecent = p.showRecentlyWatched;
        boolean useWallpaper = p.useWallpaper;
        int wallpaperSeconds = p.wallpaperSeconds;
        float animScale;
        boolean trimCaches = lowRam || lowStorage;
        String[] priorityKeywords = PREFERRED_STREAMING_FAMILY;

        switch (p.preset) {
            case PRESET_MINIMAL:
                dockColumns = 4;
                maxDock = 4;
                showRecent = false;
                animScale = lowRam ? 0.5f : 1.0f;
                break;
            case PRESET_CINEMA:
                dockColumns = 5;
                maxDock = 5;
                showRecent = true;
                useWallpaper = true;
                wallpaperSeconds = Math.max(45, p.wallpaperSeconds);
                animScale = lowRam ? 0.5f : 1.0f;
                priorityKeywords = PREFERRED_STREAMING_CINEMA;
                break;
            case PRESET_SPEED:
                dockColumns = TvPersonalizePlan.clampInt(columns, 4, 6);
                maxDock = dockColumns;
                showRecent = false;
                useWallpaper = false;
                animScale = 0.0f;
                trimCaches = true;
                break;
            case PRESET_FAMILY:
            default:
                dockColumns = 6;
                maxDock = 6;
                animScale = lowRam ? 0.5f : 1.0f;
                break;
        }

        List<String> dockPackages = pickDockPackages(profile, priorityKeywords, maxDock);
        Set<String> dockSet = new HashSet<>(dockPackages);

        List<String> hiddenPackages = new ArrayList<>();
        if (profile != null) {
            for (String noisy : NOISY_HIDDEN_HELPERS) {
                if (profile.hasInstalled(noisy) && !dockSet.contains(noisy)
                        && !TvPersonalizePlan.LAUNCHER_PKG.equals(noisy)
                        && !hiddenPackages.contains(noisy)) {
                    hiddenPackages.add(noisy);
                }
            }
        }

        List<TvPersonalizePlan.DisableCandidate> candidates = new ArrayList<>();
        if (p.optimizeDebloat && profile != null) {
            Set<String> added = new HashSet<>();
            for (TvProfile.AppItem app : profile.apps) {
                if (!app.isEnabled || !app.isSystem) continue;
                if (!TvPersonalizePlan.isValidPackageName(app.pkg)) continue;
                if (TvPersonalizePlan.isProtectedPackage(app.pkg, profile)) continue;
                if (dockSet.contains(app.pkg) || added.contains(app.pkg)) continue;

                String[] meta = KNOWN_BLOAT_PACKAGES.get(app.pkg);
                if (meta == null) continue;

                String risk = meta[0];
                String reason = meta[1];
                boolean isStock = TvPersonalizePlan.isStockLauncherPackage(app.pkg);
                if (isStock) {
                    risk = "medium";
                }
                boolean autoEnabled = "low".equals(risk) && !isStock;
                added.add(app.pkg);
                candidates.add(new TvPersonalizePlan.DisableCandidate(
                        app.pkg, app.label, reason, autoEnabled, risk));
            }
        }

        String quickHdmiIn = "";
        if (!p.quickHdmiInput.isEmpty() && profile != null && profile.hdmiInputs.contains(p.quickHdmiInput)) {
            quickHdmiIn = p.quickHdmiInput;
        }

        String dnsHost = p.adBlockDns ? TvPersonalizePlan.DNS_ADGUARD : "";
        boolean kodiDefaultOn = !TvPersonalizePlan.isLowStorageForKodi(profile);

        StringBuilder sum = new StringBuilder();
        sum.append("Preset ").append(p.preset);
        sum.append(": ").append(dockPackages.size()).append(" dock apps");
        if (animScale == 0.0f) sum.append(", animations off");
        else if (animScale == 0.5f) sum.append(", 0.5x animations for low RAM");
        if (trimCaches) sum.append(", cache trim");
        if (p.adBlockDns) sum.append(", AdGuard DNS");
        if (!kodiDefaultOn) sum.append(", Kodi unchecked (low TV storage)");
        if (!candidates.isEmpty()) sum.append(", ").append(candidates.size()).append(" optional debloat item(s)");
        if (note != null && !note.trim().isEmpty()) {
            sum.append(" (").append(note.trim()).append(")");
        }

        List<String> notes = new ArrayList<>();
        if (note != null && !note.trim().isEmpty()) {
            notes.add(TvPersonalizePlan.sanitizePlainText(note, 160));
        }

        return new TvPersonalizePlan(
                "heuristic",
                sum.toString(),
                p.greetingName,
                columns,
                dockColumns,
                dockPackages,
                hiddenPackages,
                showRecent,
                useWallpaper,
                wallpaperSeconds,
                animScale,
                trimCaches,
                p.adBlockDns,
                dnsHost,
                quickHdmiIn,
                p.quickHdmiName,
                p.voiceLang,
                true,
                kodiDefaultOn,
                candidates,
                notes
        );
    }

    private static List<String> pickDockPackages(TvProfile profile, String[] priorityKeywords, int maxDock) {
        Set<String> picked = new LinkedHashSet<>();
        if (profile == null || profile.apps.isEmpty()) return new ArrayList<>();

        // Pass 1: match well-known streaming / TV apps in priority order
        for (String kw : priorityKeywords) {
            if (picked.size() >= maxDock) break;
            TvProfile.AppItem best = findBestKeywordMatch(profile.apps, kw, picked);
            if (best != null) picked.add(best.pkg);
        }

        // Pass 2: fill remaining dock slots with non-system enabled user apps
        if (picked.size() < maxDock) {
            for (TvProfile.AppItem app : profile.apps) {
                if (picked.size() >= maxDock) break;
                if (!app.isEnabled || app.isSystem) continue;
                if (!TvPersonalizePlan.isValidPackageName(app.pkg)) continue;
                if (TvPersonalizePlan.isProtectedPackage(app.pkg)) continue;
                if (picked.contains(app.pkg)) continue;
                picked.add(app.pkg);
            }
        }
        return new ArrayList<>(picked);
    }

    private static TvProfile.AppItem findBestKeywordMatch(List<TvProfile.AppItem> apps, String keyword, Set<String> used) {
        TvProfile.AppItem best = null;
        int bestScore = Integer.MIN_VALUE;
        for (TvProfile.AppItem app : apps) {
            if (!app.isEnabled || used.contains(app.pkg)) continue;
            if (!TvPersonalizePlan.isValidPackageName(app.pkg)) continue;
            if (TvPersonalizePlan.LAUNCHER_PKG.equals(app.pkg) || TvPersonalizePlan.PHONE_PKG.equals(app.pkg)) continue;
            if (TvPersonalizePlan.isProtectedPackage(app.pkg)) continue;
            if (TvPersonalizePlan.isStockLauncherPackage(app.pkg)) continue;

            String pkgLower = app.pkg.toLowerCase(Locale.US);
            String labelLower = app.label.toLowerCase(Locale.US);
            if (!pkgLower.contains(keyword) && !labelLower.contains(keyword)) continue;

            int score = 0;
            if (!app.isSystem) score += 20;
            if (pkgLower.contains(".tv") || pkgLower.contains("leanback") || pkgLower.contains("livingroom")) score += 15;
            if (labelLower.equals(keyword)) score += 12;
            if (labelLower.startsWith(keyword)) score += 6;
            if (pkgLower.contains("music") && "youtube".equals(keyword)) score -= 10;
            if (pkgLower.contains("kids") || pkgLower.contains("studio")) score -= 8;
            if (score > bestScore) {
                bestScore = score;
                best = app;
            }
        }
        return best;
    }

    private static boolean hasAnyCandidateDockApp(TvProfile profile) {
        for (TvProfile.AppItem app : profile.apps) {
            if (app.isEnabled && TvPersonalizePlan.isValidPackageName(app.pkg)
                    && !TvPersonalizePlan.LAUNCHER_PKG.equals(app.pkg)
                    && !TvPersonalizePlan.isProtectedPackage(app.pkg)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeSourceTag(String badge, String providerId) {
        String raw = (badge != null && !badge.trim().isEmpty()) ? badge : providerId;
        if (raw == null) return "unknown";
        String tag = raw.trim().toLowerCase(Locale.US)
                .replaceAll("\\s+", "-")
                .replaceAll("[^a-z0-9_\\-]", "");
        return tag.isEmpty() ? "unknown" : tag;
    }

    private static String buildSystemPrompt() {
        return "You are the Rox Controller Android TV setup planner. "
                + "Return ONLY one valid JSON object matching this schema (no markdown, no shell or adb commands):\n"
                + "{\"summary\":\"short reason (max 200 chars)\","
                + "\"greeting_name\":\"max 28 chars\","
                + "\"columns\":3..6,"
                + "\"dock_columns\":4..8,"
                + "\"dock_packages\":[\"installed.enabled.pkg\"],"
                + "\"hidden_packages\":[\"noisy.installed.pkg\"],"
                + "\"show_recently_watched\":true|false,"
                + "\"use_wallpaper\":true|false,"
                + "\"wallpaper_seconds\":10..300,"
                + "\"anim_scale\":0.0|0.5|1.0,"
                + "\"trim_caches\":true|false,"
                + "\"enable_ad_block_dns\":true|false,"
                + "\"private_dns_host\":\"\"|\"dns.adguard-dns.com\"|\"family.adguard-dns.com\"|\"one.one.one.one\","
                + "\"quick_hdmi_input\":\"exact hdmi label or empty\","
                + "\"quick_hdmi_name\":\"max 5 chars\","
                + "\"voice_lang\":\"en\"|\"hi\"|\"pa\"|\"hinglish\","
                + "\"disable_candidates\":[{\"pkg\":\"...\",\"label\":\"...\",\"reason\":\"...\",\"enabled\":true|false,\"risk\":\"low\"|\"medium\"}]}\n"
                + "Rules:\n"
                + "- Only pick dock_packages from enabled apps in the provided list (prefer streaming apps; never include com.rox.controller.tv).\n"
                + "- NEVER emit shell commands, scripts, or arbitrary DNS hostnames.\n"
                + "- NEVER suggest disabling system/critical/Google Play/input method/Wi-Fi/Bluetooth/live TV/Rox packages.\n"
                + "- Only populate disable_candidates when optimize_debloat is true; keep stock launchers enabled:false and risk:\"medium\".\n"
                + "- For RAM <= 1536 MB prefer anim_scale 0.5 (or 0.0 for speed preset) and trim_caches true.";
    }

    private static String buildUserPrompt(TvProfile profile, UserPrefs prefs) {
        JSONObject root = new JSONObject();
        try {
            if (profile != null) {
                JSONObject dev = new JSONObject();
                dev.put("model", profile.model);
                dev.put("manufacturer", profile.manufacturer);
                dev.put("sdk_int", profile.sdkInt);
                dev.put("android_release", profile.androidRelease);
                dev.put("ram_total_mb", profile.ramTotalMb);
                dev.put("storage_free_mb", profile.storageFreeMb);
                dev.put("home_pkg", profile.homePkg);
                JSONArray hdmiArr = new JSONArray();
                for (String h : profile.hdmiInputs) hdmiArr.put(h);
                dev.put("hdmi_inputs", hdmiArr);
                root.put("device", dev);

                JSONArray appsArr = new JSONArray();
                List<TvProfile.AppItem> prioritized = selectPromptApps(profile.apps);
                for (TvProfile.AppItem app : prioritized) {
                    appsArr.put(new JSONObject()
                            .put("pkg", app.pkg)
                            .put("label", app.label)
                            .put("system", app.isSystem));
                }
                root.put("apps", appsArr);
            }
            root.put("prefs", prefs.toJson());
        } catch (JSONException ignored) {
        }
        return root.toString();
    }

    private static List<TvProfile.AppItem> selectPromptApps(List<TvProfile.AppItem> apps) {
        List<TvProfile.AppItem> userApps = new ArrayList<>();
        List<TvProfile.AppItem> bloatOrHelpers = new ArrayList<>();
        List<TvProfile.AppItem> otherSystem = new ArrayList<>();
        for (TvProfile.AppItem app : apps) {
            if (!app.isEnabled) continue;
            if (!app.isSystem) {
                userApps.add(app);
            } else if (KNOWN_BLOAT_PACKAGES.containsKey(app.pkg) || containsAny(NOISY_HIDDEN_HELPERS, app.pkg)) {
                bloatOrHelpers.add(app);
            } else if (!TvPersonalizePlan.isProtectedPackage(app.pkg)) {
                otherSystem.add(app);
            }
        }
        List<TvProfile.AppItem> out = new ArrayList<>(MAX_PROMPT_APPS);
        appendUpTo(out, userApps, MAX_PROMPT_APPS);
        appendUpTo(out, bloatOrHelpers, MAX_PROMPT_APPS);
        appendUpTo(out, otherSystem, MAX_PROMPT_APPS);
        return out;
    }

    private static void appendUpTo(List<TvProfile.AppItem> dst, List<TvProfile.AppItem> src, int cap) {
        for (TvProfile.AppItem a : src) {
            if (dst.size() >= cap) return;
            dst.add(a);
        }
    }

    private static boolean containsAny(String[] arr, String target) {
        for (String s : arr) if (s.equals(target)) return true;
        return false;
    }
}
