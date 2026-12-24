package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * A TrueType font to draw text with, embedded in the documents that use it, subset to the glyphs
 * they draw. Pass it where a drawing method takes a font:
 *
 * <pre>{@code
 * TrueTypeFont font = TrueTypeFont.open(Path.of("NotoSans-Regular.ttf"));
 * page.drawText("Привет, 世界", 72, 700, font, 14);
 * }</pre>
 *
 * <p>The font is read from its tables as the OpenType specification describes them, and embedded
 * as ISO 32000-1:2008 describes: a Type 0 font with Identity-H encoding (9.7.5.2) over a
 * CIDFontType2 font whose CIDs are glyph indexes (9.7.4.2), with the subset font program as
 * FontFile2 (9.9) and a ToUnicode CMap so that text can be copied and searched (9.10.3).
 * Subsetting keeps the glyph indexes: glyphs not used, directly or as parts of composite glyphs,
 * become empty. Fonts whose OS/2 table forbids embedding are refused; fonts that forbid
 * subsetting are embedded whole.
 *
 * <p>Text is shaped with the font's layout tables: see {@link Layout} for simple text and
 * {@link Shaping} for text that is written right to left, joined or in syllables, or has combining
 * marks. Not done: vertical writing.
 *
 * <p>Every read is checked against the table it reads from, and composite glyphs are followed
 * once each, so a damaged or hostile font throws {@link FontFormatException} instead of reading
 * out of bounds or looping. Instances can be shared between documents and threads.
 */
public final class TrueTypeFont extends Font {

    private static final int RESTRICTED = 0x0002;
    private static final int NO_SUBSETTING = 0x0100;
    private static final int BITMAP_ONLY = 0x0200;
    // Tables kept in the subset; the others (layout, hinting caches, signatures) are dropped.
    private static final List<String> KEPT_TABLES = List.of("OS/2", "cmap", "cvt ", "fpgm", "glyf", "head",
            "hhea", "hmtx", "loca", "maxp", "name", "post", "prep");
    private static final int[][] CMAP_PREFERENCE = {{3, 10}, {0, 6}, {0, 4}, {3, 1}, {0, 3}, {0, 2}, {0, 1}, {0, 0}};

    private final byte[] data;
    private final Map<String, long[]> tables = new HashMap<>(); // tag -> offset, length
    private final int unitsPerEm;
    private final int[] bbox;
    private final int numGlyphs;
    private final int[] advances;
    private final long[] loca;
    private final boolean subset;
    private final Cff cff; // null for TrueType outlines
    private final boolean identity; // whether CFF outlines are named by glyph number in a PDF
    private final int italicAngle; // 16.16 fixed point
    private final boolean fixedPitch;
    private final String name;
    private final int ascent;
    private final int descent;
    private final int capHeight;
    private final int cmapFormat;
    private boolean ligatures = true;
    private boolean kerning = true;
    private Layout.Substitutions substitutions;
    private Layout.Kerning kerns;
    private Shaping shaping;
    private final Map<Long, Integer> pairCache = new HashMap<>();
    private final long cmapOffset;
    private final long cmapLength;
    private final Map<Integer, Integer> glyphCache = new java.util.concurrent.ConcurrentHashMap<>();
    /** The first character of each glyph, by 256 characters. */
    private final Map<Integer, Map<Integer, String>> blocks = new java.util.concurrent.ConcurrentHashMap<>();

    /** A bounds-checked big-endian reader over one table. */
    private final class Table implements Layout.Reader {
        final long start;
        final long end;
        final String tag;
        private int entries;

        Table(String tag) {
            long[] entry = tables.get(tag);
            this.start = entry[0];
            this.end = entry[0] + entry[1];
            this.tag = tag.strip();
        }

        long length() {
            return end - start;
        }

        private int check(long offset, int size) {
            if (offset < 0 || start + offset + size > end) {
                throw new FontFormatException("the " + tag + " table is too short");
            }
            return (int) (start + offset);
        }

        @Override
        public String tag(long offset) {
            int p = check(offset, 4);
            return new String(data, p, 4, StandardCharsets.ISO_8859_1);
        }

        @Override
        public void require(long offset, long size) {
            if (offset < 0 || size < 0 || start + offset + size > end) {
                throw new FontFormatException("the " + tag + " table is too short");
            }
        }

        @Override
        public int take(int count) {
            entries += count;
            if (entries > MAX_ENTRIES) {
                throw new FontFormatException("the " + tag + " table is too large");
            }
            return count;
        }

        @Override
        public int u16(long offset) {
            int p = check(offset, 2);
            return (data[p] & 0xFF) << 8 | data[p + 1] & 0xFF;
        }

