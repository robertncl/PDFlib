package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** POSTNET, PLANET and MSI barcodes on a page. */
class PostalBarcodeTest {

    /** The same in the Python and .NET suites. */
    static final String SAMPLE_SHA256 = "3629daf2461ec4b93c5bc8fb7b2a33e45d7c1e28892764710c6a0d38702a1192";

    private static PostalBarcode make(String kind, String data) {
        return kind.equals("POSTNET") ? new POSTNET(data) : new PLANET(data);
    }

    @Test
    void sharedCases() throws Exception {
        int cases = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "postal-barcodes.txt"))) {
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            cases++;
            String[] f = line.split("\t");
            if (f[2].startsWith("! ")) {
                assertEquals(f[2].substring(2),
                        assertThrows(IllegalArgumentException.class, () -> make(f[0], f[1]), line).getMessage());
                continue;
            }
            PostalBarcode code = make(f[0], f[1]);
            StringBuilder bars = new StringBuilder();
            for (boolean tall : code.getTall()) {
                bars.append(tall ? '1' : '0');
            }
            assertEquals(f[2], bars.toString());
            assertEquals(9 * bars.length() - 5, code.getColumns());
            assertEquals(5, code.getRows());
        }
        assertTrue(cases > 10);
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage(300, 200);
        page.drawBarcode(new POSTNET("555551237"), 20, 150, 170);
        page.drawBarcode(new POSTNET("12345"), 20, 120, 100, 12.0, new Color(0, 0, 0.6), "A ZIP Code");
        page.drawBarcode(new PLANET("01234567890"), 20, 90, 200);
        page.drawBarcode(new MSI("1234567", 1), 20, 40, 120, StandardFont.of("Helvetica"));
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SAMPLE_SHA256, BarcodeTest.sha256(sample()));
    }

    @Test
    void whatABarcodeSays() {
        assertEquals("5555512372", new POSTNET("555551237").getText());
        assertEquals("012345678905", new PLANET("01234567890").getText());
        assertEquals("123456741", new MSI("1234567", 2).getText());
        assertEquals("12345674", new PdfReader(sample()).extractText(0));
    }

    @Test
    void theBarsCannotBeChanged() {
        POSTNET code = new POSTNET("12345");
        code.getTall()[0] = false;
        assertTrue(code.getTall()[0]);
        assertFalse(code.getTall()[2]);
    }

    @Test
    void checks() {
        for (String data : new String[] {null, "1".repeat(10001)}) {
            assertThrows(IllegalArgumentException.class, () -> new POSTNET(data));
            assertThrows(IllegalArgumentException.class, () -> new PLANET(data));
            assertThrows(IllegalArgumentException.class, () -> new MSI(data));
        }
    }
}
