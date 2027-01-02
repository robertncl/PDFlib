package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** An X.509 certificate (RFC 5280), as far as signatures need it. */
public final class CertificateInfo {

    private static final Map<String, String> NAMES = Map.of("2.5.4.3", "CN", "2.5.4.6", "C", "2.5.4.7", "L",
            "2.5.4.8", "ST", "2.5.4.10", "O", "2.5.4.11", "OU", "2.5.4.5", "SERIALNUMBER",
            "1.2.840.113549.1.9.1", "E");
    static final String RSA = "1.2.840.113549.1.1.1";
    static final String RSASSA_PSS = "1.2.840.113549.1.1.10";
    private static final String SUBJECT_KEY_ID = "2.5.29.14";
    private static final String AUTHORITY_INFO_ACCESS = "1.3.6.1.5.5.7.1.1";
    private static final String CRL_DISTRIBUTION_POINTS = "2.5.29.31";
    private static final String OCSP_METHOD = "1.3.6.1.5.5.7.48.1";
    private static final String CA_ISSUERS_METHOD = "1.3.6.1.5.5.7.48.2";

    private final byte[] der;
    private final String subject;
    private final String issuer;
    private final String commonName;
    private final BigInteger serialNumber;
    final byte[] issuerRaw;
    final byte[] serialRaw;
    boolean pssOnly; // an RSA key for RSA-PSS only (RFC 4055, 1.2)
    boolean pssAny; // and it names no parameters
    Pss.Parameters pss; // those it names; null if they are not supported
    final BigInteger rsaModulus; // null if the key is not an RSA key
    final BigInteger rsaExponent;
    final Ec.Curve ecCurve; // null if the key is not an EC key on a supported curve
    final Ec.Point ecPoint;
    PostQuantum.PublicKey pq; // null if the key is not an ML-DSA or SLH-DSA key
    final byte[] keyId;
    private OffsetDateTime notBefore;
    private OffsetDateTime notAfter;
    final byte[] subjectRaw;
    final byte[] keyBits; // the public key, as its BIT STRING holds it
    private final List<String> ocspUrls;
    private final List<String> crlUrls;
    private final List<String> caIssuersUrls;

    private CertificateInfo(byte[] der, String subject, String issuer, String commonName, BigInteger serialNumber,
            byte[] issuerRaw, byte[] serialRaw, BigInteger rsaModulus, BigInteger rsaExponent, Ec.Curve ecCurve,
            Ec.Point ecPoint, byte[] keyId, byte[] subjectRaw, byte[] keyBits, List<String> ocspUrls,
            List<String> crlUrls, List<String> caIssuersUrls) {
        this.subjectRaw = subjectRaw;
        this.keyBits = keyBits;
        this.ocspUrls = List.copyOf(ocspUrls);
        this.crlUrls = List.copyOf(crlUrls);
        this.caIssuersUrls = List.copyOf(caIssuersUrls);
        this.der = der;
        this.subject = subject;
        this.issuer = issuer;
        this.commonName = commonName;
        this.serialNumber = serialNumber;
        this.issuerRaw = issuerRaw;
        this.serialRaw = serialRaw;
        this.rsaModulus = rsaModulus;
        this.rsaExponent = rsaExponent;
        this.ecCurve = ecCurve;
        this.ecPoint = ecPoint;
        this.keyId = keyId;
    }

