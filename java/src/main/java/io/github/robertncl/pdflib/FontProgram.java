package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * What the program of an embedded font says about the text of its characters, for codes on which
 * the PDF is silent (ISO 32000-1:2008, 9.6.6 and 9.10.2): the encoding and glyph names of a Type 1
 * font (Adobe Type 1 Font Format, chapter 2) or a CFF one (Adobe Technical Note 5176), and the
 * {@code cmap} and {@code post} tables of a TrueType or OpenType one (OpenType specification).
 *
 * <p>A program may be damaged, or claim more than it holds, so what cannot be read is just not
 * known, and the numbers of codes and glyphs that are read have limits.
 */
final class FontProgram {

    private static final int MAX_CODES = 1 << 17; // of a cmap table, its segments included
    private static final int MAX_TABLES = 256; // of a font
    private static final int MAX_ENCODING = 1 << 16; // bytes of a Type 1 font in which its encoding is, once it starts
    private static final int MAX_NAME = 127; // bytes; longer names say nothing (ISO 32000-1, Annex C)
    private static final int KEPT = 1 << 24; // about the bytes of memory for the programs that a document keeps
    static final int DAMAGED_WORK = 1 << 20; // for a program that cannot be decoded: how much of it was is not known
    private static final int ISO_ADOBE = 229; // glyphs in the charset of CFF fonts that write none

    /** The cmap subtables whose codes are characters of Unicode, by platform and encoding, the largest first. */
    private static final int[] UNICODE = {key(3, 10), key(0, 4), key(3, 1), key(0, 3), key(0, 2), key(0, 1), key(0, 0)};
    private static final int SYMBOL = key(3, 0);
    private static final int MACINTOSH = key(1, 0);

    /** Thrown where the data ends too early or cannot be right. Files choose how often, so it has no stack trace. */
    private static final class Damaged extends Exception {
        private static final long serialVersionUID = 1L;

        Damaged() {
            super(null, null, false, false);
        }
    }

    /** The names of glyphs, by their numbers. */
    private interface Names {
        String get(int glyph);
    }

    private int work; // how much reading it was, in codes, glyphs and words
    private int size = 1000; // about how many bytes of memory it takes
    // The encoding of a simple font: whether it is StandardEncoding, or the names of the glyphs by their codes, or the
    // numbers of the strings that are the names, or those of the glyphs.
    private boolean standard;
    private String[] codeNames;
    private int[] codeStrings;
    private int[] codeGlyphs;
    private int[] characters = {}; // of the glyphs, 0 if there is none
    private Names names;
    private char[] cids; // of the glyphs of a CFF font that has CIDs
    private char[] byCid; // the numbers of these glyphs

    FontProgram(byte[] data) {
        try {
            String start = new String(data, 0, Math.min(4, data.length), StandardCharsets.ISO_8859_1);
            if (start.equals("\0\1\0\0") || start.equals("true") || start.equals("OTTO") || start.equals("ttcf")) {
                readTables(data, start.equals("ttcf"));
            } else if (start.startsWith("\1")) {
                readCff(data);
            } else {
                readType1(data);
            }
        } catch (Damaged e) {
            // what was read before counts
        }
        if (cids != null && characters.length > 0) {
            byCid = new char[1 << 16];
            for (int glyph = cids.length - 1; glyph > 0; glyph--) {
                byCid[cids[glyph]] = (char) glyph;
            }
            size += 1 << 17;
        }
    }

    // text

    /** The text of a code of a simple font by the program's own encoding, or "" if it does not say. */
    String encoded(int code, boolean dingbats) {
        if (standard) {
            return character(EncodingData.STANDARD.charAt(code));
        }
        String name = codeNames != null ? codeNames[code] : null;
        if (name == null && codeStrings != null && codeStrings[code] >= 0) {
            name = ((CffNames) names).string(codeStrings[code]);
        }
        if (name != null) {
            String text = GlyphNames.text(name, dingbats);
            return text != null ? text : "";
        }
        return codeGlyphs != null ? known(codeGlyphs[code]) : "";
    }

