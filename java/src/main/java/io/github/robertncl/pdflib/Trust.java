package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether the certificate of a signature deserves trust: its chain to a certificate that the application trusts
 * (RFC 5280, 6), and whether a certificate on the way was revoked, by the OCSP responses (RFC 6960) and certificate
 * revocation lists (RFC 5280, 5) at hand.
 *
 * <p>Certificates expire, and signatures are looked at years later. What counts is the time at which the signature
 * existed for certain: that of a time stamp, if there is one whose authority is trusted too, or else now. A later
 * document time stamp does the same for what came before it, earlier time stamps included (ETSI EN 319 102-1, 5.6, in
 * short).
 *
 * <p>This library never opens a connection: what the signature and the document do not have, the application fetches.
 *
 * <p>An object of this class checks chains of certificates. What takes long is done once and has a limit.
 */
final class Trust {

    private static final int MAX_CHAIN = 10; // certificates
    private static final int MAX_TRIES = 1000; // issuers tried for all the chains of a check
    // Extensions of certificates (RFC 5280, 4.2).
    private static final String KEY_USAGE = "2.5.29.15";
    private static final String BASIC_CONSTRAINTS = "2.5.29.19";
    private static final String NAME_CONSTRAINTS = "2.5.29.30";
    private static final String EXTENDED_KEY_USAGE = "2.5.29.37";
    // Those that may be critical: the ones above that are checked, and some that limit nothing that is checked here
    // (subject key identifier, alternative names, CRL distribution points, policies, authority key identifier).
    private static final Set<String> UNDERSTOOD = Set.of(KEY_USAGE, BASIC_CONSTRAINTS, EXTENDED_KEY_USAGE, "2.5.29.14",
            "2.5.29.17", "2.5.29.18", "2.5.29.31", "2.5.29.32", "2.5.29.35");
    private static final String TIME_STAMPING = "1.3.6.1.5.5.7.3.8";
    private static final String OCSP_SIGNING = "1.3.6.1.5.5.7.3.9";
    private static final String BASIC_RESPONSE = "1.3.6.1.5.5.7.48.1.1";
    private static final String DELTA_CRL = "2.5.29.27";
    private static final String ISSUING_DISTRIBUTION_POINT = "2.5.29.28";
    // With the list's number and authority key.
    private static final Set<String> CRL_UNDERSTOOD = Set.of("2.5.29.20", "2.5.29.35", ISSUING_DISTRIBUTION_POINT);
    private static final OffsetDateTime LONG_AGO = OffsetDateTime.of(1950, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    // Bits of a key usage, in its first byte.
    private static final int DIGITAL_SIGNATURE = 0x80;
    private static final int NON_REPUDIATION = 0x40;
    private static final int CERT_SIGN = 0x04;
    private static final int CRL_SIGN = 0x02;

    private static final class TooMuch extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private record Extension(boolean critical, byte[] value) {
    }

    private static String name(CertificateInfo cert) {
        return "'" + (cert.commonName().isEmpty() ? cert.subject() : cert.commonName()) + "'";
    }

    private static String day(OffsetDateTime time) {
        return time == null ? "?" : time.toLocalDate().toString();
    }

    /** Whether a BOOLEAN is true; another element is not. */
    private static boolean yes(Asn1.Node node) {
        return node.tag == 0x01 && !isFalse(node);
    }

    private static boolean isFalse(Asn1.Node node) {
        byte[] content = node.content();
        return content.length == 1 && content[0] == 0;
    }

    /** Extensions (RFC 5280, 4.1). One that is there twice is an error. */
    private static Map<String, Extension> extensions(Asn1.Node node) {
        Map<String, Extension> out = new LinkedHashMap<>();
        for (Asn1.Node extension : node.children()) {
            List<Asn1.Node> parts = extension.children();
            String oid = extension.child(0, Asn1.OID).toOid();
            if (out.containsKey(oid)) {
                throw new Asn1.Asn1Exception("an extension is there twice");
            }
            out.put(oid, new Extension(yes(parts.get(1)), parts.get(parts.size() - 1).toOctets()));
        }
        return out;
    }

    /** The extensions in the first of {@code parts} with {@code tag}; none if there is no such part. */
    private static Map<String, Extension> extensions(List<Asn1.Node> parts, int tag) {
        for (Asn1.Node part : parts) {
            if (part.tag == tag) {
                return extensions(part.child(0, Asn1.SEQUENCE));
            }
        }
        return Map.of();
    }

    /** The bytes of a BIT STRING, which has a whole number of them if {@code whole}. */
    private static byte[] bits(Asn1.Node node, boolean whole) {
        byte[] content = node.content();
        if (node.tag != Asn1.BIT_STRING || content.length == 0 || whole && content[0] != 0) {
            throw new Asn1.Asn1Exception("bad bit string");
        }
        return Arrays.copyOfRange(content, 1, content.length);
    }

    /** What a certificate says of its use, and its signature. */
    private static final class Certificate {
        final CertificateInfo info;
        String problem; // if it cannot be read
        Asn1.Node signed;
        Asn1.Node algorithm;
        byte[] signature;
        Boolean ca; // null if it does not say
        BigInteger pathLength;
        Integer keyUsage;
        List<String> purposes;

        Certificate(CertificateInfo info) {
            this.info = info;
            try {
                Asn1.Node cert = Asn1.parse(info.der());
                signed = cert.child(0, Asn1.SEQUENCE);
                algorithm = cert.child(1, Asn1.SEQUENCE);
                signature = bits(cert.child(2, Asn1.BIT_STRING), true);
                List<Asn1.Node> fields = signed.children();
                Map<String, Extension> extensions = extensions(fields, 0xA3);
                if (!Arrays.equals(fields.get(fields.get(0).tag == 0xA0 ? 2 : 1).raw(), algorithm.raw())) {
                    throw new Asn1.Asn1Exception("it names two signature algorithms");
                }
                extensions.forEach((oid, extension) -> {
                    if (oid.equals(NAME_CONSTRAINTS) || extension.critical() && !UNDERSTOOD.contains(oid)) {
                        problem = "has an extension that is not supported (" + oid + ")";
                    }
                });
                Extension basic = extensions.get(BASIC_CONSTRAINTS);
                if (basic != null) {
                    List<Asn1.Node> parts = Asn1.parse(basic.value()).children();
                    ca = !parts.isEmpty() && yes(parts.get(0));
                    if (ca && parts.size() > 1) {
                        pathLength = parts.get(1).toBigInteger();
                    }
                }
                Extension usage = extensions.get(KEY_USAGE);
                if (usage != null) {
                    byte[] bits = bits(Asn1.parse(usage.value()), false);
                    keyUsage = bits.length > 0 ? bits[0] & 0xFF : 0;
                }
                Extension extended = extensions.get(EXTENDED_KEY_USAGE);
                if (extended != null) {
                    purposes = Asn1.parse(extended.value()).children().stream().map(Asn1.Node::toOid).toList();
                }
            } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
                problem = "cannot be read: " + e.getMessage();
            }
        }

        boolean may(int usage) {
            return keyUsage == null || (keyUsage & usage) != 0;
        }

        boolean validAt(OffsetDateTime time) {
            return info.notBefore() != null && info.notAfter() != null && !time.isBefore(info.notBefore())
                    && !time.isAfter(info.notAfter());
        }
    }

