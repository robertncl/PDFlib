package io.github.robertncl.pdflib;

import java.util.List;

/**
 * Colors that change from the circle at (x0, y0) with radius r0 to the circle at (x1, y1) with
 * radius r1 (a radial shading, ISO 32000-1, 8.7.4.5.4). With the same center and r0 = 0, color
 * spreads out evenly from the center.
 */
public final class RadialGradient extends Gradient {

    private final double[] circles;

    public RadialGradient(double x0, double y0, double r0, double x1, double y1, double r1, List<Stop> stops) {
        this(x0, y0, r0, x1, y1, r1, stops, true);
    }

    public RadialGradient(double x0, double y0, double r0, double x1, double y1, double r1, List<Stop> stops,
            boolean extend) {
        super(stops, extend);
        finite(x0, y0, r0, x1, y1, r1);
        if (r0 < 0 || r1 < 0 || (r0 == 0 && r1 == 0)) {
            throw new IllegalArgumentException("a radial gradient's radii are at least 0, and not both 0");
        }
        circles = new double[] {x0, y0, r0, x1, y1, r1};
    }

    @Override
    double[] coords() {
        return circles.clone();
    }

    @Override
    int shadingType() {
        return 3;
    }
}
