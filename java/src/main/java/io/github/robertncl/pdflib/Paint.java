package io.github.robertncl.pdflib;

/**
 * A color to draw with: gray, RGB (a {@link Color}) or CMYK of a device (ISO 32000-1:2008, 8.6.4),
 * with components from 0 to 1, or a color made by a {@link SpotColor}, {@link LabColors} or an
 * {@link IccProfile}.
 */
public sealed interface Paint permits Color, Paint.Gray, Paint.Cmyk, SpaceColor {

    /** The components: one for gray, three for RGB, four for CMYK; for a {@link SpaceColor}, those of its space. */
    double[] components();

    /** A shade of gray, from 0 (black) to 1 (white). */
    static Paint gray(double gray) {
        return new Gray(gray);
    }

    /** An RGB color. */
    static Paint rgb(double red, double green, double blue) {
        return new Color(red, green, blue);
    }

    /** A CMYK color: cyan, magenta, yellow and black, each from 0 to 1. */
    static Paint cmyk(double cyan, double magenta, double yellow, double black) {
        return new Cmyk(cyan, magenta, yellow, black);
    }

    /** A shade of gray (DeviceGray). */
    record Gray(double gray) implements Paint {
        public Gray {
            check(gray);
        }

        @Override
        public double[] components() {
            return new double[] {gray};
        }
    }

    /** A CMYK color (DeviceCMYK). */
    record Cmyk(double cyan, double magenta, double yellow, double black) implements Paint {
        public Cmyk {
            check(cyan, magenta, yellow, black);
        }

        @Override
        public double[] components() {
            return new double[] {cyan, magenta, yellow, black};
        }
    }

    private static void check(double... values) {
        for (double v : values) {
            if (!(v >= 0 && v <= 1)) {
                throw new IllegalArgumentException("color components are numbers from 0 to 1, got " + v);
            }
        }
    }
}
