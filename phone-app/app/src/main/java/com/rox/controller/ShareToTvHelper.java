package com.rox.controller;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java URL extractor, strict security validator, and router for Universal Share-to-TV.
 * Allows ONLY {@code http://} and {@code https://} URLs with valid hostnames and zero shell
 * metacharacters, routing YouTube links to the TV video player and other links to the TV browser.
 */
final class ShareToTvHelper {
    enum Route {
        YOUTUBE,
        WEB,
        REJECTED
    }

    static final class ShareTarget {
        final Route route;
        final String url;
        final String error;

        ShareTarget(Route route, String url, String error) {
            this.route = route;
            this.url = url == null ? "" : url;
            this.error = error == null ? "" : error;
        }
    }

    private static final int MAX_URL_LEN = 2048;
    private static final Pattern HTTP_URL_PAT = Pattern.compile("(?i)https?://[^\\s\"']+");
    private static final Pattern DISALLOWED_SCHEME_PAT = Pattern.compile(
            "(?i)\\b(?:file|javascript|intent|content|data|vbscript|blob):");
    private static final Pattern SHELL_META_PAT = Pattern.compile("[`$;|<>\\\\\"']");
    private static final Pattern HOST_LABEL_PAT = Pattern.compile("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$");

    static ShareTarget classify(String sharedText) {
        if (sharedText == null || sharedText.trim().isEmpty()) {
            return new ShareTarget(Route.REJECTED, "", "No link found in shared text.");
        }
        String raw = sharedText.trim();
        if (hasNonWhitespaceControlChars(raw)) {
            return new ShareTarget(Route.REJECTED, "", "Shared link contains invalid control characters.");
        }
        Matcher m = HTTP_URL_PAT.matcher(raw);
        if (!m.find()) {
            if (DISALLOWED_SCHEME_PAT.matcher(raw).find()) {
                return new ShareTarget(Route.REJECTED, "", "Only http:// and https:// links can be opened on TV.");
            }
            return new ShareTarget(Route.REJECTED, "", "No valid http:// or https:// link found.");
        }
        String candidate = stripTrailingPunctuation(m.group());
        if (!isSafeHttpUrl(candidate)) {
            return new ShareTarget(Route.REJECTED, "", "Link rejected for safety (invalid host or disallowed characters).");
        }
        if (isYouTubeHost(extractHost(candidate))) {
            return new ShareTarget(Route.YOUTUBE, candidate, "");
        }
        return new ShareTarget(Route.WEB, candidate, "");
    }

    static boolean isSafeHttpUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > MAX_URL_LEN) return false;
        if (hasControlChars(url) || containsWhitespace(url)) return false;
        if (url.contains("&&") || SHELL_META_PAT.matcher(url).find()) return false;
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) return false;
            String sl = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(sl) && !"https".equals(sl)) return false;
            if (uri.getRawUserInfo() != null) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            return isValidHostnameOrIp(host);
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isYouTubeHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("youtube.com")
                || h.equals("www.youtube.com")
                || h.equals("m.youtube.com")
                || h.equals("music.youtube.com")
                || h.equals("youtu.be")
                || h.equals("www.youtu.be");
    }

    private static String extractHost(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    private static String stripTrailingPunctuation(String s) {
        int end = s.length();
        while (end > 0) {
            char ch = s.charAt(end - 1);
            if (ch == '.' || ch == ',' || ch == '!' || ch == '?' || ch == ')' || ch == ']' || ch == '}' || ch == ':') {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }

    private static boolean hasNonWhitespaceControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if ((ch < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') || ch == 0x7F) return true;
        }
        return false;
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7F) return true;
        }
        return false;
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return true;
        }
        return false;
    }

    private static boolean isValidHostnameOrIp(String host) {
        if (host.length() > 253 || host.endsWith(".")) return false;
        if (host.contains(".")) {
            String[] labels = host.split("\\.", -1);
            for (String label : labels) {
                if (!HOST_LABEL_PAT.matcher(label).matches()) return false;
            }
            return true;
        }
        return HOST_LABEL_PAT.matcher(host).matches() && !"localhost".equalsIgnoreCase(host);
    }

    private ShareToTvHelper() {}
}
