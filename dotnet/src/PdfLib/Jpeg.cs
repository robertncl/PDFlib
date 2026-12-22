namespace PdfLib;

/// <summary>Decoding of JPEG images (ITU-T T.81), for the DCTDecode filter (7.4.8).</summary>
/// <remarks>
/// Baseline, extended sequential and progressive images with Huffman coding and 8 bits a sample. The
/// arithmetic is all in integers, so every language gives the same pixels. Damage inside the image data
/// ends the decoding at the next restart marker, or for the scan; what was not decoded is gray.
/// </remarks>
internal static class Jpeg
{
    /// <summary>The place in a block of each coefficient in zigzag order (T.81, figure 5).</summary>
    private static readonly int[] Zigzag =
    {
        0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21,
        28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61,
        54, 47, 55, 62, 63,
    };

    private const int MaxScans = 100;
    private const int MaxRefinements = 30; // of each block
    private const long PixelsPerByte = 1024; // twice what a byte can hold: a bit for each 64 of them

    private sealed class Component
    {
        internal int Number, H, V, Table;
        internal int[]? Quantization;
        internal int Width, Height; // samples
        internal int Across, Down; // blocks that hold samples
        internal int Stride, Rows; // blocks, with those that fill the last MCUs
        internal byte[] Plane = Array.Empty<byte>();
        internal short[] Coefficients = Array.Empty<short>(); // of a progressive image
        internal int Dc; // the last DC coefficient
        internal int Refinements; // scans that refine it
        internal int[] DcTable = Array.Empty<int>(), AcTable = Array.Empty<int>();
    }

    private sealed class Frame
    {
        internal readonly bool Progressive;
        internal readonly int Width, Height;
        internal readonly List<Component> Components = new();
        internal readonly int H, V;
        internal readonly int Across, Down; // MCUs

        internal Frame(byte[] data, int position, int end, bool progressive)
        {
            if (end - position < 6)
            {
                throw new PdfSyntaxException("the JPEG frame header is too short");
            }
            if (data[position] != 8)
            {
                throw new PdfUnsupportedException($"{data[position]}-bit JPEG images are not supported");
            }
            Progressive = progressive;
            Height = U16(data, position + 1);
            Width = U16(data, position + 3);
            int count = data[position + 5];
            if (Width == 0 || Height == 0)
            {
                throw new PdfUnsupportedException("a JPEG image without its size in the frame header is not supported");
            }
            if (count is < 1 or > 4 || end - position < 6 + 3 * count)
            {
                throw new PdfSyntaxException("the JPEG frame header is damaged");
            }
            for (int i = position + 6; i < position + 6 + 3 * count; i += 3)
            {
                int h = data[i + 1] >> 4, v = data[i + 1] & 15;
                if (h is < 1 or > 4 || v is < 1 or > 4 || data[i + 2] > 3)
                {
                    throw new PdfSyntaxException("the JPEG frame header is damaged");
                }
                Components.Add(new Component { Number = data[i], H = h, V = v, Table = data[i + 2] });
                H = Math.Max(H, h);
                V = Math.Max(V, v);
            }
            Across = DivideUp(Width, 8 * H);
            Down = DivideUp(Height, 8 * V);
            foreach (Component c in Components)
            {
                c.Width = DivideUp(Width * c.H, H);
                c.Height = DivideUp(Height * c.V, V);
                c.Across = DivideUp(c.Width, 8);
                c.Down = DivideUp(c.Height, 8);
                c.Stride = Across * c.H;
                c.Rows = Down * c.V;
            }
        }

        internal void Allocate()
        {
            foreach (Component c in Components)
            {
                long size = 64L * c.Stride * c.Rows;
                if (size > int.MaxValue - 64)
                {
                    throw new PdfSyntaxException("the JPEG image is too large");
                }
                c.Plane = new byte[size];
                Array.Fill(c.Plane, (byte)128);
                if (Progressive)
                {
                    c.Coefficients = new short[size];
                }
            }
        }
    }

