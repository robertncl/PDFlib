using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Flex containers in HTML.</summary>
public class HtmlFlexTests
{
    /// <summary>testdata/flex.html laid out the same way in the Python and Java suites.</summary>
    private const string FlexSha256 = "f629763ccbd225bd68c13990cb2d05ee547affface51a65b89eb52587005548d";
    private const string FlexTaggedSha256 = "71ddebb08852e29bd25f68272b806618dc086640e0b733518d36e461d353c967";

    private static readonly string Data = Path.GetDirectoryName(TestData("flex.html"))!;

    /// <summary>200 by 200 points of room, in Courier: letters are 6 points wide.</summary>
    private static Document Render(string html)
    {
        var doc = new Document();
        doc.AddHtml(html, new HtmlOptions
        {
            PageSize = new PageSize(300, 300), Size = 10, Font = "Courier", BaseDirectory = Data,
        }.SetMargins(50, 50, 50, 50));
        return doc;
    }

    /// <summary>Where items a, b and c, of these styles, start in a row of 200 points.</summary>
    private static int[] Xs(string style, params string[] items)
    {
        var html = new StringBuilder($"<div style=\"display: flex; {style}\">");
        for (int i = 0; i < items.Length; i++)
        {
            html.Append($"<div style=\"{items[i]}\">{(char)('a' + i)}</div>");
        }
        var found = new int[items.Length];
        foreach (var chunk in new PdfReader(Render(html + "</div>").ToBytes()).ExtractChunks(0))
        {
            found[chunk.Text[0] - 'a'] = (int)Math.Round(chunk.X) - 50;
        }
        return found;
    }

    private static string Repeat(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static string Sample(bool tagged)
    {
        var doc = new Document { Tagged = tagged };
        doc.AddHtml(File.ReadAllText(Path.Combine(Data, "flex.html")), new HtmlOptions
        {
            PageSize = new PageSize(420, 595), Size = 11, BaseDirectory = Data,
        }.SetMargins(36, 36, 36, 36).AddFont("Complex", TrueTypeFont.Open(Path.Combine(Data, "font-complex.ttf"))));
        return Convert.ToHexString(SHA256.HashData(doc.ToBytes())).ToLowerInvariant();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(FlexSha256, Sample(false));
        Assert.Equal(FlexTaggedSha256, Sample(true));
    }

    [Fact]
    public void JustifyGrowAndShrink()
    {
        const string w = "width: 20pt"; // 140 points are left
        Assert.Equal(new[] { 0, 30, 60 }, Xs("gap: 10pt", w, w, w));
        Assert.Equal(new[] { 70, 90, 110 }, Xs("justify-content: center", w, w, w));
        Assert.Equal(new[] { 0, 90, 180 }, Xs("justify-content: space-between", w, w, w));
        Assert.Equal(new[] { 35, 90, 145 }, Xs("justify-content: space-evenly", w, w, w));
        Assert.Equal(new[] { 180, 160, 140 }, Xs("flex-direction: row-reverse", w, w, w));
        Assert.Equal(new[] { 0, 160, 180 }, Xs("", w, w + "; margin-left: auto", w));
        Assert.Equal(new[] { 20, 0, 40 }, Xs("", w, w + "; order: -1", w + "; order: 1"));
        Assert.Equal(new[] { 0, 50, 150 }, Xs("", "flex: 1", "flex: 2", "flex: 1"));
        Assert.Equal(new[] { 0, 148, 194 }, Xs("", "width: 200pt", "width: 200pt; flex-shrink: 3", ""));
        Assert.Equal(new[] { 0, 30, 115 }, Xs("", "flex: 1; max-width: 30pt", "flex: 1", "flex: 1"));
        Assert.Equal(new[] { 0, 0 }, Xs("", "flex: none; width: 150pt", "flex: none; width: 100pt"));
    }

    [Fact]
    public void Pages()
    {
        // A row that fits on a page is not split.
        Document doc = Render(Repeat("line<br>", 12)
            + "<div style=\"display: flex\"><div>A<br>a<br>a<br>a<br>a<br>a</div><div>b</div></div>");
        Assert.Equal(2, doc.Pages.Count);
        Assert.DoesNotContain("A", new PdfReader(doc.ToBytes()).ExtractText(0));
        // The items of one that does not go on side by side, a table too.
        string text = string.Concat(Enumerable.Range(0, 40).Select(i => $"<div>{i}</div>"));
        string rows = string.Concat(Enumerable.Range(0, 20).Select(i => $"<tr><td>r{i}"));
        doc = Render($"<div style=\"display: flex\"><div style=\"flex: 1\">{text}</div><table style=\"flex: 1\">{rows}</table></div>end");
        Assert.Equal(3, doc.Pages.Count);
        var reader = new PdfReader(doc.ToBytes());
        Assert.Contains("r19", reader.ExtractText(1));
        Assert.Contains("end", reader.ExtractText(2));
    }

    [Fact]
    public void LargeInput()
    {
        foreach (string html in new[]
        {
            Repeat("<div style=\"display: flex; flex: 1\">", 190) + Repeat("x ", 5000),
            "<div style=\"display: flex\">"
                + Repeat("<div style=\"flex: 1 1 0; min-width: 0; max-width: 0.001px\"></div>", 5000),
            Repeat("<div style=\"display: flex\"><div>a</div><div style=\"flex: 1\">", 100) + Repeat("<p>word word</p>", 1000),
        })
        {
            var watch = Stopwatch.StartNew();
            Render(html);
            Assert.True(watch.Elapsed < TimeSpan.FromSeconds(20));
        }
    }
}
