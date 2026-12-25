package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Encryption for certificates: the public-key security handler (ISO 32000-2, 7.6.5),
 * Adobe.PubSec with SubFilter adbe.pkcs7.s5. The file key is the SHA-256 of a random seed and
 * of the "recipients": CMS EnvelopedData objects (RFC 5652, 6), each of which carries the seed
 * and the permissions of its recipients. Its contents are encrypted with AES-256-CBC; reading
 * also takes AES-128 and AES-192.
 *
 * <p>The envelope's key is encrypted for each recipient by what its certificate has: an RSA key
 * takes it with RSAES-PKCS1-v1_5 or RSAES-OAEP (RFC 8017); an EC key agrees on a key to wrap it
 * with (ECDH with a one-time key, RFC 5753, and AES key wrap, RFC 3394).
 */
final class Recipients {

    static final String DATA = "1.2.840.113549.1.7.1";
    static final String ENVELOPED_DATA = "1.2.840.113549.1.7.3";
    static final Map<String, Integer> AES_CBC = Map.of("2.16.840.1.101.3.4.1.2", 16, "2.16.840.1.101.3.4.1.22", 24,
            "2.16.840.1.101.3.4.1.42", 32);
    static final String AES_256_CBC = "2.16.840.1.101.3.4.1.42";

    static final String RSAES_OAEP = "1.2.840.113549.1.1.7";
    static final Map<String, Integer> AES_WRAP = Map.of("2.16.840.1.101.3.4.1.5", 16, "2.16.840.1.101.3.4.1.25", 24,
            "2.16.840.1.101.3.4.1.45", 32);
    private static final String AES_256_WRAP = "2.16.840.1.101.3.4.1.45";
    /** The key agreement of each digest (RFC 5753, 7.1.4), and the one with cofactor, the same on these curves. */
    static final Map<String, String> ECDH = Map.of("1.3.133.16.840.63.0.2", "SHA-1", "1.3.132.1.11.1", "SHA-256",
            "1.3.132.1.11.2", "SHA-384", "1.3.132.1.11.3", "SHA-512", "1.3.133.16.840.63.0.3", "SHA-1",
            "1.3.132.1.14.1", "SHA-256", "1.3.132.1.14.2", "SHA-384", "1.3.132.1.14.3", "SHA-512");

    private Recipients() {
    }