    /// <summary>
    /// The next bits of an interval's data. Past its end there are zeros: a block that ends past the
    /// end, or a code that does not exist, ends the interval.
    /// </summary>
    private sealed class Bits
    {
        private readonly byte[] _data;
        private ulong _bits;
        private int _left;
        private int _position;

        internal Bits(byte[] data) => _data = data;

        private void Fill()
        {
            while (_left <= 48)
            {
                _bits = _bits << 8 | (_position < _data.Length ? _data[_position] : (byte)0);
                _position++;
                _left += 8;
            }
        }

        /// <summary>The length and value of the next code, and past it: length &lt;&lt; 8 | value; 0 if there is none.</summary>
        internal int Code(int[] table)
        {
            if (_left < 32)
            {
                Fill();
            }
            int code = table[(int)(_bits >> (_left - 16)) & 0xFFFF];
            _left -= code >> 8;
            return code;
        }

        internal int Take(int count)
        {
            if (_left < count)
            {
                Fill();
            }
            _left -= count;
            return (int)(_bits >> _left) & ((1 << count) - 1);
        }

        /// <summary>A number of <paramref name="size"/> bits, at least 1 (T.81, F.2.2.1).</summary>
        internal int Number(int size)
        {
            int value = Take(size);
            return value >> (size - 1) == 0 ? value - (1 << size) + 1 : value;
        }

        internal bool Over => 8L * _position - _left > 8L * _data.Length;
    }

    private static int U16(byte[] data, int at) => data[at] << 8 | data[at + 1];

    private static int DivideUp(int a, int b) => (a + b - 1) / b;

    /// <summary>The marker segments, with the start and end of what follows their length.</summary>
    private static IEnumerable<(int Marker, int Start, int End)> Segments(byte[] data)
    {
        if (data.Length < 2 || data[0] != 0xFF || data[1] != 0xD8)
        {
            throw new PdfSyntaxException("not a JPEG image");
        }
        int position = 2;
        while (true)
        {
            while (position < data.Length && data[position] != 0xFF)
            {
                position++;
            }
            if (position + 1 >= data.Length)
            {
                yield break;
            }
            int marker = data[position + 1];
            if (marker == 0xFF) // fill
            {
                position++;
                continue;
            }
            position += 2;
            if (marker == 0xD9) // end of image
            {
                yield break;
            }
            if (marker is <= 1 or >= 0xD0 and <= 0xD8)
            {
                continue; // stuffing after damage or an image's data, or a marker without a length
            }
            if (position + 2 > data.Length)
            {
                yield break;
            }
            int length = U16(data, position);
            if (length < 2 || length > data.Length - position)
            {
                throw new PdfSyntaxException("a JPEG segment is cut off");
            }
            yield return (marker, position + 2, position + length);
            position += length;
        }
    }

    /// <summary>The frame if the marker starts one.</summary>
    private static Frame? FrameOf(byte[] data, int marker, int start, int end)
    {
        if (marker is < 0xC0 or > 0xCF or 0xC4 or 0xC8 or 0xCC)
        {
            return null;
        }
        if (marker > 0xC2)
        {
            throw new PdfUnsupportedException("lossless, hierarchical and arithmetic-coded JPEG images are not supported");
        }
        return new Frame(data, start, end, marker == 0xC2);
    }

    /// <summary>The width, height and number of components.</summary>
    internal static (int Width, int Height, int Components) Size(byte[] data)
    {
        foreach (var (marker, start, end) in Segments(data))
        {
            if (FrameOf(data, marker, start, end) is Frame frame)
            {
                return (frame.Width, frame.Height, frame.Components.Count);
            }
        }
        throw new PdfSyntaxException("the JPEG image has no frame header");
    }

