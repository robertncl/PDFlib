package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/** The {@code null} object (7.3.9). */
public final class PdfNull extends PdfObject {

    public static final PdfNull INSTANCE = new PdfNull();

    private PdfNull() {
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, "null");
    }

    @Override
    public String toString() {
        return "null";
    }
}
