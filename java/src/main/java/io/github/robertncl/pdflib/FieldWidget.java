package io.github.robertncl.pdflib;

/**
 * Where a form field is shown.
 *
 * @param page the page (zero-based), or null if no page lists the widget
 * @param rect left, bottom, right, top; or null
 */
public record FieldWidget(Integer page, double[] rect) {
}
