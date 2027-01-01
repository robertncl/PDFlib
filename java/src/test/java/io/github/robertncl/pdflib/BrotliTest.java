package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** The BrotliDecode filter (RFC 7932). */
class BrotliTest {

    private static final PdfName BROTLI = new PdfName("BrotliDecode");
    /** Of a page. */
    private static final byte[] CONTENT = HexFormat.of().parseHex(
            "8b16804254202f4631203132205466203130203230205464202842726f746c6920696e206120706167652920546a20455403");
    /** Six rows with PNG's Up filter. */
    private static final byte[] ROWS = HexFormat.of().parseHex("1b1d00f8a50204829d286001");

    @Test
    void sharedCases() throws Exception {
        int cases = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "brotli.txt"))) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            cases++;
            String[] f = line.split("\t");
            byte[] data = HexFormat.of().parseHex(f[0]);
            if (f[1].startsWith("! ")) {
                assertEquals(f[1].substring(2),
                        assertThrows(PdfSyntaxException.class, () -> Filters.decode(data, BROTLI, null), line)
                                .getMessage());
            } else {
                byte[] out = Filters.decode(data, BROTLI, null);
                assertEquals(f[1], out.length + " " + BarcodeTest.sha256(out), line);
            }
        }
        assertTrue(cases > 60);
    }

    @Test
    void inAFile() {
        PdfWriter writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference font = writer.add(new PdfDictionary().put("Type", new PdfName("Font"))
                .put("Subtype", new PdfName("Type1")).put("BaseFont", new PdfName("Helvetica")));
        PdfReference content = writer.add(new PdfStream(CONTENT, new PdfDictionary().put("Filter", BROTLI)));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 200, 50)).put("Contents", content)
                .put("Resources", new PdfDictionary().put("Font", new PdfDictionary().put("F1", font))));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        byte[] data = writer.toBytes(
                writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)), null);
        assertEquals("Brotli in a page", new PdfReader(data).extractText(0));
    }

    @Test
    void predictor() {
        byte[] expected = new byte[24];
        for (int i = 0; i < 24; i++) {
            expected[i] = (byte) (i / 4 + 1);
        }
        assertArrayEquals(expected,
                Filters.decode(ROWS, BROTLI, new PdfDictionary().put("Predictor", 12).put("Columns", 4)));
    }

    @Test
    void limits() {
        assertTrue(assertThrows(PdfSyntaxException.class, () -> Filters.decode(ROWS, BROTLI, null, 29)).getMessage()
                .contains("exceeds 29 bytes"));
        assertEquals(30, Filters.decode(ROWS, BROTLI, null, 30).length);
        assertThrows(PdfUnsupportedException.class,
                () -> Filters.decode(ROWS, BROTLI, new PdfDictionary().put("D", new PdfReference(5, 0))));
    }

    @Test
    void cutOff() {
        byte[] whole = Filters.decode(CONTENT, BROTLI, null);
        int before = 0;
        for (int n = 0; n < CONTENT.length; n++) {
            byte[] part = Filters.decode(Arrays.copyOf(CONTENT, n), BROTLI, null);
            assertArrayEquals(Arrays.copyOf(whole, part.length), part);
            assertTrue(part.length >= before);
            before = part.length;
        }
        assertTrue(before > 40);
    }
}
