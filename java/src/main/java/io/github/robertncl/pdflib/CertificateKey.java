package io.github.robertncl.pdflib;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.Arrays;
import javax.crypto.Cipher;

/**
 * A private key and its certificate, to open documents encrypted for that certificate (the
 * public-key security handler, ISO 32000-2, 7.6.5): {@code new PdfReader(data, key)}. The key
 * is an RSA private key (PKCS #1 or unencrypted PKCS #8) or an EC one on P-256, P-384 or P-521
 * (SEC 1 or unencrypted PKCS #8).
 */
public final class CertificateKey {

    /** How often a document can have the private key used: once is enough, but any file can name a certificate. */
    private static final int MAX_TRIES = 64;
    private static final int MAX_CONTENT = 4096; // bytes in an envelope, which holds 24 and padding

    private final CertificateInfo certificate;
    private final PrivateKey key; // RSA, or null
    private final Ec.Key ec; // or null

    private CertificateKey(PrivateKey key, CertificateInfo certificate) {
        if (!(key instanceof RSAPrivateCrtKey rsa) || !rsa.getModulus().equals(certificate.rsaModulus)
                || !rsa.getPublicExponent().equals(certificate.rsaExponent)) {
            throw new IllegalArgumentException("the private key does not belong to the certificate");
        }
        this.key = key;
        this.ec = null;
        this.certificate = certificate;
    }

    private CertificateKey(Ec.Key ec, CertificateInfo certificate) {
        if (ec.curve != certificate.ecCurve || !ec.publicPoint().equals(certificate.ecPoint)) {
            throw new IllegalArgumentException("the private key does not belong to the certificate");
        }
        this.key = null;
        this.ec = ec;
        this.certificate = certificate;
    }

