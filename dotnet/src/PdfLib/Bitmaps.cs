namespace PdfLib;

/// <summary>
/// GIF (GIF89a specification) and BMP (Windows bitmap) images, decoded and compressed again:
/// palette images as indexed color, others as RGB. A GIF's first frame is taken, at its own size;
/// its transparent color becomes a color key mask. A BMP's alpha channel, if it has one that is not
/// all opaque, becomes a soft mask. Both are bounded by their declared size, like PNGs, and never
/// read past the end of the data.
/// </summary>
internal static class Bitmaps
{
    private static PdfDictionary Indexed(int width, int height, byte[] palette)
    {
        PdfDictionary d = Image.ImageDict(width, height, PdfArray.Of(new PdfName("Indexed"), new PdfName("DeviceRGB"),
            palette.Length / 3 - 1, new PdfString(palette, hex: true)), 8);
        d.Set("Filter", new PdfName("FlateDecode"));
        return d;
    }

    private static void CheckSize(long width, long height, int bytesPerPixel, string kind)
    {
        if (width <= 0 || height <= 0)
        {
            throw new ImageFormatException($"{kind} image has no pixels");
        }
        if (width * height * bytesPerPixel > Filters.MaxDecodedSize)
        {
            throw new ImageFormatException($"{kind} image is too large to decode ({width}x{height})");
        }
    }

    private static int Le16(byte[] data, int pos) => data[pos] | data[pos + 1] << 8;

    private static long Le32(byte[] data, int pos) => (uint)Le16(data, pos) | (long)(uint)Le16(data, pos + 2) << 16;

    // -- GIF ----------------------------------------------------------------

    /// <summary>The most pixels one byte of LZW data can give: a code has 3 bits or more, and stands for 4096 pixels at most.</summary>
    internal const long GifPixelsPerByte = 4096L * 8 / 3;

    /// <summary>Missing pixels are 0, but not so many that a few bytes could claim the largest image.</summary>
    private static void CheckGifData(long width, long height, int length)
    {
        if (width * height > length * GifPixelsPerByte + 4096)
        {
            throw new ImageFormatException($"GIF image data is too short for a {width}x{height} image");
        }
    }

    /// <summary>The data sub-blocks from <paramref name="pos"/> joined; <paramref name="pos"/> moves past their terminator.</summary>
    private static byte[] SubBlocks(byte[] data, ref int pos)
    {
        var output = new MemoryStream();
        while (pos < data.Length)
        {
            int size = data[pos++];
            if (size == 0)
            {
                return output.ToArray();
            }
            if (pos + size > data.Length)
            {
                throw new ImageFormatException("truncated GIF data");
            }
            output.Write(data, pos, size);
            pos += size;
        }
        throw new ImageFormatException("truncated GIF data");
    }

    /// <summary>
    /// Decodes GIF LZW (codes packed from the least significant bit) to <paramref name="count"/>
    /// indexes; codes past them are ignored and missing ones are 0.
    /// </summary>
    internal static byte[] Lzw(byte[] data, int minSize, int count)
    {
        var output = new byte[count];
        int n = 0;
        int clear = 1 << minSize;
        int end = clear + 1;
        // The table as prefix codes and last bytes, with each entry's first byte and length.
        var prefix = new int[4096];
        var last = new byte[4096];
        var first = new byte[4096];
        var length = new int[4096];
        for (int i = 0; i < clear; i++)
        {
            last[i] = (byte)i;
            first[i] = (byte)i;
            length[i] = 1;
        }
        int next = clear + 2;
        int size = minSize + 1;
        int previous = -1;
        int bits = 0;
        int nbits = 0;
        foreach (byte b in data)
        {
            bits |= b << nbits;
            nbits += 8;
            while (nbits >= size)
            {
                int code = bits & ((1 << size) - 1);
                bits >>= size;
                nbits -= size;
                if (code == clear)
                {
                    next = clear + 2;
                    size = minSize + 1;
                    previous = -1;
                    continue;
                }
                if (code == end)
                {
                    return output;
                }
                if (code < next)
                {
                    if (previous >= 0 && next < 4096)
                    {
                        prefix[next] = previous;
                        last[next] = first[code];
                        first[next] = first[previous];
                        length[next] = length[previous] + 1;
                        next++;
                    }
                }
                else if (code == next && previous >= 0)
                {
                    if (next < 4096)
                    {
                        prefix[next] = previous;
                        last[next] = first[previous];
                        first[next] = first[previous];
                        length[next] = length[previous] + 1;
                        next++;
                    }
                }
                else
                {
                    throw new ImageFormatException("corrupt GIF image data");
                }
                // Write the entry backwards from its last byte, keeping what fits.
                int len = length[code];
                int at = n + len - 1;
                for (int c = code; ; c = prefix[c])
                {
                    if (at < count)
                    {
                        output[at] = last[c];
                    }
                    if (length[c] == 1)
                    {
                        break;
                    }
                    at--;
                }
                n += len;
                if (n >= count)
                {
                    return output;
                }
                previous = code;
                if (next == 1 << size && size < 12)
                {
                    size++;
                }
            }
        }
        return output;
    }

