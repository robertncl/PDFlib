package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;

class FormFontsTest {

    private static final Path DATA = Path.of("..", "testdata");

    // Built the same way in the Python and .NET suites.
    private static final String FORM_SHA256 = "529fa576912c8adf77d9ba5f4242487be4f5eb23113fb23867740fe6909314c4";
    private static final String FILLED_SHA256 = "1633ea501a41d7844b8dd25e46b12d876f5d06da49bd76f637db2057c30d6401";

    private static byte[] sample() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        TrueTypeFont kerned = TrueTypeFont.open(DATA.resolve("font-kern.ttf"));
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setPdfA("2A");
        doc.setLanguage("en");
        doc.getInfo().setTitle("Form");
        Page page = doc.addPage();
        page.addTextField("name", 72, 700, 200, 20, "Привет 中文", options(font, "Your name"));
        page.addTextField("notes", 72, 640, 60, 50, "Hello world\nHello",
                options(font, "Notes").size(10).multiline(true).align(Page.Align.RIGHT));
        page.addTextField("fixed", 72, 600, 200, 20, "AVAV", options(kerned, "Fixed").size(0).readOnly(true));
        page.addTextField("secret", 72, 570, 200, 20, "", options(font, "Secret").password(true));
        page.addComboBox("greeting", 72, 540, 100, 18, List.of("Hello", "Привет"), "Привет",
                options(font, "Greeting").editable(true));
        page.addListBox("word", 72, 480, 100, 40, List.of("Hello", "world"), "world", options(font, "Word"));
        page.addCheckbox("agree", 72, 450, 12, true, new FieldOptions().tooltip("I agree"));
        page.addRadioGroup("size", List.of(new RadioButton("S", 72, 420), new RadioButton("L", 100, 420)), "L", 12,
                new FieldOptions().tooltip("Size"));
        page.addFreeText(300, 700, 100, 40, "Hello world\n中文", font, 12, Color.BLACK, null, Page.Align.CENTER, null,
                null);
        page.addStamp(300, 640, 100, 30, "Hello", new Color(0.8, 0, 0), font, null, null);
        return doc.toBytes();
    }

    private static FieldOptions options(TrueTypeFont font, String tooltip) {
        return new FieldOptions().font(font).tooltip(tooltip);
    }

    private static byte[] fill(byte[] data) throws Exception {
        Editor editor = new Editor(new PdfReader(data));
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        editor.setField("name", "Hello 中", font);
        editor.setField("notes", "中文 中文\n!", font);
        editor.setField("word", "Hello", font);
        editor.setField("agree", false);
        return editor.toBytes();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(FORM_SHA256, sha256(sample()));
        assertEquals(FILLED_SHA256, sha256(fill(sample())));
    }

    /** PDFBox finds the embedded font through the default appearance, and sets the field with it. */
    @Test
    void pdfboxUsesTheFont() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            var form = pdf.getDocumentCatalog().getAcroForm();
            assertEquals("Your name", form.getField("name").getAlternateFieldName());
            assertTrue(form.getDefaultResources().getFont(org.apache.pdfbox.cos.COSName.getPDFName("Emb")).isEmbedded());
            assertEquals("Привет 中文", form.getField("name").getValueAsString());
        }
    }

    @Test
    void whatIsRefused() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        Page page = new Document().addPage();
        assertThrows(IllegalArgumentException.class,
                () -> page.addTextField("a", 1, 1, 99, 20, "Q", new FieldOptions().font(font)));
        Editor editor = new Editor(new PdfReader(sample()));
        assertThrows(IllegalArgumentException.class, () -> editor.setField("agree", "Yes", font));
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Form");
        doc.addPage().addTextField("a", 1, 1, 99, 20, "", new FieldOptions().font(font));
        assertTrue(assertThrows(IllegalStateException.class, doc::toBytes).getMessage().contains("tooltip"));
    }
}
