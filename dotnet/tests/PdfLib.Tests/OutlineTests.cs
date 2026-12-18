using System.Security.Cryptography;
using UglyToad.PdfPig;
using UglyToad.PdfPig.Annotations;
using UglyToad.PdfPig.Outline;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class OutlineTests
{
    // The same document must produce these exact bytes in every language.
    private const string LinkedSha256 = "bd4da2a843cba3b520f7047488ede4a23511308fdddf78651b9d0b44ee6fe021";

    internal static Document LinkedDocument()
    {
        var doc = new Document();
        Page p1 = doc.AddPage(), p2 = doc.AddPage(), p3 = doc.AddPage();
        p1.DrawText("Visit the site", 72, 700);
        p1.AddLink(72, 696, 80, 16, "https://example.com/a?b=c&d=(e)");
        p1.AddPageLink(72, 650, 100, 14, p3, top: 792);
        p3.AddPageLink(72, 72, 50, 20.5, p1);
        Bookmark chapter = doc.AddBookmark("Chapter 1", p1);
        chapter.Add("Section 1.1", p1, top: 500);
        Bookmark section = chapter.Add("Section 1.2", p2, top: 700.25, open: false);
        section.Add("Detail", p3);
        doc.AddBookmark("Chapter 2", p3);
        doc.AddBookmark("Ünïcode ✓", p2);
        return doc;
    }

    private static OutlineItem Item(string title, int? page, double? top, bool open, params OutlineItem[] children) =>
        new(title, page, top, open, children);

    [Fact]
    public void LinkedIsIdenticalAcrossLanguages() =>
        Assert.Equal(LinkedSha256, Convert.ToHexString(SHA256.HashData(LinkedDocument().ToBytes())).ToLowerInvariant());

    [Fact]
    public void OutlineRoundTrip()
    {
        var reader = new PdfReader(LinkedDocument().ToBytes());
        Assert.False(reader.IsRepaired);
        Assert.Equal(new[]
        {
            Item("Chapter 1", 0, null, true,
                Item("Section 1.1", 0, 500.0, false),
                Item("Section 1.2", 1, 700.25, false, Item("Detail", 2, null, false))),
            Item("Chapter 2", 2, null, false),
            Item("Ünïcode ✓", 1, null, false),
        }, reader.GetOutline());
        PdfDictionary catalog = reader.Catalog;
        Assert.Equal(new PdfName("UseOutlines"), catalog.Get("PageMode"));
        var outlines = (PdfDictionary)reader.Resolve(catalog.Get("Outlines"));
        Assert.Equal(new PdfInteger(5), outlines.Get("Count")); // three top-level items, two under the open chapter
        var first = (PdfDictionary)reader.Resolve(outlines.Get("First"));
        Assert.Equal(new PdfInteger(2), first.Get("Count"));
        var second = (PdfDictionary)reader.Resolve(first.Get("Last"));
        Assert.Equal(new PdfInteger(-1), second.Get("Count")); // closed, one item inside
    }

    [Fact]
    public void Links()
    {
        var reader = new PdfReader(LinkedDocument().ToBytes());
        IReadOnlyList<PdfDictionary> pages = reader.Pages;
        IReadOnlyList<PdfReference?> refs = reader.PageReferences;
        var annots = (PdfArray)pages[0].Get("Annots")!;
        var uri = (PdfDictionary)reader.Resolve(annots[0]);
        var toPage = (PdfDictionary)reader.Resolve(annots[1]);
        Assert.Equal(new PdfName("Link"), uri.Get("Subtype"));
        Assert.Equal(PdfArray.Of(72, 696, 152, 712), uri.Get("Rect"));
        Assert.Equal(new PdfString(B("https://example.com/a?b=c&d=(e)")), ((PdfDictionary)uri.Get("A")!).Get("URI"));
        Assert.Equal(PdfArray.Of(refs[2], new PdfName("XYZ"), null, 792, null), toPage.Get("Dest"));
        var back = (PdfDictionary)reader.Resolve(((PdfArray)pages[2].Get("Annots")!)[0]);
        Assert.Equal(PdfArray.Of(72, 72, 122, 92.5), back.Get("Rect"));
        Assert.Equal(PdfArray.Of(refs[0], new PdfName("Fit")), back.Get("Dest"));
        Assert.False(pages[1].ContainsKey("Annots"));
    }

    [Fact]
    public void AgreesWithPdfPig()
    {
        // PdfPig, written separately, reads the same bookmarks and links.
        using var pdf = PdfDocument.Open(LinkedDocument().ToBytes());
        Assert.True(pdf.TryGetBookmarks(out Bookmarks? bookmarks));
        var seen = new List<string>();
        void Walk(IReadOnlyList<BookmarkNode> nodes, string indent)
        {
            foreach (BookmarkNode node in nodes)
            {
                seen.Add(indent + node.Title + "@" + ((DocumentBookmarkNode)node).PageNumber);
                Walk(node.Children, indent + " ");
            }
        }
        Walk(bookmarks!.Roots, "");
        Assert.Equal(new[] { "Chapter 1@1", " Section 1.1@1", " Section 1.2@2", "  Detail@3", "Chapter 2@3", "Ünïcode ✓@2" }, seen);
        UglyToad.PdfPig.Annotations.Annotation link = pdf.GetPage(1).ExperimentalAccess.GetAnnotations().First();
        Assert.Equal(AnnotationType.Link, link.Type);
    }

    [Fact]
    public void Checks()
    {
        var doc = new Document();
        var other = new Document();
        Page page = doc.AddPage();
        Page foreign = other.AddPage();
        Assert.Throws<ArgumentException>(() => page.AddLink(0, 0, 10, 10, "https://example.com/é"));
        Assert.Throws<ArgumentException>(() => page.AddLink(0, 0, 10, 10, ""));
        Assert.Throws<ArgumentException>(() => page.AddLink(0, 0, 0, 10, "https://example.com"));
        Assert.Throws<ArgumentException>(() => page.AddLink(double.NaN, 0, 10, 10, "https://example.com"));
        Assert.Throws<ArgumentException>(() => page.AddPageLink(0, 0, 10, 10, foreign));
        Assert.Throws<ArgumentException>(() => doc.AddBookmark("x", foreign));
        Assert.Throws<ArgumentException>(() => doc.AddBookmark("x", page, top: double.PositiveInfinity));
        Assert.Empty(doc.Bookmarks); // nothing was added by the calls that failed
    }

    [Fact]
    public void NoOutline()
    {
        var doc = new Document();
        doc.AddPage();
        var reader = new PdfReader(doc.ToBytes());
        Assert.Empty(reader.GetOutline());
        Assert.False(reader.Catalog.ContainsKey("Outlines"));
        Assert.False(reader.Catalog.ContainsKey("PageMode"));
    }

    [Fact]
    public void ManyBookmarksAreQuick()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        Bookmark parent = doc.AddBookmark("Root", page);
        for (int i = 0; i < 20_000; i++)
        {
            parent.Add($"Item {i}", page);
        }
        var watch = System.Diagnostics.Stopwatch.StartNew();
        List<OutlineItem> items = new PdfReader(doc.ToBytes()).GetOutline();
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(5));
        Assert.Equal(20_000, items[0].Children.Count);
        Assert.Equal("Item 19999", items[0].Children[^1].Title);
    }

    /// <summary>A one-page file whose outline <paramref name="build"/> makes; it returns entries for the catalog.</summary>
    private static PdfReader WithOutline(Func<PdfWriter, PdfReference, PdfReference, PdfDictionary?> build)
    {
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 100, 100)));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        PdfReference outlines = writer.Reserve();
        var catalog = new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages).Set("Outlines", outlines);
        PdfDictionary? extra = build(writer, page, outlines);
        if (extra is not null)
        {
            foreach (var (key, value) in extra)
            {
                catalog.Set(key, value);
            }
        }
        return new PdfReader(writer.ToBytes(writer.Add(catalog)));
    }

    [Fact]
    public void LoopsInTheOutlineEnd()
    {
        PdfReader reader = WithOutline((writer, page, outlines) =>
        {
            PdfReference a = writer.Reserve(), b = writer.Reserve();
            // a's Next is b, b's Next is a again; b's First is a: both are loops.
            writer.Set(a, new PdfDictionary().Set("Title", new PdfString(B("A"))).Set("Next", b)
                .Set("Dest", PdfArray.Of(page, new PdfName("Fit"))));
            writer.Set(b, new PdfDictionary().Set("Title", new PdfString(B("B"))).Set("Next", a).Set("First", a).Set("Count", 1));
            writer.Set(outlines, new PdfDictionary().Set("First", a));
            return null;
        });
        Assert.Equal(new[] { Item("A", 0, null, false), Item("B", null, null, true) }, reader.GetOutline());
    }

    [Fact]
    public void DeepOutlineIsCut()
    {
        PdfReader reader = WithOutline((writer, page, outlines) =>
        {
            PdfReference[] items = Enumerable.Range(0, 200).Select(_ => writer.Reserve()).ToArray();
            for (int i = 0; i < items.Length; i++)
            {
                var item = new PdfDictionary().Set("Title", new PdfString(B(i.ToString())));
                if (i + 1 < items.Length)
                {
                    item.Set("First", items[i + 1]);
                }
                writer.Set(items[i], item);
            }
            writer.Set(outlines, new PdfDictionary().Set("First", items[0]));
            return null;
        });
        IReadOnlyList<OutlineItem> items = reader.GetOutline();
        int depth = 0;
        while (items.Count > 0)
        {
            depth++;
            items = items[0].Children;
        }
        Assert.Equal(64, depth);
    }

    [Fact]
    public void NamedDestinationsAndActions()
    {
        PdfReader reader = WithOutline((writer, page, outlines) =>
        {
            PdfReference x = writer.Reserve(), y = writer.Reserve(), z = writer.Reserve();
            writer.Set(x, new PdfDictionary().Set("Title", new PdfString(B("By name"))).Set("Dest", new PdfName("old")).Set("Next", y));
            writer.Set(y, new PdfDictionary().Set("Title", new PdfString(B("þÿ\0N\0e\0w")))
                .Set("Dest", new PdfString(B("new"))).Set("Next", z));
            writer.Set(z, new PdfDictionary().Set("Title", new PdfString(B("Action \u0080")))
                .Set("A", new PdfDictionary().Set("S", new PdfName("GoTo")).Set("D", PdfArray.Of(page, new PdfName("FitH"), 42))));
            writer.Set(outlines, new PdfDictionary().Set("First", x));
            PdfReference leaf = writer.Reserve();
            PdfReference root = writer.Add(new PdfDictionary().Set("Kids", PdfArray.Of(leaf, leaf))); // read once
            writer.Set(leaf, new PdfDictionary().Set("Names", PdfArray.Of(new PdfString(B("new")),
                    new PdfDictionary().Set("D", PdfArray.Of(page, new PdfName("XYZ"), 0, 9, 0))))
                .Set("Kids", PdfArray.Of(root)));
            return new PdfDictionary()
                .Set("Dests", new PdfDictionary().Set("old", PdfArray.Of(page, new PdfName("XYZ"), null, 7, null)))
                .Set("Names", new PdfDictionary().Set("Dests", root));
        });
        Assert.Equal(new[] { Item("By name", 0, 7.0, false), Item("New", 0, 9.0, false), Item("Action •", 0, 42.0, false) },
            reader.GetOutline());
    }

    [Fact]
    public void TextStrings()
    {
        Assert.Equal("˘•“€é�", new PdfString(B("\u0018\u0080\u008d é\u007f")).ToText());
        Assert.Equal("A\U0001F600", new PdfString(B("þÿ\0AØ=Þ\0")).ToText());
        Assert.Equal("café", new PdfString(B("ï»¿cafÃ©")).ToText());
        Assert.Equal("Ünïcode ✓", PdfString.Text("Ünïcode ✓").ToText());
    }

    [Fact]
    public void SharedTitleIsReadOnce()
    {
        // Many items with one long title: each must not get its own copy.
        PdfReader reader = WithOutline((writer, page, outlines) =>
        {
            PdfReference title = writer.Add(new PdfString(B(new string('t', 10_000))));
            var items = Enumerable.Range(0, 100).Select(_ => writer.Reserve()).ToArray();
            for (int i = 0; i < items.Length; i++)
            {
                var entry = new PdfDictionary().Set("Title", title).Set("Parent", outlines);
                if (i + 1 < items.Length)
                {
                    entry.Set("Next", items[i + 1]);
                }
                writer.Set(items[i], entry);
            }
            writer.Set(outlines, new PdfDictionary().Set("First", items[0]).Set("Last", items[^1]).Set("Count", items.Length));
            return null;
        });
        var found = reader.GetOutline();
        Assert.Equal(100, found.Count);
        Assert.Equal(new string('t', 10_000), found[0].Title);
        Assert.All(found, item => Assert.Same(found[0].Title, item.Title));
    }
}
