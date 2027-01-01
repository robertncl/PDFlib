package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * The barcodes of the United States Postal Service with bars of two heights that stand on one line: {@link POSTNET}
 * and {@link PLANET}. They are written from USPS's description of them (Domestic Mail Manual, 708.4). USPS sorts
 * mail by the Intelligent Mail barcode today.
 */
public abstract sealed class PostalBarcode extends Barcode permits POSTNET, PLANET {

    /** Which of a digit's five bars are tall in POSTNET; in PLANET these are the short ones. */
    private static final String[] TALL = {
        "11000", "00011", "00101", "00110", "01001", "01010", "01100", "10001", "10010", "10100"};
    // 22 bars an inch, 0.020 inch wide and 0.125 or 0.050 inch tall.
    private static final int BAR = 4;
    private static final int PITCH = 9;
    private static final int ROWS = 5;
    private static final int SHORT = 2;
    private static final double NOMINAL_HEIGHT = 24.75; // in modules of the width, of which 198 are an inch

    private final String text;
    private final boolean[] tall;

    PostalBarcode(String data, String name, List<Integer> lengths, char tallMark) {
        LinearBarcode.checkDigits(data, name);
        if (lengths.contains(data.length())) {
            text = data + checkDigit(data);
        } else if (lengths.contains(data.length() - 1)) {
            char check = checkDigit(data.substring(0, data.length() - 1));
            if (data.charAt(data.length() - 1) != check) {
                throw new IllegalArgumentException("the check digit of " + data + " should be " + check);
            }
            text = data;
        } else {
            StringBuilder counts = new StringBuilder();
            for (int i = 0; i < lengths.size(); i++) {
                counts.append(i == 0 ? "" : i == lengths.size() - 1 ? " or " : ", ").append(lengths.get(i));
            }
            throw new IllegalArgumentException(
                    name + " needs " + counts + " digits, or one more with the check digit");
        }
        tall = new boolean[5 * text.length() + 2];
        tall[0] = true;
        for (int i = 0; i < 5 * text.length(); i++) {
            tall[i + 1] = TALL[text.charAt(i / 5) - '0'].charAt(i % 5) == tallMark;
        }
        tall[tall.length - 1] = true;
    }

    /** What makes the sum of all digits a multiple of 10. */
    private static char checkDigit(String digits) {
        int total = 0;
        for (int i = 0; i < digits.length(); i++) {
            total += digits.charAt(i) - '0';
        }
        return (char) ('0' + (10 - total % 10) % 10);
    }

    /** For each bar whether it is a tall one. */
    public final boolean[] getTall() {
        return tall.clone();
    }

    @Override
    public final String getText() {
        return text;
    }

    @Override
    public final int getColumns() {
        return (tall.length - 1) * PITCH + BAR;
    }

    @Override
    public final int getRows() {
        return ROWS;
    }

    @Override
    final List<int[]> runs() {
        List<int[]> runs = new ArrayList<>();
        for (int row = 0; row < ROWS; row++) {
            for (int i = 0; i < tall.length; i++) {
                if (tall[i] || row >= ROWS - SHORT) {
                    runs.add(new int[] {row, i * PITCH, BAR});
                }
            }
        }
        return runs;
    }

    @Override
    final List<int[]> blocks() {
        List<int[]> blocks = new ArrayList<>();
        for (int i = 0; i < tall.length; i++) {
            blocks.add(new int[] {tall[i] ? 0 : ROWS - SHORT, i * PITCH, BAR, tall[i] ? ROWS : SHORT});
        }
        return blocks;
    }

    @Override
    final double defaultHeight(double width) {
        return NOMINAL_HEIGHT * width / getColumns();
    }
}
