package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;

/**
 * Builds page content streams (ISO 32000-1:2008, section 8 "Graphics" and 9.4
 * "Text Objects"), one operator per method. Coordinates are in points with the
 * origin at the bottom left of the page. Numbers are written with
 * {@link PdfReal#format(double)}, so the same calls give the same bytes in every language.
 */
public final class ContentBuilder {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    public byte[] getData() {
        return out.toByteArray();
    }

    private ContentBuilder op(String operator, double... operands) {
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
     * Shows runs of codes ({@code byte[]}) with position adjustments ({@code Integer}, in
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
                PdfObject.writeAscii(out, PdfReal.format((Integer) parts.get(i)));
            }
        }
        out.write(']');
        out.write(' ');
        return op("TJ");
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

    public ContentBuilder endMarkedContent() {
        return op("EMC");
    }

    public ContentBuilder drawXObject(String resourceName) {
        new PdfName(resourceName).writeTo(out);
        out.write(' ');
        return op("Do");
    }
}
