using System.Buffers.Binary;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class PageImageTests
{
    /// <summary>The digest of every image's description and decoded pixels; the Python and Java suites expect the same.</summary>
    private const string ImagesSha256 = "673787cc68afd2a9091cbfb9fa37776c6bcdbd629bcaafb01a7135caf30cb607";

    private static IReadOnlyList<PageImage> Images() => new PdfReader(File.ReadAllBytes(TestData("images.pdf"))).GetImages(0);

    /// <summary>A PNG's IHDR and PLTE data and its inflated IDAT data, one after another.</summary>
    internal static byte[] PngParts(byte[] data)
    {
        var header = new MemoryStream();
        var idat = new MemoryStream();
        for (int pos = 8; pos < data.Length;)
        {
            int length = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(pos));
            string kind = Encoding.ASCII.GetString(data, pos + 4, 4);
            if (kind is "IHDR" or "PLTE")
            {
                header.Write(data, pos + 8, length);
            }
            else if (kind == "IDAT")
            {
                idat.Write(data, pos + 8, length);
            }
            pos += 12 + length;
        }
        idat.Position = 0;
        using var zlib = new ZLibStream(idat, CompressionMode.Decompress);
        zlib.CopyTo(header);
        return header.ToArray();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (PageImage im in Images())
        {
            sha.AppendData(Encoding.UTF8.GetBytes(
                $"{im.Name}|{im.Width}|{im.Height}|{im.BitsPerComponent}|{im.ColorSpace}|{im.Filter}|{im.Format}\n"));
            sha.AppendData(im.Format == "png" ? PngParts(im.Data) : im.Data);
        }
        Assert.Equal(ImagesSha256, Convert.ToHexString(sha.GetHashAndReset()).ToLowerInvariant());
    }

    [Fact]
    public void NamesAndFormats()
    {
        var found = Images();
        Assert.Equal(new[]
        {
            "Im1", "Im2", "Im3", "Im4", "Im5", "Im17", "Im6", "Im7", "Im8", "Im9", "Im10", "Im11", "Im12", "Im14",
            "Im15", "Im16", "Fm1/Im13",
        }, found.Select(i => i.Name));
        Assert.Equal("jpg", found[6].Format);
        Assert.Equal(File.ReadAllBytes(TestData("rgb.jpg")), found[6].Data);
        Assert.Equal("raw", found[13].Format);
    }

    [Fact]
    public void CcittMatchesPdfPig()
    {
        // PdfPig decodes CCITT fax data with its own decoder; the bits must be the same.
        using var pdf = PdfDocument.Open(TestData("images.pdf"));
        var theirs = pdf.GetPage(1).GetImages().ToList();
        var reader = new PdfReader(File.ReadAllBytes(TestData("images.pdf")));
        var ours = Images();
        int compared = 0;
        for (int i = 0; i < ours.Count; i++)
        {
            if (ours[i].Filter != "CCITTFaxDecode")
            {
                continue;
            }
            Assert.True(theirs[i].TryGetBytesAsMemory(out var bytes), ours[i].Name);
            var stream = (PdfStream)reader.Resolve(
                ((PdfDictionary)reader.Resolve(((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))!)
                    .Get("XObject"))!).Get(ours[i].Name))!;
            // Only the pixels: PdfPig fills the bits that pad each row to a byte with white, we with 0.
            int width = ours[i].Width;
            int row = (width + 7) / 8;
            byte last = (byte)(0xFF00 >> (width % 8 == 0 ? 8 : width % 8));
            byte[] mine = reader.DecodeStream(stream);
            byte[] pig = bytes.ToArray();
            Assert.Equal(mine.Length, pig.Length);
            for (int k = 0; k < mine.Length; k++)
            {
                byte keep = k % row == row - 1 ? last : (byte)0xFF;
                Assert.True((mine[k] & keep) == (pig[k] & keep), $"{ours[i].Name} byte {k}");
            }
            compared++;
        }
        Assert.Equal(6, compared);
    }

    [Fact]
    public void WrittenImagesComeBack()
    {
        var doc = new Document();
        doc.AddPage().DrawImage(PdfLib.Image.Open(TestData("gray.jpg")), 72, 600, 100, 50);
        var found = new PdfReader(doc.ToBytes()).GetImages(0);
        Assert.Equal("jpg", found[0].Format);
        Assert.Equal(File.ReadAllBytes(TestData("gray.jpg")), found[0].Data);
    }

    [Fact]
    public void SharedColorTable()
    {
        var writer = new PdfWriter();
        PdfReference table = writer.Add(new PdfStream(new byte[] { 0, 0, 0, 255, 255, 255 }));
        var space = PdfArray.Of(new PdfName("Indexed"), new PdfName("DeviceRGB"), 1, table);
        var xobjects = new PdfDictionary();
        for (int i = 0; i < 20; i++)
        {
            xobjects.Set("Im" + i, writer.Add(new PdfStream(new byte[] { 0x80 }, new PdfDictionary()
                .Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Image")).Set("Width", 1)
                .Set("Height", 1).Set("BitsPerComponent", 1).Set("ColorSpace", space))));
        }
        PdfReference pages = writer.Reserve();
        PdfReference page = writer.Add(new PdfDictionary().Set("Type", new PdfName("Page")).Set("Parent", pages)
            .Set("MediaBox", PdfArray.Of(0, 0, 1, 1)).Set("Resources", new PdfDictionary().Set("XObject", xobjects)));
        writer.Set(pages, new PdfDictionary().Set("Type", new PdfName("Pages")).Set("Kids", PdfArray.Of(page)).Set("Count", 1));
        var reader = new PdfReader(writer.ToBytes(writer.Add(new PdfDictionary().Set("Type", new PdfName("Catalog")).Set("Pages", pages))));
        var found = reader.GetImages(0);
        Assert.Equal(20, found.Count);
        Assert.All(found, image => Assert.Equal("png", image.Format));
    }

    [Fact]
    public void CcittWithAsManyColumnsAsThereCanBe() =>
        Assert.Throws<PdfSyntaxException>(
            () => Ccitt.Decode(new byte[1], 0, false, false, int.MaxValue, 2, true, false, 1 << 28));
}
