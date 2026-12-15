using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class CjkTests
{
    /// <summary>The pages of cjk-cmaps.pdf (see testdata/make_cjk.py); the Python and Java suites expect the same.</summary>
    private static readonly string[] Expected =
    {
        "日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本", "中文𠀀", "中文😀", "繁體中文", "한국어", "한국",
    };

    [Fact]
    public void PredefinedCmapsWithoutToUnicode()
    {
        var reader = new PdfReader(File.ReadAllBytes(TestData("cjk-cmaps.pdf")));
        Assert.Equal(Expected, Enumerable.Range(0, reader.Pages.Count).Select(i => reader.ExtractText(i)));
    }

    [Fact]
    public void PdfPigReadsTheSameText()
    {
        // PdfPig decodes through Adobe's CMap data, which this library does without. It lacks the
        // UTF-8, UTF-32 and some newer CMaps; those pages are left out.
        using var pdf = PdfDocument.Open(TestData("cjk-cmaps.pdf"));
        foreach (int i in new[] { 0, 1, 2, 3, 6, 9, 10, 11 })
        {
            Assert.Equal(Expected[i], pdf.GetPage(i + 1).Text);
        }
    }

    [Theory]
    [InlineData("90msp-RKSJ-V", "sjis")]
    [InlineData("H", "jis")]
    [InlineData("UniJIS-UCS2-HW-H", "utf16")]
    [InlineData("GBK2K-V", "gb18030")]
    [InlineData("HKscs-B5-H", "big5hkscs")]
    [InlineData("KSC-H", "ksc")]
    [InlineData("Identity-H", null)]
    [InlineData("CNS-EUC-H", null)]
    public void Kinds(string name, string? kind) => Assert.Equal(kind, Cjk.Kind(name));

    [Fact]
    public void CodesAndBadCodes()
    {
        Assert.Equal(3, Cjk.CodeLength("eucjp", new byte[] { 0x8F, 0xA1, 0xA1 }, 0));
        Assert.Equal(4, Cjk.CodeLength("gb18030", new byte[] { 0x95, 0x32, 0x82, 0x36 }, 0));
        Assert.Equal("�", Cjk.Decode("sjis", new byte[] { 0x81 }));
        Assert.Equal("�", Cjk.Decode("utf16", new byte[] { 0xD8, 0x3D }));
    }
}
