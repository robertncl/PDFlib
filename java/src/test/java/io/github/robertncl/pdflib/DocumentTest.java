package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class DocumentTest {

    static final String TEXT = "The quick brown fox jumps over the lazy dog. ".repeat(3)
            + "Supercalifragilisticexpialidocious-extraordinarily-long-word";

    /** Must produce the same bytes as the Python and .NET suites' sample document. */
    static final String SAMPLE_SHA256 = "dc4fb476c0b6af496778f131bb22c1277c1767c9e84b18bf7e40da439886a5fd";

    static Document sampleDocument() {
        Document doc = new Document();
        doc.getInfo().setTitle("Sample");
        doc.getInfo().setAuthor("pdflib tests");
        Page p1 = doc.addPage(PageSize.A4);
        p1.drawText("Hello, world", 72, 770, "Helvetica-Bold", 24, Color.rgb(0.2, 0.4, 0.6));
        p1.drawTextBox(TEXT, 72, 740, 200, "Times-Roman", 11);
        p1.drawTextBox("Centered line\nand another", 72, 600, 200, "Courier", 10, null, Page.Align.CENTER, null);
        p1.drawTextBox("Right", 72, 560, 200, "Helvetica", 12, null, Page.Align.RIGHT, null);
        p1.drawLine(72, 500, 272, 500, 0.5, Color.rgb(1, 0, 0));
        p1.drawRect(72, 400, 200, 80, Color.BLACK, Color.rgb(0.9, 0.9, 0.9), 2);
        Page p2 = doc.addPage(PageSize.LETTER);
        p2.drawText("Café – “quotes” €5", 72, 700);
        p2.drawText("abc", 72, 650, "Symbol", 14);
        return doc;
    }

    @Test
    void sampleIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(sampleDocument().toBytes());
        assertEquals(SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void sampleStructure() {
        PdfReader reader = new PdfReader(sampleDocument().toBytes());
        assertFalse(reader.isRepaired());
        List<PdfDictionary> pages = reader.getPages();
        assertEquals(2, pages.size());
        assertEquals(PdfArray.of(0, 0, 595.28, 841.89), pages.get(0).get("MediaBox"));
        assertEquals(PdfArray.of(0, 0, 612, 792), pages.get(1).get("MediaBox")); // 612.0 is written as 612
        PdfDictionary fonts = (PdfDictionary) ((PdfDictionary) pages.get(0).get("Resources")).get("Font");
        assertEquals(List.of("F1", "F2", "F3", "F4"), List.copyOf(fonts.keySet()));
        List<String> names = fonts.keySet().stream()
                .map(k -> ((PdfName) ((PdfDictionary) reader.resolve(fonts.get(k))).get("BaseFont")).getValue())
                .toList();
        assertEquals(List.of("Helvetica-Bold", "Times-Roman", "Courier", "Helvetica"), names);
        PdfDictionary fonts2 = (PdfDictionary) ((PdfDictionary) pages.get(1).get("Resources")).get("Font");
        assertEquals(List.of("F4", "F5"), List.copyOf(fonts2.keySet()));
        assertEquals(fonts.get("F4"), fonts2.get("F4"));
        assertEquals(PdfString.text("Sample"), reader.getInfo().get("Title"));
    }

    /** PDFBox, an independent reader, finds the text we drew. */
    @Test
    void textExtractionWithPdfBox() throws Exception {
        try (PDDocument doc = Loader.loadPDF(sampleDocument().toBytes())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(1);
            String first = stripper.getText(doc);
            assertTrue(first.contains("Hello, world"), first);
            assertTrue(first.contains("quick brown fox"), first);
            assertTrue(first.contains("Centered line") && first.contains("Right"), first);
            stripper.setStartPage(2);
            stripper.setEndPage(2);
            assertTrue(stripper.getText(doc).contains("Café – “quotes” €5"));
        }
    }

    @Test
    void textBoxReturnsBottom() {
        Page page = new Document().addPage();
        double bottom = page.drawTextBox("one\ntwo\nthree", 0, 100, 500, "Helvetica", 10, 12.0, Page.Align.LEFT, null);
        assertEquals(100 - 7.18 - 24 - 2.07, bottom, 1e-9);
    }

    @Test
    void errors() {
        Document doc = new Document();
        assertThrows(IllegalStateException.class, doc::toBytes);
        Page page = doc.addPage();
        assertThrows(IllegalArgumentException.class, () -> page.drawText("日本", 0, 0));
        for (double size : new double[] {0, -1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> page.drawText("x", 0, 0, "Helvetica", size));
            assertThrows(IllegalArgumentException.class, () -> page.drawTextBox("x", 0, 0, 100, "Helvetica", size));
        }
        assertThrows(IllegalArgumentException.class, () -> Color.rgb(2, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> doc.addPage(0, 100));
        assertThrows(IllegalArgumentException.class, () -> new Document("9.9"));
    }

    @Test
    void contentBuilder() {
        ContentBuilder c = new ContentBuilder();
        c.saveState().transform(1, 0, 0, 1, 10.5, -3).setLineWidth(0.25);
        c.setFillRgb(1, 0.5, 0).setStrokeGray(0.333333333);
        c.moveTo(0, 0).lineTo(10, 10).curveTo(1, 2, 3, 4, 5, 6).closePath().stroke();
        c.rectangle(0, 0, 10, 10).fill().fillAndStroke();
        c.beginText().setFont("F1", 12).setLeading(14).moveText(72, 700)
                .showText("a(b)".getBytes(StandardCharsets.US_ASCII)).nextLine().endText();
        c.drawXObject("Im1").restoreState();
        assertEquals("q\n1 0 0 1 10.5 -3 cm\n0.25 w\n1 0.5 0 rg\n0.333333 G\n0 0 m\n10 10 l\n1 2 3 4 5 6 c\nh\nS\n"
                + "0 0 10 10 re\nf\nB\nBT\n/F1 12 Tf\n14 TL\n72 700 Td\n(a\\(b\\)) Tj\nT*\nET\n/Im1 Do\nQ\n",
                new String(c.getData(), StandardCharsets.US_ASCII));
    }
}
