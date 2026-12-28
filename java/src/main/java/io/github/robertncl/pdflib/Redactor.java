package io.github.robertncl.pdflib;

import io.github.robertncl.pdflib.TextExtractor.Extractor;
import io.github.robertncl.pdflib.TextExtractor.TextState;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Redaction: rewrites content streams without what lies in areas of the page (in default user
 * space). Glyphs that touch an area are taken out of the text, and the text after them keeps its
 * place; images have the pixels under an area set to zero when they can be decoded (8-bit gray,
 * RGB or CMYK), and are removed whole otherwise, as inline images are; subpaths under an area are
 * removed, except that filled rectangles that are not rotated or skewed keep the parts outside the
 * areas; forms that reach into an area are rewritten as new copies, and so are the forms that soft
 * masks are made of and the cells of tiling patterns that paint under an area, unless a whole cell
 * shows elsewhere in what they paint (what the page paints elsewhere with such a pattern gets a copy
 * without what is under the areas too); gradients are clipped to what is outside the areas, and removed
 * whole if they can be a picture; subpaths of a clip that lie inside an area are removed. See
 * {@link EditPage#redact(double, double, double, double)}.
 */
final class Redactor {

    private static final double[] EVERYWHERE = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY,
        Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
    private static final double[] NOWHERE = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
    private static final Set<String> PAINT = Set.of("S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n");
    private static final Set<String> STROKES = Set.of("S", "s", "B", "B*", "b", "b*");
    private static final Set<String> FILLS = Set.of("f", "F", "f*", "B", "B*", "b", "b*");
    /** The resources that content uses, and gets others in place of. */
    private static final List<String> KINDS = List.of("XObject", "Pattern", "ExtGState", "Shading");
    /** A gradient that nothing clips is clipped to this far from the origin. */
    private static final double FAR = 100_000;
    /** The cell of a pattern that is under the areas more often than this is emptied. */
    private static final int MAX_CELLS = 16;
    /** How often a page is done, to find the patterns that something is removed from after they are used as they are. */
    private static final int MAX_PASSES = 4;

    private final PdfReader reader;
    private final List<double[]> areas;
    private final double[] page; // the part of the page that shows
    private final Function<PdfObject, PdfReference> add;
    private final Consumer<PdfObject> copied;
    private final Extractor extractor; // fonts, decoded forms and the limits on work
    private final Deque<Integer> forms = new ArrayDeque<>();
    // The images seen: empty if they cannot be blanked.
    private final Map<PdfStream, Optional<Picture>> pictures = new IdentityHashMap<>();
    // The samples of the last image, soft mask and stencil mask; and how much they all decoded to.
    private final PdfStream[] last = new PdfStream[3];
    private final byte[][] lastSamples = new byte[3][];
    private final PageImage.Lookups lookups = new PageImage.Lookups();
    // Copies made, by stream and matrix: an image or form drawn again the same way is copied once
    // (empty: drawn no more).
    private final Map<PdfStream, Map<List<Double>, Optional<PdfReference>>> copies = new IdentityHashMap<>();
    // Copies of patterns by the cells under the areas, and of graphics states by the matrix (empty: nothing
    // in them is under the areas).
    private final Map<PdfObject, Map<List<Double>, Optional<PdfReference>>> cells = new IdentityHashMap<>();
    private final Map<PdfDictionary, Map<List<Double>, Optional<PdfReference>>> states = new IdentityHashMap<>();
    // Patterns and meshes that something was removed from, and those used as they are. One that is used as it is
    // before something is removed from it means that the page has to be done again.
    private final Set<PdfObject> found;
    private final Set<PdfObject> plain = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean again;

    /** Entries of property lists (14.6) and structure elements (14.7.2) that can repeat their content. */
    static final Set<String> WORDS = Set.of("Alt", "ActualText", "E", "T", "Contents", "Phoneme", "AF");
    /** Entries of a stream that are not for a copy with other data. */
    private static final List<String> STALE =
            List.of("Filter", "DecodeParms", "Length", "PieceInfo", "Metadata", "AF", "Ref");

    /** Marked content open while the content is rewritten. */
    private static final class Mark {
        final TextExtractor.Mark key; // the form it is in and its MCID, or null
        final int start; // where its BDC operation is in the output
        final int end;
        final PdfObject tag;
        final PdfDictionary properties;
        final String name; // of the property list, in the resources
        boolean hit; // whether something in it was removed

        Mark(TextExtractor.Mark key, int start, int end, PdfObject tag, PdfDictionary properties, String name) {
            this.key = key;
            this.start = start;
            this.end = end;
            this.tag = tag;
            this.properties = properties;
            this.name = name;
        }
    }

    private final List<Mark> marks = new ArrayList<>(); // open now, through the forms being rewritten
    private int removals; // how often something was removed
    private final Map<PdfStream, Set<List<Double>>> emptied = new IdentityHashMap<>(); // copies with removals
    private final Traces traces = new Traces();

    /** What redacting a page leaves to do in the structure tree and in other resources. */
    static final class Traces {
        /** The marked content something was removed from. */
        final Set<TextExtractor.Mark> hitMarks = new HashSet<>();
        /** What images and forms the page drew are now, by object number: a copy, or empty for no more. */
        final Map<Integer, Optional<PdfReference>> replaced = new LinkedHashMap<>();
        /** The object numbers of the resources that something was removed from, or that are drawn no more. */
        final Set<Integer> gone = new HashSet<>();
    }

    /** Notes that something was removed from the marked content open now. */
    private void removed() {
        removals++;
        for (int i = marks.size() - 1; i >= 0 && !marks.get(i).hit; i--) { // if one is hit, so are those around it
            marks.get(i).hit = true;
            if (marks.get(i).key != null) {
                traces.hitMarks.add(marks.get(i).key);
            }
        }
    }

    private Mark mark(String op, List<PdfObject> args, PdfDictionary resources, int start, int end) {
        PdfObject properties = op.equals("BDC") && !args.isEmpty() ? args.get(args.size() - 1) : null;
        String name = null;
        if (properties instanceof PdfName n) {
            name = n.getValue();
            properties = resources != null && reader.resolve(resources.get("Properties")) instanceof PdfDictionary lists
                    ? reader.resolve(lists.get(name)) : null;
        }
        if (!(properties instanceof PdfDictionary d)) {
            return new Mark(null, start, end, null, null, null);
        }
        TextExtractor.Mark key = reader.resolve(d.get("MCID")) instanceof PdfInteger mcid
                ? new TextExtractor.Mark(forms.isEmpty() ? 0 : forms.peek(), mcid.getValue()) : null;
        return new Mark(key, start, end, args.get(0), d, name);
    }

    static PdfDictionary withoutWords(PdfDictionary d) {
        PdfDictionary out = new PdfDictionary(d.entries());
        WORDS.forEach(out::remove);
        return out;
    }

    /** The content and the resources it needs (null if unchanged). */
    record Result(byte[] content, PdfDictionary resources) {
    }

    /** What is left of a page's content, and what to do in the structure tree. */
    record Page(Result result, Traces traces) {
    }

    /** The content of a page, which shows in {@code page}, without what lies in {@code areas}. */
    static Page redact(PdfReader reader, byte[] data, PdfDictionary resources, List<double[]> areas,
            Function<PdfObject, PdfReference> add, Consumer<PdfObject> copied, double[] page) {
        Set<PdfObject> found = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int pass = 1;; pass++) { // decoded images and fonts are not kept for the next page
            Redactor redactor = new Redactor(reader, areas, add, copied, page, found);
            Result result = redactor.run(data, resources, TextExtractor.IDENTITY, EVERYWHERE, true);
            if (!redactor.again || pass == MAX_PASSES) {
                return new Page(result, redactor.traces);
            }
        }
    }

    /**
     * {@code add} makes an object of the new file, and {@code copied} counts what is copied from the
     * old one: many copies can be made of one big object.
     */
    private Redactor(PdfReader reader, List<double[]> areas, Function<PdfObject, PdfReference> add,
            Consumer<PdfObject> copied, double[] page, Set<PdfObject> found) {
        this.found = found;
        this.reader = reader;
        this.page = page;
        this.areas = areas;
        this.add = add;
        this.copied = copied;
        this.extractor = new Extractor(reader);
        extractor.boxes = true;
    }

    static double[] apply(double[] m, double x, double y) {
        return new double[] {x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5]};
    }

    /** The bounding box of a rectangle mapped by {@code m}. */
    static double[] box(double[] m, double x0, double y0, double x1, double y1) {
        return bounds(List.of(apply(m, x0, y0), apply(m, x1, y0), apply(m, x0, y1), apply(m, x1, y1)));
    }

    /** The bounding box of some points: everywhere if one of them is too far out for a number. */
    private static double[] bounds(List<double[]> points) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (double[] p : points) {
            if (!Double.isFinite(p[0]) || !Double.isFinite(p[1])) {
                return EVERYWHERE;
            }
            minX = Math.min(minX, p[0]);
            minY = Math.min(minY, p[1]);
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
        }
        return new double[] {minX, minY, maxX, maxY};
    }

    /** How far from its place text may be, if it was as far as {@code loose} and may be up to (x, y) further on. */
    private static double[] further(double[] loose, double x, double y) {
        double[] from = loose != null ? loose : new double[4];
        return new double[] {from[0] + Math.min(x, 0.0), from[1] + Math.min(y, 0.0), from[2] + Math.max(x, 0.0),
            from[3] + Math.max(y, 0.0)};
    }

    static boolean hits(double[] box, List<double[]> areas) {
        for (double[] a : areas) {
            if (box[0] <= a[2] && a[0] <= box[2] && box[1] <= a[3] && a[1] <= box[3]) {
                return true;
            }
        }
        return false;
    }

    private static double[] invert(double[] m) {
        double det = m[0] * m[3] - m[1] * m[2];
        if (Math.abs(det) < 1e-12) {
            return null;
        }
        double[] inverse = {m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det,
            (m[1] * m[4] - m[0] * m[5]) / det};
        for (double v : inverse) {
            if (!Double.isFinite(v)) {
                return null;
            }
        }
        return Double.isFinite(det) ? inverse : null;
    }

    /** What is left of {@code rect} outside the areas, as rectangles. */
    private List<double[]> subtract(double[] rect) {
        List<double[]> pieces = new ArrayList<>();
        pieces.add(rect);
        for (double[] a : areas) {
            List<double[]> out = new ArrayList<>();
            for (double[] p : pieces) {
                double x0 = p[0];
                double y0 = p[1];
                double x1 = p[2];
                double y1 = p[3];
                if (!(x0 < a[2] && a[0] < x1 && y0 < a[3] && a[1] < y1)) {
                    out.add(p);
                    continue;
                }
                if (y0 < a[1]) {
                    out.add(new double[] {x0, y0, x1, a[1]});
                }
                if (a[3] < y1) {
                    out.add(new double[] {x0, a[3], x1, y1});
                }
                double low = Math.max(y0, a[1]);
                double high = Math.min(y1, a[3]);
                if (x0 < a[0]) {
                    out.add(new double[] {x0, low, a[0], high});
                }
                if (a[2] < x1) {
                    out.add(new double[] {a[2], low, x1, high});
                }
            }
            pieces = out;
        }
        return pieces;
    }

    /** The bounds of two rectangles. */
    private static double[] around(double[] a, double[] b) {
        return new double[] {Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3])};
    }

    /** Where two rectangles overlap: of no size if they do not. */
    private static double[] meet(double[] a, double[] b) {
        double x0 = Math.max(a[0], b[0]);
        double y0 = Math.max(a[1], b[1]);
        return new double[] {x0, y0, Math.max(x0, Math.min(a[2], b[2])), Math.max(y0, Math.min(a[3], b[3]))};
    }

    private static String num(double value) {
        return PdfReal.format(value);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final class Subpath {
        final List<byte[]> raw = new ArrayList<>();
        final List<double[]> points = new ArrayList<>(); // on the page
        double[] rect; // x, y, w, h of a lone "re"
        final double[] ctm;

        Subpath(double[] ctm) {
            this.ctm = ctm;
        }
    }

    private record Saved(double[] ctm, TextState text, double lineWidth, double[] visible, boolean clear, Ink fill,
            Ink stroke) {
    }

    /**
     * A pattern to paint with. Its operation is written when something is painted with it: {@code written} is the
     * pattern the content written so far has set. {@code before} are the operands before the name: the color of an
     * uncolored pattern. {@code number} is that of its object.
     */
    private record Ink(String name, byte[] before, String op, PdfObject pattern, int number, String written) {
    }

    /** What stays painted of a path: the bounds of its parts, and whether it fills them and all of them shows. */
    private record Left(List<double[]> pieces, boolean exact) {
    }

    /** The patterns to fill and stroke with, and the operations that set them. */
    private record Inks(Ink fill, Ink stroke, byte[] setting) {
    }

    /** The resources of one kind, such as XObjects, that a content stream uses, and those in place of its own. */
    private static final class Names {
        final PdfDictionary own;
        final Set<String> kept = new HashSet<>(); // still used as they are
        final Set<String> dropped = new LinkedHashSet<>(); // used no more, or replaced by copies
        final Map<String, PdfReference> added = new LinkedHashMap<>();
        private final Map<Integer, String> names = new HashMap<>(); // by object number
        private final Map<String, Integer> last = new HashMap<>(); // the last number given to each of the content's own

        Names(PdfObject own) {
            this.own = own instanceof PdfDictionary d ? d : new PdfDictionary();
        }

        /** Notes that {@code name} is used no more if another one, or null, is used in its place. */
        void use(String name, String now) {
            (name.equals(now) ? kept : dropped).add(name);
        }

        /** The name of {@code ref}, which is used in place of {@code name}. */
        String of(String name, PdfReference ref) {
            return names.computeIfAbsent(ref.getNumber(), key -> {
                int number = last.getOrDefault(name, 0) + 1;
                while (own.containsKey(name + "R" + number) || added.containsKey(name + "R" + number)) {
                    number++;
                }
                last.put(name, number);
                added.put(name + "R" + number, ref);
                return name + "R" + number;
            });
        }
    }

    // -- content -------------------------------------------------------------------

    /** Content that shows in {@code visible} only, and in all of it if it is {@code clear}. */
    private Result run(byte[] data, PdfDictionary resources, double[] ctm, double[] visible, boolean clear) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<String, Names> names = new LinkedHashMap<>();
        for (String kind : KINDS) {
            names.put(kind, new Names(resources != null ? reader.resolve(resources.get(kind)) : null));
        }
        Names patterns = names.get("Pattern");
        double[] origin = ctm; // where patterns start (8.7.3.1)
        Ink fill = null;
        Ink stroke = null;
        Deque<Saved> stack = new ArrayDeque<>();
        TextState ts = new TextState();
        double[] tm = TextExtractor.IDENTITY;
        double[] tlm = TextExtractor.IDENTITY;
        double[] loose = null; // how far from there text may be, if something before it has no known width
        double lineWidth = 1;
        List<Subpath> path = new ArrayList<>();
        double[] corner = null; // where a path goes on after a rectangle
        byte[] clip = new byte[0];
        int base = marks.size();
        List<Mark> listed = new ArrayList<>(); // marked content with property lists, in this content
        Set<String> keptLists = new HashSet<>(); // property lists still used as they are
        extractor.countBytes(data.length);
        ContentReader operations = new ContentReader(data);
        while (operations.next()) {
            extractor.count(1 + operations.size / 8);
            String op = operations.operator;
            List<PdfObject> args = operations.operands;
            byte[] raw = Arrays.copyOfRange(data, operations.start, operations.end);
            switch (op) {
                case "m", "l", "c", "v", "y", "h", "re" -> {
                    if (op.equals("m") || op.equals("re") || path.isEmpty()) {
                        path.add(new Subpath(ctm));
                    }
                    Subpath sub = path.get(path.size() - 1);
                    if (sub.raw.isEmpty() && path.size() > 1 && !op.equals("m") && !op.equals("re") && corner != null) {
                        sub.points.add(corner);
                    }
                    sub.raw.add(raw);
                    List<Double> coords = new ArrayList<>();
                    for (PdfObject arg : args) {
                        Double value = TextExtractor.number(arg);
                        if (value != null) {
                            coords.add(value);
                        }
                    }
                    if (op.equals("re") && coords.size() >= 4) {
                        int k = coords.size() - 4;
                        double x = coords.get(k);
                        double y = coords.get(k + 1);
                        double w = coords.get(k + 2);
                        double h = coords.get(k + 3);
                        for (double[] p : new double[][] {{x, y}, {x + w, y}, {x, y + h}, {x + w, y + h}}) {
                            sub.points.add(apply(ctm, p[0], p[1]));
                        }
                        sub.rect = new double[] {x, y, w, h};
                        corner = sub.points.get(0);
                        path.add(new Subpath(ctm)); // a rectangle closes its subpath (8.5.2.1)
                    } else {
                        for (int i = 0; i + 1 < coords.size(); i += 2) {
                            sub.points.add(apply(ctm, coords.get(i), coords.get(i + 1)));
                        }
                    }
                    continue;
                }
                case "W", "W*" -> {
                    clip = raw;
                    continue;
                }
                default -> {
                }
            }
            if (PAINT.contains(op)) {
                Painted painted = paint(op, raw, path, clip, lineWidth);
                Ink filling = FILLS.contains(op) ? fill : null;
                Ink stroking = STROKES.contains(op) ? stroke : null;
                if (filling != null || stroking != null) {
                    Left left = null;
                    if (!painted.pieces.isEmpty() || painted.touched == NOWHERE) {
                        left = new Left(new ArrayList<>(), clear && !STROKES.contains(op) && lone(path) != null);
                        for (double[] piece : painted.pieces) {
                            left.pieces.add(meet(piece, visible));
                        }
                    }
                    if (filling != null) {
                        fill = ink(filling, painted.touched, left, origin, patterns, out);
                    }
                    if (stroking != null) {
                        stroke = ink(stroking, painted.touched, left, origin, patterns, out);
                    }
                }
                out.writeBytes(painted.content);
                if (clip.length > 0) {
                    double[] clipped = NOWHERE;
                    for (Subpath sub : path) {
                        clipped = around(clipped, reach(sub, 0));
                    }
                    if (clipped[0] <= clipped[2]) { // there are points
                        visible = meet(visible, clipped);
                        clear = clear && lone(path) != null;
                    }
                }
                path = new ArrayList<>();
                clip = new byte[0];
                continue;
            }
            if (!path.isEmpty()) { // a path not painted: drop it, as viewers do
                path = new ArrayList<>();
                clip = new byte[0];
            }
            switch (op) {
                case "q" -> {
                    if (stack.size() < TextExtractor.MAX_STATE_DEPTH) {
                        stack.push(new Saved(ctm, ts.copy(), lineWidth, visible, clear, fill, stroke));
                    }
                }
                case "Q" -> {
                    if (!stack.isEmpty()) {
                        Saved saved = stack.pop();
                        ctm = saved.ctm();
                        ts = saved.text();
                        lineWidth = saved.lineWidth();
                        visible = saved.visible();
                        clear = saved.clear();
                        fill = saved.fill();
                        stroke = saved.stroke();
                    }
                }
                case "cm" -> {
                    double[] m = TextExtractor.matrix(args);
                    if (m != null) {
                        ctm = TextExtractor.multiply(m, ctm);
                    }
                }
                case "w" -> {
                    Double value = args.isEmpty() ? null : TextExtractor.number(args.get(args.size() - 1));
                    if (value != null) {
                        lineWidth = value;
                    }
                }
                case "g", "rg", "k", "cs", "sc", "scn" -> { // the color to fill with (8.6.8)
                    fill = op.equals("scn") ? patternInk(args, op, patterns) : null;
                    if (fill != null) {
                        continue;
                    }
                }
                case "G", "RG", "K", "CS", "SC", "SCN" -> { // and to stroke with
                    stroke = op.equals("SCN") ? patternInk(args, op, patterns) : null;
                    if (stroke != null) {
                        continue;
                    }
                }
                case "gs" -> {
                    PdfDictionary state = extractor.graphicsState(resources, args);
                    if (state != null) {
                        extractor.setFont(ts, state);
                        Double value = TextExtractor.number(reader.resolve(state.get("LW")));
                        if (value != null) {
                            lineWidth = value;
                        }
                        clear = clear && !(reader.resolve(state.get("SMask")) instanceof PdfDictionary);
                        if (!state(((PdfName) args.get(args.size() - 1)).getValue(), state, resources, ctm,
                                names.get("ExtGState"), out)) {
                            continue;
                        }
                    }
                }
                case "sh" -> {
                    if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                        shade(raw, name.getValue(), ctm, visible, names.get("Shading"), out);
                        continue;
                    }
                }
                case "BT" -> {
                    tm = TextExtractor.IDENTITY;
                    tlm = TextExtractor.IDENTITY;
                    loose = null;
                }
                case "Tf" -> {
                    if (args.size() >= 2 && args.get(args.size() - 2) instanceof PdfName name) {
                        ts.font = extractor.font(resources, name.getValue(), null);
                        Double size = TextExtractor.number(args.get(args.size() - 1));
                        ts.size = size != null ? size : 0.0;
                    }
                }
                case "Tc", "Tw", "Tz", "TL", "Ts" -> {
                    Double value = args.isEmpty() ? null : TextExtractor.number(args.get(args.size() - 1));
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
                    double[] nums = TextExtractor.numbers(args, 2);
                    if (nums != null) {
                        if (op.equals("TD")) {
                            ts.leading = -nums[1];
                        }
                        tlm = TextExtractor.multiply(TextExtractor.translate(nums[0], nums[1]), tlm);
                        tm = tlm;
                        loose = null;
                    }
                }
                case "Tm" -> {
                    double[] m = TextExtractor.matrix(args);
                    if (m != null) {
                        tlm = m;
                        tm = m;
                        loose = null;
                    }
                }
                case "T*" -> {
                    tlm = TextExtractor.multiply(TextExtractor.translate(0, -ts.leading), tlm);
                    tm = tlm;
                    loose = null;
                }
                case "Tj", "'", "\"", "TJ" -> {
                    String prefix = "";
                    if (op.equals("'") || op.equals("\"")) {
                        loose = null;
                    }
                    if (op.equals("'")) {
                        tlm = TextExtractor.multiply(TextExtractor.translate(0, -ts.leading), tlm);
                        tm = tlm;
                        prefix = "T*\n";
                    } else if (op.equals("\"")) {
                        double[] nums = args.size() >= 3 ? TextExtractor.numbers(args.subList(0, 2), 2) : null;
                        if (nums != null) {
                            ts.wordSpacing = nums[0];
                            ts.charSpacing = nums[1];
                            prefix = num(nums[0]) + " Tw " + num(nums[1]) + " Tc ";
                        }
                        tlm = TextExtractor.multiply(TextExtractor.translate(0, -ts.leading), tlm);
                        tm = tlm;
                        prefix += "T*\n";
                    }
                    if (args.isEmpty()) {
                        continue;
                    }
                    PdfObject last = args.get(args.size() - 1);
                    List<PdfObject> items;
                    if (op.equals("TJ")) {
                        if (!(last instanceof PdfArray array)) {
                            continue;
                        }
                        items = array.items();
                    } else {
                        items = List.of(last);
                    }
                    Shown shown = show(items, ts, tm, loose, ctm);
                    tm = shown.tm;
                    loose = shown.loose;
                    Inks inks = inks(fill, stroke, shown.replacement != null, origin, patterns, shown.left);
                    fill = inks.fill;
                    stroke = inks.stroke;
                    out.writeBytes(inks.setting);
                    if (shown.replacement == null) {
                        out.writeBytes(raw);
                    } else {
                        out.writeBytes(ascii(prefix));
                        out.writeBytes(shown.replacement);
                    }
                    out.write('\n');
                    continue;
                }
                case "Do" -> {
                    if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                        Names xobjects = names.get("XObject");
                        String kept = xobject(resources, name.getValue(), ctm, xobjects, visible, clear);
                        xobjects.use(name.getValue(), kept);
                        if (takesColor(reader.resolve(xobjects.own.get(name.getValue())))) {
                            Inks inks = inks(fill, stroke, !name.getValue().equals(kept), origin, patterns, kept != null);
                            fill = inks.fill;
                            stroke = inks.stroke;
                            out.writeBytes(inks.setting);
                        }
                        if (kept != null) {
                            out.writeBytes(new PdfName(kept).toBytes());
                            out.writeBytes(ascii(" Do\n"));
                        }
                    }
                    continue;
                }
                case "BI" -> {
                    if (hits(box(ctm, 0, 0, 1, 1), areas)) {
                        removed();
                        continue;
                    }
                    if (!args.isEmpty() && args.get(0) instanceof PdfDictionary d
                            && (isTrue(d.get("IM")) || isTrue(d.get("ImageMask")))) {
                        Inks inks = inks(fill, stroke, false, origin, patterns, true);
                        fill = inks.fill;
                        stroke = inks.stroke;
                        out.writeBytes(inks.setting);
                    }
                }
                case "BMC", "BDC" -> {
                    Mark mark = mark(op, args, resources, out.size(), out.size() + raw.length);
                    marks.add(mark);
                    if (mark.properties != null) {
                        listed.add(mark);
                    }
                }
                case "EMC" -> {
                    if (marks.size() > base) {
                        marks.remove(marks.size() - 1);
                    }
                }
                case "DP" -> {
                    if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                        keptLists.add(name.getValue());
                    }
                }
                default -> {
                }
            }
            out.writeBytes(raw);
            out.write('\n');
        }
        marks.subList(base, marks.size()).clear();
        Map<String, String> newLists = new LinkedHashMap<>(); // stripped property lists: name -> name of the copy
        byte[] content = stripMarks(out.toByteArray(), listed, keptLists, resources, newLists);
        names.values().forEach(used -> used.dropped.removeAll(used.kept));
        names.values().removeIf(used -> used.added.isEmpty() && used.dropped.isEmpty());
        if (names.isEmpty() && newLists.isEmpty()) {
            return new Result(content, null);
        }
        // What is drawn no more leaves the resources, so that it leaves the file too (unless
        // something else still uses it).
        PdfDictionary changed = resources != null ? copy(resources) : new PdfDictionary();
        names.forEach((kind, used) -> {
            PdfDictionary entries = copy(used.own);
            used.dropped.forEach(name -> traces.gone.addAll(Originals.heldBy(entries.remove(name), reader::resolve)));
            used.added.forEach(entries::put);
            changed.put(kind, entries);
        });
        if (!newLists.isEmpty()) {
            PdfDictionary old = (PdfDictionary) reader.resolve(changed.get("Properties"));
            PdfDictionary lists = copy(old);
            newLists.forEach((name, newName) -> {
                if (!keptLists.contains(name)) {
                    lists.remove(name);
                }
                PdfDictionary list = (PdfDictionary) reader.resolve(old.get(name));
                copied.accept(list);
                lists.put(newName, withoutWords(list));
            });
            changed.put("Properties", lists);
        }
        return new Result(content, changed);
    }

    private PdfDictionary copy(PdfDictionary d) {
        copied.accept(d);
        return new PdfDictionary(d.entries());
    }

    /**
     * The content with the words taken out of the property lists of marked content that something
     * was removed from. Lists named in the resources get stripped copies, whose names go in {@code copies}.
     */
    private byte[] stripMarks(byte[] out, List<Mark> listed, Set<String> kept, PdfDictionary resources,
            Map<String, String> copies) {
        ByteArrayOutputStream stripped = new ByteArrayOutputStream();
        int at = 0;
        for (Mark mark : listed) {
            if (!mark.hit || mark.properties.keySet().stream().noneMatch(WORDS::contains)) {
                if (mark.name != null) {
                    kept.add(mark.name);
                }
                continue;
            }
            stripped.write(out, at, mark.start - at);
            stripped.writeBytes(mark.tag.toBytes());
            stripped.write(' ');
            at = mark.end;
            if (mark.name == null) {
                stripped.writeBytes(withoutWords(mark.properties).toBytes());
            } else {
                stripped.writeBytes(new PdfName(copies.computeIfAbsent(mark.name, name -> {
                    PdfDictionary taken = (PdfDictionary) reader.resolve(resources.get("Properties"));
                    int number = 1;
                    while (taken.containsKey(name + "R" + number)) {
                        number++;
                    }
                    return name + "R" + number;
                })).toBytes());
            }
            stripped.writeBytes(ascii(" BDC"));
        }
        stripped.write(out, at, out.length - at);
        return stripped.toByteArray();
    }

    // -- patterns, masks and gradients -------------------------------------------------

    private boolean isTrue(PdfObject value) {
        return PdfBoolean.TRUE.equals(reader.resolve(value));
    }

    private Ink patternInk(List<PdfObject> args, String op, Names patterns) {
        if (args.isEmpty() || !(args.get(args.size() - 1) instanceof PdfName name)) {
            return null;
        }
        PdfObject ref = patterns.own.get(name.getValue());
        PdfObject pattern = reader.resolve(ref);
        if (!(pattern instanceof PdfStream) && !(pattern instanceof PdfDictionary)) {
            return null;
        }
        ByteArrayOutputStream before = new ByteArrayOutputStream();
        for (PdfObject arg : args.subList(0, args.size() - 1)) {
            before.writeBytes(arg.toBytes());
            before.write(' ');
        }
        return new Ink(name.getValue(), before.toByteArray(), op, pattern,
                ref instanceof PdfReference r ? r.getNumber() : -1, null);
    }

    /** What painting a subpath can touch. */
    private static double[] reach(Subpath sub, double lineWidth) {
        if (sub.points.isEmpty()) {
            return NOWHERE;
        }
        double[] m = sub.ctm;
        double margin = lineWidth != 0 ? lineWidth / 2
                * Math.max(Math.max(TextExtractor.length(m[0], m[1]), TextExtractor.length(m[2], m[3])), 1e-9) : 0;
        double[] b = Double.isFinite(margin) ? bounds(sub.points) : EVERYWHERE;
        return b == EVERYWHERE ? b : new double[] {b[0] - margin, b[1] - margin, b[2] + margin, b[3] + margin};
    }

    /** The rectangle that a path is, if it is one that is not rotated or skewed; or null. */
    private static Subpath lone(List<Subpath> path) {
        Subpath found = null;
        for (Subpath sub : path) {
            if (!sub.raw.isEmpty()) {
                if (found != null || sub.rect == null || Math.abs(sub.ctm[1]) >= 1e-9 || Math.abs(sub.ctm[2]) >= 1e-9) {
                    return null;
                }
                found = sub;
            }
        }
        return found;
    }

    /** Whether an XObject paints with the color that is set where it is drawn. */
    private boolean takesColor(PdfObject stream) {
        return stream instanceof PdfStream s && (new PdfName("Form").equals(s.getDictionary().get("Subtype"))
                || isTrue(s.getDictionary().get("ImageMask")));
    }

    /**
     * Both patterns, set for text or an XObject; {@code hit} if some of it is under the areas, and {@code isLeft} if
     * some is not.
     */
    private Inks inks(Ink fill, Ink stroke, boolean hit, double[] origin, Names patterns, boolean isLeft) {
        ByteArrayOutputStream setting = new ByteArrayOutputStream();
        double[] region = hit ? null : NOWHERE;
        Left left = isLeft ? new Left(List.of(), false) : null;
        Ink filling = fill != null ? ink(fill, region, left, origin, patterns, setting) : null;
        Ink stroking = stroke != null ? ink(stroke, region, left, origin, patterns, setting) : null;
        return new Inks(filling, stroking, setting.toByteArray());
    }

    /**
     * The pattern to paint with; writes the operation that sets it if it is not set. What was painted under the
     * areas is in {@code region}: nowhere, or not known if it is null. {@code left} is what stays painted, if any does.
     */
    private Ink ink(Ink ink, double[] region, Left left, double[] origin, Names patterns, ByteArrayOutputStream out) {
        boolean hit = region != NOWHERE;
        String name = ink.name;
        PdfObject picture = pictureOf(ink.pattern);
        if (picture != null && (hit || found.contains(picture))) {
            PdfReference copy = pattern(ink, picture, hit ? region : null, left, origin, hit);
            if (copy != null && left != null) {
                name = patterns.of(ink.name, copy);
            }
        } else if (picture != null) {
            plain.add(picture);
        }
        if (left == null) {
            patterns.dropped.add(ink.name);
            return ink;
        }
        patterns.use(ink.name, name);
        if (name.equals(ink.written)) {
            return ink;
        }
        byte[] written = new PdfName(name).toBytes();
        extractor.count((ink.before.length + written.length + ink.op.length() + 2) / 8); // it can be set again after each Q
        out.writeBytes(ink.before);
        out.writeBytes(written);
        out.writeBytes(ascii(" " + ink.op + "\n"));
        return new Ink(ink.name, ink.before, ink.op, ink.pattern, ink.number, name);
    }

    /**
     * What can hold a picture in a pattern: a cell or a mesh; null for a gradient, as the path that it paints is cut
     * or removed.
     */
    private PdfObject pictureOf(PdfObject pattern) {
        if (pattern instanceof PdfStream) {
            return pattern;
        }
        PdfObject shading = reader.resolve(((PdfDictionary) pattern).get("Shading"));
        return canBePicture(shading) ? shading : null;
    }

    /** Notes that something is removed from a pattern or mesh. */
    private void found(PdfObject picture) {
        if (found.add(picture) && plain.contains(picture)) {
            again = true;
        }
    }

    /**
     * The copy to use in place of a pattern; null if nothing in it is only under the areas. It is {@code hit} if what
     * it paints is under them, or it was elsewhere.
     */
    private PdfReference pattern(Ink ink, PdfObject picture, double[] region, Left left, double[] origin, boolean hit) {
        List<double[]> under = null;
        double[] matrix = TextExtractor.IDENTITY;
        double[] box = NOWHERE;
        double[] step = new double[2];
        if (ink.pattern instanceof PdfStream stream) {
            matrix = TextExtractor.multiply(TextExtractor.formMatrix(reader, stream), origin);
            double[] inverse = invert(matrix);
            PdfDictionary d = stream.getDictionary();
            double[] own = corners(reader, d.get("BBox"));
            Double xStep = TextExtractor.number(reader.resolve(d.get("XStep")));
            Double yStep = TextExtractor.number(reader.resolve(d.get("YStep")));
            if (inverse != null && own != null && xStep != null && xStep != 0 && yStep != null && yStep != 0) {
                box = own;
                step = new double[] {Math.abs(xStep), Math.abs(yStep)};
                under = cellsHit(box, step, inverse, region);
                if (under == null && !hit) {
                    return null; // it repeats too often to be only there
                }
                // Small cells need only fit in the bounds of what is painted.
                if (left != null && (left.exact || under == null) && shows(box, step, matrix, inverse, left.pieces)) {
                    return null;
                }
            }
        }
        List<Double> key = new ArrayList<>();
        if (under != null) {
            for (double v : matrix) {
                key.add(v + 0.0);
            }
            for (double[] cell : under) {
                key.add(cell[0]);
                key.add(cell[1]);
            }
        }
        Map<List<Double>, Optional<PdfReference>> made = cells.computeIfAbsent(ink.pattern, p -> new HashMap<>());
        Optional<PdfReference> copy = made.get(key);
        if (copy == null) {
            copy = Optional.ofNullable(cell(ink, matrix, box, step, under));
            made.put(key, copy);
        }
        if (copy.isPresent()) {
            found(picture);
        }
        return copy.orElse(null);
    }

    /** A rectangle's corners, the lower left one first; null if it is none. */
    private static double[] corners(PdfReader reader, PdfObject value) {
        if (!(reader.resolve(value) instanceof PdfArray array) || array.size() != 4) {
            return null;
        }
        Double[] v = new Double[4];
        for (int i = 0; i < 4; i++) {
            v[i] = TextExtractor.number(reader.resolve(array.get(i)));
            if (v[i] == null) {
                return null;
            }
        }
        return new double[] {Math.min(v[0], v[2]), Math.min(v[1], v[3]), Math.max(v[0], v[2]), Math.max(v[1], v[3])};
    }

    /** Whether a shading is made of a mesh (a stream), or of a table with two inputs (8.7.4.5). */
    private boolean canBePicture(PdfObject shading) {
        PdfObject resolved = reader.resolve(shading);
        Double type = resolved instanceof PdfDictionary d ? TextExtractor.number(reader.resolve(d.get("ShadingType"))) : null;
        if (type == null || type != 1) {
            return resolved instanceof PdfStream;
        }
        PdfObject value = reader.resolve(((PdfDictionary) resolved).get("Function"));
        for (PdfObject item : value instanceof PdfArray functions ? functions.items() : List.of(value)) {
            if (reader.resolve(item) instanceof PdfStream f) {
                Double kind = TextExtractor.number(reader.resolve(f.getDictionary().get("FunctionType")));
                if (kind != null && kind == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a whole cell shows in one of the pieces, by the cells around its middle. */
    private boolean shows(double[] box, double[] step, double[] matrix, double[] inverse, List<double[]> pieces) {
        extractor.count(pieces.size());
        for (double[] all : pieces) {
            double[] piece = meet(all, page);
            double[] middle = apply(inverse, (piece[0] + piece[2]) / 2, (piece[1] + piece[3]) / 2);
            double i = Math.floor((middle[0] - box[0]) / step[0]);
            double j = Math.floor((middle[1] - box[1]) / step[1]);
            if (!Double.isFinite(i) || !Double.isFinite(j)) {
                continue;
            }
            for (int di = -1; di <= 1; di++) {
                for (int dj = -1; dj <= 1; dj++) {
                    double[] cell = box(TextExtractor.multiply(TextExtractor.translate((i + di) * step[0], (j + dj) * step[1]),
                            matrix), box[0], box[1], box[2], box[3]);
                    if (piece[0] <= cell[0] && piece[1] <= cell[1] && cell[2] <= piece[2] && cell[3] <= piece[3]) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** The cells, by column and row, that an area touches in {@code region}; null if there are too many. */
    private List<double[]> cellsHit(double[] box, double[] step, double[] inverse, double[] region) {
        Set<List<Double>> found = new LinkedHashSet<>();
        for (double[] each : areas) {
            double[] area = each;
            if (region != null) {
                if (!hits(region, List.of(area))) {
                    continue;
                }
                area = meet(region, area);
            }
            double[] on = box(inverse, area[0], area[1], area[2], area[3]);
            double[] ends = {(on[0] - box[2]) / step[0], (on[2] - box[0]) / step[0], (on[1] - box[3]) / step[1],
                (on[3] - box[1]) / step[1]};
            for (double end : ends) {
                if (!Double.isFinite(end)) {
                    return null;
                }
            }
            double i0 = Math.ceil(ends[0]);
            double j0 = Math.ceil(ends[2]);
            double columns = Math.floor(ends[1]) - i0 + 1;
            double rows = Math.floor(ends[3]) - j0 + 1;
            if (columns * rows > MAX_CELLS) {
                return null;
            }
            for (int j = 0; j < (int) rows; j++) {
                for (int i = 0; i < (int) columns; i++) {
                    found.add(List.of(i0 + i + 0.0, j0 + j + 0.0));
                }
            }
            if (found.size() > MAX_CELLS) {
                return null;
            }
        }
        List<double[]> out = new ArrayList<>();
        found.forEach(cell -> out.add(new double[] {cell.get(0), cell.get(1)}));
        return out;
    }

    /**
     * A copy of a pattern without what is under the areas in {@code cells}, or empty if that is null; null if
     * nothing is.
     */
    private PdfReference cell(Ink ink, double[] matrix, double[] box, double[] step, List<double[]> cells) {
        if (!(ink.pattern instanceof PdfStream stream)) {
            // A mesh of colors, which can be a picture: a pattern that shows nothing.
            removed();
            return add.apply(new PdfStream(new byte[0], new PdfDictionary().put("Type", new PdfName("Pattern"))
                    .put("PatternType", 1).put("PaintType", 1).put("TilingType", 1).put("BBox", PdfArray.of(0, 0, 1, 1))
                    .put("XStep", 1).put("YStep", 1).put("Resources", new PdfDictionary())));
        }
        byte[] data = cells != null ? extractor.decoded(stream) : null;
        PdfDictionary resources = reader.resolve(stream.getDictionary().get("Resources")) instanceof PdfDictionary r ? r : null;
        if (data == null || resources == null || forms.contains(ink.number) || forms.size() >= TextExtractor.MAX_FORM_DEPTH) {
            removed();
            data = new byte[0];
            resources = new PdfDictionary();
        } else {
            int before = removals;
            forms.push(ink.number);
            try {
                for (double[] at : cells) {
                    double[] place = TextExtractor.multiply(TextExtractor.translate(at[0] * step[0], at[1] * step[1]), matrix);
                    Result result = run(data, resources, place, box(place, box[0], box[1], box[2], box[3]), false);
                    data = result.content();
                    resources = result.resources() != null ? result.resources() : resources;
                }
            } finally {
                forms.pop();
            }
            if (removals == before) {
                return null;
            }
        }
        return add.apply(new PdfStream(Filters.flateEncode(data), fresh(stream).put("Resources", resources)));
    }

    /**
     * Whether a graphics state can be used as it is. If its soft mask (11.6.5.2) draws under the areas, a copy is
     * used, and the operation is written.
     */
    private boolean state(String name, PdfDictionary state, PdfDictionary resources, double[] ctm, Names names,
            ByteArrayOutputStream out) {
        Optional<PdfReference> copy = Optional.empty();
        if (reader.resolve(state.get("SMask")) instanceof PdfDictionary mask
                && reader.resolve(mask.get("G")) instanceof PdfStream form) {
            double[] matrix = TextExtractor.multiply(TextExtractor.formMatrix(reader, form), ctm);
            if (hits(formBox(form, matrix), areas)) {
                List<Double> key = reader.resolve(form.getDictionary().get("Resources")) instanceof PdfDictionary
                        ? copyKey(matrix, false) : null;
                copy = key != null ? states.getOrDefault(state, Map.of()).get(key) : null;
                if (copy == null) {
                    copy = Optional.ofNullable(masked(state, mask, form, resources, matrix));
                    if (key != null) {
                        states.computeIfAbsent(state, s -> new HashMap<>()).put(key, copy);
                    }
                }
            }
        }
        if (copy.isEmpty()) {
            names.kept.add(name);
            return true;
        }
        names.dropped.add(name);
        out.writeBytes(new PdfName(names.of(name, copy.get())).toBytes());
        out.writeBytes(ascii(" gs\n"));
        return false;
    }

    /** A copy of a graphics state whose soft mask is without what is under the areas; null if nothing is. */
    private PdfReference masked(PdfDictionary state, PdfDictionary mask, PdfStream form, PdfDictionary resources,
            double[] matrix) {
        int before = removals;
        int number = mask.get("G") instanceof PdfReference r ? r.getNumber() : -1;
        PdfReference drawn = null;
        if (!forms.contains(number) && forms.size() < TextExtractor.MAX_FORM_DEPTH) {
            drawn = form(form, number, reader.resolve(form.getDictionary().get("Resources")), resources, matrix, false);
            if (removals == before) {
                return null;
            }
        }
        if (drawn == null) { // it cannot be read, or draws itself
            drawn = add.apply(new PdfStream(Filters.flateEncode(new byte[0]), fresh(form).put("Resources", new PdfDictionary())));
        }
        PdfDictionary newState = copy(state);
        return add.apply(newState.put("SMask", copy(mask).put("G", drawn)));
    }

    /** Writes the operation that paints a gradient, clipped to what is outside the areas. */
    private void shade(byte[] raw, String name, double[] ctm, double[] visible, Names shadings, ByteArrayOutputStream out) {
        PdfObject shading = reader.resolve(shadings.own.get(name));
        boolean picture = canBePicture(shading);
        if (!hits(visible, areas) && !(picture && found.contains(shading))) {
            if (picture) {
                plain.add(shading);
            }
            shadings.kept.add(name);
            out.writeBytes(raw);
            out.write('\n');
            return;
        }
        removed();
        if (picture) {
            found(shading);
        }
        double[] inverse = invert(ctm);
        List<double[]> pieces = inverse != null && !picture
                ? subtract(meet(visible, new double[] {-FAR, -FAR, FAR, FAR})) : List.of();
        if (pieces.isEmpty()) {
            shadings.dropped.add(name);
            return;
        }
        shadings.kept.add(name);
        extractor.count(4 * pieces.size());
        StringBuilder clip = new StringBuilder("q\n");
        for (double[] p : pieces) {
            double[][] corners = {{p[0], p[1]}, {p[2], p[1]}, {p[2], p[3]}, {p[0], p[3]}};
            for (int i = 0; i < 4; i++) {
                double[] at = apply(inverse, corners[i][0], corners[i][1]);
                clip.append(num(at[0])).append(' ').append(num(at[1])).append(i == 0 ? " m " : i < 3 ? " l " : " l h\n");
            }
        }
        out.writeBytes(ascii(clip.append("W n\n").toString()));
        out.writeBytes(raw);
        out.writeBytes(ascii("\nQ\n"));
    }

    // -- paths ---------------------------------------------------------------------

    /**
     * The operations that paint what is outside the areas; the bounds of the subpaths that touched them; and those of
     * what is left.
     */
    private record Painted(byte[] content, double[] touched, List<double[]> pieces) {
    }

    private static byte[] join(List<byte[]> parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.write('\n');
            }
            out.writeBytes(parts.get(i));
        }
        return out.toByteArray();
    }

    private static boolean starts(byte[] raw) {
        int n = raw.length;
        return raw[n - 1] == 'm' || n > 1 && raw[n - 2] == 'r' && raw[n - 1] == 'e';
    }

    /** A path to clip with, without the subpaths that lie inside an area; {@code whole} if there are none. */
    private byte[] clipping(List<Subpath> subpaths, byte[] whole) {
        List<byte[]> kept = new ArrayList<>();
        boolean dropped = false;
        for (int i = 0; i < subpaths.size(); i++) {
            Subpath sub = subpaths.get(i);
            double[] b = reach(sub, 0);
            boolean goesOn = i + 1 < subpaths.size() && !starts(subpaths.get(i + 1).raw.get(0));
            if (!sub.points.isEmpty() && !goesOn && areas.stream().anyMatch(a -> a[0] <= b[0] && a[1] <= b[1]
                    && b[2] <= a[2] && b[3] <= a[3])) {
                dropped = true;
            } else {
                kept.addAll(sub.raw);
            }
        }
        if (!dropped) {
            return whole;
        }
        removed();
        return kept.isEmpty() ? ascii("0 0 0 0 re") : join(kept);
    }

    private Painted paint(String op, byte[] raw, List<Subpath> path, byte[] clip, double lineWidth) {
        List<Subpath> subpaths = new ArrayList<>();
        List<byte[]> all = new ArrayList<>();
        for (Subpath s : path) {
            if (!s.raw.isEmpty()) {
                subpaths.add(s);
                all.addAll(s.raw);
            }
        }
        byte[] wholeBytes = join(all);
        byte[] clipping = clip.length > 0 ? clipping(subpaths, wholeBytes) : wholeBytes;
        if (op.equals("n")) {
            return new Painted(painted(clipping, clip, raw), NOWHERE, List.of());
        }
        double[] touched = NOWHERE;
        List<double[]> pieces = new ArrayList<>();
        List<byte[]> kept = new ArrayList<>();
        boolean changed = false;
        for (Subpath sub : subpaths) {
            if (sub.points.isEmpty()) {
                kept.addAll(sub.raw);
                continue;
            }
            double[] m = sub.ctm;
            double[] bounds = reach(sub, STROKES.contains(op) ? lineWidth : 0);
            if (!hits(bounds, areas)) {
                kept.addAll(sub.raw);
                pieces.add(bounds);
                continue;
            }
            changed = true;
            touched = around(touched, bounds);
            removed();
            if (!STROKES.contains(op) && sub.rect != null && Math.abs(m[1]) < 1e-9 && Math.abs(m[2]) < 1e-9 && m[0] != 0
                    && m[3] != 0 && bounds != EVERYWHERE) {
                List<double[]> left = subtract(bounds);
                pieces.addAll(left);
                for (double[] piece : left) { // back to the path's own space
                    double ux0 = (piece[0] - m[4]) / m[0];
                    double ux1 = (piece[2] - m[4]) / m[0];
                    double uy0 = (piece[1] - m[5]) / m[3];
                    double uy1 = (piece[3] - m[5]) / m[3];
                    double lowX = Math.min(ux0, ux1);
                    double lowY = Math.min(uy0, uy1);
                    kept.add(ascii(num(lowX) + " " + num(lowY) + " " + num(Math.max(ux0, ux1) - lowX) + " "
                            + num(Math.max(uy0, uy1) - lowY) + " re"));
                }
            }
        }
        if (!changed && Arrays.equals(clipping, wholeBytes)) {
            return new Painted(painted(wholeBytes, clip, raw), touched, pieces);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!kept.isEmpty()) {
            out.writeBytes(join(kept));
            out.write('\n');
            out.writeBytes(raw);
            out.write('\n');
        }
        if (clip.length > 0) { // the clip takes effect after painting (8.5.4), so it can follow on its own
            out.writeBytes(clipping);
            out.write('\n');
            out.writeBytes(clip);
            out.writeBytes(ascii(" n\n"));
        }
        return new Painted(out.toByteArray(), touched, pieces);
    }

    private static byte[] painted(byte[] whole, byte[] clip, byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(whole);
        out.write('\n');
        if (clip.length > 0) {
            out.writeBytes(clip);
            out.write(' ');
        }
        out.writeBytes(raw);
        out.write('\n');
        return out.toByteArray();
    }

    // -- text ----------------------------------------------------------------------

    /**
     * What showing text comes to: the text matrix after it, how far from there text may be (null if it is just
     * there), and the replacement TJ operation if glyphs were taken out (null if not), with whether any are left.
     */
    private record Shown(double[] tm, double[] loose, byte[] replacement, boolean left) {
    }

    /** Shows items as TJ does. */
    private Shown show(List<PdfObject> items, TextState ts, double[] tm, double[] loose, double[] ctm) {
        PageFont font = ts.font;
        double size = ts.size;
        double scale = ts.scale;
        double[] sizeMatrix = {size * scale, 0, 0, size, 0, ts.rise};
        List<Object> parts = new ArrayList<>(); // byte[] or Double
        boolean changed = false;
        for (PdfObject item : items) {
            if (!(item instanceof PdfString string)) {
                Double adjust = TextExtractor.number(item);
                if (adjust != null) {
                    tm = ts.moved(-adjust / 1000 * size, tm);
                    parts.add(adjust);
                }
                continue;
            }
            byte[] data = string.getValue();
            extractor.count(1 + data.length / 4);
            if (data.length == 0) {
                continue;
            }
            if (font == null && size == 0 && !forms.isEmpty()) { // what the page has set around the form: not known here
                loose = EVERYWHERE;
            }
            if (font == null || !font.splits()) {
                // Its glyphs cannot be told apart, so it is kept or taken out whole. All that is known of its length is
                // that a glyph takes a byte or more, and is up to 1 em wide.
                boolean vertical = font != null && font.isVertical();
                int spaces = 0;
                for (byte b : data) {
                    spaces += b == ' ' ? 1 : 0;
                }
                for (double distance : new double[] {data.length * size * (vertical ? -1 : 1), data.length * ts.charSpacing,
                    spaces * ts.wordSpacing}) {
                    loose = vertical ? further(loose, 0, distance) : further(loose, distance * scale, 0);
                }
                double[] own = vertical ? new double[] {-0.5, 0, 0.5, 0} : new double[] {0, PageFont.BOTTOM, 0, PageFont.TOP};
                if (near(own, ts, loose, tm, ctm)) {
                    changed = true;
                    removed();
                } else {
                    parts.add(data);
                }
                continue;
            }
            int pos = 0;
            ByteArrayOutputStream run = new ByteArrayOutputStream();
            PageFont.Glyphs glyphs = font.glyphs(data);
            while (glyphs.next()) {
                double distance = glyphs.advance() * size + ts.charSpacing + (glyphs.isSpace() ? ts.wordSpacing : 0.0);
                double[] own = glyphs.box();
                boolean hit = loose != null ? near(own, ts, loose, tm, ctm)
                        : hits(box(TextExtractor.multiply(TextExtractor.multiply(sizeMatrix, tm), ctm),
                                own[0], own[1], own[2], own[3]), areas);
                if (own[4] != 0) {
                    loose = further(loose, own[4] * size * scale, 0);
                }
                if (hit) {
                    changed = true;
                    removed();
                    if (run.size() > 0) {
                        parts.add(run.toByteArray());
                        run = new ByteArrayOutputStream();
                    }
                    double adjust = font.isVertical() ? size != 0 ? -distance * 1000 / size : 0.0
                            : size * scale != 0 ? -(distance * scale) * 1000 / (size * scale) : 0.0;
                    parts.add(Double.isFinite(adjust) ? adjust : 0.0);
                } else {
                    run.write(data, pos, glyphs.size);
                }
                tm = ts.moved(distance, tm);
                pos += glyphs.size;
            }
            if (run.size() > 0) {
                parts.add(run.toByteArray());
            }
        }
        if (!changed) {
            return new Shown(tm, loose, null, true);
        }
        HexFormat hex = HexFormat.of().withUpperCase();
        StringBuilder body = new StringBuilder("[");
        for (int i = 0; i < parts.size();) { // neighbors of the same kind are joined
            if (i > 0) {
                body.append(' ');
            }
            if (parts.get(i) instanceof Double adjust) {
                double total = adjust;
                while (++i < parts.size() && parts.get(i) instanceof Double next) {
                    total += next;
                }
                body.append(num(total));
            } else {
                body.append('<');
                for (; i < parts.size() && parts.get(i) instanceof byte[] text; i++) {
                    hex.formatHex(body, text);
                }
                body.append('>');
            }
        }
        body.append("] TJ");
        return new Shown(tm, loose, ascii(body.toString()), body.indexOf("<") >= 0);
    }

    /** Whether a glyph that may be as far from its place as {@code loose} says touches an area. */
    private boolean near(double[] own, TextState ts, double[] loose, double[] tm, double[] ctm) {
        double[] b = box(new double[] {ts.size * ts.scale, 0, 0, ts.size, 0, ts.rise}, own[0], own[1], own[2], own[3]);
        return hits(box(TextExtractor.multiply(tm, ctm), b[0] + loose[0], b[1] + loose[1], b[2] + loose[2],
                b[3] + loose[3]), areas);
    }

    // -- XObjects ------------------------------------------------------------------

    /** The name to draw in place of {@code name}: itself, a redacted copy, or null to draw nothing. */
    private String xobject(PdfDictionary resources, String name, double[] ctm, Names names, double[] visible,
            boolean clear) {
        PdfDictionary xobjects = resources != null && reader.resolve(resources.get("XObject")) instanceof PdfDictionary x
                ? x : null;
        PdfObject ref = xobjects != null ? xobjects.get(name) : null;
        if (!(reader.resolve(ref) instanceof PdfStream stream)) {
            return name;
        }
        PdfObject subtype = stream.getDictionary().get("Subtype");
        if (new PdfName("Image").equals(subtype)) {
            if (!hits(box(ctm, 0, 0, 1, 1), areas)) {
                return name;
            }
            List<Double> key = copyKey(ctm, false);
            Optional<PdfReference> copy = key != null ? copies.getOrDefault(stream, Map.of()).get(key) : null;
            if (copy == null) {
                PdfStream blanked = blankImage(stream, ctm);
                copy = Optional.ofNullable(blanked).map(add);
                if (key != null) {
                    copies.computeIfAbsent(stream, s -> new HashMap<>()).put(key, copy);
                }
            }
            removed();
            if (ref instanceof PdfReference r) {
                traces.replaced.putIfAbsent(r.getNumber(), copy);
            }
            return copy.map(made -> names.of(name, made)).orElse(null);
        }
        if (!new PdfName("Form").equals(subtype)) {
            return name;
        }
        double[] formCtm = TextExtractor.multiply(TextExtractor.formMatrix(reader, stream), ctm);
        double[] box = formBox(stream, formCtm);
        if (!hits(box, areas)) {
            return name;
        }
        boolean allClear = clear && Arrays.equals(around(visible, box), visible) && Math.abs(formCtm[1]) < 1e-9
                && Math.abs(formCtm[2]) < 1e-9;
        int key = ref instanceof PdfReference r ? r.getNumber() : -1;
        if (forms.contains(key) || forms.size() >= TextExtractor.MAX_FORM_DEPTH) {
            removed();
            return null; // a form that draws itself, or nested too deep: drawn no more
        }
        PdfObject own = reader.resolve(stream.getDictionary().get("Resources"));
        List<Double> copyKey = own instanceof PdfDictionary ? copyKey(formCtm, allClear) : null;
        Optional<PdfReference> copy = copyKey != null ? copies.getOrDefault(stream, Map.of()).get(copyKey) : null;
        if (copy == null) {
            int before = removals;
            copy = Optional.ofNullable(form(stream, key, own, resources, formCtm, allClear));
            if (removals > before) {
                removed();
                if (copyKey != null) {
                    emptied.computeIfAbsent(stream, s -> new HashSet<>()).add(copyKey);
                }
            }
            if (ref instanceof PdfReference r) {
                traces.replaced.putIfAbsent(r.getNumber(), copy);
            }
            if (copyKey != null) {
                copies.computeIfAbsent(stream, s -> new HashMap<>()).put(copyKey, copy);
            }
        } else if (emptied.getOrDefault(stream, Set.of()).contains(copyKey)) {
            removed();
        }
        return copy.map(made -> names.of(name, made)).orElse(null);
    }

    /** What a form is clipped to (8.10.1), on the page. */
    private double[] formBox(PdfStream stream, double[] formCtm) {
        double[] b = corners(reader, stream.getDictionary().get("BBox"));
        return b == null ? EVERYWHERE : box(formCtm, b[0], b[1], b[2], b[3]);
    }

    /** A redacted copy of a form; null if it cannot be read. */
    private PdfReference form(PdfStream stream, int key, PdfObject own, PdfDictionary resources, double[] formCtm,
            boolean clear) {
        byte[] data = extractor.decoded(stream);
        if (data == null) {
            removed();
            return null;
        }
        forms.push(key);
        Result result;
        try {
            result = run(data, own instanceof PdfDictionary o ? o : resources, formCtm, formBox(stream, formCtm), clear);
        } finally {
            forms.pop();
        }
        PdfDictionary d = fresh(stream);
        if (result.resources() != null) {
            d.put("Resources", result.resources());
        }
        return add.apply(new PdfStream(Filters.flateEncode(result.content()), d));
    }

    /** The dictionary of a copy of {@code stream} with other data, compressed. */
    private PdfDictionary fresh(PdfStream stream) {
        PdfDictionary d = copy(stream.getDictionary());
        STALE.forEach(d::remove);
        return d.put("Filter", new PdfName("FlateDecode"));
    }

    /** The matrix, and whether all of the copy shows, as a key; null if it is not finite. -0.0 and 0.0 are the same. */
    private static List<Double> copyKey(double[] ctm, boolean clear) {
        List<Double> key = new ArrayList<>(7);
        key.add(clear ? 1.0 : 0.0);
        for (double v : ctm) {
            if (!Double.isFinite(v)) {
                return null;
            }
            key.add(v + 0.0);
        }
        return key;
    }

    // -- annotations ---------------------------------------------------------------

    /**
     * Where an annotation may show: its rectangle, and the bounds of the points that it is drawn through (12.5.6),
     * which viewers draw wherever they are if it has no appearance. {@code seen} keeps the bounds of arrays, on their
     * own and with the arrays in them.
     */
    static List<double[]> annotationBoxes(PdfReader reader, PdfDictionary annot, List<Map<PdfArray, double[]>> seen) {
        List<double[]> boxes = new ArrayList<>();
        double[] points = NOWHERE;
        for (String key : List.of("QuadPoints", "L", "CL", "Vertices", "InkList", "Path")) {
            if (reader.resolve(annot.get(key)) instanceof PdfArray array) {
                points = around(points, pointsOf(reader, array, key.equals("InkList") || key.equals("Path"), seen));
            }
        }
        if (points[0] <= points[2]) {
            Double width = reader.resolve(annot.get("BS")) instanceof PdfDictionary style
                    ? TextExtractor.number(reader.resolve(style.get("W"))) : null;
            double margin = Math.abs(width != null ? width : 1.0) / 2;
            boxes.add(new double[] {points[0] - margin, points[1] - margin, points[2] + margin, points[3] + margin});
        }
        double[] rect = corners(reader, annot.get("Rect"));
        if (rect != null) {
            boxes.add(rect);
        }
        return boxes;
    }

    private static double[] pointsOf(PdfReader reader, PdfArray array, boolean deep, List<Map<PdfArray, double[]>> seen) {
        Map<PdfArray, double[]> known = seen.get(deep ? 1 : 0);
        double[] box = known.get(array);
        if (box == null) {
            box = NOWHERE;
            List<double[]> points = new ArrayList<>();
            Double x = null;
            for (PdfObject item : array) {
                PdfObject value = reader.resolve(item);
                Double v = TextExtractor.number(value);
                if (v != null && x != null) {
                    points.add(new double[] {x, v});
                    x = null;
                } else if (v != null) {
                    x = v;
                } else if (deep && value instanceof PdfArray inner) { // a stroke of an ink annotation, or a step of a path
                    box = around(box, pointsOf(reader, inner, false, seen));
                }
            }
            if (!points.isEmpty()) {
                box = around(box, bounds(points));
            }
            known.put(array, box);
        }
        return box;
    }

    // -- images --------------------------------------------------------------------

    /**
     * The samples of an image or a mask that can be blanked: components of 8 bits, or one of 1 bit.
     * {@code codec} says whether its last filter decodes a sample at a time.
     */
    private record Raster(PdfStream stream, int width, int height, int components, int bits, boolean codec) {
        long rowSize() {
            return bits == 8 ? (long) width * components : (width + 7L) / 8;
        }

        /** Zeroes the samples in a part of the image's unit square. */
        void blank(byte[] samples, double[] unit) {
            double[] u = new double[4];
            for (int i = 0; i < 4; i++) {
                u[i] = Math.min(Math.max(unit[i], 0.0), 1.0);
            }
            int c0 = (int) Math.floor(u[0] * width);
            int c1 = (int) Math.ceil(u[2] * width);
            int r0 = (int) Math.floor((1 - u[3]) * height);
            int r1 = (int) Math.ceil((1 - u[1]) * height);
            for (int row = r0; row < r1 && c0 < c1; row++) {
                int at = (int) (row * rowSize());
                if (bits == 8) {
                    Arrays.fill(samples, at + c0 * components, at + c1 * components, (byte) 0);
                    continue;
                }
                int first = at + c0 / 8;
                int last = at + (c1 - 1) / 8;
                int head = 0xFF >> c0 % 8; // what goes of the first byte
                int tail = 0xFF << 7 - (c1 - 1) % 8; // and of the last
                if (first == last) {
                    samples[first] &= (byte) ~(head & tail);
                } else {
                    samples[first] &= (byte) ~head;
                    Arrays.fill(samples, first + 1, last, (byte) 0);
                    samples[last] &= (byte) ~tail;
                }
            }
        }
    }

    /** An image that can be blanked, wherever it is drawn, and its masks (or null). */
    private record Picture(Raster image, Raster smask, Raster stencil, boolean jpx) {
    }

    /** What an image's samples are; null if it cannot be blanked. */
    private Picture look(PdfStream stream) {
        PdfDictionary d = stream.getDictionary();
        boolean painted = PdfBoolean.TRUE.equals(reader.resolve(d.get("ImageMask")));
        Jpx.Size jpx = PageImage.jpxSize(reader, stream); // what the PDF says of its bits does not count (7.4.9)
        PdfObject bits = painted ? new PdfInteger(1) : jpx != null ? new PdfInteger(jpx.bits())
                : reader.resolve(d.get("BitsPerComponent"));
        boolean uncolored = jpx != null && reader.resolve(d.get("ColorSpace")) instanceof PdfNull;
        Integer n = painted ? Integer.valueOf(1) : !uncolored ? components(d.get("ColorSpace"))
                : PageImage.SPACES.containsKey(jpx.components()) ? Integer.valueOf(jpx.components()) : null;
        if (n == null || !bits.equals(new PdfInteger(8)) && !(bits.equals(new PdfInteger(1)) && n == 1)) {
            return null;
        }
        Raster image = raster(stream, n, bits.equals(new PdfInteger(8)) ? 8 : 1);
        if (image == null) {
            return null;
        }
        Raster smask = null;
        if (reader.resolve(d.get("SMask")) instanceof PdfStream s
                && new PdfInteger(8).equals(reader.resolve(s.getDictionary().get("BitsPerComponent")))) {
            smask = raster(s, 1, 8);
        }
        // An explicit mask (8.9.6.3) can hold the shapes of what the image shows, such as scanned text.
        Raster stencil = null;
        if (reader.resolve(d.get("Mask")) instanceof PdfStream s) {
            stencil = raster(s, 1, 1);
            if (stencil == null) {
                return null;
            }
        }
        return new Picture(image, smask, stencil, jpx != null);
    }

    /** An image or mask, or null if its own data has another size: it would be blanked in the wrong places. */
    private Raster raster(PdfStream stream, int components, int bits) {
        PdfDictionary d = stream.getDictionary();
        if (!(reader.resolve(d.get("Width")) instanceof PdfInteger width)
                || !(reader.resolve(d.get("Height")) instanceof PdfInteger height)
                || width.getValue() <= 0 || width.getValue() > Integer.MAX_VALUE
                || height.getValue() <= 0 || height.getValue() > Integer.MAX_VALUE) {
            return null;
        }
        List<String> filters = PageImage.names(reader, d);
        String codec = filters.isEmpty() ? "" : filters.get(filters.size() - 1);
        Raster raster = new Raster(stream, (int) width.getValue(), (int) height.getValue(), components, bits,
                codec.equals("JBIG2Decode") || codec.equals("JPXDecode"));
        return raster.rowSize() <= Integer.MAX_VALUE / raster.height()
                && PageImage.sized(reader, stream, raster.width(), raster.height(), components, bits) ? raster : null;
    }

    /**
     * A copy of the samples of an image (place 0), soft mask (1) or stencil mask (2); null if they
     * cannot be decoded, or are too few.
     */
    private byte[] samples(int place, Raster raster) {
        if (last[place] != raster.stream()) {
            lastSamples[place] = null; // before the next one takes its room
            last[place] = raster.stream();
            try {
                lastSamples[place] = lookups.decode(reader, raster.stream(), raster.codec() ? raster.bits() : 8);
            } catch (PdfException e) {
                return null;
            }
            lookups.check();
        }
        int size = (int) raster.rowSize() * raster.height();
        if (lastSamples[place] == null || lastSamples[place].length < size) {
            return null;
        }
        extractor.countBytes(size); // copies count against the limit on work
        return Arrays.copyOf(lastSamples[place], size);
    }

    /** A copy of an image with the pixels under the areas set to zero; null if it cannot be changed that way. */
    private PdfStream blankImage(PdfStream stream, double[] ctm) {
        Picture picture = pictures.computeIfAbsent(stream, s -> Optional.ofNullable(look(s))).orElse(null);
        double[] inverse = invert(ctm);
        if (picture == null || inverse == null) {
            return null;
        }
        byte[] pixels = samples(0, picture.image());
        byte[] maskPixels = pixels != null && picture.smask() != null ? samples(1, picture.smask()) : null;
        byte[] stencilBits = pixels != null && picture.stencil() != null ? samples(2, picture.stencil()) : null;
        if (pixels == null || picture.stencil() != null && stencilBits == null) {
            pictures.put(stream, Optional.empty()); // it cannot be blanked anywhere else either
            return null;
        }
        for (double[] area : areas) {
            double[] unit = box(inverse, area[0], area[1], area[2], area[3]); // the area in the image's unit square
            picture.image().blank(pixels, unit);
            if (maskPixels != null) {
                picture.smask().blank(maskPixels, unit);
            }
            if (stencilBits != null) {
                picture.stencil().blank(stencilBits, unit);
            }
        }
        PdfDictionary copy = fresh(stream);
        List.of("SMask", "Alternates", "OPI").forEach(copy::remove);
        if (picture.jpx()) {
            copy.remove("SMaskInData");
            copy.put("BitsPerComponent", picture.image().bits());
            if (reader.resolve(stream.getDictionary().get("ColorSpace")) instanceof PdfNull) {
                copy.put("ColorSpace", new PdfName(PageImage.SPACES.get(picture.image().components())));
            }
        }
        if (maskPixels != null) {
            copy.put("SMask", add.apply(new PdfStream(Filters.flateEncode(maskPixels),
                    fresh(picture.smask().stream()))));
        }
        if (stencilBits != null) {
            copy.put("Mask", add.apply(new PdfStream(Filters.flateEncode(stencilBits),
                    fresh(picture.stencil().stream()))));
        }
        return new PdfStream(Filters.flateEncode(pixels), copy);
    }

    /** The components per pixel of a color space whose samples can simply be zeroed. */
    private Integer components(PdfObject value) {
        PdfObject space = reader.resolve(value);
        if (space instanceof PdfName name) {
            return switch (name.getValue()) {
                case "DeviceGray", "G" -> 1;
                case "DeviceRGB", "RGB" -> 3;
                case "DeviceCMYK", "CMYK" -> 4;
                default -> null;
            };
        }
        if (space instanceof PdfArray array && !array.items().isEmpty()) {
            PdfObject kind = reader.resolve(array.items().get(0));
            if (new PdfName("ICCBased").equals(kind) && array.items().size() > 1
                    && reader.resolve(array.items().get(1)) instanceof PdfStream profile
                    && reader.resolve(profile.getDictionary().get("N")) instanceof PdfInteger count
                    && (count.getValue() == 1 || count.getValue() == 3 || count.getValue() == 4)) {
                return (int) count.getValue();
            }
            if (new PdfName("Indexed").equals(kind) || new PdfName("Separation").equals(kind)
                    || new PdfName("CalGray").equals(kind)) {
                return 1;
            }
            if (new PdfName("CalRGB").equals(kind) || new PdfName("Lab").equals(kind)) {
                return 3;
            }
        }
        return null;
    }
}
