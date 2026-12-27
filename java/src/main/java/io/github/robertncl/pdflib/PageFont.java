package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.IntStream;

/**
 * What reading text needs from a font of a page (ISO 32000-1:2008): the codes in a string, their
 * text and their widths. Simple fonts and their encodings (9.6), and composite fonts (9.7).
 *
 * <p>Fonts may share large arrays, and a file can hold very many fonts, so a font looks up only
 * what the text shown with it needs.
 */
final class PageFont {

    private static final Map<String, String> STANDARD_ALIASES = Map.ofEntries(
            Map.entry("Arial", "Helvetica"), Map.entry("Arial,Bold", "Helvetica-Bold"),
            Map.entry("Arial,Italic", "Helvetica-Oblique"), Map.entry("Arial,BoldItalic", "Helvetica-BoldOblique"),
            Map.entry("TimesNewRoman", "Times-Roman"), Map.entry("TimesNewRoman,Bold", "Times-Bold"),
            Map.entry("TimesNewRoman,Italic", "Times-Italic"), Map.entry("TimesNewRoman,BoldItalic", "Times-BoldItalic"),
            Map.entry("CourierNew", "Courier"), Map.entry("CourierNew,Bold", "Courier-Bold"),
            Map.entry("CourierNew,Italic", "Courier-Oblique"), Map.entry("CourierNew,BoldItalic", "Courier-BoldOblique"));
    private static final String NO_TABLE = "\0".repeat(256);
    private static final int NONSYMBOLIC = 1 << 5; // the flag of a font descriptor for the usual Latin letters
    // How far a glyph reaches below and above its baseline, and Chinese characters in the middle of vertical lines; and
    // a glyph of a Type 3 font when nothing says what it paints.
    static final double BOTTOM = -0.2;
    static final double TOP = 0.8;
    private static final double LOWEST = -0.5;
    private static final double HIGHEST = 1.5;
    // How far a glyph reaches to the left and right that is 0 wide: it may be a mark on the one before it, or its width
    // may just be wrong.
    private static final double BEFORE = -0.5;
    private static final double AFTER = 1;
    private static final double FOOT = -120;
    private static final double HEAD = 880;

    private final PdfReader reader;
    private final TextExtractor.Extractor page;
    private final boolean composite;
    /** Whether text goes from top to bottom (9.7.4.3). */
    private boolean vertical;
    /** Whether it is known which bytes of a string are a code, so that one glyph can be told from the next. */
    private boolean splits = true;
    private final CMap toUnicode;
    private final boolean utf16; // whether the codes are UTF-16, by a name where the ToUnicode stream should be
    /** How large the type is for a font size of 1: that large, but for some Type 3 fonts. */
    final double em;
    /** The width of a space, or what stands for it: a quarter of an em. */
    final double space;
    private double scale = 0.001; // glyph space to text space; Type 3 fonts give a FontMatrix
    private PdfDictionary described; // the dictionary that has the font descriptor
    private FontProgram program; // what the font's own program says, read when a text needs it
    private boolean programWanted = true;
    // simple fonts
    private int standard = -1;
    private String table; // the text of the 256 codes of the encoding the font starts from; 0 is none
    private String fallback = EncodingData.WIN_ANSI; // the text of codes that the encoding has none for
    private Map<Integer, String> differences = Map.of(); // the names of the glyphs that are others
    private boolean dingbats;
    private long first;
    private PdfArray widths = new PdfArray();
    private double missingWidth;
    private Drawn drawn; // how the glyphs of a Type 3 font are drawn, if the page needs their boxes
    // composite fonts
    private CMap encoding = CMap.IDENTITY; // null if it is not known
    private Cjk.Collection collection; // of the CIDs, if it is one whose text is known
    private double defaultWidth = 1000;
    private CidMetrics cidWidths;
    // In vertical lines: how far the glyphs go up, and how high above their origin the text position is.
    private double defaultAdvance = -1000;
    private double defaultHeight = 880;
    private CidMetrics cidHeights;
    private boolean showsGlyphs; // whether the CIDs are numbers of glyphs, or are made into them by a map
    private byte[] glyphNumbers; // that map

