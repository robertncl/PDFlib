package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;

class FiltersTest {

    static byte[] zlib(byte[] data) {
        Deflater deflater = new Deflater();
        deflater.setInput(data);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        return out.toByteArray();
    }

    static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    static byte[] run(byte[] data, String... names) {
        PdfObject filters = names.length == 1 ? new PdfName(names[0]) : new PdfArray();
        if (names.length > 1) {
            for (String name : names) {
                ((PdfArray) filters).add(new PdfName(name));
            }
        }
        return Filters.decode(data, filters, null);
    }

    static PdfDictionary parms(Object... keyValues) {
        PdfDictionary d = new PdfDictionary();
        for (int i = 0; i < keyValues.length; i += 2) {
            d.put((String) keyValues[i], keyValues[i + 1]);
        }
        return d;
    }

    @Test
    void noFilter() {
        assertArrayEquals(b("raw"), Filters.decode(b("raw"), null, null));
    }

    @Test
    void flate() {
        assertArrayEquals(b("hello hello hello"), run(zlib(b("hello hello hello")), "FlateDecode"));
        assertArrayEquals(b("abc"), run(zlib(b("abc")), "Fl"));
        assertThrows(PdfSyntaxException.class, () -> run(b("not zlib data"), "FlateDecode"));
    }

    @Test
    void flateWithAPresetDictionaryIsAnError() {
        // The header's FDICT bit asks for a dictionary, which PDF does not define.
        byte[] data = {0x78, 0x3f, 0x33, 0x50, 0x30, 0x50, 0x00};
        assertThrows(PdfSyntaxException.class, () -> run(data, "FlateDecode"));
    }

    @Test
    void truncatedFlateGivesWhatDecoded() {
        byte[] original = b("0123456789".repeat(200));
        byte[] packed = zlib(original);
        byte[] result = run(java.util.Arrays.copyOf(packed, packed.length - 20), "FlateDecode");
        org.junit.jupiter.api.Assertions.assertTrue(result.length > 0 && result.length < original.length);
        assertArrayEquals(java.util.Arrays.copyOf(original, result.length), result);
    }

    @Test
    void asciiHex() {
        assertArrayEquals(b("Hello"), run(b("48 65 6c6C 6f>"), "ASCIIHexDecode"));
        assertArrayEquals(bytes(0x70), run(b("7>"), "AHx"));
        assertArrayEquals(new byte[0], run(new byte[0], "ASCIIHexDecode"));
        assertThrows(PdfSyntaxException.class, () -> run(b("4X>"), "ASCIIHexDecode"));
    }

    @Test
    void ascii85() {
        assertArrayEquals(b("Man is distinguished"), run(b("9jqo^BlbD-BleB1DJ+*+F(f,q~>"), "ASCII85Decode"));
        assertArrayEquals(b("\0\0\0\0abc"), run(b("z@:E^~>"), "A85"));
        assertArrayEquals(b("Man "), run(b("<~9jqo^~>"), "ASCII85Decode"));
        assertArrayEquals(b("Man "), run(b("9jq o^\n~>"), "ASCII85Decode"));
        assertArrayEquals(new byte[0], run(b("~>"), "ASCII85Decode"));
        assertThrows(PdfSyntaxException.class, () -> run(b("9jqo^v~>"), "ASCII85Decode"));
    }

    @Test
    void runLength() {
        byte[] data = bytes(1, 'a', 'b', 253, 'z', 128, 'i', 'g');
        assertArrayEquals(b("abzzzz"), run(data, "RunLengthDecode"));
    }

    @Test
    void filterChain() {
        StringBuilder hex = new StringBuilder();
        for (byte x : zlib(b("chained"))) {
            hex.append(String.format("%02x", x & 0xFF));
        }
        assertArrayEquals(b("chained"), run(b(hex + ">"), "ASCIIHexDecode", "FlateDecode"));
    }

    @Test
    void unsupportedFilters() {
        for (String name : new String[] {"DCTDecode", "JPXDecode", "JBIG2Decode"}) {
            assertThrows(PdfUnsupportedException.class, () -> run(new byte[0], name));
        }
    }

