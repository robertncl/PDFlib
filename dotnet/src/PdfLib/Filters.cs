using System.IO.Compression;

namespace PdfLib;

/// <summary>
/// Stream filters (decoding), from ISO 32000-1:2008 section 7.4.
/// Supported: FlateDecode and LZWDecode (with PNG and TIFF predictors), ASCIIHexDecode,
/// ASCII85Decode, RunLengthDecode, CCITTFaxDecode, DCTDecode, JBIG2Decode and JPXDecode, and BrotliDecode,
/// which the PDF Association adds to PDF 2.0; Crypt passes data
/// through, because the reader decrypts streams before decoding them. Others throw
/// <see cref="PdfUnsupportedException"/>: see <see cref="PageImage"/> for getting those images out as
/// they are. <see cref="FlateEncode"/>
/// compresses data for writing.
/// </summary>
public static class Filters
{
    /// <summary>The filters this version can decode.</summary>
    public static readonly IReadOnlyList<string> SupportedFilters =
        new[] { "FlateDecode", "LZWDecode", "ASCIIHexDecode", "ASCII85Decode", "RunLengthDecode", "CCITTFaxDecode",
            "DCTDecode", "JBIG2Decode", "JPXDecode", "BrotliDecode" };

    /// <summary>
    /// The most bytes one filter may produce (256 MiB). A few kilobytes of Flate data can expand
    /// to gigabytes, so decoding stops here instead of exhausting memory on a hostile file.
    /// Pass a different <c>maxSize</c> to <see cref="Decode"/> to change it.
    /// </summary>
    public const int MaxDecodedSize = 256 * 1024 * 1024;

    /// <summary>The most filters a stream may have. Files use one or two; many streams can share an array of thousands.</summary>
    public const int MaxFilters = 32;

    // Full names and the abbreviations allowed in inline images (8.9.7).
    private static readonly Dictionary<string, string> Aliases = new()
    {
        ["Fl"] = "FlateDecode",
        ["AHx"] = "ASCIIHexDecode",
        ["A85"] = "ASCII85Decode",
        ["RL"] = "RunLengthDecode",
        ["LZW"] = "LZWDecode",
        ["DCT"] = "DCTDecode",
        ["CCF"] = "CCITTFaxDecode",
    };

    /// <summary>Applies a stream's filters, in order, to <paramref name="data"/>.</summary>
    /// <param name="data">The encoded data.</param>
    /// <param name="filters">The stream's Filter entry (a name or an array of names), or null.</param>
    /// <param name="parms">The stream's DecodeParms entry (a dictionary, or an array with one dictionary
    /// or null per filter), or null. Both must already be resolved, and so must the JBIG2Globals stream of
    /// JBIG2Decode's.</param>
    /// <param name="maxSize">The most bytes any filter may produce; more throws
    /// <see cref="PdfSyntaxException"/>.</param>
    public static byte[] Decode(byte[] data, PdfObject? filters, PdfObject? parms = null,
        int maxSize = MaxDecodedSize) =>
        DecodeWith(data, filters, parms, maxSize, entry => entry is PdfStream s
            ? new Jbig2.Shared(Decode(s.Data, s.Dictionary.Get("Filter"), s.Dictionary.Get("DecodeParms"), maxSize), maxSize)
            : null);

    /// <summary>The same, with a function for what a JBIG2Globals entry defines.</summary>
    internal static byte[] DecodeWith(byte[] data, PdfObject? filters, PdfObject? parms, int maxSize,
        Func<PdfObject?, Jbig2.Shared?> shared)
    {
        IReadOnlyList<PdfObject> names = AsList(filters);
        if (names.Count > MaxFilters)
        {
            throw new PdfSyntaxException($"a stream has more than {MaxFilters} filters");
        }
        IReadOnlyList<PdfObject> parmList = AsList(parms);
        for (int i = 0; i < names.Count; i++)
        {
            if (names[i] is not PdfName name)
            {
                throw new PdfSyntaxException($"filter is not a name: {names[i]}");
            }
            PdfObject? parm = i < parmList.Count ? parmList[i] : null;
            data = DecodeOne(data, name.Value, parm as PdfDictionary, maxSize, shared);
        }
        return data;
    }

