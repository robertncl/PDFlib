using System.Security.Cryptography;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class ShapingTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string ShapingSha256 = "6d4f0a1795edc34401c000da3eb13c01ce4f388ecc09254e807c2db79c6af9c8";

    private const string Text = "Waffle fifi ffi AVA To Ta Ty. yAWe";

    // Glyph numbers in the shaping fonts (testdata/generate.py, SHAPING_GLYPHS).
    private const int Space = 1, A = 3, T = 4, V = 5, W = 6, La = 7, F = 9, I = 10, O = 12, Y = 13, FI = 14, FL = 15,
        FFI = 16, EAlt = 17;

    private static TrueTypeFont LoadFont(string name = "font-shaping.ttf") => TrueTypeFont.Open(TestData(name));

    private static byte[] Sample()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        var shaped = LoadFont();
        var plain = LoadFont();
        plain.Ligatures = false;
        plain.Kerning = false;
        page.DrawText(Text, 72, 760, shaped, 20);
        page.DrawText("AVA To fifi", 72, 730, LoadFont("font-kern.ttf"), 20);
        page.DrawText(Text, 72, 700, plain, 20);
        page.DrawTextBox("To To To AVAVAV Waffle", 72, 680, 110, shaped, 20, align: Align.Right);
        return doc.ToBytes();
    }

    /// <summary>Glyph numbers as codes, two bytes each.</summary>
    private static byte[] Codes(params int[] glyphs) => glyphs.SelectMany(g => new[] { (byte)(g >> 8), (byte)g }).ToArray();

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(ShapingSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    [Fact]
    public void Ligatures()
    {
        var f = LoadFont();
        Assert.Equal(Codes(W, La, F, FL, EAlt), f.Encode("Waffle"));
        Assert.Equal(Codes(FI, FI, Space, FFI, Space, FL), f.Encode("fifi ffi fl"));
        Assert.Equal(Codes(F, Space, I), f.Encode("f i"));
        Assert.Equal(Codes(La), f.Encode("a")); // salt is not applied
        f.Ligatures = false;
        Assert.Equal(Codes(F, I), f.Encode("fi"));
    }

    [Fact]
    public void Kerning()
    {
        var f = LoadFont();
        Assert.Equal(-160, f.Kern(Codes(A), Codes(V)));
        Assert.Equal(-150, f.Kern(Codes(V), Codes(A)));
        Assert.Equal(-180, f.Kern(Codes(T), Codes(O)));
        Assert.Equal(-140, f.Kern(Codes(T), Codes(La)));
        Assert.Equal(-100, f.Kern(Codes(W), Codes(EAlt)));
        Assert.Equal(0, f.Kern(Codes(T), Codes(Y)));
        Assert.Equal(0, f.Kern(Codes(A), Codes(A))); // cpsp is not applied
        var legacy = LoadFont("font-kern.ttf");
        Assert.Equal(-100, legacy.Kern(Codes(A), Codes(V))); // the cross-stream subtable is not used
        Assert.Equal(-90, legacy.Kern(Codes(T), Codes(O)));
        Assert.Equal(Codes(F, I), legacy.Encode("fi"));
    }

    [Fact]
    public void WidthsIncludeKerning()
    {
        var f = LoadFont();
        Assert.Equal((560 + 520 - 180) / 100.0, f.Width("To", 10));
        Assert.Equal((800 + 500 + 300 + 540 + 470) / 100.0, f.Width("Waffle", 10));
        var parts = f.Kerned(f.Encode("AVA"));
        Assert.Equal(new object[] { Codes(A), 160, Codes(V), 150, Codes(A) }, parts);
        Assert.Single(f.Wrap("To To", 10, 20.5)); // 20.5 points with kerning, 24.1 without
        f.Kerning = false;
        Assert.Equal(10.8, f.Width("To", 10), 9);
        Assert.Equal(2, f.Wrap("To To", 10, 20.5).Count);
    }

    [Fact]
    public void PdfPigPlacesKernedGlyphsAndReadsLigatures()
    {
        byte[] data = Sample();
        string[] lines = new PdfReader(data).ExtractText(0).Split('\n');
        Assert.Equal(new[] { Text, "AVA To fifi", Text }, lines[..3]);
        using var pdf = PdfDocument.Open(data);
        var letters = pdf.GetPage(1).Letters.Where(l => Math.Abs(l.StartBaseLine.Y - 760) < 0.01).ToList();
        Assert.Equal(Text.Replace(" ", ""), string.Concat(letters.Where(l => l.Value != " ").Select(l => l.Value)));
        var a = letters.First(l => l.Value == "A");
        var v = letters[letters.IndexOf(a) + 1];
        Assert.Equal("V", v.Value);
        Assert.Equal(a.StartBaseLine.X + (600 - 160) * 20 / 1000.0, v.StartBaseLine.X, 3); // the TJ kern, as PdfPig reads it
        Assert.Contains(letters, l => l.Value == "ffi"); // a ligature, through ToUnicode
    }

    [Fact]
    public void DamagedLayoutTablesDrawWithoutShaping()
    {
        byte[] original = File.ReadAllBytes(TestData("font-shaping.ttf"));
        var rng = new Random(11);
        foreach (string tag in new[] { "GSUB", "GPOS" })
        {
            int record = 12;
            while (System.Text.Encoding.Latin1.GetString(original, record, 4) != tag)
            {
                record += 16;
            }
            int offset = original[record + 8] << 24 | original[record + 9] << 16 | original[record + 10] << 8 | original[record + 11];
            int length = original[record + 12] << 24 | original[record + 13] << 16 | original[record + 14] << 8 | original[record + 15];
            for (int n = 0; n < 300; n++)
            {
                byte[] data = (byte[])original.Clone();
                int flips = 1 + rng.Next(6);
                for (int k = 0; k < flips; k++)
                {
                    data[offset + rng.Next(length)] = (byte)rng.Next(256);
                }
                var doc = new Document();
                doc.AddPage().DrawTextBox(Text, 72, 700, 200, new TrueTypeFont(data));
                doc.ToBytes();
            }
        }
    }
}
