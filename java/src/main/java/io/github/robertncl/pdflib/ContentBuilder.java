package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/**
 * Builds page content streams (ISO 32000-1:2008, section 8 "Graphics" and 9.4
 * "Text Objects"), one operator per method. Coordinates are in points with the
 * origin at the bottom left of the page. Numbers are written with
 * {@link PdfReal#format(double)}, so the same calls give the same bytes in every language.
 */
public final class ContentBuilder {

    /** A stream of bytes that others can be put into. */
    private static final class Output extends ByteArrayOutputStream {
        void insert(int at, byte[] bytes) {
            int end = count;
            write(bytes, 0, bytes.length); // for the room
            System.arraycopy(buf, at, buf, at + bytes.length, end - at);
            System.arraycopy(bytes, 0, buf, at, bytes.length);
        }
    }

    private final Output out = new Output();

    public byte[] getData() {
        return out.toByteArray();
    }

    int size() {
        return out.size();
    }

    /** Put whole operators before those from byte {@code at} on. */
    void insert(int at, byte[] bytes) {
        out.insert(at, bytes);
    }

    ContentBuilder op(String operator, double... operands) {
        for (double operand : operands) {
            PdfObject.writeAscii(out, PdfReal.format(operand));
            out.write(' ');
        }
        PdfObject.writeAscii(out, operator);
        out.write('\n');
        return this;
    }

    /** Appends bytes as they are. The caller is responsible for their syntax. */
    public ContentBuilder raw(byte[] bytes) {
        out.writeBytes(bytes);
        if (bytes.length == 0 || bytes[bytes.length - 1] != '\n') {
            out.write('\n');
        }
        return this;
    }

    public ContentBuilder saveState() {
        return op("q");
    }

    public ContentBuilder restoreState() {
        return op("Q");
    }

    public ContentBuilder transform(double a, double b, double c, double d, double e, double f) {
        return op("cm", a, b, c, d, e, f);
    }

    public ContentBuilder setLineWidth(double width) {
        return op("w", width);
    }

    public ContentBuilder setFillRgb(double r, double g, double b) {
        return op("rg", r, g, b);
    }

    public ContentBuilder setStrokeRgb(double r, double g, double b) {
        return op("RG", r, g, b);
    }

    /** 0 butt, 1 round, 2 projecting square (Table 54). */
    public ContentBuilder setLineCap(int cap) {
        return op("J", cap);
    }

    /** 0 miter, 1 round, 2 bevel (Table 55). */
    public ContentBuilder setLineJoin(int join) {
        return op("j", join);
    }

    /** Dashes and gaps, in turn, {@code lengths} long, starting {@code phase} into the pattern (8.4.3.6). */
    public ContentBuilder setDash(double[] lengths, double phase) {
        out.write('[');
        for (int i = 0; i < lengths.length; i++) {
            if (i > 0) {
                out.write(' ');
            }
            PdfObject.writeAscii(out, PdfReal.format(lengths[i]));
        }
        PdfObject.writeAscii(out, "] ");
        return op("d", phase);
    }

