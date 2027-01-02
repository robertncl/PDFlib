package io.github.robertncl.pdflib;

import java.math.BigInteger;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * An RFC 3161 time stamp token, and what checking it found.
 *
 * <p>{@code intact} means the token is for the data it stamps (its message imprint matches);
 * {@code valid} that it is intact and signed with the key of {@code certificate}, the time stamp
 * authority's. As for signatures, whether that authority deserves trust is for
 * {@link PdfReader#checkTrust}.
 *
 * @param time the time the authority stamped, in UTC, or null if the token cannot be read
 * @param authority the common name of the authority's certificate (or its subject), "" if unknown
 * @param policy the authority's policy, a dotted object identifier
 * @param digest the digest of the message imprint, or null if it is not supported
 * @param problem why the time stamp is not valid, or null if it is
 */
public record TimestampInfo(OffsetDateTime time, String authority, String policy, BigInteger serialNumber,
        String digest, boolean intact, boolean valid, String problem, List<CertificateInfo> certificates,
        CertificateInfo certificate) {
}
