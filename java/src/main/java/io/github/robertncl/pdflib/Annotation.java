package io.github.robertncl.pdflib;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * An annotation read from a page (ISO 32000-1:2008, 12.5); see {@link PdfReader#getAnnotations}.
 * Add annotations with the {@code add} methods of {@link Page}.
 *
 * @param subtype its type: {@code "Text"}, {@code "Highlight"}, {@code "Link"} ...
 * @param rect left, bottom, right, top; or null
 * @param contents its text (Contents), or null
 * @param author its author (T), or null
 * @param color its color as 1, 3 or 4 components, or null
 * @param uri the web address a link opens, or null
 * @param dictionary the whole annotation dictionary
 */
public record Annotation(String subtype, double[] rect, String contents, String author, double[] color, String uri,
        PdfDictionary dictionary) {

    /** Icons a note (a text annotation) can show (12.5.6.4). */
    public static final List<String> NOTE_ICONS =
            List.of("Comment", "Key", "Note", "Help", "NewParagraph", "Paragraph", "Insert");

    private static final int MAX_ANNOTATIONS = 100_000;

    static List<Annotation> read(PdfReader reader, int index) {
        PdfDictionary page = reader.pageList().get(index);
        List<Annotation> out = new ArrayList<>();
        if (!(reader.resolve(page.get("Annots")) instanceof PdfArray annots)) {
            return out;
        }
        int count = 0;
        for (PdfObject item : annots) {
            if (count++ >= MAX_ANNOTATIONS) {
                break;
            }
            if (!(reader.resolve(item) instanceof PdfDictionary d)) {
                continue;
            }
            String subtype = reader.resolve(d.get("Subtype")) instanceof PdfName n ? n.getValue() : "";
            double[] rect = numbers(reader, d.get("Rect"));
            if (rect != null && rect.length == 4) {
                rect = new double[] {Math.min(rect[0], rect[2]), Math.min(rect[1], rect[3]),
                    Math.max(rect[0], rect[2]), Math.max(rect[1], rect[3])};
            } else {
                rect = null;
            }
            double[] color = numbers(reader, d.get("C"));
            if (color != null && color.length != 1 && color.length != 3 && color.length != 4) {
                color = null;
            }
            out.add(new Annotation(subtype, rect, text(reader, d.get("Contents")), text(reader, d.get("T")), color,
                    uri(reader, d), d));
        }
        return out;
    }

    private static double[] numbers(PdfReader reader, PdfObject obj) {
        if (!(reader.resolve(obj) instanceof PdfArray array)) {
            return null;
        }
        double[] values = new double[array.size()];
        for (int i = 0; i < values.length; i++) {
            PdfObject value = reader.resolve(array.get(i));
            if (value instanceof PdfInteger n) {
                values[i] = n.getValue();
            } else if (value instanceof PdfReal r) {
                values[i] = r.getValue();
            } else {
                return null;
            }
        }
        return values;
    }

    private static String text(PdfReader reader, PdfObject obj) {
        return reader.resolve(obj) instanceof PdfString s ? s.toText() : null;
    }

    private static String uri(PdfReader reader, PdfObject annotation) {
        if (!(annotation instanceof PdfDictionary d) || !(reader.resolve(d.get("A")) instanceof PdfDictionary action)
                || !new PdfName("URI").equals(reader.resolve(action.get("S")))) {
            return null;
        }
        return reader.resolve(action.get("URI")) instanceof PdfString s
                ? new String(s.getValue(), StandardCharsets.ISO_8859_1) : null;
    }

    // -- writing -------------------------------------------------------------------------------

    private static final int PRINT = 4; // annotation flag (12.5.3)
    private static final double KAPPA = 0.5522847498; // a quarter circle of radius 1 as a Bézier curve

    static void finite(double... values) {
        for (double v : values) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("positions and sizes must be finite numbers");
            }
        }
    }

    static double[] box(double x, double y, double width, double height) {
        finite(x, y, width, height);
        if (!(width > 0 && height > 0)) {
            throw new IllegalArgumentException("an annotation needs a positive width and height");
        }
        return new double[] {x, y, x + width, y + height};
    }

    static Double opacity(Double opacity) {
        if (opacity != null && !(opacity >= 0 && opacity <= 1)) {
            throw new IllegalArgumentException("opacity is a number from 0 to 1");
        }
        return opacity;
    }

    static PdfArray array(double... values) {
        PdfArray out = new PdfArray();
        for (double v : values) {
            out.add(v);
        }
        return out;
    }

    static PdfArray array(Color color) {
        return array(color.red(), color.green(), color.blue());
    }

    private static void ellipse(ContentBuilder c, double x1, double y1, double x2, double y2) {
        double cx = (x1 + x2) / 2;
        double cy = (y1 + y2) / 2;
        double rx = (x2 - x1) / 2;
        double ry = (y2 - y1) / 2;
        double kx = rx * KAPPA;
        double ky = ry * KAPPA;
        c.moveTo(cx + rx, cy);
        c.curveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry);
        c.curveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy);
        c.curveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry);
        c.curveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy);
        c.closePath();
    }

    /**
     * Writes each annotation's appearance stream, then the annotation; returns their references.
     * {@code layers} are the groups' references, for the OC entries.
     */
    static List<PdfReference> write(Function<PdfObject, PdfReference> add, List<New> annotations,
            Map<Layer, PdfReference> layers, Map<Font, PdfReference> fonts) {
        return write(add, annotations, layers, fonts, new Structure.AnnotationKeys(0));
    }

    /** As {@link #write(Function, List, Map, Map)}; {@code keys} notes those in the structure tree. */
    static List<PdfReference> write(Function<PdfObject, PdfReference> add, List<New> annotations,
            Map<Layer, PdfReference> layers, Map<Font, PdfReference> fonts, Structure.AnnotationKeys keys) {
        List<PdfReference> refs = new ArrayList<>();
        for (New annotation : annotations) {
            if (annotation instanceof Text text) {
                text.fontRef = fonts.get(text.font);
            }
            PdfDictionary d = annotation.toDictionary(add);
            if (annotation.layer != null) {
                d.put("OC", layers.get(annotation.layer));
            }
            refs.add(keys.write(annotation.place, d, add));
        }
        return refs;
    }

    /** An annotation to write. Subclasses give the subtype, its own entries and the appearance. */
    abstract static class New {
        final String subtype;
        final double[] rect;
        final String contents;
        final String author;
        final Color color;
        final Double opacity;
        Layer layer; // the layer open when the annotation was added
        Structure.Place place; // its place in the structure tree, in a tagged document

        New(String subtype, double[] rect, String contents, String author, Color color, Double opacity) {
            this.subtype = subtype;
            this.rect = rect;
            this.contents = contents;
            this.author = author;
            this.color = color;
            this.opacity = opacity(opacity);
        }

        void entries(PdfDictionary d) {
        }

        abstract void appearance(ContentBuilder c, PdfDictionary resources);

        String blend() {
            return null;
        }

        boolean writesColor() {
            return true;
        }

        PdfDictionary toDictionary(Function<PdfObject, PdfReference> add) {
            PdfDictionary d = new PdfDictionary().put("Type", new PdfName("Annot")).put("Subtype", new PdfName(subtype))
                    .put("Rect", array(rect)).put("F", PRINT);
            if (contents != null) {
                d.put("Contents", PdfString.text(contents));
            }
            if (author != null) {
                d.put("T", PdfString.text(author));
            }
            if (color != null && writesColor()) {
                d.put("C", array(color));
            }
            if (opacity != null) {
                d.put("CA", opacity.doubleValue());
            }
            entries(d);
            PdfDictionary resources = new PdfDictionary();
            ContentBuilder c = new ContentBuilder();
            PdfDictionary state = new PdfDictionary();
            if (opacity != null) {
                state.put("CA", opacity.doubleValue()).put("ca", opacity.doubleValue());
            }
            if (blend() != null) {
                state.put("BM", new PdfName(blend()));
            }
            if (state.size() > 0) {
                state.put("Type", new PdfName("ExtGState"));
                resources.put("ExtGState", new PdfDictionary().put("GS1", state));
                c.raw("/GS1 gs".getBytes(StandardCharsets.US_ASCII));
            }
            appearance(c, resources);
            PdfDictionary form = new PdfDictionary().put("Type", new PdfName("XObject"))
                    .put("Subtype", new PdfName("Form")).put("BBox", array(rect));
            if (resources.size() > 0) {
                form.put("Resources", resources);
            }
            d.put("AP", new PdfDictionary().put("N", add.apply(new PdfStream(c.getData(), form))));
            return d;
        }
    }

    static final class Note extends New {
        private final boolean open;
        private final String icon;

        Note(double x, double y, String text, String author, Color color, boolean open, String icon, Double opacity) {
            super("Text", noteRect(x, y, icon), text, author, color == null ? new Color(1, 0.9, 0.2) : color, opacity);
            this.open = open;
            this.icon = icon;
        }

        private static double[] noteRect(double x, double y, String icon) {
            finite(x, y);
            if (!NOTE_ICONS.contains(icon)) {
                throw new IllegalArgumentException("icon is one of " + String.join(", ", NOTE_ICONS));
            }
            return new double[] {x, y, x + 20, y + 18};
        }

        @Override
        void entries(PdfDictionary d) {
            d.put("Name", new PdfName(icon)).put("Open", open);
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            c.setLineWidth(1).setStrokeGray(0).setFillRgb(color.red(), color.green(), color.blue());
            c.rectangle(rect[0] + 0.5, rect[1] + 0.5, 19, 17).fillAndStroke();
            for (int i = 0; i < 3; i++) {
                c.moveTo(rect[0] + 4, rect[3] - 5 - 4 * i).lineTo(rect[2] - 4, rect[3] - 5 - 4 * i);
            }
            c.stroke();
        }
    }

    /** Highlight, Underline, StrikeOut or Squiggly (12.5.6.10). */
    static final class Markup extends New {
        Markup(String subtype, double[] rect, Color color, String contents, String author, Double opacity) {
            super(subtype, rect, contents, author, java.util.Objects.requireNonNull(color, "color"), opacity);
        }

        @Override
        void entries(PdfDictionary d) {
            // The corners: upper left, upper right, lower left, lower right.
            d.put("QuadPoints", array(rect[0], rect[3], rect[2], rect[3], rect[0], rect[1], rect[2], rect[1]));
        }

        @Override
        String blend() {
            return subtype.equals("Highlight") ? "Multiply" : null;
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            double x1 = rect[0];
            double y1 = rect[1];
            double x2 = rect[2];
            double height = rect[3] - y1;
            if (subtype.equals("Highlight")) {
                c.setFillRgb(color.red(), color.green(), color.blue()).rectangle(x1, y1, x2 - x1, height).fill();
                return;
            }
            double width = Math.max(0.5, height / 14);
            c.setLineWidth(width).setStrokeRgb(color.red(), color.green(), color.blue());
            if (subtype.equals("Underline")) {
                c.moveTo(x1, y1 + width).lineTo(x2, y1 + width);
            } else if (subtype.equals("StrikeOut")) {
                c.moveTo(x1, y1 + height * 0.4).lineTo(x2, y1 + height * 0.4);
            } else { // Squiggly: a zigzag along the bottom
                double step = Math.max(1.0, height / 6);
                c.moveTo(x1, y1 + width);
                double x = x1;
                boolean up = true;
                while (x + step < x2) {
                    x += step;
                    c.lineTo(x, y1 + width + (up ? step : 0));
                    up = !up;
                }
                c.lineTo(x2, y1 + width + (up ? step : 0));
            }
            c.stroke();
        }
    }

    /** Square or Circle (12.5.6.8). */
    static final class Shape extends New {
        private final Color fill;
        private final double lineWidth;

        Shape(String subtype, double[] rect, Color color, Color fill, double lineWidth, String contents, String author,
                Double opacity) {
            super(subtype, rect, contents, author, color, opacity);
            finite(lineWidth);
            if (lineWidth < 0) {
                throw new IllegalArgumentException("line width cannot be negative");
            }
            if (color == null && fill == null) {
                throw new IllegalArgumentException("a shape needs a color, a fill or both");
            }
            this.fill = fill;
            this.lineWidth = lineWidth;
        }

        @Override
        void entries(PdfDictionary d) {
            d.put("BS", new PdfDictionary().put("W", lineWidth));
            if (fill != null) {
                d.put("IC", array(fill));
            }
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            double half = color != null ? lineWidth / 2 : 0;
            if (color != null) {
                c.setLineWidth(lineWidth).setStrokeRgb(color.red(), color.green(), color.blue());
            }
            if (fill != null) {
                c.setFillRgb(fill.red(), fill.green(), fill.blue());
            }
            if (subtype.equals("Square")) {
                c.rectangle(rect[0] + half, rect[1] + half, rect[2] - rect[0] - 2 * half, rect[3] - rect[1] - 2 * half);
            } else {
                ellipse(c, rect[0] + half, rect[1] + half, rect[2] - half, rect[3] - half);
            }
            if (color != null && fill != null) {
                c.fillAndStroke();
            } else if (fill != null) {
                c.fill();
            } else {
                c.stroke();
            }
        }
    }

    static final class Line extends New {
        private final double[] points;
        private final double lineWidth;

        Line(double x1, double y1, double x2, double y2, Color color, double lineWidth, String contents, String author,
                Double opacity) {
            super("Line", lineRect(x1, y1, x2, y2, lineWidth), contents, author,
                    java.util.Objects.requireNonNull(color, "color"), opacity);
            this.points = new double[] {x1, y1, x2, y2};
            this.lineWidth = lineWidth;
        }

        private static double[] lineRect(double x1, double y1, double x2, double y2, double lineWidth) {
            finite(x1, y1, x2, y2, lineWidth);
            if (!(lineWidth > 0)) {
                throw new IllegalArgumentException("line width must be positive");
            }
            double pad = lineWidth / 2 + 1;
            return new double[] {Math.min(x1, x2) - pad, Math.min(y1, y2) - pad, Math.max(x1, x2) + pad,
                Math.max(y1, y2) + pad};
        }

        @Override
        void entries(PdfDictionary d) {
            d.put("L", array(points)).put("BS", new PdfDictionary().put("W", lineWidth));
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            c.setLineWidth(lineWidth).setStrokeRgb(color.red(), color.green(), color.blue());
            c.moveTo(points[0], points[1]).lineTo(points[2], points[3]).stroke();
        }
    }

    static final class Ink extends New {
        private final double[][] paths;
        private final double lineWidth;

        Ink(double[][] strokes, Color color, double lineWidth, String contents, String author, Double opacity) {
            super("Ink", inkRect(strokes, lineWidth), contents, author,
                    java.util.Objects.requireNonNull(color, "color"), opacity);
            this.paths = new double[strokes.length][];
            for (int i = 0; i < strokes.length; i++) {
                paths[i] = strokes[i].clone();
            }
            this.lineWidth = lineWidth;
        }

        private static double[] inkRect(double[][] strokes, double lineWidth) {
            finite(lineWidth);
            if (!(lineWidth > 0)) {
                throw new IllegalArgumentException("line width must be positive");
            }
            if (strokes == null || strokes.length == 0) {
                throw new IllegalArgumentException("ink needs at least one stroke, each of at least one point");
            }
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            for (double[] stroke : strokes) {
                if (stroke == null || stroke.length < 2 || stroke.length % 2 != 0) {
                    throw new IllegalArgumentException(
                            "ink needs at least one stroke, each of at least one point (x, y pairs)");
                }
                finite(stroke);
                for (int i = 0; i < stroke.length; i += 2) {
                    minX = Math.min(minX, stroke[i]);
                    maxX = Math.max(maxX, stroke[i]);
                    minY = Math.min(minY, stroke[i + 1]);
                    maxY = Math.max(maxY, stroke[i + 1]);
                }
            }
            double pad = lineWidth / 2 + 1;
            return new double[] {minX - pad, minY - pad, maxX + pad, maxY + pad};
        }

        @Override
        void entries(PdfDictionary d) {
            PdfArray list = new PdfArray();
            for (double[] path : paths) {
                list.add(array(path));
            }
            d.put("InkList", list).put("BS", new PdfDictionary().put("W", lineWidth));
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            c.setLineWidth(lineWidth).setStrokeRgb(color.red(), color.green(), color.blue());
            c.raw("1 J 1 j".getBytes(StandardCharsets.US_ASCII)); // round caps and joins, as a pen draws
            for (double[] path : paths) {
                c.moveTo(path[0], path[1]);
                if (path.length == 2) {
                    c.lineTo(path[0], path[1]);
                }
                for (int i = 2; i < path.length; i += 2) {
                    c.lineTo(path[i], path[i + 1]);
                }
            }
            c.stroke();
        }
    }

    /** FreeText (12.5.6.6) and Stamp (12.5.6.12): text shown on the page. */
    static final class Text extends New {
        final Font font;
        PdfReference fontRef; // the embedded font, while the annotation is written
        final String text;
        private final double size;
        private final Color border;
        private final Page.Align align;

        Text(String subtype, double[] rect, String text, Font font, double size, Color color, Color border,
                Page.Align align, String author, Double opacity) {
            super(subtype, rect, text, author, java.util.Objects.requireNonNull(color, "color"), opacity);
            finite(size);
            if (!(size > 0)) {
                throw new IllegalArgumentException("font size must be positive");
            }
            this.font = java.util.Objects.requireNonNull(font, "font");
            this.font.encode(text.replace("\n", " ")); // fails now for characters the font cannot show
            this.text = text;
            this.size = size;
            this.border = border;
            this.align = java.util.Objects.requireNonNull(align, "align");
        }

        private double pad() {
            return subtype.equals("Stamp") ? 4.0 : 2.0;
        }

        /** The text as it is drawn, wrapped to the box. */
        List<TextLine> lines() {
            double width = rect[2] - rect[0] - 2 * pad();
            return width > 0 ? font.wrapLines(text, size, width) : List.of();
        }

        @Override
        boolean writesColor() {
            return subtype.equals("Stamp"); // for FreeText, C would be the background (12.5.6.6)
        }

        @Override
        void entries(PdfDictionary d) {
            if (subtype.equals("FreeText")) {
                String da = "/F1 " + PdfReal.format(size) + " Tf " + PdfReal.format(color.red()) + " "
                        + PdfReal.format(color.green()) + " " + PdfReal.format(color.blue()) + " rg";
                d.put("DA", new PdfString(da.getBytes(StandardCharsets.US_ASCII)));
                d.put("Q", align.ordinal());
                if (border != null) {
                    d.put("BS", new PdfDictionary().put("W", 1));
                }
            }
        }

        @Override
        void appearance(ContentBuilder c, PdfDictionary resources) {
            double x1 = rect[0];
            double y1 = rect[1];
            double x2 = rect[2];
            double y2 = rect[3];
            resources.put("Font", new PdfDictionary().put("F1",
                    font instanceof StandardFont standard ? standard.toDictionary() : fontRef));
            boolean stamp = subtype.equals("Stamp");
            Color frame = stamp ? color : border;
            if (frame != null) {
                c.setLineWidth(stamp ? 2 : 1).setStrokeRgb(frame.red(), frame.green(), frame.blue());
                double inset = stamp ? 1 : 0.5;
                c.rectangle(x1 + inset, y1 + inset, x2 - x1 - 2 * inset, y2 - y1 - 2 * inset).stroke();
            }
            double pad = pad();
            double width = x2 - x1 - 2 * pad;
            if (width <= 0) {
                return;
            }
            List<TextLine> lines = lines();
            double leading = size * 1.2;
            double baseline;
            if (stamp) { // centered both ways
                double block = (lines.size() - 1) * leading + (font.getAscent() - font.getDescent()) * size / 1000;
                baseline = (y1 + y2) / 2 + block / 2 - font.getAscent() * size / 1000;
            } else {
                baseline = y2 - pad - font.getAscent() * size / 1000;
            }
            c.saveState().rectangle(x1, y1, x2 - x1, y2 - y1).raw("W n".getBytes(StandardCharsets.US_ASCII));
            c.setFillRgb(color.red(), color.green(), color.blue()).beginText().setFont("F1", size);
            for (TextLine line : lines) {
                double lineWidth = line.width * size / 1000;
                double offset = switch (align) {
                    case CENTER -> (width - lineWidth) / 2;
                    case RIGHT -> width - lineWidth;
                    default -> 0.0;
                };
                c.setTextMatrix(1, 0, 0, 1, x1 + pad + offset, baseline);
                line.show(c, size);
                baseline -= leading;
            }
            c.endText().restoreState();
        }
    }
}
