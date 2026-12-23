using System.Numerics;
using System.Text;

namespace PdfLib;

/// <summary>Decoding of JPEG 2000 images (ITU-T T.800), for the JPXDecode filter (7.4.9).</summary>
/// <remarks>
/// All of the standard's part 1: both wavelets, the five progressions and changes of them, tiles and their
/// parts, precincts, layers, subsampled components, regions of interest and every style of code-blocks;
/// palettes, channel definitions and sYCC colors of JP2 files. Components of more than 16 bits are not
/// supported. A damaged image is decoded as far as it goes.
/// </remarks>
internal sealed class Jpx
{
    /// <summary>The most samples: so many, and more by the size of the data, as a few bytes must not cost much work.</summary>
    private const long FreeSamples = 1 << 24;
    private const long SamplesAByte = 1 << 10;
    private const long MaxSamples = 1 << 28;
    /// <summary>The most steps through resolutions, precincts and code-blocks; and more by the size of the data.</summary>
    private const long FreeSteps = 1 << 22;
    private const long StepsAByte = 8;
    private const int MostPast = 64; // bytes to go on for past the end of a code-block's data
    private const int MaxPlanes = 30;

    private static PdfSyntaxException CutOff() => new("the JPEG 2000 data is cut off");

    private static long Number(byte[] data, long at, int size)
    {
        if (at + size > data.Length)
        {
            throw CutOff();
        }
        long value = 0;
        for (int i = 0; i < size; i++)
        {
            value = value << 8 | data[at + i];
        }
        return value;
    }

    private static int Small(byte[] data, long at, int size) => (int)Number(data, at, size);

    private static byte[] Part(byte[] data, long from, long to)
    {
        int start = (int)Math.Min(from, data.Length);
        return data[start..(int)Math.Max(start, Math.Min(to, data.Length))];
    }

    private static bool Marked(byte[] data, long at, int marker) =>
        at + 2 <= data.Length && data[at] == 0xFF && data[at + 1] == marker;

    /// <summary>a / b, rounded up; b is positive.</summary>
    private static long Up(long a, long b)
    {
        long sum = a + b - 1;
        return sum >= 0 ? sum / b : -((-sum + b - 1) / b);
    }

    private readonly record struct Component(int Bits, int Dx, int Dy);

    /// <summary>How a component of a tile is coded (tables A.15 and A.20).</summary>
    private sealed class Style
    {
        internal readonly int Levels, BlockWidth, BlockHeight, Flags;
        internal readonly bool Reversible;
        internal readonly int[] Px, Py;

        internal Style(byte[] data, bool custom)
        {
            if (data.Length < 5)
            {
                throw CutOff();
            }
            Levels = data[0];
            BlockWidth = (data[1] & 15) + 2;
            BlockHeight = (data[2] & 15) + 2;
            Flags = data[3];
            Reversible = data[4] == 1;
            if (Levels > 32 || BlockWidth > 10 || BlockHeight > 10 || BlockWidth + BlockHeight > 12)
            {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad coding style");
            }
            Px = new int[Levels + 1];
            Py = new int[Levels + 1];
            if (custom && data.Length < 6 + Levels)
            {
                throw CutOff();
            }
            for (int i = 0; i <= Levels; i++)
            {
                Px[i] = custom ? data[5 + i] & 15 : 15;
                Py[i] = custom ? data[5 + i] >> 4 : 15;
                if (i > 0 && (Px[i] == 0 || Py[i] == 0))
                {
                    throw new PdfSyntaxException("the JPEG 2000 image has a bad coding style");
                }
            }
        }
    }

    /// <summary>The quantization of a component (tables A.28 to A.30).</summary>
    private sealed class Steps
    {
        internal readonly int Guard;
        private readonly bool _derived;
        private readonly (int Exponent, int Mantissa)[] _values;

        internal Steps(byte[] data)
        {
            if (data.Length == 0)
            {
                throw CutOff();
            }
            Guard = data[0] >> 5;
            _derived = (data[0] & 31) == 1;
            bool plain = (data[0] & 31) == 0;
            _values = new (int, int)[plain ? data.Length - 1 : (data.Length - 1) / 2];
            for (int i = 0; i < _values.Length; i++)
            {
                int at = plain ? 1 + i : 1 + 2 * i;
                _values[i] = (data[at] >> 3, plain ? 0 : (data[at] & 7) << 8 | data[at + 1]);
            }
        }

        /// <summary>The exponent and mantissa for a band: 0 is LL, then three for each level.</summary>
        internal (int Exponent, int Mantissa) Step(int band)
        {
            if (_derived && _values.Length > 0)
            {
                return (Math.Max(_values[0].Exponent - Math.Max(band - 1, 0) / 3, 0), _values[0].Mantissa);
            }
            return band < _values.Length ? _values[band]
                : throw new PdfSyntaxException("the JPEG 2000 image has no step size for a band");
        }
    }

    private readonly record struct Change(int FirstLevel, int First, int Layers, int LastLevel, int Last, int Progression);

    /// <summary>What the markers of a header say.</summary>
    private sealed class Settings
    {
        internal int Order;
        internal int Layers = 1;
        internal bool Mix;
        internal Style? Style;
        internal Dictionary<int, Style> Styles = new();
        internal Steps? Steps;
        internal Dictionary<int, Steps> OwnSteps = new();
        internal Dictionary<int, int> Shifts = new();
        internal List<Change> Changes = new();

        /// <summary>For a tile: all but the changes of progression.</summary>
        internal Settings Copy() => new()
        {
            Order = Order, Layers = Layers, Mix = Mix, Style = Style, Styles = new(Styles), Steps = Steps,
            OwnSteps = new(OwnSteps), Shifts = new(Shifts),
        };

        internal void Read(int marker, byte[] data, int components)
        {
            int wide = components > 256 ? 2 : 1;
            switch (marker)
            {
                case 0x52: // COD
                    if (data.Length < 5)
                    {
                        throw CutOff();
                    }
                    Order = data[1];
                    Layers = Small(data, 2, 2);
                    Mix = data[4] != 0;
                    Style = new Style(data[5..], (data[0] & 1) != 0);
                    Styles.Clear();
                    break;
                case 0x53: // COC
                    int component = Small(data, 0, wide);
                    Styles[component] = new Style(Part(data, wide + 1, data.Length), (Small(data, wide, 1) & 1) != 0);
                    break;
                case 0x5C: // QCD
                    Steps = new Steps(data);
                    OwnSteps.Clear();
                    break;
                case 0x5D: // QCC
                    int of = Small(data, 0, wide);
                    OwnSteps[of] = new Steps(Part(data, wide, data.Length));
                    break;
                case 0x5E: // RGN
                    int shifted = Small(data, 0, wide);
                    Shifts[shifted] = Small(data, wide + 1, 1);
                    break;
                case 0x5F: // POC
                    int size = 5 + 2 * wide;
                    for (int at = 0; at + size <= data.Length; at += size)
                    {
                        int end = Small(data, at + 4 + wide, wide);
                        Changes.Add(new Change(data[at], Small(data, at + 1, wide), Small(data, at + 1 + wide, 2),
                            data[at + 3 + wide], end != 0 ? end : components, data[at + 4 + 2 * wide]));
                    }
                    break;
            }
        }
    }