    /**
     * The text of a character of a composite font, or "" if it is not known. {@code isGlyph} is
     * whether the character has the number of its glyph even if the program has CIDs.
     */
    String text(long cid, boolean isGlyph) {
        long glyph = cid;
        if (!isGlyph && byCid != null) {
            glyph = cid < byCid.length ? byCid[(int) cid] : 0;
        }
        String text = known(glyph);
        return text.isEmpty() ? character(point(glyph)) : text;
    }

    private int point(long glyph) {
        return glyph > 0 && glyph < characters.length ? characters[(int) glyph] : 0;
    }

    /** The text of a glyph, but not a character for private use: that says nothing to others. */
    private String known(long glyph) {
        int point = point(glyph);
        if (point != 0 && !isPrivate(point)) {
            return character(point);
        }
        String name = names != null && glyph > 0 && glyph <= 0xFFFF ? names.get((int) glyph) : null;
        String text = name != null ? GlyphNames.text(name, false) : null;
        return text != null ? text : "";
    }

    private static String character(int point) {
        return point != 0 ? Character.toString(point) : "";
    }

    private static boolean isPrivate(int point) {
        return point >= 0xE000 && point <= 0xF8FF || point >= 0xF0000;
    }

    /** Whether it is a part of Chinese characters, which looks like the character for it. */
    private static boolean isRadical(int point) {
        return point >= 0x2E80 && point <= 0x2FDF;
    }

