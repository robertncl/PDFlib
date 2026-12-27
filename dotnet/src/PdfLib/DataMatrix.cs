using System.Text;

namespace PdfLib;

/// <summary>
/// A Data Matrix symbol (ISO/IEC 16022) with the error correction ECC 200. The smallest symbol that
/// holds the data is used: a square one, or a rectangular one that is wider than tall (up to 49
/// codewords). Text outside ISO 8859-1 is encoded as UTF-8, and the symbol says so.
/// </summary>
public sealed class DataMatrix : Barcode
{
    /// <summary>A size of symbol: of the whole, of one data region, and its codewords (ISO/IEC 16022, table 7).</summary>
    private readonly record struct Size(int Rows, int Columns, int Height, int Width, int Data, int Correction, int Blocks);

    private static readonly Size[] Square =
    {
        new(10, 10, 8, 8, 3, 5, 1), new(12, 12, 10, 10, 5, 7, 1), new(14, 14, 12, 12, 8, 10, 1),
        new(16, 16, 14, 14, 12, 12, 1), new(18, 18, 16, 16, 18, 14, 1), new(20, 20, 18, 18, 22, 18, 1),
        new(22, 22, 20, 20, 30, 20, 1), new(24, 24, 22, 22, 36, 24, 1), new(26, 26, 24, 24, 44, 28, 1),
        new(32, 32, 14, 14, 62, 36, 1), new(36, 36, 16, 16, 86, 42, 1), new(40, 40, 18, 18, 114, 48, 1),
        new(44, 44, 20, 20, 144, 56, 1), new(48, 48, 22, 22, 174, 68, 1), new(52, 52, 24, 24, 204, 42, 2),
        new(64, 64, 14, 14, 280, 56, 2), new(72, 72, 16, 16, 368, 36, 4), new(80, 80, 18, 18, 456, 48, 4),
        new(88, 88, 20, 20, 576, 56, 4), new(96, 96, 22, 22, 696, 68, 4), new(104, 104, 24, 24, 816, 56, 6),
        new(120, 120, 18, 18, 1050, 68, 6), new(132, 132, 20, 20, 1304, 62, 8), new(144, 144, 22, 22, 1558, 62, 10),
    };

    private static readonly Size[] Rectangular =
    {
        new(8, 18, 6, 16, 5, 7, 1), new(8, 32, 6, 14, 10, 11, 1), new(12, 26, 10, 24, 16, 14, 1),
        new(12, 36, 10, 16, 22, 18, 1), new(16, 36, 14, 16, 32, 24, 1), new(16, 48, 14, 22, 49, 28, 1),
    };

    private const int Fnc1 = 256; // stands for the function character among the character codes

    // The encodation schemes, in the order ties are broken in.
    private const int Ascii = 0, C40 = 1, TextScheme = 2, X12 = 3, Edifact = 4, Bytes = 5;
    private static readonly int[] Latch = { 0, 230, 239, 238, 240, 231 };
    private const int Unlatch = 254;
    private const int Pad = 129;
    private const int Inf = 1 << 30;

    private readonly string _text;
    private readonly bool[,] _modules;

    /// <summary>A symbol of the text <paramref name="data"/>.</summary>
    public DataMatrix(string data, bool rectangular = false)
        : this(data ?? throw new ArgumentException("Data Matrix data is text or bytes", nameof(data)),
            IsLatin1(data) ? Array.Empty<int>() : new[] { 241, 27 }, // 27: the characters are in UTF-8
            (IsLatin1(data) ? Encoding.Latin1 : Encoding.UTF8).GetBytes(data).Select(b => (int)b).ToArray(), rectangular)
    {
    }

    /// <summary>A symbol of the bytes <paramref name="data"/>.</summary>
    public DataMatrix(byte[] data, bool rectangular = false)
        : this(Encoding.Latin1.GetString(data ?? throw new ArgumentException("Data Matrix data is text or bytes", nameof(data))),
            Array.Empty<int>(), data.Select(b => (int)b).ToArray(), rectangular)
    {
    }

