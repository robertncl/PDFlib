package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;

/** Table rows split between pages. */
class TableSplitTest {

    /** The same in the Python and .NET suites. */
    static final String SPLIT_SHA256 = "08e84b691bf69b0384e00d66a306a24e0207b159f9ed427fc9c174c66a44a408";

    static String lines(String prefix, int count) {
        return IntStream.range(0, count).mapToObj(i -> prefix + " " + i).collect(Collectors.joining("\n"));
    }

    static Table tallTable() {
        Table t = new Table(1, 2).size(12).padding(5);
        t.addHeaderRow("Part", "Text");
        t.addRow("first", "one line");
        t.addRow(new Cell("tall").valign(Page.VAlign.BOTTOM).background(new Color(1, 1, 0.8)), lines("line", 40));
        t.addRow("after", "the row after");
        return t;
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        // A row taller than a page is split over three pages; the others are whole.
        doc.addTable(tallTable(), 20, 280, 260, 20, doc.addPage(300, 300), null);
        // With splitRows, every row that reaches the end of a page is split there.
        Table t = Table.columns(3).size(10);
        t.addHeaderRow("A", "B", "C");
        for (int i = 0; i < 6; i++) {
            t.addRow(lines("a" + i, 3 + i), lines("b" + i, 1), new Cell(lines("c" + i, 5)).align(Page.Align.RIGHT));
        }
        doc.addTable(t, 20, 280, 260, 20, doc.addPage(300, 300), null, true);
        return doc.toBytes();
    }

    static List<String> pageTexts(byte[] data) {
        PdfReader reader = new PdfReader(data);
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < reader.getPages().size(); i++) {
            texts.add(reader.extractText(i));
        }
        return texts;
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SPLIT_SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    @Test
    void aRowTallerThanAPageIsSplit() {
        Document doc = new Document();
        TableResult result = doc.addTable(tallTable(), 20, 280, 260, 20, doc.addPage(300, 300), null);
        List<String> texts = pageTexts(doc.toBytes());
        assertEquals(3, texts.size());
        assertSame(doc.getPages().get(2), result.page());
        assertEquals(3, result.nextRow());
        List<Integer> found = new ArrayList<>();
        for (String text : texts) {
            String[] words = text.split("\\s+");
            for (int i = 0; i + 1 < words.length; i++) {
                if (words[i].equals("line") && words[i + 1].matches("\\d+")) {
                    found.add(Integer.parseInt(words[i + 1]));
                }
            }
            assertEquals("Part Text", text.lines().findFirst().orElseThrow().strip());
        }
        assertEquals(IntStream.range(0, 40).boxed().toList(), found);
        // The tall row would not fit on a new page either, so it starts at once, below the first row.
        assertEquals(List.of("Part", "Text", "first", "one", "line", "tall", "line", "0"),
                Arrays.asList(texts.get(0).strip().split("\\s+")).subList(0, 8));
        assertTrue(texts.get(2).contains("after"));
        assertTrue(texts.get(0).lines().anyMatch(l -> l.strip().equals("tall line 0"))); // parts align to the top
    }

    static Table fourLineRows() {
        Table t = Table.columns(1).size(10);
        for (int i = 0; i < 12; i++) {
            t.addRow(lines("r" + i, 4));
        }
        return t;
    }

    @Test
    void rowsThatFitOnANewPageMoveWhole() {
        Document doc = new Document();
        doc.addTable(fourLineRows(), 20, 280, 260, 20, doc.addPage(300, 300), null);
        List<String> texts = pageTexts(doc.toBytes());
        for (int i = 0; i < 12; i++) {
            String marker = "r" + i + " ";
            assertEquals(1, texts.stream().filter(t -> t.contains(marker)).count(), marker);
        }
    }

