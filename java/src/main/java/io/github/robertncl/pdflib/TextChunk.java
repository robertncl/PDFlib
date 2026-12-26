package io.github.robertncl.pdflib;

/**
 * A run of text as placed on a page, in default user space (points). In lines from top to bottom,
 * the points are in the middle of the line: where the first glyph starts, and where the last one ends.
 *
 * @param text the characters from left to right, so right-to-left text starts with its end
 * @param x where the first glyph's baseline starts
 * @param y where the first glyph's baseline starts
 * @param endX where the last glyph's advance ends
 * @param endY where the last glyph's advance ends
 * @param size the font size as it appears on the page; that of a Type 3 font may be a guess from its glyphs
 * @param spaceWidth the width of a space in the chunk's font, on the page
 */
public record TextChunk(String text, double x, double y, double endX, double endY, double size, double spaceWidth) {

    /**
     * How much room before the chunk stands for a space: half as much as a space has, but no more than an eighth
     * of the size, as the font may have wide spaces, or another glyph where the space should be.
     */
    double gap() {
        return Math.min(spaceWidth * 0.5, size * 0.125);
    }
}