    private DataMatrix(string text, int[] prefix, int[] codes, bool rectangular)
    {
        if (codes.Length == 0)
        {
            throw new ArgumentException("a Data Matrix symbol needs at least one character", "data");
        }
        _text = text;
        if (codes.Length <= 3200) // digits, two in a codeword, are the most that fit
        {
            Words words = Shortest(codes, prefix);
            foreach (Size size in rectangular ? Rectangular : Square)
            {
                if (words.Fitted(size.Data) is { } fitted)
                {
                    _modules = Symbol(WithCorrection(fitted, size), size);
                    return;
                }
            }
        }
        throw new ArgumentException($"too much data for a {(rectangular ? "rectangular " : "")}Data Matrix symbol", "data");
    }

    /// <summary>
    /// A GS1 DataMatrix symbol. <paramref name="data"/> is written as people read it, with the
    /// application identifiers in parentheses: <c>"(01)09501101530003(17)271231(10)AB-123"</c>.
    /// </summary>
    public static DataMatrix Gs1(string data, bool rectangular = false)
    {
        var codes = new List<int>();
        foreach (var (text, last) in PdfLib.Gs1.Elements(data))
        {
            codes.AddRange(text.Select(c => (int)c));
            if (!last)
            {
                codes.Add(Fnc1);
            }
        }
        return new DataMatrix(data, new[] { 232 }, codes.ToArray(), rectangular);
    }

    private static bool IsLatin1(string data) => data.All(c => c < 256);

    /// <inheritdoc/>
    public override string Text => _text;

    /// <inheritdoc/>
    public override int Columns => _modules.GetLength(1);

    /// <inheritdoc/>
    public override int Rows => _modules.GetLength(0);

    /// <summary>Whether the module at <paramref name="row"/> (from the top) and <paramref name="column"/> is dark.</summary>
    public bool IsDark(int row, int column) => _modules[row, column];

    internal override double DefaultHeight(double width) => width * Rows / Columns;

    internal override List<(int Row, int Column, int Length)> Runs() => ModuleRuns(_modules);

    // -- Encodation (5.2) ----------------------------------------------------

    private static bool IsDigit(int code) => code is >= '0' and <= '9';

    /// <summary>The values of a character in C40, Text or X12 (tables 3 to 5), or null if X12 lacks it.</summary>
    private static int[]? Values(int scheme, int code)
    {
        if (scheme == X12 && code != ' ' && !IsDigit(code))
        {
            return code switch
            {
                '\r' => new[] { 0 },
                '*' => new[] { 1 },
                '>' => new[] { 2 },
                >= 'A' and <= 'Z' => new[] { code - 'A' + 14 },
                _ => null,
            };
        }
        int letters = scheme == C40 ? 'A' : 'a';
        return code switch
        {
            Fnc1 => new[] { 1, 27 },
            > 127 => new[] { 1, 30 }.Concat(Values(scheme, code - 128)!).ToArray(),
            ' ' => new[] { 3 },
            >= '0' and <= '9' => new[] { code - '0' + 4 },
            _ when code >= letters && code < letters + 26 => new[] { code - letters + 14 },
            < 32 => new[] { 0, code },
            <= 47 => new[] { 1, code - 33 },
            <= 64 => new[] { 1, code - 43 },
            >= 91 and <= 95 => new[] { 1, code - 69 },
            _ => new[] { 2, code >= 96 ? code - 96 : code - 64 },
        };
    }

    private static bool IsPair(int[] codes, int i) => i + 1 < codes.Length && IsDigit(codes[i]) && IsDigit(codes[i + 1]);

