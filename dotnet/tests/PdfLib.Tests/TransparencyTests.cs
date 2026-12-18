using System.Security.Cryptography;
using System.Text;

namespace PdfLib.Tests;

public class TransparencyTests
{
    // The sample built the same way in the Python and Java suites.
    private const string SampleSha256 = "d06b1e27ceb97951b3d44de3d842a87a77243094fa5d91a0812019f04462d4ac";

    private static ShapeStyle Fill(Paint color) => new() { Stroke = null, Fill = color };

    private static Gradient.Stop[] Stops(params double[] offsetAndGray) =>
        Enumerable.Range(0, offsetAndGray.Length / 2)
            .Select(i => new Gradient.Stop(offsetAndGray[2 * i], Paint.Gray(offsetAndGray[2 * i + 1]))).ToArray();

    private static Document Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage(300, 300);
        page.DrawShape(new Shape().Rect(20, 150, 160, 120), Fill(Paint.Rgb(1, 0, 0)));
        using (page.Blend(BlendMode.Multiply))
        {
            page.DrawShape(new Shape().Circle(180, 210, 60), Fill(Paint.Rgb(0, 0, 1)));
        }
        using (page.Blend(BlendMode.Multiply)) // the same resource again
        {
            page.DrawShape(new Shape().Rect(250, 250, 20, 20), Fill(Paint.Rgb(0, 1, 0)));
        }
        var fade = new LinearGradient(20, 0, 280, 0, Stops(0, 1, 1, 0));
        using (page.SoftMask(fade))
        {
            page.DrawShape(new Shape().Rect(20, 20, 260, 100), Fill(Paint.Rgb(0, 0.6, 0)));
        }
        using (page.Rotated(30, 150, 150))
        using (page.Opacity(0.8))
        using (page.Blend(BlendMode.Screen))
        {
            var glow = new RadialGradient(150, 150, 0, 150, 150, 60, Stops(0, 1, 0.7, 0.5, 1, 0));
            using (page.SoftMask(glow))
            {
                page.DrawText("Glow", 120, 145, size: 24);
            }
        }
        Page second = doc.AddPage(200, 100);
        second.DrawShape(new Shape().Rect(0, 0, 200, 100), Fill(Paint.Rgb(1, 1, 0)));
        using (second.Blend(BlendMode.Difference))
        using (second.SoftMask(fade))
        {
            second.DrawShape(new Shape().Rect(0, 0, 200, 100), Fill(Paint.Gray(1)));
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
        var states = (PdfDictionary)reader.Resolve(resources.Get("ExtGState"));
        Assert.Equal(new[] { "GS1", "BM1", "BM2", "SM1", "SM2" }, states.Keys);
        Assert.Equal(new PdfName("Multiply"), ((PdfDictionary)states.Get("BM1")!).Get("BM"));
        Assert.Equal(new PdfName("Screen"), ((PdfDictionary)states.Get("BM2")!).Get("BM"));
        var mask = (PdfDictionary)((PdfDictionary)states.Get("SM1")!).Get("SMask")!;
        Assert.Equal(new PdfName("Luminosity"), mask.Get("S"));
        var group = (PdfStream)reader.Resolve(mask.Get("G"));
        Assert.Equal("/Sh1 sh\n", Encoding.Latin1.GetString(reader.DecodeStream(group)));
        Assert.Equal(PdfArray.Of(0, 0, 300, 300), group.Dictionary.Get("BBox"));
        Assert.Contains("Glow", reader.ExtractText(0));
    }

    [Fact]
    public void AreaIn()
    {
        Assert.Equal(new double[] { 0, -300, 200, 0 }, Page.AreaIn(new double[] { 0, 1, -1, 0, 0, 0 }, new double[] { 0, 0, 300, 200 }));
        Assert.Equal(new double[] { -5, -10, 45, 40 }, Page.AreaIn(new double[] { 2, 0, 0, 2, 10, 20 }, new double[] { 0, 0, 100, 100 }));
    }

    [Fact]
    public void Checks()
    {
        Page page = new Document().AddPage();
        Assert.Throws<ArgumentException>(() => page.Blend((BlendMode)99));
        Assert.Throws<ArgumentNullException>(() => page.SoftMask(null!));
        Assert.Contains("gray", Assert.Throws<ArgumentException>(() => page.SoftMask(new LinearGradient(0, 0, 1, 0,
            new[] { new Gradient.Stop(0, Paint.Rgb(1, 0, 0)), new Gradient.Stop(1, Paint.Rgb(0, 0, 1)) }))).Message);
        GraphicsScope scope = page.Blend(BlendMode.Screen);
        GraphicsScope inner = page.SoftMask(new LinearGradient(0, 0, 1, 0, Stops(0, 0, 1, 1)));
        Assert.Throws<InvalidOperationException>(() => scope.Dispose());
        inner.Dispose();
        scope.Dispose();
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
        var fade = new LinearGradient(0, 0, 200, 0, Stops(0, 0, 1, 1));
        using (page.SoftMask(fade))
        using (page.Blend(BlendMode.Darken))
        {
            page.DrawShape(new Shape().Rect(0, 0, 200, 200), Fill(Paint.Rgb(0, 0, 1)));
        }
        using (page.Under.SoftMask(fade))
        {
            page.Under.DrawText("Under", 10, 10);
        }
        var reader = new PdfReader(editor.ToBytes(incremental));
        var xobjects = (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))).Get("XObject"));
        int masks = 0;
        foreach (string key in xobjects.Keys)
        {
            var form = (PdfStream)reader.Resolve(xobjects.Get(key));
            if (((PdfDictionary)form.Dictionary.Get("Resources")!).Get("ExtGState") is PdfDictionary states)
            {
                var group = (PdfStream)reader.Resolve(((PdfDictionary)((PdfDictionary)states.Get("SM1")!).Get("SMask")!).Get("G"));
                Assert.Equal(PdfArray.Of(0, 0, 200, 200), group.Dictionary.Get("BBox"));
                masks++;
            }
        }
        Assert.Equal(2, masks);
        Assert.Equal("Under", reader.ExtractText(0));
    }
}
