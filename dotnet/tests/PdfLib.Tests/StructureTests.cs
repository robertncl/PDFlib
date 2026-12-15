using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;

namespace PdfLib.Tests;

public class StructureTests
{
    private const string TaggedSha256 = "aeb5af5f9fef65027b631e5946c75755ce9e2129670c06c6d9c101f29f2fd289";

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true, Language = "en-US" };
        doc.Info.Title = "Tagged sample";
        Page page = doc.AddPage();
        using (page.Mark("H1"))
        {
            page.DrawText("Quarterly report", 72, 780, "Helvetica-Bold", 20);
        }
        page.DrawLine(72, 770, 523, 770);
        page.DrawTextBox("Sales grew in every region. This paragraph wraps onto a second line.", 72, 760, 300, "Helvetica", 12);
        using (doc.Group("L"))
        {
            string[] items = { "First point", "Second point" };
            for (int i = 0; i < items.Length; i++)
            {
                using (doc.Group("LI"))
                {
                    using (page.Mark("Lbl"))
                    {
                        page.DrawText($"{i + 1}.", 72, 700 - 16 * i);
                    }
                    using (page.Mark("LBody"))
                    {
                        page.DrawText(items[i], 90, 700 - 16 * i);
                    }
                }
            }
        }
        using (page.Mark("Figure", "A red square"))
        {
            page.DrawRect(450, 650, 60, 60, fill: new Color(1, 0, 0), noStroke: true);
        }
        using (page.Mark("Artifact"))
        {
            page.DrawText("Page 1", 290, 30, size: 8);
        }
        page.AddLink(72, 620, 100, 14, "https://example.com");
        var table = new Table(2, 1);
        table.AddHeaderRow("Item", "Amount");
        for (int i = 0; i < 40; i++)
        {
            table.AddRow($"Row {i + 1}", new Cell(i.ToString()) { Align = Align.Right });
        }
        table.AddRow(new Cell("Total") { Colspan = 1 }, "");
        table.AddRow(new Cell("Spanning both columns") { Colspan = 2 });
        doc.AddTable(table, 72, 600, 300, page: page, nextTop: 780);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(TaggedSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());

    [Fact]
    public void PdfPigReadsTheMarkedContent()
    {
        using var pdf = PdfDocument.Open(Sample());
        var first = pdf.GetPage(1).GetMarkedContents();
        var tagged = first.Where(m => m.MarkedContentIdentifier >= 0).ToList();
        Assert.Equal(Enumerable.Range(0, tagged.Count), tagged.Select(m => m.MarkedContentIdentifier));
        Assert.Equal(new[] { "H1", "P", "Lbl", "LBody", "Lbl", "LBody", "Figure", "TH", "TH", "TD", "TD" },
            tagged.Take(11).Select(m => m.Tag));
        string Text(UglyToad.PdfPig.Content.MarkedContentElement m) => string.Concat(m.Letters.Select(l => l.Value));
        Assert.Equal("Quarterly report", Text(tagged[0]));
        Assert.Equal("Item", Text(tagged[7]));
        Assert.Contains(first, m => m.Tag == "Artifact" && Text(m) == "Page 1");
        var second = pdf.GetPage(2).GetMarkedContents();
        Assert.Equal("Artifact", second[0].Tag); // the repeated header
        Assert.Equal("TD", second.First(m => m.MarkedContentIdentifier == 0).Tag);
    }

    [Fact]
    public void CatalogAndTree()
    {
        var reader = new PdfReader(Sample());
        PdfDictionary catalog = reader.Catalog;
        Assert.Equal("en-US", ((PdfString)catalog["Lang"]!).ToText());
        var tree = (PdfDictionary)reader.Resolve(catalog["StructTreeRoot"])!;
        Assert.Equal(2, ((PdfInteger)tree["ParentTreeNextKey"]!).Value);
        var root = (PdfDictionary)reader.Resolve(tree["K"])!;
        Assert.Equal("Document", ((PdfName)root["S"]!).Value);
        var kids = ((PdfArray)root["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.Equal(new[] { "H1", "P", "L", "Figure", "Table" }, kids.Select(k => ((PdfName)k["S"]!).Value));
        Assert.Equal("A red square", ((PdfString)kids[3]["Alt"]!).ToText());
        Assert.Equal(43, ((PdfArray)kids[4]["K"]!).Count); // the header once, then 42 rows
    }

    [Fact]
    public void UntaggedDocumentsAreUnchanged()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Hello", 72, 700);
        page.DrawRect(10, 10, 20, 20);
        string data = Encoding.Latin1.GetString(doc.ToBytes());
        Assert.DoesNotContain("BDC", data);
        Assert.DoesNotContain("BMC", data);
        Assert.DoesNotContain("StructTreeRoot", data);
        Assert.DoesNotContain("/Lang", data);
        doc.Language = "de";
        Assert.Contains("/Lang (de)", Encoding.Latin1.GetString(doc.ToBytes()));
    }

    [Fact]
    public void Checks()
    {
        var plain = new Document();
        Page plainPage = plain.AddPage();
        Assert.Throws<InvalidOperationException>(() => plainPage.Mark("P"));
        Assert.Throws<InvalidOperationException>(() => plain.Group("Sect"));
        Assert.Throws<InvalidOperationException>(() => plain.Tagged = true);
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage();
        Assert.Throws<ArgumentException>(() => page.Mark("Heading"));
        Assert.Throws<ArgumentException>(() => doc.Group("Artifact"));
        MarkedContent mark = page.Mark("Span");
        Assert.Throws<InvalidOperationException>(() => page.Mark("Span"));
        Assert.Throws<InvalidOperationException>(() => doc.ToBytes());
        mark.Dispose();
        mark.Dispose();
        StructureGroup outer = doc.Group("Sect");
        doc.Group("P");
        Assert.Throws<InvalidOperationException>(() => outer.Dispose());
        Assert.Throws<InvalidOperationException>(() => doc.ToBytes());
        byte[] before = page.Content.Data;
        Assert.Throws<ArgumentException>(() => page.DrawText("中文", 72, 700));
        Assert.Equal(before, page.Content.Data);
    }
}
