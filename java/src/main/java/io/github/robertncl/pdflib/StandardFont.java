package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One of the standard 14 fonts (ISO 32000-1:2008, 9.6.2.2), which every PDF viewer
 * provides, so they need no embedding.
 *
 * <p>The 12 Latin fonts use WinAnsiEncoding, which covers ASCII and most of Latin-1
 * plus a few typographic characters (curly quotes, dashes, the euro sign). Symbol and
 * ZapfDingbats use their own built-in encodings: text for them is taken as raw codes,
 * one character (U+0000 to U+00FF) per code. Metrics are in thousandths of the font size.
 */
public final class StandardFont {

    /** The names of the standard 14 fonts. */
    public static final List<String> NAMES = List.of(Standard14Data.NAMES);

    private static final Map<Integer, Integer> WIN_ANSI = new HashMap<>();
    private static final Map<String, StandardFont> CACHE = new ConcurrentHashMap<>();

    static {
        for (int i = 0; i < Standard14Data.WIN_ANSI.length; i += 2) {
            WIN_ANSI.put(Standard14Data.WIN_ANSI[i], Standard14Data.WIN_ANSI[i + 1]);
        }
    }

    private final String name;
    private final boolean symbolic;
    private final int[] metrics;
    private final int[] widths;

    private StandardFont(int index) {
        name = Standard14Data.NAMES[index];
        symbolic = Standard14Data.SYMBOLIC[index];
        metrics = Standard14Data.METRICS[index];
        widths = Standard14Data.WIDTHS[index];
    }

    /** Returns the standard font called {@code name}, such as {@code "Helvetica-Bold"}. */
    public static StandardFont of(String name) {
        return CACHE.computeIfAbsent(name, n -> {
            int index = NAMES.indexOf(n);
            if (index < 0) {
                throw new IllegalArgumentException(
                        "'" + n + "' is not one of the standard 14 fonts: " + String.join(", ", NAMES));
            }
            return new StandardFont(index);
        });
    }

    public String getName() {
        return name;
    }

    public boolean isSymbolic() {
        return symbolic;
    }

    public int getAscent() {
        return metrics[0];
    }

    public int getDescent() {
        return metrics[1];
    }

    public int getCapHeight() {
        return metrics[2];
    }

    /** The font bounding box: llx, lly, urx, ury. */
    public int[] getBBox() {
        return new int[] {metrics[3], metrics[4], metrics[5], metrics[6]};
    }

    /**
     * Returns the character codes for {@code text}.
     *
     * @throws IllegalArgumentException for a character the font's encoding does not have
     */
    public byte[] encode(String text) {
        Parser.ByteBuilder out = new Parser.ByteBuilder();
        text.codePoints().forEach(cp -> {
            Integer code;
            if (symbolic) {
                code = cp < 256 && widths[cp] != 0 ? cp : null;
            } else {
                code = WIN_ANSI.get(cp);
            }
            if (code == null) {
                throw new IllegalArgumentException(String.format(
                        "%s cannot show '%s' (U+%04X)", name, new String(Character.toChars(cp)), cp));
            }
            out.add(code);
        });
        return out.toArray();
    }

    public boolean canEncode(String text) {
        try {
            encode(text);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The WinAnsiEncoding code for a Unicode code point, or null. */
    static Integer winAnsiCode(int codePoint) {
        return WIN_ANSI.get(codePoint);
    }

    /** Total advance width of character codes, in thousandths of the font size. */
    public int codeWidth(byte[] codes) {
        return codeWidth(codes, 0, codes.length);
    }

    int codeWidth(byte[] codes, int from, int to) {
        int total = 0;
        for (int i = from; i < to; i++) {
            total += widths[codes[i] & 0xFF];
        }
        return total;
    }

    /** Advance width of {@code text} at {@code size} points, in points. */
    public double width(String text, double size) {
        return codeWidth(encode(text)) * size / 1000;
    }

    /** The font dictionary to put in a PDF file. */
    public PdfDictionary toDictionary() {
        PdfDictionary d = new PdfDictionary()
                .put("Type", new PdfName("Font"))
                .put("Subtype", new PdfName("Type1"))
                .put("BaseFont", new PdfName(name));
        if (!symbolic) {
            d.put("Encoding", new PdfName("WinAnsiEncoding"));
        }
        return d;
    }

    /** Breaks {@code text} into encoded lines no wider than {@code width} points. */
    public List<byte[]> wrap(String text, double size, double width) {
        double limit = width * 1000 / size; // in font units, to compare with integer widths
        List<byte[]> lines = new ArrayList<>();
        byte[] space = encode(" ");
        int spaceWidth = codeWidth(space);
        for (String paragraph : text.split("\n", -1)) {
            Parser.ByteBuilder line = new Parser.ByteBuilder();
            int lineWidth = 0;
            for (String word : paragraph.split(" ", -1)) {
                byte[] codes = encode(word);
                int wordWidth = codeWidth(codes);
                if (line.size() > 0 && lineWidth + spaceWidth + wordWidth <= limit) {
                    line.add(space, 0, space.length);
                    line.add(codes, 0, codes.length);
                    lineWidth += spaceWidth + wordWidth;
                    continue;
                }
                if (line.size() > 0) {
                    lines.add(line.toArray());
                }
                // Start a new line with this word, breaking it if it is too wide alone. Widths are
                // integers, so a running total gives the same cuts as measuring each prefix, in
                // linear rather than quadratic time.
                int start = 0;
                while (wordWidth > limit && codes.length - start > 1) {
                    int cut = start + 1;
                    int cutWidth = codeWidth(codes, start, cut);
                    while (cut < codes.length) {
                        int nextWidth = cutWidth + codeWidth(codes, cut, cut + 1);
                        if (nextWidth > limit) {
                            break;
                        }
                        cutWidth = nextWidth;
                        cut++;
                    }
                    lines.add(java.util.Arrays.copyOfRange(codes, start, cut));
                    start = cut;
                    wordWidth -= cutWidth;
                }
                line = new Parser.ByteBuilder();
                line.add(codes, start, codes.length - start);
                lineWidth = wordWidth;
            }
            lines.add(line.toArray());
        }
        return lines;
    }

    @Override
    public String toString() {
        return "StandardFont(" + name + ")";
    }
}
