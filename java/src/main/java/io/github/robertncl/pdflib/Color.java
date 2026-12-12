package io.github.robertncl.pdflib;

/** An RGB color, each component from 0 to 1. */
public record Color(double red, double green, double blue) {

    public static final Color BLACK = new Color(0, 0, 0);
    public static final Color WHITE = new Color(1, 1, 1);

    public Color {
        if (!(red >= 0 && red <= 1 && green >= 0 && green <= 1 && blue >= 0 && blue <= 1)) {
            throw new IllegalArgumentException(
                    "a color is three numbers from 0 to 1, got (" + red + ", " + green + ", " + blue + ")");
        }
    }

    public static Color rgb(double red, double green, double blue) {
        return new Color(red, green, blue);
    }
}