    private static IReadOnlyList<PdfObject> AsList(PdfObject? value) => value switch
    {
        null or PdfNull => Array.Empty<PdfObject>(),
        PdfArray array => array,
        _ => new[] { value },
    };

    private static byte[] DecodeOne(byte[] data, string name, PdfDictionary? parms, int maxSize,
        Func<PdfObject?, Jbig2.Shared?> shared)
    {
        name = Aliases.GetValueOrDefault(name, name);
        return name switch
        {
            "FlateDecode" => ApplyPredictor(CheckSize(Inflate(data, maxSize + 1L), maxSize), parms),
            "ASCIIHexDecode" => AsciiHex(data),
            "ASCII85Decode" => Ascii85(data, maxSize),
            "RunLengthDecode" => RunLength(data, maxSize),
            "LZWDecode" => ApplyPredictor(Lzw(data, IntParm(parms, "EarlyChange", 1), maxSize), parms),
            "Crypt" => data, // decryption has already happened in the reader (7.4.10)
            "CCITTFaxDecode" => Ccitt.Decode(data, IntParm(parms, "K", 0), BoolParm(parms, "EndOfLine", false),
                BoolParm(parms, "EncodedByteAlign", false), IntParm(parms, "Columns", 1728), IntParm(parms, "Rows", 0),
                BoolParm(parms, "EndOfBlock", true), BoolParm(parms, "BlackIs1", false), maxSize), // 7.4.6, Table 11
            "DCTDecode" => Jpeg.Decode(data, parms?.Get("ColorTransform") is PdfInteger t
                ? t.Value == 0 ? 0 : t.Value == 1 ? 1 : 2 : null, maxSize), // 7.4.8, Table 13
            "JBIG2Decode" => Jbig2.Decode(data, parms is not null ? shared(parms.Get("JBIG2Globals")) : null, maxSize), // 7.4.7, Table 12
            "JPXDecode" => Jpx.Decode(data, maxSize), // 7.4.9
            "BrotliDecode" => ApplyPredictor(BrotliData(data, parms, maxSize), parms), // with the parameters of FlateDecode
            _ => throw new PdfUnsupportedException($"the {name} filter is not supported yet"),
        };
    }

    private static byte[] BrotliData(byte[] data, PdfDictionary? parms, int maxSize)
    {
        if (parms is not null && parms.Any(e => e.Value is PdfReference or PdfStream
                && e.Key is not ("Predictor" or "Colors" or "BitsPerComponent" or "Columns")))
        {
            throw new PdfUnsupportedException("BrotliDecode data with a dictionary of their own are not supported yet");
        }
        return Brotli.Decode(data, maxSize);
    }

    /// <summary>Compresses data for a FlateDecode stream (zlib format, RFC 1950).</summary>
    public static byte[] FlateEncode(byte[] data)
    {
        using var output = new MemoryStream(data.Length / 2 + 64);
        using (var zlib = new ZLibStream(output, CompressionLevel.Optimal, leaveOpen: true))
        {
            zlib.Write(data);
        }
        return output.ToArray();
    }

