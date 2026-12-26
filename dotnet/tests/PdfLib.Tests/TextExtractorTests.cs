using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("TextExtractor")] // tests change the operation limit, so they run one at a time
public sealed class TextExtractorTests : IDisposable
{
    // The Python and Java suites check the same text.
    private static readonly string TextPdfPage1 = string.Join("\n",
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

    public void Dispose() => TextExtractor.OperationLimit = TextExtractor.MaxOperations;

    [Fact]
    public void TextPdf()
    {
        PdfReader reader = PdfReader.Open(TestData("text.pdf"));
        Assert.Equal(TextPdfPage1, reader.ExtractText(0));
        Assert.Equal("Second page", reader.ExtractText(1));
    }

    [Fact]
    public void ChunksHavePositions()
    {
        PdfReader reader = PdfReader.Open(TestData("text.pdf"));
        List<TextChunk> chunks = reader.ExtractChunks(0);
        TextChunk first = chunks[0];
        Assert.Equal("Line one: Łﬁ€a", first.Text);
        Assert.Equal((72.0, 720.0, 12.0), (first.X, first.Y, first.Size));
        // Text rise (4 Ts, set earlier) outlasts ET; the text is turned, so the rise moves it left.
        TextChunk rotated = chunks[^1];
        Assert.Equal("Rotated", rotated.Text);
        Assert.Equal(496.0, rotated.X);
        Assert.Equal(496.0, rotated.EndX);
        Assert.True(rotated.EndY > 300.0);
    }

    [Fact]
    public void PageIndexIsChecked()
    {
        PdfReader reader = PdfReader.Open(TestData("text.pdf"));
        Assert.Throws<ArgumentOutOfRangeException>(() => reader.ExtractText(2));
    }

    [Fact]
    public void RoundTripThroughDocument()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Hello, world", 72, 770, font: "Helvetica-Bold", size: 24);
        page.DrawTextBox("The quick brown fox jumps over the lazy dog. Café – “quotes” €5.", 72, 700, width: 200,
            font: "Times-Roman", size: 11);
        doc.AddPage().DrawText("Page two", 72, 700, font: "Courier");
        var reader = new PdfReader(doc.ToBytes());
        Assert.Equal("Hello, world\nThe quick brown fox jumps over the lazy\ndog. Café – “quotes” €5.", reader.ExtractText(0));
        Assert.Equal("Page two", reader.ExtractText(1));
    }

    [Fact]
    public void AgreesWithPdfPig()
    {
        // PdfPig, written separately, finds the same words.
        var doc = new Document();
        doc.AddPage().DrawTextBox("Pack my box with five dozen liquor jugs, then sail away.", 72, 700, width: 150, size: 12);
        byte[] data = doc.ToBytes();
        string[] ours = new PdfReader(data).ExtractText(0).Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        using var pdf = PdfDocument.Open(data);
        string[] theirs = pdf.GetPage(1).GetWords().Select(w => w.Text).ToArray();
        Assert.Equal(theirs, ours);
    }

    [Fact]
    public void EncryptedFile()
    {
        PdfReader reader = PdfReader.Open(TestData("aes-256.pdf"), "user");
        Assert.Contains("Secret text", reader.ExtractText(0));
    }

    [Fact]
    public void ParseContent()
    {
        var ops = TextExtractor.ParseContent(B("q 1 0 0 1 72 500 cm /F1 12 Tf [(a) -20 (b)] TJ BI /W 1 /H 1 ID \0ÿ EI Q"));
        Assert.Equal(new[] { "q", "cm", "Tf", "TJ", "BI", "Q" }, ops.Select(o => o.Operator));
        Assert.Equal(new PdfObject[] { new PdfInteger(1), new PdfInteger(0), new PdfInteger(0), new PdfInteger(1),
            new PdfInteger(72), new PdfInteger(500) }, ops[1].Operands);
        Assert.Equal(new PdfInteger(1), ((PdfDictionary)ops[4].Operands[0]).Get("W"));
        // Parsing stops at malformed data and keeps what came before.
        Assert.Equal(new[] { "BT" }, TextExtractor.ParseContent(B("BT (unterminated")).Select(o => o.Operator));
        Assert.Equal(new[] { "q", "Q", "Tj" }, TextExtractor.ParseContent(B("q Q ) ] } (x) Tj")).Select(o => o.Operator));
    }