    /** Reads a DER-encoded certificate. */
    public static CertificateInfo fromDer(byte[] der) {
        try {
            Asn1.Node cert = Asn1.parse(der);
            Asn1.Node tbs = cert.child(0, Asn1.SEQUENCE);
            List<Asn1.Node> fields = tbs.children();
            int i = !fields.isEmpty() && fields.get(0).tag == 0xA0 ? 1 : 0; // [0] version, absent in version 1
            Asn1.Node serial = tbs.child(i, Asn1.INTEGER);
            Asn1.Node issuer = tbs.child(i + 2, Asn1.SEQUENCE);
            List<Asn1.Node> validity = tbs.child(i + 3, Asn1.SEQUENCE).children();
            Asn1.Node subject = tbs.child(i + 4, Asn1.SEQUENCE);
            Asn1.Node spki = tbs.child(i + 5, Asn1.SEQUENCE);
            BigInteger modulus = null;
            BigInteger exponent = null;
            Ec.Curve curve = null;
            Ec.Point point = null;
            String keyAlgorithm = spki.child(0, Asn1.SEQUENCE).child(0, Asn1.OID).toOid();
            if (keyAlgorithm.equals(Ec.EC_PUBLIC_KEY)) {
                try {
                    Ec.Curve named = Ec.curveOf(spki.child(0, Asn1.SEQUENCE).child(1));
                    byte[] bits = spki.child(1, Asn1.BIT_STRING).content();
                    if (bits.length == 0 || bits[0] != 0) {
                        throw new Asn1.Asn1Exception("bad public key");
                    }
                    point = Ec.decodePoint(named, java.util.Arrays.copyOfRange(bits, 1, bits.length));
                    curve = named;
                } catch (IllegalArgumentException e) {
                    point = null; // another curve, or a bad point: the certificate is still readable
                }
            }
            if (keyAlgorithm.equals(RSA) || keyAlgorithm.equals(RSASSA_PSS)) {
                byte[] bits = spki.child(1, Asn1.BIT_STRING).content();
                if (bits.length == 0 || bits[0] != 0) {
                    throw new Asn1.Asn1Exception("bad public key");
                }
                Asn1.Node key = Asn1.parse(java.util.Arrays.copyOfRange(bits, 1, bits.length));
                modulus = key.child(0, Asn1.INTEGER).toBigInteger();
                exponent = key.child(1, Asn1.INTEGER).toBigInteger();
            }
            byte[] keyId = null;
            List<String> ocsp = new ArrayList<>();
            List<String> crls = new ArrayList<>();
            List<String> issuers = new ArrayList<>();
            for (Asn1.Node extra : fields.subList(Math.min(i + 6, fields.size()), fields.size())) {
                if (extra.tag != 0xA3) { // [3] extensions
                    continue;
                }
                for (Asn1.Node extension : extra.child(0, Asn1.SEQUENCE).children()) {
                    String kind = extension.child(0, Asn1.OID).toOid();
                    List<Asn1.Node> parts = extension.children();
                    Asn1.Node value = parts.get(parts.size() - 1);
                    switch (kind) {
                        case SUBJECT_KEY_ID -> keyId = Asn1.parse(value.toOctets()).toOctets();
                        case AUTHORITY_INFO_ACCESS -> {
                            for (Asn1.Node access : Asn1.parse(value.toOctets()).children()) {
                                String method = access.child(0, Asn1.OID).toOid();
                                List<String> target = method.equals(OCSP_METHOD) ? ocsp
                                        : method.equals(CA_ISSUERS_METHOD) ? issuers : new ArrayList<>();
                                uris(access.child(1), target);
                            }
                        }
                        case CRL_DISTRIBUTION_POINTS -> uris(Asn1.parse(value.toOctets()), crls);
                        default -> { }
                    }
                }
            }
            byte[] keyBits = spki.child(1, Asn1.BIT_STRING).content();
            keyBits = java.util.Arrays.copyOfRange(keyBits, Math.min(1, keyBits.length), keyBits.length);
            String[] subjectName = name(subject);
            String[] issuerName = name(issuer);
            CertificateInfo info = new CertificateInfo(cert.raw(), subjectName[0], issuerName[0], subjectName[1],
                    serial.toBigInteger(), issuer.raw(), serial.raw(), modulus, exponent, curve, point, keyId,
                    subject.raw(), keyBits, ocsp, crls, issuers);
            info.pq = PostQuantum.PublicKey.of(spki);
            info.notBefore = Signatures.certificateTime(validity.get(0));
            info.notAfter = Signatures.certificateTime(validity.get(1));
            if (keyAlgorithm.equals(RSASSA_PSS)) {
                List<Asn1.Node> given = spki.child(0, Asn1.SEQUENCE).children();
                info.pssOnly = true;
                info.pssAny = given.size() == 1;
                info.pss = info.pssAny ? null : Pss.parameters(given.get(1));
            }
            return info;
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not an X.509 certificate: " + e.getMessage());
        }
    }

    /** The URIs (GeneralName uniformResourceIdentifier, [6]) anywhere in {@code node}. */
    static void uris(Asn1.Node node, List<String> out) {
        if (node.tag == 0x86) {
            out.add(new String(node.content(), StandardCharsets.ISO_8859_1));
        } else if ((node.tag & 0x20) != 0) {
            for (Asn1.Node child : node.children()) {
                uris(child, out);
            }
        }
    }

    /**
     * Where to ask whether the certificate is revoked (OCSP, RFC 6960), from its authority
     * information access extension (RFC 5280, 4.2.2.1).
     */
    public List<String> ocspUrls() {
        return ocspUrls;
    }

    /** Where its issuer's certificate revocation lists are (RFC 5280, 4.2.1.13). */
    public List<String> crlUrls() {
        return crlUrls;
    }

    /** Where its issuer's certificate is (RFC 5280, 4.2.2.1). */
    public List<String> caIssuersUrls() {
        return caIssuersUrls;
    }

    /**
     * Whether {@code issuer}'s subject is this certificate's issuer (by name only: the signature
     * on this certificate is not checked).
     */
    public boolean isIssuedBy(CertificateInfo issuer) {
        return java.util.Arrays.equals(issuer.subjectRaw, issuerRaw);
    }

