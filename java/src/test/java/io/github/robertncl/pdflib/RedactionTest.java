package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SignatureTest.sha256;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RedactionTest {

    static final Path SAMPLE = Path.of("..", "testdata", "redaction", "sample.pdf");
    static final double[][] AREAS = {{205, 716, 75, 12}, {113, 697, 31.5, 10}, {200, 590, 180, 105}};

    /** The same bytes in the Python and .NET suites. */
    static final String REDACTED_SHA256 = "48e8b5fc66e358ef88b1d5fd68ce308abbf83da85ed3ba86082de3c30d645417";

    static byte[] redacted() throws Exception {
        Editor editor = new Editor(new PdfReader(Files.readAllBytes(SAMPLE)));
        for (double[] a : AREAS) {
            editor.page(0).redact(a[0], a[1], a[2], a[3]);
        }
        return editor.toBytes(false);
    }

    static boolean contains(byte[] data, String text) {
        return new String(data, StandardCharsets.ISO_8859_1).contains(text);
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(REDACTED_SHA256, sha256(redacted()));
    }

    /** A tagged page whose secrets are said again elsewhere: the same bytes in the Python and .NET suites. */
    @Test
    void whatRepeatsTheContentGoesToo() throws Exception {
        Editor editor = new Editor(new PdfReader(Files.readAllBytes(SAMPLE.resolveSibling("tagged.pdf"))));
        editor.page(0).redact(0, 500, 612, 300);
        byte[] data = editor.toBytes();
        assertEquals("d352fcf4d7c42deebc3b20a2f15359f916db64760cb02af0da0baec71c061971", sha256(data));
        PdfReader reader = new PdfReader(data);
        assertEquals("KEEP span\nKEEP in a form\nKEEP last", reader.structureText(reader.getStructure().get(0)));
    }

    /** The file with every stream decoded, to look for what should be gone. */
    private static String all(byte[] data) {
        PdfReader reader = new PdfReader(data);
        StringBuilder out = new StringBuilder(new String(data, StandardCharsets.ISO_8859_1));
        for (int number : reader.getObjectNumbers()) {
            if (reader.get(number) instanceof PdfStream stream) {
                try {
                    out.append(new String(reader.decodeStream(stream), StandardCharsets.ISO_8859_1));
                } catch (PdfSyntaxException e) {
                    continue; // one that is damaged on purpose
                }
            }
        }
        return out.toString();
    }

    private static Set<String> names(PdfReader reader, int page, String kind) {
        PdfDictionary resources = (PdfDictionary) reader.resolve(reader.getPages().get(page).get("Resources"));
        return ((PdfDictionary) reader.resolve(resources.get(kind))).keySet();
    }

    /** Patterns, soft masks, gradients, clips and annotations that hold a secret: see make_hidden.py. */
    @Test
    void whatTheContentDoesNotDrawItself() throws Exception {
        byte[] original = Files.readAllBytes(SAMPLE.resolveSibling("hidden.pdf"));
        Editor editor = new Editor(new PdfReader(original));
        for (int i = 0; i < 10; i++) {
            editor.page(i).redact(50, 50, 50, 50);
        }
        byte[] data = editor.toBytes();
        assertEquals("68058197f2addcac954c417b06e66f7edbdfb38b1517a06877c5a33931abd09b", sha256(data)); // as in Python and .NET
        String before = all(original);
        String after = all(data);
        for (String secret : List.of("SECRET", "SEC\0\0\0RET", "60.125", "90.125")) { // words, a mesh, and corners of clips
            assertTrue(before.contains(secret) && !after.contains(secret), secret);
        }
        for (String kept : "01 02 03 04 05 06 07 09 10 16".split(" ")) {
            assertTrue(after.contains("KEEP" + kept), kept);
        }
        PdfReader reader = new PdfReader(data);
        // Page 4 also paints with its first pattern before and after what is under the area.
        assertEquals(Set.of("P0R1", "P1R1", "P2R1"), names(reader, 3, "Pattern"));
        assertEquals(Set.of("P0", "P1R1", "P2R1"), names(reader, 4, "Pattern")); // a small cell that shows whole elsewhere
        assertEquals(Set.of("G0R1", "G1"), names(reader, 5, "ExtGState"));
        assertEquals(Set.of("Axial", "Steps"), names(reader, 7, "Shading"));
        assertEquals(1, ((PdfArray) reader.getPages().get(9).get("Annots")).size());
    }

    /** The resources of other pages, forms and fonts name what a page drew: see make_listed.py. */
    @Test
    void originalsThatAreOnlyNamedLeaveTheFile() throws Exception {
        byte[] original = Files.readAllBytes(SAMPLE.resolveSibling("listed.pdf"));
        Editor editor = new Editor(new PdfReader(original));
        for (int i = 0; i < 30; i += 2) {
            editor.page(i).redact(0, 0, 200, 200);
        }
        editor.page(29).redact(0, 0, 200, 200);
        byte[] data = editor.toBytes();
        assertEquals("6247d5d730496476f5e22019459a2e6b333b29c5b59fbaf8455cdccccee1530b", sha256(data)); // as in Python and .NET
        String before = all(original);
        String after = all(data);
        for (String word : "KEEP02 KEEP03 KEEP05 KEEP06 KEEP08 KEEP10 KEEP13".split(" ")) {
            assertTrue(before.contains(word) && after.contains(word), word);
        }
        assertTrue(before.contains("SECRET16") && !after.contains("SECRET"));
    }

    /** Text extraction follows a font that a graphics state sets, too. */
    @Test
    void aFontThatAGraphicsStateSets() throws Exception {
        PdfReader reader = new PdfReader(Files.readAllBytes(SAMPLE.resolveSibling("hidden.pdf")));
        List<String> chunks = TextExtractor.extractChunks(reader, reader.getPages().get(6)).stream()
                .filter(c -> !c.text().equals("SECRET11")).map(c -> c.text() + " " + c.x() + " " + c.y()).toList();
        assertEquals(List.of("SECRET10 55.0 80.0", "KEEP10 20.0 150.0"), chunks);
    }

    @Test
    void textIsRemovedAndTheRestKeepsItsPlace() throws Exception {
        PdfReader original = new PdfReader(Files.readAllBytes(SAMPLE));
        TextChunk before = TextExtractor.extractChunks(original, original.getPages().get(0)).stream()
                .filter(c -> c.text().equals("words")).findFirst().orElseThrow();
        PdfReader reader = new PdfReader(redacted());
        List<TextChunk> chunks = TextExtractor.extractChunks(reader, reader.getPages().get(0));
        assertEquals(List.of("Name: John Smith, SSN", "Kerned", "words", "Next line via quote: hid", "Spaced words with",
                "Form text: "), chunks.stream().map(TextChunk::text).toList());
        TextChunk words = chunks.get(2);
        assertEquals(before.x(), words.x(), 1e-9);
        assertEquals(before.y(), words.y(), 1e-9);
        PdfDictionary page = reader.getPages().get(0);
        PdfDictionary xobjects = (PdfDictionary) reader.resolve(((PdfDictionary) reader.resolve(page.get("Resources")))
                .get("XObject"));
        assertEquals(Set.of("Im1R1", "Fm1R1", "Over1"), xobjects.keySet());
        java.io.ByteArrayOutputStream drawn = new java.io.ByteArrayOutputStream();
        for (PdfObject item : ((PdfArray) reader.resolve(page.get("Contents"))).items()) {
            drawn.writeBytes(reader.decodeStream((PdfStream) reader.resolve(item)));
        }
        drawn.writeBytes(reader.decodeStream((PdfStream) reader.resolve(xobjects.get("Fm1R1"))));
        for (String secret : List.of("secret", "4711", "123-45", "hidden", "inside")) {
            String hex = HexFormat.of().withUpperCase().formatHex(secret.getBytes(StandardCharsets.ISO_8859_1));
            assertFalse(contains(drawn.toByteArray(), secret) || contains(drawn.toByteArray(), hex), secret);
        }
        assertTrue(reader.extractText(1).contains("secret code 4711")); // page 2 draws the original form
    }

    @Test
    void imagesPathsAndAnnotations() throws Exception {
        PdfReader reader = new PdfReader(redacted());
        PdfDictionary page = reader.getPages().get(0);
        PdfDictionary xobjects = (PdfDictionary) reader.resolve(((PdfDictionary) reader.resolve(page.get("Resources")))
                .get("XObject"));
        byte[] pixels = reader.decodeStream((PdfStream) reader.resolve(xobjects.get("Im1R1")));
        PdfReader sample = new PdfReader(Files.readAllBytes(SAMPLE));
        PdfDictionary sampleXObjects = (PdfDictionary) sample.resolve(((PdfDictionary) sample.resolve(
                sample.getPages().get(0).get("Resources"))).get("XObject"));
        byte[] original = sample.decodeStream((PdfStream) sample.resolve(sampleXObjects.get("Im1")));
        int half = 16 * 32 * 3;
        for (int i = 0; i < half; i++) {
            assertEquals(0, pixels[i]);
        }
        assertArrayEquals(Arrays.copyOfRange(original, half, original.length), Arrays.copyOfRange(pixels, half, pixels.length));
        byte[] content = reader.decodeStream((PdfStream) reader.resolve(
                ((PdfArray) reader.resolve(page.get("Contents"))).items().get(1)));
        assertFalse(contains(content, "/Jp1 Do") || contains(content, "BI") || contains(content, "/Im1 Do"));
        assertFalse(contains(content, "60 600 m") || contains(content, " c\n"));
        assertTrue(contains(content, "60 520 m") && contains(content, "50 500 400 90 re"));
        List<PdfObject> annots = ((PdfArray) reader.resolve(page.get("Annots"))).items();
        assertEquals(1, annots.size());
        assertEquals(new PdfName("Link"), ((PdfDictionary) reader.resolve(annots.get(0))).get("Subtype"));
        assertFalse(contains(redacted(), "\u00ff\u00d8")); // the "JPEG" left the file
    }

    @Test
    void refusals() throws Exception {
        Editor editor = new Editor(new PdfReader(Files.readAllBytes(SAMPLE)));
        editor.page(0).redact(205, 716, 75, 12);
        assertTrue(assertThrows(IllegalStateException.class, () -> editor.toBytes(true)).getMessage()
                .contains("saved whole"));
        editor.flattenFields();
        assertTrue(assertThrows(IllegalStateException.class, () -> editor.toBytes(false)).getMessage()
                .contains("flattened and redacted"));
        assertThrows(IllegalArgumentException.class,
                () -> new Editor(new PdfReader(Files.readAllBytes(SAMPLE))).page(0).redact(0, 0, Double.NaN, 1));
        Document doc = new Document();
        doc.addPage().addTextField("name", 72, 700, 200, 20, "Secret value");
        Editor withField = new Editor(new PdfReader(doc.toBytes()));
        withField.page(0).redact(100, 690, 50, 40);
        assertTrue(assertThrows(IllegalStateException.class, () -> withField.toBytes(false)).getMessage()
                .contains("form field"));
    }

    @Test
    void noFillAndNothingUnderTheArea() throws Exception {
        Editor editor = new Editor(new PdfReader(Files.readAllBytes(SAMPLE)));
        editor.page(1).redact(400, 100, 50, 50, null);
        PdfReader reader = new PdfReader(editor.toBytes(false));
        assertTrue(reader.extractText(1).contains("secret code 4711"));
        PdfObject contents = reader.resolve(reader.getPages().get(1).get("Contents"));
        byte[] content = contents instanceof PdfStream stream ? reader.decodeStream(stream) : new byte[0];
        assertTrue(contains(content, "/Fm1 Do"));
    }

    @Test
    void textOfDamagedOperatorsAndMissingFonts() {
        // Viewers leave out the operator in the array, and show another font for the one that the page lacks.
        record Case(String content, double x, double width, String left) {
        }
        for (Case test : List.of(new Case("[(AAA) Tj (BBB)] TJ", 42, 60, "AAA"), new Case("[(AAA) Tj (BBB)] TJ", 10, 25, "BBB"),
                new Case("(D) Tj /F9 10 Tf 20 0 Td (AAABBB) Tj", 45, 2, "D"))) {
            String content = "BT /F0 10 Tf 20 90 Td " + test.content() + " ET";
            SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                    .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                    .put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>");
            pdf.page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>";
            Editor editor = new Editor(pdf.open());
            editor.page(0).redact(test.x(), 85, test.width(), 15);
            assertEquals(test.left(), new PdfReader(editor.toBytes()).extractText(0));
        }
    }

    @Test
    void textOfACjkFontLiesWhereTheWidthsOfItsCidsSay() {
        String content = "BT /F0 10 Tf 20 90 Td (AB 12345 CD) Tj ET"; // each letter is 5 wide, and not 10, as the default is
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                .put(20, "<</Type/Font/Subtype/Type0/Encoding/90ms-RKSJ-H/DescendantFonts[<</W[231 632 500]>>]>>");
        pdf.page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>";
        Editor editor = new Editor(pdf.open());
        editor.page(0).redact(35.5, 85, 24, 15);
        assertEquals("AB  CD", new PdfReader(editor.toBytes()).extractText(0));
    }

    @Test
    void verticalText() {
        String all = "<004100420043004400450046> Tj"; // the letters are 10 high, each under the one before it
        record Case(String font, String content, double[] area, String left, String written) {
        }
        for (Case test : List.of(
                new Case("", all, new double[] {44, 60.5, 4, 19}, "A DEF", "[<0041> 2000 <004400450046>] TJ"),
                new Case("", all, new double[] {56, 0, 20, 100}, "ABCDEF", all), // where they would be in a horizontal line
                new Case("/W[66[0]]", all, new double[] {54.5, 70.5, 3, 9}, "A CDEF", "[<0041> 1000 <0043004400450046>] TJ"),
                new Case("/W2[66 67 -500 800 900]", all, new double[] {41, 70.5, 3, 9}, "A DEF", "[<0041> 1000 <004400450046>] TJ"),
                new Case("/W2[66[-500 800 900 -500 800 900]]", all, new double[] {53, 70.5, 3, 9}, "ABCDEF", all),
                new Case("/DW2[880 500]", all, new double[] {40, 109, 20, 2}, "ABC", "[<004100420043> -1500] TJ"), // from bottom to top
                new Case("/DW2[880 0]", all, new double[] {40, 78, 20, 2}, "", "[0] TJ"),
                new Case("/DW 500", "50 Tz -5 Tc " + all, new double[] {48.6, 46, 2, 13}, "AB DEF",
                        "[<00410042> 1500 <004400450046>] TJ"),
                new Case("", "[<0041> 500 <00420043> -500 <0044>] TJ", new double[] {40, 66, 20, 2}, "A CD",
                        "[<0041> 1500 <0043> -500 <0044>] TJ"))) {
            String content = "BT /F0 10 Tf 50 90 Td " + test.content() + " ET";
            SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                    .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                    .put(20, "<</Type/Font/Subtype/Type0/Encoding/Identity-V/ToUnicode/Identity-H/DescendantFonts[<<"
                            + test.font() + ">>]>>");
            pdf.page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>";
            Editor editor = new Editor(pdf.open());
            editor.page(0).redact(test.area()[0], test.area()[1], test.area()[2], test.area()[3]);
            PdfReader reader = new PdfReader(editor.toBytes());
            assertEquals(test.left(), reader.extractText(0));
            String written = new String(TextExtractor.pageContent(reader, reader.getPages().get(0)), StandardCharsets.ISO_8859_1);
            assertTrue(written.lines().toList().contains(test.written()), written);
        }
    }

    @Test
    void hostileContent() throws Exception {
        // A form that draws itself, and deep nesting: drawn no more where they reach an area.
        Document doc = new Document();
        doc.addPage();
        PdfReader reader = new PdfReader(doc.toBytes());
        java.util.List<PdfObject> added = new java.util.ArrayList<>();
        java.util.function.Function<PdfObject, PdfReference> add = obj -> {
            added.add(obj);
            return new PdfReference(10000 + added.size(), 0);
        };
        PdfStream looping = new PdfStream("/Me Do".getBytes(StandardCharsets.ISO_8859_1),
                new PdfDictionary().put("Subtype", new PdfName("Form")).put("BBox", PdfArray.of(0, 0, 100, 100)));
        PdfDictionary resources = new PdfDictionary().put("XObject", new PdfDictionary().put("Me", looping));
        looping.getDictionary().put("Resources", resources);
        List<double[]> areas = List.of(new double[] {0, 0, 50, 50});
        double[] page = {0, 0, 100, 100};
        Redactor.Result result = Redactor.redact(reader, "/Me Do".getBytes(StandardCharsets.ISO_8859_1), resources,
                areas, add, copied -> { }, page).result();
        assertTrue(result.resources() != null && added.size() <= 20);
        for (String junk : List.of("BT ) Tj ET", "1 2 3 re f [ (a) TJ", "BI /W 1 ID \0", "q ".repeat(1000) + "QQQQQ")) {
            Redactor.redact(reader, junk.getBytes(StandardCharsets.ISO_8859_1), new PdfDictionary(), areas, add,
                    copied -> { }, page);
        }
    }

    @Test
    void anImageDrawnAgainIsCopiedOnce() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        Image image = Image.open(Path.of("..", "testdata", "adam7-rgb.png"));
        for (int i = 0; i < 500; i++) {
            page.drawImage(image, 100, 100, 50.0, 50.0);
        }
        byte[] original = doc.toBytes();
        Editor editor = new Editor(new PdfReader(original));
        editor.page(0).redact(90, 90, 30, 30);
        byte[] out = editor.toBytes(false);
        PdfReader reader = new PdfReader(out);
        PdfDictionary xobjects = (PdfDictionary) reader.resolve(((PdfDictionary) reader.resolve(
                reader.getPages().get(0).get("Resources"))).get("XObject"));
        assertEquals(1, xobjects.keySet().stream().filter(n -> !n.equals("Over1")).count());
        assertTrue(out.length < 4 * original.length + 10000);
    }
}
