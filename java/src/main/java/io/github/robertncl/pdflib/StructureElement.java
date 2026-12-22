package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * An element of a tagged document's structure tree (ISO 32000-1 14.7.2); see
 * {@link PdfReader#getStructure()}.
 *
 * @param type its type as the file names it
 * @param role the standard type the role map gives for that; the same if it is standard
 * @param title its title, or null
 * @param alt its alternate text, or null
 * @param actualText the text it stands for, or null
 * @param language its own language or that of what it is in, or null
 * @param id its ID, or null
 * @param attributes its attribute dictionaries (14.7.5), such as a table header's Scope
 * @param kids its elements, content and objects, in reading order
 */
public record StructureElement(String type, String role, String title, String alt, String actualText, String language,
        String id, List<PdfDictionary> attributes, List<StructureKid> kids) implements StructureKid {

    /** The elements among its kids. */
    public List<StructureElement> children() {
        List<StructureElement> out = new ArrayList<>();
        for (StructureKid kid : kids) {
            if (kid instanceof StructureElement element) {
                out.add(element);
            }
        }
        return out;
    }
}