    /// <summary><paramref name="prefix"/> and the codewords of <paramref name="codes"/>, as few as the schemes allow.</summary>
    private static Words Shortest(int[] codes, int[] prefix)
    {
        int n = codes.Length;
        // Backwards, for codes[i..]: asciiCost[i] is the fewest codewords from the ASCII scheme, and
        // choice[i] the scheme to go on in; triples[s][i, p] the fewest in scheme s when p values wait
        // for a triple, and quads[i, p] the same for EDIFACT, which has four characters in three codewords.
        var asciiCost = new int[n + 1];
        var choice = new int[n + 1];
        var until = new int[n + 1]; // where a run of bytes that starts here ends
        var values = new List<int[]?>[4];
        var triples = new int[4][,];
        var leave = new bool[4][]; // whether to unlatch here
        var quads = new int[n + 1, 4];
        var leaveQuads = new bool[n + 1, 4];
        for (int s = C40; s <= X12; s++)
        {
            int scheme = s;
            values[s] = codes.Select(c => Values(scheme, c)).ToList();
            triples[s] = new int[n + 1, 3];
            leave[s] = new bool[n + 1];
            for (int i = 0; i < n; i++)
            {
                for (int p = 0; p < 3; p++)
                {
                    triples[s][i, p] = Inf;
                }
            }
            triples[s][n, 1] = Inf;
            triples[s][n, 2] = s == X12 ? Inf : 2;
        }
        for (int p = 0; p < 4; p++)
        {
            for (int i = 0; i < n; i++)
            {
                quads[i, p] = Inf;
            }
            quads[n, p] = p == 0 ? 0 : Math.Min(p + 1, 3);
        }
        int stop = n; // the next function character: a run of bytes cannot hold it
        int far = Inf, farEnd = n; // the least of asciiCost[j] + j for i + 250 <= j <= stop, and that j
        for (int i = n - 1; i >= 0; i--)
        {
            int best;
            if (codes[i] == Fnc1)
            {
                stop = i;
                far = Inf;
                best = 1 + asciiCost[i + 1];
            }
            else if (IsPair(codes, i))
            {
                best = 1 + asciiCost[i + 2];
            }
            else
            {
                best = (codes[i] < 128 ? 1 : 2) + asciiCost[i + 1];
            }
            int kind = Ascii;
            for (int s = C40; s <= X12; s++)
            {
                if (values[s][i] is not { } v)
                {
                    continue;
                }
                for (int p = 0; p < 3; p++)
                {
                    triples[s][i, p] = Math.Min(Inf, (p + v.Length) / 3 * 2 + triples[s][i + 1, (p + v.Length) % 3]);
                }
                if (1 + triples[s][i, 0] < best)
                {
                    best = 1 + triples[s][i, 0];
                    kind = s;
                }
            }
            if (codes[i] is >= 32 and <= 94)
            {
                for (int p = 0; p < 3; p++)
                {
                    quads[i, p] = quads[i + 1, p + 1];
                }
                quads[i, 3] = 3 + quads[i + 1, 0];
                if (1 + quads[i, 0] < best)
                {
                    best = 1 + quads[i, 0];
                    kind = Edifact;
                }
            }
            if (i + 250 <= stop && asciiCost[i + 250] + i + 250 <= far)
            {
                far = asciiCost[i + 250] + i + 250;
                farEnd = i + 250;
            }
            int total = far + 3 - i, end = farEnd;
            for (int j = i + 1; j <= Math.Min(stop, i + 249); j++)
            {
                if (2 + j - i + asciiCost[j] < total)
                {
                    total = 2 + j - i + asciiCost[j];
                    end = j;
                }
            }
            if (total < best)
            {
                best = total;
                kind = Bytes;
                until[i] = end;
            }
            asciiCost[i] = best;
            choice[i] = kind;
            for (int s = C40; s <= X12; s++)
            {
                if (1 + best < triples[s][i, 0])
                {
                    triples[s][i, 0] = 1 + best;
                    leave[s][i] = true;
                }
            }
            for (int p = 0; p < 4; p++)
            {
                int unlatch = Math.Min(p + 1, 3);
                if (unlatch + best < quads[i, p])
                {
                    quads[i, p] = unlatch + best;
                    leaveQuads[i, p] = true;
                }
            }
        }
        var words = new Words(prefix);
        for (int i = 0; i < n;)
        {
            int scheme = choice[i];
            if (scheme == Ascii)
            {
                i += AddAscii(codes, i, words.List);
                continue;
            }
            words.List.Add(Latch[scheme]);
            if (scheme == Bytes)
            {
                AddBytes(codes, i, until[i], words);
                i = until[i];
            }
            else
            {
                i = scheme == Edifact ? AddQuads(codes, i, leaveQuads, words)
                    : AddTriples(codes, i, values[scheme], leave[scheme], words);
            }
        }
        return words;
    }