    /** What an OCSP response says of a certificate; {@code revoked} is null if it was not. */
    private record Answer(String digest, byte[] nameHash, byte[] keyHash, BigInteger serial, OffsetDateTime revoked,
            boolean good, OffsetDateTime since, OffsetDateTime until) {
    }

    private static final class OcspResponse {
        final Asn1.Node signed;
        final Asn1.Node algorithm;
        final byte[] signature;
        final List<CertificateInfo> certificates = new ArrayList<>();
        final byte[] responder; // its name, or null
        final byte[] responderKey; // or the SHA-1 of its key
        final OffsetDateTime produced;
        final List<Answer> answers = new ArrayList<>();

        OcspResponse(byte[] der) {
            Validation.checkOcspResponse(der);
            Asn1.Node body = Asn1.parse(der).child(1, 0xA0).child(0, Asn1.SEQUENCE);
            if (!body.child(0, Asn1.OID).toOid().equals(BASIC_RESPONSE)) {
                throw new Asn1.Asn1Exception("not a basic OCSP response");
            }
            Asn1.Node basic = Asn1.parse(body.child(1).toOctets());
            signed = basic.child(0, Asn1.SEQUENCE);
            algorithm = basic.child(1, Asn1.SEQUENCE);
            signature = bits(basic.child(2, Asn1.BIT_STRING), true);
            for (Asn1.Node part : basic.children().subList(3, basic.children().size())) {
                if (part.tag == 0xA0) {
                    for (Asn1.Node item : part.child(0, Asn1.SEQUENCE).children()) {
                        try {
                            certificates.add(CertificateInfo.fromDer(item.raw()));
                        } catch (IllegalArgumentException e) {
                            // one that cannot be read
                        }
                    }
                }
            }
            List<Asn1.Node> parts = signed.children().stream().filter(p -> p.tag != 0xA0).toList(); // not the version
            Asn1.Node who = parts.get(0); // [1] its name, or [2] the SHA-1 of its key
            responder = who.tag == 0xA1 ? who.child(0).raw() : null;
            responderKey = who.tag == 0xA2 ? who.child(0).toOctets() : null;
            produced = Signatures.certificateTime(parts.get(1));
            if (produced == null) {
                throw new Asn1.Asn1Exception("bad time");
            }
            for (Asn1.Node item : parts.get(2).children()) {
                List<Asn1.Node> fields = item.children();
                Asn1.Node identifier = fields.get(0);
                Asn1.Node status = fields.get(1);
                String digest = Signatures.digestByOid(identifier.child(0, Asn1.SEQUENCE).child(0, Asn1.OID).toOid());
                OffsetDateTime since = Signatures.certificateTime(fields.get(2));
                OffsetDateTime until = null;
                for (Asn1.Node field : fields.subList(3, fields.size())) {
                    if (field.tag == 0xA0) {
                        until = Signatures.certificateTime(field.child(0));
                        break;
                    }
                }
                OffsetDateTime revoked = status.tag == 0xA1 ? Signatures.certificateTime(status.child(0)) : null;
                if (digest == null || since == null || status.tag == 0xA1 && revoked == null) {
                    continue;
                }
                answers.add(new Answer(digest, identifier.child(1).toOctets(), identifier.child(2).toOctets(),
                        identifier.child(3, Asn1.INTEGER).toBigInteger(), revoked, status.tag == 0x80, since, until));
            }
        }