    /// <summary>The samples: 8 bits each, the components of a pixel together.</summary>
    /// <param name="data">The JPEG image.</param>
    /// <param name="colorTransform">The ColorTransform of the filter's parameters, null if not given.</param>
    /// <param name="maxSize">The most bytes to return.</param>
    internal static byte[] Decode(byte[] data, int? colorTransform, long maxSize)
    {
        var quantization = new Dictionary<int, int[]>();
        var huffman = new Dictionary<int, int>(); // where each table is: built when used
        var built = new Dictionary<int, int[]>();
        int? adobe = null;
        bool jfif = false;
        Frame? frame = null;
        int interval = 0, scans = 0;
        foreach (var (marker, from, end) in Segments(data))
        {
            int start = from;
            switch (marker)
            {
                case 0xDB:
                    while (start < end)
                    {
                        bool wide = data[start] >> 4 != 0;
                        int last = start + (wide ? 129 : 65);
                        if (last > end)
                        {
                            throw new PdfSyntaxException("a JPEG quantization table is cut off");
                        }
                        var table = new int[64];
                        for (int i = 0; i < 64; i++)
                        {
                            table[i] = wide ? U16(data, start + 1 + 2 * i) : data[start + 1 + i];
                        }
                        quantization[data[start] & 15] = table;
                        start = last;
                    }
                    break;
                case 0xC4:
                    while (start < end)
                    {
                        int last = start + 17;
                        for (int i = start + 1; i < Math.Min(start + 17, end); i++)
                        {
                            last += data[i];
                        }
                        if (last > end)
                        {
                            throw new PdfSyntaxException("a JPEG Huffman table is cut off");
                        }
                        huffman[data[start]] = start + 1;
                        start = last;
                    }
                    break;
                case 0xDD:
                    if (end - start >= 2)
                    {
                        interval = U16(data, start);
                    }
                    break;
                case 0xEE:
                    if (end - start >= 12 && data.AsSpan(start, 5).SequenceEqual("Adobe"u8))
                    {
                        adobe = data[start + 11];
                    }
                    break;
                case 0xE0:
                    jfif |= end - start >= 5 && data.AsSpan(start, 5).SequenceEqual("JFIF\0"u8);
                    break;
                case 0xDA:
                    if (frame is null)
                    {
                        throw new PdfSyntaxException("the JPEG image has no frame header");
                    }
                    if (++scans > MaxScans)
                    {
                        throw new PdfSyntaxException("the JPEG image has too many scans");
                    }
                    Scan(frame, data, start, end, quantization, huffman, built, interval);
                    break;
                default:
                    if (FrameOf(data, marker, start, end) is not Frame found)
                    {
                        break;
                    }
                    if (frame is not null)
                    {
                        throw new PdfSyntaxException("the JPEG image has two frames");
                    }
                    frame = found;
                    if ((long)frame.Width * frame.Height * frame.Components.Count > maxSize)
                    {
                        throw new PdfSyntaxException($"the decoded data is larger than {maxSize} bytes");
                    }
                    if ((long)frame.Width * frame.Height > PixelsPerByte * data.Length + (1 << 20))
                    {
                        throw new PdfSyntaxException("the JPEG image has too little data for its size");
                    }
                    frame.Allocate();
                    break;
            }
        }
        if (frame is null || scans == 0)
        {
            throw new PdfSyntaxException("the JPEG image has no data");
        }
        if (frame.Progressive)
        {
            frame.Components.ForEach(Reconstruct);
        }
        return Pixels(frame, adobe, jfif, colorTransform);
    }

    /// <summary>For each 16 bits, the length and value of the code they start with: length &lt;&lt; 8 | value, or 0.</summary>
    private static int[] Huffman(byte[] data, int start)
    {
        var output = new int[65536];
        int filled = 0;
        int value = start + 16;
        for (int length = 1; length <= 16; length++)
        {
            for (int i = data[start + length - 1]; i > 0; i--)
            {
                int count = 1 << (16 - length);
                if (filled + count > 65536)
                {
                    throw new PdfSyntaxException("a JPEG Huffman table has too many codes");
                }
                Array.Fill(output, length << 8 | data[value++], filled, count);
                filled += count;
            }
        }
        return output;
    }

