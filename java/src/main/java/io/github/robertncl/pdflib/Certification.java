package io.github.robertncl.pdflib;

/**
 * What a certification signature lets others change in the document (the DocMDP transform, ISO
 * 32000-1, 12.8.2.2, Table 254). Each allows what the ones before it do.
 */
public enum Certification {
    /** Nothing; validation data and document time stamps can still be added. */
    NO_CHANGES,
    /** Forms can be filled in, and the document signed. */
    FORM_FILLING,
    /** That, and annotations added, changed and deleted. */
    ANNOTATIONS
}
