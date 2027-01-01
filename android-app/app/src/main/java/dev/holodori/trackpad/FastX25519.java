package dev.holodori.trackpad;

import java.util.Arrays;

/**
 * Constant-time X25519 (RFC 7748) using Ref10 10-limb radix-2^25.5 arithmetic
 * in 64-bit {@code long} registers with reusable scratch arrays (zero heap
 * allocations per scalar multiplication).
 */
final class FastX25519 {
    private static final byte[] BASEPOINT = new byte[32];
    static {
        BASEPOINT[0] = 9;
    }

    private final long[] x1 = new long[10];
    private final long[] x2 = new long[10];
    private final long[] z2 = new long[10];
    private final long[] x3 = new long[10];
    private final long[] z3 = new long[10];
    private final long[] t0 = new long[10];
    private final long[] t1 = new long[10];
    private final long[] t2 = new long[10];
    private final long[] t3 = new long[10];
    private final byte[] clamped = new byte[32];

    /** Derives the 32-byte X25519 public key from {@code privateKey}. */
    void publicFromPrivate(byte[] out, int outOff, byte[] privateKey) {
        scalarmult(out, outOff, privateKey, BASEPOINT);
    }

    /**
     * Computes X25519({@code scalar}, {@code point}) into {@code out[outOff..outOff+32]}.
     * Returns {@code true} if the result is non-zero, or {@code false} if the peer
     * contributed a low-order point (all-zero shared secret).
     */
    boolean scalarmult(byte[] out, int outOff, byte[] scalar, byte[] point) {
        System.arraycopy(scalar, 0, clamped, 0, 32);
        clamped[0] &= (byte) 248;
        clamped[31] &= (byte) 127;
        clamped[31] |= (byte) 64;

        fromBytes(x1, point);
        Arrays.fill(x2, 0L);
        x2[0] = 1L;
        Arrays.fill(z2, 0L);
        System.arraycopy(x1, 0, x3, 0, 10);
        Arrays.fill(z3, 0L);
        z3[0] = 1L;

        long swap = 0L;
        for (int pos = 254; pos >= 0; pos--) {
            long bit = (clamped[pos >>> 3] >>> (pos & 7)) & 1L;
            swap ^= bit;
            cswap(x2, x3, swap);
            cswap(z2, z3, swap);
            swap = bit;

            sub(t0, x3, z3);
            sub(t1, x2, z2);
            add(x2, x2, z2);
            add(z2, x3, z3);
            mul(z3, t0, x2);
            mul(z2, z2, t1);
            sq(t0, t1);
            sq(t1, x2);
            add(x3, z3, z2);
            sub(z2, z3, z2);
            mul(x2, t1, t0);
            sub(t1, t1, t0);
            sq(z2, z2);
            mul121666(z3, t1);
            sq(x3, x3);
            add(t0, t0, z3);
            mul(z3, x1, z2);
            mul(z2, t1, t0);
        }
        cswap(x2, x3, swap);
        cswap(z2, z3, swap);

        invert(z2, z2);
        mul(x2, x2, z2);
        toBytes(out, outOff, x2);
        Arrays.fill(clamped, (byte) 0);

        int nonZero = 0;
        for (int i = 0; i < 32; i++) {
            nonZero |= out[outOff + i] & 0xFF;
        }
        return nonZero != 0;
    }

    void destroy() {
        Arrays.fill(x1, 0L);
        Arrays.fill(x2, 0L);
        Arrays.fill(z2, 0L);
        Arrays.fill(x3, 0L);
        Arrays.fill(z3, 0L);
        Arrays.fill(t0, 0L);
        Arrays.fill(t1, 0L);
        Arrays.fill(t2, 0L);
        Arrays.fill(t3, 0L);
        Arrays.fill(clamped, (byte) 0);
    }

    private static void cswap(long[] a, long[] b, long swap) {
        long mask = -swap;
        for (int i = 0; i < 10; i++) {
            long diff = mask & (a[i] ^ b[i]);
            a[i] ^= diff;
            b[i] ^= diff;
        }
    }

    private static void add(long[] out, long[] a, long[] b) {
        for (int i = 0; i < 10; i++) out[i] = a[i] + b[i];
    }

    private static void sub(long[] out, long[] a, long[] b) {
        for (int i = 0; i < 10; i++) out[i] = a[i] - b[i];
    }

    private static void mul121666(long[] out, long[] a) {
        carryStore(
                out,
                a[0] * 121666L, a[1] * 121666L, a[2] * 121666L, a[3] * 121666L, a[4] * 121666L,
                a[5] * 121666L, a[6] * 121666L, a[7] * 121666L, a[8] * 121666L, a[9] * 121666L
        );
    }

