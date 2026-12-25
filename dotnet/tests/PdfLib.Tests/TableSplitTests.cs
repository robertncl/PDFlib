using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>Table rows split between pages.</summary>
public class TableSplitTests
{
    // The same in the Python and Java suites.
    private const string SplitSha256 = "08e84b691bf69b0384e00d66a306a24e0207b159f9ed427fc9c174c66a44a408";

    private static string Lines(string prefix, int count) =>
        string.Join("\n", Enumerable.Range(0, count).Select(i => $"{prefix} {i}"));

    private static Table TallTable()
    {
        var t = new Table(1, 2) { Size = 12, Padding = 5 };
        t.AddHeaderRow("Part", "Text");
        t.AddRow("first", "one line");
        t.AddRow(new Cell("tall") { VAlign = VAlign.Bottom, Background = new Color(1, 1, 0.8) }, Lines("line", 40));
        t.AddRow("after", "the row after");
        return t;
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        // A row taller than a page is split over three pages, from the first; the others are whole.
        doc.AddTable(TallTable(), 20, 280, 260, 20, doc.AddPage(300, 300));
        // With splitRows, every row that reaches the end of a page is split there.
        Table t = Table.Columns(3);
        t.Size = 10;
        t.AddHeaderRow("A", "B", "C");
        for (int i = 0; i < 6; i++)
        {
            t.AddRow(Lines($"a{i}", 3 + i), Lines($"b{i}", 1), new Cell(Lines($"c{i}", 5)) { Align = Align.Right });
        }
        doc.AddTable(t, 20, 280, 260, 20, doc.AddPage(300, 300), splitRows: true);
        return doc.ToBytes();
    }

    private static List<string> PageTexts(byte[] data)
    {
        var reader = new PdfReader(data);
        return Enumerable.Range(0, reader.Pages.Count).Select(reader.ExtractText).ToList();
    }

    private static string[] Words(string text) => text.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(SplitSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());

    [Fact]
    public void ARowTallerThanAPageIsSplit()
    {
        var doc = new Document();
        TableResult result = doc.AddTable(TallTable(), 20, 280, 260, 20, doc.AddPage(300, 300));
        List<string> texts = PageTexts(doc.ToBytes());
        Assert.Equal(3, texts.Count);
        Assert.Same(doc.Pages[2], result.Page);
        Assert.Equal(3, result.NextRow);
        var found = new List<int>();
        foreach (string text in texts)
        {
            string[] words = Words(text);
            for (int i = 0; i + 1 < words.Length; i++)
            {
                if (words[i] == "line" && int.TryParse(words[i + 1], out int n))
                {
                    found.Add(n);
                }
            }
            Assert.Equal("Part Text", text.Split('\n')[0].Trim());
        }
        Assert.Equal(Enumerable.Range(0, 40), found);
        // The tall row would not fit on a new page either, so it starts at once, below the first row.
        Assert.Equal(new[] { "Part", "Text", "first", "one", "line", "tall", "line", "0" }, Words(texts[0]).Take(8));
        Assert.Contains("after", texts[2]);
        Assert.Contains(texts[0].Split('\n'), l => l.Trim() == "tall line 0"); // parts align to the top
    }

    private static Table FourLineRows()
    {
        Table t = Table.Columns(1);
        t.Size = 10;
        for (int i = 0; i < 12; i++)
        {
            t.AddRow(Lines($"r{i}", 4));
        }
        return t;
    }

    [Fact]
    public void RowsThatFitOnANewPageMoveWhole()
    {
        var doc = new Document();
        doc.AddTable(FourLineRows(), 20, 280, 260, 20, doc.AddPage(300, 300));
        List<string> texts = PageTexts(doc.ToBytes());
        for (int i = 0; i < 12; i++)
        {
            Assert.Single(texts, t => t.Contains($"r{i} "));
        }
    }

    [Fact]
    public void SplitRowsFillThePages()
    {
        var doc = new Document();
        TableResult result = doc.AddTable(FourLineRows(), 20, 280, 260, 20, doc.AddPage(300, 300), splitRows: true);
        List<string> texts = PageTexts(doc.ToBytes());
        Assert.Contains(Enumerable.Range(0, 12), i => texts.Count(t => t.Contains($"r{i} ")) == 2);
        var found = texts.SelectMany(t => t.Split('\n')).Select(l => l.Trim()).Where(l => l.Length > 0);
        Assert.Equal(Enumerable.Range(0, 12).SelectMany(i => Enumerable.Range(0, 4).Select(j => $"r{i} {j}")), found);
        Assert.Equal(12, result.NextRow);
        Assert.False(result.Split);
    }

