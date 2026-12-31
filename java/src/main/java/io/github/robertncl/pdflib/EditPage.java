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

        @Override
        Page target() {
            return page; // links, annotations and fields go on the page, in the layer open here
        }
    }

    private final Editor editor;
    private final Integer source; // its index in the file, or null for a new page
    Inserter.Insertion inserted; // what it was inserted with, or null
    int insertedIndex; // its index in the document it is from
    boolean measured = true; // the file says how big it is
    private PdfReference ref;
    private final PdfDictionary dictionary;
    private final double[] box;
    private final Under under;
    private int rotation;
    private boolean rotated;
    boolean flatten; // set by the editor when the page's fields are flattened
    boolean signature; // set by the editor when a new signature field goes on the page
    Structure.Place signaturePlace; // its place in the structure tree
    final java.util.List<double[]> redactions = new java.util.ArrayList<>();

    EditPage(Editor editor, Integer source, PdfReference ref, PdfDictionary dictionary, double[] box, int rotation) {
        super(editor, box[2] - box[0], box[3] - box[1]);
        this.editor = editor;
        this.source = source;
        this.ref = ref;
        this.dictionary = dictionary;
        this.box = box;
        this.rotation = rotation;
        this.under = new Under(this);
    }

    /**
     * Where the page is in the document now, from zero.
     *
     * @throws IllegalStateException if it was deleted
     */
    public int getIndex() {
        return editor.position(this);
    }

    Integer source() {
        return source;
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

    void setRef(PdfReference ref) {
        this.ref = ref;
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
                || under.getContent().getData().length > 0 || !redactions.isEmpty()
                || getOnOpen() != null || getOnClose() != null;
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
