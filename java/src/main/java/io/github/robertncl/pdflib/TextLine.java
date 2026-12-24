package io.github.robertncl.pdflib;

import java.util.List;

/**
 * One line of text in a font, ready to draw.
 *
 * <p>{@code codes} are its character codes, from left to right, and {@code width} its width, in
 * thousandths of the font size. {@code glyphs} has each glyph with the text it stands for, if the
 * text is complex; it is empty for simple text.
 */
final class TextLine {

    /**
     * What is shown together: its rise, what it says if its glyphs do not tell (a digit, then the
     * text), and its codes ({@code byte[]}) with the adjustments between them.
     */
    record Part(long rise, String said, List<Object> items) {
    }

    final byte[] codes;
    final long width;
    final List<Layout.Shaped> glyphs;
    final List<Part> parts;

    TextLine(byte[] codes, long width, List<Part> parts, List<Layout.Shaped> glyphs) {
        this.codes = codes;
        this.width = width;
        this.parts = parts;
        this.glyphs = glyphs;
    }

    static TextLine simple(Font font, byte[] codes) {
        return new TextLine(codes, font.codeWidth(codes),
                codes.length > 0 ? List.of(new Part(0, "", font.kerned(codes))) : List.of(), List.of());
    }

    /** Shows the line at the text position; nothing for an empty line. */
    void show(ContentBuilder c, double size) {
        long rise = 0;
        String said = "";
        for (Part part : parts) {
            if (!part.said().equals(said)) {
                if (!said.isEmpty()) {
                    c.endMarkedContent();
                }
                if (!part.said().isEmpty()) {
                    c.beginActualText(part.said().substring(1));
                }
                said = part.said();
            }
            if (part.rise() != rise) {
                c.setTextRise(part.rise() * size / 1000);
                rise = part.rise();
            }
            c.showKerned(part.items());
        }
        if (!said.isEmpty()) {
            c.endMarkedContent();
        }
        if (rise != 0) {
            c.setTextRise(0);
        }
    }
}
