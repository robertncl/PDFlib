using System.Security.Cryptography;
using System.Text.RegularExpressions;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class EditorTests
{
    private static byte[] Read(string name) => File.ReadAllBytes(TestData(name));

    /// <summary>Built the same way in the Python and Java suites; see the hashes below.</summary>
    private static Editor Edited(string name)
    {
        var editor = new Editor(new PdfReader(Read(name)));
        EditPage page = editor.Page(0);
        page.DrawText("DRAFT", 150, 400, font: "Helvetica-Bold", size: 60, color: new Color(1, 0, 0));
        page.Under.DrawRect(36, 36, 100, 50, fill: new Color(0.9, 0.9, 0.9), noStroke: true);
        page.Rotate(90);
        page.AddLink(36, 36, 100, 50, "https://example.com/edited");
        if (editor.PageCount > 1)
        {
            page.AddPageLink(150, 400, 200, 60, editor.Page(1), top: 700);
        }
        editor.Info.Title = "Edited";
        return editor;
    }

    // The same edits must produce these exact bytes in every language.
    [Theory]
    [InlineData("classic.pdf", false, "cc119bc06008a922a5001551fa5c9f10784b49904be05d54d7d60c6cebade683")]
    [InlineData("classic.pdf", true, "9835a8416b228bf60964cc01879970968b5ca6f5346e8e13ab981199dea97a5c")]
    [InlineData("xref-stream.pdf", true, "154c0352883b1fa1d137cac232bc5e5fe343415b88dc328cbe3aabad3e5fd238")]
    public void EditsAreIdenticalAcrossLanguages(string name, bool incremental, string sha256)
    {
        byte[] data = Edited(name).ToBytes(incremental);
        Assert.Equal(sha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        if (name != "classic.pdf") // classic.pdf shows text in a font it never declares, which PdfPig refuses
        {
            AssertPdfPigReads(data);
        }
    }

    /// <summary>PdfPig, written separately, reads the edited file.</summary>
    private static void AssertPdfPigReads(byte[] data)
    {
        using var pdf = PdfDocument.Open(data);
        Assert.Equal(90, pdf.GetPage(1).Rotation.Value);
        Assert.Contains("DRAFT", Regex.Replace(pdf.GetPage(1).Text, @"\s", ""));
        Assert.Equal("Edited", pdf.Information.Title);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void AgreesWithPdfPig(bool incremental)
    {
        var doc = new Document();
        doc.AddPage().DrawText("Original text", 72, 700);
        doc.AddPage().DrawText("Second page", 72, 700);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        EditPage page = editor.Page(0);
        page.DrawText("DRAFT", 150, 400, font: "Helvetica-Bold", size: 60);
        page.Rotate(90);
        editor.Info.Title = "Edited";
        byte[] data = editor.ToBytes(incremental);
        AssertPdfPigReads(data);
        using var pdf = PdfDocument.Open(data);
        Assert.Contains("Originaltext", Regex.Replace(pdf.GetPage(1).Text, @"\s", ""));
        Assert.Equal("Second page", pdf.GetPage(2).Text);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void Edits(bool incremental)
    {
        byte[] original = Read("classic.pdf");
        var before = new PdfReader(original);
        byte[] data = Edited("classic.pdf").ToBytes(incremental);
        if (incremental)
        {
            Assert.Equal(original, data[..original.Length]); // earlier versions (and signatures) stay intact
        }
        var reader = new PdfReader(data);
        Assert.False(reader.IsRepaired);
        Assert.Equal(2, reader.Pages.Count);
        PdfDictionary page = reader.Pages[0];
        Assert.Equal(new PdfInteger(90), page.Get("Rotate"));
        Assert.Equal("Edited", ((PdfString)reader.Info!.Get("Title")!).ToText());
        // The old text is still there, and the new text is on top.
        Assert.StartsWith(before.ExtractText(0), reader.ExtractText(0));
        TextChunk chunk = reader.ExtractChunks(0).First(c => c.Text == "DRAFT");
        Assert.Equal((150.0, 400.0, 60.0), (chunk.X, chunk.Y, chunk.Size));
        var annots = (PdfArray)page.Get("Annots")!;
        var uri = (PdfDictionary)reader.Resolve(annots[0]);
        Assert.Equal(new PdfString(B("https://example.com/edited")), ((PdfDictionary)uri.Get("A")!).Get("URI"));
        var link = (PdfDictionary)reader.Resolve(annots[1]);
        Assert.Equal(reader.PageReferences[1], ((PdfArray)link.Get("Dest")!)[0]);
        // The second page is as it was.
        Assert.Equal(before.Pages[1].Keys, reader.Pages[1].Keys);
        Assert.Equal(before.ExtractText(1), reader.ExtractText(1));
    }

    [Fact]
    public void IncrementalXrefStream()
    {
        byte[] original = Read("xref-stream.pdf");
        byte[] data = Edited("xref-stream.pdf").ToBytes(incremental: true);
        Assert.Equal(original, data[..original.Length]);
        var reader = new PdfReader(data);
        Assert.False(reader.IsRepaired);
        Assert.True(reader.XrefIsStream);
        Assert.Equal(new PdfInteger(90), reader.Pages[0].Get("Rotate"));
        Assert.Contains("DRAFT", reader.ExtractText(0));
    }

    [Fact]
    public void WholeDropsUnusedObjects()
    {
        var before = new PdfReader(Read("incremental.pdf"));
        byte[] data = new Editor(before).ToBytes();
        Assert.True(data.Length < Read("incremental.pdf").Length);
        Assert.Equal(before.ExtractText(0), new PdfReader(data).ExtractText(0));
    }

    [Fact]
    public void InheritedAndSharedResources()
    {
        // text.pdf: page 2 has no Resources of its own; its fonts come from the page tree.
        var before = new PdfReader(Read("text.pdf"));
        var editor = new Editor(before);
        editor.Page(1).DrawText("Stamped", 72, 100);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal("Second page\nStamped", reader.ExtractText(1));
        Assert.Equal(before.ExtractText(0), reader.ExtractText(0));
        Assert.False(before.Pages[1].ContainsKey("Resources"));
        Assert.True(reader.Pages[1].ContainsKey("Resources"));
        // The page tree keeps its resources (the file is numbered anew, so compare what they hold).
        PdfDictionary fonts = Fonts(reader);
        PdfDictionary fontsBefore = Fonts(before);
        Assert.Equal(fontsBefore.Select(e => e.Key), fonts.Select(e => e.Key));
        foreach (var (name, value) in fonts)
        {
            Assert.Equal(before.Resolve(fontsBefore.Get(name)), reader.Resolve(value));
        }
    }

    private static PdfDictionary Fonts(PdfReader reader)
    {
        var pages = (PdfDictionary)reader.Resolve(reader.Catalog.Get("Pages"));
        return (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(pages.Get("Resources"))).Get("Font"));
    }

    [Fact]
    public void WholeFileIsNumberedAnew()
    {
        // A hostile Size (or sparse numbers) must not inflate the cross-reference table.
        var doc = new Document();
        doc.AddPage();
        byte[] data = Replace(doc.ToBytes(), "/Size 5", "/Size 2000000000");
        var editor = new Editor(new PdfReader(data));
        editor.Page(0).DrawText("Hi", 10, 10);
        byte[] output = editor.ToBytes();
        Assert.True(output.Length < 4000);
        var reader = new PdfReader(output);
        Assert.False(reader.IsRepaired);
        Assert.Equal(reader.ObjectNumbers.Count, reader.ObjectNumbers[^1]);
        Assert.Equal("Hi", reader.ExtractText(0));
        // An update must stay above Size, and there is no room above this one.
        var full = new Editor(new PdfReader(Replace(doc.ToBytes(), "/Size 5", "/Size 2147483647")));
        full.Page(0).DrawText("Hi", 10, 10);
        Assert.Throws<PdfSyntaxException>(() => full.ToBytes(incremental: true));
        Assert.Equal("Hi", new PdfReader(full.ToBytes()).ExtractText(0));
    }

    [Fact]
    public void ReferenceToAMissingObjectStaysNull()
    {
        // The page's resources refer to object 6, which does not exist: a null (7.3.10) that new
        // objects must not take the place of, and whose number saving whole must not trip over.
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        PdfReference contents = writer.Add(new PdfStream(Array.Empty<byte>()));
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 200, 200)).Set("Contents", contents)
            .Set("Resources", new PdfDictionary().Set("Extra", new PdfReference(6))));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        byte[] data = writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
        foreach (bool incremental in new[] { false, true })
        {
            var editor = new Editor(new PdfReader(data));
            editor.Page(0).DrawText("Hi", 10, 10);
            var reader = new PdfReader(editor.ToBytes(incremental));
            var resources = (PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"));
            Assert.IsType<PdfNull>(reader.Resolve(resources.Get("Extra")));
        }
    }

    private static byte[] Replace(byte[] data, string from, string to)
    {
        string text = System.Text.Encoding.Latin1.GetString(data);
        int at = text.IndexOf(from, StringComparison.Ordinal);
        Assert.True(at >= 0);
        return System.Text.Encoding.Latin1.GetBytes(text[..at] + to + text[(at + from.Length)..]);
    }

    [Fact]
    public void NamesDoNotClashAndStateDoesNotLeak()
    {
        var writer = new PdfWriter();
        PdfReference form = writer.Add(new PdfStream(Array.Empty<byte>(), new PdfDictionary().Set("Type", new PdfName("XObject"))
            .Set("Subtype", new PdfName("Form")).Set("BBox", PdfArray.Of(0, 0, 1, 1))));
        PdfReference pages = writer.Reserve();
        // The page's content moves the origin and never restores it; it already uses /Over1.
        PdfReference contents = writer.Add(new PdfStream(B("1 0 0 1 50 50 cm 0 1 0 rg /Over1 Do")));
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 200, 200)).Set("Contents", contents)
            .Set("Resources", new PdfDictionary().Set("XObject", new PdfDictionary().Set("Over1", form))));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        byte[] data = writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
        var editor = new Editor(new PdfReader(data));
        editor.Page(0).DrawText("Mark", 10, 20);
        var reader = new PdfReader(editor.ToBytes());
        var xobjects = (PdfDictionary)((PdfDictionary)reader.Pages[0].Get("Resources")!).Get("XObject")!;
        Assert.Equal(new[] { "Over1", "Over2" }, xobjects.Keys);
        TextChunk chunk = reader.ExtractChunks(0)[0];
        Assert.Equal(("Mark", 10.0, 20.0), (chunk.Text, chunk.X, chunk.Y));
    }

    [Fact]
    public void Rotation()
    {
        var editor = new Editor(new PdfReader(Read("classic.pdf")));
        EditPage page = editor.Page(0);
        Assert.Equal(0, page.Rotation);
        page.Rotate(-90);
        Assert.Equal(270, page.Rotation);
        page.Rotate(180);
        Assert.Equal(90, page.Rotation);
        Assert.Throws<ArgumentException>(() => page.Rotate(45));
        Assert.Equal(new PdfInteger(90), new PdfReader(editor.ToBytes()).Pages[0].Get("Rotate"));
    }

    [Fact]
    public void Checks()
    {
        var editor = new Editor(new PdfReader(Read("classic.pdf")));
        var other = new Editor(new PdfReader(Read("classic.pdf")));
        Assert.Throws<ArgumentOutOfRangeException>(() => editor.Page(2));
        Assert.Throws<ArgumentException>(() => editor.Page(0).AddPageLink(0, 0, 10, 10, other.Page(1)));
    }

    [Fact]
    public void DamagedFileIsSavedWhole()
    {
        var editor = new Editor(new PdfReader(Read("broken-xref.pdf")));
        editor.Page(0).Rotate(90);
        var e = Assert.Throws<PdfSyntaxException>(() => editor.ToBytes(incremental: true));
        Assert.Contains("save it whole", e.Message);
        var reader = new PdfReader(editor.ToBytes());
        Assert.False(reader.IsRepaired);
        Assert.Equal(new PdfInteger(90), reader.Pages[0].Get("Rotate"));
    }

    [Fact]
    public void NoChanges()
    {
        byte[] original = Read("classic.pdf");
        byte[] data = new Editor(new PdfReader(original)).ToBytes(incremental: true);
        Assert.Equal(original, data[..original.Length]);
        Assert.Equal(new PdfReader(original).ExtractText(0), new PdfReader(data).ExtractText(0));
    }

    [Fact]
    public void LargeDocumentIsQuick()
    {
        var doc = new Document();
        for (int i = 0; i < 2000; i++)
        {
            doc.AddPage().DrawText($"Page {i + 1}", 72, 700);
        }
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Page(1999).DrawText("Last", 72, 600);
        var watch = System.Diagnostics.Stopwatch.StartNew();
        byte[] whole = editor.ToBytes();
        byte[] update = editor.ToBytes(incremental: true);
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(5));
        foreach (byte[] data in new[] { whole, update })
        {
            Assert.Equal("Page 2000\nLast", new PdfReader(data).ExtractText(1999));
        }
    }
}
