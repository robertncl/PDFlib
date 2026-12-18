using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class LayersTests
{
    // The sample built the same way in the Python and Java suites.
    private const string SampleSha256 = "04b6d2f548008931dd8ceaac9d970f27fb925d29efe334951f048027e743ae70";

    internal static Document Sample()
    {
        var doc = new Document();
        Layer notes = doc.AddLayer("Notes");
        Layer draft = doc.AddLayer("Draft", visible: false, printable: true);
        Layer grid = doc.AddLayer("Grid", locked: true, parent: notes);
        Layer english = doc.AddLayer("English");
        Layer french = doc.AddLayer("Français", visible: false);
        doc.AddLayerRadioGroup(new[] { english, french });
        Layer screen = doc.AddLayer("Screen only", printable: false);
        Page page = doc.AddPage(300, 300);
        page.DrawText("Always", 20, 270);
        using (page.Layer(notes))
        {
            page.DrawText("A note", 20, 240);
            using (page.Layer(grid))
            {
                page.DrawLine(0, 150, 300, 150);
            }
        }
        using (page.Layer(draft))
        using (page.Opacity(0.4))
        using (page.Rotated(30, 150, 150))
        {
            page.DrawText("DRAFT", 100, 150, size: 40);
        }
        using (page.Layer(english))
        {
            page.DrawText("Hello", 20, 60);
        }
        using (page.Layer(french))
        {
            page.DrawText("Bonjour", 20, 60);
        }
        Page second = doc.AddPage(300, 300);
        using (second.Layer(screen))
        {
            second.DrawText("Not printed", 20, 270);
        }
        using (second.Layer(notes))
        {
            second.DrawText("Another note", 20, 240);
        }
        return doc;
    }

    private static readonly LayerInfo[] Expected =
    {
        new("Notes", true),
        new("Draft", false, Printable: true),
        new("Grid", true, Locked: true, Parent: 0),
        new("English", true),
        new("Français", false),
        new("Screen only", true, Printable: false),
    };

    private static string Content(PdfReader reader, int page) =>
        Encoding.Latin1.GetString(reader.DecodeStream((PdfStream)reader.Resolve(reader.Pages[page].Get("Contents"))));

    private static int Count(string text, string word) => text.Split(word).Length - 1;

    [Fact]
    public void SampleIsIdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());

    [Fact]
    public void ReadBack()
    {
        var reader = new PdfReader(Sample().ToBytes());
        Assert.Equal(Expected, reader.GetLayers());
        string content = Content(reader, 0);
        Assert.Contains("/OC /OC1 BDC", content);
        Assert.Contains("/OC /OC2 BDC", content);
        Assert.Equal(5, Count(content, "BDC"));
        Assert.Equal(5, Count(content, "EMC"));
        var resources = (PdfDictionary)reader.Resolve(reader.Pages[1].Get("Resources"));
        var properties = (PdfDictionary)reader.Resolve(resources.Get("Properties"));
        Assert.Equal(new[] { "OC1", "OC2" }, properties.Keys);
        var config = (PdfDictionary)((PdfDictionary)reader.Resolve(reader.Catalog.Get("OCProperties"))).Get("D")!;
        Assert.Equal(PdfString.Text("Layers"), config.Get("Name"));
        Assert.Single((PdfArray)config.Get("RBGroups")!);
        Assert.Single((PdfArray)config.Get("AS")!);
        string text = reader.ExtractText(0);
        Assert.Contains("Bonjour", text);
        Assert.Contains("DRAFT", text);
    }

    [Fact]
    public void PdfPigReadsTheGroups()
    {
        using var pdf = PdfDocument.Open(Sample().ToBytes());
        // PdfPig reports the outermost optional content of a page, in order (not Grid, inside Notes).
        var groups = pdf.GetPage(1).ExperimentalAccess.GetOptionalContents();
        Assert.Equal(new[] { "Notes", "Draft", "English", "Français" }, groups.Keys);
    }

    [Fact]
    public void Checks()
    {
        var doc = new Document();
        Layer other = new Document().AddLayer("Elsewhere");
        Page page = doc.AddPage();
        Assert.Throws<ArgumentException>(() => page.Layer(other));
        Assert.Throws<ArgumentException>(() => page.Layer(null!));
        Assert.Throws<ArgumentException>(() => doc.AddLayer(""));
        Assert.Throws<ArgumentException>(() => doc.AddLayer("Child", parent: other));
        Layer a = doc.AddLayer("A");
        Layer b = doc.AddLayer("B");
        Assert.Contains("at most one", Assert.Throws<ArgumentException>(() => doc.AddLayerRadioGroup(new[] { a, b })).Message);
        Assert.Contains("at least two", Assert.Throws<ArgumentException>(() => doc.AddLayerRadioGroup(new[] { a })).Message);
        Assert.Contains("twice", Assert.Throws<ArgumentException>(() => doc.AddLayerRadioGroup(new[] { a, a })).Message);
        Assert.Contains("this document", Assert.Throws<ArgumentException>(() => doc.AddLayerRadioGroup(new[] { a, other })).Message);
        GraphicsScope outer = page.Layer(a);
        GraphicsScope inner = page.Opacity(0.5);
        Assert.Throws<InvalidOperationException>(() => outer.Dispose());
        inner.Dispose();
        Assert.Contains("still open on a page", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
        outer.Dispose();
        outer.Dispose(); // disposing twice does nothing
        doc.ToBytes();
    }

    [Fact]
    public void VersionAndPdfA()
    {
        var old = new Document("1.4");
        old.AddPage().Layer(old.AddLayer("A")).Dispose();
        Assert.Contains("1.5", Assert.Throws<InvalidOperationException>(() => old.ToBytes()).Message);
        var printOnly = new Document { PdfA = "2b" };
        printOnly.AddLayer("Print only", visible: false, printable: true);
        printOnly.AddPage();
        Assert.Contains("PDF/A", Assert.Throws<InvalidOperationException>(() => printOnly.ToBytes()).Message);
        var plain = new Document { PdfA = "2b" };
        plain.AddLayer("Plain", visible: false);
        plain.AddPage();
        var reader = new PdfReader(plain.ToBytes());
        var config = (PdfDictionary)((PdfDictionary)reader.Catalog.Get("OCProperties")!).Get("D")!;
        Assert.Equal(PdfString.Text("Layers"), config.Get("Name"));
        Assert.Null(config.Get("AS"));
    }

    [Fact]
    public void LayersAndTaggedContent()
    {
        var doc = new Document { Tagged = true };
        Layer layer = doc.AddLayer("Notes");
        Page page = doc.AddPage();
        GraphicsScope scope = page.Layer(layer);
        page.DrawText("Tagged", 72, 700); // its own marked content, inside the layer's
        MarkedContent mark = page.Mark("P");
        Assert.Contains("marked content", Assert.Throws<InvalidOperationException>(() => page.Layer(layer)).Message);
        Assert.Contains("marked content", Assert.Throws<InvalidOperationException>(() => scope.Dispose()).Message);
        mark.Dispose();
        scope.Dispose();
        using (page.Mark("P"))
        {
            Assert.Contains("inside marked content", Assert.Throws<InvalidOperationException>(() => page.Layer(layer)).Message);
        }
        string content = Content(new PdfReader(doc.ToBytes()), 0);
        Assert.StartsWith("/OC /OC1 BDC\n/P <</MCID 0>> BDC", content);
        Assert.Equal(Count(content, "BDC"), Count(content, "EMC"));
    }

    private static byte[] Existing(Func<PdfWriter, PdfObject>? ocProperties = null)
    {
        var writer = new PdfWriter("1.4");
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 100, 100)));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        var catalog = new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages);
        if (ocProperties is not null)
        {
            catalog.Set("OCProperties", ocProperties(writer));
        }
        return writer.ToBytes(writer.Add(catalog));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void EditorAddsLayers(bool incremental)
    {
        var editor = new Editor(new PdfReader(Existing()));
        Layer watermark = editor.AddLayer("Watermark", visible: false, printable: true);
        EditPage page = editor.Page(0);
        using (page.Layer(watermark))
        {
            page.DrawText("Copy", 10, 10);
        }
        using (page.Under.Layer(watermark))
        {
            page.Under.DrawText("Under", 10, 50);
        }
        var reader = new PdfReader(editor.ToBytes(incremental));
        Assert.Equal(new[] { new LayerInfo("Watermark", false, Printable: true) }, reader.GetLayers());
        Assert.Equal("1.5", reader.Version);
        Assert.Equal("Under\nCopy", reader.ExtractText(0));
    }

    [Fact]
    public void EditorKeepsExistingLayers()
    {
        byte[] data = Existing(writer =>
        {
            PdfReference old = writer.Add(new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", Str("Old")));
            PdfReference hidden = writer.Add(PdfArray.Of(old));
            PdfReference config = writer.Add(new PdfDictionary().Set("BaseState", new PdfName("OFF"))
                .Set("ON", PdfArray.Of(old)).Set("OFF", hidden).Set("Order", PdfArray.Of(old)));
            return writer.Add(new PdfDictionary().Set("OCGs", PdfArray.Of(old)).Set("D", config));
        });
        Assert.Equal(new[] { new LayerInfo("Old", false) }, new PdfReader(data).GetLayers());
        var editor = new Editor(new PdfReader(data));
        Layer parent = editor.AddLayer("New");
        editor.AddLayer("Child", visible: false, parent: parent);
        foreach (bool incremental in new[] { false, true })
        {
            var reader = new PdfReader(editor.ToBytes(incremental));
            Assert.Equal(new[] { new LayerInfo("Old", false), new LayerInfo("New", true), new LayerInfo("Child", false, Parent: 1) },
                reader.GetLayers());
        }
    }

    [Fact]
    public void HostileConfigurations()
    {
        byte[] data = Existing(writer =>
        {
            PdfReference a = writer.Add(new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", Str("A")));
            PdfReference b = writer.Add(new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", Str("B")));
            PdfReference loop = writer.Reserve();
            // A loop in Order, each layer nested under the other, a group listed twice, a non-group.
            writer.Set(loop, PdfArray.Of(a, PdfArray.Of(b, PdfArray.Of(a), loop), loop));
            return new PdfDictionary().Set("OCGs", PdfArray.Of(a, b, a, 5, new PdfReference(999)))
                .Set("D", new PdfDictionary().Set("Order", loop).Set("OFF", PdfArray.Of(b, 7, new PdfReference(999)))
                    .Set("Locked", Str("no")));
        });
        Assert.Equal(new[] { new LayerInfo("A", true), new LayerInfo("B", false, Parent: 0) }, new PdfReader(data).GetLayers());
        Assert.Empty(new PdfReader(Existing(_ => new PdfInteger(5))).GetLayers());
        Assert.Empty(new PdfReader(Existing(_ => new PdfDictionary().Set("OCGs", 5))).GetLayers());
    }
}
