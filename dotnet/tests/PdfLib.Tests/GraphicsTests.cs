using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class GraphicsTests
{
    // The sample drawn the same way in the Python and Java suites.
    private const string GraphicsSha256 = "560115a3f5417a2e14500af0f39658f3ff394954e84b2abd09ccf2ad3fc883b4";

    private static byte[] Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage(400, 300);
        page.DrawLine(10, 10, 390, 10, new ShapeStyle
        {
            Stroke = new Color(1, 0, 0), LineWidth = 2, Dash = new[] { 6.0, 3 }, DashPhase = 1, Cap = LineCap.Round,
        });
        page.DrawRect(20, 20, 100, 60, 8, new ShapeStyle
        {
            Stroke = new Color(0, 0, 1), Fill = Paint.Gray(0.9), LineWidth = 1.5, Join = LineJoin.Round,
        });
        page.DrawCircle(200, 150, 40, new ShapeStyle { Stroke = null, Fill = Paint.Cmyk(0, 0.5, 1, 0) });
        page.DrawEllipse(260, 100, 120, 60, new ShapeStyle { Stroke = Paint.Gray(0.2), LineWidth = 3, Dash = new[] { 1.0, 2 } });
        page.DrawPolygon(new ShapeStyle { Fill = new Color(0, 1, 0), Join = LineJoin.Bevel }, 20, 200, 80, 280, 140, 200);
        page.DrawPolyline(new ShapeStyle
        {
            Stroke = new Color(0.5, 0, 0.5), LineWidth = 4, Cap = LineCap.Square, Join = LineJoin.Miter,
        }, 160, 200, 200, 280, 240, 200, 280, 280);
        Shape star = new Shape().MoveTo(320, 210).LineTo(350, 290).LineTo(380, 210).LineTo(310, 260)
            .LineTo(390, 260).Close();
        page.DrawShape(star, new ShapeStyle { Stroke = null, Fill = new Color(1, 0.8, 0), EvenOdd = true });
        using (page.Opacity(0.4))
        {
            using (page.Rotated(30, 200, 150))
            {
                page.DrawText("Graphics", 150, 150, "Helvetica", 24, Paint.Cmyk(0.1, 0.2, 0.3, 0.4));
            }
        }
        using (page.Clip(new Shape().Rect(20, 100, 60, 60).Circle(50, 130, 20), evenOdd: true))
        {
            page.DrawRect(0, 90, 120, 80, fill: new Color(1, 0, 1), noStroke: true);
        }
        using (page.Transform(1, 0, 0.3, 1, 0, 0))
        using (page.Rotated(90, 325, 45))
        {
            page.DrawRect(300, 20, 50, 50);
        }
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(GraphicsSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    [Fact]
    public void SampleContent()
    {
        var reader = new PdfReader(Sample());
        string text = Encoding.Latin1.GetString(reader.DecodeStream((PdfStream)reader.Resolve(reader.Pages[0].Get("Contents"))));
        Assert.Contains("[6 3] 1 d\n1 J\n1 0 0 RG\n10 10 m\n390 10 l\nS", text);
        Assert.Contains("0 0.5 1 0 k\n240 150 m\n240 172.09139 222.09139 190 200 190 c", text);
        Assert.Contains("\nW*\nn\n", text);
        Assert.Contains("/GS1 gs\n", text);
        Assert.Contains("0.866025 0.5 -0.5 0.866025 101.794919 -79.903811 cm", text);
        Assert.Contains("0 1 -1 0 370 -280 cm", text);
    }

    [Fact]
    public void PdfPigReadsTheSample()
    {
        using var pdf = UglyToad.PdfPig.PdfDocument.Open(Sample());
        var page = pdf.GetPage(1);
        Assert.Contains("Graphics", string.Concat(page.Letters.Select(l => l.Value)));
        Assert.NotEmpty(page.ExperimentalAccess.Paths);
    }

    [Fact]
    public void OpacityResources()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        foreach (double alpha in new[] { 0.5, 0.5, 1.0 })
        {
            using (page.Opacity(alpha))
            {
                page.DrawRect(0, 0, 1, 1);
            }
        }
        Assert.Equal(new[] { new KeyValuePair<string, double>("GS1", 0.5), new("GS2", 1.0) }, page.Opacities);
        var reader = new PdfReader(doc.ToBytes());
        var states = (PdfDictionary)((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))).Get("ExtGState")!;
        Assert.Equal(new PdfName("ExtGState"), ((PdfDictionary)states.Get("GS1")!).Get("Type"));
    }

    [Fact]
    public void BadArguments()
    {
        Page page = new Document().AddPage();
        Assert.Throws<ArgumentException>(() => Paint.Gray(1.5));
        Assert.Throws<ArgumentException>(() => Paint.Cmyk(0, 0, 0, -1));
        Assert.Throws<ArgumentException>(() => new ShapeStyle { Dash = new[] { 0.0, 0 } });
        Assert.Throws<ArgumentException>(() => new ShapeStyle { Dash = new[] { -1.0 } });
        Assert.Throws<ArgumentException>(() => new ShapeStyle { LineWidth = double.NaN });
        Assert.Throws<ArgumentException>(() => page.DrawShape(new Shape()));
        Assert.Throws<ArgumentException>(() => page.Opacity(1.5));
        Assert.Throws<ArgumentException>(() => page.Transform(1, 2, 2, 4, 0, 0));
        Assert.Throws<ArgumentException>(() => page.Rotated(double.PositiveInfinity));
        Assert.Throws<ArgumentException>(() => page.Clip(new Shape()));
        Assert.Throws<InvalidOperationException>(() => new Shape().LineTo(1, 1));
        Assert.Throws<InvalidOperationException>(() => new Shape().Rect(0, 0, 1, 1).LineTo(2, 2));
        Assert.Throws<ArgumentException>(() => new Shape().MoveTo(double.NaN, 0));
        Assert.Throws<ArgumentException>(() => new Shape().Polygon(0, 0));
        Assert.Throws<ArgumentException>(() => new Shape().Circle(0, 0, -1));
        Assert.False(new Shape().Rect(0, 0, 10, 10).IsEmpty);
    }

    [Fact]
    public void ScopesCloseInOrder()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        GraphicsScope outer = page.Opacity(0.5);
        GraphicsScope inner = page.Rotated(10);
        Assert.Throws<InvalidOperationException>(() => outer.Dispose());
        inner.Dispose();
        inner.Dispose(); // closing twice does nothing
        var e = Assert.Throws<InvalidOperationException>(() => doc.ToBytes());
        Assert.Contains("still open on a page", e.Message);
        outer.Dispose();
        doc.ToBytes();
    }

    [Fact]
    public void PdfaDoesNotAllowCmyk()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var doc = new Document { PdfA = "2b" };
        Page page = doc.AddPage();
        page.DrawText("Hello", 10, 10, font, 12, Paint.Gray(0.5));
        using (page.Opacity(0.5))
        {
            page.DrawCircle(50, 50, 10, new ShapeStyle { Fill = new Color(1, 0, 0) });
        }
        doc.ToBytes();
        page.DrawRect(0, 0, 10, 10, Paint.Cmyk(0, 0, 0, 1));
        var e = Assert.Throws<InvalidOperationException>(() => doc.ToBytes());
        Assert.Contains("CMYK", e.Message);
    }

    [Fact]
    public void EditorDrawsWithOpacity()
    {
        var doc = new Document();
        doc.AddPage().DrawText("Hello", 72, 720);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        EditPage page = editor.Page(0);
        using (page.Opacity(0.25))
        using (page.Rotated(45, 300, 400))
        {
            page.DrawText("DRAFT", 200, 400, "Helvetica", 80, new Color(1, 0, 0));
        }
        page.Under.DrawCircle(100, 100, 50, new ShapeStyle { Stroke = null, Fill = Paint.Gray(0.9) });
        var reader = new PdfReader(editor.ToBytes());
        var xobjects = (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))).Get("XObject"));
        var over = (PdfStream)reader.Resolve(xobjects.Get("Over1"));
        var states = (PdfDictionary)((PdfDictionary)reader.Resolve(over.Dictionary.Get("Resources"))).Get("ExtGState")!;
        Assert.Equal(0.25, ((PdfReal)((PdfDictionary)states.Get("GS1")!).Get("ca")!).Value, 9);
        Assert.Contains("DRAFT", reader.ExtractText(0));
    }
}
