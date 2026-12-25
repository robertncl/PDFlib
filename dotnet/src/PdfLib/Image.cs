using System.IO.Compression;
using System.Text;

namespace PdfLib;

/// <summary>The bytes are not a JPEG, PNG, GIF or BMP image this library can read.</summary>
public class ImageFormatException : ArgumentException
{
    /// <summary>Makes an exception.</summary>
    public ImageFormatException(string message)
        : base(message)
    {
    }
}

/// <summary>
/// An image to draw on pages: JPEG, PNG, GIF or BMP (ISO 32000-1:2008, 8.9 and 11.6.5.3). JPEG data is
/// embedded unchanged with the DCTDecode filter. PNG data without an alpha channel is embedded
/// unchanged too, as FlateDecode with the PNG predictor. PNGs with an alpha channel or a
/// transparent palette are decoded so that the alpha can go in a separate soft mask; both parts
/// are then compressed again. GIF and BMP images are decoded and compressed again (see
/// <c>Bitmaps</c>).
/// </summary>
public sealed class Image
{
    private const int MaxRows = 1 << 22; // of a PNG to decode: rows of a few bytes are slow

    internal Image(int width, int height, PdfStream xobject, PdfStream? smask)
    {
        Width = width;
        Height = height;
        XObject = xobject;
        SMask = smask;
    }

    /// <summary>Width in pixels.</summary>
    public int Width { get; }

    /// <summary>Height in pixels.</summary>
    public int Height { get; }

    /// <summary>The image XObject (without its SMask entry, which is added when the document is written).</summary>
    public PdfStream XObject { get; }

    /// <summary>The soft mask holding the alpha channel, or null.</summary>
    public PdfStream? SMask { get; }

    /// <summary>Loads the image file at <paramref name="path"/>.</summary>
    public static Image Open(string path) => FromBytes(File.ReadAllBytes(path));

    /// <summary>Loads a JPEG, PNG, GIF or BMP image from its bytes.</summary>
    public static Image FromBytes(byte[] data)
    {
        if (data.Length >= 2 && data[0] == 0xFF && data[1] == 0xD8)
        {
            return Jpeg(data);
        }
        if (data.AsSpan().StartsWith(new byte[] { 0x89, (byte)'P', (byte)'N', (byte)'G', 13, 10, 26, 10 }))
        {
            return Png(data);
        }
        if (data.AsSpan().StartsWith("GIF87a"u8) || data.AsSpan().StartsWith("GIF89a"u8))
        {
            return Bitmaps.Gif(data);
        }
        if (data.AsSpan().StartsWith("BM"u8))
        {
            return Bitmaps.Bmp(data);
        }
        throw new ImageFormatException("not a JPEG, PNG, GIF or BMP image");
    }

    /// <inheritdoc/>
    public override string ToString() => $"Image({Width}x{Height})";

    internal static PdfDictionary ImageDict(int width, int height, PdfObject colorSpace, int bits) => new PdfDictionary()
        .Set("Type", new PdfName("XObject"))
        .Set("Subtype", new PdfName("Image"))
        .Set("Width", width)
        .Set("Height", height)
        .Set("ColorSpace", colorSpace)
        .Set("BitsPerComponent", bits);

    private static int U16(byte[] data, int pos) => (data[pos] << 8) | data[pos + 1];

    private static long U32(byte[] data, int pos) => ((long)U16(data, pos) << 16) | (uint)U16(data, pos + 2);

    // -- JPEG ------------------------------------------------------------------

    // Start-of-frame markers (ITU T.81, Table B.1), excluding DHT, JPG and DAC.
    private static bool IsSof(int marker) => marker is >= 0xC0 and <= 0xCF and not (0xC4 or 0xC8 or 0xCC);

