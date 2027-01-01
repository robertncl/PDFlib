package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** EAN, UPC, Code 39, Interleaved 2 of 5, Codabar and GS1-128 barcodes, and barcodes with their text. */
class LinearBarcodeTest {

    /** The same in the Python and .NET suites. */
    static final String SAMPLE_SHA256 = "c462171459b16a7d79d53723824b8e1f81313aa06ceb052e376ebda8a5bcd255";

    static final Font HELVETICA = StandardFont.of("Helvetica");

    private static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != '\\') {
                out.append(s.charAt(i));
                continue;
            }
            char kind = s.charAt(++i);
            int digits = kind == 'x' ? 2 : kind == 'u' ? 4 : 0;
            out.append(digits == 0 ? '\t' : (char) Integer.parseInt(s.substring(i + 1, i + 1 + digits), 16));
            i += digits;
        }
        return out.toString();
    }

    /** The barcode of a line of testdata/linear-barcodes.txt. */
    private static LinearBarcode make(String kind, String data, String options) {
        String addon = options.equals("-") ? null : options;
        List<String> given = List.of(options.split(","));
        int wide = given.stream().filter(o -> o.matches("[0-9]")).mapToInt(Integer::parseInt).findFirst().orElse(3);
        return switch (kind) {
            case "EAN13" -> new EAN13(data, addon);
            case "EAN8" -> new EAN8(data, addon);
            case "UPCA" -> new UPCA(data, addon);
            case "UPCE" -> new UPCE(data, addon);
            case "Code39" -> new Code39(data, given.contains("ascii"), given.contains("check"), wide);
            case "ITF" -> new ITF(data, given.contains("check"), wide);
            case "Codabar" -> addon == null ? new Codabar(data)
                    : new Codabar(data, given.get(0).charAt(0), given.get(1).charAt(0), wide);
            case "MSI" -> addon == null ? new MSI(data) : new MSI(data, Integer.parseInt(options));
            case "GS1" -> Code128.gs1(data);
            default -> throw new AssertionError(kind);
        };
    }

    @Test
    void sharedCases() throws Exception {
        int cases = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "linear-barcodes.txt"))) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            cases++;
            String[] f = line.split("\t");
            String data = unescape(f[1]);
            if (f[3].startsWith("! ")) {
                assertEquals(f[3].substring(2),
                        assertThrows(IllegalArgumentException.class, () -> make(f[0], data, f[2]), line).getMessage());
                continue;
            }
            LinearBarcode code = make(f[0], data, f[2]);
            assertEquals(f[3], Arrays.stream(code.getWidths()).mapToObj(Integer::toString).collect(Collectors.joining()));
            assertEquals(Arrays.stream(code.getWidths()).sum(), code.getColumns());
            assertEquals(1, code.getRows());
        }
        assertTrue(cases > 50);
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage(400, 400);
        page.drawBarcode(new EAN13("978030640615", "51299"), 30, 280, 150, HELVETICA);
        page.drawBarcode(new EAN8("9638507"), 220, 280, 80, null, new Color(0, 0, 0.6), null, HELVETICA, null);
        page.drawBarcode(new UPCA("03600029145"), 30, 170, 110, 80.0, Color.BLACK, null, StandardFont.of("Courier-Bold"), 9.0);
        page.drawBarcode(new UPCE("123456"), 200, 170, 60, null, Color.BLACK, "A UPC-E barcode",
                StandardFont.of("Times-Roman"), null);
        page.drawBarcode(new Code39("PDFLIB-39"), 30, 120, 130, HELVETICA);
        page.drawBarcode(new ITF("1540014128876", true, 3), 200, 120, 130, HELVETICA);
        page.drawBarcode(new Codabar("40156", 'A', 'B', 3), 30, 70, 100, null,
                new LinearGradient(30, 0, 130, 0, List.of(new Gradient.Stop(0, new Color(0, 0, 0)), new Gradient.Stop(1, new Color(0.5, 0, 0)))), null, HELVETICA, null);
        page.drawBarcode(Code128.gs1("(01)09501101530003(17)271231(10)AB-123"), 160, 60, 220, HELVETICA);
        page.drawBarcode(new Code128("too much text to write it in ten points"), 30, 20, 130, HELVETICA);
        page.drawBarcode(new EAN13("4006381333931"), 220, 5, 70, 50.0, Color.BLACK, null);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SAMPLE_SHA256, BarcodeTest.sha256(sample()));
    }

    @Test
    void theTextIsWritten() {
        String text = new PdfReader(sample()).extractText(0);
        for (String piece : List.of("9 780306 406157", "51299", "9638 5074", "0 36000 29145 2", "0 123456 5", "PDFLIB-39",
                "15400141288763", "40156", "(01)09501101530003(17)271231(10)AB-123",
                "too much text to write it in ten points")) {
            assertTrue(text.contains(piece), piece);
        }
        assertFalse(text.contains("4006381333931"));
    }

    @Test
    void whatABarcodeSays() {
        EAN13 code = new EAN13("978030640615", "51299");
        assertEquals("9780306406157 51299", code.getText());
        assertEquals("9780306406157", code.getDigits());
        assertEquals("51299", code.getAddon());
        assertEquals("04252614", new UPCE("042100005264").getText());
        assertEquals("15400141288763", new ITF("1540014128876", true, 3).getText());
        assertEquals("40156", new Codabar("40156").getText());
        assertEquals("A 1", new Code39("A 1").getText());
        assertEquals("(10)AB12(21)345", Code128.gs1("(10)AB12(21)345").getText());
    }

    @Test
    void functionCharacters() {
        assertArrayEquals(new int[] {105, 102, 10, 100, 33, 34, 17, 18, 102, 18, 99, 13, 45, 0, 106},
                Code128.gs1("(10)AB12(21)345").getValues());
        assertArrayEquals(new int[] {105, 102, 17, 27, 12, 31, 20, 1, 34, 106}, Code128.gs1("(17)271231(20)01").getValues());
    }

    @Test
    void checks() {
        Page page = new Document().addPage();
        EAN13 code = new EAN13("4006381333931");
        assertThrows(IllegalArgumentException.class,
                () -> page.drawBarcode(code, 0, 0, 95, 20.0, Color.BLACK, null, HELVETICA, 10.0));
        assertThrows(IllegalArgumentException.class,
                () -> page.drawBarcode(code, 0, 0, 95, 0.0, Color.BLACK, null, HELVETICA, null));
        assertThrows(IllegalArgumentException.class, () -> page.drawBarcode(code, 0, 0, Double.NaN, HELVETICA));
        assertThrows(IllegalArgumentException.class,
                () -> page.drawBarcode(code, 0, 0, 95, null, Color.BLACK, null, HELVETICA, 0.0));
        assertThrows(NullPointerException.class, () -> page.drawBarcode(code, 0, 0, 95, (Font) null));
        assertThrows(IllegalArgumentException.class, () -> page.drawBarcode((LinearBarcode) null, 0, 0, 95, HELVETICA));
        String tooLong = "1".repeat(10001);
        assertThrows(IllegalArgumentException.class, () -> new EAN13(tooLong));
        assertThrows(IllegalArgumentException.class, () -> new Code39(tooLong));
        assertThrows(IllegalArgumentException.class, () -> new ITF(tooLong));
        assertThrows(IllegalArgumentException.class, () -> new Codabar(tooLong));
        assertThrows(IllegalArgumentException.class, () -> Code128.gs1("(10)" + tooLong));
        assertThrows(IllegalArgumentException.class, () -> Code128.gs1(null));
        assertThrows(IllegalArgumentException.class, () -> new EAN13(null));
        assertThrows(IllegalArgumentException.class, () -> new Code128(null));
    }
}
