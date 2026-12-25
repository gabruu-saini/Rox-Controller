package com.rox.controller;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java parser & validator for TV QR pairing payloads:
 *   rox://pair?h=<tv-ip>&p=8080&otp=<base64url-otp>
 */
final class QrPairParser {
    static final int DEFAULT_HTTP_PORT = 8080;

    static final class ParsedPair {
        final String host;
        final int port;
        final String otp;

        ParsedPair(String host, int port, String otp) {
            this.host = host;
            this.port = port;
            this.otp = otp;
        }
    }

    private QrPairParser() {}

    static ParsedPair parse(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 512) return null;
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (Exception e) {
            return null;
        }
        String scheme = uri.getScheme();
        String authority = uri.getHost();
        if (scheme == null || !"rox".equals(scheme.toLowerCase(Locale.US))) return null;
        if (authority == null || !"pair".equals(authority.toLowerCase(Locale.US))) return null;
        String query = uri.getRawQuery();
        if (query == null || query.isEmpty()) return null;

        Map<String, String> params = new HashMap<>();
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = decode(kv.substring(0, eq)).toLowerCase(Locale.US);
            String v = decode(kv.substring(eq + 1)).trim();
            params.put(k, v);
        }

        String host = params.get("h");
        if (!isValidHost(host)) return null;

        int port = DEFAULT_HTTP_PORT;
        String portRaw = params.get("p");
        if (portRaw != null && !portRaw.isEmpty()) {
            try {
                port = Integer.parseInt(portRaw);
            } catch (NumberFormatException e) {
                return null;
            }
            if (port < 1 || port > 65535) return null;
        }

        String otp = params.get("otp");
        if (!isValidOtp(otp)) return null;

        return new ParsedPair(host, port, otp);
    }

    static boolean isValidHost(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) return false;
        // Reject whitespace, slashes, control chars
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if (ch <= 0x20 || ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '@') {
                return false;
            }
        }
        // Strict IPv4 validation if purely numeric + dots
        if (host.matches("[0-9.]+")) {
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3) return false;
                int v;
                try {
                    v = Integer.parseInt(p);
                } catch (NumberFormatException e) {
                    return false;
                }
                if (v < 0 || v > 255) return false;
            }
            return true;
        }
        // Reject invalid hostnames (leading/trailing dot or invalid chars)
        return host.matches("[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?");
    }

    static boolean isValidOtp(String otp) {
        if (otp == null || otp.length() < 12 || otp.length() > 64) return false;
        for (int i = 0; i < otp.length(); i++) {
            char ch = otp.charAt(i);
            boolean ok = (ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '-' || ch == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** Older v0.11.0 TVs lack /api/pair/otp (HTTP 404) and should fall back to TV Allow/Deny prompt. */
    static boolean shouldFallbackToPrompt(int httpCode) {
        return httpCode == 404;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }
}
