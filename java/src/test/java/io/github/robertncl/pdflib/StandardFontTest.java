package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.FiltersTest.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class StandardFontTest {

    static List<String> wrap(StandardFont f, String text, double size, double width) {
        return f.wrap(text, size, width).stream().map(b -> new String(b, StandardCharsets.ISO_8859_1)).toList();
    }

    @Test
    void allFourteen() {
        assertEquals(14, StandardFont.NAMES.size());
        for (String name : StandardFont.NAMES) {
            assertEquals(name, StandardFont.of(name).getName());
        }
        assertThrows(IllegalArgumentException.class, () -> StandardFont.of("Arial"));
    }

    @Test
    void metricsFromAfm() {
        StandardFont helvetica = StandardFont.of("Helvetica");
        assertEquals(718, helvetica.getAscent());
        assertEquals(-207, helvetica.getDescent());
        assertEquals(718, helvetica.getCapHeight());
        assertArrayEquals(new int[] {-166, -225, 1000, 931}, helvetica.getBBox());
        assertEquals(667, helvetica.codeWidth(bytes('A')));
        assertEquals(278, helvetica.codeWidth(bytes(' ')));
        assertEquals(944, StandardFont.of("Times-Roman").codeWidth(bytes('W')));
        for (int c = 0x21; c < 0x7F; c++) {
            assertEquals(600, StandardFont.of("Courier").codeWidth(bytes(c)));
        }
    }

    @Test
    void width() {
        assertEquals((722 + 556 + 222 + 222 + 556) * 12 / 1000.0, StandardFont.of("Helvetica").width("Hello", 12), 1e-9);
        assertEquals(0, StandardFont.of("Helvetica").width("", 12));
    }

    @Test
    void winAnsiEncoding() {
        StandardFont f = StandardFont.of("Helvetica");
        assertArrayEquals("AZaz09 ~".getBytes(StandardCharsets.US_ASCII), f.encode("AZaz09 ~"));
        assertArrayEquals(bytes(0xE9, 0x80, 0x93, 0x94, 0x91, 0x92, 0x96, 0x97, 0x95, 0x85),
                f.encode("é€“”‘’–—•…"));
        assertArrayEquals(bytes(0xA0, 0xAD), f.encode(" ­"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> f.encode("α"));
        assertTrue(e.getMessage().contains("U+03B1"));
        assertThrows(IllegalArgumentException.class, () -> f.encode("\n"));
        assertFalse(f.canEncode("日本"));
    }

    @Test
    void symbolicFontsTakeRawCodes() {
        StandardFont symbol = StandardFont.of("Symbol");
        assertArrayEquals(bytes('a', 'b', 'c'), symbol.encode("abc"));
        assertEquals(631, symbol.codeWidth(bytes('a')));
        assertThrows(IllegalArgumentException.class, () -> symbol.encode("Ā"));
        assertFalse(symbol.toDictionary().containsKey("Encoding"));
        assertEquals(new PdfName("WinAnsiEncoding"), StandardFont.of("Times-Roman").toDictionary().get("Encoding"));
    }

    @Test
    void wrapText() {
        StandardFont f = StandardFont.of("Courier"); // 600 units per character: 6 points at size 10
        assertEquals(List.of("aaa bbb", "ccc"), wrap(f, "aaa bbb ccc", 10, 42));
        assertEquals(List.of("aaa", "bbb", "ccc"), wrap(f, "aaa bbb ccc", 10, 41.9));
        assertEquals(List.of("one", "", "two"), wrap(f, "one\n\ntwo", 10, 100));
        assertEquals(List.of("abcd", "efgh", "ij"), wrap(f, "abcdefghij", 10, 24));
        assertEquals(List.of("a", "b"), wrap(f, "ab", 10, 1));
        assertEquals(List.of(""), wrap(f, "", 10, 100));
    }

    @Test
    void wrapBreaksALongWordInLinearTime() {
        StandardFont f = StandardFont.of("Courier"); // every character is 600 units wide
        long started = System.nanoTime();
        List<byte[]> lines = f.wrap("x".repeat(300000), 10, 60); // ten characters a line
        assertTrue(System.nanoTime() - started < 10_000_000_000L);
        assertEquals(30000, lines.size());
        for (byte[] line : lines) {
            assertEquals("x".repeat(10), new String(line, StandardCharsets.ISO_8859_1));
        }
    }
}
