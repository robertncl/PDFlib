package io.github.robertncl.pdflib;

import java.util.List;

/**
 * A barcode's modules, to draw at any size: a {@link LinearBarcode} or a {@link QRCode} (ISO/IEC
 * 18004). {@link #shape} turns them into a {@link Shape} of rectangles, and {@link Page#drawBarcode}
 * fills it. Quiet zones (11 modules beside EAN and UPC, 10 beside other linear barcodes, 4 around a
 * QR Code) are not drawn: leave them clear.
 */
public abstract sealed class Barcode permits LinearBarcode, QRCode {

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

    /** The height of a symbol {@code width} points wide, if none is given. */
    double defaultHeight(double width) {
        return width;
    }

    /**
     * The dark modules as rectangles, the symbol's lower-left corner at (x, y), {@code width} by
     * {@code height} points.
     */
    public Shape shape(double x, double y, double width, double height) {
        checkExtent(width, "width");
        checkExtent(height, "height");
        Shape shape = new Shape();
        double moduleWidth = width / getColumns();
        double moduleHeight = height / getRows();
        for (int[] run : runs()) {
            shape.rect(x + run[1] * moduleWidth, y + (getRows() - 1 - run[0]) * moduleHeight,
                    run[2] * moduleWidth, moduleHeight);
        }
        return shape;
    }

    static void checkExtent(double value, String name) {
        if (!(value > 0) || value == Double.POSITIVE_INFINITY) {
            throw new IllegalArgumentException(name + " must be a positive finite number");
        }
    }
}
