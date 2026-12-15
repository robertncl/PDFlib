package io.github.robertncl.pdflib;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Options for {@link Document#addHtml(String, HtmlOptions)}: the page size and margins, the
 * default font, TrueType font families, where images come from, and whether headings become
 * bookmarks.
 */
public final class HtmlOptions {
    double width = PageSize.A4.width();
    double height = PageSize.A4.height();
    double[] margins = {54, 54, 54, 54};
    String font = "Helvetica";
    double size = 12;
    final Map<String, TrueTypeFont[]> fonts = new LinkedHashMap<>();
    Path baseDirectory;
    boolean bookmarks = true;

    /** The page size in points (A4 by default). */
    public HtmlOptions pageSize(double width, double height) {
        this.width = width;
        this.height = height;
        return this;
    }

    /** The same page margin on every side, in points (54 by default). */
    public HtmlOptions margin(double margin) {
        return margins(margin, margin, margin, margin);
    }

    public HtmlOptions margins(double top, double right, double bottom, double left) {
        this.margins = new double[] {top, right, bottom, left};
        return this;
    }

    /**
     * The default font family: {@code Helvetica}, {@code Times} or {@code Courier} (or
     * {@code sans-serif}, {@code serif}, {@code monospace}), or a family added with
     * {@link #addFont}.
     */
    public HtmlOptions font(String family) {
        this.font = Objects.requireNonNull(family, "family");
        return this;
    }

    /** The default font size in points (12 by default). */
    public HtmlOptions size(double size) {
        this.size = size;
        return this;
    }

    /** A TrueType font for a family name, as CSS {@code font-family} gives it. */
    public HtmlOptions addFont(String family, TrueTypeFont regular) {
        return addFont(family, regular, null, null, null);
    }

    /** A TrueType font family: regular, bold, italic and bold italic; null for a missing one. */
    public HtmlOptions addFont(String family, TrueTypeFont regular, TrueTypeFont bold, TrueTypeFont italic,
            TrueTypeFont boldItalic) {
        Objects.requireNonNull(family, "family");
        Objects.requireNonNull(regular, "regular");
        fonts.put(family, new TrueTypeFont[] {regular, bold, italic, boldItalic});
        return this;
    }

    /**
     * The folder images may come from: {@code img} paths are relative to it, and never lead
     * outside it. Without one, only {@code data:} URIs are read. Nothing is fetched over a network.
     */
    public HtmlOptions baseDirectory(Path directory) {
        this.baseDirectory = directory;
        return this;
    }

    /** Whether headings become bookmarks (true by default). */
    public HtmlOptions bookmarks(boolean bookmarks) {
        this.bookmarks = bookmarks;
        return this;
    }
}
