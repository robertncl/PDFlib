package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * A barcode's modules, to draw at any size: a {@link LinearBarcode}, a {@link QRCode} (ISO/IEC
 * 18004), a {@link DataMatrix} or a {@link PDF417}. {@link #shape} turns them into a {@link Shape}
 * of rectangles, and {@link Page#drawBarcode} fills it. Quiet zones (11 modules beside EAN and UPC,
 * 10 beside other linear barcodes, 4 around a QR Code, 1 around Data Matrix, 2 around PDF417) are
 * not drawn: leave them clear.
 */
public abstract sealed class Barcode permits LinearBarcode, QRCode, DataMatrix, PDF417 {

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

    /** The dark modules of a matrix as runs. */
    static List<int[]> moduleRuns(boolean[][] modules) {
        List<int[]> runs = new ArrayList<>();
        for (int row = 0; row < modules.length; row++) {
            boolean[] line = modules[row];
            int column = 0;
            while (column < line.length) {
                int start = column;
                while (column < line.length && line[column]) {
                    column++;
                }
                if (column > start) {
                    runs.add(new int[] {row, start, column - start});
                } else {
                    column++;
                }
            }
        }
        return runs;
    }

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
