using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class HtmlRtlTests
{
    /// <summary>testdata/rtl.html laid out the same way in the Python and Java suites.</summary>
    private const string Sha = "15788828d8038aba35948f65e4bbc26f113ef87e74ec3c3b44f146dd6bfde731";
    private const string TaggedSha = "0c0aaa83c273c4644ff50f8397d6d9a93c7fc2ed86d2be2beb047d821069eb3f";

    private static string Sample(bool tagged)
    {
        var doc = new Document { Tagged = tagged };
        doc.AddHtml(File.ReadAllText(TestData("rtl.html")), new HtmlOptions
        {
            BaseDirectory = Path.GetDirectoryName(TestData("rtl.html")), PageSize = new PageSize(420, 595),
        }.SetMargins(36, 36, 36, 36).AddFont("Complex", TrueTypeFont.Open(TestData("font-complex.ttf"))));
        return Convert.ToHexString(SHA256.HashData(doc.ToBytes())).ToLowerInvariant();
    }

    /// <summary>The text drawn on one line, from left to right.</summary>
    private static List<TextChunk> Chunks(string html)
    {
        var doc = new Document();
        doc.AddHtml(html);
        return new PdfReader(doc.ToBytes()).ExtractChunks(0).Where(c => c.Text.Trim().Length > 0).OrderBy(c => c.X).ToList();
    }

    private static string Seen(string html) => string.Concat(Chunks(html).Select(c => c.Text)).Replace(" ", "");

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(Sha, Sample(false));
        Assert.Equal(TaggedSha, Sample(true));
    }

    [Theory]
    [InlineData("<p dir=\"rtl\">one <b>two</b> 3.</p>", ".onetwo3")]
    [InlineData("<p dir=\"rtl\"><bdi>one!</bdi> <bdi>two</bdi></p>", "twoone!")]
    [InlineData("<p><bdo dir=\"rtl\">abc</bdo> d</p>", "cbad")]
    [InlineData("<p dir=\"rtl\"><span dir=\"ltr\">a.</span><span dir=\"ltr\">b.</span></p>", "b.a.")]
    [InlineData("<p style=\"unicode-bidi: bidi-override; direction: rtl\">abcd</p>", "dcba")]
    [InlineData("<p dir=\"rtl\">(a)</p>", "(a)")]
    [InlineData("<p>a&lrm;b&zwj;c</p>", "abc")]
    [InlineData("<table dir=\"rtl\"><tr><td>first<td>second</table>", "secondfirst")]
    public void Order(string html, string expected) => Assert.Equal(expected, Seen(html));

    [Fact]
    public void Alignment()
    {
        const double right = 595.28 - 54;
        const string line = "style=\"font-family: Courier; font-size: 10pt\"";
        Assert.Equal(54, Chunks($"<p {line}>abc</p>")[0].X, 2);
        Assert.Equal(right - 18, Chunks($"<p dir=rtl {line}>abc</p>")[0].X, 0.02);
        List<TextChunk> list = Chunks($"<ol dir=rtl {line}><li>abc</ol>");
        Assert.Equal("abc", list[0].Text);
        Assert.Equal(right - 30 - 18, list[0].X, 0.02);
        Assert.Equal(".1", list[1].Text);
    }

    [Fact]
    public void TablesFromRightToLeft()
    {
        var doc = new Document();
        var table = new Table(1, 3) { Rtl = true };
        table.AddRow("one", "two");
        doc.AddTable(table, 100, 700, 200);
        foreach (TextChunk c in new PdfReader(doc.ToBytes()).ExtractChunks(0))
        {
            Assert.Equal(c.Text == "one" ? 254 : 104, c.X, 0.02);
        }
    }
}