    private static void Scan(Frame frame, byte[] data, int start, int end, Dictionary<int, int[]> quantization,
        Dictionary<int, int> huffman, Dictionary<int, int[]> built, int interval)
    {
        int count = start < end ? data[start] : 0;
        if (count is < 1 or > 4 || end - start < 4 + 2 * count)
        {
            throw new PdfSyntaxException("a JPEG scan header is damaged");
        }
        int first = data[start + 1 + 2 * count], last = data[start + 2 + 2 * count];
        int high = data[start + 3 + 2 * count] >> 4, low = data[start + 3 + 2 * count] & 15;
        if (!frame.Progressive)
        {
            (first, last, high, low) = (0, 63, 0, 0);
        }
        else if (first > last || last > 63 || low > 13 || first == 0 && last != 0 || first > 0 && count > 1)
        {
            throw new PdfSyntaxException("a JPEG scan header is damaged");
        }
        var components = new List<Component>();
        for (int i = start + 1; i < start + 1 + 2 * count; i += 2)
        {
            Component? c = frame.Components.Find(x => x.Number == data[i]);
            if (c is null || components.Contains(c))
            {
                throw new PdfSyntaxException("a JPEG scan has an unknown component");
            }
            if (c.Quantization is null && !quantization.TryGetValue(c.Table, out c.Quantization))
            {
                throw new PdfSyntaxException("a JPEG quantization table is missing");
            }
            for (int ac = 0; ac < 2; ac++)
            {
                if (first > 0 && ac == 0 || last == 0 && ac == 1 || first == 0 && high > 0)
                {
                    continue; // not used by this scan
                }
                if (!huffman.TryGetValue(ac == 0 ? data[i + 1] >> 4 : 16 | data[i + 1] & 15, out int place))
                {
                    throw new PdfSyntaxException("a JPEG Huffman table is missing");
                }
                if (!built.TryGetValue(place, out int[]? table))
                {
                    built[place] = table = Huffman(data, place);
                }
                if (ac == 1)
                {
                    c.AcTable = table;
                }
                else
                {
                    c.DcTable = table;
                }
            }
            components.Add(c);
        }

        // One component is not interleaved: an MCU is a block, and there are none just to fill MCUs.
        bool single = count == 1;
        Component only = components[0];
        int across = single ? only.Across : frame.Across;
        int total = across * (single ? only.Down : frame.Down);
        bool refined = first > 0 && high > 0;
        if (refined && ++only.Refinements > MaxRefinements)
        {
            throw new PdfSyntaxException("the JPEG image has too many scans");
        }
        int mcu = 0;
        int position = end;
        while (mcu < total)
        {
            int stop = position;
            while (stop + 1 < data.Length && (data[stop] != 0xFF || data[stop + 1] is 0 or 0xFF))
            {
                stop += data[stop] == 0xFF && data[stop + 1] == 0 ? 2 : 1;
            }
            bool more = stop + 1 < data.Length && (data[stop + 1] & 0xF8) == 0xD0;
            var bits = new Bits(Unstuffed(data, position, stop + 1 < data.Length ? stop : data.Length));
            int until = interval > 0 ? Math.Min(total, mcu + interval) : total;
            if (refined)
            {
                Refine(only, bits, mcu, until, first, last, low);
            }
            else if (first > 0)
            {
                Progress(only, bits, mcu, until, first, last, low);
            }
            else
            {
                Blocks(frame.Progressive, components, bits, mcu, until, across, high, low);
            }
            mcu = until;
            if (!more)
            {
                break;
            }
            position = stop + 2;
        }
    }

    /// <summary>The data between markers, without the zeros stuffed after FF.</summary>
    private static byte[] Unstuffed(byte[] data, int start, int end)
    {
        var output = new MemoryStream(Math.Max(end - start, 0));
        int from = start;
        for (int i = start; i + 1 < end; i++)
        {
            if (data[i] == 0xFF && data[i + 1] == 0)
            {
                output.Write(data, from, i + 1 - from);
                from = i + 2;
                i++;
            }
        }
        if (from < end)
        {
            output.Write(data, from, end - from);
        }
        return output.ToArray();
    }

