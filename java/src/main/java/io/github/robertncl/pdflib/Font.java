package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * A font to draw text with: a {@link StandardFont} or a {@link TrueTypeFont}. Metrics are in
 * thousandths of the font size.
 */
public abstract sealed class Font permits StandardFont, TrueTypeFont {

    Font() {
    }

    /**
     * The resource name for {@code font} in {@code fonts} (F1, F2, ... in order of first use),
     * noting the glyphs {@code text} draws if it is a TrueType font, to embed them. {@code lines}
     * are those the text was broken into, or null.
     */
    static String use(Map<Font, String> fonts, Map<TrueTypeFont, Map<Integer, String>> glyphs, Font font,
            String text, List<TextLine> lines) {
        String resource = fonts.computeIfAbsent(font, f -> "F" + (fonts.size() + 1));
        if (font instanceof TrueTypeFont tt) {
            tt.record(glyphs.computeIfAbsent(tt, f -> new HashMap<>()), text, lines);
        }
        return resource;
    }

    /** Adds the objects of {@code font} with {@code add}; returns the font dictionary's reference. */
    static PdfReference write(Function<PdfObject, PdfReference> add, Font font,
            Map<TrueTypeFont, Map<Integer, String>> glyphs) {
        if (font instanceof TrueTypeFont tt) {
            return tt.write(add, glyphs.getOrDefault(tt, Map.of()));
        }
        return add.apply(((StandardFont) font).toDictionary());
    }

    public abstract String getName();

    public abstract int getAscent();

    public abstract int getDescent();

    public abstract int getCapHeight();

    /**
     * Returns the character codes for {@code text}.
     *
     * @throws IllegalArgumentException for a character the font cannot show
     */
    public abstract byte[] encode(String text);