    private sealed class Tile
    {
        internal readonly Settings Settings;
        internal readonly MemoryStream Data = new();
        internal MemoryStream? Headers; // packet headers apart from the packets

        internal Tile(Settings settings) => Settings = settings;

        internal void Header(byte[] more) => (Headers ??= new MemoryStream()).Write(more);
    }

    // -- packets (annex B)

    private sealed class HeaderBits
    {
        private readonly byte[] _data;
        private long _position;
        private int _current;
        private int _left;

        internal HeaderBits(byte[] data, long position)
        {
            _data = data;
            _position = position;
        }

        internal int Bit()
        {
            if (_left == 0)
            {
                if (_position >= _data.Length)
                {
                    throw CutOff();
                }
                _left = _current == 0xFF ? 7 : 8;
                _current = _data[_position++];
            }
            _left--;
            return _current >> _left & 1;
        }

        internal long Bits(int count)
        {
            long value = 0;
            for (int i = 0; i < count; i++)
            {
                value = value << 1 | (long)Bit();
            }
            return value;
        }

        /// <summary>Where the data goes on.</summary>
        internal long Finish() => _current == 0xFF ? _position + 1 : _position; // a stuffed byte
    }

    /// <summary>B.10.2.</summary>
    private sealed class TagTree
    {
        private readonly List<(int Width, int[] Values, bool[] Known)> _levels = new(); // the least values so far

        internal TagTree(int width, int height)
        {
            while (true)
            {
                _levels.Add((width, new int[width * height], new bool[width * height]));
                if (width * height <= 1)
                {
                    break;
                }
                width = (width + 1) / 2;
                height = (height + 1) / 2;
            }
        }

        /// <summary>The value at a leaf if less than <paramref name="below"/>, and else that or more.</summary>
        internal int Read(HeaderBits bits, int x, int y, int below)
        {
            int least = 0;
            for (int level = _levels.Count - 1; level >= 0; level--)
            {
                var (width, values, known) = _levels[level];
                int i = (y >> level) * width + (x >> level);
                values[i] = Math.Max(values[i], least);
                while (!known[i] && values[i] < below)
                {
                    if (bits.Bit() != 0)
                    {
                        known[i] = true;
                    }
                    else
                    {
                        values[i]++;
                    }
                }
                least = values[i];
            }
            return least;
        }
    }

    /// <summary>A codeword segment: some passes and their data.</summary>
    private sealed class Codeword
    {
        internal int Passes;
        internal readonly MemoryStream Data = new();
    }

    private sealed class Block
    {
        internal readonly int X, Y, Width, Height; // in its band
        internal int Planes, Passes;
        internal int SizeBits = 3;
        internal readonly List<Codeword> Segments = new();

        internal Block(int x, int y, int width, int height)
        {
            X = x;
            Y = y;
            Width = width;
            Height = height;
        }
    }

    /// <summary>A subband: the kind is 0 for LL, 1 HL, 2 LH, 3 HH.</summary>
    private sealed record Band(int Kind, int Number, long X0, long Y0, long X1, long Y1)
    {
        internal readonly List<Block> Blocks = new();
    }

    /// <summary>The code-blocks of a band in a precinct.</summary>
    private sealed class BandPart
    {
        internal readonly Band Band;
        private readonly int _w, _h;
        private readonly long _x0, _y0, _x1, _y1, _left, _top;
        internal readonly int Across, Down;
        internal readonly TagTree Inclusion, Zeros;
        internal readonly Dictionary<int, Block> Blocks = new();

        internal BandPart(Codestream image, Band band, int w, int h, long x0, long y0, long x1, long y1)
        {
            Band = band;
            (_w, _h, _x0, _y0, _x1, _y1) = (w, h, x0, y0, x1, y1);
            _left = x0 >> w;
            _top = y0 >> h;
            long columns = (x1 - 1 >> w) + 1 - _left;
            long rows = (y1 - 1 >> h) + 1 - _top;
            image.Spend(columns * rows);
            Across = (int)columns;
            Down = (int)rows;
            Inclusion = new TagTree(Across, Down);
            Zeros = new TagTree(Across, Down);
        }

        internal Block NewBlock(int x, int y)
        {
            long bx = Math.Max(_left + x << _w, _x0);
            long by = Math.Max(_top + y << _h, _y0);
            return new Block((int)(bx - Band.X0), (int)(by - Band.Y0), (int)(Math.Min(_left + x + 1 << _w, _x1) - bx),
                (int)(Math.Min(_top + y + 1 << _h, _y1) - by));
        }
    }

    private sealed class Resolution
    {
        internal readonly int Number, Px, Py;
        internal readonly long X0, Y0, X1, Y1, Left, Top, Across, Down;
        internal readonly List<Band> Bands = new();
        internal readonly Dictionary<int, List<BandPart>> Precincts = new();
        internal readonly Dictionary<int, int> Done = new(); // by precinct, how many layers have been read

        internal Resolution(int number, long x0, long y0, long x1, long y1, int px, int py)
        {
            (Number, X0, Y0, X1, Y1, Px, Py) = (number, x0, y0, x1, y1, px, py);
            bool empty = x0 >= x1 || y0 >= y1;
            Left = x0 >> px;
            Top = y0 >> py;
            Across = empty ? 0 : (x1 - 1 >> px) + 1 - Left;
            Down = empty ? 0 : (y1 - 1 >> py) + 1 - Top;
        }

        internal List<BandPart> Precinct(Codestream image, int k, Style style)
        {
            var parts = new List<BandPart>();
            int halved = Number > 0 ? 1 : 0;
            int pw = Px - halved, ph = Py - halved;
            long column = Left + k % Across, row = Top + k / Across;
            foreach (Band band in Bands)
            {
                long x0 = Math.Max(column << pw, band.X0), x1 = Math.Min(column + 1 << pw, band.X1);
                long y0 = Math.Max(row << ph, band.Y0), y1 = Math.Min(row + 1 << ph, band.Y1);
                if (x0 < x1 && y0 < y1)
                {
                    parts.Add(new BandPart(image, band, Math.Min(style.BlockWidth, pw), Math.Min(style.BlockHeight, ph),
                        x0, y0, x1, y1));
                }
            }
            return parts;
        }
    }

    /// <summary>Rows of coefficients or samples: whole numbers too, which are exact as doubles; null: all zero.</summary>
    private sealed record Plane(long X0, long Y0, long X1, long Y1, double[]? Values)
    {
        internal int Width => (int)Math.Max(X1 - X0, 0);
        internal int Height => (int)Math.Max(Y1 - Y0, 0);
        internal (long, long, long, long) Box => (X0, Y0, X1, Y1);
    }

