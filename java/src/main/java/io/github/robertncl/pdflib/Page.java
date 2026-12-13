package io.github.robertncl.pdflib;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A page of a {@link Document}. Draw on it with the {@code draw} methods, or use
 * {@link #getContent()} for direct access to the content stream.
 */
public class Page {

    /** Horizontal alignment for {@link #drawTextBox}. */
    public enum Align { LEFT, CENTER, RIGHT }

    private final PageOwner document;
    private final double width;
    private final double height;
    private final ContentBuilder content = new ContentBuilder();
    private final Map<String, Font> fonts = new LinkedHashMap<>(); // resource name -> font
    private final Map<String, Image> images = new LinkedHashMap<>(); // resource name -> image
    private final List<Link> links = new java.util.ArrayList<>();

    /** A link annotation (12.5.6.5): a URI, or a page of the document and the top of the view. */
    record Link(double[] rect, String uri, Page target, Double top) {
    }

    Page(PageOwner document, double width, double height) {
        if (!(width > 0 && height > 0)) {
            throw new IllegalArgumentException("page width and height must be positive");
        }
        this.document = document;
        this.width = width;
        this.height = height;
    }

    /** The document this page belongs to, or null for a page of an {@link Editor}. */
    public Document getDocument() {
        return document instanceof Document d ? d : null;
    }

    PageOwner owner() {
        return document;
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
        Map<String, String> names = new LinkedHashMap<>();
        fonts.forEach((resource, font) -> names.put(resource, font.getName()));
        return Collections.unmodifiableMap(names);
    }

    /** Resource names of the fonts this page uses, mapped to the fonts. */
    Map<String, Font> fontMap() {
        return fonts;
    }

    /** Resource names of the images this page uses, in order of first use. */
    public Map<String, Image> getImages() {
        return Collections.unmodifiableMap(images);
    }

    private String fontResource(Font font, String text) {
        String resource = document.fontResource(font, text);
        fonts.put(resource, font);
        return resource;
    }

    List<Link> getLinks() {
        return links;
    }

    /**
     * Makes the rectangle with its lower left corner at (x, y) a link that opens {@code uri}, such
     * as a web address (a URI action, 12.6.4.7). The rectangle is not drawn; draw text or a shape
     * there to show it.
     */
    public void addLink(double x, double y, double width, double height, String uri) {
        if (uri == null || uri.isEmpty() || !uri.chars().allMatch(c -> c >= 0x20 && c <= 0x7E)) {
            throw new IllegalArgumentException("a link's URI is printable ASCII; percent-encode other characters");
        }
        links.add(new Link(linkRect(x, y, width, height), uri, null, null));
    }

    public void addPageLink(double x, double y, double width, double height, Page target) {
        addPageLink(x, y, width, height, target, null);
    }

    /**
     * Makes the rectangle with its lower left corner at (x, y) a link to a page of this document.
     * With {@code top}, the view opens with that height of the page at its top edge; with null,
     * the whole page shows.
     */
    public void addPageLink(double x, double y, double width, double height, Page target, Double top) {
        document.checkPage(target);
        double[] rect = linkRect(x, y, width, height);
        links.add(new Link(rect, null, target, Document.checkTop(top)));
    }

    private static double[] linkRect(double x, double y, double width, double height) {
        if (!(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(width) && Double.isFinite(height)
                && width > 0 && height > 0)) {
            throw new IllegalArgumentException("a link needs a finite position and a positive width and height");
        }
        return new double[] {x, y, x + width, y + height};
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
        return drawText(text, x, y, StandardFont.of(font), size, color);
    }

    public double drawText(String text, double x, double y, Font font, double size) {
        return drawText(text, x, y, font, size, null);
    }

    /**
     * Draws one line of text with its baseline starting at (x, y), in a standard font or a
     * {@link TrueTypeFont}.
     *
     * @param color the fill color, or null for the current color (black)
     * @return the text's width in points
     */
    public double drawText(String text, double x, double y, Font font, double size, Color color) {
        checkSize(size);
        Font f = java.util.Objects.requireNonNull(font, "font");
        byte[] codes = f.encode(text);
        content.saveState();
        if (color != null) {
            content.setFillRgb(color.red(), color.green(), color.blue());
        }
        content.beginText().setFont(fontResource(f, text), size).moveText(x, y).showText(codes).endText();
        content.restoreState();
        return f.codeWidth(codes) * size / 1000;
    }

    private static void checkSize(double size) {
        if (!(Double.isFinite(size) && size > 0)) {
            throw new IllegalArgumentException("font size must be a positive finite number, got " + size);
        }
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
        return drawTextBox(text, x, y, width, StandardFont.of(font), size, leading, align, color);
    }

    public double drawTextBox(String text, double x, double y, double width, Font font, double size) {
        return drawTextBox(text, x, y, width, font, size, null, Align.LEFT, null);
    }

    /** As {@link #drawTextBox(String, double, double, double, String, double, Double, Align, Color)}, in any font. */
    public double drawTextBox(String text, double x, double y, double width, Font font, double size,
            Double leading, Align align, Color color) {
        if (!(width > 0)) {
            throw new IllegalArgumentException("width must be positive");
        }
        checkSize(size);
        Font f = java.util.Objects.requireNonNull(font, "font");
        double lead = leading == null ? size * 1.2 : leading;
        List<byte[]> lines = f.wrap(text, size, width);
        String resource = fontResource(f, text);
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

    /** Draws {@code image} at (x, y), one point per pixel. */
    public void drawImage(Image image, double x, double y) {
        drawImage(image, x, y, null, null);
    }

    /**
     * Draws {@code image} with its lower-left corner at (x, y). With a null width and
     * height, each pixel is one point; with only one of them null, it follows from the
     * image's aspect ratio. An image drawn several times, on any pages, is stored once.
     */
    public void drawImage(Image image, double x, double y, Double width, Double height) {
        double w;
        double h;
        if (width == null && height == null) {
            w = image.getWidth();
            h = image.getHeight();
        } else if (width == null) {
            h = height;
            w = h * image.getWidth() / image.getHeight();
        } else if (height == null) {
            w = width;
            h = w * image.getHeight() / image.getWidth();
        } else {
            w = width;
            h = height;
        }
        if (!(w > 0 && h > 0)) {
            throw new IllegalArgumentException("image width and height must be positive");
        }
        String resource = document.imageResource(image);
        images.put(resource, image);
        content.saveState().transform(w, 0, 0, h, x, y).drawXObject(resource).restoreState();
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
