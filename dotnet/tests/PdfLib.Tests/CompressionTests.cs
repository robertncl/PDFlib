using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class CompressionTests
{
    private static byte[] Lzw(byte[] data, int maxSize = Filters.MaxDecodedSize) =>
        Filters.Decode(data, new PdfName("LZWDecode"), null, maxSize);

    // -- LZWDecode -----------------------------------------------------------

    [Fact]
    public void LzwExampleFromTheStandard() =>
        // ISO 32000-1, 7.4.4.2: the codes 256 45 258 258 65 259 66 257, in 9 bits.
        Assert.Equal(new byte[] { 45, 45, 45, 45, 45, 65, 45, 45, 45, 66 }, Lzw(Convert.FromHexString("800B6050220C0C8501")));

    [Fact]
    public void LzwPdf()
    {
        // Page 1: EarlyChange 1, codes up to 11 bits. Page 2: EarlyChange 0 with a PNG
        // predictor. Page 3: the table fills and is cleared.
        PdfReader reader = PdfReader.Open(TestData("lzw.pdf"));
        Assert.False(reader.IsRepaired);
        foreach (var (index, word, count) in new[] { (0, "First", 40), (1, "Second", 30), (2, "Third", 70) })
        {
            string expected = string.Join("\n", Enumerable.Range(1, count).Select(i => $"{word} line {i} of {count}"));
            Assert.Equal(expected, reader.ExtractText(index));
        }
    }

    [Fact]
    public void LzwAgreesWithPdfPig()
    {
        // PdfPig, written separately, reads the test file's LZW content as we do.
        using var pdf = PdfDocument.Open(File.ReadAllBytes(TestData("lzw.pdf")));
        Assert.Contains("Third line 70 of 70", pdf.GetPage(3).Text);
        Assert.Contains("First line 40 of 40", pdf.GetPage(1).Text);
    }

    [Fact]
    public void LzwSizeLimit()
    {
        byte[] zeros = File.ReadAllBytes(TestData("lzw-zeros.bin"));
        Assert.True(zeros.Length < 3000);
        Assert.Equal(new byte[2_000_000], Lzw(zeros));
        var e = Assert.Throws<PdfSyntaxException>(() => Lzw(zeros, 1_000_000));
        Assert.Contains("exceeds 1000000 bytes", e.Message);
    }

    [Fact]
    public void LzwDamagedData()
    {
        // A code that is not in the table yet.
        Assert.Throws<PdfSyntaxException>(() => Lzw(Convert.FromHexString("807FC0")));
        // Data that stops without the end code keeps what was decoded: 32 bits hold the whole
        // codes 256, 45 and 258.
        Assert.Equal(new byte[] { 45, 45, 45 }, Lzw(Convert.FromHexString("800B6050")));
    }

    // -- writing compressed streams ---------------------------------------------

    private static Document Sample(bool compress)
    {
        var doc = new Document { Compress = compress };
        for (int i = 0; i < 3; i++)
        {
            Page page = doc.AddPage();
            for (int line = 0; line < 40; line++)
            {
                page.DrawText($"Page {i + 1}, line {line + 1}: the same words again and again", 72, 780 - 18 * line);
            }
        }
        return doc;
    }

    [Fact]
    public void DocumentCompress()
    {
        byte[] plainBytes = Sample(false).ToBytes();
        byte[] data = Sample(true).ToBytes();
        Assert.True(data.Length < plainBytes.Length / 3);
        var plain = new PdfReader(plainBytes);
        var packed = new PdfReader(data);
        for (int i = 0; i < 3; i++)
        {
            var stream = (PdfStream)packed.Resolve(packed.Pages[i].Get("Contents"));
            Assert.Equal(new PdfName("FlateDecode"), stream.Dictionary.Get("Filter"));
            Assert.Equal(plain.DecodeStream((PdfStream)plain.Resolve(plain.Pages[i].Get("Contents"))), packed.DecodeStream(stream));
            Assert.Equal(plain.ExtractText(i), packed.ExtractText(i));
        }
    }

    [Fact]
    public void CompressedDocumentAgreesWithPdfPig()
    {
        using var pdf = PdfDocument.Open(Sample(true).ToBytes());
        Assert.Contains("Page 3, line 40", pdf.GetPage(3).Text);
    }

    [Fact]
    public void CompressAndEncrypt()
    {
        Document doc = Sample(true);
        doc.Encrypt("user", "owner");
        var reader = new PdfReader(doc.ToBytes(), "user");
        var stream = (PdfStream)reader.Resolve(reader.Pages[0].Get("Contents"));
        Assert.Equal(new PdfName("FlateDecode"), stream.Dictionary.Get("Filter"));
        Assert.StartsWith("Page 1, line 1:", reader.ExtractText(0));
    }

    [Fact]
    public void WriterCompressesOnlyWhatItShould()
    {
        var writer = new PdfWriter(compress: true);
        byte[] lines = Encoding.ASCII.GetBytes(string.Concat(Enumerable.Repeat("0 0 m 100 100 l S\n", 100)));
        PdfReference big = writer.Add(new PdfStream(lines));
        PdfReference tiny = writer.Add(new PdfStream(B("q Q"))); // would grow
        PdfReference filtered = writer.Add(new PdfStream(B(string.Concat(Enumerable.Repeat("ÿØ not really a JPEG ", 50))),
            new PdfDictionary().Set("Filter", new PdfName("DCTDecode"))));
        PdfReference metadata = writer.Add(new PdfStream(B(string.Concat(Enumerable.Repeat("<x:xmpmeta> </x:xmpmeta>", 50))),
            new PdfDictionary().Set("Type", new PdfName("Metadata")).Set("Subtype", new PdfName("XML"))));
        PdfReference empty = writer.Add(new PdfStream(Array.Empty<byte>()));
        PdfReference pages = writer.Add(new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", new PdfArray()).Set("Count", 0));
        byte[] data = writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages)));
        var reader = new PdfReader(data);
        var bigStream = (PdfStream)reader.Get(big);
        Assert.Equal(new PdfName("FlateDecode"), bigStream.Dictionary.Get("Filter"));
        Assert.Equal(lines, reader.DecodeStream(bigStream));
        foreach (PdfReference r in new[] { tiny, metadata, empty })
        {
            Assert.False(((PdfStream)reader.Get(r)).Dictionary.ContainsKey("Filter"));
        }
        Assert.Equal(new PdfName("DCTDecode"), ((PdfStream)reader.Get(filtered)).Dictionary.Get("Filter"));
        // The writer's own objects are left as they were.
        Assert.False(((PdfStream)writer.Get(big)!).Dictionary.ContainsKey("Filter"));
        Assert.Equal(lines, ((PdfStream)writer.Get(big)!).Data);
    }

    [Fact]
    public void DefaultIsUncompressed()
    {
        Assert.False(new PdfWriter().Compress);
        Assert.False(new Document().Compress);
        Assert.False(new Assembler().Compress);
        Assert.Equal(DocumentTests.SampleSha256,
            Convert.ToHexString(SHA256.HashData(DocumentTests.SampleDocument().ToBytes())).ToLowerInvariant());
    }

    [Fact]
    public void MergeCompress()
    {
        PdfReader source = PdfReader.Open(TestData("classic.pdf"));
        var plain = new PdfReader(Assembler.Merge(new[] { source }));
        var packed = new PdfReader(Assembler.Merge(new[] { source }, compress: true));
        var stream = (PdfStream)packed.Resolve(packed.Pages[0].Get("Contents"));
        Assert.Equal(plain.DecodeStream((PdfStream)plain.Resolve(plain.Pages[0].Get("Contents"))), packed.DecodeStream(stream));
    }
}