        boolean isBy(CertificateInfo cert) {
            return responder != null ? Arrays.equals(responder, cert.subjectRaw)
                    : Arrays.equals(responderKey, Signer.hash("SHA-1", cert.keyBits));
        }
    }

    private static final class Crl {
        final Asn1.Node signed;
        final Asn1.Node algorithm;
        final byte[] signature;
        final byte[] issuer;
        final OffsetDateTime since;
        final OffsetDateTime until;
        final byte[] revoked;
        boolean whole; // whether it lists all that were revoked, of certificate authorities and of others
        boolean forUsers = true;
        boolean forAuthorities = true;
        List<String> names; // of the distribution point that it is for, or null

        Crl(byte[] der) {
            Validation.checkCrl(der);
            Asn1.Node crl = Asn1.parse(der);
            signed = crl.child(0, Asn1.SEQUENCE);
            algorithm = crl.child(1, Asn1.SEQUENCE);
            signature = bits(crl.child(2, Asn1.BIT_STRING), true);
            List<Asn1.Node> parts = signed.children().stream().filter(p -> p.tag != Asn1.INTEGER).toList();
            issuer = parts.get(1).raw(); // the version is left out
            since = Signatures.certificateTime(parts.get(2));
            if (since == null) {
                throw new Asn1.Asn1Exception("bad time");
            }
            until = parts.size() > 3 ? Signatures.certificateTime(parts.get(3)) : null;
            List<Asn1.Node> rest = parts.subList(3, parts.size());
            revoked = rest.stream().filter(p -> p.tag == Asn1.SEQUENCE).findFirst().map(Asn1.Node::content)
                    .orElse(new byte[0]);
            Map<String, Extension> extensions = extensions(rest, 0xA0);
            whole = !extensions.containsKey(DELTA_CRL);
            extensions.forEach((oid, extension) -> whole &= CRL_UNDERSTOOD.contains(oid) || !extension.critical());
            Extension scope = extensions.get(ISSUING_DISTRIBUTION_POINT);
            if (scope != null) {
                for (Asn1.Node part : Asn1.parse(scope.value()).children()) {
                    if (part.tag == 0xA0) {
                        names = new ArrayList<>();
                        CertificateInfo.uris(part, names);
                    } else if (isFalse(part)) {
                        continue;
                    } else if (part.tag == 0x81) {
                        forAuthorities = false;
                    } else if (part.tag == 0x82) {
                        forUsers = false;
                    } else { // only some reasons, or of other issuers, or of attribute certificates
                        whole = false;
                    }
                }
            }
        }

