using System.Buffers.Binary;
using System.IO.Compression;
using System.Text;

namespace PdfLib;

/// <summary>
/// An image on a page (ISO 32000-1:2008, 8.9), from <see cref="PdfReader.GetImages"/>, as a file.
/// DCTDecode images are the JPEG data they hold (<c>jpg</c>), and JPXDecode images JPEG 2000
/// (<c>jp2</c>), unchanged; <see cref="PdfReader.GetImages"/> can decode both, which come back
/// as PNG like the others if their size and components are those the PDF gives. Other images are
/// decoded (CCITT fax and JBIG2 included) and written as PNG (<c>png</c>): gray, RGB, indexed and CMYK (converted to RGB) color spaces, 1 to 16 bits a
/// component, with their Decode arrays applied (an image whose Decode array does more than invert
/// is written with 8 bits a component). Stencil masks are black where they paint. Anything else
/// (Lab, Separation, DeviceN, damaged JBIG2) is its data with the filters before the image codec undone
/// (<c>raw</c>).
/// </summary>
/// <remarks>
/// A color table (an Indexed color space's lookup stream) shared by many images is decoded once
/// per call.
/// Not read: inline images, soft masks (SMask) and color key masking. Colors are not
/// color-managed: an ICC profile is read only for its number of components.
/// </remarks>
/// <param name="Name">The image's resource name; for an image in a form, the form's name first: <c>Fm1/Im1</c>.</param>
/// <param name="Width">The image's width, in samples.</param>
/// <param name="Height">The image's height, in samples.</param>
/// <param name="BitsPerComponent">The bits a color component in the PDF image (1 for a stencil mask).</param>
/// <param name="ColorSpace">The color space's family (<c>DeviceRGB</c>, <c>Indexed</c>, ...), or <c>ImageMask</c>.</param>
/// <param name="Filter">The image's last filter, such as <c>DCTDecode</c>, or null.</param>
/// <param name="Format"><c>png</c>, <c>jpg</c>, <c>jp2</c> or <c>raw</c>: what <paramref name="Data"/> is.</param>
/// <param name="Data">The image file, or the raw data.</param>
public sealed record PageImage(string Name, int Width, int Height, int BitsPerComponent, string ColorSpace,
    string? Filter, string Format, byte[] Data)
{
    private static readonly Dictionary<string, string> Codecs = new()
    {
        ["DCTDecode"] = "jpg", ["JPXDecode"] = "jp2", ["JBIG2Decode"] = "raw",
    };

    private const int MaxDepth = 16;
    // The most bytes that the images of one page may decode to, all together.
    private const long MaxPageBytes = 4L * Filters.MaxDecodedSize;
    private const long MaxNameBytes = 64 * 1024 * 1024; // of all the names: many images can be in a form with a long one
    // The most columns and rows of an image to write as PNG: rows of a few bytes are slow.
    private const int MaxColumns = 1 << 24;
    private const int MaxRows = 1 << 22;
    private const int Gray = 0;
    private const int Rgb = 1;
    private const int Cmyk = 2;
    private const int Indexed = 3;

    internal static List<PageImage> Read(PdfReader reader, PdfObject? resources, bool decode)
    {
        var output = new List<PageImage>();
        Walk(reader, resources, "", 0, new HashSet<int>(), 0, output, new Lookups(), decode);
        return output;
    }

    /// <summary>Decoded color tables, by their stream, since many images can share one; and how much the images have come to.</summary>
    internal sealed class Lookups
    {
        private readonly Dictionary<PdfStream, byte[]> _tables = new(ReferenceEqualityComparer.Instance);

        /// <summary>The XObject dictionaries looked at: forms can share one, with each other or the page.</summary>
        public HashSet<PdfDictionary> Listed { get; } = new(ReferenceEqualityComparer.Instance);

        public long Decoded { get; set; }

        public long NameBytes { get; set; }

        /// <summary>
        /// The data of a stream; <paramref name="bits"/> is what a sample has if the last filter decodes a sample at a time.
        /// </summary>
        public byte[] Decode(PdfReader reader, PdfStream stream, int bits)
        {
            byte[] data = reader.DecodeStream(stream);
            Decoded += data.Length * 8L / bits;
            return data;
        }

        public void Check()
        {
            if (Decoded > MaxPageBytes)
            {
                throw new PdfSyntaxException($"the images of a page decode to more than {MaxPageBytes} bytes");
            }
        }

        /// <summary>Counts samples that are written out anew; false if they are too many.</summary>
        public bool Room(long size)
        {
            if (size > Filters.MaxDecodedSize)
            {
                return false;
            }
            Decoded += size;
            return true;
        }

        public byte[] Table(PdfReader reader, PdfStream stream)
        {
            if (!_tables.TryGetValue(stream, out byte[]? table))
            {
                _tables[stream] = table = Decode(reader, stream, 8);
            }
            return table;
        }
    }

    private static void Walk(PdfReader reader, PdfObject? resources, string prefix, long prefixBytes, HashSet<int> seen,
        int depth, List<PageImage> output, Lookups lookups, bool decode)
    {
        if (reader.Resolve(resources) is not PdfDictionary dict || depth > MaxDepth)
        {
            return;
        }
        if (reader.Resolve(dict.Get("XObject")) is not PdfDictionary xobjects || !lookups.Listed.Add(xobjects))
        {
            return;
        }
        foreach (var (name, value) in xobjects)
        {
            if (value is PdfReference reference && !seen.Add(reference.Number))
            {
                continue; // a form that contains itself, or an image used twice
            }
            if (reader.Resolve(value) is not PdfStream stream)
            {
                continue;
            }
            PdfObject? subtype = stream.Dictionary.Get("Subtype");
            bool image = new PdfName("Image").Equals(subtype);
            if (!image && !new PdfName("Form").Equals(subtype))
            {
                continue;
            }
            long size = prefixBytes + PdfName.Encode(name).Length;
            lookups.NameBytes += size;
            if (lookups.NameBytes > MaxNameBytes)
            {
                return;
            }
            if (image)
            {
                output.Add(Image(reader, prefix + PdfName.Text(name), stream, lookups, decode));
                lookups.Check();
            }
            else
            {
                Walk(reader, stream.Dictionary.Get("Resources"), prefix + PdfName.Text(name) + "/", size, seen, depth + 1, output, lookups,
                    decode);
            }
        }
    }

    private static int IntOf(PdfReader reader, PdfDictionary d, string key, int defaultValue) =>
        reader.Resolve(d.Get(key)) is PdfInteger i
            ? (i.Value is > int.MaxValue or < int.MinValue ? -1 : (int)i.Value)
            : defaultValue;

    /// <summary>The full names of the filters; none if there are too many to decode.</summary>
    internal static List<string> Names(PdfReader reader, PdfDictionary d)
    {
        PdfObject? entry = reader.Resolve(d.Get("Filter"));
        if (entry is PdfArray { Count: > Filters.MaxFilters })
        {
            return new List<string>();
        }
        return (entry is PdfArray a ? a.Cast<PdfObject?>().ToList() : new List<PdfObject?> { entry })
            .OfType<PdfName>().Select(n => Filters.CanonicalName(n.Value)).ToList();
    }

    /// <summary>The data with all filters but the last undone.</summary>
    private static byte[] BeforeCodec(PdfReader reader, PdfStream stream, List<string> names)
    {
        var before = new PdfArray(names.Take(names.Count - 1).Select(n => (object?)new PdfName(n)));
        PdfArray? parms = reader.Resolve(stream.Dictionary.Get("DecodeParms")) is PdfArray p
            ? new PdfArray(p.Take(Math.Min(p.Count, names.Count - 1)).Select(o => (object?)o))
            : null;
        return Filters.Decode(stream.Data, before, parms);
    }

    /// <summary>The color space of a JPEG 2000 image whose own the PDF does not give, by components.</summary>
    internal static readonly IReadOnlyDictionary<int, string> Spaces = new Dictionary<int, string>
    {
        [1] = "DeviceGray", [3] = "DeviceRGB", [4] = "DeviceCMYK",
    };

    /// <summary>
    /// What a JPEG 2000 image is, decoded; null if the stream is no such image, or a damaged one, or one of
    /// indexes that decoding would scale.
    /// </summary>
    internal static Jpx.Info? JpxSize(PdfReader reader, PdfStream stream)
    {
        List<string> names = Names(reader, stream.Dictionary);
        if (names.LastOrDefault() != "JPXDecode")
        {
            return null;
        }
        try
        {
            Jpx.Info size = Jpx.Size(BeforeCodec(reader, stream, names));
            return size.Exact || Family(reader, stream.Dictionary.Get("ColorSpace")) is not ("Indexed" or "I") ? size : null;
        }
        catch (PdfException)
        {
            return null;
        }
    }

    /// <summary>
    /// Whether an image's samples, decoded, are so many: false for an image whose own data (JPEG, JPEG 2000, JBIG2,
    /// fax) has another size, number of components or of bits than the PDF says.
    /// </summary>
    internal static bool Sized(PdfReader reader, PdfStream stream, long width, long height, int components,
        int bits)
    {
        List<string> names = Names(reader, stream.Dictionary);
        try
        {
            switch (names.LastOrDefault())
            {
                case "DCTDecode":
                    var size = Jpeg.Size(BeforeCodec(reader, stream, names));
                    return bits == 8 && size.Width == width && size.Height == height && size.Components == components;
                case "JBIG2Decode":
                    return bits == 1 && components == 1
                        && Jbig2.Size(BeforeCodec(reader, stream, names)) == (width, height);
                case "JPXDecode":
                    return JpxSize(reader, stream) is { } jpx
                        && (jpx.Width, jpx.Height, jpx.Components, jpx.Bits) == (width, height, components, bits);
                case "CCITTFaxDecode":
                    PdfObject? parms = reader.Resolve(stream.Dictionary.Get("DecodeParms"));
                    if (parms is PdfArray a)
                    {
                        parms = a.Count >= names.Count ? reader.Resolve(a[names.Count - 1]) : null;
                    }
                    long columns = 1728;
                    if (parms is PdfDictionary d)
                    {
                        if (d.Keys.Any(k => d.Get(k) is PdfReference))
                        {
                            return false; // these are not read when decoding
                        }
                        columns = d.Get("Columns") is PdfInteger i ? i.Value : columns;
                    }
                    return bits == 1 && components == 1 && columns == width;
                default:
                    return true;
            }
        }
        catch (PdfException)
        {
            return false;
        }
    }

    /// <summary>A JPEG, JPEG 2000 or JBIG2 image as PNG, or null to leave it as it is.</summary>
    private static byte[]? Decoded(PdfReader reader, PdfDictionary d, PdfStream stream, int width, int height,
        int bits, bool mask, Lookups lookups)
    {
        try
        {
            if (JpxSize(reader, stream) is { } jpx)
            {
                bits = jpx.Bits;
                if (reader.Resolve(d.Get("ColorSpace")) is PdfNull && Spaces.TryGetValue(jpx.Components, out string? own))
                {
                    d = Redactor.Without(d, Array.Empty<string>()).Set("ColorSpace", new PdfName(own));
                }
            }
            return Sized(reader, stream, width, height, Components(reader, d.Get("ColorSpace"))?.N ?? 1, bits)
                ? Png(reader, d, width, height, bits, mask, lookups.Decode(reader, stream, bits), lookups) : null;
        }
        catch (PdfException)
        {
            return null;
        }
    }

    private static PageImage Image(PdfReader reader, string name, PdfStream stream, Lookups lookups,
        bool decode)
    {
        PdfDictionary d = stream.Dictionary;
        int width = IntOf(reader, d, "Width", 0);
        int height = IntOf(reader, d, "Height", 0);
        bool mask = reader.Resolve(d.Get("ImageMask")) is PdfBoolean { Value: true };
        int bits = mask ? 1 : IntOf(reader, d, "BitsPerComponent", 8);
        List<string> names = Names(reader, d);
        string? last = names.Count > 0 ? names[^1] : null;
        string space = mask ? "ImageMask" : Family(reader, d.Get("ColorSpace"));
        try
        {
            if (last is not null && Codecs.TryGetValue(last, out string? format))
            {
                bool jbig2 = last == "JBIG2Decode";
                if ((jbig2 || decode && !mask)
                    && Decoded(reader, d, stream, width, height, jbig2 ? 1 : 8, mask, lookups) is byte[] file)
                {
                    return new PageImage(name, width, height, bits, space, last, "png", file);
                }
                return new PageImage(name, width, height, bits, space, last, format, BeforeCodec(reader, stream, names));
            }
            byte[] samples = lookups.Decode(reader, stream, 8);
            byte[]? png = Png(reader, d, width, height, bits, mask, samples, lookups);
            return png is not null
                ? new PageImage(name, width, height, bits, space, last, "png", png)
                : new PageImage(name, width, height, bits, space, last, "raw", samples);
        }
        catch (PdfException)
        {
            return new PageImage(name, width, height, bits, space, last, "raw", stream.Data);
        }
    }

    private static string Family(PdfReader reader, PdfObject? value)
    {
        value = reader.Resolve(value);
        if (value is PdfArray a && a.Count > 0)
        {
            value = reader.Resolve(a[0]);
        }
        return value is PdfName n ? n.Value : "";
    }

    /// <summary>A color space as (kind, components), or null if not one this converts.</summary>
    private static (int Kind, int N)? Components(PdfReader reader, PdfObject? value)
    {
        value = reader.Resolve(value);
        switch (Family(reader, value))
        {
            case "DeviceGray" or "CalGray" or "G":
                return (Gray, 1);
            case "DeviceRGB" or "CalRGB" or "RGB":
                return (Rgb, 3);
            case "DeviceCMYK" or "CMYK":
                return (Cmyk, 4);
            case "ICCBased":
                if (value is PdfArray a && a.Count > 1 && reader.Resolve(a[1]) is PdfStream p)
                {
                    return IntOf(reader, p.Dictionary, "N", 0) switch
                    {
                        1 => (Gray, 1),
                        3 => (Rgb, 3),
                        4 => (Cmyk, 4),
                        _ => null,
                    };
                }
                return null;
            default:
                return null;
        }
    }

    private static byte[]? Png(PdfReader reader, PdfDictionary d, int width, int height, int bits, bool mask,
        byte[] samples, Lookups lookups)
    {
        if (width <= 0 || height <= 0 || bits is not (1 or 2 or 4 or 8 or 16))
        {
            return null;
        }
        PdfObject? space = reader.Resolve(d.Get("ColorSpace"));
        byte[]? palette = null;
        int kind;
        int n;
        string family = Family(reader, space);
        if (mask)
        {
            kind = Gray;
            n = 1;
        }
        else if (family is "Indexed" or "I" && space is PdfArray a && a.Count == 4)
        {
            var baseSpace = Components(reader, a[1]);
            PdfObject? hival = reader.Resolve(a[2]);
            PdfObject? lookup = reader.Resolve(a[3]);
            if (baseSpace is null || hival is not PdfInteger h || bits > 8)
            {
                return null;
            }
            byte[] table;
            if (lookup is PdfStream st)
            {
                table = lookups.Table(reader, st);
            }
            else
            {
                table = lookup is PdfString s ? s.Value.ToArray() : Array.Empty<byte>();
            }
            int count = (int)Math.Min(Math.Max(h.Value, 0), (1 << bits) - 1) + 1;
            Array.Resize(ref table, count * baseSpace.Value.N);
            palette = ToRgb(baseSpace.Value.Kind, table, count, 1, 8);
            Array.Resize(ref palette, 3 << bits); // entries past hival: black
            kind = Indexed;
            n = 1;
        }
        else
        {
            var found = Components(reader, space);
            if (found is null)
            {
                return null;
            }
            (kind, n) = found.Value;
        }
        long rowLong = ((long)width * n * bits + 7) / 8;
        if (rowLong * height > Filters.MaxDecodedSize || width > MaxColumns || height > MaxRows)
        {
            return null;
        }
        int row = (int)rowLong;
        lookups.Decoded += 64L * height + Math.Max(0, row * height - samples.Length);
        Array.Resize(ref samples, row * height); // short data: zeros

        int maximum = (1 << bits) - 1;
        if (reader.Resolve(d.Get("Decode")) is PdfArray decode && decode.Count >= 2 * n)
        {
            var values = new double[2 * n];
            bool numbers = true;
            for (int i = 0; i < 2 * n; i++)
            {
                switch (reader.Resolve(decode[i]))
                {
                    case PdfInteger iv:
                        values[i] = iv.Value;
                        break;
                    case PdfReal rv:
                        values[i] = rv.Value;
                        break;
                    default:
                        numbers = false;
                        break;
                }
            }
            bool identity = true;
            bool inverted = true;
            for (int c = 0; c < n; c++)
            {
                identity &= values[2 * c] == 0.0 && values[2 * c + 1] == (kind == Indexed ? maximum : 1.0);
                inverted &= values[2 * c] == 1.0 && values[2 * c + 1] == 0.0;
            }
            if (numbers && !identity)
            {
                if (kind == Indexed) // Decode maps to an index (8.9.5.2)
                {
                    var tables = new int[1][];
                    tables[0] = new int[maximum + 1];
                    for (int v = 0; v <= maximum; v++)
                    {
                        double x = values[0] + v * (values[1] - values[0]) / maximum + 0.5;
                        tables[0][v] = (int)Math.Min(maximum, Math.Max(0, Math.Floor(x)));
                    }
                    samples = Map(samples, width, height, 1, bits, bits, tables);
                }
                else if (inverted) // exact at the same depth
                {
                    var tables = new int[n][];
                    for (int c = 0; c < n; c++)
                    {
                        tables[c] = Enumerable.Range(0, maximum + 1).Select(v => maximum - v).ToArray();
                    }
                    samples = Map(samples, width, height, n, bits, bits, tables);
                }
                else // anything else: written with 8 bits a component (16 stays 16)
                {
                    int outBits = bits == 16 ? 16 : 8;
                    if (bits < 8 && !lookups.Room((long)width * n * height))
                    {
                        return null;
                    }
                    int top = (1 << outBits) - 1;
                    var tables = new int[n][];
                    for (int c = 0; c < n; c++)
                    {
                        double low = values[2 * c];
                        double high = values[2 * c + 1];
                        tables[c] = new int[maximum + 1];
                        for (int v = 0; v <= maximum; v++)
                        {
                            double x = (low + v * (high - low) / maximum) * top + 0.5;
                            tables[c][v] = (int)Math.Min(top, Math.Max(0, Math.Floor(x)));
                        }
                    }
                    samples = Map(samples, width, height, n, bits, outBits, tables);
                    bits = outBits;
                    row = (width * n * bits + 7) / 8;
                }
            }
        }
        // A stencil mask paints where its sample is 0 (with the default Decode [0 1]): as gray,
        // painted is black, 0, so its samples are already the gray values.

        if (kind == Gray)
        {
            return WritePng(width, height, bits, 0, null, samples, row);
        }
        if (kind == Indexed)
        {
            return WritePng(width, height, bits, 3, palette, samples, row);
        }
        if (kind == Rgb && bits >= 8)
        {
            return WritePng(width, height, bits, 2, null, samples, row);
        }
        // RGB of 1, 2 or 4 bits, and CMYK: 8-bit RGB.
        return lookups.Room(width * 3L * height)
            ? WritePng(width, height, 8, 2, null, ToRgb(kind, samples, width, height, bits), width * 3)
            : null;
    }

    /// <summary>Fills <paramref name="output"/> with the samples of a row.</summary>
    private static void Unpack(byte[] data, int offset, int[] output, int bits)
    {
        if (bits == 8)
        {
            for (int i = 0; i < output.Length; i++)
            {
                output[i] = data[offset + i];
            }
        }
        else if (bits == 16)
        {
            for (int i = 0; i < output.Length; i++)
            {
                output[i] = data[offset + 2 * i] << 8 | data[offset + 2 * i + 1];
            }
        }
        else
        {
            for (int i = 0, bit = 0; i < output.Length; i++, bit += bits)
            {
                output[i] = data[offset + (bit >> 3)] >> 8 - bits - (bit & 7) & (1 << bits) - 1;
            }
        }
    }

    /// <summary>Each sample through its component's table, from <paramref name="bits"/> to <paramref name="outBits"/> a sample.</summary>
    private static byte[] Map(byte[] samples, int width, int height, int n, int bits, int outBits, int[][] tables)
    {
        int row = (width * n * bits + 7) / 8;
        int outRow = (width * n * outBits + 7) / 8;
        var output = new byte[outRow * height];
        var values = new int[width * n];
        for (int y = 0; y < height; y++)
        {
            Unpack(samples, y * row, values, bits);
            int start = y * outRow;
            for (int i = 0; i < values.Length; i++)
            {
                int v = tables[i % n][values[i]];
                if (outBits == 8)
                {
                    output[start + i] = (byte)v;
                }
                else if (outBits == 16)
                {
                    output[start + 2 * i] = (byte)(v >> 8);
                    output[start + 2 * i + 1] = (byte)v;
                }
                else
                {
                    int perByte = 8 / outBits;
                    output[start + i / perByte] |= (byte)(v << (8 - outBits * (i % perByte + 1)));
                }
            }
        }
        return output;
    }

    /// <summary>Rows of colors as 8-bit RGB; CMYK without color management: each of R, G and B is (1 - C)(1 - K) and so on.</summary>
    private static byte[] ToRgb(int kind, byte[] samples, int width, int height, int bits)
    {
        int n = kind == Gray ? 1 : kind == Rgb ? 3 : 4;
        int row = (width * n * bits + 7) / 8;
        int maximum = (1 << bits) - 1;
        var output = new byte[3 * width * height];
        var v = new int[width * n];
        int at = 0;
        for (int y = 0; y < height; y++)
        {
            Unpack(samples, y * row, v, bits);
            if (bits != 8)
            {
                for (int i = 0; i < v.Length; i++)
                {
                    v[i] = bits == 16 ? v[i] >> 8 : v[i] * 255 / maximum;
                }
            }
            for (int x = 0; x < v.Length; x += n)
            {
                int light = kind == Cmyk ? 255 - v[x + 3] : 0;
                for (int i = 0; i < 3; i++)
                {
                    output[at++] = (byte)(kind == Gray ? v[x] : kind == Rgb ? v[x + i]
                        : ((255 - v[x + i]) * light + 127) / 255);
                }
            }
        }
        return output;
    }

    private static void Chunk(Stream output, string kind, byte[] data)
    {
        var header = new byte[8];
        BinaryPrimitives.WriteInt32BigEndian(header, data.Length);
        Encoding.ASCII.GetBytes(kind, 0, 4, header, 4);
        output.Write(header);
        output.Write(data);
        var crc = new byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(crc, Crc32(header.AsSpan(4), data));
        output.Write(crc);
    }

    /// <summary>The CRC-32 of PNG chunks (ISO/IEC 15948, annex D) over the chunk type, then its data.</summary>
    private static uint Crc32(ReadOnlySpan<byte> kind, ReadOnlySpan<byte> data)
    {
        uint crc = Update(0xFFFFFFFF, kind);
        return ~Update(crc, data);

        static uint Update(uint crc, ReadOnlySpan<byte> bytes)
        {
            foreach (byte b in bytes)
            {
                crc = crc >> 8 ^ CrcTable[(byte)crc ^ b];
            }
            return crc;
        }
    }

    private static readonly uint[] CrcTable = Enumerable.Range(0, 256).Select(b =>
    {
        uint crc = (uint)b;
        for (int i = 0; i < 8; i++)
        {
            crc = (crc & 1) != 0 ? crc >> 1 ^ 0xEDB88320 : crc >> 1;
        }
        return crc;
    }).ToArray();

    /// <summary>A PNG (ISO/IEC 15948) of rows already in PNG sample order, each with filter type 0.</summary>
    private static byte[] WritePng(int width, int height, int bits, int colorType, byte[]? palette, byte[] samples,
        int row)
    {
        var compressed = new MemoryStream();
        using (var zlib = new ZLibStream(compressed, CompressionLevel.Optimal, leaveOpen: true))
        {
            for (int y = 0; y < height; y++)
            {
                zlib.WriteByte(0);
                zlib.Write(samples, y * row, row);
            }
        }
        var output = new MemoryStream();
        output.Write(new byte[] { 0x89, (byte)'P', (byte)'N', (byte)'G', (byte)'\r', (byte)'\n', 0x1A, (byte)'\n' });
        var header = new byte[13];
        BinaryPrimitives.WriteInt32BigEndian(header, width);
        BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(4), height);
        header[8] = (byte)bits;
        header[9] = (byte)colorType;
        Chunk(output, "IHDR", header);
        if (palette is not null)
        {
            Chunk(output, "PLTE", palette);
        }
        Chunk(output, "IDAT", compressed.ToArray());
        Chunk(output, "IEND", Array.Empty<byte>());
        return output.ToArray();
    }
}
