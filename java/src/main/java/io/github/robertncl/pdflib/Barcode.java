package io.github.robertncl.pdflib;

import java.util.List;

/**
 * A barcode's modules, to draw at any size: Code 128 (ISO/IEC 15417) or QR Code (ISO/IEC 18004).
 * {@link #shape} turns them into a {@link Shape} of rectangles, and {@link Page#drawBarcode} fills
 * it. Quiet zones (10 modules beside a Code 128 symbol, 4 around a QR Code) are not drawn: leave
 * them clear.
 */
public abstract sealed class Barcode permits Code128, QRCode {

    Barcode() {
    }

    /** What the barcode says, as text: the alternate description when it is tagged. */
    public abstract String getText();

    /** The symbol's width in modules. */
    public abstract int getColumns();

    /** The symbol's height in modules (1 for a linear barcode). */
    public abstract int getRows();

    /** The dark modules as runs: row from the top, first column, length. */
    abstract List<int[]> runs();

    /**
     * The dark modules as rectangles, the symbol's lower-left corner at (x, y), {@code width} by
     * {@code height} points.
     */
    public Shape shape(double x, double y, double width, double height) {
        if (!(width > 0) || width == Double.POSITIVE_INFINITY) {
            throw new IllegalArgumentException("width must be a positive finite number");
        }
        if (!(height > 0) || height == Double.POSITIVE_INFINITY) {
            throw new IllegalArgumentException("height must be a positive finite number");
        }
        Shape shape = new Shape();
        double moduleWidth = width / getColumns();
        double moduleHeight = height / getRows();
        for (int[] run : runs()) {
            shape.rect(x + run[1] * moduleWidth, y + (getRows() - 1 - run[0]) * moduleHeight,
                    run[2] * moduleWidth, moduleHeight);
        }
        return shape;
    }
}
