package com.rox.controller.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.regex.Pattern;

/**
 * Validated runtime configuration overrides backed by filesDir/runtime_config.json with atomic
 * writes, a .bak fallback, and strict schema sanitization. Never throws on missing or corrupt JSON.
 */
final class RuntimeConfig {

    static final String FILE_NAME = "runtime_config.json";
    static final String BAK_NAME = "runtime_config.json.bak";
    static final String TMP_NAME = "runtime_config.json.tmp";
    static final String WATCHDOG_FILE = "home_watchdog.v1";
    static final String STAGING_PATH = "/data/local/tmp/rox_runtime_config.json";
    static final int MAX_BYTES = 64 * 1024;
    static final int SCHEMA_VERSION = 1;

    static final int MIN_COLUMNS = 3;
    static final int MAX_COLUMNS = 6;
    static final int MIN_DOCK_COLUMNS = 4;
    static final int MAX_DOCK_COLUMNS = 8;
    static final int MIN_WALLPAPER_SECONDS = 10;
    static final int MAX_WALLPAPER_SECONDS = 300;
    static final int MAX_GREETING_LEN = 28;
    static final int MAX_DOCK_PACKAGES = 12;
    static final int MAX_HIDDEN_PACKAGES = 64;
    private static final int MAX_PACKAGE_LEN = 128;

    private static final String PREFS_NAME = "runtime_config";
    private static final String KEY_LAST_STAGING_SIG = "last_staging_sig";

    private static final Pattern PKG_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArraySet<Listener> LISTENERS = new CopyOnWriteArraySet<>();

    interface Listener {
        void onConfigChanged(Config cfg);
    }

    static final class Config {
        final int version;
        final String greetingName;
        final int columns;
        final int dockColumns;
        final List<String> dockPackages;
        final List<String> hiddenPackages;
        final boolean showRecentlyWatched;
        final boolean useWallpaper;
        final int wallpaperSeconds;
        final String uiStyle;
        final String themeMode;
        final String glassFinish;
        final String wallpaperMode;
        final int screensaverTimeoutSec;

        Config(int version,
               String greetingName,
               int columns,
               int dockColumns,
               List<String> dockPackages,
               List<String> hiddenPackages,
               boolean showRecentlyWatched,
               boolean useWallpaper,
               int wallpaperSeconds) {
            this(version, greetingName, columns, dockColumns, dockPackages, hiddenPackages,
                    showRecentlyWatched, useWallpaper, wallpaperSeconds,
                    "material3", "dark", "liquid", "mixed", 0);
        }

