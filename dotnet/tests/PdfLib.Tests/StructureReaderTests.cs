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
}
