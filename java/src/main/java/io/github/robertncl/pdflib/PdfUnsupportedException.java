package io.github.robertncl.pdflib;

/** The file uses a feature this version of pdflib does not support yet. */
public class PdfUnsupportedException extends PdfException {

    private static final long serialVersionUID = 1L;

    public PdfUnsupportedException(String message) {
        super(message);
    }
}
