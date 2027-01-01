using UglyToad.PdfPig.Writer;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class PdfReaderTests
{
    private static PdfReader Fixture(string name) => PdfReader.Open(TestData(name));

    /// <summary>Facts about classic.pdf; the Python and Java suites check the same ones.</summary>
    private static void CheckClassic(PdfReader reader)
    {
        Assert.Equal("1.4", reader.Version);
        Assert.Equal(new PdfName("Catalog"), reader.Catalog["Type"]);
        var pages = reader.Pages;
        Assert.Equal(2, pages.Count);
        Assert.Equal(B("BT /F1 12 Tf (Hi) Tj ET"), ((PdfStream)reader.Resolve(pages[0]["Contents"])).Data);
        Assert.Equal(PdfArray.Of(0, -0.5, 4.0, 300.25), pages[1]["MediaBox"]);
        Assert.Equal(new PdfInteger(90), pages[1]["Rotate"]);

        PdfDictionary info = reader.Info!;
        Assert.Equal(Str("Strings (nested (parens)) \\ A0x\u00053 splitline"), info["Title"]);
        Assert.Equal(Str("Hello "), info["Subject"]);
        Assert.Equal(Str("a\nb"), info["Keywords"]);
        Assert.Equal(new PdfName("A Bé"), info["Custom"]);
        Assert.Equal(PdfArray.Of(true, false, null, new PdfReference(1), -17, 3.25), info["Flags"]);
        Assert.Equal(new[] { 1, 2, 3, 4, 5, 6, 7 }, reader.ObjectNumbers);
    }

    [Fact]
    public void Classic()
    {
        PdfReader reader = Fixture("classic.pdf");
        CheckClassic(reader);
        Assert.False(reader.IsRepaired);
        Assert.False(reader.IsEncrypted);
    }

    [Fact]
    public void BrokenXrefIsRebuilt()
    {
        PdfReader reader = Fixture("broken-xref.pdf");
        CheckClassic(reader);
        Assert.True(reader.IsRepaired);
    }

    [Fact]
    public void MissingXrefIsRebuilt()
    {
        PdfReader reader = Fixture("no-xref.pdf");
        Assert.True(reader.IsRepaired);
        Assert.Equal(2, reader.Pages.Count);
        Assert.Null(reader.Info);
        Assert.Equal(new PdfName("Catalog"), reader.Catalog["Type"]);
    }

    [Fact]
    public void IncrementalUpdate()
    {
        PdfReader reader = Fixture("incremental.pdf");
        Assert.False(reader.IsRepaired);
        Assert.Single(reader.Pages);
        Assert.Equal(Str("Updated"), reader.Info!["Title"]);
        Assert.Same(PdfNull.Instance, reader.Get(6));
        Assert.Same(PdfBoolean.True, ((PdfDictionary)reader.Get(8))["Added"]);
        Assert.Equal(B("BT /F1 12 Tf (Hi) Tj ET"), ((PdfStream)reader.Resolve(reader.Pages[0]["Contents"])).Data);
        Assert.Equal(new[] { 1, 2, 3, 4, 5, 7, 8 }, reader.ObjectNumbers);
    }

    [Fact]
    public void XrefStreamAndObjectStream()
    {
        PdfReader reader = Fixture("xref-stream.pdf");
        Assert.False(reader.IsRepaired);
        Assert.Equal("1.5", reader.Version);
        var pages = reader.Pages;
        Assert.Single(pages);
        Assert.Equal(PdfArray.Of(0, 0, 595, 842), pages[0]["MediaBox"]);
        var contents = (PdfStream)reader.Resolve(pages[0]["Contents"]);
        Assert.Equal(B("0 0 m 595 842 l S"), reader.DecodeStream(contents));
        Assert.Equal(Str("XRef stream"), reader.Info!["Title"]);
        Assert.Equal(new[] { 1, 2, 3, 4, 5, 6, 7 }, reader.ObjectNumbers);
    }

    [Fact]
    public void MissingObjectIsNull()
    {
        PdfReader reader = Fixture("classic.pdf");
        Assert.Same(PdfNull.Instance, reader.Get(999));
        Assert.Same(PdfNull.Instance, reader.Resolve(new PdfReference(999)));
    }

    [Fact]
    public void Sources()
    {
        byte[] data = File.ReadAllBytes(TestData("classic.pdf"));
        Assert.Equal(2, new PdfReader(data).Pages.Count);
        Assert.Equal(2, new PdfReader(new MemoryStream(data)).Pages.Count);
    }

    [Fact]
    public void NotAPdf()
    {
        Assert.Throws<PdfSyntaxException>(() => new PdfReader(B("hello world")));
    }

    [Fact]
    public void PageTreeCycleIsIgnored()
    {
        var writer = new PdfWriter();
        var pages = writer.Reserve();
        var page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page, pages)).Set("Count", 1));
        var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
        Assert.Single(new PdfReader(writer.ToBytes(root)).Pages);
    }

    [Fact]
    public void RoundTripThroughWriter()
    {
        var writer = new PdfWriter("1.6");
        var pages = writer.Reserve();
        var content = writer.Add(new PdfStream(B("0 0 m 10 10 l S"), new PdfDictionary().Set("Custom", PdfString.Text("Ünïcödé"))));
        var page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 612.5, 792)).Set("Contents", content));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        var root = writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages));
        var info = writer.Add(new PdfDictionary().Set("Title", Str("a(b)c\\d\n")).Set("Odd", new PdfName("lime Green")));
        byte[] original = writer.ToBytes(root, info);

        var reader = new PdfReader(original);
        Assert.False(reader.IsRepaired);
        Assert.Equal("1.6", reader.Version);
        Assert.Equal(writer.Get(page), reader.Get(page));
        Assert.Equal(((PdfStream)writer.Get(content)!).Data, ((PdfStream)reader.Get(content)).Data);
        Assert.Equal(writer.Get(info), reader.Info);
        // Writing what was read gives the same bytes again.
        var copy = new PdfWriter("1.6");
        foreach (int number in reader.ObjectNumbers)
        {
            copy.Add(reader.Get(number));
        }
        Assert.Equal(original, copy.ToBytes(root, info));
    }

    /// <summary>Reads a file produced by PdfPig, a separately written library.</summary>
    [Fact]
    public void ReadsPdfPigOutput()
    {
        var builder = new PdfDocumentBuilder();
        builder.AddPage(300, 400);
        builder.AddPage(500, 600);
        builder.DocumentInformation.Title = "From PdfPig";
        var reader = new PdfReader(builder.Build());
        Assert.False(reader.IsRepaired);
        var boxes = reader.Pages
            .Select(p => ((PdfArray)reader.Resolve(p["MediaBox"])).Select(v => v is PdfInteger i ? i.Value : ((PdfReal)v).Value).ToArray())
            .ToList();
        Assert.Equal(new double[] { 0, 0, 300, 400 }, boxes[0]);
        Assert.Equal(new double[] { 0, 0, 500, 600 }, boxes[1]);
        Assert.Equal(PdfString.Text("From PdfPig"), reader.Info!["Title"]);
    }

    [Fact]
    public void LongLengthChainDoesNotOverflowTheStack()
    {
        // Each stream's /Length refers to the next stream, 2000 deep.
        PdfReader reader = Fixture("length-chain.pdf");
        var content = (PdfStream)reader.Resolve(reader.Pages[0]["Contents"]);
        Assert.Equal(B("q Q"), content.Data);
        foreach (int number in reader.ObjectNumbers)
        {
            reader.Get(number);
        }
    }

    [Fact]
    public void XrefStreamCannotClaimMoreObjectsThanTheFileHolds()
    {
        // A cross-reference stream of about a hundred bytes claims 50 million objects.
        PdfReader reader = Fixture("xref-stream-bomb.pdf");
        Assert.True(reader.IsRepaired);
        Assert.Single(reader.Pages);
        Assert.True(reader.ObjectNumbers.Count < 10);
    }

    [Fact]
    public void DecodedObjectStreamsAreKeptWithinABudget()
    {
        // Three object streams decode to 30 MB each; object 13 is in the first one again.
        PdfReader reader = Fixture("object-stream-cache.pdf");
        Assert.False(reader.IsRepaired);
        Assert.Equal(Str("s1"), reader.Get(10));
        Assert.Equal(Str("s2"), reader.Get(11));
        Assert.Equal(Str("s3"), reader.Get(12));
        Assert.Equal(Str("s4"), reader.Get(13));
        // Its stream claims a billion objects.
        var e = Assert.Throws<PdfSyntaxException>(() => reader.Get(14));
        Assert.Contains("more objects than the file", e.Message);
    }

    private static byte[] ClassicXref(params string[] objects)
    {
        var output = new System.Text.StringBuilder("%PDF-1.7\n");
        var offsets = new List<int>();
        for (int i = 0; i < objects.Length; i++)
        {
            offsets.Add(output.Length);
            output.Append(i + 1).Append(" 0 obj\n").Append(objects[i]).Append("\nendobj\n");
        }
        int xref = output.Length;
        output.Append("xref\n0 ").Append(objects.Length + 1).Append("\n0000000000 65535 f\r\n");
        foreach (int offset in offsets)
        {
            output.Append(offset.ToString("D10", System.Globalization.CultureInfo.InvariantCulture)).Append(" 00000 n\r\n");
        }
        output.Append("trailer\n<< /Size ").Append(objects.Length + 1).Append(" /Root 1 0 R >>\nstartxref\n")
            .Append(xref).Append("\n%%EOF\n");
        return B(output.ToString());
    }

    [Fact]
    public void DamagedObjectDoesNotSpillIntoTheNext()
    {
        // Object 2 is an unterminated string; object 3 follows it and must still read.
        var reader = new PdfReader(ClassicXref("<< /Type /Catalog /Pages 4 0 R >>", "(unterminated",
            "(three)", "<< /Type /Pages /Kids [] /Count 0 >>"));
        Assert.Equal(new PdfString(B("three")), reader.Get(3));
        Assert.Throws<PdfSyntaxException>(() => reader.Get(2));
    }

    [Fact]
    public void RepairingManyOverlappingObjectsTakesLinearTime()
    {
        // Each object opens a string that never closes, so without bounds every object would be
        // read to the end of the file: quadratic.
        var text = new System.Text.StringBuilder("%PDF-1.7\n");
        for (int i = 1; i <= 20000; i++)
        {
            text.Append(i).Append(" 0 obj (\n");
        }
        var watch = System.Diagnostics.Stopwatch.StartNew();
        Assert.Throws<PdfSyntaxException>(() => new PdfReader(B(text.ToString())));
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(10));
    }

    [Fact]
    public void PagesAreFoundOnce()
    {
        PdfReader reader = Fixture("classic.pdf");
        var first = reader.Pages;
        Assert.Same(first, reader.Pages); // remembered, so asking again costs nothing
        Assert.Throws<NotSupportedException>(() => ((IList<PdfDictionary>)first).Clear()); // and it cannot be changed
        Assert.Equal(2, reader.Pages.Count);
    }

    [Fact]
    public void PagesStayTheSameWhenALaterReadRepairsTheFile()
    {
        // The cross-reference table points object 2 (the page tree, two pages) at its first
        // definition and object 5 (a content stream) at the wrong place. Reading object 5 rebuilds
        // the table, where the later definition of object 2, with one page, wins. Page numbers
        // given out before that must still work.
        var file = new System.Text.StringBuilder("%PDF-1.7\n");
        var offsets = new int[6];
        (int Number, string Body)[] objects =
        {
            (1, "<< /Type /Catalog /Pages 2 0 R >>"),
            (2, "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>"),
            (3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R >>"),
            (4, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>"),
            (5, "<< /Length 0 >>\nstream\n\nendstream"),
            (2, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"),
        };
        foreach (var (number, body) in objects)
        {
            if (offsets[number] == 0)
            {
                offsets[number] = file.Length;
            }
            file.Append($"{number} 0 obj\n{body}\nendobj\n");
        }
        offsets[5] = offsets[1];
        int xref = file.Length;
        file.Append("xref\n0 6\n0000000000 65535 f\r\n");
        for (int number = 1; number < 6; number++)
        {
            file.Append($"{offsets[number]:D10} 00000 n\r\n");
        }
        file.Append($"trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n");
        var reader = new PdfReader(B(file.ToString()));
        Assert.Equal(2, reader.Pages.Count);
        Assert.False(reader.IsRepaired);
        Assert.Equal("", reader.ExtractText(0));
        Assert.True(reader.IsRepaired);
        Assert.Equal(2, reader.Pages.Count);
        Assert.Equal("", reader.ExtractText(1));
    }

    [Fact]
    public void PerPageCallsOnManyPagesAreQuick()
    {
        // Each call used to copy the whole page list, so a loop over the pages took quadratic time: one
        // file took many times as long as the same pages in 20 files. How fast the machine is does not matter.
        byte[] part = EmptyPages(1000);
        double[] parts = new double[3];
        for (int i = 0; i < 20; i++)
        {
            parts = parts.Zip(PerPageCalls(part, 1000), (total, time) => total + time).ToArray();
        }
        double[] whole = PerPageCalls(EmptyPages(20_000), 20_000);
        for (int k = 0; k < 3; k++)
        {
            Assert.True(whole[k] < 3 * parts[k] + 0.4, $"{whole[k]} s for one file, {parts[k]} for 20");
        }
    }

    private static byte[] EmptyPages(int count)
    {
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        var kids = new List<object?>();
        for (int i = 0; i < count; i++)
        {
            kids.Add(writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
                .Set("MediaBox", PdfArray.Of(0, 0, 10, 10))));
        }
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", new PdfArray(kids)).Set("Count", kids.Count));
        return writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
    }

    /// <summary>The seconds that the reader, the editor and the assembler take for all pages, one by one.</summary>
    private static double[] PerPageCalls(byte[] data, int count)
    {
        var reader = new PdfReader(data);
        Assert.Equal(count, reader.Pages.Count);
        var watch = System.Diagnostics.Stopwatch.StartNew();
        for (int i = 0; i < count; i++)
        {
            Assert.Empty(reader.GetAnnotations(i));
            Assert.Empty(reader.GetImages(i));
        }
        Assert.Empty(reader.GetFields());
        double read = watch.Elapsed.TotalSeconds;
        var editor = new Editor(new PdfReader(data));
        for (int i = 0; i < count; i++)
        {
            editor.Page(i);
        }
        double edited = watch.Elapsed.TotalSeconds;
        var output = new Assembler();
        for (int i = 0; i < count; i++)
        {
            output.AddPages(reader, i);
        }
        return new[] { read, edited - read, watch.Elapsed.TotalSeconds - edited };
    }
}
