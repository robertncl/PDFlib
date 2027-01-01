using System.Security.Cryptography;

namespace PdfLib.Tests;

/// <summary>POSTNET, PLANET and MSI barcodes on a page.</summary>
public class PostalBarcodeTests
{
    // The same in the Python and Java suites.
    private const string SampleSha256 = "3629daf2461ec4b93c5bc8fb7b2a33e45d7c1e28892764710c6a0d38702a1192";

    private static PostalBarcode Make(string kind, string data) =>
        kind == "POSTNET" ? new POSTNET(data) : new PLANET(data);

    public static IEnumerable<object[]> Cases => File.ReadLines(TestUtil.TestData("postal-barcodes.txt"))
        .Where(l => l.Length > 0 && l[0] != '#').Select(l => new object[] { l });

    [Theory]
    [MemberData(nameof(Cases))]
    public void SharedCases(string line)
    {
        string[] f = line.Split('\t');
        if (f[2].StartsWith("! ", StringComparison.Ordinal))
        {
            var error = Assert.Throws<ArgumentException>(() => Make(f[0], f[1]));
            Assert.StartsWith(f[2][2..], error.Message);
            return;
        }
        PostalBarcode code = Make(f[0], f[1]);
        Assert.Equal(f[2], string.Concat(code.Tall.Select(tall => tall ? '1' : '0')));
        Assert.Equal(9 * f[2].Length - 5, code.Columns);
        Assert.Equal(5, code.Rows);
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(300, 200);
        page.DrawBarcode(new POSTNET("555551237"), 20, 150, 170);
        page.DrawBarcode(new POSTNET("12345"), 20, 120, 100, 12, new Color(0, 0, 0.6), "A ZIP Code");
        page.DrawBarcode(new PLANET("01234567890"), 20, 90, 200);
        page.DrawBarcode(new MSI("1234567", 1), 20, 40, 120, StandardFont.Of("Helvetica"));
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());

    [Fact]
    public void WhatABarcodeSays()
    {
        Assert.Equal("5555512372", new POSTNET("555551237").Text);
        Assert.Equal("012345678905", new PLANET("01234567890").Text);
        Assert.Equal("123456741", new MSI("1234567", 2).Text);
        Assert.Equal("12345674", new PdfReader(Sample()).ExtractText(0));
    }

    [Fact]
    public void Checks()
    {
        foreach (string data in new[] { null!, new string('1', 10001) })
        {
            Assert.Throws<ArgumentException>(() => new POSTNET(data));
            Assert.Throws<ArgumentException>(() => new PLANET(data));
            Assert.Throws<ArgumentException>(() => new MSI(data));
        }
    }
}
