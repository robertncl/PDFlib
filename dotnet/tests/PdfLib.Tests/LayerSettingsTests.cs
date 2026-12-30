using System.Security.Cryptography;
using System.Text;
using Xunit;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>The settings of the layers that copied pages use, kept by merge, split and InsertPages.</summary>
public class LayerSettingsTests
{
    private static readonly string[] Plan =
        { "Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes", "English", "-French" };

    private static PdfReader Read(string name) => PdfReader.Open(TestData(Path.Combine("layers", name)));

    private static byte[] Built(string name)
    {
        PdfReader drawing = Read("drawing.pdf"), notes = Read("notes.pdf");
        if (name == "merge")
        {
            return Assembler.Merge(new[] { drawing, notes });
        }
        if (name == "split")
        {
            return Assembler.Split(drawing, 1).SelectMany(part => part).ToArray();
        }
        if (name == "insert")
        {
            var whole = new Editor(drawing);
            whole.InsertPages(1, notes);
            return whole.ToBytes();
        }
        var editor = new Editor(notes);
        editor.InsertPages(1, drawing, new[] { 1, 0 });
        editor.InsertPages(0, notes, new[] { 1 });
        editor.SetLayerVisible(0, true);
        using (editor.Page(0).Layer(editor.AddLayer("New", visible: false)))
        {
            editor.Page(0).DrawText("new", 20, 20);
        }
        return editor.ToBytes(true);
    }

    /// <summary>Each layer's name, after a - if it is hidden, with a ! if it is locked, under the name of the one above it.</summary>
    private static List<string> Layers(byte[] data)
    {
        var listed = new PdfReader(data).GetLayers();
        return listed.Select(x => (x.Visible ? "" : "-") + (x.Parent is int p ? listed[p].Name + "/" : "") + x.Name
            + (x.Locked ? "!" : "")).ToList();
    }

    [Theory] // as in the Python and Java suites
    [InlineData("merge", "ce59a103fde7d261a437c6a1c593e977fb9ca502860bd5ea420ab9f15d29a166")]
    [InlineData("split", "7e3ae5fb0bbcc061f8b4830d6b7ae814595e9ed42f9c36a6e586aeba1b16ef1b")]
    [InlineData("insert", "8c276bb99b7717952dca46552e779cb02d55e759d59023608877de6065dab03e")]
    [InlineData("update", "5023d491c209821283fdf5690efab3da37f9da67d475fd7d1135255353fdab24")]
    public void SameInEveryLanguage(string name, string expected) =>
        Assert.Equal(expected, Convert.ToHexString(SHA256.HashData(Built(name))).ToLowerInvariant());

    [Fact]
    public void Merge()
    {
        byte[] data = Built("merge");
        Assert.Equal(Plan.Concat(new[] { "Draft", "Construction", "-Remarks", "Base", "-Sketch" }), Layers(data));
        var reader = new PdfReader(data);
        var properties = (PdfDictionary)reader.Catalog.Get("OCProperties")!;
        Assert.Equal("<< /Name (Layers) /Order [7 0 R [8 0 R 9 0 R] 24 0 R [11 0 R] [25 0 R 12 0 R 13 0 R] 17 0 R 16 0 R 19 0 R "
            + "20 0 R 21 0 R] /OFF [8 0 R 9 0 R 13 0 R 19 0 R 21 0 R] /Locked [9 0 R] /RBGroups [[12 0 R 13 0 R]] /AS ["
            + "<< /Event /View /OCGs [17 0 R] /Category [/Zoom] >> << /Event /View /OCGs [17 0 R] /Category [/View] >> "
            + "<< /Event /Print /OCGs [8 0 R 17 0 R] /Category [/Print] >>] >>",
            Encoding.Latin1.GetString(properties.Get("D")!.ToBytes()));
        var sketch = (PdfDictionary)reader.Resolve(((PdfArray)properties.Get("OCGs")!)[11]);
        Assert.Equal(PdfArray.Of(new PdfName("Design"), new PdfName("View")), sketch.Get("Intent")); // so that it stays hidden
    }

    [Fact]
    public void SplitKeepsWhatEachPartUses()
    {
        IReadOnlyList<byte[]> parts = Assembler.Split(Read("drawing.pdf"), 1);
        Assert.Equal(3, parts.Count);
        Assert.Equal(Plan[..3], Layers(parts[0]));
        Assert.Equal(Plan[3..], Layers(parts[1]));
        Assert.Equal(new[] { "Base", "Draft", "Construction" }, Layers(parts[2]));
    }

