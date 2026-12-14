using System.Security.Cryptography;
using UglyToad.PdfPig;
using UglyToad.PdfPig.Outline;

namespace PdfLib.Tests;

public class AssemblerOutlineTests
{
    private const string OutlineSampleSha256 = "e0c932ac3b3ed31d0ab17104e610d915bd1a0c8a3d9924176020a66192dfaa88";

    /// <summary>Three pages with bookmarks: built the same way in the Python and Java suites.</summary>
    private static PdfReader Bookmarked()
    {
        var doc = new Document();
        var pages = new List<Page>();
        for (int i = 0; i < 3; i++)
        {
            Page page = doc.AddPage();
            page.DrawText($"Page {i + 1}", 72, 700);
            pages.Add(page);
        }
        Bookmark one = doc.AddBookmark("Chapter 1", pages[0]);
        one.Add("Section 1.1", pages[1], top: 500);
        Bookmark two = doc.AddBookmark("Chapter 2", pages[2], open: false);
        two.Add("Section 2.1", pages[2], top: 300);
        doc.AddBookmark("Árvíztűrő", pages[1]);
        return new PdfReader(doc.ToBytes());
    }

    /// <summary>Built the same way in the Python and Java suites; see OutlineSampleSha256.</summary>
    private static byte[] OutlineSample()
    {
        PdfReader source = Bookmarked();
        var output = new Assembler();
        output.AddPages(source);
        output.AddPages(source, 2, 1);
        output.AddPages(source, new[] { 0 }, bookmarks: false);
        return output.ToBytes();
    }

    private static List<string> Flat(IReadOnlyList<OutlineItem> items)
    {
        var output = new List<string>();
        var stack = new Stack<(OutlineItem Item, int Depth)>();
        for (int i = items.Count - 1; i >= 0; i--)
        {
            stack.Push((items[i], 0));
        }
        while (stack.Count > 0)
        {
            var (item, depth) = stack.Pop();
            string top = item.Top is double t ? t.ToString("0.0", System.Globalization.CultureInfo.InvariantCulture) : "null";
            output.Add($"{depth} {item.Title} {item.Page?.ToString() ?? "null"} {top} {item.Open.ToString().ToLowerInvariant()}");
            for (int i = item.Children.Count - 1; i >= 0; i--)
            {
                stack.Push((item.Children[i], depth + 1));
            }
        }
        return output;
    }

    [Fact]
    public void BookmarksAreKept()
    {
        var reader = new PdfReader(OutlineSample());
        Assert.Equal(6, reader.Pages.Count);
        // Items without children read as closed: only a parent has a Count to say otherwise.
        Assert.Equal(new[]
        {
            "0 Chapter 1 0 null true", "1 Section 1.1 1 500.0 false",
            "0 Chapter 2 2 null false", "1 Section 2.1 2 300.0 false",
            "0 Árvíztűrő 1 null false",
            "0 Chapter 1 4 null true", "1 Section 1.1 4 500.0 false",
            "0 Chapter 2 3 null false", "1 Section 2.1 3 300.0 false",
            "0 Árvíztűrő 4 null false",
        }, Flat(reader.GetOutline()));
    }

    [Fact]
    public void OutlineSampleIsIdenticalAcrossLanguages()
    {
        Assert.Equal(OutlineSampleSha256, Convert.ToHexString(SHA256.HashData(OutlineSample())).ToLowerInvariant());
    }

    [Fact]
    public void PdfPigAgrees()
    {
        using var pdf = PdfDocument.Open(OutlineSample());
        Assert.True(pdf.TryGetBookmarks(out Bookmarks? bookmarks));
        var roots = bookmarks!.Roots;
        Assert.Equal(new[] { "Chapter 1", "Chapter 2", "Árvíztűrő", "Chapter 1", "Chapter 2", "Árvíztűrő" },
            roots.Select(r => r.Title));
        Assert.Equal(4, ((DocumentBookmarkNode)roots[4]).PageNumber); // one-based
        Assert.Equal(5, ((DocumentBookmarkNode)roots[3]).PageNumber); // its page left out: its first entry's
    }

    [Fact]
    public void SplitKeepsBookmarks()
    {
        List<byte[]> parts = Assembler.Split(Bookmarked());
        Assert.Equal(new[] { "0 Chapter 1 0 null false" }, Flat(new PdfReader(parts[0]).GetOutline()));
        Assert.Equal(new[] { "0 Chapter 1 0 null true", "1 Section 1.1 0 500.0 false", "0 Árvíztűrő 0 null false" },
            Flat(new PdfReader(parts[1]).GetOutline()));
        Assert.Equal(new[] { "0 Chapter 2 0 null false", "1 Section 2.1 0 300.0 false" },
            Flat(new PdfReader(parts[2]).GetOutline()));
    }

    [Fact]
    public void NoBookmarks()
    {
        var output = new Assembler();
        output.AddPages(Bookmarked(), bookmarks: false);
        var reader = new PdfReader(output.ToBytes());
        Assert.Empty(reader.GetOutline());
        Assert.False(reader.Catalog.ContainsKey("Outlines"));
    }

    [Fact]
    public void DeepOutlineIsQuick()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        Bookmark item = doc.AddBookmark("0", page);
        for (int i = 1; i < 5000; i++)
        {
            item = item.Add(i.ToString(), page);
        }
        var source = new PdfReader(doc.ToBytes());
        var watch = System.Diagnostics.Stopwatch.StartNew();
        var reader = new PdfReader(Assembler.Merge(new[] { source, source }));
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(5));
        Assert.Equal(128, Flat(reader.GetOutline()).Count);
    }
}
