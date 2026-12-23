using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class PdfuaTests
{
    // Built the same way in the Python and Java suites: PDF/UA-1 alone, and with PDF/A-2u.
    private const string PdfuaSha256 = "e533c1019da73f5c1161df8141e205ec8ffbe4154c19a355f73b6a916595ebc0";
    private const string PdfuaPdfaSha256 = "9cdc977c99f94bf3dbd089b999627910c495905e1f334d64e3e84e975dfa2d90";

    private const string Html = "<h1>Hello</h1><h2>Hello world</h2><p>Hello <a href=\"https://example.com/r\">world</a> <a href=\"#x\">Hello</a>"
        + "<img src=\"gray.jpg\" alt=\"\"><img src=\"gray.jpg\" alt=\"Hello\"></p>"
        + "<table><tr><th>Hello</th></tr><tr><td>world</td></tr></table><p id=\"x\">Hello</p>";

    private static byte[] Sample(string? level)
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var doc = new Document { PdfUa = true, PdfA = level, Language = "en" };
        doc.Info.Title = "Hello & world";
        Page page = doc.AddPage();
        using (page.Mark("H1"))
        {
            page.DrawText("Hello, world!", 72, 760, font, 24);
        }
        page.DrawTextBox("Hello world", 72, 720, 300, font);
        using (page.Mark("Figure", "A photo"))
        {
            page.DrawImage(Image.Open(TestData("rgb.jpg")), 300, 600, width: 100);
        }
        page.AddLink(72, 560, 100, 20, "https://example.com");
        page.AddPageLink(72, 530, 100, 20, page, contents: "The first page");
        page.AddNote(72, 500, "Hello");
        foreach (int y in new[] { 480, 460 })
        {
            using (page.Mark("Note"))
            {
                page.DrawText("Hello", 72, y, font);
            }
        }
        var table = new Table(1, 1) { Font = font, HeaderFont = font };
        table.AddHeaderRow("Hello", "world");
        table.AddRow("Hello", "world");
        page.DrawTable(table, 72, 440, 300);
        doc.AddHtml(Html, new HtmlOptions { Font = "T", BaseDirectory = Path.GetDirectoryName(TestData("font.ttf")) }
            .AddFont("T", font));
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(PdfuaSha256, Convert.ToHexString(SHA256.HashData(Sample(null))).ToLowerInvariant());
        Assert.Equal(PdfuaPdfaSha256, Convert.ToHexString(SHA256.HashData(Sample("2u"))).ToLowerInvariant());
    }

    private static void Refused(Action<Document, Page> change, string message)
    {
        var doc = new Document { PdfUa = true, Language = "en" };
        doc.Info.Title = "Hello";
        change(doc, doc.AddPage());
        Assert.Contains(message, Assert.Throws<InvalidOperationException>(() => doc.ToBytes()).Message);
    }

    private static void Mark(Page page, string tag, TrueTypeFont font)
    {
        using (page.Mark(tag))
        {
            page.DrawText("Hello", 72, 700, font);
        }
    }

    [Fact]
    public void WhatIsRefused()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        Refused((d, _) => d.Info.Title = " ", "title");
        Refused((d, _) => d.Language = null, "language");
        Refused((_, p) => p.DrawText("Hello", 72, 700), "TrueTypeFont instead of Helvetica");
        Refused((_, p) => p.DrawImage(Image.Open(TestData("rgb.jpg")), 1, 1), "alternate text for each Figure");
        Refused((_, p) => p.AddPageLink(1, 1, 9, 9, p), "each link; one on page 1");
        Refused((_, p) => p.AddHighlight(1, 1, 9, 9), "each annotation; one on page 1");
        Refused((_, p) => p.AddTextField("a", 1, 1, 99, 20), "form fields");
        Refused((d, _) => d.Encrypt("u", "o", Permission.Print), "accessibility");
        Refused((d, _) => d.AddLayer("L", printable: false), "printing");
        Refused((_, p) => Mark(p, "H2", font), "H2 comes first");
        Refused((_, p) => { Mark(p, "H1", font); Mark(p, "H3", font); }, "H3 comes after H1");
        Refused((_, p) => { Mark(p, "H1", font); Mark(p, "H", font); }, "all H or all");
        Refused((_, p) => Mark(p, "TD", font), "a TD element must be in a TR");
        var late = new Document();
        late.AddPage();
        Assert.Throws<InvalidOperationException>(() => late.PdfUa = true);
    }
}
