using System.Security.Cryptography;
using UglyToad.PdfPig;
using UglyToad.PdfPig.Outline;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class HtmlTests
{
    /// <summary>testdata/sample.html laid out the same way in the Python and Java suites.</summary>
    private const string HtmlSha256 = "eac13f20b0f3de3d68906e83c3e22c90a9bcb7388d0c817649bd56143070eb55";
    private const string HtmlTaggedSha256 = "c4d27e1ca7f5393c284f50655e20b88ed781a34c74d1b7c7a1413d9073246f61";

    private static byte[] Sample(bool tagged)
    {
        var doc = new Document { Tagged = tagged };
        string html = File.ReadAllText(TestData("sample.html"));
        doc.AddHtml(html, new HtmlOptions { BaseDirectory = Path.GetDirectoryName(TestData("sample.html")) }
            .AddFont("PdfLib Test", TrueTypeFont.Open(TestData("font.ttf"))));
        return doc.ToBytes();
    }

    private static byte[] Render(string html, HtmlOptions? options = null)
    {
        var doc = new Document();
        doc.AddHtml(html, options);
        return doc.ToBytes();
    }

    private static List<string> Text(byte[] data)
    {
        var reader = new PdfReader(data);
        return Enumerable.Range(0, reader.Pages.Count).Select(reader.ExtractText).ToList();
    }

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(HtmlSha256, Sha256(Sample(false)));
        Assert.Equal(HtmlTaggedSha256, Sha256(Sample(true)));
    }

    [Fact]
    public void PdfPigReadsTheSample()
    {
        using var pdf = PdfDocument.Open(Sample(false));
        Assert.Equal(5, pdf.NumberOfPages);
        Assert.Equal("The HTML sample", pdf.Information.Title);
        string first = string.Join(" ", pdf.GetPage(1).GetWords().Select(w => w.Text));
        Assert.StartsWith("HTML & CSS sample", first);
        // PdfPig orders the raised "2" of mc<sup>2</sup> before the line it is on
        Assert.Contains("Text in bold, italic, both, underlined, struck, marked", first);
        Assert.Contains("IV. Four", first);
        Assert.DoesNotContain("not shown", first);
        Assert.Equal("Last chapter The end. Back to the top or the tables.",
            string.Join(" ", pdf.GetPage(5).GetWords().Select(w => w.Text)));
        Assert.True(pdf.TryGetBookmarks(out Bookmarks? bookmarks));
        var top = Assert.Single(bookmarks!.Roots);
        Assert.Equal("HTML & CSS sample", top.Title);
        Assert.Equal(new[] { "Third level", "Tables", "Last chapter" }, top.Children.Select(b => b.Title));
        Assert.Equal("Sixth", top.Children[0].Children[0].Children[0].Children[0].Title);
    }

    [Fact]
    public void SampleTextAndLinks()
    {
        var pages = Text(Sample(false));
        Assert.Contains("• First item", pages[0]);
        Assert.Contains("        with a tab, <tags> and   spaces", pages[0]);
        Assert.StartsWith("Tables\nA table caption\nName Square Marks\nRow 1 1 x", pages[2]);
        Assert.StartsWith("Name Square Marks\n", pages[3]);
        var reader = new PdfReader(Sample(false));
        Assert.Equal(new[] { (16, 8, "jpg"), (8, 8, "jpg") },
            reader.GetImages(0).Select(i => (i.Width, i.Height, i.Format)));
    }

    [Fact]
    public void PageBreaksAndMargins()
    {
        byte[] data = Render("<p>one</p><p style='page-break-before: always'>two</p><div style='break-after: page'>three</div>",
            new HtmlOptions { PageSize = new PageSize(300, 200) }.SetMargins(10, 20, 30, 40));
        Assert.Equal(new[] { "one", "two\nthree" }, Text(data));
        Assert.Equal(40.0, new PdfReader(data).ExtractChunks(0)[0].X);
    }

    [Fact]
    public void LongDocumentsFlowOverPages()
    {
        string html = string.Concat(Enumerable.Range(0, 100).Select(i => $"<p>Paragraph {i}</p>"));
        var pages = Text(Render(html));
        Assert.True(pages.Count > 2);
        Assert.Equal(Enumerable.Range(0, 100).Select(i => $"Paragraph {i}"), string.Join("\n", pages).Split('\n'));
    }

    [Fact]
    public void ImagesStayInTheBaseDirectory()
    {
        string dir = Directory.CreateTempSubdirectory().FullName;
        try
        {
            string inside = Directory.CreateDirectory(Path.Combine(dir, "inside")).FullName;
            File.Copy(TestData("gray.jpg"), Path.Combine(inside, "a.jpg"));
            File.Copy(TestData("gray.jpg"), Path.Combine(dir, "secret.jpg"));
            const string html = "<img src='a.jpg' alt='A'><img src='../secret.jpg' alt='S'><img src='%61.jpg' alt='P'>";
            byte[] data = Render(html, new HtmlOptions { BaseDirectory = inside });
            Assert.Single(new PdfReader(data).GetImages(0));
            Assert.Equal(new[] { "S" }, Text(data));
            Assert.Equal(new[] { "ASP" }, Text(Render(html)));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public void LinksCannotLeadOutOfTheBaseDirectory()
    {
        string dir = Directory.CreateTempSubdirectory().FullName;
        try
        {
            string inside = Directory.CreateDirectory(Path.Combine(dir, "inside")).FullName;
            File.Copy(TestData("gray.jpg"), Path.Combine(inside, "a.jpg"));
            File.Copy(TestData("gray.jpg"), Path.Combine(dir, "secret.jpg"));
            try
            {
                Directory.CreateSymbolicLink(Path.Combine(inside, "up"), dir);
                File.CreateSymbolicLink(Path.Combine(inside, "s.jpg"), Path.Combine(dir, "secret.jpg"));
                File.CreateSymbolicLink(Path.Combine(inside, "ok.jpg"), Path.Combine(inside, "a.jpg"));
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                return; // symbolic links cannot be made here
            }
            const string html = "<img src='up/secret.jpg' alt='L'><img src='s.jpg' alt='F'><img src='ok.jpg' alt='K'>";
            byte[] data = Render(html, new HtmlOptions { BaseDirectory = inside });
            Assert.Single(new PdfReader(data).GetImages(0));
            Assert.Equal(new[] { "LF" }, Text(data));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public void BadImageSourcesShowTheirAltText()
    {
        // A null byte in a path, and an image of a kind that cannot be embedded (a 12-bit JPEG).
        string dir = Directory.CreateTempSubdirectory().FullName;
        try
        {
            string jpeg12 = Convert.ToBase64String(Convert.FromHexString("ffd8ffc0000b0c0002000301000000ffda"));
            string html = "<img src='%00' alt='N'><img src='a%00b.jpg' alt='M'><img src='data:image/jpeg;base64,"
                + jpeg12 + "' alt='J'>";
            Assert.Equal(new[] { "NMJ" }, Text(Render(html, new HtmlOptions { BaseDirectory = dir })));
        }
        finally
        {
            Directory.Delete(dir, true);
        }
    }

    [Fact]
    public void ParserAndCss()
    {
        var p = Html.Parse("<p>one<p>two<ul><li>a<li>b</ul><table><tr><td>1<td>2<tr><td>3</table>");
        Assert.Equal(new[] { "p", "p", "ul", "table" }, p.Root.Kids.Cast<Html.Node>().Select(n => n.Tag));
        Assert.Equal("&<ABé &bogus;&amp��", Html.Decode("&amp;&lt;&#65;&#x42;&eacute;&nbsp;&bogus;&amp&#0;&#xD800;"));
        var rules = new List<Html.Rule>();
        Html.Stylesheet("/* c */ p, .a, #b, td.c.d, div p { color: red ! important; x } @media x { p { y: 1 } } "
            + "@import 'x'; ul { margin: 1pt }", rules);
        Assert.Equal(5, rules.Count);
        Assert.Equal(new[] { new Html.Declaration("color", "red") }, rules[0].Declarations);
        Assert.Equal(new[] { "c", "d" }, rules[3].Classes);
        Assert.Equal(12.0, Html.Length("16px", 12, 12));
        Assert.Equal(new[] { 1.0, 0.5, 0.0 }, Html.ParseColor("rgb(100%, 50%, 0%)"));
    }

    [Fact]
    public void BadArgumentsAndHostileInput()
    {
        Assert.Throws<ArgumentException>(() => Render("<p>x", new HtmlOptions().SetMargins(500)));
        Assert.Throws<ArgumentException>(() => Render("<p>x", new HtmlOptions { Size = 0 }));
        Assert.Equal(new[] { "deep" }, Text(Render(string.Concat(Enumerable.Repeat("<div>", 5000)) + "deep"
            + string.Concat(Enumerable.Repeat("</div>", 5000)))));
        Assert.Equal(new[] { "bold" }, Text(Render(string.Concat(Enumerable.Repeat("<b>", 3000)) + "bold")));
        Assert.Equal("?" + new string('<', 100),
            Text(Render("<p>&#99999999999;<" + new string('<', 100) + "a"))[0].Replace("\n", ""));
        // thousands of rules and elements: each element is tried only against the rules that may apply to it
        string page = "<style>" + string.Concat(Enumerable.Repeat("@x;", 300000))
            + string.Concat(Enumerable.Range(0, 20000).Select(i => $".c{i}, #i{i} {{ font-weight: bold }}")) + "</style>"
            + string.Concat(Enumerable.Range(0, 2000).Select(i => $"<p class=c{i}>x"));
        Assert.StartsWith("x\nx\n", Text(Render(page))[0]);
        // rules that all apply to every element are refused before anything is drawn
        var document = new Document();
        Assert.Throws<ArgumentException>(() => document.AddHtml("<style>" + string.Concat(Enumerable.Repeat("p{color:red}", 10000))
            + "</style>" + string.Concat(Enumerable.Repeat("<p>x", 5000))));
        Assert.Empty(document.Pages);
    }

    [Fact]
    public void TablesWithFarMoreColumnsThanCellsAreRefused()
    {
        static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));
        foreach (string page in new[]
                 {
                     "<table border=1><tr><td colspan=1000>a" + Times("<tr><td>b", 2000) + "</table>", // empty cells
                     "<table><tr>" + Times("<td colspan=1000>", 10000) + "</table>", // columns
                     // rows of many columns
                     "<table><tr>" + Times("<td colspan=1000 rowspan=60000>", 100) + Times("<tr>", 1000) + "</table>",
                     // tables that are only measured, to place others next to them
                     "<div style='float:left'><table><tr><td colspan=1000>a" + Times("<tr><td>b", 1200) + "</table></div>",
                 })
        {
            Assert.Contains("steps beyond their cells", Assert.Throws<ArgumentException>(() => Render(page)).Message);
        }
        // the usual ways to write a cell that spans every column
        Assert.StartsWith("title\nabc\nabc\n",
            Text(Render("<table border=1><tr><td colspan=100>title" + Times("<tr><td>a<td>b<td>c", 300) + "</table>"))[0]);
    }
}
