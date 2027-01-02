package io.github.robertncl.pdflib;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * What {@link PdfReader#checkTrust} checks certificates with: those that the application trusts, and what it has
 * fetched. Setters return this options object, so calls can be chained.
 */
public final class TrustOptions {

    final List<CertificateInfo> anchors;
    List<CertificateInfo> certificates = List.of();
    List<byte[]> ocspResponses = List.of();
    List<byte[]> crls = List.of();
    OffsetDateTime time;
    boolean allowSha1;

    private TrustOptions(List<byte[]> anchors) {
        if (anchors.isEmpty()) {
            throw new IllegalArgumentException("no certificate given");
        }
        this.anchors = read(anchors);
    }

    /** Trusts these certificates, each DER. */
    public static TrustOptions of(List<byte[]> anchors) {
        return new TrustOptions(anchors);
    }

    /** Trusts the certificates in PEM text. */
    public static TrustOptions ofPem(String anchors) {
        return new TrustOptions(Asn1.pemBlocks(anchors).stream().filter(b -> b.label().equals("CERTIFICATE"))
                .map(Asn1.PemBlock::der).toList());
    }

    private static List<CertificateInfo> read(List<byte[]> certificates) {
        List<CertificateInfo> out = new ArrayList<>();
        for (byte[] der : certificates) {
            out.add(CertificateInfo.fromDer(der));
        }
        return out;
    }

    /** Certificates that can be on the way to a trusted one, each DER, besides those that the document has. */
    public TrustOptions certificates(List<byte[]> certificates) {
        this.certificates = read(certificates);
        return this;
    }

    /** OCSP responses (RFC 6960), each DER, besides those that the document has. */
    public TrustOptions ocspResponses(List<byte[]> responses) {
        this.ocspResponses = List.copyOf(responses);
        return this;
    }

    /** Certificate revocation lists (RFC 5280), each DER, besides those that the document has. */
    public TrustOptions crls(List<byte[]> lists) {
        this.crls = List.copyOf(lists);
        return this;
    }

    /** The time for which to check, if no time stamp shows that the signature is older; the present by default. */
    public TrustOptions time(OffsetDateTime time) {
        this.time = time;
        return this;
    }

    /** Lets certificates, answers and signatures made with SHA-1 count, for old documents; they do not by default. */
    public TrustOptions allowSha1(boolean allow) {
        this.allowSha1 = allow;
        return this;
    }
}
