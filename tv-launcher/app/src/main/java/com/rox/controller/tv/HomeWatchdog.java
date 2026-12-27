package com.rox.controller.tv;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Coordinates durable user consent (in {@link RuntimeConfig}) with the native {@code tvd}
 * watchdog over loopback. Shared single instance for both Phone API and TV SettingsTray.
 * Never holds {@link RuntimeConfig}'s lock during socket or shell I/O.
 */
final class HomeWatchdog {
    interface Store {
        boolean read();
        boolean write(boolean on);
    }

    interface Bridge {
        TvdClient.Result get();
        TvdClient.Result set(boolean on);
    }

    static final class Reply {
        final int code;
        final JSONObject body;

        Reply(int code, JSONObject body) {
            this.code = code;
            this.body = body;
        }
    }

    private static volatile HomeWatchdog shared;

    static HomeWatchdog shared() {
        return shared;
    }

    static void installShared(HomeWatchdog instance) {
        shared = instance;
    }

    static void clearShared(HomeWatchdog instance) {
        if (shared == instance) {
            shared = null;
        }
    }

    private final Store store;
    private final Bridge bridge;

    HomeWatchdog(Store store, Bridge bridge) {
        this.store = store;
        this.bridge = bridge;
    }

    synchronized Reply status() {
        boolean desired = store.read();
        TvdClient.Result res = bridge.get();
        if (res == null || !res.handled || res.code == 404 || res.code == 0) {
            return new Reply(200, fallbackJson(desired, true, null));
        }
        if (res.code == 503) {
            JSONObject parsed = parseObj(res.body);
            if (parsed != null && "tvd_unavailable_fallback".equals(parsed.optString("status"))) {
                return new Reply(200, fallbackJson(desired, true, null));
            }
            return new Reply(503, syncPendingJson(desired, "tvd_unavailable_fallback"));
        }
        if (!res.ok) {
            return new Reply(res.code >= 400 ? res.code : 503,
                    errorJson(mapErrorCode(res.code, res.body)));
        }
        JSONObject live = parseObj(res.body);
        if (live == null) {
            return new Reply(200, fallbackJson(desired, true, null));
        }
        return new Reply(200, mergePublicState(desired, live));
    }

    synchronized Reply setEnabled(boolean on) {
        if (on) {
            // Preflight capability before persisting opt-in consent.
            TvdClient.Result pre = bridge.get();
            if (pre == null || !pre.handled || pre.code == 404 || pre.code == 0) {
                return new Reply(503, fallbackJson(store.read(), false, "tvd_unavailable_fallback"));
            }
            if (pre.code == 503) {
                return new Reply(503, fallbackJson(store.read(), false, "tvd_unavailable_fallback"));
            }
            if (!pre.ok) {
                return new Reply(pre.code >= 400 ? pre.code : 503,
                        errorJson(mapErrorCode(pre.code, pre.body)));
            }
            if (!store.write(true)) {
                return new Reply(500, errorJson("save_failed"));
            }
            TvdClient.Result setRes = bridge.set(true);
            if (setRes == null || !setRes.handled || setRes.code == 404 || setRes.code == 0) {
                return new Reply(503, syncPendingJson(true, "sync_pending"));
            }
            if (!setRes.ok) {
                return new Reply(503, syncPendingJson(true, "sync_pending"));
            }
            JSONObject live = parseObj(setRes.body);
            if (live == null || !Boolean.TRUE.equals(live.opt("enabled"))) {
                return new Reply(503, syncPendingJson(true, "sync_pending"));
            }
            return new Reply(200, mergePublicState(true, live));
        }

        // Always allow revocation of stored ON, even when tvd is offline or absent.
        if (!store.write(false)) {
            return new Reply(500, errorJson("save_failed"));
        }
        TvdClient.Result setRes = bridge.set(false);
        if (setRes == null || !setRes.handled || setRes.code == 404 || setRes.code == 0) {
            return new Reply(200, fallbackJson(false, true, null));
        }
        if (setRes.code == 503) {
            JSONObject parsed = parseObj(setRes.body);
            if (parsed != null && "tvd_unavailable_fallback".equals(parsed.optString("status"))) {
                return new Reply(200, fallbackJson(false, true, null));
            }
            return new Reply(503, syncPendingJson(false, "sync_pending"));
        }
        if (!setRes.ok) {
            return new Reply(503, syncPendingJson(false, "sync_pending"));
        }
        JSONObject live = parseObj(setRes.body);
        if (live == null) {
            return new Reply(503, syncPendingJson(false, "sync_pending"));
        }
        if (Boolean.TRUE.equals(live.opt("enabled")) || "sync_pending".equals(live.optString("status"))) {
            return new Reply(503, syncPendingJson(false, "sync_pending"));
        }
        return new Reply(200, mergePublicState(false, live));
    }