    /** From PEM text: the private key, and the certificate (the first in the text). */
    public static CertificateKey fromPem(String key, String certificate) {
        byte[] der = null;
        for (Asn1.PemBlock block : Asn1.pemBlocks(key)) {
            if (block.label().equals("PRIVATE KEY") || block.label().equals("RSA PRIVATE KEY")
                    || block.label().equals("EC PRIVATE KEY")) {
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
        if (certificate.ecCurve != null) {
            Ec.Key ec;
            try {
                ec = Ec.Key.fromDer(key);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("the private key does not belong to the certificate ("
                        + e.getMessage() + ")");
            }
            return new CertificateKey(ec, certificate);
        }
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
            return Arrays.equals(rid.child(0).raw(), certificate.issuerRaw)
                    && Arrays.equals(rid.child(1).raw(), certificate.serialRaw);
        }
        if (rid.tag == 0xA0) { // [0] RecipientKeyIdentifier, for key agreement
            return certificate.keyId != null && Arrays.equals(rid.child(0).toOctets(), certificate.keyId);
        }
        return rid.tag == 0x80 && certificate.keyId != null && Arrays.equals(rid.content(), certificate.keyId);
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

    /** RSAES-OAEP decryption (RFC 8017, 7.1.2) with the parameters of RFC 4055, 4.1; null as above. */
    private byte[] oaepDecrypt(Asn1.Node algorithm, byte[] data) {
        String digest = "SHA-1";
        String mask = "SHA-1";
        byte[] label = new byte[0];
        java.util.List<Asn1.Node> given = algorithm.children();
        for (Asn1.Node part : given.size() > 1 ? given.get(1).children() : java.util.List.<Asn1.Node>of()) {
            Asn1.Node inner = part.child(0, Asn1.SEQUENCE);
            String kind = inner.child(0, Asn1.OID).toOid();
            if (part.tag == 0xA0) {
                digest = Signatures.digestByOid(kind);
            } else if (part.tag == 0xA1 && kind.equals(Pss.MGF1)) {
                mask = Signatures.digestByOid(inner.child(1, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
            } else if (part.tag == 0xA2 && kind.equals("1.2.840.113549.1.1.9")) { // pSpecified
                label = inner.child(1).toOctets();
            } else {
                return null;
            }
        }
        if (digest == null || mask == null) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new javax.crypto.spec.OAEPParameterSpec(digest, "MGF1",
                    new java.security.spec.MGF1ParameterSpec(mask), new javax.crypto.spec.PSource.PSpecified(label)));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    /** The envelope's key as a RecipientInfo has it for this key; null if it is for others. */
    private byte[] encryptedKey(Asn1.Node recipient) {
        if (ec == null) { // KeyTransRecipientInfo
            return recipient.tag == Asn1.SEQUENCE && isFor(recipient.child(1)) ? recipient.child(3).toOctets() : null;
        }
        if (recipient.tag != 0xA1) { // [1] KeyAgreeRecipientInfo
            return null;
        }
        for (Asn1.Node item : recipient.child(recipient.children().size() - 1).children()) {
            if (isFor(item.child(0))) {
                return item.child(1).toOctets();
            }
        }
        return null;
    }

    /** The envelope's key, decrypted; null if it was made in a way that is not supported. */
    private byte[] contentKey(Asn1.Node recipient, byte[] encrypted) {
        if (ec == null) {
            Asn1.Node algorithm = recipient.child(2, Asn1.SEQUENCE);
            String kind = algorithm.child(0, Asn1.OID).toOid();
            return kind.equals(CertificateInfo.RSA) ? decrypt(encrypted)
                    : kind.equals(Recipients.RSAES_OAEP) ? oaepDecrypt(algorithm, encrypted) : null;
        }
        java.util.List<Asn1.Node> parts = recipient.children();
        byte[] material = parts.get(2).tag == 0xA1 ? parts.get(2).child(0).toOctets() : null; // [1]
        Asn1.Node algorithm = parts.get(parts.size() - 2);
        String digest = Recipients.ECDH.get(algorithm.child(0, Asn1.OID).toOid());
        Asn1.Node wrap = algorithm.child(1, Asn1.SEQUENCE);
        Integer size = Recipients.AES_WRAP.get(wrap.child(0, Asn1.OID).toOid());
        Asn1.Node originator = parts.get(1).child(0);
        if (digest == null || size == null || originator.tag != 0xA1) { // [1] OriginatorPublicKey
            return null;
        }
        byte[] bits = originator.child(1, Asn1.BIT_STRING).content();
        Ec.Point point;
        try {
            point = Ec.decodePoint(ec.curve, Arrays.copyOfRange(bits, Math.min(1, bits.length), bits.length));
        } catch (IllegalArgumentException e) {
            return null;
        }
        byte[] shared = Ec.sharedSecret(ec.curve, ec.d, point);
        return Recipients.unwrap(Recipients.agreedKey(digest, shared, wrap.raw(), material, size), encrypted);
    }

    /**
     * The contents of the first of these CMS EnvelopedData that was made for this key, and holds a seed and
     * permissions; null if there is none.
     */
    byte[] openEnvelopes(java.util.List<byte[]> envelopes) {
        int[] tries = {MAX_TRIES};
        for (byte[] der : envelopes) {
            byte[] content = openEnvelope(der, tries);
            if (content != null && content.length >= 24) {
                return content;
            }
        }
        return null;
    }

    /** The contents of a CMS EnvelopedData (RFC 5652, 6), if it was made for this key; null if not. */
    byte[] openEnvelope(byte[] der) {
        return openEnvelope(der, new int[] {MAX_TRIES});
    }

    /** The same; {@code tries} holds how often the private key may still be used. */
    private byte[] openEnvelope(byte[] der, int[] tries) {
        byte[] contentKey = null;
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
                byte[] encrypted = encryptedKey(recipient);
                if (encrypted == null) {
                    continue;
                }
                if (tries[0] == 0) {
                    return null;
                }
                tries[0]--;
                contentKey = contentKey(recipient, encrypted);
                if (contentKey != null) {
                    break;
                }
            }
            if (contentKey == null) {
                return null;
            }
            Asn1.Node content = parts.get(i + 1);
            Asn1.Node algorithm = content.child(1, Asn1.SEQUENCE);
            size = Recipients.AES_CBC.get(algorithm.child(0, Asn1.OID).toOid());
            iv = algorithm.child(1).toOctets();
            Asn1.Node body = content.child(2);
            if (body.tag == 0x80) {
                data = body.content();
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
        if (size == null || contentKey.length != size || iv.length != 16 || data.length == 0
                || data.length > MAX_CONTENT || data.length % 16 != 0) {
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
