using System.Security.Cryptography;
using System.Text;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class RedactionTests
{
    /// <summary>The same bytes in the Python and Java suites.</summary>
    private const string RedactedSha256 = "48e8b5fc66e358ef88b1d5fd68ce308abbf83da85ed3ba86082de3c30d645417";

    private static readonly double[][] Areas = { new[] { 205, 716, 75, 12.0 }, new[] { 113, 697, 31.5, 10 }, new[] { 200, 590, 180, 105.0 } };

    private static byte[] Sample() => File.ReadAllBytes(TestData(Path.Combine("redaction", "sample.pdf")));

    private static byte[] Redacted()
    {
        var editor = new Editor(new PdfReader(Sample()));
        foreach (double[] a in Areas)
        {
            editor.Page(0).Redact(a[0], a[1], a[2], a[3]);
        }
        return editor.ToBytes();
    }

    private static bool Contains(byte[] data, string text) => Encoding.Latin1.GetString(data).Contains(text, StringComparison.Ordinal);

    private static PdfDictionary XObjects(PdfReader reader, int page) =>
        (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[page].Get("Resources"))).Get("XObject"));

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(RedactedSha256, Convert.ToHexString(SHA256.HashData(Redacted())).ToLowerInvariant());
    }

    /// <summary>A tagged page whose secrets are said again elsewhere: the same bytes in the Python and Java suites.</summary>
    [Fact]
    public void WhatRepeatsTheContentGoesToo()
    {
        var editor = new Editor(new PdfReader(File.ReadAllBytes(TestUtil.TestData("redaction/tagged.pdf"))));
        editor.Page(0).Redact(0, 500, 612, 300);
        byte[] data = editor.ToBytes();
        Assert.Equal("d352fcf4d7c42deebc3b20a2f15359f916db64760cb02af0da0baec71c061971", Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        var reader = new PdfReader(data);
        Assert.Equal("KEEP span\nKEEP in a form\nKEEP last", reader.StructureText(reader.GetStructure()[0]));
    }

    /// <summary>The file with every stream decoded, to look for what should be gone.</summary>
    private static string All(byte[] data)
    {
        var reader = new PdfReader(data);
        var output = new StringBuilder(Encoding.Latin1.GetString(data));
        foreach (PdfStream stream in reader.ObjectNumbers.Select(number => reader.Get(number)).OfType<PdfStream>())
        {
            try
            {
                output.Append(Encoding.Latin1.GetString(reader.DecodeStream(stream)));
            }
            catch (PdfSyntaxException)
            {
                // one that is damaged on purpose
            }
        }
        return output.ToString();
    }

    private static string Names(PdfReader reader, int page, string kind)
    {
        var resources = (PdfDictionary)reader.Resolve(reader.Pages[page].Get("Resources"));
        return string.Join(' ', ((PdfDictionary)reader.Resolve(resources.Get(kind))).Keys.Order(StringComparer.Ordinal));
    }

    /// <summary>Patterns, soft masks, gradients, clips and annotations that hold a secret: see make_hidden.py.</summary>
    [Fact]
    public void WhatTheContentDoesNotDrawItself()
    {
        byte[] original = File.ReadAllBytes(TestData("redaction/hidden.pdf"));
        var editor = new Editor(new PdfReader(original));
        for (int i = 0; i < 10; i++)
        {
            editor.Page(i).Redact(50, 50, 50, 50);
        }
        byte[] data = editor.ToBytes();
        Assert.Equal("68058197f2addcac954c417b06e66f7edbdfb38b1517a06877c5a33931abd09b", // as in Python and Java
            Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        string before = All(original), after = All(data);
        foreach (string secret in new[] { "SECRET", "SEC\0\0\0RET", "60.125", "90.125" }) // words, a mesh, and corners of clips
        {
            Assert.Contains(secret, before, StringComparison.Ordinal);
            Assert.DoesNotContain(secret, after, StringComparison.Ordinal);
        }
        foreach (string kept in "01 02 03 04 05 06 07 09 10 16".Split(' '))
        {
            Assert.Contains("KEEP" + kept, after, StringComparison.Ordinal);
        }
        var reader = new PdfReader(data);
        // Page 4 also paints with its first pattern before and after what is under the area.
        Assert.Equal("P0R1 P1R1 P2R1", Names(reader, 3, "Pattern"));
        Assert.Equal("P0 P1R1 P2R1", Names(reader, 4, "Pattern")); // a small cell that shows whole elsewhere
        Assert.Equal("G0R1 G1", Names(reader, 5, "ExtGState"));
        Assert.Equal("Axial Steps", Names(reader, 7, "Shading"));
        Assert.Single((PdfArray)reader.Pages[9].Get("Annots")!);
    }

    /// <summary>The resources of other pages, forms and fonts name what a page drew: see make_listed.py.</summary>
    [Fact]
    public void OriginalsThatAreOnlyNamedLeaveTheFile()
    {
        byte[] original = File.ReadAllBytes(TestData("redaction/listed.pdf"));
        var editor = new Editor(new PdfReader(original));
        foreach (int index in Enumerable.Range(0, 15).Select(i => 2 * i).Append(29))
        {
            editor.Page(index).Redact(0, 0, 200, 200);
        }
        byte[] data = editor.ToBytes();
        Assert.Equal("6247d5d730496476f5e22019459a2e6b333b29c5b59fbaf8455cdccccee1530b", // as in Python and Java
            Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        string before = All(original), after = All(data);
        foreach (string word in "KEEP02 KEEP03 KEEP05 KEEP06 KEEP08 KEEP10 KEEP13".Split(' '))
        {
            Assert.Contains(word, before, StringComparison.Ordinal);
            Assert.Contains(word, after, StringComparison.Ordinal);
        }
        Assert.Contains("SECRET16", before, StringComparison.Ordinal);
        Assert.DoesNotContain("SECRET", after, StringComparison.Ordinal);
    }

    /// <summary>Text extraction follows a font that a graphics state sets, too.</summary>
    [Fact]
    public void AFontThatAGraphicsStateSets()
    {
        var reader = new PdfReader(File.ReadAllBytes(TestData("redaction/hidden.pdf")));
        Assert.Equal(new[] { ("SECRET10", 55.0, 80.0), ("KEEP10", 20.0, 150.0) }, TextExtractor.ExtractChunks(reader, reader.Pages[6])
            .Where(c => c.Text != "SECRET11").Select(c => (c.Text, c.X, c.Y)));
    }

    [Fact]
    public void TextIsRemovedAndTheRestKeepsItsPlace()
    {
        var original = new PdfReader(Sample());
        TextChunk before = TextExtractor.ExtractChunks(original, original.Pages[0]).First(c => c.Text == "words");
        var reader = new PdfReader(Redacted());
        List<TextChunk> chunks = TextExtractor.ExtractChunks(reader, reader.Pages[0]);
        Assert.Equal(new[] { "Name: John Smith, SSN", "Kerned", "words", "Next line via quote: hid", "Spaced words with", "Form text: " },
            chunks.Select(c => c.Text));
        Assert.Equal(before.X, chunks[2].X, 9);
        Assert.Equal(before.Y, chunks[2].Y, 9);
        PdfDictionary xobjects = XObjects(reader, 0);
        Assert.Equal(new[] { "Fm1R1", "Im1R1", "Over1" }, xobjects.Keys.Order());
        var drawn = new MemoryStream();
        foreach (PdfObject item in (PdfArray)reader.Resolve(reader.Pages[0].Get("Contents")))
        {
            drawn.Write(reader.DecodeStream((PdfStream)reader.Resolve(item)));
        }
        drawn.Write(reader.DecodeStream((PdfStream)reader.Resolve(xobjects.Get("Fm1R1"))));
        foreach (string secret in new[] { "secret", "4711", "123-45", "hidden", "inside" })
        {
            Assert.False(Contains(drawn.ToArray(), secret) || Contains(drawn.ToArray(), Convert.ToHexString(Encoding.Latin1.GetBytes(secret))), secret);
        }
        Assert.Contains("secret code 4711", reader.ExtractText(1)); // page 2 draws the original form
    }

    [Fact]
    public void ImagesPathsAndAnnotations()
    {
        byte[] redacted = Redacted();
        var reader = new PdfReader(redacted);
        byte[] pixels = reader.DecodeStream((PdfStream)reader.Resolve(XObjects(reader, 0).Get("Im1R1")));
        var sample = new PdfReader(Sample());
        byte[] original = sample.DecodeStream((PdfStream)sample.Resolve(XObjects(sample, 0).Get("Im1")));
        int half = 16 * 32 * 3;
        Assert.All(pixels[..half], b => Assert.Equal(0, b));
        Assert.Equal(original[half..], pixels[half..]);
        byte[] content = reader.DecodeStream((PdfStream)reader.Resolve(((PdfArray)reader.Resolve(reader.Pages[0].Get("Contents")))[1]));
        Assert.False(Contains(content, "/Jp1 Do") || Contains(content, "BI") || Contains(content, "/Im1 Do"));
        Assert.False(Contains(content, "60 600 m") || Contains(content, " c\n"));
        Assert.True(Contains(content, "60 520 m") && Contains(content, "50 500 400 90 re"));
        var annots = (PdfArray)reader.Resolve(reader.Pages[0].Get("Annots"));
        Assert.Single(annots);
        Assert.Equal(new PdfName("Link"), ((PdfDictionary)reader.Resolve(annots[0])).Get("Subtype"));
        Assert.False(Contains(redacted, "\u00ff\u00d8")); // the "JPEG" left the file
    }

    [Fact]
    public void Refusals()
    {
        var editor = new Editor(new PdfReader(Sample()));
        editor.Page(0).Redact(205, 716, 75, 12);
        Assert.Contains("saved whole", Assert.Throws<InvalidOperationException>(() => editor.ToBytes(incremental: true)).Message);
        editor.FlattenFields();
        Assert.Contains("flattened and redacted", Assert.Throws<InvalidOperationException>(() => editor.ToBytes()).Message);
        Assert.Throws<ArgumentException>(() => new Editor(new PdfReader(Sample())).Page(0).Redact(0, 0, double.NaN, 1));
        var doc = new Document();
        doc.AddPage().AddTextField("name", 72, 700, 200, 20, "Secret value");
        var withField = new Editor(new PdfReader(doc.ToBytes()));
        withField.Page(0).Redact(100, 690, 50, 40);
        Assert.Contains("form field", Assert.Throws<InvalidOperationException>(() => withField.ToBytes()).Message);
    }

    [Fact]
    public void NoFillAndNothingUnderTheArea()
    {
        var editor = new Editor(new PdfReader(Sample()));
        editor.Page(1).Redact(400, 100, 50, 50, noFill: true);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Contains("secret code 4711", reader.ExtractText(1));
        PdfObject contents = reader.Resolve(reader.Pages[1].Get("Contents"));
        byte[] content = contents is PdfStream stream ? reader.DecodeStream(stream) : Array.Empty<byte>();
        Assert.True(Contains(content, "/Fm1 Do"));
    }

    [Theory]
    [InlineData("[(AAA) Tj (BBB)] TJ", 42, 60, "AAA")]
    [InlineData("[(AAA) Tj (BBB)] TJ", 10, 25, "BBB")]
    [InlineData("(D) Tj /F9 10 Tf 20 0 Td (AAABBB) Tj", 45, 2, "D")]
    public void TextOfDamagedOperatorsAndMissingFonts(string content, double x, double width, string left)
    {
        // Viewers leave out the operator in the array, and show another font for the one that the page lacks.
        content = $"BT /F0 10 Tf 20 90 Td {content} ET";
        var editor = new Editor(new SharedObjectsTests.Pdf { Page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>" }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(20, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>").Open());
        editor.Page(0).Redact(x, 85, width, 15);
        Assert.Equal(left, new PdfReader(editor.ToBytes()).ExtractText(0));
    }

    [Fact]
    public void TextOfACjkFontLiesWhereTheWidthsOfItsCidsSay()
    {
        const string content = "BT /F0 10 Tf 20 90 Td (AB 12345 CD) Tj ET"; // each letter is 5 wide, and not 10, as the default is
        var editor = new Editor(new SharedObjectsTests.Pdf { Page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>" }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(20, "<</Type/Font/Subtype/Type0/Encoding/90ms-RKSJ-H/DescendantFonts[<</W[231 632 500]>>]>>").Open());
        editor.Page(0).Redact(35.5, 85, 24, 15);
        Assert.Equal("AB  CD", new PdfReader(editor.ToBytes()).ExtractText(0));
    }

    private const string Vertical = "<004100420043004400450046> Tj"; // the letters are 10 high, each under the one before it

    [Theory]
    [InlineData("", Vertical, 44, 60.5, 4, 19, "A DEF", "[<0041> 2000 <004400450046>] TJ")]
    [InlineData("", Vertical, 56, 0, 20, 100, "ABCDEF", Vertical)] // where they would be in a horizontal line
    [InlineData("/W[66[0]]", Vertical, 54.5, 70.5, 3, 9, "A CDEF", "[<0041> 1000 <0043004400450046>] TJ")]
    [InlineData("/W2[66 67 -500 800 900]", Vertical, 41, 70.5, 3, 9, "A DEF", "[<0041> 1000 <004400450046>] TJ")]
    [InlineData("/W2[66[-500 800 900 -500 800 900]]", Vertical, 53, 70.5, 3, 9, "ABCDEF", Vertical)]
    [InlineData("/DW2[880 500]", Vertical, 40, 109, 20, 2, "ABC", "[<004100420043> -1500] TJ")] // from bottom to top
    [InlineData("/DW2[880 0]", Vertical, 40, 78, 20, 2, "", "[0] TJ")]
    [InlineData("/DW 500", "50 Tz -5 Tc " + Vertical, 48.6, 46, 2, 13, "AB DEF", "[<00410042> 1500 <004400450046>] TJ")]
    [InlineData("", "[<0041> 500 <00420043> -500 <0044>] TJ", 40, 66, 20, 2, "A CD", "[<0041> 1500 <0043> -500 <0044>] TJ")]
    public void VerticalText(string font, string content, double x, double y, double width, double height, string left,
        string written)
    {
        content = $"BT /F0 10 Tf 50 90 Td {content} ET";
        var editor = new Editor(new SharedObjectsTests.Pdf { Page = "/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>" }
            .Put(5, $"<</Length {content.Length}>>stream\n{content}\nendstream")
            .Put(20, $"<</Type/Font/Subtype/Type0/Encoding/Identity-V/ToUnicode/Identity-H/DescendantFonts[<<{font}>>]>>").Open());
        editor.Page(0).Redact(x, y, width, height);
        var reader = new PdfReader(editor.ToBytes());
        Assert.Equal(left, reader.ExtractText(0));
        Assert.Contains(written, Encoding.Latin1.GetString(TextExtractor.PageContent(reader, reader.Pages[0])).Split('\n'));
    }

    [Fact]
    public void HostileContent()
    {
        // A form that draws itself, and deep nesting: drawn no more where they reach an area.
        var doc = new Document();
        doc.AddPage();
        var reader = new PdfReader(doc.ToBytes());
        var added = new List<PdfObject>();
        PdfReference Add(PdfObject obj)
        {
            added.Add(obj);
            return new PdfReference(10000 + added.Count, 0);
        }
        var looping = new PdfStream(Encoding.ASCII.GetBytes("/Me Do"),
            new PdfDictionary().Set("Subtype", new PdfName("Form")).Set("BBox", PdfArray.Of(0, 0, 100, 100)));
        var resources = new PdfDictionary().Set("XObject", new PdfDictionary().Set("Me", looping));
        looping.Dictionary.Set("Resources", resources);
        var areas = new List<double[]> { new double[] { 0, 0, 50, 50 } };
        double[] page = { 0, 0, 100, 100 };
        Redactor.Result result = Redactor.Redact(reader, Encoding.ASCII.GetBytes("/Me Do"), resources, areas, Add, _ => { }, page).Result;
        Assert.NotNull(result.Resources);
        Assert.True(added.Count <= 20);
        foreach (string junk in new[] { "BT ) Tj ET", "1 2 3 re f [ (a) TJ", "BI /W 1 ID \0", string.Concat(Enumerable.Repeat("q ", 1000)) + "QQQQQ" })
        {
            Redactor.Redact(reader, Encoding.Latin1.GetBytes(junk), new PdfDictionary(), areas, Add, _ => { }, page);
        }
    }

    [Fact]
    public void AnImageDrawnAgainIsCopiedOnce()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        Image image = Image.Open(TestData("adam7-rgb.png"));
        for (int i = 0; i < 500; i++)
        {
            page.DrawImage(image, 100, 100, 50, 50);
        }
        byte[] original = doc.ToBytes();
        var editor = new Editor(new PdfReader(original));
        editor.Page(0).Redact(90, 90, 30, 30);
        byte[] output = editor.ToBytes();
        var reader = new PdfReader(output);
        Assert.Single(XObjects(reader, 0).Keys.Where(n => n != "Over1"));
        Assert.True(output.Length < 4 * original.Length + 10000);
    }
}
