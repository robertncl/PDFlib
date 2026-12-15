using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class ObjectStreamsTests
{
    // The sample document with object streams, uncompressed: the same in every language.
    private const string CompactSha256 = "a1ce64bedb35c9a28a250f42615fe5a42ac4d44d3fdda1c387f7b2f6c6681a29";

    private static Document CompactSample(bool compress = false)
    {
        Document doc = DocumentTests.SampleDocument();
        doc.ObjectStreams = true;
        doc.Compress = compress;
        return doc;
    }

    [Fact]
    public void SampleIsIdenticalAcrossLanguages()
    {
        Assert.Equal(CompactSha256, Convert.ToHexString(SHA256.HashData(CompactSample().ToBytes())).ToLowerInvariant());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void Readers(bool compress)
    {
        byte[] data = CompactSample(compress).ToBytes();
        string text = Encoding.Latin1.GetString(data);
        Assert.DoesNotContain("\nxref\n", text);
        Assert.DoesNotContain("trailer", text);
        var reader = new PdfReader(data);
        Assert.False(reader.IsRepaired);
        Assert.True(reader.XrefIsStream);
        Assert.Equal(new PdfReader(DocumentTests.SampleDocument().ToBytes()).ExtractText(0), reader.ExtractText(0));
        using var pdf = PdfDocument.Open(data);
        Assert.Equal(2, pdf.NumberOfPages);
        Assert.Equal("Sample", pdf.Information.Title);
        Assert.StartsWith("Hello, world", pdf.GetPage(1).Text);
    }

    [Fact]
    public void Smaller()
    {
        Document plain = DocumentTests.SampleDocument();
        plain.Compress = true;
        Assert.True(CompactSample(compress: true).ToBytes().Length < plain.ToBytes().Length * 0.8);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void Encrypted(bool compress)
    {
        Document doc = CompactSample(compress);
        doc.Encrypt("user", "owner");
        byte[] data = doc.ToBytes();
        Assert.DoesNotContain("Sample", Encoding.Latin1.GetString(data));
        Assert.StartsWith("Hello, world", new PdfReader(data, "user").ExtractText(0));
        using var pdf = PdfDocument.Open(data, new UglyToad.PdfPig.ParsingOptions { Password = "user" });
        Assert.Equal("Sample", pdf.Information.Title);
    }

    [Fact]
    public void ManyObjects()
    {
        var doc = new Document { ObjectStreams = true };
        for (int i = 0; i < 2000; i++)
        {
            doc.AddPage().DrawText($"Page {i + 1}", 72, 700);
        }
        var watch = System.Diagnostics.Stopwatch.StartNew();
        byte[] data = doc.ToBytes();
        Assert.True(watch.Elapsed < TimeSpan.FromSeconds(5));
        var reader = new PdfReader(data);
        Assert.Equal(2000, reader.Pages.Count);
        Assert.Equal("Page 2000", reader.ExtractText(1999));
        Assert.Equal(21, Encoding.Latin1.GetString(data).Split("/ObjStm").Length - 1);
        using var pdf = PdfDocument.Open(data);
        Assert.Equal(2000, pdf.NumberOfPages);
    }

    [Fact]
    public void NeedsPdf15()
    {
        Assert.Throws<ArgumentException>(() => new PdfWriter("1.4", objectStreams: true));
        Assert.Throws<ArgumentException>(() => new Document("1.4") { ObjectStreams = true });
        _ = new PdfWriter("1.5", objectStreams: true);
    }

    [Fact]
    public void MergeAndSplit()
    {
        var sample = new PdfReader(DocumentTests.SampleDocument().ToBytes());
        var merged = new PdfReader(Assembler.Merge(new[] { sample, sample }, compress: true, objectStreams: true));
        Assert.Equal(4, merged.Pages.Count);
        Assert.True(merged.XrefIsStream);
        List<byte[]> parts = Assembler.Split(sample, objectStreams: true);
        Assert.Equal(2, parts.Count);
        Assert.All(parts, part =>
        {
            Assert.Contains("/ObjStm", Encoding.Latin1.GetString(part));
            Assert.Single(new PdfReader(part).Pages);
        });
    }
}
