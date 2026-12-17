package io.github.robertncl.pdflib;

/** The page boxes besides the media box (ISO 32000-1, 14.11.2). */
public enum PageBox {
    /** The region shown and printed. */
    CROP("CropBox"),
    /** The region to clip to in production, with bleed. */
    BLEED("BleedBox"),
    /** The finished page after trimming. */
    TRIM("TrimBox"),
    /** The page's meaningful content. */
    ART("ArtBox");

    final String key;

    PageBox(String key) {
        this.key = key;
    }
}
