using System.Security.Cryptography;
using System.Text;

namespace PdfLib.Tests;

/// <summary>Code 128 and QR Code barcodes.</summary>
public class BarcodeTests
{
    // The same in the Python and Java suites.
    private const string BarcodesSha256 = "a16c7068bd5566c8b881caf02cdf4a03473bd689e159f8ec5377b766008285f3";

    // SHA-256 of each symbol's modules, a row of 0 and 1 per line; the same in every suite.
    public static IEnumerable<object[]> Modules => new[]
    {
        new object[] { "01234567", QRLevel.M, "1fd7121c43b3846a901e80806d6421d39482c61b0daf77fbbdd59d6bf87f4c50" },
        new object[] { "HELLO WORLD", QRLevel.Q, "6530a3ae2fa5f14b04605284a0ef706a55c104911c38ea9bc234b39c93b2e55f" },
        new object[] { "https://example.com/a?b=1", QRLevel.L, "6d54d5beb6fb387cec3494731a55c60d1c709cb40c251ad86eeff4922d40e0af" },
        new object[] { "Grüße", QRLevel.H, "9ddab7564965588043afa4703d41acfc0c2aa106e1077cd80346852508f09803" },
        new object[] { "日本語のテキスト", QRLevel.M, "a5a23db64e70690691101d2c1592e648b1718b507c1b917e446f7da8943ee997" },
        new object[] { new string('x', 300), QRLevel.M, "3efd2aaeab519e378ead906863b11e2d7ccf83e38979eaf960adfb579131e3bf" },
    };

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    private static string ModulesDigest(QRCode code)
    {
        var text = new StringBuilder();
        for (int r = 0; r < code.Size; r++)
        {
            for (int c = 0; c < code.Size; c++)
            {
                text.Append(code.IsDark(r, c) ? '1' : '0');
            }
            text.Append('\n');
        }
        return Sha256(Encoding.ASCII.GetBytes(text.ToString()));
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(300, 300);
        page.DrawBarcode(new Code128("PDFlib-128"), 20, 230, 200);
        page.DrawBarcode(new Code128("0123456789"), 20, 180, 120, 30, new Color(0, 0, 0.6));
        page.DrawBarcode(new QRCode("https://example.com/a?b=1", QRLevel.L), 20, 20, 100);
        page.DrawBarcode(new QRCode("日本語のテキスト", QRLevel.H), 150, 20, 100, alt: "A QR Code in Japanese");
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() => Assert.Equal(BarcodesSha256, Sha256(Sample()));

    [Fact]
    public void Code128Patterns()
    {
        Assert.Equal(107, Code128.Patterns.Distinct().Count());
        for (int v = 0; v < 107; v++)
        {
            int[] w = Code128.Patterns[v].Select(c => c - '0').ToArray();
            Assert.Equal(v == 106 ? 13 : 11, w.Sum());
            Assert.Equal(0, w.Where((_, i) => i % 2 == 0).Sum() % 2);
        }
    }

    [Theory]
    [InlineData("A", new[] { 104, 33, 34, 106 })]
    [InlineData("1234567890", new[] { 105, 12, 34, 56, 78, 90, 85, 106 })]
    [InlineData("12345", new[] { 105, 12, 34, 100, 21, 54, 106 })]
    [InlineData("ABC1234", new[] { 104, 33, 34, 35, 99, 12, 34, 43, 106 })]
    [InlineData("a\u0001b", new[] { 104, 65, 98, 65, 66, 0, 106 })]
    [InlineData("X1234Y56789", new[] { 104, 56, 17, 18, 19, 20, 57, 21, 99, 67, 89, 5, 106 })]
    public void Code128Values(string data, int[] values)
    {
        var code = new Code128(data);
        Assert.Equal(values, code.Values);
        Assert.Equal(11 * (values.Length - 1) + 13, code.Columns);
    }

    [Fact]
    public void Code128Checks()
    {
        Assert.Contains("ASCII", Assert.Throws<ArgumentException>(() => new Code128("é")).Message);
        Assert.Throws<ArgumentException>(() => new Code128(""));
        Assert.Throws<ArgumentException>(() => new Code128(new string('1', 10001)));
    }

    [Fact]
    public void QrCodewordsOfTheStandardExample()
    {
        int[] words = QRCode.Codewords(QRCode.Segment(Encoding.ASCII.GetBytes("01234567"), "numeric", false, 1), 16,
            QRLevel.M, 1);
        Assert.Equal("10 20 0C 56 61 80 EC 11 EC 11 EC 11 EC 11 EC 11 A5 24 D4 C1 ED 36 C7 87 2C 55",
            string.Join(" ", words.Select(w => w.ToString("X2"))));
        Assert.Equal(0x07C94, QRCode.Bch(7, 0x1F25, 12));
        Assert.Equal(0x40CE, QRCode.Bch(0b00101, 0x537, 10) ^ 0x5412);
    }

    [Theory]
    [InlineData('1', 41, QRLevel.L, 1)]
    [InlineData('1', 42, QRLevel.L, 2)]
    [InlineData('A', 25, QRLevel.L, 1)]
    [InlineData('a', 17, QRLevel.L, 1)]
    [InlineData('a', 14, QRLevel.M, 1)]
    [InlineData('a', 15, QRLevel.M, 2)]
    [InlineData('1', 7089, QRLevel.L, 40)]
    [InlineData('A', 4296, QRLevel.L, 40)]
    [InlineData('a', 2953, QRLevel.L, 40)]
    [InlineData('a', 1273, QRLevel.H, 40)]
    public void QrVersions(char c, int count, QRLevel level, int version)
    {
        var code = new QRCode(new string(c, count), level);
        Assert.Equal(version, code.Version);
        Assert.Equal(17 + 4 * version, code.Size);
    }

    [Fact]
    public void QrChecks()
    {
        Assert.Throws<ArgumentException>(() => new QRCode(new string('1', 7090), QRLevel.L));
        Assert.Throws<ArgumentException>(() => new QRCode(new string('a', 1274), QRLevel.H));
        Assert.Throws<ArgumentException>(() => new QRCode("a\ud800b"));
        Assert.Throws<ArgumentException>(() => new QRCode("x", (QRLevel)9));
        Assert.Equal("\u0000\u00ff", new QRCode(new byte[] { 0, 0xFF }).Text);
    }

    [Theory]
    [MemberData(nameof(Modules))]
    public void QrModulesAreTheSameInEveryLanguage(string data, QRLevel level, string digest) =>
        Assert.Equal(digest, ModulesDigest(new QRCode(data, level)));

    [Fact]
    public void TaggedFigures()
    {
        var reader = new PdfReader(Sample());
        var tree = (PdfDictionary)reader.Resolve(reader.Catalog["StructTreeRoot"])!;
        var root = (PdfDictionary)reader.Resolve(tree["K"])!;
        var kids = ((PdfArray)root["K"]!).Select(k => (PdfDictionary)reader.Resolve(k)!).ToList();
        Assert.All(kids, k => Assert.Equal("Figure", ((PdfName)k["S"]!).Value));
        Assert.Equal(new[] { "PDFlib-128", "0123456789", "https://example.com/a?b=1", "A QR Code in Japanese" },
            kids.Select(k => ((PdfString)k["Alt"]!).ToText()));
    }

    [Fact]
    public void Drawing()
    {
        var doc = new Document();
        Page page = doc.AddPage();
        page.DrawBarcode(new Code128("ABC"), 10, 10, 50);
        page.DrawBarcode(new Code128("ABC"), 10, 100, 400);
        page.DrawBarcode(new QRCode("x"), 10, 200, 42, null,
            new TilingPattern(2, 2).Fill(new Shape().Rect(0, 0, 1, 1), Color.Black));
        string content = Encoding.Latin1.GetString(page.Content.Data);
        Assert.Contains(" 18 re", content);
        Assert.Contains(" 60 re", content);
        Assert.Contains("/Pattern cs", content);
        Assert.Throws<ArgumentNullException>(() => page.DrawBarcode(null!, 0, 0, 10));
    }
}
