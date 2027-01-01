package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.PDPageLabels;
import org.junit.jupiter.api.Test;

class NavigationTest {

    static final String SAMPLE_SHA256 = "2e1dae760ed35963cf34bfcbf914d19cf0110636629479b7673b3dd42df93b9e";

    /** Built the same way in the Python and .NET suites. */
    static Document sample() {
        Document doc = new Document();
        for (int i = 0; i < 8; i++) {
            doc.addPage(200, 200).drawText("Page " + (i + 1), 20, 100);
        }
        doc.getPages().get(0).setRotation(90);
        Page page = doc.getPages().get(1);
        page.setBox(PageBox.CROP, 10, 10, 180, 180);
        page.setBox(PageBox.BLEED, 5, 5, 190, 190);
        page.setBox(PageBox.TRIM, 20, 20, 160, 160);
        page.setBox(PageBox.ART, 30, 30, 140, 140.5);
        doc.addPageLabel(0, PageLabelStyle.LOWER_ROMAN);
        doc.addPageLabel(3, PageLabelStyle.DECIMAL, "A-", 1);
        doc.addPageLabel(5, null, "Cover", 1);
        doc.addPageLabel(6, PageLabelStyle.UPPER_LETTERS, "", 26);
        doc.setPageLayout("TwoColumnLeft");
        doc.setPageMode("UseAttachments");
        doc.setViewerPreferences(new ViewerPreferences().setHideToolbar(true).setDisplayDocTitle(true)
                .setDirection("R2L").setPrintScaling("None").setDuplex("DuplexFlipLongEdge"));
        doc.attachFile("totals.csv", b("item,total\nA,1\n"), "text/csv", "Totals", "Data",
                OffsetDateTime.of(2026, 12, 17, 9, 30, 0, 0, ZoneOffset.UTC));
        doc.attachFile("Árvíztűrő.txt", b("notes"), null);
        return doc;
    }

