package com.rox.controller;

import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * JVM unit tests for {@link SecureKeyStore} using a real AES-256-GCM backend
 * and an in-memory {@link SharedPreferences} implementation.
 */
public class SecureKeyStoreTest {

    private InMemoryPrefs prefs;

    @Before
    public void setUp() throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        SecretKey key = kg.generateKey();
        SecureKeyStore.setBackendForTest(SecureKeyStore.createAesGcmBackend(key));
        prefs = new InMemoryPrefs();
    }

    @After
    public void tearDown() {
        SecureKeyStore.resetBackendForTest();
    }

    @Test
    public void testAesGcmRoundTripAndFreshRandomIv() {
        SecureKeyStore.putSecret(prefs, "ai_key_gemini", "AIza-test-secret-123");
        String stored1 = prefs.getString("ai_key_gemini", "");
        assertTrue(stored1.startsWith(SecureKeyStore.PREFIX));
        assertFalse(stored1.contains("AIza-test-secret-123"));
        assertEquals("AIza-test-secret-123", SecureKeyStore.getSecret(prefs, "ai_key_gemini"));

        // Encrypting the same value again must produce a distinct ciphertext (fresh 12-byte IV)
        SecureKeyStore.putSecret(prefs, "ai_key_gemini", "AIza-test-secret-123");
        String stored2 = prefs.getString("ai_key_gemini", "");
        assertTrue(stored2.startsWith(SecureKeyStore.PREFIX));
        assertNotEquals(stored1, stored2);
        assertEquals("AIza-test-secret-123", SecureKeyStore.getSecret(prefs, "ai_key_gemini"));
    }

    @Test
    public void testTransparentPlaintextMigrationOnFirstRead() {
        prefs.edit().putString("token", "legacy-pair-token-hex").apply();
        assertFalse(prefs.getString("token", "").startsWith(SecureKeyStore.PREFIX));

        String read = SecureKeyStore.getSecret(prefs, "token");
        assertEquals("legacy-pair-token-hex", read);

        String afterRaw = prefs.getString("token", "");
        assertTrue(afterRaw.startsWith(SecureKeyStore.PREFIX));
        assertFalse(afterRaw.contains("legacy-pair-token-hex"));
        assertEquals("legacy-pair-token-hex", SecureKeyStore.getSecret(prefs, "token"));
    }

    @Test
    public void testCorruptedCiphertextClearsOnlyBadEntryWithoutCrashing() {
        SecureKeyStore.putSecret(prefs, "token", "valid-token");
        prefs.edit().putString("ai_key_gemini", SecureKeyStore.PREFIX + "not-valid-gcm-data!!!").apply();

        assertEquals("", SecureKeyStore.getSecret(prefs, "ai_key_gemini"));
        assertFalse("Corrupted entry should be removed", prefs.contains("ai_key_gemini"));
        assertTrue("Sibling entry must stay intact", prefs.contains("token"));
        assertEquals("valid-token", SecureKeyStore.getSecret(prefs, "token"));
    }

    @Test
    public void testLegacyGeminiKeyMigrationAndDeletion() {
        // Case 1: Only legacy gemini_key exists -> migrated into encrypted ai_key_gemini and legacy deleted
        prefs.edit().putString(SecureKeyStore.LEGACY_GEMINI_KEY, "old-plain-gemini").apply();
        String migrated = SecureKeyStore.migrateLegacyGeminiKey(prefs);
        assertEquals("old-plain-gemini", migrated);
        assertFalse(prefs.contains(SecureKeyStore.LEGACY_GEMINI_KEY));
        assertTrue(prefs.getString(SecureKeyStore.GEMINI_KEY, "").startsWith(SecureKeyStore.PREFIX));
        assertEquals("old-plain-gemini", SecureKeyStore.getSecret(prefs, SecureKeyStore.GEMINI_KEY));

        // Case 2: Both exist -> keep ai_key_gemini and still delete legacy gemini_key
        SecureKeyStore.putSecret(prefs, SecureKeyStore.GEMINI_KEY, "newer-gemini");
        prefs.edit().putString(SecureKeyStore.LEGACY_GEMINI_KEY, "stale-gemini").apply();
        String kept = SecureKeyStore.migrateLegacyGeminiKey(prefs);
        assertEquals("newer-gemini", kept);
        assertFalse(prefs.contains(SecureKeyStore.LEGACY_GEMINI_KEY));
        assertEquals("newer-gemini", SecureKeyStore.getSecret(prefs, SecureKeyStore.GEMINI_KEY));
    }

    @Test
    public void testEmptyPutRemovesEntry() {
        SecureKeyStore.putSecret(prefs, "ai_key_openai", "sk-temp");
        assertTrue(prefs.contains("ai_key_openai"));
        SecureKeyStore.putSecret(prefs, "ai_key_openai", "");
        assertFalse(prefs.contains("ai_key_openai"));
        assertEquals("", SecureKeyStore.getSecret(prefs, "ai_key_openai"));
    }

    @Test
    public void testBrokenBackendFailsSafeWithoutCrashing() {
        SecureKeyStore.setBackendForTest(new SecureKeyStore.CipherBackend() {
            @Override
            public String encrypt(String plain) {
                throw new RuntimeException("OEM KeyStore broken");
            }

            @Override
            public String decrypt(String encodedPayload) {
                throw new RuntimeException("OEM KeyStore broken");
            }
        });
        // Storing degrades gracefully instead of crashing
        SecureKeyStore.putSecret(prefs, "token", "fallback-val");
        assertEquals("fallback-val", SecureKeyStore.getSecret(prefs, "token"));

        // Corrupted/undecryptable enc:v1 entry returns empty cleanly
        prefs.edit().putString("ai_key_groq", SecureKeyStore.PREFIX + "AAAA").apply();
        assertEquals("", SecureKeyStore.getSecret(prefs, "ai_key_groq"));
    }

    /** Minimal in-memory SharedPreferences fake for JVM unit testing. */
    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            return v instanceof Set ? new HashSet<>((Set<String>) v) : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() { return new MemEditor(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        private final class MemEditor implements Editor {
            private final Map<String, Object> pending = new HashMap<>();
            private final Set<String> removals = new HashSet<>();
            private boolean clearAll;

            @Override public Editor putString(String key, String value) {
                if (value == null) removals.add(key);
                else { pending.put(key, value); removals.remove(key); }
                return this;
            }
            @Override public Editor putStringSet(String key, Set<String> values) {
                if (values == null) removals.add(key);
                else { pending.put(key, new HashSet<>(values)); removals.remove(key); }
                return this;
            }
            @Override public Editor putInt(String key, int value) { pending.put(key, value); removals.remove(key); return this; }
            @Override public Editor putLong(String key, long value) { pending.put(key, value); removals.remove(key); return this; }
            @Override public Editor putFloat(String key, float value) { pending.put(key, value); removals.remove(key); return this; }
            @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); removals.remove(key); return this; }
            @Override public Editor remove(String key) { removals.add(key); pending.remove(key); return this; }
            @Override public Editor clear() { clearAll = true; pending.clear(); removals.clear(); return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clearAll) data.clear();
                for (String r : removals) data.remove(r);
                data.putAll(pending);
            }
        }
    }
}
