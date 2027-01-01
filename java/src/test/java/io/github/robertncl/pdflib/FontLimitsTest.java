package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Fonts, CMaps and content that are small in the file and big in memory, or cheap to write and slow to look up:
 * what is read of them, how the work for a page is counted, and that all of it is quick.
 */
class FontLimitsTest {

    private static final String CMAP =
            "2 beginbfchar <0001> <0066> <0002> <00660069006C> endbfchar 1 beginbfrange <0003> <0009> <0041> endbfrange";

    private static byte[] b(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String stream(String data) {
        return "<</Length " + data.length() + ">>stream\n" + data + "\nendstream";
    }

    private static String join(int count, String separator, IntFunction<String> part) {
        return IntStream.range(0, count).mapToObj(part).collect(Collectors.joining(separator));
    }

    private static String composite(String entries, String widths) {
        return "<</Type/Font/Subtype/Type0" + entries + "/DescendantFonts[<</W " + widths + "/DW 500>>]>>";
    }

    /** A file whose pages have {@code content}, and as F0, F1... the objects from 20 on as fonts. */
    private static PdfReader page(Pdf pdf, String content, int fonts) {
        pdf.page = "/Contents 5 0 R/Resources<</Font<<" + join(fonts, " ", i -> "/F" + i + " " + (20 + i) + " 0 R") + ">>>>";
        return pdf.put(5, stream(content)).open();
    }

    private static Pdf fonts() {
        return new Pdf()
                .put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding<</Differences 30 0 R>>>>")
                .put(21, "<</Type/Font/Subtype/Type1/BaseFont/Times-Roman/Encoding<</Differences 30 0 R>>>>")
                .put(22, composite("/Encoding/Identity-H/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"))
                .put(23, composite("/Encoding/Identity-V/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"))
                .put(30, "[" + "65/A/B/C/D/E/F/G ".repeat(3) + "]")
                .put(31, stream(CMAP))
                .put(32, "[" + "1[500 600] 3 9 700 ".repeat(4) + "]")
                .put(24, composite("/Encoding 33 0 R", "32 0 R"))
                .put(33, stream("1 begincidchar <0001> 5 endcidchar").replaceFirst("<<", "<</UseCMap 31 0 R"))
                .put(34, "[" + "1[-500 440 880] 3 9 -700 440 880 ".repeat(4) + "]")
                .put(25, composite("/Encoding/Identity-V", "32 0 R/W2 34 0 R"))
                .put(26, "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 32 0 R>>")
                .put(27, "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 35 0 R>>")
                .put(28, "<</Type/Font/Subtype/Type1/FirstChar 65/Widths 35 0 R>>")
                .put(35, "[" + "500 ".repeat(1000) + "]");
    }

    @Test
    void rangesFindTheFirstThatHoldsANumber() {
        Random random = new Random(7);
        int[] sizes = {0, 1, 5, 90};
        for (int run = 0; run < 180; run++) {
            int count = new int[] {0, 1, 2, 3, 10, 60}[run % 6];
            long[][] ranges = new long[count][];
            for (int i = 0; i < count; i++) {
                int first = random.nextInt(100);
                ranges[i] = new long[] {first, first + sizes[random.nextInt(4)]};
            }
            CMap.Ranges found = new CMap.Ranges(List.of(ranges));
            for (int number = -2; number < 200; number++) {
                int expected = -1;
                for (int i = count - 1; i >= 0; i--) {
                    if (ranges[i][0] <= number && number <= ranges[i][1]) {
                        expected = i;
                    }
                }
                assertEquals(expected, found.find(number));
            }
        }
    }

    private static byte[] random(Random random, int size, int below) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) random.nextInt(below);
        }
        return bytes;
    }

    @Test
    void codesOfDifferentSizes() {
        Random random = new Random(8);
        for (int run = 0; run < 200; run++) {
            CMap.CodeSpaces spaces = new CMap.CodeSpaces();
            List<byte[][]> ranges = new ArrayList<>();
            for (int i = 1 + random.nextInt(79); i > 0; i--) {
                int size = 1 + random.nextInt(4);
                byte[][] range = {random(random, size, 8), random(random, size, 8)};
                ranges.add(range);
                spaces.add(range[0], range[1]);
            }
            for (int i = 0; i < 50; i++) {
                byte[] data = random(random, 1 + random.nextInt(5), 9);
                // How many of the bytes are in a range before one that is not.
                ToIntFunction<byte[][]> having = range -> {
                    int length = Math.min(range[0].length, data.length);
                    return IntStream.range(0, length).filter(k -> data[k] < range[0][k] || range[1][k] < data[k])
                            .findFirst().orElse(length);
                };
                int most = ranges.stream().mapToInt(having).max().getAsInt();
                int expected = ranges.stream().filter(range -> having.applyAsInt(range) == range[0].length)
                        .mapToInt(range -> range[0].length).min()
                        .orElseGet(() -> ranges.stream().filter(range -> having.applyAsInt(range) == most)
                                .mapToInt(range -> range[0].length).min().getAsInt());
                assertEquals(expected, spaces.size(data, 0));
            }
        }
    }

    @Test
    void theLastTextAndTheFirstCidOfACodeCount() {
        CMap cmap = CMap.parse(b("3 beginbfchar <01> <0061> <02> <0062> <02> <0063> endbfchar "
                + "2 beginbfrange <02> <05> <0041> <04> <06> [<0078> /y] endbfrange "
                + "1 beginbfchar <05> <007A> endbfchar "
                + "2 begincidrange <01> <04> 10 <03> <06> 20 endcidrange "
                + "2 begincidchar <04> 30 <04> 31 endcidchar"));
        String[] texts = {null, "a", "A", "B", "x", "z", null, null};
        long[] cids = {-1, 10, 11, 12, 31, 22, 23, -1};
        for (int code = 0; code < 8; code++) {
            assertEquals(texts[code], cmap.text(1, code));
            assertEquals(cids[code], cmap.cid(CMap.key(1, code)));
        }
        assertEquals(-1, cmap.cid(CMap.key(2, 1))); // a code of two bytes is another one
    }

    @Test
    void aTextHasAtMost512Bytes() {
        CMap cmap = CMap.parse(b("3 beginbfchar <01> <" + "0041".repeat(256) + "> <02> <" + "0041".repeat(257)
                + "> <03> /uni" + "0041".repeat(257) + " endbfchar"));
        assertEquals("A".repeat(256), cmap.text(1, 1));
        assertNull(cmap.text(1, 2));
        assertNull(cmap.text(1, 3));
    }

    @Test
    void aCMapHasAtMost262144Operations() {
        String block = "100 beginbfchar " + join(100, "", i -> "<%02X> <0041> ".formatted(i)) + "endbfchar ";
        CMap cmap = CMap.parse(b("1 beginbfchar <FE> <0061> endbfchar " + block.repeat(2700)
                + "1 beginbfchar <FF> <0061> endbfchar "));
        assertEquals("a", cmap.text(1, 0xFE));
        assertNull(cmap.text(1, 0xFF));
        assertTrue(CMap.MAX_WORK - 102 < cmap.work && cmap.work <= CMap.MAX_WORK); // each block is 102
    }

    @Test
    void anOperatorHasAtMost1048576Operands() {
        ContentReader content = new ContentReader(b("0 ".repeat(ContentReader.MAX_OPERANDS) + "n n"));
        assertTrue(content.next());
        assertEquals(ContentReader.MAX_OPERANDS, content.size);
        assertTrue(content.next());
        assertEquals(0, content.size);
        assertFalse(content.next());
        assertFalse(new ContentReader(b("[" + "0 ".repeat(ContentReader.MAX_OPERANDS) + "] n")).next());
        assertFalse(new ContentReader(b("<</A[" + "/B ".repeat(ContentReader.MAX_OPERANDS) + "]>> n")).next());
    }

    @Test
    void operandsAreCounted() {
        ContentReader content = new ContentReader(
                b("q 1 2 3 [4 5] /A <</B [6 [7]] /C 8>> [[[]]] x BI /W 1 /D [0 1] /H 1 ID x EI"));
        for (Map.Entry<String, Integer> expected
                : List.of(Map.entry("q", 0), Map.entry("x", 7 + 2 + 5 + 2), Map.entry("BI", 3 + 2))) {
            assertTrue(content.next());
            assertEquals(expected, Map.entry(content.operator, content.size));
        }
        assertFalse(content.next());
    }

    @Test
    void whatIsReadPieceByPieceIsCounted() {
        Map<String, Integer> sizes = new LinkedHashMap<>();
        sizes.put(") > ] { } x", 5);
        sizes.put("(a\\n\\(b\\)(c)\r\r\nd\\\r\ne) x", 1 + 8);
        sizes.put("/A#20B#C /D x", 2 + 2);
        sizes.put("[(a\\n)/B#20(b\\))[(\\t)]]) (\\\\) x", 1 + 4 + 1 + 4 + 1 + 1 + 1);
        sizes.put("<</A#20 (b\\n)/C(())>> x", 1 + 2 + 1 + 1 + 2);
        sizes.put("[1 y ) 2 --5 >>] <</A[y]>> x", 1 + 7 + 1 + 1 + 1); // what an array leaves out
        sizes.put("%a\n1 %b\n %c\r\n%)>]\n2 x", 2); // but comments do not count
        sizes.forEach((text, size) -> {
            ContentReader content = new ContentReader(b(text));
            assertTrue(content.next());
            assertEquals(Map.entry("x", size), Map.entry(content.operator, content.size), text);
            assertFalse(content.next());
        });
    }

    @Test
    void anOperatorHasAtMost1048576Pieces() {
        int most = ContentReader.MAX_OPERANDS;
        for (String text : List.of(")".repeat(most + 1), "(" + "\\n".repeat(most) + ")", "/" + "#41".repeat(most),
                "(".repeat(most / 2 + 2) + ")".repeat(most / 2 + 2))) {
            assertFalse(new ContentReader(b(text + " n")).next());
        }
        ContentReader content = new ContentReader(b("(" + "\\n".repeat(most - 1) + ") n n"));
        assertTrue(content.next());
        assertEquals(most, content.size);
        assertTrue(content.next());
        assertEquals(0, content.size);
    }

    @Test
    void manyComments() {
        String text = "%\n".repeat(3000) + "1 " + "%\n".repeat(3000) + "[2 " + "% x\r\n".repeat(3000) + "3] n"
                + " %".repeat(3000) + "\nn";
        ContentReader content = new ContentReader(b(text));
        assertTrue(content.next());
        String where = text.substring(content.start, content.end);
        assertTrue(where.startsWith("1 ") && where.endsWith(" n"));
        assertEquals(4, content.size);
        assertTrue(content.next());
        assertEquals("n", text.substring(content.start, content.end));
        assertFalse(content.next());
    }

    @Test
    void theEndOfAnInlineImage() {
        for (String data : List.of(" EI", "  EI", " xEI EIx EI", "\nEIEI EI/\nEI")) {
            ContentReader content = new ContentReader(b("BI/W 1 ID" + data + " n"));
            assertTrue(content.next());
            assertEquals(Map.entry("BI", 9 + data.length()), Map.entry(content.operator, content.end));
            assertTrue(content.next());
            assertEquals(Map.entry("n", 11 + data.length()), Map.entry(content.operator, content.end));
        }
        ContentReader content = new ContentReader(b("BI ID EIx xEI"));
        assertTrue(content.next());
        assertEquals(13, content.end); // to the end of the content
        assertFalse(content.next());
    }

    @Test
    void theWorkForAPage() {
        // The same in Python, Java and .NET. Each case: the content, and what it counts as, with 1 for its operator.
        Map<String, Integer> work = new LinkedHashMap<>();
        work.put("q", 1);
        work.put("1 2 3 4 5 6 7 cm", 1);
        work.put("1 2 3 4 5 6 7 8 cm", 1 + 1);
        work.put("/P <</A [1 2 3 4 5 6 7 8 9 10 11 12 13 14]>> BDC", 1 + 2);
        work.put("(12345678) Tj", 1); // no font
        work.put("/F0 9 Tf", 1 + 100 + 24 / 8);
        work.put("/F0 9 Tf /F0 9 Tf", 1 + 100 + 24 / 8 + 1);
        work.put("/F0 9 Tf /F1 9 Tf", 1 + 100 + 24 / 8 + 1 + 100);
        work.put("/F2 9 Tf", 1 + 100 + (1 + 1 + 4 / 2 + 1 + 1 + 3 / 2) + 20 / 8);
        work.put("/F2 9 Tf /F3 9 Tf", 1 + 100 + 7 + 20 / 8 + 1 + 100 + 28 / 8); // only vertical text needs W2
        work.put("/F3 9 Tf /F5 9 Tf", 1 + 100 + 7 + 20 / 8 + 28 / 8 + 1 + 100);
        work.put("/F0 9 Tf (1234567) Tj", 104 + 1 + 1);
        work.put("/F0 9 Tf (12345678) Tj", 104 + 1 + 2);
        work.put("/F0 9 Tf [(1234) 5 (12345678) (1)] TJ", 104 + 1 + 5 / 8 + 1 + 1 + 1 + 2 + 1);
        work.put("/F2 9 Tf <0001000200020001> Tj", 110 + 1 + 2 + 6 / 4); // two texts of three characters
        work.put("/F2 9 Tf /F4 9 Tf", 110 + 1 + 100 + (1 + 1 + 2 / 2) + 7); // a CMap and the one that it is based on
        work.put("/F6 9 Tf /F7 9 Tf", 1 + 100 + 20 / 8 + 1 + 100 + 256 / 8); // the widths of codes say how large type is
        work.put("/F8 9 Tf", 1 + 100);
        work.put("/F8 9 Tf (AB\\201\\201CD\\201E) Tj", 101 + 1 + 8 / 4 + 2); // each piece before glyphs without a text is work
        work.put("BI /W 1 /H 1 /D [0 1 2 3 4] ID x EI", 1 + 1);
        work.forEach((content, expected) -> {
            PdfReader reader = page(fonts(), content, 9);
            assertEquals(expected.longValue(), TextExtractor.extract(reader, reader.getPages().get(0)).operations, content);
        });
    }

    private static void tooMuch(PdfReader reader) {
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> reader.extractText(0));
        assertTrue(e.getMessage().contains("more than 2000000 operators"));
    }

    @Test
    void tooMuchWorkForAPage() {
        tooMuch(page(fonts(), "/F0 9 Tf (" + "x".repeat(8_000_000) + ") Tj", 1));
        tooMuch(page(new Pdf().put(20, 20_000, i -> "<</Type/Font/Subtype/Type3>>"),
                join(20_000, " ", i -> "/F" + i + " 9 Tf"), 20_000));
    }

    @Test
    void textsOfSingleCodesAreWork() {
        // A font of a few hundred bytes gives a text of 256 characters to a code of one byte.
        IntFunction<PdfReader> shown = count -> page(new Pdf().put(20, "<</Type/Font/Subtype/Type3/ToUnicode 21 0 R>>")
                .put(21, stream("1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfchar <41> <"
                        + "0042".repeat(256) + "> endbfchar")), "BT /F0 9 Tf (" + "A".repeat(count) + ") Tj ET", 1);
        assertEquals("B".repeat(256_000), shown.apply(1_000).extractText(0));
        tooMuch(shown.apply(100_000));
    }

    @Test
    void widthsOfCids() {
        String widths = "[1[100 200] 2[300 400] 2 9 500 5 6 600 7 8 (x) 10[/x 700 99 0 R] 10 12 800 20 10 900 -5[1 2]]";
        PdfReader reader = page(new Pdf().put(20, composite("/Encoding/Identity-H/ToUnicode 21 0 R", widths))
                .put(21, stream("1 beginbfrange <0000> <000F> <0041> endbfrange")),
                join(16, "", cid -> "BT /F0 1000 Tf <%04X> Tj ET ".formatted(cid)), 1);
        assertEquals(List.of(500L, 100L, 200L, 400L, 500L, 500L, 500L, 500L, 500L, 500L, 800L, 700L, 800L, 500L, 500L, 500L),
                reader.extractChunks(0).stream().map(chunk -> Math.round(chunk.endX())).toList());
    }

    @Test
    void heightsOfCids() {
        String heights = "[1[-100 1 2 -200 1 2] 2[-300 1 2 -400 1 2 -450 1] 2 9 -500 1 2 5 6 -600 1 2 7 8 -650 1 (x)"
                + " 10[/x 1 2 -700 1 2 -750 1 99 0 R] 10 12 -800 1 2 20 10 -900 1 2 -5[1 1 2 2 1 2] 13[-950 1] 14 14 -970 1]";
        for (String entries : List.of("Identity-V /DW2[880 -990]", "Unknown-V /DW2[880 -990]", "Identity-V /DW2[880]",
                "Identity-V /DW2[(x) -990]", "Identity-V /DW2 -990", "Identity-V ")) {
            String[] parts = entries.split(" ", 2);
            PdfReader reader = page(new Pdf().put(20,
                    composite("/Encoding/" + parts[0] + "/ToUnicode/Identity-H", "[]" + parts[1] + "/W2 " + heights)),
                    join(16, "", cid -> "BT /F0 1000 Tf <%04X> Tj ET ".formatted(cid)), 1);
            long other = parts[1].equals("/DW2[880 -990]") ? -990 : -1000;
            List<Long> found = List.of(other, -100L, -200L, -400L, -500L, -500L, -500L, -500L, -500L, -500L, -800L, -700L, -800L,
                    other, other, other);
            assertEquals(parts[0].equals("Identity-V") ? found : Collections.nCopies(16, other), // else the CIDs are not known
                    reader.extractChunks(0).stream().map(chunk -> Math.round(chunk.endY())).toList());
        }
    }

    @Test
    void widthsOfSimpleFonts() {
        Map<Long, List<Long>> widths = Map.of(65L, List.of(100L, 50L, 50L, 400L), 64L, List.of(50L, 50L, 400L, 500L),
                61L, List.of(500L, 50L, 50L, 50L), 60L, List.of(50L, 50L, 50L, 50L), 68L, List.of(50L, 50L, 50L, 100L),
                69L, List.of(50L, 50L, 50L, 50L), Long.MIN_VALUE, List.of(50L, 50L, 50L, 50L),
                Long.MAX_VALUE, List.of(50L, 50L, 50L, 50L));
        widths.forEach((first, expected) -> {
            PdfReader reader = page(new Pdf().put(20, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar " + first
                    + "/Widths[100 (x) 99 0 R 400 500]/FontDescriptor<</MissingWidth 50>>>>"),
                    join(4, "", i -> "BT /F0 1000 Tf (" + (char) ('A' + i) + ") Tj ET "), 1);
            assertEquals(expected, reader.extractChunks(0).stream().map(chunk -> Math.round(chunk.endX())).toList());
        });
    }

    @Test
    void fontsThatShareBigArraysAndCMaps() {
        int count = 2_000;
        Pdf pdf = new Pdf().put(20, count, i -> i % 2 == 0 ? composite("/Encoding 5000 0 R/ToUnicode 5000 0 R", "5001 0 R")
                : "<</Type/Font/Subtype/Type3/FirstChar 0/Widths 5001 0 R/Encoding<</Differences 5002 0 R>>>>");
        pdf.put(5000, stream("2 begincodespacerange <00> <7F> <8000> <FFFF> endcodespacerange "
                + ("100 beginbfrange " + "<8000> <80FF> <0041>".repeat(100) + " endbfrange ").repeat(100)));
        pdf.put(5001, "[" + join(20_000, " ", i -> i + " " + (i + 50_000) + " " + i % 1000) + "]");
        pdf.put(5002, "[" + "65/A/B ".repeat(20_000) + "]");
        pdf.pages = 3;
        PdfReader reader = page(pdf, "BT 9 TL "
                + join(count, " ", i -> "/F" + i + " 9 Tf T* " + (i % 2 == 0 ? "<8002>" : "(A)") + " Tj") + " ET", count);
        assertEquals(join(count, "\n", i -> i % 2 == 0 ? "C" : "A"), reader.extractText(2));
    }

    @Test
    void codeSpacesThatThreadsShare() throws Exception {
        // As those of the CMaps known by their names are: what is worked out at first must not be seen half done.
        byte[] data = HexFormat.of().parseHex("4182A2B18140FB40");
        int threads = 4;
        int rounds = 2_000;
        List<CMap.CodeSpaces> spaces = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            CMap.CodeSpaces each = new CMap.CodeSpaces();
            for (String range : List.of("0080", "81409FFC", "A0DF", "E040FCFC")) {
                each.add(HexFormat.of().parseHex(range.substring(0, range.length() / 2)),
                        HexFormat.of().parseHex(range.substring(range.length() / 2)));
            }
            spaces.add(each);
        }
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> right = pool.invokeAll(Collections.nCopies(threads, () -> {
                int count = 0;
                for (CMap.CodeSpaces each : spaces) {
                    start.await(10, TimeUnit.SECONDS);
                    count += each.size(data, 0) == 1 && each.size(data, 1) == 2 && each.size(data, 3) == 1
                            && each.size(data, 4) == 2 && each.size(data, 6) == 2 ? 1 : 0;
                }
                return count;
            }));
            for (Future<Integer> count : right) {
                assertEquals(rounds, count.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cMapsThatAreBasedOnABigOne() {
        // Each counts with what it is based on, whether that is read again or not.
        String big = stream(("100 begincidrange " + "<0000> <FFFF> 1 ".repeat(100) + "endcidrange ").repeat(400));
        String damaged = stream("x".repeat(5_000_000)).replaceFirst("<<", "<</Filter/FlateDecode");
        BiFunction<Integer, String, PdfReader> based = (count, base) -> page(
                new Pdf().put(20, 100, i -> composite("/Encoding " + (500 + i) + " 0 R", "[]"))
                        .put(500, 100, i -> stream("1 begincidchar <0001> 5 endcidchar").replaceFirst("<<", "<</UseCMap 499 0 R"))
                        .put(499, base),
                "BT " + join(count, " ", i -> "/F" + i + " 9 Tf <0001> Tj") + " ET", count);
        assertEquals("", based.apply(30, big).extractText(0));
        assertEquals("", based.apply(100, damaged).extractText(0));
        tooMuch(based.apply(100, big));
    }

    @Test
    void codeSpacesAndALongString() {
        String cmap = ("100 begincodespacerange " + "<00000000> <FFFFFF00>".repeat(100) + " endcodespacerange ").repeat(50)
                + "1 begincodespacerange <000000> <FFFFFF> endcodespacerange";
        PdfReader reader = page(new Pdf().put(20, composite("/Encoding 21 0 R", "[]")).put(21, stream(cmap)),
                "BT /F0 9 Tf <" + "00000001".repeat(100_000) + "> Tj ET", 1);
        assertEquals("", reader.extractText(0));
    }

    @Test
    void textShownManyTimesNearby() {
        // The width of the letter is 556, and what is at most 100 from one that counts is the same made to look bold.
        PdfReader reader = page(new Pdf().put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>"),
                "BT /F0 1000 Tf " + join(50_000, "", x -> "1 0 0 1 " + x + " 90 Tm (a) Tj ") + "ET", 1);
        assertEquals("a".repeat(496), reader.extractText(0));
        assertEquals(50_000, reader.extractChunks(0).size());
    }

    @Test
    void cmapsAreKeptFromPageToPage() {
        PdfReader reader = page(fonts(), "", 4);
        PdfStream toUnicode = (PdfStream) reader.resolve(((PdfDictionary) reader.get(22)).get("ToUnicode"));
        CMap.Kept.Entry entry = reader.cmaps.get(toUnicode);
        assertEquals("B", entry.cmap().text(2, 4));
        assertEquals(CMAP.length(), entry.size());
        assertSame(entry.cmap(), reader.cmaps.get(toUnicode).cmap());
        toUnicode.setData(b(CMAP.replace("<0041>", "<0051>")));
        assertNotSame(entry.cmap(), reader.cmaps.get(toUnicode).cmap()); // as its data is new
        assertEquals("R", reader.cmaps.get(toUnicode).cmap().text(2, 4));
    }

    @Test
    void fontProgramsAreKeptFromPageToPage() {
        PdfReader reader = page(new Pdf()
                .put(20, "<</Type/Font/Subtype/Type1/BaseFont/X/FontDescriptor<</FontFile 21 0 R>>>>")
                .put(21, stream("/Encoding 256 array dup 1 /A put dup 2 /alpha put def")), "BT /F0 9 Tf <0102> Tj ET", 1);
        assertEquals("Aα", reader.extractText(0));
        PdfStream file = (PdfStream) reader.get(21);
        FontProgram.Kept.Entry entry = reader.programs.get(file);
        assertEquals("A", entry.program().encoded(1, false));
        assertEquals("", entry.program().encoded(3, false));
        assertEquals(53 / 32 + 11 + 1200 / 16, entry.work()); // bytes, words, and the memory for two names
        assertEquals("Aα", reader.extractText(0));
        assertSame(entry.program(), reader.programs.get(file).program());
        file.setData(b("/Encoding 256 array dup 1 /B put dup 2 /alpha put def"));
        assertEquals("B", reader.programs.get(file).program().encoded(1, false)); // as its data is new
        assertEquals("Bα", reader.extractText(0));
    }

    @Test
    void fontsThatShareABigProgram() {
        // Its cmap table gives glyphs to all characters from U+0020 on, of which the first 65,535 have a number.
        String program = "000100000001000000000000 636D6170000000000000001C00000028"
                + "00000001 0003000A0000000C 000C0000 0000001C 00000000 00000001 000000200010FFFF00000000 >";
        Pdf pdf = new Pdf().put(1000, stream(program).replaceFirst("<<", "<</Filter/ASCIIHexDecode"));
        for (int i = 0; i < 500; i++) {
            pdf.put(20 + i, "<</Type/Font/Subtype/Type0/Encoding/Identity-H/DescendantFonts[<</Subtype/CIDFontType2"
                    + "/FontDescriptor<</FontFile2 1000 0 R>>>>]>>");
        }
        PdfReader reader = page(pdf, "BT 9 TL " + join(500, " ",
                i -> String.format(Locale.ROOT, "/F%d 9 Tf <%04X> Tj T*", i, i + 0x3000))
                + " ET", 500);
        assertEquals(join(500, "\n", i -> Character.toString(i + 0x3020)), reader.extractText(0));
        // Once 65,537 codes, 2 for its 68 bytes, and 16,446 for 4 bytes of each of 65,536 glyphs and 1,000 more.
        assertEquals(65_537 + 2 + 16_446, TextExtractor.extract(reader, reader.getPages().get(0)).programWork);
    }

    @Test
    void damagedTextStrings() {
        // The same in Python, Java and .NET: U+FFFD for each half of a surrogate pair on its own, and for an odd byte.
        String[][] cases = {{"FEFF0041D8000042", "A\ufffdB"}, {"FEFFD800D8000042", "\ufffd\ufffdB"},
            {"FEFFDC00D800DC00", "\ufffd\ud800\udc00"}, {"FEFF0041D8", "A\ufffd"}, {"FEFF0041D800D8", "A\ufffd\ufffd"},
            {"FEFFD800", "\ufffd"}, {"FEFF", ""}, {"EFBBBF41EDA08042", "A\ufffd\ufffd\ufffdB"},
            {"EFBBBFEDA0", "\ufffd\ufffd"}, {"EFBBBFE18041", "\ufffdA"}};
        for (String[] test : cases) {
            assertEquals(test[1], new PdfString(HexFormat.of().parseHex(test[0])).toText(), test[0]);
        }
    }
}
