using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace PdfLib.Tests;

/// <summary>Cells that span rows, and justified text.</summary>
public class RowSpansTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string RowSpansSha256 = "cbec9aeb17ff6f07f90ba380d3e06960e6da25e6d8d1b7b1e0f40942dd8a4d6f";

    private const string Words =
        "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen";

    private const string Html = "<style>p { text-align: justify } td, th { background: #eef }</style>\n" +
        "<p>A <b>justified</b> paragraph: its lines, <u>but for the last one</u>, are as wide as the page, with\n" +
        "<a href=\"https://example.com/a\">a link that goes on</a> over the lines<br>and a line break, which ends a line that is not\n" +
        "stretched, as the last one is not.</p>\n" +
        "<table border=\"1\" style=\"width: 90%\">\n" +
        "<tr><th rowspan=\"2\">Year</th><th colspan=\"2\">Sales</th></tr>\n" +
        "<tr><th>North</th><th>South</th></tr>\n" +
        "<tr><td rowspan=\"0\">2025</td><td>10</td><td rowspan=\"2\">20<br>21<br>22</td></tr>\n" +
        "<tr><td>11</td></tr>\n" +
        "<tr><td colspan=\"3\">12</td><td>13</td></tr>\n" +
        "</table>\n" +
        "<p dir=\"rtl\" style=\"margin-left: 100pt\">one two three four five six seven eight nine ten, eleven twelve thirteen fourteen</p>\n" +
        "<table border=\"1\" dir=\"rtl\"><tr><td rowspan=\"3\">a</td><td>b</td></tr><tr></tr><tr><td>c</td></tr></table>";

    private static byte[] Sample()
    {
        var doc = new Document();
        var table = new Table(1, 2, 1, 1) { Padding = 3 };
        table.AddHeaderRow(new Cell("Group") { Rowspan = 2, VAlign = VAlign.Middle }, "Name", new Cell("Numbers") { Colspan = 2 });
        table.AddHeaderRow("(long)", "first", "second");
        for (int i = 0; i < 3; i++)
        {
            table.AddRow(new Cell($"Group {i}: {Words}") { Rowspan = 3, Background = new Color(0.9, 1, 0.9) }, Words, "1",
                new Cell("2") { Rowspan = 2 });
            table.AddRow(new object[] { new Cell("both") { Colspan = 2, VAlign = VAlign.Bottom } }, new Color(1, 1, 0.8));
            if (i == 2)
            {
                table.AddRow(Words + " " + Words, new Cell("last") { Colspan = 2, Rowspan = 9, VAlign = VAlign.Middle });
            }
            else
            {
                table.AddRow(Words, "3", "4");
            }
        }
        doc.AddTable(table, 30, 280, 360, 20, doc.AddPage(420, 300));
        doc.AddTable(table, 30, 150, 360, 20, doc.AddPage(420, 160));
        doc.AddTable(table, 30, 230, 360, 20, doc.AddPage(420, 300), splitRows: true);
        doc.AddHtml(Html, new HtmlOptions
        {
            PageSize = new PageSize(300, 320), MarginTop = 30, MarginRight = 30, MarginBottom = 30, MarginLeft = 30, Size = 11,
        });
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(RowSpansSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    /// <summary>A table of random cells, each with words of its own.</summary>
    private static Table RandomTable(Random rng, List<string> cells)
    {
        int columns = 1 + rng.Next(5);
        Table table = Table.Columns(columns);
        table.Size = 6;
        table.Padding = rng.Next(4);
        table.Rtl = rng.Next(3) == 0;
        int words = 0;
        for (int part = 0; part < 2; part++)
        {
            var covers = new int[columns];
            int count = part == 0 ? rng.Next(3) : 1 + rng.Next(14);
            for (int number = 0; number < count; number++)
            {
                var row = new List<object>();
                for (int column = 0; column < columns;)
                {
                    if (covers[column] > number)
                    {
                        column++;
                        continue;
                    }
                    int span = 1;
                    while (column + span < columns && covers[column + span] <= number && rng.Next(3) == 0)
                    {
                        span++;
                    }
                    int rowspan = rng.Next(3) == 0 ? 2 + rng.Next(5) : 1;
                    Array.Fill(covers, number + rowspan, column, span);
                    string own = string.Join(" ", Enumerable.Range(0, new[] { 0, 1, 2, 5, 30 }[rng.Next(5)]).Select(_ => $"w{words++}."));
                    cells.Add(own);
                    row.Add(new Cell(own) { Colspan = span, Rowspan = rowspan });
                    column += span;
                }
                if (part == 0)
                {
                    table.AddHeaderRow(row, null);
                }
                else
                {
                    table.AddRow(row, null);
                }
            }
        }
        return table;
    }

    [Fact]
    public void EveryCellIsDrawnOnce()
    {
        var rng = new Random(3);
        for (int n = 0; n < 150; n++)
        {
            var cells = new List<string>();
            Table table = RandomTable(rng, cells);
            var doc = new Document { Tagged = true };
            try
            {
                doc.AddTable(table, 10, 190, 200, 10, doc.AddPage(220, 200), splitRows: rng.Next(2) == 0);
            }
            catch (ArgumentException)
            {
                Assert.True(table.HeaderRows > 0); // which take the whole page
                continue;
            }
            var reader = new PdfReader(doc.ToBytes());
            var rows = reader.GetStructure()[0].Children.First().Children.ToList();
            Assert.Equal(table.HeaderRows + table.BodyRows, rows.Count);
            Assert.Equal(cells, rows.SelectMany(r => r.Children).Select(made =>
                string.Join(" ", Regex.Matches(reader.StructureText(made), @"w[0-9]+\.").Select(m => m.Value))));
        }
    }

    [Fact]
    public void JoinedRowsStayTogether()
    {
        Table table = Table.Columns(2);
        for (int i = 0; i < 4; i++)
        {
            table.AddRow(new Cell("a") { Rowspan = 2 }, "1");
            table.AddRow("2");
        }
        var doc = new Document();
        TableResult result = doc.AddPage().DrawTable(table, 0, 100, 200, 40); // room for three rows
        Assert.Equal(2, result.NextRow);
        Assert.False(result.Split);
        Assert.Equal(0, doc.AddPage().DrawTable(table, 0, 100, 200, 80).NextRow); // not for two
        // Where they are split, it is between rows; the cell goes on.
        table = Table.Columns(2);
        table.AddRow(new Cell("one\ntwo\nthree\nfour") { Rowspan = 4 }, "1");
        table.AddRow("2");
        table.AddRow("3");
        table.AddRow("4");
        result = doc.AddPage().DrawTable(table, 0, 100, 200, 50, null, true);
        Assert.Equal(2, result.NextRow);
        Assert.False(result.Split);
        Assert.Equal(4, doc.AddPage().DrawTable(table, 0, 100, 200, 50, result, false).NextRow);
        Assert.Contains("three", new PdfReader(doc.ToBytes()).ExtractText(3));
        // A result of another table is not gone on with.
        Table other = Table.Columns(1);
        other.AddRow("x");
        other.AddRow("y");
        other.AddRow("z");
        Assert.Equal(3, doc.AddPage().DrawTable(other, 0, 100, 200, 0, result, false).NextRow);
    }

    [Fact]
    public void RowsThatDoNotFitTogether()
    {
        Table table = Table.Columns(3);
        Assert.Throws<ArgumentException>(() => table.AddRow("a", "b"));
        table.AddRow("a", new Cell("b") { Rowspan = 2 }, "c");
        Assert.Contains("2 of them not covered", Assert.Throws<ArgumentException>(() => table.AddRow("a", "b", "c")).Message);
        Assert.Contains("runs into", Assert.Throws<ArgumentException>(() => table.AddRow(new Cell("a") { Colspan = 2 })).Message);
        table.AddRow("a", "c");
        table.AddRow("a", "b", "c"); // the cell above has ended
        Assert.Equal(3, table.BodyRows);
        Assert.Throws<ArgumentException>(() => new Cell("x") { Rowspan = 0 });
        Table header = Table.Columns(2);
        header.AddHeaderRow(new Cell("a") { Rowspan = 5 }, "b");
        header.AddRow("1", "2"); // a header's cell ends with the header
    }

    [Fact]
    public void CellsBreakLines()
    {
        var doc = new Document();
        doc.AddHtml("<table><tr><td>one<br>two</td></tr></table>");
        Assert.Equal("one\ntwo", new PdfReader(doc.ToBytes()).ExtractText(0));
    }

    [Fact]
    public void JustifiedLinesKeepTheirText()
    {
        var found = new[] { "left", "justify" }.Select(align =>
        {
            var doc = new Document();
            doc.AddHtml($"<p align={align}>{Words} {Words}</p>", new HtmlOptions { PageSize = new PageSize(200, 400) });
            return new PdfReader(doc.ToBytes()).ExtractText(0);
        }).ToList();
        Assert.Equal(found[0], found[1]);
    }
}
