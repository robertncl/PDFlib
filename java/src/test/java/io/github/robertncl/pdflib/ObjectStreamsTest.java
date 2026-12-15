package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class ObjectStreamsTest {

    // The sample document with object streams, uncompressed: the same in every language.
    static final String COMPACT_SHA256 = "a1ce64bedb35c9a28a250f42615fe5a42ac4d44d3fdda1c387f7b2f6c6681a29";

    static Document compactSample(boolean compress) {
        Document doc = DocumentTest.sampleDocument();
        doc.setObjectStreams(true);
        doc.setCompress(compress);
        return doc;
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(compactSample(false).toBytes());
        assertEquals(COMPACT_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void readers() throws Exception {
        for (boolean compress : new boolean[] {false, true}) {
            byte[] data = compactSample(compress).toBytes();
            String text = new String(data, StandardCharsets.ISO_8859_1);
            assertFalse(text.contains("\nxref\n") || text.contains("trailer"));
            PdfReader reader = new PdfReader(data);
            assertFalse(reader.isRepaired());
            assertTrue(reader.xrefIsStream);
            assertEquals(new PdfReader(DocumentTest.sampleDocument().toBytes()).extractText(0), reader.extractText(0));
            try (PDDocument pdf = Loader.loadPDF(data)) {
                assertEquals(2, pdf.getNumberOfPages());
                assertEquals("Sample", pdf.getDocumentInformation().getTitle());
                assertTrue(new PDFTextStripper().getText(pdf).startsWith("Hello, world"));
            }
        }
    }

    @Test
    void smaller() {
        Document plain = DocumentTest.sampleDocument();
        plain.setCompress(true);
        assertTrue(compactSample(true).toBytes().length < plain.toBytes().length * 0.8);
    }

    @Test
    void encrypted() throws Exception {
        for (boolean compress : new boolean[] {false, true}) {
            Document doc = compactSample(compress);
            doc.encrypt("user", "owner", Permission.ALL);
            byte[] data = doc.toBytes();
            assertFalse(new String(data, StandardCharsets.ISO_8859_1).contains("Sample"));
            assertTrue(new PdfReader(data, "user").extractText(0).startsWith("Hello, world"));
            try (PDDocument pdf = Loader.loadPDF(data, "user")) {
                assertEquals("Sample", pdf.getDocumentInformation().getTitle());
            }
        }
    }

    @Test
    void manyObjects() throws Exception {
        Document doc = new Document();
        doc.setObjectStreams(true);
        for (int i = 0; i < 2000; i++) {
            doc.addPage().drawText("Page " + (i + 1), 72, 700);
        }
        long start = System.nanoTime();
        byte[] data = doc.toBytes();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        PdfReader reader = new PdfReader(data);
        assertEquals(2000, reader.getPages().size());
        assertEquals("Page 2000", reader.extractText(1999));
        assertEquals(21, new String(data, StandardCharsets.ISO_8859_1).split("/ObjStm", -1).length - 1);
        try (PDDocument pdf = Loader.loadPDF(data)) {
            assertEquals(2000, pdf.getNumberOfPages());
        }
    }

    @Test
    void needsPdf15() {
        assertThrows(IllegalArgumentException.class, () -> new PdfWriter("1.4").setObjectStreams(true));
        assertThrows(IllegalArgumentException.class, () -> new Document("1.4").setObjectStreams(true));
        new PdfWriter("1.5").setObjectStreams(true);
    }

    @Test
    void mergeAndSplit() {
        PdfReader sample = new PdfReader(DocumentTest.sampleDocument().toBytes());
        PdfReader merged = new PdfReader(Assembler.merge(List.of(sample, sample), null, true, true));
        assertEquals(4, merged.getPages().size());
        assertTrue(merged.xrefIsStream);
        List<byte[]> parts = Assembler.split(sample, 1, false, true);
        assertEquals(2, parts.size());
        for (byte[] part : parts) {
            assertTrue(new String(part, StandardCharsets.ISO_8859_1).contains("/ObjStm"));
            assertEquals(1, new PdfReader(part).getPages().size());
        }
    }
}