    PageFont(PdfReader reader, PdfDictionary font, TextExtractor.Extractor page) {
        this.reader = reader;
        this.page = page;
        composite = new PdfName("Type0").equals(font.get("Subtype"));
        described = font;
        PdfObject codes = reader.resolve(font.get("ToUnicode"));
        toUnicode = codes instanceof PdfStream stream ? page.cmap(stream) : null;
        utf16 = codes instanceof PdfName name && name.getValue().startsWith("Identity");
        boolean type3 = new PdfName("Type3").equals(font.get("Subtype"));
        if (type3 && reader.resolve(font.get("FontMatrix")) instanceof PdfArray matrix && matrix.size() == 6) {
            Double value = TextExtractor.number(reader.resolve(matrix.get(0)));
            if (value != null && Double.isFinite(value)) {
                scale = value;
            }
        }
        if (composite) {
            initComposite(font);
        } else {
            initSimple(font);
        }
        em = type3 && !composite ? type3Em() : 1;
        if (type3 && !composite && page.boxes) {
            drawn = type3Glyphs(font);
        }
        double width = !composite && hasSpace() ? width(1, 32) : 0;
        space = width > 0 ? width : 0.25 * em;
    }

    /** Whether code 32 is a space, and not another glyph. */
    private boolean hasSpace() {
        String text = toUnicode != null ? toUnicode.text(1, 32) : null;
        if (text == null) {
            text = encoded(32);
        }
        return text.equals(" ") || text.equals("\u00a0");
    }

    // simple fonts (9.6)

    private void initSimple(PdfDictionary font) {
        String name = reader.resolve(font.get("BaseFont")) instanceof PdfName base ? base.getValue() : "";
        if (name.length() > 7 && name.charAt(6) == '+') { // a subset prefix, such as ABCDEF+
            name = name.substring(7);
        }
        String std = STANDARD_ALIASES.getOrDefault(name, name);
        standard = Arrays.asList(Standard14Data.NAMES).indexOf(std);

        long flags = 0;
        if (reader.resolve(font.get("FontDescriptor")) instanceof PdfDictionary descriptor) {
            Double value = TextExtractor.number(reader.resolve(descriptor.get("MissingWidth")));
            if (value != null) {
                missingWidth = value;
            }
            flags = reader.resolve(descriptor.get("Flags")) instanceof PdfInteger bits ? bits.getValue() : 0;
        }

        // The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding. The glyphs of a
        // TrueType font are chosen by its program, which is mostly made for WinAnsiEncoding, unless the font is
        // said to be nonsymbolic (9.6.6.4).
        dingbats = std.equals("ZapfDingbats");
        if (dingbats || std.equals("Symbol")) {
            table = dingbats ? EncodingData.ZAPF_DINGBATS : EncodingData.SYMBOL;
            fallback = NO_TABLE;
        } else {
            boolean isTrueType = new PdfName("TrueType").equals(font.get("Subtype")) && (flags & NONSYMBOLIC) == 0;
            table = isTrueType ? EncodingData.WIN_ANSI : EncodingData.STANDARD;
        }
        PdfObject base = reader.resolve(font.get("Encoding"));
        if (base instanceof PdfDictionary dict) {
            base = reader.resolve(dict.get("BaseEncoding"));
            if (reader.resolve(dict.get("Differences")) instanceof PdfArray array) {
                differences = page.differences(array);
            }
        }
        String named = !(base instanceof PdfName encodingName) ? null : switch (encodingName.getValue()) {
            case "StandardEncoding" -> EncodingData.STANDARD;
            case "WinAnsiEncoding" -> EncodingData.WIN_ANSI;
            case "MacRomanEncoding" -> EncodingData.MAC_ROMAN;
            default -> null;
        };
        if (named != null) {
            table = named;
            programWanted = false;
        }
        if (reader.resolve(font.get("FirstChar")) instanceof PdfInteger start
                && reader.resolve(font.get("Widths")) instanceof PdfArray array) {
            first = start.getValue();
            widths = array;
        }
    }

    /**
     * How large an em of a Type 3 font is in text space. Its matrix may make its glyphs of any size, and nothing
     * says how large they are meant to be, but letters are about half an em wide.
     */
    private double type3Em() {
        int size = Math.min(widths.size(), 256);
        page.count(size / 8);
        double[] found = IntStream.range(0, size).mapToObj(i -> number(reader, widths.get(i))).filter(Objects::nonNull)
                .mapToDouble(value -> Math.abs(value * scale)).filter(width -> 0 < width && width < 1e6).sorted().toArray();
        double median = found.length > 0 ? found[found.length / 2] : 0.5;
        return 0.2 <= median && median <= 1.5 ? 1 : 2 * median;
    }

