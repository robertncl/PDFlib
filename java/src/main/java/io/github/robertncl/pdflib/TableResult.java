package io.github.robertncl.pdflib;

import java.util.List;
import java.util.Objects;

/**
 * Where drawing a table stopped: the page it ended on, the index of the first body row not drawn
 * yet, or not drawn whole (the number of body rows when all are), and the y coordinate of the
 * table's bottom edge on that page. Pass it to {@link Page#drawTable(Table, double, double, double,
 * double, TableResult, boolean)} to go on from there, with the rest of a row that was split.
 */
public final class TableResult {

    private final Page page;
    private final int nextRow;
    private final double bottom;
    private final List<Done> done;

    /** A cell that goes on: its row, its index there, and how many of its lines are drawn. */
    record Done(int row, int index, int lines) {
    }

    /** A result without a split row. */
    public TableResult(Page page, int nextRow, double bottom) {
        this(page, nextRow, bottom, List.of());
    }

    TableResult(Page page, int nextRow, double bottom, List<Done> done) {
        this.page = page;
        this.nextRow = nextRow;
        this.bottom = bottom;
        this.done = done;
    }

    /** The page drawing ended on. */
    public Page page() {
        return page;
    }

    /** The index of the first body row not drawn yet, or not drawn whole. */
    public int nextRow() {
        return nextRow;
    }

    /** The y coordinate of the table's bottom edge on the page. */
    public double bottom() {
        return bottom;
    }

    /** Whether the row {@link #nextRow()} was split: part of it is drawn. */
    public boolean isSplit() {
        return done.stream().anyMatch(d -> d.row() == nextRow);
    }

    List<Done> done() {
        return done;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof TableResult r && r.page == page && r.nextRow == nextRow
                && Double.compare(r.bottom, bottom) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(System.identityHashCode(page), nextRow, bottom);
    }

    @Override
    public String toString() {
        return "TableResult[nextRow=" + nextRow + ", bottom=" + bottom + (isSplit() ? ", split" : "") + "]";
    }
}
