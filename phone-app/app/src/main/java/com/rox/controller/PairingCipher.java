package com.rox.controller;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java implementation of AOSP {@code aes_128_gcm.cpp} and {@code PairingPacketHeader} /
 * {@code PeerInfo} wire framing from {@code pairing_connection.cpp}.
 */
final class PairingCipher {
    static final byte PACKET_VERSION = 1;
    static final byte TYPE_SPAKE2_MSG = 0;
    static final byte TYPE_PEER_INFO = 1;
    static final int HEADER_SIZE = 6;
    static final int PEER_INFO_SIZE = 8192;
    static final int MAX_PAYLOAD_SIZE = PEER_INFO_SIZE * 2;
    static final byte PEER_INFO_TYPE_ADB_RSA_PUB_KEY = 0;
    static final byte PEER_INFO_TYPE_ADB_DEVICE_GUID = 1;

    private static final int AES_KEY_LEN = 16;
    private static final int GCM_NONCE_LEN = 12;
    private static final int GCM_TAG_BITS = 128;
    /** Exact info string from AOSP aes_128_gcm.cpp (sizeof(info) - 1, NO trailing NUL). */
    private static final byte[] HKDF_INFO = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII);

    static final class Packet {
        final byte version;
        final byte type;
        final byte[] payload;

        Packet(byte version, byte type, byte[] payload) {
            this.version = version;
            this.type = type;
            this.payload = payload;
        }
    }

    private final byte[] aesKey;
    private long encSequence;
    private long decSequence;

    PairingCipher(byte[] spake2KeyMaterial) {
        if (spake2KeyMaterial == null || spake2KeyMaterial.length == 0) {
            throw new IllegalArgumentException("SPAKE2 key material must not be empty");
        }
        this.aesKey = hkdfSha256(spake2KeyMaterial, null, HKDF_INFO, AES_KEY_LEN);
    }

    byte[] encrypt(byte[] plaintext) throws GeneralSecurityException {
        if (plaintext == null || plaintext.length == 0) {
            throw new IllegalArgumentException("Plaintext must not be empty");
        }
        byte[] nonce = buildNonce(encSequence);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, nonce));
        byte[] out = cipher.doFinal(plaintext);
        encSequence++;
        return out;
    }

    byte[] decrypt(byte[] ciphertext) throws GeneralSecurityException {
        if (ciphertext == null || ciphertext.length < 16) {
            throw new IllegalArgumentException("Ciphertext too short");
        }
        byte[] nonce = buildNonce(decSequence);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, nonce));
        byte[] out = cipher.doFinal(ciphertext);
        decSequence++;
        return out;
    }

    void destroy() {
        Arrays.fill(aesKey, (byte) 0);
        encSequence = 0;
        decSequence = 0;
    }

    /** 12-byte GCM nonce: uint64 little-endian sequence in bytes 0..7, zeros in bytes 8..11. */
    static byte[] buildNonce(long seq) {
        byte[] nonce = new byte[GCM_NONCE_LEN];
        long v = seq;
        for (int i = 0; i < 8; i++) {
            nonce[i] = (byte) (v & 0xFFL);
            v >>>= 8;
        }
        return nonce;
    }

    /** RFC 5869 HKDF-SHA256 (empty/null salt uses 32 zero bytes). */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int outLen) {
        if (outLen <= 0 || outLen > 255 * 32) {
            throw new IllegalArgumentException("Invalid HKDF output length");
        }
        byte[] actualSalt = (salt == null || salt.length == 0) ? new byte[32] : salt;
        byte[] prk = hmacSha256(actualSalt, ikm);
        try {
            byte[] okm = new byte[outLen];
            byte[] prev = new byte[0];
            int pos = 0;
            int counter = 1;
            while (pos < outLen) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(prk, "HmacSHA256"));
                if (prev.length > 0) mac.update(prev);
                if (info != null && info.length > 0) mac.update(info);
                mac.update((byte) counter);
                prev = mac.doFinal();
                int toCopy = Math.min(prev.length, outLen - pos);
                System.arraycopy(prev, 0, okm, pos, toCopy);
                pos += toCopy;
                counter++;
            }
            return okm;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        } finally {
            Arrays.fill(prk, (byte) 0);
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /** Encodes fixed 8192-byte AOSP {@code PeerInfo}: [type (1B)] [data (<=8191B)] [0x00 padding]. */
    static byte[] encodePeerInfo(byte type, byte[] data) {
        if (data == null || data.length > PEER_INFO_SIZE - 1) {
            throw new IllegalArgumentException("PeerInfo data exceeds " + (PEER_INFO_SIZE - 1) + " bytes");
        }
        byte[] out = new byte[PEER_INFO_SIZE];
        out[0] = type;
        System.arraycopy(data, 0, out, 1, data.length);
        return out;
    }

    static byte[] extractPeerInfoString(byte[] peerInfo) {
        if (peerInfo == null || peerInfo.length != PEER_INFO_SIZE) {
            throw new IllegalArgumentException("PeerInfo must be exactly " + PEER_INFO_SIZE + " bytes");
        }
        int end = 1;
        while (end < peerInfo.length && peerInfo[end] != 0) {
            end++;
        }
        return Arrays.copyOfRange(peerInfo, 1, end);
    }

    /** Writes 6-byte big-endian {@code PairingPacketHeader} + payload. */
    static void writePacket(OutputStream out, byte type, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > MAX_PAYLOAD_SIZE) {
            throw new IOException("Invalid pairing payload length: " + (payload == null ? 0 : payload.length));
        }
        byte[] header = new byte[HEADER_SIZE];
        header[0] = PACKET_VERSION;
        header[1] = type;
        int len = payload.length;
        header[2] = (byte) ((len >>> 24) & 0xFF);
        header[3] = (byte) ((len >>> 16) & 0xFF);
        header[4] = (byte) ((len >>> 8) & 0xFF);
        header[5] = (byte) (len & 0xFF);
        out.write(header);
        out.write(payload);
        out.flush();
    }

    /** Reads and validates 6-byte big-endian {@code PairingPacketHeader} + exact payload bytes. */
    static Packet readPacket(InputStream in) throws IOException {
        byte[] header = readFully(in, HEADER_SIZE);
        byte version = header[0];
        if (version != PACKET_VERSION) {
            throw new IOException("Unsupported pairing packet version: " + (version & 0xFF));
        }
        byte type = header[1];
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) {
            throw new IOException("Unknown pairing packet type: " + (type & 0xFF));
        }
        int len = ((header[2] & 0xFF) << 24)
                | ((header[3] & 0xFF) << 16)
                | ((header[4] & 0xFF) << 8)
                | (header[5] & 0xFF);
        if (len <= 0 || len > MAX_PAYLOAD_SIZE) {
            throw new IOException("Invalid pairing payload length: " + len);
        }
        byte[] payload = readFully(in, len);
        return new Packet(version, type, payload);
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) {
                throw new EOFException("Peer closed pairing socket after " + off + "/" + length + " bytes");
            }
            off += n;
        }
        return buf;
    }
}
