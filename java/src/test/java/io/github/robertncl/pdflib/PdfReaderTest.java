package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static io.github.robertncl.pdflib.ParserTest.str;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;

class PdfReaderTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    static PdfReader fixture(String name) throws Exception {
        return new PdfReader(TESTDATA.resolve(name));
    }

    /** Facts about classic.pdf; the Python and .NET suites check the same ones. */
    static void checkClassic(PdfReader reader) {
        assertEquals("1.4", reader.getVersion());
        assertEquals(new PdfName("Catalog"), reader.getCatalog().get("Type"));
        List<PdfDictionary> pages = reader.getPages();
        assertEquals(2, pages.size());
        assertArrayEquals(b("BT /F1 12 Tf (Hi) Tj ET"),
                ((PdfStream) reader.resolve(pages.get(0).get("Contents"))).getData());
        assertEquals(PdfArray.of(0, -0.5, 4.0, 300.25), pages.get(1).get("MediaBox"));
        assertEquals(new PdfInteger(90), pages.get(1).get("Rotate"));

        PdfDictionary info = reader.getInfo();
        assertEquals(str("Strings (nested (parens)) \\ A0x\u00053 splitline"), info.get("Title"));
        assertEquals(str("Hello "), info.get("Subject"));
        assertEquals(str("a\nb"), info.get("Keywords"));
        assertEquals(new PdfName("A Bé"), info.get("Custom"));
        assertEquals(PdfArray.of(true, false, null, new PdfReference(1), -17, 3.25), info.get("Flags"));
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), reader.getObjectNumbers());
    }

    @Test
    void classic() throws Exception {
        PdfReader reader = fixture("classic.pdf");
        checkClassic(reader);
        assertFalse(reader.isRepaired());
        assertFalse(reader.isEncrypted());
    }

    @Test
    void brokenXrefIsRebuilt() throws Exception {
        PdfReader reader = fixture("broken-xref.pdf");
        checkClassic(reader);
        assertTrue(reader.isRepaired());
    }

    @Test
    void missingXrefIsRebuilt() throws Exception {
        PdfReader reader = fixture("no-xref.pdf");
        assertTrue(reader.isRepaired());
        assertEquals(2, reader.getPages().size());
        assertNull(reader.getInfo());
        assertEquals(new PdfName("Catalog"), reader.getCatalog().get("Type"));
    }

    @Test
    void incrementalUpdate() throws Exception {
        PdfReader reader = fixture("incremental.pdf");
        assertFalse(reader.isRepaired());
        assertEquals(1, reader.getPages().size());
        assertEquals(str("Updated"), reader.getInfo().get("Title"));
        assertSame(PdfNull.INSTANCE, reader.get(6));
        assertSame(PdfBoolean.TRUE, ((PdfDictionary) reader.get(8)).get("Added"));
        assertArrayEquals(b("BT /F1 12 Tf (Hi) Tj ET"),
                ((PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"))).getData());
        assertEquals(List.of(1, 2, 3, 4, 5, 7, 8), reader.getObjectNumbers());
    }

    @Test
    void xrefStreamAndObjectStream() throws Exception {
        PdfReader reader = fixture("xref-stream.pdf");
        assertFalse(reader.isRepaired());
        assertEquals("1.5", reader.getVersion());
        List<PdfDictionary> pages = reader.getPages();
        assertEquals(1, pages.size());
        assertEquals(PdfArray.of(0, 0, 595, 842), pages.get(0).get("MediaBox"));
        PdfStream contents = (PdfStream) reader.resolve(pages.get(0).get("Contents"));
        assertArrayEquals(b("0 0 m 595 842 l S"), reader.decodeStream(contents));
        assertEquals(str("XRef stream"), reader.getInfo().get("Title"));
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), reader.getObjectNumbers());
    }

    @Test
    void missingObjectIsNull() throws Exception {
        PdfReader reader = fixture("classic.pdf");
        assertSame(PdfNull.INSTANCE, reader.get(999));
        assertSame(PdfNull.INSTANCE, reader.resolve(new PdfReference(999)));
    }

    @Test
    void sources() throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve("classic.pdf"));
        assertEquals(2, new PdfReader(data).getPages().size());
        assertEquals(2, new PdfReader(new ByteArrayInputStream(data)).getPages().size());
    }

    @Test
    void notAPdf() {
        assertThrows(PdfSyntaxException.class, () -> new PdfReader(b("hello world")));
    }

    @Test
    void pageTreeCycleIsIgnored() {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages"))
                .put("Kids", PdfArray.of(page, pages)).put("Count", 1));
        PdfReference root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages));
        assertEquals(1, new PdfReader(writer.toBytes(root, null)).getPages().size());
    }

    @Test
    void roundTripThroughWriter() {
        PdfWriter writer = new PdfWriter("1.6");
        PdfReference pages = writer.reserve();
        PdfReference content = writer.add(new PdfStream(b("0 0 m 10 10 l S"),
                new PdfDictionary().put("Custom", PdfString.text("Ünïcödé"))));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 612.5, 792)).put("Contents", content));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page)).put("Count", 1));
        PdfReference root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages));
        PdfReference info = writer.add(new PdfDictionary().put("Title", str("a(b)c\\d\n")).put("Odd", new PdfName("lime Green")));
        byte[] original = writer.toBytes(root, info);

        PdfReader reader = new PdfReader(original);
        assertFalse(reader.isRepaired());
        assertEquals("1.6", reader.getVersion());
        assertEquals(writer.get(page), reader.get(page));
        assertEquals(writer.get(content), reader.get(content));
        assertEquals(writer.get(info), reader.getInfo());
        // Writing what was read gives the same bytes again.
        PdfWriter copy = new PdfWriter("1.6");
        for (int number : reader.getObjectNumbers()) {
            copy.add(reader.get(number));
        }
        assertArrayEquals(original, copy.toBytes(root, info));
    }

    /** Reads a file PDFBox wrote with its default compression: an xref stream and object streams. */
    @Test
    void readsPdfBoxOutput() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(new PDRectangle(300, 400)));
            doc.addPage(new PDPage(new PDRectangle(500, 600)));
            doc.getDocumentInformation().setTitle("From PDFBox");
            doc.save(out);
        }
        PdfReader reader = new PdfReader(out.toByteArray());
        assertFalse(reader.isRepaired());
        assertEquals(new PdfName("XRef"), reader.getTrailer().get("Type")); // PDFBox wrote an xref stream
        List<PdfDictionary> pages = reader.getPages();
        assertEquals(2, pages.size());
        assertEquals(PdfArray.of(0.0, 0.0, 300.0, 400.0), normalize((PdfArray) pages.get(0).get("MediaBox")));
        assertEquals(PdfArray.of(0.0, 0.0, 500.0, 600.0), normalize((PdfArray) pages.get(1).get("MediaBox")));
        assertEquals(str("From PDFBox"), reader.getInfo().get("Title"));
    }

    private static PdfArray normalize(PdfArray numbers) {
        PdfArray out = new PdfArray();
        for (PdfObject n : numbers) {
            out.add(n instanceof PdfInteger ? (double) ((PdfInteger) n).getValue() : ((PdfReal) n).getValue());
        }
        return out;
    }

    @Test
    void longLengthChainDoesNotOverflowTheStack() throws Exception {
        // Each stream's /Length refers to the next stream, 2000 deep.
        PdfReader reader = fixture("length-chain.pdf");
        PdfStream content = (PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"));
        assertArrayEquals(b("q Q"), content.getData());
        for (int number : reader.getObjectNumbers()) {
            reader.get(number);
        }
    }

    @Test
    void xrefStreamCannotClaimMoreObjectsThanTheFileHolds() throws Exception {
        // A cross-reference stream of about a hundred bytes claims 50 million objects.
        PdfReader reader = fixture("xref-stream-bomb.pdf");
        assertTrue(reader.isRepaired());
        assertEquals(1, reader.getPages().size());
        assertTrue(reader.getObjectNumbers().size() < 10);
    }

    @Test
    void decodedObjectStreamsAreKeptWithinABudget() throws Exception {
        // Three object streams decode to 30 MB each; object 13 is in the first one again.
        PdfReader reader = fixture("object-stream-cache.pdf");
        assertFalse(reader.isRepaired());
        assertEquals(str("s1"), reader.get(10));
        assertEquals(str("s2"), reader.get(11));
        assertEquals(str("s3"), reader.get(12));
        assertEquals(str("s4"), reader.get(13));
        // Its stream claims a billion objects.
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> reader.get(14));
        assertTrue(e.getMessage().contains("more objects than the file"));
    }

    static byte[] classicXref(String... objects) {
        StringBuilder out = new StringBuilder("%PDF-1.7\n");
        List<Integer> offsets = new java.util.ArrayList<>();
        for (int i = 0; i < objects.length; i++) {
            offsets.add(out.length());
            out.append(i + 1).append(" 0 obj\n").append(objects[i]).append("\nendobj\n");
        }
        int xref = out.length();
        out.append("xref\n0 ").append(objects.length + 1).append("\n0000000000 65535 f\r\n");
        for (int offset : offsets) {
            out.append(String.format(Locale.ROOT, "%010d 00000 n\r\n", offset));
        }
        out.append("trailer\n<< /Size ").append(objects.length + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        return b(out.toString());
    }

    @Test
    void damagedObjectDoesNotSpillIntoTheNext() {
        // Object 2 is an unterminated string; object 3 follows it and must still read.
        PdfReader reader = new PdfReader(classicXref("<< /Type /Catalog /Pages 4 0 R >>", "(unterminated",
                "(three)", "<< /Type /Pages /Kids [] /Count 0 >>"));
        assertEquals(new PdfString(b("three")), reader.get(3));
        assertThrows(PdfSyntaxException.class, () -> reader.get(2));
    }

    @Test
    void repairingManyOverlappingObjectsTakesLinearTime() {
        // Each object opens a string that never closes, so without bounds every object would be
        // read to the end of the file: quadratic.
        StringBuilder text = new StringBuilder("%PDF-1.7\n");
        for (int i = 1; i <= 20000; i++) {
            text.append(i).append(" 0 obj (\n");
        }
        long started = System.nanoTime();
        assertThrows(PdfSyntaxException.class, () -> new PdfReader(b(text.toString())));
        assertTrue(System.nanoTime() - started < 10_000_000_000L);
    }

    @Test
    void pagesAreFoundOnce() throws Exception {
        PdfReader reader = fixture("classic.pdf");
        List<PdfDictionary> first = reader.getPages();
        assertEquals(first, reader.getPages());
        first.clear();
        assertEquals(2, reader.getPages().size());
    }

    @Test
    void pagesStayTheSameWhenALaterReadRepairsTheFile() {
        // The cross-reference table points object 2 (the page tree, two pages) at its first
        // definition and object 5 (a content stream) at the wrong place. Reading object 5 rebuilds
        // the table, where the later definition of object 2, with one page, wins. Page numbers
        // given out before that must still work.
        StringBuilder file = new StringBuilder("%PDF-1.7\n");
        int[] offsets = new int[6];
        String[][] objects = {
            {"1", "<< /Type /Catalog /Pages 2 0 R >>"},
            {"2", "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>"},
            {"3", "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R >>"},
            {"4", "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>"},
            {"5", "<< /Length 0 >>\nstream\n\nendstream"},
            {"2", "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"},
        };
        for (String[] object : objects) {
            int number = Integer.parseInt(object[0]);
            if (offsets[number] == 0) {
                offsets[number] = file.length();
            }
            file.append(number).append(" 0 obj\n").append(object[1]).append("\nendobj\n");
        }
        offsets[5] = offsets[1];
        int xref = file.length();
        file.append("xref\n0 6\n0000000000 65535 f\r\n");
        for (int number = 1; number < 6; number++) {
            file.append(String.format(Locale.ROOT, "%010d 00000 n\r\n", offsets[number]));
        }
        file.append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        PdfReader reader = new PdfReader(b(file.toString()));
        assertEquals(2, reader.getPages().size());
        assertFalse(reader.isRepaired());
        assertEquals("", reader.extractText(0));
        assertTrue(reader.isRepaired());
        assertEquals(2, reader.getPages().size());
        assertEquals("", reader.extractText(1));
    }

    @Test
    void perPageCallsOnManyPagesAreQuick() {
        // Each call used to copy the whole page list, so a loop over the pages took quadratic time: one
        // file took many times as long as the same pages in 20 files. How fast the machine is does not matter.
        byte[] part = emptyPages(1000);
        long[] parts = new long[3];
        for (int i = 0; i < 20; i++) {
            long[] times = perPageCalls(part, 1000);
            for (int k = 0; k < 3; k++) {
                parts[k] += times[k];
            }
        }
        long[] whole = perPageCalls(emptyPages(20_000), 20_000);
        for (int k = 0; k < 3; k++) {
            assertTrue(whole[k] < 3 * parts[k] + 400_000_000L, whole[k] + " ns for one file, " + parts[k] + " for 20");
        }
    }

    private static byte[] emptyPages(int count) {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfArray kids = new PdfArray();
        for (int i = 0; i < count; i++) {
            kids.add(writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                    .put("MediaBox", PdfArray.of(0, 0, 10, 10))));
        }
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", kids).put("Count", kids.size()));
        return writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)), null);
    }

    /** The nanoseconds that the reader, the editor and the assembler take for all pages, one by one. */
    private static long[] perPageCalls(byte[] data, int count) {
        PdfReader reader = new PdfReader(data);
        assertEquals(count, reader.getPages().size());
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            assertTrue(reader.getAnnotations(i).isEmpty());
            assertTrue(reader.getImages(i).isEmpty());
        }
        assertTrue(reader.getFields().isEmpty());
        long read = System.nanoTime();
        Editor editor = new Editor(new PdfReader(data));
        for (int i = 0; i < count; i++) {
            editor.page(i);
        }
        long edited = System.nanoTime();
        Assembler out = new Assembler();
        for (int i = 0; i < count; i++) {
            out.addPages(reader, i);
        }
        return new long[] {read - start, edited - read, System.nanoTime() - edited};
    }
}
