package io.github.robertncl.pdflib;

/** Base class of every error pdflib raises about a PDF file. */
public class PdfException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PdfException(String message) {
        super(message);
    }
}
