package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertSame;
import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BiFunction;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;
import org.junit.jupiter.api.Test;

class OutlineTest {

    // The same document must produce these exact bytes in every language.
    static final String LINKED_SHA256 = "bd4da2a843cba3b520f7047488ede4a23511308fdddf78651b9d0b44ee6fe021";

    static Document linkedDocument() {
        Document doc = new Document();
        Page p1 = doc.addPage();
        Page p2 = doc.addPage();
        Page p3 = doc.addPage();
        p1.drawText("Visit the site", 72, 700);
        p1.addLink(72, 696, 80, 16, "https://example.com/a?b=c&d=(e)");
        p1.addPageLink(72, 650, 100, 14, p3, 792.0);
        p3.addPageLink(72, 72, 50, 20.5, p1);
        Bookmark chapter = doc.addBookmark("Chapter 1", p1);
        chapter.add("Section 1.1", p1, 500.0, true);
        Bookmark section = chapter.add("Section 1.2", p2, 700.25, false);
        section.add("Detail", p3);
        doc.addBookmark("Chapter 2", p3);
        doc.addBookmark("Ünïcode ✓", p2);
        return doc;
    }

    static OutlineItem item(String title, Integer page, Double top, boolean open, OutlineItem... children) {
        return new OutlineItem(title, page, top, open, List.of(children));
    }

