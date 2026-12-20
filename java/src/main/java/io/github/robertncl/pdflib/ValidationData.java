package io.github.robertncl.pdflib;

import java.util.List;

/**
 * What a document's security store (DSS; ISO 32000-2, 12.8.4.3) holds for long-term validation
 * of its signatures (PAdES B-LT): certificates, OCSP responses (RFC 6960) and certificate
 * revocation lists (RFC 5280), each as DER, in the order the DSS lists them, without repeats.
 * Certificates that cannot be read are left out. See {@link PdfReader#getValidationData()} and
 * {@link Editor#addValidationData}.
 */
public record ValidationData(List<CertificateInfo> certificates, List<byte[]> ocspResponses, List<byte[]> crls) {

    public ValidationData {
        certificates = List.copyOf(certificates);
        ocspResponses = List.copyOf(ocspResponses);
        crls = List.copyOf(crls);
    }
}