        /** When the certificate with this serial number, as its DER has it, was revoked; null if it was not. */
        OffsetDateTime revoked(byte[] serial) {
            byte[] data = revoked;
            int at = 0;
            while (at < data.length) { // without a node for each: a list can have a million
                long length = at + 1 < data.length ? data[at + 1] & 0xFF : 0xFF;
                int start = at + 2;
                if ((length & 0x80) != 0) {
                    int size = (int) length & 0x7F;
                    if (size < 1 || size > 4 || start + size > data.length) {
                        throw new Asn1.Asn1Exception("bad revocation list");
                    }
                    length = 0;
                    for (int i = 0; i < size; i++) {
                        length = length << 8 | data[start + i] & 0xFF;
                    }
                    start += size;
                }
                if (data[at] != Asn1.SEQUENCE || start + length > data.length) {
                    throw new Asn1.Asn1Exception("bad revocation list");
                }
                int end = (int) (start + length);
                if (serial.length < length
                        && Arrays.equals(data, start, start + serial.length, serial, 0, serial.length)) {
                    OffsetDateTime when = Signatures.certificateTime(
                            Asn1.parse(Arrays.copyOfRange(data, at, end)).child(1));
                    return when != null ? when : LONG_AGO;
                }
                at = end;
            }
            return null;
        }
    }

    /** Why {@code signature} is not one of {@code message} with the key of {@code issuer}, or null if it is. */
    private static String problemOfSignature(CertificateInfo issuer, Asn1.Node algorithm, byte[] message,
            byte[] signature, boolean allowSha1) {
        String oid = algorithm.child(0, Asn1.OID).toOid();
        Pss.Parameters pss = null;
        String digest = null;
        if (oid.equals(CertificateInfo.RSASSA_PSS)) {
            pss = algorithm.children().size() > 1 ? Pss.parameters(algorithm.child(1)) : null;
            digest = pss != null ? pss.digest() : null;
        } else {
            for (Map.Entry<String, String[]> entry : Signer.DIGESTS.entrySet()) {
                digest = entry.getValue()[1].equals(oid) ? entry.getKey() : digest;
            }
        }
        String ecDigest = null;
        for (Map.Entry<String, String> entry : Ec.ECDSA_WITH.entrySet()) {
            ecDigest = entry.getValue().equals(oid) ? entry.getKey() : ecDigest;
        }
        PostQuantum.Scheme pq = PostQuantum.SCHEMES.get(oid);
        if (digest == null && ecDigest == null && pq == null) {
            return "is signed in a way that is not supported (" + oid + ")";
        }
        if ("SHA-1".equals(digest != null ? digest : ecDigest) && !allowSha1) {
            return "is signed with SHA-1, which is not safe";
        }
        boolean good;
        if (ecDigest != null) {
            good = issuer.ecCurve != null && Ec.verify(issuer.ecCurve, issuer.ecPoint, ecDigest, message, signature);
        } else if (pq != null) {
            good = issuer.pq != null && issuer.pq.scheme() == pq && issuer.pq.verify(message, signature);
        } else if (issuer.rsaModulus == null) {
            good = false;
        } else if (pss != null) {
            good = Signatures.rsaSupported(issuer.rsaModulus, issuer.rsaExponent) && Pss.allowed(issuer, pss)
                    && Pss.verify(issuer.rsaModulus, issuer.rsaExponent, pss, message, signature);
        } else {
            good = !issuer.pssOnly
                    && Signatures.rsaVerify(issuer.rsaModulus, issuer.rsaExponent, digest, message, signature);
        }
        return good ? null : "has a signature that is not by " + name(issuer);
    }