    [Fact]
    public void CMapParsing()
    {
        var cmap = CMap.Parse(B(
            "2 begincodespacerange <00> <80> <8140> <FFFF> endcodespacerange\n"
            + "1 beginbfrange <8141> <8143> [<0041> <0042>] endbfrange\n"
            + "1 beginbfrange <20> <22> <0061> endbfrange\n"
            + "1 beginbfrange <0002> <0001> <0041> endbfrange\n" // ends before it starts: ignored
            + "1 begincidrange <8140> <817F> 633 endcidrange\n"));
        byte[] data = { 0x20, 0x81, 0x41, 0x21 };
        Assert.Equal(1, cmap.Spaces.Size(data, 0));
        Assert.Equal(2, cmap.Spaces.Size(data, 1));
        Assert.Equal("A", cmap.TextOf(2, 0x8141));
        Assert.Equal("B", cmap.TextOf(2, 0x8142));
        Assert.Null(cmap.TextOf(2, 0x8143)); // the array is shorter than the range
        Assert.Equal("a", cmap.TextOf(1, 0x20));
        Assert.Equal("c", cmap.TextOf(1, 0x22));
        Assert.Null(cmap.TextOf(2, 1));
        Assert.Null(cmap.TextOf(2, 2));
        Assert.Equal(634, cmap.CidOf(CMap.Key(2, 0x8141)));
    }

