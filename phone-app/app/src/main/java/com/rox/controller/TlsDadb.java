package com.rox.controller;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;

import dadb.AdbConnection;
import dadb.AdbKeyPair;
import dadb.AdbMessage;
import dadb.AdbReader;
import dadb.AdbShellResponse;
import dadb.AdbShellStream;
import dadb.AdbStream;
import dadb.AdbSyncStream;
import dadb.AdbWriter;
import dadb.Constants;
import dadb.Dadb;
import okio.Okio;
import okio.Sink;
import okio.Source;

/**
 * {@link Dadb} implementation supporting Android 11+ ADB {@code STLS} upgrade to TLS 1.3 mTLS
 * (with fallback handling for plaintext {@code CNXN}/{@code AUTH} responders), reusing
 * {@code dadb:1.2.10}'s public framing, connection, and {@code Dadb.DefaultImpls} helpers.
 */
public final class TlsDadb implements Dadb {
    public static final int CMD_STLS = 0x534c5453; // "STLS" little-endian
    public static final int CNXN_VERSION_TLS = 0x01000001;
    public static final int STLS_VERSION = 0x01000000;
    private static final String CLIENT_ALIAS = "rox_adb_client";

    private static final byte[] CONNECT_BANNER = (
            "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,"
                    + "fixed_push_symlink_timestamp,abb_exec,sendrecv_v2,openscreen_mdns\0")
            .getBytes(StandardCharsets.UTF_8);

    private final AdbConnection connection;
    private final Socket socket;
    private final boolean tlsActive;

    private TlsDadb(AdbConnection connection, Socket socket, boolean tlsActive) {
        this.connection = connection;
        this.socket = socket;
        this.tlsActive = tlsActive;
    }

    public boolean isTlsActive() {
        return tlsActive;
    }

    public String getNegotiatedProtocol() {
        if (socket instanceof SSLSocket) {
            return ((SSLSocket) socket).getSession().getProtocol();
        }
        return "plaintext";
    }

