package io.github.robertncl.pdflib;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;

/** SHAKE128 and SHAKE256 (FIPS 202), which Java does not offer, as digests of a fixed length or a stream. */
final class Keccak extends MessageDigest {

    private static final VarHandle LANE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long[] ROUNDS = new long[24];

    static {
        // The constants of iota are made by a shift register (3.2.5).
        int register = 1;
        for (int round = 0; round < 24; round++) {
            for (int j = 0; j < 7; j++) {
                if ((register & 1) != 0) {
                    ROUNDS[round] |= 1L << (1 << j) - 1;
                }
                register = register << 1 ^ (register >> 7) * 0x171;
            }
        }
    }

    private final long[] state = new long[25];
    private final int rate;
    private final int size;
    private int at; // the next byte of the state to take in or give out
    private boolean squeezing;

    private Keccak(String name, int rate, int size) {
        super(name);
        this.rate = rate;
        this.size = size;
    }

    /** SHAKE128, whose digests have 32 bytes (RFC 8702, 2). */
    static Keccak shake128() {
        return new Keccak("SHAKE128", 168, 32);
    }

    /** SHAKE256, whose digests have 64 bytes. */
    static Keccak shake256() {
        return new Keccak("SHAKE256", 136, 64);
    }

    /** The first {@code size} bytes that SHAKE256 makes of {@code parts}. */
    static byte[] shake256(int size, byte[]... parts) {
        Keccak out = shake256();
        for (byte[] part : parts) {
            out.engineUpdate(part, 0, part.length);
        }
        return out.squeeze(size);
    }

    @Override
    protected int engineGetDigestLength() {
        return size;
    }

    @Override
    protected void engineUpdate(byte input) {
        state[at >> 3] ^= (input & 0xFFL) << 8 * (at & 7);
        if (++at == rate) {
            permute();
            at = 0;
        }
    }

    @Override
    protected void engineUpdate(byte[] input, int offset, int length) {
        int end = offset + length;
        while (offset < end) {
            if ((at & 7) != 0 || end - offset < 8) {
                engineUpdate(input[offset++]);
                continue;
            }
            state[at >> 3] ^= (long) LANE.get(input, offset);
            offset += 8;
            at += 8;
            if (at == rate) {
                permute();
                at = 0;
            }
        }
    }

    /** The next {@code count} bytes; nothing can be taken in after that. */
    byte[] squeeze(int count) {
        if (!squeezing) {
            state[at >> 3] ^= 0x1FL << 8 * (at & 7);
            state[rate - 1 >> 3] ^= 0x80L << 56;
            squeezing = true;
            at = rate;
        }
        byte[] out = new byte[count];
        int i = 0;
        while (i < count) {
            if (at == rate) {
                permute();
                at = 0;
            }
            int step = 1;
            if ((at & 7) == 0 && count - i >= 8) {
                LANE.set(out, i, state[at >> 3]);
                step = 8;
            } else {
                out[i] = (byte) (state[at >> 3] >>> 8 * (at & 7));
            }
            i += step;
            at += step;
        }
        return out;
    }

    @Override
    protected byte[] engineDigest() {
        byte[] out = squeeze(size);
        engineReset();
        return out;
    }

    @Override
    protected void engineReset() {
        Arrays.fill(state, 0);
        at = 0;
        squeezing = false;
    }

