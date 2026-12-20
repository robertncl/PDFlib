using System.Buffers.Binary;
using System.Security.Cryptography;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>GIF and BMP images. The decoded pixels of each test file are the same in every language.</summary>
public class BitmapTests
{
    // The same in the Python and Java suites; see PixelDigest.
    private static readonly Dictionary<string, string> PixelsSha256 = new()
    {
        ["bgra-v4.bmp"] = "cc8b05437574b412ee2ecf68c7ccce9106897a6ef173653ff66acc6c76213405",
        ["bgrx32.bmp"] = "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49",
        ["interlaced.gif"] = "270f28d8d1a4b444bd0c3f63aa30fe486bd37ae29706a9647ebb22c3c416cb0a",
        ["mono1.bmp"] = "4950b67a24a6955b4723265fd109a3c8d7956c608b067de90bcbd80a9e8bd2a4",
        ["os2-core.bmp"] = "acdf94d9ad03002b8d4108e9b91cb63bd9b1895ded18673ef13aae1baa4f276a",
        ["pal.gif"] = "2423e9d82262d63ce5d67208e5e66d63c21859c3daf00dbcf9277a7230773a2a",
        ["pal4.bmp"] = "0992a56c83d694fc7e7d00456f1876c04c93627f50fd64faf4e00b161d2daa4a",
        ["pal8.bmp"] = "727f74e885e6e9ee7eb23574b89672d82c771f414552efa29ee2b5ee381205d2",
        ["rgb24.bmp"] = "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49",
        ["rgb565.bmp"] = "bf9817d818a88a5bf2e5edc8a3270b464f309759858d3b9df9b3f692afb2e563",
        ["rle4.bmp"] = "b4969ce91565fbce46f7c161ccb1ad06ed8ece8f81fda09d6b723483a1e3e896",
        ["rle8.bmp"] = "778a389c0b4c64c2f052cd7e82798a40ae64c3255b2315ff384d896c55a3b6ca",
        ["topdown24.bmp"] = "251388b8e86524fdc6c5bad44831b4b25013459d4190820c5ef2ea4ab2249539",
        ["transparent.gif"] = "77ba107504c593699e6b963f7e0e651c83a4f6b73a47eae6b0ae741447a15ebc",
    };

    public static IEnumerable<object[]> Names => PixelsSha256.Keys.Order().Select(n => new object[] { n });

    private static Image Load(string name) => Image.Open(TestData(name));

    private static byte[] Decoded(PdfStream stream) =>
        Filters.Decode(stream.Data, stream.Dictionary["Filter"], stream.Dictionary["DecodeParms"]);

    /// <summary>
    /// SHA-256 of the width and height (4 bytes each, big-endian), then "I" and the palette for
    /// indexed color or "R" for RGB, the decoded samples, then "A" and the decoded soft mask if
    /// there is one, then "M" and the color key if there is one.
    /// </summary>
    private static string PixelDigest(Image image)
    {
        var data = new List<byte>();
        var size = new byte[8];
        BinaryPrimitives.WriteInt32BigEndian(size, image.Width);
        BinaryPrimitives.WriteInt32BigEndian(size.AsSpan(4), image.Height);
        data.AddRange(size);
        if (image.XObject.Dictionary["ColorSpace"] is PdfArray space)
        {
            data.Add((byte)'I');
            data.AddRange(((PdfString)space[3]).Value.ToArray());
        }
        else
        {
            data.Add((byte)'R');
        }
        data.AddRange(Decoded(image.XObject));
        if (image.SMask is not null)
        {
            data.Add((byte)'A');
            data.AddRange(Decoded(image.SMask));
        }
        if (image.XObject.Dictionary["Mask"] is PdfArray mask)
        {
            data.Add((byte)'M');
            data.AddRange(mask.Select(v => (byte)((PdfInteger)v).Value));
        }
        return Convert.ToHexString(SHA256.HashData(data.ToArray())).ToLowerInvariant();
    }

    [Theory]
    [MemberData(nameof(Names))]
    public void PixelsAreTheSameInEveryLanguage(string name) => Assert.Equal(PixelsSha256[name], PixelDigest(Load(name)));

