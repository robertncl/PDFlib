package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class TableTest {

    static final String TABLE_SHA256 = "0eb52af1c33a42f6167e48cde41d84e9d299eb5247f29ce9a08c46f13fd30549";

    static Table invoice() {
        Table t = new Table(1, 3, 1, 1.5).size(9).headerBackground(new Color(0.85, 0.9, 1));
        t.addHeaderRow("#", "Description", "Qty", "Price");
        for (int i = 0; i < 40; i++) {
            t.addRow(List.of(String.valueOf(i + 1),
                    i % 4 == 0 ? "A longer description that has to wrap onto a second line" : "Item " + (i + 1),
                    new Cell(String.valueOf(i % 5 + 1)).align(Page.Align.CENTER),
                    new Cell((i * 7) % 100 + ".50").align(Page.Align.RIGHT)),
                    i % 2 == 1 ? new Color(0.96, 0.96, 0.96) : null);
        }
        t.addRow(new Cell("Total").colspan(3).align(Page.Align.RIGHT).font("Helvetica-Bold")
                        .background(new Color(1, 1, 0.8)),
                new Cell("1234.00").align(Page.Align.RIGHT).valign(Page.VAlign.BOTTOM).color(new Color(0.6, 0, 0)));
        return t;
    }

    static byte[] sample() {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Invoice", 50, 800, "Helvetica-Bold", 16);
        TableResult result = doc.addTable(invoice(), 50, 780, 495, 60, page, 800.0);
        result.page().drawText("Thank you", 50, result.bottom() - 20);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(TABLE_SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    @Test
    void flowsAcrossPagesWithHeaders() throws Exception {
        byte[] data = sample();
        PdfReader reader = new PdfReader(data);
        assertEquals(2, reader.getPages().size());
        String first = reader.extractText(0);
        String second = reader.extractText(1);
        assertTrue(first.startsWith("Invoice\n# Description Qty Price\n1 A longer description"), first);
        assertTrue(second.startsWith("# Description Qty Price\n"));
        assertTrue(second.contains("Total 1234.00") && second.strip().endsWith("Thank you"));
        for (int n = 1; n <= 40; n++) {
            assertTrue(first.contains("\n" + n + " ") != second.contains("\n" + n + " "));
        }
        // PDFBox, an independent reader, sees the same text.
        try (PDDocument pdf = Loader.loadPDF(data)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(2);
            assertTrue(stripper.getText(pdf).contains("Total"));
        }
    }

    @Test
    void drawTableStopsAndResumes() {
        Table t = invoice();
        Document doc = new Document();
        Page page = doc.addPage();
        TableResult result = page.drawTable(t, 50, 300, 400, 100, 0);
        assertSame(page, result.page());
        assertTrue(result.nextRow() > 0 && result.nextRow() < t.getBodyRows());
        assertTrue(result.bottom() >= 100 && result.bottom() < 300);
        assertEquals(t.getBodyRows(), doc.addPage().drawTable(t, 50, 800, 400, 0, result.nextRow()).nextRow());
        Page empty = doc.addPage();
        assertEquals(0, empty.drawTable(t, 50, 110, 400, 100, 0).nextRow());
        assertEquals(0, empty.getContent().getData().length);
    }

    @Test
    void rowHeights() {
        Table t = Table.columns(2).size(10).padding(5).leading(14).border(0, Color.BLACK).headerBackground(null);
        t.addRow("one line", "first\nsecond\nthird");
        Page page = new Document().addPage();
        TableResult result = page.drawTable(t, 0, 500, 200);
        assertEquals(500 - (9.25 + 2 * 14 + 10), result.bottom(), 1e-9);
    }

    @Test
    void editorPagesAndTrueTypeCells() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(Path.of("..", "testdata", "font.ttf"));
        Table t = new Table(1, 1).font(font).headerFont(font);
        t.addHeaderRow("Hello", "Привет");
        t.addRow("中文", new Cell("😀").align(Page.Align.CENTER));
        Document doc = new Document();
        doc.addPage();
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.page(0).drawTable(t, 72, 700, 300);
        String text = new PdfReader(editor.toBytes(true)).extractText(0);
        assertTrue(text.contains("Hello Привет") && text.contains("中文"), text);
    }

    @Test
    void checks() {
        assertThrows(IllegalArgumentException.class, () -> Table.columns(0));
        assertThrows(IllegalArgumentException.class, () -> new Table(1, -1));
        Table t = Table.columns(3);
        assertThrows(IllegalArgumentException.class, () -> t.addRow("a", "b"));
        assertThrows(IllegalArgumentException.class, () -> t.addRow("a", new Cell("b").colspan(3)));
        t.addRow("a", "b", "c");
        assertThrows(IllegalArgumentException.class, () -> t.addHeaderRow("x", "y", "z"));
        assertThrows(IllegalArgumentException.class, () -> new Cell("x").colspan(0));
        Page page = new Document().addPage();
        Table narrow = Table.columns(3).padding(10);
        narrow.addRow("a", "b", "c");
        assertThrows(IllegalArgumentException.class, () -> page.drawTable(narrow, 0, 500, 30));
        assertThrows(IllegalArgumentException.class, () -> page.drawTable(t, 0, 500, 300, 0, 5));
        Table tall = Table.columns(1).size(40);
        tall.addRow(String.join("\n", java.util.Collections.nCopies(30, "line")));
        assertThrows(IllegalArgumentException.class, () -> new Document().addTable(tall, 50, 800, 400));
        Table bad = Table.columns(1);
        bad.addRow("中文");
        assertThrows(IllegalArgumentException.class, () -> page.drawTable(bad, 0, 500, 100));
    }
}
