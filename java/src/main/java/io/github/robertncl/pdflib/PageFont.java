package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    private final PdfReader reader;
    private final TextExtractor.Extractor page;
    private final boolean composite;
    private final CMap toUnicode;
    private final boolean utf16; // whether the codes are UTF-16, by a name where the ToUnicode stream should be
    /** The width of a space, or what stands for it: a quarter of the font's size. */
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
    // composite fonts
    private CMap encoding = CMap.IDENTITY; // null if it is not known
    private Cjk.Collection collection; // of the CIDs, if it is one whose text is known
    private double defaultWidth = 1000;
    private CidWidths cidWidths;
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
        if (new PdfName("Type3").equals(font.get("Subtype"))
                && reader.resolve(font.get("FontMatrix")) instanceof PdfArray matrix && matrix.size() == 6) {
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
        double width = composite ? 0 : width(1, 32);
        space = width > 0 ? width : 0.25 * (scale > 0 ? 1000 * scale : 1);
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

    // composite fonts (9.7)

    private void initComposite(PdfDictionary font) {
        PdfObject enc = reader.resolve(font.get("Encoding"));
        if (enc instanceof PdfStream stream) {
            CMap cmap = page.cmap(stream);
            encoding = cmap != null ? cmap : CMap.IDENTITY;
        } else if (enc instanceof PdfName name) {
            encoding = CMap.predefined(name.getValue());
        }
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
                cidWidths = page.cidWidths(w);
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

        /** Its text, in the order it is read. */
        String text() {
            return PageFont.this.text(size, code);
        }

        /** Its width in text space, before the font size. */
        double width() {
            return PageFont.this.width(size, code);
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
                return text;
            }
        }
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
                return "";
            }
            String text = GlyphNames.text(name, dingbats);
            if (text != null) {
                return text;
            }
        }
        char ch = name == null && table.charAt(code) != 0 ? table.charAt(code) : fallback.charAt(code);
        return ch == 0 ? "" : String.valueOf(ch);
    }

    private double width(int size, long code) {
        if (!composite) {
            return simpleWidth((int) code) * scale;
        }
        Double width = encoding != null && cidWidths != null ? cidWidths.get(cid(size, code)) : null;
        return (width != null ? width : defaultWidth) * scale;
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
     * A {@code W} array (9.7.4.3): {@code c [w1 w2 ...]} or {@code c_first c_last w}. Lists count
     * before ranges, and earlier entries before later ones.
     */
    static final class CidWidths {
        private static final long FAR = 1L << 40; // beyond any CID

        private final PdfReader reader;
        private final List<PdfArray> lists = new ArrayList<>();
        private final List<Long> starts = new ArrayList<>(); // the first CID of each
        private final List<Double> widths = new ArrayList<>(); // of the ranges
        private final CMap.Ranges inLists;
        private final CMap.Ranges inRanges;

        CidWidths(PdfReader reader, PdfArray array) {
            this.reader = reader;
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
                    if (list.size() > 0 && Math.abs(first) < FAR) {
                        lists.add(list);
                        starts.add(first);
                        listed.add(new long[] {first, first + list.size() - 1});
                    }
                    i += 2;
                } else if (i + 2 < array.size() && following instanceof PdfInteger last) {
                    Double width = TextExtractor.number(reader.resolve(array.get(i + 2)));
                    if (width != null && first <= last.getValue()) {
                        widths.add(width);
                        ranges.add(new long[] {first, Math.min(last.getValue(), Long.MAX_VALUE - 1)});
                    }
                    i += 3;
                } else {
                    break;
                }
            }
            inLists = new CMap.Ranges(listed);
            inRanges = new CMap.Ranges(ranges);
        }

        /** The width of a CID, or null if the array does not give it. */
        Double get(long cid) {
            int i = inLists.find(cid);
            if (i >= 0) {
                Double width = number(reader, lists.get(i).get((int) (cid - starts.get(i))));
                if (width != null) {
                    return width;
                }
            }
            i = inRanges.find(cid);
            return i >= 0 ? widths.get(i) : null;
        }
    }
}
