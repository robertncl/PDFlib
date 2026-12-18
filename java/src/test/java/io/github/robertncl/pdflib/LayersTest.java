package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties;
import org.junit.jupiter.api.Test;

class LayersTest {

    /** Built the same way in the Python and .NET suites; see SAMPLE_SHA256. */
    static Document sample() {
        Document doc = new Document();
        Layer notes = doc.addLayer("Notes");
        Layer draft = doc.addLayer("Draft", false, true, false, null);
        Layer grid = doc.addLayer("Grid", true, null, true, notes);
        Layer english = doc.addLayer("English");
        Layer french = doc.addLayer("Français", false);
        doc.addLayerRadioGroup(List.of(english, french));
        Layer screen = doc.addLayer("Screen only", true, false, false, null);
        Page page = doc.addPage(300, 300);
        page.drawText("Always", 20, 270);
        try (var n = page.layer(notes)) {
            page.drawText("A note", 20, 240);
            try (var g = page.layer(grid)) {
                page.drawLine(0, 150, 300, 150, 1, null);
            }
        }
        try (var d = page.layer(draft); var o = page.opacity(0.4); var r = page.rotated(30, 150, 150)) {
            page.drawText("DRAFT", 100, 150, "Helvetica", 40);
        }
        try (var e = page.layer(english)) {
            page.drawText("Hello", 20, 60);
        }
        try (var f = page.layer(french)) {
            page.drawText("Bonjour", 20, 60);
        }
        Page second = doc.addPage(300, 300);
        try (var s = second.layer(screen)) {
            second.drawText("Not printed", 20, 270);
        }
        try (var n = second.layer(notes)) {
            second.drawText("Another note", 20, 240);
        }
        return doc;
    }

    static final String SAMPLE_SHA256 = "04b6d2f548008931dd8ceaac9d970f27fb925d29efe334951f048027e743ae70";

