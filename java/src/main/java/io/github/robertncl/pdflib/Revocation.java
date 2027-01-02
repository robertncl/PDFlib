package io.github.robertncl.pdflib;

/** What the OCSP responses and revocation lists at hand say of a chain of certificates: see {@link TrustInfo}. */
public enum Revocation {
    /** None of them was revoked at the time of the signature. */
    GOOD,
    /** One was. */
    REVOKED,
    /** For one or more there is nothing at hand, or only what is too old. */
    UNKNOWN
}
