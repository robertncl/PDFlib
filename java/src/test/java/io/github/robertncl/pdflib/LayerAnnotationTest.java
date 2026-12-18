package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.junit.jupiter.api.Test;

/** Annotations, links and form fields in layers, and changing an existing file's layers. */
class LayerAnnotationTest {

    /** Built the same way in the Python and .NET suites; see SAMPLE_SHA256. */
    static Document sample() {
        Document doc = new Document();
        Layer notes = doc.addLayer("Notes");
        Layer form = doc.addLayer("Form", false, null, false, null);
        Page page = doc.addPage(300, 300);
        Page other = doc.addPage(300, 300);
        page.addNote(20, 260, "Outside");
        try (var n = page.layer(notes)) {
            page.addNote(60, 260, "Inside", "A", null, false, "Note", null);
            page.addLink(20, 200, 100, 20, "https://example.com");
            page.addPageLink(20, 170, 100, 20, other);
            page.addHighlight(20, 140, 100, 20);
            try (var f = page.layer(form)) {
                page.addTextField("name", 20, 100, 120, 20, "Ada");
                page.addCheckbox("agree", 150, 100, 12, false);
                page.addRadioGroup("size", List.of(new RadioButton("S", 20, 60), new RadioButton("L", 50, 60)), "L", 12);
                page.addComboBox("color", 150, 60, 100, 20, List.of("Red", "Green"), "Green");
            }
            page.addStamp(150, 20, 120, 30, "Approved");
        }
        page.addLink(20, 20, 100, 20, "https://example.org");
        return doc;
    }

    static final String SAMPLE_SHA256 = "249827f668a13506600198d76feccbeebb79682587f4534d9720d712deacdb71";

    /** LayersTest.sample() changed by changes(); its bytes, saved whole. */
    static final String CHANGED_SHA256 = "d553c41d040ae0eacf0dc95617deee7b625442b10e39f309085e8edc51ea230e";

