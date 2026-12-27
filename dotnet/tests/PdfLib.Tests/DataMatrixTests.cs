using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib.Tests;

/// <summary>Data Matrix barcodes.</summary>
public class DataMatrixTests
{
    // The same in the Python and Java suites.
    private const string SampleSha256 = "e118bb13fa5c79f9a9c423ecd85c93f2c9a06446c30647b584e2eb1ac7453558";

    private static string Sha256(byte[] data) => Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    /// <summary>The data of a line of testdata/data-matrix.txt.</summary>
    private static string Unescape(string data)
    {
        string s = Regex.Replace(data, @"\{(\d+)\*(.*?)\}",
            m => string.Concat(Enumerable.Repeat(m.Groups[2].Value, int.Parse(m.Groups[1].Value))));
        return Regex.Replace(s, @"\\(?:r|x(..)|u(....))", m => m.Value == @"\r" ? "\r"
            : ((char)Convert.ToInt32(m.Groups[1].Value + m.Groups[2].Value, 16)).ToString());
    }

    private static DataMatrix Make(string kind, string data)
    {
        bool rectangular = kind.StartsWith("rect", StringComparison.Ordinal);
        if (kind.EndsWith("gs1", StringComparison.Ordinal))
        {
            return DataMatrix.Gs1(data, rectangular);
        }
        return kind == "bytes" ? new DataMatrix(Encoding.Latin1.GetBytes(data), rectangular) : new DataMatrix(data, rectangular);
    }

    public static IEnumerable<object[]> Cases => File.ReadLines(TestUtil.TestData("data-matrix.txt"))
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
        DataMatrix code = Make(f[0], data);
        var text = new StringBuilder();
        for (int r = 0; r < code.Rows; r++)
        {
            for (int c = 0; c < code.Columns; c++)
            {
                text.Append(code.IsDark(r, c) ? '1' : '0');
            }
            text.Append('\n');
        }
        Assert.Equal(f[2], $"{code.Rows} {code.Columns} {Sha256(Encoding.ASCII.GetBytes(text.ToString()))}");
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(300, 300);
        page.DrawBarcode(new DataMatrix("https://example.com/a?b=1"), 20, 200, 80);
        page.DrawBarcode(new DataMatrix("日本語のテキスト"), 120, 200, 80, color: new Color(0, 0, 0.6), alt: "A Data Matrix in Japanese");
        page.DrawBarcode(DataMatrix.Gs1("(01)09501101530003(17)271231(10)AB-123", rectangular: true), 20, 100, 144);
        page.DrawBarcode(new DataMatrix(Enumerable.Range(0, 256).Select(i => (byte)i).ToArray()), 180, 20, 100);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() => Assert.Equal(SampleSha256, Sha256(Sample()));

    [Fact]
    public void WhatASymbolSays()
    {
        Assert.Equal("a b", new DataMatrix("a b").Text);
        Assert.Equal("(10)ab", DataMatrix.Gs1("(10)ab").Text);
        Assert.Throws<ArgumentException>(() => new DataMatrix((string)null!));
        Assert.Throws<ArgumentException>(() => new DataMatrix((byte[])null!));
    }

    [Fact]
    public void MuchDataIsQuick()
    {
        var clock = System.Diagnostics.Stopwatch.StartNew();
        foreach (string data in new[] { new string('1', 3116), string.Concat(Enumerable.Repeat("a1B;", 390)), new string('x', 1_000_000) })
        {
            try
            {
                _ = new DataMatrix(data);
            }
            catch (ArgumentException e)
            {
                Assert.Contains("too much", e.Message);
            }
        }
        Assert.True(clock.Elapsed < TimeSpan.FromSeconds(5));
    }
}
