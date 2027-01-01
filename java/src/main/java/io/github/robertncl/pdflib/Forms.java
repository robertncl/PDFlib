package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Interactive forms (ISO 32000-1:2008, 12.7): making fields, reading the field tree, filling
 * fields in and flattening them. Fields are shown by widget annotations (12.5.6.19) with
 * appearance streams (12.5.5), written here, so they look the same in every viewer.
 */
final class Forms {

    private Forms() {
    }

    // Field flags (12.7.3.1, tables 221, 226, 228, 230), as bit values.
    static final int READ_ONLY = 1;
    static final int REQUIRED = 1 << 1;
    static final int MULTILINE = 1 << 12;
    static final int PASSWORD = 1 << 13;
    static final int NO_TOGGLE_TO_OFF = 1 << 14;
    static final int RADIO = 1 << 15;
    static final int PUSHBUTTON = 1 << 16;
    static final int COMBO = 1 << 17;
    static final int EDIT = 1 << 18;
    static final int FILE_SELECT = 1 << 20;
    static final int MULTI_SELECT = 1 << 21;
    static final int COMB = 1 << 24;
    static final int NO_EXPORT = 1 << 2;

    private static final int PRINT = 4; // annotation flags (12.5.3)
    private static final int NOT_SEEN = 2 | 32; // the annotation flags Hidden and NoView (12.5.3)
    private static final double[] SELECTED = {0.6, 0.75, 0.86}; // the background of a chosen item in a list box
    private static final double KAPPA = 0.5522847498;
    static final int MAX_DEPTH = 64;
    static final int MAX_NODES = 100_000;
    // Fields can share what they name: an array of kids, or a parent with a long name. So these count every use.
    private static final int MAX_KIDS = 5 * MAX_NODES;
    static final long MAX_NAME_BYTES = 64 * 1024 * 1024; // of all the full names together, as the file has them
    private static final int MAX_STATES = 10 * MAX_NODES; // of all the buttons of groups together
    private static final long MAX_STREAM_BYTES = 64 * 1024 * 1024; // of all the values that are streams together
    /**
     * The most characters that the fields an editor fills in may draw together: a field draws its text,
     * and a list box all of its options, in each place the field is shown. Those of text in several
     * lines count five times, and so do the characters and the cells of a comb field.
     */
    static final long MAX_FILLED_TEXT = 5_000_000;
    private static final int MAX_COMB = 1000; // cells of a comb field
    static final List<String> INHERITED = List.of("FT", "Ff", "V", "DA", "Q", "Opt", "MaxLen");
    // A number as content streams write them (7.3.3): no exponents, no "Infinity" or "NaN".
    private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)");
    private static final Pattern WHITESPACE = Pattern.compile("[\\x00\\t\\n\\x0c\\r ]+"); // 7.2.2

    /** Resource names for the standard fonts in the form's default resources (DR). */
    private static final Map<String, String> FONT_NAMES = Map.ofEntries(
            Map.entry("Helvetica", "Helv"), Map.entry("Helvetica-Bold", "HeBo"),
            Map.entry("Helvetica-Oblique", "HeOb"), Map.entry("Helvetica-BoldOblique", "HeBO"),
            Map.entry("Times-Roman", "TiRo"), Map.entry("Times-Bold", "TiBo"), Map.entry("Times-Italic", "TiIt"),
            Map.entry("Times-BoldItalic", "TiBI"), Map.entry("Courier", "Cour"), Map.entry("Courier-Bold", "CoBo"),
            Map.entry("Courier-Oblique", "CoOb"), Map.entry("Courier-BoldOblique", "CoBO"),
            Map.entry("Symbol", "Symb"), Map.entry("ZapfDingbats", "ZaDb"));

    // -- reading --------------------------------------------------------------------------------

    record Widget(PdfReference ref, PdfDictionary dictionary) {
    }

    /** A terminal field as the editor needs it: where it lives and what it inherits. */
    static final class Node {
        final String name;
        final PdfReference ref;
        final PdfDictionary dictionary;
        final Map<String, PdfObject> inherited;
        final List<Widget> widgets;

        Node(String name, PdfReference ref, PdfDictionary dictionary, Map<String, PdfObject> inherited,
                List<Widget> widgets) {
            this.name = name;
            this.ref = ref;
            this.dictionary = dictionary;
            this.inherited = inherited;
            this.widgets = widgets;
        }

        String kind() {
            PdfObject ft = inherited.get("FT");
            int flags = flags(inherited.get("Ff"));
            if (new PdfName("Tx").equals(ft)) {
                return "text";
            }
            if (new PdfName("Btn").equals(ft)) {
                return (flags & PUSHBUTTON) != 0 ? "button" : (flags & RADIO) != 0 ? "radio" : "checkbox";
            }
            if (new PdfName("Ch").equals(ft)) {
                return (flags & COMBO) != 0 ? "combo" : "list";
            }
            return new PdfName("Sig").equals(ft) ? "signature" : "";
        }
    }

    static int flags(PdfObject obj) {
        return obj instanceof PdfInteger i ? (int) i.getValue() : 0;
    }

    private record Pending(PdfObject item, String parentName, long parentBytes, Map<String, PdfObject> inherited,
            int depth) {
    }

    /** The terminal fields of the form, in the order of the field tree. */
    static List<Node> fieldNodes(PdfReader reader) {
        return reader.resolve(reader.getCatalog().get("AcroForm")) instanceof PdfDictionary acro
                && reader.resolve(acro.get("Fields")) instanceof PdfArray fields ? treeNodes(reader, fields) : List.of();
    }

    /**
     * The terminal fields of a tree, that of a form or of an FDF file. Loops, depth and size are
     * bounded, so a damaged or hostile tree cannot hang the reader.
     */
    static List<Node> treeNodes(PdfReader reader, PdfArray fields) {
        List<Node> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        Deque<Pending> stack = new ArrayDeque<>();
        for (int i = fields.size() - 1; i >= 0; i--) {
            stack.push(new Pending(fields.get(i), "", 0, Map.of(), 0));
        }
        int count = 0;
        long kidCount = 0;
        long nameBytes = 0;
        while (!stack.isEmpty()) {
            Pending p = stack.pop();
            if (++count > MAX_NODES) {
                break;
            }
            if (p.item() instanceof PdfReference r && !seen.add(r.getNumber())) {
                continue;
            }
            if (!(reader.resolve(p.item()) instanceof PdfDictionary d)) {
                continue;
            }
            PdfString given = reader.resolve(d.get("T")) instanceof PdfString t ? t : null;
            String partial = given != null ? given.toText() : "";
            long size = p.parentBytes() + (given != null ? given.getValue().length : 0);
            nameBytes += size;
            if (nameBytes > MAX_NAME_BYTES) {
                break;
            }
            String name = !p.parentName().isEmpty() && !partial.isEmpty() ? p.parentName() + "." + partial
                    : partial.isEmpty() ? p.parentName() : partial;
            Map<String, PdfObject> mine = new HashMap<>(p.inherited());
            for (String key : INHERITED) {
                if (d.containsKey(key)) {
                    mine.put(key, reader.resolve(d.get(key)));
                }
            }
            List<PdfObject> kidItems = reader.resolve(d.get("Kids")) instanceof PdfArray kids ? kids.items() : List.of();
            kidCount += kidItems.size();
            if (kidCount > MAX_KIDS) {
                break;
            }
            List<PdfObject> resolved = new ArrayList<>();
            boolean hasFieldKids = false;
            for (PdfObject kid : kidItems) {
                PdfObject value = reader.resolve(kid);
                resolved.add(value);
                hasFieldKids |= value instanceof PdfDictionary k && k.containsKey("T");
            }
            if (hasFieldKids) {
                if (p.depth() + 1 < MAX_DEPTH) {
                    for (int i = kidItems.size() - 1; i >= 0; i--) {
                        if (resolved.get(i) instanceof PdfDictionary k && k.containsKey("T")) {
                            stack.push(new Pending(kidItems.get(i), name, size, mine, p.depth() + 1));
                        }
                    }
                }
                continue;
            }
            PdfReference ref = p.item() instanceof PdfReference r ? r : null;
            List<Widget> widgets = new ArrayList<>();
            if (kidItems.isEmpty()) {
                widgets.add(new Widget(ref, d));
            } else {
                for (int i = 0; i < kidItems.size(); i++) {
                    if (resolved.get(i) instanceof PdfDictionary w) {
                        widgets.add(new Widget(kidItems.get(i) instanceof PdfReference r ? r : null, w));
                    }
                }
            }
            out.add(new Node(name, ref, d, mine, widgets));
        }
        return out;
    }

    /** Object number of each annotation listed by a page -> the page index. */
    private static Map<Integer, Integer> widgetPages(PdfReader reader) {
        Map<Integer, Integer> pages = new HashMap<>();
        List<PdfDictionary> all = reader.pageList();
        Set<PdfArray> seen = Collections.newSetFromMap(new IdentityHashMap<>()); // pages can share one: the first counts
        for (int index = 0; index < all.size(); index++) {
            if (reader.resolve(all.get(index).get("Annots")) instanceof PdfArray annots && seen.add(annots)) {
                int n = 0;
                for (PdfObject item : annots) {
                    if (n++ >= MAX_NODES) {
                        break;
                    }
                    if (item instanceof PdfReference r) {
                        pages.putIfAbsent(r.getNumber(), index);
                    }
                }
            }
        }
        return pages;
    }

    /** The numbers of an array: a color, a rectangle or a matrix, so never more than six. */
    static double[] numbers(Function<PdfObject, PdfObject> resolve, PdfObject obj) {
        if (!(resolve.apply(obj) instanceof PdfArray array) || array.size() > 6) {
            return null;
        }
        double[] out = new double[array.size()];
        for (int i = 0; i < out.length; i++) {
            PdfObject value = resolve.apply(array.get(i));
            if (value instanceof PdfInteger n) {
                out[i] = n.getValue();
            } else if (value instanceof PdfReal r) {
                out[i] = r.getValue();
            } else {
                return null;
            }
        }
        return out;
    }

    static double[] rectOf(PdfReader reader, PdfDictionary d) {
        double[] v = numbers(reader::resolve, d.get("Rect"));
        if (v == null || v.length != 4) {
            return null;
        }
        return new double[] {Math.min(v[0], v[2]), Math.min(v[1], v[3]), Math.max(v[0], v[2]), Math.max(v[1], v[3])};
    }

    /** A string or a name as text, or null. */
    static String valueText(PdfObject obj) {
        if (obj instanceof PdfString s) {
            return s.toText();
        }
        return obj instanceof PdfName n ? PdfName.text(n.getValue()) : null;
    }

    /**
     * Reads the values of fields as text: strings, names, and text streams (7.9.3). A string without
     * a byte order mark can be in an {@code encoding} that an FDF file names.
     */
    static final class Values {
        private final PdfReader reader;
        private final String encoding;
        // A stream or an array is read once, however many fields share it.
        private final Map<PdfStream, String> streams = new IdentityHashMap<>();
        private final Map<PdfArray, List<String>> arrays = new IdentityHashMap<>();
        private long left = MAX_STREAM_BYTES;

        Values(PdfReader reader, String encoding) {
            this.reader = reader;
            this.encoding = encoding;
        }

        /** The texts of a value, which can be an array of them. */
        List<String> all(PdfObject obj) {
            if (!(obj instanceof PdfArray array)) {
                String text = text(obj);
                return text == null ? List.of() : List.of(text);
            }
            List<String> found = arrays.get(array);
            if (found == null) {
                found = new ArrayList<>();
                for (PdfObject item : array) {
                    String text = text(reader.resolve(item));
                    if (text != null) {
                        found.add(text);
                    }
                }
                found = List.copyOf(found);
                arrays.put(array, found);
            }
            return found;
        }

        String text(PdfObject obj) {
            if (obj instanceof PdfString s && encoding != null) {
                return decoded(s);
            }
            if (!(obj instanceof PdfStream stream)) {
                return valueText(obj);
            }
            if (!streams.containsKey(stream)) {
                streams.put(stream, text(stream));
            }
            return streams.get(stream);
        }

        private String decoded(PdfString string) {
            byte[] data = string.getValue();
            String name = Xml.lower(encoding).replace('-', '_');
            boolean ascii = true;
            for (byte b : data) {
                ascii &= b >= 0;
            }
            boolean marked = data.length >= 2 && data[0] == (byte) 0xFE && data[1] == (byte) 0xFF
                    || data.length >= 3 && data[0] == (byte) 0xEF && data[1] == (byte) 0xBB && data[2] == (byte) 0xBF;
            if (ascii && !name.equals("utf_16") || marked) {
                return string.toText();
            }
            if (!name.equals("utf_8") && !name.equals("utf_16")) {
                throw new PdfUnsupportedException("values in the encoding " + encoding + " are not supported");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(name.equals("utf_8") ? new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}
                    : new byte[] {(byte) 0xFE, (byte) 0xFF});
            out.writeBytes(data);
            return new PdfString(out.toByteArray()).toText();
        }

        /** The text of a stream, or null if it is damaged or the streams are too long. */
        private String text(PdfStream stream) {
            if (left < 0) {
                return null;
            }
            byte[] data;
            try {
                data = reader.decodeStream(stream);
            } catch (PdfException e) {
                return null;
            }
            left -= data.length;
            return left >= 0 ? new PdfString(data).toText() : null;
        }
    }

    /** The normal appearances of a button's widget, by state, or null. */
    private static PdfDictionary looks(PdfReader reader, Widget widget) {
        return reader.resolve(widget.dictionary().get("AP")) instanceof PdfDictionary ap
                && reader.resolve(ap.get("N")) instanceof PdfDictionary normal ? normal : null;
    }

    static List<String> onStates(PdfReader reader, List<Widget> widgets) {
        return onStates(reader, widgets, Integer.MAX_VALUE);
    }

    /** The names of the states of a button's widgets other than Off, or the first {@code limit} of them. */
    private static List<String> onStates(PdfReader reader, List<Widget> widgets, int limit) {
        Set<String> states = new LinkedHashSet<>();
        Set<PdfDictionary> seen = Collections.newSetFromMap(new IdentityHashMap<>()); // widgets can share theirs
        for (Widget widget : widgets) {
            PdfDictionary looks = looks(reader, widget);
            if (looks != null && seen.add(looks)) {
                for (String state : looks.keySet()) {
                    if (states.size() >= limit) {
                        return new ArrayList<>(states);
                    }
                    if (!state.equals("Off")) {
                        states.add(state);
                    }
                }
            }
        }
        return new ArrayList<>(states);
    }

    /** The names that {@code text} may stand for: itself, or the one whose bytes are not UTF-8 and is shown so. */
    private static List<String> stateNames(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0xFF) {
                return List.of(text);
            }
        }
        String name = PdfName.decode(text.getBytes(StandardCharsets.ISO_8859_1));
        return PdfName.text(name).equals(text) && !name.equals(text) ? List.of(text, name) : List.of(text);
    }

    /** A choice field's options as {export value, shown text}. */
    private static List<String[]> choiceOptions(PdfReader reader, PdfObject opt) {
        List<String[]> out = new ArrayList<>();
        if (!(opt instanceof PdfArray array)) {
            return out;
        }
        int n = 0;
        for (PdfObject entry : array) {
            if (n++ >= MAX_NODES) {
                break;
            }
            PdfObject item = reader.resolve(entry);
            if (item instanceof PdfString s) {
                out.add(new String[] {s.toText(), s.toText()});
            } else if (item instanceof PdfArray pair && pair.size() == 2
                    && reader.resolve(pair.get(0)) instanceof PdfString export
                    && reader.resolve(pair.get(1)) instanceof PdfString shown) {
                out.add(new String[] {export.toText(), shown.toText()});
            }
        }
        return out;
    }

    static List<FormField> read(PdfReader reader) {
        Map<Integer, Integer> pages = widgetPages(reader);
        List<FormField> out = new ArrayList<>();
        // What an array or dictionary holds is read once, however many fields share it.
        Map<PdfObject, List<String>> optionsOf = new IdentityHashMap<>();
        Map<PdfObject, List<String>> statesOf = new IdentityHashMap<>();
        int states = 0;
        Values texts = new Values(reader, null);
        for (Node node : fieldNodes(reader)) {
            String kind = node.kind();
            List<String> values = texts.all(node.inherited.get("V"));
            String value = values.isEmpty() ? null : values.get(0);
            List<String> options = List.of();
            if (kind.equals("checkbox") || kind.equals("radio")) {
                PdfDictionary looks = node.widgets.size() == 1 ? looks(reader, node.widgets.get(0)) : null;
                if (looks != null) {
                    options = statesOf.get(looks);
                    if (options == null) {
                        options = onStates(reader, node.widgets).stream().map(PdfName::text).toList();
                        statesOf.put(looks, options);
                    }
                } else if (states < MAX_STATES) {
                    options = onStates(reader, node.widgets).stream().map(PdfName::text).toList();
                    states += options.size();
                }
            } else if (node.inherited.get("Opt") instanceof PdfArray opt) {
                options = optionsOf.get(opt);
                if (options == null) {
                    options = choiceOptions(reader, opt).stream().map(option -> option[0]).toList();
                    optionsOf.put(opt, options);
                }
            }
            List<FieldWidget> widgets = new ArrayList<>();
            for (Widget w : node.widgets) {
                widgets.add(new FieldWidget(w.ref() == null ? null : pages.get(w.ref().getNumber()),
                        rectOf(reader, w.dictionary())));
            }
            out.add(new FormField(node.name, kind, value, List.copyOf(values), List.copyOf(options),
                    flags(node.inherited.get("Ff")), List.copyOf(widgets), node.dictionary));
        }
        return out;
    }

    // -- appearances ----------------------------------------------------------------------------

    /** The operator that sets a gray, RGB or CMYK color (8.6.8). */
    static byte[] colorOp(double[] color, boolean stroke) {
        StringBuilder out = new StringBuilder();
        for (double v : color) {
            out.append(PdfReal.format(v)).append(' ');
        }
        out.append(switch (color.length) {
            case 1 -> stroke ? "G" : "g";
            case 3 -> stroke ? "RG" : "rg";
            default -> stroke ? "K" : "k";
        });
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static double[] rgb(Color color) {
        return color == null ? null : new double[] {color.red(), color.green(), color.blue()};
    }

    /** How a field is drawn: its widget's size, border and background, and the text style. */
    static final class Look {
        final double width;
        final double height;
        final Font font;
        final String fontName;
        final double size; // 0 means: fit the field
        final double[] color;
        final int align;
        final double[] border;
        final double borderWidth;
        final double[] background;

        Look(double width, double height, Font font, String fontName, double size, double[] color, int align,
                double[] border, double borderWidth, double[] background) {
            this.width = width;
            this.height = height;
            this.font = font;
            this.fontName = fontName;
            this.size = size;
            this.color = color;
            this.align = align;
            this.border = border;
            this.borderWidth = borderWidth;
            this.background = background;
        }

        double inset() {
            return border != null ? borderWidth : 0.0;
        }

        void frame(ContentBuilder c, boolean round) {
            double w = width;
            double h = height;
            double bw = borderWidth;
            if (background != null) {
                c.raw(colorOp(background, false));
                if (round) {
                    circle(c, w / 2, h / 2, Math.min(w, h) / 2);
                } else {
                    c.rectangle(0, 0, w, h);
                }
                c.fill();
            }
            if (border != null && bw > 0) {
                c.setLineWidth(bw);
                c.raw(colorOp(border, true));
                if (round) {
                    circle(c, w / 2, h / 2, (Math.min(w, h) - bw) / 2);
                } else {
                    c.rectangle(bw / 2, bw / 2, w - bw, h - bw);
                }
                c.stroke();
            }
        }
    }

    private static void circle(ContentBuilder c, double cx, double cy, double r) {
        double k = r * KAPPA;
        c.moveTo(cx + r, cy);
        c.curveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r);
        c.curveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy);
        c.curveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r);
        c.curveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy);
        c.closePath();
    }

    /**
     * The font size for a single line of text that fits the field: as tall as the field allows, at
     * most 12 points, and narrow enough for the text.
     */
    private static double autoSize(Look look, TextLine line) {
        Font font = look.font;
        double pad = look.inset() + 2;
        double size = (look.height - 2 * pad) * 1000 / (font.getAscent() - font.getDescent());
        size = Math.min(size, 12.0);
        if (line.width > 0) {
            size = Math.min(size, (look.width - 2 * pad) * 1000 / line.width);
        }
        return Math.max(size, 1.0);
    }

    /** The size of a text field's text; {@code line} is it all, if it is on one line. */
    private static double textSize(Look look, TextLine line) {
        return look.size != 0 ? look.size : line == null ? 12.0 : autoSize(look, line);
    }

    /** The lines a text field of several lines shows. */
    private static List<TextLine> textLines(Look look, String text) {
        return look.font.wrapLines(text, textSize(look, null), Math.max(look.width - 2 * (look.inset() + 2), 1.0));
    }

    private static final byte[] TX = "/Tx BMC".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CLIP = "W n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] EMC = "EMC".getBytes(StandardCharsets.US_ASCII);

    /** The number of cells of an existing text field (Table 228, Comb), or 0. */
    static int comb(int flags, PdfObject maxLength) {
        return (flags & COMB) != 0 && (flags & (MULTILINE | PASSWORD | FILE_SELECT)) == 0
                && maxLength instanceof PdfInteger length && length.getValue() > 0 && length.getValue() <= MAX_COMB
                ? (int) length.getValue() : 0;
    }

    /** What is in each cell of a comb field, from left to right: a character, with the marks on it. */
    static List<String> cells(String text) {
        int[] chars = text.codePoints().toArray();
        List<int[]> runs = new ArrayList<>(); // start, end, level
        for (int i = 0; i < chars.length; i++) {
            if (!runs.isEmpty() && UnicodeText.isMarks(Character.toString(chars[i]))) {
                runs.get(runs.size() - 1)[1]++;
            } else {
                runs.add(new int[] {i, i + 1, 0});
            }
        }
        if (UnicodeText.isRtl(text)) {
            UnicodeText.Levels found = UnicodeText.levels(chars, -1);
            int[] levels = UnicodeText.lineLevels(chars, found.levels(), found.base());
            runs.forEach(run -> run[2] = levels[run[0]]);
            UnicodeText.reorder(runs);
        }
        List<String> cells = new ArrayList<>();
        for (int[] run : runs) {
            cells.add(run[1] == run[0] + 1 && (run[2] & 1) != 0
                    ? Character.toString(UnicodeText.mirror(chars[run[0]]))
                    : new String(chars, run[0], run[1] - run[0]));
        }
        return cells;
    }

    /** Draws the text of a comb field, each character in the middle of its cell. */
    private static void showCells(Look look, String text, int comb, ContentBuilder c) {
        Font font = look.font;
        List<TextLine> lines = cells(text).stream().limit(comb).map(font::line).toList();
        double cell = look.width / comb;
        double size = look.size;
        if (size == 0) {
            size = (look.height - 2 * (look.inset() + 2)) * 1000 / (font.getAscent() - font.getDescent());
            size = Math.min(size, 12.0);
            double widest = lines.stream().mapToDouble(line -> line.width).max().orElse(0);
            if (widest > 0) {
                size = Math.min(size, cell * 1000 / widest);
            }
            size = Math.max(size, 1.0);
        }
        int empty = comb - lines.size();
        int first = look.align == 0 ? 0 : look.align == 1 ? empty / 2 : empty;
        double baseline = (look.height - (font.getAscent() - font.getDescent()) * size / 1000) / 2
                - font.getDescent() * size / 1000;
        c.beginText().setFont(look.fontName, size).raw(colorOp(look.color, false));
        for (int i = 0; i < lines.size(); i++) {
            TextLine line = lines.get(i);
            c.setTextMatrix(1, 0, 0, 1, (first + i) * cell + (cell - line.width * size / 1000) / 2, baseline);
            line.show(c, size);
        }
        c.endText();
    }

    static byte[] textAppearance(Look look, String text, boolean multiline) {
        return textAppearance(look, text, multiline, 0);
    }

    /**
     * Variable text in a field (12.7.3.3): the frame, then the text clipped to the field inside a
     * marked-content sequence tagged Tx. {@code comb} is the number of cells that the text is laid
     * out in, one character in each, or 0.
     */
    static byte[] textAppearance(Look look, String text, boolean multiline, int comb) {
        ContentBuilder c = new ContentBuilder();
        look.frame(c, false);
        if (comb > 1 && look.border != null && look.borderWidth > 0) {
            for (int i = 1; i < comb; i++) {
                double x = i * look.width / comb;
                c.moveTo(x, 0).lineTo(x, look.height);
            }
            c.stroke();
        }
        c.raw(TX);
        double inset = look.inset();
        double pad = inset + 2;
        Font font = look.font;
        c.saveState().rectangle(inset, inset, look.width - 2 * inset, look.height - 2 * inset).raw(CLIP);
        if (!text.isEmpty() && comb > 0) {
            showCells(look, text, comb, c);
        } else if (!text.isEmpty()) {
            double size;
            List<TextLine> lines;
            double baseline;
            if (multiline) {
                size = textSize(look, null);
                lines = textLines(look, text);
                baseline = look.height - pad - font.getAscent() * size / 1000;
            } else {
                TextLine line = font.line(text);
                size = textSize(look, line);
                lines = List.of(line);
                baseline = (look.height - (font.getAscent() - font.getDescent()) * size / 1000) / 2
                        - font.getDescent() * size / 1000;
            }
            c.beginText().setFont(look.fontName, size).raw(colorOp(look.color, false));
            for (TextLine line : lines) {
                double x = aligned(look, line, size);
                c.setTextMatrix(1, 0, 0, 1, x, baseline);
                line.show(c, size);
                baseline -= size * 1.2;
            }
            c.endText();
        }
        c.restoreState().raw(EMC);
        return c.getData();
    }

    private static double aligned(Look look, TextLine line, double size) {
        double pad = look.inset() + 2;
        if (look.align == 0) {
            return pad;
        }
        double width = line.width * size / 1000;
        return look.align == 1 ? (look.width - width) / 2 : look.width - pad - width;
    }

    /** A list box: one option a line, the chosen one (-1 for none) on a colored band. */
    static byte[] listAppearance(Look look, List<String> shown, List<Integer> selected) {
        ContentBuilder c = new ContentBuilder();
        look.frame(c, false);
        c.raw(TX);
        double inset = look.inset();
        Font font = look.font;
        double size = look.size != 0 ? look.size : 12.0;
        double leading = size * 1.2;
        c.saveState().rectangle(inset, inset, look.width - 2 * inset, look.height - 2 * inset).raw(CLIP);
        double top = look.height - inset - 1;
        for (int i : selected) {
            c.setFillRgb(SELECTED[0], SELECTED[1], SELECTED[2])
                    .rectangle(inset, top - (i + 1) * leading, look.width - 2 * inset, leading).fill();
        }
        if (!shown.isEmpty()) {
            c.beginText().setFont(look.fontName, size).raw(colorOp(look.color, false));
            for (int i = 0; i < shown.size(); i++) {
                TextLine line = font.line(shown.get(i));
                double baseline = top - i * leading - (leading - (font.getAscent() - font.getDescent()) * size / 1000) / 2
                        - font.getAscent() * size / 1000;
                c.setTextMatrix(1, 0, 0, 1, aligned(look, line, size), baseline);
                line.show(c, size);
            }
            c.endText();
        }
        c.restoreState().raw(EMC);
        return c.getData();
    }

    private static PdfArray indexArray(List<Integer> indexes) {
        PdfArray out = new PdfArray();
        for (int index : indexes) {
            out.add(new PdfInteger(index));
        }
        return out;
    }

    static byte[] checkAppearance(Look look, boolean on) {
        ContentBuilder c = new ContentBuilder();
        look.frame(c, false);
        if (on) {
            double w = look.width;
            double h = look.height;
            c.setLineWidth(Math.min(w, h) * 0.1).raw(colorOp(look.color, true))
                    .raw("1 J 1 j".getBytes(StandardCharsets.US_ASCII));
            c.moveTo(w * 0.2, h * 0.52).lineTo(w * 0.42, h * 0.28).lineTo(w * 0.8, h * 0.75).stroke();
        }
        return c.getData();
    }

    static byte[] radioAppearance(Look look, boolean on) {
        ContentBuilder c = new ContentBuilder();
        look.frame(c, true);
        if (on) {
            c.raw(colorOp(look.color, false));
            circle(c, look.width / 2, look.height / 2, Math.min(look.width, look.height) * 0.25);
            c.fill();
        }
        return c.getData();
    }

    static PdfStream form(byte[] data, double width, double height, PdfDictionary resources, double[] matrix) {
        PdfDictionary d = new PdfDictionary().put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"))
                .put("BBox", PdfArray.of(0, 0, width, height));
        if (matrix != null) {
            d.put("Matrix", Annotation.array(matrix));
        }
        if (resources != null) {
            d.put("Resources", resources);
        }
        return new PdfStream(data, d);
    }

    // -- new fields -----------------------------------------------------------------------------

    /** What field writing needs from a writer: add an object, or reserve a number and set it later. */
    interface Objects {
        PdfReference add(PdfObject obj);

        PdfReference reserve();

        void set(PdfReference ref, PdfObject obj);

        /** Those of a new file. */
        static Objects of(PdfWriter writer) {
            return new Objects() {
                @Override
                public PdfReference add(PdfObject obj) {
                    return writer.add(obj);
                }

                @Override
                public PdfReference reserve() {
                    return writer.reserve();
                }

                @Override
                public void set(PdfReference ref, PdfObject obj) {
                    writer.set(ref, obj);
                }
            };
        }
    }

    /** The fonts of the form's default resources (DR): resource name and font object, by font name. */
    static final class FieldFonts {
        private final Function<PdfObject, PdfReference> add;
        private final Set<String> taken;
        private final Map<Font, PdfReference> embedded; // the embedded fonts' references
        final Map<Font, Object[]> used = new LinkedHashMap<>(); // font -> {resource name, reference}

        FieldFonts(Function<PdfObject, PdfReference> add, Map<Font, PdfReference> embedded, Set<String> taken) {
            this.add = add;
            this.embedded = embedded;
            this.taken = new HashSet<>(taken);
        }

        /** Says that other fonts of the form have these names. */
        void reserve(Set<String> names) {
            taken.addAll(names);
        }

        Object[] use(Font font) {
            Object[] entry = used.get(font);
            if (entry == null) {
                String base = font instanceof TrueTypeFont ? "Emb" : FONT_NAMES.get(font.getName());
                String name = base;
                int number = 1;
                while (taken.contains(name)) {
                    number++;
                    name = base + number;
                }
                if (font instanceof StandardFont standard) {
                    entry = new Object[] {name, add.apply(standard.toDictionary())};
                } else {
                    taken.add(name);
                    entry = new Object[] {name, embedded.get(font)};
                }
                used.put(font, entry);
            }
            return entry;
        }
    }

    static void checkName(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("a field needs a name");
        }
        if (name.contains(".")) {
            throw new IllegalArgumentException(
                    "a field name cannot contain '.', which separates the parts of a full name");
        }
    }

    /**
     * Notes in {@code owner} what an embedded font draws in a field: {@code texts}, and if a person
     * may type in it ({@code typed}) the characters of Basic Latin and Latin-1 the font has.
     * {@code lines} are those the first text is broken into, or null.
     */
    static void recordText(PageOwner owner, Font font, List<String> texts, boolean typed, List<TextLine> lines) {
        if (!(font instanceof TrueTypeFont)) {
            return;
        }
        for (int i = 0; i < texts.size(); i++) {
            owner.fontResource(font, texts.get(i), i == 0 ? lines : null);
        }
        for (int c = 0x20; typed && c < 0x100; c++) {
            String text = String.valueOf((char) c);
            if ((c < 0x7F || c >= 0xA0) && font.canEncode(text)) {
                owner.fontResource(font, text);
            }
        }
    }

    /** A field made on a page. Subclasses write its widget dictionaries and appearances. */
    abstract static class NewField {
        private static final java.util.concurrent.atomic.AtomicLong MADE = new java.util.concurrent.atomic.AtomicLong();

        final long order = MADE.getAndIncrement(); // when it was made, among the others
        FieldScripts scripts;
        Action action; // of a push button
        Action.Context context; // the pages and layers that the action names, while the field is written
        PdfReference ref; // where it was written last
        final String name;
        final Font font;
        final String tooltip;
        final double size;
        final double[] color;
        final double[] border;
        final double[] background;
        int flags;
        Layer layer; // the layer open when the field was added
        PdfReference oc; // its group, while the field is written
        final List<Structure.Place> places = new ArrayList<>(); // its widgets' in the structure tree, if tagged
        int nextKey = -1; // the parent tree key of the widget written next, while the field is; -1 for none

        NewField(String name, Font font, double size, FieldOptions o) {
            checkName(name);
            this.name = name;
            this.font = font;
            this.tooltip = o.tooltip;
            Annotation.finite(size);
            if (size < 0) {
                throw new IllegalArgumentException("font size cannot be negative (0 fits the text to the field)");
            }
            this.size = size;
            if (o.color == null) {
                throw new IllegalArgumentException("color is three numbers from 0 to 1");
            }
            this.color = rgb(o.color);
            this.border = rgb(o.border);
            this.background = rgb(o.background);
            this.flags = (o.readOnly ? READ_ONLY : 0) | (o.required ? REQUIRED : 0);
        }

        Look look(double width, double height, String fontName, int align) {
            return new Look(width, height, font != null ? font : StandardFont.of("Helvetica"), fontName, size, color,
                    align, border, 1.0, background);
        }

        void widgetEntries(PdfDictionary d, double[] rect, PdfReference page) {
            d.put("Rect", Annotation.array(rect)).put("F", PRINT).put("P", page);
            PdfDictionary mk = new PdfDictionary();
            if (border != null) {
                mk.put("BC", Annotation.array(border));
            }
            if (background != null) {
                mk.put("BG", Annotation.array(background));
            }
            if (!caption().isEmpty()) {
                mk.put("CA", PdfString.text(caption()));
            }
            if (mk.size() > 0) {
                d.put("MK", mk);
            }
            if (border != null) {
                d.put("BS", new PdfDictionary().put("W", 1).put("S", new PdfName("S")));
            }
            if (oc != null) {
                d.put("OC", oc);
            }
            if (nextKey >= 0) {
                d.put("StructParent", nextKey++);
            }
            if (scripts != null) {
                d.put("AA", scripts.dictionary());
            }
            if (action != null) {
                d.put("A", action.dictionary(context));
            }
        }

        int widgetCount() {
            return 1;
        }

        /** The text on a push button. */
        String caption() {
            return "";
        }

        /** What the field shows in its font. */
        List<String> texts() {
            return List.of();
        }

        /** The lines the first of the texts is broken into, or null if it is not. */
        List<TextLine> lines() {
            return null;
        }

        /** Whether a person may type in the field. */
        boolean typed() {
            return false;
        }

        /** {@code d} with the field's name and its description (TU). */
        PdfDictionary named(PdfDictionary d) {
            d.put("T", PdfString.text(name));
            if (tooltip != null) {
                d.put("TU", PdfString.text(tooltip));
            }
            return d;
        }

        PdfString da(String fontName) {
            String da = "/" + fontName + " " + PdfReal.format(size) + " Tf " + PdfReal.format(color[0]) + " "
                    + PdfReal.format(color[1]) + " " + PdfReal.format(color[2]) + " rg";
            return new PdfString(da.getBytes(StandardCharsets.ISO_8859_1));
        }

        PdfDictionary widget(String ft) {
            PdfDictionary d = named(new PdfDictionary().put("Type", new PdfName("Annot"))
                    .put("Subtype", new PdfName("Widget")).put("FT", new PdfName(ft)));
            if (flags != 0) {
                d.put("Ff", flags);
            }
            return d;
        }

        /** Writes the field; returns its reference, then its widgets'. */
        abstract List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts);
    }

    static final class TextField extends NewField {
        private final double[] rect;
        private final String value;
        private final int align;
        private final int maxLength;

        TextField(String name, double[] rect, String value, FieldOptions o) {
            super(name, o.font, o.size, o);
            if (o.maxLength < 0) {
                throw new IllegalArgumentException("max length is a whole number of at least 1 (0 for no limit)");
            }
            value = value == null ? "" : value;
            if (o.maxLength > 0 && codePoints(value) > o.maxLength) {
                throw new IllegalArgumentException("the value is longer than max length (" + o.maxLength + ")");
            }
            if (o.comb && (o.maxLength == 0 || o.maxLength > MAX_COMB || o.multiline || o.password)) {
                throw new IllegalArgumentException("a comb field needs a max length of at most " + MAX_COMB
                        + ", and cannot be multiline or a password");
            }
            // Fails now for characters the font cannot show; only a multiline field takes line breaks.
            font.encode(o.multiline ? value.replace("\n", "") : value);
            this.rect = rect;
            this.value = value;
            this.align = java.util.Objects.requireNonNull(o.align, "align").ordinal();
            this.maxLength = o.maxLength;
            this.flags |= (o.multiline ? MULTILINE : 0) | (o.password ? PASSWORD : 0) | (o.comb ? COMB : 0);
            this.scripts = o.scripts;
        }

        @Override
        List<String> texts() {
            if ((flags & COMB) != 0) {
                List<String> texts = cells(value);
                texts.add(" ");
                return texts;
            }
            return List.of((flags & PASSWORD) != 0 ? "*" : value, " ");
        }

        @Override
        List<TextLine> lines() {
            return (flags & MULTILINE) == 0 || (flags & PASSWORD) != 0 ? null
                    : textLines(look(rect[2] - rect[0], rect[3] - rect[1], "", align), value);
        }

        @Override
        boolean typed() {
            return (flags & READ_ONLY) == 0;
        }

        @Override
        List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts) {
            Object[] font = fonts.use(this.font);
            String fontName = (String) font[0];
            Look look = look(rect[2] - rect[0], rect[3] - rect[1], fontName, align);
            String shown = (flags & PASSWORD) != 0 ? "*".repeat(codePoints(value)) : value;
            byte[] data = textAppearance(look, shown, (flags & MULTILINE) != 0, (flags & COMB) != 0 ? maxLength : 0);
            PdfReference normal = objects.add(form(data, look.width, look.height,
                    new PdfDictionary().put("Font", new PdfDictionary().put(fontName, font[1])), null));
            PdfDictionary d = widget("Tx");
            if (!value.isEmpty()) {
                d.put("V", PdfString.text(value));
            }
            d.put("DA", da(fontName));
            if (align != 0) {
                d.put("Q", align);
            }
            if (maxLength > 0) {
                d.put("MaxLen", maxLength);
            }
            widgetEntries(d, rect, page);
            d.put("AP", new PdfDictionary().put("N", normal));
            PdfReference ref = objects.add(d);
            return List.of(ref, ref);
        }
    }

    static final class PushButton extends NewField {
        private final double[] rect;
        private final String caption;

        PushButton(String name, double[] rect, String caption, Action action, FieldOptions o) {
            super(name, o.font, o.size, o);
            this.rect = rect;
            this.caption = caption == null ? "" : caption;
            font.encode(this.caption);
            this.action = action;
            this.flags = flags & ~REQUIRED | PUSHBUTTON;
            noScripts(o);
        }

        @Override
        String caption() {
            return caption;
        }

        @Override
        List<String> texts() {
            return List.of(caption);
        }

        @Override
        List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts) {
            Object[] font = fonts.use(this.font);
            String fontName = (String) font[0];
            Look look = look(rect[2] - rect[0], rect[3] - rect[1], fontName, 1);
            PdfReference normal = objects.add(form(textAppearance(look, caption, false), look.width, look.height,
                    new PdfDictionary().put("Font", new PdfDictionary().put(fontName, font[1])), null));
            PdfDictionary d = widget("Btn").put("DA", da(fontName));
            widgetEntries(d, rect, page);
            d.put("AP", new PdfDictionary().put("N", normal));
            PdfReference ref = objects.add(d);
            return List.of(ref, ref);
        }
    }

    /** Scripts of other fields would never run, or not as meant. */
    private static void noScripts(FieldOptions o) {
        if (o.scripts != null) {
            throw new IllegalArgumentException("scripts are for text fields and combo boxes");
        }
    }

    static final class Checkbox extends NewField {
        private final double[] rect;
        private final boolean checked;

        Checkbox(String name, double x, double y, double size, boolean checked, FieldOptions o) {
            super(name, null, 0, o);
            noScripts(o);
            this.rect = Annotation.box(x, y, size, size);
            this.checked = checked;
        }

        @Override
        List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts) {
            Look look = look(rect[2] - rect[0], rect[3] - rect[1], "", 0);
            PdfReference on = objects.add(form(checkAppearance(look, true), look.width, look.height, null, null));
            PdfReference off = objects.add(form(checkAppearance(look, false), look.width, look.height, null, null));
            PdfName state = new PdfName(checked ? "Yes" : "Off");
            PdfDictionary d = widget("Btn");
            d.put("V", state);
            widgetEntries(d, rect, page);
            d.put("AS", state);
            d.put("AP", new PdfDictionary().put("N", new PdfDictionary().put("Yes", on).put("Off", off)));
            PdfReference ref = objects.add(d);
            return List.of(ref, ref);
        }
    }

    static final class RadioGroup extends NewField {
        private final List<String> values = new ArrayList<>();
        private final List<double[]> rects = new ArrayList<>();
        private final String selected;

        @Override
        int widgetCount() {
            return values.size();
        }

        RadioGroup(String name, List<RadioButton> buttons, String selected, double size, FieldOptions o) {
            super(name, null, 0, o);
            noScripts(o);
            if (buttons == null || buttons.isEmpty()) {
                throw new IllegalArgumentException("a radio group needs at least one button");
            }
            for (RadioButton button : buttons) {
                String value = button.value();
                if (value == null || value.isEmpty() || value.equals("Off")) {
                    throw new IllegalArgumentException("each radio button needs a value, which cannot be 'Off'");
                }
                if (values.contains(value)) {
                    throw new IllegalArgumentException("two radio buttons have the value '" + value + "'");
                }
                values.add(value);
                rects.add(Annotation.box(button.x(), button.y(), size, size));
            }
            if (selected != null && !values.contains(selected)) {
                throw new IllegalArgumentException("'" + selected + "' is not the value of one of the buttons");
            }
            this.selected = selected;
            this.flags |= RADIO | NO_TOGGLE_TO_OFF;
        }

        @Override
        List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts) {
            PdfReference parent = objects.reserve();
            PdfArray kids = new PdfArray();
            List<PdfReference> out = new ArrayList<>();
            out.add(parent);
            for (int i = 0; i < values.size(); i++) {
                String value = values.get(i);
                double[] rect = rects.get(i);
                Look look = look(rect[2] - rect[0], rect[3] - rect[1], "", 0);
                PdfReference on = objects.add(form(radioAppearance(look, true), look.width, look.height, null, null));
                PdfReference off = objects.add(form(radioAppearance(look, false), look.width, look.height, null, null));
                PdfDictionary d = new PdfDictionary().put("Type", new PdfName("Annot"))
                        .put("Subtype", new PdfName("Widget")).put("Parent", parent);
                widgetEntries(d, rect, page);
                d.put("AS", new PdfName(value.equals(selected) ? value : "Off"));
                d.put("AP", new PdfDictionary().put("N", new PdfDictionary().put(value, on).put("Off", off)));
                PdfReference kid = objects.add(d);
                kids.add(kid);
                out.add(kid);
            }
            objects.set(parent, named(new PdfDictionary().put("FT", new PdfName("Btn")))
                    .put("Ff", flags).put("V", new PdfName(selected != null ? selected : "Off")).put("Kids", kids));
            return out;
        }
    }

    static final class Choice extends NewField {
        private final double[] rect;
        private final List<String> options;
        private final List<String> values; // the chosen options, or what a combo box shows
        private final List<Integer> indexes; // a list box's chosen options, in ascending order
        private final boolean combo;

        Choice(String name, double[] rect, List<String> options, String value, boolean combo, FieldOptions o) {
            super(name, o.font, o.size, o);
            if (options == null || options.isEmpty()) {
                throw new IllegalArgumentException("a choice field needs at least one option");
            }
            if (new HashSet<>(options).size() != options.size()) {
                throw new IllegalArgumentException("the options must differ");
            }
            for (String option : options) {
                font.encode(option);
            }
            Map<String, Integer> index = new HashMap<>();
            options.forEach(option -> index.put(option, index.size()));
            List<String> given = value != null ? List.of(value) : List.of();
            if (!combo && !o.chosen.isEmpty()) {
                if (value != null) {
                    throw new IllegalArgumentException("give the chosen option or the chosen options, not both");
                }
                given = o.chosen;
            }
            TreeMap<Integer, String> byIndex = new TreeMap<>();
            for (String v : given) {
                if (!index.containsKey(v) && !(combo && o.editable)) {
                    throw new IllegalArgumentException("'" + v + "' is not one of the options");
                }
                font.encode(v);
                byIndex.put(index.getOrDefault(v, -1), v);
            }
            if (byIndex.size() > 1 && !o.multiple) {
                throw new IllegalArgumentException("a list box takes one option, unless it is made with multiple(true)");
            }
            this.rect = rect;
            this.options = List.copyOf(options);
            this.values = List.copyOf(byIndex.values());
            this.indexes = combo ? List.of() : List.copyOf(byIndex.keySet());
            this.combo = combo;
            if (!combo) {
                noScripts(o);
            }
            this.scripts = o.scripts;
            this.flags |= (combo ? COMBO : 0) | (combo && o.editable ? EDIT : 0)
                    | (!combo && o.multiple ? MULTI_SELECT : 0);
        }

        @Override
        List<String> texts() {
            List<String> texts = new ArrayList<>(options);
            texts.addAll(values.isEmpty() ? List.of("") : values);
            return texts;
        }

        @Override
        boolean typed() {
            return (flags & EDIT) != 0 && (flags & READ_ONLY) == 0;
        }

        @Override
        List<PdfReference> write(Objects objects, PdfReference page, FieldFonts fonts) {
            Object[] font = fonts.use(this.font);
            String fontName = (String) font[0];
            Look look = look(rect[2] - rect[0], rect[3] - rect[1], fontName, 0);
            byte[] data = combo ? textAppearance(look, values.isEmpty() ? "" : values.get(0), false)
                    : listAppearance(look, options, indexes);
            PdfReference normal = objects.add(form(data, look.width, look.height,
                    new PdfDictionary().put("Font", new PdfDictionary().put(fontName, font[1])), null));
            PdfDictionary d = widget("Ch");
            if (!values.isEmpty()) {
                d.put("V", Forms.values(values));
            }
            d.put("DA", da(fontName));
            PdfArray opt = new PdfArray();
            for (String option : options) {
                opt.add(PdfString.text(option));
            }
            d.put("Opt", opt);
            if (!indexes.isEmpty()) {
                d.put("I", indexArray(indexes));
            }
            widgetEntries(d, rect, page);
            d.put("AP", new PdfDictionary().put("N", normal));
            PdfReference ref = objects.add(d);
            return List.of(ref, ref);
        }
    }

    /**
     * Writes a page's new fields: adds the fields' references to {@code fieldRefs} (for the form's
     * Fields) and the widgets' to {@code widgetRefs} (for the page's Annots).
     */
    static void writeFields(Objects objects, List<NewField> fields, PdfReference page, FieldFonts fonts,
            Map<Layer, PdfReference> layers, List<PdfReference> fieldRefs, List<PdfReference> widgetRefs) {
        writeFields(objects, fields, page, fonts, layers, fieldRefs, widgetRefs, new Structure.AnnotationKeys(0), null);
    }

    /**
     * As above; {@code keys} notes the widgets in the structure tree, and {@code context} gives what the
     * actions of push buttons name.
     */
    static void writeFields(Objects objects, List<NewField> fields, PdfReference page, FieldFonts fonts,
            Map<Layer, PdfReference> layers, List<PdfReference> fieldRefs, List<PdfReference> widgetRefs,
            Structure.AnnotationKeys keys, Action.Context context) {
        for (NewField field : fields) {
            int first = keys.next;
            field.nextKey = field.places.isEmpty() ? -1 : first;
            keys.next += field.places.size();
            field.oc = field.layer == null ? null : layers.get(field.layer);
            field.context = context;
            List<PdfReference> refs = field.write(objects, page, fonts);
            field.ref = refs.get(0);
            fieldRefs.add(refs.get(0));
            widgetRefs.addAll(refs.subList(1, refs.size()));
            for (int i = 0; i < field.places.size(); i++) {
                keys.written.put(field.places.get(i), new Structure.AnnotationKeys.Written(first + i, refs.get(i + 1)));
            }
        }
    }

    /**
     * The interactive form dictionary (12.7.2): an existing one with the new fields and fonts added, or a new one.
     * Those of the fields {@code made} that are calculated are so in the order that they were made in (CO).
     */
    static PdfDictionary formDictionary(List<PdfReference> fields, FieldFonts fonts, PdfDictionary existing,
            Function<PdfObject, PdfObject> resolve, List<NewField> made) {
        PdfDictionary d = existing != null ? new PdfDictionary(existing.entries()) : new PdfDictionary();
        PdfArray all = new PdfArray();
        if (resolve.apply(d.get("Fields")) instanceof PdfArray old) {
            old.forEach(all::add);
        }
        fields.forEach(all::add);
        d.put("Fields", all);
        List<NewField> calculated = made.stream().filter(f -> f.scripts != null && f.scripts.calculate() != null)
                .sorted(java.util.Comparator.comparingLong(f -> f.order)).toList();
        if (!calculated.isEmpty()) {
            PdfArray order = new PdfArray();
            if (resolve.apply(d.get("CO")) instanceof PdfArray old) {
                old.forEach(order::add);
            }
            calculated.forEach(f -> order.add(f.ref));
            d.put("CO", order);
        }
        if (!fonts.used.isEmpty()) {
            PdfDictionary dr = resolve.apply(d.get("DR")) instanceof PdfDictionary r
                    ? new PdfDictionary(r.entries()) : new PdfDictionary();
            PdfDictionary fontDict = resolve.apply(dr.get("Font")) instanceof PdfDictionary f
                    ? new PdfDictionary(f.entries()) : new PdfDictionary();
            for (Object[] entry : fonts.used.values()) {
                fontDict.put((String) entry[0], entry[1]);
            }
            dr.put("Font", fontDict);
            d.put("DR", dr);
        }
        return d;
    }

    // -- filling and flattening -------------------------------------------------------------------

    record Da(String fontName, double size, double[] color) {
    }

    /**
     * The font resource name, size and color of a default appearance string (12.7.3.3), such as
     * {@code /Helv 0 Tf 0 g}. Unreadable parts get defaults.
     */
    static Da parseDa(PdfObject da) {
        String fontName = null;
        double size = 0;
        double[] color = {0.0};
        if (!(da instanceof PdfString s)) {
            return new Da(null, 0, color);
        }
        List<String> tokens = new ArrayList<>();
        for (String t : WHITESPACE.split(new String(s.getValue(), StandardCharsets.ISO_8859_1))) {
            if (!t.isEmpty() && tokens.size() < 1000) {
                tokens.add(t);
            }
        }
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (token.equals("Tf") && i >= 2 && tokens.get(i - 2).startsWith("/")
                    && NUMBER.matcher(tokens.get(i - 1)).matches()) {
                fontName = FormCopier.name(tokens.get(i - 2));
                size = Math.abs(Double.parseDouble(tokens.get(i - 1)));
            } else if (token.equals("g") || token.equals("rg") || token.equals("k")) {
                int count = token.equals("g") ? 1 : token.equals("rg") ? 3 : 4;
                if (i >= count) {
                    boolean ok = true;
                    for (int j = i - count; j < i; j++) {
                        ok &= NUMBER.matcher(tokens.get(j)).matches();
                    }
                    if (ok) {
                        color = new double[count];
                        for (int j = 0; j < count; j++) {
                            color[j] = Math.min(1.0, Math.max(0.0, Double.parseDouble(tokens.get(i - count + j))));
                        }
                    }
                }
            }
        }
        if (size > 10_000) {
            size = 0;
        }
        return new Da(fontName, size, color);
    }

    /** The standard font to draw a field's text with: the one its default appearance names, if standard; else Helvetica. */
    private static StandardFont standardFor(PdfReader reader, PdfDictionary acro, String fontName) {
        if (fontName != null && reader.resolve(acro.get("DR")) instanceof PdfDictionary dr
                && reader.resolve(dr.get("Font")) instanceof PdfDictionary fonts
                && reader.resolve(fonts.get(fontName)) instanceof PdfDictionary font
                && reader.resolve(font.get("BaseFont")) instanceof PdfName base) {
            String name = base.getValue();
            if (name.length() > 7 && name.charAt(6) == '+') {
                name = name.substring(7);
            }
            if (StandardFont.NAMES.contains(name)) {
                return StandardFont.of(name);
            }
        }
        return StandardFont.of("Helvetica");
    }

    private static double[] clamped(double[] values) {
        if (values == null || (values.length != 1 && values.length != 3 && values.length != 4)) {
            return null;
        }
        double[] out = new double[values.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = Math.min(1.0, Math.max(0.0, values[i]));
        }
        return out;
    }

    /** The look of an existing widget, and the appearance's Matrix for a rotated one (or null). */
    /** How a field's text is drawn: the font's resource name, the size, the color, a standard font and the alignment. */
    record Style(String fontName, double size, double[] color, StandardFont font, int align) {
    }

    static Style style(Filling filling, Map<String, PdfObject> inherited) {
        PdfReader reader = filling.reader;
        PdfDictionary acro = reader.resolve(reader.getCatalog().get("AcroForm")) instanceof PdfDictionary a
                ? a : new PdfDictionary();
        Da da = filling.style(inherited.containsKey("DA") ? inherited.get("DA") : reader.resolve(acro.get("DA")));
        // An empty name is allowed, but some readers do not find it.
        String fontName = da.fontName() != null && !da.fontName().isEmpty() ? da.fontName() : "Helv";
        PdfObject q = inherited.containsKey("Q") ? inherited.get("Q") : reader.resolve(acro.get("Q"));
        int align = q instanceof PdfInteger i && i.getValue() >= 0 && i.getValue() <= 2 ? (int) i.getValue() : 0;
        return new Style(fontName, da.size(), da.color(), standardFor(reader, acro, fontName), align);
    }

    static Object[] widgetLook(PdfReader reader, PdfDictionary widget, Font font, String fontName,
            double size, double[] color, int align) {
        double[] rect = rectOf(reader, widget);
        if (rect == null) {
            rect = new double[4];
        }
        double width = rect[2] - rect[0];
        double height = rect[3] - rect[1];
        double[] border = null;
        double[] background = null;
        int rotation = 0;
        if (reader.resolve(widget.get("MK")) instanceof PdfDictionary mk) {
            border = clamped(numbers(reader::resolve, mk.get("BC")));
            background = clamped(numbers(reader::resolve, mk.get("BG")));
            if (reader.resolve(mk.get("R")) instanceof PdfInteger r) {
                rotation = (int) (Math.floorMod(r.getValue(), 360L) / 90 * 90);
            }
        }
        double borderWidth = 1.0;
        if (reader.resolve(widget.get("BS")) instanceof PdfDictionary bs) {
            PdfObject w = reader.resolve(bs.get("W"));
            double value = w instanceof PdfInteger i ? i.getValue() : w instanceof PdfReal r ? r.getValue() : -1;
            if (value >= 0 && value < 100) {
                borderWidth = value;
            }
        }
        double[] matrix = null;
        if (rotation == 90 || rotation == 270) {
            double swap = width;
            width = height;
            height = swap;
        }
        if (rotation == 90) {
            matrix = new double[] {0, 1, -1, 0, 0, 0};
        } else if (rotation == 180) {
            matrix = new double[] {-1, 0, 0, -1, 0, 0};
        } else if (rotation == 270) {
            matrix = new double[] {0, -1, 1, 0, 0, 0};
        }
        return new Object[] {new Look(width, height, font, fontName, size, color, align, border, borderWidth,
            background), matrix};
    }

    /** A value set on an existing field, worked out when it is set. */
    static final class Fill {
        List<String> texts = List.of(); // what it shows
        boolean typed; // whether a person may type in the field
        List<TextLine> lines; // those the first of the texts is broken into, for every widget; or null
        final Node node;
        final PdfObject value;
        final List<PdfName> widgetStates; // for buttons: each widget's new AS
        final List<Object[]> appearances; // for text and choices: each widget's {data, look, matrix}
        final Font font;
        final String fontName;
        final List<Integer> indexes; // a choice's chosen options, in ascending order

        Fill(Node node, PdfObject value, List<PdfName> widgetStates, List<Object[]> appearances, Font font,
                String fontName, List<Integer> indexes) {
            this.node = node;
            this.value = value;
            this.widgetStates = widgetStates;
            this.appearances = appearances;
            this.font = font;
            this.fontName = fontName;
            this.indexes = indexes;
        }
    }

    /** The options of a choice field, as a fill needs them. */
    static final class Options {
        final List<String> export = new ArrayList<>();
        final List<String> shown = new ArrayList<>();
        final Map<String, Integer> index = new HashMap<>(); // by export value, the first of each
        final long characters;

        Options(List<String[]> options) {
            long total = 0;
            for (String[] option : options) {
                index.putIfAbsent(option[0], shown.size());
                export.add(option[0]);
                shown.add(option[1]);
                total += codePoints(option[1]) + 1;
            }
            characters = total;
        }
    }

    /**
     * What filling the fields of a document shares: options and default appearance strings, each
     * read once however many fields name it, and how much text is drawn.
     */
    static final class Filling {
        final PdfReader reader;
        private final Map<PdfObject, Options> options = new IdentityHashMap<>();
        private final Map<PdfObject, Da> styles = new IdentityHashMap<>();
        private final Map<String, Long> drawn = new HashMap<>();
        private long total;

        Filling(PdfReader reader) {
            this.reader = reader;
        }

        Options options(PdfObject opt) {
            return options.computeIfAbsent(opt, o -> new Options(choiceOptions(reader, o)));
        }

        Da style(PdfObject da) {
            return styles.computeIfAbsent(da, Forms::parseDa);
        }

        /** Counts what a field draws, in place of what it drew before; throws if it is too much. */
        private void count(Node node, long characters) {
            Long before = drawn.remove(node.name);
            total -= before != null ? before : 0;
            long amount = Math.max(1, node.widgets.size()) * characters;
            if (total + amount > MAX_FILLED_TEXT) {
                throw new IllegalArgumentException("filling field '" + node.name + "' would draw too much text");
            }
            drawn.put(node.name, amount);
            total += amount;
        }
    }

    static int codePoints(String text) {
        return text.codePointCount(0, text.length());
    }

    /** The value of a choice: the text of one option, or an array of several or none. */
    private static PdfObject values(Collection<String> options) {
        PdfArray out = new PdfArray();
        for (String option : options) {
            out.add(PdfString.text(option));
        }
        return out.size() == 1 ? out.get(0) : out;
    }

    /**
     * Checks a value (a String, a Boolean or a List of options) for a field and works out what
     * changes; throws IllegalArgumentException if the field cannot take it.
     */
    static Fill planFill(Filling filling, Node node, Object value, TrueTypeFont embedded) {
        PdfReader reader = filling.reader;
        String kind = node.kind();
        if (embedded != null && (kind.equals("checkbox") || kind.equals("radio"))) {
            throw new IllegalArgumentException("field '" + node.name + "' shows no text, so it takes no font");
        }
        if (node.ref == null) {
            throw new IllegalArgumentException(
                    "field '" + node.name + "' is not an indirect object, so it cannot be changed");
        }
        for (Widget w : node.widgets) {
            if (w.ref() == null) {
                throw new IllegalArgumentException(
                        "a widget of field '" + node.name + "' is not an indirect object, so it cannot be changed");
            }
        }
        if (kind.equals("checkbox") || kind.equals("radio")) {
            List<String> first = onStates(reader, node.widgets, 1);
            boolean bare = kind.equals("checkbox") && first.isEmpty(); // no appearances: any state may be the one that is on
            boolean known = true;
            String state;
            if (value instanceof Boolean b) {
                if (kind.equals("radio")) {
                    throw new IllegalArgumentException(
                            "field '" + node.name + "' is a radio group: give the value of a button");
                }
                state = !b ? "Off" : first.isEmpty() ? "Yes" : first.get(0);
            } else if (value instanceof String s) {
                state = s;
                known = s.equals("Off");
            } else {
                throw new IllegalArgumentException("a check box or radio button takes a boolean or the name of a state");
            }
            String shownState = null;
            List<String> names = stateNames(state);
            List<PdfName> widgetStates = new ArrayList<>();
            for (Widget w : node.widgets) {
                PdfDictionary looks = looks(reader, w);
                String own = bare ? state : looks == null ? null : names.stream().filter(looks::containsKey).findFirst().orElse(null);
                shownState = shownState == null ? own : shownState;
                widgetStates.add(new PdfName(own == null ? "Off" : own));
            }
            if (!known && shownState == null) {
                List<String> states = onStates(reader, node.widgets, 21);
                states.replaceAll(PdfName::text);
                if (states.size() > 20) {
                    states.set(20, "...");
                }
                states.add("Off");
                throw new IllegalArgumentException("field '" + node.name + "' has no state '" + value
                        + "'; it has: " + String.join(", ", states));
            }
            return new Fill(node, new PdfName(shownState == null ? state : shownState), widgetStates, null, null, null, List.of());
        }
        if (!kind.equals("text") && !kind.equals("combo") && !kind.equals("list")) {
            throw new IllegalArgumentException("field '" + node.name + "' is a "
                    + (kind.isEmpty() ? "field of unknown type" : kind) + ", which cannot be filled in");
        }
        int flags = flags(node.inherited.get("Ff"));
        List<?> chosen = value instanceof String ? List.of(value) // the options given for a list box
                : kind.equals("list") && value instanceof List<?> l ? l : List.of(false);
        if (kind.equals("list") && "".equals(value) && !filling.options(node.inherited.get("Opt")).index.containsKey("")) {
            chosen = List.of();
        }
        if (!chosen.stream().allMatch(v -> v instanceof String)) {
            throw new IllegalArgumentException("field '" + node.name + "' takes text");
        }
        Style style = style(filling, node.inherited);
        String fontName = style.fontName();
        Font font = embedded != null ? embedded : style.font();
        boolean multiline = kind.equals("text") && (flags & MULTILINE) != 0;
        int comb = kind.equals("text") ? comb(flags, node.inherited.get("MaxLen")) : 0;
        List<Integer> indexes = List.of();
        Options options = null;
        String shown;
        PdfObject newValue;
        if (kind.equals("list")) {
            options = filling.options(node.inherited.get("Opt"));
            TreeMap<Integer, String> byIndex = new TreeMap<>();
            for (Object text : chosen) {
                Integer index = options.index.get(text);
                if (index == null) {
                    throw new IllegalArgumentException("'" + text + "' is not one of the options of field '" + node.name + "'");
                }
                byIndex.put(index, (String) text);
            }
            if (byIndex.size() > 1 && (flags & MULTI_SELECT) == 0) {
                throw new IllegalArgumentException("field '" + node.name + "' takes one option");
            }
            filling.count(node, options.characters);
            indexes = List.copyOf(byIndex.keySet());
            StringBuilder all = new StringBuilder();
            for (int index : indexes) {
                all.append(options.shown.get(index));
            }
            shown = all.toString();
            newValue = values(byIndex.values());
        } else {
            shown = (String) value;
            newValue = PdfString.text(shown);
            int length = codePoints(shown);
            if (kind.equals("text")) {
                if (node.inherited.get("MaxLen") instanceof PdfInteger maxLen // 0 is no limit
                        && maxLen.getValue() > 0 && length > maxLen.getValue()) {
                    throw new IllegalArgumentException(
                            "field '" + node.name + "' takes at most " + maxLen.getValue() + " characters");
                }
                filling.count(node, (length + 1L + comb) * (multiline || comb > 0 ? 5 : 1));
                if ((flags & PASSWORD) != 0) {
                    shown = "*".repeat(length);
                }
                if (multiline) { // a carriage return is a line break too, and how many programs write one
                    shown = shown.replace("\r\n", "\n").replace('\r', '\n');
                }
            } else {
                options = filling.options(node.inherited.get("Opt"));
                Integer index = options.index.get(shown);
                if (index != null) {
                    indexes = List.of(index);
                    shown = options.shown.get(index);
                } else if (!shown.isEmpty() && (flags & EDIT) == 0) {
                    throw new IllegalArgumentException(
                            "'" + value + "' is not one of the options of field '" + node.name + "'");
                }
                filling.count(node, codePoints(shown) + 1L);
            }
        }
        font.encode(multiline ? shown.replace("\n", "") : shown); // throws for characters it cannot show
        if (embedded != null && multiline) {
            font.encode(" "); // to wrap lines with
        }
        List<Object[]> appearances = new ArrayList<>();
        List<TextLine> lines = multiline ? new ArrayList<>() : null;
        for (Widget w : node.widgets) {
            Object[] lm = widgetLook(reader, w.dictionary(), font, fontName, style.size(), style.color(), style.align());
            Look look = (Look) lm[0];
            byte[] data = kind.equals("list") ? listAppearance(look, options.shown, indexes)
                    : textAppearance(look, shown, multiline, comb);
            if (multiline) {
                lines.addAll(textLines(look, shown));
            }
            appearances.add(new Object[] {data, look, lm[1]});
        }
        Fill fill = new Fill(node, newValue, List.of(), appearances, font, fontName, indexes);
        fill.texts = kind.equals("list") ? options.shown : multiline ? List.of(shown, " ")
                : comb > 0 ? cells(shown) : List.of(shown);
        fill.lines = lines;
        fill.typed = (flags & READ_ONLY) == 0 && (kind.equals("text") || kind.equals("combo") && (flags & EDIT) != 0);
        return fill;
    }

    /** Writes the new field and widget dictionaries (and appearances); {@code changed} gives each object's new copy. */
    static void applyFills(List<Fill> fills, Function<PdfObject, PdfReference> add,
            BiFunction<PdfReference, PdfDictionary, PdfDictionary> changed, FieldFonts fieldFonts) {
        Map<String, PdfReference> fonts = new HashMap<>();
        for (Fill fill : fills) {
            Node node = fill.node;
            PdfDictionary field = changed.apply(node.ref, node.dictionary);
            field.put("V", fill.value);
            if (!fill.indexes.isEmpty()) {
                field.put("I", indexArray(fill.indexes));
            } else {
                field.remove("I");
            }
            field.remove("RV"); // the old value as rich text (12.7.3.4)
            PdfString da = null; // names the embedded font, if the field is filled with one
            PdfReference embeddedRef = null;
            if (fill.font instanceof TrueTypeFont) {
                Object[] entry = fieldFonts.use(fill.font);
                embeddedRef = (PdfReference) entry[1];
                if (!fill.appearances.isEmpty()) {
                    Look look = (Look) fill.appearances.get(0)[1];
                    da = new PdfString(("/" + entry[0] + " " + PdfReal.format(look.size) + " Tf "
                            + new String(colorOp(look.color, false), StandardCharsets.ISO_8859_1))
                            .getBytes(StandardCharsets.ISO_8859_1));
                    field.put("DA", da);
                }
            }
            for (int i = 0; i < node.widgets.size(); i++) {
                Widget widget = node.widgets.get(i);
                PdfDictionary w = changed.apply(widget.ref(), widget.dictionary());
                if (fill.appearances == null) {
                    w.put("AS", fill.widgetStates.get(i));
                    continue;
                }
                Object[] appearance = fill.appearances.get(i);
                Look look = (Look) appearance[1];
                PdfReference fontRef = embeddedRef != null ? embeddedRef : fonts.get(fill.font.getName());
                if (embeddedRef != null && w.containsKey("DA")) {
                    w.put("DA", da);
                }
                if (fontRef == null) {
                    fontRef = add.apply(((StandardFont) fill.font).toDictionary());
                    fonts.put(fill.font.getName(), fontRef);
                }
                w.put("AP", new PdfDictionary().put("N", add.apply(form((byte[]) appearance[0], look.width, look.height,
                        new PdfDictionary().put("Font", new PdfDictionary().put(fill.fontName, fontRef)),
                        (double[]) appearance[2]))));
            }
        }
    }

    record Draw(PdfReference form, double[] cm) {
    }

    /**
     * Splits a page's annotations: returns those that stay, and adds to {@code draws} the widgets to
     * draw in the page instead, in the order of the page's annotations. {@code resolve} sees the
     * edit's new and changed objects, and {@code looks} draws the widgets that have no appearance, or an
     * outdated one; {@code current} has the object numbers of those that got theirs in this edit, and is
     * null if all did. The matrix maps the appearance's box, after its own Matrix, onto the widget's rectangle, as a viewer does (12.5.5).
     */
    static List<PdfObject> flattenPage(Function<PdfObject, PdfObject> resolve, List<PdfObject> annots,
            Function<PdfObject, PdfReference> add, FieldLooks looks, Set<Integer> current, List<Draw> draws) {
        List<PdfObject> keep = new ArrayList<>();
        for (PdfObject item : annots) {
            if (!(resolve.apply(item) instanceof PdfDictionary d)
                    || !new PdfName("Widget").equals(resolve.apply(d.get("Subtype")))) {
                keep.add(item);
                continue;
            }
            if (resolve.apply(d.get("F")) instanceof PdfInteger f && (f.getValue() & NOT_SEEN) != 0) {
                continue;
            }
            PdfObject normalRef = resolve.apply(d.get("AP")) instanceof PdfDictionary ap ? ap.get("N") : null;
            PdfObject normal = resolve.apply(normalRef);
            boolean isNew = current == null || item instanceof PdfReference ref && current.contains(ref.getNumber());
            if (!isNew || !(normal instanceof PdfDictionary) && !(normal instanceof PdfStream)) {
                FieldLooks.Drawn drawn = looks.draw(d);
                if (drawn != null) {
                    normalRef = drawn.look();
                    normal = resolve.apply(normalRef);
                }
            }
            if (normal instanceof PdfDictionary states) {
                normalRef = resolve.apply(d.get("AS")) instanceof PdfName state ? states.get(state.getValue()) : null;
                normal = resolve.apply(normalRef);
            }
            if (!(normal instanceof PdfStream stream)) {
                continue;
            }
            double[] rect = numbers(resolve, d.get("Rect"));
            double[] bbox = numbers(resolve, stream.getDictionary().get("BBox"));
            double[] matrix = numbers(resolve, stream.getDictionary().get("Matrix"));
            if (rect == null || rect.length != 4 || bbox == null || bbox.length != 4) {
                continue;
            }
            double x1 = Math.min(rect[0], rect[2]);
            double y1 = Math.min(rect[1], rect[3]);
            double x2 = Math.max(rect[0], rect[2]);
            double y2 = Math.max(rect[1], rect[3]);
            if (matrix == null || matrix.length != 6) {
                matrix = new double[] {1, 0, 0, 1, 0, 0};
            }
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            double[][] corners = {{bbox[0], bbox[1]}, {bbox[2], bbox[1]}, {bbox[0], bbox[3]}, {bbox[2], bbox[3]}};
            for (double[] p : corners) {
                double x = matrix[0] * p[0] + matrix[2] * p[1] + matrix[4];
                double y = matrix[1] * p[0] + matrix[3] * p[1] + matrix[5];
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            double boxW = maxX - minX;
            double boxH = maxY - minY;
            if (!(boxW > 0 && boxH > 0)) {
                continue;
            }
            double sx = (x2 - x1) / boxW;
            double sy = (y2 - y1) / boxH;
            double[] cm = {sx, 0, 0, sy, x1 - minX * sx, y1 - minY * sy};
            PdfReference form;
            if (!new PdfName("Form").equals(resolve.apply(stream.getDictionary().get("Subtype")))
                    || !(normalRef instanceof PdfReference r)) {
                // Only a form XObject can be drawn with Do; an appearance stream may lack the entries.
                PdfStream fixed = new PdfStream(stream.getData(), new PdfDictionary(stream.getDictionary().entries()));
                fixed.getDictionary().put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"));
                form = add.apply(fixed);
            } else {
                form = r;
            }
            draws.add(new Draw(form, cm));
        }
        return keep;
    }
}