    /** KECCAK-f[1600] (3.3), with the steps written out: it is most of the work. */
    private void permute() {
        long[] a = state;
        long a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4];
        long a5 = a[5], a6 = a[6], a7 = a[7], a8 = a[8], a9 = a[9];
        long a10 = a[10], a11 = a[11], a12 = a[12], a13 = a[13], a14 = a[14];
        long a15 = a[15], a16 = a[16], a17 = a[17], a18 = a[18], a19 = a[19];
        long a20 = a[20], a21 = a[21], a22 = a[22], a23 = a[23], a24 = a[24];
        for (long constant : ROUNDS) {
            // theta
            long c0 = a0 ^ a5 ^ a10 ^ a15 ^ a20;
            long c1 = a1 ^ a6 ^ a11 ^ a16 ^ a21;
            long c2 = a2 ^ a7 ^ a12 ^ a17 ^ a22;
            long c3 = a3 ^ a8 ^ a13 ^ a18 ^ a23;
            long c4 = a4 ^ a9 ^ a14 ^ a19 ^ a24;
            long d0 = c4 ^ Long.rotateLeft(c1, 1);
            long d1 = c0 ^ Long.rotateLeft(c2, 1);
            long d2 = c1 ^ Long.rotateLeft(c3, 1);
            long d3 = c2 ^ Long.rotateLeft(c4, 1);
            long d4 = c3 ^ Long.rotateLeft(c0, 1);
            // rho and pi
            long b0 = a0 ^ d0;
            long b1 = Long.rotateLeft(a6 ^ d1, 44);
            long b2 = Long.rotateLeft(a12 ^ d2, 43);
            long b3 = Long.rotateLeft(a18 ^ d3, 21);
            long b4 = Long.rotateLeft(a24 ^ d4, 14);
            long b5 = Long.rotateLeft(a3 ^ d3, 28);
            long b6 = Long.rotateLeft(a9 ^ d4, 20);
            long b7 = Long.rotateLeft(a10 ^ d0, 3);
            long b8 = Long.rotateLeft(a16 ^ d1, 45);
            long b9 = Long.rotateLeft(a22 ^ d2, 61);
            long b10 = Long.rotateLeft(a1 ^ d1, 1);
            long b11 = Long.rotateLeft(a7 ^ d2, 6);
            long b12 = Long.rotateLeft(a13 ^ d3, 25);
            long b13 = Long.rotateLeft(a19 ^ d4, 8);
            long b14 = Long.rotateLeft(a20 ^ d0, 18);
            long b15 = Long.rotateLeft(a4 ^ d4, 27);
            long b16 = Long.rotateLeft(a5 ^ d0, 36);
            long b17 = Long.rotateLeft(a11 ^ d1, 10);
            long b18 = Long.rotateLeft(a17 ^ d2, 15);
            long b19 = Long.rotateLeft(a23 ^ d3, 56);
            long b20 = Long.rotateLeft(a2 ^ d2, 62);
            long b21 = Long.rotateLeft(a8 ^ d3, 55);
            long b22 = Long.rotateLeft(a14 ^ d4, 39);
            long b23 = Long.rotateLeft(a15 ^ d0, 41);
            long b24 = Long.rotateLeft(a21 ^ d1, 2);
            // chi
            a0 = b0 ^ ~b1 & b2;
            a1 = b1 ^ ~b2 & b3;
            a2 = b2 ^ ~b3 & b4;
            a3 = b3 ^ ~b4 & b0;
            a4 = b4 ^ ~b0 & b1;
            a5 = b5 ^ ~b6 & b7;
            a6 = b6 ^ ~b7 & b8;
            a7 = b7 ^ ~b8 & b9;
            a8 = b8 ^ ~b9 & b5;
            a9 = b9 ^ ~b5 & b6;
            a10 = b10 ^ ~b11 & b12;
            a11 = b11 ^ ~b12 & b13;
            a12 = b12 ^ ~b13 & b14;
            a13 = b13 ^ ~b14 & b10;
            a14 = b14 ^ ~b10 & b11;
            a15 = b15 ^ ~b16 & b17;
            a16 = b16 ^ ~b17 & b18;
            a17 = b17 ^ ~b18 & b19;
            a18 = b18 ^ ~b19 & b15;
            a19 = b19 ^ ~b15 & b16;
            a20 = b20 ^ ~b21 & b22;
            a21 = b21 ^ ~b22 & b23;
            a22 = b22 ^ ~b23 & b24;
            a23 = b23 ^ ~b24 & b20;
            a24 = b24 ^ ~b20 & b21;
            a0 ^= constant; // iota
        }
        a[0] = a0;
        a[1] = a1;
        a[2] = a2;
        a[3] = a3;
        a[4] = a4;
        a[5] = a5;
        a[6] = a6;
        a[7] = a7;
        a[8] = a8;
        a[9] = a9;
        a[10] = a10;
        a[11] = a11;
        a[12] = a12;
        a[13] = a13;
        a[14] = a14;
        a[15] = a15;
        a[16] = a16;
        a[17] = a17;
        a[18] = a18;
        a[19] = a19;
        a[20] = a20;
        a[21] = a21;
        a[22] = a22;
        a[23] = a23;
        a[24] = a24;
    }
}