    /// <summary>
    /// LZWDecode (7.4.4.2): codes of 9 to 12 bits, most significant bit first; 256 clears the
    /// table and 257 ends the data. With EarlyChange 1 (the default) codes grow a bit one entry
    /// before the table needs it.
    /// </summary>
    /// <remarks>
    /// Each new table entry is one byte longer than an entry already written out, so the work is
    /// bounded by the output, which <paramref name="maxSize"/> caps.
    /// </remarks>
    internal static byte[] Lzw(byte[] data, int earlyChange, int maxSize)
    {
        int early = earlyChange == 0 ? 0 : 1;
        var table = new byte[4096][];
        for (int i = 0; i < 256; i++)
        {
            table[i] = new[] { (byte)i };
        }
        int size = 258;
        using var output = new MemoryStream();
        int width = 9;
        byte[]? previous = null;
        int buffer = 0;
        int bits = 0;
        foreach (byte value in data)
        {
            buffer = (buffer << 8) | value;
            bits += 8;
            while (bits >= width)
            {
                bits -= width;
                int code = buffer >> bits;
                buffer &= (1 << bits) - 1;
                if (code == 256)
                {
                    size = 258;
                    width = 9;
                    previous = null;
                    continue;
                }
                if (code == 257)
                {
                    return output.ToArray();
                }
                byte[] entry;
                byte[]? added = null;
                if (code < size)
                {
                    entry = table[code];
                    if (previous is not null)
                    {
                        added = Append(previous, entry[0]);
                    }
                }
                else if (code == size && previous is not null)
                {
                    entry = Append(previous, previous[0]);
                    added = entry;
                }
                else
                {
                    throw new PdfSyntaxException($"corrupt LZWDecode data: code {code} is not in the table");
                }
                if (added is not null && size < 4096)
                {
                    table[size++] = added; // full: no entries are added until the next clear
                }
                output.Write(entry);
                if (output.Length > maxSize)
                {
                    throw TooLarge(maxSize);
                }
                previous = entry;
                if (size < 4096 && size + early >= 1 << width && width < 12)
                {
                    width++;
                }
            }
        }
        return output.ToArray(); // data that ends without code 257, as damaged files do
    }

    private static byte[] Append(byte[] head, byte last)
    {
        var result = new byte[head.Length + 1];
        head.CopyTo(result, 0);
        result[^1] = last;
        return result;
    }

    private static PdfSyntaxException TooLarge(int maxSize) =>
        new($"decoded stream data exceeds {maxSize} bytes");

    private static byte[] CheckSize(byte[] data, int maxSize) =>
        data.Length > maxSize ? throw TooLarge(maxSize) : data;

    /// <summary>
    /// At most <paramref name="limit"/> bytes of zlib data (RFC 1950); what comes after them is ignored.
    /// Damaged files need what can be read: of data that is cut off, all there is; of data with a mistake in it, such
    /// as a wrong checksum at the end, what the bytes before the one with the mistake give. Throws
    /// <see cref="PdfSyntaxException"/> if that is nothing.
    /// </summary>
    internal static byte[] Inflate(byte[] data, long limit)
    {
        // zlib does not say how far it got, so it gets small pieces, and then single bytes of the one that fails.
        int single = data.Length; // from here on
        var buffer = new byte[8192];
        while (true)
        {
            using var output = new MemoryStream();
            using var input = new Pieces(data, single, output);
            using var zlib = new ZLibStream(input, CompressionMode.Decompress);
            try
            {
                int count = 1;
                while (count > 0 && output.Length < limit)
                {
                    count = zlib.Read(buffer, 0, (int)Math.Min(buffer.Length, limit - output.Length));
                    output.Write(buffer, 0, count);
                }
                return output.ToArray();
            }
            // Some corrupt data makes zlib fail with an IOException, ZLibException.
            catch (Exception e) when (e is InvalidDataException or IOException)
            {
                if (input.Start < single)
                {
                    single = input.Start;
                }
                else if (input.Good == 0)
                {
                    throw new PdfSyntaxException($"corrupt FlateDecode data: {e.Message}");
                }
                else
                {
                    output.SetLength(input.Good);
                    return output.ToArray();
                }
            }
        }
    }

    /// <summary>Data that is read in small pieces, and from a place on in single bytes.</summary>
    private sealed class Pieces(byte[] data, int single, Stream output) : MemoryStream(data, writable: false)
    {
        /// <summary>Where the last piece starts.</summary>
        internal int Start { get; private set; }

