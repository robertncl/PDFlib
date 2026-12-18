package io.github.robertncl.pdflib;

/**
 * Drawing on a page with a changed graphics state (opacity, transformation or clipping), or in a
 * layer, until {@link #close}, which restores the state before it or ends the layer. Use it in a
 * try-with-resources statement. Scopes on one page close in the reverse order they were opened.
 */
public final class GraphicsScope implements AutoCloseable {

    private final Page page;
    private final boolean layer; // ends optional content (EMC) rather than restoring the state (Q)
    private final boolean marking; // whether marked content was open when the layer began
    private boolean open = true;

    final double[] matrix; // the transformation it applies, or null

    GraphicsScope(Page page) {
        this(page, false, null);
    }

    GraphicsScope(Page page, double[] matrix) {
        this(page, false, matrix);
    }

    GraphicsScope(Page page, boolean layer) {
        this(page, layer, null);
    }

    private GraphicsScope(Page page, boolean layer, double[] matrix) {
        this.page = page;
        this.layer = layer;
        this.matrix = matrix;
        this.marking = page.marking;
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
        if (layer && page.marking && !marking) {
            throw new IllegalStateException("close the marked content opened in the layer first");
        }
        open = false;
        page.scopes.remove(page.scopes.size() - 1);
        if (layer) {
            page.getContent().endMarkedContent();
        } else {
            page.getContent().restoreState();
        }
    }
}
