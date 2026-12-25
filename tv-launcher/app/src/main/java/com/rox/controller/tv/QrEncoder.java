package com.rox.controller.tv;

import java.nio.charset.StandardCharsets;

/**
 * Zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, Error Correction Level M, Versions 2-6).
 * Capacity: up to 106 UTF-8 bytes (Version 6-M, 41x41). Pure Java with no Android imports.
 */
final class QrEncoder {
    private static final class VersionSpec {
        final int version;
        final int size;
        final int dataBytes;
        final int ecPerBlock;
        final int numBlocks;
        final int dataPerBlock;
        final int alignCenter;

        VersionSpec(int version, int dataBytes, int ecPerBlock, int numBlocks, int alignCenter) {
            this.version = version;
            this.size = 21 + 4 * (version - 1);
            this.dataBytes = dataBytes;
            this.ecPerBlock = ecPerBlock;
            this.numBlocks = numBlocks;
            this.dataPerBlock = dataBytes / numBlocks;
            this.alignCenter = alignCenter;
        }
    }

    // Standard ISO/IEC 18004 EC Level M tables for Versions 2..6
    private static final VersionSpec[] SPECS = {
            new VersionSpec(2, 28, 16, 1, 18),   // 25x25, max 26 payload bytes
            new VersionSpec(3, 44, 26, 1, 22),   // 29x29, max 42 payload bytes
            new VersionSpec(4, 64, 18, 2, 26),   // 33x33, max 62 payload bytes
            new VersionSpec(5, 86, 24, 2, 30),   // 37x37, max 84 payload bytes
            new VersionSpec(6, 108, 16, 4, 34),  // 41x41, max 106 payload bytes
    };

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    private QrEncoder() {}