    static void changes(Editor editor) {
        editor.setLayerVisible(1, true); // Draft
        editor.setLayerVisible(4, true); // Français, which hides English
        editor.setLayerLocked(2, false); // Grid
        editor.setLayerLocked(0, true); // Notes
        editor.setLayerVisible(0, false);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static String oc(PdfReader reader, PdfDictionary d) {
        PdfObject ref = d.get("OC");
        return ref == null ? null : ((PdfString) ((PdfDictionary) reader.resolve(ref)).get("Name")).toText();
    }

    private static List<String> found(PdfReader reader, int page) {
        List<String> out = new ArrayList<>();
        for (Annotation a : reader.getAnnotations(page)) {
            out.add(a.subtype() + " " + a.contents() + " " + oc(reader, a.dictionary()));
        }
        return out;
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        assertEquals(SAMPLE_SHA256, sha256(sample().toBytes()));
    }

    @Test
    void annotationsAndFieldsGoInTheOpenLayer() throws Exception {
        byte[] data = sample().toBytes();
        PdfReader reader = new PdfReader(data);
        assertEquals(List.of("Link null Notes", "Link null Notes", "Link null null", "Text Outside null",
                "Text Inside Notes", "Highlight null Notes", "Stamp Approved Notes", "Widget null Form",
                "Widget null Form", "Widget null Form", "Widget null Form", "Widget null Form"), found(reader, 0));
        assertEquals(List.of("name", "agree", "size", "color"), reader.getFields().stream().map(FormField::name).toList());
        // PDFBox sees each annotation's group.
        try (PDDocument pdf = Loader.loadPDF(data)) {
            List<String> groups = new ArrayList<>();
            for (PDAnnotation a : pdf.getPage(0).getAnnotations()) {
                groups.add(a.getOptionalContent() instanceof PDOptionalContentGroup g ? g.getName() : null);
            }
            assertEquals(java.util.Arrays.asList("Notes", "Notes", null, null, "Notes", "Notes", "Notes", "Form",
                    "Form", "Form", "Form", "Form"), groups);
        }
    }

    @Test
    void editorAnnotationsGoInTheLayerOpenWhereTheyAreAdded() {
        Document doc = new Document();
        doc.addPage();
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(doc.toBytes()));
            Layer over = editor.addLayer("Over");
            Layer under = editor.addLayer("Under", false, null, false, null);
            EditPage page = editor.page(0);
            try (var o = page.layer(over)) {
                page.addNote(10, 10, "over");
                try (var u = page.getUnder().layer(under)) {
                    page.getUnder().addLink(10, 50, 20, 20, "https://example.com");
                    page.getUnder().addTextField("f", 10, 100, 50, 20, "");
                }
                page.getUnder().addNote(10, 150, "under, no layer");
            }
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            assertEquals(List.of("Link null Under", "Text over Over", "Text under, no layer null", "Widget null Under"),
                    found(reader, 0));
        }
    }

    @Test
    void editorChangesExistingLayers() throws Exception {
        byte[] data = LayersTest.sample().toBytes();
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(data));
            changes(editor);
            byte[] out = editor.toBytes(incremental);
            if (!incremental) {
                assertEquals(CHANGED_SHA256, sha256(out));
            }
            List<LayerInfo> layers = new PdfReader(out).getLayers();
            assertEquals(List.of(new LayerInfo("Notes", false, true, null, null),
                    new LayerInfo("Draft", true, false, true, null), new LayerInfo("Grid", true, false, null, 0),
                    new LayerInfo("English", false), new LayerInfo("Français", true),
                    new LayerInfo("Screen only", true, false, false, null)), layers);
        }
    }

    private static byte[] withLayers(String baseState) {
        PdfWriter writer = new PdfWriter("1.5");
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 100, 100)));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page)).put("Count", 1));
        PdfReference a = writer.add(new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", PdfString.text("A")));
        PdfReference b = writer.add(new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", PdfString.text("B")));
        PdfReference on = writer.add(PdfArray.of(a)); // an indirect array
        PdfReference config = writer.add(new PdfDictionary().put("BaseState", new PdfName(baseState)).put("ON", on)
                .put("Locked", PdfArray.of(b)).put("Order", PdfArray.of(a, b)));
        PdfReference properties = writer.add(new PdfDictionary().put("OCGs", PdfArray.of(a, b,
                new PdfDictionary().put("Type", new PdfName("OCG")).put("Name", PdfString.text("Direct")))).put("D", config));
        return writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)
                .put("OCProperties", properties)), null);
    }

    private static PdfDictionary config(PdfReader reader) {
        PdfDictionary properties = (PdfDictionary) reader.resolve(reader.getCatalog().get("OCProperties"));
        return (PdfDictionary) reader.resolve(properties.get("D"));
    }

    @Test
    void showingALayerOfARadioGroupHidesTheOthers() {
        Editor editor = new Editor(new PdfReader(LayersTest.sample().toBytes()));
        editor.setLayerVisible(4, true);
        editor.setLayerVisible(3, true); // English again: Français hides
        PdfReader reader = new PdfReader(editor.toBytes());
        List<LayerInfo> layers = reader.getLayers();
        assertTrue(layers.get(3).visible());
        assertFalse(layers.get(4).visible());
        List<String> off = new ArrayList<>();
        for (PdfObject ref : (PdfArray) reader.resolve(config(reader).get("OFF"))) {
            off.add(((PdfString) ((PdfDictionary) reader.resolve(ref)).get("Name")).toText());
        }
        assertEquals(List.of("Draft", "Français"), off);
    }

    @Test
    void baseStateOff() {
        byte[] data = withLayers("OFF");
        assertEquals(List.of(true, false, false), new PdfReader(data).getLayers().stream().map(LayerInfo::visible).toList());
        Editor editor = new Editor(new PdfReader(data));
        editor.setLayerVisible(0, false);
        editor.setLayerVisible(1, true);
        editor.setLayerLocked(1, false);
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals(List.of(new LayerInfo("A", false), new LayerInfo("B", true), new LayerInfo("Direct", false)),
                reader.getLayers());
        assertFalse(config(reader).containsKey("OFF"));
        assertFalse(config(reader).containsKey("Locked"));
    }

    @Test
    void changesAreIdempotentAndLayersCanAlsoBeAdded() {
        Editor editor = new Editor(new PdfReader(withLayers("ON")));
        for (int i = 0; i < 2; i++) {
            editor.setLayerVisible(0, false);
            editor.setLayerLocked(0, true);
        }
        Layer added = editor.addLayer("Added", false, null, false, null);
        try (var s = editor.page(0).layer(added)) {
            editor.page(0).addNote(10, 10, "in Added");
        }
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals(List.of(new LayerInfo("A", false, true, null, null), new LayerInfo("B", true, true, null, null),
                new LayerInfo("Direct", true), new LayerInfo("Added", false)), reader.getLayers());
        PdfArray groups = (PdfArray) ((PdfDictionary) reader.resolve(reader.getCatalog().get("OCProperties"))).get("OCGs");
        assertEquals(PdfArray.of(groups.get(0), groups.get(3)), config(reader).get("OFF"));
        assertEquals(PdfArray.of(groups.get(1), groups.get(0)), config(reader).get("Locked"));
    }

    @Test
    void checks() {
        Editor editor = new Editor(new PdfReader(withLayers("ON")));
        assertTrue(assertThrows(IndexOutOfBoundsException.class, () -> editor.setLayerVisible(3, true)).getMessage()
                .contains("3 layers"));
        assertThrows(IndexOutOfBoundsException.class, () -> editor.setLayerLocked(-1, true));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> editor.setLayerVisible(2, false)).getMessage()
                .contains("direct object"));
        Document doc = new Document();
        doc.addPage();
        Editor empty = new Editor(new PdfReader(doc.toBytes()));
        assertTrue(assertThrows(IndexOutOfBoundsException.class, () -> empty.setLayerVisible(0, true)).getMessage()
                .contains("0 layers"));
    }

    @Test
    void permissions() {
        Document doc = new Document();
        doc.addLayer("A");
        doc.addPage();
        doc.encrypt("", "owner", Permission.PRINT);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.setLayerVisible(0, false);
        assertThrows(PdfPermissionException.class, editor::toBytes);
    }
}
