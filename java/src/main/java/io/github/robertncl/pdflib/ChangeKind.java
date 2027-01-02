package io.github.robertncl.pdflib;

/** What a change to a document after it was signed is about: see {@link PdfReader#changesSince}. */
public enum ChangeKind {
    /** Validation data for the signatures (the DSS). */
    VALIDATION_DATA,
    /** A document time stamp was added. */
    TIMESTAMP,
    /** A signature was added, in a new field or an empty one. */
    SIGNATURE,
    /** A form field has another value. */
    FIELD_VALUE,
    /** A form field looks different, with the same value. */
    FIELD_APPEARANCE,
    /** A form field was added, removed or changed otherwise; a signed one in any way. */
    FIELD,
    /** An annotation was added, changed or removed. */
    ANNOTATION,
    /** The structure of a tagged document. */
    STRUCTURE,
    /** The title, author and other information on the document, or its version. */
    METADATA,
    /** What a page shows, or which pages there are. */
    PAGE,
    /** Something else of the document, such as its bookmarks, scripts or attachments. */
    OTHER
}
