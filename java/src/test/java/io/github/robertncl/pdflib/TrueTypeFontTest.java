package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.apache.fontbox.ttf.GlyphData;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class TrueTypeFontTest {

    static final Path TESTDATA = Path.of("..", "testdata");
    // Every character the test font has; see testdata/generate.py.
    static final String TEXT = "Hello, world! Привет 中文 😀 ÄZ";

    static TrueTypeFont font(String name) throws Exception {
        return TrueTypeFont.open(TESTDATA.resolve(name));
    }

    /** Built the same way in the Python and .NET suites; see SAMPLE_SHA256. */
    static Document sample() throws Exception {
        TrueTypeFont f = font("font.ttf");
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText(TEXT, 72, 700, f, 20);
        page.drawText("Helvetica too", 72, 650);
        page.drawTextBox("Hello world Hello world ПриветПриветПривет", 72, 600, 120, f, 12);
        return doc;
    }

    static final String SAMPLE_SHA256 = "bf7a51c20cc5e5eedb3f51569ba4fd2563d7c38c64675bc6442e819eb7376274";

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sample().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void metrics() throws Exception {
        TrueTypeFont f = font("font.ttf");
        assertEquals("PdfLibTest-Regular", f.getName());
        assertEquals(2048, f.getUnitsPerEm());
        assertEquals(24, f.getNumGlyphs());
        assertEquals(879, f.getAscent());
        assertEquals(-195, f.getDescent());
        assertEquals(0, f.glyph('q'));
        assertFalse(f.canEncode("q"));
        assertTrue(f.canEncode(TEXT));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> f.encode("Hq"));
        assertTrue(e.getMessage().contains("U+0071"));
        TrueTypeFont bmp = font("font-bmp.ttf");
        assertFalse(bmp.canEncode("😀"));
        assertArrayEquals(f.encode("Привет"), bmp.encode("Привет"));
    }

    @Test
    void pdfboxReadsAndRendersIt() throws Exception {
        byte[] data = sample().toBytes();
        assertEquals(TEXT + "\nHelvetica too\nHello world Hello\nworld\nПриветПриветПр\nивет",
                new PdfReader(data).extractText(0));
        try (PDDocument pdf = Loader.loadPDF(data)) {
            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.startsWith(TEXT), text);
            PDType0Font type0 = (PDType0Font) pdf.getPage(0).getResources().getFont(
                    org.apache.pdfbox.cos.COSName.getPDFName("F1"));
            assertTrue(type0.isEmbedded());
            assertTrue(type0.getName().matches("[A-Z]{6}\\+PdfLibTest-Regular"), type0.getName());
            // Rendered, the box-shaped glyphs are solid where "H" is drawn and absent where the
            // page is empty: the embedded outlines work.
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            int top = (int) (pdf.getPage(0).getMediaBox().getHeight() - 700);
            assertEquals(0xFF000000, image.getRGB(80, top - 6));
            assertEquals(0xFFFFFFFF, image.getRGB(80, top + 40));
        }
    }

    @Test
    void subsetKeepsOnlyWhatIsUsed() throws Exception {
        TrueTypeFont f = font("font.ttf");
        byte[] program = f.subset("ÄZ");
        org.apache.fontbox.ttf.TrueTypeFont parsed =
                new TTFParser().parse(new RandomAccessReadBuffer(new ByteArrayInputStream(program)));
        assertEquals(24, parsed.getNumberOfGlyphs()); // glyph numbers are kept
        int composite = f.glyph('Ä');
        GlyphData a = parsed.getGlyph().getGlyph(composite);
        assertTrue(a.getDescription().isComposite());
        assertTrue(parsed.getGlyph().getGlyph(f.glyph('H')).getNumberOfContours() > 0); // a component
        assertTrue(parsed.getGlyph().getGlyph(composite - 1).getNumberOfContours() > 0); // the dieresis
        assertTrue(parsed.getGlyph().getGlyph(f.glyph('Z')).getNumberOfContours() > 0);
        GlyphData unused = parsed.getGlyph().getGlyph(f.glyph('中'));
        assertTrue(unused == null || unused.getNumberOfContours() == 0);
        assertTrue(program.length < Files.size(TESTDATA.resolve("font.ttf")));
    }

    @Test
    void licenses() throws Exception {
        FontFormatException e = assertThrows(FontFormatException.class, () -> font("font-restricted.ttf"));
        assertTrue(e.getMessage().contains("does not allow embedding"));
        Document doc = new Document();
        doc.addPage().drawText("Hello", 72, 700, font("font-no-subset.ttf"), 12);
        try (PDDocument pdf = Loader.loadPDF(doc.toBytes())) {
            assertEquals("PdfLibTest-Regular", pdf.getPage(0).getResources()
                    .getFont(org.apache.pdfbox.cos.COSName.getPDFName("F1")).getName());
        }
    }

    @Test
    void cyclicCompositeTerminates() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("ÄH", 72, 700, font("font-cyclic.ttf"), 12);
        assertEquals("ÄH", new PdfReader(doc.toBytes()).extractText(0));
    }

    @Test
    void refusedFormats() throws Exception {
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font.ttf"));
        for (String[] c : new String[][] {{"OTTO", "no 'CFF ' table"}, {"ttcf", "there is no font 0"},
                {"%PDF", "not a TrueType or OpenType font"}}) {
            byte[] data = original.clone();
            System.arraycopy(c[0].getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), 0, data, 0, 4);
            FontFormatException e = assertThrows(FontFormatException.class, () -> new TrueTypeFont(data));
            assertTrue(e.getMessage().contains(c[1]), e.getMessage());
        }
        assertThrows(FontFormatException.class, () -> new TrueTypeFont(new byte[0]));
        FontFormatException e = assertThrows(FontFormatException.class, () -> new TrueTypeFont(original, 1));
        assertTrue(e.getMessage().contains("only font is font 0"), e.getMessage());
    }

    @Test
    void damagedFontsThrowCleanly() throws Exception {
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font.ttf"));
        Random rng = new Random(7);
        for (int i = 0; i < 600; i++) {
            byte[] data;
            if (rng.nextDouble() < 0.3) {
                data = java.util.Arrays.copyOf(original, rng.nextInt(original.length));
            } else {
                data = original.clone();
                for (int j = 1 + rng.nextInt(7); j > 0; j--) {
                    data[rng.nextInt(data.length)] = (byte) rng.nextInt(256);
                }
            }
            try {
                TrueTypeFont f = new TrueTypeFont(data);
                StringBuilder text = new StringBuilder();
                TEXT.codePoints().filter(cp -> f.glyph(cp) != 0).forEach(text::appendCodePoint);
                Document doc = new Document();
                doc.addPage().drawText(text.toString(), 72, 700, f, 12);
                doc.toBytes();
            } catch (FontFormatException e) {
                // expected for most damage
            }
        }
    }

    @Test
    void wrappingBreaksBetweenGlyphs() throws Exception {
        TrueTypeFont f = font("font.ttf");
        List<byte[]> lines = f.wrap("ПриветПриветПривет", 12, 120);
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        for (byte[] line : lines) {
            assertEquals(0, line.length % 2);
            assertTrue(f.codeWidth(line) * 12 / 1000.0 <= 120);
            all.writeBytes(line);
        }
        assertArrayEquals(f.encode("ПриветПриветПривет"), all.toByteArray());
    }

    @Test
    void editor() throws Exception {
        Editor editor = new Editor(new PdfReader(sample().toBytes()));
        editor.page(0).drawText("中文 Hello", 72, 100, font("font.ttf"), 10);
        String text = new PdfReader(editor.toBytes(true)).extractText(0);
        assertTrue(text.endsWith("中文 Hello"), text);
    }

    @Test
    void longTextIsQuick() throws Exception {
        TrueTypeFont f = font("font.ttf");
        String text = (TEXT + " ").repeat(2000);
        long start = System.nanoTime();
        Document doc = new Document();
        doc.addPage().drawTextBox(text, 36, 800, 500, f, 8);
        byte[] data = doc.toBytes();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        assertTrue(new PdfReader(data).extractText(0).startsWith(TEXT));
    }
}
