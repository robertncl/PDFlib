package io.github.robertncl.pdflib;

import java.util.List;

/**
 * Options for a new form field; see the {@code add} methods of {@link Page} for fields. Each
 * setter returns this, so they chain: {@code new FieldOptions().multiline(true).size(10)}.
 */
public final class FieldOptions {

    Font font = StandardFont.of("Helvetica");
    String tooltip;
    double size = 12;
    Color color = Color.BLACK;
    Page.Align align = Page.Align.LEFT;
    boolean multiline;
    boolean password;
    int maxLength;
    Color border = Color.BLACK;
    Color background;
    boolean readOnly;
    boolean required;
    boolean editable;
    boolean multiple;
    List<String> chosen = List.of();
    boolean comb;
    FieldScripts scripts;

    /** One of the standard 14 fonts, for the text of a text field or a choice; Helvetica by default. */
    public FieldOptions font(String font) {
        this.font = StandardFont.of(font);
        return this;
    }

    /**
     * The font for the text of a text field or a choice. A {@link TrueTypeFont} is embedded with the
     * characters of the value and, for people to type, those of Latin-1.
     */
    public FieldOptions font(Font font) {
        this.font = java.util.Objects.requireNonNull(font, "font");
        return this;
    }

    /** Describes the field to people, also those who cannot see it (TU); null for none. */
    public FieldOptions tooltip(String tooltip) {
        this.tooltip = tooltip;
        return this;
    }

    /** The font size; 0 fits single-line text to the field. 12 by default. */
    public FieldOptions size(double size) {
        this.size = size;
        return this;
    }

    /** The color of the text, check mark or radio dot; black by default. */
    public FieldOptions color(Color color) {
        this.color = color;
        return this;
    }

    public FieldOptions align(Page.Align align) {
        this.align = align;
        return this;
    }

    /** A text field that takes several lines, wrapped to its width. */
    public FieldOptions multiline(boolean multiline) {
        this.multiline = multiline;
        return this;
    }

    /** A text field whose text is shown as asterisks. */
    public FieldOptions password(boolean password) {
        this.password = password;
        return this;
    }

    /** The most characters a text field takes; 0 for no limit. */
    public FieldOptions maxLength(int maxLength) {
        this.maxLength = maxLength;
        return this;
    }

    /** The color of the field's border, or null for none; black by default. */
    public FieldOptions border(Color border) {
        this.border = border;
        return this;
    }

    /** The color of the field's background, or null for none (the default). */
    public FieldOptions background(Color background) {
        this.background = background;
        return this;
    }

    public FieldOptions readOnly(boolean readOnly) {
        this.readOnly = readOnly;
        return this;
    }

    public FieldOptions required(boolean required) {
        this.required = required;
        return this;
    }

    /** A combo box that also takes a value that is not one of its options. */
    public FieldOptions editable(boolean editable) {
        this.editable = editable;
        return this;
    }

    /** A list box in which any number of options can be chosen. */
    public FieldOptions multiple(boolean multiple) {
        this.multiple = multiple;
        return this;
    }

    /** The options chosen at first in a list box that takes several; its {@code value} is then null. */
    public FieldOptions chosen(List<String> chosen) {
        this.chosen = List.copyOf(chosen);
        return this;
    }

    /** A text field divided into {@link #maxLength} cells of the same width, one for each character. */
    public FieldOptions comb(boolean comb) {
        this.comb = comb;
        return this;
    }

    /**
     * Scripts of a text field or combo box: they show a number or a date in some way, limit the value, or
     * calculate it. Null for none.
     */
    public FieldOptions scripts(FieldScripts scripts) {
        this.scripts = scripts;
        return this;
    }
}