    /// <summary>The blocks of a sequential scan, or the DC coefficients of a progressive one.</summary>
    private static void Blocks(bool progressive, List<Component> components, Bits bits, int mcu, int stop, int across,
        int high, int low)
    {
        components.ForEach(c => c.Dc = 0);
        var block = new int[64];
        bool single = components.Count == 1;
        for (; mcu < stop; mcu++)
        {
            int row = mcu / across, column = mcu % across;
            foreach (Component c in components)
            {
                int h = single ? 1 : c.H, v = single ? 1 : c.V;
                for (int i = 0; i < h * v; i++)
                {
                    int down = row * v + i / h, right = column * h + i % h;
                    bool done = !progressive ? Sequential(c, bits, block, down, right)
                        : DcOnly(c, bits, (down * c.Stride + right) * 64, high, low);
                    if (!done)
                    {
                        return;
                    }
                }
            }
        }
    }

    private static bool Sequential(Component c, Bits bits, int[] block, int down, int right)
    {
        Array.Clear(block);
        int[] quantization = c.Quantization!;
        int code = bits.Code(c.DcTable);
        int size = code & 255;
        if (code == 0 || size > 15)
        {
            return false;
        }
        if (size > 0)
        {
            c.Dc = unchecked((short)(c.Dc + bits.Number(size)));
        }
        block[0] = unchecked(c.Dc * quantization[0]);
        for (int k = 1; k < 64;)
        {
            code = bits.Code(c.AcTable);
            if (code == 0)
            {
                return false;
            }
            size = code & 15;
            int zeros = code >> 4 & 15;
            if (size > 0)
            {
                k += zeros;
                int value = bits.Number(size);
                if (k > 63)
                {
                    return false;
                }
                block[Zigzag[k]] = unchecked(value * quantization[k]);
                k++;
            }
            else if (zeros == 15)
            {
                k += 16;
            }
            else
            {
                break;
            }
        }
        if (bits.Over)
        {
            return false;
        }
        Inverse(block, c.Plane, down * 64 * c.Stride + right * 8, 8 * c.Stride);
        return true;
    }

    private static bool DcOnly(Component c, Bits bits, int at, int high, int low)
    {
        if (high > 0) // one more bit
        {
            int bit = bits.Take(1);
            if (bits.Over)
            {
                return false;
            }
            c.Coefficients[at] |= (short)(bit << low);
            return true;
        }
        int code = bits.Code(c.DcTable);
        int size = code & 255;
        if (code == 0 || size > 15)
        {
            return false;
        }
        int difference = size > 0 ? bits.Number(size) : 0;
        if (bits.Over)
        {
            return false;
        }
        c.Dc = unchecked((short)(c.Dc + difference));
        c.Coefficients[at] = unchecked((short)(c.Dc << low));
        return true;
    }

    /// <summary>The first scan of some AC coefficients (T.81, G.1.2.2).</summary>
    private static void Progress(Component c, Bits bits, int block, int stop, int first, int last, int low)
    {
        while (block < stop)
        {
            int at = (block / c.Across * c.Stride + block % c.Across) * 64;
            int run = 1; // blocks done after this
            for (int k = first; k <= last;)
            {
                int code = bits.Code(c.AcTable);
                if (code == 0)
                {
                    return;
                }
                int size = code & 15, zeros = code >> 4 & 15;
                if (size > 0)
                {
                    k += zeros;
                    int value = bits.Number(size);
                    if (k > last)
                    {
                        return;
                    }
                    c.Coefficients[at + Zigzag[k]] = unchecked((short)(value << low));
                    k++;
                }
                else if (zeros == 15)
                {
                    k += 16;
                }
                else // the end of this block, and of so many more
                {
                    run = (1 << zeros) + bits.Take(zeros);
                    break;
                }
            }
            if (bits.Over)
            {
                return;
            }
            block += run;
        }
    }

