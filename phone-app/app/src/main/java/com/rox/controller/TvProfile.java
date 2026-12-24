package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable snapshot of an inspected Android TV device and its installed apps.
 * Used as input to {@link TvAiPlanner} and {@link TvPersonalizePlan} validation,
 * and serialized for profile export/import.
 */
final class TvProfile {

    static final class AppItem {
        final String pkg;
        final String label;
        final boolean isSystem;
        final boolean isEnabled;

        AppItem(String pkg, String label, boolean isSystem, boolean isEnabled) {
            this.pkg = pkg == null ? "" : pkg.trim();
            String cleanLabel = label == null ? "" : label.trim();
            this.label = cleanLabel.isEmpty() ? this.pkg : cleanLabel;
            this.isSystem = isSystem;
            this.isEnabled = isEnabled;
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("pkg", pkg);
                obj.put("label", label);
                obj.put("is_system", isSystem);
                obj.put("is_enabled", isEnabled);
            } catch (JSONException ignored) {
            }
            return obj;
        }

        static AppItem fromJson(JSONObject obj) {
            if (obj == null) return null;
            String pkg = obj.optString("pkg", "").trim();
            if (pkg.isEmpty()) return null;
            String label = obj.optString("label", pkg);
            boolean isSystem = obj.has("is_system")
                    ? obj.optBoolean("is_system", false)
                    : obj.optBoolean("isSystem", false);
            boolean isEnabled = obj.has("is_enabled")
                    ? obj.optBoolean("is_enabled", true)
                    : obj.optBoolean("isEnabled", true);
            return new AppItem(pkg, label, isSystem, isEnabled);
        }
    }

    final String host;
    final String model;
    final String manufacturer;
    final String abi;
    final int sdkInt;
    final String androidRelease;
    final int ramTotalMb;
    final int ramAvailMb;
    final int storageFreeMb;
    final String homePkg;
    final List<AppItem> apps;
    final List<String> hdmiInputs;
    final float animWindow;
    final float animTransition;
    final float animAnimator;
    final String privateDnsMode;
    final String privateDnsSpecifier;

    TvProfile(String host, String model, String manufacturer, String abi,
              int sdkInt, String androidRelease, int ramTotalMb, int ramAvailMb,
              int storageFreeMb, String homePkg, List<AppItem> apps,
              List<String> hdmiInputs, float animWindow, float animTransition,
              float animAnimator, String privateDnsMode, String privateDnsSpecifier) {
        this.host = safeStr(host);
        this.model = safeStr(model);
        this.manufacturer = safeStr(manufacturer);
        this.abi = safeStr(abi);
        this.sdkInt = Math.max(0, sdkInt);
        this.androidRelease = safeStr(androidRelease);
        this.ramTotalMb = Math.max(0, ramTotalMb);
        this.ramAvailMb = Math.max(0, ramAvailMb);
        this.storageFreeMb = Math.max(0, storageFreeMb);
        this.homePkg = safeStr(homePkg);

        List<AppItem> appCopy = new ArrayList<>();
        if (apps != null) {
            for (AppItem a : apps) {
                if (a != null && !a.pkg.isEmpty()) appCopy.add(a);
            }
        }
        this.apps = Collections.unmodifiableList(appCopy);

        List<String> hdmiCopy = new ArrayList<>();
        if (hdmiInputs != null) {
            for (String h : hdmiInputs) {
                String clean = safeStr(h);
                if (!clean.isEmpty() && !hdmiCopy.contains(clean)) hdmiCopy.add(clean);
            }
        }
        this.hdmiInputs = Collections.unmodifiableList(hdmiCopy);

        this.animWindow = safeScale(animWindow);
        this.animTransition = safeScale(animTransition);
        this.animAnimator = safeScale(animAnimator);
        this.privateDnsMode = safeStr(privateDnsMode);
        this.privateDnsSpecifier = safeStr(privateDnsSpecifier);
    }

    boolean hasInstalled(String pkg) {
        return findApp(pkg) != null;
    }

    boolean hasEnabledApp(String pkg) {
        AppItem item = findApp(pkg);
        return item != null && item.isEnabled;
    }

    AppItem findApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        for (AppItem a : apps) {
            if (pkg.equals(a.pkg)) return a;
        }
        return null;
    }

    String appLabel(String pkg) {
        AppItem item = findApp(pkg);
        if (item != null && !item.label.isEmpty()) return item.label;
        return pkg == null ? "" : pkg;
    }

    boolean isLowRam() {
        return ramTotalMb > 0 && ramTotalMb <= 1536;
    }

    JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("host", host);
            obj.put("model", model);
            obj.put("manufacturer", manufacturer);
            obj.put("abi", abi);
            obj.put("sdk_int", sdkInt);
            obj.put("android_release", androidRelease);
            obj.put("ram_total_mb", ramTotalMb);
            obj.put("ram_avail_mb", ramAvailMb);
            obj.put("storage_free_mb", storageFreeMb);
            obj.put("home_pkg", homePkg);

            JSONArray appsArr = new JSONArray();
            for (AppItem a : apps) appsArr.put(a.toJson());
            obj.put("apps", appsArr);

            JSONArray hdmiArr = new JSONArray();
            for (String h : hdmiInputs) hdmiArr.put(h);
            obj.put("hdmi_inputs", hdmiArr);

            obj.put("anim_window", animWindow);
            obj.put("anim_transition", animTransition);
            obj.put("anim_animator", animAnimator);
            obj.put("private_dns_mode", privateDnsMode);
            obj.put("private_dns_specifier", privateDnsSpecifier);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    static TvProfile fromJson(JSONObject obj) {
        if (obj == null) return null;
        List<AppItem> apps = new ArrayList<>();
        JSONArray appsArr = obj.optJSONArray("apps");
        if (appsArr != null) {
            for (int i = 0; i < appsArr.length(); i++) {
                AppItem item = AppItem.fromJson(appsArr.optJSONObject(i));
                if (item != null) apps.add(item);
            }
        }
        List<String> hdmi = new ArrayList<>();
        JSONArray hdmiArr = optArray(obj, "hdmi_inputs", "hdmiInputs");
        if (hdmiArr != null) {
            for (int i = 0; i < hdmiArr.length(); i++) {
                String h = hdmiArr.optString(i, "").trim();
                if (!h.isEmpty()) hdmi.add(h);
            }
        }
        return new TvProfile(
                obj.optString("host", ""),
                obj.optString("model", ""),
                obj.optString("manufacturer", ""),
                obj.optString("abi", ""),
                optInt(obj, "sdk_int", "sdkInt", 0),
                optStr(obj, "android_release", "androidRelease", ""),
                optInt(obj, "ram_total_mb", "ramTotalMb", 0),
                optInt(obj, "ram_avail_mb", "ramAvailMb", 0),
                optInt(obj, "storage_free_mb", "storageFreeMb", 0),
                optStr(obj, "home_pkg", "homePkg", ""),
                apps,
                hdmi,
                optFloat(obj, "anim_window", "animWindow", 1.0f),
                optFloat(obj, "anim_transition", "animTransition", 1.0f),
                optFloat(obj, "anim_animator", "animAnimator", 1.0f),
                optStr(obj, "private_dns_mode", "privateDnsMode", ""),
                optStr(obj, "private_dns_specifier", "privateDnsSpecifier", "")
        );
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static float safeScale(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return 1.0f;
        return Math.max(0.0f, Math.min(10.0f, v));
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
