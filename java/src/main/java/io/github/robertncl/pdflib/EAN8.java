package io.github.robertncl.pdflib;

/** An EAN-8 barcode, as on small products in shops. */
public final class EAN8 extends RetailBarcode {

    /** An EAN-8 barcode of 7 digits, or of 8 with the check digit. */
    public EAN8(String data) {
        this(data, null);
    }

    /** The same with an add-on symbol of two or five digits. */
    public EAN8(String data, String addon) {
        super(complete(data, 8, "EAN-8"), addon);
        String digits = getDigits();
        add("111", GUARD);
        for (int i = 0; i < 4; i++) {
            digit(digits.charAt(i), 'A', NORMAL);
        }
        add("11111", GUARD);
        for (int i = 4; i < 8; i++) {
            digit(digits.charAt(i), 'C', NORMAL);
        }
        add("111", GUARD);
        addPiece(digits.substring(0, 4), 17, 28, false);
        addPiece(digits.substring(4), 50, 28, false);
        finish();
    }

    @Override
    double defaultHeight(double width) {
        return 55 * width / getColumns();
    }
}
