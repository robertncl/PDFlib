package io.github.robertncl.pdflib;

/**
 * A button of a radio group; see {@link Page#addRadioGroup}.
 *
 * @param value the button's value: the group's value when it is on; not {@code "Off"}
 * @param x the left of the button
 * @param y the bottom of the button
 */
public record RadioButton(String value, double x, double y) {
}
