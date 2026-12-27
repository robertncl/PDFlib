package io.github.robertncl.pdflib;

/** What the barcodes on products in shops share: EAN and UPC (ISO/IEC 15420), with an add-on symbol if there is one. */
public abstract sealed class RetailBarcode extends LinearBarcode permits EAN13, EAN8, UPCA, UPCE {

    /**
     * The widths of space, bar, space, bar of each digit in number set A (ISO/IEC 15420, table 1).
     * Set B is the same backwards, and set C the same with bars and spaces exchanged.
     */
    private static final String[] SET_A = {"3211", "2221", "2122", "1411", "1132", "1231", "1114", "1312", "1213", "3112"};
    private static final String[] ADDON2_SETS = {"AA", "AB", "BA", "BB"};
    private static final String[] ADDON5_SETS = {
        "BBAAA", "BABAA", "BAABA", "BAAAB", "ABBAA", "AABBA", "AAABB", "ABABA", "ABAAB", "AABAB"};
    /** Modules between a symbol and its add-on, as a width: 7 to 12 are allowed. */
    private static final String ADDON_GAP = "9";

    private final String digits;
    private final String addon;

    RetailBarcode(String digits, String addon) {
        if (addon != null && (addon.length() != 2 && addon.length() != 5 || !isDigits(addon))) {
            throw new IllegalArgumentException("an add-on is a string of 2 or 5 digits");
        }
        this.digits = digits;
        this.addon = addon;
    }

    /** The digits of the symbol, with the check digit. */
    public final String getDigits() {
        return digits;
    }

    /** The digits of the add-on symbol, or null. */
    public final String getAddon() {
        return addon;
    }

    @Override
    public final String getText() {
        return addon == null ? digits : digits + " " + addon;
    }

    /** {@code data} with its check digit, which is added or checked. */
    static String complete(String data, int length, String name) {
        checkDigits(data, name);
        if (data.length() != length - 1 && data.length() != length) {
            throw new IllegalArgumentException(
                    name + " needs " + (length - 1) + " digits, or " + length + " with the check digit");
        }
        String number = data.substring(0, length - 1);
        char check = gs1CheckDigit(number);
        if (data.length() == length && data.charAt(length - 1) != check) {
            throw new IllegalArgumentException("the check digit of " + data + " should be " + check);
        }
        return number + check;
    }

    final void digit(char digit, char set, int reach) {
        String widths = SET_A[digit - '0'];
        add(set == 'B' ? new StringBuilder(widths).reverse().toString() : widths, reach);
    }

    /** Adds the add-on symbol of two or five digits, if there is one. */
    final void finish() {
        if (addon == null) {
            return;
        }
        add(ADDON_GAP, ADDON);
        int start = getColumns();
        add("112", ADDON);
        String sets;
        if (addon.length() == 2) {
            sets = ADDON2_SETS[Integer.parseInt(addon) % 4];
        } else {
            int odd = addon.charAt(0) + addon.charAt(2) + addon.charAt(4) - 3 * '0';
            int even = addon.charAt(1) + addon.charAt(3) - 2 * '0';
            sets = ADDON5_SETS[(3 * odd + 9 * even) % 10];
        }
        for (int i = 0; i < addon.length(); i++) {
            if (i > 0) {
                add("11", ADDON);
            }
            digit(addon.charAt(i), sets.charAt(i), ADDON);
        }
        addPiece(addon, (start + getColumns()) / 2.0, getColumns() - start, true);
    }

    @Override
    double defaultHeight(double width) {
        return 70 * width / getColumns();
    }

    @Override
    final double defaultSize(double width) {
        return 11 * width / getColumns();
    }
}
