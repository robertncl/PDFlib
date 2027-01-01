package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Files that would make redaction slow, or fill the memory: one big thing used in many places. And content that is
 * too far out for numbers, which counts as under the areas.
 */
class RedactionLimitsTest {

    private static final String FORM = "/Type/XObject/Subtype/Form/BBox[0 0 200 200]";
    private static final String IMAGE = "/Type/XObject/Subtype/Image/BitsPerComponent 8/ColorSpace/DeviceGray";
    private static final String SECRET = "11 11 2 2 re f"; // it lies in the area
    private static final String FAR = "1" + "0".repeat(200); // twice this is too much for a number
    private static final String FONT = "/Font<</F<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>";

    private static String text(byte[] data) {
        return new String(data, StandardCharsets.ISO_8859_1);
    }

    private static String stream(String entries, String data) {
        return "<<" + entries + "/Length " + data.length() + ">>stream\n" + data + "\nendstream";
    }

    private static String deflated(int zeros) {
        return text(Filters.flateEncode(new byte[zeros]));
    }

    private static String joined(int count, java.util.function.IntFunction<String> part) {
        return IntStream.range(0, count).mapToObj(part).collect(Collectors.joining());
    }

    private static Pdf page(String entries) {
        Pdf pdf = new Pdf();
        pdf.page = "/Contents 5000 0 R" + entries;
        return pdf;
    }

    /** The file with the square from (10, 10) to (20, 20) redacted on every page, and nothing painted over it. */
    private static PdfReader redacted(Pdf file) {
        Editor editor = new Editor(file.open());
        for (int i = 0; i < file.pages; i++) {
            editor.page(i).redact(10, 10, 10, 10, null);
        }
        return new PdfReader(editor.toBytes(false));
    }

    private static PdfDictionary dictionary(PdfReader reader, PdfObject obj) {
        return (PdfDictionary) reader.resolve(obj);
    }

    private static String content(PdfReader reader) {
        return data(reader, reader.getPages().get(0).get("Contents"));
    }

    private static String data(PdfReader reader, PdfObject stream) {
        return text(reader.decodeStream((PdfStream) reader.resolve(stream)));
    }

    private static PdfDictionary xobjects(PdfReader reader) {
        return dictionary(reader, dictionary(reader, reader.getPages().get(0).get("Resources")).get("XObject"));
    }

