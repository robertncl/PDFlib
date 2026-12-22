package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Subsetting of CFF outlines (Adobe Technical Notes 5176, CFF, and 5177, Type 2 charstrings).
 *
 * <p>The subset is a CID-keyed CFF font program that has only the glyphs kept, the CID of each being
 * its glyph number in the original font, so nothing else in the PDF depends on the subset. Glyphs are
 * followed through the subroutines they call; the numbers of subroutines stay, and those not called
 * become empty. A glyph whose program does something unusual (arithmetic, an accented letter made of
 * two others, an error) is not followed: then the font is embedded whole.
 */
final class Cff {

    // DICT operators (Technical Note 5176, tables 9, 10 and 23). Two-byte ones are 12 << 8 | the second byte.
    private static final int FONT_BBOX = 5;
    private static final int CHARSET = 15;
    private static final int CHARSTRINGS = 17;
    private static final int PRIVATE = 18;
    private static final int SUBRS = 19;
    private static final int PAINT_TYPE = 0x0C05;
    private static final int CHARSTRING_TYPE = 0x0C06;
    private static final int FONT_MATRIX = 0x0C07;
    private static final int STROKE_WIDTH = 0x0C08;
    private static final int ROS = 0x0C1E;
    private static final int CID_COUNT = 0x0C22;
    private static final int FD_ARRAY = 0x0C24;
    private static final int FD_SELECT = 0x0C25;
    private static final int FONT_NAME = 0x0C26;

    private static final int STANDARD_STRINGS = 391;
    private static final byte[] RETURN = {11};
    private static final int MAX_DEPTH = 10; // of subroutine calls (Technical Note 5177, appendix B)
    private static final int MAX_STACK = 513;
    /** The most operators and numbers to read when following glyphs; subroutines can multiply them. */
    static final int MAX_STEPS = 5_000_000;

    /** An operator, its operands (null for those that are not integers) and its bytes with the operands. */
    private record Entry(int operator, List<Integer> operands, byte[] raw) {
    }

    /** Where item i of an INDEX starts (offsets[i]) and ends (offsets[i + 1]), and where the INDEX ends. */
    private record Index(int[] offsets, int end) {
        int size() {
            return offsets.length - 1;
        }
    }

    /** Runs of consecutive numbers with the same value. */
    private record Run(int first, int count, int value) {
    }

    /** A glyph that is not followed. */
    private static final class Unusual extends Exception {
        private static final long serialVersionUID = 1L;

        Unusual() {
            super(null, null, false, false);
        }
    }

    /** The subroutines called by the glyphs followed so far, and the state of the current glyph. */
    private static final class Following {
        int steps;
        final Set<Integer> globalUsed = new TreeSet<>();
        final Map<Integer, Set<Integer>> localUsed = new HashMap<>();
        final int[] stack = new int[MAX_STACK + 1];
        int count; // on the stack
        int stems;
    }

    private final byte[] data;
    private final byte[] name;
    private final List<Entry> top;
    private final Index globalSubrs;
    private final Index charstrings;
    private final int glyphs;
    /** Whether the font is CID-keyed: then a PDF names its glyphs by the CIDs of its charset. */
    private final boolean cidKeyed;
    private final int[] select; // the Font DICT of each glyph
    private final List<List<Entry>> fonts = new ArrayList<>();
    private final List<List<Entry>> privates = new ArrayList<>();
    private final List<Index> localSubrs = new ArrayList<>();

    /** Reads the first font of a CFF table; a {@link FontFormatException} if it cannot be subset. */
    Cff(byte[] data, int glyphs) {
        this.data = data;
        this.glyphs = glyphs;
        if (data.length < 4 || data[0] != 1) {
            throw new FontFormatException("the CFF table is not of version 1");
        }
        Index names = index(data[2] & 0xFF);
        Index tops = index(names.end);
        Index strings = index(tops.end);
        globalSubrs = index(strings.end);
        if (names.size() == 0 || tops.size() == 0) {
            throw new FontFormatException("the CFF table has no font");
        }
        name = item(names, 0);
        top = dict(tops.offsets[0], tops.offsets[1]);
        Integer kind = operand(top, CHARSTRING_TYPE);
        if (kind != null && kind != 2) {
            throw new FontFormatException("the CFF table has charstrings of another type than 2");
        }
        charstrings = index(offset(CHARSTRINGS));
        if (charstrings.size() < glyphs) {
            throw new FontFormatException("the CFF table has fewer glyphs than the font");
        }
        cidKeyed = top.stream().anyMatch(entry -> entry.operator == ROS);
        if (cidKeyed) {
            Index array = index(offset(FD_ARRAY));
            for (int i = 0; i < array.size(); i++) {
                fonts.add(dict(array.offsets[i], array.offsets[i + 1]));
            }
            select = fdSelect(offset(FD_SELECT));
        } else {
            fonts.add(top);
            select = new int[glyphs];
        }
        for (List<Entry> font : fonts) {
            int[] place = privateDict(font);
            List<Entry> entries = dict(place[1], (long) place[1] + place[0]);
            Integer subrs = operand(entries, SUBRS);
            privates.add(entries);
            localSubrs.add(subrs != null && subrs != 0 ? index((long) place[1] + subrs) : new Index(new int[1], 0));
        }
    }

