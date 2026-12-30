using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class AssemblerTests
{
    /// <summary>Same as the Python and Java suites' merge sample.</summary>
    private const string MergeSampleSha256 = "61a5cac2f88b16f0413717e8b1337721452c3b9b41f5c1231ab30b53c65efc33";

    /// <summary>A document whose pages say "Page A", "Page B", ... and share one font and one image.</summary>
    private static PdfReader Lettered(int count)
    {
        var doc = new Document();
        Image image = Image.Open(TestData("rgb.png"));
        for (int i = 0; i < count; i++)
        {
            var page = doc.AddPage(300, 200);
            page.DrawText($"Page {(char)('A' + i)}", 20, 150);
            page.DrawImage(image, 20, 20, width: 30);
        }
        return new PdfReader(doc.ToBytes());
    }

    /// <summary>Each page's words, as PdfPig extracts them.</summary>
    private static List<string> Texts(byte[] data)
    {
        using var pdf = PdfDocument.Open(data);
        return pdf.GetPages().Select(p => string.Join(" ", p.GetWords().Select(w => w.Text))).ToList();
    }

    private static PdfReader Classic() => PdfReader.Open(TestData("classic.pdf"));

    [Fact]
    public void Merge()
    {
        byte[] data = Assembler.Merge(new[] { Lettered(2), Lettered(3) });
        Assert.Equal(new[] { "Page A", "Page B", "Page A", "Page B", "Page C" }, Texts(data));
        var reader = new PdfReader(data);
        Assert.False(reader.IsRepaired);
        var objects = reader.ObjectNumbers.Select(n => reader.Get(n)).ToList();
        Assert.Equal(2, objects.Count(o => o is PdfStream s && new PdfName("Image").Equals(s.Dictionary["Subtype"])));
        Assert.Equal(2, objects.Count(o => o is PdfDictionary d && new PdfName("Font").Equals(d["Type"])));
    }

    [Fact]
    public void Split()
    {
        Assert.Equal(new[] { "Page A", "Page B", "Page C" },
            Assembler.Split(Lettered(3)).Select(p => string.Join("|", Texts(p))));
        Assert.Equal(new[] { "Page A|Page B", "Page C|Page D", "Page E" },
            Assembler.Split(Lettered(5), 2).Select(p => string.Join("|", Texts(p))));
        Assert.Throws<ArgumentOutOfRangeException>(() => Assembler.Split(Lettered(1), 0));
    }

    [Fact]
    public void OnePageDoesNotPullInTheOthers()
    {
        var output = new Assembler();
        output.AddPages(Lettered(3), 1);
        // Pages root, page, content, font, image, catalog.
        Assert.Equal(6, new PdfReader(output.ToBytes()).ObjectNumbers.Count);
        Assert.Equal(new[] { "Page B" }, Texts(output.ToBytes()));
    }

    [Fact]
    public void SelectReorderAndRepeat()
    {
        var output = new Assembler();
        PdfReader source = Lettered(3);
        output.AddPages(source, 2, 0, 0);
        Assert.Equal(3, output.PageCount);
        Assert.Equal(new[] { "Page C", "Page A", "Page A" }, Texts(output.ToBytes()));
        Assert.Throws<ArgumentOutOfRangeException>(() => output.AddPages(source, 3));
        Assert.Throws<ArgumentOutOfRangeException>(() => output.AddPages(source, -1));
        Assert.Equal(3, output.PageCount);
        Assert.Throws<InvalidOperationException>(() => new Assembler().ToBytes());
    }

    [Fact]
    public void InheritedAttributesAreCopied()
    {
        var output = new Assembler();
        output.AddPages(Classic());
        var pages = new PdfReader(output.ToBytes()).Pages;
        Assert.Equal(PdfArray.Of(0, 0, 612, 792), pages[0]["MediaBox"]); // from the source page tree
        Assert.Equal(new PdfInteger(90), pages[1]["Rotate"]);
        Assert.Equal(new PdfReal(300.25), ((PdfArray)pages[1]["MediaBox"]!)[3]); // the page's own
        Assert.IsType<PdfReference>(pages[0]["Parent"]);
    }

    private static PdfReader HandMade(IReadOnlyList<object> objects)
    {
        var writer = new PdfWriter();
        var refs = objects.Select(_ => writer.Reserve()).ToList();
        for (int i = 0; i < objects.Count; i++)
        {
            writer.Set(refs[i], objects[i]);
        }
        return new PdfReader(writer.ToBytes(refs[0]));
    }

    private static PdfReference R(int n) => new(n);

    private static PdfName N(string name) => new(name);

    private static PdfDictionary Dict(params object[] keysAndValues)
    {
        var d = new PdfDictionary();
        for (int i = 0; i < keysAndValues.Length; i += 2)
        {
            d.Set((string)keysAndValues[i], keysAndValues[i + 1]);
        }
        return d;
    }

    private static PdfDictionary Annot(PdfReader reader, int page) =>
        (PdfDictionary)reader.Resolve(((PdfArray)reader.Pages[page]["Annots"]!)[0]);

    [Fact]
    public void WidgetDoesNotPullInTheFormFieldTree()
    {
        // 1 catalog, 2 pages, 3 page, 4 widget, 5 its field, 6 the AcroForm, 7 another field.
        PdfReader source = HandMade(new object[]
        {
            Dict("Type", N("Catalog"), "Pages", R(2), "AcroForm", R(6)),
            Dict("Type", N("Pages"), "Kids", PdfArray.Of(R(3)), "Count", 1, "MediaBox", PdfArray.Of(0, 0, 100, 100)),
            Dict("Type", N("Page"), "Parent", R(2), "Annots", PdfArray.Of(R(4))),
            Dict("Type", N("Annot"), "Subtype", N("Widget"), "Rect", PdfArray.Of(0, 0, 1, 1), "P", R(3), "Parent", R(5)),
            Dict("FT", N("Tx"), "T", new PdfString(System.Text.Encoding.ASCII.GetBytes("name")), "Kids", PdfArray.Of(R(4)), "Form", R(6)),
            Dict("Fields", PdfArray.Of(R(5), R(7))),
            Dict("FT", N("Tx"), "T", new PdfString(System.Text.Encoding.ASCII.GetBytes("other"))),
        });
        var output = new Assembler();
        output.AddPages(source, bookmarks: true, forms: false);
        var reader = new PdfReader(output.ToBytes());
        PdfDictionary widget = Annot(reader, 0);
        Assert.Equal(N("Widget"), widget["Subtype"]);
        Assert.False(widget.ContainsKey("Parent"));
        foreach (int number in reader.ObjectNumbers)
        {
            Assert.False(reader.Get(number) is PdfDictionary d && d.ContainsKey("FT"));
        }
        // With the form, only the field that is on the page comes along.
        Assert.Equal(new[] { "name" }, new PdfReader(Assembler.Merge(new[] { source })).GetFields().Select(f => f.Name));
    }

    [Fact]
    public void LinksBetweenPages()
    {
        // 1 catalog, 2 pages, 3-5 pages, 6 link to page 5, 7 link to page 4.
        PdfReader source = HandMade(new object[]
        {
            Dict("Type", N("Catalog"), "Pages", R(2)),
            Dict("Type", N("Pages"), "Kids", PdfArray.Of(R(3), R(4), R(5)), "Count", 3, "MediaBox", PdfArray.Of(0, 0, 100, 100)),
            Dict("Type", N("Page"), "Parent", R(2), "Annots", PdfArray.Of(R(6))),
            Dict("Type", N("Page"), "Parent", R(2), "Annots", PdfArray.Of(R(7))),
            Dict("Type", N("Page"), "Parent", R(2)),
            Dict("Type", N("Annot"), "Subtype", N("Link"), "Rect", PdfArray.Of(0, 0, 1, 1), "P", R(3), "Dest", PdfArray.Of(R(5), N("Fit"))),
            Dict("Type", N("Annot"), "Subtype", N("Link"), "Rect", PdfArray.Of(0, 0, 1, 1), "P", R(4), "Dest", PdfArray.Of(R(4), N("Fit"))),
        });
        var output = new Assembler();
        output.AddPages(source, 0, 2, 1);
        var reader = new PdfReader(output.ToBytes());
        var refs = reader.PageReferences;
        PdfDictionary link0 = Annot(reader, 0);
        Assert.Equal(refs[1], ((PdfArray)link0["Dest"]!)[0]); // source page 3 is now the second page
        Assert.Equal(refs[0], link0["P"]);
        // Only pages 1 and 2: the link to the left-out page becomes null.
        output = new Assembler();
        output.AddPages(source, 0, 1);
        reader = new PdfReader(output.ToBytes());
        Assert.Equal(PdfNull.Instance, ((PdfArray)Annot(reader, 0)["Dest"]!)[0]);
        Assert.Equal(reader.PageReferences[1], ((PdfArray)Annot(reader, 1)["Dest"]!)[0]);
    }

    [Fact]
    public void CyclesAndLongChains()
    {
        // Resources whose form XObject uses the same resources (a cycle), and a chain of 5000
        // arrays each referring to the next.
        const int chainStart = 6;
        var objects = new List<object>
        {
            Dict("Type", N("Catalog"), "Pages", R(2)),
            Dict("Type", N("Pages"), "Kids", PdfArray.Of(R(3)), "Count", 1),
            Dict("Type", N("Page"), "Parent", R(2), "MediaBox", PdfArray.Of(0, 0, 10, 10), "Resources", R(4)),
            Dict("XObject", Dict("Fm1", R(5))),
            new PdfStream(Array.Empty<byte>(), Dict("Type", N("XObject"), "Subtype", N("Form"),
                "BBox", PdfArray.Of(0, 0, 1, 1), "Resources", R(4), "Chain", R(chainStart))),
        };
        for (int number = chainStart; number < chainStart + 4999; number++)
        {
            objects.Add(PdfArray.Of(R(number + 1)));
        }
        objects.Add(PdfArray.Of(7));
        var output = new Assembler();
        output.AddPages(HandMade(objects));
        var reader = new PdfReader(output.ToBytes());
        PdfDictionary page = reader.Pages[0];
        var resources = (PdfDictionary)reader.Resolve(page["Resources"]);
        var form = (PdfStream)reader.Resolve(((PdfDictionary)resources["XObject"]!)["Fm1"]);
        Assert.Equal(page["Resources"], form.Dictionary["Resources"]);
        PdfObject item = form.Dictionary["Chain"]!;
        for (int i = 0; i < 5000; i++)
        {
            item = ((PdfArray)reader.Resolve(item))[0];
        }
        Assert.Equal(new PdfInteger(7), item);
    }

    [Fact]
    public void LengthsAreRewritten()
    {
        // classic.pdf's first content stream has an indirect Length.
        var output = new Assembler();
        output.AddPages(Classic(), 0);
        var reader = new PdfReader(output.ToBytes());
        var content = (PdfStream)reader.Resolve(reader.Pages[0]["Contents"]);
        Assert.IsType<PdfInteger>(content.Dictionary["Length"]);
        PdfReader original = Classic();
        Assert.Equal(original.DecodeStream((PdfStream)original.Resolve(original.Pages[0]["Contents"])), reader.DecodeStream(content));
    }

    [Fact]
    public void InfoAndSave()
    {
        string path = Path.Combine(Path.GetTempPath(), $"pdflib-{Guid.NewGuid():N}.pdf");
        try
        {
            var output = new Assembler();
            output.AddPages(Lettered(1));
            output.Save(path, new DocumentInfo { Title = "Merged" });
            Assert.Equal(PdfString.Text("Merged"), PdfReader.Open(path).Info!["Title"]);
        }
        finally
        {
            File.Delete(path);
        }
    }

    private static byte[] MergeSample()
    {
        var output = new Assembler();
        output.AddPages(PdfReader.Open(TestData("classic.pdf")));
        output.AddPages(PdfReader.Open(TestData("xref-stream.pdf")));
        output.AddPages(PdfReader.Open(TestData("incremental.pdf")));
        output.AddPages(PdfReader.Open(TestData("classic.pdf")), 1, 0);
        return output.ToBytes(new DocumentInfo { Title = "Merged" });
    }

    [Fact]
    public void MergeSampleIsIdenticalAcrossLanguages()
    {
        byte[] data = MergeSample();
        using (var pdf = PdfDocument.Open(data))
        {
            Assert.Equal(6, pdf.NumberOfPages);
        }
        Assert.Equal(MergeSampleSha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
    }

    [Fact]
    public void LinksByName()
    {
        PdfReader source = new SharedObjectsTests.Pdf { Catalog = "/Names<</Dests 7 0 R>>/Dests<</old[10 0 R/FitR 1 2 3 4 5 6]>>", Pages = 3 }
            .Put(7, "<</Names[(b)[11 0 R/XYZ null 5(x)](c)<</D[12 0 R/Fit]>>]>>")
            .Put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Annots[<</Subtype/Link/Dest(b)>><</Subtype/Link/A<</S/GoTo/D(c)>>>><</Subtype/Link/Dest/old>><</Subtype/Link/Dest(none)>>]>>").Open();
        var output = new Assembler();
        output.AddPages(source, 1, 0); // without the third page
        var reader = new PdfReader(output.ToBytes());
        var links = (PdfArray)reader.Resolve(reader.Pages[1].Get("Annots"));
        PdfObject Dest(int i) => ((PdfDictionary)links[i]).Get("Dest") ?? ((PdfDictionary)((PdfDictionary)links[i]).Get("A")!).Get("D")!;
        Assert.Equal(PdfArray.Of(reader.PageReferences[0], new PdfName("XYZ"), null, 5, null), Dest(0));
        Assert.Equal(PdfArray.Of(null, new PdfName("Fit")), Dest(1));
        Assert.Equal(PdfArray.Of(reader.PageReferences[1], new PdfName("FitR"), 1, 2, 3, 4), Dest(2));
        Assert.IsType<PdfString>(Dest(3)); // there is no such name
    }

    /// <summary>Pages, bookmarks and links that share long values, each one in the file only once.</summary>
    internal static byte[] Sharing(int count)
    {
        string ones = string.Concat(Enumerable.Repeat(" 1", count));
        var name = new string('n', 60 * count);
        return new SharedObjectsTests.Pdf { Catalog = "/Outlines 6 0 R/Names<</Dests 8 0 R>>", Pages = 0 }
            .Put(3, "<</Type/Page/Parent 2 0 R/Annots["
                + string.Concat(Enumerable.Repeat("<</Subtype/Link/Dest(b)/Rect[0 0 1 1]>>", count)) + "]>>")
            .Put(6, $"<</First 5000 0 R/Last {4999 + count} 0 R/Count {count}>>").Put(7, $"({name})")
            .Put(8, $"<</Names[(b)[10 0 R/{name}{ones}]]>>")
            .Put(2, $"<</Type/Pages/Kids[3 0 R {SharedObjectsTests.Refs(10, 10 + count)}]/Count {count + 1}"
                + $"/MediaBox[0 0 9 9{ones}]/CropBox[0 0 [{ones}] 9]/Rotate({name})/Resources<</Font<</F 1>>>>>>")
            .Put(10, count, i => "<</Type/Page/Parent 2 0 R>>")
            .Put(5000, count, i => $"<</Title 7 0 R/Parent 6 0 R/Dest[{10 + (i % 3)} 0 R/Fit]"
                + (i + 1 < count ? $"/Next {5001 + i} 0 R" : "") + ">>").Bytes();
    }

    [Fact]
    public void LongValuesAreSharedAndQuick()
    {
        Assert.Equal("88035d0a0a0588ad7b52df3b56ae626903b5a7fd2fd80e19043b9b45803487c9", // as in the Python and Java suites
            Convert.ToHexString(SHA256.HashData(Assembler.Merge(new[] { new PdfReader(Sharing(3)) }))).ToLowerInvariant());
        byte[] data = Sharing(3000);
        var clock = System.Diagnostics.Stopwatch.StartNew();
        var reader = new PdfReader(data);
        byte[] merged = Assembler.Merge(new[] { reader });
        Assert.True(merged.Length < 5 * data.Length);
        Assert.True(Assembler.Split(reader, 1000).Sum(part => part.Length) < 5 * data.Length);
        var items = new PdfReader(merged).GetOutline();
        Assert.Equal(3000, items.Count);
        Assert.Equal(new string('n', 180_000), items[2999].Title);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(10));
    }
}
