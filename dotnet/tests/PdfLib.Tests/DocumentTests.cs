using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;

namespace PdfLib.Tests;

public class DocumentTests
{
    private static readonly string Text = string.Concat(Enumerable.Repeat("The quick brown fox jumps over the lazy dog. ", 3))
        + "Supercalifragilisticexpialidocious-extraordinarily-long-word";

    /// <summary>Must produce the same bytes as the Python and Java suites' sample document.</summary>
    internal const string SampleSha256 = "495c96c16f896b1676767f3f622d0f4f0878d890812bffd2762924c6918df92b";

    internal static Document SampleDocument()
    {
        var doc = new Document();
        doc.Info.Title = "Sample";
        doc.Info.Author = "pdflib tests";
        var p1 = doc.AddPage(PageSize.A4);
        p1.DrawText("Hello, world", 72, 770, font: "Helvetica-Bold", size: 24, color: new Color(0.2, 0.4, 0.6));
        p1.DrawTextBox(Text, 72, 740, width: 200, font: "Times-Roman", size: 11);
        p1.DrawTextBox("Centered line\nand another", 72, 600, width: 200, font: "Courier", size: 10, align: Align.Center);
        p1.DrawTextBox("Right", 72, 560, width: 200, align: Align.Right);
        p1.DrawLine(72, 500, 272, 500, lineWidth: 0.5, color: new Color(1, 0, 0));
        p1.DrawRect(72, 400, 200, 80, fill: new Color(0.9, 0.9, 0.9), lineWidth: 2);
        var p2 = doc.AddPage(PageSize.Letter);
        p2.DrawText("Café – “quotes” €5", 72, 700);
        p2.DrawText("abc", 72, 650, font: "Symbol", size: 14);
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages()
    {
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(SampleDocument().ToBytes())).ToLowerInvariant());
    }

    [Fact]
    public void SampleStructure()
    {
        var reader = new PdfReader(SampleDocument().ToBytes());
        Assert.False(reader.IsRepaired);
        var pages = reader.Pages;
        Assert.Equal(2, pages.Count);
        Assert.Equal(PdfArray.Of(0, 0, 595.28, 841.89), pages[0]["MediaBox"]);
        Assert.Equal(PdfArray.Of(0, 0, 612, 792), pages[1]["MediaBox"]); // 612.0 is written as 612
        var fonts = (PdfDictionary)((PdfDictionary)pages[0]["Resources"]!)["Font"]!;
        Assert.Equal(new[] { "F1", "F2", "F3", "F4" }, fonts.Keys);
        var names = fonts.Keys.Select(k => ((PdfName)((PdfDictionary)reader.Resolve(fonts[k]))["BaseFont"]!).Value);
        Assert.Equal(new[] { "Helvetica-Bold", "Times-Roman", "Courier", "Helvetica" }, names);
        var fonts2 = (PdfDictionary)((PdfDictionary)pages[1]["Resources"]!)["Font"]!;
        Assert.Equal(new[] { "F4", "F5" }, fonts2.Keys);
        Assert.Equal(fonts["F4"], fonts2["F4"]);
        Assert.Equal(PdfString.Text("Sample"), reader.Info!["Title"]);
    }

    /// <summary>PdfPig, an independent reader, finds the text we drew.</summary>
    [Fact]
    public void TextExtractionWithPdfPig()
    {
        using var doc = PdfDocument.Open(SampleDocument().ToBytes());
        string first = string.Join(" ", doc.GetPage(1).GetWords().Select(w => w.Text));
        Assert.Contains("Hello, world", first);
        Assert.Contains("quick brown fox", first);
        Assert.Contains("Centered line", first);
        Assert.Contains("Right", first);
        Assert.Contains("Café – “quotes” €5", doc.GetPage(2).Text);
    }

    [Fact]
    public void TextBoxReturnsBottom()
    {
        var page = new Document().AddPage();
        double bottom = page.DrawTextBox("one\ntwo\nthree", 0, 100, 500, font: "Helvetica", size: 10, leading: 12);
        Assert.Equal(100 - 7.18 - 24 - 2.07, bottom, 9);
    }

    [Fact]
    public void Errors()
    {
        var doc = new Document();
        Assert.Throws<InvalidOperationException>(() => doc.ToBytes());
        var page = doc.AddPage();
        Assert.Throws<ArgumentException>(() => page.DrawText("日本", 0, 0));
        foreach (double size in new[] { 0, -1, double.NaN, double.PositiveInfinity })
        {
            Assert.Throws<ArgumentException>(() => page.DrawText("x", 0, 0, size: size));
            Assert.Throws<ArgumentException>(() => page.DrawTextBox("x", 0, 0, 100, size: size));
        }
        Assert.Throws<ArgumentException>(() => new Color(2, 0, 0));
        Assert.Throws<ArgumentException>(() => doc.AddPage(0, 100));
        Assert.Throws<ArgumentException>(() => new Document("9.9"));
    }

    [Fact]
    public void ContentBuilderOperators()
    {
        var c = new ContentBuilder();
        c.SaveState().Transform(1, 0, 0, 1, 10.5, -3).SetLineWidth(0.25);
        c.SetFillRgb(1, 0.5, 0).SetStrokeGray(0.333333333);
        c.MoveTo(0, 0).LineTo(10, 10).CurveTo(1, 2, 3, 4, 5, 6).ClosePath().Stroke();
        c.Rectangle(0, 0, 10, 10).Fill().FillAndStroke();
        c.BeginText().SetFont("F1", 12).SetLeading(14).MoveText(72, 700).ShowText(Encoding.ASCII.GetBytes("a(b)")).NextLine().EndText();
        c.DrawXObject("Im1").RestoreState();
        Assert.Equal("q\n1 0 0 1 10.5 -3 cm\n0.25 w\n1 0.5 0 rg\n0.333333 G\n0 0 m\n10 10 l\n1 2 3 4 5 6 c\nh\nS\n"
            + "0 0 10 10 re\nf\nB\nBT\n/F1 12 Tf\n14 TL\n72 700 Td\n(a\\(b\\)) Tj\nT*\nET\n/Im1 Do\nQ\n",
            Encoding.ASCII.GetString(c.Data));
    }
}