    private static void AddBytes(int[] codes, int start, int end, Words words)
    {
        int length = end - start;
        if (length < 250)
        {
            words.AddByte(length);
        }
        else
        {
            words.AddByte(length / 250 + 249);
            words.AddByte(length % 250);
        }
        for (int i = start; i < end; i++)
        {
            words.AddByte(codes[i]);
        }
    }

    /// <summary>Adds characters in EDIFACT, and returns the index after them.</summary>
    private static int AddQuads(int[] codes, int start, bool[,] leave, Words words)
    {
        int i = start, waiting = 0, bits = 0;
        while (i < codes.Length && !leave[i, waiting])
        {
            bits = bits << 6 | codes[i++] & 63;
            if (++waiting == 4)
            {
                words.AddBits(bits, 3);
                waiting = 0;
                bits = 0;
            }
            if (waiting == 0)
            {
                words.Mark(codes, i, 2);
            }
        }
        if (waiting > 0 || i < codes.Length)
        {
            words.AddBits((bits << 6 | 31) << 6 * (3 - waiting), Math.Min(3, waiting + 1));
        }
        else
        {
            words.UnlatchWord = 31 << 2;
        }
        return i;
    }

    /// <summary>Adds characters in C40, Text or X12, and returns the index after them.</summary>
    private static int AddTriples(int[] codes, int start, List<int[]?> values, bool[] leave, Words words)
    {
        int i = start, waiting = 0, sum = 0;
        while (i < codes.Length && (waiting > 0 || !leave[i]))
        {
            foreach (int value in values[i++]!)
            {
                sum = 40 * sum + value;
                if (++waiting == 3)
                {
                    words.AddTriple(sum);
                    waiting = 0;
                    sum = 0;
                }
            }
            if (waiting == 0)
            {
                words.Mark(codes, i, 1);
            }
        }
        if (waiting > 0)
        {
            words.AddTriple(40 * sum); // two values, and the first shift
        }
        if (i < codes.Length)
        {
            words.List.Add(Unlatch);
        }
        else
        {
            words.UnlatchWord = Unlatch;
        }
        return i;
    }

    /// <summary>Adds the next character, or two digits, in the ASCII scheme. Returns how many it was.</summary>
    private static int AddAscii(int[] codes, int i, List<int> words)
    {
        if (codes[i] == Fnc1)
        {
            words.Add(232);
        }
        else if (IsPair(codes, i))
        {
            words.Add((codes[i] - '0') * 10 + codes[i + 1] - '0' + 130);
            return 2;
        }
        else if (codes[i] < 128)
        {
            words.Add(codes[i] + 1);
        }
        else
        {
            words.Add(235);
            words.Add(codes[i] - 127);
        }
        return 1;
    }

    /// <summary>The codewords of some data, before padding.</summary>
    private sealed class Words
    {
        // Where the last scheme had no value waiting, and the codewords after it if the rest is ASCII.
        // If no more than _room codewords of the symbol are left there, a reader goes back to ASCII by itself.
        private int _at;
        private List<int>? _rest;
        private int _room;

        public Words(int[] prefix) => List = new List<int>(prefix);

        public List<int> List { get; }

        /// <summary>What must come before padding, or null.</summary>
        public int? UnlatchWord { get; set; }

        public void AddByte(int value) => List.Add((value + 149 * (List.Count + 1) % 255 + 1) % 256);

