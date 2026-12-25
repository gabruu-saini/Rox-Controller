package com.rox.controller.tv;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Android implementation of {@link TvSettingsStore} backing {@link TvSettingsController}.
 * Uses direct Settings.* APIs when WRITE_SECURE_SETTINGS / WRITE_SETTINGS are granted,
 * with strictly allowlisted local ADB fallbacks only for operations Android restricts.
 */
final class AndroidTvSettingsStore implements TvSettingsStore {
    private final Context c;
    private final AudioManager audio;
    private final KeyInjector keys;
    private final TvdClient tvd;
    private final PackageManager pm;

    AndroidTvSettingsStore(Context c, AudioManager audio, KeyInjector keys) {
        this(c, audio, keys, null);
    }

    AndroidTvSettingsStore(Context c, AudioManager audio, KeyInjector keys, TvdClient tvd) {
        this.c = c.getApplicationContext();
        this.audio = audio;
        this.keys = keys;
        this.tvd = tvd;
        this.pm = this.c.getPackageManager();
    }

    @Override
    public int apiVersion() {
        return Build.VERSION.SDK_INT;
    }

    @Override
    public boolean canWriteSecureSettings() {
        try {
            return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean canWriteSettings() {
        try {
            return Settings.System.canWrite(c);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean computeHasLocalAdb(boolean tvdShellOps, boolean keysConnected) {
        return tvdShellOps || keysConnected;
    }

    @Override
    public boolean hasLocalAdb() {
        try {
            return computeHasLocalAdb(
                    tvd != null && tvd.hasShellOps(),
                    keys != null && keys.isConnected());
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean hasBrightness() {
        try {
            String cur = Settings.System.getString(c.getContentResolver(), "screen_brightness");
            return cur != null && !cur.trim().isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean hasHdmiInputs() {
        try {
            List<InputsMenu.Item> list = InputsMenu.list(c);
            return list != null && !list.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean hasHdmiCec() {
        try {
            return pm.hasSystemFeature("android.hardware.hdmi.cec")
                    || Settings.Global.getString(c.getContentResolver(), "hdmi_control_enabled") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public String getGlobal(String key) {
        try {
            String v = Settings.Global.getString(c.getContentResolver(), key);
            return v == null ? "" : v;
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public boolean putGlobal(String key, String value) {
        String normalized = (value == null || value.isEmpty()) ? null : value;
        if (canWriteSecureSettings()) {
            try {
                boolean ok = Settings.Global.putString(c.getContentResolver(), key, normalized);
                if (ok) return true;
            } catch (Throwable ignored) {
            }
        }
        return putViaAdb("global", key, value == null ? "" : value);
    }

    @Override
    public String getSecure(String key) {
        try {
            String v = Settings.Secure.getString(c.getContentResolver(), key);
            return v == null ? "" : v;
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public boolean putSecure(String key, String value) {
        String normalized = (value == null || value.isEmpty()) ? null : value;
        if (canWriteSecureSettings()) {
            try {
                boolean ok = Settings.Secure.putString(c.getContentResolver(), key, normalized);
                if (ok) return true;
            } catch (Throwable ignored) {
            }
        }
        return putViaAdb("secure", key, value == null ? "" : value);
    }

    @Override
    public String getSystem(String key) {
        try {
            String v = Settings.System.getString(c.getContentResolver(), key);
            return v == null ? "" : v;
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public boolean putSystem(String key, String value) {
        String normalized = (value == null || value.isEmpty()) ? null : value;
        if (canWriteSettings()) {
            try {
                boolean ok = Settings.System.putString(c.getContentResolver(), key, normalized);
                if (ok) return true;
            } catch (Throwable ignored) {
            }
        }
        return putViaAdb("system", key, value == null ? "" : value);
    }

    private boolean putViaAdb(String ns, String key, String value) {
        // Double-check key/value safety before invoking tvd or ADB settings put
        if (!key.matches("[a-z0-9_]+")) return false;
        if (value == null || value.contains("\n") || value.contains("\r")
                || value.contains("'") || value.contains(";") || value.contains("`") || value.contains("$")) {
            return false;
        }
        if (tvd != null) {
            TvdClient.Result res = tvd.settingsOp(value.isEmpty() ? "delete" : "put", ns, key, value);
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            if (value.isEmpty()) {
                keys.exec("settings delete " + ns + " " + key);
            } else {
                keys.exec("settings put " + ns + " " + key + " '" + value + "'");
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public int getVolume() {
        return audio == null ? 0 : audio.getStreamVolume(AudioManager.STREAM_MUSIC);
    }

    @Override
    public int getMaxVolume() {
        return audio == null ? 15 : audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
    }

    @Override
    public boolean isMuted() {
        return audio != null && audio.isStreamMute(AudioManager.STREAM_MUSIC);
    }

    @Override
    public boolean setVolume(int value) {
        if (audio == null) return false;
        try {
            int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, value)), 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean setMuted(boolean muted) {
        if (audio == null) return false;
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    muted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                    AudioManager.FLAG_SHOW_UI);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public List<HdmiInput> listHdmiInputs() {
        List<HdmiInput> out = new ArrayList<>();
        try {
            for (InputsMenu.Item it : InputsMenu.list(c)) {
                out.add(new HdmiInput(it.label, it.connected));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public boolean switchHdmiInput(String label) {
        try {
            for (InputsMenu.Item it : InputsMenu.list(c)) {
                if (it.label.equalsIgnoreCase(label) && it.intent != null) {
                    c.startActivity(it.intent);
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public List<AppInfo> listApps() {
        List<AppInfo> out = new ArrayList<>();
        try {
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            for (ApplicationInfo ai : installed) {
                Intent launch = pm.getLeanbackLaunchIntentForPackage(ai.packageName);
                if (launch == null) launch = pm.getLaunchIntentForPackage(ai.packageName);
                if (launch == null) continue;
                boolean isSys = (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
                CharSequence lblCs = pm.getApplicationLabel(ai);
                String lbl = lblCs == null ? ai.packageName : lblCs.toString();
                out.add(new AppInfo(ai.packageName, lbl, isSys));
            }
            Collections.sort(out, (a, b) -> {
                if (a.isSystem != b.isSystem) return a.isSystem ? 1 : -1;
                return a.label.compareToIgnoreCase(b.label);
            });
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public boolean hasApp(String pkg) {
        try {
            pm.getApplicationInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean isSystemApp(String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (Throwable ignored) {
            return true; // fail closed
        }
    }

    @Override
    public boolean launchApp(String pkg) {
        try {
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean forceStopApp(String pkg) {
        if (!TvSettingsController.isValidPackageName(pkg)) return false;
        if (tvd != null) {
            TvdClient.Result res = tvd.forceStop(pkg);
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            keys.exec("am force-stop " + pkg);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean clearCaches() {
        if (tvd != null) {
            TvdClient.Result res = tvd.trimCaches();
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            keys.exec("pm trim-caches 999G");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean uninstallUserApp(String pkg) {
        if (!TvSettingsController.isValidPackageName(pkg) || isSystemApp(pkg)) {
            return false;
        }
        if (tvd != null) {
            TvdClient.Result res = tvd.uninstall(pkg);
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            String out = keys.exec("pm uninstall " + pkg);
            return out != null && out.contains("Success");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean sleepNow() {
        if (tvd != null) {
            TvdClient.Result res = tvd.power("sleep");
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            keys.exec("input keyevent KEYCODE_SLEEP");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean reboot() {
        if (tvd != null) {
            TvdClient.Result res = tvd.power("reboot");
            if (res.handled) return res.ok;
        }
        if (keys == null || !keys.isConnected()) return false;
        try {
            keys.exec("svc power reboot");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