    private static void mul(long[] out, long[] f, long[] g) {
        long f0 = f[0], f1 = f[1], f2 = f[2], f3 = f[3], f4 = f[4];
        long f5 = f[5], f6 = f[6], f7 = f[7], f8 = f[8], f9 = f[9];
        long g0 = g[0], g1 = g[1], g2 = g[2], g3 = g[3], g4 = g[4];
        long g5 = g[5], g6 = g[6], g7 = g[7], g8 = g[8], g9 = g[9];

        long g1_19 = 19L * g1, g2_19 = 19L * g2, g3_19 = 19L * g3, g4_19 = 19L * g4;
        long g5_19 = 19L * g5, g6_19 = 19L * g6, g7_19 = 19L * g7, g8_19 = 19L * g8, g9_19 = 19L * g9;
        long f1_2 = 2L * f1, f3_2 = 2L * f3, f5_2 = 2L * f5, f7_2 = 2L * f7, f9_2 = 2L * f9;

        long h0 = f0 * g0 + f1_2 * g9_19 + f2 * g8_19 + f3_2 * g7_19 + f4 * g6_19
                + f5_2 * g5_19 + f6 * g4_19 + f7_2 * g3_19 + f8 * g2_19 + f9_2 * g1_19;
        long h1 = f0 * g1 + f1 * g0 + f2 * g9_19 + f3 * g8_19 + f4 * g7_19
                + f5 * g6_19 + f6 * g5_19 + f7 * g4_19 + f8 * g3_19 + f9 * g2_19;
        long h2 = f0 * g2 + f1_2 * g1 + f2 * g0 + f3_2 * g9_19 + f4 * g8_19
                + f5_2 * g7_19 + f6 * g6_19 + f7_2 * g5_19 + f8 * g4_19 + f9_2 * g3_19;
        long h3 = f0 * g3 + f1 * g2 + f2 * g1 + f3 * g0 + f4 * g9_19
                + f5 * g8_19 + f6 * g7_19 + f7 * g6_19 + f8 * g5_19 + f9 * g4_19;
        long h4 = f0 * g4 + f1_2 * g3 + f2 * g2 + f3_2 * g1 + f4 * g0
                + f5_2 * g9_19 + f6 * g8_19 + f7_2 * g7_19 + f8 * g6_19 + f9_2 * g5_19;
        long h5 = f0 * g5 + f1 * g4 + f2 * g3 + f3 * g2 + f4 * g1
                + f5 * g0 + f6 * g9_19 + f7 * g8_19 + f8 * g7_19 + f9 * g6_19;
        long h6 = f0 * g6 + f1_2 * g5 + f2 * g4 + f3_2 * g3 + f4 * g2
                + f5_2 * g1 + f6 * g0 + f7_2 * g9_19 + f8 * g8_19 + f9_2 * g7_19;
        long h7 = f0 * g7 + f1 * g6 + f2 * g5 + f3 * g4 + f4 * g3
                + f5 * g2 + f6 * g1 + f7 * g0 + f8 * g9_19 + f9 * g8_19;
        long h8 = f0 * g8 + f1_2 * g7 + f2 * g6 + f3_2 * g5 + f4 * g4
                + f5_2 * g3 + f6 * g2 + f7_2 * g1 + f8 * g0 + f9_2 * g9_19;
        long h9 = f0 * g9 + f1 * g8 + f2 * g7 + f3 * g6 + f4 * g5
                + f5 * g4 + f6 * g3 + f7 * g2 + f8 * g1 + f9 * g0;

        carryStore(out, h0, h1, h2, h3, h4, h5, h6, h7, h8, h9);
    }

