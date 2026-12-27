package io.github.robertncl.pdflib;

/** A Codabar barcode (EN 798): digits and {@code - $ : / . +}, between two of the letters A to D. */
public final class Codabar extends LinearBarcode {

    private static final String CHARACTERS = "0123456789-$:/.+ABCD";
    private static final String[] PATTERNS = {
        "0000011", "0000110", "0001001", "1100000", "0010010", "1000010", "0100001", "0100100", "0110000", "1001000",
        "0001100", "0011000", "1000101", "1010001", "1010100", "0010101", "0011010", "0101001", "0001011", "0001110",
    };

    private final String text;

    /** A barcode that starts and stops with A, its wide elements 3 modules wide. */
    public Codabar(String data) {
        this(data, 'A', 'A', 3);
    }

    /**
     * A Codabar barcode.
     *
     * @param start the character before the data: A, B, C or D
     * @param stop the character after the data: A, B, C or D
     * @param wide the width of the wide elements in modules, 2 or 3
     */
    public Codabar(String data, char start, char stop, int wide) {
        checkText(data, "Codabar");
        for (int i = 0; i < data.length(); i++) {
            int value = CHARACTERS.indexOf(data.charAt(i));
            if (value < 0 || value >= 16) {
                throw new IllegalArgumentException("Codabar encodes digits and - $ : / . + only");
            }
        }
        if (start < 'A' || start > 'D' || stop < 'A' || stop > 'D') {
            throw new IllegalArgumentException("Codabar starts and stops with A, B, C or D");
        }
        checkWide(wide);
        text = data;
        String all = start + data + stop;
        for (int i = 0; i < all.length(); i++) {
            if (i > 0) {
                add("1", NORMAL);
            }
            addElements(PATTERNS[CHARACTERS.indexOf(all.charAt(i))], wide);
        }
        caption(text);
    }

    @Override
    public String getText() {
        return text;
    }
}
