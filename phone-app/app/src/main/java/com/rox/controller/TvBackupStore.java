package com.rox.controller;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Rollback snapshot storage, profile export/import, and strictly validated ADB shell command
 * builders for applying or undoing a {@link TvPersonalizePlan}.
 *
 * All writes use atomic temp-file write + fsync + rename inside
 * {@code context.getFilesDir()/tv_backups/}.
 */
final class TvBackupStore {

    static final String BACKUP_DIR_NAME = "tv_backups";
    static final String LATEST_ROLLBACK_FILE = "latest_rollback.json";

    private static final Set<String> ALLOWED_DNS_MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "off", "opportunistic", "hostname"
    )));

    static final class RollbackSnapshot {
        final long timestampMs;
        final String tvHost;
        final int tvPort;
        final String tvModel;
        final JSONObject previousLauncherConfig; // nullable
        final boolean hadPreviousLauncherOverride;
        final float prevAnimWindow;
        final float prevAnimTransition;
        final float prevAnimAnimator;
        final String prevDnsMode;
        final String prevDnsSpecifier;
        final List<String> disabledPackages;
        final String prevQuickHdmiInput;
        final String prevQuickHdmiName;
        final String prevHomeActivity;
        final List<String> prevHomePackages;
        final List<String> installedOptionalPackages;
        final String prevDefaultBrowser;

        RollbackSnapshot(long timestampMs, String tvHost, String tvModel,
                         JSONObject previousLauncherConfig, boolean hadPreviousLauncherOverride,
                         float prevAnimWindow, float prevAnimTransition, float prevAnimAnimator,
                         String prevDnsMode, String prevDnsSpecifier,
                         List<String> disabledPackages,
                         String prevQuickHdmiInput, String prevQuickHdmiName) {
            this(timestampMs, tvHost, AdbTransport.DEFAULT_PORT, tvModel,
                    previousLauncherConfig, hadPreviousLauncherOverride,
                    prevAnimWindow, prevAnimTransition, prevAnimAnimator,
                    prevDnsMode, prevDnsSpecifier,
                    disabledPackages, prevQuickHdmiInput, prevQuickHdmiName,
                    "", Collections.emptyList(), Collections.emptyList(), "");
        }

        RollbackSnapshot(long timestampMs, String tvHost, int tvPort, String tvModel,
                         JSONObject previousLauncherConfig, boolean hadPreviousLauncherOverride,
                         float prevAnimWindow, float prevAnimTransition, float prevAnimAnimator,
                         String prevDnsMode, String prevDnsSpecifier,
                         List<String> disabledPackages,
                         String prevQuickHdmiInput, String prevQuickHdmiName,
                         String prevHomeActivity, List<String> prevHomePackages) {
            this(timestampMs, tvHost, tvPort, tvModel,
                    previousLauncherConfig, hadPreviousLauncherOverride,
                    prevAnimWindow, prevAnimTransition, prevAnimAnimator,
                    prevDnsMode, prevDnsSpecifier,
                    disabledPackages, prevQuickHdmiInput, prevQuickHdmiName,
                    prevHomeActivity, prevHomePackages, Collections.emptyList(), "");
        }

        RollbackSnapshot(long timestampMs, String tvHost, int tvPort, String tvModel,
                         JSONObject previousLauncherConfig, boolean hadPreviousLauncherOverride,
                         float prevAnimWindow, float prevAnimTransition, float prevAnimAnimator,
                         String prevDnsMode, String prevDnsSpecifier,
                         List<String> disabledPackages,
                         String prevQuickHdmiInput, String prevQuickHdmiName,
                         String prevHomeActivity, List<String> prevHomePackages,
                         List<String> installedOptionalPackages, String prevDefaultBrowser) {
            this.timestampMs = timestampMs;
            this.tvHost = tvHost == null ? "" : tvHost.trim();
            this.tvPort = (tvPort >= 1 && tvPort <= 65535) ? tvPort : AdbTransport.DEFAULT_PORT;
            this.tvModel = tvModel == null ? "" : tvModel.trim();
            this.previousLauncherConfig = copyJson(previousLauncherConfig);
            this.hadPreviousLauncherOverride = hadPreviousLauncherOverride;
            this.prevAnimWindow = clampAnimScale(prevAnimWindow);
            this.prevAnimTransition = clampAnimScale(prevAnimTransition);
            this.prevAnimAnimator = clampAnimScale(prevAnimAnimator);
            this.prevDnsMode = prevDnsMode == null ? "" : prevDnsMode.trim().toLowerCase(Locale.US);
            this.prevDnsSpecifier = prevDnsSpecifier == null ? "" : prevDnsSpecifier.trim().toLowerCase(Locale.US);
            List<String> pkgCopy = new ArrayList<>();
            if (disabledPackages != null) {
                for (String p : disabledPackages) {
                    if (p == null) continue;
                    String clean = p.trim();
                    if (TvPersonalizePlan.isValidPackageName(clean) && !pkgCopy.contains(clean)) {
                        pkgCopy.add(clean);
                    }
                }
            }
            this.disabledPackages = Collections.unmodifiableList(pkgCopy);
            this.prevQuickHdmiInput = prevQuickHdmiInput == null ? "" : prevQuickHdmiInput.trim();
            this.prevQuickHdmiName = prevQuickHdmiName == null ? "" : prevQuickHdmiName.trim();
            String cleanHome = prevHomeActivity == null ? "" : prevHomeActivity.trim();
            this.prevHomeActivity = TvPersonalizePlan.isValidComponentName(cleanHome) ? cleanHome : "";
            List<String> homePkgCopy = new ArrayList<>();
            if (prevHomePackages != null) {
                for (String p : prevHomePackages) {
                    if (p == null) continue;
                    String clean = p.trim();
                    if (TvPersonalizePlan.isValidPackageName(clean) && !homePkgCopy.contains(clean)) {
                        homePkgCopy.add(clean);
                    }
                }
            }
            this.prevHomePackages = Collections.unmodifiableList(homePkgCopy);
            List<String> optCopy = new ArrayList<>();
            if (installedOptionalPackages != null) {
                for (String p : installedOptionalPackages) {
                    if (p == null) continue;
                    String clean = p.trim();
                    if (TvPersonalizePlan.isOptionalInstallPackage(clean) && !optCopy.contains(clean)) {
                        optCopy.add(clean);
                    }
                }
            }
            this.installedOptionalPackages = Collections.unmodifiableList(optCopy);
            String cleanBrowser = prevDefaultBrowser == null ? "" : prevDefaultBrowser.trim();
            this.prevDefaultBrowser = TvPersonalizePlan.isValidPackageName(cleanBrowser) ? cleanBrowser : "";
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("schema_version", 2);
                obj.put("timestamp_ms", timestampMs);
                obj.put("tv_host", tvHost);
                obj.put("tv_port", tvPort);
                obj.put("tv_model", tvModel);
                if (previousLauncherConfig != null) {
                    obj.put("previous_launcher_config", copyJson(previousLauncherConfig));
                } else {
                    obj.put("previous_launcher_config", JSONObject.NULL);
                }
                obj.put("had_previous_launcher_override", hadPreviousLauncherOverride);
                obj.put("prev_anim_window", prevAnimWindow);
                obj.put("prev_anim_transition", prevAnimTransition);
                obj.put("prev_anim_animator", prevAnimAnimator);
                obj.put("prev_dns_mode", prevDnsMode);
                obj.put("prev_dns_specifier", prevDnsSpecifier);
                JSONArray disArr = new JSONArray();
                for (String p : disabledPackages) disArr.put(p);
                obj.put("disabled_packages", disArr);
                obj.put("prev_quick_hdmi_input", prevQuickHdmiInput);
                obj.put("prev_quick_hdmi_name", prevQuickHdmiName);
                obj.put("prev_home_activity", prevHomeActivity);
                JSONArray hpArr = new JSONArray();
                for (String p : prevHomePackages) hpArr.put(p);
                obj.put("prev_home_packages", hpArr);
                JSONArray optArr = new JSONArray();
                for (String p : installedOptionalPackages) optArr.put(p);
                obj.put("installed_optional_packages", optArr);
                obj.put("prev_default_browser", prevDefaultBrowser);
            } catch (JSONException ignored) {
            }
            return obj;
        }

        static RollbackSnapshot fromJson(JSONObject obj) {
            if (obj == null) return null;
            JSONObject prevCfg = obj.isNull("previous_launcher_config")
                    ? null : obj.optJSONObject("previous_launcher_config");
            List<String> disabled = new ArrayList<>();
            JSONArray disArr = obj.optJSONArray("disabled_packages");
            if (disArr != null) {
                for (int i = 0; i < disArr.length(); i++) {
                    String p = disArr.optString(i, "").trim();
                    if (TvPersonalizePlan.isValidPackageName(p) && !disabled.contains(p)) {
                        disabled.add(p);
                    }
                }
            }
            List<String> homePkgs = new ArrayList<>();
            JSONArray hpArr = obj.optJSONArray("prev_home_packages");
            if (hpArr != null) {
                for (int i = 0; i < hpArr.length(); i++) {
                    String p = hpArr.optString(i, "").trim();
                    if (TvPersonalizePlan.isValidPackageName(p) && !homePkgs.contains(p)) {
                        homePkgs.add(p);
                    }
                }
            }
            List<String> optPkgs = new ArrayList<>();
            JSONArray optArr = obj.optJSONArray("installed_optional_packages");
            if (optArr != null) {
                for (int i = 0; i < optArr.length(); i++) {
                    String p = optArr.optString(i, "").trim();
                    if (TvPersonalizePlan.isOptionalInstallPackage(p) && !optPkgs.contains(p)) {
                        optPkgs.add(p);
                    }
                }
            }
            return new RollbackSnapshot(
                    obj.optLong("timestamp_ms", 0L),
                    obj.optString("tv_host", ""),
                    obj.optInt("tv_port", AdbTransport.DEFAULT_PORT),
                    obj.optString("tv_model", ""),
                    prevCfg,
                    obj.optBoolean("had_previous_launcher_override", false),
                    safeDoubleToFloat(obj.optDouble("prev_anim_window", 1.0), 1.0f),
                    safeDoubleToFloat(obj.optDouble("prev_anim_transition", 1.0), 1.0f),
                    safeDoubleToFloat(obj.optDouble("prev_anim_animator", 1.0), 1.0f),
                    obj.optString("prev_dns_mode", ""),
                    obj.optString("prev_dns_specifier", ""),
                    disabled,
                    obj.optString("prev_quick_hdmi_input", ""),
                    obj.optString("prev_quick_hdmi_name", ""),
                    obj.optString("prev_home_activity", ""),
                    homePkgs,
                    optPkgs,
                    obj.optString("prev_default_browser", "")
            );
        }
    }

    private TvBackupStore() {}

    static void saveSnapshot(Context c, RollbackSnapshot snap) throws IOException {
        if (c == null) throw new IOException("Context is null");
        if (snap == null) throw new IOException("Snapshot is null");
        File dir = ensureBackupDir(c);
        File target = new File(dir, LATEST_ROLLBACK_FILE);
        writeFileAtomic(target, snap.toJson().toString());
    }

    static RollbackSnapshot mergeDisabledPackages(Context c, List<String> newlyDisabled,
                                                  String tvHost, int tvPort, String tvModel) throws IOException {
        if (c == null) throw new IOException("Context is null");
        RollbackSnapshot existing = loadLatest(c);
        RollbackSnapshot merged = mergeDisabledPackages(
                existing, newlyDisabled, tvHost, tvPort, tvModel, System.currentTimeMillis());
        saveSnapshot(c, merged);
        return merged;
    }

    /**
     * Merges newly disabled packages into an existing RollbackSnapshot v2 without overwriting
     * prev_home_*, installed_optional_packages, prev_default_browser, anim scales, DNS, or
     * launcher configuration fields.
     */
    static RollbackSnapshot mergeDisabledPackages(RollbackSnapshot existing,
                                                  List<String> newlyDisabled,
                                                  String tvHost, int tvPort, String tvModel,
                                                  long nowMs) {
        List<String> merged = new ArrayList<>();
        if (existing != null) {
            for (String p : existing.disabledPackages) {
                if (p != null) {
                    String clean = p.trim();
                    if (TvPersonalizePlan.isValidPackageName(clean) && !merged.contains(clean)) {
                        merged.add(clean);
                    }
                }
            }
        }
        if (newlyDisabled != null) {
            for (String p : newlyDisabled) {
                if (p == null) continue;
                String clean = p.trim();
                if (TvPersonalizePlan.isValidPackageName(clean) && !merged.contains(clean)) {
                    merged.add(clean);
                }
            }
        }
        if (existing == null) {
            return new RollbackSnapshot(
                    nowMs,
                    tvHost,
                    tvPort,
                    tvModel,
                    null,
                    false,
                    1.0f, 1.0f, 1.0f,
                    "opportunistic", "",
                    merged,
                    "", "",
                    "", Collections.emptyList(),
                    Collections.emptyList(), "");
        }
        return new RollbackSnapshot(
                existing.timestampMs > 0 ? existing.timestampMs : nowMs,
                !existing.tvHost.isEmpty() ? existing.tvHost : tvHost,
                existing.tvPort > 0 ? existing.tvPort : tvPort,
                !existing.tvModel.isEmpty() ? existing.tvModel : tvModel,
                existing.previousLauncherConfig,
                existing.hadPreviousLauncherOverride,
                existing.prevAnimWindow,
                existing.prevAnimTransition,
                existing.prevAnimAnimator,
                existing.prevDnsMode,
                existing.prevDnsSpecifier,
                merged,
                existing.prevQuickHdmiInput,
                existing.prevQuickHdmiName,
                existing.prevHomeActivity,
                existing.prevHomePackages,
                existing.installedOptionalPackages,
                existing.prevDefaultBrowser);
    }

    static RollbackSnapshot loadLatest(Context c) {
        if (c == null) return null;
        try {
            File file = new File(new File(c.getFilesDir(), BACKUP_DIR_NAME), LATEST_ROLLBACK_FILE);
            if (!file.isFile() || file.length() == 0) return null;
            String raw = readUtf8(file);
            if (raw.trim().isEmpty()) return null;
            return RollbackSnapshot.fromJson(new JSONObject(raw));
        } catch (Exception ignored) {
            return null;
        }
    }

    static File saveProfileExport(Context c, String redactedJson) throws IOException {
        if (c == null) throw new IOException("Context is null");
        File dir = ensureBackupDir(c);
        long ts = System.currentTimeMillis();
        File target = new File(dir, "profile_" + ts + ".json");
        writeFileAtomic(target, redactedJson);
        return target;
    }

    static String exportProfileJson(TvProfile profile, TvPersonalizePlan plan) {
        JSONObject root = new JSONObject();
        try {
            root.put("schema_version", 1);
            root.put("exported_at_ms", System.currentTimeMillis());
            root.put("profile", profile != null ? profile.toJson() : JSONObject.NULL);
            root.put("plan", plan != null ? plan.toJson() : JSONObject.NULL);
            String safe = DiagnosticRedactor.redact(root.toString(2));
            new JSONObject(safe); // Never save a broken profile or fall back to raw data.
            return safe;
        } catch (JSONException e) {
            throw new IllegalStateException("Cannot prepare redacted profile", e);
        }
    }

    static TvPersonalizePlan importPlanJson(String json, TvProfile profile) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json.trim());
            JSONObject planObj = root.optJSONObject("plan");
            if (planObj == null && root.has("plan")) {
                return null;
            }
            if (planObj == null) {
                planObj = root;
            }
            return TvPersonalizePlan.validateAndSanitize(planObj, profile, null);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Builds strictly validated ADB shell commands to apply a personalization plan.
     * Launcher RuntimeConfig is pushed separately over HTTP/ADB file write by the caller.
     */
    static List<String> buildApplyCommands(TvPersonalizePlan plan) {
        return buildApplyCommands(plan, null, null);
    }

    static List<String> buildApplyCommands(TvPersonalizePlan plan, TvProfile profile) {
        return buildApplyCommands(plan, profile, null);
    }

    static List<String> buildApplyCommands(TvPersonalizePlan plan, TvProfile profile, TvProvisioner.HomeState homes) {
        List<String> cmds = new ArrayList<>();
        if (plan == null) return cmds;

        String scale = formatScale(TvPersonalizePlan.snapAnimScale(plan.animScale));
        addIfSafe(cmds, "settings put global window_animation_scale " + scale);
        addIfSafe(cmds, "settings put global transition_animation_scale " + scale);
        addIfSafe(cmds, "settings put global animator_duration_scale " + scale);

        if (plan.trimCaches) {
            addIfSafe(cmds, "pm trim-caches 999G");
        }

        if (plan.enableAdBlockDns) {
            String host = plan.privateDnsHost == null ? "" : plan.privateDnsHost.trim().toLowerCase(Locale.US);
            if (!host.isEmpty() && TvPersonalizePlan.isAllowedDnsHost(host)) {
                addIfSafe(cmds, "settings put global private_dns_mode hostname");
                addIfSafe(cmds, "settings put global private_dns_specifier " + host);
            }
        } else {
            addIfSafe(cmds, "settings put global private_dns_mode opportunistic");
        }

        // Disable commands require a verified complete HOME inventory (fail closed when absent or invalid).
        if (homes != null && homes.isValidForDisable()) {
            for (TvPersonalizePlan.DisableCandidate cand : plan.disableCandidates) {
                if (cand == null || !cand.enabled) continue;
                String pkg = cand.pkg == null ? "" : cand.pkg.trim();
                if (!TvProvisioner.mayDisable(pkg, homes, profile)) continue;
                addIfSafe(cmds, "pm disable-user --user 0 " + pkg);
            }
        }

        return cmds;
    }

    /**
     * Builds strictly validated ADB shell commands to restore a {@link RollbackSnapshot}.
     */
    static List<String> buildUndoCommands(RollbackSnapshot snap) {
        List<String> cmds = new ArrayList<>();
        if (snap == null) return cmds;

        addIfSafe(cmds, "settings put global window_animation_scale " + formatScale(snap.prevAnimWindow));
        addIfSafe(cmds, "settings put global transition_animation_scale " + formatScale(snap.prevAnimTransition));
        addIfSafe(cmds, "settings put global animator_duration_scale " + formatScale(snap.prevAnimAnimator));

        String mode = snap.prevDnsMode == null ? "" : snap.prevDnsMode.trim().toLowerCase(Locale.US);
        if (mode.isEmpty()) {
            mode = "opportunistic";
        }
        if (ALLOWED_DNS_MODES.contains(mode)) {
            if ("hostname".equals(mode)) {
                String spec = snap.prevDnsSpecifier == null ? "" : snap.prevDnsSpecifier.trim().toLowerCase(Locale.US);
                if (!spec.isEmpty() && TvPersonalizePlan.isAllowedDnsHost(spec)) {
                    addIfSafe(cmds, "settings put global private_dns_mode hostname");
                    addIfSafe(cmds, "settings put global private_dns_specifier " + spec);
                } else {
                    addIfSafe(cmds, "settings put global private_dns_mode opportunistic");
                    addIfSafe(cmds, "settings delete global private_dns_specifier");
                }
            } else {
                addIfSafe(cmds, "settings put global private_dns_mode " + mode);
                addIfSafe(cmds, "settings delete global private_dns_specifier");
            }
        }

        // Re-enable disabled packages AND original competing stock HOME launchers BEFORE set-home-activity.
        List<String> toEnable = new ArrayList<>();
        for (String rawPkg : snap.disabledPackages) {
            if (rawPkg == null) continue;
            String pkg = rawPkg.trim();
            if (TvPersonalizePlan.isValidPackageName(pkg) && !toEnable.contains(pkg)) {
                toEnable.add(pkg);
            }
        }
        for (String rawPkg : snap.prevHomePackages) {
            if (rawPkg == null) continue;
            String pkg = rawPkg.trim();
            if (TvPersonalizePlan.isValidPackageName(pkg)
                    && !TvPersonalizePlan.LAUNCHER_PKG.equals(pkg)
                    && !toEnable.contains(pkg)) {
                toEnable.add(pkg);
            }
        }
        if (TvPersonalizePlan.isValidComponentName(snap.prevHomeActivity)) {
            String homePkg = TvPersonalizePlan.packageFromComponent(snap.prevHomeActivity);
            if (!homePkg.isEmpty()
                    && !TvPersonalizePlan.LAUNCHER_PKG.equals(homePkg)
                    && !toEnable.contains(homePkg)) {
                toEnable.add(homePkg);
            }
        }
        for (String pkg : toEnable) {
            addIfSafe(cmds, "pm enable --user 0 " + pkg);
        }

        // Restore original default HOME activity after its package is enabled.
        if (TvPersonalizePlan.isValidComponentName(snap.prevHomeActivity)) {
            addIfSafe(cmds, "cmd package set-home-activity " + snap.prevHomeActivity);
        }

        // Restore previous default browser role before removing newly installed optional apps.
        if (TvPersonalizePlan.isValidPackageName(snap.prevDefaultBrowser)
                && !snap.installedOptionalPackages.contains(snap.prevDefaultBrowser)) {
            addIfSafe(cmds, "cmd role add-role-holder android.app.role.BROWSER " + snap.prevDefaultBrowser);
        } else if (snap.installedOptionalPackages.contains(TvPersonalizePlan.MROWSER_PKG)) {
            addIfSafe(cmds, "cmd role remove-role-holder android.app.role.BROWSER " + TvPersonalizePlan.MROWSER_PKG);
        }

        // Uninstall ONLY optional packages newly installed by Rox (strictly allowlisted).
        for (String rawPkg : snap.installedOptionalPackages) {
            if (rawPkg == null) continue;
            String pkg = rawPkg.trim();
            if (TvPersonalizePlan.isOptionalInstallPackage(pkg)) {
                addIfSafe(cmds, "pm uninstall " + pkg);
            }
        }

        return cmds;
    }

    static boolean isSafeShellCommand(String cmd) {
        if (cmd == null || cmd.isEmpty()) return false;
        for (int i = 0; i < cmd.length(); i++) {
            char ch = cmd.charAt(i);
            if (ch < 0x20 || ch == 0x7F) return false;
            if (ch == ';' || ch == '|' || ch == '&' || ch == '`' || ch == '$'
                    || ch == '(' || ch == ')' || ch == '<' || ch == '>'
                    || ch == '\\' || ch == '"' || ch == '\'' || ch == '{' || ch == '}') {
                return false;
            }
        }
        return true;
    }

    private static void addIfSafe(List<String> out, String cmd) {
        if (isSafeShellCommand(cmd)) out.add(cmd);
    }

    private static String formatScale(float val) {
        return String.format(Locale.US, "%.1f", clampAnimScale(val));
    }

    private static float clampAnimScale(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return 1.0f;
        return Math.max(0.0f, Math.min(10.0f, v));
    }

    private static float safeDoubleToFloat(double d, float def) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return def;
        return clampAnimScale((float) d);
    }

    private static JSONObject copyJson(JSONObject src) {
        if (src == null) return null;
        try {
            return new JSONObject(src.toString());
        } catch (JSONException e) {
            return null;
        }
    }

    private static File ensureBackupDir(Context c) throws IOException {
        File dir = new File(c.getFilesDir(), BACKUP_DIR_NAME);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Failed to create backup dir: " + dir.getAbsolutePath());
        }
        return dir;
    }

    private static void writeFileAtomic(File target, String content) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create dir: " + parent.getAbsolutePath());
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (IOException ignored) {
            }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists() && !target.delete()) {
                // ignore and try direct overwrite below
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(bytes);
                    fos.flush();
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
    }

    private static String readUtf8(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
