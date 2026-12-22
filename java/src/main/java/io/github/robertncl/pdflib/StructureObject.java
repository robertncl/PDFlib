package io.github.robertncl.pdflib;

/**
 * An object in a {@link StructureElement}, such as an annotation.
 *
 * @param page the page it is on (a zero-based index), or null
 * @param dictionary its dictionary
 */
public record StructureObject(Integer page, PdfDictionary dictionary) implements StructureKid {
}