    static boolean[][] encode(String text) {
        if (text == null) throw new IllegalArgumentException("QR text is null");
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        VersionSpec spec = pickVersion(payload.length);
        if (spec == null) {
            throw new IllegalArgumentException("QR payload too long: " + payload.length + " bytes (max 106)");
        }

        byte[] data = buildDataCodewords(payload, spec);
        byte[] full = interleaveWithEc(data, spec);

        int size = spec.size;
        boolean[][] base = new boolean[size][size];
        boolean[][] isFunc = new boolean[size][size];

        drawFinder(base, isFunc, 0, 0);
        drawFinder(base, isFunc, 0, size - 7);
        drawFinder(base, isFunc, size - 7, 0);
        drawAlignment(base, isFunc, spec.alignCenter, spec.alignCenter);
        drawTiming(base, isFunc);
        // Dark module always at (4 * version + 9, 8)
        setFunc(base, isFunc, size - 8, 8, true);
        reserveFormatAreas(isFunc);

        placeCodewords(base, isFunc, full);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestGrid = null;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] cand = applyMask(base, isFunc, mask);
            writeFormatInfo(cand, 0, mask); // EC Level M = 0b00
            int pen = penalty(cand);
            if (pen < bestPenalty) {
                bestPenalty = pen;
                bestMask = mask;
                bestGrid = cand;
            }
        }
        // bestMask already applied to bestGrid
        return bestGrid != null ? bestGrid : applyMask(base, isFunc, bestMask);
    }

    private static VersionSpec pickVersion(int byteLen) {
        for (VersionSpec s : SPECS) {
            // Byte mode (4 bits) + 8-bit length = 2 bytes overhead
            if (byteLen <= s.dataBytes - 2) return s;
        }
        return null;
    }

    private static byte[] buildDataCodewords(byte[] payload, VersionSpec spec) {
        int totalBits = spec.dataBytes * 8;
        int[] bits = new int[totalBits];
        int pos = 0;
        // Mode indicator: 0100 (Byte)
        pos = appendBits(bits, pos, 0b0100, 4);
        // Character count (8 bits for Versions 1..9)
        pos = appendBits(bits, pos, payload.length, 8);
        for (byte b : payload) {
            pos = appendBits(bits, pos, b & 0xFF, 8);
        }
        // Terminator (up to 4 zero bits)
        int term = Math.min(4, totalBits - pos);
        pos += term;
        // Align to byte boundary
        int rem = pos % 8;
        if (rem != 0) pos += (8 - rem);

        byte[] out = new byte[spec.dataBytes];
        int idx = 0;
        for (int i = 0; i < pos; i += 8) {
            int val = 0;
            for (int j = 0; j < 8; j++) val = (val << 1) | bits[i + j];
            out[idx++] = (byte) val;
        }
        int pad = 0;
        while (idx < out.length) {
            out[idx++] = (byte) ((pad & 1) == 0 ? 0xEC : 0x11);
            pad++;
        }
        return out;
    }

    private static int appendBits(int[] bits, int pos, int value, int count) {
        for (int i = count - 1; i >= 0; i--) {
            bits[pos++] = (value >> i) & 1;
        }
        return pos;
    }

    private static byte[] interleaveWithEc(byte[] data, VersionSpec spec) {
        int blocks = spec.numBlocks;
        int dpb = spec.dataPerBlock;
        int ecpb = spec.ecPerBlock;
        byte[][] dataBlocks = new byte[blocks][dpb];
        byte[][] ecBlocks = new byte[blocks][ecpb];
        int[] gen = rsGenerator(ecpb);
        for (int b = 0; b < blocks; b++) {
            System.arraycopy(data, b * dpb, dataBlocks[b], 0, dpb);
            ecBlocks[b] = rsRemainder(dataBlocks[b], gen, ecpb);
        }
        byte[] result = new byte[data.length + blocks * ecpb];
        int out = 0;
        for (int i = 0; i < dpb; i++) {
            for (int b = 0; b < blocks; b++) result[out++] = dataBlocks[b][i];
        }
        for (int i = 0; i < ecpb; i++) {
            for (int b = 0; b < blocks; b++) result[out++] = ecBlocks[b][i];
        }
        return result;
    }

    private static int[] rsGenerator(int degree) {
        int[] poly = {1};
        for (int i = 0; i < degree; i++) {
            int root = GF_EXP[i];
            int[] next = new int[poly.length + 1];
            for (int j = 0; j < poly.length; j++) {
                next[j] ^= poly[j];
                next[j + 1] ^= gfMul(poly[j], root);
            }
            poly = next;
        }
        return poly;
    }

    private static byte[] rsRemainder(byte[] data, int[] gen, int ecLen) {
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            if (factor != 0) {
                for (int i = 0; i < ecLen; i++) {
                    rem[i] ^= gfMul(gen[i + 1], factor);
                }
            }
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) out[i] = (byte) rem[i];
        return out;
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static void setFunc(boolean[][] grid, boolean[][] isFunc, int r, int c, boolean dark) {
        grid[r][c] = dark;
        isFunc[r][c] = true;
    }

    private static void drawFinder(boolean[][] grid, boolean[][] isFunc, int top, int left) {
        int size = grid.length;
        for (int dr = -1; dr <= 7; dr++) {
            for (int dc = -1; dc <= 7; dc++) {
                int r = top + dr;
                int c = left + dc;
                if (r < 0 || r >= size || c < 0 || c >= size) continue;
                boolean inside = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
                boolean dark = inside && (dr == 0 || dr == 6 || dc == 0 || dc == 6
                        || (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4));
                setFunc(grid, isFunc, r, c, dark);
            }
        }
    }

    private static void drawAlignment(boolean[][] grid, boolean[][] isFunc, int cr, int cc) {
        for (int dr = -2; dr <= 2; dr++) {
            for (int dc = -2; dc <= 2; dc++) {
                int d = Math.max(Math.abs(dr), Math.abs(dc));
                setFunc(grid, isFunc, cr + dr, cc + dc, d != 1);
            }
        }
    }

    private static void drawTiming(boolean[][] grid, boolean[][] isFunc) {
        int size = grid.length;
        for (int i = 8; i < size - 8; i++) {
            boolean dark = (i & 1) == 0;
            if (!isFunc[6][i]) setFunc(grid, isFunc, 6, i, dark);
            if (!isFunc[i][6]) setFunc(grid, isFunc, i, 6, dark);
        }
    }

    private static void reserveFormatAreas(boolean[][] isFunc) {
        int size = isFunc.length;
        for (int i = 0; i <= 8; i++) {
            isFunc[8][i] = true;
            isFunc[i][8] = true;
        }
        for (int i = size - 8; i < size; i++) {
            isFunc[8][i] = true;
        }
        for (int i = size - 7; i < size; i++) {
            isFunc[i][8] = true;
        }
    }

    private static void placeCodewords(boolean[][] grid, boolean[][] isFunc, byte[] data) {
        int size = grid.length;
        int bitIdx = 0;
        int totalBits = data.length * 8;
        int col = size - 1;
        boolean up = true;
        while (col > 0) {
            if (col == 6) col--;
            for (int i = 0; i < size; i++) {
                int r = up ? (size - 1 - i) : i;
                for (int dx = 0; dx < 2; dx++) {
                    int c = col - dx;
                    if (isFunc[r][c]) continue;
                    boolean dark = false;
                    if (bitIdx < totalBits) {
                        dark = ((data[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) != 0;
                        bitIdx++;
                    }
                    grid[r][c] = dark;
                }
            }
            col -= 2;
            up = !up;
        }
    }

    private static boolean[][] applyMask(boolean[][] base, boolean[][] isFunc, int mask) {
        int size = base.length;
        boolean[][] out = new boolean[size][size];
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                boolean v = base[r][c];
                if (!isFunc[r][c] && maskBit(mask, r, c)) {
                    v = !v;
                }
                out[r][c] = v;
            }
        }
        return out;
    }

    private static boolean maskBit(int mask, int r, int c) {
        switch (mask) {
            case 0: return (r + c) % 2 == 0;
            case 1: return r % 2 == 0;
            case 2: return c % 3 == 0;
            case 3: return (r + c) % 3 == 0;
            case 4: return ((r / 2) + (c / 3)) % 2 == 0;
            case 5: return ((r * c) % 2) + ((r * c) % 3) == 0;
            case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 == 0;
            case 7: return (((r + c) % 2) + ((r * c) % 3)) % 2 == 0;
            default: return false;
        }
    }

    private static void writeFormatInfo(boolean[][] grid, int ecLevelBits, int mask) {
        int size = grid.length;
        int data = (ecLevelBits << 3) | mask;
        int rem = data << 10;
        for (int i = 14; i >= 10; i--) {
            if (((rem >> i) & 1) != 0) rem ^= (0x537 << (i - 10));
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // Top-left copy (MSB -> LSB)
        for (int i = 0; i <= 5; i++) grid[8][i] = ((bits >> (14 - i)) & 1) != 0;
        grid[8][7] = ((bits >> 8) & 1) != 0;
        grid[8][8] = ((bits >> 7) & 1) != 0;
        grid[7][8] = ((bits >> 6) & 1) != 0;
        for (int i = 0; i <= 5; i++) grid[5 - i][8] = ((bits >> (5 - i)) & 1) != 0;

        // Split copy along bottom-left and top-right
        for (int i = 0; i <= 6; i++) grid[size - 1 - i][8] = ((bits >> (14 - i)) & 1) != 0;
        for (int i = 0; i <= 7; i++) grid[8][size - 8 + i] = ((bits >> (7 - i)) & 1) != 0;
    }

    private static int penalty(boolean[][] g) {
        int n = g.length;
        int score = 0;
        // Rule 1: runs of 5+ same color in rows and cols
        for (int r = 0; r < n; r++) {
            int run = 1;
            for (int c = 1; c < n; c++) {
                if (g[r][c] == g[r][c - 1]) run++;
                else {
                    if (run >= 5) score += 3 + (run - 5);
                    run = 1;
                }
            }
            if (run >= 5) score += 3 + (run - 5);
        }
        for (int c = 0; c < n; c++) {
            int run = 1;
            for (int r = 1; r < n; r++) {
                if (g[r][c] == g[r - 1][c]) run++;
                else {
                    if (run >= 5) score += 3 + (run - 5);
                    run = 1;
                }
            }
            if (run >= 5) score += 3 + (run - 5);
        }
        // Rule 2: 2x2 same-color blocks
        for (int r = 0; r < n - 1; r++) {
            for (int c = 0; c < n - 1; c++) {
                boolean b = g[r][c];
                if (b == g[r][c + 1] && b == g[r + 1][c] && b == g[r + 1][c + 1]) score += 3;
            }
        }
        // Rule 4: dark ratio balance
        int dark = 0;
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                if (g[r][c]) dark++;
            }
        }
        int total = n * n;
        int pct = (dark * 100) / total;
        score += (Math.abs(pct - 50) / 5) * 10;
        return score;
    }
}
