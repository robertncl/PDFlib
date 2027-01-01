package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A new PDF document built from pages; {@link #save(Path)} or {@link #toBytes()} writes it.
 *
 * <pre>{@code
 * Document doc = new Document();
 * doc.getInfo().setTitle("Hello");
 * Page page = doc.addPage(PageSize.A4);
 * page.drawText("Hello, world", 72, 770, "Helvetica-Bold", 24);
 * doc.save(Path.of("hello.pdf"));
 * }</pre>
 */
public final class Document implements PageOwner {

    private Object[] encryption; // user password, owner password, permissions
    private final List<SecurityHandler.Group> recipients = new ArrayList<>();

    private final String version;
    private boolean compress;
    private boolean objectStreams;
    private final DocumentInfo info = new DocumentInfo();
    private final List<Page> pages = new ArrayList<>();
    private final Map<Font, String> fonts = new LinkedHashMap<>(); // font -> resource name, in order of first use
    private final Map<TrueTypeFont, Map<Integer, String>> glyphs = new HashMap<>(); // what each TrueType font draws
    private final Map<Image, String> images = new java.util.IdentityHashMap<>(); // image -> resource name
    private final List<Image> imageOrder = new ArrayList<>();
    private final List<Bookmark> bookmarks = new ArrayList<>();
    private final java.util.Set<String> fieldNames = new java.util.HashSet<>();
    private String language;
    private final Structure.Tags tags = new Structure.Tags();
    private String pdfa;
    private boolean pdfua;
    private final java.util.TreeMap<Integer, Navigation.Label> labels = new java.util.TreeMap<>(); // by first page
    private final List<Navigation.NewFile> files = new ArrayList<>();
    private String pageLayout;
    private String pageMode;
    private ViewerPreferences viewerPreferences;
    private final List<Layer> layers = new ArrayList<>();
    private final Action.Acting actions = new Action.Acting();
    private final List<List<Layer>> radioGroups = new ArrayList<>();

    public Document() {
        this("1.7");
    }

    public Document(String version) {
        new PdfWriter(version); // validates the version
        this.version = version;
    }

    public DocumentInfo getInfo() {
        return info;
    }

    public List<Page> getPages() {
        return Collections.unmodifiableList(pages);
    }

    /** The top-level bookmarks, in order. */
    public List<Bookmark> getBookmarks() {
        return Collections.unmodifiableList(bookmarks);
    }

    public Bookmark addBookmark(String title, Page page) {
        return addBookmark(title, page, null, true);
    }

    /**
     * Adds a top-level bookmark that opens {@code page} of this document (with {@code top}, at
     * that height; with null, the whole page). Add entries under it with {@link Bookmark#add}.
     *
     * @param open whether the entries under it show at first
     */
    public Bookmark addBookmark(String title, Page page, Double top, boolean open) {
        Bookmark bookmark = new Bookmark(this, title, page, top, open);
        bookmarks.add(bookmark);
        return bookmark;
    }

    public Bookmark addBookmark(String title, Action action) {
        return addBookmark(title, action, true);
    }

    /** Adds a top-level bookmark that does {@code action}; {@code open} is as above. */
    public Bookmark addBookmark(String title, Action action, boolean open) {
        Bookmark bookmark = new Bookmark(this, title, action, open);
        bookmarks.add(bookmark);
        return bookmark;
    }

    /** What happens when a viewer opens the document, or null. */
    public Action getOpenAction() {
        return actions.open;
    }

    /** Sets what happens when a viewer opens the document, such as going to one of its pages; null for nothing. */
    public void setOpenAction(Action action) {
        actions.open = Action.check(action, this);
    }

    /**
     * Adds a script that viewers which run scripts run when they open the document (12.6.4.16), before the open
     * action: for functions that the scripts of links and pages use. They run in the order of their names.
     */
    public void addScript(String name, String code) {
        actions.addScript(name, code);
    }

    /** The open action, and those of the bookmarks. */
    private List<Action> ownActions() {
        List<Action> out = new ArrayList<>();
        if (actions.open != null) {
            out.add(actions.open);
        }
        java.util.ArrayDeque<Bookmark> stack = new java.util.ArrayDeque<>(bookmarks);
        while (!stack.isEmpty()) {
            Bookmark bookmark = stack.pop();
            if (bookmark.getAction() != null) {
                out.add(bookmark.getAction());
            }
            bookmark.getChildren().forEach(stack::push);
        }
        return out;
    }

    @Override
    public void checkPage(Page page) {
        if (page == null || page.owner() != this) {
            throw new IllegalArgumentException("the page belongs to another document");
        }
    }

    static Double checkTop(Double top) {
        if (top != null && !Double.isFinite(top)) {
            throw new IllegalArgumentException("top must be a finite number");
        }
        return top;
    }

    /** An explicit destination (12.3.2.2): the top of the view at {@code top}, or the whole page. */
    static PdfArray destination(PdfReference page, Double top) {
        if (top == null) {
            return PdfArray.of(page, new PdfName("Fit"));
        }
        return PdfArray.of(page, new PdfName("XYZ"), null, top, null);
    }

    public Page addPage() {
        return addPage(PageSize.A4);
    }

    public Page addPage(PageSize size) {
        return addPage(size.width(), size.height());
    }

    public Page addPage(double width, double height) {
        Page page = new Page(this, width, height);
        pages.add(page);
        return page;
    }

    /** Draws a table on new pages, from {@code top}, 36 points above the bottom; see {@link #addTable(Table, double, double, double, double, Page, Double)}. */
    public TableResult addTable(Table table, double x, double top, double width) {
        return addTable(table, x, top, width, 36, null, null);
    }

    /**
     * Draws {@code table} from {@code top} on {@code page} (a new page if null), and goes on on new
     * pages of the same size, starting at {@code nextTop} ({@code top} if null), until every row is
     * drawn; header rows repeat on each page. Returns the last page and the y of the table's bottom
     * edge on it. Rows are split between pages only when they do not fit on a page by themselves; see
     * {@link #addTable(Table, double, double, double, double, Page, Double, boolean)}.
     *
     * @throws IllegalArgumentException if the header rows and one line of a row do not fit on a page
     */
    public TableResult addTable(Table table, double x, double top, double width, double bottom, Page page,
            Double nextTop) {
        return addTable(table, x, top, width, bottom, page, nextTop, false);
    }

    /**
     * Draws {@code table} like {@link #addTable(Table, double, double, double, double, Page, Double)}.
     * A row that does not fit on a page goes to the next one whole, unless it would not fit on a new
     * page either: then it is split at once, between lines of its cells' text, over as many pages as
     * it needs.
     * With {@code splitRows}, every row that reaches the end of a page is split there.
     * Rows that a cell joins ({@link Cell#rowspan}) count as one row here, but are split between them
     * where that is possible.
     *
     * @throws IllegalArgumentException if the header rows and one line of a row do not fit on a page
     */
    public TableResult addTable(Table table, double x, double top, double width, double bottom, Page page,
            Double nextTop, boolean splitRows) {
        if (page == null) {
            page = addPage();
        }
        checkPage(page);
        return addTable(table, x, top, width, bottom, page, nextTop, splitRows, null);
    }

    /** As the public one, on the pages that {@code nextPage} gives (new ones if null). */
    TableResult addTable(Table table, double x, double top, double width, double bottom, Page page, Double nextTop,
            boolean splitRows, java.util.function.Supplier<Page> nextPage) {
        double rest = nextTop != null ? nextTop : top;
        TableResult result = table.draw(page, x, top, width, bottom, 0, List.of(), splitRows, rest);
        while (result.nextRow() < table.getBodyRows()) {
            TableResult before = result;
            page = nextPage != null ? nextPage.get() : addPage(page.getWidth(), page.getHeight());
            result = table.draw(page, x, rest, width, bottom, before.nextRow(), before.done(), splitRows, rest);
            if (result.nextRow() == before.nextRow() && result.done().equals(before.done())) {
                throw new IllegalArgumentException("row " + before.nextRow()
                        + " of the table, with the header rows, does not fit on a page, not even one line of it");
            }
        }
        return result;
    }

    @Override
    public void claimFieldName(String name) {
        if (!fieldNames.add(name)) {
            throw new IllegalArgumentException("the document already has a field named '" + name + "'");
        }
    }

    @Override
    public String fontResource(Font font, String text, List<TextLine> lines) {
        return Font.use(fonts, glyphs, font, text, lines);
    }

    /**
     * Lays out an HTML document, with its CSS, on new A4 pages with 54-point margins. Returns
     * the last page. See {@link #addHtml(String, HtmlOptions)}.
     */
    public Page addHtml(String html) {
        return addHtml(html, null);
    }

    /**
     * Lays out an HTML document, with its CSS, on new pages, and returns the last page. The
     * README lists the HTML and CSS it understands: blocks with collapsing margins, inline text
     * in several fonts, lists, tables, images, links, bookmarks for headings and page breaks.
     * Standard fonts show only the Windows-1252 characters; others show as {@code ?}, so add
     * TrueType fonts with {@link HtmlOptions#addFont} for other scripts.
     *
     * @throws IllegalArgumentException for bad options, or a table whose header rows and one line of a row
     *     do not fit on a page
     */
    public Page addHtml(String html, HtmlOptions options) {
        return Html.render(this, html, options);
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

    /** The natural language of the text, such as "en-US", or null. */
    public String getLanguage() {
        return language;
    }

    /** Sets the natural language of the text, such as "en-US" (BCP 47; the catalog's Lang, 14.9.2). */
    public void setLanguage(String language) {
        this.language = language;
    }

    /**
     * Makes a layer (an optional content group, 8.11): content drawn in it with
     * {@link Page#layer(Layer)} shows or hides with it. {@code visible} is whether it shows when
     * the document opens; {@code printable}, if not null, whether it prints, whatever is shown (not
     * allowed in PDF/A); {@code locked} stops the user from showing or hiding it; {@code parent},
     * if not null, nests it under another layer in the viewer's list.
     */
    public Layer addLayer(String name, boolean visible, Boolean printable, boolean locked, Layer parent) {
        Layer layer = new Layer(this, name, visible, printable, locked, parent);
        layers.add(layer);
        return layer;
    }

    /** Makes a layer that is shown when the document opens, or hidden; see {@link #addLayer(String, boolean, Boolean, boolean, Layer)}. */
    public Layer addLayer(String name, boolean visible) {
        return addLayer(name, visible, null, false, null);
    }

    /** Makes a layer that is shown when the document opens. */
    public Layer addLayer(String name) {
        return addLayer(name, true);
    }

    /**
     * Makes showing one of {@code layers} hide the others (RBGroups, 8.11.4.3): at most one of them
     * may be visible to start with.
     */
    public void addLayerRadioGroup(List<Layer> layers) {
        radioGroups.add(Layers.checkRadioGroup(layers, this));
    }

    /**
     * Labels the pages from {@code page} (a zero-based index) up to the next label's page (12.4.2):
     * {@code prefix}, then a number from {@code start} in {@code style}, or the prefix alone if
     * {@code style} is null. Pages before the first label are numbered 1, 2, 3.
     */
    public void addPageLabel(int page, PageLabelStyle style, String prefix, int start) {
        labels.put(page, new Navigation.Label(page, style, prefix, start));
    }

    /** Labels the pages from {@code page} 1, 2, 3... in {@code style}. */
    public void addPageLabel(int page, PageLabelStyle style) {
        addPageLabel(page, style, "", 1);
    }

    /**
     * Embeds a file in the document (7.11.4), listed by {@code name} in the viewer's attachments.
     * {@code relationship} ("Source", "Data", "Alternative", "Supplement" or "Unspecified", or
     * null) says how it relates to the document, as PDF/A-3 needs (it is "Unspecified" there by
     * default); {@code modified}, if not null, is recorded as its modification date.
     */
    public void attachFile(String name, byte[] data, String mimeType, String description, String relationship,
            java.time.OffsetDateTime modified) {
        if (files.stream().anyMatch(f -> f.name().equals(name))) {
            throw new IllegalArgumentException("the document already has an attachment named '" + name + "'");
        }
        files.add(new Navigation.NewFile(name, data, mimeType, description, relationship, modified));
    }

    /** Embeds a file in the document; see {@link #attachFile(String, byte[], String, String, String, java.time.OffsetDateTime)}. */
    public void attachFile(String name, byte[] data, String mimeType) {
        attachFile(name, data, mimeType, null, null, null);
    }

    /** How a viewer lays out the pages (PageLayout, 7.7.2), or null. */
    public String getPageLayout() {
        return pageLayout;
    }

    /**
     * Sets how a viewer lays out the pages: "SinglePage", "OneColumn", "TwoColumnLeft",
     * "TwoColumnRight", "TwoPageLeft" or "TwoPageRight", or null.
     */
    public void setPageLayout(String pageLayout) {
        this.pageLayout = ViewerPreferences.check("pageLayout", pageLayout, Navigation.PAGE_LAYOUTS);
    }

    /** What a viewer shows when it opens the document (PageMode), or null. */
    public String getPageMode() {
        return pageMode;
    }

    /**
     * Sets what a viewer shows when it opens the document: "UseNone", "UseOutlines", "UseThumbs",
     * "FullScreen", "UseOC" or "UseAttachments"; null (the default) shows the bookmarks if there are any.
     */
    public void setPageMode(String pageMode) {
        this.pageMode = ViewerPreferences.check("pageMode", pageMode, Navigation.PAGE_MODES);
    }

    public ViewerPreferences getViewerPreferences() {
        return viewerPreferences;
    }

    /** Sets how a viewer should show the document (12.2), or null for its defaults. */
    public void setViewerPreferences(ViewerPreferences viewerPreferences) {
        this.viewerPreferences = viewerPreferences;
    }

    /** Whether the document is tagged (14.8). */
    public boolean isTagged() {
        return tags.on;
    }

    /**
     * Makes the document tagged (14.8): each drawing call becomes a structure element, in the order
     * of the calls; see {@link Page#mark} and {@link #group}.
     *
     * @throws IllegalStateException if the document has pages already
     */
    public void setTagged(boolean tagged) {
        if (!pages.isEmpty()) {
            throw new IllegalStateException("set tagged before adding pages");
        }
        tags.on = tagged;
    }

    /** The PDF/A level the document is written to (such as "2U"), or null. */
    public String getPdfA() {
        return pdfa;
    }

    /**
     * Writes the document to a PDF/A level: "2B", "2U", "3B" or "3U" (ISO 19005-2 and -3), or for
     * tagged documents with a language "2A" or "3A"; or null
     * for none. Writing then adds the XMP metadata, an sRGB output intent and a file identifier,
     * and throws IllegalStateException for what PDF/A does not allow, such as standard (not
     * embedded) fonts or encryption.
     */
    public void setPdfA(String level) {
        this.pdfa = level == null ? null : Pdfa.checkLevel(level);
    }

    /** Whether the document is written as PDF/UA-1. */
    public boolean isPdfUa() {
        return pdfua;
    }

    /**
     * Writes the document as PDF/UA-1 (ISO 14289-1), for people who use assistive technology. Set it
     * before adding pages: it makes the document tagged. Writing then adds the XMP metadata, shows
     * the title in the window's title bar, and throws IllegalStateException for what does not
     * conform, such as a figure without alternate text, a skipped heading level or a font that is
     * not embedded.
     *
     * @throws IllegalStateException if the document is not tagged and has pages already
     */
    public void setPdfUa(boolean pdfua) {
        if (pdfua && !tags.on) {
            if (!pages.isEmpty()) {
                throw new IllegalStateException("set pdfua before adding pages");
            }
            tags.on = true;
        }
        this.pdfua = pdfua;
    }

    /**
     * Lets {@link Page#mark} and {@link #group} take {@code name}, a structure type of the document's
     * own (such as "Chapter"), which readers take as the standard type {@code role} (such as "Sect"):
     * the role map (14.7.3).
     */
    public void addRole(String name, String role) {
        tags.addRole(name, role);
    }

    /** As {@link #group(String, String)}, with no alternate text. */
    public StructureGroup group(String tag) {
        return group(tag, null);
    }

    /**
     * In a tagged document, opens a structure element of type {@code tag} (such as "Sect", "L" or
     * "LI") that holds the elements made until the returned group is closed.
     *
     * <pre>{@code
     * try (var list = doc.group("L"); var item = doc.group("LI")) {
     *     try (var label = page.mark("Lbl")) { page.drawText("1.", 72, 700); }
     *     try (var body = page.mark("LBody")) { page.drawText("First", 90, 700); }
     * }
     * }</pre>
     *
     * @throws IllegalStateException if the document is not tagged
     */
    public StructureGroup group(String tag, String alt) {
        return tags.group(tag, alt);
    }

    Structure.Element currentGroup() {
        return tags.current();
    }

    @Override
    public Structure.Tags tags() {
        return tags;
    }

    /** Whether streams are compressed when written; see {@link PdfWriter#setCompress}. */
    public boolean isCompress() {
        return compress;
    }

    /** Compresses streams that have no filter with FlateDecode; see {@link PdfWriter#setCompress}. */
    public void setCompress(boolean compress) {
        this.compress = compress;
    }

    /** Whether objects go into object streams; see {@link PdfWriter#setObjectStreams}. */
    public boolean isObjectStreams() {
        return objectStreams;
    }

    /**
     * Uses object streams and a cross-reference stream; see {@link PdfWriter#setObjectStreams}.
     *
     * @throws IllegalArgumentException if the version is older than 1.5
     */
    public void setObjectStreams(boolean objectStreams) {
        if (objectStreams) {
            PdfWriter.checkObjectStreams(version);
        }
        this.objectStreams = objectStreams;
    }

    /**
     * Encrypts the file when it is written, with AES-256; see
     * {@link PdfWriter#encrypt(String, String, int)}. New keys are made each time it is written.
     */
    public void encrypt(String userPassword, String ownerPassword, int permissions) {
        encryption = new Object[] {userPassword == null ? "" : userPassword, ownerPassword, permissions};
        recipients.clear();
    }

    /**
     * Encrypts the file when it is written for certificates, with AES-256; see
     * {@link PdfWriter#encryptFor(List, int)}. Call it again to add certificates with other
     * permissions. It replaces password encryption ({@link #encrypt}).
     */
    public void encryptFor(List<?> certificates, int permissions) {
        encryptFor(certificates, permissions, false);
    }

    /** The same, with RSAES-OAEP for RSA keys if {@code oaep}; see {@link PdfWriter#encryptFor(List, int, boolean)}. */
    public void encryptFor(List<?> certificates, int permissions, boolean oaep) {
        List<CertificateInfo> checked = Recipients.recipientCertificates(certificates);
        if (recipients.isEmpty()) {
            encryption = null;
        }
        recipients.add(new SecurityHandler.Group(checked, permissions, oaep));
    }

    /**
     * Writes the document. The objects are laid out in a fixed order so every language writes the
     * same bytes: page tree root, the pages, fonts, images (each soft mask before its image),
     * layers, then per page its content, links, annotations and fields (each field font before its
     * first field), and what its resources use for the first time, then the outline, catalog and info.
     */
    public byte[] toBytes() {
        if (pages.isEmpty()) {
            throw new IllegalStateException("a document needs at least one page");
        }
        tags.checkOpen(pages);
        for (Page page : pages) {
            if (!page.scopes.isEmpty()) {
                throw new IllegalStateException(
                        "a scope (opacity, transform, clip or layer) is still open on a page; close it first");
            }
        }
        if (pdfa != null) {
            if (pdfa.endsWith("A") && !(tags.on && language != null && !language.isEmpty())) {
                throw new IllegalStateException("PDF/A-" + pdfa + " needs a tagged document and its language");
            }
            Pdfa.check(pdfa, version, encryption != null || !recipients.isEmpty(), fonts.keySet(), pages, imageOrder);
            Pdfa.checkActions(actions.hasScripts(), pages, ownActions());
            if (!files.isEmpty() && pdfa.startsWith("2")) {
                throw new IllegalStateException(
                        "PDF/A-2 allows only PDF/A files as attachments, which this library cannot check; use PDF/A-3");
            }
            for (Navigation.NewFile f : files) {
                if (f.modified() == null) {
                    throw new IllegalStateException(
                            "PDF/A-3 needs each attachment's modification date; give one for '" + f.name() + "'");
                }
            }
        }
        if (pdfua) {
            List<Integer> granted = new ArrayList<>();
            if (encryption != null) {
                granted.add((Integer) encryption[2]);
            }
            recipients.forEach(group -> granted.add(group.permissions()));
            Pdfua.check(this, version, fonts.keySet(), granted, layers, tags.root);
        }
        PdfWriter writer = new PdfWriter(version, compress);
        writer.setObjectStreams(objectStreams);
        PdfReference pagesRef = writer.reserve();
        Map<Page, PdfReference> pageRefs = new java.util.IdentityHashMap<>(); // links may point ahead
        for (Page page : pages) {
            pageRefs.put(page, writer.reserve());
        }
        Map<Font, PdfReference> fontRefs = new LinkedHashMap<>();
        for (Font font : fonts.keySet()) {
            fontRefs.put(font, Font.write(writer::add, font, glyphs));
        }
        Map<Image, PdfReference> imageRefs = new java.util.IdentityHashMap<>();
        for (Image image : imageOrder) {
            PdfStream xobject = image.getXObject();
            if (image.getSMask() != null) {
                xobject = new PdfStream(xobject.getData(), new PdfDictionary(xobject.getDictionary().entries()));
                xobject.getDictionary().put("SMask", writer.add(image.getSMask()));
            }
            imageRefs.put(image, writer.add(xobject));
        }
        Layers.Written written = null;
        if (!layers.isEmpty()) {
            if (version.compareTo("1.5") < 0) {
                throw new IllegalStateException("layers (optional content) need PDF 1.5 or later");
            }
            written = Layers.writeProperties(writer::add, layers, radioGroups, pdfa != null);
        }
        Map<Layer, PdfReference> layerRefs = written != null ? written.refs() : Map.of();
        PdfArray kids = new PdfArray();
        Forms.Objects objects = Forms.Objects.of(writer);
        Forms.FieldFonts fieldFonts = new Forms.FieldFonts(writer::add, fontRefs, java.util.Set.of());
        List<PdfReference> formFields = new ArrayList<>();
        // In a tagged document, each page with marked content has a key in the parent tree (14.7.4.4).
        Map<Page, Integer> parentKeys = new java.util.IdentityHashMap<>();
        if (tags.on) {
            for (Page page : pages) {
                if (page.nextMcid > 0) {
                    parentKeys.put(page, parentKeys.size());
                }
            }
        }
        Structure.AnnotationKeys annotationKeys = new Structure.AnnotationKeys(parentKeys.size());
        ColorSpace.Written spaces = new ColorSpace.Written(writer::add, pdfa != null);
        Action.Context context = new Action.Context(pageRefs::get, layerRefs::get);
        for (Page page : pages) {
            PdfReference content = writer.add(new PdfStream(page.getContent().getData()));
            PdfArray annots = new PdfArray();
            for (Page.Link link : page.getLinks()) {
                double[] r = link.rect();
                PdfDictionary annot = new PdfDictionary()
                        .put("Type", new PdfName("Annot"))
                        .put("Subtype", new PdfName("Link"))
                        .put("Rect", PdfArray.of(r[0], r[1], r[2], r[3]))
                        .put("Border", PdfArray.of(0, 0, 0));
                if (pdfa != null) {
                    annot.put("F", 4); // printed (ISO 19005-2 6.3.2)
                }
                if (link.action() != null) {
                    annot.put("A", link.action().dictionary(context));
                } else {
                    annot.put("Dest", destination(pageRefs.get(link.target()), link.top()));
                }
                // Each link needs a description (ISO 14289-1 7.18.5).
                String contents = link.contents() == null && pdfua && link.action() != null
                        ? link.action().address() : link.contents();
                if (contents != null) {
                    annot.put("Contents", PdfString.text(contents));
                }
                if (link.layer() != null) {
                    annot.put("OC", layerRefs.get(link.layer()));
                }
                annots.add(annotationKeys.write(link.place(), annot, writer::add));
            }
            for (PdfReference ref : Annotation.write(writer::add, page.getAnnotations(), layerRefs, fontRefs, annotationKeys)) {
                annots.add(ref);
            }
            if (!page.getFields().isEmpty()) {
                List<PdfReference> widgets = new ArrayList<>();
                Forms.writeFields(objects, page.getFields(), pageRefs.get(page), fieldFonts, layerRefs, formFields,
                        widgets, annotationKeys, context);
                widgets.forEach(annots::add);
            }
            PdfDictionary resources = new PdfDictionary();
            if (!page.fontMap().isEmpty()) {
                PdfDictionary fontDict = new PdfDictionary();
                page.fontMap().forEach((resource, font) -> fontDict.put(resource, fontRefs.get(font)));
                resources.put("Font", fontDict);
            }
            if (!page.getImages().isEmpty()) {
                PdfDictionary xobjects = new PdfDictionary();
                page.getImages().forEach((resource, image) -> xobjects.put(resource, imageRefs.get(image)));
                resources.put("XObject", xobjects);
            }
            if (page.hasExtGStates()) {
                resources.put("ExtGState", page.extGStateResources(spaces));
            }
            if (page.hasShadings()) {
                resources.put("Shading", page.shadingResources(spaces));
            }
            if (page.hasPatterns()) {
                resources.put("Pattern", page.patternResources(spaces));
            }
            if (!page.colorSpaces.isEmpty()) {
                resources.put("ColorSpace", spaces.resources(page.colorSpaces));
            }
            if (!page.getLayers().isEmpty()) {
                resources.put("Properties", Layers.propertiesResources(page.getLayers(), layerRefs));
            }
            PdfDictionary pageDict = new PdfDictionary()
                    .put("Type", new PdfName("Page"))
                    .put("Parent", pagesRef)
                    .put("MediaBox", PdfArray.of(0, 0, page.getWidth(), page.getHeight()))
                    .put("Resources", resources)
                    .put("Contents", content);
            page.putBoxes(pageDict);
            PdfDictionary events = Action.events(page, context);
            if (events != null) {
                pageDict.put("AA", events);
            }
            if (page.getRotation() != 0) {
                pageDict.put("Rotate", page.getRotation());
            }
            if (annots.size() > 0) {
                pageDict.put("Annots", annots);
            }
            if (parentKeys.containsKey(page)) {
                pageDict.put("StructParents", parentKeys.get(page));
            }
            if (tags.on && annots.size() > 0) {
                pageDict.put("Tabs", new PdfName("S")); // tab through the annotations in structure order
            }
            kids.add(pageRefs.get(page));
            writer.set(pageRefs.get(page), pageDict);
        }
        writer.set(pagesRef, new PdfDictionary()
                .put("Type", new PdfName("Pages")).put("Kids", kids).put("Count", kids.size()));
        PdfReference tree = tags.on ? Structure.write(tags.root, writer, pageRefs, parentKeys, annotationKeys, pdfua, tags.roles) : null;
        PdfReference metadata = null;
        PdfReference profile = null;
        if (pdfa != null) {
            profile = writer.add(Pdfa.profileStream());
            metadata = writer.add(Pdfa.metadataStream(info, pdfa, pdfua));
            writer.setIdentify(true);
        } else if (pdfua) {
            metadata = writer.add(Pdfa.metadataStream(info, null, true));
        }
        Navigation.Files embedded = files.isEmpty() ? null
                : Navigation.writeFiles(writer::add, files, pdfa != null && pdfa.startsWith("3"));
        PdfDictionary catalog = new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pagesRef);
        if (!bookmarks.isEmpty()) {
            catalog.put("Outlines", writeOutline(writer, bookmarks, Bookmark::getTitle, Bookmark::isOpen,
                    Bookmark::getChildren, b -> b.getAction() != null ? b.getAction().dictionary(context)
                            : destination(pageRefs.get(b.getPage()), b.getTop())));
            catalog.put("PageMode", new PdfName("UseOutlines"));
        }
        if (!labels.isEmpty()) {
            if (labels.lastKey() >= pages.size()) {
                throw new IllegalStateException("a page label starts at page " + labels.lastKey() + ", past the last page");
            }
            catalog.put("PageLabels", Navigation.pageLabelsTree(labels.values()));
        }
        if (pageLayout != null) {
            catalog.put("PageLayout", new PdfName(pageLayout));
        }
        if (pageMode != null) {
            catalog.put("PageMode", new PdfName(pageMode));
        }
        PdfDictionary preferences = viewerPreferences == null ? null : viewerPreferences.toDictionary();
        if (pdfua) {
            preferences = preferences != null ? preferences : new PdfDictionary();
            preferences.put("DisplayDocTitle", PdfBoolean.TRUE);
        }
        if (preferences != null) {
            catalog.put("ViewerPreferences", preferences);
        }
        PdfDictionary names = new PdfDictionary();
        if (embedded != null) {
            catalog.put("Names", names.put("EmbeddedFiles", embedded.tree()));
            if (pdfa != null) {
                catalog.put("AF", new PdfArray(embedded.specs())); // associated files (ISO 19005-3 6.8)
            }
        }
        if (actions.hasScripts()) {
            catalog.put("Names", names.put("JavaScript", actions.tree(Map.of())));
        }
        if (actions.open != null) {
            catalog.put("OpenAction", actions.open.dictionary(context));
        }
        if (!formFields.isEmpty()) {
            catalog.put("AcroForm", Forms.formDictionary(formFields, fieldFonts, null, o -> o,
                    pages.stream().flatMap(page -> page.getFields().stream()).toList()));
        }
        if (written != null) {
            catalog.put("OCProperties", written.properties());
        }
        if (language != null && !language.isEmpty()) {
            catalog.put("Lang", PdfString.text(language));
        }
        if (tree != null) {
            catalog.put("MarkInfo", new PdfDictionary().put("Marked", PdfBoolean.TRUE));
            catalog.put("StructTreeRoot", tree);
        }
        if (metadata != null) {
            catalog.put("Metadata", metadata);
        }
        if (profile != null) {
            catalog.put("OutputIntents", PdfArray.of(Pdfa.outputIntent(profile)));
        }
        PdfReference root = writer.add(catalog);
        PdfDictionary infoDict = info.toDictionary();
        PdfReference infoRef = infoDict == null ? null : writer.add(infoDict);
        if (encryption != null) {
            writer.encrypt((String) encryption[0], (String) encryption[1], (Integer) encryption[2]);
        }
        for (SecurityHandler.Group group : recipients) {
            writer.encryptFor(group.certificates(), group.permissions(), group.oaep());
        }
        return writer.toBytes(root, infoRef);
    }

    private record Placed<T>(T item, PdfReference ref, PdfReference parent, List<T> siblings, int index) {
    }

    /**
     * Writes an outline (12.3.3): its root, then the items in order, each before its children.
     * {@code destination} gives each item's destination, or the dictionary of its action, or null for none.
     */
    static <T> PdfReference writeOutline(PdfWriter writer, List<T> items, java.util.function.Function<T, String> title,
            java.util.function.Predicate<T> open, java.util.function.Function<T, List<T>> childrenOf,
            java.util.function.Function<T, PdfObject> destination) {
        PdfReference root = writer.reserve();
        Written written = writeOutlineItems(Forms.Objects.of(writer), items, title, open, childrenOf, destination, root, null, null);
        writer.set(root, new PdfDictionary().put("Type", new PdfName("Outlines"))
                .put("First", written.refs().get(0)).put("Last", written.refs().get(items.size() - 1))
                .put("Count", written.shown()));
        return root;
    }

    /** Written bookmarks: the references of those at the top, and how many are shown. */
    record Written(List<PdfReference> refs, int shown) {
    }

    /**
     * Writes items at the top of an outline, whose root is {@code root}, between two that it has: {@code before}
     * and {@code after}, each null if there is none.
     */
    static <T> Written writeOutlineItems(Forms.Objects writer, List<T> items, java.util.function.Function<T, String> title,
            java.util.function.Predicate<T> open, java.util.function.Function<T, List<T>> childrenOf,
            java.util.function.Function<T, PdfObject> destination, PdfReference root, PdfReference before, PdfReference after) {
        List<Placed<T>> order = new ArrayList<>();
        java.util.ArrayDeque<Placed<T>> stack = new java.util.ArrayDeque<>();
        for (int i = items.size() - 1; i >= 0; i--) {
            stack.push(new Placed<>(items.get(i), null, root, items, i));
        }
        Map<T, PdfReference> refs = new java.util.IdentityHashMap<>();
        while (!stack.isEmpty()) {
            Placed<T> next = stack.pop();
            PdfReference ref = writer.reserve();
            order.add(new Placed<>(next.item(), ref, next.parent(), next.siblings(), next.index()));
            refs.put(next.item(), ref);
            List<T> children = childrenOf.apply(next.item());
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(new Placed<>(children.get(i), null, ref, children, i));
            }
        }
        // Visible descendants of each item: for the Count entries, children before parents.
        Map<T, Integer> visible = new java.util.IdentityHashMap<>();
        for (int i = order.size() - 1; i >= 0; i--) {
            T item = order.get(i).item();
            int count = 0;
            for (T child : childrenOf.apply(item)) {
                count += 1 + (open.test(child) ? visible.get(child) : 0);
            }
            visible.put(item, count);
        }
        // A long title that several items have, as a small file can make very many do, is written once.
        Map<String, Integer> times = new java.util.IdentityHashMap<>();
        for (Placed<T> placed : order) {
            if (title.apply(placed.item()).length() > 100) {
                times.merge(title.apply(placed.item()), 1, Integer::sum);
            }
        }
        Map<String, PdfReference> titles = new java.util.IdentityHashMap<>();
        for (Placed<T> placed : order) {
            T item = placed.item();
            List<T> siblings = placed.siblings();
            String text = title.apply(item);
            if (times.getOrDefault(text, 0) > 1 && !titles.containsKey(text)) {
                titles.put(text, writer.add(PdfString.text(text)));
            }
            PdfDictionary entry = new PdfDictionary()
                    .put("Title", titles.containsKey(text) ? titles.get(text) : PdfString.text(text))
                    .put("Parent", placed.parent());
            boolean top = siblings == items;
            PdfReference previous = placed.index() > 0 ? refs.get(siblings.get(placed.index() - 1)) : top ? before : null;
            PdfReference next = placed.index() + 1 < siblings.size() ? refs.get(siblings.get(placed.index() + 1)) : top ? after : null;
            if (previous != null) {
                entry.put("Prev", previous);
            }
            if (next != null) {
                entry.put("Next", next);
            }
            List<T> children = childrenOf.apply(item);
            if (!children.isEmpty()) {
                entry.put("First", refs.get(children.get(0)));
                entry.put("Last", refs.get(children.get(children.size() - 1)));
                entry.put("Count", open.test(item) ? visible.get(item) : -visible.get(item));
            }
            PdfObject dest = destination.apply(item);
            if (dest != null) {
                entry.put(dest instanceof PdfDictionary ? "A" : "Dest", dest);
            }
            writer.set(placed.ref(), entry);
        }
        int total = 0;
        for (T item : items) {
            total += 1 + (open.test(item) ? visible.get(item) : 0);
        }
        return new Written(items.stream().map(refs::get).toList(), total);
    }

    public void save(Path path) throws IOException {
        Files.write(path, toBytes());
    }
}
