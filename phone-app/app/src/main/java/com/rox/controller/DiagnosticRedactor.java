package com.rox.controller;

import java.util.regex.Pattern;

/** Defense in depth for outbound diagnostics. Never collect secrets in the first place. */
final class DiagnosticRedactor {
    private static final String HIDDEN = "<REDACTED>";
    private static final Pattern PEM = Pattern.compile(
            "(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)");
    private static final Pattern PAIR = Pattern.compile("(?i)rox://pair\\?[^\\s\"'<>]+");
    private static final Pattern QUERY = Pattern.compile("(?i)([?&](?:t|key|otp|token|api_key)=)[^&#\\s\"'<>]+");
    private static final Pattern BEARER = Pattern.compile("(?i)(\\bBearer\\s+)[^\\s,;\"'<>]+");
    private static final String FIELD = "(?i)(\\b(?:x-rox-token|x-token|x-tvd-secret|authorization|"
            + "x-api-key|tvd_secret|token|api_?key|gemini_key|ai_key_[\\w-]+|password|adb_keys?)"
            + "[\"']?\\s*[:=]\\s*)";
    private static final Pattern DOUBLE_QUOTED = Pattern.compile(FIELD + "\"(?:[^\"\\\\]++|\\\\.)*+\"");
    private static final Pattern SINGLE_QUOTED = Pattern.compile(FIELD + "'(?:[^'\\\\]++|\\\\.)*+'");
    private static final Pattern JSON_SCALAR = Pattern.compile(FIELD + "(?:-?[0-9.]+|true|false|null)(?=\\s*[,}])");
    private static final Pattern PLAIN = Pattern.compile(FIELD + "(?:Bearer\\s+)?[^\\s,;\"'&}\\]]+");
    private static final Pattern KEY = Pattern.compile(
            "(?i)(?:AIza|sk-ant-|sk-or-|gsk_|sk-|ghp_|github[_]pat_|enc:v1:)[\\w./+=:~-]+");
    // An Android RSA adb_keys entry is a long, unbroken base64 string, often followed by user@host.
    private static final Pattern ADB = Pattern.compile(
            "(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{128,}+={0,2}(?:[ \\t]+[^\\s\"']+@[^\\s\"']+)?");
    private static final Pattern IP = Pattern.compile(
            "(?<!\\d)(?:192\\.168|10\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[01])|169\\.254)"
                    + "\\.\\d{1,3}\\.\\d{1,3}(?!\\d)");
    private static final Pattern MAC = Pattern.compile("(?i)\\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\\b");

    private DiagnosticRedactor() {}

    static String redact(String input) {
        if (input == null || input.isEmpty()) return "";
        String s = PEM.matcher(input.replace("\\/", "/")).replaceAll(HIDDEN);
        s = PAIR.matcher(s).replaceAll(HIDDEN);
        s = QUERY.matcher(s).replaceAll("$1" + HIDDEN);
        s = ADB.matcher(s).replaceAll(HIDDEN);
        s = DOUBLE_QUOTED.matcher(s).replaceAll("$1\"" + HIDDEN + "\"");
        s = SINGLE_QUOTED.matcher(s).replaceAll("$1'" + HIDDEN + "'");
        s = JSON_SCALAR.matcher(s).replaceAll("$1\"" + HIDDEN + "\"");
        s = PLAIN.matcher(s).replaceAll("$1" + HIDDEN);
        s = BEARER.matcher(s).replaceAll("$1" + HIDDEN);
        s = KEY.matcher(s).replaceAll(HIDDEN);
        s = IP.matcher(s).replaceAll("<REDACTED_IP>");
        return MAC.matcher(s).replaceAll("<REDACTED_MAC>");
    }
}
