package io.github.robertncl.pdflib;

/** A UPC-A barcode, as on products in North America. */
public final class UPCA extends RetailBarcode {

    /** A UPC-A barcode of 11 digits, or of 12 with the check digit. */
    public UPCA(String data) {
        this(data, null);
    }

    /** The same with an add-on symbol of two or five digits. */
    public UPCA(String data, String addon) {
        super(complete(data, 12, "UPC-A"), addon);
        String digits = getDigits();
        add("111", GUARD);
        for (int i = 0; i < 6; i++) {
            digit(digits.charAt(i), 'A', i == 0 ? GUARD : NORMAL);
        }
        add("11111", GUARD);
        for (int i = 6; i < 12; i++) {
            digit(digits.charAt(i), 'C', i == 11 ? GUARD : NORMAL);
        }
        add("111", GUARD);
        addPiece(digits.substring(0, 1), -5, 7, false);
        addPiece(digits.substring(1, 6), 27.5, 35, false);
        addPiece(digits.substring(6, 11), 67.5, 35, false);
        addPiece(digits.substring(11), 100, 7, false);
        finish();
    }
}