    [Fact]
    public void OneReaderHasItsLayersOnce()
    {
        var output = new Assembler();
        PdfReader reader = Read("drawing.pdf");
        output.AddPages(reader, 0, 0);
        output.AddPages(reader, 1);
        Assert.Equal(Plan, Layers(output.ToBytes()));
        var doc = new Document();
        doc.AddPage();
        byte[] without = Assembler.Merge(new[] { new PdfReader(doc.ToBytes()) });
        Assert.False(new PdfReader(without).Catalog.ContainsKey("OCProperties"));
    }

    [Fact]
    public void Insert()
    {
        Assert.Equal(Plan.Concat(new[] { "Draft", "-Construction", "-Unused!", "-Remarks", "Base", "-Sketch" }),
            Layers(Built("insert")));
        Assert.Equal(new[] { "Remarks", "Base", "-Sketch", "-New" }.Concat(Plan), // those of the document itself only once
            Layers(Built("update")));
    }

    [Fact]
    public void AConfigurationForNothing()
    {
        var pdf = new SharedObjectsTests.Pdf { Catalog = "/OCProperties<</OCGs[3 0 R]/D<</Intent[]>>>>" };
        var editor = new Editor(pdf.Put(3, "<</Type/OCG/Name(own)>>").Open());
        editor.InsertPages(1, Read("drawing.pdf"), new[] { 0 });
        Assert.Equal(new[] { "own", "Base", "-Base/Walls", "-Base/Grid!" }, Layers(editor.ToBytes()));
    }

    [Fact]
    public void WhatCannotBeReadIsMissing()
    {
        var pdf = new SharedObjectsTests.Pdf
        {
            Catalog = $"/OCProperties<</OCGs[3 0 R{string.Concat(Enumerable.Repeat(" 5 0 R", 20_000))}]/D<</OFF[3 0 R]/AS 5 0 R>>>>",
            Page = "/Resources<</Properties<</a 3 0 R>>>>",
        }.Put(3, "<</Type/OCG/Name(x)>>").Put(5, "<</Name(" + new string('x', 200_000));
        var clock = System.Diagnostics.Stopwatch.StartNew();
        Assert.Equal(new[] { "-x" }, Layers(Assembler.Merge(new[] { pdf.Open() })));
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(5));
    }

    /// <summary>Long arrays and strings that much refers to: written as often as that, they would be very long.</summary>
    private static byte[] Hostile(int count, string name)
    {
        string Times(string text) => string.Concat(Enumerable.Repeat(text, count));
        return new SharedObjectsTests.Pdf
        {
            Catalog = $"/OCProperties<</OCGs 3 0 R/D<</Intent/All/OFF 3 0 R/Locked 3 0 R/RBGroups[{Times("3 0 R ")}]"
                + $"/AS[{Times("6 0 R <</Event/Print/Category 7 0 R/OCGs 3 0 R>>")}]/Order[{Times("[4 0 R 3 0 R]5 0 R")}]>>>>",
            Pages = count,
            Page = "/Contents 9 0 R/Resources<</Properties<</p0 5000 0 R/p1 5001 0 R/p2 5002 0 R/p3 5003 0 R>>>>",
        }.Put(3, $"[{SharedObjectsTests.Refs(5000, 5000 + count)}]").Put(4, $"({name})")
            .Put(5, $"[4 0 R {Times("5 0 R 3 0 R ")}]").Put(6, "<</Event/View/Category[/View/Zoom]/OCGs 3 0 R>>")
            .Put(7, $"[{Times("/View")}]").Put(9, "<</Length 0>>stream\n\nendstream")
            .Put(5000, count, _ => "<</Type/OCG/Name 4 0 R/Intent 7 0 R>>").Bytes();
    }

    [Fact]
    public void HostileSettingsAreQuick()
    {
        byte[] data = Hostile(2000, new string('n', 120_000));
        byte[] pages = Hostile(1000, "n");
        var clock = System.Diagnostics.Stopwatch.StartNew();
        Assert.True(Assembler.Merge(new[] { new PdfReader(data) }).Length < 2 * data.Length);
        var parts = Assembler.Split(new PdfReader(pages), 1);
        Assert.All(parts, part => Assert.True(part.Length < 8000));
        Assert.Equal(new[] { "-n!", "-n!", "-n!", "-n!" }, Layers(parts[^1]));
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(10));
    }
}
