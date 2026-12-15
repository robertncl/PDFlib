package io.github.robertncl.pdflib;

/**
 * The document was opened with its user password, and its permissions (ISO 32000-1, 7.6.3.2,
 * Table 22) do not allow the change. The owner password allows any.
 */
public class PdfPermissionException extends PdfException {

    private static final long serialVersionUID = 1L;

    public PdfPermissionException(String message) {
        super(message);
    }
}
