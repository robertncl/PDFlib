package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A name object (7.3.5), such as {@code /Type}. The name is given without the
 * leading slash. Its UTF-8 bytes are written, with any byte that is not a
 * regular printable character escaped as {@code #XX}.
 */
public final class PdfName extends PdfObject {

    private static final String DELIMITERS = "()<>[]{}/%";
    private static final String HEX = "0123456789ABCDEF";

    private final String value;

    public PdfName(String value) {
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("a PDF name cannot contain a null byte");
        }
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    private static boolean isPlain(int b) {
        return b >= 0x21 && b <= 0x7E && b != '#' && DELIMITERS.indexOf(b) < 0;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        out.write('/');
        for (byte raw : value.getBytes(StandardCharsets.UTF_8)) {
            int b = raw & 0xFF;
            if (isPlain(b)) {
                out.write(b);
            } else {
                out.write('#');
                out.write(HEX.charAt(b >> 4));
                out.write(HEX.charAt(b & 0xF));
            }
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfName && ((PdfName) other).value.equals(value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return "/" + value;
    }
}
