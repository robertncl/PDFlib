package io.github.robertncl.pdflib;

/**
 * A layer (optional content group, ISO 32000-1 8.11) of a file, as {@link PdfReader#getLayers()}
 * reads it.
 *
 * @param name the name the viewer shows
 * @param visible whether the viewer shows it when the document opens (by the default configuration)
 * @param locked whether the user is stopped from showing or hiding it
 * @param printable whether it is printed (its Print usage), or null if the file does not say
 * @param parent the index, in the list {@link PdfReader#getLayers()} returns, of the layer this one
 *     is nested under in the viewer's list, or null
 */
public record LayerInfo(String name, boolean visible, boolean locked, Boolean printable, Integer parent) {

    /** A layer that is neither locked nor nested, with no Print usage. */
    public LayerInfo(String name, boolean visible) {
        this(name, visible, false, null, null);
    }
}