    private static Image Jpeg(byte[] data)
    {
        int pos = 2;
        bool adobe = false;
        int n = data.Length;
        while (pos + 4 <= n)
        {
            if (data[pos] != 0xFF)
            {
                throw new ImageFormatException($"bad JPEG marker at byte {pos}");
            }
            int marker = data[pos + 1];
            if (marker == 0xFF) // fill byte
            {
                pos++;
                continue;
            }
            if (marker is 0x01 or (>= 0xD0 and <= 0xD7)) // markers without a length
            {
                pos += 2;
                continue;
            }
            int length = U16(data, pos + 2);
            if (length < 2 || pos + 2 + length > n)
            {
                throw new ImageFormatException("truncated JPEG segment");
            }
            int seg = pos + 4;
            int segLength = length - 2;
            if (marker == 0xEE && segLength >= 5 && Encoding.ASCII.GetString(data, seg, 5) == "Adobe")
            {
                adobe = true;
            }
            if (IsSof(marker))
            {
                if (segLength < 6)
                {
                    throw new ImageFormatException("truncated JPEG frame header");
                }
                int precision = data[seg];
                int height = U16(data, seg + 1);
                int width = U16(data, seg + 3);
                int components = data[seg + 5];
                if (precision != 8)
                {
                    throw new PdfUnsupportedException($"{precision}-bit JPEG is not supported");
                }
                if (width == 0 || height == 0)
                {
                    throw new PdfUnsupportedException("JPEG without its size in the frame header is not supported");
                }
                string space = components switch
                {
                    1 => "DeviceGray",
                    3 => "DeviceRGB",
                    4 => "DeviceCMYK",
                    _ => throw new ImageFormatException($"JPEG with {components} components"),
                };
                PdfDictionary d = ImageDict(width, height, new PdfName(space), 8);
                d.Set("Filter", new PdfName("DCTDecode"));
                if (components == 4 && adobe) // Adobe applications write CMYK JPEGs inverted.
                {
                    d.Set("Decode", PdfArray.Of(1, 0, 1, 0, 1, 0, 1, 0));
                }
                return new Image(width, height, new PdfStream(data, d), null);
            }
            if (marker == 0xDA) // start of scan before any frame header
            {
                break;
            }
            pos += 2 + length;
        }
        throw new ImageFormatException("JPEG has no frame header");
    }

    // -- PNG -------------------------------------------------------------------

    private static int Channels(int colorType) => colorType switch
    {
        0 or 3 => 1,
        2 => 3,
        4 => 2,
        6 => 4,
        _ => -1,
    };

    private static bool ValidDepth(int colorType, int depth) => colorType switch
    {
        0 => depth is 1 or 2 or 4 or 8 or 16,
        3 => depth is 1 or 2 or 4 or 8,
        _ => depth is 8 or 16,
    };

