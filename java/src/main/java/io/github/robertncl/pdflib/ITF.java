package io.github.robertncl.pdflib;

/**
 * An Interleaved 2 of 5 barcode (ISO/IEC 16390) of an even number of digits, as on cartons: ITF-14
 * is one of 14 digits.
 */
public final class ITF extends LinearBarcode {

    private static final String[] PATTERNS = {
        "00110", "10001", "01001", "11000", "00101", "10100", "01100", "00011", "10010", "01010"};

    private final String text;

    /** A barcode of {@code data} as it is, its wide elements 3 modules wide. */
    public ITF(String data) {
        this(data, false, 3);
    }

    /**
     * An Interleaved 2 of 5 barcode.
     *
     * @param checkDigit add the check digit of GS1 numbers, so 13 digits make an ITF-14 symbol
     * @param wide the width of the wide elements in modules, 2 or 3
     */
    public ITF(String data, boolean checkDigit, int wide) {
        checkDigits(data, "Interleaved 2 of 5");
        checkWide(wide);
        text = checkDigit ? data + gs1CheckDigit(data) : data;
        if (text.length() % 2 != 0) {
            throw new IllegalArgumentException(
                    "Interleaved 2 of 5 needs an even number of digits, with the check digit if there is one");
        }
        add("1111", NORMAL);
        for (int i = 0; i < text.length(); i += 2) {
            String bars = PATTERNS[text.charAt(i) - '0'];
            String spaces = PATTERNS[text.charAt(i + 1) - '0'];
            for (int k = 0; k < 5; k++) {
                addElements("" + bars.charAt(k) + spaces.charAt(k), wide);
            }
        }
        addElements("100", wide);
        caption(text);
    }

    @Override
    public String getText() {
        return text;
    }
}
