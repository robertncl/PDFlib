namespace PdfLib;

/// <summary>Decoding of JBIG2 images (ITU-T T.88), for the JBIG2Decode filter (7.4.7).</summary>
/// <remarks>
/// All of the standard's regions: generic, refinement, text and halftone, with their symbol and pattern
/// dictionaries, coded arithmetically, with Huffman codes or as in Group 4 fax (MMR). Not supported: the
/// extended templates and colors of its later amendments.
/// </remarks>
internal sealed class Jbig2
{
    /// <summary>The most work for one image, in pixels to decode or copy: room for A2 at 600 dots an inch.</summary>
    private const long MaxWork = 1 << 28;
    private const int Item = 64; // what reading a few numbers counts as
    private const int Reference = 8; // what naming a symbol in a list counts as
    private const int MaxSymbols = 1 << 20;
    private const int MaxSegments = 1 << 16;
    private const int MaxLines = 1 << 12; // of a custom Huffman table; the standard ones have 23 at most
    private const long Unknown = 0xFFFFFFFF;
    private const int And = 1, Xor = 2, Xnor = 3, Replace = 4;

    private static PdfSyntaxException CutOff() => new("the JBIG2 data is cut off");

    /// <summary>Pixels, a byte each: 1 is black.</summary>
    private sealed class Bitmap
    {
        internal readonly int Width;
        internal int Height;
        internal byte[] Pixels;

        internal Bitmap(int width, int height, int value = 0)
        {
            Width = width;
            Height = height;
            Pixels = new byte[checked(width * height)];
            if (value != 0)
            {
                Array.Fill(Pixels, (byte)value);
            }
        }

        internal int At(long x, long y) =>
            x >= 0 && x < Width && y >= 0 && y < Height ? Pixels[(int)y * Width + (int)x] : 0;

        /// <summary>Combines another with this at (x, y) (T.88, 6.4.5 and 7.4.1.5).</summary>
        internal void Draw(Bitmap other, long x, long y, int combine)
        {
            int left = (int)Math.Min(Math.Max(x, 0), Width);
            int right = (int)Math.Max(Math.Min(x + other.Width, Width), 0);
            if (left >= right)
            {
                return;
            }
            long last = Math.Min(other.Height, Height - y);
            for (int i = (int)Math.Min(Math.Max(-y, 0), other.Height); i < last; i++)
            {
                ReadOnlySpan<byte> from = other.Pixels.AsSpan(i * other.Width + (int)(left - x), right - left);
                Span<byte> to = Pixels.AsSpan((int)(y + i) * Width + left, right - left);
                switch (combine)
                {
                    case And:
                        for (int k = 0; k < to.Length; k++)
                        {
                            to[k] &= from[k];
                        }
                        break;
                    case Xor:
                        for (int k = 0; k < to.Length; k++)
                        {
                            to[k] ^= from[k];
                        }
                        break;
                    case Xnor:
                        for (int k = 0; k < to.Length; k++)
                        {
                            to[k] ^= (byte)(from[k] ^ 1);
                        }
                        break;
                    case Replace:
                        from.CopyTo(to);
                        break;
                    default:
                        for (int k = 0; k < to.Length; k++)
                        {
                            to[k] |= from[k];
                        }
                        break;
                }
            }
        }

        internal Bitmap Cut(int x, int columns)
        {
            var output = new Bitmap(columns, Height);
            for (int y = 0; y < Height; y++)
            {
                Array.Copy(Pixels, y * Width + x, output.Pixels, y * columns, columns);
            }
            return output;
        }
    }

    private static Bitmap Unpack(byte[] data, int start, int width, int height)
    {
        var output = new Bitmap(width, height);
        int size = (width + 7) / 8;
        for (int y = 0; y < height; y++)
        {
            for (int x = 0; x < width; x++)
            {
                output.Pixels[y * width + x] = (byte)(data[start + y * size + x / 8] >> (7 - x % 8) & 1);
            }
        }
        return output;
    }

    // -- Huffman codes (annex B)

    private sealed class Bits
    {
        internal readonly byte[] Data;
        private long _position; // in bits

        internal Bits(byte[] data, int position)
        {
            Data = data;
            _position = 8L * position;
        }

        internal long Read(int count)
        {
            if (_position + count > 8L * Data.Length)
            {
                throw CutOff();
            }
            long value = 0;
            for (int i = 0; i < count; i++, _position++)
            {
                value = value << 1 | (long)(Data[_position >> 3] >> (int)(7 - (_position & 7)) & 1);
            }
            return value;
        }

        /// <summary>Goes to the next whole byte, and says which it is.</summary>
        internal int Align()
        {
            _position = _position + 7 & ~7L;
            return (int)(_position >> 3);
        }

        /// <summary>Skips so many bytes from the byte <paramref name="start"/>, and says where they end, or the data does.</summary>
        internal int Skip(int start, long size)
        {
            if (size < 0)
            {
                throw CutOff();
            }
            _position = 8 * (start + size);
            return (int)Math.Min(start + size, Data.Length);
        }
    }

    private readonly record struct Line(long First, long Length, long Extra);

    /// <summary>
    /// Lines of (first value, length of the code, bits after it); of these, <c>low</c> is the number of the
    /// line for all lower values, and <c>outside</c> of the one for "out of band".
    /// </summary>
    private sealed class Huffman
    {
        private readonly List<Line> _lines;
        private readonly int _low, _outside;
        private readonly Dictionary<(int Length, long Code), int> _codes = new();

        internal int Count => _lines.Count;

        internal Huffman(List<Line> lines, int low = -1, int outside = -1)
        {
            _lines = lines;
            _low = low;
            _outside = outside;
            long code = 0;
            long before = 0;
            foreach (int i in Enumerable.Range(0, lines.Count).Where(i => lines[i].Length != 0).OrderBy(i => lines[i].Length)) // B.3
            {
                long length = lines[i].Length;
                code <<= (int)Math.Min(length - before, 40);
                before = length;
                if (length > 32 || code >> (int)length != 0)
                {
                    throw new PdfSyntaxException("the JBIG2 data has a bad Huffman table");
                }
                _codes[((int)length, code)] = i;
                code++;
            }
        }