    /// <summary>One more bit of some AC coefficients (T.81, G.1.2.3).</summary>
    private static void Refine(Component c, Bits bits, int block, int stop, int first, int last, int low)
    {
        int one = 1 << low;
        int run = 0; // blocks, with this one, that have no new coefficients
        for (; block < stop; block++)
        {
            int at = (block / c.Across * c.Stride + block % c.Across) * 64;
            for (int k = first; k <= last;)
            {
                int zeros = 64, value = 0; // how many zeros to pass, and what to put in the next
                if (run == 0)
                {
                    int code = bits.Code(c.AcTable);
                    if (code == 0)
                    {
                        return;
                    }
                    zeros = code >> 4 & 15;
                    if ((code & 15) != 0)
                    {
                        value = bits.Take(1) != 0 ? one : -one;
                    }
                    else if (zeros < 15)
                    {
                        run = (1 << zeros) + bits.Take(zeros);
                        zeros = 64;
                    }
                }
                while (k <= last)
                {
                    int i = at + Zigzag[k++];
                    int old = c.Coefficients[i];
                    if (old != 0)
                    {
                        if (bits.Take(1) != 0 && (Math.Abs(old) & one) == 0)
                        {
                            c.Coefficients[i] = unchecked((short)(old > 0 ? old + one : old - one));
                        }
                    }
                    else if (zeros-- == 0)
                    {
                        if (value != 0)
                        {
                            c.Coefficients[i] = (short)value;
                        }
                        break;
                    }
                }
            }
            if (run > 0)
            {
                run--;
            }
            if (bits.Over)
            {
                return;
            }
        }
    }

    private static void Reconstruct(Component c)
    {
        if (c.Quantization is null) // no scan has it
        {
            return;
        }
        var factors = new int[64];
        for (int k = 0; k < 64; k++)
        {
            factors[Zigzag[k]] = c.Quantization[k];
        }
        var block = new int[64];
        for (int row = 0; row < c.Down; row++)
        {
            for (int column = 0; column < c.Across; column++)
            {
                int at = (row * c.Stride + column) * 64;
                for (int i = 0; i < 64; i++)
                {
                    block[i] = unchecked(c.Coefficients[at + i] * factors[i]);
                }
                Inverse(block, c.Plane, row * 64 * c.Stride + column * 8, 8 * c.Stride);
            }
        }
    }

    private static byte Clamp(long value) => (byte)(value < 0 ? 0 : value > 255 ? 255 : value);

    /// <summary>
    /// The inverse DCT (T.81, A.3.3): columns, then rows, each as sums and differences of the even and
    /// odd coefficients. The factors are sqrt(2) cos(k pi / 16) in 13 bits; there are 2 more bits
    /// between the two passes.
    /// </summary>
    private static void Inverse(int[] block, byte[] plane, int at, int stride)
    {
        if (block.AsSpan(1).IndexOfAnyExcept(0) < 0)
        {
            byte value = Clamp((((long)block[0] + 4) >> 3) + 128);
            for (int i = 0; i < 8; i++)
            {
                plane.AsSpan(at + i * stride, 8).Fill(value);
            }
            return;
        }
        Span<long> work = stackalloc long[64];
        for (int i = 0; i < 8; i++)
        {
            Pass(block[i], block[8 + i], block[16 + i], block[24 + i], block[32 + i], block[40 + i], block[48 + i],
                block[56 + i], 1024, 11, work[i..], 8);
        }
        Span<long> line = stackalloc long[8];
        for (int i = 0; i < 64; i += 8)
        {
            Pass(work[i], work[i + 1], work[i + 2], work[i + 3], work[i + 4], work[i + 5], work[i + 6], work[i + 7],
                33685504, 18, line, 1); // rounding, and 128 to add to each sample
            for (int k = 0; k < 8; k++)
            {
                plane[at + k] = Clamp(line[k]);
            }
            at += stride;
        }
    }

    private static void Pass(long x0, long x1, long x2, long x3, long x4, long x5, long x6, long x7, long round, int shift,
        Span<long> output, int step)
    {
        long a = ((x0 + x4) << 13) + round, b = ((x0 - x4) << 13) + round;
        long c = 10703 * x2 + 4433 * x6, d = 4433 * x2 - 10703 * x6;
        long o0 = 11363 * x1 + 9633 * x3 + 6436 * x5 + 2260 * x7;
        long o1 = 9633 * x1 - 2260 * x3 - 11363 * x5 - 6436 * x7;
        long o2 = 6436 * x1 - 11363 * x3 + 2260 * x5 + 9633 * x7;
        long o3 = 2260 * x1 - 6436 * x3 + 9633 * x5 - 11363 * x7;
        output[7 * step] = (a + c - o0) >> shift;
        output[0] = (a + c + o0) >> shift;
        output[step] = (b + d + o1) >> shift;
        output[2 * step] = (b - d + o2) >> shift;
        output[3 * step] = (a - c + o3) >> shift;
        output[4 * step] = (a - c - o3) >> shift;
        output[5 * step] = (b - d - o2) >> shift;
        output[6 * step] = (b + d - o1) >> shift;
    }

