package com.rox.controller.tv;

import java.util.List;

/**
 * Pure-Java abstraction over Android TV settings, audio, inputs, apps, and local ADB fallback.
 * Enables deterministic JVM unit testing without Robolectric or Mockito.
 */
interface TvSettingsStore {

    final class HdmiInput {
        final String label;
        final boolean connected;
        HdmiInput(String label, boolean connected) {
            this.label = label == null ? "" : label;
            this.connected = connected;
        }
    }

    final class AppInfo {
        final String pkg;
        final String label;
        final boolean isSystem;
        AppInfo(String pkg, String label, boolean isSystem) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = (label == null || label.trim().isEmpty()) ? this.pkg : label.trim();
            this.isSystem = isSystem;
        }
    }

    int apiVersion();
    boolean canWriteSecureSettings();
    boolean canWriteSettings();
    boolean hasLocalAdb();
    boolean hasBrightness();
    boolean hasHdmiInputs();
    boolean hasHdmiCec();

    String getGlobal(String key);
    boolean putGlobal(String key, String value);

    String getSecure(String key);
    boolean putSecure(String key, String value);

    String getSystem(String key);
    boolean putSystem(String key, String value);

    int getVolume();
    int getMaxVolume();
    boolean isMuted();
    boolean setVolume(int value);
    boolean setMuted(boolean muted);

    List<HdmiInput> listHdmiInputs();
    boolean switchHdmiInput(String label);

    List<AppInfo> listApps();
    boolean hasApp(String pkg);
    boolean isSystemApp(String pkg);
    boolean launchApp(String pkg);
    boolean forceStopApp(String pkg);
    boolean clearCaches();
    boolean uninstallUserApp(String pkg);

    boolean sleepNow();
    boolean reboot();
}