    private final List<CertificateInfo> anchors;
    private final boolean allowSha1;
    private long work;
    private int tries;
    private final Map<CertificateInfo, Certificate> read = new HashMap<>();
    private final Map<List<Object>, String> signed = new HashMap<>(); // by signature and issuer
    private final Map<ByteBuffer, List<CertificateInfo>> bySubject = new HashMap<>();
    private final List<OcspResponse> responses = new ArrayList<>();
    private final List<Crl> crls = new ArrayList<>();

    private Trust(List<CertificateInfo> anchors, List<CertificateInfo> certificates, List<byte[]> ocspResponses,
            List<byte[]> crls, boolean allowSha1) {
        this.anchors = anchors;
        this.allowSha1 = allowSha1;
        Set<CertificateInfo> known = new java.util.LinkedHashSet<>(anchors);
        known.addAll(certificates);
        for (CertificateInfo cert : known) {
            bySubject.computeIfAbsent(ByteBuffer.wrap(cert.subjectRaw), k -> new ArrayList<>()).add(cert);
        }
        for (byte[] der : Validation.unique(ocspResponses)) {
            try {
                this.responses.add(new OcspResponse(der));
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                // not one that can be read
            }
        }
        for (byte[] der : Validation.unique(crls)) {
            try {
                this.crls.add(new Crl(der));
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                // not one that can be read
            }
        }
    }

    /** Counts about that many microseconds, as Python takes. */
    private void count(long more) {
        work += more;
        if (work > Signatures.MAX_CHECK_WORK) {
            throw new TooMuch();
        }
    }

    private Certificate certificate(CertificateInfo info) {
        return read.computeIfAbsent(info, Certificate::new);
    }

    private String signature(CertificateInfo issuer, Asn1.Node what, Asn1.Node algorithm, byte[] signature) {
        byte[] message = what.raw();
        List<Object> key = List.of(ByteBuffer.wrap(message), ByteBuffer.wrap(algorithm.raw()),
                ByteBuffer.wrap(signature), issuer);
        count(1 + message.length / 200);
        if (!signed.containsKey(key)) {
            count(Signatures.keyWork(issuer));
            String problem;
            try {
                problem = problemOfSignature(issuer, algorithm, message, signature, allowSha1);
            } catch (Asn1.Asn1Exception e) {
                problem = "cannot be read: " + e.getMessage();
            }
            signed.put(key, problem);
        }
        return signed.get(key);
    }

    /** The trusted certificate that {@code cert} is, or that has the same name and key; or null. */
    private CertificateInfo anchor(CertificateInfo cert) {
        for (CertificateInfo anchor : anchors) {
            if (Arrays.equals(anchor.subjectRaw, cert.subjectRaw) && Arrays.equals(anchor.keyBits, cert.keyBits)) {
                return anchor;
            }
        }
        return null;
    }

    private record Chain(List<CertificateInfo> certificates, String problem) {
    }

    private record Problem(int length, String text) {
    }

    /**
     * The certificates from {@code cert}, a signer's or ({@code stamps}) a time stamp authority's, to one that is
     * trusted, as they are at {@code time}; or why there is no such chain.
     */
    private Chain chain(CertificateInfo cert, OffsetDateTime time, boolean stamps) {
        Certificate own = certificate(cert);
        String problem = null;
        if (own.problem != null) {
            problem = "the certificate of " + name(cert) + " " + own.problem;
        } else if (!own.validAt(time)) {
            problem = expired(cert, time);
        } else if (!own.may(DIGITAL_SIGNATURE | NON_REPUDIATION)) {
            problem = "the certificate of " + name(cert) + " is not for signing";
        } else if (stamps && (own.purposes == null || !own.purposes.contains(TIME_STAMPING))) {
            problem = "the certificate of " + name(cert) + " is not for time stamps";
        }
        if (problem != null) {
            return new Chain(List.of(), problem);
        }
        // The longest way that was tried says best what is wrong.
        List<Problem> problems = new ArrayList<>();
        List<CertificateInfo> found = extend(List.of(cert), time, problems);
        if (found != null) {
            return new Chain(found, null);
        }
        int longest = problems.stream().max(Comparator.comparingInt(Problem::length)).orElseThrow().length();
        return new Chain(List.of(), problems.stream().filter(p -> p.length() == longest).findFirst().orElseThrow()
                .text());
    }

