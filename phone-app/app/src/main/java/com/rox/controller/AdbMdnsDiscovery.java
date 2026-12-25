package com.rox.controller;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * mDNS discovery for Android 11+ Wireless Debugging ({@code _adb-tls-pairing._tcp} and
 * {@code _adb-tls-connect._tcp}) using {@link NsdManager} and a scoped {@link WifiManager.MulticastLock}.
 * Uses {@code registerServiceInfoCallback} on API 34+ and a serialized {@code resolveService} queue
 * on API 26–33 to avoid {@code FAILURE_ALREADY_ACTIVE}.
 */
final class AdbMdnsDiscovery {
    static final String TYPE_PAIRING = "_adb-tls-pairing._tcp.";
    static final String TYPE_CONNECT = "_adb-tls-connect._tcp.";

    static final class DiscoveredService {
        final String name;
        final String type;
        final String host;
        final int port;

        DiscoveredService(String name, String type, String host, int port) {
            this.name = name == null ? "" : name;
            this.type = normalizeServiceType(type);
            this.host = host == null ? "" : host;
            this.port = port;
        }

        boolean isPairing() {
            return TYPE_PAIRING.equals(type);
        }

        boolean isConnect() {
            return TYPE_CONNECT.equals(type);
        }

        String key() {
            return type + "|" + name;
        }

        String endpoint() {
            return host + ":" + port;
        }
    }

    interface Listener {
        void onServicesChanged(List<DiscoveredService> services);
        void onStatus(String message);
    }

    private final Context appContext;
    private final NsdManager nsd;
    private final WifiManager.MulticastLock multicastLock;
    private final Listener listener;
    private final Executor callbackExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rox-adb-mdns");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private final Map<String, DiscoveredService> found = new LinkedHashMap<>();
    private final List<NsdManager.DiscoveryListener> discoveryListeners = new ArrayList<>();
    private final List<Object> api34Callbacks = new ArrayList<>();
    private final Deque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving;
    private boolean running;

    AdbMdnsDiscovery(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
        this.multicastLock = wm == null ? null : wm.createMulticastLock("rox_adb_mdns");
        if (this.multicastLock != null) {
            this.multicastLock.setReferenceCounted(false);
        }
        this.listener = listener;
    }

    void start() {
        synchronized (lock) {
            if (running) return;
            if (nsd == null) {
                emitStatus("mDNS discovery unavailable on this device.");
                return;
            }
            running = true;
            found.clear();
            acquireMulticast();
            startType(TYPE_PAIRING);
            startType(TYPE_CONNECT);
            emitStatus("Scanning Wi-Fi for Wireless Debugging TVs…");
        }
    }

    void stop() {
        synchronized (lock) {
            if (!running) {
                releaseMulticast();
                return;
            }
            running = false;
            resolveQueue.clear();
            resolving = false;
            if (Build.VERSION.SDK_INT >= 34 && nsd != null) {
                for (Object cb : api34Callbacks) {
                    Api34.unregister(nsd, cb);
                }
                api34Callbacks.clear();
            }
            if (nsd != null) {
                for (NsdManager.DiscoveryListener dl : discoveryListeners) {
                    try {
                        nsd.stopServiceDiscovery(dl);
                    } catch (Exception ignored) {
                    }
                }
            }
            discoveryListeners.clear();
            releaseMulticast();
        }
    }

    private void startType(String serviceType) {
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String type, int errorCode) {
                emitStatus("mDNS scan error (" + errorCode + "). Use manual IP:port below.");
            }

            @Override
            public void onStopDiscoveryFailed(String type, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String type) {}

