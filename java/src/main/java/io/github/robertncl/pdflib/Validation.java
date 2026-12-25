package io.github.robertncl.pdflib;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validation data for long-term validation of signatures (PAdES B-LT): the document security
 * store, DSS (ISO 32000-2, 12.8.4.3; ETSI EN 319 142-1, 5.4). The application fetches the data
 * (see {@link CertificateInfo#ocspRequest}); this library never opens a connection. It checks
 * that each item is what it claims to be, and adds it to the DSS in an update, keeping what
 * the DSS already holds.
 */
final class Validation {

    /** At most this many items of each kind are read from a DSS. */
    static final int MAX_ITEMS = 4096;
    static final String[] KEYS = {"Certs", "OCSPs", "CRLs"};

    private Validation() {
    }

    /** {@code der} if it is a successful OCSP response (RFC 6960, 4.2.1); otherwise an IllegalArgumentException. */
    static byte[] checkOcspResponse(byte[] der) {
        Asn1.Node node;
        try {
            node = Asn1.parse(der);
            Asn1.Node enumerated = node.child(0, 0x0A); // responseStatus
            if (enumerated.content().length == 0) {
                throw new Asn1.Asn1Exception("empty status");
            }
            int status = new java.math.BigInteger(enumerated.content()).intValue();
            if (status != 0) {
                throw new IllegalArgumentException("the OCSP response is not successful (status " + status + ")");
            }
            node.child(1, 0xA0).child(0, Asn1.SEQUENCE).child(0, Asn1.OID); // responseBytes: type and response
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not an OCSP response");
        }
        return node.raw();
    }

    /** {@code der} if it is a certificate revocation list (RFC 5280, 5.1); otherwise an IllegalArgumentException. */
    static byte[] checkCrl(byte[] der) {
        try {
            Asn1.Node node = Asn1.parse(der);
            Asn1.Node tbs = node.child(0, Asn1.SEQUENCE);
            node.child(1, Asn1.SEQUENCE); // signatureAlgorithm
            node.child(2, Asn1.BIT_STRING); // signatureValue
            int i = tbs.child(0).tag == Asn1.INTEGER ? 1 : 0; // version, present in version 2
            tbs.child(i, Asn1.SEQUENCE); // signature
            tbs.child(i + 1, Asn1.SEQUENCE); // issuer
            return node.raw();
        } catch (Asn1.Asn1Exception | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("not a certificate revocation list");
        }
    }

    /** The items to add, checked, in DSS order (certificates, OCSP responses, CRLs), without repeats. */
    static List<List<byte[]>> prepare(List<?> certificates, List<byte[]> ocspResponses, List<byte[]> crls) {
        List<List<byte[]>> out = new ArrayList<>();
        List<byte[]> certs = new ArrayList<>();
        for (Object item : certificates) {
            byte[] der = item instanceof CertificateInfo info ? info.der()
                    : CertificateInfo.fromDer((byte[]) item).der();
            certs.add(der);
        }
        out.add(unique(certs));
        out.add(unique(ocspResponses.stream().map(Validation::checkOcspResponse).toList()));
        out.add(unique(crls.stream().map(Validation::checkCrl).toList()));
        return out;
    }

    static List<byte[]> unique(List<byte[]> items) {
        Set<ByteBuffer> seen = new HashSet<>();
        List<byte[]> out = new ArrayList<>();
        for (byte[] item : items) {
            if (seen.add(ByteBuffer.wrap(item))) {
                out.add(item);
            }
        }
        return out;
    }

    record Entry(PdfObject written, byte[] data) {
    }

    /** A DSS array's entries, as they are written and as their streams decode. */
    static List<Entry> entries(PdfReader reader, PdfDictionary dss, String key) {
        List<Entry> out = new ArrayList<>();
        if (!(reader.resolve(dss.get(key)) instanceof PdfArray array)) {
            return out;
        }
        Map<PdfStream, byte[]> decoded = new IdentityHashMap<>(); // entries may share a stream
        List<PdfObject> items = array.items();
        for (PdfObject entry : items.subList(0, Math.min(items.size(), MAX_ITEMS))) {
            if (!(reader.resolve(entry) instanceof PdfStream stream)) {
                continue;
            }
            byte[] data = decoded.get(stream);
            if (data == null && !decoded.containsKey(stream)) {
                try {
                    data = reader.decodeStream(stream);
                } catch (PdfException e) {
                    data = null;
                }
                decoded.put(stream, data);
            }
            if (data != null) {
                out.add(new Entry(entry, data));
            }
        }
        return out;
    }

    static ValidationData read(PdfReader reader) {
        if (!(reader.resolve(reader.getCatalog().get("DSS")) instanceof PdfDictionary dss)) {
            return new ValidationData(List.of(), List.of(), List.of());
        }
        List<List<byte[]>> found = new ArrayList<>();
        for (String key : KEYS) {
            found.add(unique(entries(reader, dss, key).stream().map(Entry::data).toList()));
        }
        List<CertificateInfo> certificates = new ArrayList<>();
        for (byte[] der : found.get(0)) {
            try {
                certificates.add(CertificateInfo.fromDer(der));
            } catch (IllegalArgumentException e) {
                // left out
            }
        }
        return new ValidationData(certificates, found.get(1), found.get(2));
    }
}