    internal static Image Gif(byte[] data)
    {
        if (data.Length < 13)
        {
            throw new ImageFormatException("truncated GIF header");
        }
        int flags = data[10];
        int pos = 13;
        byte[] palette = Array.Empty<byte>();
        if ((flags & 0x80) != 0)
        {
            int size = 3 << ((flags & 7) + 1);
            if (pos + size > data.Length)
            {
                throw new ImageFormatException("truncated GIF color table");
            }
            palette = data[pos..(pos + size)];
            pos += size;
        }
        int? transparent = null;
        while (pos < data.Length)
        {
            int kind = data[pos++];
            if (kind == 0x3B) // trailer
            {
                break;
            }
            if (kind == 0x21) // extension: label, then sub-blocks
            {
                if (pos >= data.Length)
                {
                    break;
                }
                int label = data[pos++];
                byte[] body = SubBlocks(data, ref pos);
                if (label == 0xF9 && body.Length >= 4) // graphic control
                {
                    transparent = (body[0] & 1) != 0 ? body[3] : null;
                }
                continue;
            }
            if (kind != 0x2C)
            {
                throw new ImageFormatException($"unknown GIF block 0x{kind:x2}");
            }
            if (pos + 9 > data.Length)
            {
                throw new ImageFormatException("truncated GIF image descriptor");
            }
            int width = Le16(data, pos + 4);
            int height = Le16(data, pos + 6);
            int imageFlags = data[pos + 8];
            pos += 9;
            if ((imageFlags & 0x80) != 0)
            {
                int size = 3 << ((imageFlags & 7) + 1);
                if (pos + size > data.Length)
                {
                    throw new ImageFormatException("truncated GIF color table");
                }
                palette = data[pos..(pos + size)];
                pos += size;
            }
            if (palette.Length == 0)
            {
                throw new ImageFormatException("GIF image has no color table");
            }
            CheckSize(width, height, 1, "GIF");
            if (pos >= data.Length)
            {
                throw new ImageFormatException("truncated GIF image data");
            }
            int minSize = data[pos++];
            if (minSize is < 2 or > 8)
            {
                throw new ImageFormatException($"bad GIF LZW code size {minSize}");
            }
            byte[] lzwData = SubBlocks(data, ref pos);
            CheckGifData(width, height, lzwData.Length);
            byte[] indexes = Lzw(lzwData, minSize, width * height);
            if ((imageFlags & 0x40) != 0) // interlaced: rows 0, 8, ...; 4, 12, ...; 2, 6, ...; 1, 3, ...
            {
                var ordered = new byte[indexes.Length];
                int i = 0;
                foreach (var (start, step) in new[] { (0, 8), (4, 8), (2, 4), (1, 2) })
                {
                    for (int y = start; y < height; y += step)
                    {
                        Array.Copy(indexes, i * width, ordered, y * width, width);
                        i++;
                    }
                }
                indexes = ordered;
            }
            PdfDictionary d = Indexed(width, height, palette);
            if (transparent is int t)
            {
                d.Set("Mask", PdfArray.Of(t, t)); // color key masking (8.9.6.4)
            }
            return new Image(width, height, new PdfStream(Image.Deflate(indexes), d), null);
        }
        throw new ImageFormatException("GIF has no image");
    }

    // -- BMP ----------------------------------------------------------------

