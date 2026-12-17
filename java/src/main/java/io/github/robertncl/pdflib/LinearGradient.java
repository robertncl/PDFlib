package io.github.robertncl.pdflib;

import java.util.List;

/**
 * Colors that change along the line from (x0, y0) to (x1, y1) and stay the same across it (an
 * axial shading, ISO 32000-1, 8.7.4.5.3).
 */
public final class LinearGradient extends Gradient {

    private final double[] points;

    public LinearGradient(double x0, double y0, double x1, double y1, List<Stop> stops) {
        this(x0, y0, x1, y1, stops, true);
    }

    public LinearGradient(double x0, double y0, double x1, double y1, List<Stop> stops, boolean extend) {
        super(stops, extend);
        finite(x0, y0, x1, y1);
        if (x0 == x1 && y0 == y1) {
            throw new IllegalArgumentException("a linear gradient needs two different points");
        }
        points = new double[] {x0, y0, x1, y1};
    }

    @Override
    double[] coords() {
        return points.clone();
    }

    @Override
    int shadingType() {
        return 2;
    }
}
