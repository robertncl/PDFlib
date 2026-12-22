package io.github.robertncl.pdflib;

/**
 * A page of a document being edited with an {@link Editor}. The {@code draw} methods draw over the
 * page's content and {@link #getUnder()} draws beneath it, in the page's default coordinates
 * (points from the lower left corner of the media box's coordinate system, before any rotation).
 */
public final class EditPage extends Page {

    /** What is drawn here goes under the page's content. Links, annotations and fields go to the page. */
    private static final class Under extends Page {
        private final EditPage page;

        Under(EditPage page) {
            super(page.owner(), page.getWidth(), page.getHeight());
            this.page = page;
        }

        @Override
        double[] area() {
            return page.getBox();
        }

        // Links, annotations and fields go on the page, in the layer open here.

        @Override
        void link(double[] rect, String uri, Page target, Double top, String contents, Structure.Element element) {
            page.getLinks().add(new Link(rect, uri, target, top, contents == null || contents.isEmpty() ? null : contents,
                    currentLayer(), null));
        }

        @Override
        void annotate(Annotation.New annotation) {
            annotation.layer = currentLayer();
            page.getAnnotations().add(annotation);
        }

        @Override
        void addField(Forms.NewField field) {
            owner().claimFieldName(field.name);
            field.layer = currentLayer();
            page.getFields().add(field);
        }
    }

    private final int index;
    private final PdfReference ref;
    private final PdfDictionary dictionary;
    private final double[] box;
    private final Under under;
    private int rotation;
    private boolean rotated;
    boolean flatten; // set by the editor when the page's fields are flattened
    boolean signature; // set by the editor when a new signature field goes on the page
    final java.util.List<double[]> redactions = new java.util.ArrayList<>();

    EditPage(Editor editor, int index, PdfReference ref, PdfDictionary dictionary, double[] box, int rotation) {
        super(editor, box[2] - box[0], box[3] - box[1]);
        this.index = index;
        this.ref = ref;
        this.dictionary = dictionary;
        this.box = box;
        this.rotation = rotation;
        this.under = new Under(this);
    }

    public int getIndex() {
        return index;
    }

    /** The media box: lower left x and y, upper right x and y. */
    public double[] getBox() {
        return box.clone();
    }

    @Override
    double[] area() {
        return getBox();
    }

    /** Draws under the page's content. */
    public Page getUnder() {
        return under;
    }

    /** How far the page is turned clockwise when shown: 0, 90, 180 or 270. */
    @Override
    public int getRotation() {
        return rotation;
    }

    /** Turns the page to a multiple of 90 degrees clockwise. */
    @Override
    public void setRotation(int degrees) {
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("a page turns by a multiple of 90 degrees");
        }
        rotation = Math.floorMod(degrees, 360);
        rotated = true;
    }

    /** Turns the page clockwise by a multiple of 90 degrees (negative turns it back). */
    public void rotate(int degrees) {
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("pages turn by multiples of 90 degrees");
        }
        rotation = Math.floorMod(rotation + degrees, 360);
        rotated = true;
    }

    PdfReference ref() {
        return ref;
    }

    PdfDictionary dictionary() {
        return dictionary;
    }

    boolean rotated() {
        return rotated;
    }

    boolean changed() {
        return rotated || !boxes.isEmpty() || !getLinks().isEmpty() || !getAnnotations().isEmpty() || !getFields().isEmpty() || flatten
                || signature || getContent().getData().length > 0
                || under.getContent().getData().length > 0 || !redactions.isEmpty();
    }

    /** {@link #redact(double, double, double, double, Paint)}, painted over in black. */
    public void redact(double x, double y, double width, double height) {
        redact(x, y, width, height, Paint.rgb(0, 0, 0));
    }

    /**
     * Removes what lies in a rectangle of the page, and paints over it with {@code fill} (null
     * for nothing). The page's text, images and paths in the area are taken out of the file when
     * it is saved, not just covered; see {@link Redactor} for how. Annotations in the area are
     * removed; a form field there is an error (flatten the form first). The document must be
     * saved whole: an incremental save would keep what was removed.
     */
    public void redact(double x, double y, double width, double height, Paint fill) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(width) || !Double.isFinite(height)) {
            throw new IllegalArgumentException("a redaction area needs finite numbers");
        }
        double x0 = Math.min(x, x + width);
        double x1 = Math.max(x, x + width);
        double y0 = Math.min(y, y + height);
        double y1 = Math.max(y, y + height);
        redactions.add(new double[] {x0, y0, x1, y1});
        if (fill != null) {
            drawRect(x0, y0, x1 - x0, y1 - y0, null, fill, 1);
        }
    }
}
