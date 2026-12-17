package io.github.robertncl.pdflib;

/** How a range of page labels numbers its pages (ISO 32000-1, 12.4.2, Table 159). */
public enum PageLabelStyle {
    /** 1, 2, 3. */
    DECIMAL("D"),
    /** i, ii, iii. */
    LOWER_ROMAN("r"),
    /** I, II, III. */
    UPPER_ROMAN("R"),
    /** a to z, then aa to zz, and so on. */
    LOWER_LETTERS("a"),
    /** A to Z, then AA to ZZ, and so on. */
    UPPER_LETTERS("A");

    final String code;

    PageLabelStyle(String code) {
        this.code = code;
    }

    static PageLabelStyle of(String code) {
        for (PageLabelStyle style : values()) {
            if (style.code.equals(code)) {
                return style;
            }
        }
        return null;
    }
}