    /// <summary>The color of pixel (x, y) from the top left.</summary>
    private static (int R, int G, int B) RgbAt(Image image, int x, int y)
    {
        byte[] data = Decoded(image.XObject);
        int i = y * image.Width + x;
        if (image.XObject.Dictionary["ColorSpace"] is PdfArray space)
        {
            ReadOnlySpan<byte> palette = ((PdfString)space[3]).Value.Span;
            int index = data[i];
            return (palette[3 * index], palette[3 * index + 1], palette[3 * index + 2]);
        }
        return (data[3 * i], data[3 * i + 1], data[3 * i + 2]);
    }

    [Fact]
    public void PixelsAndTransparency()
    {
        Assert.Equal((228, 222, 158), RgbAt(Load("rgb24.bmp"), 12, 6)); // (19x, 37y, 23(x + y)), each mod 256
        Assert.Equal((100, 60, 18), RgbAt(Load("topdown24.bmp"), 2, 3));
        Assert.Equal((49, 36, 33), RgbAt(Load("rgb565.bmp"), 3, 1)); // (6, 9, 4) of (31, 63, 31), rounded
        Assert.Equal((150, 24, 112), RgbAt(Load("pal4.bmp"), 3, 2));
        Image bgra = Load("bgra-v4.bmp");
        byte[] alpha = Decoded(bgra.SMask!);
        Assert.Equal(255, alpha[5]);
        Assert.Equal(80, alpha[6]);
        Image gif = Load("transparent.gif");
        Assert.Equal(PdfArray.Of(3, 3), gif.XObject.Dictionary["Mask"]);
        Assert.Null(gif.SMask);
    }

    private static readonly byte[] Table = { 0, 0, 0, 255, 255, 255, 255, 0, 0, 0, 255, 0 };

    private static byte[] Gif(int width, int height, byte[] lzw, int minSize = 2, byte[]? table = null, int flags = 0x81)
    {
        var output = new MemoryStream();
        output.Write("GIF89a"u8);
        var screen = new byte[7];
        BinaryPrimitives.WriteUInt16LittleEndian(screen, (ushort)width);
        BinaryPrimitives.WriteUInt16LittleEndian(screen.AsSpan(2), (ushort)height);
        screen[4] = (byte)flags;
        output.Write(screen);
        output.Write(table ?? Table);
        var descriptor = new byte[10];
        descriptor[0] = 0x2C;
        BinaryPrimitives.WriteUInt16LittleEndian(descriptor.AsSpan(5), (ushort)width);
        BinaryPrimitives.WriteUInt16LittleEndian(descriptor.AsSpan(7), (ushort)height);
        output.Write(descriptor);
        output.WriteByte((byte)minSize);
        for (int i = 0; i < lzw.Length; i += 255)
        {
            int n = Math.Min(255, lzw.Length - i);
            output.WriteByte((byte)n);
            output.Write(lzw, i, n);
        }
        output.WriteByte(0);
        output.WriteByte(0x3B);
        return output.ToArray();
    }

    private static byte[] PackCodes(int[] codes, int[] sizes)
    {
        var output = new List<byte>();
        int bits = 0, nbits = 0;
        for (int i = 0; i < codes.Length; i++)
        {
            bits |= codes[i] << nbits;
            nbits += sizes[i];
            while (nbits >= 8)
            {
                output.Add((byte)bits);
                bits >>= 8;
                nbits -= 8;
            }
        }
        if (nbits > 0)
        {
            output.Add((byte)bits);
        }
        return output.ToArray();
    }

    [Fact]
    public void GifLzw()
    {
        // Clear, 1, 1 (adds 6 = 1 1), 6 (adds 7 = 1 1; codes are now 4 bits), 8 = the code being made, end.
        byte[] lzw = PackCodes(new[] { 4, 1, 1, 6, 8, 5 }, new[] { 3, 3, 3, 3, 4, 4 });
        Assert.Equal(new byte[] { 1, 1, 1, 1, 1, 1, 1 }, Decoded(Image.FromBytes(Gif(7, 1, lzw)).XObject));
        byte[] shortData = PackCodes(new[] { 4, 2, 2 }, new[] { 3, 3, 3 });
        Assert.Equal(new byte[] { 2, 2, 0, 0, 0, 0, 0, 0 }, Decoded(Image.FromBytes(Gif(4, 2, shortData)).XObject));
        byte[] bad = PackCodes(new[] { 4, 7 }, new[] { 3, 3 });
        Assert.Contains("corrupt", Assert.Throws<ImageFormatException>(() => Image.FromBytes(Gif(4, 1, bad))).Message);
    }