    private static void refused(String message, Pdf file) {
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> redacted(file));
        assertTrue(e.getMessage().contains(message), e.getMessage());
    }

    @Test
    void contentsThatListAStreamManyTimes() {
        String blanks = stream("/Filter/FlateDecode", text(Filters.flateEncode(" ".repeat(1 << 20).getBytes())));
        Pdf file = new Pdf().put(5000, blanks).put(5001, stream("", SECRET + " 1 w"));
        file.page = "/Contents[" + "5000 0 R ".repeat(200) + "5001 0 R]";
        assertEquals("1 w\n", content(redacted(file)));
        file.page = "/Contents[" + "5000 0 R ".repeat(300) + "]";
        file.parts.remove(10);
        refused("page content runs more than", file);
    }

    @Test
    void anImageDrawnInManyPlaces() {
        int count = 3000;
        String draws = joined(count, i -> String.format(Locale.ROOT, "q 100 0 0 100 0.%04d 0 cm /Im Do Q\n", i));
        PdfReader reader = redacted(page("/Resources<</XObject<</Im 5001 0 R/ImR2 5001 0 R>>>>")
                .put(5000, stream("", draws + "q 100 0 0 100 0.0005 0 cm /Im Do Q q 1 0 0 1 90 0 cm /Im Do Q"))
                .put(5001, stream(IMAGE + "/Width 2/Height 2", "abcd")));
        List<String> names = new ArrayList<>(List.of("ImR1")); // ImR2 was taken
        IntStream.range(3, count + 2).forEach(i -> names.add("ImR" + i));
        List<String> drawn = Pattern.compile("/(\\w+) Do").matcher(content(reader)).results().map(m -> m.group(1)).toList();
        assertEquals(names, drawn.subList(0, count));
        assertEquals(List.of(names.get(5), "Im"), drawn.subList(count, drawn.size()));
        Set<String> all = new HashSet<>(names);
        all.addAll(List.of("Im", "ImR2"));
        assertEquals(all, xobjects(reader).keySet());
        assertEquals(count, names.stream().map(name -> xobjects(reader).get(name)).distinct().count());
    }

    @Test
    void anImageThatCannotBeBlankedIsLookedAtOnce() {
        String draws = joined(200, i -> String.format(Locale.ROOT, "q 100 0 0 100 0.%03d 0 cm /Im Do Q\n", i));
        for (String filters : List.of("/FlateDecode/DCTDecode", "/FlateDecode/FlateDecode")) {
            PdfReader reader = redacted(page("/Resources<</XObject<</Im 5001 0 R>>>>").put(5000, stream("", draws))
                    .put(5001, stream(IMAGE + "/Width 2/Height 2/Filter[" + filters + "]", deflated(50_000_000))));
            assertFalse(content(reader).contains("Do"));
            assertEquals(0, xobjects(reader).size());
        }
    }

    @Test
    void imagesThatDecodeToTooMuch() {
        // An empty JBIG2 page of 8192 by 16384 pixels: 16 MiB, but as much work as 128 MiB.
        ByteBuffer data = ByteBuffer.allocate(30).putInt(0).put((byte) 48).put((byte) 0).put((byte) 1).putInt(19)
                .putInt(8192).putInt(16384);
        String image = stream("/Type/XObject/Subtype/Image/Width 8192/Height 16384/BitsPerComponent 1"
                + "/ColorSpace/DeviceGray/Filter/JBIG2Decode", text(data.array()));
        Pdf file = page("/Resources<</XObject<<" + joined(9, i -> "/Im" + i + " " + (5001 + i) + " 0 R") + ">>>>")
                .put(5001, 9, i -> image);
        java.util.function.IntFunction<String> draw = i -> "q 100 0 0 100 0 0 cm /Im" + i + " Do Q ";
        assertEquals(9, xobjects(redacted(file.put(5000, stream("", joined(2, draw))))).size());
        refused("the images of a page decode to more than 1073741824 bytes", file.put(5000, stream("", joined(9, draw))));
    }

    @Test
    void aSoftMaskThatImagesShare() {
        refused("page content runs more than", page("/Resources<</XObject<<"
                + joined(6, i -> "/Im" + i + " " + (5001 + i) + " 0 R") + ">>>>")
                .put(5000, stream("", joined(6, i -> "q 100 0 0 100 0 0 cm /Im" + i + " Do Q ")))
                .put(5001, 6, i -> stream(IMAGE + "/Width 1/Height 1/SMask 5009 0 R", "x"))
                .put(5009, stream(IMAGE + "/Width 5000/Height 10000/Filter/FlateDecode", deflated(50_000_000))));
    }

    @Test
    void textInManyStrings() {
        int count = 200_000;
        PdfReader reader = redacted(page("/Resources<<" + FONT + ">>")
                .put(5000, stream("", "BT /F 1 Tf 9 12 Td [1 2" + "(a)".repeat(count) + "3 4] TJ ET")));
        // The first letter ends before the area; the numbers before and after the strings are added up.
        String text = content(reader);
        String before = "BT\n/F 1 Tf\n9 12 Td\n[3 <61> -" + 556 * 19 + " <";
        assertEquals(before + "61".repeat(count - 20) + "> 7] TJ\nET\n", text);
    }

    @Test
    void longStringsAreWork() {
        // Every four bytes count as an operator, also without a font.
        assertEquals("BT\n99 99 Td\n(" + "a".repeat(1000) + ") Tj\nET\n", content(redacted(
                page("").put(5000, stream("", "BT 99 99 Td (" + "a".repeat(1000) + ") Tj ET")))));
        refused("more than 2000000 operators",
                page("").put(5000, stream("", "BT 99 99 Td (" + "a".repeat(8_000_000) + ") Tj ET")));
    }

    @Test
    void propertyListsThatAreOneDictionary() {
        int count = 4000;
        java.util.function.IntFunction<String> marked = i -> "/Span/P" + i + " BDC " + SECRET + " EMC\n";
        Pdf file = page("/Resources<</Properties<<" + joined(count, i -> "/P" + i + " 5001 0 R") + ">>>>")
                .put(5000, stream("", joined(count, marked)))
                .put(5001, "<</ActualText(secret)" + joined(count, i -> "/K" + i + " 0") + ">>");
        refused("copies more than 10000000 entries", file);
        PdfReader reader = redacted(file.put(5000, stream("", joined(9, marked))));
        PdfDictionary lists = dictionary(reader,
                dictionary(reader, reader.getPages().get(0).get("Resources")).get("Properties"));
        assertEquals(count, lists.size());
        assertFalse(dictionary(reader, lists.get("P8R1")).containsKey("ActualText"));
        assertTrue(dictionary(reader, lists.get("P9")).containsKey("ActualText"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[", "(", "/"})
    void aFormWithABigDictionary(String start) {
        String junk = start.equals("[") ? "[" + "0 ".repeat(20_000) + "]"
                : start.equals("(") ? "(" + "0".repeat(2_000_000) + ")" : "/" + "N".repeat(2_000_000);
        refused("copies more than 10000000 entries", page("/Resources<</XObject<</Fm 5001 0 R>>>>")
                .put(5000, stream("", joined(1000,
                        i -> String.format(Locale.ROOT, "q 1 0 0 1 0.%03d 0 cm /Fm Do Q\n", i))))
                .put(5001, stream(FORM + "/Resources<<>>/Junk" + junk, SECRET)));
    }

    /** A file whose first page has a secret in marked content 0, and something else in 1. */
    private static Pdf tagged(String root) {
        Pdf pdf = new Pdf().put(4000, "<</Type/StructTreeRoot" + root + ">>")
                .put(5000, stream("", "/P<</MCID 0>>BDC " + SECRET + " EMC /P<</MCID 1>>BDC 90 90 2 2 re f EMC"))
                .put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Contents 5000 0 R>>");
        pdf.catalog = "/StructTreeRoot 4000 0 R/MarkInfo<</Marked true>>";
        return pdf;
    }

    private static String kids(int count) {
        return "/K[" + joined(count, i -> (10_000 + i) + " 0 R ") + "]";
    }

    @Test
    void itemsThatDoNotSayTheirPage() {
        int count = 20_000;
        Pdf file = tagged(kids(count)).put(10_000, count, i -> "<</S/P/P 4000 0 R/Alt(alt)/K " + i % 2 + ">>");
        file.pages = 100;
        PdfReader reader = redacted(file);
        PdfArray kids = (PdfArray) reader.resolve(dictionary(reader, reader.getCatalog().get("StructTreeRoot")).get("K"));
        assertEquals(count, kids.size());
        for (int i = 0; i < count; i++) {
            assertEquals(i % 2 == 1, dictionary(reader, kids.get(i)).containsKey("Alt"));
        }
    }

    @Test
    void attributesThatElementsShare() {
        int count = 3000;
        refused("copies more than 10000000 entries", tagged(kids(count))
                .put(10_000, count, i -> "<</S/P/P 4000 0 R/A 4001 0 R/K 0>>")
                .put(4001, "[" + "<</O/X>>".repeat(count) + "]"));
    }

    @Test
    void kidsThatElementsShare() {
        int count = 3000;
        refused("copies more than 10000000 entries", tagged(kids(count))
                .put(10_000, count, i -> "<</S/P/P 4000 0 R/K 4001 0 R>>")
                .put(4001, "[<</S/Span/K 0/Junk[" + "0 ".repeat(5000) + "]>>]"));
    }

    @Test
    void aParentTreeThatNamesAnArrayManyTimes() {
        // Only the parent tree leads to the element, and thousands of times to the array it is in.
        PdfReader reader = redacted(tagged("/ParentTree 4001 0 R")
                .put(4001, "<</Nums[" + joined(3000, i -> i + " 4002 0 R ") + "]>>")
                .put(4002, "[" + "4003 0 R ".repeat(10_000) + "]")
                .put(4003, "<</S/P/P 4000 0 R/Pg 10 0 R/Alt(secret)/K 0>>"));
        PdfDictionary tree = dictionary(reader,
                dictionary(reader, reader.getCatalog().get("StructTreeRoot")).get("ParentTree"));
        PdfArray owners = (PdfArray) reader.resolve(((PdfArray) reader.resolve(tree.get("Nums"))).get(1));
        PdfDictionary element = dictionary(reader, owners.get(0));
        assertEquals(new PdfName("P"), element.get("S"));
        assertFalse(element.containsKey("Alt"));
    }

    @Test
    void whatIsTooFarOutIsRemoved() {
        String far = FAR + " 0 0 " + FAR + " 0 0 cm ";
        String moved = "far 0 0 far 0 0 cm ";
        String[][] cases = {
            {far + "/Im Do", moved}, // a scale that the image has no pixels for
            {far + far + "/Im Do", moved + moved},
            {far + far + "1 2 3 4 re f", moved + moved},
            {far + far + "1 2 m 3 4 l S", moved + moved},
            {far + far + "BT /F 1 Tf (abc) Tj ET", moved + moved + "BT /F 1 Tf [-1612] TJ ET"},
            {far + far + "/Fm Do", moved + moved + "/FmR1 Do"},
            // A line so wide, and letters so small that what stands in for one would be too much for a number.
            {FAR + " w " + far + "90 90 1 1 re S", "far w " + moved},
            {"BT /F 0." + "0".repeat(300) + "1 Tf " + FAR + " Tc 12 12 Td (abc) Tj ET",
                "BT /F 0." + "0".repeat(300) + "1 Tf far Tc 12 12 Td [0 <6263>] TJ ET"},
        };
        for (String[] pair : cases) {
            PdfReader reader = redacted(page("/Resources<</XObject<</Im 5001 0 R/Fm 5002 0 R>>" + FONT + ">>")
                    .put(5000, stream("", pair[0])).put(5001, stream(IMAGE + "/Width 2/Height 2", "abcd"))
                    .put(5002, stream(FORM + "/Resources<<>>", "5 w 1 2 3 4 re f")));
            assertEquals(pair[1].strip(), content(reader).replace(FAR, "far").replace('\n', ' ').strip());
            if (pair[0].contains("/Fm")) {
                assertEquals("5 w\n", data(reader, xobjects(reader).get("FmR1")));
            }
        }
    }

    private static final String CELL =
            "/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 100 100]/XStep 100/YStep 100/Resources<<>>";

    /** A cell, its content, what it paints, what is left of that, and the content of the copy (null if there is none). */
    private static final String[][] CELLS = {
        {CELL, "13 13 1 1 re f 7 w", "12 12 2 2 re f", "", null},
        {CELL, "13 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "7 w\n"},
        {CELL, "50 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/P scn 50 50 5 5 re f", null},
        {CELL, "13 13 1 1 re f 7 w", "0 0 200 200 re f",
            "/P scn 0 0 200 10 re 0 20 200 180 re 0 10 10 10 re 20 10 180 10 re f", null}, // it shows whole beside the area
        {CELL.replace(" 100", " 101"), "13 13 1 1 re f 7 w", "0 0 190 190 re f",
            "/PR1 scn 0 0 190 10 re 0 20 190 170 re 0 10 10 10 re 20 10 170 10 re f", "7 w\n"},
        {CELL.replace(" 100", " 1"), "0 0 1 1 re f 7 w", "12 12 2 2 re 50 50 1.5 1.5 re f",
            "/PR1 scn 50 50 1.5 1.5 re f", "7 w\n"},
        {CELL.replace(" 100", " .5"), "7 w", "11 11 8 8 re 50 50 .2 .2 re f", "/PR1 scn 50 50 .2 .2 re f", ""},
        {CELL.replace("/XStep 100", "/XStep 0"), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""},
        {CELL.replace("/Resources<<>>", ""), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""},
        {CELL + "/Filter/FlateDecode", "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""},
        {CELL.replace("<<>>", "<</Pattern<</P 5001 0 R>>>>"), "/Pattern cs /P scn 0 0 90 90 re f 7 w",
            "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f",
            "/Pattern cs\n/PR1 scn\n0 0 90 10 re\n0 20 90 70 re\n0 10 10 10 re\n20 10 70 10 re\nf\n7 w\n"},
    };

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
    void tilingPatterns(int index) {
        String[] c = CELLS[index];
        PdfReader reader = redacted(page("/Resources<</Pattern<</P 5001 0 R>>>>")
                .put(5000, stream("", "/Pattern cs /P scn " + c[2])).put(5001, stream(c[0], c[1])));
        assertEquals(("/Pattern cs " + c[3]).strip(), content(reader).replace('\n', ' ').strip());
        PdfDictionary patterns =
                dictionary(reader, dictionary(reader, reader.getPages().get(0).get("Resources")).get("Pattern"));
        assertEquals(c[3].isEmpty() ? Set.of() : Set.of(c[3].substring(1, c[3].indexOf(' '))), patterns.keySet());
        if (c[4] != null) {
            assertEquals(c[4], data(reader, patterns.get("PR1")));
        }
    }

    @Test
    void aPatternSetAgainAfterEachRestore() {
        String name = "N".repeat(8000); // it is written each time
        String again = "q 12 12 2 2 re 50 50 1 1 re f Q ";
        Pdf file = page("/Resources<</Pattern<</" + name + " 5001 0 R>>>>").put(5001, stream(CELL, "13 13 1 1 re f"));
        String content = content(redacted(file.put(5000, stream("", "/" + name + " scn " + again.repeat(100)))));
        assertEquals(100, Pattern.compile("N+R1 scn").matcher(content).results().count());
        refused("more than 2000000 operators", file.put(5000, stream("", "/" + name + " scn " + again.repeat(3000))));
    }

    @Test
    void aFormHasTheFirstSixNumbersOfItsMatrix() {
        PdfReader reader = redacted(page("/Resources<</XObject<</Fm 5001 0 R>>>>").put(5000, stream("", "/Fm Do"))
                .put(5001, stream(FORM + "/Resources<<>>/Matrix[1 0 0 1 9 9 1 0 0 1 90 90]", "3 3 1 1 re f 1 w")));
        assertEquals("1 w\n", data(reader, xobjects(reader).get("FmR1")));
    }

    @ParameterizedTest
    @CsvSource({"10, 10, 10, 10", "0, 0, 1, 1", "12.3, 7.7, 3.4, 11", "0, 0, 200, 200", "17, 3, 1, 90",
        "16.001, 0, 7.998, 12", "99, 99, 50, 50"})
    void blankingImagesOfOneBit(double x, double y, double width, double height) {
        // 37 by 11 pixels on 37 by 11 units, all white; the pixels an area touches turn black.
        Editor editor = new Editor(page("/Resources<</XObject<</Im 5001 0 R>>>>")
                .put(5000, stream("", "37 0 0 11 0 0 cm /Im Do"))
                .put(5001, stream("/Type/XObject/Subtype/Image/Width 37/Height 11/BitsPerComponent 1/ColorSpace/DeviceGray",
                        "\u00FF".repeat(55))).open());
        editor.page(0).redact(x, y, width, height, null);
        PdfReader reader = new PdfReader(editor.toBytes(false));
        PdfObject image = xobjects(reader).entries().values().iterator().next();
        assertNotNull(image);
        byte[] data = reader.decodeStream((PdfStream) reader.resolve(image));
        for (int row = 0; row < 11; row++) {
            StringBuilder expected = new StringBuilder();
            for (int column = 0; column < 37; column++) {
                expected.append(x < column + 1 && column < x + width && y < 11 - row && 10 - row < y + height ? '0' : '1');
            }
            String bits = new BigInteger(1, Arrays.copyOfRange(data, row * 5, row * 5 + 5)).toString(2);
            assertEquals(expected + "111", "0".repeat(40 - bits.length()) + bits);
        }
    }
}
