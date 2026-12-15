using System.Security.Cryptography;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class TableTests
{
    private const string TableSha256 = "0eb52af1c33a42f6167e48cde41d84e9d299eb5247f29ce9a08c46f13fd30549";

    private static Table Invoice()
    {
        var t = new Table(1, 3, 1, 1.5) { Size = 9, HeaderBackground = new Color(0.85, 0.9, 1) };
        t.AddHeaderRow("#", "Description", "Qty", "Price");
        for (int i = 0; i < 40; i++)
        {
            t.AddRow(new object[]
            {
                (i + 1).ToString(),
                i % 4 == 0 ? "A longer description that has to wrap onto a second line" : $"Item {i + 1}",
                new Cell((i % 5 + 1).ToString()) { Align = Align.Center },
                new Cell($"{i * 7 % 100}.50") { Align = Align.Right },
            }, i % 2 == 1 ? new Color(0.96, 0.96, 0.96) : null);
        }
        t.AddRow(
            new Cell("Total") { Colspan = 3, Align = Align.Right, Font = StandardFont.Of("Helvetica-Bold"), Background = new Color(1, 1, 0.8) },
            new Cell("1234.00") { Align = Align.Right, VAlign = VAlign.Bottom, Color = new Color(0.6, 0, 0) });
        return t;
    }

    private static byte[] Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Invoice", 50, 800, "Helvetica-Bold", 16);
        TableResult result = doc.AddTable(Invoice(), 50, 780, 495, bottom: 60, page: page, nextTop: 800);
        result.Page.DrawText("Thank you", 50, result.Bottom - 20);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(TableSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());

    [Fact]
    public void FlowsAcrossPagesWithHeaders()
    {
        byte[] data = Sample();
        var reader = new PdfReader(data);
        Assert.Equal(2, reader.Pages.Count);
        string first = reader.ExtractText(0);
        string second = reader.ExtractText(1);
        Assert.StartsWith("Invoice\n# Description Qty Price\n1 A longer description", first);
        Assert.StartsWith("# Description Qty Price\n", second);
        Assert.Contains("Total 1234.00", second);
        Assert.EndsWith("Thank you", second.TrimEnd());
        for (int n = 1; n <= 40; n++)
        {
            Assert.True(first.Contains($"\n{n} ") != second.Contains($"\n{n} "));
        }
        // PdfPig, an independent reader, sees the same text.
        using var pdf = PdfDocument.Open(data);
        Assert.Contains("Total", pdf.GetPage(2).Text);
    }

    [Fact]
    public void DrawTableStopsAndResumes()
    {
        Table t = Invoice();
        var doc = new Document();
        Page page = doc.AddPage();
        TableResult result = page.DrawTable(t, 50, 300, 400, bottom: 100);
        Assert.Same(page, result.Page);
        Assert.InRange(result.NextRow, 1, t.BodyRows - 1);
        Assert.InRange(result.Bottom, 100, 299.99);
        Assert.Equal(t.BodyRows, doc.AddPage().DrawTable(t, 50, 800, 400, start: result.NextRow).NextRow);
        Page empty = doc.AddPage();
        Assert.Equal(0, empty.DrawTable(t, 50, 110, 400, bottom: 100).NextRow);
        Assert.Empty(empty.Content.Data);
    }

    [Fact]
    public void RowHeights()
    {
        Table t = Table.Columns(2);
        t.Size = 10;
        t.Padding = 5;
        t.Leading = 14;
        t.BorderWidth = 0;
        t.HeaderBackground = null;
        t.AddRow("one line", "first\nsecond\nthird");
        TableResult result = new Document().AddPage().DrawTable(t, 0, 500, 200);
        Assert.Equal(500 - (9.25 + 2 * 14 + 10), result.Bottom, 9);
    }

    [Fact]
    public void EditorPagesAndTrueTypeCells()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var t = new Table(1, 1) { Font = font, HeaderFont = font };
        t.AddHeaderRow("Hello", "Привет");
        t.AddRow("中文", new Cell("😀") { Align = Align.Center });
        var doc = new Document();
        doc.AddPage();
        var editor = new Editor(new PdfReader(doc.ToBytes()));
        editor.Page(0).DrawTable(t, 72, 700, 300);
        string text = new PdfReader(editor.ToBytes(incremental: true)).ExtractText(0);
        Assert.Contains("Hello Привет", text);
        Assert.Contains("中文", text);
    }

    [Fact]
    public void Checks()
    {
        Assert.Throws<ArgumentException>(() => Table.Columns(0));
        Assert.Throws<ArgumentException>(() => new Table(1, -1));
        Table t = Table.Columns(3);
        Assert.Throws<ArgumentException>(() => t.AddRow("a", "b"));
        Assert.Throws<ArgumentException>(() => t.AddRow("a", new Cell("b") { Colspan = 3 }));
        t.AddRow("a", "b", "c");
        Assert.Throws<ArgumentException>(() => t.AddHeaderRow("x", "y", "z"));
        Assert.Throws<ArgumentException>(() => new Cell("x") { Colspan = 0 });
        Page page = new Document().AddPage();
        Table narrow = Table.Columns(3);
        narrow.Padding = 10;
        narrow.AddRow("a", "b", "c");
        Assert.Throws<ArgumentException>(() => page.DrawTable(narrow, 0, 500, 30));
        Assert.Throws<ArgumentException>(() => page.DrawTable(t, 0, 500, 300, start: 5));
        Table tall = Table.Columns(1);
        tall.Size = 40;
        tall.AddRow(string.Join("\n", Enumerable.Repeat("line", 30)));
        Assert.Throws<ArgumentException>(() => new Document().AddTable(tall, 50, 800, 400));
        Table bad = Table.Columns(1);
        bad.AddRow("中文");
        Assert.Throws<ArgumentException>(() => page.DrawTable(bad, 0, 500, 100));
    }
}