    /** {@link #ocspRequest(CertificateInfo, String)} with SHA-1, which every responder knows. */
    public byte[] ocspRequest(CertificateInfo issuer) {
        return ocspRequest(issuer, "SHA-1");
    }

    /**
     * An OCSP request (RFC 6960, 4.1.1) asking whether this certificate is revoked, for its
     * {@code issuer}'s responder at one of {@link #ocspUrls()}. It has no nonce, so it is the
     * same each time. {@code digest} identifies the certificate (CertID): SHA-1, SHA-256,
     * SHA-384 or SHA-512.
     */
    public byte[] ocspRequest(CertificateInfo issuer, String digest) {
        String key = digest.toUpperCase(java.util.Locale.ROOT).replace('_', '-');
        if (!key.startsWith("SHA-")) {
            key = key.replaceFirst("SHA", "SHA-");
        }
        if (!key.equals("SHA-1") && !Signer.SIGNING_DIGESTS.contains(key)) {
            throw new IllegalArgumentException("the digest is SHA-1, SHA-256, SHA-384 or SHA-512, not '" + digest
                    + "'");
        }
        if (!isIssuedBy(issuer)) {
            throw new IllegalArgumentException("'" + issuer.subject + "' did not issue this certificate (its issuer is '"
                    + this.issuer + "')");
        }
        byte[] certId = Asn1.sequence(Asn1.sequence(Asn1.oid(Signer.DIGESTS.get(key)[0]), Asn1.nul()),
                Asn1.octets(Signer.hash(key, issuerRaw)), Asn1.octets(Signer.hash(key, issuer.keyBits)), serialRaw);
        return Asn1.sequence(Asn1.sequence(Asn1.sequence(Asn1.sequence(certId))));
    }

    /** The certificate's DER encoding. */
    public byte[] getEncoded() {
        return der.clone();
    }

    byte[] der() {
        return der;
    }

    /** The subject's distinguished name, as RFC 4514 writes it: {@code CN=Ann Example, O=Example}. */
    public String subject() {
        return subject;
    }

    /** The issuer's distinguished name, the same way. */
    public String issuer() {
        return issuer;
    }

    /** The subject's common name (CN), or "" if it has none. */
    public String commonName() {
        return commonName;
    }

    public BigInteger serialNumber() {
        return serialNumber;
    }

    /** The time from which it is in force, in UTC; null if it does not say so readably. */
    public OffsetDateTime notBefore() {
        return notBefore;
    }

    /** The time until which it is in force, in UTC; null if it does not say so readably. */
    public OffsetDateTime notAfter() {
        return notAfter;
    }

    @Override
    public String toString() {
        return "CertificateInfo[subject=" + subject + ", issuer=" + issuer + ", serialNumber=" + serialNumber + "]";
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CertificateInfo c && java.util.Arrays.equals(der, c.der);
    }

    @Override
    public int hashCode() {
        return java.util.Arrays.hashCode(der);
    }

    /** The text of a directory string (X.520). */
    static String text(Asn1.Node node) {
        return switch (node.tag) {
            case 0x0C -> PdfString.utf8(node.content(), 0);
            case 0x13, 0x14, 0x16, 0x1A -> new String(node.content(), StandardCharsets.ISO_8859_1);
            case 0x1E -> PdfString.utf16(node.content(), 0);
            case 0x1C -> new String(node.content(), Charset.forName("UTF-32BE"));
            default -> "#" + HexFormat.of().formatHex(node.raw());
        };
    }

    /** A name's attribute value, escaped as RFC 4514 asks. */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (",+\"\\<>;".indexOf(c) >= 0) {
                out.append('\\');
            }
            out.append(c);
        }
        String s = out.toString();
        if (s.startsWith("#") || s.startsWith(" ")) {
            s = "\\" + s;
        }
        if (s.endsWith(" ") && s.length() > 1) {
            s = s.substring(0, s.length() - 1) + "\\ ";
        }
        return s;
    }

    /** A distinguished name as text (RFC 4514: last part first), and its common name. */
    private static String[] name(Asn1.Node node) {
        List<String> parts = new ArrayList<>();
        String common = "";
        for (Asn1.Node rdn : node.children()) {
            List<String> values = new ArrayList<>();
            for (Asn1.Node attribute : rdn.children()) {
                String kind = attribute.child(0, Asn1.OID).toOid();
                String value = text(attribute.child(1));
                if (kind.equals("2.5.4.3") && common.isEmpty()) {
                    common = value;
                }
                values.add(NAMES.getOrDefault(kind, kind) + "=" + escape(value));
            }
            parts.add(String.join("+", values));
        }
        Collections.reverse(parts);
        return new String[] {String.join(", ", parts), common};
    }
}