    internal static Image Bmp(byte[] data)
    {
        if (data.Length < 26)
        {
            throw new ImageFormatException("truncated BMP header");
        }
        long offset = Le32(data, 10);
        long header = Le32(data, 14);
        if (header is not (12 or 40 or 52 or 56 or 108 or 124) || data.Length < 14 + header)
        {
            throw new ImageFormatException($"unsupported BMP header size {header}");
        }
        long width, height, compression, used;
        int bits;
        if (header == 12)
        {
            width = Le16(data, 18);
            height = Le16(data, 20);
            bits = Le16(data, 24);
            compression = 0;
            used = 0;
        }
        else
        {
            width = (int)Le32(data, 18);
            height = (int)Le32(data, 22);
            bits = Le16(data, 28);
            compression = Le32(data, 30);
            used = Le32(data, 46);
        }
        bool topDown = height < 0;
        height = Math.Abs(height);
        if (bits is not (1 or 4 or 8 or 16 or 24 or 32))
        {
            throw new ImageFormatException($"unsupported BMP bit depth {bits}");
        }
        if (compression is not (0 or 1 or 2 or 3 or 6) || (compression == 1 && bits != 8) || (compression == 2 && bits != 4)
            || (compression is 3 or 6 && bits is not (16 or 32)))
        {
            throw new ImageFormatException($"unsupported BMP compression {compression} at {bits} bits");
        }
        CheckSize(width, height, 3, "BMP");
        int w = (int)width, h = (int)height;

        // Channel masks: in the header from version 2 on, else after it for BITFIELDS.
        long[]? masks = null;
        if (bits is 16 or 32)
        {
            if (compression is 3 or 6)
            {
                int at = header >= 52 ? 54 : (int)(14 + header);
                int count = header >= 56 || compression == 6 ? 4 : 3;
                if (data.Length < at + 4 * count)
                {
                    throw new ImageFormatException("truncated BMP channel masks");
                }
                masks = new long[4];
                for (int i = 0; i < count; i++)
                {
                    masks[i] = Le32(data, at + 4 * i);
                }
            }
            else
            {
                masks = bits == 16 ? new long[] { 0x7C00, 0x03E0, 0x001F, 0 } : new long[] { 0xFF0000, 0x00FF00, 0x0000FF, 0 };
            }
        }

        byte[]? palette = null;
        if (bits <= 8)
        {
            int entry = header == 12 ? 3 : 4;
            int at = (int)(14 + header);
            long wanted = Math.Min(Math.Min(used != 0 ? used : 1L << bits, 1L << bits), 256);
            int count = (int)Math.Min(wanted, Math.Max(0, (data.Length - at) / entry));
            if (count == 0)
            {
                throw new ImageFormatException("BMP palette is missing");
            }
            palette = new byte[3 * count];
            for (int i = 0; i < count; i++)
            {
                palette[3 * i] = data[at + i * entry + 2];
                palette[3 * i + 1] = data[at + i * entry + 1];
                palette[3 * i + 2] = data[at + i * entry];
            }
        }

        if (offset > data.Length)
        {
            throw new ImageFormatException("BMP pixel data is missing");
        }
        int start = (int)offset;
        // Each row's bytes (or, for palette images, one index a byte), from the top.
        var rows = new List<byte[]>(h);
        if (compression is 1 or 2)
        {
            byte[] indexes = Rle(data, start, w, h, bits);
            for (int y = 0; y < h; y++)
            {
                rows.Add(indexes[(y * w)..((y + 1) * w)]);
            }
        }
        else
        {
            long stride = (width * bits + 31) / 32 * 4;
            if (data.Length - start < stride * h)
            {
                throw new ImageFormatException("BMP pixel data is too short");
            }
            for (int y = 0; y < h; y++)
            {
                int from = (int)(start + y * stride);
                byte[] row = data[from..(int)(from + stride)];
                rows.Add(bits < 8 ? Unpack(row, w, bits) : row);
            }
        }
        if (!topDown)
        {
            rows.Reverse();
        }

        if (bits <= 8)
        {
            var indexes = new byte[w * h];
            for (int y = 0; y < h; y++)
            {
                Array.Copy(rows[y], 0, indexes, y * w, w);
            }
            return new Image(w, h, new PdfStream(Image.Deflate(indexes), Indexed(w, h, palette!)), null);
        }

        var color = new byte[w * h * 3];
        byte[]? alpha = masks is not null && masks[3] != 0 ? new byte[w * h] : null;
        if (bits == 24)
        {
            for (int y = 0; y < h; y++)
            {
                byte[] row = rows[y];
                for (int x = 0; x < w; x++)
                {
                    int o = (y * w + x) * 3;
                    color[o] = row[3 * x + 2];
                    color[o + 1] = row[3 * x + 1];
                    color[o + 2] = row[3 * x];
                }
            }
        }
        else
        {
            var channels = masks!.Select(Channel).ToArray();
            int size = bits / 8;
            int i = 0;
            for (int y = 0; y < h; y++)
            {
                byte[] row = rows[y];
                for (int x = 0; x < w; x++)
                {
                    long value = size == 2 ? Le16(row, 2 * x) : Le32(row, 4 * x);
                    for (int c = 0; c < 3; c++)
                    {
                        color[3 * i + c] = (byte)Scaled(value, channels[c]);
                    }
                    if (alpha is not null)
                    {
                        alpha[i] = (byte)Scaled(value, channels[3]);
                    }
                    i++;
                }
            }
        }
        PdfDictionary dict = Image.ImageDict(w, h, new PdfName("DeviceRGB"), 8);
        dict.Set("Filter", new PdfName("FlateDecode"));
        PdfStream? smask = null;
        if (alpha is not null && alpha.Any(a => a != 255))
        {
            PdfDictionary soft = Image.ImageDict(w, h, new PdfName("DeviceGray"), 8);
            soft.Set("Filter", new PdfName("FlateDecode"));
            smask = new PdfStream(Image.Deflate(alpha), soft);
        }
        return new Image(w, h, new PdfStream(Image.Deflate(color), dict), smask);
    }

