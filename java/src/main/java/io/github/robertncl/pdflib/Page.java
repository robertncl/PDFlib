package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A page of a {@link Document}. Draw on it with the {@code draw} methods, or use
 * {@link #getContent()} for direct access to the content stream.
 */
public class Page {

    /** Horizontal alignment for {@link #drawTextBox}. */
    public enum Align { LEFT, CENTER, RIGHT }

    /** Vertical alignment, for the cells of a {@link Table}. */
    public enum VAlign { TOP, MIDDLE, BOTTOM }

    private final PageOwner document;
    private final double width;
    private final double height;
    private ContentBuilder content = new ContentBuilder();
    private final Map<String, Font> fonts = new LinkedHashMap<>(); // resource name -> font
    private final Map<String, Image> images = new LinkedHashMap<>(); // resource name -> image
    private final List<Link> links = new java.util.ArrayList<>();
    private final List<Annotation.New> annotations = new java.util.ArrayList<>(); // other annotations, in order
    private final List<Forms.NewField> fields = new java.util.ArrayList<>(); // form fields made here, in order
    int nextMcid; // the next marked-content identifier, in a tagged document (14.7.4.4)
    boolean marking; // whether marked content is open
    Structure.Element marked; // its structure element; null also in an artifact
    // Graphics state parameter dictionaries (8.4.5) this page uses: resource name -> opacity.
    private final Map<String, Double> extGStates = new LinkedHashMap<>();
    private final Map<String, BlendMode> blendModes = new LinkedHashMap<>(); // ExtGState BM, in order of first use
    private final Map<String, SoftMask> softMasks = new LinkedHashMap<>(); // ExtGState SMask, in order of first use
    private final Map<String, Gradient> shadings = new LinkedHashMap<>(); // Shading resources, in order of first use
    // The resource of each gradient, and of each soft mask with its box, to find it again at once.
    private final Map<Gradient, String> shadingNames = new java.util.IdentityHashMap<>();
    private final Map<Gradient, Map<java.util.List<Double>, String>> maskNames = new java.util.IdentityHashMap<>();
    final List<GraphicsScope> scopes = new java.util.ArrayList<>(); // opacity, transformation, clipping, layers
    private final Map<String, Layer> properties = new LinkedHashMap<>(); // layers drawn in, in order of first use
    final ColorSpace.Used colorSpaces = new ColorSpace.Used(); // ColorSpace resources, besides the devices'
    boolean cmyk; // whether a CMYK color was used, which PDF/A with an sRGB intent forbids
    private int rotation;
    private Action onOpen;
    private Action onClose;
    final java.util.EnumMap<PageBox, double[]> boxes = new java.util.EnumMap<>(PageBox.class); // x, y, width, height

    /**
     * A link annotation (12.5.6.5): an action, or a page of the document and the top of the view; and
     * the layer open when it was added, or null.
     */
    record Link(double[] rect, Action action, Page target, Double top, String contents, Layer layer, Structure.Place place) {
    }

    Page(PageOwner document, double width, double height) {
        if (!(width > 0 && height > 0)) {
            throw new IllegalArgumentException("page width and height must be positive");
        }
        this.document = document;
        this.width = width;
        this.height = height;
    }

    /** As {@link #mark(String, String)}, with no alternate text. */
    public MarkedContent mark(String tag) {
        return mark(tag, null);
    }

    /**
     * In a tagged document, makes what is drawn on this page until the returned object is closed
     * one structure element of type {@code tag} (a standard structure type, such as {@code "H1"},
     * {@code "Figure"} or {@code "Span"}), with alternate text {@code alt}; or, with
     * {@code "Artifact"}, marks it as decoration that is not part of the content. Drawing calls
     * inside make no elements of their own.
     *
     * <pre>{@code
     * try (var heading = page.mark("H1")) {
     *     page.drawText("Results", 72, 760, "Helvetica", 20);
     * }
     * }</pre>
     *
     * @throws IllegalStateException if the document is not tagged, or marked content is already open
     */
    public MarkedContent mark(String tag, String alt) {
        Structure.Tags tags = document.tags();
        if (!tags.on) {
            throw new IllegalStateException("the document is not tagged; call setTagged first");
        }
        Structure.checkTag(tag, tags.roles, true);
        if (marking) {
            throw new IllegalStateException("marked content is already open on this page");
        }
        Structure.begin(this, tag, alt, null, null);
        return new MarkedContent(this);
    }

    /** The document this page belongs to, or null for a page of an {@link Editor}. */
    public Document getDocument() {
        return document instanceof Document d ? d : null;
    }

    PageOwner owner() {
        return document;
    }

    /** How far a viewer turns the page clockwise when it shows it: 0, 90, 180 or 270 degrees. */
    public int getRotation() {
        return rotation;
    }

    /** Sets how far a viewer turns the page clockwise when it shows it, a multiple of 90 degrees (Rotate, 7.7.3.3). */
    public void setRotation(int degrees) {
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("a page turns by a multiple of 90 degrees");
        }
        rotation = Math.floorMod(degrees, 360);
    }

    /** A page box (14.11.2) as x, y, width and height, or null if the page does not set it. */
    public double[] getBox(PageBox box) {
        double[] value = boxes.get(box);
        return value == null ? null : value.clone();
    }

    /** Sets a page box (14.11.2): the crop box is the region shown and printed, for example. */
    public void setBox(PageBox box, double x, double y, double width, double height) {
        if (!(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(width) && Double.isFinite(height))) {
            throw new IllegalArgumentException("coordinates must be finite numbers");
        }
        if (!(width > 0 && height > 0)) {
            throw new IllegalArgumentException("a page box needs a positive width and height");
        }
        boxes.put(box, new double[] {x, y, width, height});
    }

    /** Removes a page box, so the page uses its default. */
    public void removeBox(PageBox box) {
        boxes.remove(box);
    }

    /** The page boxes set, as PDF arrays (lower left and upper right corners), in the spec's order. */
    void putBoxes(PdfDictionary pageDict) {
        boxes.forEach((box, v) -> pageDict.put(box.key, PdfArray.of(v[0], v[1], v[0] + v[2], v[1] + v[3])));
    }

    public double getWidth() {
        return width;
    }

    public double getHeight() {
        return height;
    }

    public ContentBuilder getContent() {
        return content;
    }

    /** Makes what is drawn from now on go to {@code other}; returns where it went until now. */
    ContentBuilder replaceContent(ContentBuilder other) {
        ContentBuilder before = content;
        content = other;
        return before;
    }

    /** Resource names of the fonts this page uses, mapped to font names, in order of first use. */
    public Map<String, String> getFonts() {
        Map<String, String> names = new LinkedHashMap<>();
        fonts.forEach((resource, font) -> names.put(resource, font.getName()));
        return Collections.unmodifiableMap(names);
    }

    /** Resource names of the fonts this page uses, mapped to the fonts. */
    Map<String, Font> fontMap() {
        return fonts;
    }

    /** Resource names of the images this page uses, in order of first use. */
    public Map<String, Image> getImages() {
        return Collections.unmodifiableMap(images);
    }

    /** The resource name of {@code image} on this page, which now uses it. */
    String useImage(Image image) {
        String resource = document.imageResource(image);
        images.put(resource, image);
        return resource;
    }

    String fontResource(Font font, String text) {
        return fontResource(font, text, null);
    }

    String fontResource(Font font, String text, List<TextLine> lines) {
        String resource = document.fontResource(font, text, lines);
        fonts.put(resource, font);
        return resource;
    }

    List<Annotation.New> getAnnotations() {
        return annotations;
    }

    List<Forms.NewField> getFields() {
        return fields;
    }

    void addField(Forms.NewField field) {
        owner().claimFieldName(field.name);
        Forms.recordText(owner(), field.font, field.texts(), field.typed(), field.lines());
        field.layer = currentLayer();
        for (int i = 0; i < field.widgetCount(); i++) {
            Structure.Place place = Structure.place(this, "Form", null);
            if (place != null) {
                field.places.add(place);
            }
        }
        target().fields.add(field);
    }

    // -- form fields (12.7) -----------------------------------------------------------------------

    /** A text field with the default options; see {@link #addTextField(String, double, double, double, double, String, FieldOptions)}. */
    public void addTextField(String name, double x, double y, double width, double height, String value) {
        addTextField(name, x, y, width, height, value, new FieldOptions());
    }

    /**
     * A text field (12.7.4.3) named {@code name}, unique in the document and without periods,
     * showing {@code value}. The options set the font (one of the standard 14), size (0 fits the
     * text), color, alignment, border and background, and make it multiline, a password, limited
     * in length, divided into cells, read-only or required, and give it {@link FieldScripts}.
     */
    public void addTextField(String name, double x, double y, double width, double height, String value,
            FieldOptions options) {
        addField(new Forms.TextField(name, Annotation.box(x, y, width, height), value, options));
    }

    /** A push button with the default options; see the full form. */
    public void addPushButton(String name, double x, double y, double width, double height, String caption,
            Action action) {
        addPushButton(name, x, y, width, height, caption, action, new FieldOptions());
    }

    /**
     * A push button (12.7.4.2.2), with {@code caption} in the middle. A click on it does {@code action}, such as
     * {@link Action#submitForm}, {@link Action#resetForm} or {@link Action#javaScript}; null for none. The options
     * set the font, size, color, border, background and tooltip. A push button has no value.
     */
    public void addPushButton(String name, double x, double y, double width, double height, String caption,
            Action action, FieldOptions options) {
        addField(new Forms.PushButton(name, Annotation.box(x, y, width, height), caption,
                Action.check(action, owner()), options));
    }

    /** A check box, {@code size} points square, with the default options. */
    public void addCheckbox(String name, double x, double y, double size, boolean checked) {
        addCheckbox(name, x, y, size, checked, new FieldOptions());
    }

    /**
     * A check box (12.7.4.2.3), {@code size} points square. Its states are {@code Yes} and
     * {@code Off}; the options' color is the check mark's.
     */
    public void addCheckbox(String name, double x, double y, double size, boolean checked, FieldOptions options) {
        addField(new Forms.Checkbox(name, x, y, size, checked, options));
    }

    /** Radio buttons with the default options; see the full form. */
    public void addRadioGroup(String name, List<RadioButton> buttons, String selected, double size) {
        addRadioGroup(name, buttons, selected, size, new FieldOptions());
    }

    /**
     * Radio buttons (12.7.4.2.4), of which one at most is on, each {@code size} points square;
     * {@code selected} is the value of the one that is on at first, or null.
     */
    public void addRadioGroup(String name, List<RadioButton> buttons, String selected, double size,
            FieldOptions options) {
        addField(new Forms.RadioGroup(name, buttons, selected, size, options));
    }

    /** A drop-down list with the default options; see the full form. */
    public void addComboBox(String name, double x, double y, double width, double height, List<String> options,
            String value) {
        addComboBox(name, x, y, width, height, options, value, new FieldOptions());
    }

    /**
     * A drop-down list (a combo box, 12.7.4.4) of {@code options}, showing {@code value} (or
     * null). With {@link FieldOptions#editable} the user may also type a value that is not an option.
     */
    public void addComboBox(String name, double x, double y, double width, double height, List<String> options,
            String value, FieldOptions fieldOptions) {
        addField(new Forms.Choice(name, Annotation.box(x, y, width, height), options, value, true, fieldOptions));
    }

    /** A list box with the default options; see the full form. */
    public void addListBox(String name, double x, double y, double width, double height, List<String> options,
            String value) {
        addListBox(name, x, y, width, height, options, value, new FieldOptions());
    }

    /**
     * A list of options to choose one from (a list box, 12.7.4.4); {@code value} is the chosen one, or
     * null. With {@link FieldOptions#multiple} any number can be chosen, at first those of
     * {@link FieldOptions#chosen}.
     */
    public void addListBox(String name, double x, double y, double width, double height, List<String> options,
            String value, FieldOptions fieldOptions) {
        addField(new Forms.Choice(name, Annotation.box(x, y, width, height), options, value, false, fieldOptions));
    }

    void annotate(Annotation.New annotation) {
        if (annotation instanceof Annotation.Text t && t.font instanceof TrueTypeFont) {
            owner().fontResource(t.font, t.text + " ", t.lines());
        }
        annotation.layer = currentLayer();
        annotation.place = Structure.place(this, "Annot", null);
        target().annotations.add(annotation);
    }

    /** The page that links, annotations and fields added to this one go on. */
    Page target() {
        return this;
    }

    /** The innermost layer open on this page, which links, annotations and fields added now go in. */
    Layer currentLayer() {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            if (scopes.get(i).layer() != null) {
                return scopes.get(i).layer();
            }
        }
        return null;
    }

    // -- annotations (12.5) -----------------------------------------------------------------------

    /** A note: see {@link #addNote(double, double, String, String, Color, boolean, String, Double)}. */
    public void addNote(double x, double y, String text) {
        addNote(x, y, text, null, null, false, "Note", null);
    }

    /**
     * A note (a text annotation, 12.5.6.4): an icon at (x, y), 20 by 18 points, that opens
     * {@code text} in a pop-up. {@code icon} is one of {@link Annotation#NOTE_ICONS}; {@code open}
     * shows the pop-up at first. {@code author}, {@code color} and {@code opacity} may be null.
     */
    public void addNote(double x, double y, String text, String author, Color color, boolean open, String icon,
            Double opacity) {
        annotate(new Annotation.Note(x, y, text, author, color, open, icon, opacity));
    }

    /** Highlights the rectangle in yellow, as with a marker pen (12.5.6.10). */
    public void addHighlight(double x, double y, double width, double height) {
        addHighlight(x, y, width, height, new Color(1, 1, 0), null, null, null);
    }

    /** Highlights the rectangle (12.5.6.10). {@code contents}, {@code author} and {@code opacity} may be null. */
    public void addHighlight(double x, double y, double width, double height, Color color, String contents,
            String author, Double opacity) {
        annotate(new Annotation.Markup("Highlight", Annotation.box(x, y, width, height), color, contents, author,
                opacity));
    }

    /** Underlines the text in the rectangle in red (12.5.6.10). */
    public void addUnderline(double x, double y, double width, double height) {
        addUnderline(x, y, width, height, new Color(1, 0, 0), null, null, null);
    }

    /** Underlines the text in the rectangle (12.5.6.10). */
    public void addUnderline(double x, double y, double width, double height, Color color, String contents,
            String author, Double opacity) {
        annotate(new Annotation.Markup("Underline", Annotation.box(x, y, width, height), color, contents, author,
                opacity));
    }

    /** Strikes out the text in the rectangle in red (12.5.6.10). */
    public void addStrikeOut(double x, double y, double width, double height) {
        addStrikeOut(x, y, width, height, new Color(1, 0, 0), null, null, null);
    }

    /** Strikes out the text in the rectangle (12.5.6.10). */
    public void addStrikeOut(double x, double y, double width, double height, Color color, String contents,
            String author, Double opacity) {
        annotate(new Annotation.Markup("StrikeOut", Annotation.box(x, y, width, height), color, contents, author,
                opacity));
    }

    /** Underlines the text in the rectangle with a red wavy line (12.5.6.10). */
    public void addSquiggly(double x, double y, double width, double height) {
        addSquiggly(x, y, width, height, new Color(1, 0, 0), null, null, null);
    }

    /** Underlines the text in the rectangle with a wavy line (12.5.6.10). */
    public void addSquiggly(double x, double y, double width, double height, Color color, String contents,
            String author, Double opacity) {
        annotate(new Annotation.Markup("Squiggly", Annotation.box(x, y, width, height), color, contents, author,
                opacity));
    }

    /** A rectangle annotation outlined in red, 1 point wide. */
    public void addSquare(double x, double y, double width, double height) {
        addSquare(x, y, width, height, new Color(1, 0, 0), null, 1, null, null, null);
    }

    /**
     * A rectangle annotation (Square, 12.5.6.8): outlined in {@code color} (null for no outline)
     * and filled with {@code fill} (null for no fill).
     */
    public void addSquare(double x, double y, double width, double height, Color color, Color fill, double lineWidth,
            String contents, String author, Double opacity) {
        annotate(new Annotation.Shape("Square", Annotation.box(x, y, width, height), color, fill, lineWidth, contents,
                author, opacity));
    }

    /** An ellipse annotation outlined in red, 1 point wide. */
    public void addCircle(double x, double y, double width, double height) {
        addCircle(x, y, width, height, new Color(1, 0, 0), null, 1, null, null, null);
    }

    /** An ellipse annotation (Circle, 12.5.6.8) inside the rectangle; see {@link #addSquare}. */
    public void addCircle(double x, double y, double width, double height, Color color, Color fill, double lineWidth,
            String contents, String author, Double opacity) {
        annotate(new Annotation.Shape("Circle", Annotation.box(x, y, width, height), color, fill, lineWidth, contents,
                author, opacity));
    }

    /** A red line annotation, 1 point wide. */
    public void addLine(double x1, double y1, double x2, double y2) {
        addLine(x1, y1, x2, y2, new Color(1, 0, 0), 1, null, null, null);
    }

    /** A line annotation (12.5.6.7) from (x1, y1) to (x2, y2). */
    public void addLine(double x1, double y1, double x2, double y2, Color color, double lineWidth, String contents,
            String author, Double opacity) {
        annotate(new Annotation.Line(x1, y1, x2, y2, color, lineWidth, contents, author, opacity));
    }

    /** Red freehand drawing, 2 points wide; see {@link #addInk(double[][], Color, double, String, String, Double)}. */
    public void addInk(double[][] strokes) {
        addInk(strokes, new Color(1, 0, 0), 2, null, null, null);
    }

    /**
     * Freehand drawing (an ink annotation, 12.5.6.13): each stroke is x, y pairs of points
     * joined by straight lines.
     */
    public void addInk(double[][] strokes, Color color, double lineWidth, String contents, String author,
            Double opacity) {
        annotate(new Annotation.Ink(strokes, color, lineWidth, contents, author, opacity));
    }

    /** Text in a box, in 12-point black Helvetica; see the full form. */
    public void addFreeText(double x, double y, double width, double height, String text) {
        addFreeText(x, y, width, height, text, "Helvetica", 12, Color.BLACK, null, Align.LEFT, null, null);
    }

    /** As the full form, in a standard font. */
    public void addFreeText(double x, double y, double width, double height, String text, String font, double size,
            Color color, Color border, Align align, String author, Double opacity) {
        addFreeText(x, y, width, height, text, StandardFont.of(font), size, color, border, align, author, opacity);
    }

    /**
     * Text shown in a box on the page (FreeText, 12.5.6.6), wrapped to its width. An embedded font is
     * written with the characters used. {@code border} is the box's outline color, or null.
     */
    public void addFreeText(double x, double y, double width, double height, String text, Font font, double size,
            Color color, Color border, Align align, String author, Double opacity) {
        annotate(new Annotation.Text("FreeText", Annotation.box(x, y, width, height), text, font, size, color, border,
                align, author, opacity));
    }

    /** A dark red rubber stamp in Helvetica-Bold; see the full form. */
    public void addStamp(double x, double y, double width, double height, String text) {
        addStamp(x, y, width, height, text, new Color(0.8, 0, 0), "Helvetica-Bold", null, null);
    }

    /** As the full form, in a standard font. */
    public void addStamp(double x, double y, double width, double height, String text, Color color, String font,
            String author, Double opacity) {
        addStamp(x, y, width, height, text, color, StandardFont.of(font), author, opacity);
    }

    /** A rubber stamp (12.5.6.12): {@code text} in a frame, centered, as large as fits on one line. */
    public void addStamp(double x, double y, double width, double height, String text, Color color, Font font,
            String author, Double opacity) {
        double[] rect = Annotation.box(x, y, width, height);
        long textWidth = font.line(text).width;
        double size = Math.min(height * 0.6, (width - 8) * 1000 / Math.max(1, textWidth));
        if (!(size > 0)) {
            throw new IllegalArgumentException("the stamp is too small for its text");
        }
        annotate(new Annotation.Text("Stamp", rect, text, font, size, color, null, Align.CENTER, author, opacity));
    }

    List<Link> getLinks() {
        return links;
    }

    /**
     * Makes the rectangle with its lower left corner at (x, y) a link that opens {@code uri}, such
     * as a web address (a URI action, 12.6.4.7). The rectangle is not drawn; draw text or a shape
     * there to show it.
     */
    public void addLink(double x, double y, double width, double height, String uri) {
        addLink(x, y, width, height, uri, null);
    }

    /**
     * As {@link #addLink(double, double, double, double, String)}; {@code contents} describes the
     * link for people who cannot see it (Contents). In a tagged document, open a {@code Link} around
     * the text and the link, so that they are read together:
     *
     * <pre>{@code
     * try (var link = page.mark("Link")) {
     *     page.drawText("our site", 72, 700, "Helvetica", 12);
     *     page.addLink(72, 697, 44, 14, "https://example.com", "Our web site");
     * }
     * }</pre>
     */
    public void addLink(double x, double y, double width, double height, String uri, String contents) {
        addActionLink(x, y, width, height, Action.uri(uri), contents);
    }

    public void addActionLink(double x, double y, double width, double height, Action action) {
        addActionLink(x, y, width, height, action, null);
    }

    /**
     * Makes the rectangle with its lower left corner at (x, y) a link that does {@code action} when it is
     * clicked. {@code contents} describes the link, as in
     * {@link #addLink(double, double, double, double, String, String)}.
     */
    public void addActionLink(double x, double y, double width, double height, Action action, String contents) {
        if (action == null) {
            throw new IllegalArgumentException("the link needs an action");
        }
        Action.check(action, document);
        link(linkRect(x, y, width, height), action, null, null, contents, null);
    }

    /** What happens when a viewer opens the page, or null. */
    public Action getOnOpen() {
        return onOpen;
    }

    /** Sets what happens when a viewer opens the page (12.6.3); null for nothing. */
    public void setOnOpen(Action action) {
        onOpen = Action.check(action, document);
    }

    /** What happens when a viewer goes from the page to another one, or null. */
    public Action getOnClose() {
        return onClose;
    }

    /** Sets what happens when a viewer goes from the page to another one; null for nothing. */
    public void setOnClose(Action action) {
        onClose = Action.check(action, document);
    }

    public void addPageLink(double x, double y, double width, double height, Page target) {
        addPageLink(x, y, width, height, target, null);
    }

    /**
     * Makes the rectangle with its lower left corner at (x, y) a link to a page of this document.
     * With {@code top}, the view opens with that height of the page at its top edge; with null,
     * the whole page shows.
     */
    public void addPageLink(double x, double y, double width, double height, Page target, Double top) {
        addPageLink(x, y, width, height, target, top, null);
    }

    /** As above; {@code contents} describes the link, as in {@link #addLink(double, double, double, double, String, String)}. */
    public void addPageLink(double x, double y, double width, double height, Page target, Double top, String contents) {
        document.checkPage(target);
        double[] rect = linkRect(x, y, width, height);
        link(rect, null, target, Document.checkTop(top), contents, null);
    }

    /** Adds a link, in {@code element} of the structure tree, or if that is null where {@link Structure#place} finds. */
    void link(double[] rect, Action action, Page target, Double top, String contents, Structure.Element element) {
        target().links.add(new Link(rect, action, target, top, contents == null || contents.isEmpty() ? null : contents,
                currentLayer(), Structure.place(this, "Link", element)));
    }

    static double[] linkRect(double x, double y, double width, double height) {
        if (!(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(width) && Double.isFinite(height)
                && width > 0 && height > 0)) {
            throw new IllegalArgumentException("a link needs a finite position and a positive width and height");
        }
        return new double[] {x, y, x + width, y + height};
    }

    public double drawText(String text, double x, double y) {
        return drawText(text, x, y, "Helvetica", 12, null);
    }

    public double drawText(String text, double x, double y, String font, double size) {
        return drawText(text, x, y, font, size, null);
    }

    /**
     * Draws one line of text with its baseline starting at (x, y).
     *
     * @param color the fill color, or null for the current color (black)
     * @return the text's width in points
     */
    public double drawText(String text, double x, double y, String font, double size, Paint color) {
        return drawText(text, x, y, StandardFont.of(font), size, color);
    }

    public double drawText(String text, double x, double y, Font font, double size) {
        return drawText(text, x, y, font, size, null);
    }

    /**
     * Draws one line of text with its baseline starting at (x, y), in a standard font or a
     * {@link TrueTypeFont}.
     *
     * @param color the fill color, or null for the current color (black)
     * @return the text's width in points
     */
    public double drawText(String text, double x, double y, Font font, double size, Paint color) {
        checkSize(size);
        Font f = java.util.Objects.requireNonNull(font, "font");
        TextLine line = f.line(text);
        String resource = fontResource(f, text);
        boolean marked = Structure.begin(this, "P");
        content.saveState();
        if (color != null) {
            paint(color, false);
        }
        line.show(content.beginText().setFont(resource, size).moveText(x, y), size);
        content.endText();
        content.restoreState();
        Structure.end(this, marked);
        return line.width * size / 1000;
    }

    private static void checkSize(double size) {
        if (!(Double.isFinite(size) && size > 0)) {
            throw new IllegalArgumentException("font size must be a positive finite number, got " + size);
        }
    }

    public double drawTextBox(String text, double x, double y, double width, String font, double size) {
        return drawTextBox(text, x, y, width, font, size, null, Align.LEFT, null);
    }

    /**
     * Draws text wrapped to {@code width} points. {@code y} is the top of the box;
     * the first baseline sits one font ascent below it. Lines break at spaces and at
     * newlines; a word wider than the box is broken between characters.
     *
     * @param leading the distance between baselines, or null for 1.2 times the size
     * @return the y coordinate of the bottom of the last line
     */
    public double drawTextBox(String text, double x, double y, double width, String font, double size,
            Double leading, Align align, Paint color) {
        return drawTextBox(text, x, y, width, StandardFont.of(font), size, leading, align, color);
    }

    public double drawTextBox(String text, double x, double y, double width, Font font, double size) {
        return drawTextBox(text, x, y, width, font, size, null, Align.LEFT, null);
    }

    /** As {@link #drawTextBox(String, double, double, double, String, double, Double, Align, Paint)}, in any font. */
    public double drawTextBox(String text, double x, double y, double width, Font font, double size,
            Double leading, Align align, Paint color) {
        if (!(width > 0)) {
            throw new IllegalArgumentException("width must be positive");
        }
        checkSize(size);
        Font f = java.util.Objects.requireNonNull(font, "font");
        double lead = leading == null ? size * 1.2 : leading;
        List<TextLine> lines = f.wrapLines(text, size, width);
        String resource = fontResource(f, text, lines);
        boolean marked = Structure.begin(this, "P");
        content.saveState();
        if (color != null) {
            paint(color, false);
        }
        content.beginText().setFont(resource, size);
        double baseline = y - f.getAscent() * size / 1000;
        for (TextLine line : lines) {
            double lineWidth = line.width * size / 1000;
            double offset;
            switch (align) {
                case CENTER: offset = (width - lineWidth) / 2; break;
                case RIGHT: offset = width - lineWidth; break;
                default: offset = 0.0;
            }
            content.setTextMatrix(1, 0, 0, 1, x + offset, baseline);
            line.show(content, size);
            baseline -= lead;
        }
        content.endText().restoreState();
        Structure.end(this, marked);
        return baseline + lead + f.getDescent() * size / 1000;
    }

    /** Draws a table from its first row, as far down as the page's bottom edge; see {@link #drawTable(Table, double, double, double, double, int)}. */
    public TableResult drawTable(Table table, double x, double top, double width) {
        return drawTable(table, x, top, width, 0, 0);
    }

    /**
     * Draws {@code table} with its top left corner at (x, {@code top}), {@code width} points wide:
     * its header rows, then its other rows from {@code start} (an index among the rows that are not
     * headers) for as long as they fit above {@code bottom}. Returns where it stopped: the next row
     * to draw, on another page, and the y of the table's bottom edge. Nothing is drawn if not even
     * one row fits. {@link Document#addTable} adds pages as needed.
     */
    public TableResult drawTable(Table table, double x, double top, double width, double bottom, int start) {
        return table.draw(this, x, top, width, bottom, start, List.of(), false, null);
    }

    /**
     * Draws {@code table} like {@link #drawTable(Table, double, double, double, double, int)}, from
     * where an earlier call stopped: {@code from} is its result, so a row that was split goes on with
     * its next lines (give the same width). With {@code split}, the row that does not fit is split:
     * the lines of its cells that fit are drawn, and the result goes on with the rest. Otherwise
     * nothing of that row is drawn.
     */
    public TableResult drawTable(Table table, double x, double top, double width, double bottom, TableResult from,
            boolean split) {
        return table.draw(this, x, top, width, bottom, from == null ? 0 : from.nextRow(),
                from == null ? List.of() : from.done(), split, null);
    }

    /** Draws {@code barcode} in black, its default height; see {@link #drawBarcode(Barcode, double, double, double, Double, Paint, String)}. */
    public void drawBarcode(Barcode barcode, double x, double y, double width) {
        drawBarcode(barcode, x, y, width, null, Color.BLACK, null);
    }

    /**
     * Draws {@code barcode} (such as a {@link Code128}, {@link EAN13} or {@link QRCode}) with its
     * lower-left corner at (x, y), {@code width} points wide. {@code height} is, if null, what makes
     * the modules of a matrix square, the nominal height for EAN and UPC, and 15% of the width (at least 18 points)
     * for other linear barcodes. {@code color} paints the dark modules. Leave the quiet zone around
     * it clear: 11 modules on either side of EAN and UPC, 10 beside other linear barcodes, 4 all
     * round a QR Code, 1 round Data Matrix, 2 round PDF417. In a tagged document the barcode is a Figure whose alternate description is {@code alt},
     * or the text it encodes if that is null.
     */
    public void drawBarcode(Barcode barcode, double x, double y, double width, Double height, Paint color, String alt) {
        drawBarcodeWith(barcode, x, y, width, height, color, alt);
    }

    /** Draws {@code barcode} like {@link #drawBarcode(Barcode, double, double, double, Double, Paint, String)}, its dark modules painted with {@code pattern}. */
    public void drawBarcode(Barcode barcode, double x, double y, double width, Double height, Pattern pattern,
            String alt) {
        drawBarcodeWith(barcode, x, y, width, height, pattern, alt);
    }

    /**
     * Draws a linear barcode like {@link #drawBarcode(Barcode, double, double, double, Double, Paint, String)},
     * with its text in {@code font} below the bars, {@code fontSize} points high (if null, as large
     * as is usual and fits). The text is part of {@code height}, or added to the default height.
     * EAN-13 and UPC have digits in the quiet zone, beside the bars.
     */
    public void drawBarcode(LinearBarcode barcode, double x, double y, double width, Double height, Paint color,
            String alt, Font font, Double fontSize) {
        drawBarcodeWithText(barcode, x, y, width, height, color, alt, font, fontSize);
    }

    /** Draws a linear barcode with its text like {@link #drawBarcode(LinearBarcode, double, double, double, Double, Paint, String, Font, Double)}, painted with {@code pattern}. */
    public void drawBarcode(LinearBarcode barcode, double x, double y, double width, Double height, Pattern pattern,
            String alt, Font font, Double fontSize) {
        drawBarcodeWithText(barcode, x, y, width, height, pattern, alt, font, fontSize);
    }

    /** Draws a linear barcode in black, its default height, with its text in {@code font} below the bars. */
    public void drawBarcode(LinearBarcode barcode, double x, double y, double width, Font font) {
        drawBarcodeWithText(barcode, x, y, width, null, Color.BLACK, null, font, null);
    }

    private void drawBarcodeWithText(LinearBarcode barcode, double x, double y, double width, Double givenHeight,
            Object paint, String alt, Font font, Double fontSize) {
        checkBarcode(barcode, paint);
        java.util.Objects.requireNonNull(font, "font");
        Barcode.checkExtent(width, "width");
        if (givenHeight != null) {
            Barcode.checkExtent(givenHeight, "height");
        }
        double module = width / barcode.getColumns();
        List<TextLine> lines = new ArrayList<>();
        double size = barcode.defaultSize(width);
        for (LinearBarcode.Piece piece : barcode.pieces()) {
            TextLine line = font.line(piece.text());
            lines.add(line);
            if (line.width > 0) {
                size = Math.min(size, piece.columns() * module * 1000 / line.width);
            }
        }
        if (fontSize != null) {
            size = fontSize;
        }
        checkSize(size);
        double room = 1.1 * size;
        double height = givenHeight != null ? givenHeight : barcode.defaultHeight(width) + room;
        if (height <= 2 * room) {
            throw new IllegalArgumentException("the text leaves no room for the bars");
        }
        Shape shape = barcode.shapeAboveText(x, y, width, height, room);
        boolean marked = Structure.begin(this, "Figure", alt != null ? alt : barcode.getText(), null, null);
        content.saveState();
        paint(paint, false);
        shape.writeTo(content);
        content.fill();
        content.beginText();
        for (int i = 0; i < lines.size(); i++) {
            LinearBarcode.Piece piece = barcode.pieces().get(i);
            TextLine line = lines.get(i);
            content.setFont(fontResource(font, piece.text()), size);
            double baseline = y + 0.25 * size + (piece.above() ? height - room : 0);
            content.setTextMatrix(1, 0, 0, 1, x + piece.center() * module - line.width * size / 2000, baseline);
            line.show(content, size);
        }
        content.endText();
        content.restoreState();
        Structure.end(this, marked);
    }

    private static void checkBarcode(Barcode barcode, Object paint) {
        if (barcode == null) {
            throw new IllegalArgumentException("barcode must be a Barcode, such as a Code128 or a QRCode");
        }
        if (paint == null) {
            throw new IllegalArgumentException("the barcode needs a color");
        }
    }

    private void drawBarcodeWith(Barcode barcode, double x, double y, double width, Double height, Object paint,
            String alt) {
        checkBarcode(barcode, paint);
        double h = height != null ? height : barcode.defaultHeight(width);
        Shape shape = barcode.shape(x, y, width, h);
        boolean marked = Structure.begin(this, "Figure", alt != null ? alt : barcode.getText(), null, null);
        content.saveState();
        paint(paint, false);
        shape.writeTo(content);
        content.fill();
        content.restoreState();
        Structure.end(this, marked);
    }

    /** Draws {@code svg} as vector graphics at its own size, with its lower-left corner at (x, y). */
    public void drawSvg(Svg svg, double x, double y) {
        drawSvg(svg, x, y, null, null);
    }

    /**
     * Draws {@code svg} as vector graphics with its lower-left corner at (x, y). With a null
     * width and height it is drawn at its own size; with only one of them null, the other
     * follows from its aspect ratio; with both, its {@code preserveAspectRatio} decides how it fits.
     */
    public void drawSvg(Svg svg, double x, double y, Double width, Double height) {
        if (svg == null) {
            throw new NullPointerException("drawSvg needs an Svg");
        }
        svg.draw(this, x, y, width, height);
    }

    /** Draws {@code image} at (x, y), one point per pixel. */
    public void drawImage(Image image, double x, double y) {
        drawImage(image, x, y, null, null);
    }

    /**
     * Draws {@code image} with its lower-left corner at (x, y). With a null width and
     * height, each pixel is one point; with only one of them null, it follows from the
     * image's aspect ratio. An image drawn several times, on any pages, is stored once.
     */
    public void drawImage(Image image, double x, double y, Double width, Double height) {
        double w;
        double h;
        if (width == null && height == null) {
            w = image.getWidth();
            h = image.getHeight();
        } else if (width == null) {
            h = height;
            w = h * image.getWidth() / image.getHeight();
        } else if (height == null) {
            w = width;
            h = w * image.getHeight() / image.getWidth();
        } else {
            w = width;
            h = height;
        }
        if (!(w > 0 && h > 0)) {
            throw new IllegalArgumentException("image width and height must be positive");
        }
        String resource = document.imageResource(image);
        images.put(resource, image);
        boolean marked = Structure.begin(this, "Figure");
        content.saveState().transform(w, 0, 0, h, x, y).drawXObject(resource).restoreState();
        Structure.end(this, marked);
    }

    /** Draws a straight line. {@code color} may be null for the current color (black). */
    public void drawLine(double x1, double y1, double x2, double y2, double lineWidth, Paint color) {
        drawLine(x1, y1, x2, y2, lineWidth, color, null);
    }

    /**
     * Draws a straight line in the style's stroke color, width, dash pattern and cap; nothing if
     * the style has no stroke color.
     */
    public void drawLine(double x1, double y1, double x2, double y2, ShapeStyle style) {
        if (style.strokeValue() != null) {
            drawLine(x1, y1, x2, y2, style.getLineWidth(), style.strokeValue(), style);
        }
    }

    private void drawLine(double x1, double y1, double x2, double y2, double lineWidth, Object color,
            ShapeStyle style) {
        if (!(Double.isFinite(lineWidth) && lineWidth >= 0)) {
            throw new IllegalArgumentException("line width must be a finite number, at least 0");
        }
        boolean marked = Structure.begin(this, "Artifact");
        content.saveState();
        if (style == null) {
            content.setLineWidth(lineWidth);
        } else {
            style.applyStroke(content);
        }
        if (color != null) {
            paint(color, true);
        }
        content.moveTo(x1, y1).lineTo(x2, y2).stroke().restoreState();
        Structure.end(this, marked);
    }

    /**
     * Draws a rectangle with its lower-left corner at (x, y). Pass a null
     * {@code stroke} for no outline and a {@code fill} color to fill it.
     */
    public void drawRect(double x, double y, double width, double height, Paint stroke, Paint fill, double lineWidth) {
        drawRect(x, y, width, height, 0, new ShapeStyle().stroke(stroke).fill(fill).lineWidth(lineWidth));
    }

    /**
     * Draws a rectangle with its lower-left corner at (x, y), its corners rounded with
     * {@code radius} (0 for square corners), in {@code style}.
     */
    public void drawRect(double x, double y, double width, double height, double radius, ShapeStyle style) {
        if (radius != 0) {
            drawShape(new Shape().rect(x, y, width, height, radius), style);
            return;
        }
        Object stroke = style.strokeValue();
        Object fill = style.fillValue();
        if (stroke == null && fill == null) {
            return;
        }
        boolean marked = Structure.begin(this, "Artifact");
        content.saveState();
        if (stroke != null) {
            if (style.hasStrokeOptions()) {
                style.applyStroke(content);
            } else {
                content.setLineWidth(style.getLineWidth());
            }
            paint(stroke, true);
        }
        if (fill != null) {
            paint(fill, false);
        }
        content.rectangle(x, y, width, height);
        if (stroke != null && fill != null) {
            content.fillAndStroke();
        } else if (fill != null) {
            content.fill();
        } else {
            content.stroke();
        }
        content.restoreState();
        Structure.end(this, marked);
    }

    /**
     * Strokes {@code shape} with the style's outline (black by default) and fills it with its
     * fill (none by default): see {@link ShapeStyle}.
     */
    public void drawShape(Shape shape, ShapeStyle style) {
        if (shape == null || shape.isEmpty()) {
            throw new IllegalArgumentException("drawShape needs a Shape with at least one subpath");
        }
        Object stroke = style.strokeValue();
        Object fill = style.fillValue();
        if (stroke == null && fill == null) {
            return;
        }
        boolean marked = Structure.begin(this, "Artifact");
        content.saveState();
        if (stroke != null) {
            style.applyStroke(content);
            paint(stroke, true);
        }
        if (fill != null) {
            paint(fill, false);
        }
        shape.writeTo(content);
        if (stroke != null && fill != null) {
            if (style.isEvenOdd()) {
                content.fillAndStrokeEvenOdd();
            } else {
                content.fillAndStroke();
            }
        } else if (fill != null) {
            if (style.isEvenOdd()) {
                content.fillEvenOdd();
            } else {
                content.fill();
            }
        } else {
            content.stroke();
        }
        content.restoreState();
        Structure.end(this, marked);
    }

    /** Draws a circle centered at (x, y) in {@code style}. */
    public void drawCircle(double x, double y, double radius, ShapeStyle style) {
        drawShape(new Shape().circle(x, y, radius), style);
    }

    /** Draws the ellipse that fits the rectangle with its lower-left corner at (x, y), in {@code style}. */
    public void drawEllipse(double x, double y, double width, double height, ShapeStyle style) {
        drawShape(new Shape().ellipse(x, y, width, height), style);
    }

    /** Draws the closed polygon through the points {@code x0, y0, x1, y1, ...} in {@code style}. */
    public void drawPolygon(ShapeStyle style, double... xy) {
        drawShape(new Shape().polygon(xy), style);
    }

    /** Draws straight lines through the points {@code x0, y0, x1, y1, ...}, not closed, in {@code style}. */
    public void drawPolyline(ShapeStyle style, double... xy) {
        drawShape(new Shape().polyline(xy), style);
    }

    /**
     * Makes what is drawn on this page until the returned scope is closed partly transparent:
     * {@code alpha} from 0 (invisible) to 1 (opaque), for strokes and fills, text and images
     * (11.3.7.2).
     *
     * <pre>{@code
     * try (var faint = page.opacity(0.3); var turned = page.rotated(45, 300, 400)) {
     *     page.drawText("DRAFT", 200, 400, "Helvetica", 80);
     * }
     * }</pre>
     */
    public GraphicsScope opacity(double alpha) {
        if (!(alpha >= 0 && alpha <= 1)) {
            throw new IllegalArgumentException("opacity is a number from 0 to 1");
        }
        String resource = null;
        for (Map.Entry<String, Double> e : extGStates.entrySet()) {
            if (e.getValue() == alpha) {
                resource = e.getKey();
                break;
            }
        }
        if (resource == null) {
            resource = "GS" + (extGStates.size() + 1);
            extGStates.put(resource, alpha);
        }
        content.saveState().setGraphicsState(resource);
        return new GraphicsScope(this);
    }

    /**
     * Blends what is drawn on this page until the returned scope is closed with what is under it
     * by {@code mode} (11.3.5).
     *
     * <pre>{@code
     * try (var b = page.blend(BlendMode.MULTIPLY)) {
     *     page.drawShape(new Shape().circle(200, 400, 80), new ShapeStyle().fill(Paint.rgb(1, 0.8, 0)));
     * }
     * }</pre>
     */
    public GraphicsScope blend(BlendMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("a blend mode is needed");
        }
        String resource = null;
        for (Map.Entry<String, BlendMode> e : blendModes.entrySet()) {
            if (e.getValue() == mode) {
                resource = e.getKey();
                break;
            }
        }
        if (resource == null) {
            resource = "BM" + (blendModes.size() + 1);
            blendModes.put(resource, mode);
        }
        content.saveState().setGraphicsState(resource);
        return new GraphicsScope(this);
    }

    /** A soft mask this page uses: a gray gradient over a box, in the coordinates in force when it is set. */
    record SoftMask(Gradient gradient, double[] bbox) {
    }

    /**
     * Fades what is drawn on this page until the returned scope is closed by {@code gradient}, a
     * gray {@link LinearGradient} or {@link RadialGradient}: where it is 1 the drawing shows, where
     * it is 0 it is hidden, and in between it is partly transparent (a luminosity soft mask,
     * 11.6.5.2). Its coordinates are those in force when the scope opens, like a drawing's, and it
     * covers the page.
     */
    public GraphicsScope softMask(Gradient gradient) {
        if (gradient == null) {
            throw new IllegalArgumentException("a gradient is needed");
        }
        if (!gradient.isGray()) {
            throw new IllegalArgumentException("a soft mask's gradient is gray: 0 hides, 1 shows");
        }
        double[] bbox = areaIn(matrix(), area());
        Map<java.util.List<Double>, String> names = maskNames.computeIfAbsent(gradient, g -> new java.util.HashMap<>());
        java.util.List<Double> key = valuesKey(bbox);
        String resource = names.get(key);
        if (resource == null) {
            resource = "SM" + (softMasks.size() + 1);
            softMasks.put(resource, new SoftMask(gradient, bbox));
            names.put(key, resource);
        }
        content.saveState().setGraphicsState(resource);
        return new GraphicsScope(this);
    }

    /** The page's area (x0, y0, x1, y1) in its default coordinates. */
    double[] area() {
        return new double[] {0, 0, width, height};
    }

    /** The transformation the open scopes apply, from the coordinates drawn in to the page's. */
    private double[] matrix() {
        double[] m = {1, 0, 0, 1, 0, 0};
        for (GraphicsScope scope : scopes) {
            if (scope.matrix != null) {
                m = multiply(scope.matrix, m);
            }
        }
        return m;
    }

    /** The matrix m × n: transforming by m, then by n. */
    static double[] multiply(double[] m, double[] n) {
        return new double[] {m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
                m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
                m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5]};
    }

    /**
     * The smallest rectangle, in the coordinates that {@code m} maps to the page's, that covers
     * {@code area} (x0, y0, x1, y1) of the page.
     */
    static double[] areaIn(double[] m, double[] area) {
        double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5];
        double det = a * d - b * c;
        double ia = d / det, ib = -b / det, ic = -c / det, id = a / det, ie = (c * f - d * e) / det,
                iff = (b * e - a * f) / det;
        double[][] corners = {{area[0], area[1]}, {area[2], area[1]}, {area[0], area[3]}, {area[2], area[3]}};
        double x0 = Double.POSITIVE_INFINITY, y0 = Double.POSITIVE_INFINITY;
        double x1 = Double.NEGATIVE_INFINITY, y1 = Double.NEGATIVE_INFINITY;
        for (double[] p : corners) {
            double x = ia * p[0] + ic * p[1] + ie;
            double y = ib * p[0] + id * p[1] + iff;
            x0 = Math.min(x0, x);
            y0 = Math.min(y0, y);
            x1 = Math.max(x1, x);
            y1 = Math.max(y1, y);
        }
        return new double[] {x0, y0, x1, y1};
    }

    /**
     * Transforms what is drawn on this page until the returned scope is closed by the matrix
     * [a b c d e f] (8.3.4): a point (x, y) is drawn at (a·x + c·y + e, b·x + d·y + f).
     */
    public GraphicsScope transform(double a, double b, double c, double d, double e, double f) {
        for (double v : new double[] {a, b, c, d, e, f}) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("the numbers must be finite");
            }
        }
        if (a * d - b * c == 0) {
            throw new IllegalArgumentException("the matrix cannot be inverted");
        }
        content.saveState().transform(a, b, c, d, e, f);
        return new GraphicsScope(this, new double[] {a, b, c, d, e, f});
    }

    /** Rotates what is drawn on this page until the returned scope is closed by {@code degrees} counterclockwise about (x, y). */
    public GraphicsScope rotated(double degrees, double x, double y) {
        if (!(Double.isFinite(degrees) && Double.isFinite(x) && Double.isFinite(y))) {
            throw new IllegalArgumentException("the numbers must be finite");
        }
        double cos;
        double sin;
        if (degrees % 90 == 0) { // exact, rather than nearly 0 or 1
            int quarter = (int) (((degrees % 360) + 360) % 360) / 90;
            cos = new double[] {1, 0, -1, 0}[quarter];
            sin = new double[] {0, 1, 0, -1}[quarter];
        } else {
            double radians = degrees * (Math.PI / 180);
            cos = Math.cos(radians);
            sin = Math.sin(radians);
        }
        return transform(cos, sin, -sin, cos, x - cos * x + sin * y, y - sin * x - cos * y);
    }

    /** Draws only inside {@code shape} on this page until the returned scope is closed (8.5.4). */
    public GraphicsScope clip(Shape shape) {
        return clip(shape, false);
    }

    /**
     * Draws only inside {@code shape} on this page until the returned scope is closed (8.5.4). With
     * {@code evenOdd}, areas where subpaths overlap an even number of times are outside.
     */
    public GraphicsScope clip(Shape shape, boolean evenOdd) {
        if (shape == null || shape.isEmpty()) {
            throw new IllegalArgumentException("clip needs a Shape with at least one subpath");
        }
        content.saveState();
        shape.writeTo(content);
        content.clip(evenOdd).endPath();
        return new GraphicsScope(this);
    }

    /** Fills {@code shape} with {@code gradient}, whose coordinates are on the page, like the shape's. */
    public void fillGradient(Shape shape, Gradient gradient) {
        fillGradient(shape, gradient, false);
    }

    /**
     * Fills {@code shape} with {@code gradient} (a {@link LinearGradient} or {@link RadialGradient}),
     * whose coordinates are on the page, like the shape's. With {@code evenOdd}, areas where
     * subpaths overlap an even number of times are not filled.
     */
    public void fillGradient(Shape shape, Gradient gradient, boolean evenOdd) {
        if (shape == null || shape.isEmpty()) {
            throw new IllegalArgumentException("fillGradient needs a Shape with at least one subpath");
        }
        if (gradient == null) {
            throw new IllegalArgumentException("gradient must be a LinearGradient or a RadialGradient");
        }
        String resource = shadingNames.get(gradient);
        if (resource == null) {
            resource = "Sh" + (shadings.size() + 1);
            shadings.put(resource, gradient);
            shadingNames.put(gradient, resource);
        }
        if (gradient.isCmyk()) {
            cmyk = true;
        }
        boolean marked = Structure.begin(this, "Artifact");
        content.saveState();
        shape.writeTo(content);
        content.clip(evenOdd).endPath();
        content.paintShading(resource);
        content.restoreState();
        Structure.end(this, marked);
    }

    /** The Shading resources for this page's gradients, in order of first use. */
    PdfDictionary shadingResources(ColorSpace.Written spaces) {
        PdfDictionary resources = new PdfDictionary();
        shadings.forEach((name, gradient) -> resources.put(name, gradient.toDictionary(spaces)));
        return resources;
    }

    boolean hasShadings() {
        return !shadings.isEmpty();
    }

    /**
     * Draws in {@code layer} (from {@link Document#addLayer}) until the returned scope is closed:
     * what is drawn shows, hides and prints with the layer (8.11.3.2), and so do the annotations,
     * links and form fields added. It nests with the other
     * scopes, and marked content opened inside it must close first.
     *
     * <pre>{@code
     * try (var notes = page.layer(notesLayer)) {
     *     page.drawText("Check these figures", 72, 700);
     * }
     * }</pre>
     *
     * @throws IllegalArgumentException if the layer belongs to another document
     * @throws IllegalStateException if marked content is open on the page
     */
    public GraphicsScope layer(Layer layer) {
        if (layer == null || layer.owner != document) {
            throw new IllegalArgumentException("the layer belongs to another document");
        }
        if (marking) {
            throw new IllegalStateException("a layer cannot start inside marked content; open it first");
        }
        String name = null;
        for (Map.Entry<String, Layer> e : properties.entrySet()) {
            if (e.getValue() == layer) {
                name = e.getKey();
                break;
            }
        }
        if (name == null) {
            name = "OC" + (properties.size() + 1);
            properties.put(name, layer);
        }
        content.beginMarkedContent("OC", name);
        return new GraphicsScope(this, layer);
    }

    /** The layers this page draws in (Properties resources), by resource name, in order of first use. */
    public Map<String, Layer> getLayers() {
        return Collections.unmodifiableMap(properties);
    }

    /** Resource names of the opacities this page uses (ExtGState), in order of first use. */
    public Map<String, Double> getOpacities() {
        return Collections.unmodifiableMap(extGStates);
    }

    /** Resource names of the blend modes this page uses (ExtGState), in order of first use. */
    public Map<String, BlendMode> getBlendModes() {
        return Collections.unmodifiableMap(blendModes);
    }

    /** Whether this page uses opacities, blend modes or soft masks (ExtGState resources). */
    boolean hasExtGStates() {
        return !extGStates.isEmpty() || !blendModes.isEmpty() || !softMasks.isEmpty();
    }

    /**
     * The ExtGState resources: for opacities, stroking (CA) and nonstroking (ca) alike; for blend
     * modes, BM; for soft masks, a luminosity SMask whose group, a form painting the gradient, is
     * added to the document.
     */
    PdfDictionary extGStateResources(ColorSpace.Written spaces) {
        PdfDictionary states = new PdfDictionary();
        extGStates.forEach((name, alpha) -> states.put(name, new PdfDictionary()
                .put("Type", new PdfName("ExtGState")).put("CA", new PdfReal(alpha)).put("ca", new PdfReal(alpha))));
        blendModes.forEach((name, mode) -> states.put(name, new PdfDictionary()
                .put("Type", new PdfName("ExtGState")).put("BM", new PdfName(mode.pdfName()))));
        softMasks.forEach((name, mask) -> {
            PdfDictionary dict = new PdfDictionary().put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"))
                    .put("BBox", PdfArray.of(mask.bbox()[0], mask.bbox()[1], mask.bbox()[2], mask.bbox()[3]))
                    .put("Group", new PdfDictionary().put("Type", new PdfName("Group"))
                            .put("S", new PdfName("Transparency")).put("CS", new PdfName("DeviceGray")))
                    .put("Resources", new PdfDictionary().put("Shading",
                            new PdfDictionary().put("Sh1", mask.gradient().toDictionary(spaces))));
            PdfStream group = new PdfStream(new ContentBuilder().paintShading("Sh1").getData(), dict);
            states.put(name, new PdfDictionary().put("Type", new PdfName("ExtGState")).put("SMask", new PdfDictionary()
                    .put("Type", new PdfName("Mask")).put("S", new PdfName("Luminosity")).put("G", spaces.add(group))));
        });
        return states;
    }

    /** A pattern this page uses, mapped to the page by its matrix (null for none). */
    record PatternUse(Pattern pattern, double[] matrix) {
    }

    private final Map<String, PatternUse> patterns = new LinkedHashMap<>(); // Pattern resources, in order of first use
    // The resource of each pattern drawn with each matrix (null for none), to find it again at once.
    private final Map<Pattern, Map<java.util.List<Double>, String>> patternNames = new java.util.IdentityHashMap<>();

    /** Numbers (null for none) as a key that is equal when they are. */
    private static java.util.List<Double> valuesKey(double[] values) {
        java.util.List<Double> key = new java.util.ArrayList<>();
        if (values != null) {
            for (double v : values) {
                key.add(v + 0.0); // -0.0 is 0.0, as == has it
            }
        }
        return key;
    }

    private void paint(Object color, boolean stroke) {
        if (color instanceof Pattern pattern) {
            double[] m = matrix();
            double[] matrix = sameValues(m, new double[] {1, 0, 0, 1, 0, 0}) ? null : m;
            java.util.List<Double> key = valuesKey(matrix);
            Map<java.util.List<Double>, String> names = patternNames.computeIfAbsent(pattern, p -> new java.util.HashMap<>());
            String resource = names.get(key);
            if (resource == null) {
                resource = "P" + (patterns.size() + 1);
                patterns.put(resource, new PatternUse(pattern, matrix));
                names.put(key, resource);
            }
            if (pattern instanceof Gradient g ? g.isCmyk() : ((TilingPattern) pattern).isCmyk()) {
                cmyk = true;
            }
            if (stroke) {
                content.setStrokePattern(resource);
            } else {
                content.setFillPattern(resource);
            }
            return;
        }
        cmyk |= colorSpaces.setPaint(content, (Paint) color, stroke);
    }

    /** Whether two lists of numbers (or both null) hold the same values, 0 and -0 alike. */
    static boolean sameValues(double[] a, double[] b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    /** Whether this page strokes or fills with patterns (Pattern resources). */
    boolean hasPatterns() {
        return !patterns.isEmpty();
    }

    /** The Pattern resources: tiling patterns added to the document, shading patterns direct. */
    PdfDictionary patternResources(ColorSpace.Written spaces) {
        PdfDictionary resources = new PdfDictionary();
        patterns.forEach((name, use) -> {
            if (use.pattern() instanceof TilingPattern tile) {
                resources.put(name, spaces.add(tile.toStream(use.matrix(), spaces)));
            } else {
                PdfDictionary d = new PdfDictionary().put("Type", new PdfName("Pattern")).put("PatternType", 2)
                        .put("Shading", ((Gradient) use.pattern()).toDictionary(spaces));
                if (use.matrix() != null) {
                    double[] m = use.matrix();
                    d.put("Matrix", PdfArray.of(m[0], m[1], m[2], m[3], m[4], m[5]));
                }
                resources.put(name, d);
            }
        });
        return resources;
    }
}
