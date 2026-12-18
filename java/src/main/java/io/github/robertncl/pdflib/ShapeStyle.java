package io.github.robertncl.pdflib;

/**
 * How {@link Page#drawShape} and the other shape methods paint: the outline's color, width, dash
 * pattern, caps and joins, and the fill (ISO 32000-1:2008, 8.4.3 and 8.5.3). By default the
 * outline is black, 1 point wide and solid, and there is no fill. Setters return the style:
 *
 * <pre>{@code
 * new ShapeStyle().stroke(Color.BLACK).fill(Paint.gray(0.9)).lineWidth(2).dash(3, 2)
 * }</pre>
 */
public final class ShapeStyle {

    /** How the open ends of lines look (Table 54). */
    public enum LineCap { BUTT, ROUND, SQUARE }

    /** How corners look (Table 55). */
    public enum LineJoin { MITER, ROUND, BEVEL }

    private Paint stroke = Color.BLACK;
    private Paint fill;
    private Pattern strokePattern;
    private Pattern fillPattern;
    private double lineWidth = 1;
    private double[] dash;
    private double dashPhase;
    private LineCap cap;
    private LineJoin join;
    private boolean evenOdd;

    /** The outline's color, or null for no outline. */
    public ShapeStyle stroke(Paint paint) {
        stroke = paint;
        strokePattern = null;
        return this;
    }

    /** The fill color, or null for no fill. */
    public ShapeStyle fill(Paint paint) {
        fill = paint;
        fillPattern = null;
        return this;
    }

    /**
     * Strokes the outline with a pattern (a {@link TilingPattern} or a gradient, 8.7.3) in place
     * of a color, or with none if null.
     */
    public ShapeStyle strokePattern(Pattern pattern) {
        strokePattern = pattern;
        stroke = null;
        return this;
    }

    /** Fills with a pattern (a {@link TilingPattern} or a gradient) in place of a color, or not if null. */
    public ShapeStyle fillPattern(Pattern pattern) {
        fillPattern = pattern;
        fill = null;
        return this;
    }

    /** The outline's width in points. */
    public ShapeStyle lineWidth(double width) {
        if (!(Double.isFinite(width) && width >= 0)) {
            throw new IllegalArgumentException("line width must be a finite number, at least 0");
        }
        lineWidth = width;
        return this;
    }

    /** A dash pattern: lengths of dashes and gaps, in turn, such as {@code dash(3, 2)}. */
    public ShapeStyle dash(double... lengths) {
        return dash(lengths, 0);
    }

    /** A dash pattern that starts {@code phase} points into the lengths. */
    public ShapeStyle dash(double[] lengths, double phase) {
        double sum = 0;
        for (double v : lengths) {
            if (!(Double.isFinite(v) && v >= 0)) {
                throw new IllegalArgumentException("a dash pattern is lengths of at least 0, not all 0");
            }
            sum += v;
        }
        if (lengths.length > 0 && sum == 0) {
            throw new IllegalArgumentException("a dash pattern is lengths of at least 0, not all 0");
        }
        if (!Double.isFinite(phase)) {
            throw new IllegalArgumentException("the dash phase must be a finite number");
        }
        dash = lengths.clone();
        dashPhase = phase;
        return this;
    }

    public ShapeStyle cap(LineCap value) {
        cap = value;
        return this;
    }

    public ShapeStyle join(LineJoin value) {
        join = value;
        return this;
    }

    /**
     * Whether areas where subpaths overlap an even number of times are left unfilled (8.5.3.3.3);
     * otherwise the nonzero winding rule decides.
     */
    public ShapeStyle evenOdd(boolean value) {
        evenOdd = value;
        return this;
    }

    public Paint getStroke() {
        return stroke;
    }

    public Paint getFill() {
        return fill;
    }

    public Pattern getStrokePattern() {
        return strokePattern;
    }

    public Pattern getFillPattern() {
        return fillPattern;
    }

    /** The outline's color or pattern, or null. */
    Object strokeValue() {
        return strokePattern != null ? strokePattern : stroke;
    }

    /** The fill color or pattern, or null. */
    Object fillValue() {
        return fillPattern != null ? fillPattern : fill;
    }

    public double getLineWidth() {
        return lineWidth;
    }

    boolean hasStrokeOptions() {
        return dash != null || cap != null || join != null;
    }

    boolean isEvenOdd() {
        return evenOdd;
    }

    /** Sets the line width, dash pattern, cap and join (those given). */
    void applyStroke(ContentBuilder c) {
        c.setLineWidth(lineWidth);
        if (dash != null) {
            c.setDash(dash, dashPhase);
        }
        if (cap != null) {
            c.setLineCap(cap.ordinal());
        }
        if (join != null) {
            c.setLineJoin(join.ordinal());
        }
    }
}
