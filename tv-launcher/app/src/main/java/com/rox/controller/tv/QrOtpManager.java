package com.rox.controller.tv;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Pure-Java OTP lifecycle manager for QR pairing:
 * - 128-bit CSPRNG OTP (Base64url, no padding -> 22 chars)
 * - 120-second TTL, single-use atomic burn
 * - Constant-time comparison via MessageDigest.isEqual
 * - Per-IP (5 fails) and global (15 fails) lockout window (HTTP 429)
 */
final class QrOtpManager {
    static final long TTL_MS = 120_000L;
    static final long RATE_WINDOW_MS = 120_000L;
    static final int MAX_IP_FAILS = 5;
    static final int MAX_GLOBAL_FAILS = 15;
    private static final int MAX_TRACKED_IPS = 256;

    enum Result {
        OK,
        INVALID,
        EXPIRED,
        RATE_LIMITED
    }

    private static final class IpBucket {
        int fails;
        long windowStartMs;
        IpBucket(int fails, long windowStartMs) {
            this.fails = fails;
            this.windowStartMs = windowStartMs;
        }
    }

    private final SecureRandom rng;
    private final Map<String, IpBucket> ipFails = new HashMap<>();
    private String activeOtp;
    private long expiresAtMs;
    private int globalFails;
    private long globalWindowStartMs;

    QrOtpManager() {
        this(new SecureRandom());
    }

    QrOtpManager(SecureRandom rng) {
        this.rng = rng;
    }

    synchronized String generate(long nowMs) {
        byte[] bytes = new byte[16]; // 128-bit entropy
        rng.nextBytes(bytes);
        activeOtp = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        expiresAtMs = nowMs + TTL_MS;
        return activeOtp;
    }

    synchronized String getActive(long nowMs) {
        if (activeOtp != null && nowMs >= expiresAtMs) {
            activeOtp = null;
            expiresAtMs = 0L;
        }
        return activeOtp;
    }

    synchronized long getRemainingMs(long nowMs) {
        if (activeOtp == null || nowMs >= expiresAtMs) return 0L;
        return expiresAtMs - nowMs;
    }

    synchronized void clear() {
        activeOtp = null;
        expiresAtMs = 0L;
    }

    synchronized Result verifyAndConsume(String candidate, String clientIp, long nowMs) {
        prune(nowMs);
        String ipKey = (clientIp == null || clientIp.isEmpty()) ? "unknown" : clientIp;

        if (globalFails >= MAX_GLOBAL_FAILS) {
            return Result.RATE_LIMITED;
        }
        IpBucket bucket = ipFails.get(ipKey);
        if (bucket != null && bucket.fails >= MAX_IP_FAILS) {
            return Result.RATE_LIMITED;
        }

        if (activeOtp == null || nowMs >= expiresAtMs) {
            activeOtp = null;
            expiresAtMs = 0L;
            boolean locked = recordFailure(ipKey, nowMs);
            return locked ? Result.RATE_LIMITED : Result.EXPIRED;
        }

        String cand = candidate == null ? "" : candidate.trim();
        byte[] a = cand.getBytes(StandardCharsets.UTF_8);
        byte[] b = activeOtp.getBytes(StandardCharsets.UTF_8);
        boolean ok = !cand.isEmpty() && MessageDigest.isEqual(a, b);
        if (ok) {
            // Single-use atomic burn
            activeOtp = null;
            expiresAtMs = 0L;
            ipFails.remove(ipKey);
            return Result.OK;
        }
        boolean locked = recordFailure(ipKey, nowMs);
        return locked ? Result.RATE_LIMITED : Result.INVALID;
    }

    private boolean recordFailure(String ipKey, long nowMs) {
        if (globalWindowStartMs == 0L || nowMs - globalWindowStartMs >= RATE_WINDOW_MS) {
            globalWindowStartMs = nowMs;
            globalFails = 0;
        }
        globalFails++;

        IpBucket b = ipFails.get(ipKey);
        if (b == null || nowMs - b.windowStartMs >= RATE_WINDOW_MS) {
            if (ipFails.size() >= MAX_TRACKED_IPS) {
                prune(nowMs);
                if (ipFails.size() >= MAX_TRACKED_IPS) {
                    Iterator<String> it = ipFails.keySet().iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
            }
            b = new IpBucket(1, nowMs);
            ipFails.put(ipKey, b);
        } else {
            b.fails++;
        }
        return b.fails >= MAX_IP_FAILS || globalFails >= MAX_GLOBAL_FAILS;
    }

    private void prune(long nowMs) {
        if (globalWindowStartMs > 0L && nowMs - globalWindowStartMs >= RATE_WINDOW_MS) {
            globalWindowStartMs = 0L;
            globalFails = 0;
        }
        Iterator<Map.Entry<String, IpBucket>> it = ipFails.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, IpBucket> e = it.next();
            if (nowMs - e.getValue().windowStartMs >= RATE_WINDOW_MS) {
                it.remove();
            }
        }
    }
}
