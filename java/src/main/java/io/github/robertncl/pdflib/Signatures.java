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
                if (hours < 24 && mins < 60) {
                    int seconds = (hours * 60 + mins) * 60;
                    zone = ZoneOffset.ofTotalSeconds(rest.charAt(0) == '-' ? -seconds : seconds);
                }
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

    private static String digestByOid(String oid) {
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

        SignatureInfo done(String problem, boolean intact, boolean valid) {
            return new SignatureInfo(name, signer, signingTime, reason, location, contactInfo, subFilter, byteRange,
                    signedLength, covers, intact, valid, problem, certificates, cert);
        }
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
        if (!sub.equals("adbe.pkcs7.detached") && !sub.equals("ETSI.CAdES.detached")) {
            return r.done("signatures of the kind " + (sub.isEmpty() ? "(none)" : sub) + " are not supported",
                    false, false);
        }
        String digest;
        Asn1.Node attributes = null;
        String algorithm;
        byte[] signature;
        List<CertificateInfo> certificates = new ArrayList<>();
        CertificateInfo cert = null;
        try {
            Asn1.Node cms = Asn1.parse(contents.getValue());
            if (cms.tag != Asn1.SEQUENCE || !cms.child(0, Asn1.OID).toOid().equals(Signer.SIGNED_DATA)) {
                throw new Asn1.Asn1Exception("not CMS signed data");
            }
            Asn1.Node signedData = cms.child(1, 0xA0).child(0, Asn1.SEQUENCE);
            List<Asn1.Node> parts = signedData.children();
            for (Asn1.Node part : parts.subList(Math.min(3, parts.size()), parts.size())) {
                if (part.tag == 0xA0) { // [0] certificates
                    for (Asn1.Node item : part.children()) {
                        if (item.tag == Asn1.SEQUENCE) {
                            try {
                                certificates.add(CertificateInfo.fromDer(item.raw));
                            } catch (IllegalArgumentException e) {
                                // another kind of certificate, or a damaged one
                            }
                        }
                    }
                }
            }
            Asn1.Node infos = parts.get(parts.size() - 1);
            if (infos.tag != Asn1.SET || infos.children().isEmpty()) {
                throw new Asn1.Asn1Exception("no signer");
            }
            List<Asn1.Node> fields = infos.child(0, Asn1.SEQUENCE).children();
            Asn1.Node sid = fields.get(1);
            if (fields.get(2).tag != Asn1.SEQUENCE) {
                throw new Asn1.Asn1Exception("bad digest algorithm");
            }
            for (CertificateInfo candidate : certificates) {
                if (sid.tag == Asn1.SEQUENCE) {
                    if (Arrays.equals(candidate.issuerRaw, sid.child(0).raw)
                            && candidate.serialNumber().equals(sid.child(1, Asn1.INTEGER).toBigInteger())) {
                        cert = candidate;
                        break;
                    }
                } else if (sid.tag == 0x80 && candidate.keyId != null && Arrays.equals(candidate.keyId, sid.content)) {
                    cert = candidate; // [0] subjectKeyIdentifier
                    break;
                }
            }
            digest = digestByOid(fields.get(2).child(0, Asn1.OID).toOid());
            int i = 3;
            if (fields.get(i).tag == 0xA0) {
                attributes = fields.get(i);
                i++;
            }
            algorithm = fields.get(i).child(0, Asn1.OID).toOid();
            signature = fields.get(i + 1).toOctets();
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            return r.done("the signature cannot be read: " + e.getMessage(), false, false);
        }
        r.signer = cert != null ? cert.commonName() : "";
        r.certificates = List.copyOf(certificates);
        r.cert = cert;
        if (digest == null) {
            return r.done("the digest algorithm is not supported", false, false);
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
        if (!algorithm.equals(CertificateInfo.RSA) && !algorithm.equals(Signer.DIGESTS.get(digest)[1])
                && ecdsaDigest == null) {
            return r.done("the signature algorithm " + algorithm + " is not supported", false, false);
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
            return r.done("the signer's certificate is not in the signature", Boolean.TRUE.equals(intact), false);
        }
        boolean verified;
        if (ecdsaDigest != null) {
            if (cert.ecCurve == null) {
                return r.done("the signer's key is not an EC key on P-256, P-384 or P-521",
                        Boolean.TRUE.equals(intact), false);
            }
            verified = Ec.verify(cert.ecCurve, cert.ecPoint, ecdsaDigest, message, signature);
        } else if (cert.rsaModulus == null) {
            return r.done("the signer's key is not an RSA key", Boolean.TRUE.equals(intact), false);
        } else {
            verified = rsaVerify(cert.rsaModulus, cert.rsaExponent, digest, message, signature);
        }
        if (intact == null) {
            intact = verified;
        }
        if (!intact) {
            return r.done("the document was changed after it was signed", false, false);
        }
        if (!verified) {
            return r.done("the signature does not match the signer's certificate", true, false);
        }
        return r.done(null, true, true);
    }

    // -- writing ---------------------------------------------------------------------------

    /**
     * The signature dictionary (12.8.1, Table 252), with room for the byte range and the
     * signature, which are filled in when the file is written.
     */
    static PdfDictionary signatureDictionary(Signer signer, OffsetDateTime time, String reason, String location,
            String contactInfo) {
        PdfDictionary d = new PdfDictionary()
                .put("Type", new PdfName("Sig"))
                .put("Filter", new PdfName("Adobe.PPKLite"))
                .put("SubFilter", new PdfName("ETSI.CAdES.detached"))
                .put("ByteRange", new PdfArray(List.of(new PdfInteger(0), new PdfInteger(PLACEHOLDER),
                        new PdfInteger(PLACEHOLDER), new PdfInteger(PLACEHOLDER))))
                .put("Contents", new PdfString(new byte[signer.contentsSize()], true))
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
    static void finish(byte[] out, int offset, Signer signer) {
        int marker = indexOf(out, "/ByteRange [", offset) + "/ByteRange ".length();
        int close = indexOf(out, "]", marker) + 1;
        int holeStart = indexOf(out, "/Contents <", offset) + "/Contents ".length();
        int holeEnd = indexOf(out, ">", holeStart) + 1;
        String ranges = "[0 " + holeStart + " " + holeEnd + " " + (out.length - holeEnd);
        byte[] text = (ranges + " ".repeat(close - marker - ranges.length() - 1) + "]")
                .getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(text, 0, out, marker, text.length);
        byte[] digestValue = Signer.hash(signer.digest(), Arrays.copyOfRange(out, 0, holeStart),
                Arrays.copyOfRange(out, holeEnd, out.length));
        byte[] value = HexFormat.of().withUpperCase().formatHex(signer.cms(digestValue, null))
                .getBytes(StandardCharsets.US_ASCII);
        int room = holeEnd - holeStart - 2;
        if (value.length > room) {
            throw new IllegalStateException("the signature does not fit the room left for it");
        }
        System.arraycopy(value, 0, out, holeStart + 1, value.length);
        Arrays.fill(out, holeStart + 1 + value.length, holeEnd - 1, (byte) '0'); // zeros pad a shorter one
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
