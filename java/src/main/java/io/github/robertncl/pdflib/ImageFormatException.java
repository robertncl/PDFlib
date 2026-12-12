package io.github.robertncl.pdflib;

/** The bytes are not a JPEG or PNG image this library can read. */
public class ImageFormatException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public ImageFormatException(String message) {
        super(message);
    }
}