    // -- from components to pixels

    /// <summary>
    /// A row of the image from the component's samples. Those at half the resolution are interpolated,
    /// 3 parts of the nearer sample and 1 of the next; others are repeated.
    /// </summary>
    private static void Row(Component c, Frame frame, int y, int[] output)
    {
        bool twice = frame.H == 2 * c.H;
        bool both = frame.V == 2 * c.V && (twice || frame.H == c.H);
        byte[] plane = c.Plane;
        int line = (both ? y >> 1 : y * c.V / frame.V) * 8 * c.Stride;
        int next = Math.Min(Math.Max((y >> 1) + ((y & 1) != 0 ? 1 : -1), 0), c.Height - 1) * 8 * c.Stride;
        if (twice && (both || frame.V == c.V))
        {
            int shift = both ? 4 : 2;
            for (int x = 0; x < output.Length; x++)
            {
                int near = x >> 1;
                int other = Math.Min(Math.Max(near + ((x & 1) != 0 ? 1 : -1), 0), c.Width - 1);
                int a = plane[line + near], b = plane[line + other];
                if (both)
                {
                    a = 3 * a + plane[next + near];
                    b = 3 * b + plane[next + other];
                }
                output[x] = (3 * a + b + (both ? 8 - (x & 1) : 1 + (x & 1))) >> shift;
            }
        }
        else if (both)
        {
            for (int x = 0; x < output.Length; x++)
            {
                output[x] = (3 * plane[line + x] + plane[next + x] + 1 + (y & 1)) >> 2;
            }
        }
        else
        {
            for (int x = 0; x < output.Length; x++)
            {
                output[x] = plane[line + x * c.H / frame.H];
            }
        }
    }

    private static byte[] Pixels(Frame frame, int? adobe, bool jfif, int? colorTransform)
    {
        List<Component> components = frame.Components;
        int count = components.Count;
        bool transform = count switch
        {
            // YCbCr, unless the Adobe marker, the parameters or the components' names say RGB
            3 => adobe is int a ? a != 0 : colorTransform is int t ? t != 0
                : jfif || components[0].Number != 'R' || components[1].Number != 'G' || components[2].Number != 'B',
            4 => adobe is int b ? b == 2 : colorTransform == 1, // YCCK, if they say so
            _ => false,
        };
        var output = new byte[frame.Width * frame.Height * count];
        int[][] rows = components.Select(_ => new int[frame.Width]).ToArray();
        int at = 0;
        for (int y = 0; y < frame.Height; y++)
        {
            for (int i = 0; i < count; i++)
            {
                Row(components[i], frame, y, rows[i]);
            }
            for (int x = 0; x < frame.Width; x++)
            {
                if (transform)
                {
                    int luma = rows[0][x], cb = rows[1][x] - 128, cr = rows[2][x] - 128;
                    int complement = count == 4 ? 0xFF : 0; // what comes out for CMYK is the complement
                    output[at] = (byte)(Clamp(luma + ((91881 * cr + 32768) >> 16)) ^ complement);
                    output[at + 1] = (byte)(Clamp(luma + ((-22554 * cb - 46802 * cr + 32768) >> 16)) ^ complement);
                    output[at + 2] = (byte)(Clamp(luma + ((116130 * cb + 32768) >> 16)) ^ complement);
                    if (count == 4)
                    {
                        output[at + 3] = (byte)rows[3][x];
                    }
                }
                else
                {
                    for (int i = 0; i < count; i++)
                    {
                        output[at + i] = (byte)rows[i][x];
                    }
                }
                at += count;
            }
        }
        return output;
    }
}
