using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>The structure tree kept with the pages that are merged, split or picked.</summary>
public class AssemblerTagsTests
{
    private const string All = "Document[Heading=H1[0.0] Body=P[0.1 2.0] Unknown=Other[] "
        + "Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[1.0]] TR[TD[1.1] TD[]]] Note#n1[1.2] "
        + "Figure[1.0x Caption[1.1x]] Link[0@] Body=P[2.2 Form[2@]]]";

    private static PdfReader Open(string name) => PdfReader.Open(TestData("tags/" + name));

    private static byte[] Built(string name)
    {
        PdfReader report = Open("report.pdf"), letter = Open("letter.pdf");
        var output = new Assembler();
        switch (name)
        {
            case "merged":
                return Assembler.Merge(new[] { report, letter });
            case "picked":
                output.AddPages(report, 2, 0);
                output.AddPages(letter, 0);
                output.AddPages(report, 1, 0, 0);
                output.AddPages(letter, new[] { 1 }, bookmarks: true, tags: false);
                break;
            case "plain":
                output.AddPages(report, bookmarks: true, tags: false);
                break;
            default:
                return Assembler.Split(report).SelectMany(part => part).ToArray();
        }
        return output.ToBytes();
    }

    // The same documents in the Python and Java suites.
    [Theory]
    [InlineData("merged", "c9f186f4fa4e3e4c6a9257ee9defdfbb70df0d6d40a1dae14f56b4de911b053f")]
    [InlineData("picked", "286f54a2bdd4a834fc04c415e7d585fddd65abdb073b621a9ed72312becd1fad")]
    [InlineData("plain", "6648cc6857861e137a33ec7b351224b603f161db93c6aad365cc329da9300880")]
    [InlineData("split", "212b7af4fc80356d1234fae0f9201092ff282face9d169899fbc427aa2b5ef88")]
    public void SameInEveryLanguage(string name, string expected) =>
        Assert.Equal(expected, Convert.ToHexString(SHA256.HashData(Built(name))).ToLowerInvariant());

    /// <summary>An element as its type, =role, #ID and what is in it: a page and an MCID, or @ for an object.</summary>
    internal static string Shown(StructureKid kid) => kid switch
    {
        StructureContent content => $"{content.Page}.{content.Mcid}{(content.Form != 0 ? "x" : "")}",
        StructureObject obj => $"{obj.Page}@",
        StructureElement e => e.Type + (e.Role == e.Type ? "" : "=" + e.Role) + (e.Id is null ? "" : "#" + e.Id)
            + $"[{string.Join(" ", e.Kids.Select(Shown))}]",
        _ => throw new ArgumentException("what is it?", nameof(kid)),
    };

    internal static string Tree(PdfReader reader) => string.Join(" ", reader.GetStructure().Select(Shown));

    private static string Tree(byte[] data)
    {
        var reader = new PdfReader(data);
        Check(reader);
        return Tree(reader);
    }

    private static PdfDictionary DictionaryOf(PdfReader reader, PdfObject? obj) =>
        reader.Resolve(obj) is PdfStream stream ? stream.Dictionary : (PdfDictionary)reader.Resolve(obj);

    private static PdfDictionary Root(PdfReader reader) => DictionaryOf(reader, reader.Catalog.Get("StructTreeRoot"));

    private static IEnumerable<PdfObject> ListOf(PdfObject? obj) =>
        obj is PdfArray array ? array : obj is null ? Array.Empty<PdfObject>() : new[] { obj };

    private static int Number(PdfObject? obj) => (int)((PdfInteger)obj!).Value;

    /// <summary>The keys and values of a number tree.</summary>
    private static List<PdfObject> Numbers(PdfReader reader, PdfObject? tree)
    {
        PdfDictionary node = DictionaryOf(reader, tree);
        var all = (reader.Resolve(node.Get("Nums")) as PdfArray ?? new PdfArray()).ToList();
        all.AddRange((reader.Resolve(node.Get("Kids")) as PdfArray ?? new PdfArray()).SelectMany(kid => Numbers(reader, kid)));
        return all;
    }