    private static void sq(long[] out, long[] f) {
        long f0 = f[0], f1 = f[1], f2 = f[2], f3 = f[3], f4 = f[4];
        long f5 = f[5], f6 = f[6], f7 = f[7], f8 = f[8], f9 = f[9];
        long f0_2 = 2L * f0, f1_2 = 2L * f1, f2_2 = 2L * f2, f3_2 = 2L * f3, f4_2 = 2L * f4;
        long f5_2 = 2L * f5, f6_2 = 2L * f6, f7_2 = 2L * f7;
        long f5_38 = 38L * f5, f6_19 = 19L * f6, f7_38 = 38L * f7, f8_19 = 19L * f8, f9_38 = 38L * f9;

        long h0 = f0 * f0 + f1_2 * f9_38 + f2_2 * f8_19 + f3_2 * f7_38 + f4_2 * f6_19 + f5 * f5_38;
        long h1 = f0_2 * f1 + f2 * f9_38 + f3_2 * f8_19 + f4 * f7_38 + f5_2 * f6_19;
        long h2 = f0_2 * f2 + f1_2 * f1 + f3_2 * f9_38 + f4_2 * f8_19 + f5_2 * f7_38 + f6 * f6_19;
        long h3 = f0_2 * f3 + f1_2 * f2 + f4 * f9_38 + f5_2 * f8_19 + f6 * f7_38;
        long h4 = f0_2 * f4 + f1_2 * f3_2 + f2 * f2 + f5_2 * f9_38 + f6_2 * f8_19 + f7 * f7_38;
        long h5 = f0_2 * f5 + f1_2 * f4 + f2_2 * f3 + f6 * f9_38 + f7_2 * f8_19;
        long h6 = f0_2 * f6 + f1_2 * f5_2 + f2_2 * f4 + f3_2 * f3 + f7_2 * f9_38 + f8 * f8_19;
        long h7 = f0_2 * f7 + f1_2 * f6 + f2_2 * f5 + f3_2 * f4 + f8 * f9_38;
        long h8 = f0_2 * f8 + f1_2 * f7_2 + f2_2 * f6 + f3_2 * f5_2 + f4 * f4 + f9 * f9_38;
        long h9 = f0_2 * f9 + f1_2 * f8 + f2_2 * f7 + f3_2 * f6 + f4_2 * f5;

        carryStore(out, h0, h1, h2, h3, h4, h5, h6, h7, h8, h9);
    }

    private static void carryStore(
            long[] out,
            long h0, long h1, long h2, long h3, long h4,
            long h5, long h6, long h7, long h8, long h9
    ) {
        long c0 = (h0 + (1L << 25)) >> 26; h1 += c0; h0 -= c0 << 26;
        long c4 = (h4 + (1L << 25)) >> 26; h5 += c4; h4 -= c4 << 26;
        long c1 = (h1 + (1L << 24)) >> 25; h2 += c1; h1 -= c1 << 25;
        long c5 = (h5 + (1L << 24)) >> 25; h6 += c5; h5 -= c5 << 25;
        long c2 = (h2 + (1L << 25)) >> 26; h3 += c2; h2 -= c2 << 26;
        long c6 = (h6 + (1L << 25)) >> 26; h7 += c6; h6 -= c6 << 26;
        long c3 = (h3 + (1L << 24)) >> 25; h4 += c3; h3 -= c3 << 25;
        long c7 = (h7 + (1L << 24)) >> 25; h8 += c7; h7 -= c7 << 25;
        long c4b = (h4 + (1L << 25)) >> 26; h5 += c4b; h4 -= c4b << 26;
        long c8 = (h8 + (1L << 25)) >> 26; h9 += c8; h8 -= c8 << 26;
        long c9 = (h9 + (1L << 24)) >> 25; h0 += c9 * 19L; h9 -= c9 << 25;
        long c0b = (h0 + (1L << 25)) >> 26; h1 += c0b; h0 -= c0b << 26;
        out[0] = h0; out[1] = h1; out[2] = h2; out[3] = h3; out[4] = h4;
        out[5] = h5; out[6] = h6; out[7] = h7; out[8] = h8; out[9] = h9;
    }

    private void invert(long[] out, long[] z) {
        sq(t0, z);
        sq(t1, t0);
        sq(t1, t1);
        mul(t1, z, t1);
        mul(t0, t0, t1);
        sq(t2, t0);
        mul(t1, t1, t2);
        sq(t2, t1);
        for (int i = 1; i < 5; i++) sq(t2, t2);
        mul(t1, t2, t1);
        sq(t2, t1);
        for (int i = 1; i < 10; i++) sq(t2, t2);
        mul(t2, t2, t1);
        sq(t3, t2);
        for (int i = 1; i < 20; i++) sq(t3, t3);
        mul(t2, t3, t2);
        sq(t2, t2);
        for (int i = 1; i < 10; i++) sq(t2, t2);
        mul(t1, t2, t1);
        sq(t2, t1);
        for (int i = 1; i < 50; i++) sq(t2, t2);
        mul(t2, t2, t1);
        sq(t3, t2);
        for (int i = 1; i < 100; i++) sq(t3, t3);
        mul(t2, t3, t2);
        sq(t2, t2);
        for (int i = 1; i < 50; i++) sq(t2, t2);
        mul(t1, t2, t1);
        sq(t1, t1);
        for (int i = 1; i < 5; i++) sq(t1, t1);
        mul(out, t1, t0);
    }

    private static long load4(byte[] s, int off) {
        return (s[off] & 0xFFL)
                | ((s[off + 1] & 0xFFL) << 8)
                | ((s[off + 2] & 0xFFL) << 16)
                | ((s[off + 3] & 0xFFL) << 24);
    }