        /// <summary>The next value; null for out of band.</summary>
        internal long? Read(Bits bits)
        {
            long code = 0;
            for (int length = 1; length < 33; length++)
            {
                code = code << 1 | bits.Read(1);
                if (_codes.TryGetValue((length, code), out int i))
                {
                    if (i == _outside)
                    {
                        return null;
                    }
                    long offset = bits.Read((int)_lines[i].Extra);
                    return i == _low ? _lines[i].First - offset : _lines[i].First + offset;
                }
            }
            throw new PdfSyntaxException("the JBIG2 data has a Huffman code that does not exist");
        }
    }

    // Tables B.1 to B.15: first value/length of the code/bits after it; the lines for lower and higher values
    // have 32 of these, and out of band is marked "o", lower "l".
    private static readonly string[] StandardTables =
    {
        "0/1/4 16/2/8 272/3/16 65808/3/32",
        "0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 75/6/32 o0/6/0",
        "-256/8/8 0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 l-257/8/32 75/7/32 o0/6/0",
        "1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 76/5/32",
        "-255/7/8 1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 l-256/7/32 76/6/32",
        "-2048/5/10 -1024/4/9 -512/4/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/2/7 128/3/7 256/3/8 512/4/9 "
            + "1024/4/10 l-2049/6/32 2048/6/32",
        "-1024/4/9 -512/3/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/4/5 32/5/5 64/5/6 128/4/7 256/3/8 "
            + "512/3/9 1024/3/10 l-1025/5/32 2048/5/32",
        "-15/8/3 -7/9/1 -5/8/1 -3/9/0 -2/7/0 -1/4/0 0/2/1 2/5/0 3/6/0 4/3/4 20/6/1 22/4/4 38/4/5 70/5/6 "
            + "134/5/7 262/6/7 390/7/8 646/6/10 l-16/9/32 1670/9/32 o0/2/0",
        "-31/8/4 -15/9/2 -11/8/2 -7/9/1 -5/7/1 -3/4/1 -1/3/1 1/3/1 3/5/1 5/6/1 7/3/5 39/6/2 43/4/5 "
            + "75/4/6 139/5/7 267/5/8 523/6/8 779/7/9 1291/6/11 l-32/9/32 3339/9/32 o0/2/0",
        "-21/7/4 -5/8/0 -4/7/0 -3/5/0 -2/2/2 2/5/0 3/6/0 4/7/0 5/8/0 6/2/6 70/5/5 102/6/5 134/6/6 "
            + "198/6/7 326/6/8 582/6/9 1094/6/10 2118/7/11 l-22/8/32 4166/8/32 o0/2/0",
        "1/1/0 2/2/1 4/4/0 5/4/1 7/5/1 9/5/2 13/6/2 17/7/2 21/7/3 29/7/4 45/7/5 77/7/6 141/7/32",
        "1/1/0 2/2/0 3/3/1 5/5/0 6/5/1 8/6/1 10/7/0 11/7/1 13/7/2 17/7/3 25/7/4 41/8/5 73/8/32",
        "1/1/0 2/3/0 3/4/0 4/5/0 5/4/1 7/3/3 15/6/1 17/6/2 21/6/3 29/6/4 45/6/5 77/7/6 141/7/32",
        "-2/3/0 -1/3/0 0/1/0 1/3/0 2/3/0",
        "-24/7/4 -8/6/2 -4/5/1 -2/4/0 -1/3/0 0/1/0 1/3/0 2/4/0 3/5/1 5/6/2 9/7/4 l-25/7/32 25/7/32",
    };

    private static Huffman Standard(int number)
    {
        string[] words = StandardTables[number - 1].Split(' ');
        List<Line> lines = words.Select(word => word.TrimStart('l', 'o').Split('/')
            .Select(v => long.Parse(v, System.Globalization.CultureInfo.InvariantCulture)).ToArray())
            .Select(v => new Line(v[0], v[1], v[2])).ToList();
        return new Huffman(lines, Array.FindIndex(words, w => w[0] == 'l'), Array.FindIndex(words, w => w[0] == 'o'));
    }

    /// <summary>A code table segment (B.2).</summary>
    private static Huffman CustomTable(byte[] data)
    {
        if (data.Length < 9)
        {
            throw CutOff();
        }
        int flags = data[0];
        int lengthSize = (flags >> 1 & 7) + 1;
        int rangeSize = (flags >> 4 & 7) + 1;
        long low = Int32(data, 1);
        long high = Int32(data, 5);
        var bits = new Bits(data, 9);
        var lines = new List<Line>();
        long current = low;
        while (current < high)
        {
            long length = bits.Read(lengthSize);
            long extra = bits.Read(rangeSize);
            if (extra > 32 || lines.Count == MaxLines)
            {
                throw new PdfSyntaxException("the JBIG2 data has a bad Huffman table");
            }
            lines.Add(new Line(current, length, extra));
            current += 1L << (int)extra;
        }
        lines.Add(new Line(low - 1, bits.Read(lengthSize), 32));
        lines.Add(new Line(high, bits.Read(lengthSize), 32));
        bool band = (flags & 1) != 0;
        if (band)
        {
            lines.Add(new Line(0, bits.Read(lengthSize), 0));
        }
        return new Huffman(lines, lines.Count - (band ? 3 : 2), band ? lines.Count - 1 : -1);
    }

    // -- arithmetic coding of numbers (annex A)

    // How many bits follow each prefix, and what to add to them (table A.1).
    private static readonly (int Count, int Offset)[] Prefixes = { (2, 0), (4, 4), (6, 20), (8, 84), (12, 340), (32, 4436) };

    /// <summary>The contexts for numbers of each kind.</summary>
    private sealed class Numbers
    {
        private readonly Dictionary<string, byte[]> _contexts = new();

        private byte[] Own(string kind, int size)
        {
            if (!_contexts.TryGetValue(kind, out byte[]? own))
            {
                _contexts[kind] = own = new byte[size];
            }
            return own;
        }

        /// <summary>The next number of a kind; null for out of band.</summary>
        internal long? Read(Mq decoder, string kind)
        {
            byte[] own = Own(kind, 512);
            int previous = 1;
            int Bit()
            {
                int bit = decoder.Bit(own, previous);
                int next = previous << 1 | bit;
                previous = previous < 256 ? next : next & 511 | 256;
                return bit;
            }

            int negative = Bit();
            int i = 0;
            while (i < 5 && Bit() != 0)
            {
                i++;
            }
            long value = 0;
            for (int n = 0; n < Prefixes[i].Count; n++)
            {
                value = value << 1 | (long)Bit();
            }
            value += Prefixes[i].Offset;
            return negative == 0 ? value : value != 0 ? -value : null;
        }

