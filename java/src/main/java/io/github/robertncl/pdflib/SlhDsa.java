package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * SLH-DSA, the stateless hash-based digital signature standard (FIPS 205), whose safety rests on
 * that of hash functions alone: signing and verifying. Signing with one of the sets for small
 * signatures (128s, 192s, 256s) takes millions of hashes.
 */
final class SlhDsa {

    private static final int WOTS_HASH = 0;
    private static final int WOTS_PK = 1;
    private static final int TREE = 2;
    private static final int FORS_TREE = 3;
    private static final int FORS_ROOTS = 4;
    private static final int WOTS_PRF = 5;
    private static final int FORS_PRF = 6;

    static final List<Parameters> SETS;

    static {
        List<Parameters> sets = new ArrayList<>();
        for (String family : new String[] {"SHA2", "SHAKE"}) {
            String name = "SLH-DSA-" + family + "-";
            String oid = "2.16.840.1.101.3.4.3.";
            int first = sets.size() + 20;
            sets.add(new Parameters(name + "128s", oid + first, 16, 63, 7, 12, 14, 30));
            sets.add(new Parameters(name + "128f", oid + (first + 1), 16, 66, 22, 6, 33, 34));
            sets.add(new Parameters(name + "192s", oid + (first + 2), 24, 63, 7, 14, 17, 39));
            sets.add(new Parameters(name + "192f", oid + (first + 3), 24, 66, 22, 8, 33, 42));
            sets.add(new Parameters(name + "256s", oid + (first + 4), 32, 64, 8, 14, 22, 47));
            sets.add(new Parameters(name + "256f", oid + (first + 5), 32, 68, 17, 9, 35, 49));
        }
        SETS = List.copyOf(sets);
    }

    private SlhDsa() {
    }

