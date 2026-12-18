using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class NavigationTests
{
    private const string SampleSha256 = "2e1dae760ed35963cf34bfcbf914d19cf0110636629479b7673b3dd42df93b9e";

    private static byte[] U(string text) => Encoding.UTF8.GetBytes(text);

    /// <summary>Built the same way in the Python and Java suites.</summary>
    private static Document Sample()
    {
        var doc = new Document();
        for (int i = 0; i < 8; i++)
        {
            doc.AddPage(200, 200).DrawText($"Page {i + 1}", 20, 100);
        }
        doc.Pages[0].Rotation = 90;
        Page page = doc.Pages[1];
        page.SetBox(PageBox.Crop, 10, 10, 180, 180);
        page.SetBox(PageBox.Bleed, 5, 5, 190, 190);
        page.SetBox(PageBox.Trim, 20, 20, 160, 160);
        page.SetBox(PageBox.Art, 30, 30, 140, 140.5);
        doc.AddPageLabel(0, PageLabelStyle.LowerRoman);
        doc.AddPageLabel(3, PageLabelStyle.Decimal, "A-");
        doc.AddPageLabel(5, null, "Cover");
        doc.AddPageLabel(6, PageLabelStyle.UpperLetters, start: 26);
        doc.PageLayout = "TwoColumnLeft";
        doc.PageMode = "UseAttachments";
        doc.ViewerPreferences = new ViewerPreferences
        {
            HideToolbar = true, DisplayDocTitle = true, Direction = "R2L", PrintScaling = "None",
            Duplex = "DuplexFlipLongEdge",
        };
        doc.AttachFile("totals.csv", U("item,total\nA,1\n"), "text/csv", "Totals", "Data",
            new DateTimeOffset(2026, 12, 17, 9, 30, 0, TimeSpan.Zero));
        doc.AttachFile("Árvíztűrő.txt", U("notes"));
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());

    [Fact]
    public void ReadBack()
    {
        var reader = new PdfReader(Sample().ToBytes());
        Assert.Equal(new[] { "i", "ii", "iii", "A-1", "A-2", "Cover", "Z", "AA" }, reader.GetPageLabels());
        List<Attachment> files = reader.GetAttachments();
        Assert.Equal(2, files.Count);
        Assert.Equal(("totals.csv", "text/csv", "Totals", "Data"),
            (files[0].Name, files[0].MimeType, files[0].Description, files[0].Relationship));
        Assert.Equal(U("item,total\nA,1\n"), files[0].Data);
        Assert.Equal(("Árvíztűrő.txt", "application/octet-stream", (string?)null),
            (files[1].Name, files[1].MimeType, files[1].Description));
        Assert.Equal(new PdfName("TwoColumnLeft"), reader.Catalog.Get("PageLayout"));
        Assert.Equal(PdfArray.Of(30, 30, 170, 170.5), reader.Pages[1].Get("ArtBox"));
        Assert.Equal(new PdfInteger(90), reader.Pages[0].Get("Rotate"));
    }

    [Fact]
    public void PdfPigAgrees()
    {
        using var doc = PdfDocument.Open(Sample().ToBytes());
        Assert.True(doc.Advanced.TryGetEmbeddedFiles(out var files));
        Assert.Equal(new[] { "totals.csv", "Árvíztűrő.txt" }, files.Select(f => f.Name));
        Assert.Equal(U("item,total\nA,1\n"), files[0].Bytes.ToArray());
        Assert.Equal(90, doc.GetPage(1).Rotation.Value);
    }

    [Theory]
    [InlineData(PageLabelStyle.LowerRoman, 4, "iv")]
    [InlineData(PageLabelStyle.LowerRoman, 1994, "mcmxciv")]
    [InlineData(PageLabelStyle.UpperRoman, 9, "IX")]
    [InlineData(PageLabelStyle.LowerRoman, 5000, "5000")]
    [InlineData(PageLabelStyle.LowerLetters, 1, "a")]
    [InlineData(PageLabelStyle.LowerLetters, 26, "z")]
    [InlineData(PageLabelStyle.LowerLetters, 27, "aa")]
    [InlineData(PageLabelStyle.UpperLetters, 53, "AAA")]
    [InlineData(PageLabelStyle.LowerLetters, 2601, "2601")]
    [InlineData(PageLabelStyle.Decimal, 7, "7")]
    [InlineData(null, 3, "")]
    public void LabelFormats(PageLabelStyle? style, int number, string label) =>
        Assert.Equal(label, Navigation.FormatLabel(style, "", number));

    [Fact]
    public void NoLabelsMeansPageNumbers()
    {
        var doc = new Document();
        doc.AddPage();
        doc.AddPage();
        Assert.Equal(new[] { "1", "2" }, new PdfReader(doc.ToBytes()).GetPageLabels());
        doc.AddPageLabel(1, PageLabelStyle.LowerRoman, start: 3);
        Assert.Equal(new[] { "1", "iii" }, new PdfReader(doc.ToBytes()).GetPageLabels());
    }

    [Fact]
    public void BadValues()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        Assert.Throws<ArgumentException>(() => page.Rotation = 45);
        Assert.Throws<ArgumentException>(() => page.SetBox(PageBox.Crop, 0, 0, 0, 10));
        Assert.Throws<ArgumentException>(() => page.SetBox(PageBox.Trim, 0, 0, double.NaN, 10));
        page.SetBox(PageBox.Crop, 0, 0, 10, 10);
        page.RemoveBox(PageBox.Crop);
        Assert.Null(page.GetBox(PageBox.Crop));
        Assert.Throws<ArgumentOutOfRangeException>(() => doc.AddPageLabel(0, start: 0));
        Assert.Throws<ArgumentOutOfRangeException>(() => doc.AddPageLabel(-1));
        Assert.Throws<ArgumentException>(() => new ViewerPreferences { Direction = "up" });
        Assert.Throws<ArgumentException>(() => doc.PageLayout = "Spread");
        doc.AttachFile("a", Array.Empty<byte>());
        Assert.Throws<ArgumentException>(() => doc.AttachFile("a", new byte[1]));
        Assert.Throws<ArgumentException>(() => doc.AttachFile("b", Array.Empty<byte>(), "text"));
        Assert.Throws<ArgumentException>(() => doc.AttachFile("b", Array.Empty<byte>(), relationship: "Friend"));
        doc.AddPageLabel(3);
        Assert.Throws<InvalidOperationException>(() => doc.ToBytes()); // the label starts past the last page
    }

    [Fact]
    public void PdfaAttachments()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var when = new DateTimeOffset(2026, 1, 1, 12, 0, 0, TimeSpan.FromHours(1));
        Document Make(string level, DateTimeOffset? modified)
        {
            var doc = new Document { PdfA = level };
            doc.AddPage().DrawText("Hello", 10, 10, font, 12);
            doc.AttachFile("data.xml", U("<a/>"), "text/xml", modified: modified);
            return doc;
        }
        Assert.Throws<InvalidOperationException>(() => Make("2B", when).ToBytes());
        Assert.Throws<InvalidOperationException>(() => Make("3B", null).ToBytes());
        var reader = new PdfReader(Make("3B", when).ToBytes());
        var af = (PdfArray)reader.Resolve(reader.Catalog.Get("AF"))!;
        var spec = (PdfDictionary)reader.Resolve(af[0])!;
        Assert.Equal(new PdfName("Unspecified"), spec.Get("AFRelationship"));
        var stream = (PdfStream)reader.Resolve(((PdfDictionary)reader.Resolve(spec.Get("EF"))!).Get("F"))!;
        var parameters = (PdfDictionary)reader.Resolve(stream.Dictionary.Get("Params"))!;
        Assert.Equal(Str("D:20260101120000+01'00'"), parameters.Get("ModDate"));
    }

    private static PdfReader WithCatalog(Func<PdfWriter, PdfDictionary> entries)
    {
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 10, 10)));
        PdfReference second = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 10, 10)));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page, second))
            .Set("Count", 2));
        PdfDictionary catalog = entries(writer).Set("Type", new PdfName("Catalog")).Set("Pages", pages);
        return new PdfReader(writer.ToBytes(writer.Add(catalog)));
    }

    [Fact]
    public void HostileTrees()
    {
        PdfReader labels = WithCatalog(writer =>
        {
            // A loop in the number tree, keys out of range and out of order, and a huge first number.
            PdfReference node = writer.Reserve();
            writer.Set(node, new PdfDictionary().Set("Kids", PdfArray.Of(node, node)).Set("Nums", PdfArray.Of(
                1, new PdfDictionary().Set("S", new PdfName("a")).Set("St", 2_000_000_000),
                -1, new PdfDictionary().Set("S", new PdfName("R")),
                99, new PdfDictionary().Set("S", new PdfName("R")),
                0, new PdfDictionary().Set("P", Str("x")))));
            return new PdfDictionary().Set("PageLabels", node);
        });
        Assert.Equal(new[] { "x", "2000000000" }, labels.GetPageLabels());
        PdfReader files = WithCatalog(writer =>
        {
            PdfReference node = writer.Reserve();
            PdfReference good = writer.Add(new PdfStream(B("data"), new PdfDictionary().Set("Type", new PdfName("EmbeddedFile"))));
            writer.Set(node, new PdfDictionary().Set("Kids", PdfArray.Of(node)).Set("Names", PdfArray.Of(
                Str("a"), new PdfDictionary().Set("EF", new PdfDictionary().Set("F", good)).Set("F", Str("a.bin")),
                Str("b"), new PdfDictionary().Set("EF", new PdfDictionary().Set("F", new PdfReference(999))),
                Str("c"), 5,
                Str("d"))));
            return new PdfDictionary().Set("Names", new PdfDictionary().Set("EmbeddedFiles", node));
        });
        List<Attachment> found = files.GetAttachments();
        Assert.Single(found);
        Assert.Equal(("a.bin", (string?)null), (found[0].Name, found[0].MimeType));
        Assert.Equal(B("data"), found[0].Data);
    }

    [Fact]
    public void EditorSetsBoxesAndRotation()
    {
        var doc = new Document();
        doc.AddPage(200, 200);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        EditPage page = editor.Page(0);
        page.SetBox(PageBox.Crop, 10, 20, 100, 50);
        page.Rotation = 270;
        foreach (bool incremental in new[] { false, true })
        {
            var reader = new PdfReader(editor.ToBytes(incremental));
            Assert.Equal(PdfArray.Of(10, 20, 110, 70), reader.Pages[0].Get("CropBox"));
            Assert.Equal(new PdfInteger(270), reader.Pages[0].Get("Rotate"));
        }
    }

    [Fact]
    public void SharedValuesAreNotMultiplied()
    {
        // One long prefix for every page, and one large stream shared by many file specifications:
        // neither may cost memory once per page or per name.
        PdfReader labels = WithCatalog(writer => new PdfDictionary().Set("PageLabels", new PdfDictionary().Set("Nums",
            PdfArray.Of(0, new PdfDictionary().Set("S", new PdfName("D")).Set("P", new PdfString(B(new string('p', 100_000))))))));
        Assert.Equal(new[] { new string('p', 256) + "1", new string('p', 256) + "2" }, labels.GetPageLabels());
        PdfReader files = WithCatalog(writer =>
        {
            PdfReference data = writer.Add(new PdfStream(B(new string('x', 1000)),
                new PdfDictionary().Set("Type", new PdfName("EmbeddedFile"))));
            PdfReference name = writer.Add(new PdfString(B("shared name")));
            PdfReference spec = writer.Add(new PdfDictionary().Set("Type", new PdfName("Filespec")).Set("F", name)
                .Set("EF", new PdfDictionary().Set("F", data)));
            var names = new List<object?>();
            for (int i = 0; i < 50; i++)
            {
                names.Add(new PdfString(B($"f{i:D2}")));
                names.Add(spec);
            }
            return new PdfDictionary().Set("Names", new PdfDictionary().Set("EmbeddedFiles",
                new PdfDictionary().Set("Names", new PdfArray(names))));
        });
        var found = files.GetAttachments();
        Assert.Equal(50, found.Count);
        Assert.Equal(B(new string('x', 1000)), found[0].Data);
        Assert.All(found, a => Assert.Same(found[0].Data, a.Data));
        Assert.All(found, a => Assert.Same(found[0].Name, a.Name));
    }

    [Fact]
    public void LongPrefixIsCutByCodePoints()
    {
        // 255 letters, then a character outside the BMP: the cut keeps it whole.
        string text = new string('p', 255) + "\U0001F600" + new string('q', 10);
        PdfReader labels = WithCatalog(writer => new PdfDictionary().Set("PageLabels", new PdfDictionary().Set("Nums",
            PdfArray.Of(0, new PdfDictionary().Set("P", PdfString.Text(text))))));
        Assert.Equal(new string('p', 255) + "\U0001F600", labels.GetPageLabels()[0]);
    }
}
