package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;

/** Code 128 and QR Code barcodes. */
class BarcodeTest {

    /** The same in the Python and .NET suites. */
    static final String BARCODES_SHA256 = "a16c7068bd5566c8b881caf02cdf4a03473bd689e159f8ec5377b766008285f3";

    /** SHA-256 of each symbol's modules, a row of 0 and 1 per line; the same in every suite. */
    static final Map<String[], String> MODULES_SHA256 = new LinkedHashMap<>();

    static {
        MODULES_SHA256.put(new String[] {"01234567", "M"}, "1fd7121c43b3846a901e80806d6421d39482c61b0daf77fbbdd59d6bf87f4c50");
        MODULES_SHA256.put(new String[] {"HELLO WORLD", "Q"}, "6530a3ae2fa5f14b04605284a0ef706a55c104911c38ea9bc234b39c93b2e55f");
        MODULES_SHA256.put(new String[] {"https://example.com/a?b=1", "L"}, "6d54d5beb6fb387cec3494731a55c60d1c709cb40c251ad86eeff4922d40e0af");
        MODULES_SHA256.put(new String[] {"Grüße", "H"}, "9ddab7564965588043afa4703d41acfc0c2aa106e1077cd80346852508f09803");
        MODULES_SHA256.put(new String[] {"日本語のテキスト", "M"}, "a5a23db64e70690691101d2c1592e648b1718b507c1b917e446f7da8943ee997");
        MODULES_SHA256.put(new String[] {"x".repeat(300), "M"}, "3efd2aaeab519e378ead906863b11e2d7ccf83e38979eaf960adfb579131e3bf");
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static String modulesDigest(QRCode code) throws Exception {
        StringBuilder text = new StringBuilder();
        for (int r = 0; r < code.getSize(); r++) {
            for (int c = 0; c < code.getSize(); c++) {
                text.append(code.isDark(r, c) ? '1' : '0');
            }
            text.append('\n');
        }
        return sha256(text.toString().getBytes(StandardCharsets.US_ASCII));
    }

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage(300, 300);
        page.drawBarcode(new Code128("PDFlib-128"), 20, 230, 200);
        page.drawBarcode(new Code128("0123456789"), 20, 180, 120, 30.0, new Color(0, 0, 0.6), null);
        page.drawBarcode(new QRCode("https://example.com/a?b=1", QRCode.Level.L), 20, 20, 100);
        page.drawBarcode(new QRCode("日本語のテキスト", QRCode.Level.H), 150, 20, 100, null, Color.BLACK,
                "A QR Code in Japanese");
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(BARCODES_SHA256, sha256(sample()));
    }

    @Test
    void code128Patterns() {
        assertEquals(107, Code128.PATTERNS.length);
        assertEquals(107, java.util.Set.of(Code128.PATTERNS).size());
        for (int v = 0; v < 107; v++) {
            int sum = 0;
            int bars = 0;
            for (int i = 0; i < Code128.PATTERNS[v].length(); i++) {
                int w = Code128.PATTERNS[v].charAt(i) - '0';
                sum += w;
                bars += i % 2 == 0 ? w : 0;
            }
            assertEquals(v == 106 ? 13 : 11, sum);
            assertEquals(0, bars % 2);
        }
    }

    @Test
    void code128Values() {
        Object[][] cases = {
            {"A", new int[] {104, 33, 34, 106}},
            {"1234567890", new int[] {105, 12, 34, 56, 78, 90, 85, 106}},
            {"12345", new int[] {105, 12, 34, 100, 21, 54, 106}},
            {"ABC1234", new int[] {104, 33, 34, 35, 99, 12, 34, 43, 106}},
            {"a\u0001b", new int[] {104, 65, 98, 65, 66, 0, 106}},
            {"X1234Y56789", new int[] {104, 56, 17, 18, 19, 20, 57, 21, 99, 67, 89, 5, 106}},
        };
        for (Object[] c : cases) {
            Code128 code = new Code128((String) c[0]);
            int[] values = (int[]) c[1];
            assertArrayEquals(values, code.getValues(), (String) c[0]);
            assertEquals(11 * (values.length - 1) + 13, code.getColumns());
        }
        assertThrows(IllegalArgumentException.class, () -> new Code128("é"));
        assertThrows(IllegalArgumentException.class, () -> new Code128(""));
        assertThrows(IllegalArgumentException.class, () -> new Code128("1".repeat(10001)));
    }

