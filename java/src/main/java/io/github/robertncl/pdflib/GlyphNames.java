package io.github.robertncl.pdflib;

import java.util.Arrays;

/**
 * The text that glyph names stand for: those of the standard encodings (ISO 32000-1:2008, Annex
 * D), and names such as {@code uni0041} and {@code u1F600}.
 */
final class GlyphNames {

    private static final int MAX_UNITS = 256; // of UTF-16 in a name that starts with "uni"

    private GlyphNames() {
    }

    /** The text for a glyph name, or null if the name does not say. */
    static String text(String name) {
        int index = Arrays.binarySearch(EncodingData.NAMES, name);
        if (index >= 0) {
            return Character.toString(EncodingData.NAME_CODES[index]);
        }
        int dot = name.indexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot); // 'a.sc' is a variant of 'a'
        if (dot >= 0) {
            index = Arrays.binarySearch(EncodingData.NAMES, base);
            if (index >= 0) {
                return Character.toString(EncodingData.NAME_CODES[index]);
            }
        }
        int length = base.length();
        if (base.startsWith("uni") && length >= 7 && (length - 3) % 4 == 0 && length <= 3 + 4 * MAX_UNITS) {
            StringBuilder chars = new StringBuilder();
            for (int i = 3; i < length; i += 4) {
                int value = hex(base, i, i + 4);
                if (value < 0 || value >= 0xD800 && value <= 0xDFFF) {
                    return null;
                }
                chars.append((char) value);
            }
            return chars.toString();
        }
        if (base.startsWith("u") && length >= 5 && length <= 7) {
            int value = hex(base, 1, length);
            if (value >= 0 && value <= 0x10FFFF && !(value >= 0xD800 && value <= 0xDFFF)) {
                return Character.toString(value);
            }
        }
        return null;
    }

    /** The number that upper case hexadecimal digits give, or -1 if they are anything else. */
    private static int hex(String text, int start, int end) {
        int value = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            int digit = c >= '0' && c <= '9' ? c - '0' : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
            if (digit < 0) {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }
}
