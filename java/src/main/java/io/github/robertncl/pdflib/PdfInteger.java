package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/** An integer object (7.3.3). */
public final class PdfInteger extends PdfObject {

    private final long value;

    public PdfInteger(long value) {
        this.value = value;
    }

    public long getValue() {
        return value;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, Long.toString(value));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfInteger && ((PdfInteger) other).value == value;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