        /// <summary>What the pieces before it give.</summary>
        internal long Good { get; private set; }

        public override int Read(byte[] buffer, int offset, int count)
        {
            Start = (int)Position;
            Good = output.Length;
            return base.Read(buffer, offset, Math.Min(count, Start < single ? 4096 : 1));
        }
    }

    private static bool BoolParm(PdfDictionary? parms, string key, bool defaultValue) =>
        parms?.Get(key) is PdfBoolean b ? b.Value : defaultValue;

    internal static string CanonicalName(string name) => Aliases.GetValueOrDefault(name, name);

    private static int IntParm(PdfDictionary? parms, string key, int defaultValue) =>
        parms?.Get(key) is PdfInteger integer
            ? (integer.Value is > int.MaxValue or < int.MinValue ? -1 : (int)integer.Value)
            : defaultValue;

    /// <summary>Undoes a FlateDecode/LZWDecode predictor (7.4.4.4, Table 8).</summary>
    public static byte[] ApplyPredictor(byte[] data, PdfDictionary? parms)
    {
        int predictor = IntParm(parms, "Predictor", 1);
        if (predictor == 1)
        {
            return data;
        }
        int colors = IntParm(parms, "Colors", 1);
        int bits = IntParm(parms, "BitsPerComponent", 8);
        int columns = IntParm(parms, "Columns", 1);
        if (colors is < 1 or > 32 || bits is not (1 or 2 or 4 or 8 or 16) || columns is < 1 or > (1 << 24))
        {
            throw new PdfSyntaxException("invalid predictor parameters");
        }
        int rowLength = (int)(((long)colors * bits * columns + 7) / 8);
        int bpp = Math.Max(1, (colors * bits + 7) / 8); // bytes per complete pixel

        if (predictor == 2)
        {
            return TiffPredictor(data, rowLength, colors, bits);
        }
        if (predictor is >= 10 and <= 15)
        {
            return PngPredictor(data, rowLength, bpp);
        }
        throw new PdfSyntaxException($"unknown predictor {predictor}");
    }

    private static byte[] TiffPredictor(byte[] data, int rowLength, int colors, int bits)
    {
        if (bits != 8)
        {
            throw new PdfUnsupportedException($"TIFF predictor with {bits} bits per component is not supported yet");
        }
        byte[] output = data[..(data.Length - data.Length % rowLength)];
        for (int row = 0; row < output.Length; row += rowLength)
        {
            for (int i = row + colors; i < row + rowLength; i++)
            {
                output[i] = (byte)(output[i] + output[i - colors]);
            }
        }
        return output;
    }

    /// <summary>Each row starts with a byte naming its PNG filter type (0-4).</summary>
    private static byte[] PngPredictor(byte[] data, int rowLength, int bpp)
    {
        int stride = rowLength + 1;
        int rows = data.Length / stride;
        var output = new byte[rows * rowLength];
        for (int r = 0; r < rows; r++)
        {
            int kind = data[r * stride];
            int src = r * stride + 1;
            int dst = r * rowLength;
            int prev = dst - rowLength; // the previous row's start, or negative for the first row
            for (int i = 0; i < rowLength; i++)
            {
                int raw = data[src + i];
                int left = i >= bpp ? output[dst + i - bpp] : 0;
                int up = prev >= 0 ? output[prev + i] : 0;
                int upLeft = prev >= 0 && i >= bpp ? output[prev + i - bpp] : 0;
                int value = kind switch
                {
                    0 => raw,
                    1 => raw + left,
                    2 => raw + up,
                    3 => raw + ((left + up) >> 1),
                    4 => raw + Paeth(left, up, upLeft),
                    _ => throw new PdfSyntaxException($"unknown PNG filter type {kind}"),
                };
                output[dst + i] = (byte)value;
            }
        }
        return output;
    }