        /// <summary>The number of a symbol, of <paramref name="size"/> bits (A.3).</summary>
        internal int Symbol(Mq decoder, int size)
        {
            byte[] own = Own("symbol", 2 << size);
            int previous = 1;
            for (int i = 0; i < size; i++)
            {
                previous = previous << 1 | decoder.Bit(own, previous);
            }
            return previous - (1 << size);
        }
    }

    // -- regions

    // For each template (6.2.5.3): how many pixels of the row 2 above, how far right of the current one they go;
    // the same for the row above; how many before the current one; and the context of the bit that says a row
    // is like the one above. Then the bits of the adaptive pixels, and where those are by default.
    private static readonly (int Count2, int Ahead2, int Count1, int Ahead1, int Count0, int Same)[] Templates =
    {
        (5, 2, 7, 3, 4, 0x9B25), (4, 2, 6, 3, 3, 0x0795), (3, 1, 5, 2, 2, 0x00E5), (0, 0, 6, 2, 4, 0x0195),
    };
    private static readonly int[][] Places = { new[] { 4, 10, 11, 15 }, new[] { 3 }, new[] { 2 }, new[] { 4 } };
    private static readonly (int X, int Y)[][] Usual =
    {
        new[] { (3, -1), (-3, -1), (2, -2), (-2, -2) }, new[] { (3, -1) }, new[] { (2, -1) }, new[] { (2, -1) },
    };
    private static readonly int[] Contexts = { 1 << 16, 1 << 13, 1 << 10, 1 << 10 };

    /// <summary>The parameters of a text region (table 9).</summary>
    private sealed class Text
    {
        internal bool Refine, Transposed;
        internal int Initial;
        internal long Width, Height, Instances;
        internal int StripBits;
        internal int Corner = 1; // top left
        internal int Combine, Offset, Template;
        internal (int X, int Y)[] Adaptive = Array.Empty<(int, int)>();
        internal List<Bitmap> Symbols = new();
        internal int CodeSize;
        internal Huffman? Codes;
        internal Huffman[] Tables = Array.Empty<Huffman>(); // first S, delta S, delta T, RDW, RDH, RDX, RDY, size
    }

    /// <summary>A symbol dictionary: the symbols it exports, and contexts for the next to go on with.</summary>
    private sealed record SymbolSet(List<Bitmap> Symbols, byte[] Generic, byte[] Refinement);

    private sealed record Segment(long Number, int Kind, long[] Refers, byte[] Data);

    /// <summary>Numbers coded either way; <c>table</c> is the one for Huffman codes.</summary>
    private delegate long? Source(string kind, int table);

    private static long Certain(long? value) =>
        value ?? throw new PdfSyntaxException("the JBIG2 data has a number out of band");