        @Override
        public int i16(long offset) {
            return (short) u16(offset);
        }

        @Override
        public long u32(long offset) {
            int p = check(offset, 4);
            return (long) (data[p] & 0xFF) << 24 | (data[p + 1] & 0xFF) << 16 | (data[p + 2] & 0xFF) << 8
                    | data[p + 3] & 0xFF;
        }

        byte[] bytes(long offset, int size) {
            int p = check(offset, size);
            return java.util.Arrays.copyOfRange(data, p, p + size);
        }
    }

    public TrueTypeFont(byte[] font) {
        this(font, 0);
    }

    /**
     * Reads font {@code index} of a .ttc or .otc collection; for a single .ttf or .otf font, the
     * index is 0.
     */
    public TrueTypeFont(byte[] font, int index) {
        data = font.clone();
        if (data.length < 12) {
            throw new FontFormatException("not a TrueType font: too short");
        }
        int start = 0;
        if (new String(data, 0, 4, StandardCharsets.ISO_8859_1).equals("ttcf")) {
            long fonts = u32(data, 8);
            if (index < 0 || index >= fonts || 12 + 4 * fonts > data.length) {
                throw new FontFormatException("the collection has " + fonts + " fonts; there is no font " + index);
            }
            long at = u32(data, 12 + 4 * index);
            if (at + 12 > data.length) {
                throw new FontFormatException("the collection's font directory lies past its end");
            }
            start = (int) at;
        } else if (index != 0) {
            throw new FontFormatException("not a font collection: the only font is font 0");
        }
        String version = new String(data, start, 4, StandardCharsets.ISO_8859_1);
        if (!version.equals("\0\1\0\0") && !version.equals("true") && !version.equals("OTTO")) {
            throw new FontFormatException("not a TrueType or OpenType font");
        }
        boolean otto = version.equals("OTTO");
        int count = u16(data, start + 4);
        if (start + 12 + 16L * count > data.length) {
            throw new FontFormatException("the font's table directory is cut off");
        }
        for (int i = 0; i < count; i++) {
            int record = start + 12 + 16 * i;
            String tag = new String(data, record, 4, StandardCharsets.ISO_8859_1);
            long offset = u32(data, record + 8);
            long length = u32(data, record + 12);
            if (offset + length > data.length) {
                throw new FontFormatException("the '" + tag + "' table runs past the end of the font");
            }
            tables.putIfAbsent(tag, new long[] {offset, length});
        }
        String[] required = otto ? new String[] {"head", "hhea", "maxp", "hmtx", "CFF ", "cmap"}
                : new String[] {"head", "hhea", "maxp", "hmtx", "loca", "glyf", "cmap"};
        for (String tag : required) {
            if (!tables.containsKey(tag)) {
                throw new FontFormatException("the font has no '" + tag + "' table");
            }
        }

        Table head = new Table("head");
        unitsPerEm = head.u16(18);
        if (unitsPerEm < 16 || unitsPerEm > 16384) {
            throw new FontFormatException("the font's units per em are out of range");
        }
        bbox = new int[] {head.i16(36), head.i16(38), head.i16(40), head.i16(42)};
        boolean longLoca = head.i16(50) != 0;

        numGlyphs = new Table("maxp").u16(4);
        if (numGlyphs == 0) {
            throw new FontFormatException("the font has no glyphs");
        }
        Table hhea = new Table("hhea");
        int ascender = hhea.i16(4);
        int descender = hhea.i16(6);
        int metrics = hhea.u16(34);
        if (metrics < 1 || metrics > numGlyphs) {
            throw new FontFormatException("the font's horizontal metrics count is out of range");
        }
        Table hmtx = new Table("hmtx");
        advances = new int[numGlyphs];
        for (int g = 0; g < numGlyphs; g++) {
            advances[g] = hmtx.u16(4L * Math.min(g, metrics - 1));
        }

        if (otto) {
            loca = new long[0];
        } else {
            Table locaTable = new Table("loca");
            long glyfLength = tables.get("glyf")[1];
            loca = new long[numGlyphs + 1];
            for (int i = 0; i <= numGlyphs; i++) {
                loca[i] = longLoca ? locaTable.u32(4L * i) : locaTable.u16(2L * i) * 2L;
            }
            for (int i = 0; i < numGlyphs; i++) {
                if (!(loca[i] <= loca[i + 1] && loca[i + 1] <= glyfLength)) {
                    throw new FontFormatException("glyph " + i + " lies outside the glyf table");
                }
            }
        }

        int fsType = 0;
        Integer cap = null;
        if (tables.containsKey("OS/2")) {
            Table os2 = new Table("OS/2");
            fsType = os2.u16(8);
            if (os2.u16(0) >= 2 && os2.length() >= 90) {
                cap = os2.i16(88);
            }
        }
        if ((fsType & 0x000F) == RESTRICTED) {
            throw new FontFormatException("the font's license does not allow embedding it (OS/2 fsType)");
        }
        if ((fsType & BITMAP_ONLY) != 0) {
            throw new FontFormatException("the font's license allows embedding only its bitmaps (OS/2 fsType)");
        }
        subset = (fsType & NO_SUBSETTING) == 0;
        long[] outlines = tables.get("CFF ");
        cff = otto ? new Cff(java.util.Arrays.copyOfRange(data, (int) outlines[0], (int) (outlines[0] + outlines[1])),
                numGlyphs) : null;
        identity = cff == null || cff.identity();

        int angle = 0;
        boolean fixed = false;
        if (tables.containsKey("post")) {
            Table post = new Table("post");
            angle = (int) post.u32(4);
            fixed = post.u32(12) != 0;
        }
        italicAngle = angle;
        fixedPitch = fixed;

        name = postscriptName();
        ascent = scale(ascender);
        descent = scale(descender);
        capHeight = scale(cap != null ? cap : ascender);
        long[] cmap = findCmap();
        cmapFormat = (int) cmap[0];
        cmapOffset = cmap[1];
        cmapLength = cmap[2];
    }

