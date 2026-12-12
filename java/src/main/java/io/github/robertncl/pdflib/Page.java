package io.github.robertncl.pdflib;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A page of a {@link Document}. Draw on it with the {@code draw} methods, or use
 * {@link #getContent()} for direct access to the content stream.
 */
public final class Page {

    /** Horizontal alignment for {@link #drawTextBox}. */
    public enum Align { LEFT, CENTER, RIGHT }

    private final Document document;
    private final double width;
    private final double height;
    private final ContentBuilder content = new ContentBuilder();
    private final Map<String, String> fonts = new LinkedHashMap<>(); // resource name -> font name

    Page(Document document, double width, double height) {
        if (!(width > 0 && height > 0)) {
            throw new IllegalArgumentException("page width and height must be positive");
        }
        this.document = document;
        this.width = width;
        this.height = height;
    }

    public double getWidth() {
        return width;
    }

    public double getHeight() {
        return height;
    }

    public ContentBuilder getContent() {
        return content;
    }

    /** Resource names of the fonts this page uses, mapped to font names, in order of first use. */
    public Map<String, String> getFonts() {
        return Collections.unmodifiableMap(fonts);
    }

    private String fontResource(StandardFont font) {
        String resource = document.fontResource(font);
        fonts.put(resource, font.getName());
        return resource;
    }

    public double drawText(String text, double x, double y) {
        return drawText(text, x, y, "Helvetica", 12, null);
    }

    public double drawText(String text, double x, double y, String font, double size) {
        return drawText(text, x, y, font, size, null);
    }

    /**
     * Draws one line of text with its baseline starting at (x, y).
     *
     * @param color the fill color, or null for the current color (black)
     * @return the text's width in points
     */
    public double drawText(String text, double x, double y, String font, double size, Color color) {
        StandardFont f = StandardFont.of(font);
        byte[] codes = f.encode(text);
        content.saveState();
        if (color != null) {
            content.setFillRgb(color.red(), color.green(), color.blue());
        }
        content.beginText().setFont(fontResource(f), size).moveText(x, y).showText(codes).endText();
        content.restoreState();
        return f.codeWidth(codes) * size / 1000;
    }

    public double drawTextBox(String text, double x, double y, double width, String font, double size) {
        return drawTextBox(text, x, y, width, font, size, null, Align.LEFT, null);
    }

    /**
     * Draws text wrapped to {@code width} points. {@code y} is the top of the box;
     * the first baseline sits one font ascent below it. Lines break at spaces and at
     * newlines; a word wider than the box is broken between characters.
     *
     * @param leading the distance between baselines, or null for 1.2 times the size
     * @return the y coordinate of the bottom of the last line
     */
    public double drawTextBox(String text, double x, double y, double width, String font, double size,
            Double leading, Align align, Color color) {
        if (!(width > 0)) {
            throw new IllegalArgumentException("width must be positive");
        }
        StandardFont f = StandardFont.of(font);
        double lead = leading == null ? size * 1.2 : leading;
        List<byte[]> lines = f.wrap(text, size, width);
        String resource = fontResource(f);
        content.saveState();
        if (color != null) {
            content.setFillRgb(color.red(), color.green(), color.blue());
        }
        content.beginText().setFont(resource, size);
        double baseline = y - f.getAscent() * size / 1000;
        for (byte[] codes : lines) {
            double lineWidth = f.codeWidth(codes) * size / 1000;
            double offset;
            switch (align) {
                case CENTER: offset = (width - lineWidth) / 2; break;
                case RIGHT: offset = width - lineWidth; break;
                default: offset = 0.0;
            }
            content.setTextMatrix(1, 0, 0, 1, x + offset, baseline);
            if (codes.length > 0) {
                content.showText(codes);
            }
            baseline -= lead;
        }
        content.endText().restoreState();
        return baseline + lead + f.getDescent() * size / 1000;
    }

    /** Draws a straight line. {@code color} may be null for the current color (black). */
    public void drawLine(double x1, double y1, double x2, double y2, double lineWidth, Color color) {
        content.saveState().setLineWidth(lineWidth);
        if (color != null) {
            content.setStrokeRgb(color.red(), color.green(), color.blue());
        }
        content.moveTo(x1, y1).lineTo(x2, y2).stroke().restoreState();
    }

    /**
     * Draws a rectangle with its lower-left corner at (x, y). Pass a null
     * {@code stroke} for no outline and a {@code fill} color to fill it.
     */
    public void drawRect(double x, double y, double width, double height, Color stroke, Color fill, double lineWidth) {
        if (stroke == null && fill == null) {
            return;
        }
        content.saveState();
        if (stroke != null) {
            content.setLineWidth(lineWidth).setStrokeRgb(stroke.red(), stroke.green(), stroke.blue());
        }
        if (fill != null) {
            content.setFillRgb(fill.red(), fill.green(), fill.blue());
        }
        content.rectangle(x, y, width, height);
        if (stroke != null && fill != null) {
            content.fillAndStroke();
        } else if (fill != null) {
            content.fill();
        } else {
            content.stroke();
        }
        content.restoreState();
    }
}
