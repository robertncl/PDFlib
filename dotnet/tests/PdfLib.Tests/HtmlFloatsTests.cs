using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Floats in HTML.</summary>
public class HtmlFloatsTests
{
    /// <summary>testdata/floats.html laid out the same way in the Python and Java suites.</summary>
    private const string FloatsSha256 = "281707ea72834b588ec4f2a726b7ec437ec86eb428627dccd420c192397c4762";
    private const string FloatsTaggedSha256 = "9b3f779225fcdc880dd6b0d0646b4783acb63c796b9a122ce16e9d033edcddd2";

    private static readonly string Data = Path.GetDirectoryName(TestData("floats.html"))!;

    /// <summary>60 by 60 points.</summary>
    private const string Image = "<img src=\"gray.jpg\" width=\"80\" height=\"80\" alt=\"\" style=\"float: left\">";

    private static Document Render(string html)
    {
        var doc = new Document();
        doc.AddHtml(html, new HtmlOptions
        {
            PageSize = new PageSize(300, 300), Size = 10, Font = "Courier", BaseDirectory = Data,
        }.SetMargins(50, 50, 50, 50));
        return doc;
    }

    private static double X(string html, string text) =>
        Math.Round(new PdfReader(Render(html).ToBytes()).ExtractChunks(0).First(c => c.Text.Trim() == text).X, 1);

    private static string Repeat(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Sample(bool tagged)
    {
        var doc = new Document { Tagged = tagged };
        doc.AddHtml(File.ReadAllText(Path.Combine(Data, "floats.html")), new HtmlOptions
        {
            PageSize = new PageSize(420, 595), Size = 11, BaseDirectory = Data,
        }.SetMargins(36, 36, 36, 36).AddFont("Complex", TrueTypeFont.Open(Path.Combine(Data, "font-complex.ttf"))));
        return Convert.ToHexString(SHA256.HashData(doc.ToBytes())).ToLowerInvariant();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(FloatsSha256, Sample(false));
        Assert.Equal(FloatsTaggedSha256, Sample(true));
    }

    [Fact]
    public void SidesClearAndColumns()
    {
        const string sides = "<div><span style=\"float: left\">L</span><span style=\"float: right\">R</span>text"
            + "<br clear=\"all\">below</div>";
        Assert.Equal(50, X(sides, "L"));
        Assert.Equal(244, X(sides, "R"));
        Assert.Equal(56, X(sides, "text"));
        Assert.Equal(50, X(sides, "below"));
        Assert.Equal(50, X("<div>" + Image + "</div><p style=\"clear: left\">after</p>", "after"));
        Assert.Equal(150, X("<div style=\"float: left; width: 50%\">one</div>"
            + "<div style=\"float: left; width: 50%\">two</div>", "two"));
        Assert.Equal(113, X(Image + "<table><tr><td>cell</td></tr></table>", "cell"));
        Assert.Equal(53, X(Image + "<table width=\"250\"><tr><td>cell</td></tr></table>", "cell"));
    }

    [Fact]
    public void Pages()
    {
        // A float that does not fit starts a page, and the line it is in goes with it.
        Document doc = Render("<div>" + Repeat("line<br>", 12) + "here " + Image + " and on</div>");
        Assert.Equal(2, doc.Pages.Count);
        Assert.DoesNotContain("here", new PdfReader(doc.ToBytes()).ExtractText(0));
        // One that is higher than a page is a block, on as many pages as it needs.
        doc = Render("<div style=\"float: right; width: 50%\">" + Repeat("line<br>", 40) + "end</div><p>after</p>");
        Assert.Equal(3, doc.Pages.Count);
        Assert.Contains("after", new PdfReader(doc.ToBytes()).ExtractText(2));
    }

    [Fact]
    public void DrawnOverBackgrounds()
    {
        Document doc = Render("<div style=\"background: #00f\"><div style=\"float: left; background: #f00\">x</div>"
            + "<p>a</p><p>b</p></div>");
        string data = Encoding.Latin1.GetString(doc.Pages[0].Content.Data);
        string before = data[..data.IndexOf("1 0 0 rg", StringComparison.Ordinal)];
        Assert.Equal(3, before.Split("0 0 1 rg").Length); // the strips beside it
    }

    [Fact]
    public void LargeInput()
    {
        var watch = System.Diagnostics.Stopwatch.StartNew();
        Render(Repeat("<div style=\"float: left\">", 190) + Repeat("x ", 1000));
        Render(Repeat("<div style=\"float: left; width: 90%\">", 190) + Repeat("x ", 5000));
        Render(Repeat(Image, 2000));
        Render(Image + new string('\u0628', 20000));
        Render("<p>" + Repeat("word <span style=\"float: right\">f</span> ", 2000));
        Render("<table width=\"4\"><tr><td>x</td></tr></table>"); // used to be refused
        Assert.True(watch.Elapsed.TotalSeconds < 60);
    }
}
