package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * A name object (7.3.5), such as {@code /Type}. The name is given without the
 * leading slash. Its UTF-8 bytes are written, with any byte that is not a
 * regular printable character escaped as {@code #XX}. A name in a file can hold bytes that are not
 * UTF-8: each of those is one character from U+DC80 to U+DCFF in the value, a surrogate on its own,
 * and is written as the byte it was.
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

    /**
     * The value of the name with these bytes. Names are byte sequences, normally UTF-8 (7.3.5). A byte that is
     * not part of UTF-8 text becomes a surrogate, U+DC80 to U+DCFF, so that two names never become one and the
     * bytes can be written again.
     */
    static String decode(byte[] raw) {
        int i = 0;
        while (i < raw.length && raw[i] >= 0) {
            i++;
        }
        if (i == raw.length) {
            return new String(raw, StandardCharsets.ISO_8859_1);
        }
        StringBuilder out = new StringBuilder(raw.length);
        for (i = 0; i < raw.length;) {
            int length = sequence(raw, i);
            if (length == 0) {
                out.append((char) (0xDC00 | raw[i++] & 0xFF));
            } else {
                out.append(new String(raw, i, length, StandardCharsets.UTF_8));
                i += length;
            }
        }
        return out.toString();
    }

    /** How many bytes the UTF-8 character at {@code i} takes; 0 if there is none (RFC 3629, 4). */
    private static int sequence(byte[] raw, int i) {
        int first = raw[i] & 0xFF;
        if (first < 0x80) {
            return 1;
        }
        int length = first < 0xC2 ? 0 : first < 0xE0 ? 2 : first < 0xF0 ? 3 : first < 0xF5 ? 4 : 0;
        if (length == 0 || i + length > raw.length) {
            return 0;
        }
        int second = raw[i + 1] & 0xFF; // it also rules out long forms, surrogates and what is past U+10FFFF
        if (second < (first == 0xE0 ? 0xA0 : first == 0xF0 ? 0x90 : 0x80)
                || second > (first == 0xED ? 0x9F : first == 0xF4 ? 0x8F : 0xBF)) {
            return 0;
        }
        for (int k = 2; k < length; k++) {
            if ((raw[i + k] & 0xC0) != 0x80) {
                return 0;
            }
        }
        return length;
    }

    /** The bytes of the name with this value. */
    static byte[] encode(String value) {
        int at = kept(value, 0);
        if (at < 0) {
            return value.getBytes(StandardCharsets.UTF_8);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length());
        int from = 0;
        for (; at >= 0; from = at + 1, at = kept(value, from)) {
            out.writeBytes(value.substring(from, at).getBytes(StandardCharsets.UTF_8));
            out.write(value.charAt(at));
        }
        out.writeBytes(value.substring(from).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /** Where the first character from {@code i} on is that stands for a byte; -1 if there is none. */
    private static int kept(String value, int i) {
        for (; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                i++;
            } else if (c >= 0xDC80 && c <= 0xDCFF) {
                return i;
            }
        }
        return -1;
    }

    /** A name's value as text to show: as Latin-1 if its bytes are not UTF-8. */
    static String text(String value) {
        return kept(value, 0) < 0 ? value : new String(encode(value), StandardCharsets.ISO_8859_1);
    }

    private static boolean isPlain(int b) {
        return b >= 0x21 && b <= 0x7E && b != '#' && DELIMITERS.indexOf(b) < 0;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        out.write('/');
        for (byte raw : encode(value)) {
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