    /** A parameter set (Table 2). */
    record Parameters(String name, String oid, int n, int h, int d, int a, int k, int m)
            implements PostQuantum.Scheme {

        boolean shake() {
            return name.contains("SHAKE");
        }

        int chains() {
            return 2 * n + 3;
        }

        /** Of each tree of the hypertree. */
        int height() {
            return h / d;
        }

        @Override
        public int publicSize() {
            return 2 * n;
        }

        @Override
        public int signatureSize() {
            return (1 + k * (1 + a) + h + d * chains()) * n;
        }

        @Override
        public int strength() {
            return 8 * n;
        }

        @Override
        public String digest() { // RFC 9814, 4
            return shake() ? n == 16 ? "SHAKE128" : "SHAKE256" : n == 16 ? "SHA-256" : "SHA-512";
        }

        @Override
        public int work() {
            return 8 * d * chains() + k * a;
        }

        @Override
        public int randomSize() {
            return n;
        }

        @Override
        public PostQuantum.PrivateKey readPrivate(byte[] data) {
            if (data.length != 4 * n) {
                throw new IllegalArgumentException("the private key has a wrong size");
            }
            return new PostQuantum.PrivateKey(this, data, Arrays.copyOfRange(data, 2 * n, 4 * n));
        }

        /** slh_sign (Algorithm 22), without a context. */
        @Override
        public byte[] sign(byte[] privateKey, byte[] message, byte[] random) {
            return signInternal(this, privateKey, Asn1.concat(new byte[2], message), random);
        }

        /** slh_verify (Algorithm 24), without a context. */
        @Override
        public boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
            return verifyInternal(this, publicKey, Asn1.concat(new byte[2], message), signature);
        }
    }

    /** What the message's digest chooses: FORS leaves, and a tree and leaf of the hypertree. */
    private record Chosen(byte[] digest, long tree, int leaf) {
    }

    /**
     * The functions of section 11, for one public seed. Addresses (4.2) are made of a head (layer
     * and tree), a type and three words, in the short form for SHA-2 (11.2).
     */
    private static final class Hashes {
        private final Parameters p;
        private final byte[] seed;
        private final MessageDigest sha256;
        private final MessageDigest wide;

        Hashes(Parameters p, byte[] seed) {
            this.p = p;
            this.seed = seed;
            sha256 = p.shake() ? Keccak.shake256() : Signer.messageDigest("SHA-256");
            wide = p.shake() || p.n == 16 ? sha256 : Signer.messageDigest("SHA-512");
        }

        /** The address of a type in a tree, with its three words still to be set. */
        byte[] address(int layer, long tree, int type) {
            byte[] out = new byte[p.shake() ? 32 : 22];
            int at = p.shake() ? 8 : 1;
            out[p.shake() ? 3 : 0] = (byte) layer;
            for (int i = 0; i < 8; i++) {
                out[at + i] = (byte) (tree >>> 56 - 8 * i);
            }
            out[out.length - 13] = (byte) type;
            return out;
        }

        private static void word(byte[] address, int number, int value) {
            int at = address.length - 12 + 4 * number;
            address[at] = (byte) (value >> 24);
            address[at + 1] = (byte) (value >> 16);
            address[at + 2] = (byte) (value >> 8);
            address[at + 3] = (byte) value;
        }

        /** F and PRF, or (with {@code wider}) H and T: the address gets its words first. */
        byte[] hash(boolean wider, byte[] address, int a, int b, int c, byte[]... parts) {
            word(address, 0, a);
            word(address, 1, b);
            word(address, 2, c);
            MessageDigest md = wider ? wide : sha256;
            md.update(seed);
            if (!p.shake()) {
                md.update(new byte[(md == sha256 ? 64 : 128) - p.n]);
            }
            md.update(address);
            for (byte[] part : parts) {
                md.update(part);
            }
            if (md instanceof Keccak shake) {
                byte[] out = shake.squeeze(p.n);
                shake.reset();
                return out;
            }
            return Arrays.copyOf(md.digest(), p.n);
        }

        /** The message's digest (Algorithm 19, lines 5 to 10). */
        Chosen message(byte[] r, byte[] root, byte[] data) {
            byte[] digest;
            if (p.shake()) {
                digest = Keccak.shake256(p.m, r, seed, root, data);
            } else {
                String name = p.n == 16 ? "SHA-256" : "SHA-512";
                digest = Pss.mgf1(name, Asn1.concat(r, seed, Signer.hash(name, r, seed, root, data)), p.m);
            }
            int first = (p.k * p.a + 7) / 8;
            int second = first + (p.h - p.height() + 7) / 8;
            long tree = 0;
            for (int i = first; i < second; i++) {
                tree = tree << 8 | digest[i] & 0xFF;
            }
            int treeBits = p.h - p.height();
            tree = treeBits == 64 ? tree : tree & (1L << treeBits) - 1;
            int leaf = 0;
            for (int i = second; i < digest.length; i++) {
                leaf = leaf << 8 | digest[i] & 0xFF;
            }
            return new Chosen(Arrays.copyOf(digest, first), tree, leaf & (1 << p.height()) - 1);
        }

        /** chain (Algorithm 5). */
        byte[] chain(byte[] x, int start, int end, byte[] address, int leaf, int i) {
            for (int j = start; j < end; j++) {
                x = hash(false, address, leaf, i, j, x);
            }
            return x;
        }

        /**
         * The root of a tree, from a leaf and the nodes beside the way up, which are in {@code path}
         * from {@code at}; {@code first} is the number of the tree's first leaf.
         */
        byte[] climb(byte[] node, byte[] path, int at, int height, byte[] address, int pair, int index, int first) {
            index += first;
            for (int j = 0; j < height; j++) {
                byte[] beside = Arrays.copyOfRange(path, at + j * p.n, at + (j + 1) * p.n);
                boolean right = (index & 1) != 0;
                index >>= 1;
                node = hash(true, address, pair, j + 1, index, right ? beside : node, right ? node : beside);
            }
            return node;
        }

        /** A tree's root, writing the nodes beside the way from the leaf {@code index} to it. */
        byte[] tree(byte[][] leaves, byte[] address, int pair, int first, int index, ByteArrayOutputStream path) {
            for (int height = 1; leaves.length > 1; height++) {
                path.writeBytes(leaves[index ^ 1]);
                first >>= 1;
                index >>= 1;
                byte[][] above = new byte[leaves.length / 2][];
                for (int i = 0; i < above.length; i++) {
                    above[i] = hash(true, address, pair, height, first + i, leaves[2 * i], leaves[2 * i + 1]);
                }
                leaves = above;
            }
            return leaves[0];
        }
    }

    /** base_2b (Algorithm 4). */
    private static int[] digits(byte[] data, int bits, int count) {
        int[] out = new int[count];
        int at = 0;
        int held = 0;
        int total = 0;
        for (int i = 0; i < count; i++) {
            for (; held < bits; held += 8) {
                total = total << 8 | data[at++] & 0xFF;
            }
            held -= bits;
            out[i] = total >> held & (1 << bits) - 1;
            total &= (1 << held) - 1;
        }
        return out;
    }

    /** How far along each chain the signature of {@code message} is (Algorithm 7, lines 1 to 7). */
    private static int[] steps(Parameters p, byte[] message) {
        int[] out = Arrays.copyOf(digits(message, 4, 2 * p.n), p.chains());
        int checksum = 0;
        for (int i = 0; i < 2 * p.n; i++) {
            checksum += 15 - out[i];
        }
        out[2 * p.n] = checksum >> 8;
        out[2 * p.n + 1] = checksum >> 4 & 15;
        out[2 * p.n + 2] = checksum & 15;
        return out;
    }

    /** slh_verify_internal (Algorithm 20). */
    static boolean verifyInternal(Parameters p, byte[] publicKey, byte[] message, byte[] signature) {
        int n = p.n;
        if (publicKey.length != p.publicSize() || signature.length != p.signatureSize()) {
            return false;
        }
        byte[] root = Arrays.copyOfRange(publicKey, n, 2 * n);
        Hashes hashes = new Hashes(p, Arrays.copyOf(publicKey, n));
        Chosen chosen = hashes.message(Arrays.copyOf(signature, n), root, message);
        long tree = chosen.tree;
        int leaf = chosen.leaf;
        int at = n;
        // The FORS public key (Algorithm 17).
        byte[] trees = hashes.address(0, tree, FORS_TREE);
        int[] indices = digits(chosen.digest, p.a, p.k);
        byte[][] roots = new byte[p.k][];
        for (int i = 0; i < p.k; i++) {
            int first = i << p.a;
            byte[] node = hashes.hash(false, trees, leaf, 0, first + indices[i],
                    Arrays.copyOfRange(signature, at, at + n));
            roots[i] = hashes.climb(node, signature, at + n, p.a, trees, leaf, indices[i], first);
            at += (p.a + 1) * n;
        }
        byte[] node = hashes.hash(true, hashes.address(0, tree, FORS_ROOTS), leaf, 0, 0, roots);
        // The hypertree (Algorithms 13, 11 and 8).
        for (int layer = 0; layer < p.d; layer++) {
            int[] steps = steps(p, node);
            byte[] chained = hashes.address(layer, tree, WOTS_HASH);
            byte[][] ends = new byte[steps.length][];
            for (int i = 0; i < steps.length; i++) {
                ends[i] = hashes.chain(Arrays.copyOfRange(signature, at, at + n), steps[i], 15, chained, leaf, i);
                at += n;
            }
            node = hashes.hash(true, hashes.address(layer, tree, WOTS_PK), leaf, 0, 0, ends);
            node = hashes.climb(node, signature, at, p.height(), hashes.address(layer, tree, TREE), 0, leaf, 0);
            at += p.height() * n;
            leaf = (int) tree & (1 << p.height()) - 1;
            tree >>>= p.height();
        }
        return Arrays.equals(node, root);
    }

    /**
     * The root of a tree of the hypertree, writing the signature of {@code message} with its key
     * {@code leaf} (Algorithms 6, 7, 9 and 10).
     */
    private static byte[] xmss(Hashes hashes, byte[] secret, int layer, long tree, int leaf, byte[] message,
            ByteArrayOutputStream out) {
        Parameters p = hashes.p;
        byte[] chained = hashes.address(layer, tree, WOTS_HASH);
        byte[] prf = hashes.address(layer, tree, WOTS_PRF);
        byte[] compressed = hashes.address(layer, tree, WOTS_PK);
        int[] steps = steps(p, message);
        byte[][] leaves = new byte[1 << p.height()][];
        for (int pair = 0; pair < leaves.length; pair++) {
            byte[][] ends = new byte[p.chains()][];
            for (int i = 0; i < ends.length; i++) {
                byte[] x = hashes.hash(false, prf, pair, i, 0, secret);
                int done = 0;
                if (pair == leaf) {
                    done = steps[i];
                    x = hashes.chain(x, 0, done, chained, pair, i);
                    out.writeBytes(x);
                }
                ends[i] = hashes.chain(x, done, 15, chained, pair, i);
            }
            leaves[pair] = hashes.hash(true, compressed, pair, 0, 0, ends);
        }
        return hashes.tree(leaves, hashes.address(layer, tree, TREE), 0, 0, leaf, out);
    }

    /** slh_sign_internal (Algorithm 19). {@code random} is n bytes, or null to sign without. */
    static byte[] signInternal(Parameters p, byte[] privateKey, byte[] message, byte[] random) {
        int n = p.n;
        byte[] secret = Arrays.copyOf(privateKey, n);
        byte[] prf = Arrays.copyOfRange(privateKey, n, 2 * n);
        byte[] seed = Arrays.copyOfRange(privateKey, 2 * n, 3 * n);
        Hashes hashes = new Hashes(p, seed);
        byte[] data = Asn1.concat(random != null ? random : seed, message);
        byte[] r;
        if (p.shake()) {
            r = Keccak.shake256(n, prf, data);
        } else {
            try {
                Mac mac = Mac.getInstance(n == 16 ? "HmacSHA256" : "HmacSHA512");
                mac.init(new SecretKeySpec(prf, mac.getAlgorithm()));
                r = Arrays.copyOf(mac.doFinal(data), n);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
        Chosen chosen = hashes.message(r, Arrays.copyOfRange(privateKey, 3 * n, 4 * n), message);
        long tree = chosen.tree;
        int leaf = chosen.leaf;
        ByteArrayOutputStream out = new ByteArrayOutputStream(p.signatureSize());
        out.writeBytes(r);
        // FORS (Algorithms 14 to 17).
        byte[] trees = hashes.address(0, tree, FORS_TREE);
        byte[] secrets = hashes.address(0, tree, FORS_PRF);
        int[] indices = digits(chosen.digest, p.a, p.k);
        byte[][] roots = new byte[p.k][];
        for (int i = 0; i < p.k; i++) {
            int first = i << p.a;
            byte[][] leaves = new byte[1 << p.a][];
            for (int j = 0; j < leaves.length; j++) {
                byte[] x = hashes.hash(false, secrets, leaf, 0, first + j, secret);
                if (j == indices[i]) {
                    out.writeBytes(x);
                }
                leaves[j] = hashes.hash(false, trees, leaf, 0, first + j, x);
            }
            roots[i] = hashes.tree(leaves, trees, leaf, first, indices[i], out);
        }
        byte[] node = hashes.hash(true, hashes.address(0, tree, FORS_ROOTS), leaf, 0, 0, roots);
        // The hypertree (Algorithm 12).
        for (int layer = 0; layer < p.d; layer++) {
            node = xmss(hashes, secret, layer, tree, leaf, node, out);
            leaf = (int) tree & (1 << p.height()) - 1;
            tree >>>= p.height();
        }
        return out.toByteArray();
    }
}