    /// <summary>Every content's element is the one that the parent tree has for it, and everything there is reachable.</summary>
    internal static void Check(PdfReader reader)
    {
        PdfDictionary root = Root(reader);
        List<PdfObject> nums = Numbers(reader, root.Get("ParentTree"));
        var parents = new List<(int Key, int Mcid, PdfObject Element)>(); // -1 for an object
        for (int i = 0; i < nums.Count; i += 2)
        {
            int key = Number(nums[i]);
            Assert.True(parents.Count == 0 || parents[^1].Key < key);
            parents.AddRange(reader.Resolve(nums[i + 1]) is PdfArray entry ? entry.Select((e, mcid) => (key, mcid, e)) : new[] { (key, -1, nums[i + 1]) });
        }
        Assert.True(Number(root.Get("ParentTreeNextKey")) > parents[^1].Key);
        var found = new HashSet<(int, int, PdfObject)>();
        var stack = new Stack<(PdfObject Element, PdfObject Above, PdfObject? Page)>();
        foreach (PdfObject kid in ListOf(root.Get("K")))
        {
            stack.Push((kid, reader.Catalog.Get("StructTreeRoot")!, null));
        }
        while (stack.Count > 0)
        {
            var (reference, above, page) = stack.Pop();
            PdfDictionary element = DictionaryOf(reader, reference);
            Assert.Equal(above, element.Get("P"));
            page = element.Get("Pg") ?? page;
            foreach (PdfObject kid in ListOf(reader.Resolve(element.Get("K")) as PdfArray ?? element.Get("K")))
            {
                if (kid is PdfReference)
                {
                    stack.Push((kid, reference, page));
                }
                else if (kid is PdfInteger mcid)
                {
                    found.Add((Number(DictionaryOf(reader, page).Get("StructParents")), Number(mcid), reference));
                }
                else if (((PdfDictionary)kid).Get("Obj") is { } obj)
                {
                    found.Add((Number(DictionaryOf(reader, obj).Get("StructParent")), -1, reference));
                }
                else
                {
                    var content = (PdfDictionary)kid;
                    PdfDictionary holder = DictionaryOf(reader, content.Get("Stm") ?? content.Get("Pg") ?? page);
                    found.Add((Number(holder.Get("StructParents")), Number(content.Get("MCID")), reference));
                }
            }
        }
        Assert.Equal(parents.Where(p => p.Element is not PdfNull).Select(p => (p.Key, p.Mcid, p.Element)), found.OrderBy(f => (f.Item1, f.Item2)));
    }

    private static string Text(PdfObject? obj) => Encoding.Latin1.GetString(obj!.ToBytes());

    [Fact]
    public void Merged()
    {
        Assert.Equal(All, Tree(Open("report.pdf")));
        Assert.Equal(All + " Heading_3=H2[3.0] Table[Caption_2=P[3.3] TR[TH#h1_2[3.1] TD[3.2]]] Unknown_2=P[4.0]", Tree(Built("merged")));
        var reader = new PdfReader(Built("merged"));
        PdfDictionary root = Root(reader);
        Assert.Equal("<< /Heading /H1 /Body /P /Unknown /Other /Heading_3 /H2 /Caption_2 /P /Unknown_2 /P >>", Text(root.Get("RoleMap")));
        var classes = (PdfDictionary)root.Get("ClassMap")!;
        Assert.Equal(new[] { "intro", "plain", "intro_2" }, classes.Select(c => c.Key));
        Assert.Equal("<< /O /Layout /SpaceBefore 12 >>", Text(reader.Resolve(classes.Get("intro"))));
        Assert.Equal("<< /O /Layout /SpaceBefore 24 >>", Text(reader.Resolve(classes.Get("intro_2"))));
        var names = (PdfArray)DictionaryOf(reader, root.Get("IDTree")).Get("Names")!;
        Assert.Equal("(h1) (h1_2) (h2) (n1)", string.Join(" ", names.OfType<PdfString>().Select(Text)));
        PdfDictionary row = DictionaryOf(reader, DictionaryOf(reader, names[3]).Get("P")); // of the second document
        PdfDictionary cell = DictionaryOf(reader, ((PdfArray)row.Get("K")!)[1]);
        PdfDictionary attributes = DictionaryOf(reader, ((PdfArray)reader.Resolve(cell.Get("A")))[0]);
        Assert.Equal("[(h1_2) (h9)]", Text(reader.Resolve(attributes.Get("Headers"))));
        Assert.Equal("<< /Marked true /UserProperties true >>", Text(reader.Catalog.Get("MarkInfo")));
        Assert.Single((PdfArray)root.Get("Namespaces")!);
        Assert.False(reader.Catalog.ContainsKey("Lang"));
        List<StructureElement> top = reader.GetStructure();
        Assert.Equal(new[] { "en", "de", "de", "de-AT" }, top.Select(e => e.Language));
        Assert.StartsWith("Report\nText that goes on on the last page\nYear", reader.StructureText(top[0]));
    }

