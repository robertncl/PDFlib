package io.github.robertncl.pdflib;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.Arrays;
import javax.crypto.Cipher;

/**
 * A private key and its certificate, to open documents encrypted for that certificate (the
 * public-key security handler, ISO 32000-2, 7.6.5): {@code new PdfReader(data, key)}. The key
 * is an RSA private key (PKCS #1 or unencrypted PKCS #8).
 */
public final class CertificateKey {

    private final CertificateInfo certificate;
    private final PrivateKey key;

    private CertificateKey(PrivateKey key, CertificateInfo certificate) {
        if (!(key instanceof RSAPrivateCrtKey rsa) || !rsa.getModulus().equals(certificate.rsaModulus)
                || !rsa.getPublicExponent().equals(certificate.rsaExponent)) {
            throw new IllegalArgumentException("the private key does not belong to the certificate");
        }
        this.key = key;
        this.certificate = certificate;
    }

    /** From PEM text: the private key, and the certificate (the first in the text). */
    public static CertificateKey fromPem(String key, String certificate) {
        byte[] der = null;
        for (Asn1.PemBlock block : Asn1.pemBlocks(key)) {
            if (block.label().equals("PRIVATE KEY") || block.label().equals("RSA PRIVATE KEY")) {
                der = block.der();
                break;
            }
            if (block.label().equals("ENCRYPTED PRIVATE KEY")) {
                throw new IllegalArgumentException("the private key is encrypted: decrypt it first, for example "
                        + "with 'openssl pkey -in key.pem -out plain.pem'");
            }
        }
        if (der == null) {
            throw new IllegalArgumentException("no private key in the PEM text");
        }
        for (Asn1.PemBlock block : Asn1.pemBlocks(certificate)) {
            if (block.label().equals("CERTIFICATE") || block.label().equals("X509 CERTIFICATE")) {
                return fromDer(der, CertificateInfo.fromDer(block.der()));
            }
        }
        throw new IllegalArgumentException("no certificate given");
    }

    /** From DER: the private key and its certificate. */
    public static CertificateKey fromDer(byte[] key, CertificateInfo certificate) {
        return new CertificateKey(Signer.rsaKey(key), certificate);
    }

    public CertificateInfo certificate() {
        return certificate;
    }

    @Override
    public String toString() {
        return "CertificateKey[" + certificate.subject() + "]";
    }

    /** Whether a RecipientIdentifier names this key's certificate. */
    private boolean isFor(Asn1.Node rid) {
        if (rid.tag == Asn1.SEQUENCE) { // issuerAndSerialNumber
            return Arrays.equals(rid.child(0).raw, certificate.issuerRaw)
                    && Arrays.equals(rid.child(1).raw, certificate.serialRaw);
        }
        return rid.tag == 0x80 && certificate.keyId != null && Arrays.equals(rid.content, certificate.keyId);
    }

    /** RSAES-PKCS1-v1_5 decryption (RFC 8017, 7.2.2); null if the data was not encrypted for this key. */
    private byte[] decrypt(byte[] data) {
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, key);
            return cipher.doFinal(data);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    /** The contents of a CMS EnvelopedData (RFC 5652, 6), if it was made for this key; null if not. */
    byte[] openEnvelope(byte[] der) {
        byte[] encrypted = null;
        Integer size;
        byte[] iv;
        byte[] data;
        try {
            Asn1.Node info = Asn1.parse(der);
            if (!info.child(0, Asn1.OID).toOid().equals(Recipients.ENVELOPED_DATA)) {
                return null;
            }
            java.util.List<Asn1.Node> parts = info.child(1, 0xA0).child(0, Asn1.SEQUENCE).children();
            int i = parts.get(1).tag == 0xA0 ? 2 : 1; // [0] originatorInfo
            for (Asn1.Node recipient : parts.get(i).children()) {
                if (recipient.tag != Asn1.SEQUENCE || !isFor(recipient.child(1))) {
                    continue; // not a KeyTransRecipientInfo, or not for this key
                }
                if (!recipient.child(2, Asn1.SEQUENCE).child(0, Asn1.OID).toOid().equals(CertificateInfo.RSA)) {
                    continue;
                }
                encrypted = recipient.child(3).toOctets();
                break;
            }
            if (encrypted == null) {
                return null;
            }
            Asn1.Node content = parts.get(i + 1);
            Asn1.Node algorithm = content.child(1, Asn1.SEQUENCE);
            size = Recipients.AES_CBC.get(algorithm.child(0, Asn1.OID).toOid());
            iv = algorithm.child(1).toOctets();
            Asn1.Node body = content.child(2);
            if (body.tag == 0x80) {
                data = body.content;
            } else {
                java.io.ByteArrayOutputStream joined = new java.io.ByteArrayOutputStream();
                for (Asn1.Node kid : body.children()) {
                    joined.writeBytes(kid.toOctets());
                }
                data = joined.toByteArray();
            }
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return null;
        }
        byte[] contentKey = decrypt(encrypted);
        if (size == null || contentKey == null || contentKey.length != size || iv.length != 16 || data.length == 0
                || data.length % 16 != 0) {
            return null;
        }
        byte[] plain = SecurityHandler.cbcDecrypt(contentKey, iv, data);
        int pad = plain[plain.length - 1] & 0xFF;
        if (pad < 1 || pad > 16) {
            return null;
        }
        for (int k = plain.length - pad; k < plain.length; k++) {
            if ((plain[k] & 0xFF) != pad) {
                return null;
            }
        }
        return Arrays.copyOf(plain, plain.length - pad);
    }
}
