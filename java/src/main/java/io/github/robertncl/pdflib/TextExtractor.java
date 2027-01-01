package io.github.robertncl.pdflib;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Text extraction (ISO 32000-1:2008, section 9): text objects and operators (9.4) and text state
 * (9.3). The fonts are read by {@code PageFont} and their CMaps by {@code CMap}.
 *
 * <p>The extractor runs a page's content stream, works out where each piece of text lands on the
 * page, and then reads the pieces back in lines, top to bottom and left to right, adding a space
 * where a gap is wider than about half a space. Form XObjects are followed.
 *
 * <p>Untrusted files: the work for one page is capped at {@link #MAX_OPERATIONS} content
 * operators and {@link #MAX_CONTENT_BYTES} bytes of content, counting those in forms each time a
 * form is drawn, so a file of forms that draw each other many times over cannot run for hours, and
 * neither can a small form of nothing but white space drawn again and again. Long operands, long
 * strings and fonts count as more operators, by the work they are. Past either cap,
 * {@link PdfSyntaxException} is thrown. Each stream (contents, form or CMap) is decoded once per
 * page, however often it is used.
 */
public final class TextExtractor {

    /**
     * The most content operators run to extract one page's text. These count as more operators:
     * every eight objects in the operands of one, every four bytes of text shown, each string of a
     * TJ operator, and each font (as a hundred).
     */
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
    /** For the font programs of a page: their codes and glyphs, and a part of the bytes that are decoded and kept. */
    private static final int MAX_PROGRAM_WORK = 1 << 23;
    private static final int FONT_WORK = 100;
    private static final double NEAR = 0.1; // of the font size: text shown again this near is the same, made to look bold
    static final double[] IDENTITY = {1, 0, 0, 1, 0, 0};
    private static final PdfName FORM = new PdfName("Form");
    /** Shown for a font that the resources do not have, as viewers do. */
    private static final PdfDictionary DEFAULT_FONT = new PdfDictionary();

    static {
        DEFAULT_FONT.put("Type", new PdfName("Font"));
        DEFAULT_FONT.put("Subtype", new PdfName("Type1"));
        DEFAULT_FONT.put("BaseFont", new PdfName("Helvetica"));
        DEFAULT_FONT.put("Encoding", new PdfName("WinAnsiEncoding"));
    }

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
        ContentReader content = new ContentReader(data);
        while (content.next()) {
            ops.add(new Operation(content.operator, content.operands));
        }
        return ops;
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
        PageFont font;
        double size;
        double charSpacing;
        double wordSpacing;
        double scale = 1;
        double leading;
        double rise;

        /** The text matrix {@code distance} further on: along the line, but up in vertical writing (9.4.4). */
        double[] moved(double distance, double[] tm) {
            boolean vertical = font != null && font.isVertical();
            return multiply(vertical ? translate(0, distance) : translate(distance * scale, 0), tm);
        }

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

    /** Marked content: the object number of the form it is in (0 for the page) and its MCID. */
    record Mark(int form, long mcid) {
    }

    /** The line of a chunk, how far it is above that, and the direction of the line. */
    private record Place(int line, double riseX, double riseY, double dx, double dy) {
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
        final Deque<Integer> formStack = new ArrayDeque<>();
        long contentBytes;
        long programWork; // for the programs of fonts, on top of the content's
        // What was read for the page, by the object it was read from: fonts, decoded streams, CMaps, and arrays
        // that fonts share. Null for what cannot be read.
        private final Map<PdfDictionary, PageFont> fonts = new IdentityHashMap<>();
        private final Map<PdfStream, byte[]> decoded = new IdentityHashMap<>();
        private final Map<PdfStream, CMap> cmaps = new IdentityHashMap<>();
        private final Map<PdfArray, Map<Integer, String>> differences = new IdentityHashMap<>();
        private final Map<PdfArray, PageFont.CidMetrics> cidWidths = new IdentityHashMap<>();
        private final Map<PdfArray, PageFont.CidMetrics> cidHeights = new IdentityHashMap<>();
        private final Map<PdfStream, FontProgram> programs = new IdentityHashMap<>();
        private final Map<PdfStream, byte[]> glyphNumbers = new IdentityHashMap<>();
        private final Map<PdfStream, double[]> painted = new IdentityHashMap<>();
        boolean boxes; // whether the places of glyphs are wanted, and not their text

        Extractor(PdfReader reader) {
            this.reader = reader;
        }

        /** Counts work as a number of operators. */
        void count(long work) {
            operations += work;
            if (operations > maxOperations) {
                throw new PdfSyntaxException("page content runs more than " + maxOperations + " operators");
            }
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
                CMap.Kept.Entry entry = reader.cmaps.get(stream);
                countBytes(entry.size());
                count(entry.cmap() != null ? entry.cmap().work : 0);
                cmaps.put(stream, entry.cmap());
            }
            return cmaps.get(stream);
        }

        Map<Integer, String> differences(PdfArray array) {
            Map<Integer, String> names = differences.get(array);
            if (names == null) {
                count(array.size() / 8);
                names = PageFont.readDifferences(reader, array);
                differences.put(array, names);
            }
            return names;
        }

        /** What an array has for CIDs: their widths, or the three numbers of each for vertical lines. */
        PageFont.CidMetrics cidMetrics(PdfArray array, int count) {
            Map<PdfArray, PageFont.CidMetrics> known = count == 1 ? cidWidths : cidHeights;
            PageFont.CidMetrics metrics = known.get(array);
            if (metrics == null) {
                count(array.size() / 8);
                metrics = new PageFont.CidMetrics(reader, array, count);
                known.put(array, metrics);
            }
            return metrics;
        }

        /**
         * The box that the description of a glyph of a Type 3 font starts with (9.6.5); null if it has
         * none, or one without an area, as some files have for all their glyphs.
         */
        double[] painted(PdfObject description) {
            PdfStream stream;
            try {
                stream = reader.resolve(description) instanceof PdfStream found ? found : null;
            } catch (PdfException e) {
                return null;
            }
            if (stream == null) {
                return null;
            }
            if (!painted.containsKey(stream)) {
                double[] box = null;
                byte[] data = decoded(stream);
                countBytes(data != null ? data.length : 0);
                ContentReader content = new ContentReader(data != null ? data : new byte[0]);
                if (content.next()) {
                    count(1 + content.size / 8);
                    if (content.operator.equals("d1") && content.operands.size() >= 6) {
                        box = numbers(content.operands, 4);
                    }
                }
                painted.put(stream, box != null && box[0] != box[2] && box[1] != box[3] ? box : null);
            }
            return painted.get(stream);
        }

        /**
         * What the program of a font says; null if it cannot be read. Text can be read without it, so
         * once the page has done much work for programs, the others count as if they could not be.
         */
        FontProgram program(PdfStream stream) {
            if (!programs.containsKey(stream)) {
                FontProgram program = null;
                if (programWork < MAX_PROGRAM_WORK) {
                    FontProgram.Kept.Entry entry = reader.programs.get(stream);
                    program = entry.program();
                    programWork += entry.work();
                }
                programs.put(stream, program);
            }
            return programs.get(stream);
        }

        /** The glyphs of the CIDs in a {@code CIDToGIDMap} (9.7.4.2), of two bytes each; null if it cannot be read. */
        byte[] glyphNumbers(PdfStream stream) {
            if (!glyphNumbers.containsKey(stream)) {
                byte[] data = null;
                if (programWork < MAX_PROGRAM_WORK) {
                    try {
                        data = reader.decodeStream(stream);
                        programWork += data.length / 32;
                        data = Arrays.copyOf(data, Math.min(data.length, 1 << 17));
                    } catch (PdfException e) {
                        programWork += FontProgram.DAMAGED_WORK;
                    }
                }
                glyphNumbers.put(stream, data);
            }
            return glyphNumbers.get(stream);
        }

        void run(byte[] data, PdfDictionary resources, double[] ctm) {
            Deque<SavedState> stack = new ArrayDeque<>();
            TextState ts = new TextState();
            double[] tm = IDENTITY;
            double[] tlm = IDENTITY;
            countBytes(data.length);
            int base = open.size();
            ContentReader content = new ContentReader(data);
            while (content.next()) {
                count(1 + content.size / 8);
                String op = content.operator;
                List<PdfObject> args = content.operands;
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
                    case "gs" -> setFont(ts, graphicsState(resources, args));
                    case "Tf" -> {
                        if (args.size() >= 2 && args.get(args.size() - 2) instanceof PdfName name) {
                            ts.font = font(resources, name.getValue(), DEFAULT_FONT);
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
                                    count(1);
                                    tm = show(string.getValue(), ts, tm, ctm);
                                } else {
                                    Double adjust = number(item);
                                    if (adjust != null && ts.font != null) {
                                        tm = ts.moved(-adjust / 1000 * ts.size, tm);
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
            PageFont font = ts.font;
            if (font == null || data.length == 0) {
                return tm;
            }
            count(data.length / 4);
            StringBuilder parts = new StringBuilder();
            long units = 0; // of long texts that single codes stand for
            double gap = actual == null ? Math.min(font.space * 0.5, font.em * 0.125) : Double.POSITIVE_INFINITY;
            double[] start = tm;
            double[] end = tm;
            boolean whole = true;
            PageFont.Glyphs glyphs = font.glyphs(data);
            while (glyphs.next()) {
                String shown = glyphs.text();
                double spacing = ts.charSpacing + (glyphs.isSpace() ? ts.wordSpacing : 0.0);
                double[] next = ts.moved(glyphs.advance() * ts.size + spacing, end);
                if (shown == null) {
                    if (Math.abs(glyphs.advance()) > gap) {
                        // Nothing says what this glyph stands for, but it leaves a gap: what follows is another piece.
                        if (parts.length() > 0) {
                            count(1);
                            add(parts.toString(), ts, start, end, ctm);
                            parts.setLength(0);
                            whole = false;
                        }
                        start = next;
                    }
                    end = next;
                    continue;
                }
                if (shown.length() > 1) {
                    units += shown.length();
                    if (units / 4 > maxOperations) {
                        count(units / 4); // too much, so nothing more is put together
                    }
                    shown = UnicodeText.toVisual(shown);
                }
                parts.append(shown);
                end = next;
            }
            count(units / 4);
            if (parts.length() > 0 || whole) {
                add(parts.toString(), ts, parts.length() > 0 ? start : tm, end, ctm);
            }
            return end;
        }

        /** Keeps text that starts at one text matrix, and ends at the other. */
        private void add(String text, TextState ts, double[] tm, double[] endTm, double[] ctm) {
            PageFont font = ts.font;
            double[] sizeMatrix = {ts.size * ts.scale, 0, 0, ts.size, 0, ts.rise};
            double[] start = multiply(multiply(sizeMatrix, tm), ctm);
            double[] end = multiply(multiply(sizeMatrix, endTm), ctm);
            // The size on the page: the length of the text space's vertical unit.
            double size = length(start[2], start[3]) * font.em;
            double dx = font.isVertical() ? -start[2] : start[0]; // the line, but for its length
            double dy = font.isVertical() ? -start[3] : start[1];
            double spaceWidth = font.space * length(dx, dy);
            if (!Double.isFinite(start[4] + start[5] + end[4] + end[5] + size + spaceWidth)) {
                return; // so far out, or so large, that numbers cannot say where it is
            }
            double riseX = ts.rise * (tm[2] * ctm[0] + tm[3] * ctm[2]);
            double riseY = ts.rise * (tm[2] * ctm[1] + tm[3] * ctm[3]);
            if (actual != null) {
                if (actualChunk >= 0) { // the text is there already
                    widen(actualChunk, start[4] - riseX, start[5] - riseY, end[4] - riseX, end[5] - riseY);
                    return;
                }
                text = UnicodeText.toVisual(actual);
                actualChunk = chunks.size();
            }
            chunks.add(new TextChunk(text, start[4], start[5], end[4], end[5], size, spaceWidth));
            marks.add(innermost());
            double length = Math.sqrt(dx * dx + dy * dy);
            if (length == 0) { // text without a size has the direction in which it goes
                dx = end[4] - start[4];
                dy = end[5] - start[5];
                length = Math.sqrt(dx * dx + dy * dy);
            }
            places.add(new Place(line, riseX, riseY, length == 0 ? 0 : dx / length, length == 0 ? 0 : dy / length));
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
            BitSet repeated = repeated();
            List<Piece> out = new ArrayList<>();
            List<StringBuilder> texts = new ArrayList<>(); // of each piece
            List<Integer> waiting = new ArrayList<>(); // marks shown before the letter they are on
            int last = -1; // a chunk with the line and marked content of the last piece
            double ox = 0; // its direction
            double oy = 0;
            double end = 0; // where it ends, in that direction from where it started
            for (int i = 0; i <= chunks.size(); i++) {
                if (!waiting.isEmpty() && !together(waiting.get(0), i)) { // no letter came
                    out.add(new Piece(onLine(waiting.get(0)), marks.get(waiting.get(0))));
                    texts.add(new StringBuilder(String.join("", taken(waiting))));
                    last = -1;
                }
                if (i == chunks.size() || chunks.get(i).text().isEmpty() || repeated.get(i)) {
                    continue;
                }
                TextChunk chunk = onLine(i);
                double dx = places.get(i).dx();
                double dy = places.get(i).dy();
                double width = dx * (chunk.endX() - chunk.x()) + dy * (chunk.endY() - chunk.y());
                boolean isMark = width <= 1e-9 || UnicodeText.isMarks(chunk.text()); // or it goes back
                if (last >= 0 && together(last, i)) {
                    TextChunk first = out.get(out.size() - 1).chunk();
                    double start = ox * (chunk.x() - first.x()) + oy * (chunk.y() - first.y());
                    if (0.0 <= start && start <= end + chunk.gap()) {
                        double stop = ox * (chunk.endX() - first.x()) + oy * (chunk.endY() - first.y());
                        if (stop > end && !isMark) {
                            end = stop;
                            out.set(out.size() - 1, new Piece(
                                    placed(first, first.x(), first.y(), chunk.endX(), chunk.endY()), marks.get(i)));
                        }
                        texts.get(texts.size() - 1).append(marked(taken(waiting), chunk.text()));
                        continue;
                    }
                }
                if (isMark) {
                    waiting.add(i);
                    continue;
                }
                out.add(new Piece(chunk, marks.get(i)));
                texts.add(new StringBuilder(marked(taken(waiting), chunk.text())));
                last = i;
                ox = dx;
                oy = dy;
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
        private List<String> taken(List<Integer> waiting) {
            List<String> texts = waiting.stream().map(i -> chunks.get(i).text()).toList();
            waiting.clear();
            return texts;
        }

        private record Kind(String text, double size, double spaceWidth, Mark mark) {
        }

        /** The chunks that show the same text as one before them, of the same size and at nearly the same place. */
        private BitSet repeated() {
            Map<Kind, List<Integer>> kinds = new HashMap<>();
            for (int i = 0; i < chunks.size(); i++) {
                TextChunk chunk = chunks.get(i);
                kinds.computeIfAbsent(new Kind(chunk.text(), chunk.size(), chunk.spaceWidth(), marks.get(i)),
                        kind -> new ArrayList<>(1)).add(i);
            }
            BitSet repeated = new BitSet();
            int[] before = new int[chunks.size()]; // for a chunk that counts, the one before it in its square of the page
            kinds.forEach((kind, which) -> {
                double near = NEAR * Math.min(kind.size(), 4 * kind.spaceWidth());
                double side = 4 * near;
                if (which.size() == 1 || !(kind.size() > 0 && kind.spaceWidth() > 0 && side < Double.POSITIVE_INFINITY)) {
                    return;
                }
                Map<Long, Integer> last = new HashMap<>(); // in each square
                for (int i : which) {
                    double x = chunks.get(i).x();
                    double y = chunks.get(i).y();
                    if (!(Math.abs(x) < 1e9 * side && Math.abs(y) < 1e9 * side)) {
                        continue;
                    }
                    for (int p = (int) Math.floor((x - near) / side); p <= (int) Math.floor((x + near) / side); p++) {
                        for (int q = (int) Math.floor((y - near) / side); q <= (int) Math.floor((y + near) / side); q++) {
                            for (int k = last.getOrDefault(square(p, q), -1); k >= 0; k = before[k]) {
                                double dx = x - chunks.get(k).x();
                                double dy = y - chunks.get(k).y();
                                if (dx * dx + dy * dy <= near * near) {
                                    repeated.set(i);
                                    break;
                                }
                            }
                        }
                    }
                    if (!repeated.get(i)) {
                        Integer other = last.put(square((int) Math.floor(x / side), (int) Math.floor(y / side)), i);
                        before[i] = other == null ? -1 : other;
                    }
                }
            });
            return repeated;
        }

        private static long square(int across, int down) {
            return (long) across << 32 | down & 0xFFFFFFFFL;
        }

        /** A chunk as it would be without text rise. */
        private TextChunk onLine(int index) {
            TextChunk c = chunks.get(index);
            Place p = places.get(index);
            return p.riseX() == 0 && p.riseY() == 0 ? c
                    : placed(c, c.x() - p.riseX(), c.y() - p.riseY(), c.endX() - p.riseX(), c.endY() - p.riseY());
        }

        /**
         * The font with a name in the resources, or {@code missing} if it is not there; null if it
         * cannot be read.
         */
        PageFont font(PdfDictionary resources, String name, PdfDictionary missing) {
            PdfDictionary font = resources != null && reader.resolve(resources.get("Font")) instanceof PdfDictionary fontsDict
                    && reader.resolve(fontsDict.get(name)) instanceof PdfDictionary found ? found : missing;
            return font == null ? null : load(font);
        }

        /** The graphics state parameters that a {@code gs} operation names, or null. */
        PdfDictionary graphicsState(PdfDictionary resources, List<PdfObject> args) {
            return resources != null && reader.resolve(resources.get("ExtGState")) instanceof PdfDictionary states
                    && !args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name
                    && reader.resolve(states.get(name.getValue())) instanceof PdfDictionary state ? state : null;
        }

        /** The font and size that graphics state parameters may set (8.4.5). */
        void setFont(TextState ts, PdfDictionary state) {
            if (state != null && reader.resolve(state.get("Font")) instanceof PdfArray entry && entry.size() == 2
                    && reader.resolve(entry.get(0)) instanceof PdfDictionary font) {
                Double size = number(reader.resolve(entry.get(1)));
                if (size != null) {
                    ts.font = load(font);
                    ts.size = size;
                }
            }
        }

        private PageFont load(PdfDictionary font) {
            if (!fonts.containsKey(font)) {
                count(FONT_WORK);
                PageFont read = null;
                try {
                    read = new PageFont(reader, font, this);
                } catch (PdfException e) {
                    count(0); // fails again if the font took more than the page may
                    countBytes(0);
                }
                fonts.put(font, read);
            }
            return fonts.get(font);
        }

        /**
         * The text that a form XObject shows by itself, in reading order. The limits of a page are for all
         * the forms that are asked for together.
         */
        String formText(PdfObject form) {
            List.of(chunks, marks, places, open).forEach(List::clear);
            actual = null;
            form(new PdfDictionary().put("XObject", new PdfDictionary().put("X", form)), "X", IDENTITY);
            return layout(pieces().stream().map(Piece::chunk).toList());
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

    /**
     * {@code text} with the marks that were shown before it, which are on its first letter. They
     * follow that letter, but in right-to-left text, as seen from left to right, it follows them.
     */
    private static String marked(List<String> before, String text) {
        if (before.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        if (UnicodeText.isRtl(text)) {
            before.forEach(out::append);
            return out.append(text).toString();
        }
        int letter = text.offsetByCodePoints(0, 1);
        before.stream().filter(other -> !UnicodeText.isMarks(other)).forEach(out::append);
        out.append(text, 0, letter);
        before.stream().filter(UnicodeText::isMarks).forEach(out::append);
        return out.append(text, letter, text.length()).toString();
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

    /** The length of a vector, to the last digit the same in every language, as Math.hypot is not. */
    static double length(double x, double y) {
        return Math.sqrt(x * x + y * y);
    }

    /**
     * A place on a line, to a millionth of a point: what starts at the same place in slanted text must not get
     * another order by what is lost in turning it.
     */
    private static double along(double place) {
        return Math.abs(place) < 1e9 ? Math.floor(place * 1e6 + 0.5) / 1e6 : place;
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
            double length = length(dx, dy);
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
            double start = along(ox * chunk.x() + oy * chunk.y());
            double end = along(ox * chunk.endX() + oy * chunk.endY());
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
            // Half of the larger size, as for raised text, but a large initial does not draw in the lines beside it.
            double size = item.chunk().size();
            double tolerance = Math.min(Math.max(lineSize, size) * 0.5, Math.min(lineSize, size));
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
            List<String> marks = new ArrayList<>(); // that the letter after them is under
            Double previousEnd = null;
            for (int i = 0; i < line.size(); i++) {
                Placed item = line.get(i);
                String chunkText = item.chunk().text();
                if (previousEnd != null && text.length() > 0 && text.charAt(text.length() - 1) != ' '
                        && !chunkText.startsWith(" ")) {
                    if (item.start() - previousEnd > item.chunk().gap()
                            && !UnicodeText.isSign(item.chunk().text().codePointAt(0))) {
                        text.append(' ');
                    }
                }
                Placed next = i + 1 < line.size() ? line.get(i + 1) : null;
                if (next != null && (next.start() < item.end() || text.isEmpty() && next.start() == item.end())
                        && UnicodeText.isMarks(chunkText)) {
                    marks.add(chunkText);
                } else {
                    text.append(marked(marks, chunkText));
                    marks.clear();
                }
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
