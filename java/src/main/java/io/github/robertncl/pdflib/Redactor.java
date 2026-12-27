package io.github.robertncl.pdflib;

import io.github.robertncl.pdflib.TextExtractor.Extractor;
import io.github.robertncl.pdflib.TextExtractor.TextState;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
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
 * areas; forms that reach into an area are rewritten as new copies. See
 * {@link EditPage#redact(double, double, double, double)}.
 */
final class Redactor {

    private static final double[] EVERYWHERE = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY,
        Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
    private static final Set<String> PAINT = Set.of("S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n");

    private final PdfReader reader;
    private final List<double[]> areas;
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
    final Traces traces = new Traces();

    /** What redacting a page leaves to do in the structure tree. */
    static final class Traces {
        /** The marked content something was removed from. */
        final Set<TextExtractor.Mark> hitMarks = new HashSet<>();
        /** What images and forms the page drew are now, by object number: a copy, or empty for no more. */
        final Map<Integer, Optional<PdfReference>> replaced = new LinkedHashMap<>();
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

    /**
     * {@code add} makes an object of the new file, and {@code copied} counts what is copied from the
     * old one: many copies can be made of one big object.
     */
    Redactor(PdfReader reader, List<double[]> areas, Function<PdfObject, PdfReference> add,
            Consumer<PdfObject> copied) {
        this.reader = reader;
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

    private record Saved(double[] ctm, TextState text, double lineWidth) {
    }

    /** The names of the XObjects that a content stream draws in place of its own. */
    private static final class Names {
        private final PdfDictionary taken;
        final Map<String, PdfReference> added = new LinkedHashMap<>();
        private final Map<Integer, String> names = new HashMap<>(); // by object number
        private final Map<String, Integer> last = new HashMap<>(); // the last number given to each of the content's own

        Names(PdfObject taken) {
            this.taken = taken instanceof PdfDictionary d ? d : new PdfDictionary();
        }

        /** The name of {@code ref}, which is drawn in place of {@code name}. */
        String of(String name, PdfReference ref) {
            return names.computeIfAbsent(ref.getNumber(), key -> {
                int number = last.getOrDefault(name, 0) + 1;
                while (taken.containsKey(name + "R" + number) || added.containsKey(name + "R" + number)) {
                    number++;
                }
                last.put(name, number);
                added.put(name + "R" + number, ref);
                return name + "R" + number;
            });
        }
    }

    // -- content -------------------------------------------------------------------

    Result run(byte[] data, PdfDictionary resources, double[] ctm) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Names names = new Names(resources != null ? reader.resolve(resources.get("XObject")) : null);
        Set<String> keptNames = new HashSet<>();
        Set<String> droppedNames = new HashSet<>();
        Deque<Saved> stack = new ArrayDeque<>();
        TextState ts = new TextState();
        double[] tm = TextExtractor.IDENTITY;
        double[] tlm = TextExtractor.IDENTITY;
        double[] loose = null; // how far from there text may be, if something before it has no known width
        double lineWidth = 1;
        List<Subpath> path = new ArrayList<>();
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
                        for (double[] corner : new double[][] {{x, y}, {x + w, y}, {x, y + h}, {x + w, y + h}}) {
                            sub.points.add(apply(ctm, corner[0], corner[1]));
                        }
                        sub.rect = new double[] {x, y, w, h};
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
                out.writeBytes(paint(op, raw, path, clip, lineWidth));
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
                        stack.push(new Saved(ctm, ts.copy(), lineWidth));
                    }
                }
                case "Q" -> {
                    if (!stack.isEmpty()) {
                        Saved saved = stack.pop();
                        ctm = saved.ctm();
                        ts = saved.text();
                        lineWidth = saved.lineWidth();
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
                        String kept = xobject(resources, name.getValue(), ctm, names);
                        if (name.getValue().equals(kept)) {
                            keptNames.add(kept);
                        } else {
                            droppedNames.add(name.getValue());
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
        droppedNames.removeAll(keptNames);
        if (names.added.isEmpty() && droppedNames.isEmpty() && newLists.isEmpty()) {
            return new Result(content, null);
        }
        // What is drawn no more leaves the resources, so that it leaves the file too (unless
        // something else still uses it).
        PdfDictionary changed = resources != null ? copy(resources) : new PdfDictionary();
        if (!names.added.isEmpty() || !droppedNames.isEmpty()) {
            PdfDictionary xobjects = reader.resolve(changed.get("XObject")) instanceof PdfDictionary x
                    ? copy(x) : new PdfDictionary();
            for (String name : droppedNames) {
                xobjects.remove(name);
            }
            names.added.forEach(xobjects::put);
            changed.put("XObject", xobjects);
        }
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

    // -- paths ---------------------------------------------------------------------

    private byte[] paint(String op, byte[] raw, List<Subpath> path, byte[] clip, double lineWidth) {
        List<Subpath> subpaths = new ArrayList<>();
        for (Subpath s : path) {
            if (!s.raw.isEmpty()) {
                subpaths.add(s);
            }
        }
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        boolean first = true;
        for (Subpath s : subpaths) {
            for (byte[] r : s.raw) {
                if (!first) {
                    whole.write('\n');
                }
                whole.writeBytes(r);
                first = false;
            }
        }
        byte[] wholeBytes = whole.toByteArray();
        if (op.equals("n")) {
            return painted(wholeBytes, clip, raw);
        }
        boolean stroke = Set.of("S", "s", "B", "B*", "b", "b*").contains(op);
        boolean fillOnly = Set.of("f", "F", "f*").contains(op);
        List<byte[]> kept = new ArrayList<>();
        boolean changed = false;
        for (Subpath sub : subpaths) {
            if (sub.points.isEmpty()) {
                kept.addAll(sub.raw);
                continue;
            }
            double[] bounds = bounds(sub.points);
            double margin = 0;
            double[] m = sub.ctm;
            if (stroke) {
                margin = lineWidth / 2 * Math.max(Math.max(TextExtractor.length(m[0], m[1]), TextExtractor.length(m[2], m[3])), 1e-9);
            }
            if (Double.isFinite(margin) && !hits(new double[] {bounds[0] - margin, bounds[1] - margin,
                bounds[2] + margin, bounds[3] + margin}, areas)) {
                kept.addAll(sub.raw);
                continue;
            }
            changed = true;
            removed();
            if (fillOnly && sub.rect != null && Math.abs(m[1]) < 1e-9 && Math.abs(m[2]) < 1e-9 && m[0] != 0
                    && m[3] != 0 && bounds != EVERYWHERE) {
                for (double[] piece : subtract(bounds)) { // back to the path's own space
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
        if (!changed) {
            return painted(wholeBytes, clip, raw);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!kept.isEmpty()) {
            for (int i = 0; i < kept.size(); i++) {
                if (i > 0) {
                    out.write('\n');
                }
                out.writeBytes(kept.get(i));
            }
            out.write('\n');
            out.writeBytes(raw);
            out.write('\n');
        }
        if (clip.length > 0) { // the clip takes effect after painting (8.5.4), so it can follow on its own
            out.writeBytes(wholeBytes);
            out.write('\n');
            out.writeBytes(clip);
            out.writeBytes(ascii(" n\n"));
        }
        return out.toByteArray();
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
     * there), and the replacement TJ operation if glyphs were taken out (null if not).
     */
    private record Shown(double[] tm, double[] loose, byte[] replacement) {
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
            return new Shown(tm, loose, null);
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
        return new Shown(tm, loose, ascii(body.toString()));
    }

    /** Whether a glyph that may be as far from its place as {@code loose} says touches an area. */
    private boolean near(double[] own, TextState ts, double[] loose, double[] tm, double[] ctm) {
        double[] b = box(new double[] {ts.size * ts.scale, 0, 0, ts.size, 0, ts.rise}, own[0], own[1], own[2], own[3]);
        return hits(box(TextExtractor.multiply(tm, ctm), b[0] + loose[0], b[1] + loose[1], b[2] + loose[2],
                b[3] + loose[3]), areas);
    }

    // -- XObjects ------------------------------------------------------------------

    /** The name to draw in place of {@code name}: itself, a redacted copy, or null to draw nothing. */
    private String xobject(PdfDictionary resources, String name, double[] ctm, Names names) {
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
            List<Double> key = copyKey(ctm);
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
        if (reader.resolve(stream.getDictionary().get("BBox")) instanceof PdfArray bbox && bbox.items().size() == 4) {
            Double[] nums = new Double[4];
            boolean all = true;
            for (int i = 0; i < 4; i++) {
                nums[i] = TextExtractor.number(reader.resolve(bbox.items().get(i)));
                all &= nums[i] != null;
            }
            if (all && !hits(box(formCtm, Math.min(nums[0], nums[2]), Math.min(nums[1], nums[3]),
                    Math.max(nums[0], nums[2]), Math.max(nums[1], nums[3])), areas)) {
                return name;
            }
        }
        int key = ref instanceof PdfReference r ? r.getNumber() : -1;
        if (forms.contains(key) || forms.size() >= TextExtractor.MAX_FORM_DEPTH) {
            removed();
            return null; // a form that draws itself, or nested too deep: drawn no more
        }
        PdfObject own = reader.resolve(stream.getDictionary().get("Resources"));
        List<Double> copyKey = own instanceof PdfDictionary ? copyKey(formCtm) : null;
        Optional<PdfReference> copy = copyKey != null ? copies.getOrDefault(stream, Map.of()).get(copyKey) : null;
        if (copy == null) {
            int before = removals;
            copy = Optional.ofNullable(form(stream, key, own, resources, formCtm));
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

    /** A redacted copy of a form; null if it cannot be read. */
    private PdfReference form(PdfStream stream, int key, PdfObject own, PdfDictionary resources, double[] formCtm) {
        byte[] data = extractor.decoded(stream);
        if (data == null) {
            removed();
            return null;
        }
        forms.push(key);
        Result result;
        try {
            result = run(data, own instanceof PdfDictionary o ? o : resources, formCtm);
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

    /** The matrix as a key, or null if it is not finite; -0.0 and 0.0 are the same. */
    private static List<Double> copyKey(double[] ctm) {
        List<Double> key = new ArrayList<>(6);
        for (double v : ctm) {
            if (!Double.isFinite(v)) {
                return null;
            }
            key.add(v + 0.0);
        }
        return key;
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