    @Test
    void splitRowsFillThePages() {
        Document doc = new Document();
        TableResult result = doc.addTable(fourLineRows(), 20, 280, 260, 20, doc.addPage(300, 300), null, true);
        List<String> texts = pageTexts(doc.toBytes());
        assertTrue(IntStream.range(0, 12).anyMatch(i -> texts.stream().filter(t -> t.contains("r" + i + " ")).count() == 2));
        List<String> found = texts.stream().flatMap(String::lines).map(String::strip).toList();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            for (int j = 0; j < 4; j++) {
                expected.add("r" + i + " " + j);
            }
        }
        assertEquals(expected, found);
        assertEquals(12, result.nextRow());
        assertFalse(result.isSplit());
    }

    @Test
    void drawTableGoesOnFromAResult() {
        Table t = new Table(1, 1).size(10).padding(2);
        t.addRow(lines("x", 10), lines("y", 3));
        t.addRow("next", "row");
        Document doc = new Document();
        Page first = doc.addPage(200, 200);
        TableResult result = first.drawTable(t, 10, 100, 180, 40, 0);
        assertEquals(0, result.nextRow());
        assertFalse(result.isSplit());
        assertEquals(100, result.bottom());
        result = first.drawTable(t, 10, 100, 180, 40, null, true);
        assertEquals(0, result.nextRow());
        assertTrue(result.isSplit());
        assertEquals(100 - (9.25 + 3 * 12 + 4), result.bottom()); // 4 lines: 9.25 points tall, 12 apart
        Page second = doc.addPage(200, 200);
        result = second.drawTable(t, 10, 190, 180, 10, result, false);
        assertEquals(2, result.nextRow());
        assertFalse(result.isSplit());
        List<String> texts = pageTexts(doc.toBytes());
        assertEquals(List.of("x", "0", "y", "0", "x", "1", "y", "1", "x", "2", "y", "2", "x", "3"),
                Arrays.asList(texts.get(0).strip().split("\\s+")));
        String[] words = texts.get(1).strip().split("\\s+");
        assertEquals("x 4", words[0] + " " + words[1]);
        assertEquals("next row", words[words.length - 2] + " " + words[words.length - 1]);
        // A row number alone starts the row again from its first line.
        doc.addPage(200, 200).drawTable(t, 10, 190, 180, 10, 0);
        assertTrue(pageTexts(doc.toBytes()).get(2).strip().startsWith("x 0"));
    }

    @Test
    void splitRowsAreOneElementInTheStructure() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            List<String> order = new ArrayList<>();
            StructureTest.walk(pdf, pdf.getDocumentCatalog().getStructureTreeRoot(), StructureTest.markedText(pdf), order);
            String joined = String.join("|", order);
            StringBuilder tall = new StringBuilder("<Document>|<Table>|<TR>|<TH>|Part|<TH>|Text|<TR>|<TD>|first|<TD>|oneline|"
                    + "<TR>|<TD>|tall|<TD>|");
            tall.append(IntStream.range(0, 14).mapToObj(i -> "line" + i).collect(Collectors.joining()));
            tall.append('|').append(IntStream.range(14, 30).mapToObj(i -> "line" + i).collect(Collectors.joining()));
            tall.append('|').append(IntStream.range(30, 40).mapToObj(i -> "line" + i).collect(Collectors.joining()));
            tall.append("|<TR>|<TD>|after|<TD>|therowafter|<Table>|");
            assertTrue(joined.startsWith(tall.toString()), joined.substring(0, Math.min(400, joined.length())));
            assertEquals(2, joined.split("<TH>\\|Part", -1).length - 1 + joined.split("<TH>\\|A\\|", -1).length - 1);
            assertEquals(1 + 6, joined.substring(joined.lastIndexOf("<Table>")).split("<TR>", -1).length - 1);
        }
    }

    @Test
    void stillTooTall() {
        Table t = Table.columns(1).size(40);
        t.addHeaderRow(String.join("\n", java.util.Collections.nCopies(6, "header")));
        t.addRow("body");
        Document doc = new Document();
        Page page = doc.addPage(300, 300);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> doc.addTable(t, 20, 280, 260, 20, page, null));
        assertTrue(e.getMessage().contains("not even one line"), e.getMessage());
    }

    @Test
    void aTallFirstRowLeavesNoEmptyPage() {
        Table t = Table.columns(1).size(10);
        t.addRow(lines("x", 40));
        Document doc = new Document();
        TableResult result = doc.addTable(t, 20, 280, 260, 20, doc.addPage(300, 300), null);
        List<String> texts = pageTexts(doc.toBytes());
        assertEquals(2, texts.size());
        assertTrue(texts.get(0).strip().startsWith("x 0"));
        assertSame(doc.getPages().get(1), result.page());
    }

    @Test
    void htmlRowsTallerThanAPage() {
        String words = IntStream.range(0, 600).mapToObj(i -> "w" + i).collect(Collectors.joining(" "));
        Document doc = new Document();
        doc.addHtml("<table><tr><td>" + words + "</td></tr></table>", new HtmlOptions().pageSize(300, 300));
        List<String> texts = pageTexts(doc.toBytes());
        assertTrue(texts.size() > 1);
        assertEquals(words, String.join(" ", texts).strip().replaceAll("\\s+", " "));
    }

    private static List<List<String>> pageWords(Document doc) {
        return pageTexts(doc.toBytes()).stream().map(t -> List.of(t.strip().split("\\s+"))).toList();
    }

    @Test
    void aCellGoesOnInAnotherDocument() throws Exception {
        // Every document has the characters of what it shows, wherever a cell began.
        TrueTypeFont font = TrueTypeFont.open(Path.of("..", "testdata", "font.ttf"));
        Table t = new Table(1, 1).font(font).size(20);
        t.addRow(new Cell("Hello\nworld").rowspan(3), "ПриветHello\nПривет,\nHello\nworld");
        t.addRow("world");
        t.addRow("Hello\nПривет");
        Document first = new Document();
        Document second = new Document();
        Document third = new Document();
        TableResult a = first.addPage(300, 100).drawTable(t, 10, 90, 280, 10, null, true);
        TableResult b = second.addPage(300, 100).drawTable(t, 10, 90, 280, 10, a, true);
        TableResult c = second.addPage(300, 100).drawTable(t, 10, 90, 280, 10, b, true);
        first.addPage(300, 200).drawTable(t, 10, 190, 280, 10, c, true);
        first.addPage(300, 200).drawTable(t, 10, 190, 280, 10, b, true);
        third.addPage(300, 200).drawTable(t, 10, 190, 280, 10, a, true);
        assertEquals(List.of(0, 1, 2), List.of(a.nextRow(), b.nextRow(), c.nextRow()));
        assertEquals(List.of(List.of("Hello", "ПриветHell", "world", "o", "Привет,"), List.of("Привет"),
                List.of("world", "Hello", "Привет")), pageWords(first));
        assertEquals(List.of(List.of("Hello", "world"), List.of("world", "Hello")), pageWords(second));
        assertEquals(List.of(List.of("Hello", "world", "world", "Hello", "Привет")), pageWords(third));
    }

    @Test
    void workBeyondTheCells() {
        // What a table draws again is counted, the same way in the Python and .NET suites.
        Table t = Table.columns(3).size(10);
        t.addHeaderRow("Part", new Cell("two words").colspan(2));
        t.addRow(new Cell("tall").rowspan(40), lines("line", 90), "");
        for (int i = 0; i < 39; i++) {
            t.addRow("row " + i, "");
        }
        t.work = new Table.Work();
        Document doc = new Document();
        doc.addTable(t, 20, 280, 260, 20, doc.addPage(300, 300), null);
        assertEquals(8, doc.getPages().size());
        assertEquals(4230, t.work.steps);
        t.work.steps = Table.MAX_WORK - 4229;
        Exception e = assertThrows(IllegalArgumentException.class,
                () -> doc.addTable(t, 20, 280, 260, 20, doc.addPage(300, 300), null));
        assertTrue(e.getMessage().contains("steps beyond their cells"), e.getMessage());
        t.work = null; // no limit for tables made in code
        doc.addTable(t, 20, 280, 260, 20, doc.addPage(300, 300), null);
    }

    @Test
    void longCellsAreQuick() throws Exception {
        Table t = Table.columns(1).font(TrueTypeFont.open(Path.of("..", "testdata", "font.ttf"))).size(10);
        t.addRow("Hello world ".repeat(80000));
        Document doc = new Document();
        assertTimeout(Duration.ofSeconds(15), () -> doc.addTable(t, 50, 800, 495, 50, null, null, true));
        assertTrue(doc.getPages().size() > 100);
    }
}
