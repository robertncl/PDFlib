package io.github.robertncl.pdflib;

/** The file does not follow PDF syntax and could not be repaired. */
public class PdfSyntaxException extends PdfException {

    private static final long serialVersionUID = 1L;

    private final long offset;

    public PdfSyntaxException(String message) {
        super(message);
        this.offset = -1;
    }

    public PdfSyntaxException(String message, long offset) {
        super(message + " (at byte " + offset + ")");
        this.offset = offset;
    }

    private PdfSyntaxException(long offset, String wholeMessage) {
        super(wholeMessage);
        this.offset = offset;
    }

    /** An exception like one that had this message and this offset, or -1 for none. */
    static PdfSyntaxException again(String message, long offset) {
        return new PdfSyntaxException(offset, message);
    }

    /** The byte position where the problem was found, or -1 if unknown. */
    public long getOffset() {
        return offset;
    }
}
