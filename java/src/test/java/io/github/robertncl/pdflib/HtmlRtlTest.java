package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class HtmlRtlTest {
    private static final Path DATA = Path.of("..", "testdata");

    /** testdata/rtl.html laid out the same way in the Python and .NET suites. */
    private static final String SHA = "15788828d8038aba35948f65e4bbc26f113ef87e74ec3c3b44f146dd6bfde731";
    private static final String TAGGED_SHA = "0c0aaa83c273c4644ff50f8397d6d9a93c7fc2ed86d2be2beb047d821069eb3f";

    private static TrueTypeFont font() throws IOException {
        return TrueTypeFont.open(DATA.resolve("font-complex.ttf"));
    }

    private static String sample(boolean tagged) throws Exception {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.addHtml(Files.readString(DATA.resolve("rtl.html")), new HtmlOptions().baseDirectory(DATA).pageSize(420, 595)
                .margin(36).addFont("Complex", font()));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(doc.toBytes()));
    }

    /** The text drawn on one line, from left to right. */
    private static List<TextChunk> chunks(String html) {
        Document doc = new Document();
        doc.addHtml(html, new HtmlOptions());
        return new PdfReader(doc.toBytes()).extractChunks(0).stream().filter(c -> !c.text().isBlank())
                .sorted((a, b) -> Double.compare(a.x(), b.x())).toList();
    }

    private static String seen(String html) {
        return chunks(html).stream().map(TextChunk::text).collect(Collectors.joining()).replace(" ", "");
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SHA, sample(false));
        assertEquals(TAGGED_SHA, sample(true));
    }

    @Test
    void orderOfStyles() {
        assertEquals(".onetwo3", seen("<p dir=\"rtl\">one <b>two</b> 3.</p>"));
        assertEquals("twoone!", seen("<p dir=\"rtl\"><bdi>one!</bdi> <bdi>two</bdi></p>"));
        assertEquals("cbad", seen("<p><bdo dir=\"rtl\">abc</bdo> d</p>"));
        assertEquals("b.a.", seen("<p dir=\"rtl\"><span dir=\"ltr\">a.</span><span dir=\"ltr\">b.</span></p>"));
        assertEquals("dcba", seen("<p style=\"unicode-bidi: bidi-override; direction: rtl\">abcd</p>"));
        assertEquals("(a)", seen("<p dir=\"rtl\">(a)</p>")); // brackets are mirrored
        assertEquals("abc", seen("<p>a&lrm;b&zwj;c</p>"));
        assertTrue(seen("<p dir=\"rtl\">ab\u05d0</p>").contains("?"));
    }

    @Test
    void alignment() {
        double right = 595.28 - 54;
        String line = "style=\"font-family: Courier; font-size: 10pt\"";
        assertEquals(54, chunks("<p " + line + ">abc</p>").get(0).x(), 0.02);
        assertEquals(right - 18, chunks("<p dir=rtl " + line + ">abc</p>").get(0).x(), 0.02);
        List<TextChunk> list = chunks("<ol dir=rtl " + line + "><li>abc</ol>");
        assertEquals("abc", list.get(0).text());
        assertEquals(right - 30 - 18, list.get(0).x(), 0.02);
        assertEquals(".1", list.get(1).text());
        assertEquals("second", chunks("<table dir=\"rtl\"><tr><td>first<td>second</table>").get(0).text());
    }

    @Test
    void tablesFromRightToLeft() {
        Document doc = new Document();
        doc.addTable(new Table(1, 3).rtl(true).addRow("one", "two"), 100, 700, 200);
        for (TextChunk c : new PdfReader(doc.toBytes()).extractChunks(0)) {
            assertEquals(c.text().equals("one") ? 254 : 104, c.x(), 0.02);
        }
    }
}