    @Test
    void cryptFilterPassesDataThrough() {
        // The reader decrypts before decoding, so Crypt has nothing left to do.
        assertArrayEquals(b("already decrypted"), run(b("already decrypted"), "Crypt"));
    }

    @Test
    void pngPredictors() {
        // Two rows of three bytes, one row per PNG filter type (shared vectors).
        PdfDictionary p = parms("Predictor", 12, "Columns", 3);
        byte[] expected = bytes(1, 2, 3, 4, 5, 6);
        assertArrayEquals(expected, Filters.applyPredictor(bytes(0, 1, 2, 3, 0, 4, 5, 6), p));
        assertArrayEquals(expected, Filters.applyPredictor(bytes(1, 1, 1, 1, 1, 4, 1, 1), p));
        assertArrayEquals(expected, Filters.applyPredictor(bytes(2, 1, 2, 3, 2, 3, 3, 3), p));
        assertArrayEquals(bytes(2, 4, 5, 5, 7, 8), Filters.applyPredictor(bytes(3, 2, 3, 3, 3, 4, 3, 2), p));
        assertArrayEquals(expected, Filters.applyPredictor(bytes(4, 1, 1, 1, 4, 3, 1, 1), p));
    }

    @Test
    void pngPaethWithMultibytePixels() {
        assertArrayEquals(bytes(10, 20, 11, 21, 15, 25, 20, 30), Filters.applyPredictor(
                bytes(4, 10, 20, 1, 1, 4, 5, 5, 5, 5), parms("Predictor", 15, "Colors", 2, "Columns", 2)));
    }

    @Test
    void tiffPredictor() {
        assertArrayEquals(bytes(10, 20, 11, 21, 5, 5, 7, 7), Filters.applyPredictor(
                bytes(10, 20, 1, 1, 5, 5, 2, 2), parms("Predictor", 2, "Colors", 2, "Columns", 2)));
    }

    @Test
    void predictorThroughFlate() {
        assertArrayEquals(bytes(1, 2, 3, 4, 5, 6), Filters.decode(zlib(bytes(2, 1, 2, 3, 2, 3, 3, 3)),
                new PdfName("FlateDecode"), parms("Predictor", 12, "Columns", 3)));
    }

    @Test
    void badPngFilterType() {
        assertThrows(PdfSyntaxException.class,
                () -> Filters.applyPredictor(bytes(7, 0, 0, 0), parms("Predictor", 12, "Columns", 3)));
    }

    @Test
    void flateOutputIsCapped() {
        byte[] bomb = zlib(new byte[1 << 20]); // about 1 KB that inflates to 1 MiB
        assertEquals(1 << 20, Filters.decode(bomb, new PdfName("FlateDecode"), null, 1 << 20).length);
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class,
                () -> Filters.decode(bomb, new PdfName("FlateDecode"), null, (1 << 20) - 1));
        assertTrue(e.getMessage().contains("exceeds"));
    }

    @Test
    void everyFilterInAChainIsCapped() {
        byte[] chained = zlib(zlib(new byte[4096]));
        PdfArray names = PdfArray.of(new PdfName("FlateDecode"), new PdfName("FlateDecode"));
        assertArrayEquals(new byte[4096], Filters.decode(chained, names, null, 4096));
        assertThrows(PdfSyntaxException.class, () -> Filters.decode(chained, names, null, 4095));
    }

    @Test
    void runLengthAndAscii85OutputIsCapped() {
        byte[] runs = new byte[200];
        for (int i = 0; i < runs.length; i += 2) {
            runs[i] = (byte) 0x81; // 128 copies of the next byte: 12800 bytes in all
        }
        assertThrows(PdfSyntaxException.class, () -> Filters.decode(runs, new PdfName("RunLengthDecode"), null, 1000));
        byte[] zeros = b("z".repeat(300) + "~>"); // 1200 bytes
        assertThrows(PdfSyntaxException.class, () -> Filters.decode(zeros, new PdfName("ASCII85Decode"), null, 1000));
    }

    @Test
    void pngPredictorWithHugeColumnsGivesNothing() {
        assertEquals(0, Filters.applyPredictor(bytes(0, 0),
                parms("Predictor", 12, "Colors", 32, "BitsPerComponent", 16, "Columns", 1 << 24)).length);
    }
}

