package io.github.robertncl.pdflib;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * What makes a signature: the signer's certificate (first), the certificates of its issuers, and
 * either the RSA private key of the signer's certificate or a function that signs with it. The
 * digest is SHA-256, SHA-384 or SHA-512.
 */
public final class Signer {

    static final String DATA = "1.2.840.113549.1.7.1";
    static final String SIGNED_DATA = "1.2.840.113549.1.7.2";
    static final String CONTENT_TYPE = "1.2.840.113549.1.9.3";
    static final String MESSAGE_DIGEST = "1.2.840.113549.1.9.4";
    static final String SIGNING_CERTIFICATE_V2 = "1.2.840.113549.1.9.16.2.47";
    /** Digest name -> {OID, OID of RSA with that digest}. */
    static final Map<String, String[]> DIGESTS = Map.of(
            "SHA-1", new String[] {"1.3.14.3.2.26", "1.2.840.113549.1.1.5"},
            "SHA-256", new String[] {"2.16.840.1.101.3.4.2.1", "1.2.840.113549.1.1.11"},
            "SHA-384", new String[] {"2.16.840.1.101.3.4.2.2", "1.2.840.113549.1.1.12"},
            "SHA-512", new String[] {"2.16.840.1.101.3.4.2.3", "1.2.840.113549.1.1.13"});

    private final List<CertificateInfo> certificates;
    private final String digest;
    private final Function<byte[], byte[]> sign;
    private final int size;

