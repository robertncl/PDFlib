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
    private String text; // toText(), once worked out; the value never changes
    private String characters; // the same for characters()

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

    /** PDFDocEncoding (Annex D.3): Latin-1 except for these codes. */
    private static final char[] PDF_DOC = pdfDocEncoding();

    /** {@code text} in PDFDocEncoding, or null if it has a character that is not in it. */
    static byte[] pdfDoc(String text) {
        byte[] out = new byte[text.length()];
        for (int i = 0; i < out.length; i++) {
            int code = 0;
            while (code < 256 && (PDF_DOC[code] != text.charAt(i) || PDF_DOC[code] == '\ufffd')) {
                code++;
            }
            if (code == 256) {
                return null;
            }
            out[i] = (byte) code;
        }
        return out;
    }

    private static char[] pdfDocEncoding() {
        char[] table = new char[256];
        for (int i = 0; i < 256; i++) {
            table[i] = (char) i;
        }
        "\u02d8\u02c7\u02c6\u02d9\u02dd\u02db\u02da\u02dc".getChars(0, 8, table, 0x18);
        String upper = "\u2022\u2020\u2021\u2026\u2014\u2013\u0192\u2044\u2039\u203a\u2212\u2030\u201e\u201c\u201d"
                + "\u2018\u2019\u201a\u2122\ufb01\ufb02\u0141\u0152\u0160\u0178\u017d\u0131\u0142\u0153\u0161"
                + "\u017e\ufffd\u20ac";
        upper.getChars(0, upper.length(), table, 0x80);
        table[0x7F] = '\ufffd';
        table[0xAD] = '\ufffd';
        return table;
    }

    /**
     * Reads a text string (7.9.2.2): UTF-16BE or UTF-8 after a byte order mark, otherwise
     * PDFDocEncoding (Annex D.3). Bytes that are not valid become U+FFFD.
     *
     * <p>The text is worked out once and kept: in a file, many objects can refer to one string,
     * and each would otherwise get its own copy.
     */
    public String toText() {
        String found = text;
        if (found == null) {
            found = decodeText();
            text = found;
        }
        return found;
    }

    /** The bytes as characters, as in a URI; kept like {@link #toText()}. */
    String characters() {
        String found = characters;
        if (found == null) {
            found = new String(value, StandardCharsets.ISO_8859_1);
            characters = found;
        }
        return found;
    }

    private String decodeText() {
        if (value.length >= 2 && (value[0] & 0xFF) == 0xFE && (value[1] & 0xFF) == 0xFF) {
            return utf16(value, 2);
        }
        if (value.length >= 3 && (value[0] & 0xFF) == 0xEF && (value[1] & 0xFF) == 0xBB && (value[2] & 0xFF) == 0xBF) {
            return utf8(value, 3);
        }
        char[] chars = new char[value.length];
        for (int i = 0; i < value.length; i++) {
            chars[i] = PDF_DOC[value[i] & 0xFF];
        }
        return new String(chars);
    }

    /**
     * Decodes UTF-16BE that starts at {@code from}. Halves of surrogate pairs on their own and an odd
     * last byte become U+FFFD. (Java's own decoder drops the character after a first half, too.)
     */
    static String utf16(byte[] data, int from) {
        char[] chars = new char[(data.length - from + 1) / 2];
        for (int i = 0; i < chars.length; i++) {
            int pos = from + 2 * i;
            chars[i] = pos + 1 < data.length ? (char) ((data[pos] & 0xFF) << 8 | data[pos + 1] & 0xFF) : 0xFFFD;
        }
        for (int i = 0; i < chars.length; i++) {
            if (i + 1 < chars.length && Character.isSurrogatePair(chars[i], chars[i + 1])) {
                i++;
            } else if (Character.isSurrogate(chars[i])) {
                chars[i] = 0xFFFD;
            }
        }
        return new String(chars);
    }

    /**
     * Decodes UTF-8 that starts at {@code from}. Each byte of a half of a surrogate pair becomes U+FFFD.
     * (Java's own decoder gives one for all of them.)
     */
    static String utf8(byte[] data, int from) {
        byte[] bytes = Arrays.copyOfRange(data, from, data.length);
        for (int i = 0; i + 1 < bytes.length; i++) {
            if (bytes[i] == (byte) 0xED && (bytes[i + 1] & 0xFF) >= 0xA0) {
                bytes[i] = (byte) 0xFF; // as wrong, and taken on its own
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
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
