package com.rox.controller;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Zero-dependency credential storage backed by AndroidKeyStore (AES-256-GCM).
 * Values are stored as "enc:v1:" + Base64(12-byte random IV || ciphertext+tag).
 * Transparently migrates legacy plaintext entries on first read and fails safe
 * without crashing on corrupted ciphertexts or broken OEM KeyStore ROMs.
 */
final class SecureKeyStore {
    static final String PREFIX = "enc:v1:";
    static final String LEGACY_GEMINI_KEY = "gemini_key";
    static final String GEMINI_KEY = "ai_key_gemini";

    private static final String ANDROID_KEY_STORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "rox_creds_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int KEY_BITS = 256;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    interface CipherBackend {
        String encrypt(String plain) throws Exception;
        String decrypt(String encodedPayload) throws Exception;
    }

    private static final SecureRandom RNG = new SecureRandom();
    private static volatile CipherBackend testBackend;
    private static volatile CipherBackend cachedAndroidBackend;
    private static volatile boolean androidBackendFailed;

    private SecureKeyStore() {}

    static CipherBackend createAesGcmBackend(SecretKey key) {
        return createAesGcmBackend(key, false);
    }

    private static CipherBackend createAesGcmBackend(SecretKey key, boolean androidKeyStore) {
        return new CipherBackend() {
            @Override
            public String encrypt(String plain) throws Exception {
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                byte[] iv;
                if (androidKeyStore) {
                    // AndroidKeyStore with setRandomizedEncryptionRequired(true) forbids caller-supplied IVs.
                    cipher.init(Cipher.ENCRYPT_MODE, key);
                    iv = cipher.getIV();
                    if (iv == null || iv.length != IV_BYTES) {
                        throw new IllegalStateException("Unexpected GCM IV length");
                    }
                } else {
                    iv = new byte[IV_BYTES];
                    RNG.nextBytes(iv);
                    cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
                }
                byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
                byte[] combined = new byte[iv.length + ct.length];
                ByteBuffer buf = ByteBuffer.wrap(combined);
                buf.put(iv);
                buf.put(ct);
                return Base64.getEncoder().encodeToString(combined);
            }

            @Override
            public String decrypt(String encodedPayload) throws Exception {
                byte[] combined = Base64.getDecoder().decode(encodedPayload);
                if (combined.length <= IV_BYTES + (TAG_BITS / 8)) {
                    throw new IllegalArgumentException("Ciphertext too short");
                }
                byte[] iv = new byte[IV_BYTES];
                byte[] ct = new byte[combined.length - IV_BYTES];
                ByteBuffer buf = ByteBuffer.wrap(combined);
                buf.get(iv);
                buf.get(ct);
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
                byte[] pt = cipher.doFinal(ct);
                return new String(pt, StandardCharsets.UTF_8);
            }
        };
    }

    static void setBackendForTest(CipherBackend backend) {
        testBackend = backend;
    }

    static void resetBackendForTest() {
        testBackend = null;
    }

    private static CipherBackend getBackend() {
        CipherBackend override = testBackend;
        if (override != null) return override;
        CipherBackend cached = cachedAndroidBackend;
        if (cached != null) return cached;
        if (androidBackendFailed) return null;
        synchronized (SecureKeyStore.class) {
            if (cachedAndroidBackend != null) return cachedAndroidBackend;
            if (androidBackendFailed) return null;
            try {
                KeyStore ks = KeyStore.getInstance(ANDROID_KEY_STORE);
                ks.load(null);
                SecretKey key = null;
                if (ks.containsAlias(KEY_ALIAS)) {
                    KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
                    if (entry instanceof KeyStore.SecretKeyEntry) {
                        key = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                    }
                }
                if (key == null) {
                    KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE);
                    // Avoid setUnlockedDeviceRequired, biometric auth, and StrongBox for broad OEM ROM compatibility.
                    KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(KEY_BITS)
                            .setRandomizedEncryptionRequired(true)
                            .build();
                    kg.init(spec);
                    key = kg.generateKey();
                }
                cachedAndroidBackend = createAesGcmBackend(key, true);
                return cachedAndroidBackend;
            } catch (Throwable ignored) {
                androidBackendFailed = true;
                return null;
            }
        }
    }

    static void putSecret(SharedPreferences prefs, String key, String value) {
        if (prefs == null || key == null || key.isEmpty()) return;
        SharedPreferences.Editor ed = prefs.edit();
        putSecret(ed, key, value);
        ed.apply();
    }

    static void putSecret(SharedPreferences.Editor ed, String key, String value) {
        if (ed == null || key == null || key.isEmpty()) return;
        if (value == null || value.isEmpty()) {
            ed.remove(key);
            return;
        }
        String stored = encryptForStorage(value);
        ed.putString(key, stored);
    }

    static String getSecret(SharedPreferences prefs, String key) {
        if (prefs == null || key == null || key.isEmpty()) return "";
        String raw;
        try {
            raw = prefs.getString(key, "");
        } catch (Throwable ignored) {
            return "";
        }
        if (raw == null || raw.isEmpty()) return "";
        if (raw.startsWith(PREFIX)) {
            CipherBackend backend = getBackend();
            if (backend == null) {
                return "";
            }
            try {
                return backend.decrypt(raw.substring(PREFIX.length()));
            } catch (Throwable ignored) {
                // Clear only this corrupted/invalidated entry so startup never crashes.
                try {
                    prefs.edit().remove(key).apply();
                } catch (Throwable ignored2) {
                }
                return "";
            }
        }
        // Transparently migrate legacy plaintext value on first read.
        CipherBackend backend = getBackend();
        if (backend != null) {
            try {
                String enc = PREFIX + backend.encrypt(raw);
                prefs.edit().putString(key, enc).apply();
            } catch (Throwable ignored) {
                // Keep returning plaintext if KeyStore encryption fails on this ROM.
            }
        }
        return raw;
    }

    static void removeSecret(SharedPreferences prefs, String key) {
        if (prefs == null || key == null || key.isEmpty()) return;
        prefs.edit().remove(key).apply();
    }

    static void removeSecret(SharedPreferences.Editor ed, String key) {
        if (ed == null || key == null || key.isEmpty()) return;
        ed.remove(key);
    }

    /**
     * Reads ai_key_gemini and migrates any legacy plaintext gemini_key entry into encrypted
     * ai_key_gemini storage, deleting the legacy gemini_key entry afterward.
     */
    static String migrateLegacyGeminiKey(SharedPreferences prefs) {
        if (prefs == null) return "";
        String current = getSecret(prefs, GEMINI_KEY);
        boolean hasLegacy;
        try {
            hasLegacy = prefs.contains(LEGACY_GEMINI_KEY);
        } catch (Throwable ignored) {
            return current;
        }
        if (!hasLegacy) return current;

        String legacy = getSecret(prefs, LEGACY_GEMINI_KEY);
        if (current.isEmpty() && !legacy.isEmpty()) {
            putSecret(prefs, GEMINI_KEY, legacy);
            current = legacy;
        }
        prefs.edit().remove(LEGACY_GEMINI_KEY).apply();
        return current;
    }

    private static String encryptForStorage(String plain) {
        CipherBackend backend = getBackend();
        if (backend == null) return plain;
        try {
            return PREFIX + backend.encrypt(plain);
        } catch (Throwable ignored) {
            // Degrade gracefully without crashing if an OEM KeyStore refuses encryption.
            return plain;
        }
    }
}
