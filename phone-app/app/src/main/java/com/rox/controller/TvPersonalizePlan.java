package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strictly validated TV personalization plan matching tv-launcher's RuntimeConfig JSON schema.
 *
 * Security invariants:
 * - Zero raw shell/adb commands are accepted or stored. Unknown JSON keys are dropped and recorded.
 * - Every package name must match {@link #PKG_PATTERN}.
 * - Critical system packages, Rox packages, live TV, input methods, networking, and the active
 *   home launcher (except stock TV launcher when Rox TV Launcher is installed, marked medium risk
 *   and disabled by default) can NEVER appear in {@link #disableCandidates}.
 * - Private DNS hostnames are restricted strictly to {@link #ALLOWED_DNS_HOSTS}.
 * - All strings and numeric settings are stripped/clamped to strict bounds.
 */
final class TvPersonalizePlan {

    static final String LAUNCHER_PKG = "com.rox.controller.tv";
    static final String PHONE_PKG = "com.rox.controller";
    static final String MROWSER_PKG = "net.mrowser";
    static final String KODI_PKG = "org.xbmc.kodi";
    static final int MIN_KODI_STORAGE_FREE_MB = 250;
    static final Set<String> OPTIONAL_APP_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            MROWSER_PKG,
            KODI_PKG
    )));
    static final String STOCK_TV_LAUNCHER = "com.google.android.tvlauncher";
    static final String STOCK_LEANBACK_LAUNCHER = "com.google.android.leanbacklauncher";
    static final String STOCK_GOOGLE_TV_LAUNCHERX = "com.google.android.apps.tv.launcherx";
    static final String STOCK_MITV_HOME_ATV = "com.mitv.tvhome.atv";
    static final String STOCK_MITV_HOME = "com.mitv.tvhome";

    static final Set<String> KNOWN_STOCK_LAUNCHERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            STOCK_TV_LAUNCHER,
            STOCK_LEANBACK_LAUNCHER,
            STOCK_GOOGLE_TV_LAUNCHERX,
            STOCK_MITV_HOME_ATV,
            STOCK_MITV_HOME
    )));

    static final Pattern PKG_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    static final Pattern HOME_COMPONENT_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+/\\.?[A-Za-z0-9_$.]+$");
    static final Pattern SAFE_HDMI_LABEL_PATTERN = Pattern.compile("^[A-Za-z0-9 _.()\\-]{1,40}$");

    static final String DNS_ADGUARD = "dns.adguard-dns.com";
    static final String DNS_ADGUARD_FAMILY = "family.adguard-dns.com";
    static final String DNS_CLOUDFLARE = "one.one.one.one";

    static final int MIN_COLUMNS = 3;
    static final int MAX_COLUMNS = 6;
    static final int MIN_DOCK_COLUMNS = 4;
    static final int MAX_DOCK_COLUMNS = 8;
    static final int MIN_WALLPAPER_SECONDS = 10;
    static final int MAX_WALLPAPER_SECONDS = 300;
    static final int MAX_DOCK_PACKAGES = 12;
    static final int MAX_HIDDEN_PACKAGES = 64;
    static final int MAX_DISABLE_CANDIDATES = 40;
    static final int MAX_SUMMARY_LEN = 240;
    static final int MAX_GREETING_LEN = 28;
    static final int MAX_HDMI_NAME_LEN = 5;
    static final int MAX_PKG_LEN = 128;
    static final int MAX_REASON_LEN = 120;
    static final int MAX_NOTES = 40;

    static final Set<String> ALLOWED_DNS_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "",
            DNS_ADGUARD,
            DNS_ADGUARD_FAMILY,
            DNS_CLOUDFLARE
    )));

    static final Set<String> ALLOWED_VOICE_LANGS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "en", "hi", "pa", "hinglish"
    )));

    private static final Set<String> PROTECTED_EXACT = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "android",
            LAUNCHER_PKG,
            PHONE_PKG,
            "com.android.systemui",
            "com.android.settings",
            "com.android.tv.settings",
            "com.android.shell",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.android.vending",
            "com.google.android.tv.remote.service",
            "com.android.bluetooth",
            "com.android.keychain",
            "com.android.certinstaller",
            "com.android.webview",
            "com.google.android.webview",
            "com.android.externalstorage",
            "com.android.tv.livetv",
            "com.mitv.livetv",
            "com.xiaomi.mitv.tvplayer",
            "com.google.android.katniss",
            "com.google.android.apps.mediashell",
            "com.google.android.tts",
            "com.xiaomi.mitv.settings",
            "com.android.dynsystem"
    )));

    private static final String[] PROTECTED_CONTAINS_PATTERNS = {
            ".tvinput",
            ".input.",
            "remote.service",
            ".settings.fallbackhome"
    };

    private static final String[] PROTECTED_PREFIXES = {
            "android.",
            "com.android.server.",
            "com.android.providers.",
            "com.google.android.providers.",
            "com.google.android.inputmethod.",
            "com.android.inputmethod.",
            "com.android.networkstack",
            "com.android.wifi"
    };

    private static final Set<String> KNOWN_RAW_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "version",
            "source",
            "summary",
            "greeting_name", "greetingName",
            "columns",
            "dock_columns", "dockColumns",
            "dock_packages", "dockPackages",
            "hidden_packages", "hiddenPackages",
            "show_recently_watched", "showRecentlyWatched",
            "use_wallpaper", "useWallpaper",
            "wallpaper_seconds", "wallpaperSeconds",
            "anim_scale", "animScale",
            "trim_caches", "trimCaches",
            "enable_ad_block_dns", "enableAdBlockDns",
            "private_dns_host", "privateDnsHost",
            "quick_hdmi_input", "quickHdmiInput",
            "quick_hdmi_name", "quickHdmiName",
            "voice_lang", "voiceLang",
            "install_mrowser", "installMrowser",
            "install_kodi", "installKodi",
            "disable_candidates", "disableCandidates",
            "rejected_notes", "rejectedNotes"
    )));

    static final class DisableCandidate {
        final String pkg;
        final String label;
        final String reason;
        boolean enabled;
        final String risk; // "low" | "medium"

        DisableCandidate(String pkg, String label, String reason, boolean enabled, String risk) {
            this.pkg = pkg == null ? "" : pkg.trim();
            this.label = (label == null || label.trim().isEmpty()) ? this.pkg : sanitizePlainText(label, 60);
            this.reason = sanitizePlainText(reason, MAX_REASON_LEN);
            this.risk = "medium".equalsIgnoreCase(risk) ? "medium" : "low";
            this.enabled = enabled;
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("pkg", pkg);
                obj.put("label", label);
                obj.put("reason", reason);
                obj.put("enabled", enabled);
                obj.put("risk", risk);
            } catch (JSONException ignored) {
            }
            return obj;
        }

        static DisableCandidate fromJson(JSONObject obj) {
            if (obj == null) return null;
            String pkg = obj.optString("pkg", "").trim();
            if (pkg.isEmpty()) return null;
            return new DisableCandidate(
                    pkg,
                    obj.optString("label", pkg),
                    obj.optString("reason", ""),
                    obj.optBoolean("enabled", false),
                    obj.optString("risk", "low")
            );
        }
    }

    final String source;
    final String summary;
    final String greetingName;
    final int columns;
    final int dockColumns;
    final List<String> dockPackages;
    final List<String> hiddenPackages;
    final boolean showRecentlyWatched;
    final boolean useWallpaper;
    final int wallpaperSeconds;
    final float animScale;
    final boolean trimCaches;
    final boolean enableAdBlockDns;
    final String privateDnsHost;
    final String quickHdmiInput;
    final String quickHdmiName;
    final String voiceLang;
    final boolean installMrowser;
    final boolean installKodi;
    final List<DisableCandidate> disableCandidates;
    final List<String> rejectedNotes;

    TvPersonalizePlan(String source, String summary, String greetingName,
                      int columns, int dockColumns,
                      List<String> dockPackages, List<String> hiddenPackages,
                      boolean showRecentlyWatched, boolean useWallpaper, int wallpaperSeconds,
                      float animScale, boolean trimCaches,
                      boolean enableAdBlockDns, String privateDnsHost,
                      String quickHdmiInput, String quickHdmiName,
                      String voiceLang,
                      List<DisableCandidate> disableCandidates,
                      List<String> rejectedNotes) {
        this(source, summary, greetingName, columns, dockColumns, dockPackages, hiddenPackages,
                showRecentlyWatched, useWallpaper, wallpaperSeconds, animScale, trimCaches,
                enableAdBlockDns, privateDnsHost, quickHdmiInput, quickHdmiName, voiceLang,
                true, true, disableCandidates, rejectedNotes);
    }

    TvPersonalizePlan(String source, String summary, String greetingName,
                      int columns, int dockColumns,
                      List<String> dockPackages, List<String> hiddenPackages,
                      boolean showRecentlyWatched, boolean useWallpaper, int wallpaperSeconds,
                      float animScale, boolean trimCaches,
                      boolean enableAdBlockDns, String privateDnsHost,
                      String quickHdmiInput, String quickHdmiName,
                      String voiceLang,
                      boolean installMrowser, boolean installKodi,
                      List<DisableCandidate> disableCandidates,
                      List<String> rejectedNotes) {
        this.source = sanitizeSource(source);
        this.summary = sanitizeSummary(summary);
        this.greetingName = sanitizeGreeting(greetingName);
        this.columns = clampInt(columns, MIN_COLUMNS, MAX_COLUMNS);
        this.dockColumns = clampInt(dockColumns, MIN_DOCK_COLUMNS, MAX_DOCK_COLUMNS);
        this.dockPackages = Collections.unmodifiableList(
                dockPackages == null ? new ArrayList<>() : new ArrayList<>(dockPackages));
        this.hiddenPackages = Collections.unmodifiableList(
                hiddenPackages == null ? new ArrayList<>() : new ArrayList<>(hiddenPackages));
        this.showRecentlyWatched = showRecentlyWatched;
        this.useWallpaper = useWallpaper;
        this.wallpaperSeconds = clampInt(wallpaperSeconds, MIN_WALLPAPER_SECONDS, MAX_WALLPAPER_SECONDS);
        this.animScale = snapAnimScale(animScale);
        this.trimCaches = trimCaches;
        String cleanDns = normalizeDns(privateDnsHost);
        if (!ALLOWED_DNS_HOSTS.contains(cleanDns)) cleanDns = "";
        this.enableAdBlockDns = enableAdBlockDns && !cleanDns.isEmpty();
        this.privateDnsHost = this.enableAdBlockDns ? cleanDns : "";
        this.quickHdmiInput = quickHdmiInput == null ? "" : quickHdmiInput.trim();
        this.quickHdmiName = sanitizeHdmiName(quickHdmiName);
        this.voiceLang = normalizeVoiceLang(voiceLang);
        this.installMrowser = installMrowser;
        this.installKodi = installKodi;
        this.disableCandidates = Collections.unmodifiableList(
                disableCandidates == null ? new ArrayList<>() : new ArrayList<>(disableCandidates));
        this.rejectedNotes = Collections.unmodifiableList(
                rejectedNotes == null ? new ArrayList<>() : new ArrayList<>(rejectedNotes));
    }

    static boolean isValidPackageName(String pkg) {
        if (pkg == null) return false;
        if (pkg.isEmpty() || pkg.length() > MAX_PKG_LEN) return false;
        return PKG_PATTERN.matcher(pkg).matches();
    }

    static boolean isValidComponentName(String component) {
        if (component == null) return false;
        String c = component.trim();
        if (c.isEmpty() || c.length() > MAX_PKG_LEN * 2) return false;
        return HOME_COMPONENT_PATTERN.matcher(c).matches();
    }

    static String packageFromComponent(String component) {
        if (!isValidComponentName(component)) return "";
        String c = component.trim();
        int slash = c.indexOf('/');
        return slash > 0 ? c.substring(0, slash) : "";
    }

    static boolean isStockLauncherPackage(String pkg) {
        return pkg != null && KNOWN_STOCK_LAUNCHERS.contains(pkg.trim());
    }

    /**
     * Strict guardrail for Stage B fallback: determines whether a detected competing HOME package
     * may be reversibly disabled via {@code pm disable-user --user 0}. Never allows disabling
     * Rox packages, Settings/FallbackHome, Remote Service, TV inputs, or protected system packages.
     */
    static boolean isSafeCompetingHomePackage(String pkg) {
        if (pkg == null) return false;
        String p = pkg.trim();
        if (!isValidPackageName(p)) return false;
        if (isProtectedPackage(p)) return false;
        String lower = p.toLowerCase(Locale.US);
        if (lower.contains(".tvinput") || lower.contains(".input.") || lower.endsWith(".settings")
                || lower.endsWith(".settings.fallbackhome") || lower.contains("remote.service")) {
            return false;
        }
        return true;
    }

    static boolean isProtectedPackage(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return true;
        String p = pkg.trim();
        if (PROTECTED_EXACT.contains(p)) return true;
        for (String prefix : PROTECTED_PREFIXES) {
            if (p.startsWith(prefix)) return true;
        }
        String lower = p.toLowerCase(Locale.US);
        for (String pat : PROTECTED_CONTAINS_PATTERNS) {
            if (lower.contains(pat)) return true;
        }
        return false;
    }

    static boolean isProtectedPackage(String pkg, TvProfile profile) {
        if (isProtectedPackage(pkg)) return true;
        String p = pkg.trim();
        boolean isStock = isStockLauncherPackage(p);
        boolean roxInstalled = profile != null && profile.hasInstalled(LAUNCHER_PKG);
        if (isStock && !roxInstalled) {
            return true;
        }
        if (profile != null && !profile.homePkg.isEmpty() && p.equals(profile.homePkg)) {
            // Only allow flagging the active home package if it is a known stock launcher
            // AND Rox TV Launcher is confirmed installed (and it will be medium-risk, opt-in).
            return !(isStock && roxInstalled);
        }
        return false;
    }

    static boolean isAllowedDnsHost(String host) {
        if (host == null) return false;
        return ALLOWED_DNS_HOSTS.contains(host.trim().toLowerCase(Locale.US));
    }

    static TvPersonalizePlan validateAndSanitize(JSONObject raw, TvProfile profile, TvAiPlanner.UserPrefs prefs) {
        String source = raw != null && raw.has("source")
                ? raw.optString("source", "ai")
                : "ai";
        return validateAndSanitize(raw, profile, prefs, source);
    }

    static TvPersonalizePlan validateAndSanitize(JSONObject raw, TvProfile profile,
                                                 TvAiPlanner.UserPrefs prefs, String source) {
        List<String> notes = new ArrayList<>();
        if (raw == null) {
            addNote(notes, "Empty AI payload; applied safe defaults.");
            raw = new JSONObject();
        }

        // Preserve any prior rejected notes from round-tripped plans (sanitized)
        JSONArray prevNotes = optArray(raw, "rejected_notes", "rejectedNotes");
        if (prevNotes != null) {
            for (int i = 0; i < prevNotes.length(); i++) {
                addNote(notes, sanitizePlainText(prevNotes.optString(i, ""), 160));
            }
        }

        // Reject / ignore unknown keys (e.g. shell/cmd/commands/exec/raw_adb)
        Iterator<String> keys = raw.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!KNOWN_RAW_KEYS.contains(k)) {
                addNote(notes, "Ignored unsupported field: " + sanitizePlainText(k, 32));
            }
        }

        String rawSummary = raw.optString("summary", "");
        String summary = sanitizeSummary(rawSummary);

        String defaultGreeting = prefs != null ? prefs.greetingName : "";
        String rawGreeting = hasAny(raw, "greeting_name", "greetingName")
                ? optStr(raw, "greeting_name", "greetingName", defaultGreeting)
                : defaultGreeting;
        String greeting = sanitizeGreeting(rawGreeting, notes);

        int defaultCols = prefs != null ? prefs.columns : 4;
        int rawCols = optInt(raw, "columns", "columns", defaultCols);
        int columns = clampInt(rawCols, MIN_COLUMNS, MAX_COLUMNS);
        if (rawCols != columns) {
            addNote(notes, "Clamped columns from " + rawCols + " to " + columns);
        }

        int rawDockCols = optInt(raw, "dock_columns", "dockColumns", Math.max(MIN_DOCK_COLUMNS, columns));
        int dockColumns = clampInt(rawDockCols, MIN_DOCK_COLUMNS, MAX_DOCK_COLUMNS);
        if (rawDockCols != dockColumns) {
            addNote(notes, "Clamped dock_columns from " + rawDockCols + " to " + dockColumns);
        }

        boolean showRecent = hasAny(raw, "show_recently_watched", "showRecentlyWatched")
                ? optBool(raw, "show_recently_watched", "showRecentlyWatched", true)
                : (prefs == null || prefs.showRecentlyWatched);

        boolean useWallpaper = hasAny(raw, "use_wallpaper", "useWallpaper")
                ? optBool(raw, "use_wallpaper", "useWallpaper", true)
                : (prefs == null || prefs.useWallpaper);

        int defaultWpSec = prefs != null ? prefs.wallpaperSeconds : 30;
        int rawWpSec = hasAny(raw, "wallpaper_seconds", "wallpaperSeconds")
                ? optInt(raw, "wallpaper_seconds", "wallpaperSeconds", defaultWpSec)
                : defaultWpSec;
        int wallpaperSeconds = clampInt(rawWpSec, MIN_WALLPAPER_SECONDS, MAX_WALLPAPER_SECONDS);
        if (rawWpSec != wallpaperSeconds) {
            addNote(notes, "Clamped wallpaper_seconds from " + rawWpSec + " to " + wallpaperSeconds);
        }

        float rawAnim = hasAny(raw, "anim_scale", "animScale")
                ? optFloat(raw, "anim_scale", "animScale", 1.0f)
                : (profile != null && profile.isLowRam() ? 0.5f : 1.0f);
        float animScale = snapAnimScale(rawAnim);
        if (Float.isNaN(rawAnim) || Float.isInfinite(rawAnim) || Math.abs(rawAnim - animScale) > 0.001f) {
            addNote(notes, "Snapped anim_scale to " + animScale);
        }

        boolean trimCaches = hasAny(raw, "trim_caches", "trimCaches")
                ? optBool(raw, "trim_caches", "trimCaches", false)
                : (profile != null && profile.isLowRam());

        String defaultLang = prefs != null ? prefs.voiceLang : "en";
        String rawLang = hasAny(raw, "voice_lang", "voiceLang")
                ? optStr(raw, "voice_lang", "voiceLang", defaultLang)
                : defaultLang;
        String voiceLang = normalizeVoiceLang(rawLang);
        if (rawLang != null && !rawLang.trim().isEmpty() && !voiceLang.equals(rawLang.trim().toLowerCase(Locale.US))) {
            addNote(notes, "Reset unsupported voice_lang to " + voiceLang);
        }

        // Dock packages: valid regex, deduped, max 12, must exist & be enabled in profile if supplied
        Set<String> dockSet = new LinkedHashSet<>();
        JSONArray dockArr = optArray(raw, "dock_packages", "dockPackages");
        if (dockArr != null) {
            for (int i = 0; i < dockArr.length(); i++) {
                String pkg = dockArr.optString(i, "").trim();
                if (pkg.isEmpty()) continue;
                if (!isValidPackageName(pkg)) {
                    addNote(notes, "Rejected invalid dock package: " + sanitizePlainText(pkg, 48));
                    continue;
                }
                if (LAUNCHER_PKG.equals(pkg)) {
                    addNote(notes, "Excluded Rox TV Launcher from its own dock");
                    continue;
                }
                if (profile != null && !profile.hasEnabledApp(pkg)) {
                    addNote(notes, "Skipped unavailable dock package: " + pkg);
                    continue;
                }
                if (dockSet.size() >= MAX_DOCK_PACKAGES) {
                    addNote(notes, "Capped dock_packages at " + MAX_DOCK_PACKAGES);
                    break;
                }
                dockSet.add(pkg);
            }
        }
        List<String> dockPackages = new ArrayList<>(dockSet);

        // Hidden packages: valid regex, deduped, max 64, excludes dock apps & Rox TV Launcher
        Set<String> hiddenSet = new LinkedHashSet<>();
        JSONArray hiddenArr = optArray(raw, "hidden_packages", "hiddenPackages");
        if (hiddenArr != null) {
            for (int i = 0; i < hiddenArr.length(); i++) {
                String pkg = hiddenArr.optString(i, "").trim();
                if (pkg.isEmpty()) continue;
                if (!isValidPackageName(pkg)) {
                    addNote(notes, "Rejected invalid hidden package: " + sanitizePlainText(pkg, 48));
                    continue;
                }
                if (LAUNCHER_PKG.equals(pkg)) {
                    addNote(notes, "Refused to hide Rox TV Launcher");
                    continue;
                }
                if (dockSet.contains(pkg)) {
                    continue;
                }
                if (profile != null && !profile.hasInstalled(pkg)) {
                    addNote(notes, "Skipped uninstalled hidden package: " + pkg);
                    continue;
                }
                if (hiddenSet.size() >= MAX_HIDDEN_PACKAGES) {
                    addNote(notes, "Capped hidden_packages at " + MAX_HIDDEN_PACKAGES);
                    break;
                }
                hiddenSet.add(pkg);
            }
        }
        List<String> hiddenPackages = new ArrayList<>(hiddenSet);

        // Private DNS: strict allowlist ONLY
        boolean rawEnableDns = hasAny(raw, "enable_ad_block_dns", "enableAdBlockDns")
                ? optBool(raw, "enable_ad_block_dns", "enableAdBlockDns", prefs != null && prefs.adBlockDns)
                : (prefs != null && prefs.adBlockDns);
        String rawDnsHost = hasAny(raw, "private_dns_host", "privateDnsHost")
                ? optStr(raw, "private_dns_host", "privateDnsHost", "")
                : (rawEnableDns ? DNS_ADGUARD : "");
        String cleanDnsHost = normalizeDns(rawDnsHost);
        boolean enableDns = rawEnableDns;
        String finalDnsHost = "";

        if (prefs != null && !prefs.adBlockDns) {
            if (rawEnableDns || !cleanDnsHost.isEmpty()) {
                addNote(notes, "Kept Private DNS off per user preference");
            }
            enableDns = false;
            finalDnsHost = "";
        } else if (!cleanDnsHost.isEmpty() && !ALLOWED_DNS_HOSTS.contains(cleanDnsHost)) {
            addNote(notes, "Rejected disallowed DNS host: " + sanitizePlainText(cleanDnsHost, 48));
            enableDns = false;
            finalDnsHost = "";
        } else if (enableDns) {
            finalDnsHost = cleanDnsHost.isEmpty() ? DNS_ADGUARD : cleanDnsHost;
        } else {
            finalDnsHost = "";
        }

        // Quick HDMI input: must come from profile.hdmiInputs when profile has inputs
        String defaultHdmiIn = prefs != null ? prefs.quickHdmiInput : "";
        String rawHdmiIn = hasAny(raw, "quick_hdmi_input", "quickHdmiInput")
                ? optStr(raw, "quick_hdmi_input", "quickHdmiInput", defaultHdmiIn)
                : defaultHdmiIn;
        String quickHdmiInput = "";
        if (rawHdmiIn != null && !rawHdmiIn.trim().isEmpty()) {
            String cand = rawHdmiIn.trim();
            if (profile != null && !profile.hdmiInputs.isEmpty()) {
                if (profile.hdmiInputs.contains(cand)) {
                    quickHdmiInput = cand;
                } else {
                    addNote(notes, "Rejected unknown HDMI input: " + sanitizePlainText(cand, 32));
                }
            } else if (SAFE_HDMI_LABEL_PATTERN.matcher(cand).matches()) {
                quickHdmiInput = cand;
            } else {
                addNote(notes, "Rejected invalid HDMI input: " + sanitizePlainText(cand, 32));
            }
        }

        String defaultHdmiName = prefs != null ? prefs.quickHdmiName : "";
        String rawHdmiName = hasAny(raw, "quick_hdmi_name", "quickHdmiName")
                ? optStr(raw, "quick_hdmi_name", "quickHdmiName", defaultHdmiName)
                : defaultHdmiName;
        String quickHdmiName = sanitizeHdmiName(rawHdmiName);

        // Disable candidates: strictly opt-in (prefs.optimizeDebloat when prefs supplied),
        // valid pkg regex, installed & enabled, NEVER protected!
        List<DisableCandidate> candidates = new ArrayList<>();
        Set<String> seenCand = new HashSet<>();
        JSONArray candArr = optArray(raw, "disable_candidates", "disableCandidates");
        boolean allowDebloat = (prefs == null) || prefs.optimizeDebloat;
        if (candArr != null && candArr.length() > 0) {
            if (!allowDebloat) {
                addNote(notes, "Ignored disable candidates (debloat optimization is off)");
            } else {
                for (int i = 0; i < candArr.length(); i++) {
                    Object entry = candArr.opt(i);
                    String pkg = "";
                    String label = "";
                    String reason = "Optional bloat/helper app";
                    boolean enabled = false;
                    String risk = "medium";
                    if (entry instanceof JSONObject) {
                        JSONObject o = (JSONObject) entry;
                        pkg = o.optString("pkg", "").trim();
                        label = o.optString("label", "");
                        reason = o.optString("reason", reason);
                        enabled = o.optBoolean("enabled", false);
                        risk = o.optString("risk", "medium");
                    } else if (entry instanceof String) {
                        pkg = ((String) entry).trim();
                        reason = "Suggested by planner";
                        risk = "medium";
                        enabled = false;
                    }
                    if (pkg.isEmpty() || seenCand.contains(pkg)) continue;
                    if (!isValidPackageName(pkg)) {
                        addNote(notes, "Rejected invalid disable package: " + sanitizePlainText(pkg, 48));
                        continue;
                    }
                    if (isProtectedPackage(pkg, profile)) {
                        addNote(notes, "Blocked protected package from disable list: " + pkg);
                        continue;
                    }
                    if (profile != null && !profile.hasEnabledApp(pkg)) {
                        addNote(notes, "Skipped unavailable disable candidate: " + pkg);
                        continue;
                    }
                    if (dockSet.contains(pkg)) {
                        addNote(notes, "Kept docked app out of disable list: " + pkg);
                        continue;
                    }
                    if (candidates.size() >= MAX_DISABLE_CANDIDATES) {
                        addNote(notes, "Capped disable_candidates at " + MAX_DISABLE_CANDIDATES);
                        break;
                    }
                    boolean isStock = isStockLauncherPackage(pkg);
                    if (isStock) {
                        risk = "medium";
                        if (enabled) {
                            addNote(notes, "Stock launcher requires manual toggle before disabling: " + pkg);
                        }
                        enabled = false; // NEVER auto-disable stock launcher!
                    }
                    String finalLabel = (label == null || label.trim().isEmpty())
                            ? (profile != null ? profile.appLabel(pkg) : pkg)
                            : label;
                    seenCand.add(pkg);
                    candidates.add(new DisableCandidate(pkg, finalLabel, reason, enabled, risk));
                }
            }
        }

        boolean defaultLowStorage = isLowStorageForKodi(profile);
        boolean installMrowser = hasAny(raw, "install_mrowser", "installMrowser")
                ? optBool(raw, "install_mrowser", "installMrowser", true)
                : true;
        boolean installKodi = hasAny(raw, "install_kodi", "installKodi")
                ? optBool(raw, "install_kodi", "installKodi", !defaultLowStorage)
                : !defaultLowStorage;

        return new TvPersonalizePlan(
                source, summary, greeting,
                columns, dockColumns,
                dockPackages, hiddenPackages,
                showRecent, useWallpaper, wallpaperSeconds,
                animScale, trimCaches,
                enableDns, finalDnsHost,
                quickHdmiInput, quickHdmiName,
                voiceLang, installMrowser, installKodi,
                candidates, notes
        );
    }

    /** Exact tv-launcher RuntimeConfig JSON schema. */
    JSONObject toLauncherConfigJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("version", 1);
            obj.put("greeting_name", greetingName);
            obj.put("columns", columns);
            obj.put("dock_columns", dockColumns);
            JSONArray dockArr = new JSONArray();
            for (String p : dockPackages) dockArr.put(p);
            obj.put("dock_packages", dockArr);
            JSONArray hidArr = new JSONArray();
            for (String p : hiddenPackages) hidArr.put(p);
            obj.put("hidden_packages", hidArr);
            obj.put("show_recently_watched", showRecentlyWatched);
            obj.put("use_wallpaper", useWallpaper);
            obj.put("wallpaper_seconds", wallpaperSeconds);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("version", 1);
            obj.put("source", source);
            obj.put("summary", summary);
            obj.put("greeting_name", greetingName);
            obj.put("columns", columns);
            obj.put("dock_columns", dockColumns);
            JSONArray dockArr = new JSONArray();
            for (String p : dockPackages) dockArr.put(p);
            obj.put("dock_packages", dockArr);
            JSONArray hidArr = new JSONArray();
            for (String p : hiddenPackages) hidArr.put(p);
            obj.put("hidden_packages", hidArr);
            obj.put("show_recently_watched", showRecentlyWatched);
            obj.put("use_wallpaper", useWallpaper);
            obj.put("wallpaper_seconds", wallpaperSeconds);
            obj.put("anim_scale", animScale);
            obj.put("trim_caches", trimCaches);
            obj.put("enable_ad_block_dns", enableAdBlockDns);
            obj.put("private_dns_host", privateDnsHost);
            obj.put("quick_hdmi_input", quickHdmiInput);
            obj.put("quick_hdmi_name", quickHdmiName);
            obj.put("voice_lang", voiceLang);
            obj.put("install_mrowser", installMrowser);
            obj.put("install_kodi", installKodi);
            JSONArray candArr = new JSONArray();
            for (DisableCandidate c : disableCandidates) candArr.put(c.toJson());
            obj.put("disable_candidates", candArr);
            JSONArray noteArr = new JSONArray();
            for (String n : rejectedNotes) noteArr.put(n);
            obj.put("rejected_notes", noteArr);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    static TvPersonalizePlan fromJson(JSONObject obj) {
        if (obj == null) return null;
        return validateAndSanitize(obj, null, null, obj.optString("source", "heuristic"));
    }

    // ------------------------------------------------------------ Sanitizers

    static boolean isLowStorageForKodi(TvProfile profile) {
        return profile != null && profile.storageFreeMb > 0 && profile.storageFreeMb < MIN_KODI_STORAGE_FREE_MB;
    }

    static boolean isLowStorageForKodi(int storageFreeMb) {
        return storageFreeMb > 0 && storageFreeMb < MIN_KODI_STORAGE_FREE_MB;
    }

    static boolean isOptionalInstallPackage(String pkg) {
        return pkg != null && OPTIONAL_APP_PACKAGES.contains(pkg.trim());
    }

    static float snapAnimScale(float val) {
        if (Float.isNaN(val) || Float.isInfinite(val)) return 1.0f;
        if (val <= 0.25f) return 0.0f;
        if (val <= 0.75f) return 0.5f;
        return 1.0f;
    }

    static int clampInt(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    static String sanitizeGreeting(String raw) {
        return sanitizeGreeting(raw, null);
    }

    private static String sanitizeGreeting(String raw, List<String> notes) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean stripped = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == ' ' || ch == '-') {
                sb.append(ch);
            } else {
                stripped = true;
            }
        }
        String collapsed = sb.toString().replaceAll("\\s+", " ").trim();
        boolean truncated = collapsed.length() > MAX_GREETING_LEN;
        if (truncated) collapsed = collapsed.substring(0, MAX_GREETING_LEN).trim();
        if (notes != null && (stripped || truncated)) {
            addNote(notes, "Sanitized greeting_name");
        }
        return collapsed;
    }

    static String sanitizeSummary(String raw) {
        return sanitizePlainText(raw, MAX_SUMMARY_LEN);
    }

    static String sanitizeHdmiName(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == ' ' || ch == '-') {
                sb.append(ch);
            }
        }
        String s = sb.toString().replaceAll("\\s+", " ").trim();
        return s.length() > MAX_HDMI_NAME_LEN ? s.substring(0, MAX_HDMI_NAME_LEN).trim() : s;
    }

    static String sanitizePlainText(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                sb.append(' ');
            } else {
                sb.append(ch);
            }
        }
        String s = sb.toString().replaceAll("\\s+", " ").trim();
        return s.length() > maxLen ? s.substring(0, maxLen).trim() : s;
    }

    private static String sanitizeSource(String raw) {
        String s = sanitizePlainText(raw, 40).toLowerCase(Locale.US);
        if (s.startsWith("ai:")) {
            String tag = s.substring(3).replaceAll("[^a-z0-9_\\-]", "");
            return tag.isEmpty() ? "ai" : "ai:" + tag;
        }
        if ("ai".equals(s)) return "ai";
        return "heuristic";
    }

    private static String normalizeDns(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.US);
    }

    static String normalizeVoiceLang(String raw) {
        if (raw == null) return "en";
        String l = raw.trim().toLowerCase(Locale.US);
        return ALLOWED_VOICE_LANGS.contains(l) ? l : "en";
    }

    private static void addNote(List<String> notes, String note) {
        if (notes == null || note == null || note.isEmpty()) return;
        if (notes.size() < MAX_NOTES && !notes.contains(note)) {
            notes.add(note);
        }
    }

    private static boolean hasAny(JSONObject obj, String k1, String k2) {
        return obj.has(k1) || obj.has(k2);
    }

    private static JSONArray optArray(JSONObject obj, String k1, String k2) {
        JSONArray a = obj.optJSONArray(k1);
        return a != null ? a : obj.optJSONArray(k2);
    }

    private static int optInt(JSONObject obj, String k1, String k2, int def) {
        if (obj.has(k1)) return obj.optInt(k1, def);
        if (obj.has(k2)) return obj.optInt(k2, def);
        return def;
    }

    private static boolean optBool(JSONObject obj, String k1, String k2, boolean def) {
        if (obj.has(k1)) return obj.optBoolean(k1, def);
        if (obj.has(k2)) return obj.optBoolean(k2, def);
        return def;
    }

    private static String optStr(JSONObject obj, String k1, String k2, String def) {
        if (obj.has(k1)) return obj.optString(k1, def);
        if (obj.has(k2)) return obj.optString(k2, def);
        return def;
    }

    private static float optFloat(JSONObject obj, String k1, String k2, float def) {
        double v = def;
        if (obj.has(k1)) v = obj.optDouble(k1, def);
        else if (obj.has(k2)) v = obj.optDouble(k2, def);
        if (Double.isNaN(v) || Double.isInfinite(v)) return def;
        return (float) v;
    }
}