    static final List<LayerInfo> EXPECTED = List.of(
            new LayerInfo("Notes", true),
            new LayerInfo("Draft", false, false, true, null),
            new LayerInfo("Grid", true, true, null, 0),
            new LayerInfo("English", true),
            new LayerInfo("Français", false),
            new LayerInfo("Screen only", true, false, false, null));

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sample().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void readBack() {
        PdfReader reader = new PdfReader(sample().toBytes());
        assertEquals(EXPECTED, reader.getLayers());
        String content = new String(reader.decodeStream((PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"))),
                StandardCharsets.ISO_8859_1);
        assertTrue(content.contains("/OC /OC1 BDC") && content.contains("/OC /OC2 BDC"));
        assertEquals(5, content.split("BDC", -1).length - 1);
        assertEquals(5, content.split("EMC", -1).length - 1);
        PdfDictionary resources = (PdfDictionary) reader.resolve(reader.getPages().get(1).get("Resources"));
        PdfDictionary properties = (PdfDictionary) reader.resolve(resources.get("Properties"));
        assertEquals(List.of("OC1", "OC2"), new ArrayList<>(properties.keySet()));
        PdfDictionary config = (PdfDictionary) ((PdfDictionary) reader.resolve(reader.getCatalog().get("OCProperties"))).get("D");
        assertEquals(PdfString.text("Layers"), config.get("Name"));
        assertEquals(1, ((PdfArray) config.get("RBGroups")).size());
        assertEquals(1, ((PdfArray) config.get("AS")).size());
        String text = reader.extractText(0);
        assertTrue(text.contains("Bonjour") && text.contains("DRAFT"));
    }

    @Test
    void pdfboxReadsTheGroups() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample().toBytes())) {
            PDOptionalContentProperties properties = pdf.getDocumentCatalog().getOCProperties();
            assertEquals(List.of("Notes", "Draft", "Grid", "English", "Français", "Screen only"),
                    List.of(properties.getGroupNames()));
            assertTrue(properties.isGroupEnabled("Notes"));
            assertFalse(properties.isGroupEnabled("Draft"));
            assertFalse(properties.isGroupEnabled("Français"));
        }
    }

    @Test
    void checks() {
        Document doc = new Document();
        Layer other = new Document().addLayer("Elsewhere");
        Page page = doc.addPage();
        assertThrows(IllegalArgumentException.class, () -> page.layer(other));
        assertThrows(IllegalArgumentException.class, () -> page.layer(null));
        assertThrows(IllegalArgumentException.class, () -> doc.addLayer(""));
        assertThrows(IllegalArgumentException.class, () -> doc.addLayer("Child", true, null, false, other));
        Layer a = doc.addLayer("A");
        Layer b = doc.addLayer("B");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> doc.addLayerRadioGroup(List.of(a, b)))
                .getMessage().contains("at most one"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> doc.addLayerRadioGroup(List.of(a)))
                .getMessage().contains("at least two"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> doc.addLayerRadioGroup(List.of(a, a)))
                .getMessage().contains("twice"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> doc.addLayerRadioGroup(List.of(a, other)))
                .getMessage().contains("this document"));
        GraphicsScope outer = page.layer(a);
        GraphicsScope inner = page.opacity(0.5);
        assertThrows(IllegalStateException.class, outer::close);
        inner.close();
        assertTrue(assertThrows(IllegalStateException.class, doc::toBytes).getMessage().contains("still open on a page"));
        outer.close();
        outer.close(); // closing twice does nothing
        doc.toBytes();
    }

    @Test
    void versionAndPdfa() {
        Document old = new Document("1.4");
        old.addPage().layer(old.addLayer("A")).close();
        assertTrue(assertThrows(IllegalStateException.class, old::toBytes).getMessage().contains("1.5"));
        Document printOnly = new Document();
        printOnly.setPdfA("2b");
        printOnly.addLayer("Print only", false, true, false, null);
        printOnly.addPage();
        assertTrue(assertThrows(IllegalStateException.class, printOnly::toBytes).getMessage().contains("PDF/A"));
        Document plain = new Document();
        plain.setPdfA("2b");
        plain.addLayer("Plain", false);
        plain.addPage();
        PdfReader reader = new PdfReader(plain.toBytes());
        PdfDictionary config = (PdfDictionary) ((PdfDictionary) reader.getCatalog().get("OCProperties")).get("D");
        assertEquals(PdfString.text("Layers"), config.get("Name"));
        assertFalse(config.containsKey("AS"));
    }

    @Test
    void layersAndTaggedContent() {
        Document doc = new Document();
        doc.setTagged(true);
        Layer layer = doc.addLayer("Notes");
        Page page = doc.addPage();
        GraphicsScope scope = page.layer(layer);
        page.drawText("Tagged", 72, 700); // its own marked content, inside the layer's
        MarkedContent mark = page.mark("P");
        assertTrue(assertThrows(IllegalStateException.class, () -> page.layer(layer)).getMessage().contains("marked content"));
        assertTrue(assertThrows(IllegalStateException.class, scope::close).getMessage().contains("marked content"));
        mark.close();
        scope.close();
        try (MarkedContent m = page.mark("P")) {
            assertTrue(assertThrows(IllegalStateException.class, () -> page.layer(layer)).getMessage()
                    .contains("inside marked content"));
        }
        PdfReader reader = new PdfReader(doc.toBytes());
        String content = new String(reader.decodeStream((PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"))),
                StandardCharsets.ISO_8859_1);
        assertTrue(content.startsWith("/OC /OC1 BDC\n/P <</MCID 0>> BDC"));
        assertEquals(content.split("BDC", -1).length, content.split("EMC", -1).length);
    }

    private static byte[] existing(Function<PdfWriter, PdfObject> ocProperties) {
        PdfWriter writer = new PdfWriter("1.4");
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 100, 100)));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page)).put("Count", 1));
        PdfDictionary catalog = new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages);
        if (ocProperties != null) {
            catalog.put("OCProperties", ocProperties.apply(writer));
        }
        return writer.toBytes(writer.add(catalog), null);
    }

    @Test
    void editorAddsLayers() {
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(existing(null)));
            Layer watermark = editor.addLayer("Watermark", false, true, false, null);
            EditPage page = editor.page(0);
            try (var w = page.layer(watermark)) {
                page.drawText("Copy", 10, 10);
            }
            try (var w = page.getUnder().layer(watermark)) {
                page.getUnder().drawText("Under", 10, 50);
            }
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            assertEquals(List.of(new LayerInfo("Watermark", false, false, true, null)), reader.getLayers());
            assertEquals("1.5", reader.getVersion());
            assertEquals("Under\nCopy", reader.extractText(0));
        }
    }

    @Test
    void editorKeepsExistingLayers() {
        byte[] data = existing(writer -> {
            PdfReference old = writer.add(new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", new PdfString(b("Old"))));
            PdfReference hidden = writer.add(PdfArray.of(old));
            PdfReference config = writer.add(new PdfDictionary().put("BaseState", new PdfName("OFF"))
                    .put("ON", PdfArray.of(old)).put("OFF", hidden).put("Order", PdfArray.of(old)));
            return writer.add(new PdfDictionary().put("OCGs", PdfArray.of(old)).put("D", config));
        });
        assertEquals(List.of(new LayerInfo("Old", false)), new PdfReader(data).getLayers());
        Editor editor = new Editor(new PdfReader(data));
        Layer parent = editor.addLayer("New");
        editor.addLayer("Child", false, null, false, parent);
        for (boolean incremental : new boolean[] {false, true}) {
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            assertEquals(List.of(new LayerInfo("Old", false), new LayerInfo("New", true),
                    new LayerInfo("Child", false, false, null, 1)), reader.getLayers());
        }
    }

    @Test
    void hostileConfigurations() {
        byte[] data = existing(writer -> {
            PdfReference a = writer.add(new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", new PdfString(b("A"))));
            PdfReference bb = writer.add(new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", new PdfString(b("B"))));
            PdfReference loop = writer.reserve();
            // A loop in Order, each layer nested under the other, a group listed twice, a non-group.
            writer.set(loop, PdfArray.of(a, PdfArray.of(bb, PdfArray.of(a), loop), loop));
            return new PdfDictionary().put("OCGs", PdfArray.of(a, bb, a, 5, new PdfReference(999, 0)))
                    .put("D", new PdfDictionary().put("Order", loop).put("OFF", PdfArray.of(bb, 7, new PdfReference(999, 0)))
                            .put("Locked", new PdfString(b("no"))));
        });
        assertEquals(List.of(new LayerInfo("A", true), new LayerInfo("B", false, false, null, 0)),
                new PdfReader(data).getLayers());
        assertEquals(List.of(), new PdfReader(existing(writer -> new PdfInteger(5))).getLayers());
        assertEquals(List.of(), new PdfReader(existing(writer -> new PdfDictionary().put("OCGs", 5))).getLayers());
    }
}