    public static TlsDadb connect(
            String host,
            int port,
            AdbKeyPair adbKeyPair,
            KeyPair tlsKeyPair,
            X509Certificate clientCert,
            int connectTimeoutMs,
            int authTimeoutMs) throws IOException {
        if (adbKeyPair == null) {
            throw new IllegalArgumentException("AdbKeyPair must not be null.");
        }
        if (tlsKeyPair == null || clientCert == null) {
            throw new IllegalArgumentException("TLS KeyPair and client X509Certificate must not be null.");
        }

        Socket plainSocket = new Socket();
        boolean handedOff = false;
        try {
            plainSocket.setTcpNoDelay(true);
            plainSocket.connect(new InetSocketAddress(host, port), Math.max(1_000, connectTimeoutMs));
            plainSocket.setSoTimeout(Math.max(2_000, authTimeoutMs));

            AdbReader plainReader = new AdbReader(Okio.source(plainSocket));
            AdbWriter plainWriter = new AdbWriter(Okio.sink(plainSocket));

            writeExact(
                    plainWriter,
                    Constants.CMD_CNXN,
                    CNXN_VERSION_TLS,
                    Constants.CONNECT_MAXDATA,
                    CONNECT_BANNER,
                    0,
                    CONNECT_BANNER.length);

            AdbMessage resp = plainReader.readMessage();
            if (resp.getCommand() == CMD_STLS) {
                // Acknowledge STLS with empty payload before starting the TLS handshake.
                writeExact(plainWriter, CMD_STLS, STLS_VERSION, 0, null, 0, 0);

                SSLContext sslCtx = createClientSslContext(tlsKeyPair.getPrivate(), clientCert);
                SSLSocket sslSocket = (SSLSocket) sslCtx.getSocketFactory()
                        .createSocket(plainSocket, host, port, true);
                configureTlsProtocols(sslSocket);
                sslSocket.setSoTimeout(Math.max(2_000, authTimeoutMs));
                sslSocket.startHandshake();

                AdbReader tlsReader = new AdbReader(Okio.source(sslSocket));
                AdbWriter tlsWriter = new AdbWriter(Okio.sink(sslSocket));
                AdbMessage cnxn = tlsReader.readMessage();
                if (cnxn.getCommand() != Constants.CMD_CNXN) {
                    throw new IOException("Expected CNXN after STLS handshake, got command 0x"
                            + Integer.toHexString(cnxn.getCommand()));
                }

                AdbConnection conn = buildConnection(tlsReader, tlsWriter, sslSocket, cnxn);
                handedOff = true;
                return new TlsDadb(conn, sslSocket, true);
            }

            if (resp.getCommand() == Constants.CMD_AUTH) {
                // Classic :5555 fallback if a non-STLS adbd responds on this socket.
                writeExact(plainWriter, Constants.CMD_AUTH, Constants.AUTH_TYPE_SIGNATURE, 0,
                        adbKeyPair.signPayload$dadb(resp), 0, -1);
                resp = plainReader.readMessage();
                if (resp.getCommand() == Constants.CMD_AUTH) {
                    byte[] pub = adbKeyPair.getPublicKeyBytes$dadb();
                    writeExact(plainWriter, Constants.CMD_AUTH, Constants.AUTH_TYPE_RSA_PUBLIC, 0,
                            pub, 0, pub.length);
                    resp = plainReader.readMessage();
                }
            }

            if (resp.getCommand() != Constants.CMD_CNXN) {
                throw new IOException("Unexpected ADB handshake response 0x"
                        + Integer.toHexString(resp.getCommand()));
            }
            AdbConnection conn = buildConnection(plainReader, plainWriter, plainSocket, resp);
            handedOff = true;
            return new TlsDadb(conn, plainSocket, false);
        } finally {
            if (!handedOff) {
                try {
                    plainSocket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Returns an exact-length copy when {@code payload} is larger than {@code length} or offset != 0.
     * Guards against {@code dadb:1.2.10}'s {@code AdbWriter.write()} quirk where {@code payloadChecksum}
     * sums the entire backing array rather than {@code [offset, offset + length)}.
     */
    static byte[] exactSlice(byte[] payload, int offset, int length) {
        if (payload == null || length == 0) {
            return null;
        }
        if (length < 0) {
            if (offset == 0) return payload;
            return Arrays.copyOfRange(payload, offset, payload.length);
        }
        if (offset < 0 || offset + length > payload.length) {
            throw new IllegalArgumentException("Slice bounds out of range.");
        }
        if (offset == 0 && length == payload.length) {
            return payload;
        }
        return Arrays.copyOfRange(payload, offset, offset + length);
    }

    static void writeExact(
            AdbWriter writer,
            int command,
            int arg0,
            int arg1,
            byte[] payload,
            int offset,
            int length) {
        byte[] exact = exactSlice(payload, offset, length);
        if (exact == null) {
            writer.write(command, arg0, arg1, null, 0, 0);
        } else {
            writer.write(command, arg0, arg1, exact, 0, exact.length);
        }
    }

    private static AdbConnection buildConnection(
            AdbReader reader, AdbWriter writer, Closeable closeable, AdbMessage cnxn) {
        byte[] raw = exactSlice(cnxn.getPayload(), 0, cnxn.getPayloadLength());
        String banner = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        Set<String> features = parseFeatures(banner);
        int maxPayload = cnxn.getArg1() > 0 ? cnxn.getArg1() : Constants.CONNECT_MAXDATA;
        int version = cnxn.getArg0() > 0 ? cnxn.getArg0() : Constants.CONNECT_VERSION;
        return new AdbConnection(reader, writer, closeable, features, version, maxPayload);
    }

    static Set<String> parseFeatures(String cnxnBanner) {
        if (cnxnBanner == null || cnxnBanner.isEmpty()) {
            return Collections.emptySet();
        }
        String cleaned = cnxnBanner;
        int nul = cleaned.indexOf('\0');
        if (nul >= 0) cleaned = cleaned.substring(0, nul);
        int sep = cleaned.indexOf("::");
        if (sep >= 0) cleaned = cleaned.substring(sep + 2);
        Set<String> out = new HashSet<>();
        for (String kv : cleaned.split(";")) {
            if (kv.startsWith("features=")) {
                String list = kv.substring("features=".length());
                for (String f : list.split(",")) {
                    String trimmed = f.trim();
                    if (!trimmed.isEmpty()) out.add(trimmed);
                }
            }
        }
        return out;
    }

    private static SSLContext createClientSslContext(PrivateKey privateKey, X509Certificate cert)
            throws IOException {
        try {
            KeyManager km = new X509KeyManager() {
                @Override
                public String[] getClientAliases(String keyType, Principal[] issuers) {
                    return new String[]{CLIENT_ALIAS};
                }

                @Override
                public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                    return CLIENT_ALIAS;
                }

                @Override
                public String[] getServerAliases(String keyType, Principal[] issuers) {
                    return null;
                }

                @Override
                public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                    return null;
                }

                @Override
                public X509Certificate[] getCertificateChain(String alias) {
                    return CLIENT_ALIAS.equals(alias) ? new X509Certificate[]{cert} : null;
                }

                @Override
                public PrivateKey getPrivateKey(String alias) {
                    return CLIENT_ALIAS.equals(alias) ? privateKey : null;
                }
            };

            // Android Wireless ADB authenticates the peer at the adb keypair/SPAKE2+ layer;
            // adbd uses an ephemeral self-signed server cert without a public CA chain.
            TrustManager tm = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };

            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IOException("Failed to initialize ADB TLS context.", e);
        }
    }

    private static void configureTlsProtocols(SSLSocket sslSocket) {
        String[] supported = sslSocket.getSupportedProtocols();
        if (supported == null || supported.length == 0) return;
        Set<String> set = new HashSet<>(Arrays.asList(supported));
        List<String> enabled = new ArrayList<>();
        if (set.contains("TLSv1.3")) enabled.add("TLSv1.3");
        if (set.contains("TLSv1.2")) enabled.add("TLSv1.2");
        if (!enabled.isEmpty()) {
            sslSocket.setEnabledProtocols(enabled.toArray(new String[0]));
        }
    }

    // ------------------------------------------------------------ Dadb implementation

    @Override
    public AdbStream open(String destination) throws IOException {
        return connection.open(destination);
    }

    @Override
    public boolean supportsFeature(String feature) {
        return connection.supportsFeature(feature);
    }

    @Override
    public AdbShellResponse shell(String command) throws IOException {
        return Dadb.DefaultImpls.shell(this, command);
    }

    @Override
    public AdbShellStream openShell(String command) throws IOException {
        return Dadb.DefaultImpls.openShell(this, command);
    }

    @Override
    public void push(java.io.File src, String remotePath, int mode, long lastModifiedMs) throws IOException {
        Dadb.DefaultImpls.push(this, src, remotePath, mode, lastModifiedMs);
    }

    @Override
    public void push(Source source, String remotePath, int mode, long lastModifiedMs) throws IOException {
        Dadb.DefaultImpls.push(this, source, remotePath, mode, lastModifiedMs);
    }

    @Override
    public void pull(java.io.File dst, String remotePath) throws IOException {
        Dadb.DefaultImpls.pull(this, dst, remotePath);
    }

    @Override
    public void pull(Sink sink, String remotePath) throws IOException {
        Dadb.DefaultImpls.pull(this, sink, remotePath);
    }

    @Override
    public AdbSyncStream openSync() throws IOException {
        return Dadb.DefaultImpls.openSync(this);
    }

    @Override
    public void install(java.io.File file, String... options) throws IOException {
        Dadb.DefaultImpls.install(this, file, options);
    }

    @Override
    public void install(Source source, long size, String... options) throws IOException {
        Dadb.DefaultImpls.install(this, source, size, options);
    }

    @Override
    public void installMultiple(List<? extends java.io.File> apks, String... options) throws IOException {
        Dadb.DefaultImpls.installMultiple(this, apks, options);
    }

    @Override
    public void uninstall(String packageName) throws IOException {
        Dadb.DefaultImpls.uninstall(this, packageName);
    }

    @Override
    public AdbStream execCmd(String... cmd) throws IOException {
        return Dadb.DefaultImpls.execCmd(this, cmd);
    }

    @Override
    public AdbStream abbExec(String... cmd) throws IOException {
        return Dadb.DefaultImpls.abbExec(this, cmd);
    }

    @Override
    public void root() throws IOException {
        Dadb.DefaultImpls.root(this);
    }

    @Override
    public void unroot() throws IOException {
        Dadb.DefaultImpls.unroot(this);
    }

    @Override
    public AutoCloseable tcpForward(int hostPort, int targetPort) throws InterruptedException {
        return Dadb.DefaultImpls.tcpForward(this, hostPort, targetPort);
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (Exception ignored) {
        }
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }
}