    [Fact]
    public void DrawTableGoesOnFromAResult()
    {
        var t = new Table(1, 1) { Size = 10, Padding = 2 };
        t.AddRow(Lines("x", 10), Lines("y", 3));
        t.AddRow("next", "row");
        var doc = new Document();
        Page first = doc.AddPage(200, 200);
        TableResult result = first.DrawTable(t, 10, 100, 180, 40);
        Assert.Equal(0, result.NextRow);
        Assert.False(result.Split);
        Assert.Equal(100, result.Bottom);
        result = first.DrawTable(t, 10, 100, 180, 40, null, split: true);
        Assert.Equal(0, result.NextRow);
        Assert.True(result.Split);
        Assert.Equal(100 - (9.25 + 3 * 12 + 4), result.Bottom); // 4 lines: 9.25 points tall, 12 apart
        Page second = doc.AddPage(200, 200);
        result = second.DrawTable(t, 10, 190, 180, 10, result);
        Assert.Equal(2, result.NextRow);
        Assert.False(result.Split);
        List<string> texts = PageTexts(doc.ToBytes());
        Assert.Equal(new[] { "x", "0", "y", "0", "x", "1", "y", "1", "x", "2", "y", "2", "x", "3" }, Words(texts[0]));
        string[] words = Words(texts[1]);
        Assert.Equal(new[] { "x", "4" }, words[..2]);
        Assert.Equal(new[] { "next", "row" }, words[^2..]);
        // A row number alone starts the row again from its first line.
        doc.AddPage(200, 200).DrawTable(t, 10, 190, 180, 10, 0);
        Assert.Equal(new[] { "x", "0" }, Words(PageTexts(doc.ToBytes())[2])[..2]);
    }

