package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.apache.fontbox.cff.CFFCIDFont;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDCIDFontType0;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class OpenTypeTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Built the same way in the Python and .NET suites. */
    static final String OPENTYPE_SHA256 = "9341f035afddfe206265eb064878f1909128d2c96729dab5a0bf875e93728c60";

    static byte[] sample() throws Exception {
        TrueTypeFont otf = TrueTypeFont.open(TESTDATA.resolve("font.otf"));
        TrueTypeFont ttfInCollection = TrueTypeFont.open(TESTDATA.resolve("fonts.ttc"), 0);
        TrueTypeFont otfInCollection = TrueTypeFont.open(TESTDATA.resolve("fonts.ttc"), 1);
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Hello, world! Привет", 72, 760, otf, 24);
        page.drawText("Hello, world! 中文", 72, 720, ttfInCollection, 24);
        page.drawText("Hello 😀 ÄZ", 72, 680, otfInCollection, 24);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sample());
        assertEquals(OPENTYPE_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void readsOtfAndCollections() throws Exception {
        TrueTypeFont otf = TrueTypeFont.open(TESTDATA.resolve("font.otf"));
        assertTrue(otf.isCff());
        assertEquals("PdfLibTestCFF-Regular", otf.getName());
        TrueTypeFont first = TrueTypeFont.open(TESTDATA.resolve("fonts.ttc"));
        TrueTypeFont second = TrueTypeFont.open(TESTDATA.resolve("fonts.ttc"), 1);
        assertFalse(first.isCff());
        assertEquals("PdfLibTest-Regular", first.getName());
        assertTrue(second.isCff());
        assertEquals(otf.width("Hello", 10), second.width("Hello", 10));
        FontFormatException e = assertThrows(FontFormatException.class,
                () -> TrueTypeFont.open(TESTDATA.resolve("fonts.ttc"), 2));
        assertTrue(e.getMessage().contains("has 2 fonts; there is no font 2"), e.getMessage());
    }

    @Test
    void pdfboxReadsTheEmbeddedFonts() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            // As written, before PDFBox loads (and normalizes) the fonts.
            COSDictionary resources = (COSDictionary) pdf.getPage(0).getResources().getCOSObject()
                    .getDictionaryObject(COSName.FONT);
            int written = 0;
            for (COSName name : resources.keySet()) {
                COSDictionary type0 = (COSDictionary) resources.getDictionaryObject(name);
                COSDictionary cid = (COSDictionary) ((org.apache.pdfbox.cos.COSArray) type0
                        .getDictionaryObject(COSName.DESCENDANT_FONTS)).getObject(0);
                COSDictionary descriptor = (COSDictionary) cid.getDictionaryObject(COSName.FONT_DESC);
                if (cid.getCOSName(COSName.SUBTYPE).getName().equals("CIDFontType0")) {
                    written++;
                    assertNull(cid.getItem(COSName.CID_TO_GID_MAP));
                    COSDictionary program = (COSDictionary) descriptor.getDictionaryObject(COSName.FONT_FILE3);
                    assertEquals(COSName.getPDFName("CIDFontType0C"), program.getCOSName(COSName.SUBTYPE));
                    assertNull(descriptor.getItem(COSName.FONT_FILE2));
                } else {
                    assertEquals(COSName.IDENTITY, cid.getCOSName(COSName.CID_TO_GID_MAP));
                }
            }
            assertEquals(2, written);
            int cffFonts = 0;
            for (COSName name : pdf.getPage(0).getResources().getFontNames()) {
                PDType0Font font = (PDType0Font) pdf.getPage(0).getResources().getFont(name);
                assertTrue(font.isEmbedded());
                assertFalse(font.isDamaged());
                PDFontDescriptor descriptor = font.getDescendantFont().getFontDescriptor();
                if (font.getName().endsWith("+PdfLibTestCFF-Regular")) {
                    cffFonts++;
                    CFFCIDFont outlines = (CFFCIDFont) ((PDCIDFontType0) font.getDescendantFont()).getCFFFont();
                    assertTrue(outlines.getNumCharStrings() < 22);
                    assertEquals(669, outlines.getType2CharString(4).getWidth());
                    assertEquals(569, outlines.getType2CharString(4).getPath().getBounds().width);
                    assertEquals(669, Math.round(font.getWidth(4))); // glyph 4, H, which both draw
                } else {
                    assertTrue(font.getName().endsWith("+PdfLibTest-Regular"), font.getName());
                    assertNotNull(descriptor.getFontFile2());
                }
            }
            assertEquals(2, cffFonts);
            String text = new PDFTextStripper().getText(pdf).replaceAll("\\s+", " ").trim();
            assertEquals("Hello, world! Привет Hello, world! 中文 Hello 😀 ÄZ", text);
        }
        assertEquals("Hello, world! Привет\nHello, world! 中文\nHello 😀 ÄZ", new PdfReader(sample()).extractText(0));
    }

    // -- CID-keyed fonts, whose glyphs have CIDs that are not their numbers

    /** Built the same way in the Python and .NET suites. */
    private static final String CID_SHA256 = "c3ec191276ff4b363e0ec9c6b4f2782073ace8ec319c5bf8b04f93c017259953";

    private static byte[] cidSample() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Hello, world!", 72, 760, TrueTypeFont.open(TESTDATA.resolve("font-cid.otf")), 24);
        page.drawText("Hello, world!", 72, 720, TrueTypeFont.open(TESTDATA.resolve("font-cid-no-subset.otf")), 24);
        return doc.toBytes();
    }

    @Test
    void cidFontsIdenticalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(cidSample());
        assertEquals(CID_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void pdfboxDrawsCidFonts() throws Exception {
        TrueTypeFont original = TrueTypeFont.open(TESTDATA.resolve("font-cid.otf"));
        try (PDDocument pdf = Loader.loadPDF(cidSample())) {
            int subsets = 0;
            for (COSName name : pdf.getPage(0).getResources().getFontNames()) {
                PDType0Font font = (PDType0Font) pdf.getPage(0).getResources().getFont(name);
                assertFalse(font.isDamaged());
                if (!font.getName().endsWith("+PdfLibTestCID-Regular")) {
                    continue;
                }
                subsets++;
                for (String c : "Hello,world!".split("")) { // each a box 100 narrower than the glyph
                    byte[] code = original.encode(c);
                    int glyph = (code[0] & 0xFF) << 8 | code[1] & 0xFF;
                    CFFCIDFont outlines = (CFFCIDFont) ((PDCIDFontType0) font.getDescendantFont()).getCFFFont();
                    assertEquals(Math.round(original.width(c, 1000)) - 100,
                            outlines.getType2CharString(glyph).getPath().getBounds().width);
                }
            }
            assertEquals(1, subsets);
        }
    }

    @Test
    void damagedCffTables() throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve("font-cid.otf"));
        int entry = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("CFF ");
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(data);
        int offset = buffer.getInt(entry + 8);
        int length = buffer.getInt(entry + 12);
        int refused = 0;
        for (int i = offset; i < offset + length; i++) {
            for (int value : new int[] {0, 255}) {
                byte[] damaged = data.clone();
                damaged[i] = (byte) value;
                try {
                    new TrueTypeFont(damaged).subset("Hello");
                } catch (FontFormatException e) {
                    refused++;
                }
            }
        }
        assertTrue(refused > 100);
    }
}