    // -- reading

    private int check(long start, long size) {
        if (start < 0 || start + size > data.length) {
            throw new FontFormatException("the CFF table is too short");
        }
        return (int) start;
    }

    private int u8(long position) {
        return data[check(position, 1)] & 0xFF;
    }

    private int u16(long position) {
        int p = check(position, 2);
        return (data[p] & 0xFF) << 8 | data[p + 1] & 0xFF;
    }

    private byte[] item(Index index, int i) {
        return Arrays.copyOfRange(data, index.offsets[i], index.offsets[i + 1]);
    }

    private Index index(long position) {
        int count = u16(position);
        if (count == 0) {
            return new Index(new int[1], (int) position + 2);
        }
        int size = u8(position + 2);
        if (size < 1 || size > 4) {
            throw new FontFormatException("the CFF table has an INDEX with a bad offset size");
        }
        int p = check(position + 3, (count + 1L) * size);
        long base = position + 2 + (count + 1L) * size;
        int[] offsets = new int[count + 1];
        long previous = base + 1;
        for (int i = 0; i <= count; i++) {
            long offset = 0;
            for (int k = 0; k < size; k++) {
                offset = offset << 8 | data[p++] & 0xFF;
            }
            offset += base;
            if (offset < previous || offset > data.length || i == 0 && offset != previous) {
                throw new FontFormatException("the CFF table has an INDEX with bad offsets");
            }
            offsets[i] = (int) offset;
            previous = offset;
        }
        return new Index(offsets, offsets[count]);
    }

    private static FontFormatException cutOff() {
        return new FontFormatException("the CFF table has a DICT that is cut off");
    }

    private List<Entry> dict(long start, long stop) {
        int i = check(start, stop - start);
        int end = (int) stop;
        List<Entry> out = new ArrayList<>();
        List<Integer> operands = new ArrayList<>();
        int begin = i;
        while (i < end) {
            int b = data[i++] & 0xFF;
            if (b <= 21) {
                if (b == 12) {
                    if (i >= end) {
                        throw cutOff();
                    }
                    b = 0x0C00 | data[i++] & 0xFF;
                }
                out.add(new Entry(b, operands, Arrays.copyOfRange(data, begin, i)));
                operands = new ArrayList<>();
                begin = i;
                continue;
            }
            int size = b == 28 ? 2 : b == 29 ? 4 : b >= 247 && b <= 254 ? 1 : 0;
            if (i + size > end) {
                throw cutOff();
            }
            if (b == 30) { // a real number: nibbles, up to an F
                while (i < end && (data[i] & 0x0F) != 0x0F && (data[i] & 0xF0) != 0xF0) {
                    i++;
                }
                if (++i > end) {
                    throw cutOff();
                }
                operands.add(null);
            } else if (b == 28) {
                operands.add((int) (short) u16(i));
            } else if (b == 29) {
                operands.add(u16(i) << 16 | u16(i + 2));
            } else if (b >= 32 && b <= 246) {
                operands.add(b - 139);
            } else if (b >= 247 && b <= 254) {
                operands.add(small(b, data[i] & 0xFF));
            } else {
                throw new FontFormatException("the CFF table has a DICT with a reserved byte");
            }
            i += size;
        }
        return out;
    }

    /** A number of two bytes, the first from 247 to 254. */
    private static int small(int b, int next) {
        return b <= 250 ? (b - 247) * 256 + next + 108 : -(b - 251) * 256 - next - 108;
    }

