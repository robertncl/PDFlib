package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * A path to draw or to clip with (ISO 32000-1:2008, 8.5): subpaths of lines and Bézier curves.
 * {@link Page#drawShape} strokes or fills it; {@link Page#clip} limits later drawing to it.
 * Each method returns the shape, so calls can be chained:
 *
 * <pre>{@code
 * Shape arrow = new Shape().moveTo(0, 0).lineTo(40, 0).lineTo(40, 10).close();
 * }</pre>
 *
 * <p>Ellipses are four Bézier curves, with control points at 4(√2 − 1)/3 of each radius from the
 * ends, which is off by less than 0.03% of the radius.
 */
public final class Shape {

    // Control points of a quarter ellipse as Bézier curves: this fraction of the radius from each end.
    private static final double KAPPA = 4 * (Math.sqrt(2) - 1) / 3;

    private record Op(String operator, double[] operands) {
    }

    private final List<Op> ops = new ArrayList<>();
    private boolean open; // whether a subpath has a current point

    /** Whether the shape has no subpaths yet. */
    public boolean isEmpty() {
        return ops.isEmpty();
    }

    private Shape add(String operator, double... operands) {
        finite(operands);
        ops.add(new Op(operator, operands.clone()));
        return this;
    }

    private static void finite(double... values) {
        for (double v : values) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("coordinates must be finite numbers");
            }
        }
    }

    /** Starts a new subpath at (x, y). */
    public Shape moveTo(double x, double y) {
        open = true;
        return add("m", x, y);
    }

    /** A straight line from the current point to (x, y). */
    public Shape lineTo(double x, double y) {
        needPoint();
        return add("l", x, y);
    }

    /** A cubic Bézier curve to (x3, y3), with control points (x1, y1) and (x2, y2). */
    public Shape curveTo(double x1, double y1, double x2, double y2, double x3, double y3) {
        needPoint();
        return add("c", x1, y1, x2, y2, x3, y3);
    }

    /** Closes the current subpath with a line back to its start. */
    public Shape close() {
        needPoint();
        open = false;
        return add("h");
    }

    private void needPoint() {
        if (!open) {
            throw new IllegalStateException("start the subpath with moveTo first");
        }
    }

    /** A rectangle with its lower-left corner at (x, y), as a closed subpath. */
    public Shape rect(double x, double y, double width, double height) {
        return rect(x, y, width, height, 0);
    }

    /**
     * A rectangle with its lower-left corner at (x, y), as a closed subpath, its corners rounded
     * with {@code radius} (at most half the shorter side).
     */
    public Shape rect(double x, double y, double width, double height, double radius) {
        finite(x, y, width, height, radius);
        if (radius < 0) {
            throw new IllegalArgumentException("a corner radius cannot be negative");
        }
        double r = Math.min(radius, Math.min(Math.abs(width) / 2, Math.abs(height) / 2));
        if (r == 0) {
            open = false;
            return add("re", x, y, width, height);
        }
        double x1 = Math.min(x, x + width);
        double y1 = Math.min(y, y + height);
        double x2 = Math.max(x, x + width);
        double y2 = Math.max(y, y + height);
        double k = r * KAPPA;
        moveTo(x1 + r, y1);
        lineTo(x2 - r, y1).curveTo(x2 - r + k, y1, x2, y1 + r - k, x2, y1 + r);
        lineTo(x2, y2 - r).curveTo(x2, y2 - r + k, x2 - r + k, y2, x2 - r, y2);
        lineTo(x1 + r, y2).curveTo(x1 + r - k, y2, x1, y2 - r + k, x1, y2 - r);
        lineTo(x1, y1 + r).curveTo(x1, y1 + r - k, x1 + r - k, y1, x1 + r, y1);
        return close();
    }

    /** The ellipse that fits the rectangle with its lower-left corner at (x, y), as a closed subpath. */
    public Shape ellipse(double x, double y, double width, double height) {
        finite(x, y, width, height);
        double rx = width / 2;
        double ry = height / 2;
        double cx = x + rx;
        double cy = y + ry;
        double kx = rx * KAPPA;
        double ky = ry * KAPPA;
        moveTo(cx + rx, cy);
        curveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry);
        curveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy);
        curveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry);
        curveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy);
        return close();
    }

    /** A circle centered at (x, y), as a closed subpath. */
    public Shape circle(double x, double y, double radius) {
        if (radius < 0) {
            throw new IllegalArgumentException("a radius cannot be negative");
        }
        return ellipse(x - radius, y - radius, 2 * radius, 2 * radius);
    }

    /** The closed polygon through the points {@code x0, y0, x1, y1, ...}. */
    public Shape polygon(double... xy) {
        return points(xy).close();
    }

    /** Straight lines through the points {@code x0, y0, x1, y1, ...}, not closed. */
    public Shape polyline(double... xy) {
        return points(xy);
    }

    private Shape points(double... xy) {
        if (xy.length < 4 || xy.length % 2 != 0) {
            throw new IllegalArgumentException("a polygon or polyline needs at least two points, as x, y pairs");
        }
        moveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.length; i += 2) {
            lineTo(xy[i], xy[i + 1]);
        }
        return this;
    }

    /** Appends the path construction operators to {@code c}. */
    void writeTo(ContentBuilder c) {
        for (Op op : ops) {
            c.op(op.operator(), op.operands());
        }
    }
}
