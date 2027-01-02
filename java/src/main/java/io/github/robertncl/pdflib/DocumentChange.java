package io.github.robertncl.pdflib;

/**
 * Something that changed in a document after it was signed: see {@link PdfReader#changesSince}.
 *
 * @param action {@code "added"}, {@code "changed"} or {@code "removed"}
 * @param name the full name of the field, the type of the annotation, or the entry of the document's
 *     catalog or trailer, such as {@code Outlines}; "" for a page
 * @param page the index of the page it is on, or null
 * @param allowed whether the document's certification and the signature's field lock allow it. Without
 *     a certification, as if it allowed the most that one can: {@link Certification#ANNOTATIONS}
 */
public record DocumentChange(ChangeKind kind, String action, String name, Integer page, boolean allowed) {
}
