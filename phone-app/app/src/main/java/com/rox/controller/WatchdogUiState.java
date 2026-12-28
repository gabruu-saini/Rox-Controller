package com.rox.controller;

import org.json.JSONObject;

/**
 * Pure presentation mapper for {@code GET/POST /api/watchdog} responses.
 * Rejects malformed flags and untrusted status strings. Zero Android dependencies.
 */
final class WatchdogUiState {
    static final String FALLBACK_MSG = "Unavailable · tvd isn’t running. Home won’t be changed.";
    static final String EXPLANATION = "Keep Rox as Home and allow auto-start where supported. Turn off before choosing another Home.";

    final boolean checked;
    final boolean canChange;
    final String badge;
    final String detail;
    final String statusCode;

    WatchdogUiState(boolean checked, boolean canChange, String badge, String detail, String statusCode) {
        this.checked = checked;
        this.canChange = canChange;
        this.badge = badge == null ? "" : badge;
        this.detail = detail == null ? "" : detail;
        this.statusCode = statusCode == null ? "" : statusCode;
    }

    static WatchdogUiState loading() {
        return new WatchdogUiState(false, false, "Checking…", EXPLANATION, "loading");
    }

    static WatchdogUiState unpaired() {
        return new WatchdogUiState(false, false, "Pair the TV first", EXPLANATION, "unpaired");
    }

    static WatchdogUiState from(TvApi.ApiResponse response) {
        if (response == null) {
            return new WatchdogUiState(false, false, "Can’t reach TV", EXPLANATION, "unreachable");
        }
        if (response.code == 404) {
            return new WatchdogUiState(false, false, "Update the TV launcher", EXPLANATION, "old_launcher");
        }
        if (response.code == 401) {
            return unpaired();
        }
        if (response.code == 0) {
            return new WatchdogUiState(false, false, "Can’t reach TV", EXPLANATION, "unreachable");
        }
        JSONObject o = response.json;
        if (o == null) {
            return new WatchdogUiState(false, false, "Check failed", EXPLANATION, "error");
        }
        if (response.code == 503 || "tvd_unavailable_fallback".equals(o.optString("status"))) {
            boolean enabled = o.opt("enabled") instanceof Boolean b && b;
            if ("sync_pending".equals(o.optString("status"))) {
                return new WatchdogUiState(enabled, true, "Sync pending",
                        "Waiting for TV confirmation. " + EXPLANATION, "sync_pending");
            }
            // Allow turning off a previously saved choice even when tvd is unavailable.
            return new WatchdogUiState(enabled, enabled, FALLBACK_MSG, EXPLANATION, "tvd_unavailable_fallback");
        }
        if (response.code != 200) {
            String err = o.optString("error", "");
            if ("not_paired".equals(err)) return unpaired();
            return new WatchdogUiState(false, true, "Check failed",
                    "TV rejected the request. " + EXPLANATION, "error");
        }
        if (!(o.opt("ok") instanceof Boolean okFlag) || !okFlag) {
            return new WatchdogUiState(false, true, "Check failed", EXPLANATION, "error");
        }
        Object enabledRaw = o.opt("enabled");
        if (!(enabledRaw instanceof Boolean enabled)) {
            return new WatchdogUiState(false, false, "Check failed", EXPLANATION, "malformed");
        }
        boolean active = o.opt("active") instanceof Boolean a && a;
        String status = sanitizeStatus(o.optString("status", ""));
        String lastResult = sanitizeResult(o.optString("last_result", "never"));
        String autoStart = sanitizeFeature(o.optString("auto_start", "unknown"));
        long restores = Math.max(0L, o.optLong("restores_count", 0L));
        String lastCheckText = o.isNull("last_check") ? "Never" : formatCheck(o.optLong("last_check", 0L));

        if ("tvd_unavailable_fallback".equals(status)) {
            return new WatchdogUiState(enabled, enabled, FALLBACK_MSG, EXPLANATION, status);
        }
        if ("sync_pending".equals(status)) {
            return new WatchdogUiState(enabled, true, "Sync pending",
                    "Waiting for TV confirmation. " + EXPLANATION, status);
        }

        String badge;
        if (!enabled) {
            badge = "Off";
        } else if (!active) {
            badge = "Sync pending";
        } else if ("error".equals(lastResult) || "denied".equals(lastResult)) {
            badge = "Check failed";
        } else if ("unsupported".equals(autoStart)) {
            badge = "Active · Auto-start unsupported";
        } else {
            badge = "Active";
        }
        String stats = "Last check: " + lastCheckText + " · Repairs: " + restores
                + (lastResult.equals("never") || lastResult.equals("unavailable") ? "" : " · " + humanResult(lastResult));
        return new WatchdogUiState(enabled, true, badge, stats + "\n" + EXPLANATION, status);
    }

    private static String sanitizeStatus(String s) {
        return switch (s) {
            case "off", "active", "sync_pending", "tvd_unavailable_fallback" -> s;
            default -> "unknown";
        };
    }

    private static String sanitizeFeature(String s) {
        return switch (s) {
            case "ok", "missing", "unsupported", "denied", "error" -> s;
            default -> "unknown";
        };
    }

    private static String sanitizeResult(String s) {
        return switch (s) {
            case "ok", "partial", "unsupported", "home_restored", "auto_start_restored",
                 "both_restored", "denied", "error", "never", "unavailable" -> s;
            default -> "unknown";
        };
    }

    private static String humanResult(String r) {
        return switch (r) {
            case "ok" -> "OK";
            case "partial" -> "Partial";
            case "unsupported" -> "Unsupported";
            case "home_restored" -> "Home restored";
            case "auto_start_restored" -> "Auto-start restored";
            case "both_restored" -> "Home & auto-start restored";
            case "denied" -> "Denied by TV";
            case "error" -> "Error";
            default -> "Unknown";
        };
    }

    private static String formatCheck(long epochMs) {
        if (epochMs <= 0L) return "Never";
        long ageSec = Math.max(0L, (System.currentTimeMillis() - epochMs) / 1000L);
        if (ageSec < 60L) return ageSec + "s ago";
        if (ageSec < 3600L) return (ageSec / 60L) + "m ago";
        return (ageSec / 3600L) + "h ago";
    }
}
