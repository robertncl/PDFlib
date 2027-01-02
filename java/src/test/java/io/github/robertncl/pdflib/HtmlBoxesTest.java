package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Borders, padding and backgrounds of blocks in HTML. */
class HtmlBoxesTest {

    /** testdata/boxes.html laid out the same way in the Python and .NET suites. */
    static final String BOXES_SHA256 = "556a720917d781cfa4d76d3a008876175e486c29211ef368ee42aba65702749d";
    static final String BOXES_TAGGED_SHA256 = "27db68867c3ce1ccd97de874eb679b5c4bc0882ba3f8ab4b38f00d7137210586";

    static final Path DATA = Path.of("..", "testdata");

    static String sample(boolean tagged) throws Exception {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.addHtml(Files.readString(DATA.resolve("boxes.html")), new HtmlOptions().pageSize(420, 595).margin(36)
                .size(11).baseDirectory(DATA)
                .addFont("Complex", TrueTypeFont.open(DATA.resolve("font-complex.ttf"))));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(doc.toBytes()));
    }

    /** The lines of each page's content. */
    static List<List<String>> drawn(String html, boolean tagged) {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.addHtml(html, new HtmlOptions().pageSize(300, 300).margin(50).size(10).font("Courier"));
        return doc.getPages().stream().map(page -> Arrays.asList(
                new String(page.getContent().getData(), StandardCharsets.ISO_8859_1).split("\n"))).toList();
    }

    static List<String> block(String style) {
        return drawn("<div style=\"" + style + "\">x</div>", false).get(0);
    }

    /** Where a piece of text starts: x, and y from the top of the page. */
    static double[] place(String html, String text) {
        TextChunk chunk = new PdfReader(HtmlFloatsTest.render(html).toBytes()).extractChunks(0).stream()
                .filter(c -> c.text().strip().equals(text)).findFirst().orElseThrow();
        return new double[] {chunk.x(), 300 - chunk.y()};
    }

    static double below(String html, String a, String b) {
        return place(html, b)[1] - place(html, a)[1];
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(BOXES_SHA256, sample(false));
        assertEquals(BOXES_TAGGED_SHA256, sample(true));
    }

    @Test
    void borderAndPadding() {
        String html = "<div>a</div><div style=\"border: 4pt solid; padding: 6pt 8pt\">b</div><div>c</div>";
        assertEquals(62, place(html, "b")[0], 0.01);
        assertEquals(22, below(html, "a", "b"), 0.01);
        assertEquals(50, place(html, "c")[0], 0.01);
        assertEquals(22, below(html, "b", "c"), 0.01);
        // The background and a ring, before the text.
        assertEquals(List.of("q", "0 0 1 rg", "50 218 200 32 re", "f", "1 0 0 rg", "50 218 200 32 re",
                "54 222 192 24 re", "f*"),
                block("border: 4pt solid #f00; padding: 6pt 8pt; background: #00f").subList(0, 8));
    }

    @Test
    void marginsCollapseThroughBackgroundsOnly() {
        String[][] cases = {{"background: #eee", "32", "64"}, {"border: 1pt solid", "33", "71"},
            {"padding: 1pt", "33", "71"}, {"overflow: hidden", "32", "69"}};
        for (String[] c : cases) {
            String html = "a<div style=\"" + c[0] + "\"><p style=\"margin: 20pt 0\">b</p></div>"
                    + "<p style=\"margin: 5pt 0\">c</p>";
            assertEquals(Double.parseDouble(c[1]), below(html, "a", "b"), 0.01, c[0]);
            assertEquals(Double.parseDouble(c[2]), below(html, "a", "c"), 0.01, c[0]);
        }
    }

    @Test
    void widthsAndHeights() {
        Object[][] widths = {{"width: 100pt; margin: 0 auto", 100}, {"width: 50%; margin-left: auto", 150},
            {"max-width: 100pt; margin: auto", 100}, {"width: 10pt; min-width: 100pt; margin: auto", 100},
            {"width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto", 140},
            {"width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto; box-sizing: border-box", 160},
            {"width: 1000pt; margin: auto", 50}};
        for (Object[] c : widths) {
            assertEquals((Integer) c[1], place("<div style=\"" + c[0] + "\">b</div>", "b")[0], 0.01, c[0].toString());
        }
        assertEquals(150, place("<div dir=\"rtl\"><div dir=\"ltr\" style=\"width: 100pt\">b</div></div>", "b")[0],
                0.01);
        assertEquals(234, place("<div dir=\"rtl\" style=\"border-inline-start: 10pt solid\">b</div>", "b")[0], 0.01);
        Object[][] heights = {{"height: 40pt", 40}, {"min-height: 40pt", 40}, {"height: 5pt", 12},
            {"height: 40pt; padding: 3pt", 46}, {"height: 40pt; padding: 3pt; box-sizing: border-box", 40}};
        for (Object[] c : heights) {
            assertEquals(12 + (Integer) c[1],
                    below("<div>a</div><div style=\"" + c[0] + "\">b</div><div>c</div>", "a", "c"), 0.01,
                    c[0].toString());
        }
    }

    @Test
    void pageBreaks() {
        List<List<String>> pages = drawn("<div style=\"border: 4pt solid #f00; background: #00f\">"
                + "x<br>".repeat(29) + "x</div><p>after</p>", false);
        assertEquals(List.of(16L, 15L),
                pages.stream().map(page -> page.stream().filter(line -> line.contains("Tj")).count()).toList());
        assertEquals("50 50 200 200 re", pages.get(0).get(2));
        assertEquals("50 78 200 172 re", pages.get(1).get(2));
        for (List<String> page : pages) { // the background and three borders each
            assertEquals(4, page.stream().filter("f"::equals).count());
        }
    }

    @Test
    void kindsOfBorders() {
        Object[][] cases = {{"border: 3pt double #f00", "f*", 2}, {"border: 3pt dashed #f00", "S", 4},
            {"border: 3pt dashed #f00; border-radius: 9pt", "S", 1}, {"border: 3pt groove #f00", "f*", 1},
            {"border: solid; border-color: #f00 #0f0 #00f #fff", "f", 4}};
        for (Object[] c : cases) {
            assertEquals((Integer) c[2], (int) block((String) c[0]).stream().filter(c[1]::equals).count(),
                    c[0].toString());
        }
        for (String nothing : List.of("border: 0", "border: none", "border: hidden 3pt", "border-width: 3pt",
                "border: 3pt solid transparent", "border: 3pt solid nocolor", "border: -3pt solid",
                "border: 1 2 3 4 5", "border-radius: 3pt")) {
            List<String> lines = block(nothing);
            assertFalse(lines.contains("f") || lines.contains("f*") || lines.contains("S"), nothing);
        }
    }

    @Test
    void colors() {
        Object[][] cases = {{"rgba(255, 0, 0, .5)", "1 0.5 0.5 rg"}, {"rgb(100% 0% 0% / 50%)", "1 0.5 0.5 rg"},
            {"rgb(0, 0, 255)", "0 0 1 rg"}, {"#f00f", "1 0 0 rg"}, {"#ff0000ff", "1 0 0 rg"}};
        for (Object[] c : cases) {
            assertEquals(c[1], block("background: " + c[0]).get(1), c[0].toString());
        }
        for (String nothing : List.of("#f000", "#ff000000", "rgba(1, 2, 3, 0)", "transparent")) {
            assertFalse(block("background: " + nothing).contains("f"), nothing);
        }
        assertTrue(block("border: 1pt solid rgb(255, 0, 0)").contains("1 0 0 rg"));
    }

    @Test
    void rulesAndTags() {
        assertTrue(drawn("<hr>", false).get(0).contains("S"));
        assertEquals(drawn("<hr>", false), drawn("<hr align=\"left\">", false));
        assertTrue(drawn("<hr width=\"50%\" style=\"margin: 0 auto; height: 4pt; background: red\">", false).get(0)
                .contains("100 246 100 4 re"));
        List<String> page = drawn("<div style=\"border: 4pt solid; background: #eee\">b</div>", true).get(0);
        assertEquals("/Artifact BMC", page.get(0));
        assertTrue(page.indexOf("EMC") < page.indexOf("BT"));
    }

    @Test
    void largeInput() {
        for (String html : List.of("<div style=\"border: 1px solid; padding: 1px\">".repeat(190) + "x ".repeat(3000),
                "<div style=\"border: 1px solid; background: #eee; margin: 3px\">".repeat(190) + "<p>x</p>".repeat(300),
                "<div style=\"border: 3px dashed; border-radius: 50%\"></div>".repeat(5000),
                "<div style=\"border: 99999px solid; padding: 99999px; margin: 99999px\">x</div>".repeat(50),
                "<div style=\"display: flex; border: 1px solid\">".repeat(30) + "x ".repeat(2000))) {
            assertTimeout(Duration.ofSeconds(20), () -> HtmlFloatsTest.render(html));
        }
        for (String style : List.of("border: 500pt solid", "padding: 500pt", "margin: 500pt")) {
            double[] at = place("<div style=\"" + style + "\">b</div>", "b");
            assertTrue(at[0] >= 50 && at[0] <= 250 && at[1] >= 50 && at[1] <= 250, style);
        }
    }
}
