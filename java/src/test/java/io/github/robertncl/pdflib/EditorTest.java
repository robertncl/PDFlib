package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class EditorTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    static byte[] read(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name));
    }

    /** Built the same way in the Python and .NET suites; see the hashes below. */
    static Editor edited(String name) throws Exception {
        Editor editor = new Editor(new PdfReader(read(name)));
        EditPage page = editor.page(0);
        page.drawText("DRAFT", 150, 400, "Helvetica-Bold", 60, new Color(1, 0, 0));
        page.getUnder().drawRect(36, 36, 100, 50, null, new Color(0.9, 0.9, 0.9), 1);
        page.rotate(90);
        page.addLink(36, 36, 100, 50, "https://example.com/edited");
        if (editor.getPageCount() > 1) {
            page.addPageLink(150, 400, 200, 60, editor.page(1), 700.0);
        }
        editor.getInfo().setTitle("Edited");
        return editor;
    }

    // The same edits must produce these exact bytes in every language.
    static final Object[][] EDITED_SHA256 = {
        {"classic.pdf", false, "cc119bc06008a922a5001551fa5c9f10784b49904be05d54d7d60c6cebade683"},
        {"classic.pdf", true, "9835a8416b228bf60964cc01879970968b5ca6f5346e8e13ab981199dea97a5c"},
        {"xref-stream.pdf", true, "154c0352883b1fa1d137cac232bc5e5fe343415b88dc328cbe3aabad3e5fd238"},
    };

    @Test
    void editsAreIdenticalAcrossLanguages() throws Exception {
        for (Object[] row : EDITED_SHA256) {
            byte[] data = edited((String) row[0]).toBytes((Boolean) row[1]);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            assertEquals(row[2], HexFormat.of().formatHex(hash), row[0] + " " + row[1]);
        }
    }

    @Test
    void edits() throws Exception {
        for (boolean incremental : new boolean[] {false, true}) {
            byte[] original = read("classic.pdf");
            PdfReader before = new PdfReader(original);
            byte[] data = edited("classic.pdf").toBytes(incremental);
            if (incremental) { // earlier versions (and signatures) stay intact
                assertArrayEquals(original, Arrays.copyOf(data, original.length));
            }
            PdfReader reader = new PdfReader(data);
            assertFalse(reader.isRepaired());
            assertEquals(2, reader.getPages().size());
            PdfDictionary page = reader.getPages().get(0);
            assertEquals(new PdfInteger(90), page.get("Rotate"));
            assertEquals("Edited", ((PdfString) reader.getInfo().get("Title")).toText());
            // The old text is still there, and the new text is on top.
            assertTrue(reader.extractText(0).startsWith(before.extractText(0)));
            TextChunk chunk = reader.extractChunks(0).stream().filter(c -> c.text().equals("DRAFT")).findFirst().get();
            assertEquals(List.of(150.0, 400.0, 60.0), List.of(chunk.x(), chunk.y(), chunk.size()));
            PdfArray annots = (PdfArray) page.get("Annots");
            PdfDictionary uri = (PdfDictionary) reader.resolve(annots.get(0));
            assertEquals(new PdfString(b("https://example.com/edited")), ((PdfDictionary) uri.get("A")).get("URI"));
            PdfDictionary link = (PdfDictionary) reader.resolve(annots.get(1));
            assertEquals(reader.getPageReferences().get(1), ((PdfArray) link.get("Dest")).get(0));
            // The second page is as it was.
            assertEquals(before.getPages().get(1).entries().keySet(), reader.getPages().get(1).entries().keySet());
            assertEquals(before.extractText(1), reader.extractText(1));
        }
    }

    @Test
    void incrementalXrefStream() throws Exception {
        byte[] original = read("xref-stream.pdf");
        byte[] data = edited("xref-stream.pdf").toBytes(true);
        assertArrayEquals(original, Arrays.copyOf(data, original.length));
        PdfReader reader = new PdfReader(data);
        assertFalse(reader.isRepaired());
        assertTrue(reader.xrefIsStream);
        assertEquals(new PdfInteger(90), reader.getPages().get(0).get("Rotate"));
        assertTrue(reader.extractText(0).contains("DRAFT"));
    }

    @Test
    void agreesWithPdfBox() throws Exception {
        // PDFBox, written separately, reads the edited files.
        for (Object[] row : EDITED_SHA256) {
            try (PDDocument pdf = Loader.loadPDF(edited((String) row[0]).toBytes((Boolean) row[1]))) {
                assertEquals(90, pdf.getPage(0).getRotation());
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setEndPage(1);
                // The page is turned, so PDFBox lays the word out a letter per line.
                assertTrue(stripper.getText(pdf).replaceAll("\\s", "").contains("DRAFT"));
                assertEquals("Edited", pdf.getDocumentInformation().getTitle());
            }
        }
    }

    @Test
    void wholeDropsUnusedObjects() throws Exception {
        PdfReader before = new PdfReader(read("incremental.pdf"));
        byte[] data = new Editor(before).toBytes();
        PdfReader reader = new PdfReader(data);
        assertTrue(data.length < read("incremental.pdf").length);
        assertEquals(before.extractText(0), reader.extractText(0));
    }

    @Test
    void inheritedAndSharedResources() throws Exception {
        // text.pdf: page 2 has no Resources of its own; its fonts come from the page tree.
        PdfReader before = new PdfReader(read("text.pdf"));
        Editor editor = new Editor(before);
        editor.page(1).drawText("Stamped", 72, 100);
        PdfReader reader = new PdfReader(editor.toBytes());
        assertEquals("Second page\nStamped", reader.extractText(1));
        assertEquals(before.extractText(0), reader.extractText(0));
        assertFalse(before.getPages().get(1).containsKey("Resources"));
        assertTrue(reader.getPages().get(1).containsKey("Resources"));
        // The page tree keeps its resources (the file is numbered anew, so compare what they hold).
        PdfDictionary fonts = fonts(reader);
        PdfDictionary fontsBefore = fonts(before);
        assertEquals(fontsBefore.entries().keySet(), fonts.entries().keySet());
        for (String name : fonts.entries().keySet()) {
            assertEquals(before.resolve(fontsBefore.get(name)), reader.resolve(fonts.get(name)));
        }
    }

    private static PdfDictionary fonts(PdfReader reader) {
        PdfDictionary pages = (PdfDictionary) reader.resolve(reader.getCatalog().get("Pages"));
        return (PdfDictionary) reader.resolve(((PdfDictionary) reader.resolve(pages.get("Resources"))).get("Font"));
    }

    @Test
    void wholeFileIsNumberedAnew() {
        // A hostile Size (or sparse numbers) must not inflate the cross-reference table.
        Document doc = new Document();
        doc.addPage();
        byte[] data = replace(doc.toBytes(), "/Size 5", "/Size 2000000000");
        Editor editor = new Editor(new PdfReader(data));
        editor.page(0).drawText("Hi", 10, 10);
        byte[] out = editor.toBytes();
        assertTrue(out.length < 4000);
        PdfReader reader = new PdfReader(out);
        assertFalse(reader.isRepaired());
        List<Integer> numbers = reader.getObjectNumbers();
        assertEquals(numbers.size(), numbers.get(numbers.size() - 1));
        assertEquals("Hi", reader.extractText(0));
        // An update must stay above Size, and there is no room above this one.
        Editor full = new Editor(new PdfReader(replace(doc.toBytes(), "/Size 5", "/Size 2147483647")));
        full.page(0).drawText("Hi", 10, 10);
        assertThrows(PdfSyntaxException.class, () -> full.toBytes(true));
        assertEquals("Hi", new PdfReader(full.toBytes()).extractText(0));
    }

    @Test
    void referenceToAMissingObjectStaysNull() {
        // The page's resources refer to object 6, which does not exist: a null (7.3.10) that new
        // objects must not take the place of, and whose number saving whole must not trip over.
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference contents = writer.add(new PdfStream(new byte[0]));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 200, 200)).put("Contents", contents)
                .put("Resources", new PdfDictionary().put("Extra", new PdfReference(6, 0))));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        byte[] data = writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog"))
                .put("Pages", pages)), null);
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(data));
            editor.page(0).drawText("Hi", 10, 10);
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            PdfDictionary resources = (PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"));
            assertEquals(PdfNull.INSTANCE, reader.resolve(resources.get("Extra")));
        }
    }

    private static byte[] replace(byte[] data, String from, String to) {
        String text = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(text.contains(from));
        return text.replaceFirst(java.util.regex.Pattern.quote(from), to).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    @Test
    void namesDoNotClashAndStateDoesNotLeak() {
        PdfWriter writer = new PdfWriter();
        PdfReference form = writer.add(new PdfStream(new byte[0], new PdfDictionary().put("Type", new PdfName("XObject"))
                .put("Subtype", new PdfName("Form")).put("BBox", PdfArray.of(0, 0, 1, 1))));
        PdfReference pages = writer.reserve();
        // The page's content moves the origin and never restores it; it already uses /Over1.
        PdfReference contents = writer.add(new PdfStream(b("1 0 0 1 50 50 cm 0 1 0 rg /Over1 Do")));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 200, 200)).put("Contents", contents)
                .put("Resources", new PdfDictionary().put("XObject", new PdfDictionary().put("Over1", form))));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        byte[] data = writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog"))
                .put("Pages", pages)), null);
        Editor editor = new Editor(new PdfReader(data));
        editor.page(0).drawText("Mark", 10, 20);
        PdfReader reader = new PdfReader(editor.toBytes());
        PdfDictionary xobjects = (PdfDictionary) ((PdfDictionary) reader.getPages().get(0).get("Resources")).get("XObject");
        assertEquals(List.of("Over1", "Over2"), new ArrayList<>(xobjects.entries().keySet()));
        TextChunk chunk = reader.extractChunks(0).get(0);
        assertEquals(List.of("Mark", 10.0, 20.0), List.of(chunk.text(), chunk.x(), chunk.y()));
    }

    @Test
    void rotation() throws Exception {
        Editor editor = new Editor(new PdfReader(read("classic.pdf")));
        EditPage page = editor.page(0);
        assertEquals(0, page.getRotation());
        page.rotate(-90);
        assertEquals(270, page.getRotation());
        page.rotate(180);
        assertEquals(90, page.getRotation());
        assertThrows(IllegalArgumentException.class, () -> page.rotate(45));
        assertEquals(new PdfInteger(90), new PdfReader(editor.toBytes()).getPages().get(0).get("Rotate"));
    }

    @Test
    void checks() throws Exception {
        Editor editor = new Editor(new PdfReader(read("classic.pdf")));
        Editor other = new Editor(new PdfReader(read("classic.pdf")));
        assertThrows(IndexOutOfBoundsException.class, () -> editor.page(2));
        assertThrows(IllegalArgumentException.class, () -> editor.page(0).addPageLink(0, 0, 10, 10, other.page(1)));
    }

    @Test
    void damagedFileIsSavedWhole() throws Exception {
        Editor editor = new Editor(new PdfReader(read("broken-xref.pdf")));
        editor.page(0).rotate(90);
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> editor.toBytes(true));
        assertTrue(e.getMessage().contains("save it whole"));
        PdfReader reader = new PdfReader(editor.toBytes());
        assertFalse(reader.isRepaired());
        assertEquals(new PdfInteger(90), reader.getPages().get(0).get("Rotate"));
    }

    @Test
    void noChanges() throws Exception {
        byte[] original = read("classic.pdf");
        byte[] data = new Editor(new PdfReader(original)).toBytes(true);
        assertArrayEquals(original, Arrays.copyOf(data, original.length));
        assertEquals(new PdfReader(original).extractText(0), new PdfReader(data).extractText(0));
    }

    @Test
    void largeDocumentIsQuick() {
        Document doc = new Document();
        for (int i = 0; i < 2000; i++) {
            doc.addPage().drawText("Page " + (i + 1), 72, 700);
        }
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.page(1999).drawText("Last", 72, 600);
        long start = System.nanoTime();
        byte[] whole = editor.toBytes();
        byte[] update = editor.toBytes(true);
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        for (byte[] data : List.of(whole, update)) {
            assertEquals("Page 2000\nLast", new PdfReader(data).extractText(1999));
        }
    }
}
