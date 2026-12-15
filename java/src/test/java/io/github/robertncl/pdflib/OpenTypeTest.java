package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.fontbox.ttf.OpenTypeFont;
import org.apache.pdfbox.pdmodel.font.PDCIDFontType2;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class OpenTypeTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Built the same way in the Python and .NET suites. */
    static final String OPENTYPE_SHA256 = "ef975a66af9b89e2113c1e262e798d151975f265add3f10e5de3b0020c0ccabe";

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
                    assertEquals(COSName.getPDFName("OpenType"), program.getCOSName(COSName.SUBTYPE));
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
                if (font.getName().equals("PdfLibTestCFF-Regular")) { // embedded whole: no subset tag
                    cffFonts++;
                    // PDFBox loads an OpenType program through its CIDFontType2 class (rewriting
                    // the Subtype it read, CIDFontType0); what it parsed is the font's CFF.
                    OpenTypeFont otf = (OpenTypeFont) ((PDCIDFontType2) font.getDescendantFont()).getTrueTypeFont();
                    assertTrue(otf.isPostScript());
                    assertEquals(22, otf.getNumberOfGlyphs());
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
}
