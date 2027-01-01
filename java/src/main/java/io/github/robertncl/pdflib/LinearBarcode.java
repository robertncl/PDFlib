package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * A barcode of one row: bars and spaces of different widths, all whole numbers of modules. {@link
 * Page#drawBarcode(Barcode, double, double, double, Double, Paint, String, Font, Double)} writes its
 * text below the bars.
 */
public abstract sealed class LinearBarcode extends Barcode
        permits Code128, RetailBarcode, Code39, ITF, Codabar, MSI {

    /** How far a bar reaches when there is text: guards go down into it. */
    static final int NORMAL = 0;
    static final int GUARD = 1;
    static final int ADDON = 2;
    static final int MAX_LENGTH = 10000;

    /** Text to write: what, the column of its center, the columns it has room in, and whether it goes above the bars. */
    record Piece(String text, double center, int columns, boolean above) {
    }

    private final List<int[]> elements = new ArrayList<>(); // width and reach; bars and spaces, from a bar
    private final List<Piece> pieces = new ArrayList<>();
    private int columns;

    LinearBarcode() {
    }

    final void add(String widths, int reach) {
        for (int i = 0; i < widths.length(); i++) {
            int w = widths.charAt(i) - '0';
            elements.add(new int[] {w, reach});
            columns += w;
        }
    }

    /** Adds narrow (0) and wide (1) elements. */
    final void addElements(String pattern, int wide) {
        add(pattern.replace('1', 'w').replace('0', '1').replace('w', (char) ('0' + wide)), NORMAL);
    }

    final void addPiece(String text, double center, int columns, boolean above) {
        pieces.add(new Piece(text, center, columns, above));
    }

    /** The whole text in the middle; what cannot be written is a space. */
    final void caption(String text) {
        StringBuilder written = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            written.append(c >= 32 && c < 127 ? c : ' ');
        }
        addPiece(written.toString(), columns / 2.0, columns, false);
    }

    final List<Piece> pieces() {
        return pieces;
    }

    /** The widths of the bars and spaces, alternately, from a bar, in modules. */
    public final int[] getWidths() {
        return elements.stream().mapToInt(e -> e[0]).toArray();
    }

    @Override
    public final int getColumns() {
        return columns;
    }

    @Override
    public final int getRows() {
        return 1;
    }

    @Override
    final List<int[]> runs() {
        List<int[]> runs = new ArrayList<>();
        for (int[] bar : bars()) {
            runs.add(new int[] {0, bar[0], bar[1]});
        }
        return runs;
    }

    /** Each bar: its first column, its width and its reach. */
    private List<int[]> bars() {
        List<int[]> bars = new ArrayList<>();
        int column = 0;
        for (int i = 0; i < elements.size(); i++) {
            int[] e = elements.get(i);
            if (i % 2 == 0) {
                bars.add(new int[] {column, e[0], e[1]});
            }
            column += e[0];
        }
        return bars;
    }

    @Override
    double defaultHeight(double width) {
        return Math.max(0.15 * width, 18);
    }

    /** The font size of the text, if none is given and there is room for it. */
    double defaultSize(double width) {
        return 10;
    }

    /** The bars with {@code room} points left for the text: below them, and above those of an add-on. */
    final Shape shapeAboveText(double x, double y, double width, double height, double room) {
        double module = width / columns;
        Shape shape = new Shape();
        for (int[] bar : bars()) {
            double bottom = y + room;
            double top = y + height;
            if (bar[2] != NORMAL) {
                bottom -= Math.min(5 * module, room);
            }
            if (bar[2] == ADDON) {
                top -= room;
            }
            shape.rect(x + bar[0] * module, bottom, bar[1] * module, top - bottom);
        }
        return shape;
    }

    static boolean isDigits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    static void checkDigits(String data, String name) {
        if (data == null || data.isEmpty() || !isDigits(data)) {
            throw new IllegalArgumentException(name + " encodes digits only");
        }
        if (data.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(name + " data is limited to 10,000 characters");
        }
    }

    static void checkText(String data, String name) {
        if (data == null || data.isEmpty()) {
            throw new IllegalArgumentException(name + " needs at least one character");
        }
        if (data.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(name + " data is limited to 10,000 characters");
        }
    }

    static void checkWide(int wide) {
        if (wide != 2 && wide != 3) {
            throw new IllegalArgumentException("wide must be 2 or 3 modules");
        }
    }

    /** The check digit of all GS1 numbers: weights 3 and 1 from the right, modulo 10. */
    static char gs1CheckDigit(String digits) {
        int total = 0;
        for (int i = 0; i < digits.length(); i++) {
            total += (digits.charAt(digits.length() - 1 - i) - '0') * (i % 2 == 0 ? 3 : 1);
        }
        return (char) ('0' + (10 - total % 10) % 10);
    }
}
