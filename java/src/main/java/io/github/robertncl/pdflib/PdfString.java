package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A string object (7.3.4): a sequence of bytes. It is written as a literal
 * string {@code (...)}, or as a hexadecimal string {@code <...>} when
 * {@code hex} is true.
 */
public final class PdfString extends PdfObject {

    private static final byte[] HEX_DIGITS = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);

    private final byte[] value;
    private final boolean hex;

    public PdfString(byte[] value) {
        this(value, false);
    }

    public PdfString(byte[] value, boolean hex) {
        this.value = value.clone();
        this.hex = hex;
    }

    /**
     * Makes a text string (7.9.2.2). ASCII text is stored as is, since ASCII is
     * a subset of PDFDocEncoding; any other text is stored as UTF-16BE with a
     * byte order mark.
     */
    public static PdfString text(String text) {
        boolean ascii = text.chars().allMatch(c -> c < 0x80);
        if (ascii) {
            return new PdfString(text.getBytes(StandardCharsets.US_ASCII));
        }
        byte[] utf16 = text.getBytes(StandardCharsets.UTF_16BE);
        byte[] bytes = new byte[utf16.length + 2];
        bytes[0] = (byte) 0xFE;
        bytes[1] = (byte) 0xFF;
        System.arraycopy(utf16, 0, bytes, 2, utf16.length);
        return new PdfString(bytes);
    }

    public byte[] getValue() {
        return value.clone();
    }

    public boolean isHex() {
        return hex;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        if (hex) {
            out.write('<');
            for (byte b : value) {
                out.write(HEX_DIGITS[(b >> 4) & 0xF]);
                out.write(HEX_DIGITS[b & 0xF]);
            }
            out.write('>');
            return;
        }
        out.write('(');
        for (byte b : value) {
            switch (b) {
                case '\\': writeAscii(out, "\\\\"); break;
                case '(': writeAscii(out, "\\("); break;
                case ')': writeAscii(out, "\\)"); break;
                case '\n': writeAscii(out, "\\n"); break;
                case '\r': writeAscii(out, "\\r"); break;
                case '\t': writeAscii(out, "\\t"); break;
                case '\b': writeAscii(out, "\\b"); break;
                case '\f': writeAscii(out, "\\f"); break;
                default: out.write(b);
            }
        }
        out.write(')');
    }

    /** Literal and hex forms are two spellings of the same string, so they are equal. */
    @Override
    public boolean equals(Object other) {
        return other instanceof PdfString && Arrays.equals(((PdfString) other).value, value);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        return new String(toBytes(), StandardCharsets.ISO_8859_1);
    }
}
