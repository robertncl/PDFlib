package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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

class TransparencyTest {

    static final String SAMPLE_SHA256 = "d06b1e27ceb97951b3d44de3d842a87a77243094fa5d91a0812019f04462d4ac";

    private static ShapeStyle fill(Paint color) {
        return new ShapeStyle().stroke(null).fill(color);
    }

    private static List<Gradient.Stop> stops(double... offsetAndGray) {
        List<Gradient.Stop> stops = new ArrayList<>();
        for (int i = 0; i < offsetAndGray.length; i += 2) {
            stops.add(new Gradient.Stop(offsetAndGray[i], Paint.gray(offsetAndGray[i + 1])));
        }
        return stops;
    }

    /** Built the same way in the Python and .NET suites. */
    static Document sample() {
        Document doc = new Document();
        Page page = doc.addPage(300, 300);
        page.drawShape(new Shape().rect(20, 150, 160, 120), fill(Paint.rgb(1, 0, 0)));
        try (var b = page.blend(BlendMode.MULTIPLY)) {
            page.drawShape(new Shape().circle(180, 210, 60), fill(Paint.rgb(0, 0, 1)));
        }
        try (var b = page.blend(BlendMode.MULTIPLY)) { // the same resource again
            page.drawShape(new Shape().rect(250, 250, 20, 20), fill(Paint.rgb(0, 1, 0)));
        }
        LinearGradient fade = new LinearGradient(20, 0, 280, 0, stops(0, 1, 1, 0));
        try (var m = page.softMask(fade)) {
            page.drawShape(new Shape().rect(20, 20, 260, 100), fill(Paint.rgb(0, 0.6, 0)));
        }
        try (var r = page.rotated(30, 150, 150); var o = page.opacity(0.8); var b = page.blend(BlendMode.SCREEN)) {
            RadialGradient glow = new RadialGradient(150, 150, 0, 150, 150, 60, stops(0, 1, 0.7, 0.5, 1, 0));
            try (var m = page.softMask(glow)) {
                page.drawText("Glow", 120, 145, "Helvetica", 24);
            }
        }
        Page second = doc.addPage(200, 100);
        second.drawShape(new Shape().rect(0, 0, 200, 100), fill(Paint.rgb(1, 1, 0)));
        try (var b = second.blend(BlendMode.DIFFERENCE); var m = second.softMask(fade)) {
            second.drawShape(new Shape().rect(0, 0, 200, 100), fill(Paint.gray(1)));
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
    void pdfboxPaintsTheBlendsAndMasks() throws Exception {
        try (PDDocument doc = Loader.loadPDF(sample().toBytes())) {
            // 72 dpi: one pixel a point, y from the top.
            BufferedImage image = new PDFRenderer(doc).renderImage(0, 1);
            near(new int[] {255, 0, 0}, rgb(image, 40, 60));      // red alone
            near(new int[] {0, 0, 255}, rgb(image, 220, 90));     // blue alone (multiplied with white)
            near(new int[] {0, 0, 0}, rgb(image, 160, 90));       // red multiplied by blue: black
            near(new int[] {0, 153, 0}, rgb(image, 22, 230));     // the mask shows the green at its left end
            near(new int[] {128, 204, 128}, rgb(image, 150, 230)); // half way: half the green
            near(new int[] {255, 255, 255}, rgb(image, 278, 230)); // and hides it at the right end
            BufferedImage second = new PDFRenderer(doc).renderImage(1, 1);
            // White by difference over yellow is blue where the mask shows it, gray where it is half.
            near(new int[] {0, 0, 255}, rgb(second, 21, 50));
            near(new int[] {128, 128, 128}, rgb(second, 150, 50));
        }
    }

    @Test
    void resources() {
        PdfReader reader = new PdfReader(sample().toBytes());
        PdfDictionary resources = (PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"));
        PdfDictionary states = (PdfDictionary) reader.resolve(resources.get("ExtGState"));
        assertEquals(List.of("GS1", "BM1", "BM2", "SM1", "SM2"), new ArrayList<>(states.keySet()));
        assertEquals(new PdfName("Multiply"), ((PdfDictionary) states.get("BM1")).get("BM"));
        PdfDictionary mask = (PdfDictionary) ((PdfDictionary) states.get("SM1")).get("SMask");
        assertEquals(new PdfName("Luminosity"), mask.get("S"));
        PdfStream group = (PdfStream) reader.resolve(mask.get("G"));
        assertEquals("/Sh1 sh\n", new String(reader.decodeStream(group), StandardCharsets.ISO_8859_1));
        assertEquals(PdfArray.of(0, 0, 300, 300), group.getDictionary().get("BBox"));
    }

    @Test
    void areaIn() {
        assertArrayEquals(new double[] {0, -300, 200, 0}, Page.areaIn(new double[] {0, 1, -1, 0, 0, 0}, new double[] {0, 0, 300, 200}));
        assertArrayEquals(new double[] {-5, -10, 45, 40}, Page.areaIn(new double[] {2, 0, 0, 2, 10, 20}, new double[] {0, 0, 100, 100}));
    }

    @Test
    void checks() {
        Page page = new Document().addPage();
        assertThrows(IllegalArgumentException.class, () -> page.blend(null));
        assertThrows(IllegalArgumentException.class, () -> page.softMask(null));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> page.softMask(new LinearGradient(0, 0, 1, 0,
                List.of(new Gradient.Stop(0, Paint.rgb(1, 0, 0)), new Gradient.Stop(1, Paint.rgb(0, 0, 1))))))
                .getMessage().contains("gray"));
        GraphicsScope scope = page.blend(BlendMode.SCREEN);
        GraphicsScope inner = page.softMask(new LinearGradient(0, 0, 1, 0, stops(0, 0, 1, 1)));
        assertThrows(IllegalStateException.class, scope::close);
        inner.close();
        scope.close();
    }

    @Test
    void editorPages() {
        Document doc = new Document();
        doc.addPage(200, 200);
        for (boolean incremental : new boolean[] {false, true}) {
            Editor editor = new Editor(new PdfReader(doc.toBytes()));
            EditPage page = editor.page(0);
            LinearGradient fade = new LinearGradient(0, 0, 200, 0, stops(0, 0, 1, 1));
            try (var m = page.softMask(fade); var b = page.blend(BlendMode.DARKEN)) {
                page.drawShape(new Shape().rect(0, 0, 200, 200), fill(Paint.rgb(0, 0, 1)));
            }
            try (var m = page.getUnder().softMask(fade)) {
                page.getUnder().drawText("Under", 10, 10);
            }
            PdfReader reader = new PdfReader(editor.toBytes(incremental));
            PdfDictionary xobjects = (PdfDictionary) reader.resolve(
                    ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"))).get("XObject"));
            int masks = 0;
            for (String key : xobjects.keySet()) {
                PdfStream form = (PdfStream) reader.resolve(xobjects.get(key));
                PdfDictionary own = (PdfDictionary) form.getDictionary().get("Resources");
                if (own.get("ExtGState") instanceof PdfDictionary states) {
                    PdfStream group = (PdfStream) reader.resolve(
                            ((PdfDictionary) ((PdfDictionary) states.get("SM1")).get("SMask")).get("G"));
                    assertEquals(PdfArray.of(0, 0, 200, 200), group.getDictionary().get("BBox"));
                    masks++;
                }
            }
            assertEquals(2, masks);
            assertEquals("Under", reader.extractText(0));
        }
    }
}
