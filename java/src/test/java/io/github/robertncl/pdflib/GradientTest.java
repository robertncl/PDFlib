package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

class GradientTest {

    static final String SAMPLE_SHA256 = "19015311ba6e94e2331fc5ecd20ce686753499add272b68816d3aeb43d4d5512";

    static final List<Gradient.Stop> RAINBOW = List.of(new Gradient.Stop(0, Paint.rgb(1, 0, 0)),
            new Gradient.Stop(0.5, Paint.rgb(0, 1, 0)), new Gradient.Stop(1, Paint.rgb(0, 0, 1)));

    /** Built the same way in the Python and .NET suites. */
    static Document sample() {
        Document doc = new Document();
        Page page = doc.addPage(200, 200);
        LinearGradient rainbow = new LinearGradient(0, 0, 200, 0, RAINBOW);
        page.fillGradient(new Shape().rect(0, 100, 200, 100), rainbow);
        page.fillGradient(new Shape().circle(100, 50, 40), new RadialGradient(100, 50, 0, 100, 50, 40,
                List.of(new Gradient.Stop(0, Paint.gray(1)), new Gradient.Stop(1, Paint.gray(0))), false));
        page.fillGradient(new Shape().rect(10, 10, 30, 30), new LinearGradient(10, 10, 40, 40,
                List.of(new Gradient.Stop(0.25, Paint.cmyk(0, 0, 0, 1)), new Gradient.Stop(0.75, Paint.cmyk(1, 0, 0, 0)))));
        try (GraphicsScope turned = page.rotated(30, 150, 150)) {
            page.fillGradient(new Shape().rect(130, 130, 40, 40).rect(140, 140, 20, 20), rainbow, true);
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
    void pdfboxPaintsTheBlends() throws Exception {
        try (PDDocument doc = Loader.loadPDF(sample().toBytes())) {
            // 72 dpi: one pixel a point, y from the top.
            BufferedImage image = new PDFRenderer(doc).renderImage(0, 1);
            near(new int[] {255, 0, 0}, rgb(image, 1, 50));     // the rainbow's left end: red
            near(new int[] {0, 255, 0}, rgb(image, 100, 20));   // its middle: green
            near(new int[] {0, 0, 255}, rgb(image, 198, 50));   // its right end: blue
            near(new int[] {128, 128, 128}, rgb(image, 120, 150)); // half way out of the radial blend
            assertTrue(rgb(image, 100, 150)[0] > 230);           // white at its center
            near(new int[] {255, 255, 255}, rgb(image, 100, 195)); // outside the shapes nothing is painted
        }
    }

    @Test
    void badGradients() {
        List<Gradient.Stop> one = List.of(new Gradient.Stop(0, Paint.gray(1)));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(0, 0, 1, 1, one));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(0, 0, 1, 1,
                List.of(new Gradient.Stop(0, Paint.gray(1)), new Gradient.Stop(0, Paint.gray(0)))));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(0, 0, 1, 1,
                List.of(new Gradient.Stop(0, Paint.gray(1)), new Gradient.Stop(1.5, Paint.gray(0)))));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(0, 0, 1, 1,
                List.of(new Gradient.Stop(0, Paint.gray(1)), new Gradient.Stop(1, Paint.rgb(1, 0, 0)))));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(5, 5, 5, 5, RAINBOW));
        assertThrows(IllegalArgumentException.class, () -> new LinearGradient(0, 0, Double.POSITIVE_INFINITY, 0, RAINBOW));
        assertThrows(IllegalArgumentException.class, () -> new RadialGradient(0, 0, 0, 0, 0, 0, RAINBOW));
        assertThrows(IllegalArgumentException.class, () -> new RadialGradient(0, 0, -1, 0, 0, 5, RAINBOW));
        Page page = new Document().addPage();
        assertThrows(IllegalArgumentException.class,
                () -> page.fillGradient(new Shape(), new LinearGradient(0, 0, 1, 1, RAINBOW)));
    }

    @Test
    void editorAndPdfa() {
        Document doc = new Document();
        doc.addPage(100, 100);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.page(0).fillGradient(new Shape().rect(0, 0, 100, 100), new LinearGradient(0, 0, 100, 0, RAINBOW));
        PdfReader reader = new PdfReader(editor.toBytes());
        PdfDictionary forms = (PdfDictionary) ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources")))
                .get("XObject");
        PdfStream form = (PdfStream) reader.resolve(forms.get("Over1"));
        PdfDictionary resources = (PdfDictionary) reader.resolve(form.getDictionary().get("Resources"));
        assertEquals(List.of("Sh1"), List.copyOf(((PdfDictionary) resources.get("Shading")).entries().keySet()));
        Document pdfa = new Document();
        pdfa.setPdfA("2B");
        pdfa.addPage().fillGradient(new Shape().rect(0, 0, 10, 10), new LinearGradient(0, 0, 10, 0,
                List.of(new Gradient.Stop(0, Paint.cmyk(0, 0, 0, 1)), new Gradient.Stop(1, Paint.cmyk(0, 0, 0, 0)))));
        assertThrows(IllegalStateException.class, pdfa::toBytes);
    }
}
