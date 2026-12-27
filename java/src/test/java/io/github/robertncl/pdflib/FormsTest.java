package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class FormsTest {

    static final String FORM_SHA256 = "3c7354d7426db9781c2e422019dd95fe3c884bb55e00f0903fa2a850fca38bca";
    static final String FILLED_SHA256 = "670680a83967bd3215a380a5938a8535fbbc9cd734acb17b2ec03dacbc7d6cb3";
    static final String FLAT_SHA256 = "fb7d938d1cb9f32025f96413b640acbfa3abb5d906825c6e6c2f22d28a689362";

    /** Built the same way in the Python and .NET suites; see FORM_SHA256. */
    static Document sample() {
        Document doc = new Document();
        Page p = doc.addPage();
        p.drawText("Name:", 72, 705);
        p.addTextField("name", 140, 700, 200, 20, "Ann Example");
        p.addTextField("notes", 140, 600, 200, 80, "Several lines of notes that wrap inside the box.",
                new FieldOptions().multiline(true).size(10).background(new Color(0.95, 0.95, 1)));
        p.addTextField("pin", 140, 560, 80, 20, "1234",
                new FieldOptions().password(true).maxLength(4).align(Page.Align.CENTER));
        p.addCheckbox("agree", 140, 530, 12, true);
        p.addCheckbox("news", 160, 530, 12, false, new FieldOptions().required(true));
        p.addRadioGroup("size", List.of(new RadioButton("S", 140, 500), new RadioButton("M", 160, 500),
                new RadioButton("L", 180, 500)), "M", 12);
        p.addComboBox("country", 140, 460, 120, 20, List.of("France", "Germany", "Japan"), "Japan",
                new FieldOptions().editable(true));
        p.addListBox("color", 140, 380, 120, 60, List.of("Red", "Green", "Blue"), "Green",
                new FieldOptions().size(0).readOnly(true));
        Page q = doc.addPage();
        q.addTextField("auto", 72, 700, 100, 30, "Fits the box",
                new FieldOptions().size(0).font("Times-Bold").color(new Color(0, 0, 0.5)).border(null));
        return doc;
    }

    static byte[] fill(byte[] data) {
        Editor editor = new Editor(new PdfReader(data));
        editor.setField("name", "Bob Filled");
        editor.setField("agree", false);
        editor.setField("news", true);
        editor.setField("size", "L");
        editor.setField("country", "Elsewhere");
        editor.setField("color", "Blue");
        editor.setField("auto", "A longer value, so smaller");
        return editor.toBytes(true);
    }

    static byte[] flatten(byte[] data) {
        Editor editor = new Editor(new PdfReader(data));
        editor.setField("name", "Carol Flat");
        editor.flattenFields();
        return editor.toBytes();
    }

    private static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        byte[] data = sample().toBytes();
        assertEquals(FORM_SHA256, sha(data));
        byte[] filled = fill(data);
        assertEquals(FILLED_SHA256, sha(filled));
        assertEquals(FLAT_SHA256, sha(flatten(filled)));
    }

    @Test
    void readBack() {
        List<FormField> fields = new PdfReader(sample().toBytes()).getFields();
        List<String> found = new ArrayList<>();
        for (FormField f : fields) {
            found.add(f.name() + "|" + f.kind() + "|" + f.value() + "|" + f.options() + "|" + f.isReadOnly() + "|"
                    + f.isRequired());
        }
        assertEquals(List.of("name|text|Ann Example|[]|false|false",
                "notes|text|Several lines of notes that wrap inside the box.|[]|false|false",
                "pin|text|1234|[]|false|false", "agree|checkbox|Yes|[Yes]|false|false",
                "news|checkbox|Off|[Yes]|false|true", "size|radio|M|[S, M, L]|false|false",
                "country|combo|Japan|[France, Germany, Japan]|false|false",
                "color|list|Green|[Red, Green, Blue]|true|false", "auto|text|Fits the box|[]|false|false"), found);
        assertEquals(0, fields.get(0).widgets().get(0).page());
        assertArrayEquals(new double[] {140, 700, 340, 720}, fields.get(0).widgets().get(0).rect());
        assertEquals(3, fields.get(5).widgets().size());
        assertEquals(1, fields.get(8).widgets().get(0).page());
    }

    @Test
    void pdfboxReadsFilledAndFlattened() throws Exception {
        byte[] filled = fill(sample().toBytes());
        try (PDDocument pdf = Loader.loadPDF(filled)) {
            PDAcroForm form = pdf.getDocumentCatalog().getAcroForm();
            Map<String, String> values = new LinkedHashMap<>();
            for (PDField field : form.getFieldTree()) {
                values.put(field.getFullyQualifiedName(), field.getValueAsString());
            }
            assertEquals("Bob Filled", values.get("name"));
            assertEquals("Off", values.get("agree"));
            assertEquals("Yes", values.get("news"));
            assertEquals("L", values.get("size"));
            assertEquals("[Elsewhere]", values.get("country")); // PDFBox lists a choice's values
            assertEquals("[Blue]", values.get("color"));
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            int h = image.getHeight();
            // The list box marks Blue, its third line; the agree box is now empty.
            assertColor(0x99BFDB, image.getRGB(240, h - 402));
            assertColor(0xFFFFFF, image.getRGB(146, h - 536));
        }
        byte[] flat = flatten(filled);
        try (PDDocument pdf = Loader.loadPDF(flat)) {
            assertNull(pdf.getDocumentCatalog().getAcroForm());
            assertTrue(pdf.getPage(0).getAnnotations().isEmpty());
            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("Carol Flat") && text.contains("Elsewhere"), text);
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            int h = image.getHeight();
            assertColor(0x99BFDB, image.getRGB(240, h - 402));
            assertColor(0x000000, image.getRGB(186, h - 506)); // the L radio's dot
        }
    }

    private static void assertColor(int expected, int argb) {
        for (int shift = 0; shift <= 16; shift += 8) {
            int want = expected >> shift & 0xFF;
            int got = argb >> shift & 0xFF;
            assertTrue(Math.abs(want - got) <= 24, String.format("expected %06X, got %06X", expected, argb & 0xFFFFFF));
        }
    }

    /** A form made by PDFBox: its own default appearance, font names and structure. */
    private static byte[] pdfboxForm() throws Exception {
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.LETTER);
            pdf.addPage(page);
            PDAcroForm form = new PDAcroForm(pdf);
            pdf.getDocumentCatalog().setAcroForm(form);
            PDResources resources = new PDResources();
            resources.put(COSName.getPDFName("Helv"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
            form.setDefaultResources(resources);
            form.setDefaultAppearance("/Helv 0 Tf 0 g");
            PDTextField field = new PDTextField(form);
            field.setPartialName("city");
            field.setDefaultAppearance("/Helv 12 Tf 0 0 1 rg");
            PDAnnotationWidget widget = field.getWidgets().get(0);
            widget.setRectangle(new PDRectangle(100, 600, 200, 24));
            widget.setPage(page);
            widget.setPrinted(true);
            page.getAnnotations().add(widget);
            form.getFields().add(field);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pdf.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void fillsAndFlattensAPdfboxForm() throws Exception {
        byte[] source = pdfboxForm();
        Editor editor = new Editor(new PdfReader(source));
        editor.setField("city", "Lyon");
        byte[] filled = editor.toBytes(true);
        try (PDDocument pdf = Loader.loadPDF(filled)) {
            assertEquals("Lyon", pdf.getDocumentCatalog().getAcroForm().getField("city").getValueAsString());
        }
        Editor flattener = new Editor(new PdfReader(filled));
        flattener.flattenFields();
        try (PDDocument pdf = Loader.loadPDF(flattener.toBytes())) {
            assertNull(pdf.getDocumentCatalog().getAcroForm());
            assertTrue(new PDFTextStripper().getText(pdf).contains("Lyon"));
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            boolean blue = false;
            for (int x = 100; x < 140; x++) {
                for (int y = 792 - 624; y < 792 - 600; y++) {
                    int rgb = image.getRGB(x, y) & 0xFFFFFF;
                    blue |= (rgb >> 16 & 0xFF) < 80 && (rgb & 0xFF) > 150;
                }
            }
            assertTrue(blue, "the text is drawn in the field's blue");
        }
    }

    @Test
    void addFieldsToExistingDocument() {
        Document source = new Document();
        source.addPage().drawText("Plain", 72, 700);
        Editor editor = new Editor(new PdfReader(source.toBytes()));
        editor.page(0).addComboBox("pick", 72, 600, 100, 20, List.of("a", "b"), "b");
        editor.page(0).getUnder().addCheckbox("ok", 200, 600, 12, true);
        PdfReader out = new PdfReader(editor.toBytes(true));
        List<String> names = new ArrayList<>();
        for (FormField f : out.getFields()) {
            names.add(f.name() + "=" + f.value());
        }
        assertEquals(List.of("pick=b", "ok=Yes"), names);
        Editor again = new Editor(out);
        assertThrows(IllegalArgumentException.class, () -> again.page(0).addTextField("pick", 0, 0, 10, 10, ""));
        again.page(0).addTextField("late", 0, 0, 10, 10, "");
        again.flattenFields();
        assertThrows(IllegalStateException.class, again::toBytes);
    }

    @Test
    void fillChecks() {
        Editor editor = new Editor(new PdfReader(sample().toBytes()));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("missing", "x"));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("size", true));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("size", "XL"));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("color", "Purple"));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("pin", "12345"));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("name", "中文"));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("name", true));
        editor.setField("size", "Off");
    }

    @Test
    void createChecks() {
        Page page = new Document().addPage();
        page.addTextField("a", 0, 0, 10, 10, "");
        assertThrows(IllegalArgumentException.class, () -> page.addCheckbox("a", 0, 0, 12, false));
        assertThrows(IllegalArgumentException.class, () -> page.addTextField("a.b", 0, 0, 10, 10, ""));
        assertThrows(IllegalArgumentException.class, () -> page.addTextField("", 0, 0, 10, 10, ""));
        assertThrows(IllegalArgumentException.class, () -> page.addTextField("w", 0, 0, 0, 10, ""));
        assertThrows(IllegalArgumentException.class,
                () -> page.addTextField("m", 0, 0, 10, 10, "toolong", new FieldOptions().maxLength(3)));
        assertThrows(IllegalArgumentException.class,
                () -> page.addTextField("f", 0, 0, 10, 10, "", new FieldOptions().font("Arial")));
        assertThrows(IllegalArgumentException.class, () -> page.addTextField("u", 0, 0, 10, 10, "中文"));
        assertThrows(IllegalArgumentException.class, () -> page.addTextField("n", 0, 0, 10, 10, "a\nb"));
        assertThrows(IllegalArgumentException.class,
                () -> page.addRadioGroup("r", List.of(new RadioButton("Off", 0, 0)), null, 12));
        assertThrows(IllegalArgumentException.class, () -> page.addRadioGroup("r",
                List.of(new RadioButton("x", 0, 0), new RadioButton("x", 20, 0)), null, 12));
        assertThrows(IllegalArgumentException.class,
                () -> page.addRadioGroup("r", List.of(new RadioButton("x", 0, 0)), "y", 12));
        assertThrows(IllegalArgumentException.class, () -> page.addListBox("l", 0, 0, 10, 10, List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> page.addComboBox("c", 0, 0, 10, 10, List.of("a"), "b"));
        page.addComboBox("c", 0, 0, 10, 10, List.of("a"), "b", new FieldOptions().editable(true));
        assertEquals(2, page.getFields().size());
    }

    @Test
    void damagedFieldTreesAreBounded() {
        PdfWriter w = new PdfWriter();
        PdfReference pages = w.reserve();
        PdfReference page = w.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 100, 100)));
        w.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        PdfReference loop = w.reserve();
        PdfReference leaf = w.add(new PdfDictionary().put("T", PdfString.text("leaf")).put("FT", new PdfName("Tx")));
        w.set(loop, new PdfDictionary().put("T", PdfString.text("loop")).put("Kids", PdfArray.of(loop, leaf)));
        PdfReference deep = w.add(new PdfDictionary().put("T", PdfString.text("end")).put("FT", new PdfName("Tx")));
        for (int i = 0; i < 200; i++) {
            deep = w.add(new PdfDictionary().put("T", PdfString.text("d")).put("Kids", PdfArray.of(deep)));
        }
        PdfDictionary acro = new PdfDictionary().put("Fields", PdfArray.of(loop, deep, 7, new PdfName("x")));
        byte[] data = w.toBytes(w.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)
                .put("AcroForm", acro)), null);
        List<FormField> fields = new PdfReader(data).getFields();
        assertEquals(1, fields.size());
        assertEquals("loop.leaf", fields.get(0).name());
        assertFalse(fields.get(0).isReadOnly());
    }

    @Test
    void anEmptyFontName() {
        String data = String.join("\n",
                "%PDF-1.7",
                "1 0 obj <</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[4 0 R]>>>> endobj",
                "2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj",
                "3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 99 99]/Annots[4 0 R]>> endobj",
                "4 0 obj <</Subtype/Widget/FT/Tx/T(a)/Rect[9 9 90 30]/DA(/ 12 Tf 0 g)>> endobj",
                "trailer <</Root 1 0 R>>");
        Editor editor = new Editor(new PdfReader(data.getBytes(StandardCharsets.ISO_8859_1)));
        editor.setField("a", "text");
        String filled = new String(editor.toBytes(), StandardCharsets.ISO_8859_1);
        assertTrue(filled.contains("/Font << /Helv "), filled);
        assertTrue(filled.contains("/Helv 12 Tf"), filled);
    }

    @Test
    void manyFieldsAreQuick() {
        Document doc = new Document();
        Page page = doc.addPage();
        long start = System.nanoTime();
        for (int i = 0; i < 2000; i++) {
            page.addTextField("f" + i, 10 + i % 50, 10 + i % 700, 50, 12, "x");
        }
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        for (int i = 0; i < 2000; i += 2) {
            editor.setField("f" + i, "y");
        }
        editor.flattenFields();
        assertTrue(new PdfReader(editor.toBytes()).getFields().isEmpty());
        assertTrue(System.nanoTime() - start < 20_000_000_000L);
    }
}