    [Fact]
    public void Parts()
    {
        List<byte[]> parts = Assembler.Split(Open("report.pdf"));
        Assert.Equal(new[]
        {
            "Document[Heading=H1[0.0] Body=P[0.1] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4]]] Link[0@]]",
            "Document[Table[TR[TD[0.0]] TR[TD[0.1] TD[]]] Note#n1[0.2] Figure[0.0x Caption[0.1x]]]",
            "Document[Body=P[0.0] Unknown=Other[] Body=P[0.2 Form[0@]]]",
        }, parts.Select(Tree));
        var first = new PdfReader(parts[0]);
        Assert.Equal("(en)", Text(first.Catalog.Get("Lang")));
        PdfDictionary link = DictionaryOf(first, ((PdfArray)DictionaryOf(first, Root(first).Get("K")).Get("K")!)[3]);
        Assert.Equal("[null null]", Text(link.Get("Ref"))); // to elements of other pages
        byte[] again = Assembler.Merge(new[] { new PdfReader(Assembler.Merge(new[] { Open("report.pdf") })) });
        Assert.Equal(All, Tree(again));
        Assert.Equal(again, Assembler.Merge(new[] { new PdfReader(again) }));
    }

    [Fact]
    public void Picked()
    {
        Assert.Equal("Document[Body=P[0.0 1.1] Unknown=Other[] Body=P[0.2 Form[0@]] Heading=H1[1.0] "
            + "Table[TR[TH#h1[1.2] TH#h2[1.3]] TR[TD[1.4]]] Link[1@]] "
            + "Heading_3=H2[2.0] Table[Caption_2=P[2.3] TR[TH#h1_2[2.1] TD[2.2]]] "
            + "Document[Table[TR[TD[3.0] TD[4.4]] TR[TD[3.1] TD[]] TR[TH#h1_3[4.2] TH#h2_2[4.3]]] Note#n1[3.2] "
            + "Figure[3.0x Caption[3.1x]] Heading=H1[4.0] Body=P[4.1]] "
            + "Document[Heading=H1[5.0] Body=P[5.1] Table[TR[TH#h1_4[5.2] TH#h2_3[5.3]] TR[TD[5.4]]]]", Tree(Built("picked")));
        var reader = new PdfReader(Built("picked"));
        // The last page has no tags: the file does not say that it has them, and each element says its language.
        Assert.Equal("<< /UserProperties true >>", Text(reader.Catalog.Get("MarkInfo")));
        Assert.False(reader.Catalog.ContainsKey("Lang"));
        Assert.Equal(new[] { "en", "de", "de", "en", "en" }, reader.GetStructure().Select(e => e.Language));
        Assert.False(reader.Pages[6].ContainsKey("StructParents"));
    }

    /// <summary>Two pages, with elements that say what is on both of them, on one, or on none.</summary>
    private static PdfReader CutDocument() => Tagged(2, "20 0 R")
        .Put(20, "<</S/Document/K[21 0 R 22 0 R 23 0 R 24 0 R]/T(both T)/Alt(both Alt)/ActualText(both ActualText)/E(both E)"
            + "/Phoneme(both Phoneme)/AF[30 0 R]/Lang(en)/A[<</O/Table/Summary(both Summary)/RowSpan 1>>0"
            + "<</O/UserProperties/P[<</N(n)/V(both V)>>]>>1 31 0 R]>>")
        .Put(21, "<</S/P/K 0/Pg 10 0 R/Alt(one Alt)/A 32 0 R>>")
        .Put(22, "<</S/Figure/Pg 11 0 R/Alt(two Alt)>>").Put(23, "<</S/Figure/Alt(none Alt)>>")
        .Put(24, "<</S/Table/K[<</S/TD/K 1/Pg 11 0 R/A 33 0 R>><</S/TD/T(two T)>>]"
            + "/ActualText(two ActualText)/A 31 0 R>>")
        .Put(30, "<</Type/Filespec/F(both F)>>").Put(31, "<</O/PrintField/Desc(any Desc)/Role/tv>>")
        .Put(32, "<</O/UserProperties/P[<</N(n)/V(one V)>>]>>")
        .Put(33, "<</O/UserProperties/P[<</N(n)/V(two V)>>]>>").Open();

