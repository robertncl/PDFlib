package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Digital signatures (ISO 32000-1, 12.8; PAdES, ETSI EN 319 142-1): reading and checking them, and
 * the parts of writing them that do not depend on the editor.
 *
 * <p>A signature covers every byte of the file except its own value: the signature dictionary's
 * ByteRange lists the two parts that are signed, around the Contents hexadecimal string that holds
 * the signature, a CMS SignedData message (RFC 5652). Signatures written here are {@code
 * ETSI.CAdES.detached} (PAdES baseline B-B): RSA PKCS #1 v1.5 (RFC 8017), or ECDSA on P-256, P-384
 * or P-521 with deterministic nonces (RFC 6979), over signed attributes holding the content type, the message digest and the signing certificate (RFC 5035).
 */
final class Signatures {

    private static final int MAX_RSA_BITS = 16384;
    private static final long PLACEHOLDER = 9_999_999_999L; // wide enough for any offset of a file written here

    private Signatures() {
    }

    // -- dates --------------------------------------------------------------------------

    /** A date as PDF writes it (7.9.4): {@code D:YYYYMMDDHHmmSS+HH'mm'}. */
    static String pdfDate(OffsetDateTime time) {
        int minutes = time.getOffset().getTotalSeconds() / 60;
        char sign = minutes < 0 ? '-' : '+';
        minutes = Math.abs(minutes);
        return String.format("D:%04d%02d%02d%02d%02d%02d%c%02d'%02d'", time.getYear(), time.getMonthValue(),
                time.getDayOfMonth(), time.getHour(), time.getMinute(), time.getSecond(), sign, minutes / 60,
                minutes % 60);
    }

