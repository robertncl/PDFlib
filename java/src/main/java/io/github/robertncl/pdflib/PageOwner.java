package io.github.robertncl.pdflib;

import java.util.List;

/** What a {@link Page}'s drawing methods need from the document it belongs to. */
interface PageOwner {

    /** The resource name for a font, the same for every page of the owner; {@code text} is drawn with it. */
    default String fontResource(Font font, String text) {
        return fontResource(font, text, null);
    }

    /** As above; {@code lines} are those the text was broken into, or null. */
    String fontResource(Font font, String text, List<TextLine> lines);

    /** The resource name for an image, the same for every page of the owner. */
    String imageResource(Image image);

    /** Throws IllegalArgumentException unless {@code page} belongs to this owner and can be linked to. */
    void checkPage(Page page);

    /** Throws IllegalArgumentException if the owner already has a field called {@code name}; else takes it. */
    void claimFieldName(String name);

    /** Whether it is tagged, and the structure elements made so far. */
    Structure.Tags tags();
}
