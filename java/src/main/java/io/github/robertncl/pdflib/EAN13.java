package io.github.robertncl.pdflib;

/** An EAN-13 barcode, as on products in shops. */
public final class EAN13 extends RetailBarcode {

    /** Which of the six left digits are in number set B, by the first digit, which is not drawn as bars. */
    private static final String[] SETS = {
        "AAAAAA", "AABABB", "AABBAB", "AABBBA", "ABAABB", "ABBAAB", "ABBBAA", "ABABAB", "ABABBA", "ABBABA"};

    /** An EAN-13 barcode of 12 digits, or of 13 with the check digit. */
    public EAN13(String data) {
        this(data, null);
    }

    /** The same with an add-on symbol of two or five digits, as on magazines and books. */
    public EAN13(String data, String addon) {
        super(complete(data, 13, "EAN-13"), addon);
        String digits = getDigits();
        String sets = SETS[digits.charAt(0) - '0'];
        add("111", GUARD);
        for (int i = 1; i < 7; i++) {
            digit(digits.charAt(i), sets.charAt(i - 1), NORMAL);
        }
        add("11111", GUARD);
        for (int i = 7; i < 13; i++) {
            digit(digits.charAt(i), 'C', NORMAL);
        }
        add("111", GUARD);
        addPiece(digits.substring(0, 1), -6, 7, false);
        addPiece(digits.substring(1, 7), 24, 42, false);
        addPiece(digits.substring(7), 71, 42, false);
        finish();
    }
}
