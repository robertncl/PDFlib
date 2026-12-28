using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class StructureReaderTests
{
    // Built the same way in the Python and Java suites.
    private const string RolesSha256 = "5865df8566184bb44fe04d430185cd162579a2e81d635c9cfbfadbf5ac6449f2";

    private static void Walk(StructureKid kid, string indent, List<string> lines)
    {
        switch (kid)
        {
            case StructureElement e:
                var fields = new[] { e.Type, e.Role, e.Title, e.Alt, e.ActualText, e.Language, e.Id };
                lines.Add(indent + string.Join("|", fields.Select(f => f ?? "-")) + "|" + e.Attributes.Count);
                foreach (StructureKid inner in e.Kids)
                {
                    Walk(inner, indent + " ", lines);
                }
                break;
            case StructureContent c:
                lines.Add($"{indent}#{c.Page?.ToString() ?? "-"} {c.Form} {c.Mcid}");
                break;
            case StructureObject o:
                lines.Add($"{indent}@{o.Page?.ToString() ?? "-"} {((PdfName)o.Dictionary["Subtype"]!).Value}");
                break;
        }
    }

    /// <summary>The tree and its text; testdata/structure.txt holds what every language gives.</summary>
    [Fact]
    public void SameInEveryLanguage()
    {
        var reader = new PdfReader(File.ReadAllBytes(TestData("structure.pdf")));
        var lines = new List<string>();
        foreach (StructureElement top in reader.GetStructure())
        {
            Walk(top, "", lines);
            lines.Add("--");
            lines.Add(reader.StructureText(top));
        }
        Assert.Equal(File.ReadAllText(TestData("structure.txt")), string.Join("\n", lines) + "\n");
        StructureElement paragraph = reader.GetStructure()[0].Children.First().Children.ElementAt(1);
        Assert.Equal("The first line and the second line of it, a fish and more that goes on overleaf.",
            reader.StructureText(paragraph));
    }

    [Fact]
    public void RoleMap()
    {
        TrueTypeFont font = TrueTypeFont.Open(TestData("font.ttf"));
        var doc = new Document { PdfUa = true, Language = "en" };
        doc.Info.Title = "Roles";
        doc.AddRole("Chapter", "Sect");
        doc.AddRole("Heading", "H1");
        doc.AddRole("Aside", "Note");
        Page page = doc.AddPage();
        using (doc.Group("Chapter"))
        {
            using (page.Mark("Heading"))
            {
                page.DrawText("Hello", 72, 700, font);
            }
            using (page.Mark("Aside"))
            {
                page.DrawText("world", 72, 680, font);
            }
        }
        Assert.Equal(RolesSha256, Convert.ToHexString(SHA256.HashData(doc.ToBytes())).ToLowerInvariant());
        Assert.Throws<ArgumentException>(() => page.Mark("Other"));
        Assert.Throws<ArgumentException>(() => doc.AddRole("P", "H1"));
        Assert.Throws<ArgumentException>(() => doc.AddRole("Mine", "Yours"));
        Assert.Throws<ArgumentException>(() => doc.AddRole("Chapter", "Part"));
    }

    [Fact]
    public void RoleMapHoldsForStandardTypesToo()
    {
        string[] types = { "Caption", "P", "Span", "X", "A" };
        PdfReader reader = new SharedObjectsTests.Pdf { Catalog = "/StructTreeRoot 6 0 R" }
            .Put(6, "<</K[20 0 R 21 0 R 22 0 R 23 0 R 24 0 R]/RoleMap<</Caption/P/P/P/X/Title/Title/H1/A/B/B/A>>>>")
            .Put(20, types.Length, i => $"<</S/{types[i]}/Pg 10 0 R/K 0>>").Open();
        Assert.Equal(new[] { "P", "P", "Span", "H1", "A" }, reader.GetStructure().Select(e => e.Role));
    }

    [Fact]
    public void UntaggedAndDeep()
    {
        var plain = new Document();
        plain.AddPage();
        Assert.Empty(new PdfReader(plain.ToBytes()).GetStructure());
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage();
        var groups = new Stack<StructureGroup>();
        for (int i = 0; i < 500; i++)
        {
            groups.Push(doc.Group("Sect"));
        }
        page.DrawText("deep", 72, 700);
        foreach (StructureGroup group in groups)
        {
            group.Dispose();
        }
        StructureElement element = new PdfReader(doc.ToBytes()).GetStructure()[0];
        int depth = 1;
        for (; element.Children.Any(); depth++)
        {
            element = element.Children.First();
        }
        Assert.Equal(StructureReader.MaxDepth, depth);
    }

    [Fact]
    public void SpacesBetweenPieces()
    {
        // The widths of the glyphs of a Type 3 font say how much room is a space, as its matrix may be any; and in
        // the other font code 32 has a width that no space has.
        const string content = "/P <</MCID 0>> BDC BT /F0 .125 Tf (AB) Tj 13 0 Td (C) Tj 9 0 Td (D) Tj 10 -20 Td "
            + "/F1 10 Tf (AB) Tj 11 0 Td (C) Tj 7 0 Td (D) Tj ET EMC";
        PdfReader reader = new SharedObjectsTests.Pdf
        {
            Catalog = "/StructTreeRoot 6 0 R/MarkInfo<</Marked true>>",
            Page = "/StructParents 0/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R>>>>",
        }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(6, "<</Type/StructTreeRoot/K 7 0 R/ParentTree<</Nums[0[7 0 R]]>>>>")
            .Put(7, "<</Type/StructElem/S/P/P 6 0 R/Pg 10 0 R/K 0>>")
            .Put(20, "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[48 48 48 48]>>")
            .Put(21, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[2000]/FontDescriptor<</MissingWidth 500>>>>")
            .Open();
        Assert.Equal("ABC D ABC D", reader.StructureText(reader.GetStructure()[0]));
    }
}
