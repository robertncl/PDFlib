package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

class PatternTest {

    static final String SAMPLE_SHA256 = "646460ab8766edf66fb5de85b75b4325bb88eef7dd8f28ae61811ec92e8e8d08";

    static TilingPattern checks() {
        return new TilingPattern(20, 20).fill(new Shape().rect(0, 0, 10, 10).rect(10, 10, 10, 10), Paint.rgb(0, 0, 0.8));
    }

    /** Built the same way in the Python and .NET suites. */
    static Document sample() {
        Document doc = new Document();
        Page page = doc.addPage(300, 300);
        TilingPattern checks = checks();
        page.drawRect(20, 160, 120, 120, 0, new ShapeStyle().stroke(null).fillPattern(checks));
        TilingPattern stripes = new TilingPattern(10, 4, 12, 4)
                .stroke(new Shape().polyline(0, 2, 10, 2), Paint.gray(0.3), 2);
        page.drawShape(new Shape().circle(220, 220, 60),
                new ShapeStyle().stroke(Paint.rgb(1, 0, 0)).fillPattern(stripes).lineWidth(3));
        LinearGradient rainbow = new LinearGradient(20, 0, 280, 0, List.of(new Gradient.Stop(0, Paint.rgb(1, 0, 0)),
                new Gradient.Stop(0.5, Paint.rgb(0, 1, 0)), new Gradient.Stop(1, Paint.rgb(0, 0, 1))));
        page.drawRect(20, 20, 260, 40, 0, new ShapeStyle().strokePattern(rainbow).lineWidth(8));
        page.drawLine(20, 100, 280, 100, new ShapeStyle().strokePattern(rainbow).lineWidth(6));
        try (var r = page.rotated(30, 150, 120)) {
            page.drawRect(120, 110, 60, 20, 0, new ShapeStyle().stroke(null).fillPattern(checks));
            page.drawShape(new Shape().circle(150, 120, 8), new ShapeStyle().stroke(null).fillPattern(
                    new RadialGradient(150, 120, 0, 150, 120, 8, List.of(new Gradient.Stop(0, Paint.cmyk(0, 0, 0, 0)),
                            new Gradient.Stop(1, Paint.cmyk(0, 0, 0, 1))))));
        }
        Page second = doc.addPage(100, 100);
        second.drawRect(0, 0, 100, 100, 0, new ShapeStyle().stroke(null).fillPattern(checks));
        for (int i = 0; i < 2; i++) { // the same matrix twice is one resource, its zeros however they were reached
            try (var a = second.rotated(90, 50, 50); var b = second.rotated(-90, 50, 50); var c = second.rotated(90, 50, 50)) {
                second.drawRect(10, 10, 20, 20, 0, new ShapeStyle().stroke(null).fillPattern(checks));
            }
        }
        return doc;
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(sample().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    private static int[] rgb(BufferedImage image, int x, int y) {
        int pixel = image.getRGB(x, y);
        return new int[] {(pixel >> 16) & 255, (pixel >> 8) & 255, pixel & 255};
    }

    private static void near(int[] expected, int[] actual) {
        for (int i = 0; i < 3; i++) {
            assertTrue(Math.abs(expected[i] - actual[i]) <= 24,
                    java.util.Arrays.toString(expected) + " vs " + java.util.Arrays.toString(actual));
        }
    }

    @Test
    void pdfboxPaintsThePatterns() throws Exception {
        try (PDDocument doc = Loader.loadPDF(sample().toBytes())) {
            // 72 dpi: one pixel a point, y from the top. The checks start at the origin, every 20 points.
            BufferedImage image = new PDFRenderer(doc).renderImage(0, 1);
            near(new int[] {0, 0, 204}, rgb(image, 25, 300 - 165));   // (25, 165): a blue square
            near(new int[] {255, 255, 255}, rgb(image, 35, 300 - 165)); // (35, 165): a gap
            near(new int[] {0, 0, 204}, rgb(image, 35, 300 - 175));   // (35, 175): the next row's square
            near(new int[] {255, 0, 0}, rgb(image, 21, 300 - 40));    // the rainbow outline's red end
            near(new int[] {0, 0, 255}, rgb(image, 279, 300 - 40));   // and its blue end
            near(new int[] {0, 255, 0}, rgb(image, 150, 300 - 100));  // the line's green middle
            BufferedImage second = new PDFRenderer(doc).renderImage(1, 1);
            near(new int[] {0, 0, 204}, rgb(second, 5, 100 - 5));
            near(new int[] {255, 255, 255}, rgb(second, 15, 100 - 5));
        }
    }

    @Test
    void resources() {
        PdfReader reader = new PdfReader(sample().toBytes());
        PdfDictionary resources = (PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"));
        PdfDictionary patterns = (PdfDictionary) reader.resolve(resources.get("Pattern"));
        assertEquals(List.of("P1", "P2", "P3", "P4", "P5"), new ArrayList<>(patterns.keySet()));
        PdfStream tile = (PdfStream) reader.resolve(patterns.get("P1"));
        assertEquals("q\n0 0 0.8 rg\n0 0 10 10 re\n10 10 10 10 re\nf\nQ\n",
                new String(reader.decodeStream(tile), StandardCharsets.ISO_8859_1));
        assertFalse(tile.getDictionary().containsKey("Matrix"));
        assertEquals(new PdfInteger(2), ((PdfDictionary) patterns.get("P3")).get("PatternType"));
        PdfDictionary second = (PdfDictionary) reader.resolve(
                ((PdfDictionary) reader.resolve(reader.getPages().get(1).get("Resources"))).get("Pattern"));
        assertEquals(List.of("P1", "P2"), new ArrayList<>(second.keySet()));
    }

    @Test
    void badPatterns() {
        assertThrows(IllegalArgumentException.class, () -> new TilingPattern(0, 10));
        assertThrows(IllegalArgumentException.class, () -> new TilingPattern(10, 10, Double.POSITIVE_INFINITY, 10));
        assertThrows(IllegalArgumentException.class, () -> new TilingPattern(10, 10).fill(new Shape(), Paint.gray(0)));
        Document doc = new Document();
        doc.addPage().drawRect(0, 0, 10, 10, 0, new ShapeStyle().stroke(null).fillPattern(new TilingPattern(10, 10)));
        assertTrue(assertThrows(IllegalStateException.class, doc::toBytes).getMessage().contains("something drawn"));
        // Setting a color clears the pattern, and the other way round.
        ShapeStyle style = new ShapeStyle().fillPattern(checks()).fill(Paint.gray(0.5));
        assertEquals(null, style.getFillPattern());
        assertEquals(null, new ShapeStyle().strokePattern(checks()).getStroke());
    }

    @Test
    void pdfaAndCmyk() {
        Document doc = new Document();
        doc.setPdfA("2b");
        TilingPattern cmyk = new TilingPattern(10, 10).fill(new Shape().rect(0, 0, 5, 5), Paint.cmyk(0, 0, 0, 1));
        doc.addPage().drawRect(0, 0, 100, 100, 0, new ShapeStyle().stroke(null).fillPattern(cmyk));
        assertTrue(assertThrows(IllegalStateException.class, doc::toBytes).getMessage().contains("CMYK"));
    }

    @Test
    void editorPages() {
        Document doc = new Document();
        doc.addPage(200, 200);
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(doc.toBytes()));
            EditPage page = editor.page(0);
            page.drawRect(0, 0, 100, 100, 0, new ShapeStyle().stroke(null).fillPattern(checks()));
            page.getUnder().drawRect(100, 100, 100, 100, 0, new ShapeStyle().strokePattern(new LinearGradient(100, 0, 200, 0,
                    List.of(new Gradient.Stop(0, Paint.gray(0)), new Gradient.Stop(1, Paint.gray(1))))));
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            PdfDictionary xobjects = (PdfDictionary) reader.resolve(
                    ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"))).get("XObject"));
            List<Integer> kinds = new ArrayList<>();
            for (String key : xobjects.keySet()) {
                PdfStream form = (PdfStream) reader.resolve(xobjects.get(key));
                PdfDictionary own = (PdfDictionary) form.getDictionary().get("Resources");
                PdfObject pattern = reader.resolve(((PdfDictionary) own.get("Pattern")).get("P1"));
                PdfDictionary d = pattern instanceof PdfStream s ? s.getDictionary() : (PdfDictionary) pattern;
                kinds.add((int) ((PdfInteger) d.get("PatternType")).getValue());
            }
            kinds.sort(null);
            assertEquals(List.of(1, 2), kinds);
        }
    }
}