    /// <summary>A channel mask's mask, shift and largest value.</summary>
    private static (long Mask, int Shift, long Top) Channel(long mask) =>
        mask == 0 ? (0, 0, 0) : (mask, System.Numerics.BitOperations.TrailingZeroCount(mask), mask >> System.Numerics.BitOperations.TrailingZeroCount(mask));

    /// <summary>A channel of <paramref name="value"/>, scaled to 0..255 and rounded (0 if the channel is absent).</summary>
    private static int Scaled(long value, (long Mask, int Shift, long Top) channel) =>
        channel.Top == 0 ? 0 : (int)((((value & channel.Mask) >> channel.Shift) * 255 + channel.Top / 2) / channel.Top);

    /// <summary>A row of 1- or 4-bit indexes as one byte each.</summary>
    private static byte[] Unpack(byte[] row, int width, int bits)
    {
        var output = new byte[width];
        int perByte = 8 / bits;
        int ones = (1 << bits) - 1;
        for (int x = 0; x < width; x++)
        {
            output[x] = (byte)((row[x / perByte] >> (8 - bits * (x % perByte + 1))) & ones);
        }
        return output;
    }

    /// <summary>
    /// Decodes RLE8 or RLE4 to one index a byte, rows from the bottom; pixels not set are 0, and
    /// pixels outside the image are dropped.
    /// </summary>
    private static byte[] Rle(byte[] data, int start, int width, int height, int bits)
    {
        var output = new byte[width * height];
        long x = 0, y = 0;
        int pos = start;
        int n = data.Length;
        while (pos + 1 < n && y < height)
        {
            int count = data[pos], value = data[pos + 1];
            pos += 2;
            if (count != 0) // a run: one index (RLE8) or two alternating (RLE4)
            {
                int a = bits == 4 ? value >> 4 : value, b = bits == 4 ? value & 15 : value;
                for (int k = 0; k < count; k++)
                {
                    if (x < width)
                    {
                        output[y * width + x] = (byte)((k & 1) == 0 ? a : b);
                    }
                    x++;
                }
            }
            else if (value == 0) // end of line
            {
                x = 0;
                y++;
            }
            else if (value == 1) // end of bitmap
            {
                break;
            }
            else if (value == 2) // delta
            {
                if (pos + 1 >= n)
                {
                    break;
                }
                x += data[pos];
                y += data[pos + 1];
                pos += 2;
            }
            else // an absolute run of `value` indexes, padded to a 16-bit boundary
            {
                int length = bits == 8 ? value : (value + 1) / 2;
                int available = Math.Max(0, Math.Min(length, n - pos));
                int chunk = pos;
                pos += length + (length & 1);
                for (int k = 0; k < value; k++)
                {
                    int index = bits == 8
                        ? (k < available ? data[chunk + k] : 0)
                        : ((k >> 1) < available ? (data[chunk + (k >> 1)] >> ((k & 1) != 0 ? 0 : 4)) & 15 : 0);
                    if (x < width)
                    {
                        output[y * width + x] = (byte)index;
                    }
                    x++;
                }
            }
        }
        return output;
    }
}