    @Test
    void linkedIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(linkedDocument().toBytes());
        assertEquals(LINKED_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void outlineRoundTrip() {
        PdfReader reader = new PdfReader(linkedDocument().toBytes());
        assertFalse(reader.isRepaired());
        assertEquals(List.of(
                item("Chapter 1", 0, null, true,
                        item("Section 1.1", 0, 500.0, false),
                        item("Section 1.2", 1, 700.25, false, item("Detail", 2, null, false))),
                item("Chapter 2", 2, null, false),
                item("Ünïcode ✓", 1, null, false)), reader.getOutline());
        PdfDictionary catalog = reader.getCatalog();
        assertEquals(new PdfName("UseOutlines"), catalog.get("PageMode"));
        PdfDictionary outlines = (PdfDictionary) reader.resolve(catalog.get("Outlines"));
        assertEquals(new PdfInteger(5), outlines.get("Count")); // three top-level items, two under the open chapter
        PdfDictionary first = (PdfDictionary) reader.resolve(outlines.get("First"));
        assertEquals(new PdfInteger(2), first.get("Count"));
        PdfDictionary second = (PdfDictionary) reader.resolve(first.get("Last"));
        assertEquals(new PdfInteger(-1), second.get("Count")); // closed, one item inside
    }

    @Test
    void links() {
        PdfReader reader = new PdfReader(linkedDocument().toBytes());
        List<PdfDictionary> pages = reader.getPages();
        List<PdfReference> refs = reader.getPageReferences();
        PdfArray annots = (PdfArray) pages.get(0).get("Annots");
        PdfDictionary uri = (PdfDictionary) reader.resolve(annots.get(0));
        PdfDictionary toPage = (PdfDictionary) reader.resolve(annots.get(1));
        assertEquals(new PdfName("Link"), uri.get("Subtype"));
        assertEquals(PdfArray.of(72, 696, 152, 712), uri.get("Rect"));
        assertEquals(new PdfString(b("https://example.com/a?b=c&d=(e)")), ((PdfDictionary) uri.get("A")).get("URI"));
        assertEquals(PdfArray.of(refs.get(2), new PdfName("XYZ"), null, 792, null), toPage.get("Dest"));
        PdfDictionary back = (PdfDictionary) reader.resolve(((PdfArray) pages.get(2).get("Annots")).get(0));
        assertEquals(PdfArray.of(72, 72, 122, 92.5), back.get("Rect"));
        assertEquals(PdfArray.of(refs.get(0), new PdfName("Fit")), back.get("Dest"));
        assertFalse(pages.get(1).containsKey("Annots"));
    }

    @Test
    void agreesWithPdfBox() throws Exception {
        // PDFBox, written separately, reads the same bookmarks and links.
        try (PDDocument pdf = Loader.loadPDF(linkedDocument().toBytes())) {
            List<String> seen = new ArrayList<>();
            walk(pdf, pdf.getDocumentCatalog().getDocumentOutline(), seen, "");
            assertEquals(List.of("Chapter 1@0", " Section 1.1@0", " Section 1.2@1", "  Detail@2", "Chapter 2@2",
                    "Ünïcode ✓@1"), seen);
            PDAnnotationLink link = (PDAnnotationLink) pdf.getPage(0).getAnnotations().get(0);
            assertEquals("https://example.com/a?b=c&d=(e)", ((PDActionURI) link.getAction()).getURI());
        }
    }

    private static void walk(PDDocument pdf, PDOutlineNode node, List<String> seen, String indent) throws Exception {
        for (PDOutlineItem item : node.children()) {
            PDPageDestination dest = (PDPageDestination) item.getDestination();
            seen.add(indent + item.getTitle() + "@" + pdf.getPages().indexOf(dest.getPage()));
            walk(pdf, item, seen, indent + " ");
        }
    }

    @Test
    void checks() {
        Document doc = new Document();
        Document other = new Document();
        Page page = doc.addPage();
        Page foreign = other.addPage();
        assertThrows(IllegalArgumentException.class, () -> page.addLink(0, 0, 10, 10, "https://example.com/é"));
        assertThrows(IllegalArgumentException.class, () -> page.addLink(0, 0, 10, 10, ""));
        assertThrows(IllegalArgumentException.class, () -> page.addLink(0, 0, 0, 10, "https://example.com"));
        assertThrows(IllegalArgumentException.class, () -> page.addLink(Double.NaN, 0, 10, 10, "https://example.com"));
        assertThrows(IllegalArgumentException.class, () -> page.addPageLink(0, 0, 10, 10, foreign));
        assertThrows(IllegalArgumentException.class, () -> doc.addBookmark("x", foreign));
        assertThrows(IllegalArgumentException.class,
                () -> doc.addBookmark("x", page, Double.POSITIVE_INFINITY, true));
        assertTrue(doc.getBookmarks().isEmpty()); // nothing was added by the calls that failed
    }

    @Test
    void noOutline() {
        Document doc = new Document();
        doc.addPage();
        PdfReader reader = new PdfReader(doc.toBytes());
        assertEquals(List.of(), reader.getOutline());
        assertFalse(reader.getCatalog().containsKey("Outlines"));
        assertFalse(reader.getCatalog().containsKey("PageMode"));
    }

    @Test
    void manyBookmarksAreQuick() {
        Document doc = new Document();
        Page page = doc.addPage();
        Bookmark parent = doc.addBookmark("Root", page);
        for (int i = 0; i < 20_000; i++) {
            parent.add("Item " + i, page);
        }
        long start = System.nanoTime();
        List<OutlineItem> items = new PdfReader(doc.toBytes()).getOutline();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertEquals(20_000, items.get(0).children().size());
        assertEquals("Item 19999", items.get(0).children().get(19_999).title());
    }

    /** A one-page file whose outline {@code build(writer, page)} makes; it returns entries for the catalog. */
    static PdfReader withOutline(BiFunction<PdfWriter, PdfReference[], PdfDictionary> build) {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 100, 100)));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        PdfReference outlines = writer.reserve();
        PdfDictionary catalog = new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)
                .put("Outlines", outlines);
        PdfDictionary extra = build.apply(writer, new PdfReference[] {page, outlines});
        if (extra != null) {
            extra.entries().forEach(catalog::put);
        }
        return new PdfReader(writer.toBytes(writer.add(catalog), null));
    }

    @Test
    void loopsInTheOutlineEnd() {
        PdfReader reader = withOutline((writer, refs) -> {
            PdfReference a = writer.reserve();
            PdfReference b = writer.reserve();
            // a's Next is b, b's Next is a again; b's First is a: both are loops.
            writer.set(a, new PdfDictionary().put("Title", new PdfString(b("A"))).put("Next", b)
                    .put("Dest", PdfArray.of(refs[0], new PdfName("Fit"))));
            writer.set(b, new PdfDictionary().put("Title", new PdfString(b("B"))).put("Next", a).put("First", a)
                    .put("Count", 1));
            writer.set(refs[1], new PdfDictionary().put("First", a));
            return null;
        });
        assertEquals(List.of(item("A", 0, null, false), item("B", null, null, true)), reader.getOutline());
    }

    @Test
    void deepOutlineIsCut() {
        PdfReader reader = withOutline((writer, refs) -> {
            PdfReference[] items = new PdfReference[200];
            for (int i = 0; i < items.length; i++) {
                items[i] = writer.reserve();
            }
            for (int i = 0; i < items.length; i++) {
                PdfDictionary item = new PdfDictionary().put("Title", new PdfString(b(Integer.toString(i))));
                if (i + 1 < items.length) {
                    item.put("First", items[i + 1]);
                }
                writer.set(items[i], item);
            }
            writer.set(refs[1], new PdfDictionary().put("First", items[0]));
            return null;
        });
        List<OutlineItem> items = reader.getOutline();
        int depth = 0;
        while (!items.isEmpty()) {
            depth++;
            items = items.get(0).children();
        }
        assertEquals(64, depth);
    }

    @Test
    void namedDestinationsAndActions() {
        PdfReader reader = withOutline((writer, refs) -> {
            PdfReference page = refs[0];
            PdfReference x = writer.reserve();
            PdfReference y = writer.reserve();
            PdfReference z = writer.reserve();
            writer.set(x, new PdfDictionary().put("Title", new PdfString(b("By name"))).put("Dest", new PdfName("old"))
                    .put("Next", y));
            writer.set(y, new PdfDictionary().put("Title", new PdfString(b("þÿ\0N\0e\0w")))
                    .put("Dest", new PdfString(b("new"))).put("Next", z));
            writer.set(z, new PdfDictionary().put("Title", new PdfString(b("Action \u0080")))
                    .put("A", new PdfDictionary().put("S", new PdfName("GoTo"))
                            .put("D", PdfArray.of(page, new PdfName("FitH"), 42))));
            writer.set(refs[1], new PdfDictionary().put("First", x));
            PdfReference leaf = writer.reserve();
            PdfReference root = writer.add(new PdfDictionary().put("Kids", PdfArray.of(leaf, leaf))); // read once
            writer.set(leaf, new PdfDictionary().put("Names", PdfArray.of(new PdfString(b("new")),
                    new PdfDictionary().put("D", PdfArray.of(page, new PdfName("XYZ"), 0, 9, 0))))
                    .put("Kids", PdfArray.of(root)));
            return new PdfDictionary()
                    .put("Dests", new PdfDictionary().put("old", PdfArray.of(page, new PdfName("XYZ"), null, 7, null)))
                    .put("Names", new PdfDictionary().put("Dests", root));
        });
        assertEquals(List.of(item("By name", 0, 7.0, false), item("New", 0, 9.0, false),
                item("Action •", 0, 42.0, false)), reader.getOutline());
    }

    @Test
    void textStrings() {
        assertEquals("˘•“€é�", new PdfString(b("\u0018\u0080\u008d é\u007f")).toText());
        assertEquals("A😀", new PdfString(b("þÿ\0AØ=Þ\0")).toText());
        assertEquals("café", new PdfString(b("ï»¿cafÃ©")).toText());
        assertEquals("Ünïcode ✓", PdfString.text("Ünïcode ✓").toText());
    }

    @Test
    void sharedTitleIsReadOnce() {
        // Many items with one long title: each must not get its own copy.
        PdfReader reader = withOutline((writer, refs) -> {
            PdfReference title = writer.add(new PdfString(b("t".repeat(10_000))));
            PdfReference[] items = new PdfReference[100];
            for (int i = 0; i < items.length; i++) {
                items[i] = writer.reserve();
            }
            for (int i = 0; i < items.length; i++) {
                PdfDictionary entry = new PdfDictionary().put("Title", title).put("Parent", refs[1]);
                if (i + 1 < items.length) {
                    entry.put("Next", items[i + 1]);
                }
                writer.set(items[i], entry);
            }
            writer.set(refs[1], new PdfDictionary().put("First", items[0]).put("Last", items[items.length - 1])
                    .put("Count", items.length));
            return null;
        });
        List<OutlineItem> found = reader.getOutline();
        assertEquals(100, found.size());
        assertEquals("t".repeat(10_000), found.get(0).title());
        for (OutlineItem item : found) {
            assertSame(found.get(0).title(), item.title());
        }
    }
}