    /**
     * A PDF date (7.9.4) as a time; null if it cannot be read. Missing parts take their defaults,
     * and a missing time zone means UTC.
     */
    static OffsetDateTime parsePdfDate(String text) {
        if (text.startsWith("D:")) {
            text = text.substring(2);
        }
        StringBuilder digits = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c < '0' || c > '9' || digits.length() == 14) {
                break;
            }
            digits.append(c);
        }
        if (digits.length() < 4 || digits.length() % 2 != 0) {
            return null;
        }
        int[] parts = {0, 1, 1, 0, 0, 0};
        parts[0] = Integer.parseInt(digits.substring(0, 4));
        if (parts[0] == 0) {
            return null; // there is no year 0
        }
        for (int i = 4, p = 1; i < digits.length(); i += 2, p++) {
            parts[p] = Integer.parseInt(digits.substring(i, i + 2));
        }
        String rest = text.substring(digits.length());
        ZoneOffset zone = ZoneOffset.UTC;
        if (rest.startsWith("+") || rest.startsWith("-")) {
            StringBuilder numbers = new StringBuilder();
            for (char c : rest.substring(1).toCharArray()) {
                if (c >= '0' && c <= '9') {
                    numbers.append(c);
                }
            }
            if (numbers.length() >= 2) {
                int hours = Integer.parseInt(numbers.substring(0, 2));
                int mins = numbers.length() >= 4 ? Integer.parseInt(numbers.substring(2, 4)) : 0;
                if (mins > 59 || hours * 60 + mins > 14 * 60) {
                    return null; // no time zone is further from UTC than 14 hours
                }
                int seconds = (hours * 60 + mins) * 60;
                zone = ZoneOffset.ofTotalSeconds(rest.charAt(0) == '-' ? -seconds : seconds);
            }
        }
        try {
            return OffsetDateTime.of(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5], 0, zone);
        } catch (DateTimeException e) {
            return null;
        }
    }

    // -- RSA ------------------------------------------------------------------------------

    private static byte[] digestInfo(String digest, byte[] value, boolean withNull) {
        byte[] algorithm = Asn1.concat(Asn1.oid(Signer.DIGESTS.get(digest)[0]), withNull ? Asn1.nul() : new byte[0]);
        return Asn1.sequence(Asn1.tlv(Asn1.SEQUENCE, algorithm), Asn1.octets(value));
    }

    /** EMSA-PKCS1-v1_5 (RFC 8017, 9.2): the encoded message that is signed. */
    private static byte[] pkcs1(byte[] digestInfo, int size) {
        if (size < digestInfo.length + 11) {
            return null;
        }
        byte[] em = new byte[size];
        em[1] = 1;
        Arrays.fill(em, 2, size - digestInfo.length - 1, (byte) 0xFF);
        System.arraycopy(digestInfo, 0, em, size - digestInfo.length, digestInfo.length);
        return em;
    }

    private static boolean rsaVerify(BigInteger n, BigInteger e, String digest, byte[] message, byte[] signature) {
        int size = (n.bitLength() + 7) / 8;
        if (n.bitLength() > MAX_RSA_BITS || e.bitLength() > MAX_RSA_BITS || e.compareTo(BigInteger.valueOf(3)) < 0
                || signature.length != size) {
            return false;
        }
        BigInteger s = new BigInteger(1, signature);
        if (s.compareTo(n) >= 0) {
            return false;
        }
        byte[] m = s.modPow(e, n).toByteArray();
        byte[] em = new byte[size];
        int copy = Math.min(m.length, size);
        System.arraycopy(m, m.length - copy, em, size - copy, copy);
        byte[] value = Signer.hash(digest, message);
        for (boolean withNull : new boolean[] {true, false}) {
            byte[] expected = pkcs1(digestInfo(digest, value, withNull), size);
            if (expected != null && Arrays.equals(em, expected)) {
                return true;
            }
        }
        return false;
    }

    // -- reading and verifying -----------------------------------------------------------

    static List<SignatureInfo> read(PdfReader reader) {
        List<SignatureInfo> out = new ArrayList<>();
        for (Forms.Node node : Forms.fieldNodes(reader)) {
            if (!new PdfName("Sig").equals(node.inherited.get("FT"))) {
                continue;
            }
            if (node.inherited.get("V") instanceof PdfDictionary value) {
                out.add(check(reader, node.name, value));
            }
        }
        return out;
    }

    private static String optionalText(PdfReader reader, PdfDictionary d, String key) {
        return reader.resolve(d.get(key)) instanceof PdfString s ? s.toText() : null;
    }

    static String digestByOid(String oid) {
        for (Map.Entry<String, String[]> entry : Signer.DIGESTS.entrySet()) {
            if (entry.getValue()[0].equals(oid)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static boolean isHex(byte b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    private static boolean blank(byte b) {
        return b == '\r' || b == '\n' || b == '\t' || b == ' ' || b == 0 || b == 0x0C;
    }

    /** What is known of a signature while it is checked. */
    private static final class Result {
        final String name;
        final String reason;
        final String location;
        final String contactInfo;
        final String subFilter;
        final List<Long> byteRange;
        final OffsetDateTime signingTime;
        String signer = "";
        List<CertificateInfo> certificates = List.of();
        CertificateInfo cert;
        long signedLength;
        boolean covers;
        TimestampInfo timestamp;
        OffsetDateTime time; // the time stamp's, for a document time stamp

        Result(String name, String reason, String location, String contactInfo, String subFilter,
                List<Long> byteRange, OffsetDateTime signingTime) {
            this.name = name;
            this.reason = reason;
            this.location = location;
            this.contactInfo = contactInfo;
            this.subFilter = subFilter;
            this.byteRange = byteRange;
            this.signingTime = signingTime;
        }

        Certification certification;

        SignatureInfo done(String problem, boolean intact, boolean valid) {
            return new SignatureInfo(name, signer, time != null ? time : signingTime, reason, location, contactInfo,
                    subFilter, byteRange, signedLength, covers, intact, valid, problem, certificates, cert, timestamp,
                    certification);
        }
    }

    /** The document's certification signature, and what it lets others change. */
    record Certified(Certification allowed, PdfDictionary signature) {
    }

    /**
     * The certification signature the catalog's Perms name (12.8.4), or null. A value that means
     * nothing is taken as the strictest.
     */
    static Certified certification(PdfReader reader) {
        if (!(reader.resolve(reader.getCatalog().get("Perms")) instanceof PdfDictionary perms)
                || !(reader.resolve(perms.get("DocMDP")) instanceof PdfDictionary signature)
                || !(reader.resolve(signature.get("Reference")) instanceof PdfArray references)) {
            return null;
        }
        for (PdfObject item : references) {
            if (!(reader.resolve(item) instanceof PdfDictionary reference)
                    || !new PdfName("DocMDP").equals(reader.resolve(reference.get("TransformMethod")))) {
                continue;
            }
            PdfObject p = reader.resolve(reference.get("TransformParams")) instanceof PdfDictionary parameters
                    ? reader.resolve(parameters.get("P")) : PdfNull.INSTANCE;
            Certification allowed = Certification.NO_CHANGES;
            if (p == PdfNull.INSTANCE || p instanceof PdfInteger two && two.getValue() == 2) {
                allowed = Certification.FORM_FILLING; // the default
            } else if (p instanceof PdfInteger three && three.getValue() == 3) {
                allowed = Certification.ANNOTATIONS;
            }
            return new Certified(allowed, signature);
        }
        return null;
    }

    private static SignatureInfo check(PdfReader reader, String name, PdfDictionary d) {
        byte[] data = reader.rawData();
        String sub = reader.resolve(d.get("SubFilter")) instanceof PdfName n ? n.getValue() : "";
        String timeText = optionalText(reader, d, "M");
        List<Long> ranges = new ArrayList<>();
        int count = 0;
        if (reader.resolve(d.get("ByteRange")) instanceof PdfArray array) {
            for (PdfObject item : array) {
                count++;
                if (reader.resolve(item) instanceof PdfInteger i) {
                    ranges.add(i.getValue());
                }
            }
        }
        Result r = new Result(name, optionalText(reader, d, "Reason"), optionalText(reader, d, "Location"),
                optionalText(reader, d, "ContactInfo"), sub, List.copyOf(ranges),
                timeText != null && !timeText.isEmpty() ? parsePdfDate(timeText) : null);
        Certified certified = certification(reader);
        if (certified != null && reader.resolve(d.get("Contents")) instanceof PdfString own
                && reader.resolve(certified.signature().get("Contents")) instanceof PdfString named
                && Arrays.equals(own.getValue(), named.getValue())) {
            r.certification = certified.allowed();
        }
        if (ranges.size() != 4 || count != 4 || ranges.get(0) != 0 || ranges.stream().anyMatch(v -> v < 0)) {
            return r.done("the byte range is not two parts that start at the beginning of the file", false, false);
        }
        long holeStart = ranges.get(0) + ranges.get(1);
        long holeEnd = ranges.get(2);
        long end = ranges.get(2) + ranges.get(3);
        if (!(holeStart < holeEnd && holeEnd <= end && end <= data.length)) {
            return r.done("the byte range is outside the file", false, false);
        }
        byte[] hole = Arrays.copyOfRange(data, (int) holeStart, (int) holeEnd);
        boolean hexOnly = hole.length >= 2 && hole[0] == '<' && hole[hole.length - 1] == '>' && hole.length % 2 == 0;
        for (int i = 1; hexOnly && i < hole.length - 1; i++) {
            hexOnly = isHex(hole[i]);
        }
        if (!hexOnly || !(reader.resolve(d.get("Contents")) instanceof PdfString contents)
                || !Arrays.equals(HexFormat.of().parseHex(new String(hole, 1, hole.length - 2,
                        StandardCharsets.US_ASCII)), contents.getValue())) {
            return r.done("the bytes left out of the byte range are not the signature's Contents", false, false);
        }
        boolean covers = true;
        for (long i = end; i < data.length; i++) {
            covers &= blank(data[(int) i]);
        }
        r.covers = covers;
        r.signedLength = end;
        ByteArrayOutputStream signedBytes = new ByteArrayOutputStream();
        signedBytes.write(data, 0, (int) holeStart);
        signedBytes.write(data, (int) holeEnd, (int) (end - holeEnd));
        byte[] signed = signedBytes.toByteArray();
        if (sub.equals("ETSI.RFC3161")) { // a document time stamp (ISO 32000-2, 12.8.5)
            TimestampInfo stamp = checkToken(contents.getValue(), signed);
            r.signer = stamp.authority();
            r.certificates = stamp.certificates();
            r.cert = stamp.certificate();
            r.timestamp = stamp;
            r.time = stamp.time();
            return r.done(stamp.problem(), stamp.intact(), stamp.valid());
        }
        if (!sub.equals("adbe.pkcs7.detached") && !sub.equals("ETSI.CAdES.detached")) {
            return r.done("signatures of the kind " + (sub.isEmpty() ? "(none)" : sub) + " are not supported",
                    false, false);
        }
        SignedData sd;
        try {
            sd = new SignedData(contents.getValue());
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return r.done("the signature cannot be read: " + e.getMessage(), false, false);
        }
        r.signer = sd.cert != null ? sd.cert.commonName() : "";
        r.certificates = sd.certificates;
        r.cert = sd.cert;
        if (sd.timestampToken != null) {
            r.timestamp = checkToken(sd.timestampToken, sd.signature);
        }
        Verdict v = sd.verify(signed);
        return r.done(v.problem, v.intact, v.valid);
    }

    /** Whether the content is what was signed, whether the signature matches, and why not. */
    record Verdict(boolean intact, boolean valid, String problem) {
    }

    /** A CMS SignedData message (RFC 5652, 5) and its first signer, read. */
    static final class SignedData {
        final String contentType;
        final byte[] content; // the encapsulated content, or null
        final List<CertificateInfo> certificates;
        final CertificateInfo cert;
        final String digest;
        final Asn1.Node attributes;
        final String algorithm;
        private final Pss.Parameters pss; // null if the algorithm is another, or these are not supported
        final byte[] signature;
        final byte[] timestampToken;

        SignedData(byte[] der) {
            Asn1.Node cms = Asn1.parse(der);
            if (cms.tag != Asn1.SEQUENCE || !cms.child(0, Asn1.OID).toOid().equals(Signer.SIGNED_DATA)) {
                throw new Asn1.Asn1Exception("not CMS signed data");
            }
            Asn1.Node signedData = cms.child(1, 0xA0).child(0, Asn1.SEQUENCE);
            List<Asn1.Node> parts = signedData.children();
            Asn1.Node contentInfo = parts.get(2);
            contentType = contentInfo.child(0, Asn1.OID).toOid();
            content = contentInfo.children().size() > 1
                    ? contentInfo.child(1, 0xA0).child(0, Asn1.OCTET_STRING).content : null;
            List<CertificateInfo> found = new ArrayList<>();
            for (Asn1.Node part : parts.subList(Math.min(3, parts.size()), parts.size())) {
                if (part.tag == 0xA0) { // [0] certificates
                    for (Asn1.Node item : part.children()) {
                        if (item.tag == Asn1.SEQUENCE) {
                            try {
                                found.add(CertificateInfo.fromDer(item.raw));
                            } catch (IllegalArgumentException e) {
                                // another kind of certificate, or a damaged one
                            }
                        }
                    }
                }
            }
            certificates = List.copyOf(found);
            Asn1.Node infos = parts.get(parts.size() - 1);
            if (infos.tag != Asn1.SET || infos.children().isEmpty()) {
                throw new Asn1.Asn1Exception("no signer");
            }
            List<Asn1.Node> fields = infos.child(0, Asn1.SEQUENCE).children();
            Asn1.Node sid = fields.get(1);
            if (fields.get(2).tag != Asn1.SEQUENCE) {
                throw new Asn1.Asn1Exception("bad digest algorithm");
            }
            CertificateInfo match = null;
            for (CertificateInfo candidate : certificates) {
                if (sid.tag == Asn1.SEQUENCE) {
                    if (Arrays.equals(candidate.issuerRaw, sid.child(0).raw)
                            && candidate.serialNumber().equals(sid.child(1, Asn1.INTEGER).toBigInteger())) {
                        match = candidate;
                        break;
                    }
                } else if (sid.tag == 0x80 && candidate.keyId != null && Arrays.equals(candidate.keyId, sid.content)) {
                    match = candidate; // [0] subjectKeyIdentifier
                    break;
                }
            }
            cert = match;
            digest = digestByOid(fields.get(2).child(0, Asn1.OID).toOid());
            int i = 3;
            Asn1.Node signed = null;
            if (fields.get(i).tag == 0xA0) {
                signed = fields.get(i);
                i++;
            }
            attributes = signed;
            algorithm = fields.get(i).child(0, Asn1.OID).toOid();
            List<Asn1.Node> given = fields.get(i).children();
            pss = algorithm.equals(CertificateInfo.RSASSA_PSS) && given.size() > 1 ? Pss.parameters(given.get(1)) : null;
            signature = fields.get(i + 1).toOctets();
            byte[] token = null;
            for (Asn1.Node extra : fields.subList(i + 2, fields.size())) {
                if (extra.tag == 0xA1) { // [1] unsigned attributes
                    for (Asn1.Node attribute : extra.children()) {
                        if (attribute.child(0, Asn1.OID).toOid().equals(SIGNATURE_TIME_STAMP)) {
                            token = attribute.child(1, Asn1.SET).child(0).raw;
                        }
                    }
                }
            }
            timestampToken = token;
        }

        /**
         * False if the signed attributes name another signing certificate than {@code cert} (RFC
         * 5035, 5.4). They are signed, and the certificates are not.
         */
        private boolean namesCertificate() {
            try {
                for (Asn1.Node attribute : attributes != null ? attributes.children() : List.<Asn1.Node>of()) {
                    String kind = attribute.child(0, Asn1.OID).toOid();
                    boolean first = kind.equals("1.2.840.113549.1.9.16.2.12"); // of RFC 2634, always SHA-1
                    if (!first && !kind.equals(Signer.SIGNING_CERTIFICATE_V2)) {
                        continue;
                    }
                    Asn1.Node id = attribute.child(1, Asn1.SET).child(0).child(0).child(0); // the first ESSCertID
                    String named = first ? "SHA-1" : "SHA-256";
                    int at = 0;
                    if (id.child(0).tag == Asn1.SEQUENCE) {
                        named = digestByOid(id.child(0).child(0, Asn1.OID).toOid());
                        at = 1;
                    }
                    if (named != null && !Arrays.equals(id.child(at).toOctets(), Signer.hash(named, cert.der()))) {
                        return false;
                    }
                }
            } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
                // not readable: it names none
            }
            return true;
        }

        Verdict verify(byte[] signed) {
            if (digest == null) {
                return new Verdict(false, false, "the digest algorithm is not supported");
            }
            String ecdsaDigest = null;
            for (Map.Entry<String, String> entry : Ec.ECDSA_WITH.entrySet()) {
                if (entry.getValue().equals(algorithm)) {
                    ecdsaDigest = entry.getKey();
                }
            }
            if (algorithm.equals(Ec.EC_PUBLIC_KEY)) {
                ecdsaDigest = digest;
            }
            if (algorithm.equals(CertificateInfo.RSASSA_PSS)) {
                if (pss == null || !pss.digest().equals(digest)) { // the same digest (RFC 4056, 3)
                    return new Verdict(false, false, "the RSA-PSS parameters are not supported");
                }
            } else if (!algorithm.equals(CertificateInfo.RSA) && !algorithm.equals(Signer.DIGESTS.get(digest)[1])
                    && ecdsaDigest == null) {
                return new Verdict(false, false, "the signature algorithm " + algorithm + " is not supported");
            }
            byte[] actual = Signer.hash(digest, signed);
            Boolean intact;
            byte[] message;
            if (attributes != null) {
                byte[] found = null;
                try {
                    for (Asn1.Node attribute : attributes.children()) {
                        if (attribute.child(0, Asn1.OID).toOid().equals(Signer.MESSAGE_DIGEST)) {
                            found = attribute.child(1, Asn1.SET).child(0).toOctets();
                        }
                    }
                } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
                    // no readable digest: not intact
                }
                intact = found != null && Arrays.equals(found, actual);
                message = attributes.raw.clone();
                message[0] = Asn1.SET; // the attributes are signed as a SET (RFC 5652, 5.4)
            } else {
                intact = null; // only the signature itself can tell
                message = signed;
            }
            if (cert == null) {
                return new Verdict(Boolean.TRUE.equals(intact), false, "the signer's certificate is not in the signature");
            }
            if (!namesCertificate()) {
                return new Verdict(Boolean.TRUE.equals(intact), false,
                        "the signature names another certificate as its signer's");
            }
            boolean verified;
            if (ecdsaDigest != null) {
                if (cert.ecCurve == null) {
                    return new Verdict(Boolean.TRUE.equals(intact), false,
                            "the signer's key is not an EC key on P-256, P-384 or P-521");
                }
                verified = Ec.verify(cert.ecCurve, cert.ecPoint, ecdsaDigest, message, signature);
            } else if (cert.rsaModulus == null) {
                return new Verdict(Boolean.TRUE.equals(intact), false, "the signer's key is not an RSA key");
            } else if (pss != null) {
                verified = Pss.allowed(cert, pss)
                        && Pss.verify(cert.rsaModulus, cert.rsaExponent, pss, message, signature);
            } else if (cert.pssOnly) {
                verified = false;
            } else {
                verified = rsaVerify(cert.rsaModulus, cert.rsaExponent, digest, message, signature);
            }
            if (intact == null) {
                intact = verified;
            }
            if (!intact) {
                return new Verdict(false, false, "the document was changed after it was signed");
            }
            if (!verified) {
                return new Verdict(true, false, "the signature does not match the signer's certificate");
            }
            return new Verdict(true, true, null);
        }
    }

    // -- time stamps -------------------------------------------------------------------------

    static final String SIGNATURE_TIME_STAMP = "1.2.840.113549.1.9.16.2.14"; // id-aa-signatureTimeStampToken
    static final String TST_INFO = "1.2.840.113549.1.9.16.1.4"; // id-ct-TSTInfo
    private static final java.util.regex.Pattern GENERALIZED_TIME = java.util.regex.Pattern.compile(
            "(\\d{4})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(?:[.,](\\d{1,9}))?Z");

    /** A GeneralizedTime in UTC, as RFC 3161 writes it: YYYYMMDDHHMMSS[.f...]Z. */
    private static OffsetDateTime generalizedTime(Asn1.Node node) {
        java.util.regex.Matcher m = GENERALIZED_TIME.matcher(new String(node.content, StandardCharsets.ISO_8859_1));
        if (node.tag != 0x18 || !m.matches()) {
            throw new Asn1.Asn1Exception("bad time");
        }
        String fraction = m.group(7) == null ? "0" : m.group(7);
        int micro = Integer.parseInt((fraction + "000000").substring(0, 6));
        try {
            return OffsetDateTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)),
                    Integer.parseInt(m.group(6)), micro * 1000, ZoneOffset.UTC);
        } catch (DateTimeException e) {
            throw new Asn1.Asn1Exception("bad time");
        }
    }

    /** Checks the time stamp token {@code token} (RFC 3161, 2.4.2) of {@code data}. */
    static TimestampInfo checkToken(byte[] token, byte[] data) {
        SignedData sd;
        String policy;
        String digest;
        byte[] hashed;
        java.math.BigInteger serial;
        OffsetDateTime time;
        try {
            sd = new SignedData(token);
            if (!sd.contentType.equals(TST_INFO) || sd.content == null) {
                throw new Asn1.Asn1Exception("not a time stamp token");
            }
            Asn1.Node info = Asn1.parse(sd.content);
            policy = info.child(1, Asn1.OID).toOid();
            Asn1.Node imprint = info.child(2, Asn1.SEQUENCE);
            digest = digestByOid(imprint.child(0, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
            hashed = imprint.child(1, Asn1.OCTET_STRING).content;
            serial = info.child(3, Asn1.INTEGER).toBigInteger();
            time = generalizedTime(info.child(4));
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return new TimestampInfo(null, "", "", java.math.BigInteger.ZERO, null, false, false,
                    "the time stamp token cannot be read: " + e.getMessage(), List.of(), null);
        }
        CertificateInfo cert = sd.cert;
        String authority = cert == null ? "" : cert.commonName().isEmpty() ? cert.subject() : cert.commonName();
        if (digest == null) {
            return new TimestampInfo(time, authority, policy, serial, null, false, false,
                    "the time stamp's digest algorithm is not supported", sd.certificates, cert);
        }
        if (!Arrays.equals(Signer.hash(digest, data), hashed)) {
            return new TimestampInfo(time, authority, policy, serial, digest, false, false,
                    "the time stamp is for other data", sd.certificates, cert);
        }
        Verdict v = sd.verify(sd.content);
        if (!v.valid) {
            return new TimestampInfo(time, authority, policy, serial, digest, true, false,
                    "the time stamp token is not valid: " + v.problem, sd.certificates, cert);
        }
        return new TimestampInfo(time, authority, policy, serial, digest, true, true, null, sd.certificates, cert);
    }

    // -- writing ---------------------------------------------------------------------------

    /**
     * The signature dictionary (12.8.1, Table 252), with room for the byte range and the
     * signature, which are filled in when the file is written.
     */
    static PdfDictionary signatureDictionary(Signer signer, OffsetDateTime time, String reason, String location,
            String contactInfo, TimestampAuthority timestamp, Certification certify) {
        PdfDictionary d = new PdfDictionary()
                .put("Type", new PdfName("Sig"))
                .put("Filter", new PdfName("Adobe.PPKLite"))
                .put("SubFilter", new PdfName("ETSI.CAdES.detached"))
                .put("ByteRange", new PdfArray(List.of(new PdfInteger(0), new PdfInteger(PLACEHOLDER),
                        new PdfInteger(PLACEHOLDER), new PdfInteger(PLACEHOLDER))))
                .put("Contents", new PdfString(new byte[signer.contentsSize(timestamp)], true))
                .put("M", new PdfString(pdfDate(time).getBytes(StandardCharsets.US_ASCII)));
        if (!signer.certificate().commonName().isEmpty()) {
            d.put("Name", PdfString.text(signer.certificate().commonName()));
        }
        if (reason != null) {
            d.put("Reason", PdfString.text(reason));
        }
        if (location != null) {
            d.put("Location", PdfString.text(location));
        }
        if (contactInfo != null) {
            d.put("ContactInfo", PdfString.text(contactInfo));
        }
        if (certify != null) { // the DocMDP transform (12.8.2.2)
            PdfArray references = new PdfArray();
            references.add(new PdfDictionary().put("Type", new PdfName("SigRef"))
                    .put("TransformMethod", new PdfName("DocMDP"))
                    .put("TransformParams", new PdfDictionary().put("Type", new PdfName("TransformParams"))
                            .put("P", certify.ordinal() + 1).put("V", new PdfName("1.2"))));
            d.put("Reference", references);
        }
        return d;
    }

    private static int indexOf(byte[] data, String text, int from) {
        byte[] needle = text.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = from; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        throw new IllegalStateException("'" + text + "' is missing from the signature dictionary");
    }

    /**
     * Fills in the byte range and the signature of the signature dictionary written at {@code
     * offset}: everything else in {@code out} is final.
     */
    /**
     * The dictionary of a document time stamp (ISO 32000-2, 12.8.5), with room for the byte range
     * and the token, which are filled in when the file is written.
     */
    static PdfDictionary timestampDictionary(TimestampAuthority timestamp) {
        return new PdfDictionary()
                .put("Type", new PdfName("DocTimeStamp"))
                .put("Filter", new PdfName("Adobe.PPKLite"))
                .put("SubFilter", new PdfName("ETSI.RFC3161"))
                .put("ByteRange", new PdfArray(List.of(new PdfInteger(0), new PdfInteger(PLACEHOLDER),
                        new PdfInteger(PLACEHOLDER), new PdfInteger(PLACEHOLDER))))
                .put("Contents", new PdfString(new byte[timestamp.size()], true));
    }

    /**
     * Fills in the byte range of the signature dictionary written at {@code offset}; returns the
     * start and end of the Contents string.
     */
    private static int[] byteRange(byte[] out, int offset) {
        int marker = indexOf(out, "/ByteRange [", offset) + "/ByteRange ".length();
        int close = indexOf(out, "]", marker) + 1;
        int holeStart = indexOf(out, "/Contents <", offset) + "/Contents ".length();
        int holeEnd = indexOf(out, ">", holeStart) + 1;
        String ranges = "[0 " + holeStart + " " + holeEnd + " " + (out.length - holeEnd);
        byte[] text = (ranges + " ".repeat(close - marker - ranges.length() - 1) + "]")
                .getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(text, 0, out, marker, text.length);
        return new int[] {holeStart, holeEnd};
    }

    private static byte[] outside(byte[] out, int[] hole) {
        byte[] signed = Arrays.copyOf(out, hole[0] + out.length - hole[1]);
        System.arraycopy(out, hole[1], signed, hole[0], out.length - hole[1]);
        return signed;
    }

    private static void fill(byte[] out, int[] hole, byte[] der, String what) {
        byte[] value = HexFormat.of().withUpperCase().formatHex(der).getBytes(StandardCharsets.US_ASCII);
        int room = hole[1] - hole[0] - 2;
        if (value.length > room) {
            throw new IllegalStateException("the " + what + " (" + der.length
                    + " bytes) does not fit the room left for it (" + room / 2 + " bytes)");
        }
        System.arraycopy(value, 0, out, hole[0] + 1, value.length);
        Arrays.fill(out, hole[0] + 1 + value.length, hole[1] - 1, (byte) '0'); // zeros pad a shorter one
    }

    /**
     * Fills in the byte range and the signature of the signature dictionary written at {@code
     * offset}: everything else in {@code out} is final.
     */
    static void finish(byte[] out, int offset, Signer signer, TimestampAuthority timestamp) {
        int[] hole = byteRange(out, offset);
        byte[] digestValue = Signer.hash(signer.digest(), outside(out, hole));
        fill(out, hole, signer.cms(digestValue, null, timestamp),
                timestamp == null ? "signature" : "signature and its time stamp");
    }

    /** Fills in the byte range and the token of the document time stamp written at {@code offset}. */
    static void finishTimestamp(byte[] out, int offset, TimestampAuthority timestamp) {
        int[] hole = byteRange(out, offset);
        fill(out, hole, timestamp.stamp(outside(out, hole)), "time stamp token");
    }

    /** {@code text} in a standard font's encoding, with {@code ?} for what it cannot show. */
    private static byte[] shown(StandardFont font, String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        text.codePoints().forEach(cp -> {
            try {
                out.writeBytes(font.encode(new String(Character.toChars(cp))));
            } catch (IllegalArgumentException e) {
                out.write('?');
            }
        });
        return out.toByteArray();
    }

    /** What a visible signature shows: who signed, when, and why and where if given. */
    static List<String> appearanceLines(Signer signer, OffsetDateTime time, String reason, String location) {
        String date = pdfDate(time); // D:YYYYMMDDHHmmSS+HH'mm'
        CertificateInfo cert = signer.certificate();
        List<String> lines = new ArrayList<>();
        lines.add("Digitally signed by " + (cert.commonName().isEmpty() ? cert.subject() : cert.commonName()));
        lines.add("Date: " + date.substring(2, 6) + "-" + date.substring(6, 8) + "-" + date.substring(8, 10) + " "
                + date.substring(10, 12) + ":" + date.substring(12, 14) + ":" + date.substring(14, 16) + " "
                + date.substring(16, 19) + ":" + date.substring(20, 22));
        if (reason != null && !reason.isEmpty()) {
            lines.add("Reason: " + reason);
        }
        if (location != null && !location.isEmpty()) {
            lines.add("Location: " + location);
        }
        return lines;
    }

    /** The lines in Helvetica (resource name Helv), as large as fits, at most 12 points. */
    static byte[] appearance(List<String> lines, double width, double height) {
        StandardFont font = StandardFont.of("Helvetica");
        List<byte[]> codes = new ArrayList<>();
        double widest = 0;
        for (String line : lines) {
            byte[] c = shown(font, line);
            codes.add(c);
            widest = Math.max(widest, font.codeWidth(c, 0, c.length));
        }
        widest /= 1000;
        double size = Math.min(12.0, (height - 4) / (codes.size() * 1.2));
        if (widest > 0) {
            size = Math.min(size, (width - 4) / widest);
        }
        size = Math.max(size, 1.0);
        ContentBuilder c = new ContentBuilder();
        c.beginText().setFont("Helv", size).raw("0 g".getBytes(StandardCharsets.US_ASCII));
        double baseline = height - 2 - font.getAscent() * size / 1000;
        for (byte[] line : codes) {
            c.setTextMatrix(1, 0, 0, 1, 2, baseline);
            c.showText(line);
            baseline -= size * 1.2;
        }
        c.endText();
        return c.getData();
    }
}