    private static string Said(byte[] data) => string.Join(", ", Regex.Matches(Encoding.Latin1.GetString(data),
        @"(?<=\()(any|both|none|one|two) \w+(?=\))").Select(m => m.Value).Distinct().OrderBy(s => s, StringComparer.Ordinal));

    [Fact]
    public void ElementsThatAreCutDoNotSayWhatIsLeftOut()
    {
        List<byte[]> parts = Assembler.Split(CutDocument());
        Assert.Equal(new[] { "one Alt, one V", "any Desc, two ActualText, two T, two V" }, parts.Select(Said));
        Assert.Equal(new[] { "Document[P[0.0] Figure[] Figure[]]", "Document[Table[TD[0.1] TD[]]]" }, parts.Select(Tree));
        Assert.Equal("e1853be8b7e090ed6ceb9595e73c65859e291aaa83cf5f0cce8761b2422ee8e1", // as in Python and Java
            Convert.ToHexString(SHA256.HashData(parts.SelectMany(part => part).ToArray())).ToLowerInvariant());
        // With all of the pages nothing is left out, in any order; pages that are added apart are cut.
        const string every = "any Desc, both ActualText, both Alt, both E, both F, both Phoneme, both Summary, both T, both V, "
            + "none Alt, one Alt, one V, two ActualText, two Alt, two T, two V";
        Assert.Equal(every, Said(Assembler.Merge(new[] { CutDocument() })));
        var turned = new Assembler();
        turned.AddPages(CutDocument(), 1, 0);
        Assert.Equal(every, Said(turned.ToBytes()));
        var apart = new Assembler();
        PdfReader reader = CutDocument();
        apart.AddPages(reader, 0);
        apart.AddPages(reader, 1);
        Assert.Equal("any Desc, one Alt, one V, two ActualText, two T, two V", Said(apart.ToBytes()));
    }

    [Fact]
    public void WithoutTags()
    {
        var reader = new PdfReader(Built("plain"));
        Assert.False(reader.Catalog.ContainsKey("StructTreeRoot") || reader.Catalog.ContainsKey("MarkInfo"));
        Assert.DoesNotContain("/Struct", Encoding.Latin1.GetString(Built("plain")));
    }

    private static string Refs(int first, int count) => string.Join(" ", Enumerable.Range(first, count).Select(i => $"{i} 0 R"));

    private static string Times(string text, int count) => string.Concat(Enumerable.Repeat(text, count));

    private static SharedObjectsTests.Pdf Tagged(int pages, string top, string more = "") =>
        new SharedObjectsTests.Pdf { Catalog = "/StructTreeRoot 3 0 R", Pages = pages }.Put(3, $"<</K[{top}]{more}>>");

    [Fact]
    public void TypesThatStandForOthers()
    {
        static PdfReader Document(string types, string roleMap)
        {
            string[] names = types.Split(' ');
            return Tagged(1, Refs(20, names.Length), $"/RoleMap<<{roleMap}>>")
                .Put(20, names.Length, i => $"<</S/{names[i]}/Pg 10 0 R/K {20 + i}>>").Open();
        }

        byte[] data = Assembler.Merge(new[]
        {
            Document("X Y Caption", "/X/Title/Caption/P"), Document("X Title Caption Y", "/X/Title/Title/H1/Y/X"),
            Document("Title X", "/Title/H1/X/X"), Document("Y X", "/Y/X"),
        });
        Assert.Equal("X=Title Y=Y Caption_2=P X_2=H1 Title_2=H1 Caption=Caption Y_2=H1 Title_2=H1 X_3=X_3 Y_3=X_3 X_3=X_3",
            string.Join(" ", new PdfReader(data).GetStructure().Select(e => $"{e.Type}={e.Role}")));
    }