        private Config(int version, String greetingName, int columns, int dockColumns,
                       List<String> dockPackages, List<String> hiddenPackages,
                       boolean showRecentlyWatched, boolean useWallpaper, int wallpaperSeconds,
                       String uiStyle, String themeMode, String glassFinish,
                       String wallpaperMode, int screensaverTimeoutSec) {
            this.version = version;
            this.greetingName = greetingName == null ? "" : greetingName;
            this.columns = columns;
            this.dockColumns = dockColumns;
            this.dockPackages = Collections.unmodifiableList(
                    new ArrayList<>(dockPackages == null ? Collections.emptyList() : dockPackages));
            this.hiddenPackages = Collections.unmodifiableList(
                    new ArrayList<>(hiddenPackages == null ? Collections.emptyList() : hiddenPackages));
            this.showRecentlyWatched = showRecentlyWatched;
            this.useWallpaper = useWallpaper;
            this.wallpaperSeconds = wallpaperSeconds;
            this.uiStyle = uiStyle;
            this.themeMode = themeMode;
            this.glassFinish = glassFinish;
            this.wallpaperMode = wallpaperMode;
            this.screensaverTimeoutSec = screensaverTimeoutSec;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Config)) return false;
            Config other = (Config) o;
            return version == other.version
                    && columns == other.columns
                    && dockColumns == other.dockColumns
                    && showRecentlyWatched == other.showRecentlyWatched
                    && useWallpaper == other.useWallpaper
                    && wallpaperSeconds == other.wallpaperSeconds
                    && screensaverTimeoutSec == other.screensaverTimeoutSec
                    && uiStyle.equals(other.uiStyle)
                    && themeMode.equals(other.themeMode)
                    && glassFinish.equals(other.glassFinish)
                    && wallpaperMode.equals(other.wallpaperMode)
                    && greetingName.equals(other.greetingName)
                    && dockPackages.equals(other.dockPackages)
                    && hiddenPackages.equals(other.hiddenPackages);
        }

        @Override
        public int hashCode() {
            return Objects.hash(version, greetingName, columns, dockColumns,
                    dockPackages, hiddenPackages, showRecentlyWatched, useWallpaper, wallpaperSeconds,
                    uiStyle, themeMode, glassFinish, wallpaperMode, screensaverTimeoutSec);
        }
    }

    private RuntimeConfig() {
    }

    static void addListener(Listener l) {
        if (l != null) LISTENERS.add(l);
    }

    static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    private static void notifyChanged(Config cfg) {
        if (LISTENERS.isEmpty() || cfg == null) return;
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                for (Listener l : LISTENERS) {
                    try {
                        l.onConfigChanged(cfg);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static Config defaults(Context c) {
        Resources res = c.getResources();
        String greeting = "";
        try {
            greeting = res.getString(R.string.greeting_name);
        } catch (Throwable ignored) {
        }
        int columns = clamp(res.getInteger(R.integer.columns), MIN_COLUMNS, MAX_COLUMNS);
        int dockColumns = clamp(res.getInteger(R.integer.dock_columns), MIN_DOCK_COLUMNS, MAX_DOCK_COLUMNS);
        List<String> dock = sanitizePackageList(
                Arrays.asList(res.getStringArray(R.array.dock_packages)), MAX_DOCK_PACKAGES);
        List<String> hidden = sanitizePackageList(
                Arrays.asList(res.getStringArray(R.array.hidden_packages)), MAX_HIDDEN_PACKAGES);
        boolean showRecent = res.getBoolean(R.bool.show_recently_watched);
        boolean useWallpaper = res.getBoolean(R.bool.use_wallpaper);
        int wpSecs = clamp(res.getInteger(R.integer.wallpaper_seconds),
                MIN_WALLPAPER_SECONDS, MAX_WALLPAPER_SECONDS);
        return new Config(SCHEMA_VERSION, sanitizeGreeting(greeting, ""),
                columns, dockColumns, dock, hidden, showRecent, useWallpaper, wpSecs);
    }

    static Config load(Context c) {
        Config def = defaults(c);
        synchronized (LOCK) {
            JSONObject obj = readJsonFileStrict(primaryFile(c));
            if (obj == null) obj = readJsonFileStrict(backupFile(c));
            if (obj == null) return def;
            try {
                return validateAndSanitize(obj, def);
            } catch (Throwable ignored) {
                return def;
            }
        }
    }

    static boolean parseWatchdogFlag(byte[] bytes) {
        return bytes != null && bytes.length == 1 && bytes[0] == (byte) '1';
    }

    static boolean watchdogEnabled(Context c) {
        if (c == null) return false;
        synchronized (LOCK) {
            return readWatchdogFlagLocked(c);
        }
    }

    static boolean setWatchdogEnabled(Context c, boolean enabled) {
        if (c == null) return false;
        synchronized (LOCK) {
            AtomicFile af = watchdogAtomicFile(c);
            FileOutputStream fos = null;
            try {
                File dir = c.getNoBackupFilesDir();
                if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
                fos = af.startWrite();
                fos.write(enabled ? (byte) '1' : (byte) '0');
                fos.flush();
                fos.getFD().sync();
                af.finishWrite(fos);
                fos = null;
                return readWatchdogFlagLocked(c) == enabled;
            } catch (Throwable ignored) {
                if (fos != null) {
                    try { af.failWrite(fos); } catch (Throwable alsoIgnored) {}
                }
                return false;
            }
        }
    }

    private static AtomicFile watchdogAtomicFile(Context c) {
        return new AtomicFile(new File(c.getNoBackupFilesDir(), WATCHDOG_FILE));
    }

    private static boolean readWatchdogFlagLocked(Context c) {
        AtomicFile af = watchdogAtomicFile(c);
        try (FileInputStream in = af.openRead()) {
            byte[] buf = new byte[2];
            int total = 0;
            while (total < buf.length) {
                int n = in.read(buf, total, buf.length - total);
                if (n < 0) break;
                total += n;
            }
            if (total != 1) return false;
            return parseWatchdogFlag(Arrays.copyOf(buf, 1));
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasOverride(Context c) {
        synchronized (LOCK) {
            return readJsonFileStrict(primaryFile(c)) != null
                    || readJsonFileStrict(backupFile(c)) != null;
        }
    }

    /** Validates and atomically persists a raw JSON string; returns null on invalid JSON or I/O error. */
    static Config save(Context c, String rawJson) {
        JSONObject obj = parseStrictObject(rawJson);
        if (obj == null) return null;
        return save(c, obj);
    }

    /** Validates and atomically persists a JSONObject override; returns null on failure. */
    static Config save(Context c, JSONObject raw) {
        if (raw == null) return null;
        Config def = defaults(c);
        Config cfg;
        try {
            cfg = validateAndSanitize(raw, def);
        } catch (Throwable ignored) {
            return null;
        }
        synchronized (LOCK) {
            if (!writeAtomic(c, cfg)) return null;
            // Queue callbacks in the same order as successful writes from the tray and server.
            notifyChanged(cfg);
            return cfg;
        }
    }

    /** Tray edits read and update under one lock. HTTP and setup remain full replacements. */
    static Config patch(Context c, JSONObject changes) {
        if (changes == null) return null;
        synchronized (LOCK) {
            try {
                return save(c, merge(load(c), changes));
            } catch (JSONException invalid) {
                return null;
            }
        }
    }

    static JSONObject merge(Config current, JSONObject changes) throws JSONException {
        JSONObject merged = toJson(current);
        Iterator<String> keys = changes.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            merged.put(key, changes.get(key));
        }
        return merged;
    }

    /** Removes persisted overrides and backup, notifies listeners, and returns defaults. */
    static Config reset(Context c) {
        Config def = defaults(c);
        synchronized (LOCK) {
            bestEffortDelete(primaryFile(c));
            bestEffortDelete(backupFile(c));
            bestEffortDelete(tmpFile(c));
            notifyChanged(def);
        }
        return def;
    }

    /**
     * Imports /data/local/tmp/rox_runtime_config.json when readable (<= 64 KB), saves atomically,
     * deletes the staging file best-effort, and notifies listeners. Tracks a signature only when
     * deletion fails (e.g., shell-owned /data/local/tmp) so the same file isn't re-applied forever.
     */
    static boolean importFromStagingIfPresent(Context c) {
        File staging = new File(STAGING_PATH);
        try {
            if (!staging.isFile() || !staging.canRead()) return false;
            long len = staging.length();
            if (len <= 0 || len > MAX_BYTES) {
                bestEffortDelete(staging);
                return false;
            }
            byte[] bytes = readBounded(staging, MAX_BYTES);
            if (bytes == null || bytes.length == 0) {
                bestEffortDelete(staging);
                return false;
            }
            long mtime = staging.lastModified();
            String sig = mtime + ":" + bytes.length + ":" + sha256Hex(bytes);
            SharedPreferences sp = c.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sig.equals(sp.getString(KEY_LAST_STAGING_SIG, ""))) {
                return false;
            }
            String raw = new String(bytes, StandardCharsets.UTF_8);
            JSONObject obj = parseStrictObject(raw);
            if (obj == null) {
                boolean deleted = bestEffortDelete(staging);
                if (deleted) sp.edit().remove(KEY_LAST_STAGING_SIG).apply();
                else sp.edit().putString(KEY_LAST_STAGING_SIG, sig).apply();
                return false;
            }
            Config saved = save(c, obj);
            boolean deleted = bestEffortDelete(staging);
            if (saved == null) return false;
            if (deleted) sp.edit().remove(KEY_LAST_STAGING_SIG).apply();
            else sp.edit().putString(KEY_LAST_STAGING_SIG, sig).apply();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---------------------------------------------------------------- pure schema helpers

    static Config fromJson(JSONObject obj, Config defaults) {
        return validateAndSanitize(obj, defaults);
    }

    static Config validateAndSanitize(JSONObject raw, Config defaults) {
        if (raw == null) return defaults;
        int defVersion = defaults.version > 0 ? defaults.version : SCHEMA_VERSION;
        int version = safeInt(raw, "version", defVersion);
        if (version < 1) version = SCHEMA_VERSION;

        String greeting = defaults.greetingName;
        if (raw.has("greeting_name") && !raw.isNull("greeting_name")) {
            Object v = raw.opt("greeting_name");
            if (v instanceof String) {
                greeting = sanitizeGreeting((String) v, defaults.greetingName);
            }
        }

        int columns = clamp(safeInt(raw, "columns", defaults.columns), MIN_COLUMNS, MAX_COLUMNS);
        int dockColumns = clamp(safeInt(raw, "dock_columns", defaults.dockColumns),
                MIN_DOCK_COLUMNS, MAX_DOCK_COLUMNS);
        List<String> dockPackages = sanitizePackages(raw, "dock_packages",
                defaults.dockPackages, MAX_DOCK_PACKAGES);
        List<String> hiddenPackages = sanitizePackages(raw, "hidden_packages",
                defaults.hiddenPackages, MAX_HIDDEN_PACKAGES);
        boolean showRecent = safeBool(raw, "show_recently_watched", defaults.showRecentlyWatched);
        boolean useWallpaper = safeBool(raw, "use_wallpaper", defaults.useWallpaper);
        int wpSecs = clamp(safeInt(raw, "wallpaper_seconds", defaults.wallpaperSeconds),
                MIN_WALLPAPER_SECONDS, MAX_WALLPAPER_SECONDS);

        return new Config(version, greeting, columns, dockColumns,
                dockPackages, hiddenPackages, showRecent, useWallpaper, wpSecs,
                choice(raw.opt("ui_style"), "material3", "ios_glass"),
                choice(raw.opt("theme_mode"), "dark", "light", "system"),
                choice(raw.opt("glass_finish"), "liquid", "frosted"),
                choice(raw.opt("wallpaper_mode"), "mixed", "own", "stock", "rox"),
                screensaverTimeout(raw.opt("screensaver_timeout_sec")));
    }

    private static String choice(Object raw, String fallback, String... alternatives) {
        for (String value : alternatives) if (value.equals(raw)) return value;
        return fallback;
    }

    // Unlike a slideshow interval, a malformed timeout must never arm a timer by rounding.
    private static int screensaverTimeout(Object raw) {
        if (!(raw instanceof Number value)) return 0;
        double seconds = value.doubleValue();
        return seconds == 120 || seconds == 300 || seconds == 600 || seconds == 900
                ? (int) seconds : 0;
    }

    static JSONObject toJson(Config cfg) {
        JSONObject out = new JSONObject();
        try {
            out.put("version", cfg.version);
            out.put("greeting_name", cfg.greetingName);
            out.put("columns", cfg.columns);
            out.put("dock_columns", cfg.dockColumns);
            JSONArray dock = new JSONArray();
            for (String p : cfg.dockPackages) dock.put(p);
            out.put("dock_packages", dock);
            JSONArray hidden = new JSONArray();
            for (String p : cfg.hiddenPackages) hidden.put(p);
            out.put("hidden_packages", hidden);
            out.put("show_recently_watched", cfg.showRecentlyWatched);
            out.put("use_wallpaper", cfg.useWallpaper);
            out.put("wallpaper_seconds", cfg.wallpaperSeconds);
            out.put("ui_style", cfg.uiStyle);
            out.put("theme_mode", cfg.themeMode);
            out.put("glass_finish", cfg.glassFinish);
            out.put("wallpaper_mode", cfg.wallpaperMode);
            out.put("screensaver_timeout_sec", cfg.screensaverTimeoutSec);
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Parses a JSON object strictly (rejects arrays, primitives, oversized text, and trailing junk). */
    static JSONObject parseStrictObject(String raw) {
        if (raw == null) return null;
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) return null;
        String trimmed = raw.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '{'
                || trimmed.charAt(trimmed.length() - 1) != '}') {
            return null;
        }
        try {
            JSONTokener tok = new JSONTokener(trimmed);
            Object value = tok.nextValue();
            if (!(value instanceof JSONObject)) return null;
            while (tok.more()) {
                char ch = tok.next();
                if (!Character.isWhitespace(ch)) return null;
            }
            return (JSONObject) value;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sanitizeGreeting(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_GREETING_LEN * 2));
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F || (ch >= 0x80 && ch <= 0x9F)
                    || ch == '\u2028' || ch == '\u2029') {
                continue;
            }
            sb.append(ch);
        }
        String clean = sb.toString().trim();
        if (clean.length() > MAX_GREETING_LEN) {
            int end = MAX_GREETING_LEN;
            if (Character.isHighSurrogate(clean.charAt(end - 1))) end--;
            clean = clean.substring(0, end).trim();
        }
        return clean;
    }

    private static List<String> sanitizePackages(JSONObject obj, String key,
                                                 List<String> fallback, int max) {
        if (!obj.has(key) || obj.isNull(key)) return fallback;
        Object raw = obj.opt(key);
        if (!(raw instanceof JSONArray)) return fallback;
        JSONArray arr = (JSONArray) raw;
        List<String> items = new ArrayList<>(Math.min(arr.length(), max));
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (el instanceof String) items.add((String) el);
        }
        return sanitizePackageList(items, max);
    }

    private static List<String> sanitizePackageList(List<String> raw, int max) {
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) continue;
            String pkg = item.trim();
            if (pkg.isEmpty() || pkg.length() > MAX_PACKAGE_LEN) continue;
            if (!PKG_PATTERN.matcher(pkg).matches()) continue;
            deduped.add(pkg);
            if (deduped.size() >= max) break;
        }
        return new ArrayList<>(deduped);
    }

    private static int safeInt(JSONObject obj, String key, int fallback) {
        if (!obj.has(key) || obj.isNull(key)) return fallback;
        Object v = obj.opt(key);
        if (!(v instanceof Number)) return fallback;
        double d = ((Number) v).doubleValue();
        if (!Double.isFinite(d)) return fallback;
        if (d >= Integer.MAX_VALUE) return Integer.MAX_VALUE;
        if (d <= Integer.MIN_VALUE) return Integer.MIN_VALUE;
        return (int) Math.round(d);
    }

    private static boolean safeBool(JSONObject obj, String key, boolean fallback) {
        if (!obj.has(key) || obj.isNull(key)) return fallback;
        Object v = obj.opt(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    // ---------------------------------------------------------------- file I/O

    private static File primaryFile(Context c) {
        return new File(c.getFilesDir(), FILE_NAME);
    }

    private static File backupFile(Context c) {
        return new File(c.getFilesDir(), BAK_NAME);
    }

    private static File tmpFile(Context c) {
        return new File(c.getFilesDir(), TMP_NAME);
    }

    private static JSONObject readJsonFileStrict(File f) {
        try {
            if (f == null || !f.isFile()) return null;
            long len = f.length();
            if (len <= 0 || len > MAX_BYTES) return null;
            byte[] bytes = readBounded(f, MAX_BYTES);
            if (bytes == null || bytes.length == 0) return null;
            return parseStrictObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readBounded(File f, int maxBytes) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean writeAtomic(Context c, Config cfg) {
        File dir = c.getFilesDir();
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        File target = primaryFile(c);
        File bak = backupFile(c);
        File tmp = tmpFile(c);
        byte[] bytes = toJson(cfg).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) return false;
        try {
            writeSynced(tmp, bytes);
            if (readJsonFileStrict(target) != null) {
                if (!target.renameTo(bak)) {
                    byte[] prev = readBounded(target, MAX_BYTES);
                    if (prev != null) writeSynced(bak, prev);
                }
            }
            if (!tmp.renameTo(target)) {
                writeSynced(target, bytes);
                bestEffortDelete(tmp);
            }
            return true;
        } catch (Throwable ignored) {
            bestEffortDelete(tmp);
            return false;
        }
    }

    private static void writeSynced(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        }
    }

    private static boolean bestEffortDelete(File f) {
        try {
            return f != null && (!f.exists() || f.delete());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(Arrays.hashCode(data));
        }
    }
}
