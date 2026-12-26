package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What extraction needs from a CMap (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each
 * code of a composite font has, which CIDs the codes stand for, and their text (ToUnicode). They
 * are in the file, or known by their names.
 *
 * <p>A CMap may map ranges of any length and any number of times over, so ranges are kept as they
 * are and looked up, not written out code by code. Codes are given by their {@link #key}.
 */
class CMap {

    /**
     * The most operations of a CMap that are read, with one more for every two objects in their
     * operands: room for 262,144 codes. The rest is left out.
     */
    static final int MAX_WORK = 1 << 18;
    private static final int KEPT = 1 << 18; // operations of the CMaps a document keeps from page to page
    private static final int MAX_TEXT = 512; // bytes of text a code may stand for (9.10.3)
    private static final int MAX_CODE_SPACES = 1000;
    private static final PdfName WMODE = new PdfName("WMode");

    final CodeSpaces spaces = new CodeSpaces();
    /** Whether text goes from top to bottom (its {@code WMode}). */
    boolean vertical;
    /** How much work reading it was: its operations, and one more for every two objects in them. */
    int work;
    // Text: single codes, by the place of what they stand for in a list, and ranges.
    private final Map<Long, Integer> singles = new HashMap<>();
    private final List<Object> texts = new ArrayList<>(); // byte[] or String
    private final List<TextRange> ranges = new ArrayList<>();
    private Ranges findRange;
    private final Map<Long, Long> cids = new HashMap<>();
    private final List<long[]> cidRanges = new ArrayList<>(); // the first and last code, and the CID of the first
    private Ranges findCid;
    private CMap base;

    /**
     * A range of codes, how long the list of texts was before it (the last entry for a code counts),
     * and what it stands for: an array, or bytes.
     */
    private record TextRange(long first, long last, int before, Object to) {
    }

    /** A code of {@code size} bytes as one number, which no code of another size has. */
    static long key(int size, long code) {
        return (long) size << 32 | code;
    }

    private static long key(byte[] code) {
        long value = 0;
        for (byte b : code) {
            value = value << 8 | (b & 0xFF);
        }
        return key(code.length, value);
    }

    /** Finds the range that holds a number. Where several do, the first one counts. */
    static final class Ranges {
        private long[] starts;
        private long[] ends;
        private int[] which;

        /** {@code ranges} have the first and last number of each, in order. */
        Ranges(List<long[]> ranges) {
            int count = ranges.size();
            starts = new long[count];
            ends = new long[count];
            which = new int[count];
            boolean apart = true;
            for (int i = 0; i < count; i++) {
                starts[i] = ranges.get(i)[0];
                ends[i] = ranges.get(i)[1];
                which[i] = i;
                apart &= i == 0 || ends[i - 1] < starts[i];
            }
            if (!apart) {
                divide(ranges);
            }
        }

        /** Cuts the numbers where a range starts or ends, and gives each piece to the first range that holds it. */
        private void divide(List<long[]> ranges) {
            long[] cuts = new long[2 * ranges.size()];
            for (int i = 0; i < ranges.size(); i++) {
                cuts[2 * i] = ranges.get(i)[0];
                cuts[2 * i + 1] = ranges.get(i)[1] + 1;
            }
            cuts = Arrays.stream(cuts).sorted().distinct().toArray();
            int[] owner = new int[cuts.length];
            Arrays.fill(owner, -1);
            int[] later = new int[cuts.length + 1]; // from a piece that has its range towards the next one that has none
            for (int i = 0; i < later.length; i++) {
                later[i] = i;
            }
            int pieces = 0;
            for (int range = 0; range < ranges.size(); range++) {
                int i = Arrays.binarySearch(cuts, ranges.get(range)[0]);
                int end = Arrays.binarySearch(cuts, ranges.get(range)[1] + 1);
                while (true) {
                    int free = i;
                    while (later[free] != free) {
                        free = later[free];
                    }
                    while (later[i] != free) {
                        int next = later[i];
                        later[i] = free;
                        i = next;
                    }
                    if (free >= end) {
                        break;
                    }
                    owner[free] = range;
                    later[free] = free + 1;
                    i = free + 1;
                    pieces++;
                }
            }
            starts = new long[pieces];
            ends = new long[pieces];
            which = new int[pieces];
            int k = 0;
            for (int i = 0; i < owner.length; i++) {
                if (owner[i] >= 0) {
                    starts[k] = cuts[i];
                    ends[k] = cuts[i + 1] - 1;
                    which[k++] = owner[i];
                }
            }
        }

        /** The place of the range that holds {@code number}, or -1. */
        int find(long number) {
            int i = Arrays.binarySearch(starts, number);
            if (i < 0) {
                i = -i - 2;
            }
            return i >= 0 && number <= ends[i] ? which[i] : -1;
        }
    }

    /** How many bytes each code has: as many as the code space range that holds it, byte by byte (9.7.6.2). */
    static final class CodeSpaces {
        private final List<byte[][]> ranges = new ArrayList<>();
        /** The size of all codes; 0 if they differ. */
        int only = 2;
        private Bits bits; // set at once, when it is first needed, as threads share the CMaps known by name

        /** For each place in a code and each byte, the ranges that have the byte there, as bits; and those of each size. */
        private record Bits(long[][][] having, long[][] sized) {
        }

        /** Adds the ranges of another CMap. */
        void include(CodeSpaces spaces) {
            for (byte[][] range : spaces.ranges) {
                add(range[0], range[1]);
            }
        }

        void add(byte[] low, byte[] high) {
            if (ranges.size() < MAX_CODE_SPACES) {
                ranges.add(new byte[][] {low, high});
                only = ranges.size() == 1 || only == low.length ? low.length : 0;
                bits = null;
            }
        }

        private Bits prepare() {
            int words = (ranges.size() + 63) / 64;
            long[][] sized = new long[5][words];
            long[][][] having = new long[4][256][words];
            for (int i = 0; i < ranges.size(); i++) {
                byte[] low = ranges.get(i)[0];
                byte[] high = ranges.get(i)[1];
                sized[low.length][i / 64] |= 1L << i;
                for (int place = 0; place < low.length; place++) {
                    for (int b = low[place] & 0xFF; b <= (high[place] & 0xFF); b++) {
                        having[place][b][i / 64] |= 1L << i;
                    }
                }
            }
            return new Bits(having, sized);
        }

        /** How many bytes the code at {@code data[pos]} has. */
        int size(byte[] data, int pos) {
            if (only != 0) {
                return only;
            }
            Bits known = bits;
            if (known == null) {
                known = prepare();
                bits = known;
            }
            long[][] sized = known.sized;
            long[] found = new long[sized[0].length]; // the ranges that have the bytes so far
            Arrays.fill(found, -1);
            for (int place = 0; place < 4 && pos + place < data.length; place++) {
                long[] now = known.having[place][data[pos + place] & 0xFF].clone();
                for (int i = 0; i < now.length; i++) {
                    now[i] &= found[i];
                }
                if (meet(now, sized[place + 1])) {
                    return place + 1;
                }
                if (!meet(now, now)) {
                    break;
                }
                found = now;
            }
            // Not in any range: the shortest of those that have the most bytes of it (9.7.6.3).
            int size = 1;
            while (!meet(found, sized[size])) {
                size++;
            }
            return size;
        }

        /** Whether a range is in both sets. */
        private static boolean meet(long[] a, long[] b) {
            for (int i = 0; i < a.length; i++) {
                if ((a[i] & b[i]) != 0) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Takes what this CMap does not give from another one (9.7.5.3), if there is one. */
    private void use(CMap other) {
        if (other != null && base == null) {
            base = other;
            spaces.include(other.spaces);
        }
    }

    /** The character collection of its CIDs, if it is known by the CMap's name, else null. */
    Cjk.Collection collection() {
        return base != null ? base.collection() : null;
    }

    static CMap parse(byte[] data) {
        return parse(data, null, false);
    }

    /**
     * Reads a CMap, which may be based on another one. {@code vertical} is what its dictionary says,
     * which counts if the CMap itself does not say it.
     */
    static CMap parse(byte[] data, CMap base, boolean vertical) {
        CMap cmap = new CMap();
        cmap.vertical = vertical;
        cmap.use(base);
        ContentReader content = new ContentReader(data);
        while (content.next()) {
            int work = cmap.work + 1 + content.size / 2;
            if (work > MAX_WORK) {
                break;
            }
            cmap.work = work;
            List<PdfObject> args = content.operands;
            switch (content.operator) {
                case "endcodespacerange" -> {
                    for (int i = 0; i + 1 < args.size(); i += 2) {
                        byte[] low = code(args.get(i));
                        byte[] high = code(args.get(i + 1));
                        if (low != null && high != null && low.length == high.length) {
                            cmap.spaces.add(low, high);
                        }
                    }
                }
                case "endbfchar" -> {
                    for (int i = 0; i + 1 < args.size(); i += 2) {
                        byte[] code = code(args.get(i));
                        Object text = args.get(i + 1) instanceof PdfString to ? to.getValue() : text(args.get(i + 1));
                        if (code != null && text != null) {
                            cmap.singles.put(key(code), cmap.texts.size());
                            cmap.texts.add(text);
                        }
                    }
                }
                case "endbfrange" -> {
                    for (int i = 0; i + 2 < args.size(); i += 3) {
                        byte[] low = code(args.get(i));
                        byte[] high = code(args.get(i + 1));
                        if (low != null && high != null) {
                            cmap.addRange(low, high, args.get(i + 2));
                        }
                    }
                }
                case "endcidchar" -> {
                    for (int i = 0; i + 1 < args.size(); i += 2) {
                        byte[] code = code(args.get(i));
                        if (code != null && isCid(args.get(i + 1))) {
                            cmap.cids.put(key(code), ((PdfInteger) args.get(i + 1)).getValue());
                        }
                    }
                }
                case "endcidrange" -> {
                    for (int i = 0; i + 2 < args.size(); i += 3) {
                        byte[] low = code(args.get(i));
                        byte[] high = code(args.get(i + 1));
                        if (low != null && high != null && low.length == high.length && isCid(args.get(i + 2))
                                && key(low) <= key(high)) {
                            cmap.cidRanges.add(new long[] {key(low), key(high), ((PdfInteger) args.get(i + 2)).getValue()});
                        }
                    }
                }
                case "usecmap" -> {
                    if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                        cmap.use(predefined(name.getValue()));
                    }
                }
                case "def" -> {
                    if (args.size() > 1 && WMODE.equals(args.get(args.size() - 2))
                            && args.get(args.size() - 1) instanceof PdfInteger mode) {
                        cmap.vertical = mode.getValue() != 0;
                    }
                }
                default -> {
                }
            }
        }
        return cmap;
    }

    private void addRange(byte[] low, byte[] high, PdfObject to) {
        // Only the last byte may vary within a range (9.10.3), but files have ranges of all kinds.
        long first = key(low);
        long last = key(high);
        if (low.length != high.length || first > last) {
            return;
        }
        if (to instanceof PdfArray array) {
            last = Math.min(last, first + array.size() - 1);
            if (first <= last) {
                ranges.add(new TextRange(first, last, texts.size(), array));
            }
        } else if (to instanceof PdfString string && string.getValue().length > 0) {
            ranges.add(new TextRange(first, last, texts.size(), string.getValue()));
        }
    }

    /**
     * The text of a code, or null if the CMap does not give it. Some CMaps give codes of another
     * size than those shown, such as one byte for fonts with two.
     */
    String text(int size, long code) {
        for (int other : new int[] {size, 1, 2, 3, 4}) {
            if (code >> 8 * other == 0) {
                String text = entry(key(other, code));
                if (text != null) {
                    String shown = text.replace("\0", ""); // U+0000 stands for a glyph without text
                    if (text.isEmpty() || !shown.isEmpty()) {
                        return shown;
                    }
                }
            }
        }
        return base != null ? base.text(size, code) : null;
    }

    /** The text of a code of a font that has this CMap as its encoding, or null: only predefined ones give it. */
    String encodedText(int size, long code) {
        return base != null && ownCid(key(size, code)) < 0 ? base.encodedText(size, code) : null;
    }

    private String entry(long key) {
        int single = singles.getOrDefault(key, -1);
        if (!ranges.isEmpty()) {
            if (findRange == null) {
                List<long[]> all = new ArrayList<>();
                for (int i = ranges.size() - 1; i >= 0; i--) { // the last one counts
                    all.add(new long[] {ranges.get(i).first(), ranges.get(i).last()});
                }
                findRange = new Ranges(all);
            }
            int which = findRange.find(key);
            if (which >= 0) {
                TextRange range = ranges.get(ranges.size() - 1 - which);
                if (range.before() > single) {
                    long offset = key - range.first();
                    String text = range.to() instanceof PdfArray array ? text(array.get((int) offset))
                            : advanced((byte[]) range.to(), offset);
                    if (text != null) {
                        return text;
                    }
                }
            }
        }
        return single >= 0 ? text(texts.get(single)) : null;
    }

    /** The CID of a code, or -1 if the CMap does not give it. */
    long cid(long key) {
        long cid = ownCid(key);
        return cid < 0 && base != null ? base.cid(key) : cid;
    }

    private long ownCid(long key) {
        Long cid = cids.get(key);
        if (cid != null) {
            return cid;
        }
        if (!cidRanges.isEmpty()) {
            if (findCid == null) {
                findCid = new Ranges(cidRanges);
            }
            int which = findCid.find(key);
            if (which >= 0) {
                return cidRanges.get(which)[2] + key - cidRanges.get(which)[0];
            }
        }
        // Some files have the operators for text in their encodings: these are then CIDs too.
        String text = entry(key);
        return text != null && !text.isEmpty() && text.length() == Character.charCount(text.codePointAt(0)) ? text.codePointAt(0) : -1;
    }

    /** Identity-H and Identity-V: codes of two bytes that are CIDs. */
    private static final class Identity extends CMap {
        Identity(boolean vertical) {
            this.vertical = vertical;
        }

        @Override
        long cid(long key) {
            return key & 0xFFFFFFFFL;
        }
    }

    /** The CMap for codes of two bytes that are CIDs. */
    static final CMap IDENTITY = new Identity(false);

    /** A CMap for Chinese, Japanese or Korean that is known by its name (9.7.5.2). */
    private static final class Predefined extends CMap {
        // UniJIS-UTF8-H, UniJIS-UTF16-H and UniJIS-UTF32-H have one table. Those with UCS2 in their names have
        // others, but files may have codes of four bytes for them too.
        private static final String[] UTF8 = {"00-7F", "C080-DFBF", "E08080-EFBFBF", "F0808080-F7BFBFBF"};
        private static final String[] UTF16 = {"0000-D7FF", "D800DC00-DBFFDFFF", "E000-FFFF"};

        private final Cjk.Table table;
        private final Cjk.Table plain;
        private final Cjk.Collection collection;
        private final int unit; // the bits of a unit, if the codes are the characters themselves in UTF-8, UTF-16 or UTF-32

        Predefined(String name, Cjk.Table table) {
            vertical = name.endsWith("V");
            this.table = table;
            // What a glyph for vertical writing means is what the horizontal one means: some arrows are drawn turned.
            plain = vertical && table.base != null ? table.base : table;
            collection = Cjk.collection(table.collection);
            unit = !name.startsWith("Uni") ? 0 : name.contains("UTF8") ? 8 : name.contains("UTF32") ? 32 : 16;
            for (String range : unit == 8 ? UTF8 : unit == 16 ? UTF16 : table.spaces) {
                String[] ends = range.split("-");
                spaces.add(HexFormat.of().parseHex(ends[0]), HexFormat.of().parseHex(ends[1]));
            }
        }

        @Override
        Cjk.Collection collection() {
            return collection;
        }

        /** The code of the character in Unicode, or the code itself; -1 if there is no such character. */
        private long character(int size, long code) {
            if (unit == 0) {
                return code;
            }
            long value = code;
            long least = 0;
            if (unit == 8 && size > 1) {
                value = code >> 8 * (size - 1) ^ 0xFF00 >> size & 0xFF; // without the ones that say how many bytes there are
                if (value >= 0x80 >> size) {
                    return -1;
                }
                for (int shift = 8 * (size - 2); shift >= 0; shift -= 8) {
                    if ((code >> shift & 0xC0) != 0x80) {
                        return -1;
                    }
                    value = value << 6 | code >> shift & 0x3F;
                }
                least = size == 2 ? 0x80 : size == 3 ? 0x800 : 0x10000;
            } else if (unit == 16 && size == 4) {
                if (code >> 26 != 0x36 || (code >> 10 & 0x3F) != 0x37) { // not two surrogates, a high and a low one
                    return -1;
                }
                value = 0x10000 + ((code >> 16 & 0x3FF) << 10 | code & 0x3FF);
            } else if (unit != 8 * size || unit == 8 && code >= 0x80) {
                return -1;
            }
            return value < least || value > 0x10FFFF || value >= 0xD800 && value <= 0xDFFF ? -1 : value;
        }

        @Override
        long cid(long key) {
            long code = character((int) (key >> 32), key & 0xFFFFFFFFL);
            return code >= 0 ? table.cid(code) : -1;
        }

        /** The text of a code: the character that it is or that its CID stands for, or U+FFFD if there is none. */
        @Override
        String encodedText(int size, long code) {
            long character = character(size, code);
            if (character < 0) {
                return "\uFFFD";
            }
            String itself = unit != 0 ? Character.toString((int) character) : "\uFFFD";
            boolean isPrivate = character >= 0xE000 && character <= 0xF8FF || character >= 0xF0000;
            if (unit != 0 && character >= 32 && !isPrivate) {
                return itself;
            }
            String text = collection != null ? collection.text(plain.cid(character)) : "";
            return text.isEmpty() ? itself : text;
        }
    }

    private static final Map<String, CMap> PREDEFINED = new ConcurrentHashMap<>(
            Map.of("Identity-H", IDENTITY, "Identity-V", new Identity(true)));

    /** The predefined CMap with this name (9.7.5.2, Table 118), or null if there is none. */
    static CMap predefined(String name) {
        CMap cmap = PREDEFINED.get(name);
        if (cmap == null) {
            Cjk.Table table = Cjk.table(name.replace("UTF8", "UTF32").replace("UTF16", "UTF32"));
            if (table != null) {
                cmap = new Predefined(name, table);
                PREDEFINED.put(name, cmap);
            }
        }
        return cmap;
    }

    /** The bytes of a code, or null if this is not one. */
    private static byte[] code(PdfObject obj) {
        byte[] value = obj instanceof PdfString string ? string.getValue() : null;
        return value != null && value.length >= 1 && value.length <= 4 ? value : null;
    }

    private static boolean isCid(PdfObject obj) {
        return obj instanceof PdfInteger cid && cid.getValue() >= 0 && cid.getValue() <= Integer.MAX_VALUE;
    }

    /** What a code stands for: UTF-16BE (9.10.3), or a glyph name; null if it is neither. */
    private static String text(Object to) {
        if (to instanceof String text) {
            return text;
        }
        if (to instanceof PdfName name) {
            return GlyphNames.text(name.getValue(), false);
        }
        byte[] value = to instanceof PdfString string ? string.getValue() : to instanceof byte[] bytes ? bytes : null;
        if (value == null || value.length > MAX_TEXT) {
            return null;
        }
        if (value.length == 1) {
            value = new byte[] {0, value[0]};
        }
        return PdfString.utf16(value.length % 2 != 0 ? Arrays.copyOf(value, value.length + 1) : value, 0);
    }

    /**
     * What a code in a range stands for: the text of the first code, with its last character that
     * much further on. Null if there is no such character.
     */
    private static String advanced(byte[] to, long offset) {
        String text = text(to);
        if (text == null || text.isEmpty()) {
            return text;
        }
        int end = text.offsetByCodePoints(text.length(), -1);
        int from = text.codePointAt(end);
        long last = from + offset;
        if (last > (from <= 0xFFFF ? 0xFFFF : 0x10FFFF)) {
            return null;
        }
        return text.substring(0, end) + (last >= 0xD800 && last <= 0xDFFF ? "\uFFFD" : Character.toString((int) last));
    }

    /**
     * The CMaps of a document's fonts, kept from page to page, as most pages have the same fonts.
     * Only streams are kept, whose data cannot change unnoticed.
     */
    static final class Kept {
        /** The CMap in a stream, or null if it cannot be read, and how many bytes were read for it. */
        record Entry(byte[] raw, CMap cmap, int size) {
        }

        private final PdfReader reader;
        private final Map<PdfStream, Entry> entries = new IdentityHashMap<>();
        private final Map<PdfStream, Entry> bases = new IdentityHashMap<>(); // those of other CMaps, read without their own
        private int work;

        Kept(PdfReader reader) {
            this.reader = reader;
        }

        Entry get(PdfStream stream) {
            return get(stream, false);
        }

        private Entry get(PdfStream stream, boolean isBase) {
            Map<PdfStream, Entry> kept = isBase ? bases : entries;
            Entry entry = kept.get(stream);
            if (entry != null && entry.raw() == stream.raw()) {
                return entry;
            }
            entry = read(stream, isBase);
            int added = 1 + (entry.cmap() != null ? entry.cmap().work : 0);
            if (work + added > KEPT) {
                entries.clear();
                bases.clear();
                work = 0;
            }
            if (added <= KEPT) {
                kept.put(stream, entry);
                work += added;
            }
            return entry;
        }

        private Entry read(PdfStream stream, boolean isBase) {
            try {
                byte[] data = reader.decodeStream(stream);
                PdfObject use = reader.resolve(stream.getDictionary().get("UseCMap"));
                Entry base = new Entry(null, use instanceof PdfName name ? predefined(name.getValue()) : null, 0);
                if (use instanceof PdfStream other && !isBase) {
                    base = get(other, true);
                }
                CMap cmap = parse(data, base.cmap(),
                        reader.resolve(stream.getDictionary().get("WMode")) instanceof PdfInteger mode && mode.getValue() != 0);
                cmap.work += base.cmap() != null ? base.cmap().work : 0;
                return new Entry(stream.raw(), cmap, data.length + base.size());
            } catch (PdfException e) {
                return new Entry(stream.raw(), null, 0);
            }
        }
    }
}
