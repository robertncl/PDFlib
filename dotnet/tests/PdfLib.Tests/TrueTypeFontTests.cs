using System.Security.Cryptography;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class TrueTypeFontTests
{
    // Every character the test font has; see testdata/generate.py.
    private const string Text = "Hello, world! Привет 中文 😀 ÄZ";

    private static TrueTypeFont LoadFont(string name = "font.ttf") => TrueTypeFont.Open(TestData(name));

    /// <summary>Built the same way in the Python and Java suites; see SampleSha256.</summary>
    private static Document Sample()
    {
        TrueTypeFont f = LoadFont();
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText(Text, 72, 700, f, 20);
        page.DrawText("Helvetica too", 72, 650);
        page.DrawTextBox("Hello world Hello world ПриветПриветПривет", 72, 600, 120, f, 12);
        return doc;
    }

    private const string SampleSha256 = "bf7a51c20cc5e5eedb3f51569ba4fd2563d7c38c64675bc6442e819eb7376274";

    [Fact]
    public void SampleIsIdenticalAcrossLanguages()
    {
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample().ToBytes())).ToLowerInvariant());
    }

    [Fact]
    public void Metrics()
    {
        TrueTypeFont f = LoadFont();
        Assert.Equal("PdfLibTest-Regular", f.Name);
        Assert.Equal(2048, f.UnitsPerEm);
        Assert.Equal(24, f.NumGlyphs);
        Assert.Equal((879, -195), (f.Ascent, f.Descent));
        Assert.Equal(0, f.Glyph('q'));
        Assert.False(f.CanEncode("q"));
        Assert.True(f.CanEncode(Text));
        Assert.Contains("U+0071", Assert.Throws<ArgumentException>(() => f.Encode("Hq")).Message);
        TrueTypeFont bmp = LoadFont("font-bmp.ttf");
        Assert.False(bmp.CanEncode("😀"));
        Assert.Equal(f.Encode("Привет"), bmp.Encode("Привет"));
    }

    [Fact]
    public void PdfPigReadsIt()
    {
        byte[] data = Sample().ToBytes();
        Assert.Equal($"{Text}\nHelvetica too\nHello world Hello\nworld\nПриветПриветПр\nивет", new PdfReader(data).ExtractText(0));
        using var pdf = PdfDocument.Open(data);
        var page = pdf.GetPage(1);
        Assert.StartsWith(Text.Replace(" ", ""), page.Text.Replace(" ", ""));
        var letters = page.Letters.Where(l => l.FontName.EndsWith("+PdfLibTest-Regular")).ToList();
        Assert.Matches("^[A-Z]{6}\\+PdfLibTest-Regular$", letters[0].FontName);
        // The glyph boxes come from the embedded outlines: "H" is 13.7 points tall at 20 points.
        var h = letters.First(l => l.Value == "H");
        Assert.InRange(h.GlyphRectangle.Height, 13, 14.5);
        Assert.Equal(72, h.StartBaseLine.X, 3);
    }

    [Fact]
    public void SubsetKeepsOnlyWhatIsUsed()
    {
        TrueTypeFont f = LoadFont();
        byte[] program = f.Subset("ÄZ");
        var subset = new TrueTypeFont(program); // still a valid font, with the same glyph numbers
        Assert.Equal(24, subset.NumGlyphs);
        Assert.Equal(f.Encode("ÄZ"), subset.Encode("ÄZ"));
        Assert.True(program.Length < File.ReadAllBytes(TestData("font.ttf")).Length);
        // Subsetting what is already subset changes nothing.
        Assert.Equal(program, subset.Subset("ÄZ"));
    }

    [Fact]
    public void Licenses()
    {
        Assert.Contains("does not allow embedding",
            Assert.Throws<FontFormatException>(() => LoadFont("font-restricted.ttf")).Message);
        var doc = new Document();
        doc.AddPage().DrawText("Hello", 72, 700, LoadFont("font-no-subset.ttf"));
        using var pdf = PdfDocument.Open(doc.ToBytes());
        Assert.Equal("PdfLibTest-Regular", pdf.GetPage(1).Letters[0].FontName);
    }

    [Fact]
    public void CyclicCompositeTerminates()
    {
        var doc = new Document();
        doc.AddPage().DrawText("ÄH", 72, 700, LoadFont("font-cyclic.ttf"));
        Assert.Equal("ÄH", new PdfReader(doc.ToBytes()).ExtractText(0));
    }

    [Theory]
    [InlineData("OTTO", "no 'CFF ' table")]
    [InlineData("ttcf", "there is no font 0")]
    [InlineData("%PDF", "not a TrueType or OpenType font")]
    public void RefusedFormats(string magic, string message)
    {
        byte[] data = File.ReadAllBytes(TestData("font.ttf"));
        System.Text.Encoding.Latin1.GetBytes(magic).CopyTo(data, 0);
        Assert.Contains(message, Assert.Throws<FontFormatException>(() => new TrueTypeFont(data)).Message);
        Assert.Throws<FontFormatException>(() => new TrueTypeFont(Array.Empty<byte>()));
        Assert.Contains("only font is font 0", Assert.Throws<FontFormatException>(
            () => new TrueTypeFont(File.ReadAllBytes(TestData("font.ttf")), 1)).Message);
    }

    [Fact]
    public void DamagedFontsThrowCleanly()
    {
        byte[] original = File.ReadAllBytes(TestData("font.ttf"));
        var rng = new Random(7);
        for (int i = 0; i < 600; i++)
        {
            byte[] data;
            if (rng.NextDouble() < 0.3)
            {
                data = original[..rng.Next(original.Length)];
            }
            else
            {
                data = (byte[])original.Clone();
                for (int j = rng.Next(1, 8); j > 0; j--)
                {
                    data[rng.Next(data.Length)] = (byte)rng.Next(256);
                }
            }
            try
            {
                var f = new TrueTypeFont(data);
                string text = string.Concat(Text.EnumerateRunes().Where(r => f.Glyph(r.Value) != 0));
                var doc = new Document();
                doc.AddPage().DrawText(text, 72, 700, f);
                doc.ToBytes();
            }
            catch (FontFormatException)
            {
                // expected for most damage
            }
        }
    }

    [Fact]
    public void WrappingBreaksBetweenGlyphs()
    {
        TrueTypeFont f = LoadFont();
        List<byte[]> lines = f.Wrap("ПриветПриветПривет", 12, 120);
        Assert.All(lines, line =>
        {
            Assert.Equal(0, line.Length % 2);
            Assert.True(f.CodeWidth(line) * 12 / 1000.0 <= 120);
        });
        Assert.Equal(f.Encode("ПриветПриветПривет"), lines.SelectMany(l => l).ToArray());
    }

    [Fact]
    public void OneFontInTwoDocuments()
    {
        TrueTypeFont f = LoadFont();
        var first = new Document();
        first.AddPage().DrawText("中文", 72, 700, f);
        var second = new Document();
        second.AddPage().DrawText("Hello", 72, 700, f);
        second.ToBytes();
        var reader = new PdfReader(second.ToBytes());
        Assert.Equal("Hello", reader.ExtractText(0));
        Assert.DoesNotContain("4E2D", System.Text.Encoding.Latin1.GetString(second.ToBytes())); // 中's ToUnicode entry
        Assert.Contains("4E2D", System.Text.Encoding.Latin1.GetString(first.ToBytes()));
    }

    [Fact]
    public void Editor()
    {
        var editor = new Editor(new PdfReader(Sample().ToBytes()));
        editor.Page(0).DrawText("中文 Hello", 72, 100, LoadFont(), 10);
        Assert.EndsWith("中文 Hello", new PdfReader(editor.ToBytes(incremental: true)).ExtractText(0));
    }

    [Fact]
    public void LongTextIsQuick()
    {
        TrueTypeFont f = LoadFont();
        string text = string.Concat(Enumerable.Repeat(Text + " ", 2000));
        var watch = System.Diagnostics.Stopwatch.StartNew();
        var doc = new Document();
        doc.AddPage().DrawTextBox(text, 36, 800, 500, f, 8);
        byte[] data = doc.ToBytes();
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(5));
        Assert.StartsWith(Text, new PdfReader(data).ExtractText(0));
    }
}