    private static int Paeth(int a, int b, int c)
    {
        int p = a + b - c;
        int pa = Math.Abs(p - a);
        int pb = Math.Abs(p - b);
        int pc = Math.Abs(p - c);
        if (pa <= pb && pa <= pc)
        {
            return a;
        }
        return pb <= pc ? b : c;
    }

    private static byte[] AsciiHex(byte[] data)
    {
        var output = new List<byte>();
        int high = -1;
        foreach (byte c in data)
        {
            if (c == '>')
            {
                break;
            }
            if (Parser.IsWhitespace(c))
            {
                continue;
            }
            int value = Parser.HexValue(c);
            if (value < 0)
            {
                throw new PdfSyntaxException($"invalid character '{(char)c}' in ASCIIHexDecode data");
            }
            if (high < 0)
            {
                high = value;
            }
            else
            {
                output.Add((byte)(high * 16 + value));
                high = -1;
            }
        }
        if (high >= 0)
        {
            output.Add((byte)(high * 16));
        }
        return output.ToArray();
    }

    private static byte[] Ascii85(byte[] data, int maxSize)
    {
        var output = new List<byte>();
        int start = 0;
        while (start < data.Length && Parser.IsWhitespace(data[start]))
        {
            start++;
        }
        if (start + 1 < data.Length && data[start] == '<' && data[start + 1] == '~')
        {
            start += 2;
        }
        else
        {
            start = 0;
        }
        var group = new List<int>(5);
        for (int i = start; i < data.Length; i++)
        {
            int c = data[i];
            if (Parser.IsWhitespace(c))
            {
                continue;
            }
            if (c == '~') // starts the '~>' end marker
            {
                break;
            }
            if (c == 'z') // stands for four zero bytes
            {
                if (group.Count > 0)
                {
                    throw new PdfSyntaxException("'z' inside an ASCII85 group");
                }
                output.AddRange(new byte[4]);
                if (output.Count > maxSize) // checked as it goes: 'z' turns 1 byte into 4
                {
                    throw TooLarge(maxSize);
                }
                continue;
            }
            if (c is < '!' or > 'u')
            {
                throw new PdfSyntaxException($"invalid character '{(char)c}' in ASCII85Decode data");
            }
            group.Add(c - '!');
            if (group.Count == 5)
            {
                Ascii85Group(group, 4, output);
                group.Clear();
                if (output.Count > maxSize)
                {
                    throw TooLarge(maxSize);
                }
            }
        }
        if (group.Count > 0)
        {
            if (group.Count == 1)
            {
                throw new PdfSyntaxException("ASCII85 data ends with a single character");
            }
            int count = group.Count - 1;
            while (group.Count < 5)
            {
                group.Add(84);
            }
            Ascii85Group(group, count, output);
        }
        return CheckSize(output.ToArray(), maxSize);
    }

    private static void Ascii85Group(List<int> group, int count, List<byte> output)
    {
        long value = 0;
        foreach (int digit in group)
        {
            value = value * 85 + digit;
        }
        if (value > 0xFFFFFFFFL)
        {
            throw new PdfSyntaxException("ASCII85 group out of range");
        }
        for (int i = 0; i < count; i++)
        {
            output.Add((byte)(value >> (24 - 8 * i)));
        }
    }

    private static byte[] RunLength(byte[] data, int maxSize)
    {
        var output = new List<byte>();
        int i = 0;
        int n = data.Length;
        while (i < n)
        {
            int length = data[i++];
            if (length == 128) // end of data
            {
                break;
            }
            if (length < 128)
            {
                int count = Math.Min(length + 1, n - i);
                output.AddRange(data.AsSpan(i, count).ToArray());
                i += length + 1;
            }
            else
            {
                if (i >= n)
                {
                    break;
                }
                for (int k = 0; k < 257 - length; k++)
                {
                    output.Add(data[i]);
                }
                i++;
            }
            if (output.Count > maxSize)
            {
                throw TooLarge(maxSize);
            }
        }
        return output.ToArray();
    }
}