    [Fact]
    public void SplitRowsAreOneElementInTheStructure()
    {
        var reader = new PdfReader(Sample());
        var tree = (PdfDictionary)reader.Resolve(reader.Catalog["StructTreeRoot"])!;
        var root = (PdfDictionary)reader.Resolve(tree["K"])!;
        var tables = ((PdfArray)root["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.Equal(2, tables.Count);
        var rows = ((PdfArray)tables[0]["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.Equal(1 + 3, rows.Count); // the header once, and the split row once
        var cells = ((PdfArray)rows[2]["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.Equal(new[] { "TD", "TD" }, cells.Select(c => ((PdfName)c["S"]!).Value));
        HashSet<PdfReference> Pages(PdfDictionary cell)
        {
            var pages = new HashSet<PdfReference>();
            PdfObject k = cell["K"]!;
            foreach (PdfObject kid in k is PdfArray a ? a.ToList() : new List<PdfObject> { k })
            {
                pages.Add((PdfReference)(kid is PdfDictionary mcr ? mcr.Get("Pg") : cell.Get("Pg"))!);
            }
            return pages;
        }
        Assert.Equal(3, Pages(cells[1]).Count); // the text cell's lines on three pages
        Assert.Single(Pages(cells[0]));
        Assert.Equal(1 + 6, ((PdfArray)tables[1]["K"]!).Count);
    }

    [Fact]
    public void ATallFirstRowLeavesNoEmptyPage()
    {
        Table t = Table.Columns(1);
        t.Size = 10;
        t.AddRow(Lines("x", 40));
        var doc = new Document();
        TableResult result = doc.AddTable(t, 20, 280, 260, 20, doc.AddPage(300, 300));
        List<string> texts = PageTexts(doc.ToBytes());
        Assert.Equal(2, texts.Count);
        Assert.Equal(new[] { "x", "0" }, Words(texts[0])[..2]);
        Assert.Same(doc.Pages[1], result.Page);
    }

    [Fact]
    public void StillTooTall()
    {
        Table t = Table.Columns(1);
        t.Size = 40;
        t.AddHeaderRow(string.Join("\n", Enumerable.Repeat("header", 6)));
        t.AddRow("body");
        var doc = new Document();
        Page page = doc.AddPage(300, 300);
        var e = Assert.Throws<ArgumentException>(() => doc.AddTable(t, 20, 280, 260, 20, page));
        Assert.Contains("not even one line", e.Message);
    }

    [Fact]
    public void HtmlRowsTallerThanAPage()
    {
        string words = string.Join(" ", Enumerable.Range(0, 600).Select(i => $"w{i}"));
        var doc = new Document();
        doc.AddHtml($"<table><tr><td>{words}</td></tr></table>", new HtmlOptions { PageSize = new PageSize(300, 300) });
        List<string> texts = PageTexts(doc.ToBytes());
        Assert.True(texts.Count > 1);
        Assert.Equal(words, string.Join(" ", texts.SelectMany(Words)));
    }

    private static List<string> PageWords(Document doc) => PageTexts(doc.ToBytes()).Select(t => string.Join(" ", Words(t))).ToList();

    [Fact]
    public void ACellGoesOnInAnotherDocument()
    {
        // Every document has the characters of what it shows, wherever a cell began.
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var t = new Table(1, 1) { Font = font, Size = 20 };
        t.AddRow(new Cell("Hello\nworld") { Rowspan = 3 }, "ПриветHello\nПривет,\nHello\nworld");
        t.AddRow("world");
        t.AddRow("Hello\nПривет");
        var first = new Document();
        var second = new Document();
        var third = new Document();
        TableResult a = first.AddPage(300, 100).DrawTable(t, 10, 90, 280, 10, null, true);
        TableResult b = second.AddPage(300, 100).DrawTable(t, 10, 90, 280, 10, a, true);
        TableResult c = second.AddPage(300, 100).DrawTable(t, 10, 90, 280, 10, b, true);
        first.AddPage(300, 200).DrawTable(t, 10, 190, 280, 10, c, true);
        first.AddPage(300, 200).DrawTable(t, 10, 190, 280, 10, b, true);
        third.AddPage(300, 200).DrawTable(t, 10, 190, 280, 10, a, true);
        Assert.Equal(new[] { 0, 1, 2 }, new[] { a.NextRow, b.NextRow, c.NextRow });
        Assert.Equal(new[] { "Hello ПриветHell world o Привет,", "Привет", "world Hello Привет" }, PageWords(first));
        Assert.Equal(new[] { "Hello world", "world Hello" }, PageWords(second));
        Assert.Equal(new[] { "Hello world world Hello Привет" }, PageWords(third));
    }

    [Fact]
    public void WorkBeyondTheCells()
    {
        // What a table draws again is counted, the same way in the Python and Java suites.
        Table t = Table.Columns(3);
        t.Size = 10;
        t.AddHeaderRow("Part", new Cell("two words") { Colspan = 2 });
        t.AddRow(new Cell("tall") { Rowspan = 40 }, Lines("line", 90), "");
        for (int i = 0; i < 39; i++)
        {
            t.AddRow($"row {i}", "");
        }
        t.Counted = new Table.Work();
        var doc = new Document();
        doc.AddTable(t, 20, 280, 260, 20, doc.AddPage(300, 300));
        Assert.Equal((8, 4230L), (doc.Pages.Count, t.Counted.Steps));
        t.Counted.Add(Table.MaxWork - 4229 - 4230);
        var e = Assert.Throws<ArgumentException>(() => doc.AddTable(t, 20, 280, 260, 20, doc.AddPage(300, 300)));
        Assert.Contains("steps beyond their cells", e.Message);
        t.Counted = null; // no limit for tables made in code
        doc.AddTable(t, 20, 280, 260, 20, doc.AddPage(300, 300));
    }

    [Fact]
    public void LongCellsAreQuick()
    {
        Table t = Table.Columns(1);
        t.Font = TrueTypeFont.Open(TestData("font.ttf"));
        t.Size = 10;
        t.AddRow(string.Concat(Enumerable.Repeat("Hello world ", 80000)));
        var doc = new Document();
        var clock = System.Diagnostics.Stopwatch.StartNew();
        doc.AddTable(t, 50, 800, 495, 50, splitRows: true);
        Assert.True(doc.Pages.Count > 100);
        Assert.True(clock.Elapsed.TotalSeconds < 15, clock.Elapsed.ToString());
    }
}