    private static byte[] b(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(sample().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void readBack() {
        PdfReader reader = new PdfReader(sample().toBytes());
        assertEquals(List.of("i", "ii", "iii", "A-1", "A-2", "Cover", "Z", "AA"), reader.getPageLabels());
        List<Attachment> files = reader.getAttachments();
        assertEquals(2, files.size());
        assertEquals("totals.csv", files.get(0).name());
        assertArrayEquals(b("item,total\nA,1\n"), files.get(0).data());
        assertEquals(List.of("text/csv", "Totals", "Data"),
                List.of(files.get(0).mimeType(), files.get(0).description(), files.get(0).relationship()));
        assertEquals("Árvíztűrő.txt", files.get(1).name());
        assertEquals("application/octet-stream", files.get(1).mimeType());
        assertNull(files.get(1).description());
        assertEquals(new PdfName("TwoColumnLeft"), reader.getCatalog().get("PageLayout"));
        PdfDictionary page = reader.getPages().get(1);
        assertEquals(PdfArray.of(30, 30, 170, 170.5), page.get("ArtBox"));
        assertEquals(new PdfInteger(90), reader.getPages().get(0).get("Rotate"));
    }

    @Test
    void pdfboxAgrees() throws Exception {
        try (PDDocument doc = Loader.loadPDF(sample().toBytes())) {
            PDPageLabels labels = doc.getDocumentCatalog().getPageLabels();
            assertEquals(List.of("i", "ii", "iii", "A-1", "A-2", "Cover", "Z", "AA"), List.of(labels.getLabelsByPageIndices()));
            PDDocumentNameDictionary names = doc.getDocumentCatalog().getNames();
            PDComplexFileSpecification spec = names.getEmbeddedFiles().getNames().get("totals.csv");
            assertArrayEquals(b("item,total\nA,1\n"), spec.getEmbeddedFile().toByteArray());
            assertEquals("text/csv", spec.getEmbeddedFile().getSubtype());
            assertEquals(90, doc.getPage(0).getRotation());
            assertEquals(20, doc.getPage(1).getTrimBox().getLowerLeftX());
            assertEquals(180, doc.getPage(1).getTrimBox().getUpperRightX());
        }
    }

    @Test
    void labelFormats() {
        assertEquals("iv", Navigation.formatLabel(PageLabelStyle.LOWER_ROMAN, "", 4));
        assertEquals("mcmxciv", Navigation.formatLabel(PageLabelStyle.LOWER_ROMAN, "", 1994));
        assertEquals("IX", Navigation.formatLabel(PageLabelStyle.UPPER_ROMAN, "", 9));
        assertEquals("5000", Navigation.formatLabel(PageLabelStyle.LOWER_ROMAN, "", 5000));
        assertEquals("a", Navigation.formatLabel(PageLabelStyle.LOWER_LETTERS, "", 1));
        assertEquals("z", Navigation.formatLabel(PageLabelStyle.LOWER_LETTERS, "", 26));
        assertEquals("aa", Navigation.formatLabel(PageLabelStyle.LOWER_LETTERS, "", 27));
        assertEquals("AAA", Navigation.formatLabel(PageLabelStyle.UPPER_LETTERS, "", 53));
        assertEquals("2601", Navigation.formatLabel(PageLabelStyle.LOWER_LETTERS, "", 2601));
        assertEquals("p7", Navigation.formatLabel(PageLabelStyle.DECIMAL, "p", 7));
        assertEquals("", Navigation.formatLabel(null, "", 3));
    }

    @Test
    void noLabelsMeansPageNumbers() {
        Document doc = new Document();
        doc.addPage();
        doc.addPage();
        assertEquals(List.of("1", "2"), new PdfReader(doc.toBytes()).getPageLabels());
        doc.addPageLabel(1, PageLabelStyle.LOWER_ROMAN, "", 3);
        assertEquals(List.of("1", "iii"), new PdfReader(doc.toBytes()).getPageLabels());
    }

    @Test
    void badValues() {
        Document doc = new Document();
        Page page = doc.addPage();
        assertThrows(IllegalArgumentException.class, () -> page.setRotation(45));
        assertThrows(IllegalArgumentException.class, () -> page.setBox(PageBox.CROP, 0, 0, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> page.setBox(PageBox.TRIM, 0, 0, Double.NaN, 10));
        page.setBox(PageBox.CROP, 0, 0, 10, 10);
        page.removeBox(PageBox.CROP);
        assertNull(page.getBox(PageBox.CROP));
        assertThrows(IllegalArgumentException.class, () -> doc.addPageLabel(0, PageLabelStyle.DECIMAL, "", 0));
        assertThrows(IllegalArgumentException.class, () -> doc.addPageLabel(-1, PageLabelStyle.DECIMAL));
        assertThrows(IllegalArgumentException.class, () -> new ViewerPreferences().setDirection("up"));
        assertThrows(IllegalArgumentException.class, () -> doc.setPageLayout("Spread"));
        doc.attachFile("a", new byte[0], null);
        assertThrows(IllegalArgumentException.class, () -> doc.attachFile("a", new byte[1], null));
        assertThrows(IllegalArgumentException.class, () -> doc.attachFile("b", new byte[0], "text"));
        assertThrows(IllegalArgumentException.class,
                () -> doc.attachFile("b", new byte[0], null, null, "Friend", null));
        doc.addPageLabel(3, PageLabelStyle.DECIMAL);
        assertThrows(IllegalStateException.class, doc::toBytes); // the label starts past the last page
    }

    @Test
    void pdfaAttachments() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(java.nio.file.Path.of("..", "testdata", "font.ttf"));
        OffsetDateTime when = OffsetDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneOffset.ofHours(1));
        java.util.function.BiFunction<String, OffsetDateTime, Document> make = (level, modified) -> {
            Document doc = new Document();
            doc.setPdfA(level);
            doc.addPage().drawText("Hello", 10, 10, font, 12);
            doc.attachFile("data.xml", b("<a/>"), "text/xml", null, null, modified);
            return doc;
        };
        assertThrows(IllegalStateException.class, () -> make.apply("2B", when).toBytes());
        assertThrows(IllegalStateException.class, () -> make.apply("3B", null).toBytes());
        PdfReader reader = new PdfReader(make.apply("3B", when).toBytes());
        PdfArray af = (PdfArray) reader.resolve(reader.getCatalog().get("AF"));
        PdfDictionary spec = (PdfDictionary) reader.resolve(af.get(0));
        assertEquals(new PdfName("Unspecified"), spec.get("AFRelationship"));
        PdfStream stream = (PdfStream) reader.resolve(((PdfDictionary) reader.resolve(spec.get("EF"))).get("F"));
        PdfDictionary params = (PdfDictionary) reader.resolve(stream.getDictionary().get("Params"));
        assertEquals(new PdfString(b("D:20260101120000+01'00'")), params.get("ModDate"));
    }

    private static PdfReader withCatalog(java.util.function.Function<PdfWriter, PdfDictionary> entries) {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 10, 10)));
        PdfReference second = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 10, 10)));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page, second))
                .put("Count", 2));
        PdfDictionary catalog = entries.apply(writer).put("Type", new PdfName("Catalog")).put("Pages", pages);
        return new PdfReader(writer.toBytes(writer.add(catalog), null));
    }

    @Test
    void hostileTrees() {
        PdfReader labels = withCatalog(writer -> {
            // A loop in the number tree, keys out of range and out of order, and a huge first number.
            PdfReference node = writer.reserve();
            writer.set(node, new PdfDictionary().put("Kids", PdfArray.of(node, node)).put("Nums", PdfArray.of(
                    1, new PdfDictionary().put("S", new PdfName("a")).put("St", 2_000_000_000),
                    -1, new PdfDictionary().put("S", new PdfName("R")),
                    99, new PdfDictionary().put("S", new PdfName("R")),
                    0, new PdfDictionary().put("P", new PdfString(b("x"))))));
            return new PdfDictionary().put("PageLabels", node);
        });
        assertEquals(List.of("x", "2000000000"), labels.getPageLabels());
        PdfReader files = withCatalog(writer -> {
            PdfReference node = writer.reserve();
            PdfReference good = writer.add(new PdfStream(b("data"), new PdfDictionary().put("Type", new PdfName("EmbeddedFile"))));
            writer.set(node, new PdfDictionary().put("Kids", PdfArray.of(node)).put("Names", PdfArray.of(
                    new PdfString(b("a")), new PdfDictionary().put("EF", new PdfDictionary().put("F", good))
                            .put("F", new PdfString(b("a.bin"))),
                    new PdfString(b("b")), new PdfDictionary().put("EF", new PdfDictionary().put("F", new PdfReference(999, 0))),
                    new PdfString(b("c")), 5,
                    new PdfString(b("d")))));
            return new PdfDictionary().put("Names", new PdfDictionary().put("EmbeddedFiles", node));
        });
        List<Attachment> found = files.getAttachments();
        assertEquals(1, found.size());
        assertEquals("a.bin", found.get(0).name());
        assertArrayEquals(b("data"), found.get(0).data());
        assertNull(found.get(0).mimeType());
    }

    @Test
    void editorSetsBoxesAndRotation() {
        Document doc = new Document();
        doc.addPage(200, 200);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        EditPage page = editor.page(0);
        page.setBox(PageBox.CROP, 10, 20, 100, 50);
        page.setRotation(270);
        for (boolean incremental : new boolean[] {false, true}) {
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            assertEquals(PdfArray.of(10, 20, 110, 70), reader.getPages().get(0).get("CropBox"));
            assertEquals(new PdfInteger(270), reader.getPages().get(0).get("Rotate"));
        }
    }

    @Test
    void sharedValuesAreNotMultiplied() {
        // One long prefix for every page, and one large stream shared by many file specifications:
        // neither may cost memory once per page or per name.
        PdfReader labels = withCatalog(writer -> new PdfDictionary().put("PageLabels", new PdfDictionary().put("Nums",
                PdfArray.of(0, new PdfDictionary().put("S", new PdfName("D")).put("P", new PdfString(b("p".repeat(100_000))))))));
        assertEquals(List.of("p".repeat(256) + "1", "p".repeat(256) + "2"), labels.getPageLabels());
        PdfReader files = withCatalog(writer -> {
            PdfReference data = writer.add(new PdfStream(b("x".repeat(1000)),
                    new PdfDictionary().put("Type", new PdfName("EmbeddedFile"))));
            PdfReference name = writer.add(new PdfString(b("shared name")));
            PdfReference spec = writer.add(new PdfDictionary().put("Type", new PdfName("Filespec")).put("F", name)
                    .put("EF", new PdfDictionary().put("F", data)));
            PdfArray names = new PdfArray();
            for (int i = 0; i < 50; i++) {
                names.add(new PdfString(b(String.format(Locale.ROOT, "f%02d", i))));
                names.add(spec);
            }
            return new PdfDictionary().put("Names", new PdfDictionary().put("EmbeddedFiles",
                    new PdfDictionary().put("Names", names)));
        });
        List<Attachment> found = files.getAttachments();
        assertEquals(50, found.size());
        assertArrayEquals(b("x".repeat(1000)), found.get(0).data());
        for (Attachment a : found) {
            assertSame(found.get(0).data(), a.data());
            assertSame(found.get(0).name(), a.name());
        }
    }

    @Test
    void longPrefixIsCutByCodePoints() {
        // 255 letters, then a character outside the BMP: the cut keeps it whole.
        String text = "p".repeat(255) + "\uD83D\uDE00" + "q".repeat(10);
        PdfReader labels = withCatalog(writer -> new PdfDictionary().put("PageLabels", new PdfDictionary().put("Nums",
                PdfArray.of(0, new PdfDictionary().put("P", PdfString.text(text))))));
        assertEquals("p".repeat(255) + "\uD83D\uDE00", labels.getPageLabels().get(0));
    }
}