    /**
     * How a Type 3 font draws its glyphs: their descriptions (or null), a box around all of them if the font gives a
     * likely one, else null, and its matrix.
     */
    private record Drawn(PdfDictionary glyphs, double[] common, double[] matrix) {
    }

    private Drawn type3Glyphs(PdfDictionary font) {
        PdfDictionary glyphs = reader.resolve(font.get("CharProcs")) instanceof PdfDictionary d ? d : null;
        double[] matrix = numbers(reader.resolve(font.get("FontMatrix")), 6);
        if (matrix == null) {
            matrix = new double[] {scale, 0, 0, Math.abs(scale), 0, 0};
        }
        double[] common = numbers(reader.resolve(font.get("FontBBox")), 4);
        if (common != null) {
            double[] box = Redactor.box(matrix, common[0], common[1], common[2], common[3]);
            if (!(box[0] < box[2] && box[1] < box[3] && Math.max(box[2] - box[0], box[3] - box[1]) >= 0.1 * em)) {
                common = null; // some have a box like a point
            }
        }
        return new Drawn(glyphs, common, matrix);
    }

    /**
     * The box of a glyph of a Type 3 font: from {@code left} to {@code right} at least, with what its description
     * says that it paints (9.6.5), or if that says nothing, what the font says that its glyphs paint.
     */
    private double[] type3Box(int code, double left, double right) {
        String name = differences.get(code);
        double[] painted = drawn.glyphs != null && name != null ? page.painted(drawn.glyphs.get(name)) : null;
        if (painted == null) {
            painted = drawn.common;
        }
        double bottom = painted != null ? BOTTOM : LOWEST;
        double top = painted != null ? TOP : HIGHEST;
        if (drawn.matrix[3] < 0) { // upside down, for a text matrix that turns it over again
            double lowest = -top;
            top = -bottom;
            bottom = lowest;
        }
        bottom *= em;
        top *= em;
        if (painted == null) {
            return new double[] {left, bottom, right, top};
        }
        double[] box = Redactor.box(drawn.matrix, painted[0], painted[1], painted[2], painted[3]);
        return new double[] {Math.min(left, box[0]), Math.min(bottom, box[1]), Math.max(right, box[2]),
            Math.max(top, box[3])};
    }

    // composite fonts (9.7)

    private void initComposite(PdfDictionary font) {
        PdfObject enc = reader.resolve(font.get("Encoding"));
        if (enc instanceof PdfStream stream) {
            CMap cmap = page.cmap(stream);
            encoding = cmap != null ? cmap : CMap.IDENTITY;
            splits = cmap != null;
        } else if (enc instanceof PdfName name) {
            encoding = CMap.predefined(name.getValue());
            splits = encoding != null;
            vertical = encoding == null && name.getValue().endsWith("-V");
        }
        vertical |= encoding != null && encoding.vertical;
        collection = encoding != null ? encoding.collection() : null;
        if (reader.resolve(font.get("DescendantFonts")) instanceof PdfArray array && array.size() > 0
                && reader.resolve(array.get(0)) instanceof PdfDictionary descendant) {
            described = descendant;
            showsGlyphs = new PdfName("CIDFontType2").equals(descendant.get("Subtype"));
            Double width = TextExtractor.number(reader.resolve(descendant.get("DW")));
            if (width != null) {
                defaultWidth = width;
            }
            if (reader.resolve(descendant.get("W")) instanceof PdfArray w) {
                cidWidths = page.cidMetrics(w, 1);
            }
            if (vertical) {
                if (reader.resolve(descendant.get("DW2")) instanceof PdfArray heights && heights.size() >= 2) {
                    Double height = TextExtractor.number(reader.resolve(heights.get(0)));
                    Double advance = TextExtractor.number(reader.resolve(heights.get(1)));
                    if (height != null && advance != null) {
                        defaultAdvance = advance;
                        defaultHeight = height;
                    }
                }
                if (reader.resolve(descendant.get("W2")) instanceof PdfArray heights) {
                    cidHeights = page.cidMetrics(heights, 3);
                }
            }
            if (collection == null && reader.resolve(descendant.get("CIDSystemInfo")) instanceof PdfDictionary system
                    && reader.resolve(system.get("Ordering")) instanceof PdfString ordering) {
                collection = Cjk.collection(new String(ordering.getValue(), StandardCharsets.ISO_8859_1));
            }
        }
    }

