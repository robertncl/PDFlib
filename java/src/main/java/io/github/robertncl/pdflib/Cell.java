package io.github.robertncl.pdflib;

/**
 * A cell of a {@link Table}: its text, the columns and rows it spans, and its own style, where it
 * differs from the row's and the table's (null means: as the table says). A cell that spans more rows
 * than there are ends with the header rows, or with the table. Setters return this cell, so calls can
 * be chained.
 */
public final class Cell {

    final String text;
    int colspan = 1;
    int rowspan = 1;
    Font font;
    Double size;
    Color color;
    Color background;
    Page.Align align;
    Page.VAlign valign;
    int base = -1; // the direction of its text, as for Paragraph

    public Cell(String text) {
        this.text = java.util.Objects.requireNonNull(text, "text");
    }

    public Cell colspan(int columns) {
        if (columns < 1) {
            throw new IllegalArgumentException("colspan is a positive whole number");
        }
        this.colspan = columns;
        return this;
    }

    public Cell rowspan(int rows) {
        if (rows < 1) {
            throw new IllegalArgumentException("rowspan is a positive whole number");
        }
        this.rowspan = rows;
        return this;
    }

    /** A standard font, by name. */
    public Cell font(String name) {
        this.font = StandardFont.of(name);
        return this;
    }

    public Cell font(Font font) {
        this.font = java.util.Objects.requireNonNull(font, "font");
        return this;
    }

    public Cell size(double size) {
        this.size = Table.positive(size, "size", false);
        return this;
    }

    public Cell color(Color color) {
        this.color = color;
        return this;
    }

    public Cell background(Color background) {
        this.background = background;
        return this;
    }

    public Cell align(Page.Align align) {
        this.align = align;
        return this;
    }

    public Cell valign(Page.VAlign valign) {
        this.valign = valign;
        return this;
    }
}
