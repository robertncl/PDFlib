using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class ImageTests
{
    /// <summary>Same as the Python and Java suites' image document.</summary>
    private const string ImageSampleSha256 = "0270d737521fb08b04c49205ddc14f0a10a3a417eb0bf9236f05475be395ca73";

    private static Image Load(string name) => Image.Open(TestData(name));

    private static byte[] Decoded(PdfStream stream) =>
        Filters.Decode(stream.Data, stream.Dictionary["Filter"], stream.Dictionary["DecodeParms"]);

    private static byte[] Bytes(params int[] values) => values.Select(v => (byte)v).ToArray();

    [Fact]
    public void JpegIsEmbeddedUnchanged()
    {
        Image image = Load("rgb.jpg");
        Assert.Equal((16, 8), (image.Width, image.Height));
        PdfDictionary d = image.XObject.Dictionary;
        Assert.Equal(new PdfName("DeviceRGB"), d["ColorSpace"]);
        Assert.Equal(new PdfName("DCTDecode"), d["Filter"]);
        Assert.Equal(new PdfInteger(8), d["BitsPerComponent"]);
        Assert.Equal(File.ReadAllBytes(TestData("rgb.jpg")), image.XObject.Data);
        Assert.Null(image.SMask);
        Assert.Equal(new PdfName("DeviceGray"), Load("gray.jpg").XObject.Dictionary["ColorSpace"]);
    }

    private static byte[] JpegHeader(int components, bool adobe = false, int precision = 8)
    {
        var output = new List<byte> { 0xFF, 0xD8 };
        if (adobe)
        {
            output.AddRange(Bytes(0xFF, 0xEE, 0, 14));
            output.AddRange(Encoding.ASCII.GetBytes("Adobe"));
            output.AddRange(new byte[7]);
        }
        output.AddRange(Bytes(0xFF, 0xC0, 0, 8 + 3 * components, precision, 0, 2, 0, 3, components));
        output.AddRange(new byte[3 * components]);
        output.AddRange(Bytes(0xFF, 0xDA));
        return output.ToArray();
    }

    [Fact]
    public void CmykJpeg()
    {
        Image image = Image.FromBytes(JpegHeader(4, adobe: true));
        Assert.Equal(new PdfName("DeviceCMYK"), image.XObject.Dictionary["ColorSpace"]);
        Assert.Equal(PdfArray.Of(1, 0, 1, 0, 1, 0, 1, 0), image.XObject.Dictionary["Decode"]);
        Assert.False(Image.FromBytes(JpegHeader(4)).XObject.Dictionary.ContainsKey("Decode"));
    }

    [Theory]
    [InlineData("rgb")]
    [InlineData("gray2")]
    [InlineData("rgba16")]
    [InlineData("gray-alpha")]
    [InlineData("palette")]
    [InlineData("tiny")]
    public void InterlacedPngGivesTheSamePixels(string name)
    {
        // Each adam7-*.png has the pixels of adam7-*-plain.png, in seven passes.
        Image interlaced = Load($"adam7-{name}.png");
        Image plain = Load($"adam7-{name}-plain.png");
        Assert.Equal((plain.Width, plain.Height), (interlaced.Width, interlaced.Height));
        foreach (string key in new[] { "ColorSpace", "BitsPerComponent", "Mask" })
        {
            Assert.Equal(plain.XObject.Dictionary.Get(key), interlaced.XObject.Dictionary.Get(key));
        }
        Assert.False(interlaced.XObject.Dictionary.ContainsKey("DecodeParms")); // rows put together, then compressed
        Assert.Equal(Decoded(plain.XObject), Decoded(interlaced.XObject));
        Assert.Equal(plain.SMask is null, interlaced.SMask is null);
        if (plain.SMask is not null)
        {
            Assert.Equal(Decoded(plain.SMask), Decoded(interlaced.SMask!));
        }
    }

    [Fact]
    public void BadImages()
    {
        Assert.Throws<ImageFormatException>(() => Image.FromBytes(Encoding.ASCII.GetBytes("GIF89a")));
        Assert.Throws<ImageFormatException>(() => Image.FromBytes(Bytes(0xFF, 0xD8, 0xFF, 0xDA)));
        Assert.Throws<PdfUnsupportedException>(() => Image.FromBytes(JpegHeader(3, precision: 12)));
        // Flagged as interlaced, but the data is not.
        Assert.Throws<ImageFormatException>(() => Load("interlaced-bad.png"));
        Assert.Throws<ImageFormatException>(() => Image.FromBytes(File.ReadAllBytes(TestData("rgb.png"))[..40]));
    }

    [Fact]
    public void PngRgbKeepsItsCompressedData()
    {
        Image image = Load("rgb.png");
        Assert.Equal((3, 5), (image.Width, image.Height));
        Assert.Equal(new PdfInteger(15), ((PdfDictionary)image.XObject.Dictionary["DecodeParms"]!)["Predictor"]);
        Assert.Null(image.SMask);
        Assert.Equal(Bytes(255, 0, 0, 0, 255, 0, 0, 0, 255, 10, 20, 30, 40, 50, 60, 70, 80, 90,
            200, 100, 50, 25, 12, 6, 3, 1, 0, 0, 0, 0, 128, 128, 128, 255, 255, 255, 1, 2, 3, 4, 5, 6, 7, 8, 9),
            Decoded(image.XObject));
    }

    [Fact]
    public void PngGrayAlphaIsSplit()
    {
        Image image = Load("gray-alpha.png");
        Assert.Equal(new PdfName("DeviceGray"), image.XObject.Dictionary["ColorSpace"]);
        Assert.Equal(Bytes(0, 128, 255, 64), Decoded(image.XObject));
        Assert.Equal(Bytes(255, 0, 128, 32), Decoded(image.SMask!));
    }

    [Fact]
    public void PngRgba16IsSplit()
    {
        Image image = Load("rgba16.png");
        Assert.Equal(new PdfInteger(16), image.XObject.Dictionary["BitsPerComponent"]);
        Assert.Equal(Bytes(0xFF, 0xFF, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC), Decoded(image.XObject));
        Assert.Equal(Bytes(0x80, 0x00, 0xFF, 0xFF), Decoded(image.SMask!));
        Assert.Equal(new PdfInteger(16), image.SMask!.Dictionary["BitsPerComponent"]);
    }

    [Fact]
    public void PngPaletteWithTransparency()
    {
        Image image = Load("palette.png");
        PdfDictionary d = image.XObject.Dictionary;
        Assert.Equal(PdfArray.Of(new PdfName("Indexed"), new PdfName("DeviceRGB"), 3,
            new PdfString(Bytes(255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255))), d["ColorSpace"]);
        Assert.Equal(new PdfInteger(2), d["BitsPerComponent"]);
        Assert.Equal(Bytes(0b00011011, 0b11100100), Decoded(image.XObject));
        Assert.Equal(Bytes(0, 128, 255, 255, 255, 255, 128, 0), Decoded(image.SMask!));
    }

    [Fact]
    public void PngGrayColorKey()
    {
        Image image = Load("gray-trns.png");
        Assert.Null(image.SMask);
        Assert.Equal(PdfArray.Of(100, 100), image.XObject.Dictionary["Mask"]);
        Assert.Equal(Bytes(0, 100, 200, 100), Decoded(image.XObject));
    }

    private static Document ImageDocument()
    {
        var doc = new Document();
        Image jpeg = Load("rgb.jpg");
        Image png = Load("rgb.png");
        var p1 = doc.AddPage(612, 792);
        p1.DrawImage(jpeg, 72, 600);
        p1.DrawImage(png, 72, 400, width: 150);
        var p2 = doc.AddPage(612, 792);
        p2.DrawImage(jpeg, 100, 100, width: 320, height: 160);
        p2.DrawText("Images", 72, 700);
        return doc;
    }

    [Fact]
    public void ImageDocumentIsIdenticalAcrossLanguages()
    {
        Assert.Equal(ImageSampleSha256, Convert.ToHexString(SHA256.HashData(ImageDocument().ToBytes())).ToLowerInvariant());
    }

    [Fact]
    public void DrawImage()
    {
        var reader = new PdfReader(ImageDocument().ToBytes());
        var pages = reader.Pages;
        var x1 = (PdfDictionary)((PdfDictionary)pages[0]["Resources"]!)["XObject"]!;
        Assert.Equal(new[] { "Im1", "Im2" }, x1.Keys);
        var x2 = (PdfDictionary)((PdfDictionary)pages[1]["Resources"]!)["XObject"]!;
        Assert.Equal(new[] { "Im1" }, x2.Keys);
        Assert.Equal(x1["Im1"], x2["Im1"]);
        byte[] content = reader.DecodeStream((PdfStream)reader.Resolve(pages[0]["Contents"]));
        Assert.Equal("q\n16 0 0 8 72 600 cm\n/Im1 Do\nQ\nq\n150 0 0 250 72 400 cm\n/Im2 Do\nQ\n", Encoding.ASCII.GetString(content));
    }

    [Fact]
    public void DrawImageHeightOnlyAndErrors()
    {
        var page = new Document().AddPage();
        page.DrawImage(Load("rgb.jpg"), 0, 0, height: 4);
        Assert.Equal("q\n8 0 0 4 0 0 cm\n/Im1 Do\nQ\n", Encoding.ASCII.GetString(page.Content.Data));
        Assert.Throws<ArgumentException>(() => page.DrawImage(Load("rgb.jpg"), 0, 0, width: -1));
    }

    [Fact]
    public void SoftMaskIsLinked()
    {
        var doc = new Document();
        doc.AddPage().DrawImage(Load("gray-alpha.png"), 0, 0);
        var reader = new PdfReader(doc.ToBytes());
        var xobject = (PdfStream)reader.Resolve(((PdfDictionary)((PdfDictionary)reader.Pages[0]["Resources"]!)["XObject"]!)["Im1"]);
        var smask = (PdfStream)reader.Resolve(xobject.Dictionary["SMask"]);
        Assert.Equal(Bytes(255, 0, 128, 32), reader.DecodeStream(smask));
        Assert.Equal(Bytes(0, 128, 255, 64), reader.DecodeStream(xobject));
        Assert.False(Load("gray-alpha.png").XObject.Dictionary.ContainsKey("SMask"));
    }

    /// <summary>PdfPig, an independent reader, finds every image with its size.</summary>
    [Fact]
    public void PdfPigFindsImages()
    {
        var doc = new Document();
        var page = doc.AddPage();
        foreach (string name in new[] { "rgb.png", "gray-alpha.png", "palette.png", "rgb.jpg" })
        {
            page.DrawImage(Load(name), 0, 0);
        }
        using var pdf = PdfDocument.Open(doc.ToBytes());
        var images = pdf.GetPage(1).GetImages().OrderBy(i => i.WidthInSamples * 100 + i.HeightInSamples).ToList();
        Assert.Equal(new[] { (2, 2), (3, 5), (4, 2), (16, 8) }, images.Select(i => (i.WidthInSamples, i.HeightInSamples)));
        Assert.True(images[1].TryGetPng(out byte[]? png)); // rgb.png, decoded through our FlateDecode + predictor
        Assert.NotEmpty(png!);
    }

    [Fact]
    public void PngAlphaInflationIsBoundedByItsSize()
    {
        // 2x2 RGBA whose image data inflates to 8 MiB; only the 18 bytes the size needs
        // are inflated and the rest is ignored, as libpng does.
        Image image = Load("alpha-bomb.png");
        Assert.Equal(new byte[12], Decoded(image.XObject));
        Assert.Equal(new byte[4], Decoded(image.SMask!));
        Assert.Equal(18, Filters.Inflate(Zlib(new byte[8 << 20]), 18).Length);
    }

    [Fact]
    public void PngTooLargeToSplitAlpha()
    {
        TooLarge(100_000, 100_000, 8, 6);
        TooLarge(1, 5_000_000, 8, 6); // not much data, but too many rows
        TooLarge(20_000, 20_000, 1, 3); // 50 MB, but its alpha has a byte a pixel
    }

    private static void TooLarge(int width, int height, byte depth, byte kind)
    {
        var header = new byte[13];
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(header, width);
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(4), height);
        header[8] = depth;
        header[9] = kind;
        byte[] png = new byte[] { 0x89, (byte)'P', (byte)'N', (byte)'G', 13, 10, 26, 10 }
            .Concat(PngChunk("IHDR", header)).Concat(PngChunk("PLTE", new byte[6]))
            .Concat(PngChunk("tRNS", new byte[1])).Concat(PngChunk("IDAT", Zlib(new byte[1])))
            .Concat(PngChunk("IEND", Array.Empty<byte>())).ToArray();
        var e = Assert.Throws<ImageFormatException>(() => Image.FromBytes(png));
        Assert.Contains("too large", e.Message);
    }

    private static byte[] PngChunk(string kind, byte[] data)
    {
        byte[] type = Encoding.ASCII.GetBytes(kind);
        var output = new byte[12 + data.Length];
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(output, data.Length);
        type.CopyTo(output, 4);
        data.CopyTo(output, 8);
        uint crc = 0xFFFFFFFF;
        foreach (byte b in type.Concat(data))
        {
            crc ^= b;
            for (int k = 0; k < 8; k++)
            {
                crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xEDB88320 : crc >> 1;
            }
        }
        crc ^= 0xFFFFFFFF;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(output.AsSpan(8 + data.Length), crc);
        return output;
    }
}
