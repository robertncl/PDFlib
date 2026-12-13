package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class CompressionTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    static byte[] lzw(byte[] data) {
        return Filters.decode(data, new PdfName("LZWDecode"), null);
    }

    // -- LZWDecode ---------------------------------------------------------

    @Test
    void lzwExampleFromTheStandard() {
        // ISO 32000-1, 7.4.4.2: the codes 256 45 258 258 65 259 66 257, in 9 bits.
        assertArrayEquals(new byte[] {45, 45, 45, 45, 45, 65, 45, 45, 45, 66},
                lzw(java.util.HexFormat.of().parseHex("800B6050220C0C8501")));
    }

    @Test
    void lzwPdf() throws Exception {
        // Page 1: EarlyChange 1, codes up to 11 bits. Page 2: EarlyChange 0 with a PNG
        // predictor. Page 3: the table fills and is cleared.
        PdfReader reader = new PdfReader(TESTDATA.resolve("lzw.pdf"));
        assertFalse(reader.isRepaired());
        Object[][] pages = {{0, "First", 40}, {1, "Second", 30}, {2, "Third", 70}};
        for (Object[] page : pages) {
            List<String> expected = new ArrayList<>();
            for (int i = 1; i <= (int) page[2]; i++) {
                expected.add(page[1] + " line " + i + " of " + page[2]);
            }
            assertEquals(String.join("\n", expected), reader.extractText((int) page[0]));
        }
    }

    @Test
    void lzwAgreesWithPdfBox() throws Exception {
        // PDFBox's encoder, written separately, makes data we decode.
        Random random = new Random(1);
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        for (int i = 0; i < 50; i++) {
            for (int b = 0; b < 256; b++) {
                plain.write(b);
            }
        }
        plain.writeBytes("abcabcabc".repeat(3000).getBytes(StandardCharsets.US_ASCII));
        byte[] noise = new byte[20_000];
        random.nextBytes(noise);
        plain.writeBytes(noise);
        byte[] data = plain.toByteArray();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        FilterFactory.INSTANCE.getFilter(COSName.LZW_DECODE)
                .encode(new ByteArrayInputStream(data), encoded, new COSDictionary(), 0);
        assertArrayEquals(data, lzw(encoded.toByteArray()));
        // ... and PDFBox reads our test file.
        try (PDDocument pdf = Loader.loadPDF(TESTDATA.resolve("lzw.pdf").toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(3);
            stripper.setEndPage(3);
            assertTrue(stripper.getText(pdf).contains("Third line 70 of 70"));
        }
    }

    @Test
    void lzwSizeLimit() throws Exception {
        byte[] zeros = Files.readAllBytes(TESTDATA.resolve("lzw-zeros.bin"));
        assertTrue(zeros.length < 3000);
        assertArrayEquals(new byte[2_000_000], lzw(zeros));
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class,
                () -> Filters.decode(zeros, new PdfName("LZWDecode"), null, 1_000_000));
        assertTrue(e.getMessage().contains("exceeds 1000000 bytes"));
    }

    @Test
    void lzwDamagedData() {
        // A code that is not in the table yet.
        assertThrows(PdfSyntaxException.class, () -> lzw(java.util.HexFormat.of().parseHex("807FC0")));
        // Data that stops without the end code keeps what was decoded: 32 bits hold the whole
        // codes 256, 45 and 258.
        assertArrayEquals(new byte[] {45, 45, 45}, lzw(java.util.HexFormat.of().parseHex("800B6050")));
    }

    // -- writing compressed streams --------------------------------------------

    static Document sample(boolean compress) {
        Document doc = new Document();
        doc.setCompress(compress);
        for (int i = 0; i < 3; i++) {
            Page page = doc.addPage();
            for (int line = 0; line < 40; line++) {
                page.drawText("Page " + (i + 1) + ", line " + (line + 1) + ": the same words again and again",
                        72, 780 - 18 * line);
            }
        }
        return doc;
    }

    @Test
    void documentCompress() {
        byte[] plainBytes = sample(false).toBytes();
        byte[] data = sample(true).toBytes();
        assertTrue(data.length < plainBytes.length / 3);
        PdfReader plain = new PdfReader(plainBytes);
        PdfReader packed = new PdfReader(data);
        for (int i = 0; i < 3; i++) {
            PdfStream stream = (PdfStream) packed.resolve(packed.getPages().get(i).get("Contents"));
            assertEquals(new PdfName("FlateDecode"), stream.getDictionary().get("Filter"));
            assertArrayEquals(plain.decodeStream((PdfStream) plain.resolve(plain.getPages().get(i).get("Contents"))),
                    packed.decodeStream(stream));
            assertEquals(plain.extractText(i), packed.extractText(i));
        }
    }

    @Test
    void compressedDocumentAgreesWithPdfBox() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample(true).toBytes())) {
            assertTrue(new PDFTextStripper().getText(pdf).contains("Page 3, line 40"));
        }
    }

    @Test
    void compressAndEncrypt() {
        Document doc = sample(true);
        doc.encrypt("user", "owner", Permission.ALL);
        PdfReader reader = new PdfReader(doc.toBytes(), "user");
        PdfStream stream = (PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"));
        assertEquals(new PdfName("FlateDecode"), stream.getDictionary().get("Filter"));
        assertTrue(reader.extractText(0).startsWith("Page 1, line 1:"));
    }

    @Test
    void writerCompressesOnlyWhatItShould() {
        PdfWriter writer = new PdfWriter("1.7", true);
        byte[] lines = "0 0 m 100 100 l S\n".repeat(100).getBytes(StandardCharsets.US_ASCII);
        PdfReference big = writer.add(new PdfStream(lines));
        PdfReference tiny = writer.add(new PdfStream("q Q".getBytes(StandardCharsets.US_ASCII))); // would grow
        PdfReference filtered = writer.add(new PdfStream("ÿØ not really a JPEG ".repeat(50)
                .getBytes(StandardCharsets.ISO_8859_1), new PdfDictionary().put("Filter", new PdfName("DCTDecode"))));
        PdfReference metadata = writer.add(new PdfStream("<x:xmpmeta> </x:xmpmeta>".repeat(50)
                .getBytes(StandardCharsets.US_ASCII), new PdfDictionary().put("Type", new PdfName("Metadata"))
                .put("Subtype", new PdfName("XML"))));
        PdfReference empty = writer.add(new PdfStream(new byte[0]));
        PdfReference pages = writer.add(new PdfDictionary().put("Type", new PdfName("Pages"))
                .put("Kids", new PdfArray()).put("Count", 0));
        byte[] data = writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog"))
                .put("Pages", pages)), null);
        PdfReader reader = new PdfReader(data);
        PdfStream bigStream = (PdfStream) reader.get(big);
        assertEquals(new PdfName("FlateDecode"), bigStream.getDictionary().get("Filter"));
        assertArrayEquals(lines, reader.decodeStream(bigStream));
        for (PdfReference ref : new PdfReference[] {tiny, metadata, empty}) {
            assertFalse(((PdfStream) reader.get(ref)).getDictionary().containsKey("Filter"));
        }
        assertEquals(new PdfName("DCTDecode"), ((PdfStream) reader.get(filtered)).getDictionary().get("Filter"));
        // The writer's own objects are left as they were.
        assertFalse(((PdfStream) writer.get(big)).getDictionary().containsKey("Filter"));
        assertArrayEquals(lines, ((PdfStream) writer.get(big)).getData());
    }

    @Test
    void defaultIsUncompressed() throws Exception {
        assertFalse(new PdfWriter().isCompress());
        assertFalse(new Document().isCompress());
        assertFalse(new Assembler().isCompress());
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(DocumentTest.sampleDocument().toBytes());
        assertEquals(DocumentTest.SAMPLE_SHA256, java.util.HexFormat.of().formatHex(hash));
    }

    @Test
    void mergeCompress() throws Exception {
        PdfReader source = new PdfReader(TESTDATA.resolve("classic.pdf"));
        PdfReader plain = new PdfReader(Assembler.merge(List.of(source), null));
        PdfReader packed = new PdfReader(Assembler.merge(List.of(source), null, true));
        PdfStream stream = (PdfStream) packed.resolve(packed.getPages().get(0).get("Contents"));
        assertArrayEquals(plain.decodeStream((PdfStream) plain.resolve(plain.getPages().get(0).get("Contents"))),
                packed.decodeStream(stream));
    }
}
