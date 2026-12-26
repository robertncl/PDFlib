package io.github.robertncl.pdflib;

import java.util.HashMap;
import java.util.Map;

/**
 * The text that glyph names stand for, by the rules of the Adobe Glyph List Specification: the
 * names in the list, those of ligatures ({@code f_i}) and variants ({@code a.sc}) made of them,
 * and names such as {@code uni0041} and {@code u1F600}.
 */
final class GlyphNames {

    /**
     * Each glyph shown can ask for its name again, so longer names than PDF has (Annex C), and those
     * with more parts that are not known, say nothing. In real files names have up to 20 characters
     * and one such part.
     */
    private static final int MAX_NAME = 127;
    private static final int MAX_UNKNOWN = 4;

    private GlyphNames() {
    }

    /** The UTF-16 units, in hexadecimal digits, of the names in the lists; made when first asked for. */
    private static final class Tables {
        static final Map<String, String> NAMES = read(GlyphList.NAMES);
        static final Map<String, String> DINGBATS = read(GlyphList.DINGBATS);

        private static Map<String, String> read(String[] lines) {
            Map<String, String> table = new HashMap<>();
            for (String line : lines) {
                String[] words = line.split(" ");
                for (int i = 0; i < words.length; i += 2) {
                    table.put(words[i], words[i + 1]);
                }
            }
            return table;
        }
    }

    /**
     * The text for a glyph name, or null if the name does not say. {@code dingbats} is whether the
     * font is ZapfDingbats, which has names of its own.
     */
    static String text(String name, boolean dingbats) {
        if (name.length() > MAX_NAME) {
            return null;
        }
        int dot = name.indexOf('.');
        StringBuilder text = new StringBuilder();
        int unknown = 0;
        // 'a.sc' is a variant of 'a', and 'f_i' two letters in one glyph.
        for (String part : (dot < 0 ? name : name.substring(0, dot)).split("_")) {
            if (part.isEmpty()) {
                continue;
            }
            int before = text.length();
            String units = dingbats ? Tables.DINGBATS.get(part) : null;
            if (units == null) {
                units = Tables.NAMES.get(part);
            }
            if (units == null && part.startsWith("uni")) {
                units = part.substring(3);
            }
            if (units != null) {
                addUnits(text, units);
            } else if (part.startsWith("u") && part.length() >= 5 && part.length() <= 7) {
                int point = hex(part, 1, part.length(), false);
                if (point >= 0 && point <= 0x10FFFF && !(point >= 0xD800 && point <= 0xDFFF)) {
                    text.appendCodePoint(point);
                }
            }
            if (text.length() == before && ++unknown > MAX_UNKNOWN) {
                return null;
            }
        }
        return text.isEmpty() ? null : text.toString();
    }

    /** Adds the UTF-16 units that the digits give, if they are four each and no surrogates. */
    private static void addUnits(StringBuilder text, String digits) {
        int before = text.length();
        for (int i = 0; i < digits.length(); i += 4) {
            int unit = i + 4 <= digits.length() ? hex(digits, i, i + 4, true) : -1;
            if (unit < 0 || unit >= 0xD800 && unit <= 0xDFFF) {
                text.setLength(before);
                return;
            }
            text.append((char) unit);
        }
    }

    /** The number that hexadecimal digits give, or -1 if they are anything else; {@code small} ones may count too. */
    private static int hex(String text, int start, int end, boolean small) {
        int value = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            int digit = c >= '0' && c <= '9' ? c - '0' : c >= 'A' && c <= 'F' ? c - 'A' + 10
                    : small && c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
            if (digit < 0) {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }
}