    /** The text of a character by the font's own program (9.7.4.2). */
    private String fromProgram(long cid) {
        FontProgram own = embedded();
        if (own == null) {
            return "";
        }
        long glyph = cid;
        if (glyphNumbers != null) {
            int i = (int) Math.min(2 * cid, glyphNumbers.length);
            glyph = i + 2 <= glyphNumbers.length ? (glyphNumbers[i] & 0xFF) << 8 | glyphNumbers[i + 1] & 0xFF : 0;
        }
        return own.text(glyph, showsGlyphs);
    }

    // common

    /** What the program of the font says; null if it is not embedded, or cannot be read. */
    private FontProgram embedded() {
        if (programWanted) {
            programWanted = false;
            try {
                program = readProgram();
            } catch (PdfException e) {
                // the text is read without it
            }
        }
        return program;
    }

    private FontProgram readProgram() {
        if (reader.resolve(described.get("FontDescriptor")) instanceof PdfDictionary descriptor) {
            for (String key : new String[] {"FontFile", "FontFile2", "FontFile3"}) {
                if (reader.resolve(descriptor.get(key)) instanceof PdfStream stream) {
                    if (composite && showsGlyphs && reader.resolve(described.get("CIDToGIDMap")) instanceof PdfStream map) {
                        glyphNumbers = page.glyphNumbers(map);
                        if (glyphNumbers == null) {
                            return null; // which glyphs are shown is not known
                        }
                    }
                    return page.program(stream);
                }
            }
        }
        return null;
    }

    /** The glyphs of a string, one at a time. */
    final class Glyphs {
        private final byte[] data;
        private int pos;
        /** How many bytes the code of the glyph has. */
        int size;
        private long code;

        private Glyphs(byte[] data) {
            this.data = data;
        }

        boolean next() {
            pos += size;
            if (pos >= data.length) {
                return false;
            }
            size = !composite ? 1 : Math.min(encoding != null ? encoding.spaces.size(data, pos) : 2, data.length - pos);
            code = 0;
            for (int i = 0; i < size; i++) {
                code = code << 8 | (data[pos + i] & 0xFF);
            }
            return true;
        }

        /** Its text, in the order it is read; null if nothing says what it is. */
        String text() {
            return PageFont.this.text(size, code);
        }

        /** How far it goes along the line in text space, before the font size: up, in vertical writing. */
        double advance() {
            return PageFont.this.advance(size, code);
        }

        /**
         * Where the glyph is around the text position, before the font size: its left, bottom, right and top; and
         * how much further on what follows it may be than its advance says: 0 if that is known.
         */
        double[] box() {
            return PageFont.this.box(size, code);
        }

        /** Whether word spacing applies to it (9.3.3). */
        boolean isSpace() {
            return size == 1 && code == 32;
        }
    }

    Glyphs glyphs(byte[] data) {
        return new Glyphs(data);
    }

    private String text(int size, long code) {
        if (toUnicode != null) {
            String text = toUnicode.text(size, code);
            if (text != null) {
                return text; // which may be empty
            }
        }
        String text = textByEncoding(size, code);
        return text.isEmpty() ? null : text;
    }

    private String textByEncoding(int size, long code) {
        if (!composite) {
            FontProgram own = differences.containsKey((int) code) ? null : embedded();
            String text = own != null ? own.encoded((int) code, dingbats) : "";
            return text.isEmpty() ? encoded((int) code) : text;
        }
        String text = encoding != null ? encoding.encodedText(size, code) : null;
        if (text != null) {
            return text;
        }
        if (utf16 && size == 2 && code != 0) {
            return code >= 0xD800 && code <= 0xDFFF ? "\uFFFD" : String.valueOf((char) code);
        }
        if (encoding == null) {
            return "";
        }
        long cid = cid(size, code);
        text = fromProgram(cid);
        return text.isEmpty() && collection != null ? collection.text(cid) : text;
    }