        public void AddBits(int bits, int count)
        {
            for (int i = 0; i < count; i++)
            {
                List.Add(bits >> 16 - 8 * i & 255);
            }
        }

        public void AddTriple(int sum)
        {
            List.Add((sum + 1) / 256);
            List.Add((sum + 1) % 256);
        }

        public void Mark(int[] codes, int i, int room)
        {
            _rest = null;
            if (codes.Length - i <= 4)
            {
                _at = List.Count;
                _room = room;
                _rest = new List<int>();
                while (i < codes.Length)
                {
                    i += AddAscii(codes, i, _rest);
                }
            }
        }

        /// <summary>The <paramref name="count"/> codewords of a symbol, with padding (5.2.3), or null if they do not fit.</summary>
        public int[]? Fitted(int count)
        {
            var all = new List<int>(List);
            if (_rest is not null && _at + _rest.Count <= count && count <= _at + _room && (_rest.Count > 0 || _room == 2))
            {
                all.RemoveRange(_at, all.Count - _at);
                all.AddRange(_rest);
            }
            else if (all.Count > count)
            {
                return null;
            }
            else if (UnlatchWord is { } unlatch && all.Count < count)
            {
                all.Add(unlatch);
            }
            if (all.Count < count)
            {
                all.Add(Pad);
            }
            while (all.Count < count)
            {
                int value = Pad + 149 * (all.Count + 1) % 253 + 1;
                all.Add(value <= 254 ? value : value - 254);
            }
            return all.ToArray();
        }
    }

    // -- Error correction (5.7) ----------------------------------------------

    // Powers of 2 in GF(256) with the polynomial x^8 + x^5 + x^3 + x^2 + 1.
    private static readonly int[] Exp = Powers();
    private static readonly int[] Log = Logarithms();

    private static int[] Powers()
    {
        var exp = new int[510];
        exp[0] = 1;
        for (int i = 1; i < exp.Length; i++)
        {
            exp[i] = exp[i - 1] << 1 ^ ((exp[i - 1] & 128) != 0 ? 0x12D : 0);
        }
        return exp;
    }

    private static int[] Logarithms()
    {
        var log = new int[256];
        for (int i = 0; i < 255; i++)
        {
            log[Exp[i]] = i;
        }
        return log;
    }

    /// <summary><paramref name="words"/> and their error correction codewords. The codewords of the blocks take turns.</summary>
    private static int[] WithCorrection(int[] words, Size size)
    {
        int degree = size.Correction;
        var generator = new int[degree + 1]; // the highest power first
        generator[0] = 1;
        for (int i = 1; i <= degree; i++) // times (x + 2^i)
        {
            for (int k = i; k > 0; k--)
            {
                generator[k] ^= generator[k - 1] != 0 ? Exp[Log[generator[k - 1]] + i] : 0;
            }
        }
        var all = new int[words.Length + degree * size.Blocks];
        words.CopyTo(all, 0);
        for (int block = 0; block < size.Blocks; block++)
        {
            var rest = new int[degree + 1];
            for (int i = block; i < words.Length; i += size.Blocks)
            {
                int factor = words[i] ^ rest[0];
                Array.Copy(rest, 1, rest, 0, degree);
                for (int k = 0; k < degree && factor != 0; k++)
                {
                    rest[k] ^= Exp[Log[generator[k + 1]] + Log[factor]];
                }
            }
            int to = words.Length + (block + size.Blocks - words.Length % size.Blocks) % size.Blocks;
            for (int k = 0; k < degree; k++)
            {
                all[to + k * size.Blocks] = rest[k];
            }
        }
        return all;
    }

    // -- Placement (annex F) -------------------------------------------------

    // The modules of a codeword from its highest bit, as rows and columns from the lowest bit's module.
    private static readonly (int Row, int Column)[] CodewordShape =
    {
        (-2, -2), (-2, -1), (-1, -2), (-1, -1), (-1, 0), (0, -2), (0, -1), (0, 0),
    };

