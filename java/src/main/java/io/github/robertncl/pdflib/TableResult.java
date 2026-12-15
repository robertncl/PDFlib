package io.github.robertncl.pdflib;

/**
 * Where drawing a table stopped.
 *
 * @param page the page it ended on
 * @param nextRow the index of the first body row not drawn yet (the number of body rows when all are)
 * @param bottom the y coordinate of the table's bottom edge on that page
 */
public record TableResult(Page page, int nextRow, double bottom) {
}
