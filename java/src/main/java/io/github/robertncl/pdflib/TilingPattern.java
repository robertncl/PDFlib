package io.github.robertncl.pdflib;

/**
 * A cell {@code width} by {@code height} points, repeated every {@code xStep} points across and
 * {@code yStep} up (the cell's size by default), in rows and columns from the origin (a colored
 * tiling pattern, ISO 32000-1 8.7.3.3). Draw the cell with {@link #fill} and {@link #stroke}, in
 * its own coordinates from (0, 0):
 *
 * <pre>{@code
 * TilingPattern checks = new TilingPattern(20, 20)
 *         .fill(new Shape().rect(0, 0, 10, 10).rect(10, 10, 10, 10), Paint.gray(0.8));
 * page.drawRect(72, 600, 200, 100, 0, new ShapeStyle().stroke(null).fillPattern(checks));
 * }</pre>
 */
public final class TilingPattern implements Pattern {

    private final double width;
    private final double height;
    private final double xStep;
    private final double yStep;
    private final ContentBuilder content = new ContentBuilder();
    private final ColorSpace.Used spaces = new ColorSpace.Used();
    private boolean cmyk;

    /** A cell repeated without gaps. */
    public TilingPattern(double width, double height) {
        this(width, height, width, height);
    }

    public TilingPattern(double width, double height, double xStep, double yStep) {
        for (double v : new double[] {width, height, xStep, yStep}) {
            if (!(Double.isFinite(v) && v > 0)) {
                throw new IllegalArgumentException("a tiling pattern's size and steps are finite numbers above 0");
            }
        }
        this.width = width;
        this.height = height;
        this.xStep = xStep;
        this.yStep = yStep;
    }

    private void paint(Paint color, boolean stroke) {
        if (color == null) {
            throw new IllegalArgumentException("a color is needed");
        }
        cmyk |= spaces.setPaint(content, color, stroke);
    }

    /** Fills {@code shape} in the cell with {@code color}. */
    public TilingPattern fill(Shape shape, Paint color) {
        return fill(shape, color, false);
    }

    /** Fills {@code shape} in the cell with {@code color}, by the even-odd rule if {@code evenOdd}. */
    public TilingPattern fill(Shape shape, Paint color, boolean evenOdd) {
        if (shape == null || shape.isEmpty()) {
            throw new IllegalArgumentException("fill needs a Shape with at least one subpath");
        }
        content.saveState();
        paint(color, false);
        shape.writeTo(content);
        if (evenOdd) {
            content.fillEvenOdd();
        } else {
            content.fill();
        }
        content.restoreState();
        return this;
    }

    /** Strokes {@code shape} in the cell with {@code color}, {@code lineWidth} points wide. */
    public TilingPattern stroke(Shape shape, Paint color, double lineWidth) {
        return stroke(shape, new ShapeStyle().stroke(color).lineWidth(lineWidth));
    }

    /** Strokes {@code shape} in the cell with the style's outline color, width, dash, cap and join. */
    public TilingPattern stroke(Shape shape, ShapeStyle style) {
        if (shape == null || shape.isEmpty()) {
            throw new IllegalArgumentException("stroke needs a Shape with at least one subpath");
        }
        content.saveState();
        style.applyStroke(content);
        paint(style.getStroke(), true);
        shape.writeTo(content);
        content.stroke();
        content.restoreState();
        return this;
    }

    boolean isCmyk() {
        return cmyk;
    }

    /** The pattern stream (Table 75), mapped to the page by {@code matrix} (null for none). */
    PdfStream toStream(double[] matrix, ColorSpace.Written written) {
        if (content.getData().length == 0) {
            throw new IllegalStateException("a tiling pattern needs something drawn in its cell");
        }
        PdfDictionary d = new PdfDictionary().put("Type", new PdfName("Pattern")).put("PatternType", 1)
                .put("PaintType", 1).put("TilingType", 1).put("BBox", PdfArray.of(0, 0, width, height))
                .put("XStep", xStep).put("YStep", yStep).put("Resources", new PdfDictionary());
        if (!spaces.isEmpty()) {
            d.put("Resources", new PdfDictionary().put("ColorSpace", written.resources(spaces)));
        }
        if (matrix != null) {
            d.put("Matrix", PdfArray.of(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
        }
        return new PdfStream(content.getData(), d);
    }
}
