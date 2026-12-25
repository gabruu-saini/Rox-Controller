package com.rox.controller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-telemetry, unauthenticated GitHub Releases update checker with pure-Java seams
 * for semver comparison, release-notes parsing, 24h throttling, mute state, SHA-256 checking,
 * and TV-launcher version-behind detection.
 */
final class AppUpdateChecker {
    static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/gabruu-saini/Rox-Controller/releases/latest";
    static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;

    static final String PREF_LAST_CHECK_MS = "update_last_check_ms";
    static final String PREF_IGNORED_VERSION = "update_ignored_version";
    static final String PREF_IGNORE_FOREVER = "update_ignore_forever";

    private static final Pattern SEMVER_PART = Pattern.compile("^[vV]?(\\d+(?:\\.\\d+)*)(?:[-+].*)?$");
    private static final Pattern SHA256_LINE = Pattern.compile("^([0-9a-fA-F]{64})\\s+\\*?(.+)$");
    private static final Pattern COMMIT_HASH_PARENS = Pattern.compile("\\s*\\([0-9a-f]{7,40}\\)");

    interface HttpGet {
        String get(String url) throws IOException;
    }

    interface Clock {
        long nowMs();
    }

    interface Prefs {
        long getLong(String key, long def);
        void putLong(String key, long val);
        String getString(String key, String def);
        void putString(String key, String val);
        boolean getBoolean(String key, boolean def);
        void putBoolean(String key, boolean val);
    }

    static final class ReleaseInfo {
        final String tagName;
        final String htmlUrl;
        final String body;
        final String apkName;
        final String apkUrl;
        final String sha256SumsUrl;
        final ReleaseNotes notes;

        ReleaseInfo(String tagName, String htmlUrl, String body,
                    String apkName, String apkUrl, String sha256SumsUrl) {
            this.tagName = tagName == null ? "" : tagName.trim();
            this.htmlUrl = htmlUrl == null ? "" : htmlUrl.trim();
            this.body = body == null ? "" : body;
            this.apkName = apkName == null ? "" : apkName.trim();
            this.apkUrl = apkUrl == null ? "" : apkUrl.trim();
            this.sha256SumsUrl = sha256SumsUrl == null ? "" : sha256SumsUrl.trim();
            this.notes = parseReleaseNotes(this.body);
        }
    }

    static final class ReleaseNotes {
        final String friendlySummary;
        final String fullDetails;

        ReleaseNotes(String friendlySummary, String fullDetails) {
            this.friendlySummary = friendlySummary == null ? "" : friendlySummary.trim();
            this.fullDetails = fullDetails == null ? "" : fullDetails.trim();
        }
    }

    enum Status {
        UPDATE_AVAILABLE,
        UP_TO_DATE,
        THROTTLED,
        IGNORED_VERSION,
        MUTED_FOREVER,
        ERROR
    }

    static final class CheckResult {
        final Status status;
        final ReleaseInfo release;
        final String error;

        CheckResult(Status status, ReleaseInfo release, String error) {
            this.status = status;
            this.release = release;
            this.error = error == null ? "" : error;
        }
    }

    private final HttpGet http;
    private final Clock clock;
    private final Prefs prefs;

    AppUpdateChecker(Prefs prefs) {
        this(AppUpdateChecker::defaultHttpGet, System::currentTimeMillis, prefs);
    }

    AppUpdateChecker(HttpGet http, Clock clock, Prefs prefs) {
        this.http = http;
        this.clock = clock;
        this.prefs = prefs;
    }

    boolean isIgnoredForever() {
        return prefs.getBoolean(PREF_IGNORE_FOREVER, false);
    }

    void setIgnoreForever(boolean ignoreForever) {
        prefs.putBoolean(PREF_IGNORE_FOREVER, ignoreForever);
    }

    void ignoreOnce(String tagName) {
        if (tagName != null && !tagName.trim().isEmpty()) {
            prefs.putString(PREF_IGNORED_VERSION, tagName.trim());
        }
    }

    String getIgnoredVersion() {
        return prefs.getString(PREF_IGNORED_VERSION, "");
    }

