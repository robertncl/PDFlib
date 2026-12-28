using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class SvgTests
{
    /// <summary>The same bytes in the Python and Java suites.</summary>
    private const string SamplesSha256 = "67142fd217cee8cdf845a1b5e36f02ad7463dc2812789285c6bbab41dc8138aa";

    private static readonly string[] Names = { "basics", "paths", "viewports", "paint", "images", "text" };

    private static string Sample(string name) => TestData(Path.Combine("svg", name + ".svg"));

    private static byte[] SamplesDocument()
    {
        var doc = new Document();
        foreach (string name in Names)
        {
            Svg svg = Svg.Open(Sample(name));
            Page page = doc.AddPage(svg.Width + 72, svg.Height + 72);
            page.DrawSvg(svg, 36, 36);
        }
        Page last = doc.AddPage();
        last.DrawSvg(Svg.Open(Sample("basics")), 72, 400, width: 300);
        last.DrawSvg(Svg.Open(Sample("viewports")), 72, 100, width: 200, height: 200);
        return doc.ToBytes();
    }

    [Fact]
    public void SamplesAreIdenticalAcrossLanguages()
    {
        Assert.Equal(SamplesSha256, Convert.ToHexString(SHA256.HashData(SamplesDocument())).ToLowerInvariant());
    }

    [Fact]
    public void SizeAndText()
    {
        Svg svg = Svg.Open(Sample("basics"));
        Assert.Equal((150.0, 90.0), (svg.Width, svg.Height)); // 200 × 120 CSS pixels
        Assert.Equal((30.0, 15.0), (new Svg("<svg viewBox=\"0 0 40 20\"/>").Width, new Svg("<svg viewBox=\"0 0 40 20\"/>").Height));
        Assert.Equal(72.0, new Svg("<svg width=\"2in\" viewBox=\"0 0 40 20\"/>").Height);
        Assert.Equal((225.0, 112.5), (new Svg("<svg/>").Width, new Svg("<svg/>").Height)); // 300 × 150
        var reader = new PdfReader(SamplesDocument());
        string text = reader.ExtractText(0);
        Assert.Contains("Hello", text);
        Assert.Contains("SVG", text);
        Assert.Contains("&lol;", text); // the DTD's entity is not expanded
        Assert.Contains("middle, serif", reader.ExtractText(5));
    }

    [Fact]
    public void DrawsOnEditedPages()
    {
        var doc = new Document();
        doc.AddPage();
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Page(0).DrawSvg(Svg.Open(Sample("paint")), 100, 100, height: 144);
        var output = new PdfReader(editor.ToBytes());
        Assert.NotNull(output.Pages[0].Get("Resources"));
    }

    [Fact]
    public void BadDocuments()
    {
        foreach (var (text, message) in new[]
        {
            ("<svg><g></svg>", "not well-formed"),
            ("<svg", "not well-formed"),
            ("<html/>", "not <svg>"),
            ("", "no document element"),
            ("<svg/><svg/>", "more than one document element"),
            ("<svg a=1/>", "unquoted"),
        })
        {
            Assert.Contains(message, Assert.ThrowsAny<ArgumentException>(() => new Svg(text)).Message);
        }
        _ = new Svg("<svg width='0'/>"); // a zero width is ignored, as if it were not given
        Assert.Contains("UTF-8", Assert.ThrowsAny<ArgumentException>(() => new Svg(B("<svg>\u00ff</svg>"))).Message);
        Assert.Contains("encoding", Assert.ThrowsAny<ArgumentException>(
            () => new Svg(B("<?xml version=\"1.0\" encoding=\"Shift_JIS\"?><svg/>"))).Message);
        Assert.Equal(7.5, new Svg(B("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><svg width=\"10\" height=\"10\"/>")).Width);
        string deep = "<svg>" + string.Concat(Enumerable.Repeat("<g>", 200)) + string.Concat(Enumerable.Repeat("</g>", 200)) + "</svg>";
        Assert.Contains("deep", Assert.ThrowsAny<ArgumentException>(() => new Svg(deep)).Message);
        Assert.Contains("positive", Assert.ThrowsAny<ArgumentException>(
            () => new Document().AddPage().DrawSvg(new Svg("<svg/>"), 0, 0, width: -1)).Message);
        Assert.Throws<ArgumentNullException>(() => new Document().AddPage().DrawSvg(null!, 0, 0));
    }

    [Fact]
    public void UseCannotRunAway()
    {
        // Ten levels of ten uses each would draw 10^10 rectangles.
        var parts = new StringBuilder("<svg xmlns:x=\"http://www.w3.org/1999/xlink\"><defs><rect id=\"l0\" width=\"1\" height=\"1\"/>");
        for (int level = 1; level <= 10; level++)
        {
            parts.Append($"<g id=\"l{level}\">");
            parts.Append(string.Concat(Enumerable.Repeat($"<use x:href=\"#l{level - 1}\"/>", 10)));
            parts.Append("</g>");
        }
        parts.Append("</defs><use href=\"#l10\"/></svg>");
        Assert.Contains(Svg.MaxWork.ToString(), Assert.ThrowsAny<ArgumentException>(() => new Svg(parts.ToString())).Message);
        // Many rules that each match many elements.
        string bomb = "<svg><style>" + string.Concat(Enumerable.Repeat(".a{fill:red}", 20000)) + "</style>"
            + string.Concat(Enumerable.Repeat("<rect class=\"a\" width=\"1\" height=\"1\"/>", 20000)) + "</svg>";
        Assert.Contains(Svg.MaxWork.ToString(), Assert.ThrowsAny<ArgumentException>(() => new Svg(bomb)).Message);
        // A use of itself or of a group it is in draws nothing; one of another, in turn, stops at a depth.
        const string looping = "<svg><g id=\"a\"><rect width=\"5\" height=\"5\"/><use href=\"#a\"/></g><use id=\"u\" href=\"#u\"/>"
            + "<g id=\"b\"><use href=\"#c\"/></g><g id=\"c\"><use href=\"#b\"/><rect width=\"1\" height=\"1\"/></g></svg>";
        Page page = new Document().AddPage();
        page.DrawSvg(new Svg(looping), 0, 0);
        string content = Encoding.Latin1.GetString(page.Content.Data);
        Assert.True(content.Split(" re").Length + content.Split(" m").Length - 2 < 200);
    }

    [Fact]
    public void PathsAndValues()
    {
        const string beforeArc = "M10 10 20 20h5v5zl1 1 m0 0 c1 1 2 2 3 3s4 4 5 5q1 1 2 2t3 3";
        List<Svg.Seg> path = Svg.PathData(beforeArc + "a5 5 0 0 1 10 0 L x"); // stops at the error
        List<Svg.Seg> before = Svg.PathData(beforeArc);
        Assert.Equal('M', path[0].Kind);
        Assert.Equal(new double[] { 10, 10 }, path[0].Pts);
        Assert.Equal(new double[] { 20, 20 }, path[1].Pts);
        Assert.Contains(path, s => s.Kind == 'Z');
        double[] start = before[^1].Pts;
        double[] end = path[^1].Pts;
        Assert.Equal(start[^2] + 10, end[^2]);
        Assert.Equal(start[^1], end[^1]);
        Assert.Equal(before.Count + 2, path.Count);
        Assert.Empty(Svg.PathData("L 1 1")); // a path starts with a moveto
        List<Svg.Seg> packed = Svg.PathData("M0 0 A10 10 0 1100 20");
        List<Svg.Seg> spaced = Svg.PathData("M0 0 A10 10 0 1 1 0 20");
        Assert.Equal(spaced.Select(s => s.Pts), packed.Select(s => s.Pts));
        Assert.Equal(new[] { 0x66 / 255.0, 0x33 / 255.0, 0x99 / 255.0, 1.0 }, Svg.ParseColor("rebeccapurple"));
        Assert.Equal(Svg.ParseColor("#aabbcc"), Svg.ParseColor("#abc"));
        Assert.Equal(0x88 / 255.0, Svg.ParseColor("#0f08")![3]);
        Assert.Equal(new[] { 1.0, 0.0, 0.5, 1.0 }, Svg.ParseColor("rgb(100%, 0%, 50%)"));
        Assert.Equal(new[] { 0.0, 1.0, 0.0, 1.0 }, Svg.ParseColor("hsl(120, 100%, 50%)"));
        Assert.Null(Svg.ParseColor("bogus"));
        Assert.Null(Svg.ParseColor("#12"));
        Assert.Equal(new double[] { 2, 0, 0, 2, 10, 0 }, Svg.ParseTransform("translate(10) scale(2)"));
        Assert.Equal(new double[] { 0, 1, -1, 0, 0, 0 }, Svg.ParseTransform("rotate(90)"));
        Assert.Null(Svg.ParseTransform("skewX(90)"));
        Assert.Null(Svg.ParseTransform("scale("));
        // Arcs too large or too small to work out are lines.
        Assert.Equal('L', Svg.PathData("M0 0 A1e-300 1e-300 0 0 1 10 0")[1].Kind);
        Assert.Equal('L', Svg.PathData("M-1e308 0 A1 1 0 0 1 1e308 0")[1].Kind);
    }

    [Fact]
    public void LongTextsAreQuick()
    {
        static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

        var watch = System.Diagnostics.Stopwatch.StartNew();
        _ = new Svg("<svg a=\"" + new string('&', 1_500_000) + "\"/>"); // nothing is a reference, and none ends
        _ = new Svg("<svg>" + Times("<!x>", 500_000) + "</svg>");
        // An element with many classes, tried against many rules; and one rule that wants many of many elements.
        string names = string.Join(" ", Enumerable.Range(0, 40_000).Select(i => $"a{i}"));
        _ = new Svg($"<svg><style>{Times(".a0.z{fill:red}", 2000)}</style><g class=\"{names}\"/></svg>");
        string many = $"<svg><style>{Times(".a", 200_000)}{{fill:red}}</style>{Times("<g class='a'/>", 1000)}</svg>";
        Assert.Contains(Svg.MaxWork.ToString(), Assert.ThrowsAny<ArgumentException>(() => new Svg(many)).Message);
        Assert.True(watch.Elapsed.TotalSeconds < 10);
        // References are still found where they end: at most 11 characters after the ampersand.
        Assert.Equal("A<A&#00000000065;&;&x<>", Svg.Entities("&#x000041;&lt;&#0000000065;&#00000000065;&;&x<>"));
    }
}
