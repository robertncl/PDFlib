package io.github.robertncl.pdflib;

/** Colors as the eye sees them, on any device (CIE 1976 L*a*b*, ISO 32000-1:2008, 8.6.5.4). */
public final class LabColors extends ColorSpace {

    private final double x;
    private final double z;

    /** Colors for the white point D50, the one that print and ICC profiles use. */
    public LabColors() {
        this(0.9642, 0.8249);
    }

    /** Colors for the white point whose XYZ is ({@code x}, 1, {@code z}). */
    public LabColors(double x, double z) {
        if (!(x > 0 && z > 0) || Double.isInfinite(x) || Double.isInfinite(z)) {
            throw new IllegalArgumentException("a white point's X and Z are numbers above 0");
        }
        this.x = x;
        this.z = z;
    }

    /**
     * The color of {@code lightness} from 0 (black) to 100 (white), from green (-128) to red (127) by
     * {@code a}, and from blue (-128) to yellow (127) by {@code b}.
     */
    public SpaceColor color(double lightness, double a, double b) {
        if (!(lightness >= 0 && lightness <= 100 && a >= -128 && a <= 127 && b >= -128 && b <= 127)) {
            throw new IllegalArgumentException("a Lab color is a lightness from 0 to 100 and a and b from -128 to 127, got "
                    + lightness + ", " + a + ", " + b);
        }
        return new SpaceColor(this, lightness, a, b);
    }

    @Override
    double[] white() {
        return new double[] {100, 0, 0};
    }

    @Override
    PdfObject toObject(Written spaces) {
        return PdfArray.of(new PdfName("Lab"), new PdfDictionary().put("WhitePoint", reals(x, 1, z))
                .put("Range", PdfArray.of(-128, 127, -128, 127)));
    }

    @Override
    public String toString() {
        return "LabColors[" + x + ", 1, " + z + "]";
    }
}