    public static TrueTypeFont open(Path path) throws IOException {
        return new TrueTypeFont(Files.readAllBytes(path));
    }

    /** Reads font {@code index} of a .ttc or .otc collection. */
    public static TrueTypeFont open(Path path, int index) throws IOException {
        return new TrueTypeFont(Files.readAllBytes(path), index);
    }

    /** Whether the outlines are CFF (an OpenType .otf font), not TrueType. */
    public boolean isCff() {
        return cff != null;
    }

    private static int u16(byte[] b, int p) {
        return (b[p] & 0xFF) << 8 | b[p + 1] & 0xFF;
    }

    private static long u32(byte[] b, int p) {
        return (long) u16(b, p) << 16 | u16(b, p + 2);
    }

    /** Font units to thousandths of an em, rounded to the nearest (halves up). */
    long scale(long value) {
        return Math.floorDiv(value * 1000 + unitsPerEm / 2, unitsPerEm);
    }

    private int scale(int value) {
        return Math.floorDiv(value * 1000 + unitsPerEm / 2, unitsPerEm);
    }

    private String postscriptName() {
        if (!tables.containsKey("name")) {
            return "Font";
        }
        Table table = new Table("name");
        int count = table.u16(2);
        int strings = table.u16(4);
        String found = null;
        for (int platform : new int[] {3, 1}) {
            for (int i = 0; i < count; i++) {
                int record = 6 + 12 * i;
                if (table.u16(record) != platform || table.u16(record + 6) != 6) {
                    continue;
                }
                byte[] raw = table.bytes(strings + table.u16(record + 10), table.u16(record + 8));
                found = new String(raw, platform == 3 ? StandardCharsets.UTF_16BE : StandardCharsets.ISO_8859_1);
                break;
            }
            if (found != null) {
                break;
            }
        }
        // A PDF name made of printable ASCII without delimiters (9.6.2.1, 7.3.5).
        StringBuilder clean = new StringBuilder();
        if (found != null) {
            for (char c : found.toCharArray()) {
                if (c >= '!' && c <= '~' && "[](){}<>/%#".indexOf(c) < 0 && clean.length() < 63) {
                    clean.append(c);
                }
            }
        }
        return clean.length() > 0 ? clean.toString() : "Font";
    }

