package io.github.robertncl.pdflib;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Whether the certificate of a signature deserves trust: what {@link PdfReader#checkTrust} finds.
 *
 * @param trusted the signature is valid, its certificate leads to one that the application trusts, all of them were
 *     in force at {@code time}, and none is known to have been revoked; an application that asks for proof of that
 *     looks at {@code revocation} too
 * @param problem why it is not trusted, or null
 * @param time the time for which the certificates were checked, in UTC: that of a trusted time stamp, or the present
 * @param proven whether a trusted time stamp shows that the signature existed at {@code time}
 * @param timestampProblem why a time stamp was not used, or null
 * @param chain the certificates from the signer's to the trusted one; empty if it was not reached
 * @param unchecked those certificates of the chain of which it is not known whether they were revoked: their
 *     {@code ocspUrls} and {@code crlUrls} say where to ask
 */
public record TrustInfo(boolean trusted, String problem, OffsetDateTime time, boolean proven, String timestampProblem,
        List<CertificateInfo> chain, Revocation revocation, List<CertificateInfo> unchecked) {

    public TrustInfo {
        chain = List.copyOf(chain);
        unchecked = List.copyOf(unchecked);
    }
}
