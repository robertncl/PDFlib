using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Borders, padding and backgrounds of blocks in HTML.</summary>
public class HtmlBoxesTests
{
    /// <summary>testdata/boxes.html laid out the same way in the Python and Java suites.</summary>
    private const string BoxesSha256 = "556a720917d781cfa4d76d3a008876175e486c29211ef368ee42aba65702749d";
    private const string BoxesTaggedSha256 = "27db68867c3ce1ccd97de874eb679b5c4bc0882ba3f8ab4b38f00d7137210586";

    private static readonly string Data = Path.GetDirectoryName(TestData("boxes.html"))!;

    private static string Repeat(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Sample(bool tagged)
    {
        var doc = new Document { Tagged = tagged };
        doc.AddHtml(File.ReadAllText(Path.Combine(Data, "boxes.html")), new HtmlOptions
        {
            PageSize = new PageSize(420, 595), Size = 11, BaseDirectory = Data,
        }.SetMargins(36).AddFont("Complex", TrueTypeFont.Open(Path.Combine(Data, "font-complex.ttf"))));
        return Convert.ToHexString(SHA256.HashData(doc.ToBytes())).ToLowerInvariant();
    }

    private static Document Render(string html, bool tagged = false)
    {
        var doc = new Document { Tagged = tagged };
        doc.AddHtml(html, new HtmlOptions { PageSize = new PageSize(300, 300), Size = 10, Font = "Courier" }.SetMargins(50));
        return doc;
    }

    /// <summary>The lines of each page's content.</summary>
    private static List<string[]> Drawn(string html, bool tagged = false) =>
        Render(html, tagged).Pages.Select(page => Encoding.Latin1.GetString(page.Content.Data).Split('\n')).ToList();

    private static string[] Block(string style) => Drawn($"<div style=\"{style}\">x</div>")[0];

    /// <summary>Where a piece of text starts: x, and y from the top of the page.</summary>
    private static (double X, double Y) Place(string html, string text)
    {
        var chunk = new PdfReader(Render(html).ToBytes()).ExtractChunks(0).First(c => c.Text.Trim() == text);
        return (Math.Round(chunk.X, 1), 300 - chunk.Y);
    }

    private static double Below(string html, string a, string b) => Math.Round(Place(html, b).Y - Place(html, a).Y, 1);

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(BoxesSha256, Sample(false));
        Assert.Equal(BoxesTaggedSha256, Sample(true));
    }

    [Fact]
    public void BorderAndPadding()
    {
        const string html = "<div>a</div><div style=\"border: 4pt solid; padding: 6pt 8pt\">b</div><div>c</div>";
        Assert.Equal(62, Place(html, "b").X);
        Assert.Equal(22, Below(html, "a", "b"));
        Assert.Equal(50, Place(html, "c").X);
        Assert.Equal(22, Below(html, "b", "c"));
        // The background and a ring, before the text.
        Assert.Equal(new[] { "q", "0 0 1 rg", "50 218 200 32 re", "f", "1 0 0 rg", "50 218 200 32 re", "54 222 192 24 re", "f*" },
            Block("border: 4pt solid #f00; padding: 6pt 8pt; background: #00f")[..8]);
    }

    [Theory]
    [InlineData("background: #eee", 32, 64)]
    [InlineData("border: 1pt solid", 33, 71)]
    [InlineData("padding: 1pt", 33, 71)]
    [InlineData("overflow: hidden", 32, 69)]
    public void MarginsCollapseThroughBackgroundsOnly(string style, double b, double c)
    {
        string html = $"a<div style=\"{style}\"><p style=\"margin: 20pt 0\">b</p></div><p style=\"margin: 5pt 0\">c</p>";
        Assert.Equal(b, Below(html, "a", "b"));
        Assert.Equal(c, Below(html, "a", "c"));
    }

    [Theory]
    [InlineData("width: 100pt; margin: 0 auto", 100)]
    [InlineData("width: 50%; margin-left: auto", 150)]
    [InlineData("max-width: 100pt; margin: auto", 100)]
    [InlineData("width: 10pt; min-width: 100pt; margin: auto", 100)]
    [InlineData("width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto", 140)]
    [InlineData("width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto; box-sizing: border-box", 160)]
    [InlineData("width: 1000pt; margin: auto", 50)]
    public void Widths(string style, double x) => Assert.Equal(x, Place($"<div style=\"{style}\">b</div>", "b").X);

    [Fact]
    public void RightToLeft()
    {
        Assert.Equal(150, Place("<div dir=\"rtl\"><div dir=\"ltr\" style=\"width: 100pt\">b</div></div>", "b").X);
        Assert.Equal(234, Place("<div dir=\"rtl\" style=\"border-inline-start: 10pt solid\">b</div>", "b").X);
    }

