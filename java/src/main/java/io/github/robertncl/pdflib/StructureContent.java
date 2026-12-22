package io.github.robertncl.pdflib;

/**
 * Marked content of a {@link StructureElement}.
 *
 * @param page the page (a zero-based index), or null if it is no page of the document
 * @param mcid the content's MCID there
 * @param form the object number of the form XObject it is in; 0 for the page itself
 */
public record StructureContent(Integer page, long mcid, int form) implements StructureKid {
}