    /**
     * The text of a code of a simple font by the encoding that the PDF gives. Where that says
     * nothing the code is taken for text, as other readers do: glyphs made for one document often
     * have just numbers for names.
     */
    private String encoded(int code) {
        String name = differences.get(code);
        if (name != null) {
            if (name.equals(".notdef")) {
                return code == 32 ? " " : ""; // a font needs no glyph for a space
            }
            String text = GlyphNames.text(name, dingbats);
            if (text != null) {
                return text;
            }
        }
        char ch = name == null && table.charAt(code) != 0 ? table.charAt(code) : fallback.charAt(code);
        return ch == 0 ? "" : String.valueOf(ch);
    }

    boolean isVertical() {
        return vertical;
    }

    boolean splits() {
        return splits;
    }

    private double width(int size, long code) {
        if (!composite) {
            return simpleWidth((int) code) * scale;
        }
        double[] found = cidMetrics(cidWidths, size, code);
        return (found != null ? found[0] : defaultWidth) * scale;
    }

    private double[] cidMetrics(CidMetrics metrics, int size, long code) {
        return metrics != null && encoding != null ? metrics.get(cid(size, code)) : null;
    }

    private double advance(int size, long code) {
        if (!vertical) {
            return width(size, code);
        }
        double[] found = cidMetrics(cidHeights, size, code);
        return (found != null ? found[0] : defaultAdvance) * scale;
    }

    private double[] box(int size, long code) {
        double width = width(size, code);
        if (!vertical) {
            if (!composite) {
                return simpleBox((int) code, width);
            }
            return width != 0 ? new double[] {Math.min(width, 0.0), BOTTOM, Math.abs(width), TOP, 0}
                    : new double[] {BEFORE, BOTTOM, AFTER, TOP, 0};
        }
        // The glyph's origin is not at the text position but to the left of it and below: the glyph hangs from it.
        double[] found = cidMetrics(cidHeights, size, code);
        double advance = found != null ? found[0] : defaultAdvance;
        double height = found != null ? found[2] : defaultHeight;
        double left = found != null ? -found[1] * scale : -width / 2;
        double right = left + width;
        if (width <= 0) {
            left = -0.5;
            right = 0.5;
        }
        if (advance < 0) {
            return new double[] {left, advance * scale, right, 0, 0};
        }
        // Glyphs that lie on each other, or go up.
        return new double[] {left, Math.min(FOOT - height, 0.0) * scale, right, Math.max(HEAD - height, advance) * scale, 0};
    }

    /** The box of a glyph of a simple font: across its advance, or an em wide if nothing says how wide it is. */
    private double[] simpleBox(int code, double width) {
        boolean known = isMeasured(code);
        double end = known ? width : scale >= 0 ? em : -em;
        double[] box = end != 0 ? new double[] {Math.min(end, 0.0), BOTTOM, Math.abs(end), TOP}
                : new double[] {BEFORE * em, BOTTOM, AFTER * em, TOP};
        if (drawn != null) {
            box = type3Box(code, box[0], box[2]);
        }
        return new double[] {box[0], box[1], box[2], box[3], known ? 0 : scale >= 0 ? box[2] : box[0]};
    }

    /** Whether something says how wide a glyph is: the font, or the metrics of the standard 14 fonts. */
    private boolean isMeasured(int code) {
        if (first <= code && first > code - widths.size() && number(reader, widths.get((int) (code - first))) != null) {
            return true;
        }
        if (standard < 0) {
            return missingWidth != 0;
        }
        String ch = encoded(code);
        if (Standard14Data.SYMBOLIC[standard]) { // unless its encoding is changed: the metrics are for its own
            return Standard14Data.WIDTHS[standard][code] > 0
                    && ch.equals(table.charAt(code) == 0 ? "" : String.valueOf(table.charAt(code)));
        }
        return ch.codePointCount(0, ch.length()) == 1 && StandardFont.winAnsiCode(ch.codePointAt(0)) != null;
    }

    private long cid(int size, long code) {
        return Math.max(0, encoding.cid(CMap.key(size, code)));
    }

    private double simpleWidth(int code) {
        if (first <= code && first > code - widths.size()) {
            Double width = number(reader, widths.get((int) (code - first)));
            if (width != null) {
                return width;
            }
        }
        if (standard < 0) {
            return missingWidth;
        }
        // The metrics of the standard 14 fonts are by WinAnsi code, or by the font's own.
        int[] metrics = Standard14Data.WIDTHS[standard];
        if (Standard14Data.SYMBOLIC[standard]) {
            return metrics[code];
        }
        String ch = encoded(code);
        Integer win = ch.codePointCount(0, ch.length()) == 1 ? StandardFont.winAnsiCode(ch.codePointAt(0)) : null;
        return win != null ? metrics[win] : 0;
    }

