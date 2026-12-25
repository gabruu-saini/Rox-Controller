package com.rox.controller;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Locale;

import dadb.AdbKeyPair;
import dadb.PKCS8;

/**
 * Thread-safe persistent RSA ADB keypair storage in {@code filesDir/adb/}.
 * Automatically recovers from missing, partial, or corrupted key files by regenerating them.
 */
public final class AdbKeyStore {
    public static final String KEY_DIR = "adb";
    public static final String PRIVATE_KEY_NAME = "adbkey";
    public static final String PUBLIC_KEY_NAME = "adbkey.pub";
    public static final String CERT_NAME = "adbkey.x509.der";

    private static final Object LOCK = new Object();

    private AdbKeyStore() {}

    public static File getKeyDir(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        return new File(context.getApplicationContext().getFilesDir(), KEY_DIR);
    }

    public static File getPrivateKeyFile(Context context) {
        return new File(getKeyDir(context), PRIVATE_KEY_NAME);
    }

    public static File getPublicKeyFile(Context context) {
        return new File(getKeyDir(context), PUBLIC_KEY_NAME);
    }

    public static AdbKeyPair loadOrCreate(Context context) throws IOException {
        return loadOrCreate(getKeyDir(context));
    }

    public static AdbKeyPair loadOrCreate(File dir) throws IOException {
        if (dir == null) {
            throw new IOException("ADB key directory is unavailable.");
        }
        synchronized (LOCK) {
            ensureDir(dir);
            File priv = new File(dir, PRIVATE_KEY_NAME);
            File pub = new File(dir, PUBLIC_KEY_NAME);

            if (isUsableFile(priv) && isUsableFile(pub)) {
                try {
                    AdbKeyPair pair = AdbKeyPair.Companion.read(priv, pub);
                    if (pair != null) {
                        return pair;
                    }
                } catch (Exception ignored) {
                    // Corrupted or unreadable keypair — fall through to clean regeneration.
                }
            }
            return generateFreshLocked(dir, priv, pub);
        }
    }

    /**
     * Loads the persistent RSA-2048 {@link KeyPair} backed by {@code adbkey} (PKCS#8)
     * without changing {@code dadb.AdbKeyPair}'s on-disk format.
     */
    public static KeyPair loadOrCreateKeyPair(Context context) throws IOException {
        return loadOrCreateKeyPair(getKeyDir(context));
    }