    /**
     * The key-wrapping key (RFC 5753, 7.2): the X9.63 KDF of the shared secret and of how it is
     * used. {@code wrap} is the key wrap's AlgorithmIdentifier.
     */
    static byte[] agreedKey(String digest, byte[] shared, byte[] wrap, byte[] material, int size) {
        byte[] info = Asn1.sequence(wrap, material != null ? Asn1.tlv(0xA0, Asn1.octets(material)) : new byte[0],
                Asn1.tlv(0xA2, Asn1.octets(new byte[] {0, 0, (byte) (size * 8 >> 8), (byte) (size * 8)})));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte counter = 1; out.size() < size; counter++) {
            out.writeBytes(Signer.hash(digest, shared, new byte[] {0, 0, 0, counter}, info));
        }
        return java.util.Arrays.copyOf(out.toByteArray(), size);
    }

    /** AES key wrap (RFC 3394, 2.2.1). */
    static byte[] wrap(byte[] key, byte[] data) {
        byte[] out = SecurityHandler.concat(new byte[8], data);
        byte[] block = new byte[16];
        java.util.Arrays.fill(block, 0, 8, (byte) 0xA6);
        int n = data.length / 8;
        for (int t = 0; t < 6 * n; t++) {
            int at = 8 + t % n * 8;
            System.arraycopy(out, at, block, 8, 8);
            block = SecurityHandler.cbcEncrypt(key, new byte[16], block);
            block[7] ^= (byte) (t + 1); // at most 24
            System.arraycopy(block, 8, out, at, 8);
        }
        System.arraycopy(block, 0, out, 0, 8);
        return out;
    }

    /** The inverse (2.2.2); null if {@code data} was not wrapped with {@code key}. */
    static byte[] unwrap(byte[] key, byte[] data) {
        if (data.length != 24 && data.length != 32 && data.length != 40) { // an AES key and 8 bytes
            return null;
        }
        byte[] out = data.clone();
        byte[] block = java.util.Arrays.copyOf(data, 16);
        int n = data.length / 8 - 1;
        for (int t = 6 * n - 1; t >= 0; t--) {
            int at = 8 + t % n * 8;
            System.arraycopy(out, at, block, 8, 8);
            block[7] ^= (byte) (t + 1);
            block = SecurityHandler.cbcDecrypt(key, new byte[16], block);
            System.arraycopy(block, 8, out, at, 8);
        }
        for (int i = 0; i < 8; i++) {
            if (block[i] != (byte) 0xA6) {
                return null;
            }
        }
        return java.util.Arrays.copyOfRange(out, 8, out.length);
    }

    /** RSAES-OAEP encryption (RFC 8017, 7.1.1) with SHA-256 and no label. */
    static byte[] oaepEncrypt(CertificateInfo cert, byte[] message) {
        int size = (cert.rsaModulus.bitLength() + 7) / 8;
        if (size < message.length + 66) {
            throw new IllegalArgumentException("the RSA key of '" + cert.subject() + "' is too short for OAEP");
        }
        byte[] seed = SecurityHandler.randomBytes.apply(32);
        byte[] db = SecurityHandler.concat(Signer.hash("SHA-256"), new byte[size - message.length - 66], new byte[] {1},
                message);
        byte[] mask = Pss.mgf1("SHA-256", seed, db.length);
        for (int i = 0; i < db.length; i++) {
            db[i] ^= mask[i];
        }
        mask = Pss.mgf1("SHA-256", db, seed.length);
        for (int i = 0; i < seed.length; i++) {
            seed[i] ^= mask[i];
        }
        return rsa(cert, SecurityHandler.concat(new byte[1], seed, db));
    }

    /** A RecipientInfo (RFC 5652, 6.2) that gives {@code key} to {@code cert}. */
    private static byte[] recipient(CertificateInfo cert, byte[] key, boolean oaep) {
        byte[] name = Asn1.sequence(cert.issuerRaw, cert.serialRaw);
        if (cert.ecCurve == null) {
            byte[] algorithm = Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul());
            if (oaep) {
                byte[] sha256 = Asn1.sequence(Asn1.oid(Signer.DIGESTS.get("SHA-256")[0]), Asn1.nul());
                algorithm = Asn1.sequence(Asn1.oid(RSAES_OAEP), Asn1.sequence(Asn1.tlv(0xA0, sha256),
                        Asn1.tlv(0xA1, Asn1.sequence(Asn1.oid(Pss.MGF1), sha256))));
            }
            return Asn1.sequence(Asn1.integer(0), name, algorithm,
                    Asn1.octets(oaep ? oaepEncrypt(cert, key) : rsaEncrypt(cert, key)));
        }
        Ec.Curve curve = cert.ecCurve;
        int strength = switch (curve.name()) {
            case "P-256" -> 1;
            case "P-384" -> 2;
            default -> 3;
        };
        String agreement = "1.3.132.1.11." + strength;
        Ec.Key once = Ec.Key.fromRandom(curve, SecurityHandler.randomBytes.apply(curve.size() + 8));
        byte[] wrap = Asn1.sequence(Asn1.oid(AES_256_WRAP));
        byte[] agreed = agreedKey(ECDH.get(agreement), Ec.sharedSecret(curve, once.d, cert.ecPoint), wrap, null, 32);
        return Asn1.tlv(0xA1, SecurityHandler.concat(
                Asn1.integer(3),
                Asn1.tlv(0xA0, Asn1.tlv(0xA1, SecurityHandler.concat(Asn1.sequence(Asn1.oid(Ec.EC_PUBLIC_KEY)),
                        Asn1.tlv(Asn1.BIT_STRING, SecurityHandler.concat(new byte[1],
                                Ec.encodePoint(curve, once.publicPoint())))))),
                Asn1.sequence(Asn1.oid(agreement), wrap),
                Asn1.sequence(Asn1.sequence(name, Asn1.octets(wrap(agreed, key))))));
    }

    /** RSAES-PKCS1-v1_5 encryption (RFC 8017, 7.2.1). */
    static byte[] rsaEncrypt(CertificateInfo cert, byte[] message) {
        int size = (cert.rsaModulus.bitLength() + 7) / 8;
        int needed = size - 3 - message.length;
        ByteArrayOutputStream padding = new ByteArrayOutputStream();
        while (padding.size() < needed) { // nonzero random bytes
            for (byte b : SecurityHandler.randomBytes.apply(needed - padding.size())) {
                if (b != 0) {
                    padding.write(b);
                }
            }
        }
        return rsa(cert, SecurityHandler.concat(new byte[] {0, 2}, padding.toByteArray(), new byte[] {0}, message));
    }

    /** The public operation on an encoded message as long as the modulus. */
    private static byte[] rsa(CertificateInfo cert, byte[] em) {
        int size = em.length;
        byte[] c = new BigInteger(1, em).modPow(cert.rsaExponent, cert.rsaModulus).toByteArray();
        byte[] out = new byte[size];
        int copy = Math.min(c.length, size);
        System.arraycopy(c, c.length - copy, out, size - copy, copy);
        return out;
    }

    /** A CMS EnvelopedData (RFC 5652, 6) of {@code content} for {@code certificates}, AES-256-CBC. */
    static byte[] envelope(List<CertificateInfo> certificates, byte[] content, boolean oaep) {
        byte[] key = SecurityHandler.randomBytes.apply(32);
        byte[] iv = SecurityHandler.randomBytes.apply(16);
        List<byte[]> recipients = new ArrayList<>();
        for (CertificateInfo cert : certificates) {
            recipients.add(recipient(cert, key, oaep));
        }
        int pad = 16 - content.length % 16;
        byte[] padded = java.util.Arrays.copyOf(content, content.length + pad);
        java.util.Arrays.fill(padded, content.length, padded.length, (byte) pad);
        byte[] encrypted = SecurityHandler.cbcEncrypt(key, iv, padded);
        int version = certificates.stream().anyMatch(cert -> cert.ecCurve != null) ? 2 : 0; // RFC 5652, 6.1
        byte[] enveloped = Asn1.sequence(Asn1.integer(version), Asn1.setOf(recipients.toArray(new byte[0][])),
                Asn1.sequence(Asn1.oid(DATA), Asn1.sequence(Asn1.oid(AES_256_CBC), Asn1.octets(iv)),
                        Asn1.tlv(0x80, encrypted)));
        return Asn1.sequence(Asn1.oid(ENVELOPED_DATA), Asn1.tlv(0xA0, enveloped));
    }

    /** Certificates to encrypt for, each with an RSA key for encryption or an EC key: CertificateInfo or DER. */
    static List<CertificateInfo> recipientCertificates(List<?> items) {
        List<CertificateInfo> out = new ArrayList<>();
        for (Object item : items) {
            if (item instanceof CertificateInfo info) {
                out.add(info);
            } else if (item instanceof byte[] der) {
                out.add(CertificateInfo.fromDer(der));
            } else {
                throw new IllegalArgumentException("a certificate is a CertificateInfo or its DER encoding");
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("no certificate given");
        }
        for (CertificateInfo cert : out) {
            if (cert.ecCurve == null && (cert.rsaModulus == null || cert.pssOnly
                    || !Signatures.rsaSupported(cert.rsaModulus, cert.rsaExponent))) {
                throw new IllegalArgumentException("only certificates with RSA keys, or EC keys on P-256, P-384 or "
                        + "P-521, can be recipients, not '" + cert.subject() + "'");
            }
        }
        return out;
    }
}