    /** The numbers of an array that has as many, and nothing else; else null. */
    private double[] numbers(PdfObject obj, int count) {
        if (!(obj instanceof PdfArray array) || array.size() != count) {
            return null;
        }
        double[] values = new double[count];
        for (int i = 0; i < count; i++) {
            Double value = number(reader, array.get(i));
            if (value == null) {
                return null;
            }
            values[i] = value;
        }
        return values;
    }

    /** A number in an array; null if it is something else, or cannot be read. */
    private static Double number(PdfReader reader, PdfObject obj) {
        try {
            return TextExtractor.number(reader.resolve(obj));
        } catch (PdfException e) {
            return null;
        }
    }

    /** The glyph names that a {@code Differences} array gives to codes (9.6.6.1). */
    static Map<Integer, String> readDifferences(PdfReader reader, PdfArray array) {
        Map<Integer, String> names = new HashMap<>();
        long code = 0;
        for (PdfObject item : array) {
            item = reader.resolve(item);
            if (item instanceof PdfInteger integer) {
                code = integer.getValue();
            } else if (item instanceof PdfName glyph) {
                if (code >= 0 && code <= 255) {
                    names.put((int) code, glyph.getValue());
                }
                code++;
            }
        }
        return names;
    }

    /**
     * A {@code W} array (9.7.4.3): {@code c [w1 w2 ...]} or {@code c_first c_last w}, or a {@code W2}
     * array, which has three numbers in place of each width. Lists count before ranges, and earlier
     * entries before later ones.
     */
    static final class CidMetrics {
        private static final long FAR = 1L << 40; // beyond any CID

        private final PdfReader reader;
        private final int count;
        private final List<PdfArray> lists = new ArrayList<>();
        private final List<Long> starts = new ArrayList<>(); // the first CID of each
        private final List<double[]> numbers = new ArrayList<>(); // of the ranges
        private final CMap.Ranges inLists;
        private final CMap.Ranges inRanges;

        CidMetrics(PdfReader reader, PdfArray array, int count) {
            this.reader = reader;
            this.count = count;
            List<long[]> listed = new ArrayList<>();
            List<long[]> ranges = new ArrayList<>();
            int i = 0;
            while (i + 1 < array.size()) {
                if (!(reader.resolve(array.get(i)) instanceof PdfInteger start)) {
                    break;
                }
                long first = start.getValue();
                PdfObject following = reader.resolve(array.get(i + 1));
                if (following instanceof PdfArray list) {
                    if (list.size() >= count && Math.abs(first) < FAR) {
                        lists.add(list);
                        starts.add(first);
                        listed.add(new long[] {first, first + list.size() / count - 1});
                    }
                    i += 2;
                } else if (i + 1 + count < array.size() && following instanceof PdfInteger last) {
                    double[] given = new double[count];
                    boolean all = true;
                    for (int k = 0; k < count; k++) {
                        Double value = TextExtractor.number(reader.resolve(array.get(i + 2 + k)));
                        all &= value != null;
                        given[k] = value != null ? value : 0;
                    }
                    if (all && first <= last.getValue()) {
                        numbers.add(given);
                        ranges.add(new long[] {first, Math.min(last.getValue(), Long.MAX_VALUE - 1)});
                    }
                    i += 2 + count;
                } else {
                    break;
                }
            }
            inLists = new CMap.Ranges(listed);
            inRanges = new CMap.Ranges(ranges);
        }

        /** The numbers for a CID, or null if the array does not give them. */
        double[] get(long cid) {
            int i = inLists.find(cid);
            if (i >= 0) {
                int start = (int) (cid - starts.get(i)) * count;
                double[] given = new double[count];
                boolean all = true;
                for (int k = 0; k < count && all; k++) {
                    Double value = number(reader, lists.get(i).get(start + k));
                    all = value != null;
                    given[k] = all ? value : 0;
                }
                if (all) {
                    return given;
                }
            }
            i = inRanges.find(cid);
            return i >= 0 ? numbers.get(i) : null;
        }
    }
}