    // The four shapes in the corners, from the edges: a negative number counts from the end.
    private static readonly (int Row, int Column)[][] Corners =
    {
        new[] { (-1, 0), (-1, 1), (-1, 2), (0, -2), (0, -1), (1, -1), (2, -1), (3, -1) },
        new[] { (-3, 0), (-2, 0), (-1, 0), (0, -4), (0, -3), (0, -2), (0, -1), (1, -1) },
        new[] { (-3, 0), (-2, 0), (-1, 0), (0, -2), (0, -1), (1, -1), (2, -1), (3, -1) },
        new[] { (-1, 0), (-1, -1), (0, -3), (0, -2), (0, -1), (1, -3), (1, -2), (1, -1) },
    };

    /// <summary>The codewords in the data modules of a symbol.</summary>
    private static bool[,] Placed(int[] words, int rows, int columns)
    {
        var taken = new bool[rows, columns];
        var dark = new bool[rows, columns];
        int next = 0;

        void Put(int row, int column, int bit)
        {
            taken[row, column] = true;
            dark[row, column] = (words[next] >> 7 - bit & 1) == 1;
        }

        void Corner(int shape)
        {
            for (int bit = 0; bit < 8; bit++)
            {
                var (r, c) = Corners[shape][bit];
                Put(r < 0 ? r + rows : r, c < 0 ? c + columns : c, bit);
            }
            next++;
        }

        void Place(int row, int column)
        {
            if (row < 0 || row >= rows || column < 0 || column >= columns || taken[row, column])
            {
                return;
            }
            for (int bit = 0; bit < 8; bit++)
            {
                int r = row + CodewordShape[bit].Row, c = column + CodewordShape[bit].Column;
                if (r < 0) // what leaves at one edge comes back at the other, shifted
                {
                    r += rows;
                    c += 4 - (rows + 4) % 8;
                }
                if (c < 0)
                {
                    c += columns;
                    r += 4 - (columns + 4) % 8;
                }
                Put(r, c, bit);
            }
            next++;
        }

        int y = 4, x = 0;
        while (y < rows || x < columns)
        {
            if (x == 0 && y == rows)
            {
                Corner(0);
            }
            else if (x == 0 && y == rows - 2 && columns % 4 != 0)
            {
                Corner(1);
            }
            if (x == 0 && y == rows - 2 && columns % 8 == 4)
            {
                Corner(2);
            }
            else if (x == 2 && y == rows + 4 && columns % 8 == 0)
            {
                Corner(3);
            }
            for (; y >= 0 && x < columns; y -= 2, x += 2) // up and to the right
            {
                Place(y, x);
            }
            y += 1;
            x += 3;
            for (; y < rows && x >= 0; y += 2, x -= 2) // down and to the left
            {
                Place(y, x);
            }
            y += 3;
            x += 1;
        }
        if (!taken[rows - 1, columns - 1]) // a corner that no codeword reaches
        {
            dark[rows - 1, columns - 1] = true;
            dark[rows - 2, columns - 2] = true;
        }
        return dark;
    }

    /// <summary>The modules: the data, in regions with a finder pattern round each.</summary>
    private static bool[,] Symbol(int[] words, Size size)
    {
        int height = size.Height, width = size.Width;
        bool[,] data = Placed(words, size.Rows / (height + 2) * height, size.Columns / (width + 2) * width);
        var modules = new bool[size.Rows, size.Columns];
        for (int row = 0; row < size.Rows; row++)
        {
            int r = row % (height + 2);
            for (int column = 0; column < size.Columns; column++)
            {
                int c = column % (width + 2);
                modules[row, column] = c == 0 || r == height + 1 ? true
                    : r == 0 ? c % 2 == 0
                    : c == width + 1 ? r % 2 == 1
                    : data[row / (height + 2) * height + r - 1, column / (width + 2) * width + c - 1];
            }
        }
        return modules;
    }
}
