package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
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
    private static final String SUBJECT_KEY_ID = "2.5.29.14";

    private final byte[] der;
    private final String subject;
    private final String issuer;
    private final String commonName;
    private final BigInteger serialNumber;
    final byte[] issuerRaw;
    final byte[] serialRaw;
    final BigInteger rsaModulus; // null if the key is not an RSA key
    final BigInteger rsaExponent;
    final Ec.Curve ecCurve; // null if the key is not an EC key on a supported curve
    final Ec.Point ecPoint;
    final byte[] keyId;

    private CertificateInfo(byte[] der, String subject, String issuer, String commonName, BigInteger serialNumber,
            byte[] issuerRaw, byte[] serialRaw, BigInteger rsaModulus, BigInteger rsaExponent, Ec.Curve ecCurve,
            Ec.Point ecPoint, byte[] keyId) {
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
                    byte[] bits = spki.child(1, Asn1.BIT_STRING).content;
                    if (bits.length == 0 || bits[0] != 0) {
                        throw new Asn1.Asn1Exception("bad public key");
                    }
                    point = Ec.decodePoint(named, java.util.Arrays.copyOfRange(bits, 1, bits.length));
                    curve = named;
                } catch (IllegalArgumentException e) {
                    point = null; // another curve, or a bad point: the certificate is still readable
                }
            }
            if (keyAlgorithm.equals(RSA)) {
                byte[] bits = spki.child(1, Asn1.BIT_STRING).content;
                if (bits.length == 0 || bits[0] != 0) {
                    throw new Asn1.Asn1Exception("bad public key");
                }
                Asn1.Node key = Asn1.parse(java.util.Arrays.copyOfRange(bits, 1, bits.length));
                modulus = key.child(0, Asn1.INTEGER).toBigInteger();
                exponent = key.child(1, Asn1.INTEGER).toBigInteger();
            }
            byte[] keyId = null;
            for (Asn1.Node extra : fields.subList(Math.min(i + 6, fields.size()), fields.size())) {
                if (extra.tag != 0xA3) { // [3] extensions
                    continue;
                }
                for (Asn1.Node extension : extra.child(0, Asn1.SEQUENCE).children()) {
                    if (extension.child(0, Asn1.OID).toOid().equals(SUBJECT_KEY_ID)) {
                        List<Asn1.Node> parts = extension.children();
                        keyId = Asn1.parse(parts.get(parts.size() - 1).toOctets()).toOctets();
                    }
                }
            }
            String[] subjectName = name(subject);
            String[] issuerName = name(issuer);
            return new CertificateInfo(cert.raw, subjectName[0], issuerName[0], subjectName[1],
                    serial.toBigInteger(), issuer.raw, serial.raw, modulus, exponent, curve, point, keyId);
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not an X.509 certificate: " + e.getMessage());
        }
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
    private static String text(Asn1.Node node) {
        Charset codec = switch (node.tag) {
            case 0x0C -> StandardCharsets.UTF_8;
            case 0x13, 0x14, 0x16, 0x1A -> StandardCharsets.ISO_8859_1;
            case 0x1E -> StandardCharsets.UTF_16BE;
            case 0x1C -> Charset.forName("UTF-32BE");
            default -> null;
        };
        return codec == null ? "#" + HexFormat.of().formatHex(node.raw) : new String(node.content, codec);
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
