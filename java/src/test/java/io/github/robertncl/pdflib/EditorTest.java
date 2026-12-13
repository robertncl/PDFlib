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
        {"classic.pdf", false, "bdb13fab12a2214b445cdf37824e1734148d812e2e03ff6e71566bf175ee3c40"},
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
        PdfDictionary pagesNode = (PdfDictionary) reader.resolve(reader.getCatalog().get("Pages"));
        PdfDictionary pagesBefore = (PdfDictionary) before.resolve(before.getCatalog().get("Pages"));
        assertEquals(pagesBefore.get("Resources"), pagesNode.get("Resources"));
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
        assertThrows(PdfUnsupportedException.class, () -> new Editor(new PdfReader(read("aes-256.pdf"), "user")));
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
