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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * What makes a signature: the signer's certificate (first), the certificates of its issuers, and
 * either the private key of the signer's certificate or a function that signs with it. The key is
 * RSA, EC on P-256, P-384 or P-521, ML-DSA (FIPS 204) or SLH-DSA (FIPS 205); the digest is SHA-256,
 * SHA-384 or SHA-512, and for the last two kinds of keys SHAKE128 or SHAKE256 too. Without one (or
 * with null) it is SHA-256, or what the standards name for an ML-DSA or SLH-DSA key. ECDSA signatures
 * made from a key given here use the deterministic nonces of RFC 6979, so signing the same bytes
 * twice gives the same file. An RSA key signs with PKCS #1 v1.5, or with RSA-PSS (RFC 8017, 8.1)
 * after {@link #withPss} or if the certificate says its key is for that only; RSA-PSS takes a
 * random salt, so each signature is different. So are those of ML-DSA and SLH-DSA, which are large:
 * from 2,420 to 4,627 bytes, and from 7,856 to 49,856.
 */
public final class Signer {

    static final String DATA = "1.2.840.113549.1.7.1";
    static final String SIGNED_DATA = "1.2.840.113549.1.7.2";
    static final String CONTENT_TYPE = "1.2.840.113549.1.9.3";
    static final String MESSAGE_DIGEST = "1.2.840.113549.1.9.4";
    static final String SIGNING_CERTIFICATE_V2 = "1.2.840.113549.1.9.16.2.47";
    static final List<String> SIGNING_DIGESTS = List.of("SHA-256", "SHA-384", "SHA-512");
    /** Digest name -> {OID, OID of RSA with that digest}. */
    static final Map<String, String[]> DIGESTS = Map.of(
            "SHA-1", new String[] {"1.3.14.3.2.26", "1.2.840.113549.1.1.5"},
            "SHA-256", new String[] {"2.16.840.1.101.3.4.2.1", "1.2.840.113549.1.1.11"},
            "SHA-384", new String[] {"2.16.840.1.101.3.4.2.2", "1.2.840.113549.1.1.12"},
            "SHA-512", new String[] {"2.16.840.1.101.3.4.2.3", "1.2.840.113549.1.1.13"},
            "SHA3-256", new String[] {"2.16.840.1.101.3.4.2.8", "2.16.840.1.101.3.4.3.14"},
            "SHA3-384", new String[] {"2.16.840.1.101.3.4.2.9", "2.16.840.1.101.3.4.3.15"},
            "SHA3-512", new String[] {"2.16.840.1.101.3.4.2.10", "2.16.840.1.101.3.4.3.16"},
            "SHAKE128", new String[] {"2.16.840.1.101.3.4.2.11", ""},
            "SHAKE256", new String[] {"2.16.840.1.101.3.4.2.12", ""});

    private final List<CertificateInfo> certificates;
    private final String digest;
    private final Function<byte[], byte[]> sign;
    private final Function<byte[], byte[]> signPss; // the same, for RSA-PSS
    private final boolean pss;
    private final int size;

    private Signer(List<CertificateInfo> certificates, String digest, Function<byte[], byte[]> sign) {
        this(certificates, digest, sign, sign, false);
    }

    private Signer(List<CertificateInfo> certificates, String digest, Function<byte[], byte[]> sign,
            Function<byte[], byte[]> signPss, boolean pss) {
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException("no certificate given");
        }
        this.certificates = List.copyOf(certificates);
        this.digest = digestFor(certificates, digest);
        CertificateInfo cert = certificate();
        if (cert.rsaModulus != null) {
            this.size = (cert.rsaModulus.bitLength() + 7) / 8;
            this.sign = sign;
        } else if (cert.ecCurve != null) {
            this.size = Ec.maxSignatureSize(cert.ecCurve); // DER: the longest it can be
            this.sign = data -> {
                byte[] signature = sign.apply(data);
                return signature == null ? null : Ec.normalizeSignature(cert.ecCurve, signature);
            };
        } else if (cert.pq != null) {
            PostQuantum.checkDigest(cert.pq.scheme(), this.digest);
            this.size = cert.pq.scheme().signatureSize();
            this.sign = sign;
        } else {
            throw new IllegalArgumentException(
                    "the certificate's key is not RSA, EC on P-256, P-384 or P-521, ML-DSA or SLH-DSA");
        }
        if (pss && cert.rsaModulus == null) {
            throw new IllegalArgumentException("RSA-PSS needs an RSA key");
        }
        this.signPss = signPss;
        this.pss = pss || cert.pssOnly;
        if (this.pss) {
            if (!Pss.allowed(cert, Pss.of(this.digest))) {
                throw new IllegalArgumentException("the certificate does not let its key sign with " + this.digest);
            }
            if ((cert.rsaModulus.bitLength() + 6) / 8 < 2 * Pss.of(this.digest).salt() + 2) {
                throw new IllegalArgumentException("the RSA key is too short for this digest");
            }
        }
    }

    /**
     * A signer from PEM text: a private key (RSA in PKCS #1, EC in SEC 1, or any in unencrypted
     * PKCS #8) and the certificates, the signer's first. The digest is SHA-256, or what the standards
     * name for an ML-DSA or SLH-DSA key.
     */
    public static Signer fromPem(String key, String certificates) {
        return fromPem(key, certificates, null);
    }

    public static Signer fromPem(String key, String certificates, String digest) {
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
        List<CertificateInfo> certs = parse(certificates);
        if (!certs.isEmpty() && certs.get(0).ecCurve != null) {
            Ec.Key ec;
            try {
                ec = Ec.Key.fromDer(key);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("the private key does not belong to the first certificate ("
                        + e.getMessage() + ")");
            }
            return withEcKey(ec, certs, digest);
        }
        if (!certs.isEmpty() && certs.get(0).pq != null) {
            return withPqKey(key, certs, digest);
        }
        PrivateKey privateKey = rsaKey(key);
        return withKey(privateKey, certs, digest);
    }

    private static Signer withEcKey(Ec.Key key, List<CertificateInfo> certificates, String digest) {
        String name = digestFor(certificates, digest);
        CertificateInfo cert = certificates.get(0);
        if (key.curve != cert.ecCurve || !key.publicPoint().equals(cert.ecPoint)) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate");
        }
        return new Signer(certificates, name, data -> key.sign(name, data));
    }

    private static Signer withPqKey(byte[] der, List<CertificateInfo> certificates, String digest) {
        PostQuantum.PrivateKey key;
        try {
            key = PostQuantum.PrivateKey.fromDer(der);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate ("
                    + e.getMessage() + ")");
        }
        PostQuantum.PublicKey own = certificates.get(0).pq;
        if (key.scheme() != own.scheme() || !Arrays.equals(key.publicKey(), own.data())) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate");
        }
        return new Signer(certificates, digest, key::sign);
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
        String name = digestFor(certificates, digest);
        if (!certificates.isEmpty() && certificates.get(0).pq != null) {
            byte[] der = key.getEncoded();
            if (der != null) {
                return withPqKey(der, certificates, digest);
            }
            String scheme = certificates.get(0).pq.scheme().name();
            return new Signer(certificates, digest, data -> { // in a token, say
                try {
                    java.security.Signature s = java.security.Signature.getInstance(scheme);
                    s.initSign(key);
                    s.update(data);
                    return s.sign();
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException("signing failed: " + e.getMessage(), e);
                }
            });
        }
        if (!certificates.isEmpty() && certificates.get(0).ecCurve != null) {
            if (key instanceof java.security.interfaces.ECPrivateKey ec && ec.getS() != null) {
                Ec.Curve curve = certificates.get(0).ecCurve;
                return withEcKey(new Ec.Key(curve, ec.getS()), certificates, name);
            }
            if (!key.getAlgorithm().equals("EC")) {
                throw new IllegalArgumentException("the private key does not belong to the first certificate");
            }
        } else if (!key.getAlgorithm().equals("RSA") && !key.getAlgorithm().equals("RSASSA-PSS") && !(key instanceof RSAKey)) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate");
        }
        // A key that cannot be read (in a token, say) signs through its provider.
        String algorithm = name.replace("-", "") + (key.getAlgorithm().equals("EC") ? "withECDSA" : "withRSA");
        Function<byte[], byte[]> signPss = data -> {
            try {
                Pss.Parameters p = Pss.of(name);
                java.security.Signature s = java.security.Signature.getInstance("RSASSA-PSS");
                s.setParameter(new java.security.spec.PSSParameterSpec(name, "MGF1",
                        new java.security.spec.MGF1ParameterSpec(name), p.salt(), 1));
                s.initSign(key);
                s.update(data);
                return s.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("signing failed: " + e.getMessage(), e);
            }
        };
        Signer signer = new Signer(certificates, digest, data -> {
            try {
                java.security.Signature s = java.security.Signature.getInstance(algorithm);
                s.initSign(key);
                s.update(data);
                return s.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("signing failed: " + e.getMessage(), e);
            }
        }, signPss, false);
        if (key instanceof RSAKey rsa && !rsa.getModulus().equals(signer.certificate().rsaModulus)) {
            throw new IllegalArgumentException("the private key does not belong to the first certificate");
        }
        return signer;
    }

    /**
     * A signer whose key is elsewhere, such as in a hardware token: {@code sign} gets the bytes to
     * sign and returns their signature with {@code digest} (it hashes them itself): RSA PKCS #1 v1.5
     * for an RSA certificate; for an EC certificate ECDSA, either DER or r and s side by side (as
     * PKCS #11 gives it); for an ML-DSA or SLH-DSA certificate a signature of the bytes themselves
     * ("pure", without a context). The certificates are DER-encoded, the signer's first.
     */
    public static Signer external(List<byte[]> certificates, Function<byte[], byte[]> sign, String digest) {
        return new Signer(parse(certificates), digest, sign);
    }

    /**
     * This signer, making RSA-PSS signatures (RFC 8017, 8.1): MGF1 of the same digest, and a salt as
     * long as the digest. The function of an {@link #external} signer must then sign that way.
     *
     * @throws IllegalArgumentException if the key is not an RSA key, or too short for the digest
     */
    public Signer withPss() {
        return new Signer(certificates, digest, sign, signPss, true);
    }

    /** Whether signatures are RSA-PSS. */
    public boolean pss() {
        return pss;
    }

    private static List<CertificateInfo> parse(List<byte[]> certificates) {
        List<CertificateInfo> out = new ArrayList<>();
        for (byte[] der : certificates) {
            out.add(CertificateInfo.fromDer(der));
        }
        return out;
    }

    static PrivateKey rsaKey(byte[] der) {
        byte[] pkcs8;
        try {
            Asn1.Node node = Asn1.parse(der);
            if (node.child(1).tag == Asn1.SEQUENCE) { // PKCS #8 PrivateKeyInfo (RFC 5208)
                String kind = node.child(1).child(0, Asn1.OID).toOid();
                if (!kind.equals(CertificateInfo.RSA) && !kind.equals(CertificateInfo.RSASSA_PSS)) {
                    throw new IllegalArgumentException(
                            "the private key does not belong to the first certificate (not an RSA key)");
                }
                if (kind.equals(CertificateInfo.RSASSA_PSS)) { // the same key: read it as any other
                    node = Asn1.parse(node.child(2).toOctets());
                }
            }
            if (node.child(1).tag == Asn1.SEQUENCE) {
                pkcs8 = node.raw();
            } else { // PKCS #1 RSAPrivateKey: wrapped as PKCS #8
                node.child(8, Asn1.INTEGER);
                pkcs8 = Asn1.sequence(Asn1.integer(0), Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul()),
                        Asn1.octets(node.raw()));
            }
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (Asn1.Asn1Exception | GeneralSecurityException | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not an RSA private key (PKCS #1 or unencrypted PKCS #8)");
        }
    }

    /** The digest to sign with: what {@code name} says, or if it is null what suits the first certificate's key. */
    private static String digestFor(List<CertificateInfo> certificates, String name) {
        PostQuantum.PublicKey pq = certificates.isEmpty() ? null : certificates.get(0).pq;
        if (name == null) {
            return pq != null ? pq.scheme().digest() : "SHA-256";
        }
        String shake = name.toUpperCase(Locale.ROOT).replace("-", "").replace("_", "");
        return pq != null && (shake.equals("SHAKE128") || shake.equals("SHAKE256")) ? shake : digestName(name);
    }

    static String digestName(String name) {
        String key = name.toUpperCase(Locale.ROOT).replace('_', '-');
        if (!key.startsWith("SHA-")) {
            key = key.replaceFirst("SHA", "SHA-");
        }
        if (!SIGNING_DIGESTS.contains(key)) {
            throw new IllegalArgumentException("the digest is SHA-256, SHA-384 or SHA-512, not '" + name + "'");
        }
        return key;
    }

    static MessageDigest messageDigest(String digest) {
        try {
            return switch (digest) {
                case "SHAKE128" -> Keccak.shake128();
                case "SHAKE256" -> Keccak.shake256();
                default -> MessageDigest.getInstance(digest);
            };
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] hash(String digest, byte[]... parts) {
        MessageDigest md = messageDigest(digest);
        for (byte[] part : parts) {
            md.update(part);
        }
        return md.digest();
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
        return cms(digestValue, signature, null);
    }

    /**
     * The CMS SignedData, as above; with {@code timestamp}, the authority stamps the signature value,
     * and the token becomes an unsigned attribute (RFC 3161, appendix A).
     */
    byte[] cms(byte[] digestValue, byte[] signature, TimestampAuthority timestamp) {
        byte[] attributes = attributes(digestValue);
        CertificateInfo cert = certificate();
        if (signature == null) {
            signature = (pss ? signPss : sign).apply(attributes);
            int length = signature == null ? 0 : signature.length;
            if (cert.ecCurve == null && length != size) {
                throw new IllegalArgumentException("the signature is " + length + " bytes, not the " + size
                        + " of the key");
            }
            if (signature == null || length > size) {
                throw new IllegalArgumentException("the signature is " + length + " bytes, more than the " + size
                        + " allowed");
            }
        }
        byte[] signatureAlgorithm = pss ? Pss.algorithm(digest) : cert.rsaModulus != null
                ? Asn1.sequence(Asn1.oid(CertificateInfo.RSA), Asn1.nul())
                : cert.pq != null ? Asn1.sequence(Asn1.oid(cert.pq.scheme().oid()))
                : Asn1.sequence(Asn1.oid(Ec.ECDSA_WITH.get(digest)));
        byte[] unsigned = new byte[0];
        if (timestamp != null) {
            byte[] token = timestamp.stamp(signature);
            unsigned = Asn1.tlv(0xA1, Asn1.sequence(Asn1.oid(Signatures.SIGNATURE_TIME_STAMP), Asn1.setOf(token)));
        }
        byte[] digestAlgorithm = Asn1.sequence(Asn1.oid(DIGESTS.get(digest)[0]));
        byte[] signerInfo = Asn1.sequence(
                Asn1.integer(1),
                Asn1.sequence(cert.issuerRaw, cert.serialRaw),
                digestAlgorithm,
                Asn1.tlv(0xA0, Asn1.parse(attributes).content()), // [0] IMPLICIT: the SET's content
                signatureAlgorithm,
                Asn1.octets(signature),
                unsigned);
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

    /**
     * The largest size of the CMS message: it does not depend on the bytes signed (an ECDSA
     * signature may be a few bytes shorter, and is padded).
     */
    int contentsSize() {
        return contentsSize(null);
    }

    /** The same, with room for a time stamp token and the attribute around it. */
    int contentsSize(TimestampAuthority timestamp) {
        int base = cms(new byte[hash(digest).length], new byte[size]).length;
        return base + (timestamp != null ? timestamp.size() + 64 : 0);
    }

    /** The largest size of a signature, in bytes: that of the key's modulus for RSA. */
    int signatureSize() {
        return size;
    }

}