    public static KeyPair loadOrCreateKeyPair(File dir) throws IOException {
        synchronized (LOCK) {
            loadOrCreate(dir);
            File priv = new File(dir, PRIVATE_KEY_NAME);
            byte[] pkcs8Bytes = readBytesLimited(priv, 16 * 1024);
            try {
                PrivateKey privateKey = PKCS8.INSTANCE.parse(pkcs8Bytes);
                if (!(privateKey instanceof RSAPrivateCrtKey)) {
                    throw new IOException("ADB private key is not an RSA CRT key.");
                }
                RSAPrivateCrtKey crt = (RSAPrivateCrtKey) privateKey;
                PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(
                        new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
                return new KeyPair(publicKey, privateKey);
            } catch (IOException e) {
                throw e;
            } catch (GeneralSecurityException e) {
                throw new IOException("Could not derive RSA KeyPair from adbkey.", e);
            }
        }
    }

    /**
     * Loads or generates a self-signed X.509 v3 certificate matching {@code adbkey}
     * for Android 11+ Wireless Debugging mTLS client authentication.
     */
    public static X509Certificate loadOrCreateCertificate(Context context) throws IOException {
        return loadOrCreateCertificate(getKeyDir(context));
    }

    public static X509Certificate loadOrCreateCertificate(File dir) throws IOException {
        synchronized (LOCK) {
            KeyPair kp = loadOrCreateKeyPair(dir);
            File certFile = new File(dir, CERT_NAME);
            if (isUsableFile(certFile)) {
                try {
                    byte[] raw = readBytesLimited(certFile, 16 * 1024);
                    X509Certificate existing = (X509Certificate) CertificateFactory.getInstance("X.509")
                            .generateCertificate(new ByteArrayInputStream(raw));
                    existing.checkValidity();
                    if (Arrays.equals(existing.getPublicKey().getEncoded(), kp.getPublic().getEncoded())) {
                        return existing;
                    }
                } catch (Exception ignored) {
                    // Expired, mismatched, or corrupt cert — rebuild cleanly.
                }
            }
            try {
                X509Certificate fresh = AdbX509CertBuilder.buildSelfSigned(kp);
                try (FileOutputStream out = new FileOutputStream(certFile)) {
                    out.write(fresh.getEncoded());
                }
                return fresh;
            } catch (GeneralSecurityException e) {
                throw new IOException("Could not build self-signed ADB X.509 certificate.", e);
            }
        }
    }

    public static AdbKeyPair regenerate(Context context) throws IOException {
        return regenerate(getKeyDir(context));
    }

    public static AdbKeyPair regenerate(File dir) throws IOException {
        if (dir == null) {
            throw new IOException("ADB key directory is unavailable.");
        }
        synchronized (LOCK) {
            ensureDir(dir);
            return generateFreshLocked(
                    dir,
                    new File(dir, PRIVATE_KEY_NAME),
                    new File(dir, PUBLIC_KEY_NAME));
        }
    }

    /** Returns a short colon-separated SHA-256 fingerprint of {@code adbkey.pub}, or {@code ""}. */
    public static String fingerprint(Context context) {
        try {
            return fingerprint(getKeyDir(context));
        } catch (Exception e) {
            return "";
        }
    }

    public static String fingerprint(File dir) {
        if (dir == null) return "";
        synchronized (LOCK) {
            File pub = new File(dir, PUBLIC_KEY_NAME);
            if (!isUsableFile(pub)) return "";
            try {
                byte[] bytes = readBytesLimited(pub, 16 * 1024);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(8, digest.length); i++) {
                    if (i > 0) sb.append(':');
                    sb.append(String.format(Locale.US, "%02X", digest[i] & 0xff));
                }
                return sb.toString();
            } catch (Exception e) {
                return "";
            }
        }
    }

    private static AdbKeyPair generateFreshLocked(File dir, File priv, File pub) throws IOException {
        safeDelete(priv);
        safeDelete(pub);
        try {
            ensureDir(dir);
            AdbKeyPair.Companion.generate(priv, pub);
            restrictPrivateKeyPermissions(priv);
            if (!isUsableFile(priv) || !isUsableFile(pub)) {
                throw new IOException("Generated ADB key files are missing or empty.");
            }
            AdbKeyPair pair = AdbKeyPair.Companion.read(priv, pub);
            if (pair == null) {
                throw new IOException("Generated ADB keypair could not be loaded.");
            }
            return pair;
        } catch (IOException e) {
            safeDelete(priv);
            safeDelete(pub);
            throw e;
        } catch (Exception e) {
            safeDelete(priv);
            safeDelete(pub);
            String msg = e.getMessage();
            throw new IOException(
                    "Could not create ADB RSA keypair" + (msg != null && !msg.isEmpty() ? ": " + msg : "."),
                    e);
        }
    }

    private static void ensureDir(File dir) throws IOException {
        if (dir.isDirectory()) return;
        if (dir.exists() && !dir.delete()) {
            throw new IOException("ADB key path exists and is not a directory: " + dir.getName());
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Unable to create ADB key directory: " + dir.getName());
        }
    }

    private static boolean isUsableFile(File f) {
        return f != null && f.isFile() && f.length() > 0;
    }

    private static void safeDelete(File f) {
        try {
            if (f != null && f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private static void restrictPrivateKeyPermissions(File priv) {
        try {
            //noinspection ResultOfMethodCallIgnored
            priv.setReadable(false, false);
            //noinspection ResultOfMethodCallIgnored
            priv.setReadable(true, true);
            //noinspection ResultOfMethodCallIgnored
            priv.setWritable(false, false);
            //noinspection ResultOfMethodCallIgnored
            priv.setWritable(true, true);
        } catch (Exception ignored) {
        }
    }

    private static byte[] readBytesLimited(File f, int maxBytes) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Key file exceeds maximum expected size.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
