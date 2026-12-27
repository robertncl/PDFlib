using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib.Tests;

/// <summary>PDF417 barcodes.</summary>
public class PDF417Tests
{
    // The same in the Python and Java suites.
    private const string SampleSha256 = "ae3e0b02f9a7fbc672363c9dc351434addd47af3120300f0c545c7c704f495da";

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    /// <summary>The data of a line of testdata/pdf417.txt.</summary>
    private static string Unescape(string data)
    {
        string s = Regex.Replace(data, @"\{(\d+)\*(.*?)\}",
            m => string.Concat(Enumerable.Repeat(m.Groups[2].Value, int.Parse(m.Groups[1].Value))));
        return Regex.Replace(s, @"\\(?:r|x(..)|u(....))", m => m.Value == @"\r" ? "\r"
            : ((char)Convert.ToInt32(m.Groups[1].Value + m.Groups[2].Value, 16)).ToString());
    }

    private static PDF417 Make(string kind, string data)
    {
        int number = kind.Contains('=') ? int.Parse(kind[(kind.IndexOf('=') + 1)..]) : 0;
        return kind == "bytes" ? new PDF417(Encoding.Latin1.GetBytes(data)) : kind == "text" ? new PDF417(data)
            : kind.StartsWith("level", StringComparison.Ordinal) ? new PDF417(data, level: number) : new PDF417(data, columns: number);
    }

    public static IEnumerable<object[]> Cases => File.ReadLines(TestUtil.TestData("pdf417.txt"))
        .Where(l => l.Length > 0 && l[0] != '#').Select(l => new object[] { l });

    [Theory]
    [MemberData(nameof(Cases))]
    public void SharedCases(string line)
    {
        string[] f = line.Split('\t');
        string data = Unescape(f[1]);
        if (f[2].StartsWith("! ", StringComparison.Ordinal))
        {
            Assert.StartsWith(f[2][2..], Assert.Throws<ArgumentException>(() => Make(f[0], data)).Message);
            return;
        }
        PDF417 code = Make(f[0], data);
        var modules = Enumerable.Range(0, code.Rows).Select(_ => new string('0', code.Columns).ToCharArray()).ToArray();
        foreach ((int row, int column, int length) in code.Runs())
        {
            Array.Fill(modules[row], '1', column, length);
        }
        string text = string.Concat(modules.Select(r => new string(r) + "\n"));
        Assert.Equal(f[2], $"{code.Rows} {code.Columns} {code.Level} {Sha256(Encoding.ASCII.GetBytes(text))}");
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(400, 300);
        page.DrawBarcode(new PDF417("https://example.com/a?b=1"), 20, 200, 160);
        page.DrawBarcode(new PDF417("日本語のテキスト", level: 4), 200, 200, 160, color: new Color(0, 0, 0.6), alt: "A PDF417 in Japanese");
        page.DrawBarcode(new PDF417(string.Concat(Enumerable.Repeat("1234567890", 5)), columns: 8), 20, 120, 200, 60);
        page.DrawBarcode(new PDF417(Enumerable.Range(0, 256).Select(i => (byte)i).ToArray()), 20, 20, 160);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() => Assert.Equal(SampleSha256, Sha256(Sample()));

    [Fact]
    public void WhatASymbolSays()
    {
        var code = new PDF417("PDF417", level: 1, columns: 3);
        Assert.Equal("PDF417", code.Text);
        Assert.Equal((1, 3, 3), (code.Level, code.DataColumns, code.Rows));
        Assert.Equal(new[] { 5, 453, 178, 121, 239, 452, 327, 657, 619 }, code.Codewords); // the example of the standard
        Assert.Throws<ArgumentException>(() => new PDF417((string)null!));
        Assert.Throws<ArgumentException>(() => new PDF417((byte[])null!));
    }

    [Fact]
    public void MuchDataIsQuick()
    {
        var clock = System.Diagnostics.Stopwatch.StartNew();
        foreach (string data in new[] { new string('1', 2710), string.Concat(Enumerable.Repeat("a1B;", 400)), new string('x', 1_000_000) })
        {
            try
            {
                _ = new PDF417(data);
            }
            catch (ArgumentException e)
            {
                Assert.Contains("too much", e.Message);
            }
        }
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(5));
    }
}