    private static Image Png(byte[] data)
    {
        int pos = 8;
        byte[]? header = null;
        byte[] palette = Array.Empty<byte>();
        byte[]? transparency = null;
        using var idat = new MemoryStream();
        while (pos + 8 <= data.Length)
        {
            long length = U32(data, pos);
            string kind = Encoding.Latin1.GetString(data, pos + 4, 4);
            if (pos + 8 + length > data.Length)
            {
                throw new ImageFormatException("truncated PNG chunk");
            }
            byte[] body = data[(pos + 8)..(pos + 8 + (int)length)];
            switch (kind)
            {
                case "IHDR":
                    if (length != 13)
                    {
                        throw new ImageFormatException("bad PNG header");
                    }
                    header = body;
                    break;
                case "PLTE":
                    palette = body;
                    break;
                case "tRNS":
                    transparency = body;
                    break;
                case "IDAT":
                    idat.Write(body);
                    break;
            }
            if (kind == "IEND")
            {
                break;
            }
            pos += 12 + (int)length;
        }
        if (header is null || idat.Length == 0)
        {
            throw new ImageFormatException("PNG lacks a header or image data");
        }

        long width = U32(header, 0);
        long height = U32(header, 4);
        int depth = header[8];
        int colorType = header[9];
        int channels = Channels(colorType);
        if (channels < 0 || header[10] != 0 || header[11] != 0 || width == 0 || height == 0
            || width > int.MaxValue || height > int.MaxValue)
        {
            throw new ImageFormatException("unsupported PNG header values");
        }
        if (!ValidDepth(colorType, depth))
        {
            throw new ImageFormatException($"bit depth {depth} is not valid for PNG color type {colorType}");
        }
        int interlace = header[12];
        if (interlace > 1)
        {
            throw new ImageFormatException($"unknown PNG interlace method {interlace}");
        }
        int w = (int)width;
        int h = (int)height;

        PdfObject colorSpace;
        if (colorType == 3)
        {
            if (palette.Length == 0 || palette.Length % 3 != 0)
            {
                throw new ImageFormatException("PNG palette is missing or malformed");
            }
            colorSpace = PdfArray.Of(new PdfName("Indexed"), new PdfName("DeviceRGB"), palette.Length / 3 - 1,
                new PdfString(palette, hex: true));
        }
        else
        {
            colorSpace = new PdfName(colorType is 0 or 4 ? "DeviceGray" : "DeviceRGB");
        }

        bool hasAlpha = colorType is 4 or 6 || (colorType == 3 && transparency is not null);
        PdfArray? colorKey = null;
        if (transparency is not null && !hasAlpha) // color key masking (8.9.6.4)
        {
            int samples = transparency.Length / 2;
            if (samples != (colorType == 0 ? 1 : 3))
            {
                throw new ImageFormatException("malformed PNG transparency chunk");
            }
            colorKey = new PdfArray();
            for (int i = 0; i < samples; i++)
            {
                int v = U16(transparency, i * 2);
                colorKey.Add(v).Add(v);
            }
        }
        if (!hasAlpha && interlace == 0)
        {
            // Embed the PNG's own compressed data; the PNG predictor undoes its row filters.
            PdfDictionary d = ImageDict(w, h, colorSpace, depth);
            d.Set("Filter", new PdfName("FlateDecode"));
            d.Set("DecodeParms", Predictor(channels, depth, w));
            if (colorKey is not null)
            {
                d.Set("Mask", colorKey);
            }
            return new Image(w, h, new PdfStream(idat.ToArray(), d), null);
        }

        // The alpha has to be split out, or the passes put together, so the data is inflated
        // here. Bound the work by what the declared size needs (one filter byte per row) so a
        // small, highly compressed file cannot claim gigabytes.
        long rowLength = ((long)channels * depth * w + 7) / 8;
        List<int[]> passes = interlace == 1 ? Adam7(w, h) : new List<int[]> { new[] { 0, 0, 1, 1, w, h } };
        long expected = 0;
        foreach (int[] p in passes)
        {
            expected += (((long)channels * depth * p[4] + 7) / 8 + 1) * p[5];
        }
        long alphaSize = colorType == 3 && hasAlpha ? (long)w * h : 0; // a byte a pixel
        if (Math.Max(Math.Max(expected, rowLength * h), alphaSize) > Filters.MaxDecodedSize || h > MaxRows)
        {
            throw new ImageFormatException($"PNG image is too large to decode ({w}x{h})");
        }
        byte[] pixels;
        try
        {
            // Data past what the size needs is ignored, as libpng does, and never inflated.
            byte[] raw = Filters.Inflate(idat.ToArray(), expected);
            pixels = Unfilter(raw, passes, (int)rowLength, h, channels, depth);
        }
        catch (PdfSyntaxException e)
        {
            throw new ImageFormatException($"corrupt PNG image data: {e.Message}");
        }
        if (!hasAlpha)
        {
            PdfDictionary d = ImageDict(w, h, colorSpace, depth);
            d.Set("Filter", new PdfName("FlateDecode"));
            if (colorKey is not null)
            {
                d.Set("Mask", colorKey);
            }
            return new Image(w, h, new PdfStream(Deflate(pixels), d), null);
        }

        using var color = new MemoryStream();
        using var alpha = new MemoryStream();
        int colorBits;
        int alphaBits;
        if (colorType == 3)
        {
            int row = (int)rowLength;
            for (int y = 0; y < h; y++)
            {
                for (int x = 0; x < w; x++)
                {
                    int bit = x * depth;
                    int index = (pixels[y * row + bit / 8] >> (8 - depth - bit % 8)) & ((1 << depth) - 1);
                    alpha.WriteByte(index < transparency!.Length ? transparency[index] : (byte)255);
                }
            }
            color.Write(pixels, 0, row * h);
            colorBits = depth;
            alphaBits = 8;
        }
        else
        {
            int sample = depth / 8; // bytes per sample: 1 or 2
            int colorBytes = (channels - 1) * sample;
            int pixel = channels * sample;
            for (long start = 0; start < (long)w * h * pixel; start += pixel)
            {
                color.Write(pixels, (int)start, colorBytes);
                alpha.Write(pixels, (int)start + colorBytes, sample);
            }
            colorBits = depth;
            alphaBits = depth;
        }
        PdfDictionary imageDict = ImageDict(w, h, colorSpace, colorBits);
        imageDict.Set("Filter", new PdfName("FlateDecode"));
        PdfDictionary maskDict = ImageDict(w, h, new PdfName("DeviceGray"), alphaBits);
        maskDict.Set("Filter", new PdfName("FlateDecode"));
        return new Image(w, h, new PdfStream(Deflate(color.ToArray()), imageDict), new PdfStream(Deflate(alpha.ToArray()), maskDict));
    }