    [Fact]
    public void GifDataMustBeAbleToHoldItsPixels()
    {
        // 4000 x 4000 pixels from 2 bytes: LZW cannot encode that, so the image is refused.
        byte[] tiny = PackCodes(new[] { 4, 5 }, new[] { 3, 3 });
        Assert.Contains("too short", Assert.Throws<ImageFormatException>(() => Image.FromBytes(Gif(4000, 4000, tiny))).Message);
        // Short data is still fine while LZW could have encoded the pixels in it.
        Assert.Equal(new byte[120 * 120], Decoded(Image.FromBytes(Gif(120, 120, tiny)).XObject));
    }

    private static byte[] BmpHeader(int width, int height, int bits, int compression, int extra = 0)
    {
        var data = new byte[54 + extra];
        data[0] = (byte)'B';
        data[1] = (byte)'M';
        BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(10), 54);
        BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(14), 40);
        BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(18), width);
        BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(22), height);
        BinaryPrimitives.WriteInt16LittleEndian(data.AsSpan(26), 1);
        BinaryPrimitives.WriteInt16LittleEndian(data.AsSpan(28), (short)bits);
        BinaryPrimitives.WriteInt32LittleEndian(data.AsSpan(30), compression);
        return data;
    }

    public static IEnumerable<object[]> BadImages => new[]
    {
        new object[] { "GIF89a\u0001"u8.ToArray(), "truncated" },
        new object[] { Gif(4, 1, Array.Empty<byte>(), 2, Array.Empty<byte>(), 0), "no color table" },
        new object[] { Gif(4, 1, new byte[] { 0 }, 12), "code size" },
        new object[] { Gif(0, 1, new byte[] { 0 }), "no pixels" },
        new object[] { Gif(16385, 16384, new byte[] { 0 }), "too large" },
        new object[] { BmpHeader(4, 4, 2, 0), "bit depth" },
        new object[] { BmpHeader(4, 4, 24, 4), "compression" },
        new object[] { BmpHeader(4, 4, 8, 2), "compression" },
        new object[] { BmpHeader(0, 4, 24, 0), "no pixels" },
        new object[] { BmpHeader(60000, 60000, 24, 0), "too large" },
        new object[] { BmpHeader(4, 4, 24, 0, 10), "too short" },
        new object[] { BmpHeader(4, 4, 8, 0), "palette" },
    };

    [Theory]
    [MemberData(nameof(BadImages))]
    public void BadImagesAreRefused(byte[] data, string message) =>
        Assert.Contains(message, Assert.Throws<ImageFormatException>(() => Image.FromBytes(data)).Message);

    [Fact]
    public void TruncatedFilesNeverReadPastTheEnd()
    {
        foreach (string name in PixelsSha256.Keys)
        {
            byte[] data = File.ReadAllBytes(TestData(name));
            for (int cut = 0; cut < data.Length; cut += 7)
            {
                try
                {
                    Image.FromBytes(data[..cut]);
                }
                catch (ImageFormatException)
                {
                    // refused, never an index out of range
                }
            }
        }
    }

    [Fact]
    public void Documents()
    {
        var doc = new Document();
        Page page = doc.AddPage(300, 300);
        string[] names = { "pal.gif", "transparent.gif", "rgb24.bmp", "bgra-v4.bmp", "rle4.bmp" };
        for (int i = 0; i < names.Length; i++)
        {
            page.DrawImage(Load(names[i]), 10 + 50 * i, 10, 40, 40);
        }
        var reader = new PdfReader(doc.ToBytes());
        var xobjects = (PdfDictionary)((PdfDictionary)reader.Resolve(reader.Pages[0].Get("Resources"))).Get("XObject")!;
        Assert.Equal(5, xobjects.Count);
        Assert.NotNull(((PdfStream)reader.Resolve(xobjects.Get("Im4"))).Dictionary.Get("SMask"));
    }
}