    public boolean canEncode(String text) {
        try {
            encode(text);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Total advance width of character codes, in thousandths of the font size. */
    public int codeWidth(byte[] codes) {
        return codeWidth(codes, 0, codes.length);
    }

    abstract int codeWidth(byte[] codes, int from, int to);

    /** Bytes per character code. */
    abstract int codeSize();

    /**
     * The kerning between the code ending at {@code leftEnd} and the code starting at
     * {@code rightStart}, in thousandths of the font size: none for the standard fonts.
     */
    int kern(byte[] left, int leftEnd, byte[] right, int rightStart) {
        return 0;
    }

    /**
     * {@code codes} as TJ operands (9.4.3): runs of codes ({@code byte[]}) with, between them, the
     * adjustment to make ({@code Integer}). The standard fonts are not kerned.
     */
    List<Object> kerned(byte[] codes) {
        return List.of(codes);
    }

    /** Advance width of {@code text} at {@code size} points, in points. */
    public double width(String text, double size) {
        return codeWidth(encode(text)) * size / 1000;
    }

    /** {@code text} as a line to draw. */
    TextLine line(String text) {
        return TextLine.simple(this, encode(text));
    }

    /**
     * Breaks {@code text} into encoded lines no wider than {@code width} points at {@code size}:
     * at spaces and newlines, and between characters for a word too wide alone.
     */
    public List<byte[]> wrap(String text, double size, double width) {
        return wrapLines(text, size, width).stream().map(line -> line.codes).toList();
    }

    /** As {@link #wrap}, with the lines ready to draw. */
    List<TextLine> wrapLines(String text, double size, double width) {
        double limit = width * 1000 / size; // in font units, to compare with integer widths
        byte[] space = encode(" ");
        List<TextLine> lines = new ArrayList<>();
        for (String paragraph : text.split("\n", -1)) {
            if (this instanceof TrueTypeFont font && UnicodeText.isComplex(paragraph)) {
                lines.addAll(wrapComplex(new Paragraph(font, paragraph, true), limit, codeWidth(space)));
            } else {
                for (byte[] codes : wrapSimple(paragraph, limit, space)) {
                    lines.add(TextLine.simple(this, codes));
                }
            }
        }
        return lines;
    }

    /** Breaks text without line breaks, drawn one glyph after another. */
    private List<byte[]> wrapSimple(String paragraph, double limit, byte[] space) {
        int step = codeSize();
        int spaceWidth = codeWidth(space);
        List<byte[]> lines = new ArrayList<>();
        Parser.ByteBuilder line = new Parser.ByteBuilder();
        int lineWidth = 0;
        byte[] tail = new byte[0]; // the line's last code
        for (String word : paragraph.split(" ", -1)) {
            byte[] codes = encode(word);
            int wordWidth = codeWidth(codes);
            if (line.size() > 0) {
                int joined = lineWidth + kern(tail, tail.length, space, 0) + spaceWidth
                        + kern(space, space.length, codes, 0) + wordWidth; // kerning included, as it is drawn
                if (joined <= limit) {
                    line.add(space, 0, space.length);
                    line.add(codes, 0, codes.length);
                    lineWidth = joined;
                    tail = codes.length >= step ? Arrays.copyOfRange(codes, codes.length - step, codes.length) : space;
                    continue;
                }
            }
            if (line.size() > 0) {
                lines.add(line.toArray());
            }
            // Start a new line with this word, breaking it if it is too wide alone. Widths are
            // integers, so a running total gives the same cuts as measuring each prefix, in
            // linear rather than quadratic time.
            int start = 0;
            while (wordWidth > limit && codes.length - start > step) {
                int cut = start + step;
                int cutWidth = codeWidth(codes, start, cut);
                while (cut < codes.length) {
                    int nextWidth = cutWidth + kern(codes, cut, codes, cut) + codeWidth(codes, cut, cut + step);
                    if (nextWidth > limit) {
                        break;
                    }
                    cutWidth = nextWidth;
                    cut += step;
                }
                lines.add(Arrays.copyOfRange(codes, start, cut));
                wordWidth -= cutWidth + kern(codes, cut, codes, cut);
                start = cut;
            }
            line = new Parser.ByteBuilder();
            line.add(codes, start, codes.length - start);
            lineWidth = wordWidth;
            tail = codes.length - start >= step ? Arrays.copyOfRange(codes, codes.length - step, codes.length)
                    : new byte[0];
        }
        lines.add(line.toArray());
        return lines;
    }

    /**
     * Breaks complex text at spaces. Its words are measured alone, to find how many fit, and the
     * line then as a whole, as its words may change each other.
     */
    private static List<TextLine> wrapComplex(Paragraph paragraph, double limit, int spaceWidth) {
        int[] chars = paragraph.chars;
        List<int[]> words = new ArrayList<>(); // {start, end}
        List<Long> widths = new ArrayList<>();
        int begin = 0;
        for (int i = 0; i <= chars.length; i++) {
            if (i == chars.length || chars[i] == ' ') {
                words.add(new int[] {begin, i});
                widths.add(paragraph.line(begin, i).width);
                begin = i + 1;
            }
        }
        List<TextLine> lines = new ArrayList<>();
        int k = 0;
        while (k < words.size()) {
            int first = words.get(k)[0];
            int count = 1;
            long total = widths.get(k);
            while (k + count < words.size() && total + spaceWidth + widths.get(k + count) <= limit) {
                total += spaceWidth + widths.get(k + count);
                count++;
            }
            TextLine line = paragraph.line(first, words.get(k + count - 1)[1]);
            if (line.width > limit && count > 1) {
                int low = 1; // the most words that do fit
                int high = count - 1;
                line = paragraph.line(first, words.get(k)[1]);
                while (low < high) {
                    int middle = (low + high + 1) / 2;
                    TextLine shorter = paragraph.line(first, words.get(k + middle - 1)[1]);
                    if (shorter.width <= limit) {
                        low = middle;
                        line = shorter;
                    } else {
                        high = middle - 1;
                    }
                }
                count = low;
            }
            if (line.width > limit) { // one word, too wide alone: as much as fits, and the rest as a word again
                int start = first;
                int end = words.get(k)[1];
                List<Integer> cuts = new ArrayList<>();
                for (int i = first + 1; i < end; i++) {
                    if (paragraph.canBreak(i)) {
                        cuts.add(i);
                    }
                }
                cuts.add(end);
                int low = 0;
                while (true) {
                    line = paragraph.line(start, cuts.get(low));
                    int reach = 1;
                    while (low + reach < cuts.size()) { // look twice as far each time, then between
                        TextLine longer = paragraph.line(start, cuts.get(low + reach));
                        if (longer.width > limit) {
                            break;
                        }
                        low += reach;
                        line = longer;
                        reach *= 2;
                    }
                    int high = Math.min(low + reach, cuts.size()) - 1;
                    while (low < high) {
                        int middle = (low + high + 1) / 2;
                        TextLine longer = paragraph.line(start, cuts.get(middle));
                        if (longer.width <= limit) {
                            low = middle;
                            line = longer;
                        } else {
                            high = middle - 1;
                        }
                    }
                    if (low == cuts.size() - 1) {
                        break;
                    }
                    lines.add(line);
                    start = cuts.get(low);
                    low++;
                }
                words.set(k, new int[] {start, end});
                widths.set(k, line.width);
                if (start != first && line.width <= limit) {
                    continue;
                }
            }
            lines.add(line);
            k += count;
        }
        return lines;
    }
}