    private static PdfDictionary Predictor(int channels, int depth, int columns) =>
        new PdfDictionary().Set("Predictor", 15).Set("Colors", channels).Set("BitsPerComponent", depth)
            .Set("Columns", columns);

    // The seven passes of Adam7: the first column and row of each, and the steps between them.
    private static readonly int[][] Adam7Passes =
    {
        new[] { 0, 0, 8, 8 }, new[] { 4, 0, 8, 8 }, new[] { 0, 4, 4, 8 }, new[] { 2, 0, 4, 4 },
        new[] { 0, 2, 2, 4 }, new[] { 1, 0, 2, 2 }, new[] { 0, 1, 1, 2 },
    };

    /// <summary>The passes that hold pixels, as {x0, y0, dx, dy, pass width, pass height}.</summary>
    private static List<int[]> Adam7(int width, int height)
    {
        var passes = new List<int[]>();
        foreach (int[] p in Adam7Passes)
        {
            int pw = width > p[0] ? (width - p[0] + p[2] - 1) / p[2] : 0;
            int ph = height > p[1] ? (height - p[1] + p[3] - 1) / p[3] : 0;
            if (pw > 0 && ph > 0)
            {
                passes.Add(new[] { p[0], p[1], p[2], p[3], pw, ph });
            }
        }
        return passes;
    }

    /// <summary>Undoes the row filters of each pass and puts its pixels in place: the image's rows, packed.</summary>
    private static byte[] Unfilter(byte[] raw, List<int[]> passes, int rowLength, int height, int channels, int depth)
    {
        if (passes.Count == 1 && passes[0][2] == 1) // not interlaced: one pass of the whole image
        {
            byte[] pixels = Filters.ApplyPredictor(raw, Predictor(channels, depth, passes[0][4]));
            if (pixels.Length < (long)rowLength * height)
            {
                throw new ImageFormatException("PNG image data is too short");
            }
            return pixels.Length == rowLength * height ? pixels : pixels[..(rowLength * height)];
        }
        var output = new byte[rowLength * height];
        int pos = 0;
        int bpp = channels * depth / 8; // bytes per pixel, for 8 and 16 bits
        foreach (int[] p in passes)
        {
            int x0 = p[0], y0 = p[1], dx = p[2], dy = p[3], pw = p[4], ph = p[5];
            int passRow = (channels * depth * pw + 7) / 8;
            int size = (passRow + 1) * ph;
            byte[] slice = raw[Math.Min(pos, raw.Length)..Math.Min(pos + size, raw.Length)];
            byte[] rows = Filters.ApplyPredictor(slice, Predictor(channels, depth, pw));
            pos += size;
            if (rows.Length < passRow * ph)
            {
                throw new ImageFormatException("PNG image data is too short");
            }
            for (int j = 0; j < ph; j++)
            {
                int source = j * passRow;
                int line = (y0 + j * dy) * rowLength;
                if (depth >= 8)
                {
                    for (int i = 0; i < pw; i++)
                    {
                        Array.Copy(rows, source + i * bpp, output, line + (x0 + i * dx) * bpp, bpp);
                    }
                }
                else // one sample a pixel (gray or palette), several pixels a byte
                {
                    int ones = (1 << depth) - 1;
                    for (int i = 0; i < pw; i++)
                    {
                        int bit = i * depth;
                        int value = (rows[source + (bit >> 3)] >> (8 - depth - (bit & 7))) & ones;
                        int at = (x0 + i * dx) * depth;
                        output[line + (at >> 3)] |= (byte)(value << (8 - depth - (at & 7)));
                    }
                }
            }
        }
        return output;
    }

    internal static byte[] Deflate(byte[] data)
    {
        using var output = new MemoryStream();
        using (var zlib = new ZLibStream(output, CompressionLevel.Optimal, leaveOpen: true))
        {
            zlib.Write(data);
        }
        return output.ToArray();
    }
}