    private static long number(byte[] data, long start, int size) throws Damaged {
        if (start < 0 || start + size > data.length) {
            throw new Damaged();
        }
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = value << 8 | (data[(int) start + i] & 0xFF);
        }
        return value;
    }

    // Type 1

    /**
     * Reads {@code /Encoding StandardEncoding def}, {@code /Encoding 256 array dup 65 /A put ... def},
     * or an array of names in brackets.
     */
    private void readType1(byte[] data) {
        int pos = encodingStart(data);
        if (pos < 0) {
            return;
        }
        int end = Math.min(data.length, pos + MAX_ENCODING);
        codeNames = new String[256];
        String a = ""; // the words before
        String b = "";
        String c = "";
        boolean listed = false;
        int count = 0;
        while (true) {
            while (pos < end && (data[pos] & 0xFF) <= 0x20) {
                pos++;
            }
            if (pos == end) {
                return;
            }
            int start = pos++;
            work++;
            if (data[start] == '%') {
                while (pos < end && data[pos] != '\r' && data[pos] != '\n') {
                    pos++;
                }
                continue;
            }
            if (data[start] == '/' || isRegular(data[start])) {
                while (pos < end && isRegular(data[pos])) {
                    pos++;
                }
            }
            String word = new String(data, start, pos - start, StandardCharsets.ISO_8859_1);
            count++;
            if (count == 1) {
                if (word.equals("StandardEncoding")) {
                    standard = true;
                    return;
                }
                listed = word.equals("[");
            } else if (listed ? word.equals("]") : word.equals("def") || word.equals("readonly")) {
                return;
            } else if (listed) {
                nameCode(count - 2, word);
            } else if (word.equals("put") && a.equals("dup")) {
                nameCode(integer(b), c);
            }
            a = b;
            b = c;
            c = word;
        }
    }

    /** Where the words after the first {@code /Encoding} start; -1 if there is none. */
    private static int encodingStart(byte[] data) {
        byte[] key = "/Encoding".getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i + key.length <= data.length; i++) {
            if (data[i] == '/' && Arrays.equals(data, i, i + key.length, key, 0, key.length)
                    && (i + key.length == data.length || !isRegular(data[i + key.length]))) {
                return i + key.length;
            }
        }
        return -1;
    }

    private static boolean isRegular(byte b) {
        return (b & 0xFF) > 0x20 && "()<>[]{}/%".indexOf(b) < 0;
    }

    private void nameCode(long code, String name) {
        if (code >= 0 && code <= 255 && name.startsWith("/") && name.length() <= 1 + MAX_NAME) {
            codeNames[(int) code] = PdfName.decode(name.substring(1).getBytes(StandardCharsets.ISO_8859_1));
            size += 100;
        }
    }

    /** A number, which may have a base before it as in {@code 8#101}; -1 if it is not one. */
    private static long integer(String word) {
        int mark = word.indexOf('#');
        if (mark > 2) {
            return -1;
        }
        long base = mark < 0 ? 10 : digits(word.substring(0, mark), 10);
        return base >= 2 && base <= 36 ? digits(word.substring(mark + 1), (int) base) : -1;
    }

    private static long digits(String word, int base) {
        long value = word.isEmpty() || word.length() > 8 ? -1 : 0;
        for (int i = 0; i < word.length() && value >= 0; i++) {
            int digit = word.charAt(i) < 0x80 ? Character.digit(word.charAt(i), base) : -1;
            value = digit < 0 ? -1 : value * base + digit;
        }
        return value;
    }

    // CFF

    private void readCff(byte[] data) throws Damaged {
        long fonts = indexEnd(data, number(data, 2, 1)); // the Top DICTs, after the names of the fonts
        Map<Integer, Integer> top = topDict(data, indexItem(data, fonts, 0));
        int glyphs = top.getOrDefault(17, 0) > 0 ? (int) number(data, top.get(17), 2) : 0;
        int charset = top.getOrDefault(15, 0);
        int encoding = top.getOrDefault(16, 0);
        char[] numbers = new char[charset == 0 && glyphs >= ISO_ADOBE ? ISO_ADOBE : 1];
        for (int i = 0; i < numbers.length; i++) { // of the strings that name the glyphs, or their CIDs
            numbers[i] = (char) i;
        }
        // Else the program has not all the glyphs of the charset it names, so which ones they are is not known.
        if (charset > 2) {
            numbers = charset(data, charset, glyphs);
        }
        work += numbers.length;
        size += 2 * numbers.length;
        if (top.containsKey(0x0C1E)) {
            cids = charset > 2 ? numbers : null;
            return;
        }
        CffNames own = new CffNames(data, indexEnd(data, fonts), numbers);
        names = own;
        size += own.strings.length;
        standard = encoding == 0;
        if (encoding > 1) {
            readCffEncoding(data, encoding, numbers);
        }
    }

    /** The numbers of the glyphs, which are given one by one, or in ranges with a count of one or two bytes. */
    private static char[] charset(byte[] data, int start, int glyphs) throws Damaged {
        char[] numbers = new char[Math.max(1, glyphs)];
        int known = 1;
        int size = (int) number(data, start, 1);
        long position = start + 1L;
        while (size <= 2 && known < glyphs && position + 2 + size <= data.length) {
            int first = (int) number(data, position, 2);
            int last = Math.min(first + (int) number(data, position + 2, size), 0xFFFF);
            for (int number = first; number <= last && known < glyphs; number++) {
                numbers[known++] = (char) number;
            }
            position += 2 + size;
        }
        return Arrays.copyOf(numbers, known);
    }

    private void readCffEncoding(byte[] data, int start, char[] numbers) throws Damaged {
        int kind = (int) number(data, start, 1);
        int count = (int) number(data, start + 1L, 1);
        if ((kind & 0x7F) > 1) {
            return;
        }
        codeStrings = new int[256];
        Arrays.fill(codeStrings, -1);
        boolean ranges = (kind & 0x7F) == 1;
        long position = start + 2L;
        int glyph = 1;
        for (int n = 0; n < count; n++) {
            int code = (int) number(data, position, 1);
            int left = ranges ? (int) number(data, position + 1, 1) : 0;
            position += ranges ? 2 : 1;
            for (int i = 0; i <= left && glyph + i < numbers.length && code + i <= 255; i++) {
                codeStrings[code + i] = numbers[glyph + i];
            }
            glyph += left + 1;
            work += left + 1;
        }
        if ((kind & 0x80) != 0) { // codes for glyphs that have others already
            count = (int) number(data, position, 1);
            for (int i = 0; i < count; i++) {
                int code = (int) number(data, position + 1 + 3L * i, 1);
                codeStrings[code] = (int) number(data, position + 2 + 3L * i, 2);
            }
        }
    }

    /** Where the INDEX at {@code start} ends. */
    private static long indexEnd(byte[] data, long start) throws Damaged {
        long count = number(data, start, 2);
        return count > 0 ? indexItem(data, start, count - 1)[1] : start + 2;
    }

    /** Where an item of an INDEX starts and ends. */
    private static long[] indexItem(byte[] data, long start, long i) throws Damaged {
        long count = number(data, start, 2);
        int size = (int) number(data, start + 2, 1);
        if (i >= count || size < 1 || size > 4) {
            throw new Damaged();
        }
        long base = start + 2 + (count + 1) * size;
        long first = base + number(data, start + 3 + i * size, size);
        long last = base + number(data, start + 3 + (i + 1) * size, size);
        if (first <= base || first > last || last > data.length) {
            throw new Damaged();
        }
        return new long[] {first, last};
    }

    /** The first operand of each operator, those of two bytes as 0x0C00 and the second one. Real numbers are 0. */
    private static Map<Integer, Integer> topDict(byte[] data, long[] item) throws Damaged {
        Map<Integer, Integer> entries = new HashMap<>();
        Integer first = null;
        int end = (int) item[1];
        for (int i = (int) item[0]; i < end; ) {
            int b = data[i++] & 0xFF;
            if (b <= 21) {
                if (b == 12) {
                    b = 0x0C00 | (int) number(data, i++, 1);
                }
                entries.put(b, first != null ? first : 0);
                first = null;
                continue;
            }
            int value = 0;
            if (b == 28) {
                value = (short) number(data, i, 2);
                i += 2;
            } else if (b == 29) {
                value = (int) number(data, i, 4);
                i += 4;
            } else if (b == 30) {
                while (i < end && (data[i] & 0x0F) != 0x0F && (data[i] & 0xF0) != 0xF0) {
                    i++;
                }
                i++;
            } else if (b >= 32 && b <= 246) {
                value = b - 139;
            } else if (b >= 247 && b <= 254) {
                value = (b - 247 & 3) * 256 + (int) number(data, i++, 1) + 108;
                value = b <= 250 ? value : -value;
            }
            if (first == null) {
                first = value;
            }
        }
        return entries;
    }

    /** The names of the glyphs of a CFF font. */
    private static final class CffNames implements Names {
        private final char[] numbers;
        final byte[] strings;

        CffNames(byte[] data, long strings, char[] numbers) throws Damaged {
            this.numbers = numbers;
            this.strings = Arrays.copyOfRange(data, (int) strings, (int) indexEnd(data, strings));
        }

        @Override
        public String get(int glyph) {
            return glyph < numbers.length ? string(numbers[glyph]) : null;
        }

        /** A string that all fonts have, or one of the font's own. */
        String string(int number) {
            if (number < EncodingData.CFF_NAMES.length) {
                return EncodingData.CFF_NAMES[number];
            }
            try {
                long[] item = indexItem(strings, 0, number - EncodingData.CFF_NAMES.length);
                int length = (int) (item[1] - item[0]);
                return length <= MAX_NAME
                        ? PdfName.decode(Arrays.copyOfRange(strings, (int) item[0], (int) item[1])) : null;
            } catch (Damaged e) {
                return null;
            }
        }
    }

    // TrueType and OpenType

    private void readTables(byte[] data, boolean isCollection) throws Damaged {
        long start = isCollection ? number(data, 12, 4) : 0;
        Map<String, byte[]> tables = new HashMap<>();
        long count = Math.min(number(data, start + 4, 2), MAX_TABLES);
        for (long entry = start + 12; count > 0 && entry + 16 <= data.length; entry += 16, count--) {
            String tag = new String(data, (int) entry, 4, StandardCharsets.ISO_8859_1);
            if ((tag.equals("CFF ") || tag.equals("post") || tag.equals("cmap")) && !tables.containsKey(tag)) {
                long from = Math.min(number(data, entry + 8, 4), data.length);
                long to = Math.min(from + number(data, entry + 12, 4), data.length);
                tables.put(tag, Arrays.copyOfRange(data, (int) from, (int) to));
            }
        }
        for (String tag : new String[] {"CFF ", "post", "cmap"}) {
            byte[] table = tables.get(tag);
            try {
                if (table != null && tag.equals("CFF ")) {
                    readCff(table);
                } else if (table != null && tag.equals("cmap")) {
                    readCmap(table);
                } else if (table != null && names == null) {
                    PostNames post = new PostNames(table);
                    names = post;
                    work += post.count;
                    size += post.table.length + 4 * post.count;
                }
            } catch (Damaged e) {
                // the other tables count
            }
        }
    }

    private static int key(int platform, int encoding) {
        return platform << 16 | encoding;
    }

    private void readCmap(byte[] table) throws Damaged {
        Map<Integer, Long> subtables = new HashMap<>();
        long count = Math.min(number(table, 2, 2), MAX_TABLES);
        for (long entry = 4; count > 0 && entry + 8 <= table.length; entry += 8, count--) {
            subtables.putIfAbsent((int) number(table, entry, 4), number(table, entry + 4, 4));
        }
        // The codes of a simple font (9.6.6.4). A symbol font has them from 0xF000 on, or as they are, or from 0xF100 or
        // 0xF200 on.
        codeGlyphs = new int[256];
        boolean isSymbol = false;
        if (subtables.containsKey(SYMBOL)) {
            Codes found = new Codes(table, subtables.get(SYMBOL));
            for (int i = 0; i < found.size; i++) {
                int code = found.codes[i];
                int high = code >> 8;
                if (high == 0xF0 || (high == 0 || high == 0xF1 || high == 0xF2) && codeGlyphs[code & 0xFF] == 0) {
                    codeGlyphs[code & 0xFF] = found.glyphs[i];
                    isSymbol = true;
                }
            }
            work += found.count;
        }
        if (subtables.containsKey(MACINTOSH) && !isSymbol) {
            Codes found = new Codes(table, subtables.get(MACINTOSH));
            for (int i = 0; i < found.size; i++) {
                if (found.codes[i] <= 0xFF) {
                    codeGlyphs[found.codes[i]] = found.glyphs[i];
                }
            }
            work += found.count;
        }
        int[] keys = Arrays.copyOf(UNICODE, UNICODE.length + 2);
        keys[UNICODE.length] = SYMBOL;
        keys[UNICODE.length + 1] = MACINTOSH;
        for (int key : keys) {
            if (subtables.containsKey(key) && characters.length == 0) {
                readCharacters(new Codes(table, subtables.get(key)), key == MACINTOSH);
            }
        }
        size += 4 * characters.length;
    }

    /** Takes the first character of each glyph, but one that others stand for only if there is no other. */
    private void readCharacters(Codes found, boolean isMacintosh) {
        int[] points = {};
        int length = 0;
        for (int i = 0; i < found.size; i++) {
            int code = found.codes[i];
            int glyph = found.glyphs[i];
            if (isMacintosh) {
                code = code <= 0xFF ? EncodingData.MAC_ROMAN.charAt(code) : 0;
            }
            if (code < 0x20 || code >= 0x7F && code < 0xA0 || code >= 0xD800 && code <= 0xDFFF || (code & 0xFFFE) == 0xFFFE) {
                continue;
            }
            if (glyph >= points.length) {
                points = Arrays.copyOf(points, Math.max(glyph + 1, 2 * points.length));
            }
            if (points[glyph] == 0 || isRadical(points[glyph]) && !isRadical(code) && !isPrivate(code)) {
                points[glyph] = code;
                length = Math.max(length, glyph + 1);
            }
        }
        characters = Arrays.copyOf(points, length);
        work += found.count;
    }

    /** The codes of a cmap subtable that have a glyph, in order, with its number. */
    private static final class Codes {
        int[] codes = new int[256];
        char[] glyphs = new char[256];
        int size;
        int count; // of all its codes and segments

        Codes(byte[] table, long start) {
            try {
                read(table, start);
            } catch (Damaged e) {
                // the codes before count
            }
        }

        private void add(int code, int glyph) throws Damaged {
            if (count == MAX_CODES) {
                throw new Damaged();
            }
            count++;
            if (glyph != 0) {
                if (size == codes.length) {
                    codes = Arrays.copyOf(codes, 4 * size);
                    glyphs = Arrays.copyOf(glyphs, 4 * size);
                }
                codes[size] = code;
                glyphs[size++] = (char) glyph;
            }
        }

        /** Each segment counts as a code. What overlaps the one before is left out. */
        private void read(byte[] table, long start) throws Damaged {
            int kind = (int) number(table, start, 2);
            long following = 0;
            if (kind == 0) {
                add(0, 0);
                for (int code = 0; code < 256; code++) {
                    add(code, (int) number(table, start + 6 + code, 1));
                }
            } else if (kind == 4) {
                long length = number(table, start + 6, 2) & ~1; // of each of the four lists
                long starts = start + 16 + length;
                for (long i = 0; i < length; i += 2) {
                    int first = (int) number(table, starts + i, 2);
                    int last = (int) number(table, start + 14 + i, 2);
                    int delta = (int) number(table, starts + length + i, 2);
                    long place = starts + 2 * length + i;
                    int offset = (int) number(table, place, 2);
                    add(0, 0);
                    for (int code = (int) Math.max(first, following); code <= last; code++) {
                        long at = place + offset + 2L * (code - first);
                        int glyph = offset == 0 ? code : at + 2 <= table.length ? (int) number(table, at, 2) : 0;
                        add(code, glyph != 0 || offset == 0 ? glyph + delta & 0xFFFF : 0);
                    }
                    following = Math.max(following, last + 1);
                }
            } else if (kind == 6) {
                int first = (int) number(table, start + 6, 2);
                int length = (int) number(table, start + 8, 2);
                add(0, 0);
                for (int i = 0; i < length; i++) {
                    add(first + i, (int) number(table, start + 10 + 2L * i, 2));
                }
            } else if (kind == 12) {
                long groups = number(table, start + 12, 4);
                for (long i = 0; i < groups; i++) {
                    long first = number(table, start + 16 + 12 * i, 4);
                    long last = number(table, start + 20 + 12 * i, 4);
                    long glyph = number(table, start + 24 + 12 * i, 4);
                    add(0, 0);
                    long end = Math.min(Math.min(last, 0x10FFFF), first + 0xFFFF - glyph);
                    for (long code = Math.max(first, following); code <= end; code++) {
                        add((int) code, (int) (glyph + code - first));
                    }
                    following = Math.max(following, last + 1);
                }
            }
        }
    }

    /** The names of the glyphs in a {@code post} table. */
    private static final class PostNames implements Names {
        final byte[] table;
        private final int glyphs;
        private final int[] places; // of the names that are not in the Macintosh order
        final int count; // of these

        PostNames(byte[] data) throws Damaged {
            glyphs = data.length >= 4 && number(data, 0, 4) == 0x20000 ? (int) number(data, 32, 2) : 0;
            int[] found = new int[glyphs];
            int known = 0;
            int place = 34 + 2 * glyphs;
            while (place < data.length && known < glyphs) {
                found[known++] = place;
                place += 1 + (data[place] & 0xFF);
            }
            count = known;
            places = Arrays.copyOf(found, known);
            table = Arrays.copyOf(data, Math.min(place, data.length));
        }

        @Override
        public String get(int glyph) {
            try {
                if (glyph >= glyphs || 36 + 2 * glyph > table.length) {
                    return null;
                }
                int i = (int) number(table, 34 + 2L * glyph, 2);
                if (i < EncodingData.MAC_NAMES.length) {
                    return EncodingData.MAC_NAMES[i];
                }
                i -= EncodingData.MAC_NAMES.length;
                if (i >= count) {
                    return null;
                }
                int start = places[i] + 1;
                int end = Math.min(start + (table[places[i]] & 0xFF), table.length);
                return PdfName.decode(Arrays.copyOfRange(table, start, end));
            } catch (Damaged e) {
                return null;
            }
        }
    }

    /**
     * The font programs of a document, kept from page to page, as most pages have the same fonts.
     * Only streams are kept, whose data cannot change unnoticed.
     */
    static final class Kept {
        /** The program in a stream, or null if it cannot be decoded, and how much work it was to read. */
        record Entry(byte[] raw, FontProgram program, int work) {
        }

        private final PdfReader reader;
        private final Map<PdfStream, Entry> entries = new IdentityHashMap<>();
        private int size;

        Kept(PdfReader reader) {
            this.reader = reader;
        }

        Entry get(PdfStream stream) {
            Entry entry = entries.get(stream);
            if (entry != null && entry.raw() == stream.raw()) {
                return entry;
            }
            try {
                byte[] data = reader.decodeStream(stream);
                FontProgram program = new FontProgram(data);
                entry = new Entry(stream.raw(), program, data.length / 32 + program.work + program.size / 16);
            } catch (PdfException e) {
                entry = new Entry(stream.raw(), null, DAMAGED_WORK);
            }
            int added = entry.program() != null ? entry.program().size : 100;
            if (size + added > KEPT) {
                entries.clear();
                size = 0;
            }
            if (added <= KEPT) {
                entries.put(stream, entry);
                size += added;
            }
            return entry;
        }
    }
}
