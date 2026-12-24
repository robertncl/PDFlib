package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Cells that span rows, and justified text. */
class RowSpansTest {

    /** Built the same way in the Python and .NET suites. */
    static final String ROW_SPANS_SHA256 = "cbec9aeb17ff6f07f90ba380d3e06960e6da25e6d8d1b7b1e0f40942dd8a4d6f";

    static final String WORDS =
            "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen";

    static final String HTML = "<style>p { text-align: justify } td, th { background: #eef }</style>\n" +
            "<p>A <b>justified</b> paragraph: its lines, <u>but for the last one</u>, are as wide as the page, with\n" +
            "<a href=\"https://example.com/a\">a link that goes on</a> over the lines<br>and a line break, which ends a line that is not\n" +
            "stretched, as the last one is not.</p>\n" +
            "<table border=\"1\" style=\"width: 90%\">\n" +
            "<tr><th rowspan=\"2\">Year</th><th colspan=\"2\">Sales</th></tr>\n" +
            "<tr><th>North</th><th>South</th></tr>\n" +
            "<tr><td rowspan=\"0\">2025</td><td>10</td><td rowspan=\"2\">20<br>21<br>22</td></tr>\n" +
            "<tr><td>11</td></tr>\n" +
            "<tr><td colspan=\"3\">12</td><td>13</td></tr>\n" +
            "</table>\n" +
            "<p dir=\"rtl\" style=\"margin-left: 100pt\">one two three four five six seven eight nine ten, eleven twelve thirteen fourteen</p>\n" +
            "<table border=\"1\" dir=\"rtl\"><tr><td rowspan=\"3\">a</td><td>b</td></tr><tr></tr><tr><td>c</td></tr></table>";

    static Cell cell(String text) {
        return new Cell(text);
    }

