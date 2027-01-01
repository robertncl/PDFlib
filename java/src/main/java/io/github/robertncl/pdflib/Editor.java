package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Edits an existing document: draws over or under the content of its pages, rotates pages, adds
 * links, changes the document information, and moves, deletes and adds pages, then saves the result
 * whole or as an incremental update.
 *
 * <p>Implemented from ISO 32000-1:2008: incremental updates (7.5.6), page attributes and
 * inheritance (7.7.3.3, 7.7.3.4), form XObjects (8.10), link annotations (12.5.6.5) and
 * interactive forms (12.7): filling fields in and flattening them into the page.
 *
 * <pre>{@code
 * Editor editor = new Editor(new PdfReader(Path.of("report.pdf")));
 * EditPage page = editor.page(0);
 * page.drawText("DRAFT", 200, 400, "Helvetica-Bold", 72, new Color(1, 0, 0));
 * page.rotate(90);
 * editor.getInfo().setTitle("Report (draft)");
 * editor.save(Path.of("report-draft.pdf"), true);
 * }</pre>
 *
 * <p>What is drawn on a page goes into a form XObject with its own resources, so its font and
 * image names cannot clash with the page's. The page's own content is wrapped in {@code q} and
 * {@code Q}, so whatever graphics state it leaves behind does not move or color the new drawing.
 * Resources shared with other pages are copied, not changed.
 *
 * <p>An encrypted document stays encrypted, with its own encryption dictionary, file identifier and
 * key, so the same passwords open it (7.6). Opened with the owner password, anything may be
 * changed; opened with the user password, only what its permissions allow (Table 22): drawing,
 * rotating, changing the information and flattening fields need {@link Permission#MODIFY}, links
 * and annotations need {@link Permission#ANNOTATE}, new form fields need both, and filling fields in
 * needs {@link Permission#ANNOTATE} or {@link Permission#FILL_FORMS}. Moving, deleting and adding
 * pages needs {@link Permission#MODIFY} or {@link Permission#ASSEMBLE}. Otherwise
 * {@link PdfPermissionException} is thrown.
 */
public final class Editor implements PageOwner {

    private static final int MAX_INHERIT_DEPTH = 64;
    private static final int MAX_SCRIPTS = 1_000_000; // nodes read of the name tree that new ones go in

    private static final int FLATTENED = 50; // what one annotation of a page being flattened counts for
    private static final double[] DEFAULT_BOX = {0, 0, 612, 792}; // US Letter, for a page without a MediaBox

    private final PdfReader reader;
    private final DocumentInfo info = new DocumentInfo();
    private List<PdfReference> refs;
    private final Map<Integer, EditPage> pages = new HashMap<>(); // those opened, by their index in the file
    private final List<Object> order = new ArrayList<>(); // the pages: new ones, or indexes in the file
    private Map<Object, Integer> positions; // in order, found when first needed
    private final Map<Font, String> fonts = new LinkedHashMap<>(); // font -> resource name, in order of first use
    private final Map<TrueTypeFont, Map<Integer, String>> glyphs = new HashMap<>(); // what each TrueType font draws
    private final Map<Image, String> images = new IdentityHashMap<>(); // image -> resource name
    private final List<Image> imageOrder = new ArrayList<>();
    private Map<String, Forms.Node> nodes; // the form's fields by full name, read when first needed
    private final Map<String, Forms.Fill> fills = new LinkedHashMap<>(); // values set, in the order first set
    private final Forms.Filling filling;
    private boolean flatten;
    private Set<String> fieldNames;
    private TreeSet<String> fullNames; // of the file's fields
    private Signing signing;
    private final List<Layer> layers = new ArrayList<>();
    private final Action.Acting actions = new Action.Acting();
    private final List<List<Layer>> radioGroups = new ArrayList<>();
    private final List<Layers.StateChange> layerChanges = new ArrayList<>(); // existing layers' new states, in order
    // Certificates, OCSP responses and CRLs to add to the DSS.
    private final List<List<byte[]>> validation = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    private int highestReference = -1; // found when first needed
    private final Structure.Tags tags = new Structure.Tags(); // what is added; its root is not written itself
    private Map<String, String> fileRoles = Map.of(); // structure types the document has already

    /** A signature to make: see {@link #sign(Signer, SignatureOptions)}. */
    private record Signing(Signer signer, String name, Forms.Node node, EditPage page, double[] rect, String reason,
            String location, String contactInfo, OffsetDateTime time, TimestampAuthority timestamp,
            Certification certify, FieldLock lock) {
        // signer is null for a document time stamp, and page for a field the document has
    }

    public Editor(PdfReader reader) {
        this.reader = reader;
        this.filling = new Forms.Filling(reader);
        this.refs = reader.getPageReferences();
        for (int i = 0; i < refs.size(); i++) {
            order.add(i);
        }
    }

    public PdfReader getReader() {
        return reader;
    }

    /** The document information: fields set here replace the document's; the others are kept. */
    public DocumentInfo getInfo() {
        return info;
    }

    public int getPageCount() {
        return order.size();
    }

    private void checkIndex(int index, int end) {
        if (index < 0 || index >= end) {
            throw new IndexOutOfBoundsException(
                    "page index " + index + " is out of range for a document of " + order.size() + " pages");
        }
    }

    int position(EditPage page) {
        if (positions == null) {
            positions = new HashMap<>();
            for (int i = 0; i < order.size(); i++) {
                positions.put(order.get(i), i);
            }
        }
        Integer position = positions.get(page.source() != null ? page.source() : page);
        if (position == null) {
            throw new IllegalStateException("the page was deleted");
        }
        return position;
    }

    /** The page in a place of {@link #order}, or null if it is one of the file that was not opened. */
    private EditPage opened(Object slot) {
        return slot instanceof EditPage page ? page : pages.get(slot);
    }

    /** The new pages and those of the file that were opened, without the deleted ones, in order. */
    private List<EditPage> edited() {
        return order.stream().map(this::opened).filter(java.util.Objects::nonNull).toList();
    }

    /** The object of a page in {@link #order} as it is saved, or null if it gets one from the PageArranger. */
    private PdfReference reference(Object slot) {
        EditPage page = opened(slot);
        return page != null ? page.ref() : refs.get((Integer) slot);
    }

    /**
     * Whether one of these pages is no object of its own, or is listed by the page tree again: then each
     * page becomes an object, so that what is done to one is not done to the others.
     */
    private boolean sharePages(List<EditPage> edited) {
        Set<PdfObject> shared = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < refs.size(); i++) {
            if (refs.get(i) == null) {
                shared.add(reader.pageList().get(i));
            }
        }
        return edited.stream().anyMatch(page -> page.source() != null && shared.contains(page.dictionary()));
    }

    /** Whether pages were moved, deleted or added. */
    private boolean arranged() {
        if (order.size() != refs.size()) {
            return true;
        }
        for (int i = 0; i < order.size(); i++) {
            if (!(order.get(i) instanceof Integer source) || source != i) {
                return true;
            }
        }
        return false;
    }

    /** As {@link #insertPage(int, double, double)}, with the size {@link PageSize#A4}. */
    public EditPage insertPage(int index) {
        return insertPage(index, PageSize.A4);
    }

    /** As {@link #insertPage(int, double, double)}. */
    public EditPage insertPage(int index, PageSize size) {
        return insertPage(index, size.width(), size.height());
    }

    /**
     * Adds an empty page before the page at {@code index}, or after the last page if {@code index} is
     * {@link #getPageCount()}, and returns it, to draw on as on any other.
     */
    public EditPage insertPage(int index, double width, double height) {
        checkIndex(index, order.size() + 1);
        if (!(width > 0 && width < Double.POSITIVE_INFINITY && height > 0 && height < Double.POSITIVE_INFINITY)) {
            throw new IllegalArgumentException("a page needs a width and a height above zero");
        }
        PdfDictionary dictionary = new PdfDictionary()
                .put("Type", new PdfName("Page"))
                .put("MediaBox", PdfArray.of(0, 0, width, height))
                .put("Resources", new PdfDictionary());
        EditPage page = new EditPage(this, null, new PdfReference(1), dictionary, new double[] {0, 0, width, height}, 0);
        order.add(index, page);
        positions = null;
        return page;
    }

    /** As {@link #insertPages(int, PdfReader, int[], boolean, boolean, boolean)}: all pages, with all that comes along. */
    public void insertPages(int index, PdfReader source) {
        insertPages(index, source, null, true, true, true);
    }

    /** As {@link #insertPages(int, PdfReader, int[], boolean, boolean, boolean)}, with all that comes along. */
    public void insertPages(int index, PdfReader source, int... indexes) {
        insertPages(index, source, indexes, true, true, true);
    }

    /**
     * Adds copies of pages of another document before the page at {@code index}, or after the last page if
     * {@code index} is {@link #getPageCount()}: the pages at {@code indexes} in {@code source}, or all of them if
     * that is null. They can be changed with {@link #page} like the others. {@code source} can be the editor's
     * own reader: this copies pages, as they are in the file, and the copies share its images and fonts.
     *
     * <p>They come with what {@link Assembler#addPages(PdfReader, int[], boolean, boolean, boolean)} keeps: links
     * between them, the bookmarks that open them, their form fields (one that is called as another gets a new
     * name, such as {@code name_2}) and, if this document is tagged, their structure elements.
     * {@code bookmarks}, {@code forms} and {@code tags} say which of these. Fields that come with the pages can
     * be filled in when the document is saved and opened again.
     */
    public void insertPages(int index, PdfReader source, int[] indexes, boolean bookmarks, boolean forms, boolean tags) {
        checkIndex(index, order.size() + 1);
        List<PdfDictionary> listed = source.pageList();
        int[] chosen = indexes != null ? indexes : java.util.stream.IntStream.range(0, listed.size()).toArray();
        for (int i : chosen) {
            if (i < 0 || i >= listed.size()) {
                throw new IndexOutOfBoundsException(
                        "page index " + i + " is out of range for a document of " + listed.size() + " pages");
            }
        }
        Inserter.Insertion insertion = new Inserter.Insertion(source, bookmarks, forms, tags);
        List<Object> added = new ArrayList<>();
        for (int i : chosen) {
            double[] corners = corners(source, listed.get(i));
            EditPage page = new EditPage(this, null, new PdfReference(1), listed.get(i),
                    corners != null ? corners : DEFAULT_BOX.clone(), rotation(source, listed.get(i)));
            page.inserted = insertion;
            page.insertedIndex = i;
            page.measured = corners != null;
            added.add(page);
        }
        order.addAll(index, added);
        positions = null;
    }

    /** Moves the page at {@code index}, so that it is the page at {@code to} afterwards. */
    public void movePage(int index, int to) {
        checkIndex(index, order.size());
        checkIndex(to, order.size());
        order.add(to, order.remove(index));
        positions = null;
    }

    /**
     * Deletes the page at {@code index}, and what belongs to it: its annotations, its form fields (a
     * field that is on other pages too stays there), the bookmarks and named destinations that open
     * it, and its content in the structure tree. Links to it on other pages lead nowhere.
     *
     * <p>Saved whole, the document no longer has the page's content, unless other pages use it too; an
     * incremental save keeps it in the earlier version of the document that stays in the file.
     */
    public void deletePage(int index) {
        checkIndex(index, order.size());
        checkDeletable(order.get(index));
        order.remove(index);
        positions = null;
    }

    /**
     * Keeps only the pages at {@code indexes}, in that order, and deletes the others as
     * {@link #deletePage} does.
     */
    public void selectPages(List<Integer> indexes) {
        Set<Integer> keep = new HashSet<>();
        List<Object> chosen = new ArrayList<>();
        for (int index : indexes) {
            checkIndex(index, order.size());
            keep.add(index);
            chosen.add(order.get(index));
        }
        if (keep.size() < chosen.size()) {
            throw new IllegalArgumentException("a page can be selected only once");
        }
        for (int i = 0; i < order.size(); i++) {
            if (!keep.contains(i)) {
                checkDeletable(order.get(i));
            }
        }
        order.clear();
        order.addAll(chosen);
        positions = null;
    }

    private void checkDeletable(Object slot) {
        EditPage page = opened(slot);
        if (page != null && page.signature) {
            throw new IllegalStateException("the page has the new signature field, so it cannot be deleted");
        }
        if (page != null && tags.on && page.changed()) {
            throw new IllegalStateException("the page has new tagged content, so it cannot be deleted in the same edit");
        }
    }

    /** Whether what is added goes in the document's structure tree; see {@link #setTagged}. */
    public boolean isTagged() {
        return tags.on;
    }

    /**
     * Makes what is added go in the document's structure tree, as in a tagged {@link Document}:
     * drawing calls make elements, and {@link Page#mark} and {@link #group} name them. Off by default.
     * The document must be tagged itself; call this before changing pages. New elements go after what
     * the tree has of their page.
     *
     * @throws IllegalStateException if the document is not tagged, or pages were changed already
     */
    public void setTagged(boolean tagged) {
        if (tagged && !(reader.resolve(reader.getCatalog().get("StructTreeRoot")) instanceof PdfDictionary)) {
            throw new IllegalStateException("the document is not tagged: it has no structure tree to add to");
        }
        if (edited().stream().anyMatch(EditPage::changed)) {
            throw new IllegalStateException("set tagged before changing pages");
        }
        if (tagged && !tags.on) {
            fileRoles = StructureEdit.fileRoles(reader);
            Map<String, String> own = new LinkedHashMap<>(tags.roles);
            tags.roles.clear();
            tags.roles.putAll(fileRoles);
            tags.roles.putAll(own);
        }
        tags.on = tagged;
    }

    /** Lets {@link Page#mark} and {@link #group} take a structure type of your own; see {@link Document#addRole}. */
    public void addRole(String name, String role) {
        tags.addRole(name, role);
    }

    /** As {@link #group(String, String)}, with no alternate text. */
    public StructureGroup group(String tag) {
        return group(tag, null);
    }

    /** Opens a structure element that holds the elements made until it is closed; see {@link Document#group}. */
    public StructureGroup group(String tag, String alt) {
        return tags.group(tag, alt);
    }

    @Override
    public Structure.Tags tags() {
        return tags;
    }

    /** A page attribute, from the page or the nearest page tree node that has it (7.7.3.4). */
    static PdfObject inherited(PdfReader reader, PdfDictionary page, String key) {
        PdfObject node = page;
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < MAX_INHERIT_DEPTH; i++) {
            if (!(node instanceof PdfDictionary dict)) {
                break;
            }
            if (dict.containsKey(key)) {
                return reader.resolve(dict.get(key));
            }
            if (!(dict.get("Parent") instanceof PdfReference parent) || !seen.add(parent.getNumber())) {
                break;
            }
            node = reader.resolve(parent);
        }
        return PdfNull.INSTANCE;
    }

    private static Double number(PdfObject obj) {
        if (obj instanceof PdfInteger i) {
            return (double) i.getValue();
        }
        if (obj instanceof PdfReal r) {
            return r.getValue();
        }
        return null;
    }

    /** The page at {@code index} (from zero), to draw on, rotate or add links to. */
    public EditPage page(int index) {
        checkIndex(index, order.size());
        EditPage page = opened(order.get(index));
        if (page == null) {
            Integer source = (Integer) order.get(index);
            PdfReference ref = refs.get(source);
            PdfDictionary dictionary = reader.pageList().get(source); // without a reference, it gets one when saved
            double[] corners = corners(reader, dictionary);
            if (corners == null) {
                throw new PdfSyntaxException("page " + index + " has an empty media box");
            }
            page = new EditPage(this, source, ref, dictionary, corners, rotation(reader, dictionary));
            pages.put(source, page);
        } else if (!page.measured) {
            throw new PdfSyntaxException("page " + index + " has an empty media box");
        }
        return page;
    }

    /** The corners of a page's media box, or null if it is empty. */
    private static double[] corners(PdfReader reader, PdfDictionary page) {
        double[] corners = DEFAULT_BOX.clone();
        if (inherited(reader, page, "MediaBox") instanceof PdfArray box && box.size() == 4) {
            Double[] values = new Double[4];
            boolean ok = true;
            for (int i = 0; i < 4; i++) {
                values[i] = number(reader.resolve(box.get(i)));
                ok &= values[i] != null;
            }
            if (ok) {
                corners = new double[] {Math.min(values[0], values[2]), Math.min(values[1], values[3]),
                    Math.max(values[0], values[2]), Math.max(values[1], values[3])};
            }
        }
        return corners[2] > corners[0] && corners[3] > corners[1] ? corners : null;
    }

    /** How a page is turned. */
    private static int rotation(PdfReader reader, PdfDictionary page) {
        return inherited(reader, page, "Rotate") instanceof PdfInteger r
                ? (int) (Math.floorMod(r.getValue(), 360L) / 90 * 90) : 0;
    }

    @Override
    public String fontResource(Font font, String text, List<TextLine> lines) {
        return Font.use(fonts, glyphs, font, text, lines);
    }

    @Override
    public String imageResource(Image image) {
        String resource = images.get(image);
        if (resource == null) {
            resource = "Im" + (images.size() + 1);
            images.put(image, resource);
            imageOrder.add(image);
        }
        return resource;
    }

    // -- form fields ------------------------------------------------------------------------------

    private Map<String, Forms.Node> fields() {
        if (nodes == null) {
            nodes = new LinkedHashMap<>();
            for (Forms.Node node : Forms.fieldNodes(reader)) {
                nodes.putIfAbsent(node.name, node);
            }
        }
        return nodes;
    }

    /**
     * Fills in a text field or a choice, by its full name as {@link PdfReader#getFields()} gives
     * it; for a check box, the name of a state; for a radio group, the value of a button
     * ({@code "Off"} for none). The field gets a new appearance, drawn in the standard font its
     * default appearance names (Helvetica if it names another font).
     *
     * @throws IllegalArgumentException if there is no such field or it cannot take the value
     */
    public void setField(String name, String value) {
        setFieldValue(name, java.util.Objects.requireNonNull(value, "value"), null);
    }

    /**
     * As {@link #setField(String, String)}, with the text drawn in {@code font}, which is embedded
     * and becomes the field's font.
     */
    public void setField(String name, String value, TrueTypeFont font) {
        setFieldValue(name, java.util.Objects.requireNonNull(value, "value"),
                java.util.Objects.requireNonNull(font, "font"));
    }

    /**
     * Chooses the options of a list box, by its full name: none if {@code values} is empty, and more
     * than one only if the list box takes several. (An empty text chooses none of a choice's options.)
     *
     * @throws IllegalArgumentException if there is no such field or it cannot take the values
     */
    public void setField(String name, List<String> values) {
        setFieldValue(name, List.copyOf(values), null);
    }

    /** As {@link #setField(String, List)}, with the options drawn in {@code font}, which is embedded. */
    public void setField(String name, List<String> values, TrueTypeFont font) {
        setFieldValue(name, List.copyOf(values), java.util.Objects.requireNonNull(font, "font"));
    }

    /** Checks or unchecks a check box, by its full name. */
    public void setField(String name, boolean checked) {
        setFieldValue(name, checked, null);
    }

    /**
     * Fills in the fields that form data has values for, as {@link #setField(String, String)} does;
     * those it lists without a value stay as they are.
     *
     * @return the names of those that could not be set: the document has no such field, or it cannot
     *     take the value
     */
    public List<String> setFields(FormData data) {
        return setFields(data, null);
    }

    /** As {@link #setFields(FormData)}, with text drawn in {@code font}, which is embedded, unless it is null. */
    public List<String> setFields(FormData data, TrueTypeFont font) {
        List<String> failed = new ArrayList<>();
        data.getValues().forEach((name, values) -> {
            if (values.isEmpty()) {
                return;
            }
            Forms.Node node = fields().get(name);
            boolean state = node != null && (node.kind().equals("checkbox") || node.kind().equals("radio"));
            try {
                setFieldValue(name, values.size() == 1 ? values.get(0) : List.copyOf(values), state ? null : font);
            } catch (IllegalArgumentException e) {
                failed.add(name);
            }
        });
        return failed;
    }

    private void setFieldValue(String name, Object value, TrueTypeFont font) {
        Forms.Node node = fields().get(name);
        if (node == null) {
            throw new IllegalArgumentException("the document has no field named '" + name + "'");
        }
        Forms.Fill fill = Forms.planFill(filling, node, value, font);
        Forms.recordText(this, fill.font, fill.texts, fill.typed, fill.lines);
        fills.put(name, fill);
    }

    /**
     * Adds a layer to the document, after any it has; draw in it with {@link Page#layer(Layer)}.
     * The arguments are as for {@link Document#addLayer(String, boolean, Boolean, boolean, Layer)}
     * ({@code parent} is a layer added here). A file older than PDF 1.5 is marked 1.5.
     */
    public Layer addLayer(String name, boolean visible, Boolean printable, boolean locked, Layer parent) {
        Layer layer = new Layer(this, name, visible, printable, locked, parent);
        layers.add(layer);
        return layer;
    }

    /** Adds a layer that is shown when the document opens, or hidden. */
    public Layer addLayer(String name, boolean visible) {
        return addLayer(name, visible, null, false, null);
    }

    /** Adds a layer that is shown when the document opens. */
    public Layer addLayer(String name) {
        return addLayer(name, true);
    }

    /** As {@link Document#addLayerRadioGroup(List)}, for layers added here. */
    public void addLayerRadioGroup(List<Layer> layers) {
        radioGroups.add(Layers.checkRadioGroup(layers, this));
    }

    /**
     * Shows or hides, when the document opens, the file's layer {@code index} (in the list
     * {@link PdfReader#getLayers()} gives). Showing a layer of a radio group hides the others in
     * it. The default configuration's ON and OFF arrays (8.11.4.3) are changed; a layer's print
     * setting, if it has one, still applies when printing.
     *
     * @throws IndexOutOfBoundsException if the file has no such layer
     * @throws IllegalArgumentException if the layer is a direct object, which the configuration
     *     cannot refer to
     */
    public void setLayerVisible(int index, boolean visible) {
        layerChanges.add(new Layers.StateChange(existingLayer(index), false, visible));
    }

    /**
     * Stops the user from showing or hiding the file's layer {@code index} (in the list
     * {@link PdfReader#getLayers()} gives), or lets them again (the configuration's Locked array).
     *
     * @throws IndexOutOfBoundsException if the file has no such layer
     * @throws IllegalArgumentException if the layer is a direct object
     */
    public void setLayerLocked(int index, boolean locked) {
        layerChanges.add(new Layers.StateChange(existingLayer(index), true, locked));
    }

    private PdfReference existingLayer(int index) {
        List<PdfObject> groups = Layers.groups(reader);
        if (index < 0 || index >= groups.size()) {
            throw new IndexOutOfBoundsException(
                    "the document has " + groups.size() + " layers; there is no layer " + index);
        }
        if (!(groups.get(index) instanceof PdfReference ref)) {
            throw new IllegalArgumentException("the layer is a direct object, which the configuration cannot refer to");
        }
        return ref;
    }

    /**
     * Adds validation data to the document security store (DSS) for long-term validation of its
     * signatures (PAdES B-LT): certificates ({@link CertificateInfo}, or DER), OCSP responses (RFC
     * 6960) and certificate revocation lists (RFC 5280), each DER. Each is checked to be what it
     * claims (an IllegalArgumentException if not); what the DSS holds already is kept and not
     * added again. Write incrementally to keep the signatures valid; a document time stamp after
     * it ({@link #timestamp}) then protects the data too.
     */
    public void addValidationData(List<?> certificates, List<byte[]> ocspResponses, List<byte[]> crls) {
        List<List<byte[]>> items = Validation.prepare(certificates, ocspResponses, crls);
        for (int i = 0; i < 3; i++) {
            List<byte[]> kept = validation.get(i);
            List<byte[]> all = new ArrayList<>(kept);
            all.addAll(items.get(i));
            List<byte[]> unique = Validation.unique(all);
            kept.clear();
            kept.addAll(unique);
        }
    }

    /**
     * Draws every form field into its page as it looks now, with the values set by
     * {@link #setField}, and removes the form: the result can no longer be filled in. Widgets
     * that are not seen on the screen (hidden, or NoView) are dropped. A field that has no
     * appearance in the file is drawn from its value, as {@link #setField} would draw it, and so are
     * all texts and choices if the form asks viewers for that (NeedAppearances), since the file may
     * then show old values. Saving throws an IllegalArgumentException if the standard fonts cannot
     * show such a value.
     */
    public void flattenFields() {
        flatten = true;
    }

    /** Signs the document, in a new invisible field; see {@link #sign(Signer, SignatureOptions)}. */
    public void sign(Signer signer) {
        sign(signer, new SignatureOptions());
    }

    /**
     * Signs the document when it is written (12.8). The signature covers the whole file as
     * written, so it is the last change: sign once an edit, and write incrementally to keep
     * earlier signatures valid.
     *
     * <p>The options name an empty signature field of the document to sign, or the new field to
     * make (Signature1, Signature2... by default) on a page (the first by default). A rectangle
     * makes the new field visible, showing who signed and when; without one the signature is
     * invisible. The signing time is now unless the options give one.
     */
    public void sign(Signer signer, SignatureOptions options) {
        java.util.Objects.requireNonNull(signer, "signer");
        Forms.Node node = options.field != null ? fields().get(options.field) : null;
        if (options.lock != null && node != null && ownLock(node) != null) {
            throw new IllegalArgumentException(
                    "the field '" + options.field + "' says itself which fields it locks: give no lock");
        }
        if (options.certify != null && fields().values().stream()
                .anyMatch(other -> other.kind().equals("signature") && other.inherited.get("V") != null)) {
            throw new IllegalArgumentException("a certification signature must be the document's first signature");
        }
        newSignature(signer, options);
    }

    /** What an empty signature field says that its signature is to lock (12.7.4.5), or null. */
    private FieldLock ownLock(Forms.Node node) {
        return FieldLock.read(reader, reader.resolve(node.dictionary.get("Lock")));
    }

    /**
     * Adds a document time stamp when the document is written (ISO 32000-2, 12.8.5; PAdES B-LTA):
     * the authority's token covers the whole file, as a signature would, and proves it existed at
     * that time. Like a signature, it is the last change of an edit. It goes in a new, invisible
     * field (Timestamp1, Timestamp2...).
     */
    public void timestamp(TimestampAuthority authority) {
        timestamp(authority, null);
    }

    /** A document time stamp in the empty signature field {@code field}, or a new field of that name. */
    public void timestamp(TimestampAuthority authority, String field) {
        java.util.Objects.requireNonNull(authority, "authority");
        SignatureOptions options = new SignatureOptions().timestamp(authority);
        options.field = field;
        newSignature(null, options);
    }

    private void newSignature(Signer signer, SignatureOptions options) {
        if (signing != null) {
            throw new IllegalStateException("a document is signed once an edit: save it, then sign it again");
        }
        OffsetDateTime time = options.time != null ? options.time
                : OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        String field = options.field;
        Forms.Node node = field != null ? fields().get(field) : null;
        if (node != null) {
            if (!node.kind().equals("signature")) {
                throw new IllegalArgumentException("the field '" + field + "' is not a signature field");
            }
            if (node.inherited.get("V") != null) {
                throw new IllegalArgumentException("the field '" + field + "' is already signed");
            }
            if (options.rect != null) {
                throw new IllegalArgumentException("an existing field keeps its place: give no rect");
            }
            if (node.ref == null || node.widgets.isEmpty()) {
                throw new PdfUnsupportedException("the signature field is not an indirect object with a widget");
            }
            signing = new Signing(signer, node.name, node, null, new double[4], options.reason, options.location,
                    options.contactInfo, time, options.timestamp, options.certify,
                    signer == null ? null : options.lock != null ? options.lock : ownLock(node));
            return;
        }
        if (field == null) {
            String prefix = signer != null ? "Signature" : "Timestamp";
            for (int number = 1; ; number++) {
                try {
                    claimFieldName(prefix + number);
                    field = prefix + number;
                    break;
                } catch (IllegalArgumentException e) {
                    // taken: try the next number
                }
            }
        } else {
            Forms.checkName(field);
            claimFieldName(field);
        }
        EditPage target = page(options.page);
        if (options.rect != null && target.signaturePlace == null) {
            target.signaturePlace = Structure.place(target, "Form", null);
        }
        target.signature = true;
        signing = new Signing(signer, field, null, target, options.rect != null ? options.rect : new double[4],
                options.reason, options.location, options.contactInfo, time, options.timestamp,
                options.certify, options.lock);
    }

    @Override
    public void claimFieldName(String name) {
        if (fieldNames == null) {
            fieldNames = new HashSet<>(fields().keySet());
            fullNames = new TreeSet<>(fieldNames);
        }
        // Taken too: the name of a field that others are in, which their full names start with.
        String inside = fullNames.ceiling(name + ".");
        if (inside != null && inside.startsWith(name + ".") || !fieldNames.add(name)) {
            throw new IllegalArgumentException("the document already has a field named '" + name + "'");
        }
    }

    /** What happens when a viewer opens the document, or null if it was not set, whatever the file has. */
    public Action getOpenAction() {
        return actions.open;
    }

    /** Sets what happens when a viewer opens the document, such as going to one of its pages; null for the one that the file has. */
    public void setOpenAction(Action action) {
        actions.open = Action.check(action, this);
    }

    /**
     * Adds a script that viewers which run scripts run when they open the document (12.6.4.16), before the open
     * action: for functions that the scripts of links and pages use. They run in the order of their names.
     * It takes the place of a script of the file that has the name.
     */
    public void addScript(String name, String code) {
        actions.addScript(name, code);
    }

    @Override
    public void checkPage(Page page) {
        if (!(page instanceof EditPage) || page.owner() != this) {
            throw new IllegalArgumentException("the page belongs to another document");
        }
    }

    // -- the changes ------------------------------------------------------------

    private record Replaced(PdfReference ref, PdfObject obj) {
    }

    /** Adds the new layers and those of inserted pages (or null) to the catalog's OCProperties, keeping the file's own. */
    private void writeLayers(Changes c, Map<Layer, PdfReference> refs, Layers.Settings inserted, PdfReference catalogRef,
            Function<PdfObject, PdfObject> current) {
        PdfDictionary original = (PdfDictionary) current.apply(catalogRef);
        PdfDictionary catalog = new PdfDictionary(original.entries());
        PdfObject entry = catalog.get("OCProperties");
        PdfObject existing = current.apply(entry);
        PdfDictionary properties = existing instanceof PdfDictionary d ? new PdfDictionary(d.entries()) : new PdfDictionary();
        if (!layers.isEmpty() || inserted != null) {
            List<PdfObject> groups = new ArrayList<>();
            if (current.apply(properties.get("OCGs")) instanceof PdfArray old) {
                groups.addAll(old.items());
            }
            layers.forEach(layer -> groups.add(refs.get(layer)));
            if (inserted != null) {
                groups.addAll(inserted.groups);
            }
            properties.put("OCGs", new PdfArray(groups));
        }
        PdfObject configEntry = properties.get("D");
        PdfObject existingConfig = current.apply(configEntry);
        PdfDictionary base = existingConfig instanceof PdfDictionary b ? b : null;
        if (!layerChanges.isEmpty()) {
            base = Layers.changeStates(base != null ? base : new PdfDictionary(), layerChanges, current::apply);
        }
        PdfDictionary config = Layers.configuration(layers, radioGroups, refs, false, base, current::apply);
        if (inserted != null) {
            inserted.addTo(config, current::apply);
        }
        if (configEntry instanceof PdfReference configRef && existingConfig instanceof PdfDictionary) {
            c.replaced.put(configRef.getNumber(), new Replaced(configRef, config));
        } else {
            properties.put("D", config);
        }
        if (entry instanceof PdfReference entryRef && existing instanceof PdfDictionary) {
            c.replaced.put(entryRef.getNumber(), new Replaced(entryRef, properties));
        } else {
            catalog.put("OCProperties", properties);
        }
        if (reader.getVersion().compareTo("1.5") < 0) {
            catalog.put("Version", new PdfName("1.5")); // optional content is PDF 1.5 (7.7.2)
        }
        if (!catalog.equals(original)) {
            c.replaced.put(catalogRef.getNumber(), new Replaced(catalogRef, catalog));
        }
    }

    /** Writes the open action into the catalog, and the scripts into the name tree that it has for them. */
    private void writeActions(Changes c, Action.Context context, PdfReference catalogRef, PageArranger.Output objects) {
        PdfDictionary catalog = new PdfDictionary(((PdfDictionary) objects.current(catalogRef)).entries());
        if (actions.open != null) {
            catalog.put("OpenAction", actions.open.dictionary(context));
        }
        if (actions.hasScripts()) {
            PdfObject entry = catalog.get("Names");
            PdfDictionary old = objects.current(entry) instanceof PdfDictionary d ? d : null;
            PdfDictionary names = old != null ? new PdfDictionary(old.entries()) : new PdfDictionary();
            Map<PdfString, PdfObject> others = new HashMap<>(); // a name is in the tree once: of several, the first counts
            if (names.containsKey("JavaScript")) {
                Set<PdfObject> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                int[] count = {0};
                for (PageArranger.Pair pair : PageArranger.pairs(objects, names.get("JavaScript"), "Names", () -> {
                    if (++count[0] > MAX_SCRIPTS) {
                        throw new PdfSyntaxException("the document has more than " + MAX_SCRIPTS + " scripts: too many to add to");
                    }
                })) {
                    if (objects.current(pair.key()) instanceof PdfString key && seen.add(key)) {
                        others.putIfAbsent(key, pair.value());
                    }
                }
            }
            names.put("JavaScript", c.add(actions.tree(others)));
            if (entry instanceof PdfReference ref && old != null) {
                c.put(ref, names);
            } else {
                catalog.put("Names", names);
            }
        }
        c.put(catalogRef, catalog);
    }

    /** Adds the validation data to the document's DSS, after what it already holds. */
    private void writeDss(Changes c, PdfReference catalogRef, Function<PdfObject, PdfObject> current) {
        PdfDictionary catalog = new PdfDictionary(((PdfDictionary) current.apply(catalogRef)).entries());
        PdfObject entry = catalog.get("DSS");
        PdfObject existing = current.apply(entry);
        PdfDictionary dss = existing instanceof PdfDictionary d ? new PdfDictionary(d.entries()) : new PdfDictionary();
        if (!(existing instanceof PdfDictionary)) {
            dss.put("Type", new PdfName("DSS"));
        }
        for (int i = 0; i < 3; i++) {
            String key = Validation.KEYS[i];
            List<PdfObject> array = new ArrayList<>();
            java.util.Set<java.nio.ByteBuffer> held = new java.util.HashSet<>();
            if (existing instanceof PdfDictionary old) {
                if (reader.resolve(old.get(key)) instanceof PdfArray whole) {
                    array.addAll(whole.items()); // kept whole, even past MAX_ITEMS
                }
                for (Validation.Entry e : Validation.entries(reader, old, key)) {
                    held.add(java.nio.ByteBuffer.wrap(e.data()));
                }
            }
            for (byte[] der : validation.get(i)) {
                if (held.add(java.nio.ByteBuffer.wrap(der))) {
                    array.add(c.add(new PdfStream(der, new PdfDictionary())));
                }
            }
            if (!array.isEmpty()) {
                dss.put(key, new PdfArray(array));
            }
        }
        if (entry instanceof PdfReference ref && existing instanceof PdfDictionary) {
            c.replaced.put(ref.getNumber(), new Replaced(ref, dss));
        } else {
            catalog.put("DSS", dss);
            c.replaced.put(catalogRef.getNumber(), new Replaced(catalogRef, catalog));
        }
    }

    /**
     * Rewrites a page's content without what lies in its redaction areas, into {@code d}; returns
     * the page's annotations without those in the areas. Notes the page in {@code redactors} and the
     * annotations taken out in {@code removed}.
     */
    private List<PdfObject> redact(EditPage page, PdfDictionary d, List<PdfObject> annots, Changes c,
            Function<PdfObject, PdfObject> current, Copies copies, Map<Integer, Redactor.Traces> redactors,
            Set<Integer> removed) {
        List<double[]> areas = page.redactions;
        List<PdfObject> kept = new ArrayList<>();
        List<Map<PdfArray, double[]>> seen = List.of(new IdentityHashMap<>(), new IdentityHashMap<>());
        for (PdfObject entry : annots) {
            if (current.apply(entry) instanceof PdfDictionary annot && Redactor.annotationBoxes(reader, annot, seen).stream()
                    .anyMatch(box -> Redactor.hits(box, areas))) {
                if (new PdfName("Widget").equals(annot.get("Subtype"))) {
                    throw new IllegalStateException("a form field lies under a redaction area on page "
                            + (page.getIndex() + 1) + ": flatten the form (flattenFields), save, then redact");
                }
                if (entry instanceof PdfReference ref) {
                    removed.add(ref.getNumber());
                }
                continue;
            }
            kept.add(entry);
        }
        // Pop-ups go with the annotations they belong to.
        List<PdfObject> out = new ArrayList<>();
        for (PdfObject entry : kept) {
            if (current.apply(entry) instanceof PdfDictionary annot && annot.get("Parent") instanceof PdfReference parent
                    && removed.contains(parent.getNumber())) {
                if (entry instanceof PdfReference ref) {
                    removed.add(ref.getNumber());
                }
                continue;
            }
            out.add(entry);
        }
        PdfDictionary resources = inherited(reader, d, "Resources") instanceof PdfDictionary r ? r : null;
        Redactor.Page redacted = Redactor.redact(reader, TextExtractor.pageContent(reader, d), resources, areas, c::add,
                copies::count, page.getBox());
        Redactor.Result result = redacted.result();
        redactors.put(page.ref().getNumber(), redacted.traces());
        d.put("Contents", c.add(new PdfStream(Filters.flateEncode(result.content()),
                new PdfDictionary().put("Filter", new PdfName("FlateDecode")))));
        if (result.resources() != null) {
            d.put("Resources", result.resources());
        } else if (resources != null) {
            d.put("Resources", resources);
        }
        d.remove("Thumb");
        d.remove("PieceInfo"); // an application's own data, often the page as it was
        d.remove("Metadata"); // these describe the page as it was, or hold what it was made from
        d.remove("AF");
        return out;
    }

    /** The objects to write; see {@link #changes}. */
    private static final class Changes {
        final int start;
        final TreeMap<Integer, Replaced> replaced = new TreeMap<>();
        final List<PdfObject> added = new ArrayList<>();
        PdfObject info;
        PdfReference signature; // the signature dictionary, whose value is filled in last
        PdfReference signatureWidget;
        Integer signatureKey; // the widget's in the parent tree

        Changes(int start) {
            this.start = start;
        }

        PdfReference add(PdfObject obj) {
            if ((long) start + added.size() + 1 >= Integer.MAX_VALUE) {
                throw noRoom();
            }
            added.add(obj);
            return new PdfReference(start + added.size() - 1, 0);
        }

        PdfReference reserve() {
            return add(PdfNull.INSTANCE);
        }

        void set(PdfReference ref, PdfObject obj) {
            added.set(ref.getNumber() - start, obj);
        }

        /** Replaces an object of the file or a new one. */
        void put(PdfReference ref, PdfObject obj) {
            if (ref.getNumber() >= start) {
                set(ref, obj);
            } else {
                replaced.put(ref.getNumber(), new Replaced(ref, obj));
            }
        }
    }

    /** Copies the inserted pages, with their fields. */
    private Inserter insert(List<Inserter.Copied> copied, StructureEdit.Output out) {
        List<Inserter.Copied> pages = copied;
        if (flatten) { // their fields are only shown, then drawn into the pages like the others
            Map<Inserter.Insertion, Inserter.Insertion> without = new HashMap<>();
            pages = copied.stream().map(page -> new Inserter.Copied(page.place(), page.target(),
                    without.computeIfAbsent(page.insertion(), old -> old.flattened()),
                    page.index())).toList();
        }
        Map<Integer, Integer> kept = new LinkedHashMap<>();
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i) instanceof Integer source) {
                kept.put(source, i);
            }
        }
        Set<String> names = new HashSet<>();
        edited().forEach(page -> page.getFields().forEach(field -> names.add(field.name)));
        if (signing != null && signing.node() == null) {
            names.add(signing.name());
        }
        Inserter inserter = new Inserter(reader, pages, kept, out);
        inserter.copyPages(names, () -> StructureEdit.nextKey(reader));
        if (flatten) {
            edited().stream().filter(page -> page.inserted != null).forEach(page -> page.flatten = true);
        }
        return inserter;
    }

    /**
     * The objects to write: replaced objects (by number), new objects (numbered from {@code start},
     * in this order: new pages, what inserted pages use, fonts, images, layers, the appearances of filled fields, then for each changed page
     * its forms, content, links, annotations and new fields, then the information dictionary), and
     * the trailer's Info entry.
     */
    private Changes changes(int start) {
        Changes c = new Changes(start);
        // An object as this edit leaves it.
        Function<PdfObject, PdfObject> current = obj -> {
            if (obj instanceof PdfReference r) {
                if (r.getNumber() >= start) {
                    int i = r.getNumber() - start;
                    return i < c.added.size() ? c.added.get(i) : PdfNull.INSTANCE;
                }
                Replaced replaced = c.replaced.get(r.getNumber());
                if (replaced != null) {
                    return replaced.obj();
                }
            }
            return reader.resolve(obj);
        };
        for (EditPage page : edited()) {
            if (page.source() == null) {
                page.setRef(c.reserve());
            }
        }
        List<Inserter.Copied> copied = new ArrayList<>();
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i) instanceof EditPage page && page.inserted != null) {
                copied.add(new Inserter.Copied(i, page.ref(), page.inserted, page.insertedIndex));
            }
        }
        if (!copied.isEmpty() && edited().stream().anyMatch(p -> !p.redactions.isEmpty())) {
            throw new IllegalStateException("pages cannot be inserted and redacted in one edit: save, then redact");
        }
        if (flatten && edited().stream().anyMatch(p -> !p.redactions.isEmpty())) {
            throw new IllegalStateException(
                    "a document cannot be flattened and redacted in one edit: flatten, save, then redact");
        }
        if (flatten && signing != null) {
            throw new IllegalStateException(
                    "a document cannot be flattened and signed in one edit: flatten, save, then sign");
        }
        if (flatten) {
            for (EditPage page : edited()) {
                if (!page.getFields().isEmpty()) {
                    throw new IllegalStateException(
                            "fields added in this edit cannot be flattened in it: save, then flatten");
                }
            }
            List<PdfDictionary> all = reader.pageList();
            Map<PdfArray, Boolean> found = new IdentityHashMap<>(); // whether an array has widgets, however many share it
            for (int index = 0; index < order.size(); index++) {
                if (order.get(index) instanceof Integer source
                        && reader.resolve(all.get(source).get("Annots")) instanceof PdfArray annots) {
                    Boolean widgets = found.get(annots);
                    if (widgets == null) {
                        widgets = annots.items().stream().anyMatch(item -> reader.resolve(item) instanceof PdfDictionary d
                                && new PdfName("Widget").equals(d.get("Subtype")));
                        found.put(annots, widgets);
                    }
                    if (widgets) {
                        page(index).flatten = true;
                    }
                }
            }
        }
        StructureEdit.Output objects = new StructureEdit.Output() {
            @Override
            public PdfReference add(PdfObject obj) {
                return c.add(obj);
            }

            @Override
            public PdfReference reserve() {
                return c.reserve();
            }

            @Override
            public void set(PdfReference ref, PdfObject obj) {
                c.set(ref, obj);
            }

            @Override
            public void put(PdfReference ref, PdfObject obj) {
                c.put(ref, obj);
            }

            @Override
            public PdfObject current(PdfObject obj) {
                return current.apply(obj);
            }
        };
        for (EditPage page : edited()) {
            if (page.source() != null && refs.get(page.source()) == null) {
                page.setRef(c.reserve());
            }
        }
        Inserter inserter = copied.isEmpty() ? null : insert(copied, objects);
        List<EditPage> changed = new ArrayList<>();
        for (EditPage page : edited()) {
            if (page.source() == null || page.changed() || refs.get(page.source()) == null) {
                changed.add(page);
            }
        }
        Map<Font, PdfReference> fontRefs = new HashMap<>();
        Map<Image, PdfReference> imageRefs = new IdentityHashMap<>();
        for (Font font : fonts.keySet()) {
            if (!changed.isEmpty() || fills.values().stream().anyMatch(f -> f.font == font)) {
                fontRefs.put(font, Font.write(c::add, font, glyphs));
            }
        }
        if (!changed.isEmpty()) {
            for (Image image : imageOrder) {
                PdfStream xobject = image.getXObject();
                if (image.getSMask() != null) {
                    xobject = new PdfStream(xobject.getData(), new PdfDictionary(xobject.getDictionary().entries()));
                    xobject.getDictionary().put("SMask", c.add(image.getSMask()));
                }
                imageRefs.put(image, c.add(xobject));
            }
        }
        Map<Layer, PdfReference> layerRefs = Layers.writeGroups(c::add, layers);
        Function<Page, PdfReference> pageRef = page -> {
            position((EditPage) page); // an exception if it was deleted
            return ((EditPage) page).ref();
        };
        Action.Context context = new Action.Context(pageRef, layerRefs::get);
        PdfObject catalogRef = reader.getTrailer().get("Root");
        PdfDictionary catalog = reader.resolve(catalogRef) instanceof PdfDictionary cd ? cd : new PdfDictionary();
        PdfObject acroEntry = catalog.get("AcroForm");
        PdfDictionary acro = reader.resolve(acroEntry) instanceof PdfDictionary a ? a : null;
        Set<String> taken = new HashSet<>();
        if (acro != null && reader.resolve(acro.get("DR")) instanceof PdfDictionary dr
                && reader.resolve(dr.get("Font")) instanceof PdfDictionary fontDict) {
            taken.addAll(fontDict.keySet());
        }
        Forms.FieldFonts fieldFonts = new Forms.FieldFonts(c::add, fontRefs, taken);
        PdfDictionary insertedForm = inserter != null ? inserter.form() : null;
        if (insertedForm != null && insertedForm.get("DR") instanceof PdfDictionary dr) {
            fieldFonts.reserve(((PdfDictionary) dr.get("Font")).keySet());
        }
        ColorSpace.Written spaces = new ColorSpace.Written(c::add, false);
        Forms.applyFills(new ArrayList<>(fills.values()), c::add, (ref, original) -> {
            Replaced entry = c.replaced.get(ref.getNumber());
            if (entry == null) {
                entry = new Replaced(ref, new PdfDictionary(original.entries()));
                c.replaced.put(ref.getNumber(), entry);
            }
            return (PdfDictionary) entry.obj();
        }, fieldFonts);
        List<PdfReference> formFields = new ArrayList<>();
        TagCopier.Merged insertedTags = inserter != null ? inserter.tags() : null;
        StructureEdit structure = !tags.on ? null
                : new StructureEdit(tags, fileRoles, insertedTags != null ? insertedTags.nextKey() : StructureEdit.nextKey(reader));
        if (structure != null) {
            for (EditPage page : changed) {
                for (Page layer : List.of(page.getUnder(), page)) {
                    if (layer.nextMcid > 0) {
                        structure.takeKey(layer);
                    }
                }
            }
        }
        Structure.AnnotationKeys keys = structure != null ? structure.keys : new Structure.AnnotationKeys(0);
        Map<Integer, Redactor.Traces> redactors = new LinkedHashMap<>(); // of the redacted pages, by object number
        Set<Integer> removed = new HashSet<>(); // the annotations removed from them
        Copies copies = new Copies();
        FieldLooks looks = new FieldLooks(reader, c::add);
        Set<Integer> filled = new HashSet<>(); // the widgets with a new appearance
        fills.values().forEach(fill -> fill.node.widgets.stream().filter(w -> w.ref() != null)
                .forEach(w -> filled.add(w.ref().getNumber())));
        for (EditPage page : changed) {
            PdfDictionary d = new PdfDictionary((page.inserted == null ? page.dictionary()
                    : (PdfDictionary) current.apply(page.ref())).entries());
            if (page.source() != null && refs.get(page.source()) == null) {
                copies.count(page.dictionary());
                d.remove("StructParents"); // see PageArranger
            }
            List<PdfObject> annots = new ArrayList<>();
            if ((page.inserted == null ? reader.resolve(d.get("Annots")) : current.apply(d.get("Annots"))) instanceof PdfArray existing) {
                copies.count(existing, page.flatten ? (long) existing.size() * FLATTENED : 0);
                existing.forEach(annots::add);
            }
            List<Forms.Draw> draws = new ArrayList<>();
            if (page.flatten) {
                annots = Forms.flattenPage(current, annots, c::add, looks, page.inserted == null ? filled : null, draws);
            }
            if (!page.redactions.isEmpty()) {
                annots = redact(page, d, annots, c, current, copies, redactors, removed);
            }
            List<Page> layers = new ArrayList<>();
            List<String> prefixes = new ArrayList<>();
            if (page.getUnder().getContent().getData().length > 0) {
                layers.add(page.getUnder());
                prefixes.add("Under");
            }
            if (page.getContent().getData().length > 0) {
                layers.add(page);
                prefixes.add("Over");
            }
            if (!layers.isEmpty() || !draws.isEmpty()) {
                PdfDictionary resources = (page.inserted == null ? inherited(reader, d, "Resources")
                        : current.apply(d.get("Resources"))) instanceof PdfDictionary r ? r : new PdfDictionary();
                PdfDictionary xobjects = current.apply(resources.get("XObject")) instanceof PdfDictionary x
                        ? x : new PdfDictionary();
                copies.count(resources);
                copies.count(xobjects);
                resources = new PdfDictionary(resources.entries());
                xobjects = new PdfDictionary(xobjects.entries());
                Map<String, String> names = new HashMap<>();
                for (int i = 0; i < layers.size(); i++) {
                    Page layer = layers.get(i);
                    PdfDictionary own = new PdfDictionary();
                    if (!layer.fontMap().isEmpty()) {
                        PdfDictionary fontDict = new PdfDictionary();
                        layer.fontMap().forEach((resource, font) -> fontDict.put(resource, fontRefs.get(font)));
                        own.put("Font", fontDict);
                    }
                    if (!layer.getImages().isEmpty()) {
                        PdfDictionary imageDict = new PdfDictionary();
                        layer.getImages().forEach((resource, image) -> imageDict.put(resource, imageRefs.get(image)));
                        own.put("XObject", imageDict);
                    }
                    if (layer.hasExtGStates()) {
                        own.put("ExtGState", layer.extGStateResources(spaces));
                    }
                    if (layer.hasShadings()) {
                        own.put("Shading", layer.shadingResources(spaces));
                    }
                    if (layer.hasPatterns()) {
                        own.put("Pattern", layer.patternResources(spaces));
                    }
                    if (!layer.colorSpaces.isEmpty()) {
                        own.put("ColorSpace", spaces.resources(layer.colorSpaces));
                    }
                    if (!layer.getLayers().isEmpty()) {
                        own.put("Properties", Layers.propertiesResources(layer.getLayers(), layerRefs));
                    }
                    double[] box = page.getBox();
                    PdfDictionary formDict = new PdfDictionary()
                            .put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"))
                            .put("BBox", PdfArray.of(box[0], box[1], box[2], box[3])).put("Resources", own);
                    if (structure != null && structure.parentKeys.containsKey(layer)) {
                        formDict.put("StructParents", structure.parentKeys.get(layer));
                    }
                    PdfReference form = c.add(new PdfStream(layer.getContent().getData(), formDict));
                    if (structure != null) {
                        structure.streams.put(layer, form);
                    }
                    String prefix = prefixes.get(i);
                    int n = 1;
                    while (xobjects.containsKey(prefix + n)) {
                        n++;
                    }
                    names.put(prefix, prefix + n);
                    xobjects.put(prefix + n, form);
                }
                StringBuilder flattened = new StringBuilder();
                int number = 1;
                for (Forms.Draw draw : draws) {
                    while (xobjects.containsKey("Fl" + number)) {
                        number++;
                    }
                    xobjects.put("Fl" + number, draw.form());
                    flattened.append("q ");
                    for (double v : draw.cm()) {
                        flattened.append(PdfReal.format(v)).append(' ');
                    }
                    flattened.append("cm /Fl").append(number).append(" Do Q\n");
                }
                resources.put("XObject", xobjects);
                d.put("Resources", resources);
                String before = names.containsKey("Under") ? "q /" + names.get("Under") + " Do Q\nq\n" : "q\n";
                String after = "\nQ\n" + flattened
                        + (names.containsKey("Over") ? "q /" + names.get("Over") + " Do Q\n" : "");
                PdfObject contents = d.get("Contents");
                PdfObject resolved = current.apply(contents);
                List<PdfObject> items = new ArrayList<>();
                if (resolved instanceof PdfArray array) {
                    copies.count(array);
                    for (PdfObject item : array) {
                        items.add(item);
                    }
                } else if (resolved instanceof PdfStream) {
                    // Content streams are indirect objects (7.7.3.3); a direct one becomes one.
                    items.add(contents instanceof PdfReference ? contents : c.add(resolved));
                }
                PdfArray newContents = new PdfArray();
                newContents.add(c.add(new PdfStream(before.getBytes(StandardCharsets.ISO_8859_1))));
                items.forEach(newContents::add);
                newContents.add(c.add(new PdfStream(after.getBytes(StandardCharsets.ISO_8859_1))));
                d.put("Contents", newContents);
            }
            if (page.rotated()) {
                d.put("Rotate", page.getRotation());
            }
            page.putBoxes(d);
            PdfDictionary events = Action.events(page, context);
            if (events != null) {
                PdfDictionary merged = current.apply(d.get("AA")) instanceof PdfDictionary old
                        ? new PdfDictionary(old.entries()) : new PdfDictionary();
                events.entries().forEach(merged::put);
                d.put("AA", merged);
            }
            if (!page.getLinks().isEmpty() || !page.getAnnotations().isEmpty() || !page.getFields().isEmpty()
                    || page.flatten || page.signature || !page.redactions.isEmpty()) {
                for (Page.Link link : page.getLinks()) {
                    double[] r = link.rect();
                    PdfDictionary annot = new PdfDictionary()
                            .put("Type", new PdfName("Annot"))
                            .put("Subtype", new PdfName("Link"))
                            .put("Rect", PdfArray.of(r[0], r[1], r[2], r[3]))
                            .put("Border", PdfArray.of(0, 0, 0));
                    if (link.action() != null) {
                        annot.put("A", link.action().dictionary(context));
                    } else {
                        annot.put("Dest", Document.destination(pageRef.apply(link.target()), link.top()));
                    }
                    if (link.contents() != null) {
                        annot.put("Contents", PdfString.text(link.contents()));
                    }
                    if (link.layer() != null) {
                        annot.put("OC", layerRefs.get(link.layer()));
                    }
                    annots.add(keys.write(link.place(), annot, c::add));
                }
                annots.addAll(Annotation.write(c::add, page.getAnnotations(), layerRefs, fontRefs, keys));
                if (!page.getFields().isEmpty()) {
                    List<PdfReference> widgets = new ArrayList<>();
                    Forms.writeFields(objects, page.getFields(), page.ref(), fieldFonts, layerRefs, formFields,
                            widgets, keys);
                    annots.addAll(widgets);
                }
                if (page.signature) {
                    c.signatureWidget = c.reserve(); // written last, once the signature dictionary is
                    if (structure != null && page.signaturePlace != null) {
                        c.signatureKey = keys.next++;
                        keys.written.put(page.signaturePlace,
                                new Structure.AnnotationKeys.Written(c.signatureKey, c.signatureWidget));
                    }
                    formFields.add(c.signatureWidget);
                    annots.add(c.signatureWidget);
                }
                if (!annots.isEmpty()) {
                    d.put("Annots", new PdfArray(annots));
                    if (structure != null && !d.containsKey("Tabs")) {
                        d.put("Tabs", new PdfName("S"));
                    }
                } else {
                    d.remove("Annots");
                }
            }
            c.put(page.ref(), d);
        }

        if (!redactors.isEmpty()) {
            PdfDictionary treeRoot = StructureRedactor.redact(reader, redactors, removed, copies::count,
                    (ref, obj) -> c.replaced.put(ref.getNumber(), new Replaced(ref, obj)));
            if (treeRoot != null) {
                PdfDictionary root = new PdfDictionary(((PdfDictionary) current.apply(catalogRef)).entries());
                root.put("StructTreeRoot", treeRoot);
                c.replaced.put(((PdfReference) catalogRef).getNumber(), new Replaced((PdfReference) catalogRef, root));
            }
            for (int number : removed) { // whatever else refers to them, such as replies
                c.replaced.put(number, new Replaced(new PdfReference(number, 0), PdfNull.INSTANCE));
            }
        }

        // The form: gone when flattened, or with the new fields added.
        if (flatten && acroEntry != null) {
            PdfDictionary root = new PdfDictionary(((PdfDictionary) current.apply(catalogRef)).entries());
            root.remove("AcroForm");
            c.replaced.put(((PdfReference) catalogRef).getNumber(), new Replaced((PdfReference) catalogRef, root));
        } else if (!formFields.isEmpty() || !fieldFonts.used.isEmpty() || signing != null || insertedForm != null) {
            if (insertedForm != null) {
                List<PdfReference> first = new ArrayList<>();
                ((PdfArray) insertedForm.get("Fields")).forEach(ref -> first.add((PdfReference) ref));
                formFields.addAll(0, first);
            }
            PdfDictionary form = Forms.formDictionary(formFields, fieldFonts, acro, current);
            if (insertedForm != null) {
                inserter.joinForm(form);
            }
            if (signing != null) {
                // SignaturesExist and AppendOnly (12.7.2, Table 219).
                long flags = current.apply(form.get("SigFlags")) instanceof PdfInteger f ? f.getValue() : 0;
                form.put("SigFlags", new PdfInteger(flags | 3));
            }
            if (acroEntry instanceof PdfReference acroRef && acro != null) {
                c.replaced.put(acroRef.getNumber(), new Replaced(acroRef, form));
            } else {
                PdfDictionary root = new PdfDictionary(((PdfDictionary) current.apply(catalogRef)).entries());
                root.put("AcroForm", form);
                c.replaced.put(((PdfReference) catalogRef).getNumber(), new Replaced((PdfReference) catalogRef, root));
            }
        }

        if (arranged() || reader.hasLostPages() || sharePages(changed)) {
            List<PageArranger.Slot> slots = new ArrayList<>();
            for (Object slot : order) {
                slots.add(new PageArranger.Slot(slot instanceof Integer source ? source : null, reference(slot)));
            }
            new PageArranger(reader, slots, objects, copies::count).write();
            if (signing != null && signing.node() != null && current.apply(signing.node().ref) == PdfNull.INSTANCE) {
                throw new IllegalStateException("the signature field is on a page that was deleted");
            }
        }

        if (structure != null && !structure.isEmpty() || insertedTags != null) {
            TreeEdit tree = new TreeEdit(reader, tags.on ? fileRoles : StructureEdit.fileRoles(reader), objects);
            List<TreeEdit.Placed> top = new ArrayList<>();
            PdfArray nums = new PdfArray();
            int nextKey = 0;
            if (insertedTags != null) {
                top.addAll(inserter.writeTags(tree, nums));
                nextKey = insertedTags.nextKey();
            }
            if (structure != null) {
                Map<Page, PdfReference> pageRefs = new IdentityHashMap<>();
                Map<Page, Integer> indexes = new IdentityHashMap<>();
                for (EditPage page : edited()) {
                    for (Page layer : List.of(page.getUnder(), page)) {
                        pageRefs.put(layer, page.ref());
                        indexes.put(layer, page.getIndex());
                    }
                }
                top.addAll(structure.write(tree, objects, pageRefs, indexes, nums));
                nextKey = structure.keys.next;
            }
            if (insertedTags != null) { // in the order of the pages
                top.sort(Comparator.comparing(placed -> placed.page() == null ? order.size() : placed.page()));
            }
            Map<Integer, Integer> numbers = new HashMap<>();
            for (int i = 0; i < order.size(); i++) {
                PdfReference ref = reference(order.get(i));
                if (ref != null) {
                    numbers.putIfAbsent(ref.getNumber(), i);
                }
            }
            tree.place(top, numbers);
            tree.addParents(nums, nextKey);
            tree.write();
            if (insertedTags != null) {
                PdfDictionary root = (PdfDictionary) current.apply(catalogRef);
                PdfDictionary marks = insertedTags.marks(
                        current.apply(root.get("MarkInfo")) instanceof PdfDictionary old ? old : new PdfDictionary());
                if (marks != null) {
                    c.put((PdfReference) catalogRef, new PdfDictionary(root.entries()).put("MarkInfo", marks));
                }
            }
        }
        if (inserter != null) {
            inserter.writeOutline((PdfReference) catalogRef);
        }

        Set<Integer> gone = new HashSet<>();
        redactors.values().forEach(traces -> gone.addAll(traces.gone));
        if (!gone.isEmpty()) {
            new Originals(reader, gone, current, (number, obj) -> {
                if (number >= c.start) {
                    c.added.set(number - c.start, obj);
                } else {
                    Replaced old = c.replaced.get(number);
                    c.replaced.put(number, new Replaced(old != null ? old.ref() : new PdfReference(number, 0), obj));
                }
            }, c::add).drop();
        }

        Layers.Settings insertedLayers = inserter == null ? null : inserter.layers();
        if (!layers.isEmpty() || !layerChanges.isEmpty() || insertedLayers != null) {
            writeLayers(c, layerRefs, insertedLayers, (PdfReference) catalogRef, current);
        }
        if (!actions.isEmpty()) {
            writeActions(c, context, (PdfReference) catalogRef, objects);
        }
        if (validation.stream().anyMatch(items -> !items.isEmpty())) {
            writeDss(c, (PdfReference) catalogRef, current);
        }

        c.info = reader.getTrailer().get("Info");
        PdfDictionary fields = info.toDictionary();
        if (fields != null) {
            PdfDictionary merged = reader.resolve(c.info) instanceof PdfDictionary existing
                    ? new PdfDictionary(existing.entries()) : new PdfDictionary();
            fields.entries().forEach(merged::put);
            c.info = c.add(merged);
        }

        // The signature: its dictionary, then its field or widgets.
        if (signing != null) {
            List<String> lines;
            if (signing.signer() != null) {
                c.signature = c.add(Signatures.signatureDictionary(signing.signer(), signing.time(), signing.reason(),
                        signing.location(), signing.contactInfo(), signing.timestamp(), signing.certify(),
                        signing.lock(), catalogRef));
                if (signing.certify() != null) {
                    PdfReference ref = (PdfReference) catalogRef;
                    PdfDictionary changedCatalog = new PdfDictionary(((PdfDictionary) current.apply(ref)).entries());
                    PdfDictionary perms = current.apply(changedCatalog.get("Perms")) instanceof PdfDictionary had
                            ? new PdfDictionary(had.entries()) : new PdfDictionary();
                    changedCatalog.put("Perms", perms.put("DocMDP", c.signature));
                    c.replaced.put(ref.getNumber(), new Replaced(ref, changedCatalog));
                }
                lines = Signatures.appearanceLines(signing.signer(), signing.time(), signing.reason(),
                        signing.location());
            } else {
                c.signature = c.add(Signatures.timestampDictionary(signing.timestamp()));
                lines = List.of();
            }
            if (signing.node() == null) {
                double[] r = signing.rect();
                PdfDictionary widget = new PdfDictionary()
                        .put("Type", new PdfName("Annot"))
                        .put("Subtype", new PdfName("Widget"))
                        .put("FT", new PdfName("Sig"))
                        .put("T", PdfString.text(signing.name()))
                        .put("V", c.signature)
                        .put("F", 132)
                        .put("Rect", PdfArray.of(r[0], r[1], r[2], r[3]))
                        .put("P", signing.page().ref())
                        .put("AP", new PdfDictionary().put("N", signatureLook(c, lines, r[2] - r[0], r[3] - r[1])));
                if (signing.lock() != null) { // an indirect object (Table 232)
                    widget.put("Lock", c.add(signing.lock().dictionary("SigFieldLock")));
                }
                if (c.signatureKey != null) {
                    widget.put("StructParent", c.signatureKey);
                }
                c.set(c.signatureWidget, widget);
            } else {
                Forms.Node node = signing.node();
                PdfDictionary field = new PdfDictionary(((PdfDictionary) current.apply(node.ref)).entries());
                field.put("V", c.signature);
                c.replaced.put(node.ref.getNumber(), new Replaced(node.ref, field));
                for (Forms.Widget widget : node.widgets) {
                    double[] rect = Forms.rectOf(reader, widget.dictionary());
                    if (widget.ref() == null || rect == null) {
                        continue;
                    }
                    PdfDictionary target = widget.ref().getNumber() == node.ref.getNumber() ? field
                            : new PdfDictionary(((PdfDictionary) current.apply(widget.ref())).entries());
                    target.put("AP", new PdfDictionary().put("N",
                            signatureLook(c, lines, rect[2] - rect[0], rect[3] - rect[1])));
                    c.replaced.put(widget.ref().getNumber(), new Replaced(widget.ref(), target));
                }
            }
        }
        return c;
    }

    /** A signature widget's appearance: empty when it has no size. */
    private static PdfReference signatureLook(Changes c, List<String> lines, double width, double height) {
        if (width <= 0 || height <= 0) {
            return c.add(Forms.form(new byte[0], 0, 0, null, null));
        }
        PdfReference font = c.add(StandardFont.of("Helvetica").toDictionary());
        return c.add(Forms.form(Signatures.appearance(lines, width, height), width, height,
                new PdfDictionary().put("Font", new PdfDictionary().put("Helv", font)), null));
    }

    /**
     * The number of the first new object: above every object of the file and every number its
     * objects refer to, so that a reference to an object that does not exist (which means null,
     * 7.3.10) cannot come to mean a new one. An update must also stay above the file's Size; a
     * whole file is numbered anew, so a hostile Size does not matter to it.
     */
    private long firstNewNumber(boolean incremental) {
        if (highestReference < 0) {
            int highest = highestReference(reader);
            reader.getCatalog(); // that read all objects, and if one made the reader repair the file it may be gone
            highestReference = highest;
        }
        List<Integer> numbers = reader.getObjectNumbers();
        long start = Math.max(numbers.isEmpty() ? 1 : numbers.get(numbers.size() - 1) + 1L, highestReference + 1L);
        if (incremental && reader.getTrailer().get("Size") instanceof PdfInteger size) {
            start = Math.max(start, size.getValue());
        }
        return start;
    }

    private static PdfSyntaxException noRoom() {
        return new PdfSyntaxException("the file's object numbers leave no room for new objects");
    }

    /**
     * The highest object number that the objects in use refer to, whether or not that object
     * exists (0 if none).
     */
    private static int highestReference(PdfReader reader) {
        int highest = 0;
        Set<Integer> seen = new HashSet<>();
        Deque<PdfObject> stack = new ArrayDeque<>();
        stack.push(reader.getTrailer());
        while (!stack.isEmpty()) {
            PdfObject obj = stack.pop();
            if (obj instanceof PdfReference ref) {
                if (ref.getNumber() >= 1 && seen.add(ref.getNumber())) {
                    highest = Math.max(highest, ref.getNumber());
                    stack.push(reader.get(ref));
                }
            } else if (obj instanceof PdfDictionary d) {
                d.entries().values().forEach(stack::push);
            } else if (obj instanceof PdfArray a) {
                a.forEach(stack::push);
            } else if (obj instanceof PdfStream s) {
                s.getDictionary().entries().values().forEach(stack::push);
            }
        }
        return highest;
    }

    // -- writing --------------------------------------------------------------

    /** The edited document, written anew with only the objects it still uses. */
    public byte[] toBytes() {
        return toBytes(false);
    }

    /**
     * The edited document. With {@code incremental}, the original file is kept byte for byte and
     * the changes are appended to it as an update (7.5.6), which keeps earlier versions and
     * signatures intact; otherwise the document is written anew, with only the objects it still
     * uses.
     */
    public byte[] toBytes(boolean incremental) {
        if (order.isEmpty() && !refs.isEmpty()) {
            throw new IllegalStateException("a document needs at least one page");
        }
        List<EditPage> edited = edited();
        checkPermissions();
        if (incremental) {
            checkCertification();
        }
        if (incremental && edited.stream().anyMatch(p -> !p.redactions.isEmpty())) {
            throw new IllegalStateException(
                    "redaction needs the document saved whole: an incremental save keeps what was removed");
        }
        for (EditPage page : edited) {
            if (!page.scopes.isEmpty() || !page.getUnder().scopes.isEmpty()) {
                throw new IllegalStateException(
                        "a scope (opacity, transform, clip or layer) is still open on a page; close it first");
            }
        }
        tags.checkOpen(edited);
        tags.checkOpen(edited.stream().map(EditPage::getUnder).toList());
        long start = firstNewNumber(incremental);
        refs = reader.getPageReferences(); // if that repaired the file, a page may have lost its object
        if (start >= Integer.MAX_VALUE) {
            throw noRoom();
        }
        Changes c = changes((int) start);
        // With room for an update's cross-reference stream.
        if (start + c.added.size() >= Integer.MAX_VALUE) {
            throw noRoom();
        }
        Map<Integer, Integer> offsets = new HashMap<>();
        byte[] out = incremental ? incremental(c, offsets) : whole(c, offsets);
        if (c.signature != null) {
            if (signing.signer() != null) {
                Signatures.finish(out, offsets.get(c.signature.getNumber()), signing.signer(), signing.timestamp());
            } else {
                Signatures.finishTimestamp(out, offsets.get(c.signature.getNumber()), signing.timestamp());
            }
        }
        return out;
    }

    public void save(Path path, boolean incremental) throws IOException {
        Files.write(path, toBytes(incremental));
    }

    /**
     * Throws PdfPermissionException if a signature locks a field that was filled in (12.8.2.4), or the
     * document is certified and its signature does not allow the changes (12.8.2.2): an update would
     * make it invalid.
     */
    private void checkCertification() {
        List<String> filled = new ArrayList<>(fills.keySet());
        if (signing != null && signing.node() != null) {
            filled.add(signing.name());
        }
        if (!filled.isEmpty()) {
            for (FieldLock lock : Signatures.locks(reader)) {
                for (String name : filled) {
                    if (lock.covers(name)) {
                        throw new PdfPermissionException("a signature of the document locks the field '" + name
                                + "'; saved whole, the document loses its signatures");
                    }
                }
            }
        }
        Signatures.Certified certified = Signatures.certification(reader);
        if (certified == null) {
            return;
        }
        Certification allowed = certified.allowed();
        String refused = null;
        if (flatten || info.toDictionary() != null || !layers.isEmpty() || !layerChanges.isEmpty() || !actions.isEmpty()
                || edited().stream().anyMatch(p -> p.rotated() || !p.boxes.isEmpty()
                        || p.getContent().getData().length > 0 || p.getUnder().getContent().getData().length > 0
                        || p.getOnOpen() != null || p.getOnClose() != null)) {
            refused = "change its content";
        } else if (arranged()) {
            refused = "move, delete or add pages";
        } else if (edited().stream().anyMatch(p -> !p.getFields().isEmpty())) {
            refused = "add form fields";
        } else if (allowed != Certification.ANNOTATIONS && edited().stream()
                .anyMatch(p -> !p.getLinks().isEmpty() || !p.getAnnotations().isEmpty())) {
            refused = "add annotations";
        } else if (allowed == Certification.NO_CHANGES && !fills.isEmpty()) {
            refused = "fill in its form";
        } else if (allowed == Certification.NO_CHANGES && signing != null && signing.signer() != null) {
            refused = "sign it";
        }
        if (refused != null) {
            throw new PdfPermissionException("the document's certification signature does not allow you to " + refused
                    + "; saved whole, the document loses its signatures");
        }
    }

    /**
     * Throws PdfPermissionException if the changes need a permission the document does not give
     * (it gives every one to its owner and when not encrypted).
     */
    private void checkPermissions() {
        int allowed = reader.getPermissions();
        boolean modify = flatten || info.toDictionary() != null || !layers.isEmpty() || !layerChanges.isEmpty() || !actions.isEmpty()
                || edited().stream().anyMatch(p -> !p.redactions.isEmpty());
        boolean annotate = false;
        boolean newFields = false;
        for (EditPage page : edited()) {
            modify |= page.rotated() || !page.boxes.isEmpty() || page.getContent().getData().length > 0
                    || page.getUnder().getContent().getData().length > 0 || page.getOnOpen() != null || page.getOnClose() != null;
            annotate |= !page.getLinks().isEmpty() || !page.getAnnotations().isEmpty();
            newFields |= !page.getFields().isEmpty();
        }
        String refused = null;
        if (modify && (allowed & Permission.MODIFY) == 0) {
            refused = "change its content";
        } else if (arranged() && (allowed & (Permission.MODIFY | Permission.ASSEMBLE)) == 0) {
            refused = "move, delete or add pages";
        } else if (annotate && (allowed & Permission.ANNOTATE) == 0) {
            refused = "add annotations";
        } else if (newFields && (allowed & (Permission.MODIFY | Permission.ANNOTATE))
                != (Permission.MODIFY | Permission.ANNOTATE)) {
            refused = "add form fields";
        } else if (!fills.isEmpty() && (allowed & (Permission.ANNOTATE | Permission.FILL_FORMS)) == 0) {
            refused = "fill in its form";
        } else if (signing != null && signing.node() == null && (allowed & (Permission.MODIFY | Permission.ANNOTATE))
                != (Permission.MODIFY | Permission.ANNOTATE)) {
            refused = "add a signature field";
        } else if (signing != null && signing.node() != null
                && (allowed & (Permission.ANNOTATE | Permission.FILL_FORMS)) == 0) {
            refused = "sign it";
        } else if (validation.stream().anyMatch(items -> !items.isEmpty())
                && (allowed & (Permission.ANNOTATE | Permission.FILL_FORMS)) == 0) {
            refused = "add validation data";
        }
        if (refused != null) {
            throw new PdfPermissionException("the document's permissions do not allow you to " + refused
                    + "; open it with the owner password");
        }
    }

    /**
     * An object as it is written: encrypted with the document's keys, if it is encrypted, except
     * for the encryption dictionary itself (7.6.1).
     */
    private PdfObject seal(int number, int generation, PdfObject obj) {
        if (number == reader.encryptNumber() && number != 0) {
            return obj;
        }
        return encrypt(number, generation, obj);
    }

    /** An object encrypted as object {@code number}, if the document is encrypted. */
    private PdfObject encrypt(int number, int generation, PdfObject obj) {
        SecurityHandler security = reader.security();
        return security == null ? obj : security.encryptObject(obj, number, generation);
    }

    private PdfDictionary trailer(int size, PdfObject infoRef) {
        return trailer(size, infoRef, Function.identity());
    }

    private PdfDictionary trailer(int size, PdfObject infoRef, Function<PdfObject, PdfObject> renumber) {
        PdfDictionary trailer = new PdfDictionary().put("Size", size)
                .put("Root", renumber.apply(reader.getTrailer().get("Root")));
        if (infoRef != null) {
            trailer.put("Info", renumber.apply(infoRef));
        }
        PdfObject encrypt = reader.getTrailer().get("Encrypt");
        if (encrypt != null) {
            trailer.put("Encrypt", renumber.apply(encrypt));
        }
        PdfObject fileId = reader.getTrailer().get("ID");
        if (fileId != null) {
            trailer.put("ID", fileId);
        }
        return trailer;
    }

    private record Kept(boolean encryption, PdfObject obj) {
    }

    /**
     * The document written anew, with only the objects it still uses. They are numbered 1, 2, 3...
     * in the order of their numbers in the edit, so the cross-reference table has no gaps however
     * sparse the file's numbers were. {@code offsets} is filled by those numbers in the edit.
     */
    private byte[] whole(Changes c, Map<Integer, Integer> offsets) {
        TreeMap<Integer, Kept> objects = new TreeMap<>();
        Deque<PdfObject> stack = new ArrayDeque<>();
        stack.push(reader.getTrailer().get("Root"));
        if (c.info != null) {
            stack.push(c.info);
        }
        if (reader.getTrailer().get("Encrypt") instanceof PdfReference encrypt) {
            stack.push(encrypt);
        }
        while (!stack.isEmpty()) {
            PdfObject obj = stack.pop();
            if (obj instanceof PdfReference ref) {
                int number = ref.getNumber();
                if (objects.containsKey(number)) {
                    continue;
                }
                PdfObject target;
                if (number >= c.start) {
                    if (number - c.start >= c.added.size()) {
                        continue; // no such object: the reference means null
                    }
                    target = c.added.get(number - c.start);
                } else if (c.replaced.containsKey(number)) {
                    target = c.replaced.get(number).obj();
                } else {
                    target = reader.get(ref);
                }
                if (target == PdfNull.INSTANCE) {
                    continue; // a reference to nothing means null (7.3.10)
                }
                boolean encryption = number == reader.encryptNumber() && number != 0 && number < c.start;
                objects.put(number, new Kept(encryption, target));
                stack.push(target);
            } else if (obj instanceof PdfDictionary d) {
                d.entries().values().forEach(stack::push);
            } else if (obj instanceof PdfArray a) {
                a.forEach(stack::push);
            } else if (obj instanceof PdfStream s) {
                s.getDictionary().entries().values().forEach(stack::push);
            }
        }

        Map<Integer, Integer> numbers = new HashMap<>();
        for (int old : objects.keySet()) {
            numbers.put(old, numbers.size() + 1);
        }
        Function<PdfObject, PdfObject> renumber = new Function<>() {
            @Override
            public PdfObject apply(PdfObject obj) {
                if (obj instanceof PdfReference ref) {
                    Integer number = numbers.get(ref.getNumber());
                    return number != null ? new PdfReference(number, 0) : PdfNull.INSTANCE;
                }
                if (obj instanceof PdfDictionary d) {
                    PdfDictionary copy = new PdfDictionary();
                    d.entries().forEach((key, value) -> copy.put(key, apply(value)));
                    return copy;
                }
                if (obj instanceof PdfArray a) {
                    PdfArray copy = new PdfArray();
                    a.forEach(item -> copy.add(apply(item)));
                    return copy;
                }
                if (obj instanceof PdfStream s) {
                    return new PdfStream(s.getData(), (PdfDictionary) apply(s.getDictionary()));
                }
                return obj;
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // A damaged header is not worth keeping; the catalog's version still counts.
        String version = reader.getHeaderVersion().matches("[0-9]\\.[0-9]") ? reader.getHeaderVersion() : "1.7";
        PdfObject.writeAscii(out, "%PDF-" + version + "\n");
        out.writeBytes(new byte[] {'%', (byte) 0xE2, (byte) 0xE3, (byte) 0xCF, (byte) 0xD3, '\n'});
        int size = objects.size() + 1;
        int[] positions = new int[size];
        for (Map.Entry<Integer, Kept> entry : objects.entrySet()) {
            int number = numbers.get(entry.getKey());
            PdfObject obj = renumber.apply(entry.getValue().obj());
            positions[number] = out.size();
            offsets.put(entry.getKey(), out.size());
            writeObject(out, number, 0, entry.getValue().encryption() ? obj : encrypt(number, 0, obj));
        }
        int xref = out.size();
        PdfObject.writeAscii(out, "xref\n0 " + size + "\n0000000000 65535 f\r\n");
        for (int number = 1; number < size; number++) {
            PdfObject.writeAscii(out, String.format(Locale.ROOT, "%010d 00000 n\r\n", positions[number]));
        }
        PdfObject.writeAscii(out, "trailer\n");
        trailer(size, c.info, renumber).writeTo(out);
        PdfObject.writeAscii(out, "\nstartxref\n" + xref + "\n%%EOF\n");
        return out.toByteArray();
    }

    private record XrefEntry(int number, int generation, int offset) {
    }

    private byte[] incremental(Changes c, Map<Integer, Integer> offsets) {
        if (reader.startxref == null) {
            throw new PdfSyntaxException("the file's cross-reference information is damaged, so it cannot be "
                    + "updated in place; save it whole instead");
        }
        byte[] original = reader.rawData();
        ByteArrayOutputStream out = new ByteArrayOutputStream(original.length + 4096);
        out.writeBytes(original);
        if (original.length == 0 || original[original.length - 1] != '\n') {
            out.write('\n');
        }
        List<XrefEntry> entries = new ArrayList<>();
        for (Replaced r : c.replaced.values()) {
            entries.add(new XrefEntry(r.ref().getNumber(), r.ref().getGeneration(), out.size()));
            writeObject(out, r.ref().getNumber(), r.ref().getGeneration(),
                    seal(r.ref().getNumber(), r.ref().getGeneration(), r.obj()));
        }
        for (int i = 0; i < c.added.size(); i++) {
            entries.add(new XrefEntry(c.start + i, 0, out.size()));
            writeObject(out, c.start + i, 0, seal(c.start + i, 0, c.added.get(i)));
        }
        // Below Integer.MAX_VALUE: toBytes checked that the update has room.
        int oldSize = reader.getTrailer().get("Size") instanceof PdfInteger s ? (int) s.getValue() : 0;
        int size = Math.max(c.start + c.added.size(), oldSize);
        int xref = out.size();
        if (reader.xrefIsStream) {
            // The update is a cross-reference stream too, which lists itself (7.5.8).
            int number = size;
            size++;
            entries.add(new XrefEntry(number, 0, xref));
            PdfDictionary trailer = trailer(size, c.info).put("Prev", reader.startxref);
            int width = Math.max(1, (32 - Integer.numberOfLeadingZeros(xref) + 7) / 8);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            for (XrefEntry e : entries) {
                data.write(1);
                for (int shift = 8 * (width - 1); shift >= 0; shift -= 8) {
                    data.write(e.offset() >>> shift);
                }
                data.write(e.generation() >>> 8);
                data.write(e.generation());
            }
            PdfDictionary dict = new PdfDictionary().put("Type", new PdfName("XRef"));
            trailer.entries().forEach(dict::put);
            PdfArray index = new PdfArray();
            for (int[] run : runs(entries)) {
                index.add(new PdfInteger(run[0]));
                index.add(new PdfInteger(run[1]));
            }
            dict.put("Index", index).put("W", PdfArray.of(1, width, 2));
            writeObject(out, number, 0, new PdfStream(data.toByteArray(), dict));
        } else {
            // Object 0 heads the list of free entries (7.5.4); listing it first also keeps readers
            // from guessing that the numbering is shifted.
            PdfObject.writeAscii(out, "xref\n0 1\n0000000000 65535 f\r\n");
            int position = 0;
            for (int[] run : runs(entries)) {
                PdfObject.writeAscii(out, run[0] + " " + run[1] + "\n");
                for (XrefEntry e : entries.subList(position, position + run[1])) {
                    PdfObject.writeAscii(out, String.format(Locale.ROOT, "%010d %05d n\r\n", e.offset(),
                            e.generation()));
                }
                position += run[1];
            }
            PdfObject.writeAscii(out, "trailer\n");
            trailer(size, c.info).put("Prev", reader.startxref).writeTo(out);
        }
        PdfObject.writeAscii(out, "\nstartxref\n" + xref + "\n%%EOF\n");
        for (XrefEntry e : entries) {
            offsets.put(e.number(), e.offset());
        }
        return out.toByteArray();
    }

    /** Runs of consecutive object numbers, as {first, count}, for xref subsections. */
    private static List<int[]> runs(List<XrefEntry> entries) {
        List<int[]> runs = new ArrayList<>();
        for (XrefEntry e : entries) {
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[0] + runs.get(runs.size() - 1)[1] == e.number()) {
                runs.get(runs.size() - 1)[1]++;
            } else {
                runs.add(new int[] {e.number(), 1});
            }
        }
        return runs;
    }

    private static void writeObject(ByteArrayOutputStream out, int number, int generation, PdfObject obj) {
        PdfObject.writeAscii(out, number + " " + generation + " obj\n");
        if (obj instanceof PdfStream stream) {
            // A copy: writing fills in Length, and the reader's object stays as it was.
            new PdfStream(stream.getData(), new PdfDictionary(stream.getDictionary().entries())).writeIndirect(out);
        } else {
            obj.writeTo(out);
        }
        PdfObject.writeAscii(out, "\nendobj\n");
    }
}