    /** Checks GitHub Releases (unauthenticated, zero telemetry). Respects mute & 24h throttle when !manual. */
    CheckResult checkForUpdate(String currentVersion, boolean manual) {
        if (!manual && isIgnoredForever()) {
            return new CheckResult(Status.MUTED_FOREVER, null, "");
        }
        long now = clock.nowMs();
        long last = prefs.getLong(PREF_LAST_CHECK_MS, 0L);
        if (!manual && last > 0L && now >= last && (now - last) < CHECK_INTERVAL_MS) {
            return new CheckResult(Status.THROTTLED, null, "");
        }

        try {
            String json = http.get(LATEST_RELEASE_URL);
            prefs.putLong(PREF_LAST_CHECK_MS, now);
            ReleaseInfo info = parseReleaseJson(json);
            if (info == null) {
                return new CheckResult(Status.UP_TO_DATE, null, "");
            }
            if (!isNewer(info.tagName, currentVersion)) {
                return new CheckResult(Status.UP_TO_DATE, info, "");
            }
            if (!manual && info.tagName.equalsIgnoreCase(getIgnoredVersion())) {
                return new CheckResult(Status.IGNORED_VERSION, info, "");
            }
            return new CheckResult(Status.UPDATE_AVAILABLE, info, "");
        } catch (Exception e) {
            String msg = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? e.getClass().getSimpleName()
                    : e.getMessage().trim();
            return new CheckResult(Status.ERROR, null, msg);
        }
    }

    /** Parses GitHub latest release JSON. Ignores drafts, prereleases, and non-HTTPS asset URLs. */
    static ReleaseInfo parseReleaseJson(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
                return null;
            }
            String tag = obj.optString("tag_name", "").trim();
            if (tag.isEmpty() || parseSemver(tag) == null) {
                return null;
            }
            String htmlUrl = obj.optString("html_url", "").trim();
            if (!htmlUrl.isEmpty() && !htmlUrl.startsWith("https://")) {
                htmlUrl = "";
            }
            String body = obj.optString("body", "");
            String apkName = "";
            String apkUrl = "";
            String sumsUrl = "";