    private sealed class TileDecoder
    {
        private readonly Codestream _image;
        private readonly Settings _settings;
        private readonly byte[] _data;
        private readonly byte[]? _headers;
        private readonly long _x0, _y0;
        private readonly List<Resolution[]> _resolutions = new();
        internal readonly List<Style> Styles = new();
        private long _position;
        private long _headerPosition;

        internal TileDecoder(Codestream image, Tile tile, long left, long top, long right, long bottom)
        {
            _image = image;
            _settings = tile.Settings;
            _data = tile.Data.ToArray();
            _headers = tile.Headers?.ToArray();
            (_x0, _y0) = (left, top);
            for (int c = 0; c < image.Components.Length; c++)
            {
                Component component = image.Components[c];
                Style style = _settings.Styles.GetValueOrDefault(c) ?? _settings.Style
                    ?? throw new PdfSyntaxException("the JPEG 2000 image has no coding style");
                Styles.Add(style);
                long x0 = Up(left, component.Dx), y0 = Up(top, component.Dy);
                long x1 = Up(right, component.Dx), y1 = Up(bottom, component.Dy);
                image.Spend(style.Levels + 1);
                var found = new Resolution[style.Levels + 1];
                for (int r = 0; r <= style.Levels; r++)
                {
                    long d = 1L << style.Levels - r;
                    found[r] = new Resolution(r, Up(x0, d), Up(y0, d), Up(x1, d), Up(y1, d), style.Px[r], style.Py[r]);
                    long size = r == 0 ? d : 2 * d;
                    for (int kind = r == 0 ? 0 : 1; kind <= (r == 0 ? 0 : 3); kind++)
                    {
                        long ox = (kind & 1) * d, oy = (kind >> 1) * d;
                        found[r].Bands.Add(new Band(kind, r == 0 ? 0 : 3 * r - 3 + kind, Up(x0 - ox, size),
                            Up(y0 - oy, size), Up(x1 - ox, size), Up(y1 - oy, size)));
                    }
                }
                _resolutions.Add(found);
            }
        }

        /// <summary>The precincts in the order of a progression (B.12).</summary>
        private List<(int C, int R, int K)> Order(Change change)
        {
            var places = new List<((long, long, long, long, long) Key, (int, int, int) Place)>();
            for (int c = change.First; c < Math.Min(change.Last, _image.Components.Length); c++)
            {
                Component component = _image.Components[c];
                Resolution[] of = _resolutions[c];
                for (int r = change.FirstLevel; r < Math.Min(change.LastLevel, of.Length); r++)
                {
                    Resolution resolution = of[r];
                    int scale = of.Length - 1 - r;
                    _image.Spend(resolution.Across * resolution.Down);
                    int count = (int)(resolution.Across * resolution.Down);
                    for (int k = 0; k < count; k++)
                    {
                        long x = Math.Max((resolution.Left + k % resolution.Across << resolution.Px + scale) * component.Dx, _x0);
                        long y = Math.Max((resolution.Top + k / resolution.Across << resolution.Py + scale) * component.Dy, _y0);
                        places.Add((change.Progression switch
                        {
                            0 or 1 => (r, c, k, 0, 0),
                            2 => (r, y, x, c, k),
                            3 => (y, x, c, r, k),
                            _ => (c, y, x, r, k),
                        }, (c, r, k)));
                    }
                }
            }
            places.Sort((a, b) => a.Key.CompareTo(b.Key));
            return places.ConvertAll(p => p.Place);
        }

        /// <summary>Reads the packets, as far as there are any.</summary>
        internal void Packets()
        {
            List<Change> changes = _settings.Changes.Count > 0 ? _settings.Changes
                : new() { new Change(0, 0, _settings.Layers, 33, _image.Components.Length, _settings.Order) };
            foreach (Change change in changes)
            {
                if (change.Progression > 4)
                {
                    throw new PdfSyntaxException("the JPEG 2000 image has an unknown progression");
                }
                int layers = Math.Min(change.Layers, _settings.Layers);
                var places = Order(change);
                int from = 0;
                while (from < places.Count) // groups of precincts whose layers are read in turn
                {
                    int to = from + 1;
                    if (change.Progression == 0)
                    {
                        to = places.Count;
                    }
                    else if (change.Progression == 1)
                    {
                        while (to < places.Count && places[to].R == places[from].R)
                        {
                            to++;
                        }
                    }
                    for (int layer = 0; layer < layers; layer++)
                    {
                        for (int i = from; i < to; i++)
                        {
                            var (c, r, k) = places[i];
                            Resolution resolution = _resolutions[c][r];
                            if (layer < resolution.Done.GetValueOrDefault(k))
                            {
                                continue;
                            }
                            if (_position >= _data.Length && _headers is null)
                            {
                                return;
                            }
                            resolution.Done[k] = layer + 1;
                            Packet(resolution, k, layer, Styles[c]);
                        }
                    }
                    from = to;
                }
            }
        }

        private void Packet(Resolution resolution, int k, int layer, Style style)
        {
            if (Marked(_data, _position, 0x91)) // SOP
            {
                _position += 6;
            }
            byte[] source = _headers ?? _data;
            var bits = new HeaderBits(source, _headers is null ? _position : _headerPosition);
            var found = new List<(Codeword Segment, long Size)>();
            if (bits.Bit() != 0)
            {
                if (!resolution.Precincts.TryGetValue(k, out List<BandPart>? parts))
                {
                    parts = resolution.Precincts[k] = resolution.Precinct(_image, k, style);
                }
                foreach (BandPart part in parts)
                {
                    int count = part.Across * part.Down;
                    _image.Spend(count);
                    for (int i = 0; i < count; i++)
                    {
                        int x = i % part.Across, y = i / part.Across;
                        if (!part.Blocks.TryGetValue(i, out Block? block))
                        {
                            if (part.Inclusion.Read(bits, x, y, layer + 1) > layer)
                            {
                                continue;
                            }
                            block = part.Blocks[i] = part.NewBlock(x, y);
                            int planes = 0;
                            while (part.Zeros.Read(bits, x, y, planes + 1) > planes)
                            {
                                if (++planes > 80)
                                {
                                    throw new PdfSyntaxException("the JPEG 2000 image has a damaged packet");
                                }
                            }
                            block.Planes = planes;
                            part.Band.Blocks.Add(block);
                        }
                        else if (bits.Bit() == 0)
                        {
                            continue;
                        }
                        Lengths(bits, block, style.Flags, found);
                    }
                }
            }
            long end = bits.Finish();
            if (Marked(source, end, 0x92)) // EPH
            {
                end += 2;
            }
            if (_headers is null)
            {
                _position = end;
            }
            else
            {
                _headerPosition = end;
            }
            foreach (var (segment, size) in found)
            {
                segment.Data.Write(Part(_data, _position, _position + size));
                _position += size;
            }
        }

