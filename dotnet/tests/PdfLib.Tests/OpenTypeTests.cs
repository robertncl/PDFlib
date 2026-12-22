using System.Security.Cryptography;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class OpenTypeTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string OpenTypeSha256 = "9341f035afddfe206265eb064878f1909128d2c96729dab5a0bf875e93728c60";

    private static byte[] Sample()
    {
        var otf = TrueTypeFont.Open(TestData("font.otf"));
        var ttfInCollection = TrueTypeFont.Open(TestData("fonts.ttc"), 0);
        var otfInCollection = TrueTypeFont.Open(TestData("fonts.ttc"), 1);
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Hello, world! Привет", 72, 760, otf, 24);
        page.DrawText("Hello, world! 中文", 72, 720, ttfInCollection, 24);
        page.DrawText("Hello 😀 ÄZ", 72, 680, otfInCollection, 24);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Assert.Equal(OpenTypeSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());
    }

    [Fact]
    public void ReadsOtfAndCollections()
    {
        var otf = TrueTypeFont.Open(TestData("font.otf"));
        Assert.True(otf.IsCff);
        Assert.Equal("PdfLibTestCFF-Regular", otf.Name);
        var first = TrueTypeFont.Open(TestData("fonts.ttc"));
        var second = TrueTypeFont.Open(TestData("fonts.ttc"), 1);
        Assert.False(first.IsCff);
        Assert.Equal("PdfLibTest-Regular", first.Name);
        Assert.True(second.IsCff);
        Assert.Equal(otf.Width("Hello", 10), second.Width("Hello", 10));
        Assert.Contains("has 2 fonts; there is no font 2",
            Assert.Throws<FontFormatException>(() => TrueTypeFont.Open(TestData("fonts.ttc"), 2)).Message);
    }

    [Fact]
    public void WritesSubsetsOfCffFonts()
    {
        var reader = new PdfReader(Sample());
        var fonts = (PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))!).Get("Font"))!;
        int cff = 0;
        foreach (var (_, reference) in fonts)
        {
            var type0 = (PdfDictionary)reader.Resolve(reference)!;
            var cid = (PdfDictionary)reader.Resolve(((PdfArray)reader.Resolve(type0.Get("DescendantFonts"))!)[0])!;
            var descriptor = (PdfDictionary)reader.Resolve(cid.Get("FontDescriptor"))!;
            if (cid.Get("Subtype") is PdfName { Value: "CIDFontType0" })
            {
                cff++;
                Assert.Null(cid.Get("CIDToGIDMap"));
                Assert.Null(descriptor.Get("FontFile2"));
                var program = (PdfStream)reader.Resolve(descriptor.Get("FontFile3"))!;
                Assert.Equal(new PdfName("CIDFontType0C"), program.Dictionary.Get("Subtype"));
                Assert.Equal(new byte[] { 1, 0, 4, 4 }, reader.DecodeStream(program)[..4]);
            }
            else
            {
                Assert.Equal(new PdfName("Identity"), cid.Get("CIDToGIDMap"));
            }
        }
        Assert.Equal(2, cff);
    }

    [Fact]
    public void PdfPigReadsTheText()
    {
        byte[] data = Sample();
        Assert.Equal("Hello, world! Привет\nHello, world! 中文\nHello 😀 ÄZ", new PdfReader(data).ExtractText(0));
        using var pdf = PdfDocument.Open(data);
        var letters = pdf.GetPage(1).Letters;
        Assert.Equal("Hello,world!ПриветHello,world!中文Hello😀ÄZ",
            string.Concat(letters.Where(l => !string.IsNullOrWhiteSpace(l.Value)).Select(l => l.Value)));
        // The first H is in the CFF font: glyph 4, 669 thousandths of an em, at 24 points.
        Assert.Equal(669 * 24 / 1000.0, letters[0].Width, 2);
    }

    // -- CID-keyed fonts, whose glyphs have CIDs that are not their numbers

    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string CidSha256 = "c3ec191276ff4b363e0ec9c6b4f2782073ace8ec319c5bf8b04f93c017259953";

    [Fact]
    public void CidFontsIdenticalAcrossLanguages()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawText("Hello, world!", 72, 760, TrueTypeFont.Open(TestData("font-cid.otf")), 24);
        page.DrawText("Hello, world!", 72, 720, TrueTypeFont.Open(TestData("font-cid-no-subset.otf")), 24);
        byte[] data = doc.ToBytes();
        Assert.Equal(CidSha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        using var pdf = PdfDocument.Open(data);
        Assert.Equal("Hello,world!Hello,world!",
            string.Concat(pdf.GetPage(1).Letters.Where(l => !string.IsNullOrWhiteSpace(l.Value)).Select(l => l.Value)));
    }

    [Fact]
    public void DamagedCffTables()
    {
        byte[] data = File.ReadAllBytes(TestData("font-cid.otf"));
        int entry = data.AsSpan().IndexOf("CFF "u8);
        int offset = System.Buffers.Binary.BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(entry + 8));
        int length = System.Buffers.Binary.BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(entry + 12));
        int refused = 0;
        for (int i = offset; i < offset + length; i++)
        {
            foreach (byte value in new byte[] { 0, 255 })
            {
                byte[] damaged = (byte[])data.Clone();
                damaged[i] = value;
                try
                {
                    new TrueTypeFont(damaged).Subset("Hello");
                }
                catch (FontFormatException)
                {
                    refused++;
                }
            }
        }
        Assert.True(refused > 100);
    }
}
