package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.ParserTest.b;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TextExtractorTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    // The Python and .NET suites check the same text.
    static final String TEXT_PDF_PAGE_1 = String.join("\n",
            "Line one: Łﬁ€a",
            "Kerned words",
            "’quoted‘",
            "ЖfiABC",
            "Left column Right column",
            "First",
            "Second",
            "Third",
            "Fourth",
            "In a form",
            "After image",
            "E = mc2",
            "wide spaces",
            "Rotated");

    @AfterEach
    void restoreLimit() {
        TextExtractor.maxOperations = TextExtractor.MAX_OPERATIONS;
    }

    @Test
    void textPdf() throws Exception {
        PdfReader reader = new PdfReader(TESTDATA.resolve("text.pdf"));
        assertEquals(TEXT_PDF_PAGE_1, reader.extractText(0));
        assertEquals("Second page", reader.extractText(1));
    }

    @Test
    void chunksHavePositions() throws Exception {
        PdfReader reader = new PdfReader(TESTDATA.resolve("text.pdf"));
        List<TextChunk> chunks = reader.extractChunks(0);
        TextChunk first = chunks.get(0);
        assertEquals("Line one: Łﬁ€a", first.text());
        assertEquals(72.0, first.x());
        assertEquals(720.0, first.y());
        assertEquals(12.0, first.size());
        // Text rise (4 Ts, set earlier) outlasts ET; the text is turned, so the rise moves it left.
        TextChunk rotated = chunks.get(chunks.size() - 1);
        assertEquals("Rotated", rotated.text());
        assertEquals(496.0, rotated.x());
        assertEquals(496.0, rotated.endX());
        assertTrue(rotated.endY() > 300.0);
    }

    @Test
    void pageIndexIsChecked() throws Exception {
        PdfReader reader = new PdfReader(TESTDATA.resolve("text.pdf"));
        assertThrows(IndexOutOfBoundsException.class, () -> reader.extractText(2));
    }

    @Test
    void roundTripThroughDocument() {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Hello, world", 72, 770, "Helvetica-Bold", 24);
        page.drawTextBox("The quick brown fox jumps over the lazy dog. Café – “quotes” €5.",
                72, 700, 200, "Times-Roman", 11);
        doc.addPage().drawText("Page two", 72, 700, "Courier", 12);
        PdfReader reader = new PdfReader(doc.toBytes());
        assertEquals("Hello, world\nThe quick brown fox jumps over the lazy\ndog. Café – “quotes” €5.",
                reader.extractText(0));
        assertEquals("Page two", reader.extractText(1));
    }

    @Test
    void agreesWithPdfBox() throws Exception {
        // PDFBox, written separately, finds the same words.
        Document doc = new Document();
        doc.addPage().drawTextBox("Pack my box with five dozen liquor jugs, then sail away.", 72, 700, 150,
                "Helvetica", 12);
        byte[] data = doc.toBytes();
        List<String> ours = Arrays.asList(new PdfReader(data).extractText(0).split("\\s+"));
        try (PDDocument pdf = Loader.loadPDF(data)) {
            List<String> theirs = Arrays.asList(new PDFTextStripper().getText(pdf).trim().split("\\s+"));
            assertEquals(theirs, ours);
        }
    }

    @Test
    void encryptedFile() throws Exception {
        PdfReader reader = new PdfReader(TESTDATA.resolve("aes-256.pdf"), "user");
        assertTrue(reader.extractText(0).contains("Secret text"));
    }

    @Test
    void parseContent() {
        List<TextExtractor.Operation> ops = TextExtractor.parseContent(
                b("q 1 0 0 1 72 500 cm /F1 12 Tf [(a) -20 (b)] TJ BI /W 1 /H 1 ID \0ÿ EI Q"));
        assertEquals(List.of("q", "cm", "Tf", "TJ", "BI", "Q"), ops.stream().map(TextExtractor.Operation::operator).toList());
        assertEquals(List.of(new PdfInteger(1), new PdfInteger(0), new PdfInteger(0), new PdfInteger(1),
                new PdfInteger(72), new PdfInteger(500)), ops.get(1).operands());
        assertEquals(new PdfInteger(1), ((PdfDictionary) ops.get(4).operands().get(0)).get("W"));
        // Parsing stops at malformed data and keeps what came before.
        assertEquals(List.of("BT"), TextExtractor.parseContent(b("BT (unterminated")).stream()
                .map(TextExtractor.Operation::operator).toList());
        assertEquals(List.of("q", "Q", "Tj"), TextExtractor.parseContent(b("q Q ) ] } (x) Tj")).stream()
                .map(TextExtractor.Operation::operator).toList());
    }

    @Test
    void cmap() {
        CMap cmap = CMap.parse(b(
                "2 begincodespacerange <00> <80> <8140> <FFFF> endcodespacerange\n"
                + "1 beginbfrange <8141> <8143> [<0041> <0042>] endbfrange\n"
                + "1 beginbfrange <20> <22> <0061> endbfrange\n"
                + "1 beginbfrange <0002> <0001> <0041> endbfrange\n" // ends before it starts: ignored
                + "1 begincidrange <8140> <817F> 633 endcidrange\n"));
        byte[] data = {0x20, (byte) 0x81, 0x41, 0x21};
        assertEquals(1, cmap.spaces.size(data, 0));
        assertEquals(2, cmap.spaces.size(data, 1));
        assertEquals("A", cmap.text(2, 0x8141));
        assertEquals("B", cmap.text(2, 0x8142));
        assertNull(cmap.text(2, 0x8143)); // the array is shorter than the range
        assertEquals("a", cmap.text(1, 0x20));
        assertEquals("c", cmap.text(1, 0x22));
        assertNull(cmap.text(2, 1));
        assertNull(cmap.text(2, 2));
        assertEquals(634, cmap.cid(CMap.key(2, 0x8141)));
    }

    @Test
    void glyphNames() {
        assertEquals("Á", GlyphNames.text("Aacute", false));
        assertEquals("a", GlyphNames.text("a.sc", false));
        assertEquals("AB", GlyphNames.text("uni00410042", false));
        assertEquals("😀", GlyphNames.text("u1F600", false));
        assertNull(GlyphNames.text("uniD800", false));
        assertNull(GlyphNames.text("nonsense", false));
        assertEquals("fi", GlyphNames.text("f_nonsense_i", false));
        assertEquals("ab", GlyphNames.text("_a__b_", false));
        // Each glyph shown can ask again, so names have limits: 127 characters, and four parts that are not known.
        assertEquals("A".repeat(31), GlyphNames.text("uni" + "0041".repeat(31), false));
        assertNull(GlyphNames.text("uni" + "0041".repeat(32), false));
        assertEquals("a".repeat(64), GlyphNames.text("a" + "_a".repeat(63), false));
        assertNull(GlyphNames.text("a" + "_a".repeat(63) + ".", false));
        assertEquals("a", GlyphNames.text("a" + "_?".repeat(4), false));
        assertNull(GlyphNames.text("a" + "_?".repeat(5), false));
        assertEquals("a", GlyphNames.text("a_uniD800_uD800_u41_?", false));
        assertNull(GlyphNames.text("a_uniD800_uD800_u41_?_uni", false));
    }

    static PdfDictionary form(PdfDictionary resources) {
        PdfDictionary d = new PdfDictionary().put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Form"))
                .put("BBox", PdfArray.of(0, 0, 1, 1));
        return resources == null ? d : d.put("Resources", resources);
    }

    static byte[] onePage(PdfWriter writer, byte[] content, PdfDictionary resources) {
        PdfReference pages = writer.reserve();
        PdfReference contentRef = writer.add(new PdfStream(content));
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 100, 100)).put("Contents", contentRef).put("Resources", resources));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        return writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages)), null);
    }

    /** Forms that each draw the next one fanOut times: fanOut^depth draws in all. */
    static byte[] formBomb(int fanOut, int depth) {
        PdfWriter writer = new PdfWriter();
        PdfReference previous = writer.add(new PdfStream(b("BT ET"), form(null)));
        for (int i = 0; i < depth; i++) {
            previous = writer.add(new PdfStream(b("/X Do ".repeat(fanOut)),
                    form(new PdfDictionary().put("XObject", new PdfDictionary().put("X", previous)))));
        }
        return onePage(writer, b("/X Do"), new PdfDictionary().put("XObject", new PdfDictionary().put("X", previous)));
    }

    @Test
    void formsDrawingEachOtherAreCapped() {
        TextExtractor.maxOperations = 10_000;
        assertEquals("", new PdfReader(formBomb(10, 3)).extractText(0)); // about 1,100 operators: fine
        PdfReader reader = new PdfReader(formBomb(10, 8)); // 10^8 operators
        PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> reader.extractText(0));
        assertTrue(e.getMessage().contains("operators"));
    }

    @Test
    void formThatDrawsItselfIsSkipped() {
        PdfWriter writer = new PdfWriter();
        PdfReference form = writer.reserve();
        writer.set(form, new PdfStream(b("/Me Do"),
                form(new PdfDictionary().put("XObject", new PdfDictionary().put("Me", form)))));
        byte[] data = onePage(writer, b("/Me Do"), new PdfDictionary().put("XObject", new PdfDictionary().put("Me", form)));
        assertEquals("", new PdfReader(data).extractText(0));
    }

    @Test
    void type3FontMatrixScalesWidths() {
        PdfWriter writer = new PdfWriter();
        PdfReference font = writer.add(new PdfDictionary().put("Type", new PdfName("Font"))
                .put("Subtype", new PdfName("Type3")).put("FontMatrix", PdfArray.of(0.01, 0, 0, 0.01, 0, 0))
                .put("FirstChar", 65).put("Widths", PdfArray.of(100, 100)).put("CharProcs", new PdfDictionary())
                .put("FontBBox", PdfArray.of(0, 0, 100, 100))
                .put("Encoding", new PdfDictionary().put("Type", new PdfName("Encoding"))
                        .put("Differences", PdfArray.of(65, new PdfName("A"), new PdfName("B")))));
        byte[] data = onePage(writer, b("BT /T3 10 Tf 0 0 Td (AB) Tj ET"),
                new PdfDictionary().put("Font", new PdfDictionary().put("T3", font)));
        TextChunk chunk = new PdfReader(data).extractChunks(0).get(0);
        assertEquals("AB", chunk.text());
        assertEquals(20.0, chunk.endX(), 1e-9); // two glyphs, each 100 * 0.01 * 10 points wide
    }

    @Test
    void howLargeTypeAndItsSpacesAre() {
        // The matrix of a Type 3 font may be any, so the widths of its glyphs say how large they look. In the third
        // font code 32 is another glyph, so its width is not that of a space.
        String content = "BT /F0 .125 Tf (AB) Tj 0 -20 Td /F1 10 Tf (!) Tj 0 -20 Td /F2 10 Tf ( ) Tj 0 -20 Td"
                + " /F3 160 Tf (A) Tj ET";
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                .put(20, "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[32 64 0 (x) 48]>>")
                .put(21, "<</Type/Font/Subtype/Type3/FontMatrix[.0078125 0 0 .0078125 0 0]/FirstChar 32/Widths[48 96]>>")
                .put(22, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[875]"
                        + "/Encoding<</Differences[32/Lslash]>>>>")
                .put(23, "<</Type/Font/Subtype/Type3/FontMatrix[-.0009765625 0 0 1 0 0]/FirstChar 65/Widths[64]>>");
        pdf.page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R/F2 22 0 R/F3 23 0 R>>>>";
        assertEquals(List.of(new TextChunk("AB", 0, 0, 12, 0, 12, 3), new TextChunk("!", 0, -20, 7.5, -20, 10, 3.75),
                new TextChunk("\u0141", 0, -40, 8.75, -40, 10, 2.5), new TextChunk("A", 0, -60, -10, -60, 20, 5)),
                pdf.open().extractChunks(0));
    }

    @Test
    void glyphsThatNothingSaysWhatTheyAre() {
        // Between pieces of text they leave a gap. A string without any other glyphs is one piece without text.
        String content = "BT /F0 10 Tf (\\001AB\\001\\001C\\001) Tj 0 -20 Td (\\001\\001) Tj 0 -20 Td (A\\002B) Tj"
                + " 0 -20 Td (\\002A\\001) Tj ET";
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                .put(20, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 1/Widths[250 100]"
                        + "/FontDescriptor<</MissingWidth 500>>>>");
        pdf.page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>";
        assertEquals(List.of(new TextChunk("AB", 2.5, 0, 12.5, 0, 10, 5), new TextChunk("C", 17.5, 0, 22.5, 0, 10, 5),
                new TextChunk("", 0, -20, 5, -20, 10, 5), new TextChunk("AB", 0, -40, 11, -40, 10, 5),
                new TextChunk("A", 0, -60, 6, -60, 10, 5)), pdf.open().extractChunks(0));
    }

    private static PdfReader pageWith(PdfWriter writer, PdfObject contents, PdfDictionary resources) {
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 1, 1)).put("Contents", contents).put("Resources", resources));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        return new PdfReader(writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog"))
                .put("Pages", pages)), null));
    }

    @Test
    void contentBytesAreCapped() {
        // A form of nothing but white space has no operators to count; drawing it again and again,
        // or listing one content stream many times, must still end.
        TextExtractor.maxContentBytes = 100_000;
        try {
            for (int draws : new int[] {5, 50}) {
                PdfWriter writer = new PdfWriter();
                PdfReference form = writer.add(new PdfStream(b(" ".repeat(10_000)), form(null)));
                PdfReader reader = pageWith(writer, writer.add(new PdfStream(b("/X Do ".repeat(draws)))),
                        new PdfDictionary().put("XObject", new PdfDictionary().put("X", form)));
                if (draws == 5) {
                    assertEquals("", reader.extractText(0));
                } else {
                    PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> reader.extractText(0));
                    assertTrue(e.getMessage().contains("bytes"));
                }
            }
            for (int copies : new int[] {5, 50}) {
                PdfWriter writer = new PdfWriter();
                PdfReference spaces = writer.add(new PdfStream(b(" ".repeat(10_000))));
                PdfArray contents = new PdfArray();
                for (int i = 0; i < copies; i++) {
                    contents.add(spaces);
                }
                PdfReader reader = pageWith(writer, contents, new PdfDictionary());
                if (copies == 5) {
                    assertEquals("", reader.extractText(0));
                } else {
                    PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> reader.extractText(0));
                    assertTrue(e.getMessage().contains("bytes"));
                }
            }
        } finally {
            TextExtractor.maxContentBytes = TextExtractor.MAX_CONTENT_BYTES;
        }
    }

    @Test
    void fontsShareACMap() {
        String cmap = "begincmap 1 begincodespacerange <00> <FF> endcodespacerange "
                + "1 beginbfchar <41> <0042> endbfchar endcmap";
        PdfWriter writer = new PdfWriter();
        PdfReference toUnicode = writer.add(new PdfStream(b(cmap)));
        PdfDictionary fonts = new PdfDictionary();
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            fonts.put("F" + i, new PdfDictionary().put("Type", new PdfName("Font")).put("Subtype", new PdfName("Type1"))
                    .put("BaseFont", new PdfName("Helvetica")).put("ToUnicode", toUnicode));
            content.append("BT /F").append(i).append(" 1 Tf ").append(10 * i).append(" 0 Td (A) Tj ET ");
        }
        PdfReader reader = pageWith(writer, writer.add(new PdfStream(b(content.toString()))),
                new PdfDictionary().put("Font", fonts));
        assertEquals("B".repeat(20), reader.extractText(0).replace(" ", ""));
    }
}
