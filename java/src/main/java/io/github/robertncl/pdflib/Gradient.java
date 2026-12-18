package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * A smooth blend of colors (a shading, ISO 32000-1, 8.7.4.5): see {@link LinearGradient} and
 * {@link RadialGradient}, and {@link Page#fillGradient}.
 *
 * <p>The stops are offsets from 0 to 1 in increasing order, with colors all gray, all RGB or all
 * CMYK. Before the first stop the first color holds, after the last the last color. With
 * {@code extend} (the default) the colors at the ends carry on beyond them; otherwise nothing is
 * painted there.
 */
public abstract sealed class Gradient implements Pattern permits LinearGradient, RadialGradient {

    /** A color at an offset along a gradient, from 0 to 1. */
    public record Stop(double offset, Paint color) {
    }

    final List<Double> offsets = new ArrayList<>();
    final List<double[]> colors = new ArrayList<>();
    final boolean extend;

    Gradient(List<Stop> stops, boolean extend) {
        if (stops.size() < 2) {
            throw new IllegalArgumentException("a gradient needs at least two stops");
        }
        for (int i = 0; i < stops.size(); i++) {
            double offset = stops.get(i).offset();
            if (!(offset >= 0 && offset <= 1) || (i > 0 && !(offset > offsets.get(i - 1)))) {
                throw new IllegalArgumentException("gradient stops have offsets from 0 to 1, in increasing order");
            }
            offsets.add(offset);
            colors.add(stops.get(i).color().components());
        }
        if (colors.stream().map(c -> c.length).distinct().count() != 1) {
            throw new IllegalArgumentException("a gradient's colors must all be gray, all RGB or all CMYK");
        }
        if (offsets.get(0) > 0) {
            offsets.add(0, 0.0);
            colors.add(0, colors.get(0));
        }
        if (offsets.get(offsets.size() - 1) < 1) {
            offsets.add(1.0);
            colors.add(colors.get(colors.size() - 1));
        }
        this.extend = extend;
    }

    abstract double[] coords();

    abstract int shadingType();

    boolean isCmyk() {
        return colors.get(0).length == 4;
    }

    static void finite(double... values) {
        for (double v : values) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("coordinates must be finite numbers");
            }
        }
    }

    private static PdfArray reals(double[] values) {
        PdfArray array = new PdfArray();
        for (double v : values) {
            array.add(new PdfReal(v));
        }
        return array;
    }

    /**
     * The shading dictionary (Tables 78, 80, 81), its colors blended by exponential interpolation
     * (Type 2 functions), joined by a stitching function (Type 3) when there are more than two stops
     * (7.10).
     */
    PdfDictionary toDictionary() {
        List<PdfDictionary> segments = new ArrayList<>();
        for (int i = 0; i + 1 < colors.size(); i++) {
            segments.add(new PdfDictionary().put("FunctionType", 2).put("Domain", PdfArray.of(0, 1))
                    .put("C0", reals(colors.get(i))).put("C1", reals(colors.get(i + 1))).put("N", 1));
        }
        PdfDictionary function;
        if (segments.size() == 1) {
            function = segments.get(0);
        } else {
            PdfArray bounds = new PdfArray();
            offsets.subList(1, offsets.size() - 1).forEach(o -> bounds.add(new PdfReal(o)));
            PdfArray encode = new PdfArray();
            for (int i = 0; i < segments.size(); i++) {
                encode.add(0);
                encode.add(1);
            }
            function = new PdfDictionary().put("FunctionType", 3).put("Domain", PdfArray.of(0, 1))
                    .put("Functions", new PdfArray(segments)).put("Bounds", bounds).put("Encode", encode);
        }
        String space = switch (colors.get(0).length) {
            case 1 -> "DeviceGray";
            case 3 -> "DeviceRGB";
            default -> "DeviceCMYK";
        };
        PdfBoolean ends = extend ? PdfBoolean.TRUE : PdfBoolean.FALSE;
        return new PdfDictionary().put("ShadingType", shadingType()).put("ColorSpace", new PdfName(space))
                .put("Coords", reals(coords())).put("Function", function).put("Extend", PdfArray.of(ends, ends));
    }
}
