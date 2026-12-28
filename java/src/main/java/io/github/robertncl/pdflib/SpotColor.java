package io.github.robertncl.pdflib;

/**
 * An ink of its own on the press, such as a PANTONE color, varnish or white (a Separation color
 * space, ISO 32000-1:2008, 8.6.6.4).
 *
 * <pre>{@code
 * SpotColor red = new SpotColor("PANTONE 185 C", Paint.cmyk(0, 0.91, 0.76, 0));
 * page.drawText("Sale", 72, 700, "Helvetica", 12, red.tint(1));
 * page.drawRect(72, 600, 200, 50, null, red.tint(0.3), 1);
 * }</pre>
 */
public final class SpotColor extends ColorSpace {

    private final String name;
    private final Paint look;

    /**
     * An ink called {@code name}, as the printer knows it. {@code look} is the color that stands for the
     * full ink on screens and on printers without it: gray, RGB, CMYK, or a color made by
     * {@link LabColors} or an {@link IccProfile}. The name {@code All} paints with every ink, for
     * registration marks.
     */
    public SpotColor(String name, Paint look) {
        if (name == null || name.isEmpty() || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("a spot color needs the name of its ink");
        }
        if (name.equals("None")) {
            throw new IllegalArgumentException("the ink None never shows; give the spot color another name");
        }
        if (look == null) {
            throw new IllegalArgumentException("a spot color needs the color it looks like");
        }
        if (look instanceof SpaceColor c && c.getSpace() instanceof SpotColor) {
            throw new IllegalArgumentException(
                    "a spot color cannot look like another spot color; give a gray, RGB, CMYK, Lab or ICC color");
        }
        this.name = name;
        this.look = look;
    }

    public String getName() {
        return name;
    }

    /** The color that stands for the full ink. */
    public Paint getLook() {
        return look;
    }

    /** The ink at {@code amount}, from 0 (none) to 1 (full). */
    public SpaceColor tint(double amount) {
        if (!(amount >= 0 && amount <= 1)) {
            throw new IllegalArgumentException("a tint is a number from 0 to 1, got " + amount);
        }
        return new SpaceColor(this, amount);
    }

    boolean looksLike(SpotColor other) {
        return look.equals(other.look);
    }

    @Override
    boolean usesCmyk() {
        return look instanceof SpaceColor c ? c.getSpace().usesCmyk() : look instanceof Paint.Cmyk;
    }

    @Override
    double[] white() {
        return new double[] {0};
    }

    @Override
    PdfObject toObject(Written spaces) {
        double[] full = look.components();
        PdfObject space = look instanceof SpaceColor c ? spaces.ref(c.getSpace()) : device(full.length);
        double[] white = look instanceof SpaceColor c ? c.getSpace().white() : deviceWhite(full.length);
        PdfDictionary tint = new PdfDictionary().put("FunctionType", 2).put("Domain", PdfArray.of(0, 1))
                .put("C0", reals(white)).put("C1", reals(full)).put("N", 1);
        return PdfArray.of(new PdfName("Separation"), new PdfName(name), space, tint);
    }

    @Override
    public String toString() {
        return "SpotColor[" + name + ", " + look + "]";
    }
}