    /** The Unicode subtable: format, offset in the cmap table, length. */
    private long[] findCmap() {
        Table cmap = new Table("cmap");
        int count = cmap.u16(2);
        Map<Long, Long> subtables = new HashMap<>();
        for (int i = 0; i < count; i++) {
            long key = (long) cmap.u16(4 + 8 * i) << 16 | cmap.u16(6 + 8 * i);
            subtables.putIfAbsent(key, cmap.u32(8 + 8 * i));
        }
        for (int[] pair : CMAP_PREFERENCE) {
            Long offset = subtables.get((long) pair[0] << 16 | pair[1]);
            if (offset == null) {
                continue;
            }
            int format = cmap.u16(offset);
            if (format == 12) {
                return new long[] {12, offset, cmap.u32(offset + 4)};
            }
            if (format == 4) {
                return new long[] {4, offset, cmap.u16(offset + 2)};
            }
        }
        throw new FontFormatException("the font has no Unicode character map (cmap format 4 or 12)");
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public int getAscent() {
        return ascent;
    }

    @Override
    public int getDescent() {
        return descent;
    }

    @Override
    public int getCapHeight() {
        return capHeight;
    }

    public int getUnitsPerEm() {
        return unitsPerEm;
    }

    public int getNumGlyphs() {
        return numGlyphs;
    }

    /** The glyph for a Unicode code point, or 0 (the missing glyph) when there is none. */
    public int glyph(int codePoint) {
        Integer cached = glyphCache.get(codePoint);
        if (cached == null) {
            cached = lookup(codePoint);
            glyphCache.put(codePoint, cached);
        }
        return cached;
    }

    private int lookup(int c) {
        Table cmap = new Table("cmap");
        long offset = cmapOffset;
        if (cmapFormat == 12) {
            long groups = cmap.u32(offset + 12);
            if (16 + 12 * groups > cmapLength) {
                throw new FontFormatException("the cmap table is too short");
            }
            long low = 0;
            long high = groups - 1;
            while (low <= high) {
                long middle = (low + high) / 2;
                long record = offset + 16 + 12 * middle;
                long start = cmap.u32(record);
                long end = cmap.u32(record + 4);
                if (c < start) {
                    high = middle - 1;
                } else if (c > end) {
                    low = middle + 1;
                } else {
                    long glyph = cmap.u32(record + 8) + c - start;
                    return glyph < numGlyphs ? (int) glyph : 0;
                }
            }
            return 0;
        }
        if (c > 0xFFFF) {
            return 0;
        }
        int segments = cmap.u16(offset + 6) / 2;
        long ends = offset + 14;
        long starts = offset + 16 + 2L * segments;
        long deltas = starts + 2L * segments;
        long ranges = starts + 4L * segments;
        int low = 0;
        int high = segments - 1;
        while (low < high) { // the first segment whose end is at least c
            int middle = (low + high) / 2;
            if (cmap.u16(ends + 2L * middle) < c) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        if (segments == 0 || cmap.u16(ends + 2L * low) < c || cmap.u16(starts + 2L * low) > c) {
            return 0;
        }
        int start = cmap.u16(starts + 2L * low);
        int delta = cmap.u16(deltas + 2L * low);
        int rangeOffset = cmap.u16(ranges + 2L * low);
        int glyph;
        if (rangeOffset == 0) {
            glyph = (c + delta) & 0xFFFF;
        } else {
            glyph = cmap.u16(ranges + 2L * low + rangeOffset + 2L * (c - start));
            if (glyph != 0) {
                glyph = (glyph + delta) & 0xFFFF;
            }
        }
        return glyph < numGlyphs ? glyph : 0;
    }

    /** Whether to use the font's ligatures (GSUB {@code liga}); set it before drawing with the font. */
    public void setLigatures(boolean ligatures) {
        this.ligatures = ligatures;
    }

    public boolean isLigatures() {
        return ligatures;
    }

    /** Whether to kern (GPOS {@code kern}, else the {@code kern} table); set it before drawing with the font. */
    public void setKerning(boolean kerning) {
        this.kerning = kerning;
    }

    public boolean isKerning() {
        return kerning;
    }

    /** The font's ligatures and kerning, read at first use. A damaged layout table is left out. */
    private synchronized void layout() {
        if (substitutions != null && kerns != null) {
            return;
        }
        try {
            substitutions = new Layout.Substitutions(optional("GSUB"), numGlyphs);
        } catch (FontFormatException e) {
            substitutions = new Layout.Substitutions(null, numGlyphs);
        }
        try {
            kerns = new Layout.Kerning(optional("GPOS"), optional("kern"));
        } catch (FontFormatException e) {
            kerns = new Layout.Kerning(null, null);
        }
    }

    private Table optional(String tag) {
        return tables.containsKey(tag) ? new Table(tag) : null;
    }

    /**
     * The glyphs that draw {@code text}, each with the text it stands for. With {@code strict}, a
     * character the font has no glyph for throws. Ligatures form within runs of text between spaces.
     */
    private synchronized List<Layout.Shaped> shape(String text, boolean strict) {
        List<Layout.Shaped> glyphs = new ArrayList<>();
        text.codePoints().forEach(cp -> {
            int glyph = glyph(cp);
            if (glyph == 0 && strict) {
                throw noGlyph(cp);
            }
            glyphs.add(new Layout.Shaped(glyph, new String(Character.toChars(cp))));
        });
        if (!ligatures) {
            return glyphs;
        }
        layout();
        if (substitutions.lookups.isEmpty()) {
            return glyphs;
        }
        List<Layout.Shaped> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= glyphs.size(); i++) {
            if (i == glyphs.size() || glyphs.get(i).text().equals(" ")) {
                out.addAll(substitutions.apply(glyphs.subList(start, i)));
                if (i < glyphs.size()) {
                    out.add(glyphs.get(i));
                }
                start = i + 1;
            }
        }
        return out;
    }

    /** The tables for complex text, read at first use. A damaged one is left out. */
    synchronized Shaping shaping() {
        if (shaping == null) {
            shaping = new Shaping(this::optional, numGlyphs);
        }
        return shaping;
    }

    /** The font's legacy kern table, if that is what it has to kern with; or null. */
    Layout.Kerning legacyKerning() {
        layout();
        return kerns.isLegacy() ? kerns : null;
    }

    private int[] glyphs(String text) {
        return shape(text, true).stream().mapToInt(Layout.Shaped::glyph).toArray();
    }

    /**
     * Returns the character codes for {@code text}: glyph indexes, two bytes each, after ligatures
     * are formed; from left to right, so those of right-to-left text start with its end.
     *
     * @throws IllegalArgumentException for a character the font has no glyph for
     */
    @Override
    public byte[] encode(String text) {
        if (UnicodeText.isComplex(text)) {
            return new Paragraph(this, text, true).line().codes;
        }
        int[] glyphs = glyphs(text);
        byte[] out = new byte[glyphs.length * 2];
        for (int i = 0; i < glyphs.length; i++) {
            out[2 * i] = (byte) (glyphs[i] >> 8);
            out[2 * i + 1] = (byte) glyphs[i];
        }
        return out;
    }

    @Override
    TextLine line(String text) {
        return UnicodeText.isComplex(text) ? new Paragraph(this, text, true).line() : super.line(text);
    }

    /** Whether complex text can have character {@code c}. */
    boolean has(int c) {
        return glyph(c) != 0 || UnicodeText.isIgnorable(c) || hasParts(c);
    }

    /** Whether the font has the letter and marks, or the vowel signs, that make up {@code c}. */
    private boolean hasParts(int c) {
        int[] signs = Syllables.signs(c);
        return !Paragraph.parts(this, c).isEmpty() || signs != null
                && java.util.Arrays.stream(signs).allMatch(s -> glyph(s) != 0 || hasParts(s));
    }

    /** The first character with {@code glyph} in the block of 256 that {@code near} is in; empty if none has it. */
    String drawnFor(int glyph, int near) {
        Map<Integer, String> block = blocks.computeIfAbsent(near >> 8, k -> {
            Map<Integer, String> found = new HashMap<>();
            for (int c = near & ~0xFF; c <= (near | 0xFF); c++) {
                found.putIfAbsent(glyph(c), Character.toString(c));
            }
            return found;
        });
        return glyph != 0 ? block.getOrDefault(glyph, "") : "";
    }

    IllegalArgumentException noGlyph(int c) {
        return new IllegalArgumentException(String.format("%s has no glyph for '%s' (U+%04X)", name,
                new String(Character.toChars(c)), c));
    }

    @Override
    public boolean canEncode(String text) {
        if (UnicodeText.isComplex(text)) {
            return text.codePoints().allMatch(this::has);
        }
        return text.codePoints().allMatch(cp -> glyph(cp) != 0);
    }

    int advance(int glyph) {
        return advances[glyph];
    }

    int width(int glyph) {
        return scale(advances[glyph]);
    }

    @Override
    int codeWidth(byte[] codes, int from, int to) {
        int total = 0;
        for (int i = from; i + 1 < to; i += 2) {
            total += width(code(codes, i));
            if (kerning && i > from) {
                total += pair(code(codes, i - 2), code(codes, i));
            }
        }
        return total;
    }

    private static int code(byte[] codes, int i) {
        return (codes[i] & 0xFF) << 8 | codes[i + 1] & 0xFF;
    }

    /** The kerning between two glyphs, in thousandths of the font size. */
    private synchronized int pair(int left, int right) {
        if (!kerning) {
            return 0;
        }
        long key = (long) left << 16 | right;
        Integer value = pairCache.get(key);
        if (value == null) {
            layout();
            value = kerns.isEmpty() ? 0 : scale(kerns.pair(left, right));
            pairCache.put(key, value);
        }
        return value;
    }

    @Override
    int kern(byte[] left, int leftEnd, byte[] right, int rightStart) {
        if (leftEnd < 2 || rightStart + 2 > right.length) {
            return 0;
        }
        return pair(code(left, leftEnd - 2), code(right, rightStart));
    }

    @Override
    List<Object> kerned(byte[] codes) {
        List<Object> parts = new ArrayList<>();
        int start = 0;
        for (int i = 2; i + 1 < codes.length; i += 2) {
            int kern = pair(code(codes, i - 2), code(codes, i));
            if (kern != 0) {
                parts.add(java.util.Arrays.copyOfRange(codes, start, i));
                parts.add(-kern);
                start = i;
            }
        }
        parts.add(java.util.Arrays.copyOfRange(codes, start, codes.length / 2 * 2));
        return parts;
    }

    @Override
    int codeSize() {
        return 2;
    }

    @Override
    public double width(String text, double size) {
        return line(text).width * size / 1000;
    }

    @Override
    public String toString() {
        return "TrueTypeFont(" + name + ")";
    }

    // -- embedding ------------------------------------------------------------------------------

    /**
     * Notes the glyphs {@code text} draws, each with the first text it stood for. {@code lines} are
     * those it was broken into, or null if it was not.
     */
    void record(Map<Integer, String> used, String text, List<TextLine> lines) {
        for (String line : text.split("\n", -1)) {
            if (!UnicodeText.isComplex(line)) {
                note(used, shape(line, false));
            } else if (lines == null) {
                note(used, new Paragraph(this, line, false).line().glyphs);
            }
        }
        if (lines != null) {
            for (TextLine line : lines) {
                note(used, line.glyphs);
            }
        }
    }

    /** Notes the first text of each glyph, or the first that it draws alone: see {@link Paragraph#PART}. */
    private static void note(Map<Integer, String> used, List<Layout.Shaped> glyphs) {
        for (Layout.Shaped shaped : glyphs) {
            String old = used.get(shaped.glyph());
            if (old == null || old.isEmpty() || old.startsWith(Paragraph.PART) && !shaped.text().isEmpty()
                    && !shaped.text().startsWith(Paragraph.PART)) {
                used.put(shaped.glyph(), shaped.text());
            }
        }
    }

    /** Glyph 0, the glyphs drawn, and every glyph they are built from, sorted. */
    private List<Integer> keptGlyphs(Map<Integer, String> used) {
        if (!subset) {
            List<Integer> all = new ArrayList<>();
            for (int g = 0; g < numGlyphs; g++) {
                all.add(g);
            }
            return all;
        }
        Set<Integer> kept = new TreeSet<>();
        if (cff != null) {
            kept.add(0);
            kept.addAll(used.keySet());
            return new ArrayList<>(kept);
        }
        Deque<Integer> work = new ArrayDeque<>();
        work.push(0);
        used.keySet().forEach(work::push);
        Table glyf = new Table("glyf");
        while (!work.isEmpty()) {
            int glyph = work.pop();
            if (!kept.add(glyph)) {
                continue;
            }
            long start = loca[glyph];
            long end = loca[glyph + 1];
            if (end - start < 10 || glyf.i16(start) >= 0) {
                continue;
            }
            long position = start + 10; // a composite glyph: follow its components
            while (true) {
                int flags = glyf.u16(position);
                int component = glyf.u16(position + 2);
                if (component < numGlyphs && !kept.contains(component)) {
                    work.push(component);
                }
                position += 4 + ((flags & 0x0001) != 0 ? 4 : 2);
                if ((flags & 0x0008) != 0) {
                    position += 2;
                } else if ((flags & 0x0040) != 0) {
                    position += 4;
                } else if ((flags & 0x0080) != 0) {
                    position += 8;
                }
                if ((flags & 0x0020) == 0 || position >= end) {
                    break;
                }
            }
        }
        return new ArrayList<>(kept);
    }

    /**
     * The font program to embed for {@code text}: the same font, with the same glyph numbers,
     * keeping only the outlines that {@code text} needs. For a font with CFF outlines, a CFF font
     * whose CIDs are the glyph numbers.
     */
    public byte[] subset(String text) {
        Map<Integer, String> used = new HashMap<>();
        record(used, text, null);
        List<Integer> kept = keptGlyphs(used);
        byte[] outlines = cffSubset(kept);
        return outlines != null ? outlines : program(new HashSet<>(kept));
    }

    /** The CFF font of the glyphs {@code kept}; null if the font is not CFF or must be embedded whole. */
    private byte[] cffSubset(List<Integer> kept) {
        return cff != null && subset ? cff.subset(kept) : null;
    }

    byte[] program(Set<Integer> kept) {
        if (cff != null) { // the whole font, as a font file of its own (it may come from a collection)
            Map<String, byte[]> whole = new TreeMap<>();
            for (Map.Entry<String, long[]> table : tables.entrySet()) {
                if (!table.getKey().equals("DSIG")) {
                    long[] entry = table.getValue();
                    whole.put(table.getKey(),
                            java.util.Arrays.copyOfRange(data, (int) entry[0], (int) (entry[0] + entry[1])));
                }
            }
            if (!identity) { // a PDF names the glyphs of a CID-keyed font by CID
                whole.put("CFF ", cff.whole());
            }
            return assemble(whole, 0x4F54544F);
        }
        Table glyfTable = new Table("glyf");
        ByteArrayOutputStream glyf = new ByteArrayOutputStream();
        ByteArrayOutputStream newLoca = new ByteArrayOutputStream();
        for (int glyph = 0; glyph < numGlyphs; glyph++) {
            putU32(newLoca, glyf.size());
            if (kept.contains(glyph)) {
                glyf.writeBytes(glyfTable.bytes(loca[glyph], (int) (loca[glyph + 1] - loca[glyph])));
                pad(glyf);
            }
        }
        putU32(newLoca, glyf.size());
        Map<String, byte[]> out = new TreeMap<>();
        for (String tag : KEPT_TABLES) {
            long[] entry = tables.get(tag);
            if (entry != null) {
                out.put(tag, java.util.Arrays.copyOfRange(data, (int) entry[0], (int) (entry[0] + entry[1])));
            }
        }
        out.put("glyf", glyf.toByteArray());
        out.put("loca", newLoca.toByteArray());
        byte[] head = out.get("head");
        head[50] = 0;
        head[51] = 1; // long loca offsets
        return assemble(out, 0x00010000);
    }

    /**
     * A font file of {@code tables}, in tag order, with checksums and the head table's
     * checkSumAdjustment set.
     */
    private static byte[] assemble(Map<String, byte[]> out, int version) {
        int count = out.size();
        int search = Integer.highestOneBit(count);
        ByteArrayOutputStream font = new ByteArrayOutputStream();
        putU32(font, version);
        putU16(font, count);
        putU16(font, search * 16);
        putU16(font, Integer.numberOfTrailingZeros(search));
        putU16(font, count * 16 - search * 16);
        long offset = 12 + 16L * count;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        long headOffset = -1;
        for (Map.Entry<String, byte[]> table : out.entrySet()) {
            byte[] bytes = table.getValue();
            if (table.getKey().equals("head")) {
                headOffset = offset + body.size();
                bytes = bytes.clone();
                bytes[8] = bytes[9] = bytes[10] = bytes[11] = 0; // checkSumAdjustment, set below
            }
            font.writeBytes(table.getKey().getBytes(StandardCharsets.ISO_8859_1));
            putU32(font, checksum(bytes));
            putU32(font, offset + body.size());
            putU32(font, bytes.length);
            body.writeBytes(bytes);
            pad(body);
        }
        font.writeBytes(body.toByteArray());
        byte[] result = font.toByteArray();
        if (headOffset < 0) {
            return result;
        }
        long adjustment = (0xB1B0AFBAL - checksum(result)) & 0xFFFFFFFFL;
        int p = (int) headOffset + 8;
        result[p] = (byte) (adjustment >> 24);
        result[p + 1] = (byte) (adjustment >> 16);
        result[p + 2] = (byte) (adjustment >> 8);
        result[p + 3] = (byte) adjustment;
        return result;
    }

    private static void putU16(ByteArrayOutputStream out, int value) {
        out.write(value >> 8);
        out.write(value);
    }

    private static void putU32(ByteArrayOutputStream out, long value) {
        putU16(out, (int) (value >> 16) & 0xFFFF);
        putU16(out, (int) value & 0xFFFF);
    }

    private static void pad(ByteArrayOutputStream out) {
        while (out.size() % 4 != 0) {
            out.write(0);
        }
    }

    private static long checksum(byte[] bytes) {
        long sum = 0;
        for (int i = 0; i < bytes.length; i += 4) {
            long word = 0;
            for (int j = 0; j < 4; j++) {
                word = word << 8 | (i + j < bytes.length ? bytes[i + j] & 0xFF : 0);
            }
            sum += word;
        }
        return sum & 0xFFFFFFFFL;
    }

    /** Six capital letters that name the subset (9.6.4), from the glyphs it keeps. */
    private static String tag(List<Integer> kept) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (int glyph : kept) {
                sha.update((byte) (glyph >> 8));
                sha.update((byte) glyph);
            }
            byte[] digest = sha.digest();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                out.append((char) ('A' + (digest[i] & 0xFF) % 26));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] toUnicode(Map<Integer, String> used) {
        List<Map.Entry<Integer, String>> entries = new ArrayList<>(new TreeMap<>(used).entrySet());
        StringBuilder out = new StringBuilder("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
                + "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n"
                + "/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n"
                + "1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n");
        for (int i = 0; i < entries.size(); i += 100) { // at most 100 entries a block (9.10.3)
            List<Map.Entry<Integer, String>> block = entries.subList(i, Math.min(i + 100, entries.size()));
            out.append(block.size()).append(" beginbfchar\n");
            for (Map.Entry<Integer, String> entry : block) {
                out.append(String.format("<%04X> <", entry.getKey()));
                String text = entry.getValue();
                if (text.startsWith(Paragraph.PART)) {
                    text = text.substring(1);
                }
                if (text.isEmpty()) { // a part of a letter that another glyph stands for
                    text = "\u200B";
                }
                for (byte b : text.getBytes(StandardCharsets.UTF_16BE)) {
                    out.append(String.format("%02X", b & 0xFF));
                }
                out.append(">\n");
            }
            out.append("endbfchar\n");
        }
        out.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n");
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /** The W array (9.7.4.3): runs of consecutive glyphs and their widths. */
    private PdfArray widths(Map<Integer, String> used) {
        PdfArray out = new PdfArray();
        List<Integer> run = new ArrayList<>();
        int previous = -2;
        for (int glyph : new TreeSet<>(used.keySet())) {
            if (glyph != previous + 1 && !run.isEmpty()) {
                out.add(run.get(0)).add(runWidths(run));
                run.clear();
            }
            run.add(glyph);
            previous = glyph;
        }
        if (!run.isEmpty()) {
            out.add(run.get(0)).add(runWidths(run));
        }
        return out;
    }

    private PdfArray runWidths(List<Integer> run) {
        PdfArray widths = new PdfArray();
        for (int glyph : run) {
            widths.add(width(glyph));
        }
        return widths;
    }

    /**
     * Adds the font's objects, embedding the glyphs in {@code used}, with {@code add}; returns the
     * Type 0 font's reference. The order is fixed, so every language writes the same bytes: font
     * program, descriptor, CIDFont, ToUnicode CMap, Type 0 font.
     */
    PdfReference write(Function<PdfObject, PdfReference> add, Map<Integer, String> used) {
        List<Integer> kept = keptGlyphs(used);
        byte[] program = cffSubset(kept);
        boolean partial = program != null || subset && cff == null;
        PdfName baseFont = new PdfName(partial ? tag(kept) + "+" + name : name);
        if (program == null) {
            program = program(new HashSet<>(kept));
        }
        PdfReference fontFile = add.apply(cff != null // a bare CFF font, or a whole OpenType font (9.9, Table 126)
                ? new PdfStream(program,
                        new PdfDictionary().put("Subtype", new PdfName(partial ? "CIDFontType0C" : "OpenType")))
                : new PdfStream(program, new PdfDictionary().put("Length1", program.length)));
        int flags = 4 | (fixedPitch ? 1 : 0) | (italicAngle != 0 ? 64 : 0); // symbolic (9.8.2)
        PdfArray box = new PdfArray();
        for (int v : bbox) {
            box.add(scale(v));
        }
        PdfObject angle = (italicAngle & 0xFFFF) == 0 ? new PdfInteger(italicAngle >> 16)
                : new PdfReal(italicAngle / 65536.0);
        PdfReference descriptor = add.apply(new PdfDictionary()
                .put("Type", new PdfName("FontDescriptor"))
                .put("FontName", baseFont)
                .put("Flags", flags)
                .put("FontBBox", box)
                .put("ItalicAngle", angle)
                .put("Ascent", ascent)
                .put("Descent", descent)
                .put("CapHeight", capHeight)
                .put("StemV", 80)
                .put(cff != null ? "FontFile3" : "FontFile2", fontFile));
        // CFF outlines make a CIDFontType0, whose CIDs are the glyph numbers of the font's CFF.
        PdfDictionary cidDictionary = new PdfDictionary()
                .put("Type", new PdfName("Font"))
                .put("Subtype", new PdfName(cff != null ? "CIDFontType0" : "CIDFontType2"))
                .put("BaseFont", baseFont)
                .put("CIDSystemInfo", new PdfDictionary()
                        .put("Registry", new PdfString("Adobe".getBytes(StandardCharsets.US_ASCII)))
                        .put("Ordering", new PdfString("Identity".getBytes(StandardCharsets.US_ASCII)))
                        .put("Supplement", 0))
                .put("FontDescriptor", descriptor)
                .put("W", widths(used));
        if (cff == null) {
            cidDictionary.put("CIDToGIDMap", new PdfName("Identity"));
        }
        PdfReference cidFont = add.apply(cidDictionary);
        PdfReference toUnicode = add.apply(new PdfStream(toUnicode(used)));
        return add.apply(new PdfDictionary()
                .put("Type", new PdfName("Font"))
                .put("Subtype", new PdfName("Type0"))
                .put("BaseFont", baseFont)
                .put("Encoding", new PdfName("Identity-H"))
                .put("DescendantFonts", PdfArray.of(cidFont))
                .put("ToUnicode", toUnicode));
    }
}
