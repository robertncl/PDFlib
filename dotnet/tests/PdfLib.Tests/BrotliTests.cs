using System.Security.Cryptography;

namespace PdfLib.Tests;

/// <summary>The BrotliDecode filter (RFC 7932).</summary>
public class BrotliTests
{
    private static readonly PdfName Name = new("BrotliDecode");

    // Of a page.
    private static readonly byte[] Content = Convert.FromHexString(
        "8b16804254202f4631203132205466203130203230205464202842726f746c6920696e206120706167652920546a20455403");

    // Six rows with PNG's Up filter.
    private static readonly byte[] Rows = Convert.FromHexString("1b1d00f8a50204829d286001");

    public static IEnumerable<object[]> Cases => File.ReadLines(TestUtil.TestData("brotli.txt"))
        .Where(l => l.Length > 0 && l[0] != '#').Select(l => new object[] { l });

    [Theory]
    [MemberData(nameof(Cases))]
    public void SharedCases(string line)
    {
        string[] f = line.Split('\t');
        byte[] data = Convert.FromHexString(f[0]);
        if (f[1].StartsWith("! ", StringComparison.Ordinal))
        {
            Assert.Equal(f[1][2..], Assert.Throws<PdfSyntaxException>(() => Filters.Decode(data, Name)).Message);
            return;
        }
        byte[] result = Filters.Decode(data, Name);
        Assert.Equal(f[1], $"{result.Length} {Convert.ToHexString(SHA256.HashData(result)).ToLowerInvariant()}");
    }

    [Fact]
    public void InAFile()
    {
        var writer = new PdfWriter();
        PdfReference pages = writer.Reserve();
        PdfReference font = writer.Add(new PdfDictionary().Set("Type", new PdfName("Font"))
            .Set("Subtype", new PdfName("Type1")).Set("BaseFont", new PdfName("Helvetica")));
        PdfReference content = writer.Add(new PdfStream(Content, new PdfDictionary().Set("Filter", Name)));
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 200, 50)).Set("Contents", content)
            .Set("Resources", new PdfDictionary().Set("Font", new PdfDictionary().Set("F1", font))));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        byte[] data = writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
        Assert.Equal("Brotli in a page", new PdfReader(data).ExtractText(0));
    }

    [Fact]
    public void Predictor() =>
        Assert.Equal(Enumerable.Range(0, 24).Select(i => (byte)(i / 4 + 1)),
            Filters.Decode(Rows, Name, new PdfDictionary().Set("Predictor", 12).Set("Columns", 4)));

    [Fact]
    public void Limits()
    {
        Assert.Contains("exceeds 29 bytes", Assert.Throws<PdfSyntaxException>(() => Filters.Decode(Rows, Name, null, 29)).Message);
        Assert.Equal(30, Filters.Decode(Rows, Name, null, 30).Length);
        Assert.Throws<PdfUnsupportedException>(
            () => Filters.Decode(Rows, Name, new PdfDictionary().Set("D", new PdfReference(5, 0))));
    }

    [Fact]
    public void CutOff()
    {
        byte[] whole = Filters.Decode(Content, Name);
        int before = 0;
        for (int n = 0; n < Content.Length; n++)
        {
            byte[] part = Filters.Decode(Content[..n], Name);
            Assert.Equal(whole[..part.Length], part);
            Assert.True(part.Length >= before);
            before = part.Length;
        }
        Assert.True(before > 40);
    }
}
