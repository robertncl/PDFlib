package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

class AnnotationTest {

    static final String SAMPLE_SHA256 = "393e13083cf712830682b1c6ced8e0b8e4bffa31d2c9d62f2cc4c4880cf2fd90";

    /** Built the same way in the Python and .NET suites; see SAMPLE_SHA256. */
    static Document sample() {
        Document doc = new Document();
        Page p = doc.addPage();
        p.drawText("Some text to mark up", 72, 700, "Helvetica", 14);
        p.addNote(400, 700, "A note", "Ann", null, true, "Note", null);
        p.addHighlight(72, 696, 140, 16);
        p.addUnderline(72, 676, 140, 16);
        p.addStrikeOut(72, 656, 140, 16, new Color(1, 0, 0), "gone", null, null);
        p.addSquiggly(72, 636, 140, 16);
        p.addSquare(72, 500, 100, 60, new Color(1, 0, 0), new Color(0.9, 0.9, 1), 1, null, null, 0.5);
        p.addCircle(200, 500, 100, 60, null, new Color(0, 1, 0), 1, null, null, null);
        p.addLine(72, 450, 300, 420, new Color(0, 0, 1), 2, null, null, null);
        p.addInk(new double[][] {{72, 380, 100, 400, 130, 370}, {140, 380}});
        p.addFreeText(72, 250, 200, 80, "Free text that wraps across a few lines of the box.", "Helvetica", 12,
                Color.BLACK, Color.BLACK, Page.Align.CENTER, null, null);
        p.addStamp(350, 250, 150, 50, "APPROVED");
        p.addLink(72, 100, 100, 20, "https://example.com");
        return doc;
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sample().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(digest));
    }

    @Test
    void readBack() {
        PdfReader reader = new PdfReader(sample().toBytes());
        List<Annotation> annotations = reader.getAnnotations(0);
        List<String> subtypes = new ArrayList<>();
        for (Annotation a : annotations) {
            subtypes.add(a.subtype());
        }
        assertEquals(List.of("Link", "Text", "Highlight", "Underline", "StrikeOut", "Squiggly", "Square", "Circle",
                "Line", "Ink", "FreeText", "Stamp"), subtypes);
        assertEquals("https://example.com", annotations.get(0).uri());
        Annotation note = annotations.get(1);
        assertEquals("A note", note.contents());
        assertEquals("Ann", note.author());
        assertArrayEquals(new double[] {400, 700, 420, 718}, note.rect());
        assertArrayEquals(new double[] {1, 0.9, 0.2}, note.color());
        assertEquals("gone", annotations.get(4).contents());
        assertArrayEquals(new double[] {70, 418, 302, 452}, annotations.get(8).rect());
        assertEquals(null, annotations.get(7).color());
        assertEquals("Some text to mark up", reader.extractText(0));
    }

    @Test
    void pdfboxReadsAndRendersThem() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample().toBytes())) {
            List<String> subtypes = new ArrayList<>();
            for (PDAnnotation a : pdf.getPage(0).getAnnotations()) {
                subtypes.add(a.getSubtype());
                assertTrue(a.getSubtype().equals("Link") || a.getNormalAppearanceStream() != null, a.getSubtype());
            }
            assertEquals(12, subtypes.size());
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            int height = image.getHeight();
            // Highlight, right of the text: yellow. Circle: green. Stamp frame: dark red. Page: white.
            assertColor(0xFFFF00, image.getRGB(208, height - 698));
            assertColor(0x00FF00, image.getRGB(250, height - 530));
            assertColor(0xCC0000, image.getRGB(425, height - 251));
            assertColor(0xFFFFFF, image.getRGB(550, height - 100));
        }
    }

    private static void assertColor(int expected, int argb) {
        for (int shift = 0; shift <= 16; shift += 8) {
            int want = expected >> shift & 0xFF;
            int got = argb >> shift & 0xFF;
            assertTrue(Math.abs(want - got) <= 16, String.format("expected %06X, got %06X", expected, argb & 0xFFFFFF));
        }
    }

    @Test
    void editor() {
        Document source = new Document();
        Page page = source.addPage();
        page.drawText("Old", 72, 700);
        page.addLink(72, 100, 100, 20, "https://example.com/old");
        byte[] original = source.toBytes();
        Editor editor = new Editor(new PdfReader(original));
        editor.page(0).addHighlight(72, 696, 30, 16, new Color(1, 1, 0), "check", null, null);
        editor.page(0).getUnder().addNote(300, 700, "Under forwards to the page");
        byte[] data = editor.toBytes(true);
        assertArrayEquals(original, java.util.Arrays.copyOf(data, original.length));
        List<Annotation> annotations = new PdfReader(data).getAnnotations(0);
        assertEquals(3, annotations.size());
        assertEquals("Link", annotations.get(0).subtype());
        assertEquals("check", annotations.get(1).contents());
        assertEquals("Text", annotations.get(2).subtype());
    }

    @Test
    void checks() {
        Page page = new Document().addPage();
        assertThrows(IllegalArgumentException.class, () -> page.addNote(0, 0, "x", null, null, false, "Smiley", null));
        assertThrows(IllegalArgumentException.class, () -> page.addHighlight(0, 0, 0, 10));
        assertThrows(IllegalArgumentException.class,
                () -> page.addSquare(0, 0, 10, 10, new Color(1, 0, 0), null, 1, null, null, 1.5));
        assertThrows(IllegalArgumentException.class, () -> page.addSquare(0, 0, 10, 10, null, null, 1, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> page.addInk(new double[0][]));
        assertThrows(IllegalArgumentException.class, () -> page.addLine(0, 0, Double.NaN, 1));
        assertThrows(IllegalArgumentException.class, () -> page.addFreeText(0, 0, 100, 100, "中文"));
        assertThrows(IllegalArgumentException.class, () -> page.addStamp(0, 0, 5, 20, "APPROVED"));
        assertTrue(page.getAnnotations().isEmpty());
    }

    @Test
    void manyAnnotationsAreQuick() {
        Document doc = new Document();
        Page page = doc.addPage();
        long start = System.nanoTime();
        for (int i = 0; i < 5000; i++) {
            page.addHighlight(10 + i % 50, 10 + i % 700, 20, 10);
        }
        assertEquals(5000, new PdfReader(doc.toBytes()).getAnnotations(0).size());
        assertTrue(System.nanoTime() - start < 10_000_000_000L);
    }
}
