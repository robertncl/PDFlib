package io.github.robertncl.pdflib;

/** The document is encrypted and the password given does not open it. */
public class PdfPasswordException extends PdfException {

    private static final long serialVersionUID = 1L;

    public PdfPasswordException(String message) {
        super(message);
    }
}
