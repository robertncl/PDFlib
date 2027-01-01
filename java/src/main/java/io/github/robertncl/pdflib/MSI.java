package io.github.robertncl.pdflib;

/** An MSI barcode (Modified Plessey) of digits, as on shelves in shops. */
public final class MSI extends LinearBarcode {

    private final String text;

    /** A barcode of {@code data} as it is, without a check digit. */
    public MSI(String data) {
        this(data, 0);
    }

    /**
     * An MSI barcode.
     *
     * @param checkDigits add no check digit (0), one (modulo 10) or two (modulo 10 twice): the reader has to be set
     *     to expect them
     */
    public MSI(String data, int checkDigits) {
        checkDigits(data, "MSI");
        if (checkDigits < 0 || checkDigits > 2) {
            throw new IllegalArgumentException("check_digits must be 0, 1 or 2");
        }
        String all = data;
        for (int i = 0; i < checkDigits; i++) {
            all += checkDigit(all);
        }
        text = all;
        // A bit is a narrow bar and a wide space (0), or a wide bar and a narrow space (1).
        add("21", NORMAL);
        for (int i = 0; i < text.length(); i++) {
            for (int bit = 8; bit > 0; bit >>= 1) {
                add((text.charAt(i) - '0' & bit) != 0 ? "21" : "12", NORMAL);
            }
        }
        add("121", NORMAL);
        caption(text);
    }

    @Override
    public String getText() {
        return text;
    }

    /** Luhn's check digit: every second digit from the last one on is doubled, and its digits added. */
    private static char checkDigit(String digits) {
        int total = 0;
        for (int i = 0; i < digits.length(); i++) {
            int d = (digits.charAt(digits.length() - 1 - i) - '0') * (i % 2 == 0 ? 2 : 1);
            total += d > 9 ? d - 9 : d;
        }
        return (char) ('0' + (10 - total % 10) % 10);
    }
}
