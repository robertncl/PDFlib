package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Data Matrix barcodes. */
class DataMatrixTest {

    /** The same in the Python and .NET suites. */
    static final String SAMPLE_SHA256 = "e118bb13fa5c79f9a9c423ecd85c93f2c9a06446c30647b584e2eb1ac7453558";

    /** The data of a line of testdata/data-matrix.txt. */
    private static String unescape(String data) {
        String s = Pattern.compile("\\{(\\d+)\\*(.*?)\\}").matcher(data)
                .replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group(2).repeat(Integer.parseInt(m.group(1)))));
        return Pattern.compile("\\\\(?:r|x(..)|u(....))").matcher(s).replaceAll(m -> {
            String hex = m.group(1) != null ? m.group(1) : m.group(2);
            return java.util.regex.Matcher.quoteReplacement(
                    String.valueOf(hex == null ? '\r' : (char) Integer.parseInt(hex, 16)));
        });
    }

    private static DataMatrix make(String kind, String data) {
        boolean rectangular = kind.startsWith("rect");
        if (kind.endsWith("gs1")) {
            return DataMatrix.gs1(data, rectangular);
        }
        return kind.equals("bytes") ? new DataMatrix(data.getBytes(StandardCharsets.ISO_8859_1), rectangular)
                : new DataMatrix(data, rectangular);
    }

    @Test
    void sharedCases() throws Exception {
        int cases = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "data-matrix.txt"))) {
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
            DataMatrix code = make(f[0], data);
            StringBuilder text = new StringBuilder();
            for (int r = 0; r < code.getRows(); r++) {
                for (int c = 0; c < code.getColumns(); c++) {
                    text.append(code.isDark(r, c) ? '1' : '0');
                }
                text.append('\n');
            }
            assertEquals(f[2], code.getRows() + " " + code.getColumns() + " "
                    + BarcodeTest.sha256(text.toString().getBytes(StandardCharsets.US_ASCII)), line);
        }
        assertTrue(cases > 30);
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage(300, 300);
        page.drawBarcode(new DataMatrix("https://example.com/a?b=1"), 20, 200, 80);
        page.drawBarcode(new DataMatrix("日本語のテキスト"), 120, 200, 80, null, new Color(0, 0, 0.6),
                "A Data Matrix in Japanese");
        page.drawBarcode(DataMatrix.gs1("(01)09501101530003(17)271231(10)AB-123", true), 20, 100, 144);
        byte[] bytes = new byte[256];
        for (int i = 0; i < 256; i++) {
            bytes[i] = (byte) i;
        }
        page.drawBarcode(new DataMatrix(bytes, false), 180, 20, 100);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SAMPLE_SHA256, BarcodeTest.sha256(sample()));
    }

    @Test
    void whatASymbolSays() {
        assertEquals("a b", new DataMatrix("a b").getText());
        assertEquals("(10)ab", DataMatrix.gs1("(10)ab").getText());
        assertThrows(IllegalArgumentException.class, () -> new DataMatrix((String) null));
    }

    @Test
    void muchDataIsQuick() {
        long start = System.nanoTime();
        for (String data : List.of("1".repeat(3116), "a1B;".repeat(390), "x".repeat(1_000_000))) {
            try {
                new DataMatrix(data);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("too much"));
            }
        }
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }
}
