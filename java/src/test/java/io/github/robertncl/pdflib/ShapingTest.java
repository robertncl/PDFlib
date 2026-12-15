package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class ShapingTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Built the same way in the Python and .NET suites. */
    static final String SHAPING_SHA256 = "6d4f0a1795edc34401c000da3eb13c01ce4f388ecc09254e807c2db79c6af9c8";

    static final String TEXT = "Waffle fifi ffi AVA To Ta Ty. yAWe";

    static TrueTypeFont font(String name) throws Exception {
        return TrueTypeFont.open(TESTDATA.resolve(name));
    }

    static byte[] sample() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        TrueTypeFont shaped = font("font-shaping.ttf");
        TrueTypeFont legacy = font("font-kern.ttf");
        TrueTypeFont plain = font("font-shaping.ttf");
        plain.setLigatures(false);
        plain.setKerning(false);
        page.drawText(TEXT, 72, 760, shaped, 20);
        page.drawText("AVA To fifi", 72, 730, legacy, 20);
        page.drawText(TEXT, 72, 700, plain, 20);
        page.drawTextBox("To To To AVAVAV Waffle", 72, 680, 110, shaped, 20, null, Page.Align.RIGHT, null);
        return doc.toBytes();
    }

    /** Glyph numbers as codes, two bytes each. */
    static byte[] codes(int... glyphs) {
        byte[] out = new byte[glyphs.length * 2];
        for (int i = 0; i < glyphs.length; i++) {
            out[2 * i] = (byte) (glyphs[i] >> 8);
            out[2 * i + 1] = (byte) glyphs[i];
        }
        return out;
    }

    // Glyph numbers in the shaping fonts (testdata/generate.py, SHAPING_GLYPHS).
    static final int SPACE = 1, A = 3, T = 4, V = 5, W = 6, LA = 7, E = 8, F = 9, I = 10, L = 11, O = 12, Y = 13,
            F_I = 14, F_L = 15, F_F_I = 16, E_ALT = 17;

    @Test
    void identicalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sample());
        assertEquals(SHAPING_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void ligatures() throws Exception {
        TrueTypeFont f = font("font-shaping.ttf");
        assertArrayEquals(codes(W, LA, F, F_L, E_ALT), f.encode("Waffle"));
        assertArrayEquals(codes(F_I, F_I, SPACE, F_F_I, SPACE, F_L), f.encode("fifi ffi fl"));
        assertArrayEquals(codes(F, SPACE, I), f.encode("f i"));
        assertArrayEquals(codes(LA), f.encode("a")); // salt is not applied
        f.setLigatures(false);
        assertArrayEquals(codes(F, I), f.encode("fi"));
    }

    @Test
    void kerning() throws Exception {
        TrueTypeFont f = font("font-shaping.ttf");
        assertEquals(-160, f.kern(codes(A), 2, codes(V), 0));
        assertEquals(-150, f.kern(codes(V), 2, codes(A), 0));
        assertEquals(-180, f.kern(codes(T), 2, codes(O), 0));
        assertEquals(-140, f.kern(codes(T), 2, codes(LA), 0));
        assertEquals(-100, f.kern(codes(W), 2, codes(E_ALT), 0));
        assertEquals(0, f.kern(codes(T), 2, codes(Y), 0));
        assertEquals(0, f.kern(codes(A), 2, codes(A), 0)); // cpsp is not applied
        TrueTypeFont legacy = font("font-kern.ttf");
        assertEquals(-100, legacy.kern(codes(A), 2, codes(V), 0)); // the cross-stream subtable is not used
        assertEquals(-90, legacy.kern(codes(T), 2, codes(O), 0));
        assertArrayEquals(codes(F, I), legacy.encode("fi"));
    }

    @Test
    void widthsIncludeKerning() throws Exception {
        TrueTypeFont f = font("font-shaping.ttf");
        assertEquals((560 + 520 - 180) / 100.0, f.width("To", 10));
        assertEquals((800 + 500 + 300 + 540 + 470) / 100.0, f.width("Waffle", 10));
        List<Object> parts = f.kerned(f.encode("AVA"));
        assertEquals(5, parts.size());
        assertArrayEquals(codes(A), (byte[]) parts.get(0));
        assertEquals(160, parts.get(1));
        assertEquals(150, parts.get(3));
        assertEquals(1, f.wrap("To To", 10, 20.5).size()); // 20.5 points with kerning, 24.1 without
        f.setKerning(false);
        assertEquals(10.8, f.width("To", 10), 1e-9);
        assertEquals(2, f.wrap("To To", 10, 20.5).size());
    }

    @Test
    void textExtractsThroughLigatures() throws Exception {
        byte[] data = sample();
        String[] lines = new PdfReader(data).extractText(0).split("\n");
        assertEquals(TEXT, lines[0]);
        assertEquals("AVA To fifi", lines[1]);
        assertEquals(TEXT, lines[2]);
        try (PDDocument pdf = Loader.loadPDF(data)) {
            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("Waffle fifi ffi"), text); // PDFBox reads the ligatures through ToUnicode
        }
    }

    @Test
    void damagedLayoutTablesDrawWithoutShaping() throws Exception {
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font-shaping.ttf"));
        Random rng = new Random(11);
        for (String tag : new String[] {"GSUB", "GPOS"}) {
            int record = 12;
            while (!new String(original, record, 4, java.nio.charset.StandardCharsets.ISO_8859_1).equals(tag)) {
                record += 16;
            }
            int offset = java.nio.ByteBuffer.wrap(original, record + 8, 4).getInt();
            int length = java.nio.ByteBuffer.wrap(original, record + 12, 4).getInt();
            for (int n = 0; n < 300; n++) {
                byte[] data = original.clone();
                int flips = 1 + rng.nextInt(6);
                for (int k = 0; k < flips; k++) {
                    data[offset + rng.nextInt(length)] = (byte) rng.nextInt(256);
                }
                Document doc = new Document();
                doc.addPage().drawTextBox(TEXT, 72, 700, 200, new TrueTypeFont(data), 12);
                doc.toBytes();
            }
        }
    }
}