    private Signer(List<CertificateInfo> certificates, String digest, Function<byte[], byte[]> sign) {
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException("no certificate given");
        }
        this.certificates = List.copyOf(certificates);
        this.digest = digestName(digest);
        if (certificate().rsaModulus == null) {
            throw new IllegalArgumentException("only RSA keys can sign for now");
        }
        this.size = (certificate().rsaModulus.bitLength() + 7) / 8;
        this.sign = sign;
    }

    /**
     * A signer from PEM text: an RSA private key (PKCS #1 or unencrypted PKCS #8) and the
     * certificates, the signer's first. The digest is SHA-256.
     */
    public static Signer fromPem(String key, String certificates) {
        return fromPem(key, certificates, "SHA-256");
    }

    public static Signer fromPem(String key, String certificates, String digest) {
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
        List<byte[]> certs = new ArrayList<>();
        for (Asn1.PemBlock block : Asn1.pemBlocks(certificates)) {
            if (block.label().equals("CERTIFICATE") || block.label().equals("X509 CERTIFICATE")) {
                certs.add(block.der());
            }
        }
        return fromDer(der, certs, digest);
    }

    /** A signer from DER: the private key and the certificates, the signer's first. */
    public static Signer fromDer(byte[] key, List<byte[]> certificates, String digest) {
        PrivateKey privateKey = rsaKey(key);
        return withKey(privateKey, parse(certificates), digest);
    }

    /**
     * A signer from a private key and its certificate chain, the signer's first, as a
     * {@link java.security.KeyStore} gives them (from a PKCS #12 file, say).
     */
    public static Signer of(PrivateKey key, List<? extends Certificate> chain, String digest) {
        List<byte[]> certs = new ArrayList<>();
        for (Certificate certificate : chain) {
            try {
                certs.add(certificate.getEncoded());
            } catch (CertificateEncodingException e) {
                throw new IllegalArgumentException("a certificate cannot be encoded", e);
            }
        }
        return withKey(key, parse(certs), digest);
    }

    private static Signer withKey(PrivateKey key, List<CertificateInfo> certificates, String digest) {
        String name = digestName(digest);
        String algorithm = name.replace("-", "") + "withRSA";
        Signer signer = new Signer(certificates, digest, data -> {
            try {
                java.security.Signature s = java.security.Signature.getInstance(algorithm);
                s.initSign(key);
                s.update(data);
                return s.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("signing failed: " + e.getMessage(), e);
            }
        });
        if (key instanceof RSAKey rsa && !rsa.getModulus().equals(signer.certificate().rsaModulus)) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate");
        }
        return signer;
    }

    /**
     * A signer whose key is elsewhere, such as in a hardware token: {@code sign} gets the bytes to
     * sign and returns their RSA PKCS #1 v1.5 signature with {@code digest} (it hashes them itself).
     * The certificates are DER-encoded, the signer's first.
     */
    public static Signer external(List<byte[]> certificates, Function<byte[], byte[]> sign, String digest) {
        return new Signer(parse(certificates), digest, sign);
    }

    private static List<CertificateInfo> parse(List<byte[]> certificates) {
        List<CertificateInfo> out = new ArrayList<>();
        for (byte[] der : certificates) {
            out.add(CertificateInfo.fromDer(der));
        }
        return out;
    }

    private static PrivateKey rsaKey(byte[] der) {
        byte[] pkcs8;
        try {
            Asn1.Node node = Asn1.parse(der);
            if (node.child(1).tag == Asn1.SEQUENCE) { // PKCS #8 PrivateKeyInfo (RFC 5208)
                if (!node.child(1).child(0, Asn1.OID).toOid().equals(CertificateInfo.RSA)) {
                    throw new IllegalArgumentException("only RSA keys can sign for now");
                }
                pkcs8 = node.raw;
            } else { // PKCS #1 RSAPrivateKey: wrapped as PKCS #8
                node.child(8, Asn1.INTEGER);
                pkcs8 = Asn1.sequence(Asn1.integer(0), Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul()),
                        Asn1.octets(node.raw));
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (Asn1.Asn1Exception | GeneralSecurityException | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not an RSA private key (PKCS #1 or unencrypted PKCS #8)");
        }
    }

    static String digestName(String name) {
        String key = name.toUpperCase(Locale.ROOT).replace('_', '-');
        if (!key.startsWith("SHA-")) {
            key = key.replaceFirst("SHA", "SHA-");
        }
        if (!key.equals("SHA-256") && !key.equals("SHA-384") && !key.equals("SHA-512")) {
            throw new IllegalArgumentException("the digest is SHA-256, SHA-384 or SHA-512, not '" + name + "'");
        }
        return key;
    }

    static byte[] hash(String digest, byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance(digest);
            for (byte[] part : parts) {
                md.update(part);
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The signer's certificate. */
    public CertificateInfo certificate() {
        return certificates.get(0);
    }

    /** Every certificate the signature carries, the signer's first. */
    public List<CertificateInfo> certificates() {
        return certificates;
    }

    public String digest() {
        return digest;
    }

    /** The signed attributes, as the SET that is signed (RFC 5652, 5.4). */
    byte[] attributes(byte[] digestValue) {
        CertificateInfo cert = certificate();
        byte[] algorithm = digest.equals("SHA-256") ? new byte[0] : Asn1.sequence(Asn1.oid(DIGESTS.get(digest)[0]));
        byte[] issuerSerial = Asn1.sequence(Asn1.sequence(Asn1.tlv(0xA4, cert.issuerRaw)), cert.serialRaw);
        byte[] essCertId = Asn1.sequence(algorithm, Asn1.octets(hash(digest, cert.der())), issuerSerial);
        return Asn1.setOf(
                Asn1.sequence(Asn1.oid(CONTENT_TYPE), Asn1.setOf(Asn1.oid(DATA))),
                Asn1.sequence(Asn1.oid(MESSAGE_DIGEST), Asn1.setOf(Asn1.octets(digestValue))),
                Asn1.sequence(Asn1.oid(SIGNING_CERTIFICATE_V2),
                        Asn1.setOf(Asn1.sequence(Asn1.sequence(essCertId)))));
    }

    /**
     * The CMS SignedData of a detached signature; with a null {@code signature}, signs the
     * attributes (with one, only builds the message, to learn its size).
     */
    byte[] cms(byte[] digestValue, byte[] signature) {
        byte[] attributes = attributes(digestValue);
        if (signature == null) {
            signature = sign.apply(attributes);
            if (signature == null || signature.length != size) {
                throw new IllegalArgumentException("the signature is " + (signature == null ? 0 : signature.length)
                        + " bytes, not the " + size + " of the key");
            }
        }
        CertificateInfo cert = certificate();
        byte[] digestAlgorithm = Asn1.sequence(Asn1.oid(DIGESTS.get(digest)[0]));
        byte[] signerInfo = Asn1.sequence(
                Asn1.integer(1),
                Asn1.sequence(cert.issuerRaw, cert.serialRaw),
                digestAlgorithm,
                Asn1.tlv(0xA0, Asn1.parse(attributes).content), // [0] IMPLICIT: the SET's content
                Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul()),
                Asn1.octets(signature));
        List<byte[]> ders = new ArrayList<>();
        for (CertificateInfo c : certificates) {
            ders.add(c.der());
        }
        byte[] signedData = Asn1.sequence(
                Asn1.integer(1),
                Asn1.setOf(digestAlgorithm),
                Asn1.sequence(Asn1.oid(DATA)),
                Asn1.tlv(0xA0, Asn1.sortedContent(ders)),
                Asn1.setOf(signerInfo));
        return Asn1.sequence(Asn1.oid(SIGNED_DATA), Asn1.tlv(0xA0, signedData));
    }

    /** The size of the CMS message: it does not depend on the bytes signed. */
    int contentsSize() {
        return cms(new byte[hash(digest).length], new byte[size]).length;
    }

    /** The size of a signature, in bytes: that of the key's modulus. */
    int signatureSize() {
        return size;
    }

}
