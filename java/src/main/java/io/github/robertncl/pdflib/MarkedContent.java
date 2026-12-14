package io.github.robertncl.pdflib;

/**
 * Content being marked by {@link Page#mark}: what is drawn on the page until it is closed belongs to
 * one structure element (or is an artifact). Close it, or use it in a try-with-resources statement.
 */
public final class MarkedContent implements AutoCloseable {

    private final Page page;
    private boolean open = true;

    MarkedContent(Page page) {
        this.page = page;
    }

    @Override
    public void close() {
        if (open) {
            open = false;
            Structure.end(page, true);
        }
    }
}