    private static String expired(CertificateInfo cert, OffsetDateTime time) {
        return "the certificate of " + name(cert) + " is for " + day(cert.notBefore()) + " to " + day(cert.notAfter())
                + ", not for " + day(time);
    }

    private static List<CertificateInfo> with(List<CertificateInfo> path, CertificateInfo next) {
        List<CertificateInfo> out = new ArrayList<>(path);
        out.add(next);
        return out;
    }

    private List<CertificateInfo> extend(List<CertificateInfo> path, OffsetDateTime time, List<Problem> problems) {
        int length = path.size();
        CertificateInfo cert = path.get(length - 1);
        CertificateInfo anchor = anchor(cert);
        if (anchor != null) {
            return with(path.subList(0, length - 1), anchor);
        }
        if (Arrays.equals(cert.subjectRaw, cert.issuerRaw)) {
            problems.add(new Problem(length,
                    "the certificate of " + name(cert) + " is its own issuer and not one to trust"));
            return null;
        }
        if (length == MAX_CHAIN) {
            problems.add(new Problem(length, "the chain of certificates is too long"));
            return null;
        }
        List<CertificateInfo> issuers = bySubject.getOrDefault(ByteBuffer.wrap(cert.issuerRaw), List.of());
        if (issuers.isEmpty()) {
            problems.add(new Problem(length, "the certificate of " + name(cert) + " is by '" + cert.issuer()
                    + "', whose certificate is not at hand"));
        }
        for (CertificateInfo issuer : issuers) {
            if (path.contains(issuer)) {
                continue;
            }
            tries++;
            if (tries > MAX_TRIES) {
                throw new TooMuch();
            }
            String problem = notIssued(cert, issuer, path, time);
            if (problem != null) {
                problems.add(new Problem(length, problem));
                continue;
            }
            List<CertificateInfo> found = extend(with(path, issuer), time, problems);
            if (found != null) {
                return found;
            }
        }
        if (problems.isEmpty()) {
            problems.add(new Problem(length, "the certificates only lead back to each other"));
        }
        return null;
    }

    /** Why {@code issuer} cannot have issued {@code cert}, the last of {@code path}, or null if it did. */
    private String notIssued(CertificateInfo cert, CertificateInfo issuer, List<CertificateInfo> path,
            OffsetDateTime time) {
        Certificate by = certificate(issuer);
        String name = "the certificate of " + name(issuer);
        boolean trusted = anchor(issuer) != null; // trusted as it is (RFC 5280, 6.1.1)
        if (by.problem != null && !trusted) {
            return name + " " + by.problem;
        }
        if (by.ca == null ? !trusted : !by.ca) {
            return name + " is not one of a certificate authority";
        }
        if (!trusted) {
            if (!by.may(CERT_SIGN)) {
                return name + " is not for signing certificates";
            }
            if (!by.validAt(time)) {
                return expired(issuer, time);
            }
            long between = path.stream().skip(1).filter(c -> !Arrays.equals(c.subjectRaw, c.issuerRaw)).count();
            if (by.pathLength != null && BigInteger.valueOf(between).compareTo(by.pathLength) > 0) {
                return name + " does not allow so long a chain";
            }
        }
        Certificate own = certificate(cert);
        String problem = signature(issuer, own.signed, own.algorithm, own.signature);
        return problem == null ? null : "the certificate of " + name(cert) + " " + problem;
    }

    // -- revocation ------------------------------------------------------------------

    /** What an answer or a list says: when the certificate was revoked (null: not), since when and until when. */
    private record Word(OffsetDateTime when, OffsetDateTime since, OffsetDateTime until) {
    }

    private record State(Revocation revocation, OffsetDateTime when) {
    }

