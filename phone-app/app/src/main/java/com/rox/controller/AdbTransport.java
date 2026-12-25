package com.rox.controller;

import android.content.Context;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Locale;

import dadb.AdbKeyPair;
import dadb.AdbShellResponse;
import dadb.Dadb;

/**
 * Modular ADB transport abstraction supporting classic TCP/IP ADB (:5555) via dadb,
 * with a pluggable hook for future Android 11+ Wireless Debugging (SPAKE2+/TLS) pairing.
 */
public interface AdbTransport extends Closeable {
    int DEFAULT_PORT = 5555;

    /** Parsed ADB endpoint (host without port + validated TCP port). */
    final class Endpoint {
        public final String host;
        public final int port;

        public Endpoint(String host, int port) {
            this.host = host == null ? "" : host;
            this.port = (port >= 1 && port <= 65535) ? port : DEFAULT_PORT;
        }
    }

    /**
     * Parses {@code host}, {@code host:port}, {@code [ipv6]:port}, or {@code http://host:port/...}.
     * Falls back to {@code fallbackPort} (or {@value #DEFAULT_PORT} if out of range) when omitted.
     */
    static Endpoint parseEndpoint(String raw, int fallbackPort) {
        int defaultPort = (fallbackPort >= 1 && fallbackPort <= 65535) ? fallbackPort : DEFAULT_PORT;
        if (raw == null) return new Endpoint("", defaultPort);
        String s = raw.trim();
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        s = s.trim();
        if (s.isEmpty()) return new Endpoint("", defaultPort);

        int port = defaultPort;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 1) {
                String hostPart = s.substring(1, close).trim();
                String rest = s.substring(close + 1).trim();
                if (rest.startsWith(":") && rest.length() > 1) {
                    port = parsePortOrDefault(rest.substring(1), defaultPort);
                }
                return new Endpoint(hostPart, port);
            }
        }
        int colon = s.lastIndexOf(':');
        if (colon > 0 && colon == s.indexOf(':') && colon < s.length() - 1) {
            String maybePort = s.substring(colon + 1).trim();
            try {
                int p = Integer.parseInt(maybePort);
                if (p >= 1 && p <= 65535) {
                    return new Endpoint(s.substring(0, colon).trim(), p);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return new Endpoint(s, port);
    }

    private static int parsePortOrDefault(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    String getHost();

    int getPort();

    boolean isConnected();

    void connect(int connectTimeoutMs, int authTimeoutMs) throws IOException;

    ShellResult shell(String cmd) throws IOException;

    void push(File localFile, String remotePath) throws IOException;

    void installApk(File apkFile) throws IOException;

    String transportName();

    static AdbTransport createDefault(Context context, String host, int port) {
        return new TcpAdbTransport(context, host, port);
    }

    static AdbTransport createTcp(String host, int port, AdbKeyPair keyPair) {
        return new TcpAdbTransport(host, port, keyPair);
    }

    /** Creates a TLS-capable transport (STLS mTLS for Android 11+ wireless connect ports). */
    static AdbTransport createTls(Context context, String host, int port) {
        return new TcpAdbTransport(context, host, port, true);
    }

    static AdbTransport createTls(
            String host, int port, AdbKeyPair keyPair, KeyPair tlsKeyPair, X509Certificate clientCert) {
        return new TcpAdbTransport(host, port, keyPair, tlsKeyPair, clientCert);
    }

    /** Result of a single ADB shell command execution. */
    final class ShellResult {
        public final int exitCode;
        public final String output;
        public final String error;

        public ShellResult(int exitCode, String output, String error) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
            this.error = error == null ? "" : error;
        }

        public boolean isOk() {
            return exitCode == 0;
        }

        public String combined() {
            String o = output.trim();
            String e = error.trim();
            if (o.isEmpty()) return e;
            if (e.isEmpty()) return o;
            return o + "\n" + e;
        }

        @Override
        public String toString() {
            return "ShellResult{exitCode=" + exitCode + ", output='" + output + "', error='" + error + "'}";
        }
    }

    /** Thrown when the TV rejects or times out waiting for ADB RSA key authorization. */
    final class AdbAuthException extends IOException {
        public final String hint;

        public AdbAuthException(String message, String hint, Throwable cause) {
            super(message, cause);
            this.hint = hint == null ? "" : hint;
        }
    }

    /** Result from an Android 11+ Wireless Debugging pairing attempt. */
    final class PairingResult {
        public final boolean ok;
        public final String error;
        public final String hint;
        public final int debugPort;

        public PairingResult(boolean ok, String error, String hint, int debugPort) {
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.hint = hint == null ? "" : hint;
            this.debugPort = debugPort;
        }
    }

    /**
     * Pluggable adapter interface for Android 11+ Wireless Debugging 6-digit pairing
     * (SPAKE2+ key exchange over TLS 1.3 via {@code _adb-tls-pairing._tcp} mDNS discovery).
     */
    interface WirelessPairingAdapter {
        boolean isSupported();

        String adapterName();

        PairingResult pair(String host, int pairingPort, String pairingCode, AdbKeyPair keyPair);
    }

    /**
     * Placeholder implementation documenting the future Android 11+ SPAKE2+/TLS pairing hook.
     * Until a SPAKE2+/TLS pairing engine is wired in, guides the user to enable TCP ADB (:5555).
     */
    final class StubWirelessPairingAdapter implements WirelessPairingAdapter {
        @Override
        public boolean isSupported() {
            return false;
        }

        @Override
        public String adapterName() {
            return "Android 11+ Wireless Pairing (SPAKE2+/TLS hook)";
        }

        @Override
        public PairingResult pair(String host, int pairingPort, String pairingCode, AdbKeyPair keyPair) {
            return new PairingResult(
                    false,
                    "6-digit Wireless Debugging pairing isn't enabled in this build yet.",
                    "On your TV, enable Developer Options → Network/USB debugging (port 5555), "
                            + "or run 'adb tcpip 5555' once from a computer.",
                    -1);
        }
    }

    /**
     * Classic TCP ADB transport backed by {@code dev.mobile:dadb}.
     * Safe against connection drops (auto-closes socket on I/O errors) and lazy key loading.
     */
    final class TcpAdbTransport implements AdbTransport {
        private static final int POSIX_REGULAR_FILE_644 = 0100644;
        private static final String TMP_APK_PATH = "/data/local/tmp/rox_tv_install.apk";

        private final Context appContext;
        private final String host;
        private final int port;
        private final boolean preferTls;
        private final Object lock = new Object();

        private AdbKeyPair keyPair;
        private KeyPair tlsKeyPair;
        private X509Certificate clientCert;
        private Dadb adb;
        private volatile boolean connected;

        public TcpAdbTransport(Context context, String host, int port) {
            this(context, host, port, false);
        }

        public TcpAdbTransport(Context context, String host, int port, boolean preferTls) {
            if (context == null) {
                throw new IllegalArgumentException("Context must not be null");
            }
            this.appContext = context.getApplicationContext();
            this.host = sanitizeHost(host);
            this.port = port > 0 && port <= 65535 ? port : DEFAULT_PORT;
            this.preferTls = preferTls;
        }

        public TcpAdbTransport(String host, int port, AdbKeyPair keyPair) {
            if (keyPair == null) {
                throw new IllegalArgumentException("AdbKeyPair must not be null");
            }
            this.appContext = null;
            this.host = sanitizeHost(host);
            this.port = port > 0 && port <= 65535 ? port : DEFAULT_PORT;
            this.preferTls = false;
            this.keyPair = keyPair;
        }

        public TcpAdbTransport(
                String host, int port, AdbKeyPair keyPair, KeyPair tlsKeyPair, X509Certificate clientCert) {
            if (keyPair == null || tlsKeyPair == null || clientCert == null) {
                throw new IllegalArgumentException("ADB and TLS credentials must not be null");
            }
            this.appContext = null;
            this.host = sanitizeHost(host);
            this.port = port > 0 && port <= 65535 ? port : DEFAULT_PORT;
            this.preferTls = true;
            this.keyPair = keyPair;
            this.tlsKeyPair = tlsKeyPair;
            this.clientCert = clientCert;
        }

        @Override
        public String getHost() {
            return host;
        }

        @Override
        public int getPort() {
            return port;
        }

        @Override
        public boolean isConnected() {
            return connected && adb != null;
        }

        @Override
        public String transportName() {
            return (preferTls ? "ADB TLS (" : "ADB TCP (") + host + ":" + port + ")";
        }

        @Override
        public void connect(int connectTimeoutMs, int authTimeoutMs) throws IOException {
            int connMs = Math.max(1_000, connectTimeoutMs);
            int authMs = Math.max(2_000, authTimeoutMs);

            synchronized (lock) {
                if (adb != null && connected) {
                    try {
                        AdbShellResponse probe = adb.shell("echo rox_adb_ok");
                        if (probe != null && probe.getExitCode() == 0) {
                            return;
                        }
                    } catch (Exception ignored) {
                        closeLocked();
                    }
                }

                closeLocked();

                AdbKeyPair kp = this.keyPair;
                if (kp == null) {
                    kp = AdbKeyStore.loadOrCreate(appContext);
                    this.keyPair = kp;
                }

                // Probe raw TCP first so connect timeouts vs TV auth-dialog timeouts report accurately.
                probeTcpReachable(host, port, connMs);

                try {
                    Dadb client;
                    if (preferTls) {
                        KeyPair tkp = this.tlsKeyPair;
                        X509Certificate cert = this.clientCert;
                        if (tkp == null || cert == null) {
                            tkp = AdbKeyStore.loadOrCreateKeyPair(appContext);
                            cert = AdbKeyStore.loadOrCreateCertificate(appContext);
                            this.tlsKeyPair = tkp;
                            this.clientCert = cert;
                        }
                        client = TlsDadb.connect(host, port, kp, tkp, cert, connMs, authMs);
                    } else {
                        client = Dadb.Companion.create(host, port, kp, connMs, authMs);
                    }
                    // dadb creates connections lazily; trigger the ADB CNXN/AUTH handshake now.
                    AdbShellResponse resp = client.shell("echo rox_adb_ok");
                    if (resp == null) {
                        safeCloseClient(client);
                        throw new IOException("TV closed the ADB handshake without responding.");
                    }
                    this.adb = client;
                    this.connected = true;
                } catch (Exception e) {
                    closeLocked();
                    throw translateConnectError(e);
                }
            }
        }

        @Override
        public ShellResult shell(String cmd) throws IOException {
            if (cmd == null) {
                throw new IOException("Shell command must not be null.");
            }
            synchronized (lock) {
                Dadb client = requireClientLocked();
                try {
                    AdbShellResponse resp = client.shell(cmd);
                    if (resp == null) {
                        throw new IOException("No response received from TV ADB shell.");
                    }
                    return new ShellResult(
                            resp.getExitCode(),
                            resp.getOutput(),
                            resp.getErrorOutput());
                } catch (Exception e) {
                    closeLocked();
                    throw new IOException(
                            "ADB shell connection dropped while running command: " + safeMsg(e), e);
                }
            }
        }

        @Override
        public void push(File localFile, String remotePath) throws IOException {
            if (localFile == null || !localFile.isFile()) {
                throw new IOException("Local file does not exist for ADB push: "
                        + (localFile == null ? "null" : localFile.getName()));
            }
            if (remotePath == null || remotePath.trim().isEmpty()) {
                throw new IOException("Remote push path must not be empty.");
            }
            synchronized (lock) {
                Dadb client = requireClientLocked();
                try {
                    client.push(localFile, remotePath.trim(), POSIX_REGULAR_FILE_644, localFile.lastModified());
                } catch (Exception e) {
                    closeLocked();
                    throw new IOException(
                            "Failed to push " + localFile.getName() + " over ADB: " + safeMsg(e), e);
                }
            }
        }

        @Override
        public void installApk(File apkFile) throws IOException {
            if (apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
                throw new IOException("APK file is missing or empty.");
            }
            synchronized (lock) {
                Dadb client = requireClientLocked();
                Exception streamFailure = null;
                try {
                    // Preserves existing SharedPreferences, pairing tokens, and favorites.
                    client.install(apkFile, "-r");
                    return;
                } catch (Exception e) {
                    streamFailure = e;
                    String msg = safeMsg(e);
                    if (msg.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) {
                        throw new IOException(describeInstallFailure(msg), e);
                    }
                    // Fall back to push + pm install -r -d for older TVs where streaming install fails.
                }

                // Fallback: ensure connection is healthy (streamFailure might have dropped the socket).
                if (adb == null || !connected) {
                    throw new IOException(
                            "ADB connection dropped during APK install: " + safeMsg(streamFailure),
                            streamFailure);
                }
                if (isLikelyTransportFailure(streamFailure)) {
                    // Try a lightweight shell ping before attempting fallback push.
                    try {
                        adb.shell("echo ok");
                    } catch (Exception pingErr) {
                        closeLocked();
                        throw new IOException(
                                "ADB connection lost during APK install: " + safeMsg(streamFailure),
                                streamFailure);
                    }
                }

                push(apkFile, TMP_APK_PATH);
                try {
                    ShellResult res = shell("pm install -r -d '" + TMP_APK_PATH + "'");
                    String out = res.combined();
                    if (!out.contains("Success") && out.toLowerCase(Locale.US).contains("unknown option")) {
                        res = shell("pm install -r '" + TMP_APK_PATH + "'");
                        out = res.combined();
                    }
                    if (!out.contains("Success")) {
                        String detail = out.isEmpty() ? safeMsg(streamFailure) : out;
                        throw new IOException(describeInstallFailure(detail), streamFailure);
                    }
                } finally {
                    try {
                        if (adb != null && connected) {
                            adb.shell("rm -f '" + TMP_APK_PATH + "'");
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        @Override
        public void close() {
            synchronized (lock) {
                closeLocked();
            }
        }

        private Dadb requireClientLocked() throws IOException {
            if (adb == null || !connected) {
                throw new IOException("Not connected to ADB on " + host + ":" + port + ".");
            }
            return adb;
        }

        private void closeLocked() {
            Dadb client = this.adb;
            this.adb = null;
            this.connected = false;
            safeCloseClient(client);
        }

        private static void safeCloseClient(Dadb client) {
            if (client == null) return;
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }

        private static void probeTcpReachable(String host, int port, int timeoutMs) throws IOException {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), timeoutMs);
            } catch (UnknownHostException e) {
                throw new IOException("Could not resolve TV address '" + host + "'. Check the IP address.", e);
            } catch (ConnectException e) {
                throw new IOException(
                        "ADB port " + port + " on " + host + " refused the connection. "
                                + "Enable Developer Options → USB/Network Debugging on the TV.",
                        e);
            } catch (NoRouteToHostException e) {
                throw new IOException(
                        "TV at " + host + " is unreachable on this Wi-Fi network. "
                                + "Make sure phone and TV share the same Wi-Fi.",
                        e);
            } catch (SocketTimeoutException e) {
                throw new IOException(
                        "Timed out reaching " + host + ":" + port + ". "
                                + "Confirm the TV is awake, on the same Wi-Fi, and ADB is enabled.",
                        e);
            } catch (IOException e) {
                throw new IOException("Cannot reach " + host + ":" + port + ": " + safeMsg(e), e);
            }
        }

        private IOException translateConnectError(Exception e) {
            String lower = safeMsg(e).toLowerCase(Locale.US);
            if (e instanceof SocketTimeoutException || lower.contains("timed out") || lower.contains("timeout")) {
                return new AdbAuthException(
                        "TV did not finish ADB authorization in time.",
                        "Look at your TV screen, accept 'Allow USB/Network debugging' (check 'Always allow'), and tap Retry.",
                        e);
            }
            if (e instanceof EOFException
                    || lower.contains("auth")
                    || lower.contains("reject")
                    || lower.contains("unauthoriz")
                    || lower.contains("signature")
                    || lower.contains("closed")) {
                return new AdbAuthException(
                        "TV rejected or closed the ADB authorization prompt.",
                        "On your TV, tap Allow on 'Allow USB/Network debugging' (or revoke old authorizations in Developer Options and retry).",
                        e);
            }
            return new IOException("ADB connection failed on " + host + ":" + port + ": " + safeMsg(e), e);
        }

        private static boolean isLikelyTransportFailure(Exception e) {
            if (e == null) return false;
            String cls = e.getClass().getSimpleName().toLowerCase(Locale.US);
            String msg = safeMsg(e).toLowerCase(Locale.US);
            return cls.contains("socket")
                    || cls.contains("eof")
                    || msg.contains("broken pipe")
                    || msg.contains("connection reset")
                    || msg.contains("closed")
                    || msg.contains("timed out");
        }

        private static String describeInstallFailure(String detail) {
            if (detail.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE")) {
                return "Existing TV launcher was signed with a different key (INSTALL_FAILED_UPDATE_INCOMPATIBLE). "
                        + "Uninstall Rox Controller TV on the TV manually only if you want to replace it (this resets pairing).";
            }
            if (detail.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE")) {
                return "Not enough free storage on the TV to install Rox Controller TV.";
            }
            if (detail.contains("INSTALL_FAILED_VERSION_DOWNGRADE")) {
                return "A newer version of Rox Controller TV is already installed on the TV.";
            }
            return "APK install failed: " + detail;
        }

        private static String sanitizeHost(String raw) {
            if (raw == null) {
                throw new IllegalArgumentException("TV host must not be null");
            }
            String s = raw.trim().replaceFirst("^https?://", "");
            int slash = s.indexOf('/');
            if (slash >= 0) s = s.substring(0, slash);
            if (s.startsWith("[")) {
                int end = s.indexOf(']');
                if (end > 1) {
                    s = s.substring(1, end);
                }
            } else {
                int colon = s.indexOf(':');
                if (colon >= 0) s = s.substring(0, colon);
            }
            s = s.trim();
            if (s.isEmpty()) {
                throw new IllegalArgumentException("TV host must not be empty");
            }
            return s;
        }

        private static String safeMsg(Throwable t) {
            if (t == null) return "unknown error";
            String m = t.getMessage();
            return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m.trim();
        }
    }
}