    /** Applies an ExtGState resource (8.4.5). */
    public ContentBuilder setGraphicsState(String resourceName) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("gs");
    }

    public ContentBuilder setFillCmyk(double c, double m, double y, double k) {
        return op("k", c, m, y, k);
    }

    public ContentBuilder setStrokeCmyk(double c, double m, double y, double k) {
        return op("K", c, m, y, k);
    }

    /** Sets the fill or stroke color in its device color space (8.6.8). */
    public ContentBuilder setPaint(Paint paint, boolean stroke) {
        if (paint instanceof SpaceColor) {
            throw new IllegalArgumentException("a color of a ColorSpace needs the name of its resource: see setFillColor");
        }
        double[] v = paint.components();
        if (v.length == 1) {
            return stroke ? setStrokeGray(v[0]) : setFillGray(v[0]);
        }
        if (v.length == 3) {
            return stroke ? setStrokeRgb(v[0], v[1], v[2]) : setFillRgb(v[0], v[1], v[2]);
        }
        return stroke ? setStrokeCmyk(v[0], v[1], v[2], v[3]) : setFillCmyk(v[0], v[1], v[2], v[3]);
    }

    /** Fills with a color of a ColorSpace resource (8.6.8): {@code /name cs c1 … cn scn}. */
    public ContentBuilder setFillColor(String resourceName, double... components) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("cs").op("scn", components);
    }

    /** Strokes with a color of a ColorSpace resource (8.6.8): {@code /name CS c1 … cn SCN}. */
    public ContentBuilder setStrokeColor(String resourceName, double... components) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("CS").op("SCN", components);
    }

    public ContentBuilder setFillGray(double gray) {
        return op("g", gray);
    }

    public ContentBuilder setStrokeGray(double gray) {
        return op("G", gray);
    }

    public ContentBuilder moveTo(double x, double y) {
        return op("m", x, y);
    }

    public ContentBuilder lineTo(double x, double y) {
        return op("l", x, y);
    }

    public ContentBuilder curveTo(double x1, double y1, double x2, double y2, double x3, double y3) {
        return op("c", x1, y1, x2, y2, x3, y3);
    }

    public ContentBuilder closePath() {
        return op("h");
    }

    public ContentBuilder rectangle(double x, double y, double width, double height) {
        return op("re", x, y, width, height);
    }

    public ContentBuilder stroke() {
        return op("S");
    }

    public ContentBuilder fill() {
        return op("f");
    }

    public ContentBuilder fillEvenOdd() {
        return op("f*");
    }

    public ContentBuilder fillAndStrokeEvenOdd() {
        return op("B*");
    }

    /** Ends the path without painting it (after a clip). */
    public ContentBuilder endPath() {
        return op("n");
    }

    /** Intersects the clipping path with the current path (8.5.4); it takes effect after painting. */
    public ContentBuilder clip(boolean evenOdd) {
        return op(evenOdd ? "W*" : "W");
    }

    public ContentBuilder fillAndStroke() {
        return op("B");
    }

    public ContentBuilder beginText() {
        return op("BT");
    }

    public ContentBuilder endText() {
        return op("ET");
    }

    public ContentBuilder setFont(String resourceName, double size) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("Tf", size);
    }

    public ContentBuilder setLeading(double leading) {
        return op("TL", leading);
    }

    public ContentBuilder setTextMatrix(double a, double b, double c, double d, double e, double f) {
        return op("Tm", a, b, c, d, e, f);
    }

    public ContentBuilder moveText(double tx, double ty) {
        return op("Td", tx, ty);
    }

    public ContentBuilder nextLine() {
        return op("T*");
    }

    /** Shows already-encoded character codes (see {@link StandardFont#encode(String)}). */
    public ContentBuilder showText(byte[] codes) {
        new PdfString(codes).writeTo(out);
        out.write(' ');
        return op("Tj");
    }

    /**
     * Shows runs of codes ({@code byte[]}) with position adjustments ({@code Integer} or {@code Long}, in
     * thousandths of the font size) between them (TJ, 9.4.3); one run alone is shown with Tj.
     */
    public ContentBuilder showKerned(java.util.List<Object> parts) {
        if (parts.size() == 1) {
            return showText((byte[]) parts.get(0));
        }
        out.write('[');
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.write(' ');
            }
            if (parts.get(i) instanceof byte[] codes) {
                new PdfString(codes).writeTo(out);
            } else {
                PdfObject.writeAscii(out, PdfReal.format(((Number) parts.get(i)).doubleValue()));
            }
        }
        out.write(']');
        out.write(' ');
        return op("TJ");
    }

    /** Raises the text that follows above the baseline (9.3.7). */
    public ContentBuilder setTextRise(double rise) {
        PdfObject.writeAscii(out, PdfReal.format(rise) + " ");
        return op("Ts");
    }

    /**
     * Begins a marked-content sequence that stands for {@code text}, whatever its glyphs map to
     * (ActualText, 14.9.4): {@code /Span <</ActualText (...)>> BDC}.
     */
    public ContentBuilder beginActualText(String text) {
        PdfObject.writeAscii(out, "/Span <</ActualText ");
        PdfString.text(text).writeTo(out);
        PdfObject.writeAscii(out, ">> ");
        return op("BDC");
    }

    /** Begins a marked-content sequence (14.6): {@code /tag BMC}. */
    public ContentBuilder beginMarkedContent(String tag) {
        new PdfName(tag).writeTo(out);
        out.write(' ');
        return op("BMC");
    }

    /**
     * Begins a marked-content sequence with a marked-content identifier, for the structure tree:
     * {@code /tag <</MCID n>> BDC}.
     */
    public ContentBuilder beginMarkedContent(String tag, int mcid) {
        if (mcid < 0) {
            throw new IllegalArgumentException("an MCID is a non-negative whole number");
        }
        new PdfName(tag).writeTo(out);
        PdfObject.writeAscii(out, " <</MCID " + mcid + ">> ");
        return op("BDC");
    }

    /**
     * Begins a marked-content sequence with a property list from the Properties resources, such
     * as a layer's (8.11.3.2): {@code /tag /properties BDC}.
     */
    public ContentBuilder beginMarkedContent(String tag, String properties) {
        new PdfName(tag).writeTo(out);
        out.write(' ');
        new PdfName(properties).writeTo(out);
        out.write(' ');
        return op("BDC");
    }

    public ContentBuilder endMarkedContent() {
        return op("EMC");
    }

    /** Fills with a Pattern resource (8.7.3.2): {@code /Pattern cs /name scn}. */
    public ContentBuilder setFillPattern(String resourceName) {
        PdfObject.writeAscii(out, "/Pattern ");
        op("cs");
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("scn");
    }

    /** Strokes with a Pattern resource (8.7.3.2): {@code /Pattern CS /name SCN}. */
    public ContentBuilder setStrokePattern(String resourceName) {
        PdfObject.writeAscii(out, "/Pattern ");
        op("CS");
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("SCN");
    }

    /** Paints a Shading resource across the clipping region (8.7.4.2). */
    public ContentBuilder paintShading(String resourceName) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("sh");
    }

    public ContentBuilder drawXObject(String resourceName) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("Do");
    }
}
