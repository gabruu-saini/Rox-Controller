package com.rox.controller.tv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java controller for authenticated universal Android TV settings endpoints (`/api/settings/*`).
 * Enforces strict capability checks, value allowlists, RFC hostname validation, package validation,
 * and system/protected package guards with zero raw shell passthrough.
 */
final class TvSettingsController {
    static final int SETTINGS_API_VERSION = 1;

    static final Set<Integer> ALLOWED_TIMEOUTS_MS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(60_000, 120_000, 300_000, 600_000, 1_800_000, Integer.MAX_VALUE)));

    static final Set<String> ALLOWED_FONT_SCALES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("0.85", "1.0", "1.15", "1.3")));

    static final Set<String> ALLOWED_ANIM_SCALES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("0.0", "0.5", "1.0")));

    static final Set<String> ALLOWED_DNS_MODES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("off", "opportunistic", "hostname")));

    static final Set<String> PROTECTED_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.rox.controller.tv",
            "com.rox.controller",
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.tv.settings",
            "com.android.providers.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.android.vending"
    )));

    private static final Pattern PKG_PATTERN = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$");
    private static final Pattern DEVICE_NAME_PATTERN = Pattern.compile(
            "^[A-Za-z0-9][A-Za-z0-9 _'.-]{0,47}$");
    private static final Pattern DNS_LABEL_PATTERN = Pattern.compile(
            "^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^\\d{1,3}(?:\\.\\d{1,3}){3}$");

    static final class Reply {
        final int httpCode;
        final JSONObject body;

        Reply(int httpCode, JSONObject body) {
            this.httpCode = httpCode;
            this.body = body;
        }
    }

    private final TvSettingsStore store;
    private final BrightnessPolicy.Port brightness;

    TvSettingsController(TvSettingsStore store) {
        this(store, null);
    }

    TvSettingsController(TvSettingsStore store, BrightnessPolicy.Port brightness) {
        this.store = store;
        this.brightness = brightness;
    }

    Reply handle(String method, String path, JSONObject payload) {
        try {
            JSONObject body = payload == null ? new JSONObject() : payload;
            switch (path) {
                case "/api/settings/capabilities":
                    if (!"GET".equals(method)) return err(405, "method not allowed");
                    return ok(capabilities());
                case "/api/settings/state":
                    if (!"GET".equals(method)) return err(405, "method not allowed");
                    return ok(state());
                case "/api/settings/audio":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleAudio(body);
                case "/api/settings/display":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleDisplay(body);
                case "/api/settings/hdmi":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleHdmi(body);
                case "/api/settings/network":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleNetwork(body);
                case "/api/settings/system":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleSystem(body);
                case "/api/settings/apps":
                    if (!"POST".equals(method)) return err(405, "method not allowed");
                    return handleApps(body);
                default:
                    return err(404, "unknown settings endpoint");
            }
        } catch (Exception e) {
            return err(500, e.getMessage() == null ? "settings error" : e.getMessage());
        }
    }

    JSONObject capabilities() throws Exception {
        boolean canGlobal = store.canWriteSecureSettings() || store.hasLocalAdb();
        boolean canSecure = store.canWriteSecureSettings() || store.hasLocalAdb();
        boolean canSystem = store.canWriteSettings() || store.hasLocalAdb();
        boolean hasBrightness = brightness != null;
        boolean hasHdmiInputs = store.hasHdmiInputs();
        boolean hasHdmiCec = store.hasHdmiCec() && canGlobal;
        boolean hasNetworkTime = canGlobal || canSystem;
        boolean hasSystemPower = store.hasLocalAdb();
        boolean hasAppMgmt = store.hasLocalAdb();

        JSONObject caps = new JSONObject()
                .put("ok", true)
                .put("apiVersion", SETTINGS_API_VERSION)
                .put("androidApi", store.apiVersion())
                .put("canWriteSecure", store.canWriteSecureSettings())
                .put("canWriteSystem", store.canWriteSettings())
                .put("hasLocalAdb", store.hasLocalAdb())
                .put("hasAudio", true)
                .put("hasUiSounds", canSystem)
                .put("hasBrightness", hasBrightness)
                .put("hasScreenTimeout", canSystem)
                .put("hasStayAwake", canGlobal)
                .put("hasFontScale", canSystem)
                .put("hasCaptions", canSecure)
                .put("hasScreensaver", canSecure)
                .put("hasAnimScales", canGlobal)
                .put("hasDisplayControls", hasBrightness || canSystem || canSecure || canGlobal)
                .put("hasHdmiInputs", hasHdmiInputs)
                .put("hasHdmiCec", hasHdmiCec)
                .put("hasPrivateDns", canGlobal)
                .put("hasAutoTime", canGlobal)
                .put("hasClock24h", canSystem)
                .put("hasDeviceName", canGlobal)
                .put("hasNetworkTime", hasNetworkTime)
                .put("hasSystemPower", hasSystemPower)
                .put("hasApps", true)
                .put("hasAppManagement", hasAppMgmt);
        if (brightness != null) {
            caps.put("brightnessApi", BrightnessPolicy.API_VERSION);
        }
        return caps;
    }

    JSONObject state() throws Exception {
        JSONObject audio = new JSONObject()
                .put("volume", store.getVolume())
                .put("maxVolume", store.getMaxVolume())
                .put("muted", store.isMuted())
                .put("uiSounds", isOne(store.getSystem("sound_effects_enabled"), true));

        JSONObject display = new JSONObject()
                .put("screenTimeoutMs", parseInt(store.getSystem("screen_off_timeout"), 300_000))
                .put("stayAwake", parseInt(store.getGlobal("stay_on_while_plugged_in"), 0) > 0)
                .put("fontScale", parseDouble(store.getSystem("font_scale"), 1.0))
                .put("captions", isOne(store.getSecure("accessibility_captioning_enabled"), false))
                .put("screensaver", isOne(store.getSecure("screensaver_enabled"), true))
                .put("windowAnimScale", parseDouble(store.getGlobal("window_animation_scale"), 1.0))
                .put("transitionAnimScale", parseDouble(store.getGlobal("transition_animation_scale"), 1.0))
                .put("animatorScale", parseDouble(store.getGlobal("animator_duration_scale"), 1.0));
        if (brightness != null) {
            BrightnessPolicy.Snapshot bs = brightness.snapshot();
            display.put("brightness", bs.value);
            display.put("brightnessState", bs.toJson());
        } else {
            display.put("brightness", 255);
        }

        JSONArray inputs = new JSONArray();
        List<TvSettingsStore.HdmiInput> hdmiList = store.listHdmiInputs();
        if (hdmiList != null) {
            for (TvSettingsStore.HdmiInput in : hdmiList) {
                inputs.put(new JSONObject().put("label", in.label).put("connected", in.connected));
            }
        }
        JSONObject hdmi = new JSONObject()
                .put("inputs", inputs)
                .put("cecEnabled", isOne(store.getGlobal("hdmi_control_enabled"), true))
                .put("cecAutoPowerOff", isOne(store.getGlobal("hdmi_control_auto_device_off_enabled"), true))
                .put("cecWakeTv", isOne(store.getGlobal("hdmi_control_auto_wakeup_enabled"), true));

        String dnsMode = normalizeDnsMode(store.getGlobal("private_dns_mode"));
        String dnsSpec = "hostname".equals(dnsMode) ? safeTrim(store.getGlobal("private_dns_specifier")) : "";
        JSONObject network = new JSONObject()
                .put("privateDnsMode", dnsMode)
                .put("privateDnsSpecifier", dnsSpec)
                .put("autoTime", isOne(store.getGlobal("auto_time"), true))
                .put("use24Hour", "24".equals(safeTrim(store.getSystem("time_12_24"))));

        JSONObject system = new JSONObject()
                .put("deviceName", safeTrim(store.getGlobal("device_name")));

        JSONArray apps = new JSONArray();
        List<TvSettingsStore.AppInfo> appList = store.listApps();
        if (appList != null) {
            for (TvSettingsStore.AppInfo a : appList) {
                boolean isProt = isProtectedPackage(a.pkg);
                apps.put(new JSONObject()
                        .put("pkg", a.pkg)
                        .put("label", a.label)
                        .put("isSystem", a.isSystem)
                        .put("protected", isProt));
            }
        }

        return new JSONObject()
                .put("ok", true)
                .put("apiVersion", SETTINGS_API_VERSION)
                .put("audio", audio)
                .put("display", display)
                .put("hdmi", hdmi)
                .put("network", network)
                .put("system", system)
                .put("apps", apps);
    }

    private Reply handleAudio(JSONObject body) throws Exception {
        boolean any = false;
        JSONObject out = new JSONObject().put("ok", true);
        if (body.has("volume")) {
            Integer v = parseOptInt(body, "volume");
            if (v == null) return err(400, "invalid volume");
            int max = Math.max(1, store.getMaxVolume());
            int clamped = Math.max(0, Math.min(max, v));
            if (!store.setVolume(clamped)) return err(403, "unable to set volume");
            out.put("volume", store.getVolume());
            any = true;
        }
        if (body.has("muted")) {
            Boolean m = parseOptBool(body, "muted");
            if (m == null) return err(400, "invalid muted value");
            if (!store.setMuted(m)) return err(403, "unable to change mute state");
            out.put("muted", store.isMuted());
            any = true;
        }
        if (body.has("uiSounds")) {
            if (!canWriteSystem()) return err(403, "WRITE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "uiSounds");
            if (on == null) return err(400, "invalid uiSounds value");
            if (!store.putSystem("sound_effects_enabled", on ? "1" : "0")) {
                return err(403, "unable to update UI sounds");
            }
            out.put("uiSounds", on);
            any = true;
        }
        if (!any) return err(400, "no audio fields supplied");
        return ok(out);
    }

    private Reply handleDisplay(JSONObject body) throws Exception {
        boolean any = false;
        JSONObject out = new JSONObject().put("ok", true);
        if (body.has("brightness")) {
            if (body.length() != 1) return err(400, "invalid_request");
            if (brightness == null) return err(503, "unavailable");
            Integer b = BrightnessPolicy.parseStrictNumberObject(body.opt("brightness"), 255);
            if (b == null) return err(400, "invalid_request");
            int percent = BrightnessPolicy.byteToPercent(b);
            BrightnessPolicy.Result res = brightness.setPercent(percent, true);
            if (!res.isOk()) return err(res.httpCode, res.error.isEmpty() ? "unavailable" : res.error);
            return ok(new JSONObject()
                    .put("ok", true)
                    .put("brightness", res.snapshot.value)
                    .put("brightnessState", res.snapshot.toJson()));
        }
        if (body.has("screenTimeoutMs")) {
            if (!canWriteSystem()) return err(403, "WRITE_SETTINGS not granted");
            Integer ms = parseOptInt(body, "screenTimeoutMs");
            if (ms == null || !ALLOWED_TIMEOUTS_MS.contains(ms)) {
                return err(400, "unsupported screen timeout");
            }
            if (!store.putSystem("screen_off_timeout", String.valueOf(ms))) {
                return err(403, "unable to update screen timeout");
            }
            out.put("screenTimeoutMs", ms);
            any = true;
        }
        if (body.has("stayAwake")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "stayAwake");
            if (on == null) return err(400, "invalid stayAwake value");
            if (!store.putGlobal("stay_on_while_plugged_in", on ? "7" : "0")) {
                return err(403, "unable to update stay awake");
            }
            out.put("stayAwake", on);
            any = true;
        }
        if (body.has("fontScale")) {
            if (!canWriteSystem()) return err(403, "WRITE_SETTINGS not granted");
            String norm = normalizeFontScale(body.opt("fontScale"));
            if (norm == null) return err(400, "unsupported font scale");
            if (!store.putSystem("font_scale", norm)) {
                return err(403, "unable to update font scale");
            }
            out.put("fontScale", Double.parseDouble(norm));
            any = true;
        }
        if (body.has("captions")) {
            if (!canWriteSecure()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "captions");
            if (on == null) return err(400, "invalid captions value");
            if (!store.putSecure("accessibility_captioning_enabled", on ? "1" : "0")) {
                return err(403, "unable to update captions");
            }
            out.put("captions", on);
            any = true;
        }
        if (body.has("screensaver")) {
            if (!canWriteSecure()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "screensaver");
            if (on == null) return err(400, "invalid screensaver value");
            if (!store.putSecure("screensaver_enabled", on ? "1" : "0")) {
                return err(403, "unable to update screensaver");
            }
            out.put("screensaver", on);
            any = true;
        }
        if (body.has("animScale")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String norm = normalizeAnimScale(body.opt("animScale"));
            if (norm == null) return err(400, "unsupported animation scale");
            if (!store.putGlobal("window_animation_scale", norm)
                    || !store.putGlobal("transition_animation_scale", norm)
                    || !store.putGlobal("animator_duration_scale", norm)) {
                return err(403, "unable to update animation scales");
            }
            double val = Double.parseDouble(norm);
            out.put("windowAnimScale", val)
                    .put("transitionAnimScale", val)
                    .put("animatorScale", val);
            any = true;
        }
        if (body.has("windowAnimScale")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String norm = normalizeAnimScale(body.opt("windowAnimScale"));
            if (norm == null) return err(400, "unsupported windowAnimScale");
            if (!store.putGlobal("window_animation_scale", norm)) return err(403, "unable to update window animation scale");
            out.put("windowAnimScale", Double.parseDouble(norm));
            any = true;
        }
        if (body.has("transitionAnimScale")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String norm = normalizeAnimScale(body.opt("transitionAnimScale"));
            if (norm == null) return err(400, "unsupported transitionAnimScale");
            if (!store.putGlobal("transition_animation_scale", norm)) return err(403, "unable to update transition animation scale");
            out.put("transitionAnimScale", Double.parseDouble(norm));
            any = true;
        }
        if (body.has("animatorScale")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String norm = normalizeAnimScale(body.opt("animatorScale"));
            if (norm == null) return err(400, "unsupported animatorScale");
            if (!store.putGlobal("animator_duration_scale", norm)) return err(403, "unable to update animator scale");
            out.put("animatorScale", Double.parseDouble(norm));
            any = true;
        }
        if (!any) return err(400, "no display fields supplied");
        return ok(out);
    }

    private Reply handleHdmi(JSONObject body) throws Exception {
        boolean any = false;
        JSONObject out = new JSONObject().put("ok", true);
        if (body.has("switchInput")) {
            if (!store.hasHdmiInputs()) return err(403, "no HDMI inputs available");
            String label = safeTrim(body.optString("switchInput", ""));
            if (label.isEmpty() || label.length() > 64) return err(400, "invalid HDMI input label");
            if (!store.switchHdmiInput(label)) return err(404, "HDMI input not found");
            out.put("switched", label);
            any = true;
        }
        if (body.has("cecEnabled")) {
            if (!store.hasHdmiCec() || !canWriteGlobal()) return err(403, "HDMI-CEC not available");
            Boolean on = parseOptBool(body, "cecEnabled");
            if (on == null) return err(400, "invalid cecEnabled value");
            if (!store.putGlobal("hdmi_control_enabled", on ? "1" : "0")) return err(403, "unable to update HDMI-CEC");
            out.put("cecEnabled", on);
            any = true;
        }
        if (body.has("cecAutoPowerOff")) {
            if (!store.hasHdmiCec() || !canWriteGlobal()) return err(403, "HDMI-CEC not available");
            Boolean on = parseOptBool(body, "cecAutoPowerOff");
            if (on == null) return err(400, "invalid cecAutoPowerOff value");
            if (!store.putGlobal("hdmi_control_auto_device_off_enabled", on ? "1" : "0")) {
                return err(403, "unable to update HDMI-CEC auto power off");
            }
            out.put("cecAutoPowerOff", on);
            any = true;
        }
        if (body.has("cecWakeTv")) {
            if (!store.hasHdmiCec() || !canWriteGlobal()) return err(403, "HDMI-CEC not available");
            Boolean on = parseOptBool(body, "cecWakeTv");
            if (on == null) return err(400, "invalid cecWakeTv value");
            if (!store.putGlobal("hdmi_control_auto_wakeup_enabled", on ? "1" : "0")) {
                return err(403, "unable to update HDMI-CEC wake TV");
            }
            out.put("cecWakeTv", on);
            any = true;
        }
        if (!any) return err(400, "no HDMI fields supplied");
        return ok(out);
    }

    private Reply handleNetwork(JSONObject body) throws Exception {
        boolean any = false;
        JSONObject out = new JSONObject().put("ok", true);
        if (body.has("privateDnsMode") || body.has("privateDnsSpecifier")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String mode = safeTrim(body.optString("privateDnsMode", "")).toLowerCase(Locale.US);
            if (!ALLOWED_DNS_MODES.contains(mode)) return err(400, "invalid privateDnsMode");
            String spec = safeTrim(body.optString("privateDnsSpecifier", "")).toLowerCase(Locale.US);
            if ("hostname".equals(mode)) {
                if (!isValidHostname(spec)) return err(400, "invalid Private DNS hostname");
                if (!store.putGlobal("private_dns_specifier", spec)
                        || !store.putGlobal("private_dns_mode", "hostname")) {
                    return err(403, "unable to update Private DNS");
                }
                out.put("privateDnsMode", "hostname").put("privateDnsSpecifier", spec);
            } else {
                if (!store.putGlobal("private_dns_mode", mode)
                        || !store.putGlobal("private_dns_specifier", "")) {
                    return err(403, "unable to update Private DNS");
                }
                out.put("privateDnsMode", mode).put("privateDnsSpecifier", "");
            }
            any = true;
        }
        if (body.has("autoTime")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "autoTime");
            if (on == null) return err(400, "invalid autoTime value");
            if (!store.putGlobal("auto_time", on ? "1" : "0")) return err(403, "unable to update auto time");
            out.put("autoTime", on);
            any = true;
        }
        if (body.has("use24Hour")) {
            if (!canWriteSystem()) return err(403, "WRITE_SETTINGS not granted");
            Boolean on = parseOptBool(body, "use24Hour");
            if (on == null) return err(400, "invalid use24Hour value");
            if (!store.putSystem("time_12_24", on ? "24" : "12")) return err(403, "unable to update clock format");
            out.put("use24Hour", on);
            any = true;
        }
        if (!any) return err(400, "no network/time fields supplied");
        return ok(out);
    }

    private Reply handleSystem(JSONObject body) throws Exception {
        boolean any = false;
        JSONObject out = new JSONObject().put("ok", true);
        if (body.has("deviceName")) {
            if (!canWriteGlobal()) return err(403, "WRITE_SECURE_SETTINGS not granted");
            String name = safeTrim(body.optString("deviceName", ""));
            if (!isValidDeviceName(name)) return err(400, "invalid device name");
            if (!store.putGlobal("device_name", name)) return err(403, "unable to update device name");
            out.put("deviceName", name);
            any = true;
        }
        if (body.has("action")) {
            String action = safeTrim(body.optString("action", "")).toLowerCase(Locale.US);
            if ("sleep".equals(action)) {
                if (!store.hasLocalAdb()) return err(403, "local ADB not connected");
                if (!store.sleepNow()) return err(500, "failed to sleep TV");
                out.put("action", "sleep");
                any = true;
            } else if ("reboot".equals(action)) {
                if (!store.hasLocalAdb()) return err(403, "local ADB not connected");
                if (!store.reboot()) return err(500, "failed to reboot TV");
                out.put("action", "reboot");
                any = true;
            } else {
                return err(400, "unsupported system action");
            }
        }
        if (!any) return err(400, "no system fields supplied");
        return ok(out);
    }

    private Reply handleApps(JSONObject body) throws Exception {
        String action = safeTrim(body.optString("action", "")).toLowerCase(Locale.US);
        if ("clear_cache".equals(action)) {
            if (!store.hasLocalAdb()) return err(403, "local ADB not connected");
            if (!store.clearCaches()) return err(500, "failed to clear app caches");
            return ok(new JSONObject().put("ok", true).put("action", "clear_cache"));
        }
        String pkg = safeTrim(body.optString("pkg", ""));
        if (!isValidPackageName(pkg)) return err(400, "invalid package name");
        if (!store.hasApp(pkg)) return err(404, "app not installed");

        switch (action) {
            case "launch":
                if (!store.launchApp(pkg)) return err(400, "app has no launchable activity");
                return ok(new JSONObject().put("ok", true).put("action", "launch").put("pkg", pkg));
            case "force_stop":
                if (!store.hasLocalAdb()) return err(403, "local ADB not connected");
                if (isProtectedPackage(pkg)) return err(403, "protected package cannot be force-stopped");
                if (!store.forceStopApp(pkg)) return err(500, "failed to force-stop app");
                return ok(new JSONObject().put("ok", true).put("action", "force_stop").put("pkg", pkg));
            case "uninstall":
                if (!store.hasLocalAdb()) return err(403, "local ADB not connected");
                if (isProtectedPackage(pkg) || store.isSystemApp(pkg)) {
                    return err(403, "system or protected app cannot be uninstalled");
                }
                if (!store.uninstallUserApp(pkg)) return err(500, "failed to uninstall app");
                return ok(new JSONObject().put("ok", true).put("action", "uninstall").put("pkg", pkg));
            default:
                return err(400, "unsupported app action");
        }
    }

    private boolean canWriteGlobal() {
        return store.canWriteSecureSettings() || store.hasLocalAdb();
    }

    private boolean canWriteSecure() {
        return store.canWriteSecureSettings() || store.hasLocalAdb();
    }

    private boolean canWriteSystem() {
        return store.canWriteSettings() || store.hasLocalAdb();
    }

    static boolean isProtectedPackage(String pkg) {
        return pkg != null && PROTECTED_PACKAGES.contains(pkg);
    }

    static boolean isValidPackageName(String pkg) {
        return pkg != null && pkg.length() >= 3 && pkg.length() <= 128 && PKG_PATTERN.matcher(pkg).matches();
    }

    static boolean isValidDeviceName(String name) {
        if (name == null) return false;
        String trimmed = name.trim();
        return !trimmed.isEmpty() && trimmed.length() <= 48 && DEVICE_NAME_PATTERN.matcher(trimmed).matches();
    }

    /** Validates an RFC 1035/1123 DNS hostname (no IPs, no spaces, no ports, no shell metacharacters). */
    static boolean isValidHostname(String host) {
        if (host == null) return false;
        String h = host.trim();
        if (h.isEmpty() || h.length() > 253 || !h.contains(".") || h.endsWith(".")) return false;
        if (IPV4_PATTERN.matcher(h).matches()) return false;
        String[] labels = h.split("\\.", -1);
        if (labels.length < 2) return false;
        for (String label : labels) {
            if (!DNS_LABEL_PATTERN.matcher(label).matches()) return false;
        }
        String tld = labels[labels.length - 1];
        // Reject all-numeric TLDs (prevents IP-like bypasses)
        boolean allDigits = true;
        for (int i = 0; i < tld.length(); i++) {
            if (!Character.isDigit(tld.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        return !allDigits && tld.length() >= 2;
    }

    private static String normalizeDnsMode(String raw) {
        String m = safeTrim(raw).toLowerCase(Locale.US);
        if ("off".equals(m)) return "off";
        if ("hostname".equals(m)) return "hostname";
        return "opportunistic";
    }

    private static String normalizeFontScale(Object raw) {
        if (raw == null) return null;
        try {
            double v = raw instanceof Number ? ((Number) raw).doubleValue() : Double.parseDouble(raw.toString().trim());
            for (String allowed : ALLOWED_FONT_SCALES) {
                if (Math.abs(v - Double.parseDouble(allowed)) < 0.005) return allowed;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String normalizeAnimScale(Object raw) {
        if (raw == null) return null;
        try {
            double v = raw instanceof Number ? ((Number) raw).doubleValue() : Double.parseDouble(raw.toString().trim());
            for (String allowed : ALLOWED_ANIM_SCALES) {
                if (Math.abs(v - Double.parseDouble(allowed)) < 0.005) return allowed;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Integer parseOptInt(JSONObject o, String key) {
        try {
            Object raw = o.opt(key);
            if (raw == null || JSONObject.NULL.equals(raw)) return null;
            if (raw instanceof Number) {
                double d = ((Number) raw).doubleValue();
                if (d != Math.rint(d) || Double.isNaN(d) || Double.isInfinite(d)) return null;
                if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) return null;
                return (int) d;
            }
            if (raw instanceof String) return Integer.parseInt(((String) raw).trim());
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Boolean parseOptBool(JSONObject o, String key) {
        Object raw = o.opt(key);
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof String) {
            String s = ((String) raw).trim().toLowerCase(Locale.US);
            if ("true".equals(s) || "1".equals(s)) return Boolean.TRUE;
            if ("false".equals(s) || "0".equals(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static boolean isOne(String raw, boolean def) {
        String s = safeTrim(raw);
        if (s.isEmpty()) return def;
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static int parseInt(String raw, int def) {
        try {
            String s = safeTrim(raw);
            return s.isEmpty() ? def : Integer.parseInt(s);
        } catch (Exception ignored) {
            return def;
        }
    }

    private static double parseDouble(String raw, double def) {
        try {
            String s = safeTrim(raw);
            return s.isEmpty() ? def : Double.parseDouble(s);
        } catch (Exception ignored) {
            return def;
        }
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static Reply ok(JSONObject body) {
        return new Reply(200, body);
    }

    private static Reply err(int code, String msg) {
        try {
            return new Reply(code, new JSONObject().put("ok", false).put("error", msg));
        } catch (Exception e) {
            return new Reply(code, new JSONObject());
        }
    }
}
