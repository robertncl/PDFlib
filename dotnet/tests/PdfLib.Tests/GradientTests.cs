using System.Security.Cryptography;

namespace PdfLib.Tests;

public class GradientTests
{
    private const string SampleSha256 = "19015311ba6e94e2331fc5ecd20ce686753499add272b68816d3aeb43d4d5512";

    private static readonly Gradient.Stop[] Rainbow =
    {
        new(0, Paint.Rgb(1, 0, 0)), new(0.5, Paint.Rgb(0, 1, 0)), new(1, Paint.Rgb(0, 0, 1)),
    };

    /// <summary>Built the same way in the Python and Java suites.</summary>
    private static Document Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage(200, 200);
        var rainbow = new LinearGradient(0, 0, 200, 0, Rainbow);
        page.FillGradient(new Shape().Rect(0, 100, 200, 100), rainbow);
        page.FillGradient(new Shape().Circle(100, 50, 40), new RadialGradient(100, 50, 0, 100, 50, 40,
            new Gradient.Stop[] { new(0, Paint.Gray(1)), new(1, Paint.Gray(0)) }, extend: false));
        page.FillGradient(new Shape().Rect(10, 10, 30, 30), new LinearGradient(10, 10, 40, 40,
            new Gradient.Stop[] { new(0.25, Paint.Cmyk(0, 0, 0, 1)), new(0.75, Paint.Cmyk(1, 0, 0, 0)) }));
        using (page.Rotated(30, 150, 150))
        {
            page.FillGradient(new Shape().Rect(130, 130, 40, 40).Rect(140, 140, 20, 20), rainbow, evenOdd: true);
        }
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());

    [Fact]
    public void Shadings()
    {
        var reader = new PdfReader(Sample().ToBytes());
        var shadings = (PdfDictionary)((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))!).Get("Shading")!;
        Assert.Equal(new[] { "Sh1", "Sh2", "Sh3" }, shadings.Keys); // the rainbow is used twice, under one name
        var axial = (PdfDictionary)shadings.Get("Sh1")!;
        Assert.Equal(new PdfInteger(2), axial.Get("ShadingType"));
        var function = (PdfDictionary)axial.Get("Function")!;
        Assert.Equal(new PdfInteger(3), function.Get("FunctionType"));
        var cmyk = (PdfDictionary)shadings.Get("Sh3")!;
        Assert.Equal(new PdfName("DeviceCMYK"), cmyk.Get("ColorSpace"));
        Assert.Equal(PdfArray.Of(0.25, 0.75), ((PdfDictionary)cmyk.Get("Function")!).Get("Bounds"));
    }

    [Fact]
    public void BadGradients()
    {
        Assert.Throws<ArgumentException>(() => new LinearGradient(0, 0, 1, 1, new Gradient.Stop[] { new(0, Paint.Gray(1)) }));
        Assert.Throws<ArgumentException>(() => new LinearGradient(0, 0, 1, 1,
            new Gradient.Stop[] { new(0, Paint.Gray(1)), new(0, Paint.Gray(0)) }));
        Assert.Throws<ArgumentException>(() => new LinearGradient(0, 0, 1, 1,
            new Gradient.Stop[] { new(0, Paint.Gray(1)), new(1.5, Paint.Gray(0)) }));
        Assert.Throws<ArgumentException>(() => new LinearGradient(0, 0, 1, 1,
            new Gradient.Stop[] { new(0, Paint.Gray(1)), new(1, Paint.Rgb(1, 0, 0)) }));
        Assert.Throws<ArgumentException>(() => new LinearGradient(5, 5, 5, 5, Rainbow));
        Assert.Throws<ArgumentException>(() => new LinearGradient(0, 0, double.PositiveInfinity, 0, Rainbow));
        Assert.Throws<ArgumentException>(() => new RadialGradient(0, 0, 0, 0, 0, 0, Rainbow));
        Assert.Throws<ArgumentException>(() => new RadialGradient(0, 0, -1, 0, 0, 5, Rainbow));
        Page page = new Document().AddPage();
        Assert.Throws<ArgumentException>(() => page.FillGradient(new Shape(), new LinearGradient(0, 0, 1, 1, Rainbow)));
    }

    [Fact]
    public void EditorAndPdfa()
    {
        var doc = new Document();
        doc.AddPage(100, 100);
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Page(0).FillGradient(new Shape().Rect(0, 0, 100, 100), new LinearGradient(0, 0, 100, 0, Rainbow));
        var reader = new PdfReader(editor.ToBytes());
        var forms = (PdfDictionary)((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))!).Get("XObject")!;
        var form = (PdfStream)reader.Resolve(forms.Get("Over1"))!;
        var resources = (PdfDictionary)reader.Resolve(form.Dictionary.Get("Resources"))!;
        Assert.Equal(new[] { "Sh1" }, ((PdfDictionary)resources.Get("Shading")!).Keys);
        var pdfa = new Document { PdfA = "2B" };
        pdfa.AddPage().FillGradient(new Shape().Rect(0, 0, 10, 10), new LinearGradient(0, 0, 10, 0,
            new Gradient.Stop[] { new(0, Paint.Cmyk(0, 0, 0, 1)), new(1, Paint.Cmyk(0, 0, 0, 0)) }));
        Assert.Throws<InvalidOperationException>(() => pdfa.ToBytes());
    }
}
