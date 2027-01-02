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
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Floats in HTML. */
class HtmlFloatsTest {

    /** testdata/floats.html laid out the same way in the Python and .NET suites. */
    static final String FLOATS_SHA256 = "b30c7ecffba5a45074a4f67b110be91432c0260d0bb63f9749dcdfe93176f755";
    static final String FLOATS_TAGGED_SHA256 = "41ffc1706ceae8ef3dd96a4c9b19270fe8b6d40506b1d4c0f250fc6d8bf7cd2b";

    static final Path DATA = Path.of("..", "testdata");
    /** 60 by 60 points. */
    static final String IMAGE = "<img src=\"gray.jpg\" width=\"80\" height=\"80\" alt=\"\" style=\"float: left\">";

    static Document render(String html) {
        Document doc = new Document();
        doc.addHtml(html, new HtmlOptions().pageSize(300, 300).margin(50).size(10).font("Courier").baseDirectory(DATA));
        return doc;
    }

    static double x(String html, String text) {
        return new PdfReader(render(html).toBytes()).extractChunks(0).stream()
                .filter(c -> c.text().strip().equals(text)).findFirst().orElseThrow().x();
    }

    static String sample(boolean tagged) throws Exception {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.addHtml(Files.readString(DATA.resolve("floats.html")), new HtmlOptions().pageSize(420, 595).margin(36)
                .size(11).baseDirectory(DATA)
                .addFont("Complex", TrueTypeFont.open(DATA.resolve("font-complex.ttf"))));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(doc.toBytes()));
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(FLOATS_SHA256, sample(false));
        assertEquals(FLOATS_TAGGED_SHA256, sample(true));
    }

    @Test
    void sidesClearAndColumns() {
        String sides = "<div><span style=\"float: left\">L</span><span style=\"float: right\">R</span>text"
                + "<br clear=\"all\">below</div>";
        assertEquals(50, x(sides, "L"), 0.01);
        assertEquals(244, x(sides, "R"), 0.01);
        assertEquals(56, x(sides, "text"), 0.01);
        assertEquals(50, x(sides, "below"), 0.01);
        assertEquals(50, x("<div>" + IMAGE + "</div><p style=\"clear: left\">after</p>", "after"), 0.01);
        String columns = "<div style=\"float: left; width: 50%\">one</div><div style=\"float: left; width: 50%\">two</div>";
        assertEquals(150, x(columns, "two"), 0.01);
        assertEquals(113, x(IMAGE + "<table><tr><td>cell</td></tr></table>", "cell"), 0.01);
        assertEquals(53, x(IMAGE + "<table width=\"250\"><tr><td>cell</td></tr></table>", "cell"), 0.01);
    }

    @Test
    void pages() {
        // A float that does not fit starts a page, and the line it is in goes with it.
        Document doc = render("<div>" + "line<br>".repeat(12) + "here " + IMAGE + " and on</div>");
        assertEquals(2, doc.getPages().size());
        assertFalse(new PdfReader(doc.toBytes()).extractText(0).contains("here"));
        // One that is higher than a page is a block, on as many pages as it needs.
        doc = render("<div style=\"float: right; width: 50%\">" + "line<br>".repeat(40) + "end</div><p>after</p>");
        assertEquals(3, doc.getPages().size());
        assertTrue(new PdfReader(doc.toBytes()).extractText(2).contains("after"));
    }

    @Test
    void drawnOverBackgrounds() {
        Document doc = render("<div style=\"background: #00f\"><div style=\"float: left; background: #f00\">x</div>"
                + "<p>a</p><p>b</p></div>");
        String data = new String(doc.getPages().get(0).getContent().getData(), StandardCharsets.ISO_8859_1);
        String before = data.substring(0, data.indexOf("1 0 0 rg"));
        assertEquals(2, before.split("0 0 1 rg", -1).length);
    }

    @Test
    void largeInput() {
        for (String html : List.of("<div style=\"float: left\">".repeat(190) + "x ".repeat(1000),
                "<div style=\"float: left; width: 90%\">".repeat(190) + "x ".repeat(5000), IMAGE.repeat(2000),
                IMAGE + "\u0628".repeat(20000),
                "<p>" + "word <span style=\"float: right\">f</span> ".repeat(2000))) {
            assertTimeout(Duration.ofSeconds(20), () -> render(html));
        }
        render("<table width=\"4\"><tr><td>x</td></tr></table>"); // used to be refused
    }
}
