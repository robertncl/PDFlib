using System.Security.Cryptography;
using UglyToad.PdfPig;
using UglyToad.PdfPig.Annotations;

namespace PdfLib.Tests;

public class AnnotationTests
{
    private const string SampleSha256 = "393e13083cf712830682b1c6ced8e0b8e4bffa31d2c9d62f2cc4c4880cf2fd90";

    /// <summary>Built the same way in the Python and Java suites; see SampleSha256.</summary>
    private static Document Sample()
    {
        var doc = new Document();
        Page p = doc.AddPage();
        p.DrawText("Some text to mark up", 72, 700, "Helvetica", 14);
        p.AddNote(400, 700, "A note", author: "Ann", open: true);
        p.AddHighlight(72, 696, 140, 16);
        p.AddUnderline(72, 676, 140, 16);
        p.AddStrikeOut(72, 656, 140, 16, contents: "gone");
        p.AddSquiggly(72, 636, 140, 16);
        p.AddSquare(72, 500, 100, 60, fill: new Color(0.9, 0.9, 1), opacity: 0.5);
        p.AddCircle(200, 500, 100, 60, fill: new Color(0, 1, 0), noOutline: true);
        p.AddLine(72, 450, 300, 420, new Color(0, 0, 1), 2);
        p.AddInk(new[] { new[] { (72.0, 380.0), (100.0, 400.0), (130.0, 370.0) }, new[] { (140.0, 380.0) } });
        p.AddFreeText(72, 250, 200, 80, "Free text that wraps across a few lines of the box.", border: Color.Black,
            align: Align.Center);
        p.AddStamp(350, 250, 150, 50, "APPROVED");
        p.AddLink(72, 100, 100, 20, "https://example.com");
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages()
    {
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());
    }

    [Fact]
    public void ReadBack()
    {
        var reader = new PdfReader(Sample().ToBytes());
        List<Annotation> annotations = reader.GetAnnotations(0);
        Assert.Equal(new[] { "Link", "Text", "Highlight", "Underline", "StrikeOut", "Squiggly", "Square", "Circle", "Line",
            "Ink", "FreeText", "Stamp" }, annotations.Select(a => a.Subtype));
        Assert.Equal("https://example.com", annotations[0].Uri);
        Annotation note = annotations[1];
        Assert.Equal("A note", note.Contents);
        Assert.Equal("Ann", note.Author);
        Assert.Equal(new double[] { 400, 700, 420, 718 }, note.Rect);
        Assert.Equal(new[] { 1, 0.9, 0.2 }, note.Color);
        Assert.Equal("gone", annotations[4].Contents);
        Assert.Equal(new double[] { 70, 418, 302, 452 }, annotations[8].Rect);
        Assert.Null(annotations[7].Color);
        Assert.Equal("Some text to mark up", reader.ExtractText(0));
    }

    [Fact]
    public void PdfPigReadsThem()
    {
        using var pdf = PdfDocument.Open(Sample().ToBytes());
        var annotations = pdf.GetPage(1).ExperimentalAccess.GetAnnotations().ToList();
        Assert.Equal(new[] { AnnotationType.Link, AnnotationType.Text, AnnotationType.Highlight, AnnotationType.Underline,
            AnnotationType.StrikeOut, AnnotationType.Squiggly, AnnotationType.Square, AnnotationType.Circle,
            AnnotationType.Line, AnnotationType.Ink, AnnotationType.FreeText, AnnotationType.Stamp },
            annotations.Select(a => a.Type));
        Assert.Equal("A note", annotations[1].Content);
        Assert.All(annotations.Skip(1), a => Assert.True(a.HasNormalAppearance));
        Assert.Single(annotations[2].QuadPoints);
    }

    [Fact]
    public void Editor()
    {
        var source = new Document();
        Page page = source.AddPage();
        page.DrawText("Old", 72, 700);
        page.AddLink(72, 100, 100, 20, "https://example.com/old");
        byte[] original = source.ToBytes();
        var editor = new Editor(new PdfReader(original));
        editor.Page(0).AddHighlight(72, 696, 30, 16, contents: "check");
        editor.Page(0).Under.AddNote(300, 700, "Under forwards to the page");
        byte[] data = editor.ToBytes(incremental: true);
        Assert.Equal(original, data[..original.Length]);
        List<Annotation> annotations = new PdfReader(data).GetAnnotations(0);
        Assert.Equal(new[] { "Link", "Highlight", "Text" }, annotations.Select(a => a.Subtype));
        Assert.Equal("check", annotations[1].Contents);
    }

    [Fact]
    public void Checks()
    {
        Page page = new Document().AddPage();
        Assert.Throws<ArgumentException>(() => page.AddNote(0, 0, "x", icon: "Smiley"));
        Assert.Throws<ArgumentException>(() => page.AddHighlight(0, 0, 0, 10));
        Assert.Throws<ArgumentException>(() => page.AddSquare(0, 0, 10, 10, opacity: 1.5));
        Assert.Throws<ArgumentException>(() => page.AddSquare(0, 0, 10, 10, noOutline: true));
        Assert.Throws<ArgumentException>(() => page.AddInk(Array.Empty<(double, double)[]>()));
        Assert.Throws<ArgumentException>(() => page.AddLine(0, 0, double.NaN, 1));
        Assert.ThrowsAny<ArgumentException>(() => page.AddFreeText(0, 0, 100, 100, "中文"));
        Assert.Throws<ArgumentException>(() => page.AddStamp(0, 0, 5, 20, "APPROVED"));
        Assert.Empty(page.Annotations);
    }

    [Fact]
    public void ManyAnnotationsAreQuick()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        var clock = System.Diagnostics.Stopwatch.StartNew();
        for (int i = 0; i < 5000; i++)
        {
            page.AddHighlight(10 + i % 50, 10 + i % 700, 20, 10);
        }
        Assert.Equal(5000, new PdfReader(doc.ToBytes()).GetAnnotations(0).Count);
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(10));
    }
}
