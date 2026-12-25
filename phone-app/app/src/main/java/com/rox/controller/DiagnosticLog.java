package com.rox.controller;

import java.util.ArrayDeque;

/** Session-only diagnostics. Callers supply operation names and status codes, never raw responses. */
final class DiagnosticLog {
    private static final int LIMIT = 40;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private String tv = "unknown", daemon = "unknown";

    synchronized void event(String value) {
        String safe = DiagnosticRedactor.redact(value);
        if (safe.length() > 200) safe = safe.substring(0, 200);
        if (safe.equals(events.peekLast())) return;
        if (events.size() == LIMIT) events.removeFirst();
        events.addLast(safe);
    }

    synchronized void versions(String launcher, String tvd) {
        tv = version(launcher);
        daemon = version(tvd);
    }

    static String version(String value) {
        return value != null && value.matches("v?\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}") ? value : "unknown";
    }

    synchronized String report() {
        return DiagnosticRedactor.redact("Rox Controller " + BuildConfig.VERSION_NAME
                + "\nTV launcher: " + tv + "\ntvd: " + daemon
                + "\n\nRecent events (this session)\n" + String.join("\n", events));
    }
}