    private static Entry last(List<Entry> entries, int operator) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i).operator == operator) {
                return entries.get(i);
            }
        }
        return null;
    }

    /** The last operand of {@code operator}; null if it is missing or not an integer. */
    private static Integer operand(List<Entry> entries, int operator) {
        Entry entry = last(entries, operator);
        return entry == null || entry.operands.isEmpty() ? null : entry.operands.get(entry.operands.size() - 1);
    }

    private int offset(int operator) {
        Integer value = operand(top, operator);
        if (value == null || value <= 0) {
            throw new FontFormatException("the CFF table lacks a part");
        }
        return value;
    }

    /** The size and offset of the Private DICT. */
    private static int[] privateDict(List<Entry> font) {
        Entry entry = last(font, PRIVATE);
        if (entry == null) {
            return new int[2];
        }
        List<Integer> operands = entry.operands;
        if (operands.size() != 2 || operands.get(0) == null || operands.get(1) == null || operands.get(0) < 0) {
            throw new FontFormatException("the CFF table has a bad Private DICT");
        }
        return new int[] {operands.get(0), operands.get(1)};
    }

    private int[] fdSelect(int position) {
        int[] out = new int[glyphs];
        int kind = u8(position);
        int filled = 0;
        if (kind == 0) {
            check(position + 1L, glyphs);
            for (; filled < glyphs; filled++) {
                out[filled] = u8(position + 1L + filled);
            }
        } else if (kind == 3) {
            int ranges = u16(position + 1L);
            for (int i = 0; i < ranges; i++) {
                long at = position + 3L + 3L * i;
                int first = u16(at);
                int after = u16(at + 3);
                if (first != filled && filled < glyphs || after <= first) {
                    throw new FontFormatException("the CFF table has a bad FDSelect");
                }
                int font = u8(at + 2);
                for (; filled < Math.min(after, glyphs); filled++) {
                    out[filled] = font;
                }
            }
        } else {
            throw new FontFormatException("the CFF table has an FDSelect of an unknown format");
        }
        if (filled != glyphs || Arrays.stream(out).max().orElse(0) >= fonts.size()) {
            throw new FontFormatException("the CFF table has a bad FDSelect");
        }
        return out;
    }

    /** Whether the CID of each glyph is its glyph number, or it has no CID. */
    boolean identity() {
        if (!cidKeyed) {
            return true;
        }
        Integer at = operand(top, CHARSET);
        if (at == null || at <= 2) { // a predefined charset, which is not for CIDs
            return false;
        }
        int kind = u8(at);
        long position = at + 1L;
        int glyph = 1;
        while (glyph < glyphs) {
            if (u16(position) != glyph) {
                return false;
            }
            switch (kind) {
                case 0 -> {
                    glyph++;
                    position += 2;
                }
                case 1 -> {
                    glyph += u8(position + 2) + 1;
                    position += 3;
                }
                case 2 -> {
                    glyph += u16(position + 2) + 1;
                    position += 4;
                }
                default -> throw new FontFormatException("the CFF table has a charset of an unknown format");
            }
        }
        return true;
    }

    // -- following glyphs

    /**
     * Reads a charstring or subroutine, noting the subroutines it calls. The stack holds the operands:
     * only their number matters, and the last, which may be the number of a subroutine. Returns
     * whether the glyph has ended.
     */
    private boolean follow(Following state, int start, int end, int font, int depth) throws Unusual {
        int i = start;
        while (i < end) {
            if (++state.steps > MAX_STEPS || state.count > MAX_STACK) {
                throw new Unusual();
            }
            int b = data[i++] & 0xFF;
            if (b >= 32 || b == 28) { // a number
                int size = b == 28 ? 2 : b <= 246 ? 0 : b == 255 ? 4 : 1;
                if (i + size > end) {
                    throw new Unusual();
                }
                state.stack[state.count++] = b == 28 || b == 255 ? (short) u16(i) // 255: 16.16 fixed point
                        : b <= 246 ? b - 139 : small(b, data[i] & 0xFF);
                i += size;
                continue;
            }
            switch (b) {
                case 10, 29 -> { // callsubr, callgsubr
                    Index subrs = b == 10 ? localSubrs.get(font) : globalSubrs;
                    int bias = subrs.size() < 1240 ? 107 : subrs.size() < 33900 ? 1131 : 32768;
                    if (state.count == 0 || depth >= MAX_DEPTH) {
                        throw new Unusual();
                    }
                    int number = state.stack[--state.count] + bias;
                    if (number < 0 || number >= subrs.size()) {
                        throw new Unusual();
                    }
                    (b == 10 ? state.localUsed.computeIfAbsent(font, k -> new TreeSet<>()) : state.globalUsed)
                            .add(number);
                    if (follow(state, subrs.offsets[number], subrs.offsets[number + 1], font, depth + 1)) {
                        return true;
                    }
                }
                case 11 -> { // return
                    return false;
                }
                case 14 -> { // endchar; with 4 operands, a letter and an accent
                    if (state.count >= 4) {
                        throw new Unusual();
                    }
                    return true;
                }
                case 1, 3, 18, 23 -> { // hstem, vstem, hstemhm, vstemhm
                    state.stems += state.count / 2;
                    state.count = 0;
                }
                case 19, 20 -> { // hintmask, cntrmask: a bit for each stem follows
                    state.stems += state.count / 2;
                    state.count = 0;
                    i += (state.stems + 7) / 8;
                }
                case 4, 5, 6, 7, 8, 21, 22, 24, 25, 26, 27, 30, 31 -> state.count = 0; // lines, curves, moves
                default -> {
                    int next = b == 12 && i < end ? data[i++] : -1;
                    if (next != 0 && (next < 34 || next > 37)) { // not dotsection or a flex
                        throw new Unusual();
                    }
                    state.count = 0;
                }
            }
        }
        return false;
    }

    // -- writing

    /** A CID-keyed CFF font of {@code wanted} and glyph 0; null if one cannot be followed. */
    byte[] subset(Collection<Integer> wanted) {
        TreeSet<Integer> kept = new TreeSet<>(wanted);
        kept.add(0);
        Following state = new Following();
        try {
            for (int glyph : kept) {
                state.count = 0;
                state.stems = 0;
                follow(state, charstrings.offsets[glyph], charstrings.offsets[glyph + 1], select[glyph], 0);
            }
        } catch (Unusual e) {
            return null;
        }
        return build(new ArrayList<>(kept), state);
    }

    /** The same font, with the glyph numbers as CIDs. */
    byte[] whole() {
        List<Integer> all = new ArrayList<>();
        for (int g = 0; g < glyphs; g++) {
            all.add(g);
        }
        return build(all, null);
    }

    private byte[] subrs(Index subrs, Set<Integer> used) {
        List<byte[]> items = new ArrayList<>();
        for (int i = 0; i < subrs.size() && (used == null || !used.isEmpty()); i++) {
            items.add(used == null || used.contains(i) ? item(subrs, i) : RETURN);
        }
        return writeIndex(items);
    }

    /** {@code state} says which subroutines to keep; null keeps all. */
    private byte[] build(List<Integer> kept, Following state) {
        List<Integer> used = new ArrayList<>(new TreeSet<>(kept.stream().map(glyph -> select[glyph]).toList()));
        byte[] front = concat(new byte[] {1, 0, 4, 4}, writeIndex(List.of(name)));
        byte[] strings = writeIndex(List.of("Adobe".getBytes(StandardCharsets.US_ASCII),
                "Identity".getBytes(StandardCharsets.US_ASCII), name));
        byte[] global = subrs(globalSubrs, state != null ? state.globalUsed : null);
        byte[] copied = concat(raw(top, FONT_BBOX), raw(top, PAINT_TYPE), raw(top, FONT_MATRIX), raw(top, STROKE_WIDTH));

        List<Run> cids = new ArrayList<>();
        List<Run> runs = new ArrayList<>();
        List<byte[]> programs = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) {
                addRun(cids, kept.get(i), 0);
            }
            addRun(runs, i, select[kept.get(i)]);
            programs.add(item(charstrings, kept.get(i)));
        }
        ByteArrayOutputStream charset = new ByteArrayOutputStream();
        charset.write(2);
        for (Run run : cids) {
            putU16(charset, run.first);
            putU16(charset, run.count - 1);
        }
        ByteArrayOutputStream fdSelect = new ByteArrayOutputStream();
        fdSelect.write(3);
        putU16(fdSelect, runs.size());
        for (Run run : runs) {
            putU16(fdSelect, run.first);
            fdSelect.write(used.indexOf(run.value));
        }
        putU16(fdSelect, kept.size());
        byte[] programIndex = writeIndex(programs);

        List<Integer> sizes = new ArrayList<>();
        List<byte[]> written = new ArrayList<>();
        for (int font : used) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (Entry entry : privates.get(font)) {
                if (entry.operator != SUBRS) {
                    out.writeBytes(entry.raw);
                }
            }
            int size = out.size();
            byte[] subrs = subrs(localSubrs.get(font),
                    state != null ? state.localUsed.getOrDefault(font, Set.of()) : null);
            if (subrs.length > 2) { // right after the Private DICT, from whose start the offset counts
                size += 6;
                out.writeBytes(entry(SUBRS, size));
                out.writeBytes(subrs);
            }
            sizes.add(size);
            written.add(out.toByteArray());
        }

        // Numbers take 5 bytes each, so the lengths do not depend on the offsets.
        int last = kept.get(kept.size() - 1);
        int charsetAt = front.length + topIndex(copied, last, 0, 0, 0, 0).length + strings.length + global.length;
        int selectAt = charsetAt + charset.size();
        int charstringsAt = selectAt + fdSelect.size();
        int fontsAt = charstringsAt + programIndex.length;
        int privatesAt = fontsAt + fontArray(used, sizes, written, 0).length;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : List.of(front, topIndex(copied, last, charsetAt, selectAt, charstringsAt, fontsAt), strings,
                global, charset.toByteArray(), fdSelect.toByteArray(), programIndex,
                fontArray(used, sizes, written, privatesAt))) {
            out.writeBytes(part);
        }
        written.forEach(out::writeBytes);
        return out.toByteArray();
    }

    private static byte[] topIndex(byte[] copied, int last, int charset, int select, int charstrings, int fonts) {
        return writeIndex(List.of(concat(entry(ROS, STANDARD_STRINGS, STANDARD_STRINGS + 1, 0), copied,
                entry(CID_COUNT, last + 1), entry(CHARSET, charset), entry(FD_SELECT, select),
                entry(CHARSTRINGS, charstrings), entry(FD_ARRAY, fonts))));
    }

    private byte[] fontArray(List<Integer> used, List<Integer> sizes, List<byte[]> written, int position) {
        List<byte[]> items = new ArrayList<>();
        for (int i = 0; i < used.size(); i++) {
            items.add(concat(cidKeyed ? raw(fonts.get(used.get(i)), FONT_MATRIX) : new byte[0],
                    entry(FONT_NAME, STANDARD_STRINGS + 2), entry(PRIVATE, sizes.get(i), position)));
            position += written.get(i).length;
        }
        return writeIndex(items);
    }

    /** The bytes of the last {@code operator}, with its operands; none if it is missing. */
    private static byte[] raw(List<Entry> entries, int operator) {
        Entry entry = last(entries, operator);
        return entry == null ? new byte[0] : entry.raw;
    }

    private static void addRun(List<Run> runs, int number, int value) {
        Run run = runs.isEmpty() ? null : runs.get(runs.size() - 1);
        if (run != null && run.first + run.count == number && run.value == value) {
            runs.set(runs.size() - 1, new Run(run.first, run.count + 1, value));
        } else {
            runs.add(new Run(number, 1, value));
        }
    }

    /** An operator with integer operands, always 5 bytes each. */
    private static byte[] entry(int operator, int... operands) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int value : operands) {
            out.write(29);
            putU16(out, value >>> 16);
            putU16(out, value);
        }
        if (operator >= 0x0C00) {
            out.write(12);
        }
        out.write(operator);
        return out.toByteArray();
    }

    private static byte[] writeIndex(List<byte[]> items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        putU16(out, items.size());
        if (items.isEmpty()) {
            return out.toByteArray();
        }
        int end = 1;
        for (byte[] item : items) {
            end += item.length;
        }
        int size = (39 - Integer.numberOfLeadingZeros(end)) / 8;
        out.write(size);
        int offset = 1;
        for (int i = 0; i <= items.size(); i++) {
            for (int shift = 8 * (size - 1); shift >= 0; shift -= 8) {
                out.write(offset >> shift);
            }
            offset += i < items.size() ? items.get(i).length : 0;
        }
        items.forEach(out::writeBytes);
        return out.toByteArray();
    }

    private static void putU16(ByteArrayOutputStream out, int value) {
        out.write(value >> 8);
        out.write(value);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
