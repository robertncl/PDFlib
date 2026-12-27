using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class CjkTests
{
    /// <summary>The pages of cjk-cmaps.pdf (see testdata/make_cjk.py); the Python and Java suites expect the same.</summary>
    private static readonly string[] Expected =
    {
        "日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本", "中文㐂", "中文😀", "繁體中文", "한국어", "한국",
        "「縦書き」→ｶﾅ", "（直排）", "香港嘅字㗎", "中文", "한국어똠방각하",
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
        // PdfPig lacks the UTF-8, UTF-32, Johab and some newer CMaps, and misreads CNS-EUC; those pages are left out.
        using var pdf = PdfDocument.Open(TestData("cjk-cmaps.pdf"));
        foreach (int i in new[] { 0, 1, 2, 3, 6, 9, 10, 11, 14 })
        {
            Assert.Equal(Expected[i], pdf.GetPage(i + 1).Text);
        }
    }

    [Fact]
    public void TheTablesAreThoseOfAdobesFiles()
    {
        // The checksums are of what tools/gen_cjk.py found in the files, before it packed that into cjk.bin.
        foreach (string line in File.ReadLines(TestData("cjk-tables.txt")).Where(line => line[0] != '#'))
        {
            string[] words = line.Split(' ');
            var data = new StringBuilder();
            if (words[0] == "cmap")
            {
                CMap cmap = CMap.Predefined(words[1])!;
                for (long code = long.Parse(words[2], NumberStyles.HexNumber); code <= long.Parse(words[3], NumberStyles.HexNumber); code++)
                {
                    if (cmap.CidOf(CMap.Key(words[2].Length / 2, code)) is long cid)
                    {
                        data.Append(code).Append(' ').Append(cid).Append('\n');
                    }
                }
            }
            else
            {
                Cjk.Collection collection = Cjk.GetCollection(words[1])!;
                int count = int.Parse(words[2]);
                for (int cid = 0; cid < count; cid++)
                {
                    data.Append(collection.Text(cid)).Append('\n');
                }
                Assert.Equal("", collection.Text(count) + collection.Text(-1));
            }
            string digest = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(data.ToString()))).ToLowerInvariant();
            Assert.Equal(line, string.Join(' ', words[..^1]) + " " + digest);
        }
    }

    [Fact]
    public void Names()
    {
        Assert.Same(CMap.Identity, CMap.Predefined("Identity-H"));
        Assert.Same(CMap.Identity, CMap.Predefined("Identity-V"));
        Assert.All(new[] { "Unknown", "Japan1", "UniJIS", "UniJIS-UTF64-H", "Identity", "" }, name => Assert.Null(CMap.Predefined(name)));
        Assert.All(new[] { "Identity", "H", "UCS", "" }, name => Assert.Null(Cjk.GetCollection(name)));
        Assert.Same(CMap.Predefined("H"), CMap.Predefined("H"));
        Assert.NotSame(CMap.Predefined("UniKS-UTF8-H"), CMap.Predefined("UniKS-UTF16-H"));
    }
}
