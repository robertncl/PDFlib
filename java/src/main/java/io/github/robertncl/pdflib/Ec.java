package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ECDSA over the NIST prime curves P-256, P-384 and P-521 (FIPS 186-4, 6; SEC 1 v2), with
 * deterministic nonces (RFC 6979), so that the same key and message always give the same
 * signature, in every language.
 *
 * <p>Points are kept in Jacobian coordinates (X, Y, Z), the affine point being (X/Z², Y/Z³);
 * Z = 0 is the point at infinity. All three curves have a = -3 and cofactor 1. Scalar
 * multiplication is a Montgomery ladder over a fixed number of bits, on the secret scalar plus a
 * random multiple of the group order. BigInteger is not constant-time, so a signer that must
 * resist timing attacks on shared hardware should keep its key in a token
 * ({@link Signer#external}).
 */
final class Ec {

    private Ec() {
    }

    static final String EC_PUBLIC_KEY = "1.2.840.10045.2.1";
    /** ecdsa-with-SHA1/256/384/512 (RFC 5758, 3.2) and the same with SHA-3, by digest name. */
    static final Map<String, String> ECDSA_WITH = Map.of(
            "SHA-1", "1.2.840.10045.4.1", "SHA-256", "1.2.840.10045.4.3.2",
            "SHA-384", "1.2.840.10045.4.3.3", "SHA-512", "1.2.840.10045.4.3.4",
            "SHA3-256", "2.16.840.1.101.3.4.3.10", "SHA3-384", "2.16.840.1.101.3.4.3.11",
            "SHA3-512", "2.16.840.1.101.3.4.3.12");

    private static final BigInteger THREE = BigInteger.valueOf(3);
    private static final SecureRandom RANDOM = new SecureRandom();

    record Curve(String name, String oid, BigInteger p, BigInteger b, BigInteger gx, BigInteger gy, BigInteger n) {
        /** Bytes in a coordinate or a scalar. */
        int size() {
            return (p.bitLength() + 7) / 8;
        }
    }

    record Point(BigInteger x, BigInteger y) {
    }

    private static BigInteger hex(String value) {
        return new BigInteger(value, 16);
    }

    static final List<Curve> CURVES = List.of(
            new Curve("P-256", "1.2.840.10045.3.1.7",
                    hex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"),
                    hex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b"),
                    hex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"),
                    hex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"),
                    hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")),
            new Curve("P-384", "1.3.132.0.34",
                    hex("fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000ffffffff"),
                    hex("b3312fa7e23ee7e4988e056be3f82d19181d9c6efe8141120314088f5013875ac656398d8a2ed19d2a85c8edd3ec2aef"),
                    hex("aa87ca22be8b05378eb1c71ef320ad746e1d3b628ba79b9859f741e082542a385502f25dbf55296c3a545e3872760ab7"),
                    hex("3617de4a96262c6f5d9e98bf9292dc29f8f41dbd289a147ce9da3113b5f0b8c00a60b1ce1d7e819d7a431d7c90ea0e5f"),
                    hex("ffffffffffffffffffffffffffffffffffffffffffffffffc7634d81f4372ddf581a0db248b0a77aecec196accc52973")),
            new Curve("P-521", "1.3.132.0.35",
                    BigInteger.ONE.shiftLeft(521).subtract(BigInteger.ONE),
                    hex("51953eb9618e1c9a1f929a21a0b68540eea2da725b99b315f3b8b489918ef109e156193951ec7e937b1652c0bd3bb1bf07"
                            + "3573df883d2c34f1ef451fd46b503f00"),
                    hex("c6858e06b70404e9cd9e3ecb662395b4429c648139053fb521f828af606b4d3dbaa14b5e77efe75928fe1dc127a2ffa8de"
                            + "3348b3c1856a429bf97e7e31c2e5bd66"),
                    hex("11839296a789a3bc0045c8a5fb42c7d1bd998f54449579b446817afbd17273e662c97ee72995ef42640c550b9013fad076"
                            + "1353c7086a272c24088be94769fd16650"),
                    hex("1fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffa51868783bf2f966b7fcc0148f709a5d"
                            + "03bb5c9b8899c47aebb6fb71e91386409")));

    static Curve curveByOid(String oid) {
        for (Curve c : CURVES) {
            if (c.oid.equals(oid)) {
                return c;
            }
        }
        return null;
    }

    // -- point arithmetic: {X, Y, Z} -----------------------------------------------------

    private static final BigInteger[] INFINITY = {BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO};

    private static BigInteger[] twice(Curve c, BigInteger[] pt) {
        BigInteger x = pt[0], y = pt[1], z = pt[2], p = c.p;
        if (z.signum() == 0 || y.signum() == 0) {
            return INFINITY;
        }
        BigInteger delta = z.multiply(z).mod(p);
        BigInteger gamma = y.multiply(y).mod(p);
        BigInteger beta = x.multiply(gamma).mod(p);
        BigInteger alpha = THREE.multiply(x.subtract(delta)).multiply(x.add(delta)).mod(p); // a = -3
        BigInteger x3 = alpha.multiply(alpha).subtract(beta.shiftLeft(3)).mod(p);
        BigInteger yz = y.add(z);
        BigInteger z3 = yz.multiply(yz).subtract(gamma).subtract(delta).mod(p);
        BigInteger y3 = alpha.multiply(beta.shiftLeft(2).subtract(x3)).subtract(gamma.multiply(gamma).shiftLeft(3)).mod(p);
        return new BigInteger[] {x3, y3, z3};
    }

    private static BigInteger[] add(Curve c, BigInteger[] a, BigInteger[] b) {
        if (a[2].signum() == 0) {
            return b;
        }
        if (b[2].signum() == 0) {
            return a;
        }
        BigInteger p = c.p;
        BigInteger z1z1 = a[2].multiply(a[2]).mod(p);
        BigInteger z2z2 = b[2].multiply(b[2]).mod(p);
        BigInteger u1 = a[0].multiply(z2z2).mod(p);
        BigInteger u2 = b[0].multiply(z1z1).mod(p);
        BigInteger s1 = a[1].multiply(b[2]).multiply(z2z2).mod(p);
        BigInteger s2 = b[1].multiply(a[2]).multiply(z1z1).mod(p);
        BigInteger h = u2.subtract(u1).mod(p);
        BigInteger r = s2.subtract(s1).mod(p);
        if (h.signum() == 0) {
            return r.signum() == 0 ? twice(c, a) : INFINITY;
        }
        BigInteger hh = h.multiply(h).mod(p);
        BigInteger hhh = h.multiply(hh).mod(p);
        BigInteger v = u1.multiply(hh).mod(p);
        BigInteger x3 = r.multiply(r).subtract(hhh).subtract(v.shiftLeft(1)).mod(p);
        BigInteger y3 = r.multiply(v.subtract(x3)).subtract(s1.multiply(hhh)).mod(p);
        BigInteger z3 = a[2].multiply(b[2]).multiply(h).mod(p);
        return new BigInteger[] {x3, y3, z3};
    }

    /** k·pt by a Montgomery ladder over {@code bits} bits of k. */
    private static BigInteger[] multiply(Curve c, BigInteger k, BigInteger[] pt, int bits) {
        BigInteger[] r0 = INFINITY;
        BigInteger[] r1 = pt;
        for (int i = bits - 1; i >= 0; i--) {
            if (k.testBit(i)) {
                r0 = add(c, r0, r1);
                r1 = twice(c, r1);
            } else {
                r1 = add(c, r0, r1);
                r0 = twice(c, r0);
            }
        }
        return r0;
    }

    private static Point affine(Curve c, BigInteger[] pt) {
        if (pt[2].signum() == 0) {
            return null;
        }
        BigInteger zi = pt[2].modInverse(c.p);
        BigInteger zi2 = zi.multiply(zi).mod(c.p);
        return new Point(pt[0].multiply(zi2).mod(c.p), pt[1].multiply(zi2).multiply(zi).mod(c.p));
    }

    /** k·pt for a secret k: the ladder runs on k + m·n, m random, over a fixed number of bits. */
    private static BigInteger[] secretMultiply(Curve c, BigInteger k, BigInteger[] pt) {
        BigInteger m = new BigInteger(64, RANDOM).setBit(64);
        return multiply(c, k.add(m.multiply(c.n)), pt, c.n.bitLength() + 66);
    }

    /** ECDH (SEC 1, 3.3.1): the x coordinate of d·point. The cofactor is 1. */
    static byte[] sharedSecret(Curve c, BigInteger d, Point point) {
        return fixed(affine(c, secretMultiply(c, d, new BigInteger[] {point.x, point.y, BigInteger.ONE})).x, c.size());
    }

    /** The uncompressed SEC 1 encoding (2.3.3). */
    static byte[] encodePoint(Curve c, Point point) {
        return concat(new byte[] {4}, concat(fixed(point.x, c.size()), fixed(point.y, c.size())));
    }

    private static BigInteger[] generator(Curve c) {
        return new BigInteger[] {c.gx, c.gy, BigInteger.ONE};
    }

    private static BigInteger rhs(Curve c, BigInteger x) {
        return x.multiply(x).multiply(x).subtract(THREE.multiply(x)).add(c.b).mod(c.p);
    }

    static boolean onCurve(Curve c, BigInteger x, BigInteger y) {
        return x.signum() >= 0 && x.compareTo(c.p) < 0 && y.signum() >= 0 && y.compareTo(c.p) < 0
                && y.multiply(y).mod(c.p).equals(rhs(c, x));
    }

    /** A point from its SEC 1 encoding (2.3.4): uncompressed or compressed. */
    static Point decodePoint(Curve c, byte[] data) {
        int size = c.size();
        BigInteger x;
        BigInteger y;
        if (data.length == 1 + 2 * size && data[0] == 4) {
            x = new BigInteger(1, Arrays.copyOfRange(data, 1, 1 + size));
            y = new BigInteger(1, Arrays.copyOfRange(data, 1 + size, data.length));
        } else if (data.length == 1 + size && (data[0] == 2 || data[0] == 3)) {
            x = new BigInteger(1, Arrays.copyOfRange(data, 1, data.length));
            // p ≡ 3 (mod 4) for all three curves, so a square root is a power.
            y = rhs(c, x).modPow(c.p.add(BigInteger.ONE).shiftRight(2), c.p);
            if (y.testBit(0) != ((data[0] & 1) == 1)) {
                y = c.p.subtract(y).mod(c.p);
            }
        } else {
            throw new IllegalArgumentException("bad EC point");
        }
        if (!onCurve(c, x, y)) {
            throw new IllegalArgumentException("the EC point is not on the curve");
        }
        return new Point(x, y);
    }

    /** The named curve of EC parameters (RFC 5480, 2.1.1): only named curves are used. */
    static Curve curveOf(Asn1.Node parameters) {
        if (parameters.tag != Asn1.OID) {
            throw new IllegalArgumentException("only named EC curves are supported");
        }
        Curve c = curveByOid(parameters.toOid());
        if (c == null) {
            throw new IllegalArgumentException("the EC curve " + parameters.toOid()
                    + " is not supported (P-256, P-384 or P-521 are)");
        }
        return c;
    }

    /** An EC private key: SEC 1 ECPrivateKey (RFC 5915), on its own or inside PKCS #8. */
    static final class Key {
        final Curve curve;
        final BigInteger d;

        Key(Curve curve, BigInteger d) {
            if (!(d.signum() > 0 && d.compareTo(curve.n) < 0)) {
                throw new IllegalArgumentException("the EC private key is out of range");
            }
            this.curve = curve;
            this.d = d;
        }

        /** A key from random bytes, 8 more than a scalar has (FIPS 186-4, B.4.1). */
        static Key fromRandom(Curve curve, byte[] data) {
            return new Key(curve, new BigInteger(1, data).mod(curve.n.subtract(BigInteger.ONE)).add(BigInteger.ONE));
        }

        static Key fromDer(byte[] der) {
            Curve curve = null;
            BigInteger d;
            try {
                Asn1.Node node = Asn1.parse(der);
                if (node.child(1).tag == Asn1.SEQUENCE) { // PKCS #8 PrivateKeyInfo
                    Asn1.Node algorithm = node.child(1);
                    if (!algorithm.child(0, Asn1.OID).toOid().equals(EC_PUBLIC_KEY)) {
                        throw new IllegalArgumentException("not an EC key");
                    }
                    curve = curveOf(algorithm.child(1));
                    node = Asn1.parse(node.child(2).toOctets());
                }
                if (node.child(0, Asn1.INTEGER).toBigInteger().intValueExact() != 1) {
                    throw new Asn1.Asn1Exception("bad version");
                }
                d = new BigInteger(1, node.child(1, Asn1.OCTET_STRING).content());
                List<Asn1.Node> children = node.children();
                for (Asn1.Node extra : children.subList(2, children.size())) {
                    if (extra.tag == 0xA0) { // [0] parameters
                        Curve named = curveOf(extra.child(0));
                        if (curve != null && named != curve) {
                            throw new IllegalArgumentException("the EC key names two curves");
                        }
                        curve = named;
                    }
                }
            } catch (Asn1.Asn1Exception | IndexOutOfBoundsException | ArithmeticException e) {
                throw new IllegalArgumentException("not an EC private key (SEC 1 or unencrypted PKCS #8)");
            }
            if (curve == null) {
                throw new IllegalArgumentException("the EC private key does not name its curve");
            }
            return new Key(curve, d);
        }

        Point publicPoint() {
            return affine(curve, secretMultiply(curve, d, generator(curve)));
        }

        /** The DER ECDSA-Sig-Value (r, s) of {@code message} hashed with {@code digest}. */
        byte[] sign(String digest, byte[] message) {
            Curve c = curve;
            byte[] h = Signer.hash(digest, message);
            BigInteger e = bits2int(h, c.n);
            Nonces nonces = new Nonces(c.n, d, h, digest);
            while (true) {
                BigInteger k = nonces.next();
                BigInteger r = affine(c, secretMultiply(c, k, generator(c))).x.mod(c.n);
                if (r.signum() == 0) {
                    continue;
                }
                BigInteger s = k.modInverse(c.n).multiply(e.add(r.multiply(d))).mod(c.n);
                if (s.signum() == 0) {
                    continue;
                }
                byte[] signature = encodeSignature(r, s);
                if (!verify(c, publicPoint(), digest, message, signature)) { // a fault must not leak the key
                    throw new IllegalStateException("ECDSA signing failed a self-check");
                }
                return signature;
            }
        }
    }

    /** The leftmost bits of {@code data}, as many as {@code n} has (RFC 6979, 2.3.2). */
    static BigInteger bits2int(byte[] data, BigInteger n) {
        BigInteger value = new BigInteger(1, data);
        int extra = data.length * 8 - n.bitLength();
        return extra > 0 ? value.shiftRight(extra) : value;
    }

    private static byte[] fixed(BigInteger value, int size) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[size];
        int copy = Math.min(raw.length, size);
        System.arraycopy(raw, raw.length - copy, out, size - copy, copy);
        return out;
    }

    /** The candidate nonces k of RFC 6979, 3.2, in order. */
    private static final class Nonces {
        private final BigInteger n;
        private final Mac mac;
        private byte[] k;
        private byte[] v;
        private boolean first = true;

        Nonces(BigInteger n, BigInteger x, byte[] h, String digest) {
            this.n = n;
            try {
                mac = Mac.getInstance("Hmac" + digest.replace("-", ""));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            int size = (n.bitLength() + 7) / 8;
            byte[] seed = concat(fixed(x, size), fixed(bits2int(h, n).mod(n), size));
            int hlen = mac.getMacLength();
            v = new byte[hlen];
            Arrays.fill(v, (byte) 1);
            k = new byte[hlen];
            k = mac(k, v, new byte[] {0}, seed);
            v = mac(k, v);
            k = mac(k, v, new byte[] {1}, seed);
            v = mac(k, v);
        }

        BigInteger next() {
            while (true) {
                if (!first) {
                    k = mac(k, v, new byte[] {0});
                    v = mac(k, v);
                }
                first = false;
                byte[] t = new byte[0];
                while (t.length * 8 < n.bitLength()) {
                    v = mac(k, v);
                    t = concat(t, v);
                }
                BigInteger candidate = bits2int(t, n);
                if (candidate.signum() > 0 && candidate.compareTo(n) < 0) {
                    return candidate;
                }
            }
        }

        private byte[] mac(byte[] key, byte[]... parts) {
            try {
                mac.init(new SecretKeySpec(key, mac.getAlgorithm()));
            } catch (java.security.InvalidKeyException e) {
                throw new IllegalStateException(e);
            }
            for (byte[] part : parts) {
                mac.update(part);
            }
            return mac.doFinal();
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static byte[] encodeSignature(BigInteger r, BigInteger s) {
        return Asn1.sequence(Asn1.integer(r), Asn1.integer(s));
    }

    /** The longest DER (r, s) on curve {@code c}: both as long as the order allows. */
    static int maxSignatureSize(Curve c) {
        BigInteger top = c.n.subtract(BigInteger.ONE).setBit(c.n.bitLength() - 1);
        return encodeSignature(top, c.n.subtract(BigInteger.ONE)).length;
    }

    /** A signature as DER: DER is kept, and r ‖ s, as tokens give it, is encoded. */
    static byte[] normalizeSignature(Curve c, byte[] signature) {
        if (decodeSignature(signature) != null) {
            return signature;
        }
        int size = c.size();
        if (signature.length == 2 * size) {
            return encodeSignature(new BigInteger(1, Arrays.copyOfRange(signature, 0, size)),
                    new BigInteger(1, Arrays.copyOfRange(signature, size, 2 * size)));
        }
        throw new IllegalArgumentException("the ECDSA signature is neither DER nor r and s");
    }

    private static BigInteger[] decodeSignature(byte[] signature) {
        try {
            Asn1.Node node = Asn1.parse(signature);
            if (node.tag != Asn1.SEQUENCE || node.raw().length != signature.length || node.children().size() != 2) {
                return null;
            }
            return new BigInteger[] {node.child(0, Asn1.INTEGER).toBigInteger(),
                node.child(1, Asn1.INTEGER).toBigInteger()};
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return null;
        }
    }

    /** ECDSA verification (SEC 1, 4.1.4) of a DER signature. */
    static boolean verify(Curve c, Point point, String digest, byte[] message, byte[] signature) {
        BigInteger[] rs = decodeSignature(signature);
        if (rs == null) {
            return false;
        }
        BigInteger r = rs[0];
        BigInteger s = rs[1];
        if (r.signum() <= 0 || r.compareTo(c.n) >= 0 || s.signum() <= 0 || s.compareTo(c.n) >= 0) {
            return false;
        }
        BigInteger e = bits2int(Signer.hash(digest, message), c.n);
        BigInteger w = s.modInverse(c.n);
        int bits = c.n.bitLength();
        BigInteger[] total = add(c, multiply(c, e.multiply(w).mod(c.n), generator(c), bits),
                multiply(c, r.multiply(w).mod(c.n), new BigInteger[] {point.x, point.y, BigInteger.ONE}, bits));
        Point affine = affine(c, total);
        return affine != null && affine.x.mod(c.n).equals(r);
    }
}
