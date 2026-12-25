package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HtmlTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** testdata/sample.html laid out the same way in the Python and .NET suites. */
    static final String HTML_SHA256 = "eac13f20b0f3de3d68906e83c3e22c90a9bcb7388d0c817649bd56143070eb55";
    static final String HTML_TAGGED_SHA256 = "c4d27e1ca7f5393c284f50655e20b88ed781a34c74d1b7c7a1413d9073246f61";

    static byte[] sample(boolean tagged) throws Exception {
        Document doc = new Document();
        doc.setTagged(tagged);
        String html = Files.readString(TESTDATA.resolve("sample.html"), StandardCharsets.UTF_8);
        doc.addHtml(html, new HtmlOptions().baseDirectory(TESTDATA)
                .addFont("PdfLib Test", TrueTypeFont.open(TESTDATA.resolve("font.ttf"))));
        return doc.toBytes();
    }

    static byte[] render(String html, HtmlOptions options) {
        Document doc = new Document();
        doc.addHtml(html, options);
        return doc.toBytes();
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static List<String> text(byte[] data) {
        PdfReader reader = new PdfReader(data);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < reader.getPages().size(); i++) {
            out.add(reader.extractText(i));
        }
        return out;
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(HTML_SHA256, sha256(sample(false)));
        assertEquals(HTML_TAGGED_SHA256, sha256(sample(true)));
    }

    @Test
    void pdfboxReadsTheSample() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample(false))) {
            assertEquals(5, pdf.getNumberOfPages());
            assertEquals("The HTML sample", pdf.getDocumentInformation().getTitle());
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(1);
            String first = stripper.getText(pdf);
            assertTrue(first.startsWith("HTML & CSS sample"), first);
            assertTrue(first.contains("• First item"), first);
            assertTrue(first.contains("IV. Four"), first);
            assertTrue(!first.contains("not shown"), first);
            stripper.setStartPage(5);
            stripper.setEndPage(5);
            assertEquals("Last chapter\nThe end. Back to the top or the tables.", stripper.getText(pdf).strip());

            List<String> links = new ArrayList<>();
            for (int p = 0; p < pdf.getNumberOfPages(); p++) {
                for (PDAnnotation a : pdf.getPage(p).getAnnotations()) {
                    PDAnnotationLink link = (PDAnnotationLink) a;
                    if (link.getAction() instanceof PDActionURI uri) {
                        links.add(p + " " + uri.getURI());
                    } else {
                        PDPageDestination d = (PDPageDestination) link.getDestination();
                        links.add(p + " -> " + pdf.getPages().indexOf(d.getPage()));
                    }
                }
            }
            assertEquals(List.of("0 https://example.com/a%20path?q=%C3%BC", "0 -> 4", "4 -> 0", "4 -> 2"), links);
            assertEquals("[HTML & CSS sample, [Third level, [Fourth, [Fifth, [Sixth]]], Tables, Last chapter]]",
                    titles(pdf.getDocumentCatalog().getDocumentOutline()).toString());
        }
    }

    static List<Object> titles(PDOutlineNode node) {
        List<Object> out = new ArrayList<>();
        for (PDOutlineItem item : node.children()) {
            out.add(item.getTitle());
            if (item.hasChildren()) {
                out.add(titles(item));
            }
        }
        return out;
    }

    @Test
    void pageBreaksAndMargins() {
        byte[] data = render("<p>one</p><p style='page-break-before: always'>two</p>"
                + "<div style='break-after: page'>three</div>",
                new HtmlOptions().margins(10, 20, 30, 40).pageSize(300, 200));
        assertEquals(List.of("one", "two\nthree"), text(data));
        assertEquals(40.0, new PdfReader(data).extractChunks(0).get(0).x());
    }

    @Test
    void longDocumentsFlowOverPages() {
        StringBuilder html = new StringBuilder();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            html.append("<p>Paragraph ").append(i).append("</p>");
            expected.add("Paragraph " + i);
        }
        List<String> pages = text(render(html.toString(), null));
        assertTrue(pages.size() > 2);
        assertEquals(expected, List.of(String.join("\n", pages).split("\n")));
    }

    @Test
    void imagesStayInTheBaseDirectory(@TempDir Path dir) throws Exception {
        Files.createDirectory(dir.resolve("inside"));
        Files.copy(TESTDATA.resolve("gray.jpg"), dir.resolve("inside").resolve("a.jpg"));
        Files.copy(TESTDATA.resolve("gray.jpg"), dir.resolve("secret.jpg"));
        String html = "<img src='a.jpg' alt='A'><img src='../secret.jpg' alt='S'><img src='%61.jpg' alt='P'>";
        byte[] data = render(html, new HtmlOptions().baseDirectory(dir.resolve("inside")));
        assertEquals(1, new PdfReader(data).getImages(0).size());
        assertEquals(List.of("S"), text(data));
        assertEquals(List.of("ASP"), text(render(html, null)));
    }

    @Test
    void linksCannotLeadOutOfTheBaseDirectory(@TempDir Path dir) throws Exception {
        Path inside = Files.createDirectory(dir.resolve("inside"));
        Files.copy(TESTDATA.resolve("gray.jpg"), inside.resolve("a.jpg"));
        Files.copy(TESTDATA.resolve("gray.jpg"), dir.resolve("secret.jpg"));
        try {
            Files.createSymbolicLink(inside.resolve("up"), dir);
            Files.createSymbolicLink(inside.resolve("s.jpg"), dir.resolve("secret.jpg"));
            Files.createSymbolicLink(inside.resolve("ok.jpg"), inside.resolve("a.jpg"));
        } catch (java.io.IOException | UnsupportedOperationException e) {
            org.junit.jupiter.api.Assumptions.abort("symbolic links cannot be made here");
        }
        String html = "<img src='up/secret.jpg' alt='L'><img src='s.jpg' alt='F'><img src='ok.jpg' alt='K'>";
        byte[] data = render(html, new HtmlOptions().baseDirectory(inside));
        assertEquals(1, new PdfReader(data).getImages(0).size());
        assertEquals(List.of("LF"), text(data));
    }

    @Test
    void badImageSourcesShowTheirAltText(@TempDir Path dir) throws Exception {
        // A null byte in a path, and an image of a kind that cannot be embedded (a 12-bit JPEG).
        String jpeg12 = java.util.Base64.getEncoder().encodeToString(
                HexFormat.of().parseHex("ffd8ffc0000b0c0002000301000000ffda"));
        String html = "<img src='%00' alt='N'><img src='a%00b.jpg' alt='M'><img src='data:image/jpeg;base64,"
                + jpeg12 + "' alt='J'>";
        assertEquals(List.of("NMJ"), text(render(html, new HtmlOptions().baseDirectory(dir))));
    }

    @Test
    void parserAndCss() {
        Html.Parser p = Html.parse("<p>one<p>two<ul><li>a<li>b</ul><table><tr><td>1<td>2<tr><td>3</table>");
        List<String> tags = new ArrayList<>();
        for (Object kid : p.root.kids) {
            tags.add(((Html.Node) kid).tag);
        }
        assertEquals(List.of("p", "p", "ul", "table"), tags);
        assertEquals("&<ABé &bogus;&amp��", Html.decode("&amp;&lt;&#65;&#x42;&eacute;&nbsp;&bogus;&amp&#0;&#xD800;"));
        List<Html.Rule> rules = new ArrayList<>();
        Html.stylesheet("/* c */ p, .a, #b, td.c.d, div p { color: red ! important; x } @media x { p { y: 1 } } "
                + "@import 'x'; ul { margin: 1pt }", rules);
        assertEquals(5, rules.size());
        assertEquals(List.of(new Html.Declaration("color", "red")), rules.get(0).declarations);
        assertEquals(List.of("c", "d"), rules.get(3).classes);
        assertEquals(12.0, Html.length("16px", 12, 12));
        assertEquals(List.of(1.0, 0.5, 0.0), List.of(Html.color("rgb(100%, 50%, 0%)")[0],
                Html.color("rgb(100%, 50%, 0%)")[1], Html.color("rgb(100%, 50%, 0%)")[2]));
    }

    @Test
    void badArgumentsAndHostileInput() {
        assertThrows(IllegalArgumentException.class, () -> render("<p>x", new HtmlOptions().margin(500)));
        assertThrows(IllegalArgumentException.class, () -> render("<p>x", new HtmlOptions().size(0)));
        assertEquals(List.of("deep"), text(render("<div>".repeat(5000) + "deep" + "</div>".repeat(5000), null)));
        assertEquals(List.of("bold"), text(render("<b>".repeat(3000) + "bold", null)));
        assertEquals("?" + "<".repeat(100),
                text(render("<p>&#99999999999;<" + "<".repeat(100) + "a", null)).get(0).replace("\n", ""));
        // thousands of rules and elements: each element is tried only against the rules that may apply to it
        StringBuilder page = new StringBuilder("<style>").append("@x;".repeat(300000));
        for (int i = 0; i < 20000; i++) {
            page.append(".c").append(i).append(", #i").append(i).append(" { font-weight: bold }");
        }
        page.append("</style>");
        for (int i = 0; i < 2000; i++) {
            page.append("<p class=c").append(i).append(">x");
        }
        assertTrue(text(render(page.toString(), null)).get(0).startsWith("x\nx\n"));
        // rules that all apply to every element are refused before anything is drawn
        Document document = new Document();
        assertThrows(IllegalArgumentException.class, () -> document.addHtml(
                "<style>" + "p{color:red}".repeat(10000) + "</style>" + "<p>x".repeat(5000)));
        assertEquals(0, document.getPages().size());
    }

    @Test
    void tablesWithFarMoreColumnsThanCellsAreRefused() {
        for (String page : List.of(
                "<table border=1><tr><td colspan=1000>a" + "<tr><td>b".repeat(2000) + "</table>", // empty cells
                "<table><tr>" + "<td colspan=1000>".repeat(10000) + "</table>", // columns
                // rows of many columns
                "<table><tr>" + "<td colspan=1000 rowspan=60000>".repeat(100) + "<tr>".repeat(1000) + "</table>",
                // tables that are only measured, to place others next to them
                "<div style='float:left'><table><tr><td colspan=1000>a" + "<tr><td>b".repeat(1200) + "</table></div>")) {
            Exception e = assertThrows(IllegalArgumentException.class, () -> render(page, null));
            assertTrue(e.getMessage().contains("steps beyond their cells"), e.getMessage());
        }
        // the usual ways to write a cell that spans every column
        assertTrue(text(render("<table border=1><tr><td colspan=100>title" + "<tr><td>a<td>b<td>c".repeat(300)
                + "</table>", null)).get(0).startsWith("title\nabc\nabc\n"));
    }
}
