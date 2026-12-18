package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class EncryptedEditingTest {

    static final String ENCRYPTED_EDIT_SHA256 = "68c4c4d851fd634a6963476d38deb6eaf45a802ac2e667a1183f630b644cd304";

    private static boolean contains(byte[] data, String text) {
        return new String(data, StandardCharsets.ISO_8859_1).contains(text);
    }

    @ParameterizedTest
    @CsvSource({"rc4-40-r2.pdf, user", "rc4-40.pdf, user", "rc4-128.pdf, user", "aes-128.pdf, user",
        "aes-256.pdf, user", "aes-256-r5.pdf, user", "aes-256-no-user-password.pdf, ''"})
    void editEncryptedFixtures(String name, String password) throws Exception {
        byte[] data = Files.readAllBytes(SecurityTest.TESTDATA.resolve(name));
        for (boolean incremental : new boolean[] {true, false}) {
            Editor editor = new Editor(new PdfReader(data, password));
            editor.page(0).drawText("Edited text", 72, 100);
            editor.page(0).addNote(300, 100, "A secret note");
            editor.getInfo().setTitle("Edited title");
            byte[] out = editor.toBytes(incremental);
            if (incremental) {
                assertArrayEquals(data, Arrays.copyOf(out, data.length));
            }
            assertFalse(contains(out, "Edited text") || contains(out, "secret note") || contains(out, "Edited title"));
            for (String pw : new String[] {password, "owner"}) {
                PdfReader reader = new PdfReader(out, pw);
                assertTrue(reader.extractText(0).contains("Edited text"), name);
                List<Annotation> annotations = reader.getAnnotations(0);
                assertEquals("A secret note", annotations.get(annotations.size() - 1).contents());
                assertEquals("Edited title", ((PdfString) reader.getInfo().get("Title")).toText());
            }
            try (PDDocument pdf = Loader.loadPDF(out, password)) {
                assertTrue(pdf.isEncrypted());
                assertTrue(new PDFTextStripper().getText(pdf).contains("Edited text"), name);
                assertEquals("Edited title", pdf.getDocumentInformation().getTitle());
            }
        }
    }

    static byte[] secretForm(int permissions, boolean objectStreams) {
        Document doc = new Document();
        doc.setObjectStreams(objectStreams);
        Page page = doc.addPage();
        page.drawText("Secret form", 72, 720);
        page.addTextField("name", 72, 650, 200, 20, "Ann");
        page.addCheckbox("ok", 72, 620, 12, false);
        doc.encrypt("user", "owner", permissions);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        IntFunction<byte[]> original = SecurityHandler.randomBytes;
        SecurityHandler.randomBytes = SecurityTest.deterministicRandom();
        byte[] data;
        try {
            data = secretForm(Permission.PRINT | Permission.FILL_FORMS, false);
            Editor owner = new Editor(new PdfReader(data, "owner"));
            owner.page(0).drawText("Approved", 300, 720, "Helvetica", 12, new Color(0, 0.5, 0));
            owner.page(0).addNote(400, 700, "Checked");
            data = owner.toBytes(true);
            Editor user = new Editor(new PdfReader(data, "user"));
            user.setField("name", "Bob");
            user.setField("ok", true);
            data = user.toBytes(true);
        } finally {
            SecurityHandler.randomBytes = original;
        }
        assertEquals(ENCRYPTED_EDIT_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
        PdfReader reader = new PdfReader(data, "user");
        assertEquals("Bob", reader.getFields().get(0).value());
        assertEquals("Yes", reader.getFields().get(1).value());
        assertTrue(reader.extractText(0).contains("Approved"));
    }

    @Test
    void permissions() {
        byte[] data = secretForm(Permission.PRINT | Permission.FILL_FORMS, false);
        PdfReader user = new PdfReader(data, "user");
        List<Consumer<Editor>> refused = List.of(
                e -> e.page(0).drawText("x", 0, 0),
                e -> e.page(0).rotate(90),
                e -> e.getInfo().setTitle("x"),
                Editor::flattenFields,
                e -> e.addLayer("Notes"),
                e -> e.page(0).addNote(0, 0, "x"),
                e -> e.page(0).addLink(0, 0, 10, 10, "https://example.com"),
                e -> e.page(0).addTextField("new", 0, 0, 10, 10, ""));
        for (Consumer<Editor> change : refused) {
            Editor editor = new Editor(user);
            change.accept(editor);
            assertThrows(PdfPermissionException.class, () -> editor.toBytes());
        }
        Editor filler = new Editor(user);
        filler.setField("name", "Bob");
        assertEquals("Bob", new PdfReader(filler.toBytes(true), "owner").getFields().get(0).value());
        Editor owner = new Editor(new PdfReader(data, "owner"));
        owner.page(0).drawText("x", 0, 0);
        owner.flattenFields();
        assertTrue(new PdfReader(owner.toBytes(), "user").getFields().isEmpty());
        Editor printOnly = new Editor(new PdfReader(secretForm(Permission.PRINT, false), "user"));
        printOnly.setField("ok", true);
        assertThrows(PdfPermissionException.class, () -> printOnly.toBytes());
        Editor annotate = new Editor(new PdfReader(secretForm(Permission.ANNOTATE, false), "user"));
        annotate.page(0).addNote(0, 0, "fine");
        annotate.setField("ok", true);
        annotate.toBytes();
    }

    @Test
    void encryptedFileWithObjectStreams() throws Exception {
        byte[] data = secretForm(Permission.ALL, true);
        Editor editor = new Editor(new PdfReader(data, "user"));
        editor.page(0).drawText("More", 72, 600);
        editor.setField("name", "Bob");
        byte[] out = editor.toBytes(true);
        assertArrayEquals(data, Arrays.copyOf(out, data.length));
        PdfReader reader = new PdfReader(out, "owner");
        assertTrue(reader.extractText(0).contains("More"));
        assertEquals("Bob", reader.getFields().get(0).value());
        try (PDDocument pdf = Loader.loadPDF(out, "owner")) {
            assertEquals("Bob", pdf.getDocumentCatalog().getAcroForm().getField("name").getValueAsString());
            assertTrue(new PDFTextStripper().getText(pdf).contains("More"));
        }
    }
}
