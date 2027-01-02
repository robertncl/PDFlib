package io.github.robertncl.pdflib;

import java.util.Arrays;
import java.util.List;

/**
 * ML-DSA, the module-lattice-based digital signature standard (FIPS 204), which quantum computers
 * are not expected to break: keys, signing and verifying. Polynomials are arrays of 256 numbers
 * modulo {@code Q}. Products are made of their transforms (7.5). As the other private keys of this
 * library, the key must not be used where others can measure how long signing takes.
 */
final class MlDsa {

    private static final int Q = 8380417;
    private static final int D = 13; // bits dropped from t
    private static final int HALF = 1 << D - 1;
    private static final int[] ZETAS = new int[256];

    static {
        int[] powers = new int[256];
        powers[0] = 1;
        for (int i = 1; i < 256; i++) {
            powers[i] = (int) (powers[i - 1] * 1753L % Q);
        }
        for (int i = 0; i < 256; i++) {
            ZETAS[i] = powers[Integer.reverse(i) >>> 24];
        }
    }

    static final List<Parameters> SETS = List.of(
            new Parameters("ML-DSA-44", "2.16.840.1.101.3.4.3.17", 4, 4, 2, 39, 128, 1 << 17, (Q - 1) / 88, 80),
            new Parameters("ML-DSA-65", "2.16.840.1.101.3.4.3.18", 6, 5, 4, 49, 192, 1 << 19, (Q - 1) / 32, 55),
            new Parameters("ML-DSA-87", "2.16.840.1.101.3.4.3.19", 8, 7, 2, 60, 256, 1 << 19, (Q - 1) / 32, 75));

    private MlDsa() {
    }