        /// <summary>The segments a packet adds to a block, and how much data for each (B.10.6 and B.10.7).</summary>
        private static void Lengths(HeaderBits bits, Block block, int style, List<(Codeword, long)> output)
        {
            int passes = 1;
            if (bits.Bit() != 0)
            {
                passes = 2;
                if (bits.Bit() != 0)
                {
                    passes = 3 + (int)bits.Bits(2);
                    if (passes == 6)
                    {
                        passes += (int)bits.Bits(5);
                        if (passes == 37)
                        {
                            passes += (int)bits.Bits(7);
                        }
                    }
                }
            }
            while (bits.Bit() != 0)
            {
                block.SizeBits++;
            }
            while (passes > 0)
            {
                Codeword? segment = block.Segments.LastOrDefault();
                if (segment is null || segment.Passes == Room(block.Passes - segment.Passes, style))
                {
                    segment = new Codeword();
                    block.Segments.Add(segment);
                }
                int count = Math.Min(passes, Room(block.Passes - segment.Passes, style) - segment.Passes);
                int size = block.SizeBits + BitOperations.Log2((uint)count);
                if (size > 32)
                {
                    throw new PdfSyntaxException("the JPEG 2000 image has a damaged packet");
                }
                segment.Passes += count;
                block.Passes += count;
                passes -= count;
                output.Add((segment, bits.Bits(size)));
            }
        }

        // -- from code-blocks to samples

        /// <summary>A component's part in this tile.</summary>
        internal Plane Samples(int c)
        {
            Style style = Styles[c];
            Steps steps = _settings.OwnSteps.GetValueOrDefault(c) ?? _settings.Steps
                ?? throw new PdfSyntaxException("the JPEG 2000 image has no quantization");
            int shift = _settings.Shifts.GetValueOrDefault(c);
            double[]? rows = null;
            foreach (Resolution resolution in _resolutions[c])
            {
                var bands = new double[]?[resolution.Bands.Count];
                for (int i = 0; i < bands.Length; i++)
                {
                    Band band = resolution.Bands[i];
                    var (exponent, mantissa) = steps.Step(band.Number);
                    double step = 1;
                    if (!style.Reversible)
                    {
                        int gain = band.Kind == 0 ? 0 : band.Kind == 3 ? 2 : 1;
                        step = Math.ScaleB(1 + mantissa / 2048.0, _image.Components[c].Bits + gain - exponent - 1);
                    }
                    bands[i] = Coefficients(band, steps.Guard + exponent - 1 + shift, shift, style, step);
                }
                rows = resolution.Number == 0 ? bands[0] : Join(rows, bands, resolution, style.Reversible);
            }
            Resolution last = _resolutions[c][^1];
            return new Plane(last.X0, last.Y0, last.X1, last.Y1, rows);
        }
    }

    /// <summary>How many passes the segment has that begins after so many (table D.9).</summary>
    private static int Room(int before, int style) =>
        (style & 4) != 0 ? 1 : (style & 1) == 0 ? 200 : before == 0 ? 10 : before % 3 == 1 ? 2 : 1;

    // -- code-blocks (annex D)

    // Which neighbors of a coefficient are significant, as bits, and the sign of the first four.
    private const int W = 1, E = 2, N = 4, S = 8, Nw = 16, Ne = 32, Sw = 64, Se = 128;
    private const int Signs = 8; // shift
    private const int Significant = 1 << 12, Visited = 1 << 13, Refined = 1 << 14;
    private const int AboveOnly = ~(S | Sw | Se | S << Signs); // vertically causal contexts

    /// <summary>Table D.1, by kind of band and neighbors.</summary>
    private static readonly byte[][] Zero = Enumerable.Range(0, 4).Select(ZeroContexts).ToArray();
    /// <summary>Tables D.2 and D.3, by the bits of W, E, N and S and then their signs: the context, times 2, and the flip.</summary>
    private static readonly byte[] Sign = SignContexts();
    /// <summary>Table D.7: the states of the contexts.</summary>
    private static readonly byte[] Start = { 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 6, 92 };

    private static byte[] ZeroContexts(int kind)
    {
        var contexts = new byte[256];
        for (int i = 0; i < 256; i++)
        {
            int h = (i & 1) + (i >> 1 & 1);
            int v = (i >> 2 & 1) + (i >> 3 & 1);
            int d = BitOperations.PopCount((uint)i >> 4);
            if (kind == 1)
            {
                (h, v) = (v, h);
            }
            contexts[i] = (byte)(kind == 3
                ? d >= 3 ? 8 : d == 2 ? (h + v > 0 ? 7 : 6) : d == 1 ? 3 + Math.Min(h + v, 2) : Math.Min(h + v, 2)
                : h == 2 ? 8 : h == 1 ? (v > 0 ? 7 : d > 0 ? 6 : 5) : v > 0 ? 2 + v : Math.Min(d, 2));
        }
        return contexts;
    }

    private static byte[] SignContexts()
    {
        var contexts = new byte[256];
        for (int i = 0; i < 256; i++)
        {
            int Of(int j) => (i >> j & 1) * ((i >> j + 4 & 1) != 0 ? -1 : 1);
            int h = Math.Clamp(Of(0) + Of(1), -1, 1);
            int v = Math.Clamp(Of(2) + Of(3), -1, 1);
            bool flip = h < 0 || h == 0 && v < 0;
            if (flip)
            {
                (h, v) = (-h, -v);
            }
            contexts[i] = (byte)(2 * (h != 0 ? 12 + v : 9 + v) + (flip ? 1 : 0));
        }
        return contexts;
    }

    private sealed class BlockDecoder
    {
        private readonly int _width, _height, _style;
        internal readonly int Stride; // two more, for the neighbors outside
        private readonly int[] _flags;
        /// <summary>The magnitudes, times 2 and with half of the last bit read added.</summary>
        internal readonly int[] Values;
        internal readonly bool[] Negative;
        private readonly byte[] _zero;
        private readonly bool _causal;
        private readonly byte[] _contexts = (byte[])Start.Clone();
        private int _plane;
        private Mq _mq = null!;
        // bits that are not coded arithmetically (D.6)
        private byte[] _raw = Array.Empty<byte>();
        private int _rawPosition, _rawByte, _rawLeft;

        internal BlockDecoder(Block block, int kind, int planes, int style)
        {
            _width = block.Width;
            _height = block.Height;
            Stride = _width + 2;
            _flags = new int[Stride * (_height + 2)];
            Values = new int[_flags.Length];
            Negative = new bool[_flags.Length];
            _zero = Zero[kind];
            _causal = (style & 8) != 0;
            _style = style;
            _plane = planes - 1;
            try
            {
                Run(block);
            }
            catch (PdfSyntaxException)
            {
                // the data ended early: what there is counts
            }
        }

        private int RawBit()
        {
            if (_rawLeft == 0)
            {
                if (_rawPosition >= _raw.Length + MostPast)
                {
                    throw CutOff();
                }
                _rawLeft = _rawByte == 0xFF ? 7 : 8;
                _rawByte = _rawPosition < _raw.Length ? _raw[_rawPosition] : 0xFF;
                _rawPosition++;
            }
            _rawLeft--;
            return _rawByte >> _rawLeft & 1;
        }