    /** Whether {@code cert} was revoked at {@code time}, and when. */
    private State revoked(CertificateInfo cert, CertificateInfo issuer, OffsetDateTime time) {
        boolean good = false;
        List<Word> words = answers(cert, issuer);
        words.addAll(listed(cert, issuer));
        for (Word word : words) {
            if (word.when() != null && !word.when().isAfter(time)) {
                return new State(Revocation.REVOKED, word.when());
            }
            // What is said of the time after a certificate expired need not hold.
            boolean expired = cert.notAfter() != null && word.since().isAfter(cert.notAfter());
            if (word.when() != null || !expired && (!word.since().isBefore(time)
                    || word.until() != null && !word.until().isBefore(time))) {
                good = true;
            }
        }
        return new State(good ? Revocation.GOOD : Revocation.UNKNOWN, null);
    }

    private List<Word> answers(CertificateInfo cert, CertificateInfo issuer) {
        List<Word> out = new ArrayList<>();
        for (OcspResponse response : responses) {
            count(1 + response.answers.size() / 4);
            List<Answer> about = response.answers.stream().filter(a -> a.serial().equals(cert.serialNumber())
                    && Arrays.equals(a.nameHash(), Signer.hash(a.digest(), cert.issuerRaw))
                    && Arrays.equals(a.keyHash(), Signer.hash(a.digest(), issuer.keyBits))
                    && (a.good() || a.revoked() != null)).toList();
            if (!about.isEmpty() && isAnswerOf(response, issuer)) {
                about.forEach(a -> out.add(new Word(a.revoked(), a.since(), a.until())));
            }
        }
        return out;
    }

    /** Whether a response is signed by {@code issuer}, or one that it has given that task (RFC 6960, 4.2.2.2). */
    private boolean isAnswerOf(OcspResponse response, CertificateInfo issuer) {
        List<CertificateInfo> candidates = new ArrayList<>(List.of(issuer));
        candidates.addAll(response.certificates);
        for (CertificateInfo responder : candidates) {
            if (!response.isBy(responder)) {
                continue;
            }
            if (!responder.equals(issuer) && !Arrays.equals(responder.keyBits, issuer.keyBits)) {
                Certificate own = certificate(responder);
                if (own.problem != null || own.purposes == null || !own.purposes.contains(OCSP_SIGNING)
                        || !Arrays.equals(responder.issuerRaw, issuer.subjectRaw) || !own.validAt(response.produced)
                        || !own.may(DIGITAL_SIGNATURE)
                        || signature(issuer, own.signed, own.algorithm, own.signature) != null) {
                    continue;
                }
            }
            if (signature(responder, response.signed, response.algorithm, response.signature) == null) {
                return true;
            }
        }
        return false;
    }

    private List<Word> listed(CertificateInfo cert, CertificateInfo issuer) {
        List<Word> out = new ArrayList<>();
        boolean authority = Boolean.TRUE.equals(certificate(cert).ca);
        for (Crl crl : crls) {
            count(1);
            if (!Arrays.equals(crl.issuer, cert.issuerRaw) || !certificate(issuer).may(CRL_SIGN)
                    || signature(issuer, crl.signed, crl.algorithm, crl.signature) != null) {
                continue;
            }
            count(crl.revoked.length / 50);
            OffsetDateTime when;
            try {
                when = crl.revoked(cert.serialRaw);
            } catch (Asn1.Asn1Exception e) {
                continue;
            }
            boolean about = authority ? crl.forAuthorities : crl.forUsers;
            if (crl.names != null && crl.names.stream().noneMatch(cert.crlUrls()::contains)) {
                about = false; // the list of another distribution point
            }
            if (when != null || crl.whole && about) {
                out.add(new Word(when, crl.since, crl.until));
            }
        }
        return out;
    }

