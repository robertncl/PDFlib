package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/** A boolean object (7.3.2). */
public final class PdfBoolean extends PdfObject {

    public static final PdfBoolean TRUE = new PdfBoolean(true);
    public static final PdfBoolean FALSE = new PdfBoolean(false);

    private final boolean value;

    private PdfBoolean(boolean value) {
        this.value = value;
    }

    public static PdfBoolean of(boolean value) {
        return value ? TRUE : FALSE;
    }

    public boolean getValue() {
        return value;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, value ? "true" : "false");
    }

    @Override
    public String toString() {
        return Boolean.toString(value);
    }
}