    private static long load3(byte[] s, int off) {
        return (s[off] & 0xFFL)
                | ((s[off + 1] & 0xFFL) << 8)
                | ((s[off + 2] & 0xFFL) << 16);
    }

    private static void fromBytes(long[] h, byte[] s) {
        long h0 = load4(s, 0);
        long h1 = load3(s, 4) << 6;
        long h2 = load3(s, 7) << 5;
        long h3 = load3(s, 10) << 3;
        long h4 = load3(s, 13) << 2;
        long h5 = load4(s, 16);
        long h6 = load3(s, 20) << 7;
        long h7 = load3(s, 23) << 5;
        long h8 = load3(s, 26) << 4;
        long h9 = (load3(s, 29) & 0x7FFFFFL) << 2; // Clear bit 255 per RFC 7748.
        carryStore(h, h0, h1, h2, h3, h4, h5, h6, h7, h8, h9);
    }

    private static void toBytes(byte[] s, int off, long[] h) {
        long h0 = h[0], h1 = h[1], h2 = h[2], h3 = h[3], h4 = h[4];
        long h5 = h[5], h6 = h[6], h7 = h[7], h8 = h[8], h9 = h[9];
        long q = (19L * h9 + (1L << 24)) >> 25;
        q = (h0 + q) >> 26;
        q = (h1 + q) >> 25;
        q = (h2 + q) >> 26;
        q = (h3 + q) >> 25;
        q = (h4 + q) >> 26;
        q = (h5 + q) >> 25;
        q = (h6 + q) >> 26;
        q = (h7 + q) >> 25;
        q = (h8 + q) >> 26;
        q = (h9 + q) >> 25;
        h0 += 19L * q;
        long c0 = h0 >> 26; h1 += c0; h0 -= c0 << 26;
        long c1 = h1 >> 25; h2 += c1; h1 -= c1 << 25;
        long c2 = h2 >> 26; h3 += c2; h2 -= c2 << 26;
        long c3 = h3 >> 25; h4 += c3; h3 -= c3 << 25;
        long c4 = h4 >> 26; h5 += c4; h4 -= c4 << 26;
        long c5 = h5 >> 25; h6 += c5; h5 -= c5 << 25;
        long c6 = h6 >> 26; h7 += c6; h6 -= c6 << 26;
        long c7 = h7 >> 25; h8 += c7; h7 -= c7 << 25;
        long c8 = h8 >> 26; h9 += c8; h8 -= c8 << 26;
        long c9 = h9 >> 25; h9 -= c9 << 25;

        s[off] = (byte) h0;
        s[off + 1] = (byte) (h0 >> 8);
        s[off + 2] = (byte) (h0 >> 16);
        s[off + 3] = (byte) ((h0 >> 24) | (h1 << 2));
        s[off + 4] = (byte) (h1 >> 6);
        s[off + 5] = (byte) (h1 >> 14);
        s[off + 6] = (byte) ((h1 >> 22) | (h2 << 3));
        s[off + 7] = (byte) (h2 >> 5);
        s[off + 8] = (byte) (h2 >> 13);
        s[off + 9] = (byte) ((h2 >> 21) | (h3 << 5));
        s[off + 10] = (byte) (h3 >> 3);
        s[off + 11] = (byte) (h3 >> 11);
        s[off + 12] = (byte) ((h3 >> 19) | (h4 << 6));
        s[off + 13] = (byte) (h4 >> 2);
        s[off + 14] = (byte) (h4 >> 10);
        s[off + 15] = (byte) (h4 >> 18);
        s[off + 16] = (byte) h5;
        s[off + 17] = (byte) (h5 >> 8);
        s[off + 18] = (byte) (h5 >> 16);
        s[off + 19] = (byte) ((h5 >> 24) | (h6 << 1));
        s[off + 20] = (byte) (h6 >> 7);
        s[off + 21] = (byte) (h6 >> 15);
        s[off + 22] = (byte) ((h6 >> 23) | (h7 << 3));
        s[off + 23] = (byte) (h7 >> 5);
        s[off + 24] = (byte) (h7 >> 13);
        s[off + 25] = (byte) ((h7 >> 21) | (h8 << 4));
        s[off + 26] = (byte) (h8 >> 4);
        s[off + 27] = (byte) (h8 >> 12);
        s[off + 28] = (byte) ((h8 >> 20) | (h9 << 6));
        s[off + 29] = (byte) (h9 >> 2);
        s[off + 30] = (byte) (h9 >> 10);
        s[off + 31] = (byte) (h9 >> 18);
    }
}