    /** What {@link PdfReader#checkTrust} finds. */
    static TrustInfo check(PdfReader reader, SignatureInfo signature, TrustOptions options) {
        OffsetDateTime time = options.time != null ? options.time.withOffsetSameInstant(ZoneOffset.UTC)
                : OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        ValidationData held = reader.getValidationData();
        List<List<byte[]>> inside = Signatures.optionalRevocation(reader, signature);
        boolean stamp = signature.subFilter().equals("ETSI.RFC3161");
        List<SignatureInfo> later = new ArrayList<>();
        if (signature.valid()) {
            for (SignatureInfo s : reader.getSignatures()) {
                if (s.subFilter().equals("ETSI.RFC3161") && s.valid() && s.signedLength() > signature.signedLength()) {
                    later.add(s);
                }
            }
            later.sort(Comparator.comparingLong(s -> -s.signedLength()));
        }
        List<TimestampInfo> stamps = new ArrayList<>();
        later.forEach(s -> stamps.add(s.timestamp()));
        if (!stamp) {
            stamps.add(signature.timestamp());
        }
        stamps.removeIf(java.util.Objects::isNull);
        List<CertificateInfo> certificates = new ArrayList<>(signature.certificates());
        later.forEach(s -> certificates.addAll(s.certificates()));
        stamps.forEach(s -> certificates.addAll(s.certificates()));
        certificates.addAll(held.certificates());
        certificates.addAll(options.certificates);
        List<byte[]> responses = new ArrayList<>(options.ocspResponses);
        responses.addAll(inside.get(0));
        responses.addAll(held.ocspResponses());
        List<byte[]> crls = new ArrayList<>(options.crls);
        crls.addAll(inside.get(1));
        crls.addAll(held.crls());
        Trust trust = new Trust(options.anchors, certificates, responses, crls, options.allowSha1);
        try {
            return trust.check(signature, stamps, time, stamp);
        } catch (TooMuch e) {
            return new TrustInfo(false, "the certificates take too long to check", time, false, null, List.of(),
                    Revocation.UNKNOWN, List.of());
        }
    }

    private TrustInfo check(SignatureInfo signature, List<TimestampInfo> stamps, OffsetDateTime given, boolean stamp) {
        OffsetDateTime time = given;
        boolean proven = false;
        String timestampProblem = null;
        for (TimestampInfo info : stamps) { // each as of the time that the ones after it show
            String problem = info.problem();
            if (info.valid() && info.certificate() != null && info.time() != null) {
                if ("SHA-1".equals(info.digest()) && !allowSha1) {
                    problem = "the time stamp is made with SHA-1, which is not safe";
                } else if (info.time().isAfter(time)) {
                    problem = "the time stamp is of a later time";
                } else {
                    Chain found = chain(info.certificate(), time, true);
                    problem = found.problem();
                    List<CertificateInfo> chain = found.certificates();
                    for (int i = 0; i + 1 < chain.size() && problem == null; i++) {
                        if (revoked(chain.get(i), chain.get(i + 1), time).revocation() == Revocation.REVOKED) {
                            problem = "the certificate of " + name(chain.get(i)) + " was revoked";
                        }
                    }
                }
                if (problem == null) {
                    time = info.time();
                    proven = true;
                }
            }
            timestampProblem = timestampProblem != null ? timestampProblem : problem; // the last one's says most
        }
        String problem = signature.problem();
        List<CertificateInfo> chain = List.of();
        if (problem == null && "SHA-1".equals(signature.digest()) && !allowSha1) {
            problem = "the signature is made with SHA-1, which is not safe";
        } else if (signature.valid() && signature.signerCertificate() != null) {
            Chain found = chain(signature.signerCertificate(), time, stamp);
            chain = found.certificates();
            problem = found.problem();
        }
        Revocation status = chain.isEmpty() ? Revocation.UNKNOWN : Revocation.GOOD;
        List<CertificateInfo> unchecked = new ArrayList<>();
        for (int i = 0; i + 1 < chain.size(); i++) {
            State state = revoked(chain.get(i), chain.get(i + 1), time);
            if (state.revocation() == Revocation.REVOKED && status != Revocation.REVOKED) {
                status = Revocation.REVOKED;
                problem = "the certificate of " + name(chain.get(i)) + " was revoked on " + day(state.when());
            } else if (state.revocation() == Revocation.UNKNOWN) {
                unchecked.add(chain.get(i));
            }
        }
        if (!unchecked.isEmpty() && status == Revocation.GOOD) {
            status = Revocation.UNKNOWN;
        }
        return new TrustInfo(problem == null, problem, time, proven, timestampProblem, chain, status, unchecked);
    }
}
