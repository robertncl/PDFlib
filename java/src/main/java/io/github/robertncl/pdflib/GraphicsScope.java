package io.github.robertncl.pdflib;

/**
 * Drawing on a page with a changed graphics state (opacity, transformation or clipping) until
 * {@link #close}, which restores the state before it. Use it in a try-with-resources statement.
 * Scopes on one page close in the reverse order they were opened.
 */
public final class GraphicsScope implements AutoCloseable {

    private final Page page;
    private boolean open = true;

    GraphicsScope(Page page) {
        this.page = page;
        page.scopes.add(this);
    }

    @Override
    public void close() {
        if (!open) {
            return;
        }
        if (page.scopes.get(page.scopes.size() - 1) != this) {
            throw new IllegalStateException("close the graphics scopes opened after this one first");
        }
        open = false;
        page.scopes.remove(page.scopes.size() - 1);
        page.getContent().restoreState();
    }
}
