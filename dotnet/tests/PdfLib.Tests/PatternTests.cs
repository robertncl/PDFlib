using System.Security.Cryptography;
using System.Text;

namespace PdfLib.Tests;

public class PatternTests
{
    // The sample built the same way in the Python and Java suites.
    private const string SampleSha256 = "646460ab8766edf66fb5de85b75b4325bb88eef7dd8f28ae61811ec92e8e8d08";

    private static TilingPattern Checks() =>
        new TilingPattern(20, 20).Fill(new Shape().Rect(0, 0, 10, 10).Rect(10, 10, 10, 10), Paint.Rgb(0, 0, 0.8));

    private static Document Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage(300, 300);
        TilingPattern checks = Checks();
        page.DrawRect(20, 160, 120, 120, 0, new ShapeStyle { Stroke = null, FillPattern = checks });
        TilingPattern stripes = new TilingPattern(10, 4, 12, 4).Stroke(new Shape().Polyline(0, 2, 10, 2), Paint.Gray(0.3), 2);
        page.DrawShape(new Shape().Circle(220, 220, 60),
            new ShapeStyle { Stroke = Paint.Rgb(1, 0, 0), FillPattern = stripes, LineWidth = 3 });
        var rainbow = new LinearGradient(20, 0, 280, 0, new Gradient.Stop[]
        {
            new(0, Paint.Rgb(1, 0, 0)), new(0.5, Paint.Rgb(0, 1, 0)), new(1, Paint.Rgb(0, 0, 1)),
        });
        page.DrawRect(20, 20, 260, 40, 0, new ShapeStyle { StrokePattern = rainbow, LineWidth = 8 });
        page.DrawLine(20, 100, 280, 100, new ShapeStyle { StrokePattern = rainbow, LineWidth = 6 });
        using (page.Rotated(30, 150, 120))
        {
            page.DrawRect(120, 110, 60, 20, 0, new ShapeStyle { Stroke = null, FillPattern = checks });
            page.DrawShape(new Shape().Circle(150, 120, 8), new ShapeStyle
            {
                Stroke = null,
                FillPattern = new RadialGradient(150, 120, 0, 150, 120, 8,
                    new Gradient.Stop[] { new(0, Paint.Cmyk(0, 0, 0, 0)), new(1, Paint.Cmyk(0, 0, 0, 1)) }),
            });
        }
        Page second = doc.AddPage(100, 100);
        second.DrawRect(0, 0, 100, 100, 0, new ShapeStyle { Stroke = null, FillPattern = checks });
        for (int i = 0; i < 2; i++) // the same matrix twice is one resource, its zeros however they were reached
        {
            using (second.Rotated(90, 50, 50))
            using (second.Rotated(-90, 50, 50))
            using (second.Rotated(90, 50, 50))
            {
                second.DrawRect(10, 10, 20, 20, 0, new ShapeStyle { Stroke = null, FillPattern = checks });
            }
        }
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());

    [Fact]
    public void Resources()
    {
        var reader = new PdfReader(Sample().ToBytes());
        var resources = (PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"));
        var patterns = (PdfDictionary)reader.Resolve(resources.Get("Pattern"));
        Assert.Equal(new[] { "P1", "P2", "P3", "P4", "P5" }, patterns.Keys);
        var tile = (PdfStream)reader.Resolve(patterns.Get("P1"));
        Assert.Equal("q\n0 0 0.8 rg\n0 0 10 10 re\n10 10 10 10 re\nf\nQ\n", Encoding.Latin1.GetString(reader.DecodeStream(tile)));
        Assert.Null(tile.Dictionary.Get("Matrix"));
        Assert.Equal(new PdfInteger(2), ((PdfDictionary)patterns.Get("P3")!).Get("PatternType"));
        var second = (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[1].Get("Resources"))).Get("Pattern"));
        Assert.Equal(new[] { "P1", "P2" }, second.Keys);
    }

    [Fact]
    public void BadPatterns()
    {
        Assert.Throws<ArgumentException>(() => new TilingPattern(0, 10));
        Assert.Throws<ArgumentException>(() => new TilingPattern(10, 10, double.PositiveInfinity));
        Assert.Throws<ArgumentException>(() => new TilingPattern(10, 10).Fill(new Shape(), Paint.Gray(0)));
        var doc = new Document();
        doc.AddPage().DrawRect(0, 0, 10, 10, 0, new ShapeStyle { Stroke = null, FillPattern = new TilingPattern(10, 10) });
        Assert.Contains("something drawn", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
    }

    [Fact]
    public void PdfAAndCmyk()
    {
        var doc = new Document { PdfA = "2b" };
        var cmyk = new TilingPattern(10, 10).Fill(new Shape().Rect(0, 0, 5, 5), Paint.Cmyk(0, 0, 0, 1));
        doc.AddPage().DrawRect(0, 0, 100, 100, 0, new ShapeStyle { Stroke = null, FillPattern = cmyk });
        Assert.Contains("CMYK", Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void EditorPages(bool incremental)
    {
        var doc = new Document();
        doc.AddPage(200, 200);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        EditPage page = editor.Page(0);
        page.DrawRect(0, 0, 100, 100, 0, new ShapeStyle { Stroke = null, FillPattern = Checks() });
        page.Under.DrawRect(100, 100, 100, 100, 0, new ShapeStyle
        {
            StrokePattern = new LinearGradient(100, 0, 200, 0, new Gradient.Stop[] { new(0, Paint.Gray(0)), new(1, Paint.Gray(1)) }),
        });
        var reader = new PdfReader(editor.ToBytes(incremental));
        var xobjects = (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))).Get("XObject"));
        var kinds = new List<long>();
        foreach (string key in xobjects.Keys)
        {
            var form = (PdfStream)reader.Resolve(xobjects.Get(key));
            var own = (PdfDictionary)form.Dictionary.Get("Resources")!;
            PdfObject pattern = reader.Resolve(((PdfDictionary)own.Get("Pattern")!).Get("P1"));
            var d = pattern is PdfStream s ? s.Dictionary : (PdfDictionary)pattern;
            kinds.Add(((PdfInteger)d.Get("PatternType")!).Value);
        }
        kinds.Sort();
        Assert.Equal(new long[] { 1, 2 }, kinds);
    }
}
