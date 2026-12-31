package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.sha256;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SvgTest {

    static final Path SAMPLES = Path.of("..", "testdata", "svg");
    static final List<String> NAMES = List.of("basics", "paths", "viewports", "paint", "images", "text");

    /** The same bytes in the Python and .NET suites. */
    static final String SAMPLES_SHA256 = "67142fd217cee8cdf845a1b5e36f02ad7463dc2812789285c6bbab41dc8138aa";

    static byte[] samplesDocument() throws Exception {
        Document doc = new Document();
        for (String name : NAMES) {
            Svg svg = Svg.open(SAMPLES.resolve(name + ".svg"));
            Page page = doc.addPage(svg.getWidth() + 72, svg.getHeight() + 72);
            page.drawSvg(svg, 36, 36);
        }
        Page page = doc.addPage();
        page.drawSvg(Svg.open(SAMPLES.resolve("basics.svg")), 72, 400, 300.0, null);
        page.drawSvg(Svg.open(SAMPLES.resolve("viewports.svg")), 72, 100, 200.0, 200.0);
        return doc.toBytes();
    }

    @Test
    void samplesAreIdenticalAcrossLanguages() throws Exception {
        assertEquals(SAMPLES_SHA256, sha256(samplesDocument()));
    }

    @Test
    void sizeAndText() throws Exception {
        Svg svg = Svg.open(SAMPLES.resolve("basics.svg"));
        assertEquals(150.0, svg.getWidth());
        assertEquals(90.0, svg.getHeight()); // 200 × 120 CSS pixels
        assertEquals(30.0, Svg.fromString("<svg viewBox=\"0 0 40 20\"/>").getWidth());
        assertEquals(15.0, Svg.fromString("<svg viewBox=\"0 0 40 20\"/>").getHeight());
        assertEquals(72.0, Svg.fromString("<svg width=\"2in\" viewBox=\"0 0 40 20\"/>").getHeight());
        assertEquals(225.0, Svg.fromString("<svg/>").getWidth()); // 300 × 150
        assertEquals(112.5, Svg.fromString("<svg/>").getHeight());
        PdfReader reader = new PdfReader(samplesDocument());
        String text = reader.extractText(0);
        assertTrue(text.contains("Hello") && text.contains("SVG") && text.contains("&lol;")); // no DTD entities
        assertTrue(reader.extractText(5).contains("middle, serif"));
    }

    @Test
    void drawsOnEditedPages() throws Exception {
        Document doc = new Document();
        doc.addPage();
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.page(0).drawSvg(Svg.open(SAMPLES.resolve("paint.svg")), 100, 100, null, 144.0);
        PdfReader out = new PdfReader(editor.toBytes());
        assertNotNull(out.getPages().get(0).get("Resources"));
    }

    private static void fails(String text, String message) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Svg.fromString(text));
        assertTrue(e.getMessage().contains(message), e.getMessage());
    }

    @Test
    void badDocuments() {
        fails("<svg><g></svg>", "not well-formed");
        fails("<svg", "not well-formed");
        fails("<html/>", "not <svg>");
        fails("", "no document element");
        fails("<svg/><svg/>", "more than one document element");
        fails("<svg a=1/>", "unquoted");
        Svg.fromString("<svg width='0'/>"); // a zero width is ignored, as if it were not given
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Svg("<svg>\u00ff</svg>".getBytes(StandardCharsets.ISO_8859_1)));
        assertTrue(e.getMessage().contains("UTF-8"));
        e = assertThrows(IllegalArgumentException.class,
                () -> new Svg("<?xml version=\"1.0\" encoding=\"Shift_JIS\"?><svg/>".getBytes(StandardCharsets.US_ASCII)));
        assertTrue(e.getMessage().contains("encoding"));
        assertEquals(7.5, new Svg("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><svg width=\"10\" height=\"10\"/>"
                .getBytes(StandardCharsets.US_ASCII)).getWidth());
        fails("<svg>" + "<g>".repeat(200) + "</g>".repeat(200) + "</svg>", "deep");
        e = assertThrows(IllegalArgumentException.class,
                () -> new Document().addPage().drawSvg(Svg.fromString("<svg/>"), 0, 0, -1.0, null));
        assertTrue(e.getMessage().contains("positive"));
        assertThrows(NullPointerException.class, () -> new Document().addPage().drawSvg(null, 0, 0));
    }

    @Test
    void useCannotRunAway() {
        // Ten levels of ten uses each would draw 10^10 rectangles.
        StringBuilder parts = new StringBuilder(
                "<svg xmlns:x=\"http://www.w3.org/1999/xlink\"><defs><rect id=\"l0\" width=\"1\" height=\"1\"/>");
        for (int level = 1; level <= 10; level++) {
            parts.append("<g id=\"l").append(level).append("\">");
            parts.append(("<use x:href=\"#l" + (level - 1) + "\"/>").repeat(10));
            parts.append("</g>");
        }
        parts.append("</defs><use href=\"#l10\"/></svg>");
        fails(parts.toString(), String.valueOf(Svg.MAX_WORK));
        // Many rules that each match many elements.
        fails("<svg><style>" + ".a{fill:red}".repeat(20000) + "</style>"
                + "<rect class=\"a\" width=\"1\" height=\"1\"/>".repeat(20000) + "</svg>", String.valueOf(Svg.MAX_WORK));
        // A use of itself or of a group it is in draws nothing; one of another, in turn, stops at a depth.
        String looping = "<svg><g id=\"a\"><rect width=\"5\" height=\"5\"/><use href=\"#a\"/></g><use id=\"u\" href=\"#u\"/>"
                + "<g id=\"b\"><use href=\"#c\"/></g><g id=\"c\"><use href=\"#b\"/><rect width=\"1\" height=\"1\"/></g></svg>";
        Page page = new Document().addPage();
        page.drawSvg(Svg.fromString(looping), 0, 0);
        String content = new String(page.getContent().getData(), StandardCharsets.ISO_8859_1);
        assertTrue(content.split(" re", -1).length + content.split(" m", -1).length - 2 < 200);
    }

    @Test
    void pathsAndValues() {
        String beforeArc = "M10 10 20 20h5v5zl1 1 m0 0 c1 1 2 2 3 3s4 4 5 5q1 1 2 2t3 3";
        List<Svg.Seg> path = Svg.pathData(beforeArc + "a5 5 0 0 1 10 0 L x"); // stops at the error
        List<Svg.Seg> before = Svg.pathData(beforeArc);
        assertEquals('M', path.get(0).kind());
        assertArrayEquals(new double[] {10, 10}, path.get(0).pts());
        assertArrayEquals(new double[] {20, 20}, path.get(1).pts());
        assertTrue(path.stream().anyMatch(s -> s.kind() == 'Z'));
        double[] start = before.get(before.size() - 1).pts();
        double[] end = path.get(path.size() - 1).pts();
        assertEquals(start[start.length - 2] + 10, end[end.length - 2]);
        assertEquals(start[start.length - 1], end[end.length - 1]);
        assertEquals(before.size() + 2, path.size());
        assertTrue(Svg.pathData("L 1 1").isEmpty()); // a path starts with a moveto
        List<Svg.Seg> packed = Svg.pathData("M0 0 A10 10 0 1100 20");
        List<Svg.Seg> spaced = Svg.pathData("M0 0 A10 10 0 1 1 0 20");
        assertEquals(spaced.size(), packed.size());
        for (int i = 0; i < packed.size(); i++) {
            assertArrayEquals(spaced.get(i).pts(), packed.get(i).pts());
        }
        assertArrayEquals(new double[] {0x66 / 255.0, 0x33 / 255.0, 0x99 / 255.0, 1.0}, Svg.color("rebeccapurple"));
        assertArrayEquals(Svg.color("#aabbcc"), Svg.color("#abc"));
        assertEquals(0x88 / 255.0, Svg.color("#0f08")[3]);
        assertArrayEquals(new double[] {1.0, 0.0, 0.5, 1.0}, Svg.color("rgb(100%, 0%, 50%)"));
        assertArrayEquals(new double[] {0.0, 1.0, 0.0, 1.0}, Svg.color("hsl(120, 100%, 50%)"));
        assertNull(Svg.color("bogus"));
        assertNull(Svg.color("#12"));
        assertArrayEquals(new double[] {2, 0, 0, 2, 10, 0}, Svg.transform("translate(10) scale(2)"));
        assertArrayEquals(new double[] {0, 1, -1, 0, 0, 0}, Svg.transform("rotate(90)"));
        assertNull(Svg.transform("skewX(90)"));
        assertNull(Svg.transform("scale("));
        // Arcs too large or too small to work out are lines.
        assertEquals('L', Svg.pathData("M0 0 A1e-300 1e-300 0 0 1 10 0").get(1).kind());
        assertEquals('L', Svg.pathData("M-1e308 0 A1 1 0 0 1 1e308 0").get(1).kind());
    }

    private static Svg svg(String text) {
        return new Svg(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void longTextsAreQuick() {
        assertTimeout(Duration.ofSeconds(10), () -> {
            svg("<svg a=\"" + "&".repeat(1_500_000) + "\"/>"); // nothing is a reference, and none ends
            svg("<svg>" + "<!x>".repeat(500_000) + "</svg>");
            // An element with many classes, tried against many rules; and one rule that wants many of many elements.
            String names = IntStream.range(0, 40_000).mapToObj(i -> "a" + i).collect(Collectors.joining(" "));
            svg("<svg><style>" + ".a0.z{fill:red}".repeat(2000) + "</style><g class=\"" + names + "\"/></svg>");
            fails("<svg><style>" + ".a".repeat(200_000) + "{fill:red}</style>" + "<g class='a'/>".repeat(1000) + "</svg>",
                    String.valueOf(Svg.MAX_WORK));
        });
        // References are still found where they end: at most 11 characters after the ampersand.
        assertEquals("A<A&#00000000065;&;&x<>", Xml.entities("&#x000041;&lt;&#0000000065;&#00000000065;&;&x<>"));
    }
}