    private static int Int32(byte[] data, int at) =>
        System.Buffers.Binary.BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(at));

    private static long UInt32(byte[] data, int at) => (uint)Int32(data, at);

    private static int UInt16(byte[] data, int at) => data[at] << 8 | data[at + 1];

    private long _work;
    private Bitmap? _page;
    private int _background;
    private bool _growing; // the page's height is not known yet
    private readonly Dictionary<long, object> _results = new();
    private Dictionary<long, object> _shared = new(); // those of the JBIG2Globals stream

    private readonly int _maxSize; // of the page, in bytes

    private Jbig2(int maxSize)
    {
        _maxSize = maxSize;
    }

    /// <summary>Counts work, so that a small file cannot ask for hours of it.</summary>
    private void Spend(long amount)
    {
        _work += amount;
        if (_work > MaxWork)
        {
            throw new PdfSyntaxException("the JBIG2 image is too large");
        }
    }

    /// <summary>Counts a new bitmap.</summary>
    private void Allow(long width, long height)
    {
        if (width > MaxWork || height > MaxWork)
        {
            throw new PdfSyntaxException("the JBIG2 image is too large");
        }
        Spend((width + 32) * (height + 1));
    }

    private List<T> Referred<T>(Segment segment) =>
        segment.Refers.Select(n => _results.GetValueOrDefault(n) ?? _shared.GetValueOrDefault(n)).OfType<T>().ToList();

    /// <summary>The symbols of some dictionaries, or of one many times.</summary>
    private List<Bitmap> Listed(List<SymbolSet> dictionaries)
    {
        long count = 0;
        foreach (SymbolSet d in dictionaries)
        {
            count += d.Symbols.Count;
        }
        if (count > MaxSymbols)
        {
            throw new PdfSyntaxException("the JBIG2 image has too many symbols");
        }
        Spend(count * Reference);
        return dictionaries.SelectMany(d => d.Symbols).ToList();
    }

    // -- generic regions (6.2)

    private Bitmap Generic(Mq decoder, byte[] contexts, long wide, long high, int template, bool typical,
        (int X, int Y)[] adaptive, Bitmap? skip = null)
    {
        Allow(wide, high);
        int width = (int)wide;
        int height = (int)high;
        var (count2, ahead2, count1, ahead1, count0, sameContext) = Templates[template];
        int shift1 = count0;
        int shift2 = count0 + count1;
        int mask2 = (1 << count2) - 1;
        int mask1 = (1 << count1) - 1;
        int mask0 = (1 << count0) - 1;
        int keep = -1;
        var moved = new List<(int Bit, int X, int Y)>();
        for (int i = 0; i < adaptive.Length; i++)
        {
            if (adaptive[i] != Usual[template][i])
            {
                moved.Add((1 << Places[template][i], adaptive[i].X, adaptive[i].Y));
                keep &= ~(1 << Places[template][i]);
            }
        }
        var output = new Bitmap(width, height);
        byte[] pixels = output.Pixels;
        int same = 0;
        for (int y = 0; y < height; y++)
        {
            int row = y * width;
            if (typical)
            {
                same ^= decoder.Bit(contexts, sameContext);
                if (same != 0)
                {
                    if (y > 0)
                    {
                        Array.Copy(pixels, row - width, pixels, row, width);
                    }
                    continue;
                }
            }
            int line0 = 0;
            int line1 = 0;
            int line2 = 0;
            for (int i = 0; i <= ahead1; i++)
            {
                line1 = line1 << 1 | output.At(i, y - 1);
            }
            for (int i = 0; i <= ahead2; i++)
            {
                line2 = line2 << 1 | output.At(i, y - 2);
            }
            line2 &= mask2;
            for (int x = 0; x < width; x++)
            {
                int symbol = 0;
                if (skip is null || skip.Pixels[row + x] == 0)
                {
                    int i = line2 << shift2 | line1 << shift1 | line0;
                    if (keep != -1)
                    {
                        i &= keep;
                        foreach (var (bit, dx, dy) in moved)
                        {
                            if (output.At(x + dx, y + dy) != 0)
                            {
                                i |= bit;
                            }
                        }
                    }
                    symbol = decoder.Bit(contexts, i);
                    pixels[row + x] = (byte)symbol;
                }
                line0 = (line0 << 1 | symbol) & mask0;
                int next = x + ahead1 + 1;
                line1 = (line1 << 1 | (y > 0 && next < width ? pixels[row - width + next] : 0)) & mask1;
                next = x + ahead2 + 1;
                line2 = (line2 << 1 | (y > 1 && next < width ? pixels[row - 2 * width + next] : 0)) & mask2;
            }
        }
        return output;
    }

    /// <summary>An MMR-coded bitmap from the bytes <paramref name="start"/> to <paramref name="end"/>, and where it ends.</summary>
    private (Bitmap Bitmap, int End) Mmr(byte[] data, int start, int end, long wide, long high)
    {
        Allow(wide, high);
        if (wide == 0)
        {
            return (new Bitmap(0, (int)high), start);
        }
        var (packed, read) = Ccitt.DecodeMmr(data[Math.Min(start, end)..end], (int)wide, (int)high);
        return (Unpack(packed, 0, (int)wide, (int)high), start + read);
    }

    // -- refinement (6.3)

    private Bitmap Refine(Mq decoder, byte[] contexts, long wide, long high, int template, Bitmap reference, long dx,
        long dy, bool typical, (int X, int Y)[] adaptive)
    {
        Allow(wide, high);
        Spend(3 * wide * high); // slower than others
        int width = (int)wide;
        int height = (int)high;
        var output = new Bitmap(width, height);
        int same = 0;
        Span<int> r = stackalloc int[9];
        for (int y = 0; y < height; y++)
        {
            if (typical)
            {
                same ^= decoder.Bit(contexts, template == 0 ? 0x100 : 0x80);
            }
            long ry = y - dy;
            for (int x = 0; x < width; x++)
            {
                long rx = x - dx;
                int sum = 0;
                for (int k = 0; k < 9; k++)
                {
                    r[k] = reference.At(rx + k % 3 - 1, ry + k / 3 - 1);
                    sum += r[k];
                }
                int value;
                if (same != 0 && sum is (0 or 9))
                {
                    value = r[4];
                }
                else
                {
                    int i = output.At(x - 1, y) | output.At(x + 1, y - 1) << 1 | output.At(x, y - 1) << 2;
                    if (template != 0)
                    {
                        i |= output.At(x - 1, y - 1) << 3 | r[8] << 4 | r[7] << 5 | r[5] << 6 | r[4] << 7 | r[3] << 8
                            | r[1] << 9;
                    }
                    else
                    {
                        i |= output.At(x + adaptive[0].X, y + adaptive[0].Y) << 3 | r[8] << 4 | r[7] << 5 | r[6] << 6
                            | r[5] << 7 | r[4] << 8 | r[3] << 9 | r[2] << 10 | r[1] << 11
                            | reference.At(rx + adaptive[1].X, ry + adaptive[1].Y) << 12;
                    }
                    value = decoder.Bit(contexts, i);
                }
                output.Pixels[y * width + x] = (byte)value;
            }
        }
        return output;
    }

    // -- text regions (6.4)

    private Bitmap DecodeText(Text p, Mq? decoder, Numbers numbers, byte[] contexts, Bits? bits)
    {
        Allow(p.Width, p.Height);
        var region = new Bitmap((int)p.Width, (int)p.Height, p.Initial);
        Source source = (kind, table) => bits is not null ? p.Tables[table].Read(bits) : numbers.Read(decoder!, kind);
        int strips = 1 << p.StripBits;
        long strip = -Certain(source("IADT", 2)) * strips;
        long first = 0;
        long done = 0;
        while (done < p.Instances)
        {
            Spend(Item);
            strip += Certain(source("IADT", 2)) * strips;
            first += Certain(source("IAFS", 0));
            long current = first;
            while (true)
            {
                long t = strip;
                if (strips > 1)
                {
                    t += bits is not null ? bits.Read(p.StripBits) : Certain(source("IAIT", 0));
                }
                long number = bits is null ? numbers.Symbol(decoder!, p.CodeSize)
                    : p.Codes is not null ? p.Codes.Read(bits) ?? 0 : bits.Read(p.CodeSize);
                if (number >= p.Symbols.Count)
                {
                    throw new PdfSyntaxException("the JBIG2 data has a symbol that does not exist");
                }
                Bitmap symbol = p.Symbols[(int)number];
                if (p.Refine && (bits is not null ? bits.Read(1) : Certain(source("IARI", 0))) != 0)
                {
                    symbol = Refined(p, symbol, decoder, contexts, bits, source);
                }
                Spend((long)symbol.Width * symbol.Height + Item);
                // the corners: 0 bottom left, 1 top left, 2 bottom right, 3 top right
                bool right = p.Corner >= 2;
                bool bottom = p.Corner is 0 or 2;
                int size = (p.Transposed ? symbol.Height : symbol.Width) - 1;
                bool before = p.Transposed ? bottom : right;
                if (before)
                {
                    current += size;
                }
                var (x, y) = p.Transposed ? (t, current) : (current, t);
                region.Draw(symbol, right ? x - symbol.Width + 1 : x, bottom ? y - symbol.Height + 1 : y, p.Combine);
                if (!before)
                {
                    current += size;
                }
                if (++done > p.Instances)
                {
                    throw new PdfSyntaxException("the JBIG2 data has too many symbols in a text region");
                }
                if (source("IADS", 1) is not long step)
                {
                    break;
                }
                current += step + p.Offset;
            }
        }
        return region;
    }

    /// <summary>A symbol refined before it is drawn (6.4.11).</summary>
    private Bitmap Refined(Text p, Bitmap symbol, Mq? decoder, byte[] contexts, Bits? bits, Source source)
    {
        long wider = Certain(source("IARDW", 3));
        long higher = Certain(source("IARDH", 4));
        long dx = Certain(source("IARDX", 5));
        long dy = Certain(source("IARDY", 6));
        long width = symbol.Width + wider;
        long height = symbol.Height + higher;
        if (width < 0 || height < 0)
        {
            throw new PdfSyntaxException("the JBIG2 data has a symbol of negative size");
        }
        if (bits is not null)
        {
            long size = Certain(source("", 7));
            int start = bits.Align();
            decoder = new Mq(bits.Data, start, bits.Skip(start, size));
        }
        return Refine(decoder!, contexts, width, height, p.Template, symbol, (wider >> 1) + dx, (higher >> 1) + dy, false,
            p.Adaptive);
    }

    // -- symbol dictionaries (6.5 and 7.4.2)

    private SymbolSet DecodeSymbols(Segment segment)
    {
        byte[] data = segment.Data;
        if (data.Length < 2)
        {
            throw CutOff();
        }
        int flags = UInt16(data, 0);
        bool huffman = (flags & 1) != 0;
        bool aggregate = (flags & 2) != 0;
        int template = flags >> 10 & 3;
        int refinementTemplate = flags >> 12 & 1;
        int at = 2;
        var adaptive = Array.Empty<(int X, int Y)>();
        var refinementAdaptive = adaptive;
        if (!huffman)
        {
            adaptive = Adaptive(data, at, template == 0 ? 4 : 1);
            at += 2 * adaptive.Length;
        }
        if (aggregate && refinementTemplate == 0)
        {
            refinementAdaptive = Adaptive(data, at, 2);
            at += 4;
        }
        if (data.Length < at + 8)
        {
            throw CutOff();
        }
        long exported = UInt32(data, at);
        long count = UInt32(data, at + 4);
        at += 8;
        List<SymbolSet> dictionaries = Referred<SymbolSet>(segment);
        List<Huffman> custom = Referred<Huffman>(segment);
        List<Bitmap> symbols = Listed(dictionaries);
        int known = symbols.Count;
        if (count > MaxSymbols)
        {
            throw new PdfSyntaxException("the JBIG2 image has too many symbols");
        }
        int codeSize = BitLength(known + (int)count - 1);
        var generic = new byte[Contexts[template]];
        var refinement = new byte[1 << 13];
        if ((flags & 0x100) != 0 && dictionaries.Count > 0)
        {
            generic = (byte[])dictionaries[^1].Generic.Clone();
            Array.Resize(ref generic, Math.Max(Contexts[template], generic.Length));
            refinement = (byte[])dictionaries[^1].Refinement.Clone();
        }
        var numbers = new Numbers();
        Bits? bits = huffman ? new Bits(data, at) : null;
        Mq? decoder = huffman ? null : new Mq(data, at, data.Length);
        var tables = Array.Empty<Huffman>();
        var text = new Text // table 17
        {
            Refine = true, Symbols = symbols, Template = refinementTemplate, Adaptive = refinementAdaptive,
        };
        if (huffman)
        {
            codeSize = Math.Max(codeSize, 1);
            tables = new[]
            {
                Choose(flags >> 2 & 3, custom, 4, 5), Choose(flags >> 4 & 3, custom, 2, 3),
                Choose(flags >> 6 & 1, custom, 1), Choose(flags >> 7 & 1, custom, 1),
            };
            text.Tables = new[] { 6, 8, 11, 15, 15, 15, 15, 1 }.Select(Standard).ToArray();
        }
        text.CodeSize = codeSize;
        Source source = (kind, table) => bits is not null ? tables[table].Read(bits) : numbers.Read(decoder!, kind);
        Huffman offsets = Standard(15);
        Huffman sizes = Standard(1);
        long height = 0;
        while (symbols.Count < known + count)
        {
            Spend(Item);
            height += source("IADH", 0) ?? 0;
            long width = 0;
            long total = 0;
            var widths = new List<int>();
            while (source("IADW", 1) is long step)
            {
                if (symbols.Count + widths.Count >= known + count)
                {
                    throw new PdfSyntaxException("the JBIG2 image has more symbols than it says");
                }
                width += step;
                if (width < 0 || height < 0)
                {
                    throw new PdfSyntaxException("the JBIG2 data has a symbol of negative size");
                }
                if (huffman && !aggregate)
                {
                    Spend(Item);
                    if (width > MaxWork)
                    {
                        throw new PdfSyntaxException("the JBIG2 image is too large");
                    }
                    widths.Add((int)width);
                    total += width;
                }
                else if (!aggregate)
                {
                    symbols.Add(Generic(decoder!, generic, width, height, template, false, adaptive));
                }
                else
                {
                    long instances = source("IAAI", 3) ?? 0;
                    if (instances != 1)
                    {
                        text.Width = width;
                        text.Height = height;
                        text.Instances = instances;
                        symbols.Add(DecodeText(text, decoder, numbers, refinement, bits));
                        continue;
                    }
                    Mq? inner = decoder;
                    long which, dx, dy;
                    if (bits is not null)
                    {
                        which = bits.Read(codeSize);
                        dx = offsets.Read(bits) ?? 0;
                        dy = offsets.Read(bits) ?? 0;
                        long size = sizes.Read(bits) ?? 0;
                        int start = bits.Align();
                        inner = new Mq(data, start, bits.Skip(start, size));
                    }
                    else
                    {
                        which = numbers.Symbol(decoder!, codeSize);
                        dx = numbers.Read(decoder!, "IARDX") ?? 0;
                        dy = numbers.Read(decoder!, "IARDY") ?? 0;
                    }
                    if (which >= symbols.Count)
                    {
                        throw new PdfSyntaxException("the JBIG2 data has a symbol that does not exist");
                    }
                    symbols.Add(Refine(inner!, refinement, width, height, refinementTemplate, symbols[(int)which], dx, dy,
                        false, refinementAdaptive));
                }
            }
            if (widths.Count > 0) // the symbols of a height, side by side (6.5.9)
            {
                long size = tables[2].Read(bits!) ?? 0;
                int start = bits!.Align();
                Bitmap together;
                if (size == 0)
                {
                    Allow(total, height);
                    size = (total + 7) / 8 * height;
                    if (start + size > data.Length)
                    {
                        throw CutOff();
                    }
                    together = Unpack(data, start, (int)total, (int)height);
                    bits.Skip(start, size);
                }
                else
                {
                    together = Mmr(data, start, bits.Skip(start, size), total, height).Bitmap;
                }
                int x = 0;
                foreach (int w in widths)
                {
                    symbols.Add(together.Cut(x, w));
                    x += w;
                }
            }
        }

        var output = new List<Bitmap>(); // those exported: runs of no and yes (6.5.10)
        bool export = false;
        for (int i = 0; i < symbols.Count; export = !export)
        {
            Spend(Item);
            long run = (bits is not null ? sizes.Read(bits) : numbers.Read(decoder!, "IAEX")) ?? -1;
            if (run < 0 || i + run > symbols.Count || run == 0 && i > 0)
            {
                throw new PdfSyntaxException("the JBIG2 data exports symbols that do not exist");
            }
            if (export)
            {
                output.AddRange(symbols.GetRange(i, (int)run));
            }
            i += (int)run;
        }
        if (output.Count != exported)
        {
            throw new PdfSyntaxException("the JBIG2 data does not export the symbols it says");
        }
        return new SymbolSet(output, generic, refinement);
    }

    private static int BitLength(int value) =>
        value <= 0 ? 0 : 32 - System.Numerics.BitOperations.LeadingZeroCount((uint)value);

    // -- the other segments (7.4)

    private Bitmap TextRegion(Segment segment, long width, long height)
    {
        byte[] data = segment.Data;
        if (data.Length < 19)
        {
            throw CutOff();
        }
        int flags = UInt16(data, 17);
        int at = 19;
        bool huffman = (flags & 1) != 0;
        var p = new Text
        {
            Width = width, Height = height, Refine = (flags & 2) != 0, StripBits = flags >> 2 & 3, Corner = flags >> 4 & 3,
            Transposed = (flags & 0x40) != 0, Combine = flags >> 7 & 3, Initial = flags >> 9 & 1,
            Offset = (flags >> 10 & 31 ^ 16) - 16, Template = flags >> 15,
        };
        int choices = 0;
        if (huffman)
        {
            if (data.Length < at + 2)
            {
                throw CutOff();
            }
            choices = UInt16(data, at);
            at += 2;
        }
        if (p.Refine && p.Template == 0)
        {
            p.Adaptive = Adaptive(data, at, 2);
            at += 4;
        }
        if (data.Length < at + 4)
        {
            throw CutOff();
        }
        p.Instances = UInt32(data, at);
        at += 4;
        p.Symbols = Listed(Referred<SymbolSet>(segment));
        p.CodeSize = BitLength(p.Symbols.Count - 1);
        var contexts = new byte[1 << 13];
        if (!huffman)
        {
            return DecodeText(p, new Mq(data, at, data.Length), new Numbers(), contexts, null);
        }
        List<Huffman> custom = Referred<Huffman>(segment);
        p.Tables = new[]
        {
            Choose(choices & 3, custom, 6, 7), Choose(choices >> 2 & 3, custom, 8, 9, 10),
            Choose(choices >> 4 & 3, custom, 11, 12, 13), Choose(choices >> 6 & 3, custom, 14, 15),
            Choose(choices >> 8 & 3, custom, 14, 15), Choose(choices >> 10 & 3, custom, 14, 15),
            Choose(choices >> 12 & 3, custom, 14, 15), Choose(choices >> 14 & 1, custom, 1),
        };
        var bits = new Bits(data, at);
        p.Codes = SymbolCodes(bits, p.Symbols.Count);
        return DecodeText(p, null, new Numbers(), contexts, bits);
    }

    private Bitmap GenericRegion(Segment segment, long width, long height)
    {
        byte[] data = segment.Data;
        int flags = data.Length > 17 ? data[17] : 0;
        if ((flags & 1) != 0)
        {
            return Mmr(data, 18, data.Length, width, height).Bitmap;
        }
        if ((flags & 0x10) != 0)
        {
            throw new PdfUnsupportedException("JBIG2 images with extended templates are not supported");
        }
        int template = flags >> 1 & 3;
        var adaptive = Adaptive(data, 18, template == 0 ? 4 : 1);
        return Generic(new Mq(data, 18 + 2 * adaptive.Length, data.Length), new byte[Contexts[template]], width, height,
            template, (flags & 8) != 0, adaptive);
    }

    private Bitmap RefinementRegion(Segment segment, long width, long height, int x, int y)
    {
        byte[] data = segment.Data;
        int flags = data.Length > 17 ? data[17] : 0;
        int at = 18;
        var adaptive = Array.Empty<(int X, int Y)>();
        if ((flags & 1) == 0)
        {
            adaptive = Adaptive(data, at, 2);
            at += 4;
        }
        Bitmap? reference = Referred<Bitmap>(segment).FirstOrDefault();
        if (reference is null) // what the page has there
        {
            if (_page is null)
            {
                throw new PdfSyntaxException("the JBIG2 image has no page");
            }
            Allow(width, height);
            reference = new Bitmap((int)width, (int)height);
            reference.Draw(_page, -(long)x, -(long)y, Replace);
        }
        return Refine(new Mq(data, at, data.Length), new byte[1 << 13], width, height, flags & 1, reference, 0, 0,
            (flags & 2) != 0, adaptive);
    }

    /// <summary>A pattern dictionary (6.7 and 7.4.4).</summary>
    private Bitmap[] Patterns(Segment segment)
    {
        byte[] data = segment.Data;
        if (data.Length < 7)
        {
            throw CutOff();
        }
        int flags = data[0], width = data[1], height = data[2];
        long count = UInt32(data, 3) + 1;
        if (count > MaxSymbols || width == 0 || height == 0)
        {
            throw new PdfSyntaxException("the JBIG2 data has a bad pattern dictionary");
        }
        Bitmap together;
        if ((flags & 1) != 0)
        {
            together = Mmr(data, 7, data.Length, width * count, height).Bitmap;
        }
        else
        {
            int template = flags >> 1 & 3;
            var adaptive = new[] { (-width, 0), (-3, -1), (2, -2), (-2, -2) };
            together = Generic(new Mq(data, 7, data.Length), new byte[Contexts[template]], width * count, height, template,
                false, adaptive[..(template == 0 ? 4 : 1)]);
        }
        return Enumerable.Range(0, (int)count).Select(i => together.Cut(i * width, width)).ToArray();
    }

    /// <summary>A halftone region (6.6 and 7.4.5).</summary>
    private Bitmap Halftone(Segment segment, long width, long height)
    {
        byte[] data = segment.Data;
        if (data.Length < 38)
        {
            throw CutOff();
        }
        int flags = data[17];
        long across = UInt32(data, 18);
        long down = UInt32(data, 22);
        long left = Int32(data, 26);
        long top = Int32(data, 30);
        long stepX = UInt16(data, 34);
        long stepY = UInt16(data, 36);
        Bitmap[] patterns = Referred<Bitmap[]>(segment).FirstOrDefault()
            ?? throw new PdfSyntaxException("the JBIG2 data has a halftone without patterns");
        Allow(width, height);
        var region = new Bitmap((int)width, (int)height, flags >> 7);
        Allow(across, down);
        int columns = (int)across;
        int rows = (int)down;
        int high = patterns[0].Height;
        int wide = patterns[0].Width;
        Spend(across * down * ((long)wide * high + Item));
        (long X, long Y) Place(int m, int n) =>
            ((left + m * stepY + n * stepX) >> 8, (top + m * stepX - n * stepY) >> 8);

        Bitmap? skip = null;
        if ((flags & 8) != 0)
        {
            skip = new Bitmap(columns, rows);
            for (int m = 0; m < rows; m++)
            {
                for (int n = 0; n < columns; n++)
                {
                    var (x, y) = Place(m, n);
                    skip.Pixels[m * columns + n] =
                        (byte)(x + wide <= 0 || x >= width || y + high <= 0 || y >= height ? 1 : 0);
                }
            }
        }
        // the patterns' numbers, a bitmap for each bit, in Gray code (annex C)
        int template = flags >> 1 & 3;
        var adaptive = new[] { (template <= 1 ? 3 : 2, -1), (-3, -1), (2, -2), (-2, -2) }[..(template == 0 ? 4 : 1)];
        var contexts = new byte[Contexts[template]];
        int rest = 38;
        var decoder = new Mq(data, 38, data.Length);
        var values = new int[checked(columns * rows)];
        Bitmap? previous = null;
        for (int bit = BitLength(patterns.Length - 1); bit > 0; bit--)
        {
            Bitmap plane;
            if ((flags & 1) != 0)
            {
                (plane, rest) = Mmr(data, rest, data.Length, across, down);
            }
            else
            {
                plane = Generic(decoder, contexts, across, down, template, false, adaptive, skip);
            }
            if (previous is not null)
            {
                plane.Draw(previous, 0, 0, Xor);
            }
            previous = plane;
            for (int i = 0; i < values.Length; i++)
            {
                values[i] = values[i] << 1 | plane.Pixels[i];
            }
        }
        for (int m = 0; m < rows; m++)
        {
            for (int n = 0; n < columns; n++)
            {
                var (x, y) = Place(m, n);
                region.Draw(patterns[Math.Min(values[m * columns + n], patterns.Length - 1)], x, y, flags >> 4 & 7);
            }
        }
        return region;
    }

    // -- the page

    private void Run(IEnumerable<Segment> segments)
    {
        foreach (Segment segment in segments)
        {
            byte[] data = segment.Data;
            switch (segment.Kind)
            {
                case 0:
                    _results[segment.Number] = DecodeSymbols(segment);
                    break;
                case 16:
                    _results[segment.Number] = Patterns(segment);
                    break;
                case 53:
                    Huffman table = CustomTable(data);
                    _results[segment.Number] = table;
                    Spend(4L * Item * table.Count);
                    break;
                case 48:
                    if (_page is not null)
                    {
                        throw new PdfSyntaxException("the JBIG2 image has two pages");
                    }
                    if (data.Length < 19)
                    {
                        throw CutOff();
                    }
                    long width = UInt32(data, 0);
                    long height = UInt32(data, 4);
                    _background = data[16] >> 2 & 1;
                    _growing = height == Unknown;
                    height = _growing ? 0 : height;
                    AllowPage(width, height);
                    Allow(width, height);
                    _page = new Bitmap((int)width, (int)height, _background);
                    break;
                case 50:
                    if (_growing && data.Length >= 4)
                    {
                        Grow(UInt32(data, 0) + 1);
                    }
                    break;
                case 4 or 6 or 7 or 20 or 22 or 23 or 36 or 38 or 39 or 40 or 42 or 43:
                    Region(segment);
                    break;
            }
        }
    }

    private void AllowPage(long width, long height)
    {
        if (height > 0 && (width + 7) / 8 > _maxSize / height)
        {
            throw new PdfSyntaxException($"the decoded data is larger than {_maxSize} bytes");
        }
    }

    private void Grow(long height)
    {
        Bitmap page = _page!;
        if (height > page.Height)
        {
            AllowPage(page.Width, height);
            Allow(page.Width, height - page.Height);
            int before = page.Pixels.Length;
            Array.Resize(ref page.Pixels, checked(page.Width * (int)height));
            Array.Fill(page.Pixels, (byte)_background, before, page.Pixels.Length - before);
            page.Height = (int)height;
        }
    }

    private void Region(Segment segment)
    {
        byte[] data = segment.Data;
        int kind = segment.Kind;
        if (data.Length < 17)
        {
            throw CutOff();
        }
        long width = UInt32(data, 0);
        long height = UInt32(data, 4);
        int x = Int32(data, 8);
        int y = Int32(data, 12);
        int combine = data[16] & 7;
        if (combine > Replace)
        {
            throw new PdfSyntaxException("the JBIG2 data has an unknown operator");
        }
        Bitmap region = kind < 16 ? TextRegion(segment, width, height)
            : kind < 32 ? Halftone(segment, width, height)
            : kind < 40 ? GenericRegion(segment, width, height) : RefinementRegion(segment, width, height, x, y);
        if ((kind & 3) == 0) // an intermediate region, for another segment to refine
        {
            _results[segment.Number] = region;
            return;
        }
        if (_page is null)
        {
            throw new PdfSyntaxException("the JBIG2 image has no page");
        }
        if (_growing)
        {
            Grow(y + height);
        }
        _page.Draw(region, x, y, combine);
    }

    /// <summary>The places of adaptive pixels. They come before the current pixel.</summary>
    private static (int X, int Y)[] Adaptive(byte[] data, int at, int count)
    {
        if (data.Length < at + 2 * count)
        {
            throw CutOff();
        }
        return Enumerable.Range(0, count).Select(i => ((int)(sbyte)data[at + 2 * i], (int)(sbyte)data[at + 2 * i + 1])).ToArray();
    }

    /// <summary>The standard table chosen, or the next custom one.</summary>
    private static Huffman Choose(int choice, List<Huffman> custom, params int[] usual)
    {
        if (choice < usual.Length)
        {
            return Standard(usual[choice]);
        }
        if (custom.Count == 0)
        {
            throw new PdfSyntaxException("a JBIG2 Huffman table is missing");
        }
        Huffman table = custom[0];
        custom.RemoveAt(0);
        return table;
    }

    /// <summary>The codes for symbols, whose lengths are themselves coded (7.4.3.1.7).</summary>
    private static Huffman SymbolCodes(Bits bits, int count)
    {
        var lines = new List<Line>();
        for (int i = 0; i < 35; i++)
        {
            lines.Add(new Line(i, bits.Read(4), 0));
        }
        var lengths = new Huffman(lines);
        var output = new List<Line>();
        while (output.Count < count)
        {
            long value = lengths.Read(bits)!.Value;
            if (value < 32)
            {
                output.Add(new Line(output.Count, value, 0));
                continue;
            }
            if (value == 32 && output.Count == 0)
            {
                throw new PdfSyntaxException("the JBIG2 data repeats a code length before the first");
            }
            long length = value == 32 ? output[^1].Length : 0;
            for (long n = value == 32 ? bits.Read(2) + 3 : value == 33 ? bits.Read(3) + 3 : bits.Read(7) + 11; n > 0; n--)
            {
                output.Add(new Line(output.Count, length, 0));
            }
        }
        if (output.Count > count)
        {
            throw new PdfSyntaxException("the JBIG2 data has too many code lengths");
        }
        bits.Align();
        return new Huffman(output);
    }

    /// <summary>The segments (7.2), each header followed by its data.</summary>
    private static List<Segment> Segments(byte[] data)
    {
        var output = new List<Segment>();
        int at = 0;
        while (at + 11 <= data.Length)
        {
            long number = UInt32(data, at);
            int kind = data[at + 4] & 63;
            bool large = (data[at + 4] & 0x40) != 0;
            long count = data[at + 5] >> 5;
            long next = at + 6;
            if (count == 7)
            {
                count = UInt32(data, at + 5) & 0x1FFFFFFF;
                next += 3 + (count + 8) / 8;
            }
            int size = number <= 256 ? 1 : number <= 65536 ? 2 : 4;
            long end = next + count * size;
            if (end + (large ? 8 : 5) > data.Length)
            {
                throw CutOff();
            }
            if (output.Count == MaxSegments)
            {
                throw new PdfSyntaxException("the JBIG2 data has too many segments");
            }
            var refers = new long[count];
            at = (int)next;
            for (int i = 0; i < refers.Length; i++)
            {
                for (int k = 0; k < size; k++)
                {
                    refers[i] = refers[i] << 8 | data[at++];
                }
            }
            at += large ? 4 : 1;
            long length = UInt32(data, at);
            at += 4;
            if (length == Unknown && kind is (38 or 39))
            {
                // a generic region that says at its end how high it is (7.2.7)
                bool mmr = data.Length > at + 17 && (data[at + 17] & 1) != 0;
                ReadOnlySpan<byte> mark = mmr ? new byte[] { 0, 0 } : new byte[] { 0xFF, 0xAC };
                int found = at + 18 <= data.Length ? data.AsSpan(at + 18).IndexOf(mark) : -1;
                if (found < 0 || at + 18 + found + 6 > data.Length)
                {
                    throw CutOff();
                }
                found += at + 18;
                byte[] own = data[at..(found + 2)];
                Array.Copy(data, found + 2, own, 4, 4);
                output.Add(new Segment(number, kind, refers, own));
                at = found + 6;
                continue;
            }
            int stop = (int)Math.Min(at + length, data.Length); // of the last maybe a part
            output.Add(new Segment(number, kind, refers, data[at..stop]));
            at = stop;
        }
        return output;
    }

    /// <summary>The width and height of the page.</summary>
    internal static (long Width, long Height) Size(byte[] data)
    {
        long width = -1;
        long height = -1;
        long last = 0;
        foreach (Segment segment in Segments(data))
        {
            if (segment.Kind == 48 && width < 0)
            {
                if (segment.Data.Length < 19)
                {
                    throw CutOff();
                }
                width = UInt32(segment.Data, 0);
                height = UInt32(segment.Data, 4);
            }
            else if (segment.Kind == 50 && segment.Data.Length >= 4)
            {
                last = Math.Max(last, UInt32(segment.Data, 0) + 1);
            }
        }
        if (width < 0)
        {
            throw new PdfSyntaxException("the JBIG2 image has no page");
        }
        return (width, height == Unknown ? last : height); // the ends of its stripes tell
    }

    /// <summary>What the segments of a JBIG2Globals stream define, for all the images that use them.</summary>
    internal sealed class Shared
    {
        internal readonly Dictionary<long, object> Results;
        internal readonly long Work;
        internal readonly byte[]? Data; // the stream itself if it has a page, which each image then goes on with

        internal Shared(byte[] data, int maxSize)
        {
            var decoder = new Jbig2(maxSize);
            decoder.Run(Segments(data));
            Results = decoder._results;
            Work = decoder._work;
            Data = decoder._page is not null ? data : null;
        }
    }

    /// <summary>The page, one bit a pixel, rows padded to bytes; black is 0, as in PDF.</summary>
    internal static byte[] Decode(byte[] data, Shared? shared, int maxSize)
    {
        var decoder = new Jbig2(maxSize);
        if (shared?.Data is not null)
        {
            decoder.Run(Segments(shared.Data));
        }
        else if (shared is not null)
        {
            decoder._shared = shared.Results;
            decoder._work = shared.Work;
        }
        decoder.Run(Segments(data));
        Bitmap page = decoder._page ?? throw new PdfSyntaxException("the JBIG2 image has no page");
        int size = (page.Width + 7) / 8;
        var output = new byte[size * page.Height];
        for (int y = 0; y < page.Height; y++)
        {
            for (int x = 0; x < page.Width; x++)
            {
                if (page.Pixels[y * page.Width + x] == 0)
                {
                    output[y * size + x / 8] |= (byte)(0x80 >> x % 8);
                }
            }
        }
        return output;
    }
}
