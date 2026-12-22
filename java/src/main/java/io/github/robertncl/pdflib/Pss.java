package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.util.Arrays;

/** RSASSA-PSS (RFC 8017, 8.1), checked, and its parameters in ASN.1 (RFC 4055, 3.1). */
final class Pss {

    private static final String MGF1 = "1.2.840.113549.1.1.8";
    static final int MAX_RSA_BITS = 16384;

    /** The digest, that of MGF1 and the salt's length. */
    record Parameters(String digest, String mask, int salt) {
    }

    private Pss() {
    }

    /** The parameters used for signing: one digest for all, and a salt as long as it. */
    static Parameters of(String digest) {
        return new Parameters(digest, digest, Signer.hash(digest).length);
    }

    /** The AlgorithmIdentifier of signatures with {@code of(digest)}. */
    static byte[] algorithm(String digest) {
        byte[] hashed = Asn1.sequence(Asn1.oid(Signer.DIGESTS.get(digest)[0]), Asn1.nul());
        return Asn1.sequence(Asn1.oid(CertificateInfo.RSASSA_PSS), Asn1.sequence(
                Asn1.tlv(0xA0, hashed), Asn1.tlv(0xA1, Asn1.sequence(Asn1.oid(MGF1), hashed)),
                Asn1.tlv(0xA2, Asn1.integer(of(digest).salt()))));
    }

    /** RSASSA-PSS-params; null for others than this class can check. */
    static Parameters parameters(Asn1.Node node) {
        String digest = "SHA-1";
        String mask = "SHA-1";
        BigInteger salt = BigInteger.valueOf(20);
        BigInteger trailer = BigInteger.ONE;
        try {
            if (node.tag != Asn1.SEQUENCE) {
                return null;
            }
            for (Asn1.Node part : node.children()) {
                switch (part.tag) {
                    case 0xA0 -> digest = Signatures.digestByOid(
                            part.child(0, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
                    case 0xA1 -> {
                        Asn1.Node function = part.child(0, Asn1.SEQUENCE);
                        if (!function.child(0, Asn1.OID).toOid().equals(MGF1)) {
                            return null;
                        }
                        mask = Signatures.digestByOid(function.child(1, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
                    }
                    case 0xA2 -> salt = part.child(0, Asn1.INTEGER).toBigInteger();
                    case 0xA3 -> trailer = part.child(0, Asn1.INTEGER).toBigInteger();
                    default -> {
                        return null;
                    }
                }
            }
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return null;
        }
        if (digest == null || mask == null || salt.signum() < 0
                || salt.compareTo(BigInteger.valueOf(MAX_RSA_BITS)) > 0 || !trailer.equals(BigInteger.ONE)) {
            return null;
        }
        return new Parameters(digest, mask, salt.intValue());
    }

    /** Whether the key of {@code cert} may be used with {@code parameters} (RFC 4055, 3.3). */
    static boolean allowed(CertificateInfo cert, Parameters parameters) {
        if (!cert.pssOnly || cert.pssAny) {
            return true;
        }
        return cert.pss != null && cert.pss.digest().equals(parameters.digest())
                && cert.pss.mask().equals(parameters.mask()) && parameters.salt() >= cert.pss.salt();
    }

    /** The mask generation function MGF1 (RFC 8017, B.2.1). */
    static byte[] mgf1(String digest, byte[] seed, int length) {
        byte[] out = new byte[length];
        int counter = 0;
        for (int at = 0; at < length; counter++) {
            byte[] part = Signer.hash(digest, seed, new byte[] {(byte) (counter >> 24), (byte) (counter >> 16),
                (byte) (counter >> 8), (byte) counter});
            int n = Math.min(part.length, length - at);
            System.arraycopy(part, 0, out, at, n);
            at += n;
        }
        return out;
    }

    /** Checks a signature (RFC 8017, 8.1.2 and 9.1.2). */
    static boolean verify(BigInteger n, BigInteger e, Parameters p, byte[] message, byte[] signature) {
        int bits = n.bitLength() - 1;
        int size = (bits + 7) / 8;
        byte[] value = Signer.hash(p.digest(), message);
        if (n.bitLength() > MAX_RSA_BITS || e.bitLength() > MAX_RSA_BITS || e.compareTo(BigInteger.valueOf(3)) < 0
                || signature.length != (n.bitLength() + 7) / 8 || size < value.length + p.salt() + 2) {
            return false;
        }
        BigInteger s = new BigInteger(1, signature);
        if (s.compareTo(n) >= 0) {
            return false;
        }
        BigInteger m = s.modPow(e, n);
        if (m.bitLength() > bits) {
            return false;
        }
        byte[] raw = m.toByteArray();
        byte[] em = new byte[size];
        int copy = Math.min(raw.length, size);
        System.arraycopy(raw, raw.length - copy, em, size - copy, copy);
        int split = size - value.length - 1;
        byte[] h = Arrays.copyOfRange(em, split, size - 1);
        byte[] db = mgf1(p.mask(), h, split);
        for (int i = 0; i < split; i++) {
            db[i] ^= em[i];
        }
        db[0] &= (byte) (0xFF >> (8 * size - bits));
        int zeros = split - p.salt() - 1;
        for (int i = 0; i < zeros; i++) {
            if (db[i] != 0) {
                return false;
            }
        }
        return em[size - 1] == (byte) 0xBC && db[zeros] == 1
                && Arrays.equals(h, Signer.hash(p.digest(), new byte[8], value, Arrays.copyOfRange(db, zeros + 1, split)));
    }
}