    [Theory]
    [InlineData("height: 40pt", 40)]
    [InlineData("min-height: 40pt", 40)]
    [InlineData("height: 5pt", 12)]
    [InlineData("height: 40pt; padding: 3pt", 46)]
    [InlineData("height: 40pt; padding: 3pt; box-sizing: border-box", 40)]
    public void Heights(string style, double height) =>
        Assert.Equal(12 + height, Below($"<div>a</div><div style=\"{style}\">b</div><div>c</div>", "a", "c"));

    [Fact]
    public void PageBreaks()
    {
        var pages = Drawn("<div style=\"border: 4pt solid #f00; background: #00f\">" + Repeat("x<br>", 29)
            + "x</div><p>after</p>");
        Assert.Equal(new[] { 16, 15 }, pages.Select(page => page.Count(line => line.Contains("Tj"))));
        Assert.Equal("50 50 200 200 re", pages[0][2]);
        Assert.Equal("50 78 200 172 re", pages[1][2]);
        Assert.All(pages, page => Assert.Equal(4, page.Count(line => line == "f"))); // the background and three borders
    }

    [Theory]
    [InlineData("border: 3pt double #f00", "f*", 2)]
    [InlineData("border: 3pt dashed #f00", "S", 4)]
    [InlineData("border: 3pt dashed #f00; border-radius: 9pt", "S", 1)]
    [InlineData("border: 3pt groove #f00", "f*", 1)]
    [InlineData("border: solid; border-color: #f00 #0f0 #00f #fff", "f", 4)]
    public void KindsOfBorders(string style, string painting, int count) =>
        Assert.Equal(count, Block(style).Count(line => line == painting));

    [Theory]
    [InlineData("border: 0")]
    [InlineData("border: none")]
    [InlineData("border: hidden 3pt")]
    [InlineData("border-width: 3pt")]
    [InlineData("border: 3pt solid transparent")]
    [InlineData("border: 3pt solid nocolor")]
    [InlineData("border: -3pt solid")]
    [InlineData("border: 1 2 3 4 5")]
    [InlineData("border-radius: 3pt")]
    [InlineData("background: #f000")]
    [InlineData("background: #ff000000")]
    [InlineData("background: rgba(1, 2, 3, 0)")]
    public void NothingDrawn(string style) => Assert.DoesNotContain(Block(style), line => line is "f" or "f*" or "S");

    [Theory]
    [InlineData("rgba(255, 0, 0, .5)", "1 0.5 0.5 rg")]
    [InlineData("rgb(100% 0% 0% / 50%)", "1 0.5 0.5 rg")]
    [InlineData("rgb(0, 0, 255)", "0 0 1 rg")]
    [InlineData("#f00f", "1 0 0 rg")]
    [InlineData("#ff0000ff", "1 0 0 rg")]
    public void Colors(string color, string fill)
    {
        Assert.Equal(fill, Block("background: " + color)[1]);
        Assert.Contains(fill, Block($"border: 1pt solid {color}"));
    }

    [Fact]
    public void RulesAndTags()
    {
        Assert.Contains("S", Drawn("<hr>")[0]);
        Assert.Equal(Drawn("<hr>")[0], Drawn("<hr align=\"left\">")[0]);
        Assert.Contains("100 246 100 4 re",
            Drawn("<hr width=\"50%\" style=\"margin: 0 auto; height: 4pt; background: red\">")[0]);
        string[] page = Drawn("<div style=\"border: 4pt solid; background: #eee\">b</div>", tagged: true)[0];
        Assert.Equal("/Artifact BMC", page[0]);
        Assert.True(Array.IndexOf(page, "EMC") < Array.IndexOf(page, "BT"));
    }

    [Fact]
    public void LargeInput()
    {
        var watch = System.Diagnostics.Stopwatch.StartNew();
        Render(Repeat("<div style=\"border: 1px solid; padding: 1px\">", 190) + Repeat("x ", 3000));
        Render(Repeat("<div style=\"border: 1px solid; background: #eee; margin: 3px\">", 190) + Repeat("<p>x</p>", 300));
        Render(Repeat("<div style=\"border: 3px dashed; border-radius: 50%\"></div>", 5000));
        Render(Repeat("<div style=\"border: 99999px solid; padding: 99999px; margin: 99999px\">x</div>", 50));
        Render(Repeat("<div style=\"display: flex; border: 1px solid\">", 30) + Repeat("x ", 2000));
        Assert.True(watch.Elapsed.TotalSeconds < 60);
        foreach (string style in new[] { "border: 500pt solid", "padding: 500pt", "margin: 500pt" })
        {
            var (x, y) = Place($"<div style=\"{style}\">b</div>", "b");
            Assert.True(x is >= 50 and <= 250 && y is >= 50 and <= 250);
        }
    }
}
