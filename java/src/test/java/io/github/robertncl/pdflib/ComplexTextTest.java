package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class ComplexTextTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Built the same way in the Python and .NET suites. */
    static final String COMPLEX_SHA256 = "69f93766d90c47277bd0845b05e618cbb445380c9795d213ff023cd10a46e356";

    static final String TEXT = "لَا ملّم (12) بلا رم";

    static TrueTypeFont font() throws Exception {
        return TrueTypeFont.open(TESTDATA.resolve("font-complex.ttf"));
    }

    static byte[] sample() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        TrueTypeFont f = font();
        page.drawText(TEXT, 72, 760, f, 20);
        page.drawText("ae1 a\u0301 אבּ", 72, 730, f, 20);
        page.drawTextBox(TEXT + " " + "بلمهرلاملمهلملململمه" + "\nae\n" + TEXT, 72, 710, 110, f, 16, null,
                Page.Align.RIGHT, null);
        Table table = new Table(1, 2).font(f).size(12).align(Page.Align.CENTER);
        table.addRow("لم", "بلا رم لم مهر لام لا بلم");
        page.drawTable(table, 300, 700, 120);
        page.addFreeText(300, 500, 100, 60, "ملم لا بلا رم لا", f, 14, Color.BLACK, null, Page.Align.RIGHT, null, null);
        page.addStamp(300, 400, 100, 40, "لا", new Color(0.8, 0, 0), f, null, null);
        page.addTextField("box", 72, 300, 90, 80, "رم لا بلا\nملم لا بلم مهر",
                new FieldOptions().font(f).size(14).multiline(true).align(Page.Align.RIGHT));
        page.addTextField("line", 72, 250, 90, 20, "لا رم", new FieldOptions().font(f).size(0));
        page.addComboBox("choice", 72, 200, 90, 20, List.of("لا", "بلا"), "بلا", new FieldOptions().font(f));
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(COMPLEX_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    static String described(TextLine line) {
        StringBuilder out = new StringBuilder().append(line.width).append(' ');
        String between = "";
        for (TextLine.Part part : line.parts) {
            out.append(between).append(part.rise());
            between = " ";
            if (!part.said().isEmpty()) {
                out.append('[').append(String.join(" ", part.said().substring(1).codePoints()
                        .mapToObj(c -> String.format("%04X", c)).toList())).append(']');
            }
            out.append(':').append(String.join(",", part.items().stream()
                    .map(p -> p instanceof byte[] b ? HexFormat.of().formatHex(b) : p.toString()).toList()));
        }
        return out.toString();
    }

    private static int[] hex(String numbers) {
        return numbers.isBlank() ? new int[0]
                : Arrays.stream(numbers.strip().split(" ")).mapToInt(n -> Integer.parseInt(n, 16)).toArray();
    }

    @Test
    void shapingVectors() throws Exception {
        TrueTypeFont f = font();
        List<String> rows = Files.readAllLines(TESTDATA.resolve("complex-text.txt"));
        assertEquals(260, rows.size());
        for (String row : rows) {
            String[] parts = row.split("\t");
            int[] chars = hex(parts[0]);
            String text = new String(chars, 0, chars.length);
            assertEquals(parts[1], described(f.line(text)), parts[0]);
            assertArrayEquals(f.line(text).codes, f.encode(text));
        }
    }

    @Test
    void bidiVectors() throws Exception {
        int count = 0;
        for (String row : Files.readAllLines(TESTDATA.resolve("bidi.txt"))) {
            if (row.startsWith("#")) {
                continue;
            }
            String[] parts = row.split(";", -1);
            int[] chars = hex(parts[0]);
            UnicodeText.Levels found = UnicodeText.levels(chars, parts[1].equals("2") ? -1 : Integer.parseInt(parts[1]));
            assertEquals(Integer.parseInt(parts[2]), found.base(), row);
            int[] levels = UnicodeText.lineLevels(chars, found.levels(), found.base());
            String[] expected = parts[3].strip().split(" ");
            for (int i = 0; i < chars.length; i++) {
                assertTrue(expected[i].equals("x") || Integer.parseInt(expected[i]) == levels[i], row);
            }
            List<String> seen = new ArrayList<>();
            for (int[] run : UnicodeText.visualRuns(levels)) {
                for (int k = 0; k < run[1] - run[0]; k++) {
                    int i = (run[2] & 1) != 0 ? run[1] - 1 - k : run[0] + k;
                    if (!expected[i].equals("x")) {
                        seen.add(String.valueOf(i));
                    }
                }
            }
            assertEquals(parts[4].strip(), String.join(" ", seen), row);
            count++;
        }
        assertEquals(652, count);
    }

    @Test
    void simpleTextIsAsBefore() throws Exception {
        assertTrue(font().line("ae 12.").glyphs.isEmpty());
        assertFalse(UnicodeText.isComplex("Ünïcödé — “text” 漢字"));
        Document doc = new Document();
        doc.addPage().drawText("ae", 72, 700, font(), 12);
        assertFalse(new String(doc.toBytes(), StandardCharsets.ISO_8859_1).contains("ActualText"));
    }

    @Test
    void wrapping() throws Exception {
        TrueTypeFont f = font();
        String text = "لا بلم رم ملم لام مهر";
        List<byte[]> whole = f.wrap(text, 20, 1000);
        assertEquals(1, whole.size());
        assertArrayEquals(f.encode(text), whole.get(0));
        // Lines are made in reading order: the first line has the first words.
        List<byte[]> two = f.wrap("لا رم", 20, f.width("رم", 20) + 1);
        assertArrayEquals(f.encode("لا"), two.get(0));
        assertArrayEquals(f.encode("رم"), two.get(1));
        // A word that is cut keeps its joined forms: the pieces are those of the whole word.
        String word = "ململململ";
        List<byte[]> pieces = f.wrap(word, 20, 30);
        assertTrue(pieces.size() > 1);
        java.io.ByteArrayOutputStream joined = new java.io.ByteArrayOutputStream();
        for (int i = pieces.size() - 1; i >= 0; i--) {
            joined.writeBytes(pieces.get(i));
        }
        assertArrayEquals(f.encode(word), joined.toByteArray());
        assertEquals(1, f.wrap("رَََ", 20, 1).size()); // marks stay with their letter
    }

    @Test
    void wrappingTakesLinearWork() throws Exception {
        TrueTypeFont f = font();
        assertTimeout(Duration.ofSeconds(30), () -> {
            f.wrap("لا بلم رم ملم ".repeat(1500), 10, 1e9); // one line of 21,000 characters
            f.wrap("لم".repeat(3000), 10, 40);
        });
    }

    @Test
    void textExtractsInReadingOrder() throws Exception {
        byte[] data = sample();
        String[] text = new PdfReader(data).extractText(0).split("\n");
        assertEquals("ae1 a\u0301 אבּ", text[1]);
        assertTrue(text[0].startsWith("لَا"), text[0]); // the mark is on the first part of the ligature
        TrueTypeFont f = font();
        Random rng = new Random(4);
        for (int n = 0; n < 40; n++) {
            StringBuilder line = new StringBuilder();
            for (int w = rng.nextInt(5); w >= 0; w--) {
                for (int k = rng.nextInt(5); k >= 0; k--) {
                    line.append("ابلمهر".charAt(rng.nextInt(6))).append(rng.nextInt(4) == 0 ? "\u064e" : "");
                }
                line.append(w > 0 ? " " : "");
            }
            Document doc = new Document();
            doc.addPage().drawText(line.toString(), 72, 700, f, rng.nextBoolean() ? 8 : 20);
            assertEquals(line.toString(), new PdfReader(doc.toBytes()).extractText(0));
        }
        try (PDDocument pdf = Loader.loadPDF(data)) {
            assertTrue(new PDFTextStripper().getText(pdf).contains("12"));
        }
    }

    @Test
    void actualTextOfOtherFiles() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("x", 0, 0);
        page.getContent().raw(("BT /F1 12 Tf 72 700 Td /Span <</ActualText (whole)>> BDC (pa) Tj (rts) Tj EMC ( after) Tj ET "
                + "BT /F1 12 Tf 72 680 Td /P /M0 BDC /Span <</ActualText (inner)>> BDC (x) Tj EMC (y) Tj EMC (z) Tj ET")
                .getBytes(StandardCharsets.US_ASCII));
        String[] lines = new PdfReader(doc.toBytes()).extractText(0).split("\n");
        assertEquals("whole after", lines[0]);
        assertEquals("inneryz", lines[1]);
    }

    @Test
    void rightToLeftLinesOfOtherFiles() {
        for (String text : List.of("السعر 1,250 ريال (خصم 10%) في 2026", "שלום לכולם, world!", "The word שלום is here",
                "abc 12", "10% في")) {
            assertEquals(text, UnicodeText.toLogical(UnicodeText.toVisual(text)));
        }
        assertEquals("12 בא", UnicodeText.toVisual("אב 12"));
    }

    @Test
    void redactionRemovesTheWords() throws Exception {
        Document doc = new Document();
        doc.addPage().drawText("بر لا", 72, 700, font(), 20);
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.page(0).redact(60, 690, 200, 40);
        byte[] data = editor.toBytes();
        assertEquals("", new PdfReader(data).extractText(0));
        assertFalse(new String(data, StandardCharsets.ISO_8859_1).contains("ActualText"));
    }

    @Test
    void charactersTheFontDoesNotHave() throws Exception {
        TrueTypeFont f = font();
        assertTrue(f.canEncode("لا\u200f\u200d"));
        assertFalse(f.canEncode("لاش"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> f.encode("لاش")).getMessage().contains("U+0634"));
    }

    @Test
    void switches() throws Exception {
        TrueTypeFont f = font();
        byte[] joined = f.encode("لا");
        f.setLigatures(false);
        assertArrayEquals(joined, f.encode("لا")); // a required ligature
        long wide = f.line("رم").width;
        f.setKerning(false);
        assertNotEquals(wide, f.line("رم").width);
    }

    @Test
    void fieldsFilledIn() throws Exception {
        Document doc = new Document();
        doc.addPage().addTextField("box", 72, 300, 90, 80, "", new FieldOptions().multiline(true));
        Editor editor = new Editor(new PdfReader(doc.toBytes()));
        editor.setField("box", "رم لا بلا ملم لا بلم مهر", font());
        assertEquals("رم لا بلا ملم لا بلم مهر", new PdfReader(editor.toBytes()).getFields().get(0).value());
    }

    @Test
    void damagedTablesDrawAllTheSame() throws Exception {
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font-complex.ttf"));
        Random rng = new Random(11);
        for (String tag : new String[] {"GSUB", "GPOS", "GDEF"}) {
            int record = 12;
            while (!new String(original, record, 4, StandardCharsets.ISO_8859_1).equals(tag)) {
                record += 16;
            }
            int offset = ByteBuffer.wrap(original, record + 8, 4).getInt();
            int length = ByteBuffer.wrap(original, record + 12, 4).getInt();
            for (int n = 0; n < 300; n++) {
                byte[] data = original.clone();
                for (int k = rng.nextInt(8); k >= 0; k--) {
                    data[offset + rng.nextInt(length)] = (byte) (rng.nextInt(4) == 0 ? 255 : rng.nextInt(256));
                }
                Document doc = new Document();
                doc.addPage().drawTextBox(TEXT + " a\u0301e1", 72, 700, 60, new TrueTypeFont(data), 12);
                new PdfReader(doc.toBytes()).extractText(0);
            }
        }
    }

    /** Every script record leads to one script, whose features all have the same many lookups. */
    @Test
    void layoutTablesThatRepeatThemselves() throws Exception {
        int count = 8000;
        int scripts = 10 + 2 + 6000 + 4 + 4000;
        ByteBuffer table = ByteBuffer.allocate(scripts + 2 + 6 * count + 10 + 2000);
        table.putShort((short) 1).putShort((short) 0).putShort((short) scripts).putShort((short) 10)
                .putShort((short) (scripts - 4));
        table.putShort((short) 1000);
        for (int i = 0; i < 1000; i++) {
            table.put("liga".getBytes(StandardCharsets.US_ASCII)).putShort((short) 6002);
        }
        table.putShort((short) 0).putShort((short) 2000).put(new byte[4000]).putShort((short) count);
        for (int i = 0; i < count; i++) {
            table.put(String.format(Locale.ROOT, "%04d", i).getBytes(StandardCharsets.US_ASCII))
                    .putShort((short) (2 + 6 * count));
        }
        table.putShort((short) 4).putShort((short) 0).putShort((short) 0).putShort((short) 0xFFFF).putShort((short) 1000);
        for (int i = 0; i < 1000; i++) {
            table.putShort((short) i);
        }
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font-shaping.ttf"));
        byte[] data = Arrays.copyOf(original, original.length + table.capacity());
        System.arraycopy(table.array(), 0, data, original.length, table.capacity());
        int record = 12;
        while (!new String(data, record, 4, StandardCharsets.ISO_8859_1).equals("GSUB")) {
            record += 16;
        }
        ByteBuffer.wrap(data).putInt(record + 8, original.length).putInt(record + 12, table.capacity());
        TrueTypeFont f = new TrueTypeFont(data);
        assertTimeout(Duration.ofSeconds(5), () -> f.encode("fi"));
    }

    private static void put(ByteArrayOutputStream out, int... values) {
        for (int value : values) {
            out.write(value >> 8);
            out.write(value);
        }
    }

    private static int[] same(int count, int value) {
        int[] values = new int[count];
        Arrays.fill(values, value);
        return values;
    }

    /** A font whose {@code ccmp} feature has the same lookup many times. */
    private static TrueTypeFont substitutions(int lookups, ByteArrayOutputStream lookup) throws Exception {
        ByteArrayOutputStream table = new ByteArrayOutputStream();
        put(table, 1, 0, 10, 30, 42 + 2 * lookups, 1);
        table.writeBytes("DFLT".getBytes(StandardCharsets.US_ASCII));
        put(table, 8, 4, 0, 0, 0xFFFF, 1, 0, 1);
        table.writeBytes("ccmp".getBytes(StandardCharsets.US_ASCII));
        put(table, 8, 0, lookups);
        for (int i = 0; i < lookups; i++) {
            put(table, i);
        }
        put(table, lookups);
        put(table, same(lookups, 2 + 2 * lookups));
        table.writeBytes(lookup.toByteArray());
        byte[] original = Files.readAllBytes(TESTDATA.resolve("font-complex.ttf"));
        byte[] data = Arrays.copyOf(original, original.length + table.size());
        System.arraycopy(table.toByteArray(), 0, data, original.length, table.size());
        int record = 12;
        while (!new String(data, record, 4, StandardCharsets.ISO_8859_1).equals("GSUB")) {
            record += 16;
        }
        ByteBuffer.wrap(data).putInt(record + 8, original.length).putInt(record + 12, table.size());
        return new TrueTypeFont(data);
    }

    /** Each table asks for much more work than a run of text may take, from few bytes. */
    @Test
    void workIsLimited() throws Exception {
        // Subtables that all replace a glyph with the same 65535 glyphs.
        ByteArrayOutputStream sequences = new ByteArrayOutputStream();
        put(sequences, 2, 0, 30000);
        put(sequences, same(30000, 60006));
        put(sequences, 1, 1030, 512);
        put(sequences, same(512, 1040));
        put(sequences, 2, 1, 0, 0xFFFF, 0, 0xFFFF);
        put(sequences, new int[0xFFFF]);
        // Subtables that cover none of the glyphs.
        ByteArrayOutputStream subtables = new ByteArrayOutputStream();
        put(subtables, 1, 0, 30000);
        put(subtables, same(30000, 60006));
        put(subtables, 1, 6, 0, 1, 1, 0xFFFF);
        // Reverse chaining that covers none of the glyphs.
        ByteArrayOutputStream reverse = new ByteArrayOutputStream();
        put(reverse, 8, 0, 1, 8, 1, 6, 0, 1, 1, 0xFFFF);
        for (TrueTypeFont f : List.of(substitutions(1, sequences), substitutions(15, subtables),
                substitutions(30000, reverse))) {
            assertTimeout(Duration.ofSeconds(5), () -> new Document().addPage().drawText("لا بلم مهر", 72, 700, f, 12));
            assertTrue(f.shaping().substitutions.damaged);
        }
    }
}
