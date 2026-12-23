package io.github.robertncl.pdflib;

import io.github.robertncl.pdflib.TextExtractor.Extractor;
import io.github.robertncl.pdflib.TextExtractor.FontInfo;
import io.github.robertncl.pdflib.TextExtractor.Span;
import io.github.robertncl.pdflib.TextExtractor.TextState;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private static final double GLYPH_BOTTOM = -0.2;
    private static final double GLYPH_TOP = 0.8;
    private static final Set<String> PAINT = Set.of("S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n");

    private final PdfReader reader;
    private final List<double[]> areas;
    private final Function<PdfObject, PdfReference> add;
    private final Extractor extractor;
    private final Deque<Integer> forms = new ArrayDeque<>();
    // Copies made, by stream and matrix: an image or form drawn again the same way is copied once
    // (empty: drawn no more).
    private final Map<PdfStream, Map<List<Double>, java.util.Optional<PdfReference>>> copies =
            new java.util.IdentityHashMap<>();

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
    private final Map<PdfStream, Set<List<Double>>> emptied = new java.util.IdentityHashMap<>(); // copies with removals
    /** The marked content something was removed from. */
    final Set<TextExtractor.Mark> hitMarks = new HashSet<>();
    /** What images and forms the page drew are now, by object number: a copy, or empty for no more. */
    final Map<Integer, java.util.Optional<PdfReference>> replaced = new java.util.HashMap<>();

    /** Notes that something was removed from the marked content open now. */
    private void removed() {
        removals++;
        for (int i = marks.size() - 1; i >= 0 && !marks.get(i).hit; i--) { // if one is hit, so are those around it
            marks.get(i).hit = true;
            if (marks.get(i).key != null) {
                hitMarks.add(marks.get(i).key);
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

    Redactor(PdfReader reader, List<double[]> areas, Function<PdfObject, PdfReference> add) {
        this.reader = reader;
        this.areas = areas;
        this.add = add;
        this.extractor = new Extractor(reader);
    }

    static double[] apply(double[] m, double x, double y) {
        return new double[] {x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5]};
    }

    /** The bounding box of a rectangle mapped by {@code m}. */
    static double[] box(double[] m, double x0, double y0, double x1, double y1) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (double[] corner : new double[][] {{x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}}) {
            double[] p = apply(m, corner[0], corner[1]);
            minX = Math.min(minX, p[0]);
            minY = Math.min(minY, p[1]);
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
        }
        return new double[] {minX, minY, maxX, maxY};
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
        return new double[] {m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det,
            (m[1] * m[4] - m[0] * m[5]) / det};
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

    // -- content -------------------------------------------------------------------

    Result run(byte[] data, PdfDictionary resources, double[] ctm) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<String, PdfObject> newXObjects = new LinkedHashMap<>();
        Set<String> keptNames = new HashSet<>();
        Set<String> droppedNames = new HashSet<>();
        Deque<Saved> stack = new ArrayDeque<>();
        TextState ts = new TextState();
        double[] tm = TextExtractor.IDENTITY;
        double[] tlm = TextExtractor.IDENTITY;
        double lineWidth = 1;
        List<Subpath> path = new ArrayList<>();
        byte[] clip = new byte[0];
        int base = marks.size();
        List<Mark> listed = new ArrayList<>(); // marked content with property lists, in this content
        Set<String> keptLists = new HashSet<>(); // property lists still used as they are
        extractor.countBytes(data.length);
        for (Span span : TextExtractor.contentOperations(data)) {
            if (++extractor.operations > TextExtractor.maxOperations) {
                throw new PdfSyntaxException("page content runs more than " + TextExtractor.maxOperations + " operators");
            }
            String op = span.operation().operator();
            List<PdfObject> args = span.operation().operands();
            byte[] raw = java.util.Arrays.copyOfRange(data, span.start(), span.end());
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
                }
                case "Tf" -> {
                    if (args.size() >= 2 && args.get(args.size() - 2) instanceof PdfName name) {
                        ts.font = extractor.font(resources, name.getValue());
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
                    }
                }
                case "Tm" -> {
                    double[] m = TextExtractor.matrix(args);
                    if (m != null) {
                        tlm = m;
                        tm = m;
                    }
                }
                case "T*" -> {
                    tlm = TextExtractor.multiply(TextExtractor.translate(0, -ts.leading), tlm);
                    tm = tlm;
                }
                case "Tj", "'", "\"", "TJ" -> {
                    String prefix = "";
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
                    Object[] shown = show(items, ts, tm, ctm);
                    tm = (double[]) shown[0];
                    if (shown[1] == null) {
                        out.writeBytes(raw);
                    } else {
                        out.writeBytes(ascii(prefix));
                        out.writeBytes((byte[]) shown[1]);
                    }
                    out.write('\n');
                    continue;
                }
                case "Do" -> {
                    if (!args.isEmpty() && args.get(args.size() - 1) instanceof PdfName name) {
                        String kept = xobject(resources, name.getValue(), ctm, newXObjects);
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
        if (newXObjects.isEmpty() && droppedNames.isEmpty() && newLists.isEmpty()) {
            return new Result(content, null);
        }
        // What is drawn no more leaves the resources, so that it leaves the file too (unless
        // something else still uses it).
        PdfDictionary changed = resources != null ? new PdfDictionary(resources.entries()) : new PdfDictionary();
        if (!newXObjects.isEmpty() || !droppedNames.isEmpty()) {
            PdfDictionary xobjects = reader.resolve(changed.get("XObject")) instanceof PdfDictionary x
                    ? new PdfDictionary(x.entries()) : new PdfDictionary();
            for (String name : droppedNames) {
                xobjects.remove(name);
            }
            for (Map.Entry<String, PdfObject> entry : newXObjects.entrySet()) {
                xobjects.put(entry.getKey(), entry.getValue());
            }
            changed.put("XObject", xobjects);
        }
        if (!newLists.isEmpty()) {
            PdfDictionary old = (PdfDictionary) reader.resolve(changed.get("Properties"));
            PdfDictionary lists = new PdfDictionary(old.entries());
            newLists.forEach((name, newName) -> {
                if (!keptLists.contains(name)) {
                    lists.remove(name);
                }
                lists.put(newName, withoutWords((PdfDictionary) reader.resolve(old.get(name))));
            });
            changed.put("Properties", lists);
        }
        return new Result(content, changed);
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
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            for (double[] p : sub.points) {
                minX = Math.min(minX, p[0]);
                minY = Math.min(minY, p[1]);
                maxX = Math.max(maxX, p[0]);
                maxY = Math.max(maxY, p[1]);
            }
            double margin = 0;
            double[] m = sub.ctm;
            if (stroke) {
                margin = lineWidth / 2 * Math.max(Math.max(Math.hypot(m[0], m[1]), Math.hypot(m[2], m[3])), 1e-9);
            }
            if (!hits(new double[] {minX - margin, minY - margin, maxX + margin, maxY + margin}, areas)) {
                kept.addAll(sub.raw);
                continue;
            }
            changed = true;
            removed();
            if (fillOnly && sub.rect != null && Math.abs(m[1]) < 1e-9 && Math.abs(m[2]) < 1e-9 && m[0] != 0
                    && m[3] != 0) {
                for (double[] piece : subtract(new double[] {minX, minY, maxX, maxY})) { // back to the path's space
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

    /** Shows items as TJ does: {text matrix after it, replacement TJ bytes or null}. */
    private Object[] show(List<PdfObject> items, TextState ts, double[] tm, double[] ctm) {
        FontInfo font = ts.font;
        double size = ts.size;
        double scale = ts.scale;
        double[] sizeMatrix = {size * scale, 0, 0, size, 0, ts.rise};
        List<Object> parts = new ArrayList<>(); // byte[] or Double
        boolean changed = false;
        for (PdfObject item : items) {
            if (!(item instanceof PdfString string)) {
                Double adjust = TextExtractor.number(item);
                if (adjust != null) {
                    tm = TextExtractor.multiply(TextExtractor.translate(-adjust / 1000 * size * scale, 0), tm);
                    parts.add(adjust);
                }
                continue;
            }
            byte[] data = string.getValue();
            if (font == null) { // no widths: the run is taken out if its start is near an area
                double width = 0.5 * data.length;
                double[] glyphBox = box(TextExtractor.multiply(TextExtractor.multiply(sizeMatrix, tm), ctm), 0,
                        GLYPH_BOTTOM, width, GLYPH_TOP);
                if (hits(glyphBox, areas)) {
                    changed = true;
                    removed();
                    continue;
                }
                parts.add(data);
                continue;
            }
            int pos = 0;
            ByteArrayOutputStream run = new ByteArrayOutputStream();
            for (long[] pair : font.split(data)) {
                int length = (int) pair[0];
                long code = pair[1];
                double width = font.width(length, code);
                double tx = (width * size + ts.charSpacing + (font.isSpace(length, code) ? ts.wordSpacing : 0.0))
                        * scale;
                double[] glyphBox = box(TextExtractor.multiply(TextExtractor.multiply(sizeMatrix, tm), ctm), 0,
                        GLYPH_BOTTOM, Math.max(width, 0.0), GLYPH_TOP);
                if (hits(glyphBox, areas)) {
                    changed = true;
                    removed();
                    if (run.size() > 0) {
                        parts.add(run.toByteArray());
                        run = new ByteArrayOutputStream();
                    }
                    parts.add(size * scale != 0 ? -tx * 1000 / (size * scale) : 0.0);
                } else {
                    run.write(data, pos, length);
                }
                tm = TextExtractor.multiply(TextExtractor.translate(tx, 0), tm);
                pos += length;
            }
            if (run.size() > 0) {
                parts.add(run.toByteArray());
            }
        }
        if (!changed) {
            return new Object[] {tm, null};
        }
        List<Object> merged = new ArrayList<>();
        for (Object part : parts) {
            Object last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (part instanceof Double d && last instanceof Double l) {
                merged.set(merged.size() - 1, l + d);
            } else if (part instanceof byte[] b && last instanceof byte[] l) {
                byte[] joined = java.util.Arrays.copyOf(l, l.length + b.length);
                System.arraycopy(b, 0, joined, l.length, b.length);
                merged.set(merged.size() - 1, joined);
            } else {
                merged.add(part);
            }
        }
        StringBuilder body = new StringBuilder("[");
        for (int i = 0; i < merged.size(); i++) {
            if (i > 0) {
                body.append(' ');
            }
            Object part = merged.get(i);
            if (part instanceof byte[] b) {
                body.append('<').append(HexFormat.of().withUpperCase().formatHex(b)).append('>');
            } else {
                body.append(num((Double) part));
            }
        }
        body.append("] TJ");
        return new Object[] {tm, ascii(body.toString())};
    }

    // -- XObjects ------------------------------------------------------------------

    /** The name to draw in place of {@code name}: itself, a redacted copy, or null to draw nothing. */
    private String xobject(PdfDictionary resources, String name, double[] ctm, Map<String, PdfObject> created) {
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
            java.util.Optional<PdfReference> copy = key != null ? copies.getOrDefault(stream, Map.of()).get(key) : null;
            if (copy == null) {
                PdfStream blanked = blankImage(stream, ctm);
                copy = blanked != null ? java.util.Optional.of(add.apply(blanked)) : java.util.Optional.empty();
                if (key != null) {
                    copies.computeIfAbsent(stream, s -> new java.util.HashMap<>()).put(key, copy);
                }
            }
            removed();
            if (ref instanceof PdfReference r) {
                replaced.putIfAbsent(r.getNumber(), copy);
            }
            return copy.isPresent() ? newName(xobjects, name, created, copy.get()) : null;
        }
        if (!new PdfName("Form").equals(subtype)) {
            return name;
        }
        double[] matrix = null;
        if (reader.resolve(stream.getDictionary().get("Matrix")) instanceof PdfArray array) {
            List<PdfObject> values = new ArrayList<>();
            for (PdfObject v : array.items()) {
                values.add(reader.resolve(v));
            }
            matrix = TextExtractor.matrix(values);
        }
        double[] formCtm = TextExtractor.multiply(matrix != null ? matrix : TextExtractor.IDENTITY, ctm);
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
        java.util.Optional<PdfReference> copy = copyKey != null
                ? copies.getOrDefault(stream, Map.of()).get(copyKey) : null;
        if (copy == null) {
            int before = removals;
            PdfReference drawn = form(stream, key, own, resources, formCtm);
            copy = java.util.Optional.ofNullable(drawn);
            if (removals > before) {
                removed();
                if (copyKey != null) {
                    emptied.computeIfAbsent(stream, s -> new HashSet<>()).add(copyKey);
                }
            }
            if (ref instanceof PdfReference r) {
                replaced.putIfAbsent(r.getNumber(), copy);
            }
            if (copyKey != null) {
                copies.computeIfAbsent(stream, s -> new java.util.HashMap<>()).put(copyKey, copy);
            }
        } else if (emptied.getOrDefault(stream, Set.of()).contains(copyKey)) {
            removed();
        }
        return copy.isPresent() ? newName(xobjects, name, created, copy.get()) : null;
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
        PdfDictionary d = new PdfDictionary(stream.getDictionary().entries());
        STALE.forEach(d::remove);
        if (result.resources() != null) {
            d.put("Resources", result.resources());
        }
        d.put("Filter", new PdfName("FlateDecode"));
        return add.apply(new PdfStream(Filters.flateEncode(result.content()), d));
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

    private static String newName(PdfDictionary xobjects, String name, Map<String, PdfObject> created, PdfReference ref) {
        for (Map.Entry<String, PdfObject> entry : created.entrySet()) {
            if (entry.getValue() == ref) {
                return entry.getKey();
            }
        }
        int number = 1;
        while ((xobjects != null && xobjects.containsKey(name + "R" + number)) || created.containsKey(name + "R" + number)) {
            number++;
        }
        created.put(name + "R" + number, ref);
        return name + "R" + number;
    }

    /** A copy of an image with the pixels under the areas set to zero; null if it cannot be changed that way. */
    private PdfStream blankImage(PdfStream stream, double[] ctm) {
        PdfDictionary d = stream.getDictionary();
        boolean painted = PdfBoolean.TRUE.equals(reader.resolve(d.get("ImageMask")));
        Jpx.Size jpx = PageImage.jpxSize(reader, stream); // what the PDF says of its bits does not count (7.4.9)
        if (!(reader.resolve(d.get("Width")) instanceof PdfInteger width)
                || !(reader.resolve(d.get("Height")) instanceof PdfInteger height)
                || !((painted ? new PdfInteger(1) : jpx != null ? new PdfInteger(jpx.bits())
                        : reader.resolve(d.get("BitsPerComponent"))) instanceof PdfInteger bits)) {
            return null;
        }
        boolean uncolored = jpx != null && reader.resolve(d.get("ColorSpace")) instanceof PdfNull;
        Integer n = painted ? Integer.valueOf(1) : !uncolored ? components(d.get("ColorSpace"))
                : PageImage.SPACES.containsKey(jpx.components()) ? Integer.valueOf(jpx.components()) : null;
        boolean single = bits.getValue() == 1 && n != null && n == 1;
        if (bits.getValue() != 8 && !single) {
            return null;
        }
        double[] inverse = invert(ctm);
        long w = width.getValue();
        long h = height.getValue();
        if (n == null || inverse == null || w <= 0 || h <= 0 || w > Integer.MAX_VALUE - 7 || h > Integer.MAX_VALUE
                || w * h > Integer.MAX_VALUE / n) {
            return null;
        }
        // Samples of another size than the PDF says would be blanked in the wrong places.
        if (!PageImage.sized(reader, stream, w, h, n, (int) bits.getValue())) {
            return null;
        }
        long size = single ? (w + 7) / 8 * h : w * h * n;
        byte[] samples = extractor.decoded(stream);
        if (samples == null || samples.length < size) {
            return null;
        }
        extractor.countBytes(size); // copies count against the limit on work
        byte[] pixels = java.util.Arrays.copyOf(samples, (int) size);
        byte[] maskPixels = null;
        int mw = 0;
        int mh = 0;
        PdfObject smaskObject = reader.resolve(d.get("SMask"));
        if (smaskObject instanceof PdfStream smask
                && reader.resolve(smask.getDictionary().get("Width")) instanceof PdfInteger maskWidth
                && reader.resolve(smask.getDictionary().get("Height")) instanceof PdfInteger maskHeight
                && reader.resolve(smask.getDictionary().get("BitsPerComponent")) instanceof PdfInteger maskBits
                && maskBits.getValue() == 8 && maskWidth.getValue() > 0 && maskHeight.getValue() > 0
                && (long) maskWidth.getValue() * maskHeight.getValue() <= Integer.MAX_VALUE
                && PageImage.sized(reader, smask, maskWidth.getValue(), maskHeight.getValue(), 1, 8)) {
            byte[] maskData = extractor.decoded(smask);
            if (maskData != null && maskData.length >= maskWidth.getValue() * maskHeight.getValue()) {
                mw = (int) maskWidth.getValue();
                mh = (int) maskHeight.getValue();
                maskPixels = java.util.Arrays.copyOf(maskData, mw * mh);
            }
        }
        // An explicit mask (8.9.6.3) can hold the shapes of what the image shows, such as scanned text.
        byte[] stencilBits = null;
        int sw = 0;
        int sh = 0;
        PdfObject stencilObject = reader.resolve(d.get("Mask"));
        if (stencilObject instanceof PdfStream stencil) {
            byte[] stencilData = extractor.decoded(stencil);
            if (!(reader.resolve(stencil.getDictionary().get("Width")) instanceof PdfInteger stencilWidth)
                    || !(reader.resolve(stencil.getDictionary().get("Height")) instanceof PdfInteger stencilHeight)
                    || stencilData == null || stencilWidth.getValue() <= 0 || stencilHeight.getValue() <= 0
                    || stencilWidth.getValue() > Integer.MAX_VALUE - 7 || stencilHeight.getValue() > Integer.MAX_VALUE
                    || stencilData.length < (stencilWidth.getValue() + 7) / 8 * stencilHeight.getValue()
                    || !PageImage.sized(reader, stencil, stencilWidth.getValue(), stencilHeight.getValue(), 1, 1)) {
                return null;
            }
            sw = (int) stencilWidth.getValue();
            sh = (int) stencilHeight.getValue();
            stencilBits = java.util.Arrays.copyOf(stencilData, (sw + 7) / 8 * sh);
        }
        for (double[] area : areas) {
            double[] unit = box(inverse, area[0], area[1], area[2], area[3]); // the area in the image's unit square
            if (single) {
                blankBits(pixels, (int) w, (int) h, unit);
            } else {
                blank(pixels, (int) w, (int) h, n, unit);
            }
            if (maskPixels != null) {
                blank(maskPixels, mw, mh, 1, unit);
            }
            if (stencilBits != null) {
                blankBits(stencilBits, sw, sh, unit);
            }
        }
        PdfDictionary copy = new PdfDictionary(d.entries());
        STALE.forEach(copy::remove);
        List.of("SMask", "Alternates", "OPI").forEach(copy::remove);
        copy.put("Filter", new PdfName("FlateDecode"));
        if (jpx != null) {
            copy.remove("SMaskInData");
            copy.put("BitsPerComponent", bits);
            if (uncolored) {
                copy.put("ColorSpace", new PdfName(PageImage.SPACES.get(n)));
            }
        }
        if (maskPixels != null) {
            PdfDictionary maskDict = new PdfDictionary(((PdfStream) smaskObject).getDictionary().entries());
            STALE.forEach(maskDict::remove);
            maskDict.put("Filter", new PdfName("FlateDecode"));
            copy.put("SMask", add.apply(new PdfStream(Filters.flateEncode(maskPixels), maskDict)));
        }
        if (stencilBits != null) {
            PdfDictionary stencilDict = new PdfDictionary(((PdfStream) stencilObject).getDictionary().entries());
            STALE.forEach(stencilDict::remove);
            stencilDict.put("Filter", new PdfName("FlateDecode"));
            copy.put("Mask", add.apply(new PdfStream(Filters.flateEncode(stencilBits), stencilDict)));
        }
        return new PdfStream(Filters.flateEncode(pixels), copy);
    }

    private static void blank(byte[] buffer, int width, int height, int step, double[] unit) {
        int c0 = (int) Math.max(0, Math.floor(unit[0] * width));
        int c1 = (int) Math.min(width, Math.ceil(unit[2] * width));
        int r0 = (int) Math.max(0, Math.floor((1 - unit[3]) * height));
        int r1 = (int) Math.min(height, Math.ceil((1 - unit[1]) * height));
        if (c0 >= c1 || r0 >= r1) {
            return;
        }
        for (int row = r0; row < r1; row++) {
            int at = (row * width + c0) * step;
            java.util.Arrays.fill(buffer, at, at + (c1 - c0) * step, (byte) 0);
        }
    }

    /** As blank(), for one bit per pixel. */
    private static void blankBits(byte[] buffer, int width, int height, double[] unit) {
        int c0 = (int) Math.max(0, Math.floor(unit[0] * width));
        int c1 = (int) Math.min(width, Math.ceil(unit[2] * width));
        int r0 = (int) Math.max(0, Math.floor((1 - unit[3]) * height));
        int r1 = (int) Math.min(height, Math.ceil((1 - unit[1]) * height));
        for (int row = r0; row < r1 && c0 < c1; row++) {
            int at = row * ((width + 7) / 8);
            for (int column = c0; column < c1; column++) {
                buffer[at + column / 8] &= (byte) ~(0x80 >> column % 8);
            }
        }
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
