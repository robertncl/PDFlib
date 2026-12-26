package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What extraction needs from a CMap (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each
 * code of a composite font has, which CIDs the codes stand for, and their text (ToUnicode).
 *
 * <p>A CMap may map ranges of any length and any number of times over, so ranges are kept as they
 * are and looked up, not written out code by code. Codes are given by their {@link #key}.
 */
final class CMap {

    /**
     * The most operations of a CMap that are read, with one more for every two objects in their
     * operands: room for 262,144 codes. The rest is left out.
     */
    static final int MAX_WORK = 1 << 18;
    private static final int KEPT = 1 << 18; // operations of the CMaps a document keeps from page to page
    private static final int MAX_TEXT = 512; // bytes of text a code may stand for (9.10.3)
    private static final int MAX_CODE_SPACES = 1000;

    final CodeSpaces spaces = new CodeSpaces();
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
        private long[][][] having; // for each place in a code and each byte, the ranges that have the byte there, as bits
        private long[][] sized; // and those of each size

        void add(byte[] low, byte[] high) {
            if (ranges.size() < MAX_CODE_SPACES) {
                ranges.add(new byte[][] {low, high});
                only = ranges.size() == 1 || only == low.length ? low.length : 0;
                having = null;
            }
        }

        private void prepare() {
            int words = (ranges.size() + 63) / 64;
            sized = new long[5][words];
            long[][][] found = new long[4][256][words];
            for (int i = 0; i < ranges.size(); i++) {
                byte[] low = ranges.get(i)[0];
                byte[] high = ranges.get(i)[1];
                sized[low.length][i / 64] |= 1L << i;
                for (int place = 0; place < low.length; place++) {
                    for (int b = low[place] & 0xFF; b <= (high[place] & 0xFF); b++) {
                        found[place][b][i / 64] |= 1L << i;
                    }
                }
            }
            having = found;
        }

        /** How many bytes the code at {@code data[pos]} has. */
        int size(byte[] data, int pos) {
            if (only != 0) {
                return only;
            }
            if (having == null) {
                prepare();
            }
            long[] found = new long[sized[0].length]; // the ranges that have the bytes so far
            Arrays.fill(found, -1);
            for (int place = 0; place < 4 && pos + place < data.length; place++) {
                long[] now = having[place][data[pos + place] & 0xFF].clone();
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

    static CMap parse(byte[] data) {
        CMap cmap = new CMap();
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
        return null;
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
        return -1;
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
        private int work;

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
                entry = new Entry(stream.raw(), parse(data), data.length);
            } catch (PdfException e) {
                entry = new Entry(stream.raw(), null, 0);
            }
            int added = 1 + (entry.cmap() != null ? entry.cmap().work : 0);
            if (work + added > KEPT) {
                entries.clear();
                work = 0;
            }
            if (added <= KEPT) {
                entries.put(stream, entry);
                work += added;
            }
            return entry;
        }
    }
}
