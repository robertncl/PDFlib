package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.ShapeStyle.LineCap;
import io.github.robertncl.pdflib.ShapeStyle.LineJoin;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

class GraphicsTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** The sample drawn the same way in the Python and .NET suites. */
    static final String GRAPHICS_SHA256 = "560115a3f5417a2e14500af0f39658f3ff394954e84b2abd09ccf2ad3fc883b4";

    static byte[] sample() {
        Document doc = new Document();
        Page page = doc.addPage(400, 300);
        page.drawLine(10, 10, 390, 10, new ShapeStyle().stroke(Color.rgb(1, 0, 0)).lineWidth(2)
                .dash(new double[] {6, 3}, 1).cap(LineCap.ROUND));
        page.drawRect(20, 20, 100, 60, 8, new ShapeStyle().stroke(Color.rgb(0, 0, 1)).fill(Paint.gray(0.9))
                .lineWidth(1.5).join(LineJoin.ROUND));
        page.drawCircle(200, 150, 40, new ShapeStyle().stroke(null).fill(Paint.cmyk(0, 0.5, 1, 0)));
        page.drawEllipse(260, 100, 120, 60, new ShapeStyle().stroke(Paint.gray(0.2)).lineWidth(3).dash(1, 2));
        page.drawPolygon(new ShapeStyle().fill(Color.rgb(0, 1, 0)).join(LineJoin.BEVEL), 20, 200, 80, 280, 140, 200);
        page.drawPolyline(new ShapeStyle().stroke(Color.rgb(0.5, 0, 0.5)).lineWidth(4).cap(LineCap.SQUARE)
                .join(LineJoin.MITER), 160, 200, 200, 280, 240, 200, 280, 280);
        Shape star = new Shape().moveTo(320, 210).lineTo(350, 290).lineTo(380, 210).lineTo(310, 260)
                .lineTo(390, 260).close();
        page.drawShape(star, new ShapeStyle().stroke(null).fill(Color.rgb(1, 0.8, 0)).evenOdd(true));
        try (var faint = page.opacity(0.4)) {
            try (var turned = page.rotated(30, 200, 150)) {
                page.drawText("Graphics", 150, 150, "Helvetica", 24, Paint.cmyk(0.1, 0.2, 0.3, 0.4));
            }
        }
        try (var clipped = page.clip(new Shape().rect(20, 100, 60, 60).circle(50, 130, 20), true)) {
            page.drawRect(0, 90, 120, 80, null, Color.rgb(1, 0, 1), 1);
        }
        try (var skewed = page.transform(1, 0, 0.3, 1, 0, 0); var turned = page.rotated(90, 325, 45)) {
            page.drawRect(300, 20, 50, 50, Color.BLACK, null, 1);
        }
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(GRAPHICS_SHA256, HtmlTest.sha256(sample()));
    }

    @Test
    void sampleContent() {
        PdfReader reader = new PdfReader(sample());
        String text = new String(reader.decodeStream((PdfStream) reader.resolve(reader.getPages().get(0).get("Contents"))),
                StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("[6 3] 1 d\n1 J\n1 0 0 RG\n10 10 m\n390 10 l\nS"));
        assertTrue(text.contains("0 0.5 1 0 k\n240 150 m\n240 172.09139 222.09139 190 200 190 c"));
        assertTrue(text.contains("\nW*\nn\n"));
        assertTrue(text.contains("/GS1 gs\n"));
        assertTrue(text.contains("0.866025 0.5 -0.5 0.866025 101.794919 -79.903811 cm"));
        assertTrue(text.contains("0 1 -1 0 370 -280 cm"));
    }

    @Test
    void pdfboxRendersTheShapes() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            BufferedImage image = new PDFRenderer(pdf).renderImage(0, 1);
            // y is down in the image: a point (x, y) of the page is pixel (x, 300 - y).
            int circle = image.getRGB(200, 300 - 150);
            assertTrue(((circle >> 16) & 0xFF) > 200 && (circle & 0xFF) < 80, "orange CMYK fill"); // red high, blue low
            assertEquals(0xFFFFFF, image.getRGB(200, 300 - 195) & 0xFFFFFF); // just above the circle
            int ring = image.getRGB(25, 300 - 105); // in the clip square, outside its circle
            assertEquals(0xFF00FF, ring & 0xFFFFFF);
            assertEquals(0xFFFFFF, image.getRGB(50, 300 - 130) & 0xFFFFFF); // the circle is cut out (even-odd)
            assertEquals(0xFFFFFF, image.getRGB(10, 300 - 95) & 0xFFFFFF); // outside the clip
            int star = image.getRGB(350, 300 - 245); // the star's center: overlapped twice, so unfilled
            assertEquals(0xFFFFFF, star & 0xFFFFFF);
        }
    }

    @Test
    void opacityResources() {
        Document doc = new Document();
        Page page = doc.addPage();
        try (var a = page.opacity(0.5)) {
            page.drawRect(0, 0, 1, 1, Color.BLACK, null, 1);
        }
        try (var b = page.opacity(0.5)) {
            page.drawRect(0, 0, 1, 1, Color.BLACK, null, 1);
        }
        try (var c = page.opacity(1)) {
            page.drawRect(0, 0, 1, 1, Color.BLACK, null, 1);
        }
        assertEquals(Map.of("GS1", 0.5, "GS2", 1.0), page.getOpacities());
        PdfReader reader = new PdfReader(doc.toBytes());
        PdfDictionary states = (PdfDictionary) ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources")))
                .get("ExtGState");
        assertEquals(new PdfName("ExtGState"), ((PdfDictionary) states.get("GS1")).get("Type"));
    }

    @Test
    void badArguments() {
        Page page = new Document().addPage();
        assertThrows(IllegalArgumentException.class, () -> Paint.gray(1.5));
        assertThrows(IllegalArgumentException.class, () -> Paint.cmyk(0, 0, 0, -1));
        assertThrows(IllegalArgumentException.class, () -> new ShapeStyle().dash(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new ShapeStyle().dash(-1));
        assertThrows(IllegalArgumentException.class, () -> new ShapeStyle().lineWidth(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> page.drawShape(new Shape(), new ShapeStyle()));
        assertThrows(IllegalArgumentException.class, () -> page.opacity(1.5));
        assertThrows(IllegalArgumentException.class, () -> page.transform(1, 2, 2, 4, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> page.rotated(Double.POSITIVE_INFINITY, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> page.clip(new Shape()));
        assertThrows(IllegalStateException.class, () -> new Shape().lineTo(1, 1));
        assertThrows(IllegalStateException.class, () -> new Shape().rect(0, 0, 1, 1).lineTo(2, 2));
        assertThrows(IllegalArgumentException.class, () -> new Shape().moveTo(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new Shape().polygon(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Shape().circle(0, 0, -1));
        assertFalse(new Shape().rect(0, 0, 10, 10).isEmpty());
    }

    @Test
    void scopesCloseInOrder() {
        Document doc = new Document();
        Page page = doc.addPage();
        GraphicsScope outer = page.opacity(0.5);
        GraphicsScope inner = page.rotated(10, 0, 0);
        assertThrows(IllegalStateException.class, outer::close);
        inner.close();
        inner.close(); // closing twice does nothing
        IllegalStateException e = assertThrows(IllegalStateException.class, doc::toBytes);
        assertTrue(e.getMessage().contains("still open on a page"));
        outer.close();
        doc.toBytes();
    }

    @Test
    void pdfaDoesNotAllowCmyk() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(TESTDATA.resolve("font.ttf"));
        Document doc = new Document();
        doc.setPdfA("2B");
        Page page = doc.addPage();
        page.drawText("Hello", 10, 10, font, 12, Paint.gray(0.5));
        try (var faint = page.opacity(0.5)) {
            page.drawCircle(50, 50, 10, new ShapeStyle().fill(Color.rgb(1, 0, 0)));
        }
        doc.toBytes();
        page.drawRect(0, 0, 10, 10, Paint.cmyk(0, 0, 0, 1), null, 1);
        IllegalStateException e = assertThrows(IllegalStateException.class, doc::toBytes);
        assertTrue(e.getMessage().contains("CMYK"));
    }

    @Test
    void editorDrawsWithOpacity() {
        Document doc = new Document();
        doc.addPage().drawText("Hello", 72, 720, "Helvetica", 12, null);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        EditPage page = editor.page(0);
        try (var faint = page.opacity(0.25); var turned = page.rotated(45, 300, 400)) {
            page.drawText("DRAFT", 200, 400, "Helvetica", 80, Color.rgb(1, 0, 0));
        }
        page.getUnder().drawCircle(100, 100, 50, new ShapeStyle().stroke(null).fill(Paint.gray(0.9)));
        PdfReader reader = new PdfReader(editor.toBytes(false));
        PdfDictionary xobjects = (PdfDictionary) reader.resolve(
                ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"))).get("XObject"));
        PdfStream over = (PdfStream) reader.resolve(xobjects.get("Over1"));
        PdfDictionary states = (PdfDictionary) ((PdfDictionary) reader.resolve(over.getDictionary().get("Resources")))
                .get("ExtGState");
        assertEquals(0.25, ((PdfReal) ((PdfDictionary) states.get("GS1")).get("ca")).getValue(), 1e-9);
        assertTrue(reader.extractText(0).contains("DRAFT"));
    }
}