        /// <summary>A coefficient becomes significant: reads its sign.</summary>
        private void Become(int i, bool coded, bool last)
        {
            int minus;
            if (coded)
            {
                int f = _causal && last ? _flags[i] & AboveOnly : _flags[i];
                int sign = Sign[f & 15 | f >> Signs - 4 & 0xF0];
                minus = _mq.Bit(_contexts, sign >> 1) ^ sign & 1;
            }
            else
            {
                minus = RawBit();
            }
            Negative[i] = minus != 0;
            Values[i] = 3 << _plane;
            _flags[i] |= Significant;
            _flags[i - 1] |= E | minus << Signs + 1;
            _flags[i + 1] |= W | minus << Signs;
            _flags[i - Stride] |= S | minus << Signs + 3;
            _flags[i + Stride] |= N | minus << Signs + 2;
            _flags[i - Stride - 1] |= Se;
            _flags[i - Stride + 1] |= Sw;
            _flags[i + Stride - 1] |= Ne;
            _flags[i + Stride + 1] |= Nw;
        }

        private void Run(Block block)
        {
            int kind = 2;
            int number = 0;
            foreach (Codeword segment in block.Segments)
            {
                bool coded = (_style & 1) == 0 || number < 10 || kind == 2;
                byte[] data = segment.Data.ToArray();
                if (coded)
                {
                    _mq = new Mq(data, 0, data.Length);
                }
                else
                {
                    _raw = data;
                    _rawPosition = _rawByte = _rawLeft = 0;
                }
                for (int i = 0; i < segment.Passes; i++)
                {
                    if (_plane < 0)
                    {
                        return;
                    }
                    Pass(kind, coded);
                    number++;
                    if (++kind == 3)
                    {
                        if ((_style & 32) != 0) // a mark, to find errors by
                        {
                            for (int j = 0; j < 4; j++)
                            {
                                _mq.Bit(_contexts, 18);
                            }
                        }
                        kind = 0;
                        _plane--;
                        for (int j = 0; j < _flags.Length; j++)
                        {
                            _flags[j] &= ~Visited;
                        }
                    }
                    if ((_style & 2) != 0)
                    {
                        Start.CopyTo(_contexts, 0);
                    }
                }
            }
        }

        private void Pass(int kind, bool coded)
        {
            int[] flags = _flags;
            for (int top = 0; top < _height; top += 4)
            {
                int rows = Math.Min(4, _height - top);
                for (int x = 0; x < _width; x++)
                {
                    int first = (top + 1) * Stride + 1 + x;
                    int y = 0;
                    if (kind == 2 && rows == 4 && (flags[first] | flags[first + Stride] | flags[first + 2 * Stride]
                        | (_causal ? flags[first + 3 * Stride] & AboveOnly : flags[first + 3 * Stride])) == 0)
                    {
                        if (_mq.Bit(_contexts, 17) == 0)
                        {
                            continue;
                        }
                        y = _mq.Bit(_contexts, 18) << 1;
                        y |= _mq.Bit(_contexts, 18);
                        Become(first + Stride * y, true, y == 3);
                        y++;
                    }
                    for (; y < rows; y++)
                    {
                        int i = first + Stride * y;
                        int f = _causal && y == 3 ? flags[i] & AboveOnly : flags[i];
                        if (kind == 0)
                        {
                            if ((f & 0xFF) != 0 && (f & Significant) == 0)
                            {
                                flags[i] |= Visited;
                                if ((coded ? _mq.Bit(_contexts, _zero[f & 0xFF]) : RawBit()) != 0)
                                {
                                    Become(i, coded, y == 3);
                                }
                            }
                        }
                        else if (kind == 1)
                        {
                            if ((f & (Significant | Visited)) == Significant)
                            {
                                int one = coded ? _mq.Bit(_contexts, (f & Refined) != 0 ? 16 : (f & 0xFF) != 0 ? 15 : 14)
                                    : RawBit();
                                Values[i] += one != 0 ? 1 << _plane : -(1 << _plane);
                                flags[i] |= Refined;
                            }
                        }
                        else if ((f & (Significant | Visited)) == 0 && _mq.Bit(_contexts, _zero[f & 0xFF]) != 0)
                        {
                            Become(i, true, y == 3);
                        }
                    }
                }
            }
        }
    }

    /// <summary>The coefficients of a band; null if all are zero.</summary>
    private static double[]? Coefficients(Band band, int planes, int shift, Style style, double step)
    {
        if (band.Blocks.All(block => block.Passes == 0))
        {
            return null;
        }
        int width = (int)(band.X1 - band.X0);
        var output = new double[width * (int)(band.Y1 - band.Y0)];
        foreach (Block block in band.Blocks)
        {
            int count = planes - block.Planes;
            if (count > MaxPlanes)
            {
                throw new PdfUnsupportedException("JPEG 2000 images with so many bits are not supported");
            }
            if (count <= 0)
            {
                continue;
            }
            var decoder = new BlockDecoder(block, band.Kind, count, style.Flags);
            for (int y = 0; y < block.Height; y++)
            {
                int from = (y + 1) * decoder.Stride + 1;
                int to = (block.Y + y) * width + block.X;
                for (int x = 0; x < block.Width; x++)
                {
                    int value = decoder.Values[from + x];
                    if (value == 0)
                    {
                        continue;
                    }
                    if (shift is > 0 and < 31 && value >> 1 + shift != 0)
                    {
                        value >>= shift; // H.1: what is of interest has been moved above the rest
                    }
                    double v = style.Reversible ? value >> 1 : value * step;
                    output[to + x] = decoder.Negative[from + x] ? -v : v;
                }
            }
        }
        return output;
    }

    // -- wavelets (annex F)

    private static readonly double[] Lifts = { 0.443506852043971, 0.882911075530934, -0.052980118572961, -1.586134342059924 };
    private const double Scale = 1.230174104914001;

    /// <summary>The next resolution of the last one and the three bands that add detail to it.</summary>
    private static double[]? Join(double[]? low, double[]?[] bands, Resolution r, bool reversible)
    {
        int width = (int)Math.Max(r.X1 - r.X0, 0);
        int height = (int)Math.Max(r.Y1 - r.Y0, 0);
        if (low is null && bands.All(band => band is null) || width == 0 || height == 0)
        {
            return null;
        }
        int oddX = (int)(r.X0 & 1), oddY = (int)(r.Y0 & 1);
        int evenWidth = (int)((r.X1 + 1 >> 1) - (r.X0 + 1 >> 1));
        var output = new double[width * height];
        for (int i = 0; i < 4; i++)
        {
            double[]? band = i == 0 ? low : bands[i - 1];
            if (band is null)
            {
                continue;
            }
            int startX = (i & 1) == 0 ? oddX : 1 - oddX;
            int startY = i < 2 ? oddY : 1 - oddY;
            int across = (i & 1) == 0 ? evenWidth : width - evenWidth;
            for (int y = startY, row = 0; y < height; y += 2, row++)
            {
                for (int x = 0; x < across; x++)
                {
                    output[y * width + startX + 2 * x] = band[row * across + x];
                }
            }
        }
        for (int y = 0; y < height; y++)
        {
            Lift(output, y * width, 1, width, 1, oddX, reversible);
        }
        Lift(output, 0, width, height, width, oddY, reversible);
        return output;
    }