            JSONArray assets = obj.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String name = a.optString("name", "").trim();
                    String url = a.optString("browser_download_url", "").trim();
                    if (!url.startsWith("https://")) continue;
                    if (name.startsWith("RoxController-") && name.endsWith(".apk")
                            && !name.startsWith("RoxControllerTV-")) {
                        apkName = name;
                        apkUrl = url;
                    } else if ("SHA256SUMS.txt".equals(name)) {
                        sumsUrl = url;
                    }
                }
            }
            return new ReleaseInfo(tag, htmlUrl, body, apkName, apkUrl, sumsUrl);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parses a strict numeric semver string (ignoring leading {@code v} and trailing {@code -suffix}/{@code +build}).
     * Returns {@code null} if malformed.
     */
    static int[] parseSemver(String raw) {
        if (raw == null) return null;
        Matcher m = SEMVER_PART.matcher(raw.trim());
        if (!m.matches()) return null;
        String[] parts = m.group(1).split("\\.");
        int[] nums = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                nums[i] = Integer.parseInt(parts[i]);
            }
            return nums;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Compares two semver strings: -1 if a < b, 0 if equal, 1 if a > b, null if either is malformed. */
    static Integer compareSemver(String a, String b) {
        int[] pa = parseSemver(a);
        int[] pb = parseSemver(b);
        if (pa == null || pb == null) return null;
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    static boolean isNewer(String candidate, String current) {
        Integer cmp = compareSemver(candidate, current);
        return cmp != null && cmp > 0;
    }

    /** Returns true only when TV reports a valid semver strictly older than targetTvVersion. */
    static boolean isTvOutdated(String tvReportedVersion, String targetTvVersion) {
        if (tvReportedVersion == null || tvReportedVersion.trim().isEmpty()) return false;
        if (targetTvVersion == null || targetTvVersion.trim().isEmpty()) return false;
        return isNewer(targetTvVersion, tvReportedVersion);
    }

    /** Returns true only when an active TV daemon reports a valid semver strictly older than targetTvdVersion. */
    static boolean isTvdOutdated(String tvdReportedVersion, String targetTvdVersion) {
        if (tvdReportedVersion == null || tvdReportedVersion.trim().isEmpty()) return false;
        if (targetTvdVersion == null || targetTvdVersion.trim().isEmpty()) return false;
        return isNewer(targetTvdVersion, tvdReportedVersion);
    }

    /** True if either the TV launcher APK or active TV daemon binary is behind the bundled target. */
    static boolean isTvOrTvdOutdated(
            String tvReportedVersion, String targetTvVersion,
            String tvdReportedVersion, String targetTvdVersion) {
        return isTvOutdated(tvReportedVersion, targetTvVersion)
                || isTvdOutdated(tvdReportedVersion, targetTvdVersion);
    }

    /**
     * Builds two-tier release notes:
     * friendly summary from {@code ## What's New} (or top-level bullet fallback) + full technical details.
     */
    static ReleaseNotes parseReleaseNotes(String body) {
        String raw = body == null ? "" : body.replace("\r\n", "\n").trim();
        if (raw.isEmpty()) {
            return new ReleaseNotes("Bug fixes and performance improvements.", "No release notes provided.");
        }

        String[] lines = raw.split("\n");
        StringBuilder whatsNew = new StringBuilder();
        boolean inWhatsNew = false;
        boolean sawWhatsNew = false;

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.matches("^#{1,3}\\s+.*")) {
                String heading = trimmed.replaceFirst("^#{1,3}\\s+", "").toLowerCase(Locale.US);
                if (heading.contains("what's new") || heading.contains("whats new")) {
                    inWhatsNew = true;
                    sawWhatsNew = true;
                    continue;
                } else if (inWhatsNew) {
                    break;
                }
            }
            if (inWhatsNew && !trimmed.isEmpty()) {
                String cleaned = cleanMarkdownLine(trimmed);
                if (!cleaned.isEmpty()) {
                    if (whatsNew.length() > 0) whatsNew.append('\n');
                    whatsNew.append(cleaned);
                }
            }
        }

        if (sawWhatsNew && whatsNew.length() > 0) {
            return new ReleaseNotes(whatsNew.toString(), raw);
        }

        // Fallback: first 4 top-level bullet points stripped of noisy markdown/commit hashes.
        List<String> fallback = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                String cleaned = cleanMarkdownLine(trimmed);
                if (!cleaned.isEmpty()) {
                    fallback.add(cleaned);
                    if (fallback.size() >= 4) break;
                }
            }
        }
        String summary = fallback.isEmpty()
                ? cleanMarkdownLine(lines[0])
                : String.join("\n", fallback);
        if (summary.isEmpty()) summary = "Bug fixes and performance improvements.";
        return new ReleaseNotes(summary, raw);
    }

    private static String cleanMarkdownLine(String line) {
        String s = line.trim();
        if (s.startsWith("- ") || s.startsWith("* ")) {
            s = "• " + s.substring(2).trim();
        }
        s = s.replace("**", "").replace("`", "");
        s = COMMIT_HASH_PARENS.matcher(s).replaceAll("");
        return s.trim();
    }

    /** Extracts the expected 64-char hex SHA-256 for {@code filename} from {@code SHA256SUMS.txt}. */
    static String parseExpectedSha256(String sumsTxt, String filename) {
        if (sumsTxt == null || filename == null || filename.trim().isEmpty()) return null;
        String target = filename.trim();
        for (String line : sumsTxt.replace("\r\n", "\n").split("\n")) {
            Matcher m = SHA256_LINE.matcher(line.trim());
            if (!m.matches()) continue;
            String hash = m.group(1).toLowerCase(Locale.US);
            String entry = m.group(2).trim();
            int slash = Math.max(entry.lastIndexOf('/'), entry.lastIndexOf('\\'));
            if (slash >= 0) entry = entry.substring(slash + 1);
            if (target.equals(entry)) {
                return hash;
            }
        }
        return null;
    }

    /** Constant-time SHA-256 digest verification using {@link MessageDigest#isEqual}. */
    static boolean verifySha256ConstantTime(byte[] actualDigest, String expectedHex) {
        if (actualDigest == null || actualDigest.length != 32 || expectedHex == null) return false;
        byte[] expected = hexToBytes(expectedHex.trim());
        if (expected == null || expected.length != 32) return false;
        return MessageDigest.isEqual(actualDigest, expected);
    }

    private static byte[] hexToBytes(String hex) {
        if (hex.length() != 64) return null;
        byte[] out = new byte[32];
        for (int i = 0; i < 64; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i / 2] = (byte) ((hi << 4) + lo);
        }
        return out;
    }

    private static String defaultHttpGet(String urlStr) throws IOException {
        if (urlStr == null || !urlStr.startsWith("https://")) {
            throw new IOException("Only HTTPS update URLs are allowed");
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6_000);
            conn.setReadTimeout(8_000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "RoxController");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("GitHub API returned HTTP " + code);
            }
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 2 * 1024 * 1024) {
                        throw new IOException("Response exceeded safe size limit");
                    }
                    bo.write(buf, 0, n);
                }
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