    @Test
    void qrCodewordsOfTheStandardExample() {
        int[] words = QRCode.codewords(QRCode.segment("01234567".getBytes(StandardCharsets.US_ASCII), "numeric", false, 1),
                16, QRCode.Level.M, 1);
        StringBuilder hex = new StringBuilder();
        for (int w : words) {
            hex.append(String.format("%02X ", w));
        }
        assertEquals("10 20 0C 56 61 80 EC 11 EC 11 EC 11 EC 11 EC 11 A5 24 D4 C1 ED 36 C7 87 2C 55", hex.toString().strip());
        assertEquals(0x07C94, QRCode.bch(7, 0x1F25, 12));
        assertEquals(0x40CE, QRCode.bch(0b00101, 0x537, 10) ^ 0x5412);
    }

    @Test
    void qrVersions() {
        Object[][] cases = {
            {"1".repeat(41), "L", 1}, {"1".repeat(42), "L", 2}, {"A".repeat(25), "L", 1}, {"a".repeat(17), "L", 1},
            {"a".repeat(14), "M", 1}, {"a".repeat(15), "M", 2}, {"1".repeat(7089), "L", 40},
            {"A".repeat(4296), "L", 40}, {"a".repeat(2953), "L", 40}, {"a".repeat(1273), "H", 40}, {"hello", "H", 1},
        };
        for (Object[] c : cases) {
            QRCode code = new QRCode((String) c[0], QRCode.Level.valueOf((String) c[1]));
            assertEquals((int) c[2], code.getVersion());
            assertEquals(17 + 4 * (int) c[2], code.getSize());
        }
        assertThrows(IllegalArgumentException.class, () -> new QRCode("1".repeat(7090), QRCode.Level.L));
        assertThrows(IllegalArgumentException.class, () -> new QRCode("a".repeat(1274), QRCode.Level.H));
        assertThrows(IllegalArgumentException.class, () -> new QRCode("a\ud800b", QRCode.Level.M));
        assertEquals("\u0000\u00ff", new QRCode(new byte[] {0, (byte) 0xFF}, QRCode.Level.M).getText());
    }

    @Test
    void qrModulesAreTheSameInEveryLanguage() throws Exception {
        for (var e : MODULES_SHA256.entrySet()) {
            assertEquals(e.getValue(), modulesDigest(new QRCode(e.getKey()[0], QRCode.Level.valueOf(e.getKey()[1]))),
                    e.getKey()[0]);
        }
    }

    @Test
    void pdfboxRendersEveryModule() throws Exception {
        QRCode code = new QRCode("https://example.com/a?b=1", QRCode.Level.L);
        Document doc = new Document();
        int scale = 4;
        Page page = doc.addPage((code.getSize() + 8) * scale, (code.getSize() + 8) * scale);
        page.drawBarcode(code, 4 * scale, 4 * scale, code.getSize() * scale);
        try (PDDocument pdf = Loader.loadPDF(doc.toBytes())) {
            BufferedImage image = new PDFRenderer(pdf).renderImageWithDPI(0, 72);
            for (int r = 0; r < code.getSize(); r++) {
                for (int c = 0; c < code.getSize(); c++) {
                    int rgb = image.getRGB((c + 4) * scale + scale / 2, (r + 4) * scale + scale / 2) & 0xFFFFFF;
                    assertEquals(code.isDark(r, c), rgb == 0, r + "," + c);
                }
            }
        }
    }

    @Test
    void taggedFigures() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            List<String> alts = new ArrayList<>();
            for (Object kid : ((org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement)
                    pdf.getDocumentCatalog().getStructureTreeRoot().getKids().get(0)).getKids()) {
                var e = (org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement) kid;
                assertEquals("Figure", e.getStructureType());
                alts.add(e.getAlternateDescription());
            }
            assertEquals(List.of("PDFlib-128", "0123456789", "https://example.com/a?b=1", "A QR Code in Japanese"), alts);
        }
    }

    @Test
    void drawing() {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawBarcode(new Code128("ABC"), 10, 10, 50);
        page.drawBarcode(new Code128("ABC"), 10, 100, 400);
        page.drawBarcode(new QRCode("x"), 10, 200, 42, null,
                new TilingPattern(2, 2).fill(new Shape().rect(0, 0, 1, 1), Color.BLACK), null);
        String content = new String(page.getContent().getData(), StandardCharsets.ISO_8859_1);
        assertTrue(content.contains(" 18 re") && content.contains(" 60 re") && content.contains("/Pattern cs"));
        assertThrows(IllegalArgumentException.class, () -> page.drawBarcode(null, 0, 0, 10));
    }
}
