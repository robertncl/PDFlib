package io.github.robertncl.pdflib;

/**
 * Drawing on a page with a changed graphics state (opacity, transformation or clipping), or in a
 * layer, until {@link #close}, which restores the state before it or ends the layer. Use it in a
 * try-with-resources statement. Scopes on one page close in the reverse order they were opened.
 */
public final class GraphicsScope implements AutoCloseable {

    private final Page page;
    private final Layer layer; // if not null, ends optional content (EMC) rather than restoring the state (Q)
    private final boolean marking; // whether marked content was open when the layer began
    private boolean open = true;

    final double[] matrix; // the transformation it applies, or null

    GraphicsScope(Page page) {
        this(page, null, null);
    }

    GraphicsScope(Page page, double[] matrix) {
        this(page, null, matrix);
    }

    GraphicsScope(Page page, Layer layer) {
        this(page, layer, null);
    }

    private GraphicsScope(Page page, Layer layer, double[] matrix) {
        this.page = page;
        this.layer = layer;
        this.matrix = matrix;
        this.marking = page.marking;
        page.scopes.add(this);
    }

    /** The layer drawn in, or null if this scope is not a layer. */
    Layer layer() {
        return layer;
    }

    @Override
    public void close() {
        if (!open) {
            return;
        }
        if (page.scopes.get(page.scopes.size() - 1) != this) {
            throw new IllegalStateException("close the graphics scopes opened after this one first");
        }
        if (layer != null && page.marking && !marking) {
            throw new IllegalStateException("close the marked content opened in the layer first");
        }
        open = false;
        page.scopes.remove(page.scopes.size() - 1);
        if (layer != null) {
            page.getContent().endMarkedContent();
        } else {
            page.getContent().restoreState();
        }
    }
}
