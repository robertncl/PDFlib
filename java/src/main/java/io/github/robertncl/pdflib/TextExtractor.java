package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Text extraction (ISO 32000-1:2008, section 9): text objects and operators (9.4), text state
 * (9.3), simple fonts and their encodings (9.6.6, Annex D), composite fonts and CMaps (9.7), and
 * ToUnicode CMaps (9.10).
 *
 * <p>The extractor runs a page's content stream, works out where each piece of text lands on the
 * page, and then reads the pieces back in lines, top to bottom and left to right, adding a space
 * where a gap is wider than about half a space. Form XObjects are followed.
 *
 * <p>Untrusted files: the work for one page is capped at {@link #MAX_OPERATIONS} content
 * operators and {@link #MAX_CONTENT_BYTES} bytes of content, counting those in forms each time a
 * form is drawn, so a file of forms that draw each other many times over cannot run for hours, and
 * neither can a small form of nothing but white space drawn again and again. Past either cap,
 * {@link PdfSyntaxException} is thrown. Each stream (contents, form or CMap) is decoded once per
 * page, however often it is used.
 */
public final class TextExtractor {

    /** The most content operators run to extract one page's text. */
    public static final int MAX_OPERATIONS = 2_000_000;
    static int maxOperations = MAX_OPERATIONS; // tests lower it
    /**
     * The most bytes of content read to extract one page's text: the page's content streams, and
     * each form's content every time the form is drawn.
     */
    public static final long MAX_CONTENT_BYTES = 256L * 1024 * 1024;
    static long maxContentBytes = MAX_CONTENT_BYTES; // tests lower it
    static final int MAX_FORM_DEPTH = 16;
    static final int MAX_STATE_DEPTH = 256;
    static final double[] IDENTITY = {1, 0, 0, 1, 0, 0};
    private static final PdfName FORM = new PdfName("Form");
    private static final Map<String, String> STANDARD_ALIASES = Map.ofEntries(
            Map.entry("Arial", "Helvetica"), Map.entry("Arial,Bold", "Helvetica-Bold"),
            Map.entry("Arial,Italic", "Helvetica-Oblique"), Map.entry("Arial,BoldItalic", "Helvetica-BoldOblique"),
            Map.entry("TimesNewRoman", "Times-Roman"), Map.entry("TimesNewRoman,Bold", "Times-Bold"),
            Map.entry("TimesNewRoman,Italic", "Times-Italic"), Map.entry("TimesNewRoman,BoldItalic", "Times-BoldItalic"),
            Map.entry("CourierNew", "Courier"), Map.entry("CourierNew,Bold", "Courier-Bold"),
            Map.entry("CourierNew,Italic", "Courier-Oblique"), Map.entry("CourierNew,BoldItalic", "Courier-BoldOblique"));

    private TextExtractor() {
    }

    /** One operation of a content stream: an operator and its operands. */
    public record Operation(String operator, List<PdfObject> operands) {
    }

    // -- content streams ---------------------------------------------------

    /**
     * The operations of a content stream (7.8.2). Inline images ({@code BI ... ID ... EI}) are
     * one {@code BI} operation whose operand is the image dictionary; the image data is skipped.
     * Parsing stops quietly at malformed data, as viewers do, keeping what came before.
     */
    public static List<Operation> parseContent(byte[] data) {
        List<Operation> ops = new ArrayList<>();
        for (Span span : contentOperations(data)) {
            ops.add(span.operation());
        }
        return ops;
    }

    /**
     * An operation and where it is in its content stream: from its first operand (or its
     * operator) to the end of its operator, or of the image data for {@code BI}.
     */
    record Span(Operation operation, int start, int end) {
    }

    /** As {@link #parseContent}, with where each operation starts and ends. */
    static List<Span> contentOperations(byte[] data) {
        List<Span> ops = new ArrayList<>();
        int start = -1;
        Parser parser = new Parser(data);
        List<PdfObject> operands = new ArrayList<>();
        int n = data.length;
        try {
            while (true) {
                parser.skipWhitespace();
                int pos = parser.getPosition();
                if (pos >= n) {
                    return ops;
                }
                if (start < 0) {
                    start = pos;
                }
                int c = data[pos] & 0xFF;
                if (c == '/' || c == '(' || c == '<' || c == '[') {
                    operands.add(parser.parseObject());
                    continue;
                }
                if (c == ')' || c == '>' || c == ']' || c == '{' || c == '}') {
                    parser.setPosition(pos + 1); // a stray delimiter
                    continue;
                }
                String token = parser.readToken();
                PdfObject number = Parser.parseNumber(token);
                if (number == Parser.OUT_OF_RANGE) {
                    operands.add(new PdfReal(0));
                    continue;
                }
                if (number != null) {
                    operands.add(number);
                    continue;
                }
                switch (token) {
                    case "true" -> operands.add(PdfBoolean.TRUE);
                    case "false" -> operands.add(PdfBoolean.FALSE);
                    case "null" -> operands.add(PdfNull.INSTANCE);
                    case "BI" -> {
                        PdfDictionary image = inlineImage(parser, data);
                        ops.add(new Span(new Operation("BI", List.of(image)), start, parser.getPosition()));
                        operands = new ArrayList<>();
                        start = -1;
                    }
                    default -> {
                        ops.add(new Span(new Operation(token, operands), start, parser.getPosition()));
                        operands = new ArrayList<>();
                        start = -1;
                    }
                }
            }
        } catch (PdfException e) {
            return ops;
        }
    }

    /** Reads an inline image's dictionary and skips its data, up to and including EI (8.9.7). */
    private static PdfDictionary inlineImage(Parser parser, byte[] data) {
        PdfDictionary image = new PdfDictionary();
        while (true) {
            parser.skipWhitespace();
            if (parser.getPosition() >= data.length) {
                throw new PdfSyntaxException("inline image without ID");
            }
            if (data[parser.getPosition()] == '/') {
                PdfObject key = parser.parseObject();
                PdfObject value = parser.parseObject();
                image.put(((PdfName) key).getValue(), value);
                continue;
            }
            if (!parser.readToken().equals("ID")) {
                throw new PdfSyntaxException("inline image without ID");
            }
            break;
        }
        int pos = parser.getPosition() + 1; // one white-space byte follows ID
        byte[] ei = {'E', 'I'};
        while (true) {
            int found = Parser.indexOf(data, ei, pos);
            if (found < 0) {
                parser.setPosition(data.length);
                return image;
            }
            int before = found > 0 ? data[found - 1] & 0xFF : ' ';
            int after = found + 2 < data.length ? data[found + 2] & 0xFF : ' ';
            if (Parser.isWhitespace(before) && Parser.isWhitespace(after)) {
                parser.setPosition(found + 2);
                return image;
            }
            pos = found + 1;
        }
    }

    // -- CMaps ---------------------------------------------------------------

    /**
     * The parts of a CMap (9.7.5, 9.10.3) text extraction needs: how many bytes each code has,
     * the text for codes (ToUnicode), and the CIDs for codes (an embedded encoding CMap).
     */
    static final class CMap {
        final List<long[]> codespace = new ArrayList<>(); // {byte count, low, high}
        final Map<Long, String> unicode = new HashMap<>(); // key: byte count << 32 | code
        final Map<Long, Integer> cidSingle = new HashMap<>();
        final List<long[]> cidRanges = new ArrayList<>(); // {byte count, low, high, first CID}

        static long key(int size, long code) {
            return ((long) size << 32) | code;
        }

        static CMap parse(byte[] data) {
            CMap cmap = new CMap();
            for (Operation op : parseContent(data)) {
                List<PdfObject> args = op.operands();
                switch (op.operator()) {
                    case "endcodespacerange" -> {
                        for (int i = 0; i + 1 < args.size(); i += 2) {
                            if (args.get(i) instanceof PdfString low && args.get(i + 1) instanceof PdfString high
                                    && low.getValue().length >= 1 && low.getValue().length == high.getValue().length && low.getValue().length <= 4) {
                                cmap.codespace.add(new long[] {low.getValue().length, toInt(low.getValue()), toInt(high.getValue())});
                            }
                        }
                    }
                    case "endbfchar" -> {
                        for (int i = 0; i + 1 < args.size(); i += 2) {
                            if (args.get(i) instanceof PdfString src && src.getValue().length >= 1 && src.getValue().length <= 4) {
                                String text = utf16(args.get(i + 1));
                                if (text != null) {
                                    cmap.unicode.put(key(src.getValue().length, toInt(src.getValue())), text);
                                }
                            }
                        }
                    }
                    case "endbfrange" -> {
                        for (int i = 0; i + 2 < args.size(); i += 3) {
                            cmap.bfRange(args.get(i), args.get(i + 1), args.get(i + 2));
                        }
                    }
                    case "endcidchar" -> {
                        for (int i = 0; i + 1 < args.size(); i += 2) {
                            if (args.get(i) instanceof PdfString src && src.getValue().length >= 1 && src.getValue().length <= 4
                                    && args.get(i + 1) instanceof PdfInteger cid) {
                                cmap.cidSingle.put(key(src.getValue().length, toInt(src.getValue())), (int) cid.getValue());
                            }
                        }
                    }
                    case "endcidrange" -> {
                        for (int i = 0; i + 2 < args.size(); i += 3) {
                            if (args.get(i) instanceof PdfString low && args.get(i + 1) instanceof PdfString high
                                    && low.getValue().length >= 1 && low.getValue().length == high.getValue().length && low.getValue().length <= 4
                                    && args.get(i + 2) instanceof PdfInteger cid) {
                                cmap.cidRanges.add(new long[] {low.getValue().length, toInt(low.getValue()),
                                        toInt(high.getValue()), cid.getValue()});
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
            return cmap;
        }

        private void bfRange(PdfObject lowObj, PdfObject highObj, PdfObject dst) {
            if (!(lowObj instanceof PdfString lowString) || !(highObj instanceof PdfString highString)) {
                return;
            }
            byte[] low = lowString.getValue();
            byte[] high = highString.getValue();
            int size = low.length;
            if (size < 1 || size != high.length || size > 4) {
                return;
            }
            // Only the last byte varies within a range (9.10.3), so a range holds at most 256 codes.
            if (!Arrays.equals(low, 0, size - 1, high, 0, size - 1) || (low[size - 1] & 0xFF) > (high[size - 1] & 0xFF)) {
                return;
            }
            long first = toInt(low);
            int count = (high[size - 1] & 0xFF) - (low[size - 1] & 0xFF) + 1;
            if (dst instanceof PdfArray array) {
                for (int i = 0; i < Math.min(count, array.size()); i++) {
                    String text = utf16(array.get(i));
                    if (text != null) {
                        unicode.put(key(size, first + i), text);
                    }
                }
            } else if (dst instanceof PdfString string && string.getValue().length > 0) {
                byte[] base = string.getValue();
                for (int i = 0; i < count; i++) {
                    // The last byte of the destination is incremented for each code.
                    byte[] value = base.clone();
                    value[value.length - 1] = (byte) ((base[base.length - 1] & 0xFF) + i);
                    String text = utf16(new PdfString(value));
                    if (text != null) {
                        unicode.put(key(size, first + i), text);
                    }
                }
            }
        }

        /** How many bytes the code starting at {@code data[pos]} has (9.7.6.2). */
        int codeLength(byte[] data, int pos) {
            if (codespace.isEmpty()) {
                return 2;
            }
            for (int length = 1; length <= 4; length++) {
                if (pos + length > data.length) {
                    break;
                }
                long value = toInt(Arrays.copyOfRange(data, pos, pos + length));
                for (long[] range : codespace) {
                    if (range[0] == length && inRange(value, range[1], range[2], length)) {
                        return length;
                    }
                }
            }
            // Not in any range: use the shortest length a range has (9.7.6.3).
            long shortest = Long.MAX_VALUE;
            for (long[] range : codespace) {
                shortest = Math.min(shortest, range[0]);
            }
            return (int) shortest;
        }

        Integer cid(int size, long code) {
            Integer cid = cidSingle.get(key(size, code));
            if (cid != null) {
                return cid;
            }
            for (long[] range : cidRanges) {
                if (range[0] == size && range[1] <= code && code <= range[2]) {
                    return (int) (range[3] + code - range[1]);
                }
            }
            return null;
        }
    }

    /** A code space range is checked byte by byte (9.7.6.2). */
    private static boolean inRange(long value, long low, long high, int length) {
        for (int shift = 8 * (length - 1); shift >= 0; shift -= 8) {
            long b = (value >> shift) & 0xFF;
            if (b < ((low >> shift) & 0xFF) || b > ((high >> shift) & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    private static long toInt(byte[] data) {
        long value = 0;
        for (byte b : data) {
            value = (value << 8) | (b & 0xFF);
        }
        return value;
    }

    /** A ToUnicode destination: UTF-16BE bytes (9.10.3); a name gives a glyph name. */
    private static String utf16(PdfObject obj) {
        if (obj instanceof PdfString string) {
            byte[] value = string.getValue();
            if (value.length % 2 != 0) {
                value = Arrays.copyOf(value, value.length + 1);
            }
            return new String(value, StandardCharsets.UTF_16BE);
        }
        if (obj instanceof PdfName name) {
            return glyphText(name.getValue());
        }
        return null;
    }

    /** The text for a glyph name: from the table, or uniXXXX / uXXXX[XX] (Annex D, AGL rules). */
    static String glyphText(String name) {
        int index = Arrays.binarySearch(EncodingData.NAMES, name);
        if (index >= 0) {
            return new String(Character.toChars(EncodingData.NAME_CODES[index]));
        }
        int dot = name.indexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot); // 'a.sc' is a variant of 'a'
        if (!base.equals(name)) {
            index = Arrays.binarySearch(EncodingData.NAMES, base);
            if (index >= 0) {
                return new String(Character.toChars(EncodingData.NAME_CODES[index]));
            }
        }
        if (base.startsWith("uni") && base.length() >= 7 && (base.length() - 3) % 4 == 0) {
            StringBuilder chars = new StringBuilder();
            for (int i = 3; i < base.length(); i += 4) {
                String part = base.substring(i, i + 4);
                if (!isHex(part)) {
                    return null;
                }
                int value = Integer.parseInt(part, 16);
                if (value >= 0xD800 && value <= 0xDFFF) {
                    return null;
                }
                chars.append((char) value);
            }
            return chars.toString();
        }
        if (base.startsWith("u") && base.length() >= 5 && base.length() <= 7 && isHex(base.substring(1))) {
            int value = Integer.parseInt(base.substring(1), 16);
            if (value <= 0x10FFFF && !(value >= 0xD800 && value <= 0xDFFF)) {
                return new String(Character.toChars(value));
            }
        }
        return null;
    }

    private static boolean isHex(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'A' && c <= 'F')) {
                return false;
            }
        }
        return true;
    }

    // -- fonts -----------------------------------------------------------------

    /** What extraction needs from a font: code lengths, text and widths. */
    static final class FontInfo {
        final boolean composite;
        CMap toUnicode;
        double scale = 0.001; // glyph space to text space; Type 3 fonts give a FontMatrix
        // simple fonts
        int standard = -1;
        String[] codes;
        final Map<Integer, Double> widths = new HashMap<>();
        double missingWidth;
        // composite fonts
        CMap encoding;
        boolean identity = true;
        String predefined; // the codes' encoding, for a predefined CJK CMap
        double defaultWidth = 1000;
        final Map<Long, Double> cidWidths = new HashMap<>();
        final List<double[]> cidWidthRanges = new ArrayList<>(); // {low, high, width}

        FontInfo(PdfReader reader, PdfDictionary font, java.util.function.Function<PdfStream, CMap> cmaps) {
            composite = new PdfName("Type0").equals(font.get("Subtype"));
            if (reader.resolve(font.get("ToUnicode")) instanceof PdfStream stream) {
                toUnicode = cmaps.apply(stream);
            }
            if (new PdfName("Type3").equals(font.get("Subtype"))
                    && reader.resolve(font.get("FontMatrix")) instanceof PdfArray matrix && matrix.size() == 6) {
                Double value = number(reader.resolve(matrix.get(0)));
                if (value != null && Double.isFinite(value)) {
                    scale = value;
                }
            }
            if (composite) {
                initComposite(reader, font, cmaps);
            } else {
                initSimple(reader, font);
            }
        }

        private void initSimple(PdfReader reader, PdfDictionary font) {
            String name = reader.resolve(font.get("BaseFont")) instanceof PdfName base ? base.getValue() : "";
            if (name.length() > 7 && name.charAt(6) == '+') { // a subset prefix, such as ABCDEF+
                name = name.substring(7);
            }
            String std = STANDARD_ALIASES.getOrDefault(name, name);
            standard = Arrays.asList(Standard14Data.NAMES).indexOf(std);

            // The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding.
            String table;
            if (std.equals("Symbol")) {
                table = EncodingData.SYMBOL;
            } else if (std.equals("ZapfDingbats")) {
                table = "\0".repeat(256);
            } else {
                table = EncodingData.STANDARD;
            }
            PdfObject encoding = reader.resolve(font.get("Encoding"));
            PdfObject differences = null;
            if (encoding instanceof PdfDictionary dict) {
                if (reader.resolve(dict.get("BaseEncoding")) instanceof PdfName base) {
                    table = base(base.getValue(), table);
                }
                differences = reader.resolve(dict.get("Differences"));
            } else if (encoding instanceof PdfName base) {
                table = base(base.getValue(), table);
            }
            codes = new String[256];
            for (int i = 0; i < 256; i++) {
                char ch = table.charAt(i);
                codes[i] = ch == 0 ? "" : String.valueOf(ch);
            }
            if (differences instanceof PdfArray array) {
                long code = 0;
                for (PdfObject item : array) {
                    item = reader.resolve(item);
                    if (item instanceof PdfInteger integer) {
                        code = integer.getValue();
                    } else if (item instanceof PdfName glyph) {
                        if (code >= 0 && code <= 255) {
                            String text = glyphText(glyph.getValue());
                            codes[(int) code] = text == null ? "" : text;
                        }
                        code++;
                    }
                }
            }
            if (reader.resolve(font.get("FirstChar")) instanceof PdfInteger first
                    && reader.resolve(font.get("Widths")) instanceof PdfArray array) {
                for (int i = 0; i < array.size(); i++) {
                    Double value = number(reader.resolve(array.get(i)));
                    long code = first.getValue() + i;
                    if (value != null && code >= 0 && code <= 255) {
                        widths.put((int) code, value);
                    }
                }
            }
            if (reader.resolve(font.get("FontDescriptor")) instanceof PdfDictionary descriptor) {
                Double value = number(reader.resolve(descriptor.get("MissingWidth")));
                if (value != null) {
                    missingWidth = value;
                }
            }
        }

        private static String base(String name, String fallback) {
            return switch (name) {
                case "StandardEncoding" -> EncodingData.STANDARD;
                case "WinAnsiEncoding" -> EncodingData.WIN_ANSI;
                case "MacRomanEncoding" -> EncodingData.MAC_ROMAN;
                default -> fallback;
            };
        }

        private void initComposite(PdfReader reader, PdfDictionary font,
                java.util.function.Function<PdfStream, CMap> cmaps) {
            PdfObject enc = reader.resolve(font.get("Encoding"));
            if (enc instanceof PdfStream stream) {
                encoding = cmaps.apply(stream);
                identity = encoding == null;
            } else if (enc instanceof PdfName name) {
                String value = name.getValue();
                identity = value.equals("Identity-H") || value.equals("Identity-V");
                // Other predefined CMaps (9.7.5.2, Table 118): the codes are text in a known encoding.
                predefined = identity ? null : Cjk.kind(value);
            }
            PdfObject descendants = reader.resolve(font.get("DescendantFonts"));
            if (descendants instanceof PdfArray array && array.size() > 0
                    && reader.resolve(array.get(0)) instanceof PdfDictionary descendant) {
                Double dw = number(reader.resolve(descendant.get("DW")));
                if (dw != null) {
                    defaultWidth = dw;
                }
                if (reader.resolve(descendant.get("W")) instanceof PdfArray w) {
                    parseW(reader, w);
                }
            }
        }

        /** The W array (9.7.4.3): {@code c [w1 w2 ...]} or {@code c_first c_last w}. */
        private void parseW(PdfReader reader, PdfArray w) {
            List<PdfObject> items = new ArrayList<>();
            for (PdfObject item : w) {
                items.add(reader.resolve(item));
            }
            int i = 0;
            while (i + 1 < items.size()) {
                if (!(items.get(i) instanceof PdfInteger first)) {
                    break;
                }
                PdfObject following = items.get(i + 1);
                if (following instanceof PdfArray array) {
                    for (int j = 0; j < array.size(); j++) {
                        Double value = number(reader.resolve(array.get(j)));
                        if (value != null) {
                            cidWidths.putIfAbsent(first.getValue() + j, value);
                        }
                    }
                    i += 2;
                } else if (i + 2 < items.size() && following instanceof PdfInteger last) {
                    Double value = number(items.get(i + 2));
                    if (value != null) {
                        cidWidthRanges.add(new double[] {first.getValue(), last.getValue(), value});
                    }
                    i += 3;
                } else {
                    break;
                }
            }
        }

        /** The codes in a string, as {byte count, code}. */
        List<long[]> split(byte[] data) {
            List<long[]> result = new ArrayList<>();
            if (!composite) {
                for (byte b : data) {
                    result.add(new long[] {1, b & 0xFF});
                }
                return result;
            }
            int pos = 0;
            while (pos < data.length) {
                int length = encoding != null ? encoding.codeLength(data, pos)
                        : predefined != null ? Cjk.codeLength(predefined, data, pos) : 2;
                length = Math.max(1, Math.min(length, data.length - pos));
                result.add(new long[] {length, toInt(Arrays.copyOfRange(data, pos, pos + length))});
                pos += length;
            }
            return result;
        }

        String text(int size, long code) {
            if (toUnicode != null) {
                String text = toUnicode.unicode.get(CMap.key(size, code));
                if (text != null) {
                    return text;
                }
            }
            if (!composite) {
                return codes[(int) code];
            }
            if (predefined != null) {
                byte[] bytes = new byte[size];
                for (int i = 0; i < size; i++) {
                    bytes[i] = (byte) (code >> (8 * (size - 1 - i)));
                }
                return Cjk.decode(predefined, bytes);
            }
            return "";
        }

        /** The glyph's advance in text space units (before the font size). */
        double width(int size, long code) {
            if (!composite) {
                Double w = widths.get((int) code);
                if (w == null) {
                    w = standard >= 0 ? (double) standardWidth((int) code) : missingWidth;
                }
                return w * scale;
            }
            long cid = code;
            if (!identity && encoding != null) {
                Integer found = encoding.cid(size, code);
                cid = found != null ? found : 0;
            } else if (!identity) {
                return defaultWidth * scale; // a predefined CMap: the CID is not known
            }
            Double w = cidWidths.get(cid);
            if (w == null) {
                w = defaultWidth;
                for (double[] range : cidWidthRanges) {
                    if (range[0] <= cid && cid <= range[1]) {
                        w = range[2];
                        break;
                    }
                }
            }
            return w * scale;
        }

        /** Width from the standard 14 metrics, indexed by WinAnsi code (or built-in code). */
        private int standardWidth(int code) {
            int[] metrics = Standard14Data.WIDTHS[standard];
            if (Standard14Data.SYMBOLIC[standard]) {
                return metrics[code];
            }
            String ch = codes[code];
            if (ch.codePointCount(0, ch.length()) == 1) {
                Integer win = StandardFont.winAnsiCode(ch.codePointAt(0));
                if (win != null) {
                    return metrics[win];
                }
            }
            return 0;
        }

        /** Word spacing applies to the single-byte code 32 (9.3.3). */
        boolean isSpace(int size, long code) {
            return size == 1 && code == 32;
        }
    }

    static Double number(PdfObject obj) {
        if (obj instanceof PdfInteger integer) {
            return (double) integer.getValue();
        }
        if (obj instanceof PdfReal real) {
            return real.getValue();
        }
        return null;
    }

    // -- running content --------------------------------------------------------

    static final class TextState {
        FontInfo font;
        double size;
        double charSpacing;
        double wordSpacing;
        double scale = 1;
        double leading;
        double rise;

        TextState copy() {
            TextState other = new TextState();
            other.font = font;
            other.size = size;
            other.charSpacing = charSpacing;
            other.wordSpacing = wordSpacing;
            other.scale = scale;
            other.leading = leading;
            other.rise = rise;
            return other;
        }
    }

    private record SavedState(double[] ctm, TextState text) {
    }

    static double[] multiply(double[] m, double[] n) {
        return new double[] {
            m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
            m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
            m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
        };
    }

    static double[] translate(double tx, double ty) {
        return new double[] {1, 0, 0, 1, tx, ty};
    }

    /** An embedded CMap; null if it cannot be read. */
    static CMap parseCMap(PdfReader reader, PdfStream stream) {
        try {
            return CMap.parse(reader.decodeStream(stream));
        } catch (PdfException e) {
            return null;
        }
    }

    /** Marked content: the object number of the form it is in (0 for the page) and its MCID. */
    record Mark(int form, long mcid) {
    }

    private record Place(int line, double riseX, double riseY) {
    }

    /** Text on one line of the content, with its marked content. */
    record Piece(TextChunk chunk, Mark mark) {
    }

    /** Operators that go to another line. */
    private static final Set<String> MOVES = Set.of("BT", "Td", "TD", "Tm", "T*", "'", "\"", "cm", "Q");

    static final class Extractor {
        final PdfReader reader;
        final List<TextChunk> chunks = new ArrayList<>();
        final List<Mark> marks = new ArrayList<>(); // for each chunk, the marked content it is in, or null
        // And the line it is shown on, a number for each time the content moves to one; and how far text rise
        // moves it from that line.
        private final List<Place> places = new ArrayList<>();
        private int line;
        // The replacement text in force (14.9.4), or null, and how many marks were open before its own; and the
        // chunk that has it, once something is shown.
        private String actual;
        private int actualDepth;
        private int actualChunk = -1;
        private final List<Mark> open = new ArrayList<>(); // the marked content open now; null if it has no MCID
        long operations;
        final Map<PdfDictionary, FontInfo> fonts = new IdentityHashMap<>();
        final Set<PdfDictionary> badFonts = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        final Deque<Integer> formStack = new ArrayDeque<>();
        long contentBytes;
        // Decoded forms and parsed CMaps, by their stream; null values for those that cannot be read.
        final Map<PdfStream, byte[]> decoded = new IdentityHashMap<>();
        final Map<PdfStream, CMap> cmaps = new IdentityHashMap<>();

        Extractor(PdfReader reader) {
            this.reader = reader;
        }

        void countBytes(long size) {
            contentBytes += size;
            if (contentBytes > maxContentBytes) {
                throw new PdfSyntaxException("page content runs more than " + maxContentBytes + " bytes");
            }
        }

        byte[] decoded(PdfStream stream) {
            if (!decoded.containsKey(stream)) {
                byte[] data;
                try {
                    data = reader.decodeStream(stream);
                } catch (PdfException e) {
                    data = null;
                }
                decoded.put(stream, data);
            }
            return decoded.get(stream);
        }

        CMap cmap(PdfStream stream) {
            if (!cmaps.containsKey(stream)) {
                cmaps.put(stream, parseCMap(reader, stream));
            }
            return cmaps.get(stream);
        }

        void run(byte[] data, PdfDictionary resources, double[] ctm) {
            Deque<SavedState> stack = new ArrayDeque<>();
            TextState ts = new TextState();
            double[] tm = IDENTITY;
            double[] tlm = IDENTITY;
            countBytes(data.length);
            int base = open.size();
            for (Operation operation : parseContent(data)) {
                if (++operations > maxOperations) {
                    throw new PdfSyntaxException("page content runs more than " + maxOperations + " operators");
                }
                String op = operation.operator();
                List<PdfObject> args = operation.operands();
                if (MOVES.contains(op)) {
                    line++;
                }
                switch (op) {
                    case "q" -> {
                        if (stack.size() < MAX_STATE_DEPTH) {
                            stack.push(new SavedState(ctm, ts.copy()));
                        }
                    }
                    case "Q" -> {
                        if (!stack.isEmpty()) {
                            SavedState saved = stack.pop();
                            ctm = saved.ctm();
                            ts = saved.text();
                        }
                    }
                    case "cm" -> {
                        double[] m = matrix(args);
                        if (m != null) {
                            ctm = multiply(m, ctm);
                        }
                    }
                    case "BT" -> {
                        tm = IDENTITY;
                        tlm = IDENTITY;
                    }
                    case "Tf" -> {
                        if (args.size() >= 2 && args.get(args.size() - 2) instanceof PdfName name) {
                            ts.font = font(resources, name.getValue());
                            Double size = number(args.get(args.size() - 1));
                            ts.size = size != null ? size : 0.0;
                        }
                    }
                    case "Tc", "Tw", "Tz", "TL", "Ts" -> {
                        Double value = args.isEmpty() ? null : number(args.get(args.size() - 1));
                        if (value != null) {
                            switch (op) {
                                case "Tc" -> ts.charSpacing = value;
                                case "Tw" -> ts.wordSpacing = value;
                                case "Tz" -> ts.scale = value / 100;
                                case "TL" -> ts.leading = value;
                                default -> ts.rise = value;
                            }
                        }
                    }
                    case "Td", "TD" -> {
                        double[] nums = numbers(args, 2);
                        if (nums != null) {
                            if (op.equals("TD")) {
                                ts.leading = -nums[1];
                            }
                            tlm = multiply(translate(nums[0], nums[1]), tlm);
                            tm = tlm;
                        }
                    }
                    case "Tm" -> {
                        double[] m = matrix(args);
                        if (m != null) {
                            tlm = m;
                            tm = m;
                        }
                    }
                    case "T*" -> {
                        tlm = multiply(translate(0, -ts.leading), tlm);
                        tm = tlm;
                    }
                    case "Tj", "'", "\"", "TJ" -> {
                        if (op.equals("'")) {
                            tlm = multiply(translate(0, -ts.leading), tlm);
                            tm = tlm;
                        } else if (op.equals("\"")) {
                            double[] nums = args.size() >= 3 ? numbers(args.subList(0, 2), 2) : null;
                            if (nums != null) {
                                ts.wordSpacing = nums[0];
                                ts.charSpacing = nums[1];
                            }
                            tlm = multiply(translate(0, -ts.leading), tlm);
                            tm = tlm;
                        }
                        if (args.isEmpty()) {
                            continue;
                        }
                        PdfObject last = args.get(args.size() - 1);
                        if (op.equals("TJ")) {
                            if (!(last instanceof PdfArray items)) {
                                continue;
                            }
                            for (PdfObject item : items) {
                                if (item instanceof PdfString string) {
                                    tm = show(string.getValue(), ts, tm, ctm);
                                } else {
                                    Double adjust = number(item);
                                    if (adjust != null && ts.font != null) {
                                        double tx = -adjust / 1000 * ts.size * ts.scale;
                                        tm = multiply(translate(tx, 0), tm);
                                    }
                                }
                            }
                        } else if (last instanceof PdfString string) {
                            tm = show(string.getValue(), ts, tm, ctm);
                        }
                    }
                    case "Do" -> {
                        if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                            form(resources, name.getValue(), ctm);
                        }
                    }
                    case "BMC", "BDC" -> {
                        Mark mark = op.equals("BDC") && !args.isEmpty() ? mark(resources, args.get(args.size() - 1)) : null;
                        if (actual == null && op.equals("BDC") && !args.isEmpty()) {
                            actual = actualText(resources, args.get(args.size() - 1));
                            actualDepth = open.size();
                            actualChunk = -1;
                        }
                        open.add(mark != null ? mark : innermost());
                    }
                    case "EMC" -> {
                        if (open.size() > base) {
                            open.remove(open.size() - 1);
                            closeActual();
                        }
                    }
                    default -> {
                    }
                }
            }
            open.subList(base, open.size()).clear();
            closeActual();
        }

        private Mark innermost() {
            return open.isEmpty() ? null : open.get(open.size() - 1);
        }

        private void closeActual() {
            if (actual != null && open.size() <= actualDepth) {
                actual = null;
            }
        }

        /** A property list, given itself or by its name in the resources. */
        private PdfObject properties(PdfDictionary resources, PdfObject properties) {
            if (properties instanceof PdfName name) {
                return resources != null && reader.resolve(resources.get("Properties")) instanceof PdfDictionary lists
                        ? reader.resolve(lists.get(name.getValue())) : null;
            }
            return properties;
        }

        /** The text that marked content stands for, or null if its property list does not say. */
        private String actualText(PdfDictionary resources, PdfObject properties) {
            if (properties(resources, properties) instanceof PdfDictionary d
                    && reader.resolve(d.get("ActualText")) instanceof PdfString text) {
                countBytes(text.getValue().length); // a short name may stand for a long text, any number of times
                return text.toText();
            }
            return null;
        }

        /** The marked content a property list, or the name of one, identifies (14.7.4.2). */
        private Mark mark(PdfDictionary resources, PdfObject properties) {
            return properties(resources, properties) instanceof PdfDictionary d && reader.resolve(d.get("MCID")) instanceof PdfInteger mcid
                    ? new Mark(formStack.isEmpty() ? 0 : formStack.peek(), mcid.getValue()) : null;
        }

        private double[] show(byte[] data, TextState ts, double[] tm, double[] ctm) {
            FontInfo font = ts.font;
            if (font == null) {
                return tm;
            }
            StringBuilder parts = new StringBuilder();
            double[] start = null;
            double[] sizeMatrix = {ts.size * ts.scale, 0, 0, ts.size, 0, ts.rise};
            for (long[] pair : font.split(data)) {
                int length = (int) pair[0];
                long code = pair[1];
                double[] trm = multiply(multiply(sizeMatrix, tm), ctm);
                if (start == null) {
                    start = trm;
                }
                String shown = font.text(length, code);
                parts.append(shown.length() < 2 ? shown : UnicodeText.toVisual(shown));
                double spacing = ts.charSpacing + (font.isSpace(length, code) ? ts.wordSpacing : 0.0);
                double tx = (font.width(length, code) * ts.size + spacing) * ts.scale;
                tm = multiply(translate(tx, 0), tm);
            }
            if (start == null) {
                return tm;
            }
            double[] end = multiply(multiply(sizeMatrix, tm), ctm);
            // The size on the page: the length of the text space's vertical unit.
            double size = Math.hypot(start[2], start[3]);
            double space = !font.composite ? font.width(1, 32) : 0.0;
            if (space <= 0) {
                space = 0.25 * (font.scale > 0 ? 1000 * font.scale : 1);
            }
            double spaceWidth = space * Math.hypot(start[0], start[1]);
            String text = parts.toString();
            double riseX = ts.rise * (tm[2] * ctm[0] + tm[3] * ctm[2]);
            double riseY = ts.rise * (tm[2] * ctm[1] + tm[3] * ctm[3]);
            if (actual != null) {
                if (actualChunk >= 0) { // the text is there already
                    widen(actualChunk, start[4] - riseX, start[5] - riseY, end[4] - riseX, end[5] - riseY);
                    return tm;
                }
                text = UnicodeText.toVisual(actual);
                actualChunk = chunks.size();
            }
            chunks.add(new TextChunk(text, start[4], start[5], end[4], end[5], size, spaceWidth));
            marks.add(innermost());
            places.add(new Place(line, riseX, riseY));
            return tm;
        }

        /**
         * Makes a chunk reach from (x, y) to (endX, endY) too, places on the line itself, if they are
         * on its line.
         */
        private void widen(int index, double x, double y, double endX, double endY) {
            TextChunk chunk = chunks.get(index);
            Place place = places.get(index);
            x += place.riseX();
            y += place.riseY();
            endX += place.riseX();
            endY += place.riseY();
            double dx = endX - x;
            double dy = endY - y;
            double length = Math.sqrt(dx * dx + dy * dy);
            if (length <= 1e-9) {
                return; // a mark
            }
            double ox = dx / length;
            double oy = dy / length;
            if (Math.abs(ox * (y - chunk.y()) - oy * (x - chunk.x())) > 0.5 * chunk.size()) {
                return;
            }
            if (ox * (x - chunk.x()) + oy * (y - chunk.y()) < 0) {
                chunk = placed(chunk, x, y, chunk.endX(), chunk.endY());
            }
            if (ox * (endX - chunk.endX()) + oy * (endY - chunk.endY()) > 0) {
                chunk = placed(chunk, chunk.x(), chunk.y(), endX, endY);
            }
            chunks.set(index, chunk);
        }

        private static TextChunk placed(TextChunk chunk, double x, double y, double endX, double endY) {
            return new TextChunk(chunk.text(), x, y, endX, endY, chunk.size(), chunk.spaceWidth());
        }

        /**
         * The chunks, each with its marked content, where those that one line of the content shows
         * without a space between them are one, on the line itself: marks go back over their letter,
         * and connected letters may be above the line.
         */
        List<Piece> pieces() {
            List<Piece> out = new ArrayList<>();
            List<StringBuilder> texts = new ArrayList<>(); // of each piece
            List<Integer> waiting = new ArrayList<>(); // marks shown before the letter they are on
            int last = -1; // a chunk with the line and marked content of the last piece
            double end = 0; // where that ends, along the line from where it started
            for (int i = 0; i <= chunks.size(); i++) {
                if (!waiting.isEmpty() && !together(waiting.get(0), i)) { // no letter came
                    out.add(new Piece(onLine(waiting.get(0)), marks.get(waiting.get(0))));
                    texts.add(taken(waiting));
                    last = -1;
                }
                if (i == chunks.size() || chunks.get(i).text().isEmpty()) {
                    continue;
                }
                TextChunk chunk = onLine(i);
                double dx = chunk.endX() - chunk.x();
                double dy = chunk.endY() - chunk.y();
                double width = Math.sqrt(dx * dx + dy * dy);
                boolean isMark = width <= 1e-9 || UnicodeText.isMarks(chunk.text());
                if (last >= 0 && together(last, i)) {
                    TextChunk first = out.get(out.size() - 1).chunk();
                    dx = first.endX() - first.x();
                    dy = first.endY() - first.y();
                    double length = Math.sqrt(dx * dx + dy * dy);
                    double ox = dx / length;
                    double oy = dy / length;
                    double start = ox * (chunk.x() - first.x()) + oy * (chunk.y() - first.y());
                    if (0.0 <= start && start <= end + chunk.spaceWidth() * 0.5) {
                        if (start + width > end && !isMark) {
                            end = start + width;
                            out.set(out.size() - 1, new Piece(
                                    placed(first, first.x(), first.y(), chunk.endX(), chunk.endY()), marks.get(i)));
                        }
                        texts.get(texts.size() - 1).append(taken(waiting)).append(chunk.text());
                        continue;
                    }
                }
                if (isMark) {
                    waiting.add(i);
                    continue;
                }
                out.add(new Piece(chunk, marks.get(i)));
                texts.add(taken(waiting).append(chunk.text()));
                last = i;
                end = width;
            }
            for (int i = 0; i < out.size(); i++) {
                TextChunk c = out.get(i).chunk();
                out.set(i, new Piece(new TextChunk(texts.get(i).toString(), c.x(), c.y(), c.endX(), c.endY(), c.size(),
                        c.spaceWidth()), out.get(i).mark()));
            }
            return out;
        }

        /** Whether two chunks have the same line and marked content; {@code b} may be past the last. */
        private boolean together(int a, int b) {
            return b < chunks.size() && places.get(a).line() == places.get(b).line()
                    && java.util.Objects.equals(marks.get(a), marks.get(b));
        }

        /** The texts of the chunks waiting, which then wait no more. */
        private StringBuilder taken(List<Integer> waiting) {
            StringBuilder text = new StringBuilder();
            for (int i : waiting) {
                text.append(chunks.get(i).text());
            }
            waiting.clear();
            return text;
        }

        /** A chunk as it would be without text rise. */
        private TextChunk onLine(int index) {
            TextChunk c = chunks.get(index);
            Place p = places.get(index);
            return p.riseX() == 0 && p.riseY() == 0 ? c
                    : placed(c, c.x() - p.riseX(), c.y() - p.riseY(), c.endX() - p.riseX(), c.endY() - p.riseY());
        }

        FontInfo font(PdfDictionary resources, String name) {
            if (resources == null || !(reader.resolve(resources.get("Font")) instanceof PdfDictionary fontsDict)) {
                return null;
            }
            if (!(reader.resolve(fontsDict.get(name)) instanceof PdfDictionary font)) {
                return null;
            }
            if (badFonts.contains(font)) {
                return null;
            }
            FontInfo info = fonts.get(font);
            if (info == null) {
                try {
                    info = new FontInfo(reader, font, this::cmap);
                    fonts.put(font, info);
                } catch (PdfException e) {
                    badFonts.add(font);
                }
            }
            return info;
        }

        private void form(PdfDictionary resources, String name, double[] ctm) {
            if (resources == null || !(reader.resolve(resources.get("XObject")) instanceof PdfDictionary xobjects)) {
                return;
            }
            PdfObject ref = xobjects.get(name);
            if (!(reader.resolve(ref) instanceof PdfStream form) || !FORM.equals(form.getDictionary().get("Subtype"))) {
                return;
            }
            int key = ref instanceof PdfReference reference ? reference.getNumber() : -1;
            if (formStack.contains(key) || formStack.size() >= MAX_FORM_DEPTH) {
                return; // a form that draws itself, or nesting too deep
            }
            double[] matrix = formMatrix(reader, form);
            PdfObject own = reader.resolve(form.getDictionary().get("Resources"));
            byte[] data = decoded(form);
            if (data == null) {
                return;
            }
            formStack.push(key);
            try {
                run(data, own instanceof PdfDictionary dict ? dict : resources, multiply(matrix, ctm));
            } finally {
                formStack.pop();
            }
        }
    }

    static double[] numbers(List<PdfObject> args, int count) {
        if (args.size() < count) {
            return null;
        }
        double[] values = new double[count];
        for (int i = 0; i < count; i++) {
            Double value = number(args.get(args.size() - count + i));
            if (value == null) {
                return null;
            }
            values[i] = value;
        }
        return values;
    }

    static double[] matrix(List<PdfObject> args) {
        return numbers(args, 6);
    }

    // -- reading order -------------------------------------------------------------

    private record Placed(int direction, double position, double start, int index, double end, TextChunk chunk) {
    }

    /** Puts chunks in reading order: by direction, then lines top to bottom, then left to right. */
    static String layout(List<TextChunk> chunks) {
        List<Placed> placed = new ArrayList<>();
        for (int index = 0; index < chunks.size(); index++) {
            TextChunk chunk = chunks.get(index);
            if (chunk.text().isEmpty()) {
                continue;
            }
            double dx = chunk.endX() - chunk.x();
            double dy = chunk.endY() - chunk.y();
            double length = Math.hypot(dx, dy);
            double ox = 1.0;
            double oy = 0.0;
            if (length > 1e-9) {
                ox = dx / length;
                oy = dy / length;
            }
            // Text direction in whole degrees, so slightly rotated text shares a direction.
            int direction = Math.floorMod((int) Math.floor(Math.atan2(oy, ox) * 180.0 / Math.PI + 0.5), 360);
            // Distance from the line through the origin, perpendicular to the text: lines.
            double perpendicular = ox * chunk.y() - oy * chunk.x();
            double start = ox * chunk.x() + oy * chunk.y() + 0.0;
            double end = ox * chunk.endX() + oy * chunk.endY() + 0.0;
            placed.add(new Placed(direction, 0.0 - perpendicular + 0.0, start, index, end, chunk));
        }
        placed.sort((a, b) -> {
            int c = Integer.compare(a.direction(), b.direction());
            if (c == 0) {
                c = Double.compare(a.position(), b.position());
            }
            if (c == 0) {
                c = Double.compare(a.start(), b.start());
            }
            return c != 0 ? c : Integer.compare(a.index(), b.index());
        });

        List<List<Placed>> lines = new ArrayList<>();
        int lineDirection = 0;
        double linePosition = 0;
        double lineSize = 0;
        for (Placed item : placed) {
            double tolerance = Math.max(lineSize, item.chunk().size()) * 0.5;
            if (!lines.isEmpty() && item.direction() == lineDirection && item.position() - linePosition <= tolerance) {
                lines.get(lines.size() - 1).add(item);
                lineSize = Math.max(lineSize, item.chunk().size());
            } else {
                List<Placed> line = new ArrayList<>();
                line.add(item);
                lines.add(line);
                lineDirection = item.direction();
                linePosition = item.position();
                lineSize = item.chunk().size();
            }
        }

        StringBuilder out = new StringBuilder();
        for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) {
            List<Placed> line = lines.get(lineIndex);
            line.sort((a, b) -> {
                int c = Double.compare(a.start(), b.start());
                return c != 0 ? c : Integer.compare(a.index(), b.index());
            });
            StringBuilder text = new StringBuilder();
            Double previousEnd = null;
            for (Placed item : line) {
                String chunkText = item.chunk().text();
                if (previousEnd != null && text.length() > 0 && text.charAt(text.length() - 1) != ' '
                        && !chunkText.startsWith(" ")) {
                    if (item.start() - previousEnd > item.chunk().spaceWidth() * 0.5
                            && !UnicodeText.isSign(item.chunk().text().codePointAt(0))) {
                        text.append(' ');
                    }
                }
                text.append(chunkText);
                previousEnd = previousEnd == null ? item.end() : Math.max(previousEnd, item.end());
            }
            if (lineIndex > 0) {
                out.append('\n');
            }
            out.append(UnicodeText.toLogical(text.toString()));
        }
        return out.toString();
    }

    /** The text on a page, as chunks in the order the content draws them. */
    public static List<TextChunk> extractChunks(PdfReader reader, PdfDictionary page) {
        return extract(reader, page).chunks;
    }

    static Extractor extract(PdfReader reader, PdfDictionary page) {
        PdfObject resources = inherited(reader, page, "Resources");
        Extractor extractor = new Extractor(reader);
        extractor.run(pageContent(reader, page), resources instanceof PdfDictionary dict ? dict : null, IDENTITY);
        return extractor;
    }

    /** A page's content streams as one (7.8.2). */
    static byte[] pageContent(PdfReader reader, PdfDictionary page) {
        PdfObject contents = reader.resolve(page.get("Contents"));
        List<PdfObject> streams = new ArrayList<>();
        if (contents instanceof PdfArray array) {
            for (PdfObject item : array) {
                streams.add(item);
            }
        } else {
            streams.add(contents);
        }
        Parser.ByteBuilder data = new Parser.ByteBuilder();
        long size = 0;
        Map<PdfStream, byte[]> decoded = new IdentityHashMap<>(); // a page may list one stream many times
        for (PdfObject item : streams) {
            if (reader.resolve(item) instanceof PdfStream stream) {
                byte[] part = decoded.get(stream);
                if (part == null) {
                    part = reader.decodeStream(stream);
                    decoded.put(stream, part);
                }
                size += part.length + 1;
                if (size > maxContentBytes) {
                    throw new PdfSyntaxException("page content runs more than " + maxContentBytes + " bytes");
                }
                data.add(part, 0, part.length);
                data.add('\n'); // streams split at token boundaries
            }
        }
        return data.toArray();
    }

    /** A form's matrix: the first six numbers of its {@code Matrix} array (8.10.2). */
    static double[] formMatrix(PdfReader reader, PdfStream form) {
        double[] matrix = null;
        if (reader.resolve(form.getDictionary().get("Matrix")) instanceof PdfArray array && array.size() >= 6) {
            matrix = matrix(array.items().subList(0, 6).stream().map(reader::resolve).toList());
        }
        return matrix != null ? matrix : IDENTITY;
    }

    /** The text on a page, in reading order, one line per line of text. */
    public static String extractText(PdfReader reader, PdfDictionary page) {
        return layout(extract(reader, page).pieces().stream().map(Piece::chunk).toList());
    }

    static PdfObject inherited(PdfReader reader, PdfDictionary page, String key) {
        PdfObject node = page;
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            if (!(node instanceof PdfDictionary dict)) {
                return null;
            }
            if (dict.containsKey(key)) {
                return reader.resolve(dict.get(key));
            }
            if (!(dict.get("Parent") instanceof PdfReference parent) || !seen.add(parent.getNumber())) {
                return null;
            }
            node = reader.resolve(parent);
        }
        return null;
    }
}