            @Override
            public void onDiscoveryStopped(String type) {}

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                if (info == null) return;
                synchronized (lock) {
                    if (!running) return;
                    if (Build.VERSION.SDK_INT >= 34) {
                        Object cb = Api34.register(nsd, info, callbackExec,
                                resolved -> handleResolved(resolved),
                                () -> removeByName(info.getServiceType(), info.getServiceName()));
                        if (cb != null) api34Callbacks.add(cb);
                    } else {
                        enqueueLegacyResolve(info);
                    }
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                if (info != null) {
                    removeByName(info.getServiceType(), info.getServiceName());
                }
            }
        };
        discoveryListeners.add(dl);
        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, dl);
        } catch (Exception e) {
            emitStatus("mDNS unavailable: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void enqueueLegacyResolve(NsdServiceInfo info) {
        resolveQueue.addLast(info);
        if (!resolving) {
            drainLegacyResolveLocked();
        }
    }

    private void drainLegacyResolveLocked() {
        if (!running || resolveQueue.isEmpty()) {
            resolving = false;
            return;
        }
        resolving = true;
        NsdServiceInfo next = resolveQueue.removeFirst();
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo si, int errorCode) {
                    synchronized (lock) {
                        drainLegacyResolveLocked();
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo si) {
                    if (si != null && si.getHost() != null) {
                        handleResolved(new DiscoveredService(
                                si.getServiceName(),
                                si.getServiceType(),
                                selectPreferredHost(Collections.singletonList(si.getHost())),
                                si.getPort()));
                    }
                    synchronized (lock) {
                        drainLegacyResolveLocked();
                    }
                }
            });
        } catch (Exception ignored) {
            drainLegacyResolveLocked();
        }
    }

    private void handleResolved(DiscoveredService svc) {
        if (svc == null || svc.host.isEmpty() || svc.port <= 0 || svc.port > 65535) return;
        List<DiscoveredService> snap;
        synchronized (lock) {
            if (!running) return;
            found.put(svc.key(), svc);
            snap = new ArrayList<>(found.values());
        }
        if (listener != null) listener.onServicesChanged(snap);
    }

    private void removeByName(String type, String name) {
        if (name == null) return;
        String key = normalizeServiceType(type) + "|" + name;
        List<DiscoveredService> snap;
        synchronized (lock) {
            if (found.remove(key) == null) return;
            snap = new ArrayList<>(found.values());
        }
        if (listener != null) listener.onServicesChanged(snap);
    }

    private void acquireMulticast() {
        try {
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void emitStatus(String msg) {
        if (listener != null) listener.onStatus(msg);
    }

    // ------------------------------------------------------------ Pure-Java testable helpers

    static String normalizeServiceType(String raw) {
        if (raw == null) return "";
        String t = raw.trim().toLowerCase(Locale.US);
        if (t.isEmpty()) return "";
        if (!t.endsWith(".")) t = t + ".";
        return t;
    }

    static boolean isSupportedServiceType(String raw) {
        String norm = normalizeServiceType(raw);
        return TYPE_PAIRING.equals(norm) || TYPE_CONNECT.equals(norm);
    }

    /** Prefers site-local IPv4, then any non-loopback IPv4, then non-loopback IPv6. */
    static String selectPreferredHost(List<InetAddress> addrs) {
        if (addrs == null || addrs.isEmpty()) return "";
        InetAddress fallbackV4 = null;
        InetAddress fallbackV6 = null;
        for (InetAddress addr : addrs) {
            if (addr == null || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
            if (addr instanceof Inet4Address) {
                if (addr.isSiteLocalAddress()) return addr.getHostAddress();
                if (fallbackV4 == null) fallbackV4 = addr;
            } else if (fallbackV6 == null) {
                fallbackV6 = addr;
            }
        }
        if (fallbackV4 != null) return fallbackV4.getHostAddress();
        if (fallbackV6 != null) return fallbackV6.getHostAddress();
        InetAddress first = addrs.get(0);
        return first == null || first.getHostAddress() == null ? "" : first.getHostAddress();
    }

    /** Parses manual {@code host:port} strictly (returns null if port missing or invalid). */
    static AdbTransport.Endpoint parseHostAndPortStrict(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || !s.contains(":")) return null;
        int colon = s.lastIndexOf(':');
        String hostPart = s.substring(0, colon).trim();
        String portPart = s.substring(colon + 1).trim();
        if (hostPart.startsWith("[") && hostPart.endsWith("]") && hostPart.length() > 2) {
            hostPart = hostPart.substring(1, hostPart.length() - 1).trim();
        }
        if (hostPart.isEmpty() || hostPart.contains(" ")) return null;
        try {
            int p = Integer.parseInt(portPart);
            if (p < 1 || p > 65535) return null;
            return new AdbTransport.Endpoint(hostPart, p);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private interface ServiceCb {
        void onResolved(DiscoveredService svc);
    }

    /** Nested API 34+ class prevents VerifyError on API 26–33 devices. */
    private static final class Api34 {
        static Object register(
                NsdManager nsd,
                NsdServiceInfo info,
                Executor exec,
                ServiceCb onResolved,
                Runnable onLost) {
            if (Build.VERSION.SDK_INT < 34) return null;
            NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                @Override
                public void onServiceInfoCallbackRegistrationFailed(int errorCode) {}

                @Override
                public void onServiceUpdated(NsdServiceInfo updated) {
                    if (updated == null) return;
                    String host = selectPreferredHost(updated.getHostAddresses());
                    if (!host.isEmpty() && updated.getPort() > 0) {
                        onResolved.onResolved(new DiscoveredService(
                                updated.getServiceName(),
                                updated.getServiceType(),
                                host,
                                updated.getPort()));
                    }
                }

                @Override
                public void onServiceLost() {
                    if (onLost != null) onLost.run();
                }

                @Override
                public void onServiceInfoCallbackUnregistered() {}
            };
            try {
                nsd.registerServiceInfoCallback(info, exec, cb);
                return cb;
            } catch (Exception e) {
                return null;
            }
        }

        static void unregister(NsdManager nsd, Object cb) {
            if (Build.VERSION.SDK_INT < 34 || !(cb instanceof NsdManager.ServiceInfoCallback)) return;
            try {
                nsd.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) cb);
            } catch (Exception ignored) {
            }
        }
    }
}
