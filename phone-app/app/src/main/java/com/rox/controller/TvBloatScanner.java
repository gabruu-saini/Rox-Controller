package com.rox.controller;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java AI-assisted TV bloatware scanner with 4-layer defense-in-depth protection:
 * 1) Pre-prompt filter: protected packages are never sent to AI for classification.
 * 2) Post-AI clamp: any protected/unknown package returned by AI is clamped to LOCKED / dropped.
 * 3) UI invariant: locked items always stay selected=false and render a non-toggleable LOCKED badge.
 * 4) Pre-shell guard: buildDisableCommands re-checks verified complete HOME inventory via
 *    {@link TvProvisioner#mayDisable}, !isProtectedPackage, and isSafeShellCommand.
 *
 * Every candidate defaults to selected=false (nothing is ever disabled without explicit user action).
 */
final class TvBloatScanner {

    enum Category {
        SAFE_TO_DISABLE,
        CAUTION,
        KEEP,
        LOCKED
    }

    static final int MAX_PROMPT_CANDIDATES = 80;
    private static final int SCAN_MAX_TOKENS = 1200;

    static final class ScanItem {
        final String pkg;
        final String label;
        final String reason;
        final Category category;
        final boolean isSystem;
        final boolean isEnabled;
        final boolean locked;
        final boolean fromAi;
        boolean selected;

        ScanItem(String pkg, String label, String reason, Category category,
                 boolean isSystem, boolean isEnabled, boolean locked, boolean fromAi) {
            this.pkg = pkg == null ? "" : pkg.trim();
            this.label = (label == null || label.trim().isEmpty()) ? this.pkg : sanitizeReason(label, 60);
            this.reason = sanitizeReason(reason, TvPersonalizePlan.MAX_REASON_LEN);
            boolean forceLocked = locked || category == Category.LOCKED;
            this.locked = forceLocked;
            this.category = forceLocked ? Category.LOCKED : (category == null ? Category.KEEP : category);
            this.isSystem = isSystem;
            this.isEnabled = isEnabled;
            this.fromAi = fromAi;
            // Default EVERY item to OFF (never auto-select anything for disable).
            this.selected = false;
        }

        void setSelected(boolean wantSelected) {
            if (locked || !isEnabled || category == Category.KEEP) {
                this.selected = false;
                return;
            }
            this.selected = wantSelected;
        }
    }

    static final class ScanReport {
        final List<ScanItem> items;
        final String sourceLabel;
        final boolean usedAi;
        final String note;

        ScanReport(List<ScanItem> items, String sourceLabel, boolean usedAi, String note) {
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.sourceLabel = sourceLabel == null ? "" : sourceLabel;
            this.usedAi = usedAi;
            this.note = note == null ? "" : note;
        }
    }

    static final class ApplyResult {
        final List<String> disabledPackages;
        final List<String> failedPackages;
        final String error;

        ApplyResult(List<String> disabledPackages, List<String> failedPackages, String error) {
            this.disabledPackages = Collections.unmodifiableList(new ArrayList<>(disabledPackages));
            this.failedPackages = Collections.unmodifiableList(new ArrayList<>(failedPackages));
            this.error = error == null ? "" : error;
        }
    }

    private TvBloatScanner() {}

    /** Layer 1: Pre-prompt filter — returns ONLY enabled, non-protected system packages. */
    static List<TvProfile.AppItem> filterCandidatesForPrompt(List<TvProfile.AppItem> apps, TvProfile profile) {
        List<TvProfile.AppItem> out = new ArrayList<>();
        if (apps == null) return out;
        for (TvProfile.AppItem app : apps) {
            if (app == null || !app.isSystem || !app.isEnabled) continue;
            if (!TvPersonalizePlan.isValidPackageName(app.pkg)) continue;
            if (TvPersonalizePlan.isProtectedPackage(app.pkg, profile)) continue;
            out.add(app);
            if (out.size() >= MAX_PROMPT_CANDIDATES) break;
        }
        return out;
    }

    static ScanReport scan(List<TvProfile.AppItem> allApps, TvProfile profile,
                           AiAssistant.Config aiCfg, TvAiPlanner.JsonCaller caller) {
        List<TvProfile.AppItem> safeApps = allApps == null ? Collections.emptyList() : allApps;
        List<TvProfile.AppItem> candidates = filterCandidatesForPrompt(safeApps, profile);
        Set<String> allowedPkgs = new LinkedHashSet<>();
        Map<String, TvProfile.AppItem> byPkg = new LinkedHashMap<>();
        for (TvProfile.AppItem app : candidates) {
            allowedPkgs.add(app.pkg);
            byPkg.put(app.pkg, app);
        }

        Map<String, ScanItem> classified = null;
        String sourceLabel = "Offline Heuristic";
        boolean usedAi = false;
        String note = "";

        if (aiCfg != null && aiCfg.isReady() && !candidates.isEmpty()) {
            TvAiPlanner.JsonCaller safeCaller = caller != null ? caller : AiAssistant::callJsonPrompt;
            String sysPrompt = buildSystemPrompt();
            String usrPrompt = buildUserPrompt(profile, candidates);
            AiAssistant.RawResult res = safeCaller.call(aiCfg, sysPrompt, usrPrompt, false, SCAN_MAX_TOKENS);
            if (res != null && res.ok && !res.text.trim().isEmpty()) {
                String jsonStr = AiAssistant.extractJsonObject(res.text);
                if (jsonStr != null) {
                    classified = parseAiClassification(jsonStr, allowedPkgs, byPkg, profile);
                    if (classified != null && !classified.isEmpty()) {
                        usedAi = true;
                        sourceLabel = "AI Classified · " + AiAssistant.metaFor(aiCfg.provider).shortLabel;
                    } else {
                        note = "AI returned invalid classifications — used offline heuristic.";
                    }
                } else {
                    note = "AI reply was not valid JSON — used offline heuristic.";
                }
            } else {
                String err = (res != null && res.error != null && !res.error.isEmpty()) ? res.error : "unavailable";
                note = "AI unavailable (" + sanitizeReason(err, 40) + ") — used offline heuristic.";
            }
        } else if (aiCfg == null || !aiCfg.isReady()) {
            note = "No AI key configured — using built-in offline bloatware rules.";
        }

        List<ScanItem> result = new ArrayList<>();
        for (TvProfile.AppItem app : safeApps) {
            if (app == null || !app.isSystem || !TvPersonalizePlan.isValidPackageName(app.pkg)) continue;
            if (TvPersonalizePlan.isProtectedPackage(app.pkg, profile)) {
                result.add(new ScanItem(
                        app.pkg, app.label, "Protected system package (required by TV)",
                        Category.LOCKED, true, app.isEnabled, true, false));
                continue;
            }
            if (!app.isEnabled) {
                continue;
            }
            ScanItem aiItem = classified != null ? classified.get(app.pkg) : null;
            if (aiItem != null) {
                result.add(aiItem);
            } else {
                result.add(offlineClassify(app));
            }
        }

        sortItems(result);
        return new ScanReport(result, sourceLabel, usedAi, note);
    }

    /**
     * Layer 2: Post-AI parser & clamp. Rejects shell-like strings, unknown packages, and clamps
     * any protected package strictly to LOCKED with selected=false.
     */
    static Map<String, ScanItem> parseAiClassification(String jsonText,
                                                       Set<String> allowedCandidatePkgs,
                                                       Map<String, TvProfile.AppItem> appMeta,
                                                       TvProfile profile) {
        if (jsonText == null || jsonText.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(jsonText.trim());
            JSONArray arr = root.optJSONArray("items");
            if (arr == null) return null;
            Map<String, ScanItem> out = new LinkedHashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String pkg = o.optString("pkg", "").trim();
                if (!TvPersonalizePlan.isValidPackageName(pkg)) continue;

                TvProfile.AppItem meta = appMeta != null ? appMeta.get(pkg) : null;
                String label = meta != null ? meta.label : pkg;
                if (TvPersonalizePlan.isProtectedPackage(pkg, profile)) {
                    // Never allow AI to mark a protected package toggleable.
                    out.put(pkg, new ScanItem(
                            pkg, label, "Protected system package (locked by safety rules)",
                            Category.LOCKED, true, true, true, true));
                    continue;
                }
                if (allowedCandidatePkgs != null && !allowedCandidatePkgs.contains(pkg)) {
                    continue;
                }
                String rawCat = o.optString("category", "keep").trim().toLowerCase(Locale.US);
                Category cat;
                if ("safe_to_disable".equals(rawCat)) cat = Category.SAFE_TO_DISABLE;
                else if ("caution".equals(rawCat)) cat = Category.CAUTION;
                else cat = Category.KEEP;

                String reason = o.optString("reason", "");
                if (looksUnsafeShellText(reason)) {
                    reason = "Flagged by AI (sanitized)";
                }
                if (reason.trim().isEmpty()) {
                    reason = defaultReasonFor(cat);
                }
                out.put(pkg, new ScanItem(pkg, label, reason, cat, true, true, false, true));
            }
            return out;
        } catch (JSONException e) {
            return null;
        }
    }

    static ScanItem offlineClassify(TvProfile.AppItem app) {
        String[] known = TvAiPlanner.lookupKnownBloat(app.pkg);
        if (known != null) {
            Category cat = "medium".equalsIgnoreCase(known[0]) ? Category.CAUTION : Category.SAFE_TO_DISABLE;
            return new ScanItem(app.pkg, app.label, known[1], cat, true, app.isEnabled, false, false);
        }
        return new ScanItem(app.pkg, app.label, "Not in known bloatware list — keep unless sure",
                Category.KEEP, true, app.isEnabled, false, false);
    }

    /**
     * Layer 4: Pre-shell guard. Fails closed without a verified complete HOME inventory.
     * Prefer {@link #buildDisableCommands(List, TvProfile, TvProvisioner.HomeState)}.
     */
    static List<String> buildDisableCommands(List<ScanItem> items, TvProfile profile) {
        return buildDisableCommands(items, profile, null);
    }

    /**
     * Layer 4: Pre-shell guard. Only emits {@code pm disable-user --user 0 <pkg>} for explicitly
     * selected, non-locked, non-protected, valid non-HOME package names passing
     * {@link TvProvisioner#mayDisable} and {@link TvBackupStore#isSafeShellCommand}.
     */
    static List<String> buildDisableCommands(List<ScanItem> items, TvProfile profile,
                                             TvProvisioner.HomeState homes) {
        List<String> cmds = new ArrayList<>();
        if (items == null || homes == null || !homes.isValidForDisable()) return cmds;
        Set<String> seen = new LinkedHashSet<>();
        for (ScanItem item : items) {
            if (item == null || !item.selected || item.locked || item.category == Category.LOCKED) continue;
            if (item.category == Category.KEEP) continue;
            String pkg = item.pkg == null ? "" : item.pkg.trim();
            if (!TvPersonalizePlan.isValidPackageName(pkg) || seen.contains(pkg)) continue;
            if (!TvProvisioner.mayDisable(pkg, homes, profile)) continue;
            String cmd = "pm disable-user --user 0 " + pkg;
            if (!TvBackupStore.isSafeShellCommand(cmd)) continue;
            seen.add(pkg);
            cmds.add(cmd);
        }
        return cmds;
    }

    static List<String> selectedPackages(List<ScanItem> items, TvProfile profile) {
        List<String> out = new ArrayList<>();
        if (items == null) return out;
        for (ScanItem item : items) {
            if (item == null || !item.selected || item.locked || item.category == Category.KEEP) continue;
            if (!TvPersonalizePlan.isValidPackageName(item.pkg)) continue;
            if (TvPersonalizePlan.isProtectedPackage(item.pkg, profile)) continue;
            if (!out.contains(item.pkg)) out.add(item.pkg);
        }
        return out;
    }

    private static AdbTransport openAdb(Context appCtx, SharedPreferences prefs, String host, int port) {
        String tlsHost = prefs == null ? "" : prefs.getString("adb_tls_host", "");
        boolean useTls = port != AdbTransport.DEFAULT_PORT && host != null && host.equals(tlsHost);
        return useTls
                ? AdbTransport.createTls(appCtx, host, port)
                : AdbTransport.createDefault(appCtx, host, port);
    }

    static ScanReport scanOverAdb(Context ctx, SharedPreferences prefs, String host, int port,
                                  AiAssistant.Config aiCfg) throws Exception {
        Context appCtx = ctx.getApplicationContext();
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(host, port);
        if (ep.host.isEmpty()) throw new IllegalStateException("No TV IP address configured.");
        AdbTransport adb = openAdb(appCtx, prefs, ep.host, ep.port);
        try {
            adb.connect(5000, 15000);
            TvProvisioner prov = new TvProvisioner(appCtx);
            TvProvisioner.TvSnapshot snap = prov.inspectTv(adb, null);
            TvProfile profile = TvSetupController.toProfile(ep.host, snap);
            return scan(profile.apps, profile, aiCfg, AiAssistant::callJsonPrompt);
        } finally {
            try { adb.close(); } catch (Exception ignored) {}
        }
    }

    static ApplyResult applyOverAdb(Context ctx, SharedPreferences prefs, String host, int port,
                                    List<ScanItem> items, TvProfile profile) {
        Context appCtx = ctx.getApplicationContext();
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(host, port);
        if (ep.host.isEmpty()) {
            return new ApplyResult(Collections.emptyList(), Collections.emptyList(), "No TV IP address configured.");
        }
        List<String> selected = selectedPackages(items, profile);
        if (selected.isEmpty()) {
            return new ApplyResult(Collections.emptyList(), Collections.emptyList(), "No packages selected.");
        }
        AdbTransport adb = openAdb(appCtx, prefs, ep.host, ep.port);
        List<String> disabled = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        try {
            adb.connect(5000, 15000);
            TvProvisioner.HomeState homes = new TvProvisioner(appCtx).readHomeState(adb);
            if (homes == null || !homes.isValidForDisable()) {
                return new ApplyResult(
                        Collections.emptyList(),
                        selected,
                        "Could not verify TV HOME launcher inventory — no packages were disabled.");
            }
            List<String> cmds = buildDisableCommands(items, profile, homes);
            Set<String> permitted = new LinkedHashSet<>();
            for (String cmd : cmds) {
                if (!TvBackupStore.isSafeShellCommand(cmd) || !cmd.startsWith("pm disable-user --user 0 ")) continue;
                String pkg = cmd.substring("pm disable-user --user 0 ".length()).trim();
                if (!TvProvisioner.mayDisable(pkg, homes, profile)) {
                    failed.add(pkg);
                    continue;
                }
                permitted.add(pkg);
                try {
                    AdbTransport.ShellResult r = adb.shell(cmd);
                    if (r != null && r.isOk()) {
                        disabled.add(pkg);
                    } else {
                        failed.add(pkg);
                    }
                } catch (Exception e) {
                    failed.add(pkg);
                }
            }
            for (String pkg : selected) {
                if (!permitted.contains(pkg) && !failed.contains(pkg)) {
                    failed.add(pkg);
                }
            }
            if (!disabled.isEmpty()) {
                TvBackupStore.mergeDisabledPackages(
                        appCtx, disabled, ep.host, ep.port, profile != null ? profile.model : "");
            }
            return new ApplyResult(disabled, failed, null);
        } catch (Exception e) {
            return new ApplyResult(disabled, failed,
                    e.getMessage() == null ? "Could not reach TV over ADB." : e.getMessage());
        } finally {
            try { adb.close(); } catch (Exception ignored) {}
        }
    }

    static TvProfile readProfileOverAdb(Context ctx, SharedPreferences prefs, String host, int port) throws Exception {
        Context appCtx = ctx.getApplicationContext();
        AdbTransport.Endpoint ep = AdbTransport.parseEndpoint(host, port);
        AdbTransport adb = openAdb(appCtx, prefs, ep.host, ep.port);
        try {
            adb.connect(5000, 15000);
            TvProvisioner.TvSnapshot snap = new TvProvisioner(appCtx).inspectTv(adb, null);
            return TvSetupController.toProfile(ep.host, snap);
        } finally {
            try { adb.close(); } catch (Exception ignored) {}
        }
    }

    private static String buildSystemPrompt() {
        return "You classify Android TV pre-installed system packages into reversible debloat categories. "
                + "Return ONLY valid JSON: {\"items\":[{\"pkg\":\"...\",\"category\":\"safe_to_disable|caution|keep\",\"reason\":\"short plain English\"}]}. "
                + "Rules:\n"
                + "- NEVER emit shell commands, scripts, or extra fields.\n"
                + "- Only classify packages listed in candidates.\n"
                + "- Use safe_to_disable ONLY for ads, telemetry, analytics, print services, demo modes, or unused screensavers.\n"
                + "- Use caution for duplicate app stores, OTA updaters, Play Games, or optional Google/OEM apps.\n"
                + "- Use keep when uncertain or when the app may provide core TV UX.";
    }

    private static String buildUserPrompt(TvProfile profile, List<TvProfile.AppItem> candidates) {
        JSONObject root = new JSONObject();
        try {
            if (profile != null) {
                root.put("model", profile.model);
                root.put("android_release", profile.androidRelease);
                root.put("ram_total_mb", profile.ramTotalMb);
            }
            JSONArray arr = new JSONArray();
            for (TvProfile.AppItem app : candidates) {
                arr.put(new JSONObject().put("pkg", app.pkg).put("label", app.label));
            }
            root.put("candidates", arr);
        } catch (JSONException ignored) {
        }
        return root.toString();
    }

    private static void sortItems(List<ScanItem> items) {
        Collections.sort(items, Comparator
                .comparingInt((ScanItem i) -> rank(i.category))
                .thenComparing(i -> i.label.toLowerCase(Locale.US)));
    }

    private static int rank(Category c) {
        switch (c) {
            case SAFE_TO_DISABLE: return 0;
            case CAUTION: return 1;
            case KEEP: return 2;
            case LOCKED: default: return 3;
        }
    }

    private static String defaultReasonFor(Category c) {
        switch (c) {
            case SAFE_TO_DISABLE: return "Optional background/ad component";
            case CAUTION: return "Review before disabling";
            case LOCKED: return "Protected system package";
            case KEEP: default: return "Recommended to keep";
        }
    }

    static boolean looksUnsafeShellText(String s) {
        if (s == null) return false;
        return s.contains("pm disable") || s.contains("pm uninstall") || s.contains("rm -")
                || s.contains("su ") || s.indexOf(';') >= 0 || s.indexOf('|') >= 0
                || s.indexOf('`') >= 0 || s.contains("$(") || s.contains("&&");
    }

    private static String sanitizeReason(String raw, int maxLen) {
        if (raw == null) return "";
        String clean = raw.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                .replaceAll("[\\x00-\\x1F\\x7F]", "").replaceAll("\\s+", " ").trim();
        if (clean.length() <= maxLen) return clean;
        return clean.substring(0, maxLen).trim();
    }
}
