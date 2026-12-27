package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Object streams that hold far more than their file, and damaged objects that many others name. */
class ReaderLimitsTest {

    private static String join(int count, IntFunction<String> part) {
        return IntStream.range(0, count).mapToObj(part).collect(Collectors.joining());
    }

    /** What RunLengthDecode makes a text of. */
    private static String literal(String text) {
        return join((text.length() + 127) / 128, i -> {
            String part = text.substring(128 * i, Math.min(128 * i + 128, text.length()));
            return (char) (part.length() - 1) + part;
        });
    }

    /** What RunLengthDecode makes {@code times} times 128 of a character of. */
    private static String run(char c, int times) {
        return ("\u0081" + c).repeat(times);
    }

    private static String objectStream(int count, int first, String data) {
        return "<</Type/ObjStm/N " + count + "/First " + first + "/Filter/RunLengthDecode/Length " + data.length()
                + ">>stream\n" + data + "\nendstream";
    }

    private static void holdsTooMuch(String data, int readable) {
        // As much as 1,048,576 objects, and 4 for each byte of the file.
        String header = join(8, i -> 100 + i + " 0 ");
        Pdf pdf = new Pdf().put(4, objectStream(8, header.length(), literal(header) + data));
        IntStream.range(0, 8).forEach(i -> pdf.in(100 + i, 4, i));
        PdfReader reader = pdf.open();
        PdfObject first = reader.get(100);
        for (int i = 0; i < readable; i++) {
            assertEquals(first, reader.get(100 + i));
        }
        for (int i = readable; i < 8; i++) {
            int number = 100 + i;
            assertEquals("the object streams hold too much for the size of the file",
                    assertThrows(PdfSyntaxException.class, () -> reader.get(number)).getMessage());
        }
        assertEquals(first, reader.get(100 + readable - 1)); // what was read stays
    }

    @Test
    void whatObjectStreamsHoldIsLimited() {
        // An array of 204,800 names, 217,601 with one for each 16 bytes; parentheses in a string; a string of 3 MB.
        holdsTooMuch(literal("[") + run('/', 1600) + literal("]"), 4);
        holdsTooMuch(literal("(".repeat(128)) + run('(', 799) + run(')', 800), 4);
        holdsTooMuch(literal("(") + run('a', 24_576) + literal(")"), 6);
    }

    @Test
    void objectStreamsThatDoNotFitInMemoryTogether() {
        // Each is 33 MB, and 64 MB are kept. So all of the first is read when it is needed again, and it is not
        // decoded 500 times.
        Pdf pdf = new Pdf();
        for (int k = 0; k < 2; k++) {
            int which = k;
            String header = join(500, i -> 1000 + 2 * i + which + " " + 2 * i + " ");
            pdf.put(4 + k, objectStream(500, header.length(),
                    literal(header + join(500, i -> (i + which) % 10 + (i < 499 ? " " : ""))) + run(' ', 270_000)));
        }
        IntStream.range(0, 1000).forEach(i -> pdf.in(1000 + i, 4 + i % 2, i / 2));
        PdfReader reader = pdf.open();
        for (int i = 0; i < 1000; i++) {
            assertEquals(new PdfInteger((i / 2 + i % 2) % 10), reader.get(1000 + i));
        }
    }

    @Test
    void aDamagedObjectIsReadOnce() {
        PdfReader reader = new Pdf().put(5000, "[" + "1 ".repeat(100_000) + "(")
                .put(6000, 2000, i -> "<</Length 5000 0 R>>stream\nabc\nendstream").open();
        for (int i = 0; i < 2000; i++) {
            assertArrayEquals(new byte[] {'a', 'b', 'c'}, ((PdfStream) reader.get(6000 + i)).getData());
        }
        PdfSyntaxException error = assertThrows(PdfSyntaxException.class, () -> reader.get(5000));
        assertTrue(error.getMessage().matches("unterminated string \\(at byte \\d+\\)"), error.getMessage());
        for (int i = 0; i < 1000; i++) {
            PdfSyntaxException again = assertThrows(PdfSyntaxException.class, () -> reader.get(5000));
            assertEquals(error.getMessage(), again.getMessage());
            assertEquals(error.getOffset(), again.getOffset());
        }
        assertTrue(reader.isRepaired()); // in case its offset was wrong
    }

    @Test
    void aDamagedObjectStreamIsDecodedOnce() {
        String header = join(999, i -> 1000 + i + " 0 ");
        Pdf pdf = new Pdf().put(4, objectStream(1000, header.length(), literal(header) + run('a', 200_000)));
        IntStream.range(0, 1000).forEach(i -> pdf.in(1000 + i, 4, i));
        PdfReader reader = pdf.open();
        for (int i = 0; i < 1000; i++) {
            int number = 1000 + i;
            assertTrue(assertThrows(PdfSyntaxException.class, () -> reader.get(number)).getMessage()
                    .startsWith("expected an integer, found 'aaaaaaaaaaaaaaaaaaaa'"));
        }
    }

    @Test
    void anObjectThatCouldNotBeReadYet() {
        // The length of the object stream is in it. So the length cannot be read while the stream is, but it can be later.
        for (List<Integer> order : List.of(List.of(4, 100), List.of(100, 4))) {
            PdfReader reader = new Pdf().put(4, "<</Type/ObjStm/N 1/First 5/Length 100 0 R>>stream\n100 0 8\nendstream")
                    .in(100, 4, 0).open();
            order.forEach(reader::get);
            assertEquals(new PdfInteger(8), reader.get(100));
            assertArrayEquals("100 0 8".getBytes(StandardCharsets.US_ASCII), ((PdfStream) reader.get(4)).getData());
        }
    }

    @Test
    void anObjectStreamWithAFilterThatDoesNotExist() {
        PdfReader reader = new Pdf().put(4, "<</Type/ObjStm/N 2/First 8/Filter/Nope/Length 11>>stream\n7 0 8 2 1 2\nendstream")
                .in(7, 4, 0).in(8, 4, 1).open();
        for (int number : new int[] {7, 7, 8}) {
            assertTrue(assertThrows(PdfUnsupportedException.class, () -> reader.get(number)).getMessage().contains("Nope"));
        }
    }
}
