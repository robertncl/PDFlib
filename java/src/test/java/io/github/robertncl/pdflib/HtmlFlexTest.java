package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Flex containers in HTML. */
class HtmlFlexTest {

    /** testdata/flex.html laid out the same way in the Python and .NET suites. */
    static final String FLEX_SHA256 = "f629763ccbd225bd68c13990cb2d05ee547affface51a65b89eb52587005548d";
    static final String FLEX_TAGGED_SHA256 = "71ddebb08852e29bd25f68272b806618dc086640e0b733518d36e461d353c967";

    static final Path DATA = Path.of("..", "testdata");

    /** 200 by 200 points of room, in Courier: letters are 6 points wide. */
    static Document render(String html) {
        Document doc = new Document();
        doc.addHtml(html, new HtmlOptions().pageSize(300, 300).margin(50).size(10).font("Courier").baseDirectory(DATA));
        return doc;
    }

    /** Where items a, b and c, of these styles, start in a row of 200 points. */
    static long[] xs(String style, String... items) {
        StringBuilder html = new StringBuilder("<div style=\"display: flex; " + style + "\">");
        for (int i = 0; i < items.length; i++) {
            html.append("<div style=\"").append(items[i]).append("\">").append((char) ('a' + i)).append("</div>");
        }
        PdfReader reader = new PdfReader(render(html + "</div>").toBytes());
        long[] out = new long[items.length];
        for (var chunk : reader.extractChunks(0)) {
            out[chunk.text().charAt(0) - 'a'] = Math.round(chunk.x()) - 50;
        }
        return out;
    }

    static String sample(boolean tagged) throws Exception {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.addHtml(Files.readString(DATA.resolve("flex.html")), new HtmlOptions().pageSize(420, 595).margin(36)
                .size(11).baseDirectory(DATA)
                .addFont("Complex", TrueTypeFont.open(DATA.resolve("font-complex.ttf"))));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(doc.toBytes()));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(FLEX_SHA256, sample(false));
        assertEquals(FLEX_TAGGED_SHA256, sample(true));
    }

    @Test
    void justifyGrowAndShrink() {
        String w = "width: 20pt"; // 140 points are left
        assertArrayEquals(new long[] {0, 30, 60}, xs("gap: 10pt", w, w, w));
        assertArrayEquals(new long[] {70, 90, 110}, xs("justify-content: center", w, w, w));
        assertArrayEquals(new long[] {0, 90, 180}, xs("justify-content: space-between", w, w, w));
        assertArrayEquals(new long[] {35, 90, 145}, xs("justify-content: space-evenly", w, w, w));
        assertArrayEquals(new long[] {180, 160, 140}, xs("flex-direction: row-reverse", w, w, w));
        assertArrayEquals(new long[] {0, 160, 180}, xs("", w, w + "; margin-left: auto", w));
        assertArrayEquals(new long[] {20, 0, 40}, xs("", w, w + "; order: -1", w + "; order: 1"));
        assertArrayEquals(new long[] {0, 50, 150}, xs("", "flex: 1", "flex: 2", "flex: 1"));
        assertArrayEquals(new long[] {0, 148, 194}, xs("", "width: 200pt", "width: 200pt; flex-shrink: 3", ""));
        assertArrayEquals(new long[] {0, 30, 115}, xs("", "flex: 1; max-width: 30pt", "flex: 1", "flex: 1"));
        assertArrayEquals(new long[] {0, 0}, xs("", "flex: none; width: 150pt", "flex: none; width: 100pt"));
    }

    @Test
    void pages() {
        // A row that fits on a page is not split.
        Document doc = render("line<br>".repeat(12)
                + "<div style=\"display: flex\"><div>A<br>a<br>a<br>a<br>a<br>a</div><div>b</div></div>");
        assertEquals(2, doc.getPages().size());
        assertFalse(new PdfReader(doc.toBytes()).extractText(0).contains("A"));
        // The items of one that does not go on side by side, a table too.
        StringBuilder text = new StringBuilder();
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("<div>").append(i).append("</div>");
            rows.append(i < 20 ? "<tr><td>r" + i : "");
        }
        doc = render("<div style=\"display: flex\"><div style=\"flex: 1\">" + text + "</div><table style=\"flex: 1\">"
                + rows + "</table></div>end");
        assertEquals(3, doc.getPages().size());
        PdfReader reader = new PdfReader(doc.toBytes());
        assertTrue(reader.extractText(1).contains("r19"));
        assertTrue(reader.extractText(2).contains("end"));
    }

    @Test
    void largeInput() {
        for (String html : List.of("<div style=\"display: flex; flex: 1\">".repeat(190) + "x ".repeat(5000),
                "<div style=\"display: flex\">"
                        + "<div style=\"flex: 1 1 0; min-width: 0; max-width: 0.001px\"></div>".repeat(5000),
                "<div style=\"display: flex\"><div>a</div><div style=\"flex: 1\">".repeat(100)
                        + "<p>word word</p>".repeat(1000))) {
            assertTimeout(Duration.ofSeconds(20), () -> render(html));
        }
    }
}
