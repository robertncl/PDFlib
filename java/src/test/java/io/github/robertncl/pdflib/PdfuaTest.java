package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.BiConsumer;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;

class PdfuaTest {

    private static final Path DATA = Path.of("..", "testdata");

    // Built the same way in the Python and .NET suites: PDF/UA-1 alone, and with PDF/A-2u.
    private static final String PDFUA_SHA256 = "e533c1019da73f5c1161df8141e205ec8ffbe4154c19a355f73b6a916595ebc0";
    private static final String PDFUA_PDFA_SHA256 = "9cdc977c99f94bf3dbd089b999627910c495905e1f334d64e3e84e975dfa2d90";

    private static final String HTML = "<h1>Hello</h1><h2>Hello world</h2><p>Hello <a href=\"https://example.com/r\">world</a> <a href=\"#x\">Hello</a>"
            + "<img src=\"gray.jpg\" alt=\"\"><img src=\"gray.jpg\" alt=\"Hello\"></p>"
            + "<table><tr><th>Hello</th></tr><tr><td>world</td></tr></table><p id=\"x\">Hello</p>";

    private static byte[] sample(String level) throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setPdfA(level);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Hello & world");
        Page page = doc.addPage();
        try (var h1 = page.mark("H1")) {
            page.drawText("Hello, world!", 72, 760, font, 24);
        }
        page.drawTextBox("Hello world", 72, 720, 300, font, 12);
        try (var figure = page.mark("Figure", "A photo")) {
            page.drawImage(Image.open(DATA.resolve("rgb.jpg")), 300, 600, 100.0, null);
        }
        page.addLink(72, 560, 100, 20, "https://example.com");
        page.addPageLink(72, 530, 100, 20, page, null, "The first page");
        page.addNote(72, 500, "Hello");
        for (int y : new int[] {480, 460}) {
            try (var note = page.mark("Note")) {
                page.drawText("Hello", 72, y, font, 12);
            }
        }
        Table table = new Table(1, 1).font(font).headerFont(font);
        table.addHeaderRow("Hello", "world");
        table.addRow("Hello", "world");
        page.drawTable(table, 72, 440, 300);
        doc.addHtml(HTML, new HtmlOptions().font("T").addFont("T", font).baseDirectory(DATA));
        return doc.toBytes();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(PDFUA_SHA256, sha256(sample(null)));
        assertEquals(PDFUA_PDFA_SHA256, sha256(sample("2u")));
    }

    @Test
    void pdfboxReadsIt() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample(null))) {
            var catalog = pdf.getDocumentCatalog();
            assertTrue(catalog.getViewerPreferences().displayDocTitle());
            assertTrue(catalog.getMarkInfo().isMarked());
            assertTrue(new String(catalog.getMetadata().toByteArray(), "UTF-8").contains("<pdfuaid:part>1</pdfuaid:part>"));
            assertEquals(2, catalog.getStructureTreeRoot().getIDTree().getNames().size());
        }
    }

    private static void refused(BiConsumer<Document, Page> change, String message) {
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Hello");
        change.accept(doc, doc.addPage());
        String said = assertThrows(IllegalStateException.class, doc::toBytes).getMessage();
        assertTrue(said.contains(message), said);
    }

    private static void mark(Page page, String tag, TrueTypeFont font) {
        try (var marked = page.mark(tag)) {
            page.drawText("Hello", 72, 700, font, 12);
        }
    }

    @Test
    void whatIsRefused() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        Image image = Image.open(DATA.resolve("rgb.jpg"));
        refused((d, p) -> d.getInfo().setTitle(" "), "title");
        refused((d, p) -> d.setLanguage(null), "language");
        refused((d, p) -> p.drawText("Hello", 72, 700, "Helvetica", 12), "TrueTypeFont instead of Helvetica");
        refused((d, p) -> p.drawImage(image, 1, 1), "alternate text for each Figure");
        refused((d, p) -> p.addPageLink(1, 1, 9, 9, p, null), "each link; one on page 1");
        refused((d, p) -> p.addHighlight(1, 1, 9, 9), "each annotation; one on page 1");
        refused((d, p) -> p.addTextField("a", 1, 1, 99, 20, ""), "form fields");
        refused((d, p) -> d.encrypt("u", "o", Permission.PRINT), "accessibility");
        refused((d, p) -> d.addLayer("L", true, false, false, null), "printing");
        refused((d, p) -> mark(p, "H2", font), "H2 comes first");
        refused((d, p) -> {
            mark(p, "H1", font);
            mark(p, "H3", font);
        }, "H3 comes after H1");
        refused((d, p) -> {
            mark(p, "H1", font);
            mark(p, "H", font);
        }, "all H or all");
        refused((d, p) -> mark(p, "TD", font), "a TD element must be in a TR");
        Document late = new Document();
        late.addPage();
        assertThrows(IllegalStateException.class, () -> late.setPdfUa(true));
    }
}