    /** One-shot reconciliation after hybrid boot/adoption. Only sends when live disagrees. */
    synchronized void reconcile() {
        boolean desired = store.read();
        TvdClient.Result cur = bridge.get();
        if (cur == null || !cur.handled || !cur.ok) {
            return;
        }
        JSONObject live = parseObj(cur.body);
        if (live == null || !(live.opt("enabled") instanceof Boolean)) {
            return;
        }
        boolean liveEnabled = (Boolean) live.opt("enabled");
        if (liveEnabled != desired) {
            bridge.set(desired);
        }
    }

    static JSONObject mergePublicState(boolean desired, JSONObject live) {
        JSONObject out = new JSONObject();
        try {
            boolean liveEnabled = Boolean.TRUE.equals(live.opt("enabled"));
            String liveStatus = live.optString("status", liveEnabled ? "active" : "off");
            boolean matched = liveEnabled == desired;
            boolean active = matched && desired && Boolean.TRUE.equals(live.opt("active"));
            String status;
            if (!matched) {
                status = "sync_pending";
            } else if ("sync_pending".equals(liveStatus) || "active".equals(liveStatus) || "off".equals(liveStatus)) {
                status = liveStatus;
            } else {
                status = desired ? "active" : "off";
            }
            Object lastCheck = live.isNull("last_check") ? JSONObject.NULL : live.opt("last_check");
            long restores = Math.max(0L, live.optLong("restores_count", 0L));
            out.put("ok", true)
                    .put("enabled", desired)
                    .put("active", active)
                    .put("status", status)
                    .put("last_check", lastCheck == null ? JSONObject.NULL : lastCheck)
                    .put("restores_count", restores)
                    .put("last_result", sanitizeResult(live.optString("last_result", "never")))
                    .put("home", sanitizeFeature(live.optString("home", "unknown")))
                    .put("auto_start", sanitizeFeature(live.optString("auto_start", "unknown")));
        } catch (JSONException ignored) {
        }
        return out;
    }

    static JSONObject fallbackJson(boolean enabled, boolean ok, String error) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", ok);
            if (error != null) out.put("error", error);
            out.put("enabled", enabled)
                    .put("active", false)
                    .put("status", "tvd_unavailable_fallback")
                    .put("last_check", JSONObject.NULL)
                    .put("restores_count", 0)
                    .put("last_result", "unavailable")
                    .put("home", "unknown")
                    .put("auto_start", "unknown");
        } catch (JSONException ignored) {
        }
        return out;
    }

    static JSONObject syncPendingJson(boolean enabled, String error) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false)
                    .put("error", error)
                    .put("enabled", enabled)
                    .put("active", false)
                    .put("status", "sync_pending")
                    .put("last_check", JSONObject.NULL)
                    .put("restores_count", 0)
                    .put("last_result", "unavailable")
                    .put("home", "unknown")
                    .put("auto_start", "unknown");
        } catch (JSONException ignored) {
        }
        return out;
    }

    static JSONObject errorJson(String code) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false).put("error", code);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static String mapErrorCode(int code, String body) {
        JSONObject parsed = parseObj(body);
        if (parsed != null) {
            String err = parsed.optString("error", "");
            switch (err) {
                case "invalid_request":
                case "not_paired":
                case "forbidden":
                case "method_not_allowed":
                case "too_large":
                case "unsupported_type":
                case "save_failed":
                case "tvd_unavailable_fallback":
                case "sync_pending":
                    return err;
                default:
                    break;
            }
        }
        return switch (code) {
            case 400 -> "invalid_request";
            case 401 -> "not_paired";
            case 403 -> "forbidden";
            case 405 -> "method_not_allowed";
            case 413 -> "too_large";
            case 415 -> "unsupported_type";
            case 500 -> "save_failed";
            default -> "tvd_unavailable_fallback";
        };
    }

    private static String sanitizeFeature(String raw) {
        return switch (raw) {
            case "ok", "missing", "unsupported", "denied", "error" -> raw;
            default -> "unknown";
        };
    }

    private static String sanitizeResult(String raw) {
        return switch (raw) {
            case "ok", "partial", "unsupported", "home_restored", "auto_start_restored",
                 "both_restored", "denied", "error", "never", "unavailable" -> raw;
            default -> "unknown";
        };
    }

    private static JSONObject parseObj(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }
}
