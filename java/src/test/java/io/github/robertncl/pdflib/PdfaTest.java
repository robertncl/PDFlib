package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.color.ColorSpace;
import java.awt.color.ICC_ColorSpace;
import java.awt.color.ICC_Profile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.color.PDOutputIntent;
import org.junit.jupiter.api.Test;

class PdfaTest {

    static final String PDFA_SHA256 = "13e17fc26127cac785408d923ecb7b73bfad6a556b7cb1582d83082e0b64ea01";
    static final String ICC_SHA256 = "bed0acb8cd91666ba651e6a0b1e3f5c8c5e85d4c06d74d65628effbfe57a57eb";
    static final Path DATA = Path.of("..", "testdata");

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static byte[] sample(boolean objectStreams) throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        Document doc = new Document();
        doc.setObjectStreams(objectStreams);
        doc.setPdfA("2u");
        doc.setTagged(true);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Hello & <world>");
        doc.getInfo().setAuthor("Ann Example");
        doc.getInfo().setSubject("Привет");
        Page page = doc.addPage();
        try (MarkedContent h1 = page.mark("H1")) {
            page.drawText("Hello, world!", 72, 760, font, 24);
        }
        page.drawTextBox("Привет 中文 ÄZ", 72, 720, 300, font, 12);
        page.drawRect(72, 600, 100, 50, new Color(0, 0, 1), new Color(0.9, 0.9, 1), 1);
        try (MarkedContent figure = page.mark("Figure", "A photo")) {
            page.drawImage(Image.open(DATA.resolve("rgb.jpg")), 300, 600, 100.0, null);
        }
        page.addNote(72, 560, "Hello");
        page.addLink(72, 500, 100, 20, "https://example.com");
        Table table = new Table(1, 1).font(font).headerFont(font);
        table.addHeaderRow("Hello", "Привет");
        table.addRow("中文", "ÄZ");
        page.drawTable(table, 72, 480, 300);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(ICC_SHA256, sha256(Pdfa.srgbProfile()));
        assertEquals(PDFA_SHA256, sha256(sample(false)));
    }

    @Test
    void javaReadsTheProfileAsSrgb() {
        ICC_Profile profile = ICC_Profile.getInstance(Pdfa.srgbProfile());
        assertEquals(ICC_Profile.CLASS_DISPLAY, profile.getProfileClass());
        assertEquals(ColorSpace.TYPE_RGB, profile.getColorSpaceType());
        assertEquals(2, profile.getMajorVersion());
        ICC_ColorSpace ours = new ICC_ColorSpace(profile);
        ColorSpace srgb = ColorSpace.getInstance(ColorSpace.CS_sRGB);
        float[][] colors = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {1, 1, 1}, {0.5f, 0.5f, 0.5f}, {0.2f, 0.7f, 0.4f}};
        for (float[] rgb : colors) {
            float[] a = ours.toCIEXYZ(rgb);
            float[] b = srgb.toCIEXYZ(rgb);
            for (int i = 0; i < 3; i++) {
                assertEquals(b[i], a[i], 0.002, Arrays.toString(rgb));
            }
        }
    }

    @Test
    void pdfboxReadsMetadataAndOutputIntent() throws Exception {
        byte[] data = sample(false);
        try (PDDocument pdf = Loader.loadPDF(data)) {
            var catalog = pdf.getDocumentCatalog();
            String xmp = new String(catalog.getMetadata().toByteArray(), StandardCharsets.UTF_8);
            assertTrue(xmp.contains("<pdfaid:part>2</pdfaid:part>") && xmp.contains("<pdfaid:conformance>U</pdfaid:conformance>"));
            assertTrue(xmp.contains("<rdf:li xml:lang=\"x-default\">Hello &amp; &lt;world&gt;</rdf:li>"));
            assertTrue(xmp.contains("<rdf:li xml:lang=\"x-default\">Привет</rdf:li>"));
            assertEquals("Hello & <world>", pdf.getDocumentInformation().getTitle());
            assertNull(catalog.getMetadata().getCOSObject().getDictionaryObject(org.apache.pdfbox.cos.COSName.FILTER));
            PDOutputIntent intent = catalog.getOutputIntents().get(0);
            assertEquals("sRGB IEC61966-2.1", intent.getOutputConditionIdentifier());
            assertArrayEquals(Pdfa.srgbProfile(), intent.getDestOutputIntent().createInputStream().readAllBytes());
            COSArray id = pdf.getDocument().getDocumentID();
            int end = new String(data, StandardCharsets.ISO_8859_1).lastIndexOf("trailer");
            byte[] digest = MessageDigest.getInstance("MD5").digest(Arrays.copyOf(data, end));
            assertArrayEquals(digest, ((COSString) id.get(0)).getBytes());
            assertArrayEquals(digest, ((COSString) id.get(1)).getBytes());
        }
        try (PDDocument pdf = Loader.loadPDF(sample(true))) {
            assertEquals(2, pdf.getDocument().getDocumentID().size()); // in the cross-reference stream
        }
    }

    @Test
    void refusesWhatPdfaDoesNotAllow() throws Exception {
        Document d = new Document();
        d.setPdfA("2B");
        d.addPage().drawText("Hello", 72, 700);
        IllegalStateException e = assertThrows(IllegalStateException.class, d::toBytes);
        assertTrue(e.getMessage().contains("use a TrueTypeFont instead of Helvetica"));
        Document encrypted = new Document();
        encrypted.setPdfA("2B");
        encrypted.addPage();
        encrypted.encrypt("secret", null, Permission.ALL);
        assertThrows(IllegalStateException.class, encrypted::toBytes);
        Document fields = new Document();
        fields.setPdfA("2B");
        fields.addPage().addTextField("name", 72, 700, 100, 20, "");
        assertThrows(IllegalStateException.class, fields::toBytes);
        Document freeText = new Document();
        freeText.setPdfA("2B");
        freeText.addPage().addFreeText(72, 700, 100, 20, "Hi");
        assertThrows(IllegalStateException.class, freeText::toBytes);
        Document big = new Document();
        big.setPdfA("2B");
        big.addPage(20000, 100);
        assertThrows(IllegalStateException.class, big::toBytes);
        Document v20 = new Document("2.0");
        v20.setPdfA("2B");
        v20.addPage();
        assertThrows(IllegalStateException.class, v20::toBytes);
        byte[] cmyk = HexFormat.of().parseHex("ffd8ffc0001408000100010401110002110003110004110000ffd9");
        Document image = new Document();
        image.setPdfA("2B");
        image.addPage().drawImage(Image.fromBytes(cmyk), 0, 0);
        assertThrows(IllegalStateException.class, image::toBytes);
        assertThrows(IllegalArgumentException.class, () -> new Document().setPdfA("1b"));
        Document level = new Document();
        level.setPdfA("3b");
        assertEquals("3B", level.getPdfA());
        Document plain = new Document();
        plain.addPage().addLink(0, 0, 10, 10, "https://example.com");
        assertTrue(!new String(plain.toBytes(), StandardCharsets.ISO_8859_1).contains("/F 4"));
    }

    @Test
    void levelA() throws Exception {
        Document doc = new Document();
        doc.setPdfA("2a");
        doc.setTagged(true);
        doc.addPage().drawText("Hello", 72, 700, TrueTypeFont.open(DATA.resolve("font.ttf")), 12);
        String said = assertThrows(IllegalStateException.class, doc::toBytes).getMessage();
        assertTrue(said.contains("tagged document and its language"));
        doc.setLanguage("en");
        assertEquals("0dd6543b391cde6baf8a03b3ee4fb828e740e3f1318392ee6286b7a93355c348", sha256(doc.toBytes()));
    }
}