    /// <summary>
    /// Lifts <paramref name="count"/> lines of <paramref name="length"/> values, <paramref name="apart"/> from
    /// each other; <paramref name="odd"/> is 1 if the first is odd.
    /// </summary>
    private static void Lift(double[] data, int start, int apart, int count, int length, int odd, bool reversible)
    {
        if (count == 1) // F.3.6
        {
            for (int i = start; odd != 0 && i < start + length; i++)
            {
                data[i] = reversible ? Math.Floor(data[i] * 0.5) : data[i] * 0.5;
            }
            return;
        }
        if (!reversible)
        {
            double unscale = 1 / Scale;
            for (int i = 0; i < count; i++)
            {
                double k = ((i ^ odd) & 1) != 0 ? unscale : Scale;
                int at = start + i * apart;
                for (int j = at; j < at + length; j++)
                {
                    data[j] = data[j] * k;
                }
            }
        }
        for (int number = 0; number < (reversible ? 2 : 4); number++)
        {
            for (int i = number % 2 == 0 ? odd : 1 - odd; i < count; i += 2)
            {
                int at = start + i * apart;
                int before = i > 0 ? at - apart : at + apart;
                int after = i + 1 < count ? at + apart : at - apart;
                if (!reversible)
                {
                    double k = Lifts[number];
                    for (int j = 0; j < length; j++)
                    {
                        double product = k * (data[before + j] + data[after + j]);
                        data[at + j] = data[at + j] - product;
                    }
                }
                else if (number == 0)
                {
                    for (int j = 0; j < length; j++)
                    {
                        data[at + j] -= Math.Floor((data[before + j] + data[after + j] + 2) * 0.25);
                    }
                }
                else
                {
                    for (int j = 0; j < length; j++)
                    {
                        data[at + j] += Math.Floor((data[before + j] + data[after + j]) * 0.5);
                    }
                }
            }
        }
    }

    // -- the image

    /// <summary>The codestream (annex A).</summary>
    private sealed class Codestream
    {
        private readonly byte[] _data;
        private readonly long _x0, _y0, _x1, _y1, _tileW, _tileH, _tileX, _tileY;
        internal readonly Component[] Components;
        private readonly bool _even;
        internal readonly long Width, Height;
        private readonly int _start;
        private long _steps;

        internal Codestream(byte[] data)
        {
            _data = data;
            if (!Marked(data, 0, 0x4F) || !Marked(data, 2, 0x51))
            {
                throw new PdfSyntaxException("not a JPEG 2000 image");
            }
            int length = Small(data, 4, 2);
            byte[] header = Part(data, 6, 4 + length);
            long Size(int i) => Number(header, 2 + 4 * i, 4);
            (_x1, _y1, _x0, _y0) = (Size(0), Size(1), Size(2), Size(3));
            (_tileW, _tileH, _tileX, _tileY) = (Size(4), Size(5), Size(6), Size(7));
            int count = Small(header, 34, 2);
            if (!(_x0 < _x1 && _y0 < _y1 && _tileW > 0 && _tileH > 0 && count > 0 && _tileX <= _x0
                && _x0 < _tileX + _tileW && _tileY <= _y0 && _y0 < _tileY + _tileH))
            {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
            }
            Components = new Component[count];
            for (int i = 0; i < count; i++)
            {
                int bits = Small(header, 36 + 3 * i, 1), dx = Small(header, 37 + 3 * i, 1), dy = Small(header, 38 + 3 * i, 1);
                if (dx == 0 || dy == 0)
                {
                    throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
                }
                Components[i] = new Component((bits & 127) + 1, dx, dy);
            }
            Component first = Components[0];
            _even = Components.All(c => c.Dx == first.Dx && c.Dy == first.Dy);
            Width = _even ? Up(_x1, first.Dx) - Up(_x0, first.Dx) : _x1 - _x0;
            Height = _even ? Up(_y1, first.Dy) - Up(_y0, first.Dy) : _y1 - _y0;
            if (Width <= 0 || Height <= 0)
            {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad size");
            }
            _start = 4 + length;
        }

        /// <summary>Counts work, so that a small file cannot ask for hours of it.</summary>
        internal void Spend(long count)
        {
            long most = FreeSteps + StepsAByte * _data.Length;
            _steps = count > most ? most + 1 : _steps + count;
            if (_steps > most)
            {
                throw new PdfSyntaxException("the JPEG 2000 image has too many parts");
            }
        }

        private void Check()
        {
            if (Components.Any(c => c.Bits > 16))
            {
                throw new PdfUnsupportedException("JPEG 2000 images with more than 16 bits a sample are not supported");
            }
            long most = Math.Min(MaxSamples, FreeSamples + SamplesAByte * _data.Length) / Components.Length;
            if (Width > most / Height)
            {
                throw new PdfSyntaxException("the JPEG 2000 image has too little data for its size");
            }
        }

        /// <summary>The data and settings of each tile.</summary>
        private SortedDictionary<int, Tile> Tiles()
        {
            byte[] data = _data;
            int count = Components.Length;
            long total = Up(_x1 - _tileX, _tileW) * Up(_y1 - _tileY, _tileH);
            var main = new Settings();
            var tiles = new SortedDictionary<int, Tile>();
            var packed = new SortedDictionary<int, byte[]>(); // packet headers in the main header, for the tile-parts in turn
            List<byte[]>? apart = null;
            int turn = 0;
            long at = _start;
            while (at + 4 <= data.Length)
            {
                int marker = Small(data, at, 2), length = Small(data, at + 2, 2);
                if (marker == 0xFFD9 || marker >> 8 != 0xFF || length < 2)
                {
                    break; // the end, or damage: what there is counts
                }
                byte[] body = Part(data, at + 4, at + 2 + length);
                if (marker != 0xFF90)
                {
                    if (marker == 0xFF60 && body.Length > 0) // PPM
                    {
                        packed[body[0]] = body[1..];
                    }
                    else
                    {
                        main.Read(marker & 0xFF, body, count);
                    }
                    at += 2 + length;
                    continue;
                }
                if (body.Length < 8)
                {
                    break;
                }
                apart ??= Split(packed.Values);
                int index = Small(body, 0, 2);
                long all = Number(body, 2, 4);
                if (index >= total)
                {
                    throw new PdfSyntaxException("the JPEG 2000 image has a tile outside of it");
                }
                long end = all != 0 ? Math.Min(at + all, data.Length) : data.Length;
                at += 2 + length;
                if (!tiles.TryGetValue(index, out Tile? tile))
                {
                    tile = tiles[index] = new Tile(main.Copy());
                }
                if (packed.Count > 0)
                {
                    tile.Header(turn < apart.Count ? apart[turn] : Array.Empty<byte>());
                    turn++;
                }
                var own = new SortedDictionary<int, byte[]>();
                while (at + 2 <= end && !Marked(data, at, 0x93)) // SOD
                {
                    length = Small(data, at + 2, 2);
                    body = Part(data, at + 4, at + 2 + length);
                    if (data[at] != 0xFF || length < 2)
                    {
                        throw new PdfSyntaxException("the JPEG 2000 image has a damaged tile");
                    }
                    if (data[at + 1] == 0x61 && body.Length > 0) // PPT
                    {
                        own[body[0]] = body[1..];
                    }
                    else
                    {
                        tile.Settings.Read(data[at + 1], body, count);
                    }
                    at += 2 + length;
                }
                foreach (byte[] headers in own.Values)
                {
                    tile.Header(headers);
                }
                tile.Data.Write(Part(data, at + 2, end));
                at = Math.Max(end, at);
            }
            foreach (Tile tile in tiles.Values.Where(tile => tile.Settings.Changes.Count == 0))
            {
                tile.Settings.Changes = main.Changes;
            }
            return tiles;
        }

