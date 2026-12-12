package io.github.robertncl.pdflib;

/** A page size in points. */
public record PageSize(double width, double height) {

    public static final PageSize A3 = new PageSize(841.89, 1190.55);
    public static final PageSize A4 = new PageSize(595.28, 841.89);
    public static final PageSize A5 = new PageSize(419.53, 595.28);
    public static final PageSize LETTER = new PageSize(612, 792);
    public static final PageSize LEGAL = new PageSize(612, 1008);
}
