package io.github.robertncl.pdflib;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * A signature of a document, and what checking it found.
 *
 * <p>{@code valid} means the signed bytes are unchanged ({@code intact}) and the signature was made
 * with the key of {@code signerCertificate}; it says nothing about whether that certificate deserves
 * trust. {@code coversDocument} is false when the file was changed after signing, by an incremental
 * update: the signature then covers an earlier version, {@code signedLength} bytes long.
 *
 * @param name the signature field's full name
 * @param signer the signer's common name, or "" if the signer's certificate is not in the signature
 * @param signingTime the time in the signature dictionary's M entry, or null
 * @param problem why the signature is not valid, or null if it is
 * @param timestamp the time stamp of the signature (PAdES B-T), or, for a document time stamp
 *     ({@code subFilter} {@code ETSI.RFC3161}), the time stamp itself; null if there is none
 * @param certification what the signature lets others change, if it is the document's certification
 *     signature, or null
 * @param digest what hashed the signed bytes: {@code "SHA-256"}, {@code "SHA-1"} (not safe any more)...; null if it is
 *     not supported or the signature cannot be read
 * @param lock the fields that the signature locks, or null if it locks none
 */
public record SignatureInfo(String name, String signer, OffsetDateTime signingTime, String reason, String location,
        String contactInfo, String subFilter, List<Long> byteRange, long signedLength, boolean coversDocument,
        boolean intact, boolean valid, String problem, List<CertificateInfo> certificates,
        CertificateInfo signerCertificate, TimestampInfo timestamp, Certification certification, String digest,
        FieldLock lock) {
}