        /// <summary>The samples of each component, as rows; from 0 up, also those that are signed.</summary>
        internal int[][] Decode()
        {
            Check();
            int count = Components.Length;
            var lefts = Components.Select(c => Up(_x0, c.Dx)).ToArray();
            var tops = Components.Select(c => Up(_y0, c.Dy)).ToArray();
            var widths = Components.Select((c, i) => (int)(Up(_x1, c.Dx) - lefts[i])).ToArray();
            var heights = Components.Select((c, i) => (int)(Up(_y1, c.Dy) - tops[i])).ToArray();
            int[][] planes = widths.Select((w, i) => new int[w * heights[i]]).ToArray();
            long across = Up(_x1 - _tileX, _tileW);
            foreach (var (index, tile) in Tiles())
            {
                long column = index % across, row = index / across;
                var decoder = new TileDecoder(this, tile, Math.Max(_tileX + column * _tileW, _x0),
                    Math.Max(_tileY + row * _tileH, _y0), Math.Min(_tileX + (column + 1) * _tileW, _x1),
                    Math.Min(_tileY + (row + 1) * _tileH, _y1));
                try
                {
                    decoder.Packets();
                }
                catch (PdfSyntaxException)
                {
                    // damaged: what came before counts
                }
                Plane[] parts = Enumerable.Range(0, count).Select(decoder.Samples).ToArray();
                if (tile.Settings.Mix && count >= 3 && parts.Take(3).Any(part => part.Values is not null))
                {
                    Unmix(parts, decoder.Styles[0].Reversible);
                }
                for (int c = 0; c < count; c++)
                {
                    Plane part = parts[c];
                    double half = 1 << Components[c].Bits - 1;
                    double most = (1 << Components[c].Bits) - 1;
                    for (int y = 0; y < part.Height; y++)
                    {
                        int to = (int)(part.Y0 - tops[c] + y) * widths[c] + (int)(part.X0 - lefts[c]);
                        for (int x = 0; x < part.Width; x++)
                        {
                            double v = part.Values is null ? 0 : part.Values[y * part.Width + x];
                            planes[c][to + x] = (int)Math.Min(Math.Max(Math.Floor(v + 0.5) + half, 0), most);
                        }
                    }
                }
            }
            if (!_even)
            {
                for (int c = 0; c < count; c++)
                {
                    planes[c] = Spread(planes[c], Components[c], lefts[c], tops[c], widths[c], heights[c]);
                }
            }
            return planes;
        }

        /// <summary>The samples of a component with fewer of them, for every pixel.</summary>
        private int[] Spread(int[] plane, Component component, long left, long top, int w, int h)
        {
            if (w == 0 || h == 0)
            {
                throw new PdfSyntaxException("the JPEG 2000 image has a component without samples");
            }
            var output = new int[Width * Height];
            for (int y = 0, i = 0; y < Height; y++)
            {
                int row = (int)Math.Clamp((_y0 + y) / component.Dy - top, 0, h - 1) * w;
                for (int x = 0; x < Width; x++)
                {
                    output[i++] = plane[row + (int)Math.Clamp((_x0 + x) / component.Dx - left, 0, w - 1)];
                }
            }
            return output;
        }
    }

    /// <summary>The packet headers for each tile-part (A.7.4).</summary>
    private static List<byte[]> Split(IEnumerable<byte[]> packed)
    {
        byte[] data = packed.SelectMany(part => part).ToArray();
        var output = new List<byte[]>();
        long at = 0;
        while (at + 4 <= data.Length)
        {
            long size = Number(data, at, 4);
            output.Add(Part(data, at + 4, at + 4 + size));
            at += 4 + size;
        }
        return output;
    }

    /// <summary>Red, green and blue from a luma and two differences (annex G).</summary>
    private static void Unmix(Plane[] parts, bool reversible)
    {
        if (parts[0].Box != parts[1].Box || parts[0].Box != parts[2].Box)
        {
            throw new PdfSyntaxException("the JPEG 2000 image mixes components of other sizes");
        }
        int count = parts[0].Width * parts[0].Height;
        var of = new double[3][];
        for (int i = 0; i < 3; i++)
        {
            of[i] = parts[i].Values ?? new double[count];
            parts[i] = parts[i] with { Values = of[i] };
        }
        for (int i = 0; i < count; i++)
        {
            double y = of[0][i], u = of[1][i], v = of[2][i];
            if (reversible)
            {
                double g = y - Math.Floor((u + v) * 0.25);
                (of[0][i], of[1][i], of[2][i]) = (v + g, g, u + g);
            }
            else
            {
                (of[0][i], of[1][i], of[2][i]) = (y + 1.402 * v, y - 0.344136 * u - 0.714136 * v, y + 1.772 * u);
            }
        }
    }

    // -- JP2 files (annex I)

    private readonly record struct Channel(int Component, int Kind, int Place);

    private static List<(string Kind, byte[] Body)> Boxes(byte[] data)
    {
        var output = new List<(string, byte[])>();
        long at = 0;
        while (at + 8 <= data.Length)
        {
            long size = Number(data, at, 4), start = at + 8;
            if (size == 1 && at + 16 <= data.Length)
            {
                size = Number(data, at + 8, 8);
                start = at + 16;
                if (size < 0 || size > data.Length)
                {
                    size = data.Length; // more than there is
                }
            }
            long end = size == 0 ? data.Length : at + size;
            if (end < start)
            {
                break;
            }
            output.Add((Encoding.Latin1.GetString(data, (int)at + 4, 4), Part(data, start, end)));
            at = end;
        }
        return output;
    }

