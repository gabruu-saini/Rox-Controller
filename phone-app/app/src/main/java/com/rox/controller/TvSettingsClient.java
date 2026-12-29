package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * Pure-Java client model, capability evaluator, and input validator for remote TV Settings
 * (`/api/settings/*`). Zero Android dependencies so it runs directly in JVM unit tests.
 */
final class TvSettingsClient {
    static final String UPDATE_MSG = "Update Rox Controller on your TV to v0.12.0+ to use remote TV Settings";

    private static final Pattern DNS_LABEL_PATTERN = Pattern.compile(
            "^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Pattern DEVICE_NAME_PATTERN = Pattern.compile(
            "^[A-Za-z0-9][A-Za-z0-9 _'.-]{0,47}$");

    static final class SettingsSnapshot {
        final boolean needsTvUpdate;
        final String error;
        final JSONObject caps;
        final JSONObject state;

        SettingsSnapshot(boolean needsTvUpdate, String error, JSONObject caps, JSONObject state) {
            this.needsTvUpdate = needsTvUpdate;
            this.error = error == null ? "" : error;
            this.caps = caps;
            this.state = state;
        }

        boolean isReady() {
            return !needsTvUpdate && error.isEmpty() && caps != null && state != null;
        }

        boolean showAudio() {
            return caps != null && caps.optBoolean("hasAudio", false);
        }

        boolean showUiSounds() {
            return caps != null && caps.optBoolean("hasUiSounds", false);
        }

        boolean showBrightness() {
            return caps != null && caps.optBoolean("hasBrightness", false);
        }

        boolean hasBrightnessApiV1() {
            if (caps == null) return false;
            Object raw = caps.opt("brightnessApi");
            return (raw instanceof Integer || raw instanceof Long) && ((Number) raw).intValue() == 1;
        }

        BrightnessControl.Snapshot brightnessState() {
            if (state == null) return null;
            JSONObject disp = state.optJSONObject("display");
            return disp == null ? null : BrightnessControl.parseSnapshot(disp.optJSONObject("brightnessState"));
        }

        boolean showScreenTimeout() {
            return caps != null && caps.optBoolean("hasScreenTimeout", false);
        }

        boolean showStayAwake() {
            return caps != null && caps.optBoolean("hasStayAwake", false);
        }

        boolean showFontScale() {
            return caps != null && caps.optBoolean("hasFontScale", false);
        }

        boolean showCaptions() {
            return caps != null && caps.optBoolean("hasCaptions", false);
        }

        boolean showScreensaver() {
            return caps != null && caps.optBoolean("hasScreensaver", false);
        }

        boolean showAnimScales() {
            return caps != null && caps.optBoolean("hasAnimScales", false);
        }

        boolean showDisplay() {
            return showBrightness() || showScreenTimeout() || showStayAwake()
                    || showFontScale() || showCaptions() || showScreensaver() || showAnimScales();
        }

        boolean showHdmiInputs() {
            if (caps == null || !caps.optBoolean("hasHdmiInputs", false) || state == null) return false;
            JSONObject hdmi = state.optJSONObject("hdmi");
            JSONArray inputs = hdmi == null ? null : hdmi.optJSONArray("inputs");
            return inputs != null && inputs.length() > 0;
        }

        boolean showHdmiCec() {
            return caps != null && caps.optBoolean("hasHdmiCec", false);
        }

        boolean showPrivateDns() {
            return caps != null && caps.optBoolean("hasPrivateDns", false);
        }

        boolean showAutoTime() {
            return caps != null && caps.optBoolean("hasAutoTime", false);
        }

        boolean showClock24h() {
            return caps != null && caps.optBoolean("hasClock24h", false);
        }

        boolean showDeviceName() {
            return caps != null && caps.optBoolean("hasDeviceName", false);
        }

        boolean showNetworkTime() {
            return showPrivateDns() || showAutoTime() || showClock24h() || showDeviceName();
        }

        boolean showSystemPower() {
            return caps != null && caps.optBoolean("hasSystemPower", false);
        }

        boolean showApps() {
            return caps != null && caps.optBoolean("hasApps", false);
        }

        boolean showAppManagement() {
            return caps != null && caps.optBoolean("hasAppManagement", false);
        }
    }

    private TvSettingsClient() {}

    static SettingsSnapshot fromResponses(
            int capsCode, JSONObject capsJson, String capsErr,
            int stateCode, JSONObject stateJson, String stateErr) {
        if (capsCode == 404 || stateCode == 404) {
            return new SettingsSnapshot(true, UPDATE_MSG, null, null);
        }
        if (capsCode == 401 || stateCode == 401) {
            return new SettingsSnapshot(false, "TV is not paired. Reconnect or scan the TV QR code.", null, null);
        }
        if (capsCode != 200 || capsJson == null || !capsJson.optBoolean("ok", false)) {
            String msg = capsJson != null && capsJson.has("error") ? capsJson.optString("error") : capsErr;
            return new SettingsSnapshot(false, msg == null || msg.isEmpty() ? "Can't load TV capabilities" : msg, null, null);
        }
        if (stateCode != 200 || stateJson == null || !stateJson.optBoolean("ok", false)) {
            String msg = stateJson != null && stateJson.has("error") ? stateJson.optString("error") : stateErr;
            return new SettingsSnapshot(false, msg == null || msg.isEmpty() ? "Can't load TV settings state" : msg, null, null);
        }
        return new SettingsSnapshot(false, "", capsJson, stateJson);
    }

    /** Validates an RFC 1035/1123 DNS hostname (no IPv4, ports, spaces, or shell chars). */
    static boolean isValidDnsHostname(String host) {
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
        boolean allDigits = true;
        for (int i = 0; i < tld.length(); i++) {
            if (!Character.isDigit(tld.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        return !allDigits && tld.length() >= 2;
    }

    static boolean isValidDeviceName(String name) {
        if (name == null) return false;
        String t = name.trim();
        return !t.isEmpty() && t.length() <= 48 && DEVICE_NAME_PATTERN.matcher(t).matches();
    }
}
