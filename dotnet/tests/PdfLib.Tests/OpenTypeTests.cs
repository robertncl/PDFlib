using System.Security.Cryptography;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class OpenTypeTests
{
    /// <summary>Built the same way in the Python and Java suites.</summary>
    private const string OpenTypeSha256 = "ef975a66af9b89e2113c1e262e798d151975f265add3f10e5de3b0020c0ccabe";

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
    public void WritesCffFontsAsOpenTypePrograms()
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
                Assert.Equal(new PdfName("OpenType"), program.Dictionary.Get("Subtype"));
                Assert.Equal("OTTO", System.Text.Encoding.Latin1.GetString(reader.DecodeStream(program), 0, 4));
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
}