    [Fact]
    public void GlyphNames()
    {
        Assert.Equal("Á", PdfLib.GlyphNames.Text("Aacute", false));
        Assert.Equal("a", PdfLib.GlyphNames.Text("a.sc", false));
        Assert.Equal("AB", PdfLib.GlyphNames.Text("uni00410042", false));
        Assert.Equal("\U0001F600", PdfLib.GlyphNames.Text("u1F600", false));
        Assert.Null(PdfLib.GlyphNames.Text("uniD800", false));
        Assert.Null(PdfLib.GlyphNames.Text("nonsense", false));
        Assert.Equal("fi", PdfLib.GlyphNames.Text("f_nonsense_i", false));
        Assert.Equal("ab", PdfLib.GlyphNames.Text("_a__b_", false));
        // Each glyph shown can ask again, so names have limits: 127 characters, and four parts that are not known.
        static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));
        Assert.Equal(Times("A", 31), PdfLib.GlyphNames.Text("uni" + Times("0041", 31), false));
        Assert.Null(PdfLib.GlyphNames.Text("uni" + Times("0041", 32), false));
        Assert.Equal(Times("a", 64), PdfLib.GlyphNames.Text("a" + Times("_a", 63), false));
        Assert.Null(PdfLib.GlyphNames.Text("a" + Times("_a", 63) + ".", false));
        Assert.Equal("a", PdfLib.GlyphNames.Text("a" + Times("_?", 4), false));
        Assert.Null(PdfLib.GlyphNames.Text("a" + Times("_?", 5), false));
        Assert.Equal("a", PdfLib.GlyphNames.Text("a_uniD800_uD800_u41_?", false));
        Assert.Null(PdfLib.GlyphNames.Text("a_uniD800_uD800_u41_?_uni", false));
    }

    private static PdfDictionary Form(PdfDictionary? resources)
    {
        var d = new PdfDictionary().Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"))
            .Set("BBox", PdfArray.Of(0, 0, 1, 1));
        return resources is null ? d : d.Set("Resources", resources);
    }

    private static byte[] OnePage(PdfWriter writer, byte[] content, PdfDictionary resources)
    {
        PdfReference pages = writer.Reserve();
        PdfReference contentRef = writer.Add(new PdfStream(content));
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 100, 100)).Set("Contents", contentRef).Set("Resources", resources));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        return writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
    }

    /// <summary>Forms that each draw the next one fanOut times: fanOut^depth draws in all.</summary>
    private static byte[] FormBomb(int fanOut, int depth)
    {
        var writer = new PdfWriter();
        PdfReference previous = writer.Add(new PdfStream(B("BT ET"), Form(null)));
        for (int i = 0; i < depth; i++)
        {
            string content = string.Concat(Enumerable.Repeat("/X Do ", fanOut));
            previous = writer.Add(new PdfStream(B(content),
                Form(new PdfDictionary().Set("XObject", new PdfDictionary().Set("X", previous)))));
        }
        return OnePage(writer, B("/X Do"), new PdfDictionary().Set("XObject", new PdfDictionary().Set("X", previous)));
    }

    [Fact]
    public void FormsDrawingEachOtherAreCapped()
    {
        TextExtractor.OperationLimit = 10_000;
        Assert.Equal("", new PdfReader(FormBomb(10, 3)).ExtractText(0)); // about 1,100 operators: fine
        var reader = new PdfReader(FormBomb(10, 8)); // 10^8 operators
        var e = Assert.Throws<PdfSyntaxException>(() => reader.ExtractText(0));
        Assert.Contains("operators", e.Message);
    }

    [Fact]
    public void FormThatDrawsItselfIsSkipped()
    {
        var writer = new PdfWriter();
        PdfReference form = writer.Reserve();
        writer.Set(form, new PdfStream(B("/Me Do"), Form(new PdfDictionary().Set("XObject", new PdfDictionary().Set("Me", form)))));
        byte[] data = OnePage(writer, B("/Me Do"), new PdfDictionary().Set("XObject", new PdfDictionary().Set("Me", form)));
        Assert.Equal("", new PdfReader(data).ExtractText(0));
    }

    [Fact]
    public void Type3FontMatrixScalesWidths()
    {
        var writer = new PdfWriter();
        PdfReference font = writer.Add(new PdfDictionary().Set("Type", new PdfName("Font"))
            .Set("Subtype", new PdfName("Type3")).Set("FontMatrix", PdfArray.Of(0.01, 0, 0, 0.01, 0, 0))
            .Set("FirstChar", 65).Set("Widths", PdfArray.Of(100, 100)).Set("CharProcs", new PdfDictionary())
            .Set("FontBBox", PdfArray.Of(0, 0, 100, 100))
            .Set("Encoding", new PdfDictionary().Set("Type", new PdfName("Encoding"))
                .Set("Differences", PdfArray.Of(65, new PdfName("A"), new PdfName("B")))));
        byte[] data = OnePage(writer, B("BT /T3 10 Tf 0 0 Td (AB) Tj ET"),
            new PdfDictionary().Set("Font", new PdfDictionary().Set("T3", font)));
        TextChunk chunk = new PdfReader(data).ExtractChunks(0)[0];
        Assert.Equal("AB", chunk.Text);
        Assert.Equal(20.0, chunk.EndX, 9); // two glyphs, each 100 * 0.01 * 10 points wide
    }

    [Fact]
    public void HowLargeTypeAndItsSpacesAre()
    {
        // The matrix of a Type 3 font may be any, so the widths of its glyphs say how large they look. In the third
        // font code 32 is another glyph, so its width is not that of a space.
        const string content = "BT /F0 .125 Tf (AB) Tj 0 -20 Td /F1 10 Tf (!) Tj 0 -20 Td /F2 10 Tf ( ) Tj 0 -20 Td"
            + " /F3 160 Tf (A) Tj ET";
        PdfReader reader = new SharedObjectsTests.Pdf
        {
            Page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R/F2 22 0 R/F3 23 0 R>>>>",
        }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(20, "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[32 64 0 (x) 48]>>")
            .Put(21, "<</Type/Font/Subtype/Type3/FontMatrix[.0078125 0 0 .0078125 0 0]/FirstChar 32/Widths[48 96]>>")
            .Put(22, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[875]/Encoding<</Differences[32/Lslash]>>>>")
            .Put(23, "<</Type/Font/Subtype/Type3/FontMatrix[-.0009765625 0 0 1 0 0]/FirstChar 65/Widths[64]>>").Open();
        Assert.Equal(
            new[]
            {
                new TextChunk("AB", 0, 0, 12, 0, 12, 3), new TextChunk("!", 0, -20, 7.5, -20, 10, 3.75),
                new TextChunk("\u0141", 0, -40, 8.75, -40, 10, 2.5), new TextChunk("A", 0, -60, -10, -60, 20, 5),
            },
            reader.ExtractChunks(0));
    }

    [Fact]
    public void GlyphsThatNothingSaysWhatTheyAre()
    {
        // Between pieces of text they leave a gap. A string without any other glyphs is one piece without text.
        const string content = "BT /F0 10 Tf (\\001AB\\001\\001C\\001) Tj 0 -20 Td (\\001\\001) Tj 0 -20 Td (A\\002B) Tj"
            + " 0 -20 Td (\\002A\\001) Tj ET";
        PdfReader reader = new SharedObjectsTests.Pdf { Page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>" }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(20, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 1/Widths[250 100]"
                + "/FontDescriptor<</MissingWidth 500>>>>").Open();
        Assert.Equal(
            new[]
            {
                new TextChunk("AB", 2.5, 0, 12.5, 0, 10, 5), new TextChunk("C", 17.5, 0, 22.5, 0, 10, 5),
                new TextChunk("", 0, -20, 5, -20, 10, 5), new TextChunk("AB", 0, -40, 11, -40, 10, 5),
                new TextChunk("A", 0, -60, 6, -60, 10, 5),
            },
            reader.ExtractChunks(0));
    }

    private static PdfReader PageWith(PdfWriter writer, PdfObject contents, PdfDictionary resources)
    {
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 1, 1)).Set("Contents", contents).Set("Resources", resources));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        return new PdfReader(writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages))));
    }

    [Fact]
    public void ContentBytesAreCapped()
    {
        // A form of nothing but white space has no operators to count; drawing it again and again,
        // or listing one content stream many times, must still end.
        TextExtractor.ContentByteLimit = 100_000;
        try
        {
            foreach (int draws in new[] { 5, 50 })
            {
                var writer = new PdfWriter();
                PdfReference form = writer.Add(new PdfStream(B(new string(' ', 10_000)), Form(null)));
                var reader = PageWith(writer, writer.Add(new PdfStream(B(string.Concat(Enumerable.Repeat("/X Do ", draws))))),
                    new PdfDictionary().Set("XObject", new PdfDictionary().Set("X", form)));
                if (draws == 5)
                {
                    Assert.Equal("", reader.ExtractText(0));
                }
                else
                {
                    Assert.Contains("bytes", Assert.Throws<PdfSyntaxException>(() => reader.ExtractText(0)).Message);
                }
            }
            foreach (int copies in new[] { 5, 50 })
            {
                var writer = new PdfWriter();
                PdfReference spaces = writer.Add(new PdfStream(B(new string(' ', 10_000))));
                var reader = PageWith(writer, new PdfArray(Enumerable.Repeat<object?>(spaces, copies)), new PdfDictionary());
                if (copies == 5)
                {
                    Assert.Equal("", reader.ExtractText(0));
                }
                else
                {
                    Assert.Contains("bytes", Assert.Throws<PdfSyntaxException>(() => reader.ExtractText(0)).Message);
                }
            }
        }
        finally
        {
            TextExtractor.ContentByteLimit = TextExtractor.MaxContentBytes;
        }
    }

    [Fact]
    public void FontsShareACMap()
    {
        const string cmap = "begincmap 1 begincodespacerange <00> <FF> endcodespacerange "
            + "1 beginbfchar <41> <0042> endbfchar endcmap";
        var writer = new PdfWriter();
        PdfReference toUnicode = writer.Add(new PdfStream(B(cmap)));
        var fonts = new PdfDictionary();
        var content = new System.Text.StringBuilder();
        for (int i = 0; i < 20; i++)
        {
            fonts.Set("F" + i, new PdfDictionary().Set("Type", new PdfName("Font")).Set("Subtype", new PdfName("Type1"))
                .Set("BaseFont", new PdfName("Helvetica")).Set("ToUnicode", toUnicode));
            content.Append($"BT /F{i} 1 Tf {10 * i} 0 Td (A) Tj ET ");
        }
        var reader = PageWith(writer, writer.Add(new PdfStream(B(content.ToString()))), new PdfDictionary().Set("Font", fonts));
        Assert.Equal(new string('B', 20), reader.ExtractText(0).Replace(" ", ""));
    }
}
