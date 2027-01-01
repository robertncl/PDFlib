using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace PdfLib.Tests;

/// <summary>EAN, UPC, Code 39, Interleaved 2 of 5, Codabar and GS1-128 barcodes, and barcodes with their text.</summary>
public class LinearBarcodeTests
{
    // The same in the Python and Java suites.
    private const string SampleSha256 = "c462171459b16a7d79d53723824b8e1f81313aa06ceb052e376ebda8a5bcd255";

    private static readonly Font Helvetica = StandardFont.Of("Helvetica");

    /// <summary>The barcode of a line of testdata/linear-barcodes.txt.</summary>
    private static LinearBarcode Make(string kind, string data, string options)
    {
        string? addon = options == "-" ? null : options;
        string[] given = options.Split(',');
        int wide = given.Where(o => o.Length == 1 && char.IsAsciiDigit(o[0])).Select(int.Parse).FirstOrDefault(3);
        return kind switch
        {
            "EAN13" => new EAN13(data, addon),
            "EAN8" => new EAN8(data, addon),
            "UPCA" => new UPCA(data, addon),
            "UPCE" => new UPCE(data, addon),
            "Code39" => new Code39(data, given.Contains("ascii"), given.Contains("check"), wide),
            "ITF" => new ITF(data, given.Contains("check"), wide),
            "Codabar" => addon is null ? new Codabar(data) : new Codabar(data, given[0][0], given[1][0], wide),
            "MSI" => addon is null ? new MSI(data) : new MSI(data, int.Parse(options)),
            "GS1" => Code128.Gs1(data),
            _ => throw new InvalidOperationException(kind),
        };
    }

    public static IEnumerable<object[]> Cases => File.ReadLines(TestUtil.TestData("linear-barcodes.txt"))
        .Where(l => l.Length > 0 && l[0] != '#').Select(l => new object[] { l });

    [Theory]
    [MemberData(nameof(Cases))]
    public void SharedCases(string line)
    {
        string[] f = line.Split('\t');
        string data = Regex.Replace(f[1], @"\\(?:t|x(..)|u(....))", m => m.Value == @"\t" ? "\t"
            : ((char)Convert.ToInt32(m.Groups[1].Value + m.Groups[2].Value, 16)).ToString());
        if (f[3].StartsWith("! ", StringComparison.Ordinal))
        {
            var error = Assert.Throws<ArgumentException>(() => Make(f[0], data, f[2]));
            Assert.StartsWith(f[3][2..], error.Message);
            return;
        }
        LinearBarcode code = Make(f[0], data, f[2]);
        Assert.Equal(f[3], string.Concat(code.Widths));
        Assert.Equal(code.Widths.Sum(), code.Columns);
        Assert.Equal(1, code.Rows);
    }

    private static byte[] Sample()
    {
        var doc = new Document { Tagged = true };
        Page page = doc.AddPage(400, 400);
        page.DrawBarcode(new EAN13("978030640615", "51299"), 30, 280, 150, Helvetica);
        page.DrawBarcode(new EAN8("9638507"), 220, 280, 80, Helvetica, color: new Color(0, 0, 0.6));
        page.DrawBarcode(new UPCA("03600029145"), 30, 170, 110, StandardFont.Of("Courier-Bold"), 9, 80);
        page.DrawBarcode(new UPCE("123456"), 200, 170, 60, StandardFont.Of("Times-Roman"), alt: "A UPC-E barcode");
        page.DrawBarcode(new Code39("PDFLIB-39"), 30, 120, 130, Helvetica);
        page.DrawBarcode(new ITF("1540014128876", checkDigit: true), 200, 120, 130, Helvetica);
        page.DrawBarcode(new Codabar("40156", 'A', 'B'), 30, 70, 100, Helvetica, null, null,
            new LinearGradient(30, 0, 130, 0, new[] { new Gradient.Stop(0, new Color(0, 0, 0)), new Gradient.Stop(1, new Color(0.5, 0, 0)) }));
        page.DrawBarcode(Code128.Gs1("(01)09501101530003(17)271231(10)AB-123"), 160, 60, 220, Helvetica);
        page.DrawBarcode(new Code128("too much text to write it in ten points"), 30, 20, 130, Helvetica);
        page.DrawBarcode(new EAN13("4006381333931"), 220, 5, 70, 50);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(SampleSha256, Convert.ToHexString(SHA256.HashData(Sample())).ToLowerInvariant());

    [Fact]
    public void TheTextIsWritten()
    {
        string text = new PdfReader(Sample()).ExtractText(0);
        foreach (string piece in new[]
        {
            "9 780306 406157", "51299", "9638 5074", "0 36000 29145 2", "0 123456 5", "PDFLIB-39", "15400141288763",
            "40156", "(01)09501101530003(17)271231(10)AB-123", "too much text to write it in ten points",
        })
        {
            Assert.Contains(piece, text);
        }
        Assert.DoesNotContain("4006381333931", text);
    }

    [Fact]
    public void WhatABarcodeSays()
    {
        var code = new EAN13("978030640615", "51299");
        Assert.Equal("9780306406157 51299", code.Text);
        Assert.Equal("9780306406157", code.Digits);
        Assert.Equal("51299", code.Addon);
        Assert.Equal("04252614", new UPCE("042100005264").Text);
        Assert.Equal("15400141288763", new ITF("1540014128876", checkDigit: true).Text);
        Assert.Equal("40156", new Codabar("40156").Text);
        Assert.Equal("A 1", new Code39("A 1").Text);
        Assert.Equal("(10)AB12(21)345", Code128.Gs1("(10)AB12(21)345").Text);
    }

    [Fact]
    public void FunctionCharacters()
    {
        Assert.Equal(new[] { 105, 102, 10, 100, 33, 34, 17, 18, 102, 18, 99, 13, 45, 0, 106 },
            Code128.Gs1("(10)AB12(21)345").Values);
        Assert.Equal(new[] { 105, 102, 17, 27, 12, 31, 20, 1, 34, 106 }, Code128.Gs1("(17)271231(20)01").Values);
    }

    [Fact]
    public void Checks()
    {
        Page page = new Document().AddPage();
        var code = new EAN13("4006381333931");
        Assert.Throws<ArgumentException>(() => page.DrawBarcode(code, 0, 0, 95, Helvetica, 10, 20));
        Assert.Throws<ArgumentException>(() => page.DrawBarcode(code, 0, 0, 95, Helvetica, null, 0));
        Assert.Throws<ArgumentException>(() => page.DrawBarcode(code, 0, 0, double.NaN, Helvetica));
        Assert.ThrowsAny<ArgumentException>(() => page.DrawBarcode(code, 0, 0, 95, Helvetica, 0));
        Assert.Throws<ArgumentNullException>(() => page.DrawBarcode(code, 0, 0, 95, (Font)null!));
        var tooLong = new string('1', 10001);
        Assert.Throws<ArgumentException>(() => new EAN13(tooLong));
        Assert.Throws<ArgumentException>(() => new Code39(tooLong));
        Assert.Throws<ArgumentException>(() => new ITF(tooLong));
        Assert.Throws<ArgumentException>(() => new Codabar(tooLong));
        Assert.Throws<ArgumentException>(() => Code128.Gs1("(10)" + tooLong));
        Assert.Throws<ArgumentException>(() => Code128.Gs1(null!));
        Assert.Throws<ArgumentException>(() => new EAN13(null!));
        Assert.Throws<ArgumentException>(() => new Code128(null!));
    }
}