    static byte[] sample() {
        Document doc = new Document();
        Table table = new Table(1, 2, 1, 1).padding(3);
        table.addHeaderRow(cell("Group").rowspan(2).valign(Page.VAlign.MIDDLE), "Name", cell("Numbers").colspan(2));
        table.addHeaderRow("(long)", "first", "second");
        for (int i = 0; i < 3; i++) {
            table.addRow(cell("Group " + i + ": " + WORDS).rowspan(3).background(new Color(0.9, 1, 0.9)), WORDS, "1",
                    cell("2").rowspan(2));
            table.addRow(List.of(cell("both").colspan(2).valign(Page.VAlign.BOTTOM)), new Color(1, 1, 0.8));
            if (i == 2) {
                table.addRow(WORDS + " " + WORDS, cell("last").colspan(2).rowspan(9).valign(Page.VAlign.MIDDLE));
            } else {
                table.addRow(WORDS, "3", "4");
            }
        }
        doc.addTable(table, 30, 280, 360, 20, doc.addPage(420, 300), null);
        doc.addTable(table, 30, 150, 360, 20, doc.addPage(420, 160), null);
        doc.addTable(table, 30, 230, 360, 20, doc.addPage(420, 300), null, true);
        doc.addHtml(HTML, new HtmlOptions().pageSize(300, 320).margin(30).size(11));
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(ROW_SPANS_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    /** A table of random cells, each with words of its own. */
    static Table randomTable(Random rng, List<List<String>> cells) {
        int columns = 1 + rng.nextInt(5);
        Table table = Table.columns(columns).size(6).padding(rng.nextInt(4)).rtl(rng.nextInt(3) == 0);
        int words = 0;
        for (int part = 0; part < 2; part++) {
            int[] covers = new int[columns];
            int count = part == 0 ? rng.nextInt(3) : 1 + rng.nextInt(14);
            for (int number = 0; number < count; number++) {
                List<Object> row = new ArrayList<>();
                for (int column = 0; column < columns;) {
                    if (covers[column] > number) {
                        column++;
                        continue;
                    }
                    int span = 1;
                    while (column + span < columns && covers[column + span] <= number && rng.nextInt(3) == 0) {
                        span++;
                    }
                    int rowspan = rng.nextInt(3) == 0 ? 2 + rng.nextInt(5) : 1;
                    java.util.Arrays.fill(covers, column, column + span, number + rowspan);
                    List<String> own = new ArrayList<>();
                    for (int k = new int[] {0, 1, 2, 5, 30}[rng.nextInt(5)]; k > 0; k--) {
                        own.add("w" + words++ + ".");
                    }
                    cells.add(own);
                    row.add(cell(String.join(" ", own)).colspan(span).rowspan(rowspan));
                    column += span;
                }
                if (part == 0) {
                    table.addHeaderRow(row, null);
                } else {
                    table.addRow(row, null);
                }
            }
        }
        return table;
    }

    @Test
    void everyCellIsDrawnOnce() {
        Random rng = new Random(3);
        for (int n = 0; n < 150; n++) {
            List<List<String>> cells = new ArrayList<>();
            Table table = randomTable(rng, cells);
            Document doc = new Document();
            doc.setTagged(true);
            try {
                doc.addTable(table, 10, 190, 200, 10, doc.addPage(220, 200), null, rng.nextBoolean());
            } catch (IllegalArgumentException e) {
                assertTrue(table.getHeaderRows() > 0); // which take the whole page
                continue;
            }
            PdfReader reader = new PdfReader(doc.toBytes());
            List<StructureElement> rows = reader.getStructure().get(0).children().get(0).children();
            assertEquals(table.getHeaderRows() + table.getBodyRows(), rows.size());
            List<List<String>> found = new ArrayList<>();
            for (StructureElement row : rows) {
                for (StructureElement made : row.children()) {
                    List<String> words = new ArrayList<>();
                    Matcher m = Pattern.compile("w[0-9]+\\.").matcher(reader.structureText(made));
                    while (m.find()) {
                        words.add(m.group());
                    }
                    found.add(words);
                }
            }
            assertEquals(cells, found);
        }
    }

    @Test
    void joinedRowsStayTogether() {
        Table table = Table.columns(2);
        for (int i = 0; i < 4; i++) {
            table.addRow(cell("a").rowspan(2), "1");
            table.addRow("2");
        }
        Document doc = new Document();
        TableResult result = doc.addPage().drawTable(table, 0, 100, 200, 40, 0); // room for three rows
        assertEquals(2, result.nextRow());
        assertFalse(result.isSplit());
        assertEquals(0, doc.addPage().drawTable(table, 0, 100, 200, 80, 0).nextRow()); // not for two
        // Where they are split, it is between rows; the cell goes on.
        table = Table.columns(2);
        table.addRow(cell("one\ntwo\nthree\nfour").rowspan(4), "1");
        table.addRow("2");
        table.addRow("3");
        table.addRow("4");
        result = doc.addPage().drawTable(table, 0, 100, 200, 50, null, true);
        assertEquals(2, result.nextRow());
        assertFalse(result.isSplit());
        assertEquals(4, doc.addPage().drawTable(table, 0, 100, 200, 50, result, false).nextRow());
        assertTrue(new PdfReader(doc.toBytes()).extractText(3).contains("three"));
        // A result of another table is not gone on with.
        Table other = Table.columns(1);
        other.addRow("x");
        other.addRow("y");
        other.addRow("z");
        assertEquals(3, doc.addPage().drawTable(other, 0, 100, 200, 0, result, false).nextRow());
    }

    @Test
    void rowsThatDoNotFitTogether() {
        Table table = Table.columns(3);
        assertThrows(IllegalArgumentException.class, () -> table.addRow("a", "b"));
        table.addRow("a", cell("b").rowspan(2), "c");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> table.addRow("a", "b", "c")).getMessage()
                .contains("2 of them not covered"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> table.addRow(cell("a").colspan(2))).getMessage()
                .contains("runs into"));
        table.addRow("a", "c");
        table.addRow("a", "b", "c"); // the cell above has ended
        assertEquals(3, table.getBodyRows());
        assertThrows(IllegalArgumentException.class, () -> cell("x").rowspan(0));
        Table header = Table.columns(2);
        header.addHeaderRow(cell("a").rowspan(5), "b");
        header.addRow("1", "2"); // a header's cell ends with the header
    }

    @Test
    void cellsBreakLines() {
        Document doc = new Document();
        doc.addHtml("<table><tr><td>one<br>two</td></tr></table>");
        assertEquals("one\ntwo", new PdfReader(doc.toBytes()).extractText(0));
    }

    @Test
    void justifiedLinesKeepTheirText() {
        String text = WORDS + " " + WORDS;
        List<String> found = new ArrayList<>();
        for (String align : List.of("left", "justify")) {
            Document doc = new Document();
            doc.addHtml("<p align=" + align + ">" + text + "</p>", new HtmlOptions().pageSize(200, 400).margin(20));
            found.add(new PdfReader(doc.toBytes()).extractText(0));
        }
        assertEquals(found.get(0), found.get(1));
    }
}
