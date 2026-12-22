using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;

namespace PdfLib.Tests;

public class StructureTests
{
    private const string TaggedSha256 = "57083965e6ec845c283f9b73cb7b13177d7b091950e98ccd4a572d5a5376a194";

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
        Assert.Equal(3, ((PdfInteger)tree["ParentTreeNextKey"]!).Value); // two pages and a link
        var root = (PdfDictionary)reader.Resolve(tree["K"])!;
        Assert.Equal("Document", ((PdfName)root["S"]!).Value);
        var kids = ((PdfArray)root["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.Equal(new[] { "H1", "P", "L", "Figure", "Link", "Table" }, kids.Select(k => ((PdfName)k["S"]!).Value));
        Assert.Equal("A red square", ((PdfString)kids[3]["Alt"]!).ToText());
        Assert.Equal(43, ((PdfArray)kids[5]["K"]!).Count); // the header once, then 42 rows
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

    private static byte[] Annotated()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(), last = doc.AddPage();
        using (page.Mark("Link"))
        {
            page.DrawText("our site", 72, 780);
            page.AddLink(72, 777, 44, 14, "https://example.com/a", "Our web site");
        }
        using (doc.Group("Link")) // one link on two lines
        {
            page.DrawText("a link on", 72, 760);
            page.AddPageLink(72, 757, 60, 14, last, 700, "The last page");
            page.DrawText("two lines", 72, 746);
            page.AddPageLink(72, 743, 60, 14, last, 700, "The last page");
        }
        using (page.Mark("P"))
        {
            page.DrawText("noted", 72, 720);
            page.AddNote(110, 716, "A note", "Me");
        }
        page.AddHighlight(72, 717, 30, 12, contents: "Look here");
        using (page.Mark("Artifact"))
        {
            page.DrawText("Page 1", 290, 30, size: 8);
            page.AddSquare(280, 25, 60, 16);
        }
        using (doc.Group("Form", "Your name"))
        {
            page.AddTextField("name", 72, 680, 200, 18, "Ann");
        }
        page.AddCheckbox("agree", 72, 650, isChecked: true);
        page.AddRadioGroup("size", new[] { ("S", 72.0, 630.0), ("L", 100.0, 630.0) }, "L");
        page.AddComboBox("color", 72, 600, 100, 18, new[] { "red", "blue" }, "red");
        last.AddLink(10, 10, 20, 20, "https://example.com/b");
        doc.AddHtml("<h1 id=\"top\">Links</h1><p>Read <a href=\"https://example.com/r\">our <b>long report</b> about "
            + string.Concat(Enumerable.Repeat("very ", 30))
            + "many lines</a>, or <a href=\"#top\">go up</a><a href=\"#gone\">!</a>.</p>",
            new HtmlOptions { PageSize = new PageSize(300, 400) });
        return doc.ToBytes();
    }

    [Fact]
    public void AnnotationsAreInTheStructureTree() =>
        Assert.Equal("17abffd50f01a79a7eb8b67346ec517a6f3075754becd564368fef9f46d54e05",
            Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(Annotated())).ToLowerInvariant());

    [Fact]
    public void DeepGroupsAreWrittenWithoutRecursion()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage();
        var groups = new Stack<StructureGroup>();
        for (int i = 0; i < 20000; i++)
        {
            groups.Push(doc.Group("Sect"));
        }
        page.DrawText("deep", 72, 700);
        foreach (StructureGroup group in groups)
        {
            group.Dispose();
        }
        Assert.NotEmpty(doc.ToBytes());
    }
}
