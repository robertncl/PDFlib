package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SyllablesTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Built the same way in the Python and .NET suites. */
    static final String SYLLABLES_SHA256 = "1c42bb9f02e06a808f3a68db45e32f0c37237714ec22bdea2ebb633f2f5e982d";

    /** Devanagari, Bengali, Kannada, Malayalam, Telugu, Sinhala, Khmer, Myanmar and Thai. */
    static final List<String> LINES = List.of(
            "क्षि र्कं त्न क़ त्र",
            "র্ক ক্ব ক্য কে কো",
            "ರ್ಕ ಕ್ತ ಕಿ",
            "ക്ര ക്യ കൊ ല്ക",
            "క్త కై ర్\u200dక",
            "ක්\u200dර ර්\u200dක කො",
            "ស្ត្រ ម្ម កើ កោ",
            "င်္က ကြ ကေ က္တ",
            "น้ำ เก่ำ");

    static final String WORD = "क्षिर्कंत्नक़त्रक्षिर्कंत्न";

    static TrueTypeFont font() throws Exception {
        return TrueTypeFont.open(TESTDATA.resolve("font-syllables.ttf"));
    }

    static byte[] sample() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        TrueTypeFont f = font();
        for (int i = 0; i < LINES.size(); i++) {
            page.drawText(LINES.get(i), 72, 760 - 30 * i, f, 20);
        }
        page.drawTextBox(String.join(" ", LINES), 72, 460, 130, f, 16, null, Page.Align.LEFT, null);
        page.drawTextBox(WORD, 300, 460, 60, f, 16, null, Page.Align.LEFT, null);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(SYLLABLES_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    @Test
    void vectors() throws Exception {
        TrueTypeFont f = font();
        List<String> rows = Files.readAllLines(TESTDATA.resolve("syllables.txt"));
        for (String row : rows) {
            String[] parts = row.split("\t");
            StringBuilder text = new StringBuilder();
            for (String c : parts[0].split(" ")) {
                text.appendCodePoint(Integer.parseInt(c, 16));
            }
            assertEquals(parts[1], ComplexTextTest.described(f.line(text.toString())), parts[0]);
        }
        assertEquals(405, rows.size());
    }

    @Test
    void textIsExtractedInItsOwnOrder() throws Exception {
        TrueTypeFont f = font();
        Document doc = new Document();
        for (String text : LINES) {
            doc.addPage().drawText(text, 72, 700, f, 20);
        }
        PdfReader reader = new PdfReader(doc.toBytes());
        for (int i = 0; i < LINES.size(); i++) {
            assertEquals(LINES.get(i).replaceAll("[\u200c\u200d]", ""),
                    reader.extractText(i).replaceAll("[\u200c\u200d]", ""));
        }
    }

    @Test
    void linesBreakBetweenSyllables() throws Exception {
        TrueTypeFont f = font();
        Paragraph paragraph = new Paragraph(f, WORD, true);
        List<Integer> starts = Syllables.of(WORD.codePoints().toArray(), "deva").stream()
                .map(Syllables.Syllable::start).toList();
        assertEquals(starts, IntStream.range(0, WORD.length()).filter(paragraph::canBreak).boxed().toList());
        // Thai vowel signs stay with the letters they are written before and after.
        Paragraph thai = new Paragraph(f, "\u0e01\u0e32\u0e01\u0e48\u0e33\u0e01", true);
        assertEquals(List.of(2, 5), IntStream.range(1, 6).filter(thai::canBreak).boxed().toList());
    }

    @Test
    void onlyTheseScriptsAreComplex() {
        assertTrue(UnicodeText.isComplex("\u0915") && UnicodeText.isComplex("\u0e01")
                && UnicodeText.isComplex("\u1780"));
        assertFalse(UnicodeText.isComplex("ae \u00a0\u00d7\u25cc\u200d"));
    }

    @Test
    void damagedTables() throws Exception {
        byte[] data = Files.readAllBytes(TESTDATA.resolve("font-syllables.ttf"));
        String text = String.join(" ", LINES);
        Random random = new Random(7);
        assertTimeout(Duration.ofSeconds(60), () -> {
            for (int n = 0; n < 150; n++) {
                byte[] broken = data.clone();
                int table = 12 + 16 * random.nextInt(3); // GDEF, GPOS and GSUB come first
                int offset = java.nio.ByteBuffer.wrap(data).getInt(table + 8);
                int length = java.nio.ByteBuffer.wrap(data).getInt(table + 12);
                for (int k = 0; k <= random.nextInt(30); k++) {
                    broken[offset + random.nextInt(length)] = (byte) random.nextInt(256);
                }
                Document doc = new Document();
                doc.addPage().drawText(text, 72, 700, new TrueTypeFont(broken), 12);
                assertTrue(doc.toBytes().length > 0);
            }
        });
    }

    @Test
    void longTextIsQuick() throws Exception {
        TrueTypeFont f = font();
        assertTimeout(Duration.ofSeconds(20), () -> {
            f.line("\u0915\u094d".repeat(4000)); // one syllable
            f.line("\u0930\u094d\u0915\u093f".repeat(3000));
            f.line("\u093f".repeat(6000));
            f.line("\u1000" + "\u1031\u102f\u1032".repeat(3000));
            f.line("\u0e48".repeat(5000) + "\u0e33".repeat(3000));
        });
    }

    @Test
    void threadsCanShareAFont() throws Exception {
        TrueTypeFont f = font();
        String text = String.join(" ", LINES);
        String expected = ComplexTextTest.described(font().line(text));
        assertTrue(IntStream.range(0, 400).parallel()
                .allMatch(i -> ComplexTextTest.described(f.line(text)).equals(expected)));
    }
}
