package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** PDF417 barcodes. */
class PDF417Test {

    /** The same in the Python and .NET suites. */
    static final String SAMPLE_SHA256 = "ae3e0b02f9a7fbc672363c9dc351434addd47af3120300f0c545c7c704f495da";

    /** The data of a line of testdata/pdf417.txt. */
    private static String unescape(String data) {
        String s = Pattern.compile("\\{(\\d+)\\*(.*?)\\}").matcher(data)
                .replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group(2).repeat(Integer.parseInt(m.group(1)))));
        return Pattern.compile("\\\\(?:r|x(..)|u(....))").matcher(s).replaceAll(m -> {
            String hex = m.group(1) != null ? m.group(1) : m.group(2);
            return java.util.regex.Matcher.quoteReplacement(
                    String.valueOf(hex == null ? '\r' : (char) Integer.parseInt(hex, 16)));
        });
    }

    private static PDF417 make(String kind, String data) {
        if (kind.equals("bytes")) {
            return new PDF417(data.getBytes(StandardCharsets.ISO_8859_1), null, null);
        }
        if (kind.equals("text")) {
            return new PDF417(data);
        }
        Integer number = Integer.valueOf(kind.substring(kind.indexOf('=') + 1));
        return kind.startsWith("level") ? new PDF417(data, number, null) : new PDF417(data, null, number);
    }

    @Test
    void sharedCases() throws Exception {
        int cases = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "pdf417.txt"))) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            cases++;
            String[] f = line.split("\t");
            String data = unescape(f[1]);
            if (f[2].startsWith("! ")) {
                assertEquals(f[2].substring(2),
                        assertThrows(IllegalArgumentException.class, () -> make(f[0], data), line).getMessage());
                continue;
            }
            PDF417 code = make(f[0], data);
            char[][] modules = new char[code.getRows()][code.getColumns()];
            for (char[] row : modules) {
                Arrays.fill(row, '0');
            }
            for (int[] run : code.runs()) {
                Arrays.fill(modules[run[0]], run[1], run[1] + run[2], '1');
            }
            StringBuilder text = new StringBuilder();
            for (char[] row : modules) {
                text.append(row).append('\n');
            }
            assertEquals(f[2], code.getRows() + " " + code.getColumns() + " " + code.getLevel() + " "
                    + BarcodeTest.sha256(text.toString().getBytes(StandardCharsets.US_ASCII)), line);
        }
        assertTrue(cases > 30);
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage(400, 300);
        page.drawBarcode(new PDF417("https://example.com/a?b=1"), 20, 200, 160);
        page.drawBarcode(new PDF417("日本語のテキスト", 4, null), 200, 200, 160, null, new Color(0, 0, 0.6),
                "A PDF417 in Japanese");
        page.drawBarcode(new PDF417("1234567890".repeat(5), null, 8), 20, 120, 200, 60.0, Color.BLACK, null);
        byte[] bytes = new byte[256];
        for (int i = 0; i < 256; i++) {
            bytes[i] = (byte) i;
        }
        page.drawBarcode(new PDF417(bytes, null, null), 20, 20, 160);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SAMPLE_SHA256, BarcodeTest.sha256(sample()));
    }

    @Test
    void whatASymbolSays() {
        PDF417 code = new PDF417("PDF417", 1, 3);
        assertEquals("PDF417", code.getText());
        assertEquals(List.of(1, 3, 3), List.of(code.getLevel(), code.getDataColumns(), code.getRows()));
        assertArrayEquals(new int[] {5, 453, 178, 121, 239, 452, 327, 657, 619}, code.getCodewords()); // the standard's example
        assertThrows(IllegalArgumentException.class, () -> new PDF417(null));
    }

    @Test
    void muchDataIsQuick() {
        long start = System.nanoTime();
        for (String data : List.of("1".repeat(2710), "a1B;".repeat(400), "x".repeat(1_000_000))) {
            try {
                new PDF417(data);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("too much"));
            }
        }
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }
}