    [Fact]
    public void DamagedTreesStaySmall()
    {
        var watch = Stopwatch.StartNew();
        // Loops, elements that several others have, content that is on no page, and what is no element.
        PdfReader odd = Tagged(1, "20 0 R 20 0 R 21 0 R 23 0 R 24 0 R 3 0 R 0")
            .Put(20, "<</S/P/K[20 0 R 21 0 R 22 0 R 0 [1 [2]] null (a)]/Pg 10 0 R>>").Put(21, "<</S/Span/K 20 0 R>>")
            .Put(22, "<</S/Span/K[<</Type/MCR/MCID 5/Pg 99 0 R>><</Type/MCR/MCID -1/Pg 10 0 R>><</Type/OBJR/Obj 10 0 R>>7]>>")
            .Put(23, "<</K 1/Pg 10 0 R>>").Put(24, "<</S/Div/K[]>>").Open();
        Assert.Equal("P[Span[0.7] 0.0] Div[]", Tree(Assembler.Merge(new[] { odd })));
        // A number that is large needs no list that is as long.
        List<byte[]> large = Assembler.Split(Tagged(50, Refs(100, 50))
            .Put(100, 50, i => $"<</S/P/K 2147483647/Pg {10 + i} 0 R>>").Open());
        Assert.Equal(50, large.Count);
        Assert.All(large, part => Assert.True(part.Length < 40_000));
        // One list of what many elements have, and one list of attributes with an ID that gets a new name.
        PdfReader cells = Tagged(1, Refs(100, 300), "/ClassMap<</big 94 0 R>>")
            .Put(100, 300, _ => "<</S/TD/K 90 0 R/Pg 10 0 R/ID(a)/A 91 0 R/Lang 94 0 R/C 95 0 R>>")
            .Put(90, $"[{Times("0 ", 100)}]").Put(91, $"[{Times("92 0 R ", 200)}]")
            .Put(92, $"<</O/Table/Headers 93 0 R/X({Times("x", 9000)})>>").Put(93, $"[{Times("(a)", 3000)}]")
            .Put(94, $"({Times("y", 50_000)})").Put(95, $"[{Times("/big ", 200)}]").Open();
        Assert.True(Assembler.Merge(new[] { cells, cells }).Length < 1_500_000);
        // One list of attributes that are left out of many elements.
        PdfReader tables = Tagged(2, Refs(100, 300))
            .Put(100, 300, _ => "<</S/Table/K[0<</Type/MCR/MCID 0/Pg 11 0 R>>]/Pg 10 0 R/A 91 0 R>>")
            .Put(91, $"[{Times("92 0 R ", 200)}]").Put(92, $"<</O/Table/Summary(a)/X({Times("x", 9000)})>>").Open();
        Assert.All(Assembler.Split(tables), part => Assert.True(part.Length < 100_000));
        PdfReader deep = Tagged(2, "100 0 R").Put(100, 5000, i => $"<</S/P/K[{101 + i} 0 R]/Pg 11 0 R>>").Open();
        Assert.False(new PdfReader(Assembler.Merge(new[] { deep })).Catalog.ContainsKey("StructTreeRoot"));
        Assert.True(watch.Elapsed.TotalSeconds < 10);
    }

    [Fact]
    public void LongNamesAndIdsAreNotCopiedForEachElement()
    {
        static PdfReader Document(int size) => Tagged(1, Refs(100, 600), $"/ClassMap<</big<</O/Layout/Size {size}>>>>")
            .Put(100, 300, _ => "<</S/TD/K 0/Pg 10 0 R/ID(a)/C 95 0 R>>")
            .Put(400, 300, _ => "<</S/TD/K 0/Pg 10 0 R/C[/big 95 0 R 1]/A<</O/Table/Headers[(a) 94 0 R]>>>>")
            .Put(94, $"({Times("y", 50_000)})").Put(95, $"/{Times("x", 50_000)}").Open();

        byte[] data = Assembler.Merge(new[] { Document(1), Document(2) });
        Assert.True(data.Length < 600_000);
        Assert.Equal("acbe3f032b1f25651e5dbe762bbde635058d5f85f5cde348b20399af41ce4229", Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
    }

    [Fact]
    public void SplittingALargeTreeIsQuick()
    {
        const int pages = 1500;
        PdfReader reader = Tagged(pages, "4 0 R", $"/Namespaces[{Times("5 0 R ", 20_000)}]")
            .Put(4, $"<</S/Document/K[{Refs(2000, 20 * pages)}]>>").Put(5, "<</NS(a)>>")
            .Put(2000, 20 * pages, i => $"<</S/P/P 4 0 R/K {i % 20}/Pg {10 + (i / 20)} 0 R>>").Open();
        var watch = Stopwatch.StartNew();
        List<byte[]> parts = Assembler.Split(reader);
        Assert.True(watch.Elapsed.TotalSeconds < 15);
        Assert.Equal($"Document[{string.Join(" ", Enumerable.Range(0, 20).Select(i => $"P[0.{i}]"))}]", Tree(parts[^1]));
    }
}
