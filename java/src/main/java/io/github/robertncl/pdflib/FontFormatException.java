package io.github.robertncl.pdflib;

/** The bytes are not a TrueType font this library can embed. */
public class FontFormatException extends IllegalArgumentException {

    public FontFormatException(String message) {
        super(message);
    }
}
