package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class EditorTaggingTest {

    // Built the same way in the Python and .NET suites.
    private static final String WHOLE_SHA256 = "16bb08844bbd97f3fd254350892b07cc96a2d683124c38ad069549722c9cd1c4";
    private static final String INCREMENTAL_SHA256 = "df267bf89a73bd8cd212aaa67b85ef8c4dccd874f630ff2ddcb3d780c692d496";

    static byte[] taggedDocument() {
        Document doc = new Document();
        doc.setTagged(true);
        doc.addRole("Chapter", "Sect");
        for (int i = 0; i < 3; i++) {
            Page page = doc.addPage();
            try (var chapter = doc.group("Chapter")) {
                try (var h = page.mark("H1")) {
                    page.drawText("Page " + (i + 1), 72, 720, "Helvetica", 20);
                }
                page.drawText("body", 72, 690, "Helvetica", 12);
            }
        }
        return doc.toBytes();
    }

    static byte[] edited(boolean incremental) {
        Editor editor = new Editor(new PdfReader(taggedDocument()));
        editor.setTagged(true);
        editor.addRole("Stamp", "Note");
        EditPage page = editor.page(1);
        try (var chapter = editor.group("Chapter")) {
            try (var stamp = page.mark("Stamp")) {
                page.drawText("added two", 72, 600, "Helvetica", 12);
            }
            try (var figure = page.getUnder().mark("Figure", "background")) {
                page.getUnder().drawRect(0, 0, 100, 100, null, Paint.rgb(0.9, 0.9, 1), 1);
            }
            try (var link = page.mark("Link")) {
                page.drawText("link", 72, 580, "Helvetica", 12);
                page.addLink(72, 577, 30, 12, "https://example.com", "Example");
            }
        }
        editor.page(0).drawText("first page", 72, 600, "Helvetica", 12);
        page.getUnder().addNote(300, 300, "a note");
        EditPage last = editor.page(2);
        last.addTextField("name", 72, 500, 200, 20, "v", new FieldOptions().tooltip("Name"));
        Table table = new Table(1, 1);
        table.addHeaderRow("a", "b");
        table.addRow("1", "2");
        last.drawTable(table, 72, 400, 200);
        return editor.toBytes(incremental);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void sameInEveryLanguage() throws Exception {
        assertEquals(WHOLE_SHA256, sha256(edited(false)));
        assertEquals(INCREMENTAL_SHA256, sha256(edited(true)));
        PdfReader reader = new PdfReader(edited(true));
        assertEquals("Page 1\nbody\nfirst page\nPage 2\nbody\nadded two\nlink\nPage 3\nbody\na\tb\n1\t2",
                reader.structureText(reader.getStructure().get(0)));
    }

    @Test
    void refusals() {
        Document doc = new Document();
        doc.addPage();
        Editor untagged = new Editor(new PdfReader(doc.toBytes()));
        assertThrows(IllegalStateException.class, () -> untagged.setTagged(true));
        assertThrows(IllegalStateException.class, () -> untagged.page(0).mark("P"));
        Editor late = new Editor(new PdfReader(taggedDocument()));
        late.page(0).drawText("x", 1, 1, "Helvetica", 12);
        assertThrows(IllegalStateException.class, () -> late.setTagged(true));
        Editor editor = new Editor(new PdfReader(taggedDocument()));
        editor.setTagged(true);
        assertThrows(IllegalArgumentException.class, () -> editor.addRole("Chapter", "Part"));
        StructureGroup group = editor.group("Sect");
        assertThrows(IllegalStateException.class, editor::toBytes);
        group.close();
        editor.page(0).getUnder().mark("P");
        assertThrows(IllegalStateException.class, editor::toBytes);
    }

    @Test
    void embeddedFontInAFieldAddedUnder() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(java.nio.file.Path.of("..", "testdata", "font.ttf"));
        Editor editor = new Editor(new PdfReader(taggedDocument()));
        editor.page(0).getUnder().addTextField("f", 72, 500, 200, 20, "Hello", new FieldOptions().font(font));
        assertEquals("Hello", new PdfReader(editor.toBytes()).getFields().get(0).value());
    }
}