    private readonly Codestream _image;
    private int[] _paletteBits = Array.Empty<int>();
    private int[][]? _palette; // by column
    private List<Channel> _map = new();
    private List<Channel> _channels = new();
    private bool _ycc;
    private readonly int[] _colors;
    private readonly int[] _bits;
    private readonly int _depth;

    /// <summary>A codestream, and what the boxes around it say about its colors.</summary>
    private Jpx(byte[] data)
    {
        byte[]? stream = Marked(data, 0, 0x4F) ? data : null;
        if (stream is null)
        {
            foreach (var (kind, body) in Boxes(data))
            {
                if (kind == "jp2c")
                {
                    stream ??= body;
                }
                else if (kind == "jp2h")
                {
                    Header(body);
                }
            }
        }
        _image = new Codestream(stream ?? throw new PdfSyntaxException("not a JPEG 2000 image"));
        int[] bits = _image.Components.Select(c => c.Bits).ToArray();
        if (_palette is not null)
        {
            if (_map.Count == 0)
            {
                _map = _palette.Select((_, i) => new Channel(0, 1, i)).ToList();
            }
            if (_map.Any(m => m.Component >= bits.Length || m.Kind == 1 && m.Place >= _palette.Length))
            {
                throw new PdfSyntaxException("the JPEG 2000 image has a bad palette");
            }
            bits = _map.Select(m => m.Kind == 1 ? _paletteBits[m.Place] : bits[m.Component]).ToArray();
        }
        // the channels of colors, in order; those of opacity are left out
        _colors = _channels.Where(c => c.Kind == 0 && c.Component < bits.Length)
            .OrderBy(c => c.Place).ThenBy(c => c.Component).Select(c => c.Component).ToArray();
        if (_colors.Length == 0)
        {
            _colors = Enumerable.Range(0, bits.Length).ToArray();
        }
        _bits = _colors.Select(i => bits[i]).ToArray();
        _depth = _bits.Max() <= 8 ? 8 : 16;
    }

    private void Header(byte[] data)
    {
        bool colored = false;
        foreach (var (kind, body) in Boxes(data))
        {
            switch (kind)
            {
                case "colr" when !colored && body.Length >= 3:
                    if (body[0] == 1)
                    {
                        _ycc = Number(body, 3, 4) == 18;
                    }
                    colored = body[0] is 1 or 2;
                    break;
                case "pclr" when _palette is null:
                    Palette(body);
                    break;
                case "cmap":
                    _map = new List<Channel>();
                    for (int i = 0; i + 3 < body.Length; i += 4)
                    {
                        _map.Add(new Channel(Small(body, i, 2), body[i + 2], body[i + 3]));
                    }
                    break;
                case "cdef":
                    _channels = new List<Channel>();
                    for (int i = 2; i + 5 < body.Length; i += 6)
                    {
                        _channels.Add(new Channel(Small(body, i, 2), Small(body, i + 2, 2), Small(body, i + 4, 2)));
                    }
                    break;
            }
        }
    }

    private void Palette(byte[] body)
    {
        int entries = Small(body, 0, 2);
        int columns = Math.Min(Small(body, 2, 1), body.Length - 3);
        int[] sizes = body.Skip(3).Take(columns).Select(b => (b & 127) + 1).ToArray();
        if (entries is 0 or > 1024 || columns == 0 || sizes.Max() > 16)
        {
            throw new PdfSyntaxException("the JPEG 2000 image has a bad palette");
        }
        int[][] table = sizes.Select(_ => new int[entries]).ToArray();
        int at = 3 + body[2];
        for (int row = 0; row < entries; row++)
        {
            for (int i = 0; i < columns; i++)
            {
                int size = (sizes[i] + 7) / 8;
                table[i][row] = Math.Min(Small(body, at, size), (1 << sizes[i]) - 1);
                at += size;
            }
        }
        _paletteBits = sizes;
        _palette = table;
    }

    /// <summary>What decoding an image gives.</summary>
    /// <param name="Width">In pixels.</param>
    /// <param name="Height">In pixels.</param>
    /// <param name="Components">How many colors a pixel has.</param>
    /// <param name="Bits">Of each sample.</param>
    /// <param name="Exact">Whether the samples are as in the file, not scaled to another number of bits.</param>
    internal sealed record Info(long Width, long Height, int Components, int Bits, bool Exact);

    internal static Info Size(byte[] data)
    {
        var file = new Jpx(data);
        return new Info(file._image.Width, file._image.Height, file._bits.Length, file._depth,
            file._bits.All(bits => bits == file._depth));
    }

    /// <summary>
    /// The samples of the colors, 8 bits each, or 16 if any has more than 8; the components of a pixel
    /// together. Samples of other depths are scaled to these.
    /// </summary>
    internal static byte[] Decode(byte[] data, int maxSize)
    {
        var file = new Jpx(data);
        Codestream image = file._image;
        int count = file._bits.Length;
        int wide = file._depth / 8;
        if (image.Width > (long)maxSize / (count * wide) / image.Height)
        {
            throw new PdfSyntaxException($"the decoded data is larger than {maxSize} bytes");
        }
        int[][] decoded = image.Decode();
        int most = (1 << file._depth) - 1;
        int pixels = (int)(image.Width * image.Height);
        var output = new byte[pixels * count * wide];
        var planes = new int[count][];
        for (int i = 0; i < count; i++)
        {
            int color = file._colors[i];
            int[] plane = decoded[file._palette is not null ? file._map[color].Component : color];
            int[]? table = file._palette is not null && file._map[color].Kind == 1
                ? file._palette[file._map[color].Place] : null;
            long top = (1 << file._bits[i]) - 1;
            planes[i] = new int[pixels];
            for (int j = 0; j < pixels; j++)
            {
                int v = table is not null ? table[Math.Min(plane[j], table.Length - 1)] : plane[j];
                planes[i][j] = top == most ? v : (int)((v * (long)most + top / 2) / top);
            }
        }
        if (file._ycc && count == 3)
        {
            FromYcc(planes, most);
        }
        for (int i = 0; i < count; i++)
        {
            for (int j = 0; j < pixels; j++)
            {
                int at = (j * count + i) * wide;
                if (wide == 2)
                {
                    output[at++] = (byte)(planes[i][j] >> 8);
                }
                output[at] = (byte)planes[i][j];
            }
        }
        return output;
    }

    /// <summary>sYCC as sRGB.</summary>
    private static void FromYcc(int[][] planes, int most)
    {
        int half = (most + 1) / 2;
        int Clip(double v) => (int)Math.Min(Math.Max(Math.Floor(v + 0.5), 0), most);
        for (int i = 0; i < planes[0].Length; i++)
        {
            int y = planes[0][i], u = planes[1][i] - half, v = planes[2][i] - half;
            planes[0][i] = Clip(y + 1.402 * v);
            planes[1][i] = Clip(y - 0.344136 * u - 0.714136 * v);
            planes[2][i] = Clip(y + 1.772 * u);
        }
    }
}
