package io.github.robertncl.pdflib;

/**
 * An optional content group (ISO 32000-1, 8.11.2) of a document being made or edited: content
 * drawn in it with {@link Page#layer(Layer)} shows or hides with it. Make one with
 * {@link Document#addLayer} or {@link Editor#addLayer}.
 */
public final class Layer {

    final Object owner;
    private final String name;
    private final boolean visible;
    private final Boolean printable;
    private final boolean locked;
    private final Layer parent;

    Layer(Object owner, String name, boolean visible, Boolean printable, boolean locked, Layer parent) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("a layer needs a name");
        }
        if (parent != null && parent.owner != owner) {
            throw new IllegalArgumentException("a layer's parent must be a layer of the same document");
        }
        this.owner = owner;
        this.name = name;
        this.visible = visible;
        this.printable = printable;
        this.locked = locked;
        this.parent = parent;
    }

    /** The name the viewer shows for it. */
    public String getName() {
        return name;
    }

    /** Whether the viewer shows it when the document opens. */
    public boolean isVisible() {
        return visible;
    }

    /** Whether it is printed, whatever is shown; null if that follows what is shown. */
    public Boolean getPrintable() {
        return printable;
    }

    /** Whether the user is stopped from showing or hiding it. */
    public boolean isLocked() {
        return locked;
    }

    /** The layer it is nested under in the viewer's list, or null. */
    public Layer getParent() {
        return parent;
    }

    @Override
    public String toString() {
        return "Layer(" + name + ")";
    }
}