    /** A parameter set (Table 1). */
    record Parameters(String name, String oid, int k, int l, int eta, int tau, int strength, int gamma1, int gamma2,
            int omega) implements PostQuantum.Scheme {

        int beta() {
            return tau * eta;
        }

        @Override
        public int publicSize() {
            return 32 + 320 * k;
        }

        int privateSize() {
            return 128 + 32 * ((k + l) * bits(2 * eta) + D * k);
        }

        @Override
        public int signatureSize() {
            return strength / 4 + 32 * l * bits(gamma1) + omega + k;
        }

        @Override
        public String digest() {
            return "SHA-512"; // RFC 9882, 3.3
        }

        @Override
        public int work() {
            return 2500 + 100 * k * l;
        }

        @Override
        public int randomSize() {
            return 32;
        }

        /** A seed, the key made of it, or both (RFC 9881, 6). */
        @Override
        public PostQuantum.PrivateKey readPrivate(byte[] data) {
            Asn1.Node inner = Asn1.parse(data);
            byte[] seed = null;
            byte[] expanded = null;
            if (inner.tag == 0x80) {
                seed = inner.content();
            } else if (inner.tag == Asn1.SEQUENCE) {
                seed = inner.child(0).toOctets();
                expanded = inner.child(1).toOctets();
            } else {
                expanded = inner.toOctets();
            }
            if (seed != null && seed.length != 32 || expanded != null && expanded.length != privateSize()) {
                throw new IllegalArgumentException("the private key has a wrong size");
            }
            if (seed == null) {
                return new PostQuantum.PrivateKey(this, expanded, publicKey(this, expanded));
            }
            Keys keys = generate(this, seed);
            if (expanded != null && !Arrays.equals(expanded, keys.privateKey())) {
                throw new IllegalArgumentException("the private key is not the one that its seed makes");
            }
            return new PostQuantum.PrivateKey(this, keys.privateKey(), keys.publicKey());
        }

        /** ML-DSA.Sign (Algorithm 2), without a context. */
        @Override
        public byte[] sign(byte[] privateKey, byte[] message, byte[] random) {
            return signInternal(this, privateKey, Asn1.concat(new byte[2], message), random);
        }

        /** ML-DSA.Verify (Algorithm 3), without a context. */
        @Override
        public boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
            return verifyInternal(this, publicKey, Asn1.concat(new byte[2], message), signature);
        }
    }

    record Keys(byte[] publicKey, byte[] privateKey) {
    }

    private static int bits(int n) {
        return 32 - Integer.numberOfLeadingZeros(n);
    }

    private static int mod(long x) {
        int r = (int) (x % Q);
        return r < 0 ? r + Q : r;
    }

    /** NTT (Algorithm 41). The numbers can be negative. */
    private static int[] ntt(int[] w) {
        int[] out = w.clone();
        int m = 0;
        for (int length = 128; length > 0; length >>= 1) {
            for (int start = 0; start < 256; start += 2 * length) {
                long z = ZETAS[++m];
                for (int j = start; j < start + length; j++) {
                    int t = (int) (z * out[j + length] % Q);
                    out[j + length] = out[j] - t;
                    out[j] += t;
                }
            }
        }
        for (int j = 0; j < 256; j++) {
            out[j] = mod(out[j]);
        }
        return out;
    }

    /** The inverse of the NTT (Algorithm 42), in place. Sums stay under 256 Q, which an int holds. */
    private static int[] inverseNtt(int[] w) {
        int m = 256;
        for (int length = 1; length < 256; length <<= 1) {
            for (int start = 0; start < 256; start += 2 * length) {
                long z = ZETAS[--m];
                for (int j = start; j < start + length; j++) {
                    int t = w[j];
                    int u = w[j + length];
                    w[j] = t + u;
                    w[j + length] = (int) (z * ((long) u - t) % Q);
                }
            }
        }
        for (int j = 0; j < 256; j++) {
            w[j] = mod(w[j] * 8347681L);
        }
        return w;
    }

    /** SimpleBitPack (Algorithm 16), into {@code out} at {@code at}. */
    private static int pack(int[] w, int bits, byte[] out, int at) {
        long buffer = 0;
        int held = 0;
        for (int x : w) {
            buffer |= (long) x << held;
            for (held += bits; held >= 8; held -= 8) {
                out[at++] = (byte) buffer;
                buffer >>>= 8;
            }
        }
        return at;
    }

    /** SimpleBitUnpack (Algorithm 18). */
    private static int[] unpack(byte[] data, int at, int bits) {
        int[] out = new int[256];
        long buffer = 0;
        int held = 0;
        for (int i = 0; i < 256; i++) {
            for (; held < bits; held += 8) {
                buffer |= (data[at++] & 0xFFL) << held;
            }
            out[i] = (int) (buffer & (1L << bits) - 1);
            buffer >>>= bits;
            held -= bits;
        }
        return out;
    }

    /** Each number taken from {@code top}, as BitPack and BitUnpack have them (Algorithms 17 and 19). */
    private static int[] from(int top, int[] w) {
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) {
            out[i] = top - w[i];
        }
        return out;
    }

    /** x mod± Q, with x from 0 to Q - 1. */
    private static int centered(int x) {
        return x > Q / 2 ? x - Q : x;
    }

    private static int norm(int[][] vector) {
        int most = 0;
        for (int[] w : vector) {
            for (int x : w) {
                most = Math.max(most, Math.abs(centered(x)));
            }
        }
        return most;
    }

    /** The low part of Decompose (Algorithm 36), of r from 0 to Q - 1. */
    private static int low(int r, int gamma2) {
        int low = r % (2 * gamma2);
        if (low > gamma2) {
            low -= 2 * gamma2;
        }
        return r - low == Q - 1 ? low - 1 : low;
    }

    /** The high part. */
    private static int high(int r, int gamma2) {
        int low = r % (2 * gamma2);
        if (low > gamma2) {
            low -= 2 * gamma2;
        }
        return r - low == Q - 1 ? 0 : (r - low) / (2 * gamma2);
    }

    /** SampleInBall (Algorithm 29). */
    private static int[] sampleInBall(Parameters p, byte[] seed) {
        Keccak stream = Keccak.shake256();
        stream.update(seed);
        long signs = 0;
        byte[] first = stream.squeeze(8);
        for (int i = 7; i >= 0; i--) {
            signs = signs << 8 | first[i] & 0xFF;
        }
        int[] c = new int[256];
        for (int i = 256 - p.tau; i < 256; i++) {
            int j;
            do {
                j = stream.squeeze(1)[0] & 0xFF;
            } while (j > i);
            c[i] = c[j];
            c[j] = (signs & 1) != 0 ? -1 : 1;
            signs >>>= 1;
        }
        return c;
    }

    /** ExpandA and RejNTTPoly (Algorithms 32 and 30). */
    private static int[][][] matrix(Parameters p, byte[] rho) {
        int[][][] out = new int[p.k][p.l][256];
        for (int r = 0; r < p.k; r++) {
            for (int s = 0; s < p.l; s++) {
                Keccak stream = Keccak.shake128();
                stream.update(rho);
                stream.update(new byte[] {(byte) s, (byte) r});
                int found = 0;
                while (found < 256) {
                    byte[] block = stream.squeeze(168);
                    for (int i = 0; i < 168 && found < 256; i += 3) {
                        int z = block[i] & 0xFF | (block[i + 1] & 0xFF) << 8 | (block[i + 2] & 0x7F) << 16;
                        if (z < Q) {
                            out[r][s][found++] = z;
                        }
                    }
                }
            }
        }
        return out;
    }

    /** RejBoundedPoly (Algorithm 31). */
    private static int[] bounded(Parameters p, byte[] seed, int number) {
        Keccak stream = Keccak.shake256();
        stream.update(seed);
        stream.update(new byte[] {(byte) number, (byte) (number >> 8)});
        int[] out = new int[256];
        int found = 0;
        while (found < 256) {
            int both = stream.squeeze(1)[0] & 0xFF;
            for (int z = both & 15, i = 0; i < 2 && found < 256; i++, z = both >> 4) {
                if (p.eta == 2 && z < 15) {
                    out[found++] = 2 - z % 5;
                } else if (p.eta == 4 && z < 9) {
                    out[found++] = 4 - z;
                }
            }
        }
        return out;
    }

    private static int[][] transformed(int[][] vector) {
        int[][] out = new int[vector.length][];
        for (int i = 0; i < out.length; i++) {
            out[i] = ntt(vector[i]);
        }
        return out;
    }

    /** The matrix times the vector, all transformed (Algorithm 48). */
    private static int[][] product(int[][][] matrix, int[][] vector) {
        int[][] out = new int[matrix.length][256];
        for (int r = 0; r < out.length; r++) {
            for (int i = 0; i < 256; i++) {
                long total = 0;
                for (int s = 0; s < vector.length; s++) {
                    total += (long) matrix[r][s][i] * vector[s][i];
                }
                out[r][i] = (int) (total % Q);
            }
        }
        return out;
    }

    /** A transformed polynomial times each of a transformed vector, not transformed any more. */
    private static int[][] times(int[] c, int[][] vector) {
        int[][] out = new int[vector.length][256];
        for (int r = 0; r < out.length; r++) {
            for (int i = 0; i < 256; i++) {
                out[r][i] = (int) ((long) c[i] * vector[r][i] % Q);
            }
            inverseNtt(out[r]);
        }
        return out;
    }

    /** The challenge (Algorithm 7, line 15): the hash of mu and w1Encode (Algorithm 28) of w1. */
    private static byte[] challenge(Parameters p, byte[] mu, int[][] w1) {
        int bits = bits((Q - 1) / (2 * p.gamma2) - 1);
        byte[] out = new byte[32 * bits * p.k];
        int at = 0;
        for (int[] w : w1) {
            at = pack(w, bits, out, at);
        }
        return Keccak.shake256(p.strength / 4, mu, out);
    }

    /** The public and the private key that a seed of 32 bytes makes (Algorithm 6). */
    static Keys generate(Parameters p, byte[] seed) {
        byte[] expanded = Keccak.shake256(128, seed, new byte[] {(byte) p.k, (byte) p.l});
        byte[] rho2 = Arrays.copyOfRange(expanded, 32, 96);
        int[][] s = new int[p.l + p.k][];
        for (int i = 0; i < s.length; i++) {
            s[i] = bounded(p, rho2, i);
        }
        return keys(p, Arrays.copyOf(expanded, 32), Arrays.copyOfRange(expanded, 96, 128), s);
    }

    /** The keys of these parts (Algorithm 6 from line 5); {@code s} is s1 and s2. */
    private static Keys keys(Parameters p, byte[] rho, byte[] key, int[][] s) {
        int[][] t = product(matrix(p, rho), transformed(Arrays.copyOf(s, p.l)));
        byte[] publicKey = Arrays.copyOf(rho, p.publicSize());
        byte[] privateKey = Arrays.copyOf(rho, p.privateSize());
        System.arraycopy(key, 0, privateKey, 32, 32);
        int at = 32;
        int bits = bits(2 * p.eta);
        int low = 128 + 32 * bits * s.length;
        for (int r = 0; r < p.k; r++) {
            inverseNtt(t[r]);
            int[] high = new int[256];
            int[] rest = new int[256];
            for (int i = 0; i < 256; i++) {
                int x = mod((long) t[r][i] + s[p.l + r][i]);
                high[i] = x + HALF - 1 >> D;
                rest[i] = HALF - (x - (high[i] << D));
            }
            at = pack(high, 23 - D, publicKey, at);
            low = pack(rest, D, privateKey, low);
        }
        System.arraycopy(Keccak.shake256(64, publicKey), 0, privateKey, 64, 64);
        at = 128;
        for (int[] w : s) {
            at = pack(from(p.eta, w), bits, privateKey, at);
        }
        return new Keys(publicKey, privateKey);
    }

    /** s1 and s2 of a private key, or t0 after them (Algorithm 25). */
    private static int[][] secrets(Parameters p, byte[] data) {
        int bits = bits(2 * p.eta);
        int[][] out = new int[p.l + 2 * p.k][];
        int at = 128;
        for (int i = 0; i < out.length; i++) {
            boolean last = i >= p.l + p.k;
            out[i] = from(last ? HALF : p.eta, unpack(data, at, last ? D : bits));
            at += 32 * (last ? D : bits);
        }
        return out;
    }

    /** The public key that belongs to a private key. */
    static byte[] publicKey(Parameters p, byte[] privateKey) {
        int[][] s = Arrays.copyOf(secrets(p, privateKey), p.l + p.k);
        Keys keys = keys(p, Arrays.copyOf(privateKey, 32), Arrays.copyOfRange(privateKey, 32, 64), s);
        boolean good = Arrays.equals(keys.privateKey, privateKey);
        for (int[] w : s) {
            for (int x : w) {
                good &= Math.abs(x) <= p.eta;
            }
        }
        if (!good) {
            throw new IllegalArgumentException("the private key is not consistent");
        }
        return keys.publicKey;
    }

    /** ML-DSA.Sign_internal (Algorithm 7). {@code random} is 32 bytes, zeros to sign without. */
    static byte[] signInternal(Parameters p, byte[] privateKey, byte[] formatted, byte[] random) {
        int[][] s = transformed(secrets(p, privateKey));
        int[][] s1 = Arrays.copyOf(s, p.l);
        int[][] s2 = Arrays.copyOfRange(s, p.l, p.l + p.k);
        int[][] t0 = Arrays.copyOfRange(s, p.l + p.k, s.length);
        int[][][] matrix = matrix(p, Arrays.copyOf(privateKey, 32));
        byte[] mu = Keccak.shake256(64, Arrays.copyOfRange(privateKey, 64, 128), formatted);
        byte[] rho = Keccak.shake256(64, Arrays.copyOfRange(privateKey, 32, 64), random, mu);
        int bits = bits(p.gamma1);
        for (int kappa = 0;; kappa += p.l) {
            int[][] y = new int[p.l][];
            for (int r = 0; r < p.l; r++) { // ExpandMask (Algorithm 34)
                int number = kappa + r;
                y[r] = from(p.gamma1, unpack(
                        Keccak.shake256(32 * bits, rho, new byte[] {(byte) number, (byte) (number >> 8)}), 0, bits));
            }
            int[][] w = product(matrix, transformed(y));
            int[][] w1 = new int[p.k][256];
            for (int r = 0; r < p.k; r++) {
                inverseNtt(w[r]);
                for (int i = 0; i < 256; i++) {
                    w1[r][i] = high(w[r][i], p.gamma2);
                }
            }
            byte[] challenge = challenge(p, mu, w1);
            int[] c = ntt(sampleInBall(p, challenge));
            int[][] z = times(c, s1);
            for (int r = 0; r < p.l; r++) {
                for (int i = 0; i < 256; i++) {
                    z[r][i] = mod((long) z[r][i] + y[r][i]);
                }
            }
            int[][] cs2 = times(c, s2);
            int low = 0;
            for (int r = 0; r < p.k; r++) {
                for (int i = 0; i < 256; i++) {
                    w[r][i] = mod((long) w[r][i] - cs2[r][i]);
                    low = Math.max(low, Math.abs(low(w[r][i], p.gamma2)));
                }
            }
            if (norm(z) >= p.gamma1 - p.beta() || low >= p.gamma2 - p.beta()) {
                continue;
            }
            int[][] ct0 = times(c, t0);
            byte[] hints = norm(ct0) >= p.gamma2 ? null : hints(p, w, ct0);
            if (hints == null) {
                continue;
            }
            byte[] out = Arrays.copyOf(challenge, p.signatureSize());
            int at = challenge.length;
            for (int[] v : z) {
                int[] centered = new int[256];
                for (int i = 0; i < 256; i++) {
                    centered[i] = centered(v[i]);
                }
                at = pack(from(p.gamma1, centered), bits, out, at);
            }
            System.arraycopy(hints, 0, out, at, hints.length);
            return out;
        }
    }

    /** MakeHint and HintBitPack (Algorithms 39 and 20), or null if there are too many hints. */
    private static byte[] hints(Parameters p, int[][] w, int[][] ct0) {
        byte[] out = new byte[p.omega + p.k];
        int count = 0;
        for (int r = 0; r < p.k; r++) {
            for (int i = 0; i < 256; i++) {
                if (high(mod((long) w[r][i] + ct0[r][i]), p.gamma2) != high(w[r][i], p.gamma2)) {
                    if (count == p.omega) {
                        return null;
                    }
                    out[count++] = (byte) i;
                }
            }
            out[p.omega + r] = (byte) count;
        }
        return out;
    }

    /** HintBitUnpack (Algorithm 21), or null if they are not written as they must be. */
    private static boolean[][] readHints(Parameters p, byte[] data, int at) {
        boolean[][] out = new boolean[p.k][256];
        int index = 0;
        for (int r = 0; r < p.k; r++) {
            int end = data[at + p.omega + r] & 0xFF;
            if (end < index || end > p.omega) {
                return null;
            }
            for (int first = index; index < end; index++) {
                int place = data[at + index] & 0xFF;
                if (index > first && (data[at + index - 1] & 0xFF) >= place) {
                    return null;
                }
                out[r][place] = true;
            }
        }
        for (; index < p.omega; index++) {
            if (data[at + index] != 0) {
                return null;
            }
        }
        return out;
    }

    /** ML-DSA.Verify_internal (Algorithm 8). */
    static boolean verifyInternal(Parameters p, byte[] publicKey, byte[] formatted, byte[] signature) {
        if (publicKey.length != p.publicSize() || signature.length != p.signatureSize()) {
            return false;
        }
        int at = p.strength / 4;
        byte[] challenge = Arrays.copyOf(signature, at);
        int bits = bits(p.gamma1);
        int[][] z = new int[p.l][];
        for (int r = 0; r < p.l; r++) {
            z[r] = from(p.gamma1, unpack(signature, at, bits));
            at += 32 * bits;
            for (int x : z[r]) {
                if (Math.abs(x) >= p.gamma1 - p.beta()) {
                    return false;
                }
            }
        }
        boolean[][] hints = readHints(p, signature, at);
        if (hints == null) {
            return false;
        }
        byte[] mu = Keccak.shake256(64, Keccak.shake256(64, publicKey), formatted);
        int[] c = ntt(sampleInBall(p, challenge));
        int steps = (Q - 1) / (2 * p.gamma2);
        int[][] w1 = product(matrix(p, Arrays.copyOf(publicKey, 32)), transformed(z));
        for (int r = 0; r < p.k; r++) {
            int[] t1 = unpack(publicKey, 32 + 320 * r, 23 - D);
            for (int i = 0; i < 256; i++) {
                t1[i] <<= D;
            }
            t1 = ntt(t1);
            for (int i = 0; i < 256; i++) {
                w1[r][i] = mod(w1[r][i] - (long) c[i] * t1[i]);
            }
            inverseNtt(w1[r]);
            for (int i = 0; i < 256; i++) { // UseHint (Algorithm 40)
                int x = w1[r][i];
                int high = high(x, p.gamma2);
                if (hints[r][i]) {
                    high = Math.floorMod(high + (low(x, p.gamma2) > 0 ? 1 : -1), steps);
                }
                w1[r][i] = high;
            }
        }
        return Arrays.equals(challenge(p, mu, w1), challenge);
    }
}
