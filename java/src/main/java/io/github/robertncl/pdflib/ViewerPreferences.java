package io.github.robertncl.pdflib;

import java.util.List;

/**
 * How a viewer should show the document (ISO 32000-1, 12.2, Table 150). Settings left false or
 * null are not written, so the viewer's defaults apply.
 */
public final class ViewerPreferences {

    private boolean hideToolbar;
    private boolean hideMenubar;
    private boolean hideWindowUI;
    private boolean fitWindow;
    private boolean centerWindow;
    private boolean displayDocTitle;
    private String direction;
    private String printScaling;
    private String duplex;

    public ViewerPreferences setHideToolbar(boolean value) {
        hideToolbar = value;
        return this;
    }

    public ViewerPreferences setHideMenubar(boolean value) {
        hideMenubar = value;
        return this;
    }

    public ViewerPreferences setHideWindowUI(boolean value) {
        hideWindowUI = value;
        return this;
    }

    public ViewerPreferences setFitWindow(boolean value) {
        fitWindow = value;
        return this;
    }

    public ViewerPreferences setCenterWindow(boolean value) {
        centerWindow = value;
        return this;
    }

    /** Shows the information dictionary's title in the window's title bar, not the file name. */
    public ViewerPreferences setDisplayDocTitle(boolean value) {
        displayDocTitle = value;
        return this;
    }

    /** The reading order: "L2R" or "R2L", or null. */
    public ViewerPreferences setDirection(String value) {
        direction = check("direction", value, List.of("L2R", "R2L"));
        return this;
    }

    /** "None" (print at actual size) or "AppDefault", or null. */
    public ViewerPreferences setPrintScaling(String value) {
        printScaling = check("printScaling", value, List.of("None", "AppDefault"));
        return this;
    }

    /** "Simplex", "DuplexFlipShortEdge" or "DuplexFlipLongEdge", or null. */
    public ViewerPreferences setDuplex(String value) {
        duplex = check("duplex", value, List.of("Simplex", "DuplexFlipShortEdge", "DuplexFlipLongEdge"));
        return this;
    }

    static String check(String what, String value, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw new IllegalArgumentException(
                    what + " must be null or one of " + String.join(", ", allowed) + ", not '" + value + "'");
        }
        return value;
    }

    PdfDictionary toDictionary() {
        PdfDictionary d = new PdfDictionary();
        flag(d, "HideToolbar", hideToolbar);
        flag(d, "HideMenubar", hideMenubar);
        flag(d, "HideWindowUI", hideWindowUI);
        flag(d, "FitWindow", fitWindow);
        flag(d, "CenterWindow", centerWindow);
        flag(d, "DisplayDocTitle", displayDocTitle);
        if (direction != null) {
            d.put("Direction", new PdfName(direction));
        }
        if (printScaling != null) {
            d.put("PrintScaling", new PdfName(printScaling));
        }
        if (duplex != null) {
            d.put("Duplex", new PdfName(duplex));
        }
        return d.size() > 0 ? d : null;
    }

    private static void flag(PdfDictionary d, String key, boolean value) {
        if (value) {
            d.put(key, PdfBoolean.TRUE);
        }
    }
}
