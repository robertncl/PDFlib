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
 * and the permissions of its recipients, encrypted for each of them with RSA
 * (RSAES-PKCS1-v1_5, RFC 8017). The envelopes' contents are encrypted with AES-256-CBC;
 * reading also takes AES-128 and AES-192.
 */
final class Recipients {

    static final String DATA = "1.2.840.113549.1.7.1";
    static final String ENVELOPED_DATA = "1.2.840.113549.1.7.3";
    static final Map<String, Integer> AES_CBC = Map.of("2.16.840.1.101.3.4.1.2", 16, "2.16.840.1.101.3.4.1.22", 24,
            "2.16.840.1.101.3.4.1.42", 32);
    static final String AES_256_CBC = "2.16.840.1.101.3.4.1.42";

    private Recipients() {
    }

    /** RSAES-PKCS1-v1_5 encryption (RFC 8017, 7.2.1). */
    static byte[] rsaEncrypt(CertificateInfo cert, byte[] message) {
        BigInteger n = cert.rsaModulus;
        int size = (n.bitLength() + 7) / 8;
        int needed = size - 3 - message.length;
        ByteArrayOutputStream padding = new ByteArrayOutputStream();
        while (padding.size() < needed) { // nonzero random bytes
            for (byte b : SecurityHandler.randomBytes.apply(needed - padding.size())) {
                if (b != 0) {
                    padding.write(b);
                }
            }
        }
        byte[] em = SecurityHandler.concat(new byte[] {0, 2}, padding.toByteArray(), new byte[] {0}, message);
        byte[] c = new BigInteger(1, em).modPow(cert.rsaExponent, n).toByteArray();
        byte[] out = new byte[size];
        int copy = Math.min(c.length, size);
        System.arraycopy(c, c.length - copy, out, size - copy, copy);
        return out;
    }

    /** A CMS EnvelopedData (RFC 5652, 6) of {@code content} for {@code certificates}, AES-256-CBC. */
    static byte[] envelope(List<CertificateInfo> certificates, byte[] content) {
        byte[] key = SecurityHandler.randomBytes.apply(32);
        byte[] iv = SecurityHandler.randomBytes.apply(16);
        List<byte[]> recipients = new ArrayList<>();
        for (CertificateInfo cert : certificates) {
            recipients.add(Asn1.sequence(Asn1.integer(0), Asn1.sequence(cert.issuerRaw, cert.serialRaw),
                    Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul()), Asn1.octets(rsaEncrypt(cert, key))));
        }
        int pad = 16 - content.length % 16;
        byte[] padded = java.util.Arrays.copyOf(content, content.length + pad);
        java.util.Arrays.fill(padded, content.length, padded.length, (byte) pad);
        byte[] encrypted = SecurityHandler.cbcEncrypt(key, iv, padded);
        byte[] enveloped = Asn1.sequence(Asn1.integer(0), Asn1.setOf(recipients.toArray(new byte[0][])),
                Asn1.sequence(Asn1.oid(DATA), Asn1.sequence(Asn1.oid(AES_256_CBC), Asn1.octets(iv)),
                        Asn1.tlv(0x80, encrypted)));
        return Asn1.sequence(Asn1.oid(ENVELOPED_DATA), Asn1.tlv(0xA0, enveloped));
    }

    /** Certificates to encrypt for, each with an RSA key: CertificateInfo or DER. */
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
            if (cert.rsaModulus == null || cert.pssOnly) {
                throw new IllegalArgumentException(
                        "only certificates with RSA keys can be recipients, not '" + cert.subject() + "'");
            }
        }
        return out;
    }
}
