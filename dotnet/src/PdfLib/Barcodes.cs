using System.Text;

namespace PdfLib;

/// <summary>
/// A barcode's modules, to draw at any size: a <see cref="LinearBarcode"/>,
/// a <see cref="QRCode"/> (ISO/IEC 18004), a <see cref="DataMatrix"/>, a <see cref="PDF417"/> or a <see cref="PostalBarcode"/>.
/// <see cref="Shape(double, double, double, double)"/> turns them into a <see cref="PdfLib.Shape"/>
/// of rectangles, and <see cref="Page.DrawBarcode(Barcode, double, double, double, double?, Paint?, string?)"/>
/// fills it. Quiet zones (11 modules beside EAN and UPC, 10 beside other linear barcodes, 4 around a
/// QR Code, 1 around Data Matrix, 2 around PDF417, and 1/8 inch beside postal barcodes) are not drawn: leave them clear.
/// </summary>
public abstract class Barcode
{
    private protected Barcode()
    {
    }

    /// <summary>What the barcode says, as text: the alternate description when it is tagged.</summary>
    public abstract string Text { get; }

    /// <summary>The symbol's width in modules.</summary>
    public abstract int Columns { get; }

    /// <summary>The symbol's height in modules (1 for a linear barcode).</summary>
    public abstract int Rows { get; }

    /// <summary>The dark modules as runs: row from the top, first column, length.</summary>
    internal abstract List<(int Row, int Column, int Length)> Runs();

    /// <summary>The rectangles to draw: row from the top, first column, length, height.</summary>
    internal virtual List<(int Row, int Column, int Length, int Height)> Rectangles() =>
        Runs().Select(r => (r.Row, r.Column, r.Length, 1)).ToList();

    /// <summary>The dark modules of a matrix as runs.</summary>
    private protected static List<(int Row, int Column, int Length)> ModuleRuns(bool[,] modules)
    {
        var runs = new List<(int, int, int)>();
        int columns = modules.GetLength(1);
        for (int row = 0; row < modules.GetLength(0); row++)
        {
            int column = 0;
            while (column < columns)
            {
                int start = column;
                while (column < columns && modules[row, column])
                {
                    column++;
                }
                if (column > start)
                {
                    runs.Add((row, start, column - start));
                }
                else
                {
                    column++;
                }
            }
        }
        return runs;
    }

    /// <summary>The height of a symbol <paramref name="width"/> points wide, if none is given.</summary>
    internal virtual double DefaultHeight(double width) => width;

    /// <summary>
    /// The dark modules as rectangles, the symbol's lower-left corner at (x, y),
    /// <paramref name="width"/> by <paramref name="height"/> points.
    /// </summary>
    public Shape Shape(double x, double y, double width, double height)
    {
        CheckExtent(width, nameof(width));
        CheckExtent(height, nameof(height));
        var shape = new Shape();
        double moduleWidth = width / Columns;
        double moduleHeight = height / Rows;
        foreach (var (row, column, length, rows) in Rectangles())
        {
            shape.Rect(x + column * moduleWidth, y + (Rows - rows - row) * moduleHeight, length * moduleWidth, rows * moduleHeight);
        }
        return shape;
    }

    internal static void CheckExtent(double value, string name)
    {
        if (!(value > 0) || double.IsPositiveInfinity(value))
        {
            throw new ArgumentException($"{name} must be a positive finite number", name);
        }
    }
}

/// <summary>
/// A Code 128 barcode (ISO/IEC 15417) of ASCII characters (0 to 127). The code sets are chosen to
/// make the symbol as short as possible: runs of digits go in pairs in code set C, and a lone
/// character of the other set is shifted rather than switched to.
/// </summary>
public sealed class Code128 : LinearBarcode
{
    // The widths of the bars and spaces of each symbol value, alternately, starting with a bar
    // (ISO/IEC 15417, table 1): values 0-102, then Start A, Start B, Start C, and Stop.
    internal static readonly string[] Patterns =
    {
        "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312", "132212", "221213",
        "221312", "231212", "112232", "122132", "122231", "113222", "123122", "123221", "223211", "221132",
        "221231", "213212", "223112", "312131", "311222", "321122", "321221", "312212", "322112", "322211",
        "212123", "212321", "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
        "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121", "313121", "211331",
        "231131", "213113", "213311", "213131", "311123", "311321", "331121", "312113", "312311", "332111",
        "314111", "221411", "431111", "111224", "111422", "121124", "121421", "141122", "141221", "112214",
        "112412", "122114", "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
        "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112", "421211", "212141",
        "214121", "412121", "111143", "111341", "131141", "114113", "114311", "411113", "411311", "113141",
        "114131", "311141", "411131", "211412", "211214", "211232", "2331112",
    };

    private const int Stop = 106;
    private const int ShiftValue = 98;
    private const int Fnc1 = 102; // in all three code sets
    private const int Fnc1Code = 128; // stands for it among the character codes
    private const int SetC = 0, SetB = 1, SetA = 2; // in the order ties are broken in
    private static readonly int[] Start = { 105, 104, 103 };
    private const int Inf = 1 << 30;
    private const int Pair = 0, Char = 1, Shifted = 2, Function = 3;

    private readonly string _text;
    private readonly int[] _values;

    /// <summary>A Code 128 barcode of <paramref name="data"/>.</summary>
    public Code128(string data)
        : this(data, CharacterCodes(data))
    {
    }

    private Code128(string text, int[] codes)
    {
        _text = text;
        _values = Encode(codes);
        foreach (int value in _values)
        {
            Add(Patterns[value]);
        }
        Caption(text);
    }

    /// <summary>
    /// A GS1-128 barcode, as on cartons and pallets. <paramref name="data"/> is written as people
    /// read it, with the application identifiers in parentheses:
    /// <c>"(01)09501101530003(17)271231(10)AB-123"</c>.
    /// </summary>
    public static Code128 Gs1(string data)
    {
        var codes = new List<int> { Fnc1Code };
        int characters = 0;
        foreach (var (text, last) in PdfLib.Gs1.Elements(data))
        {
            characters += text.Length;
            codes.AddRange(text.Select(c => (int)c));
            if (!last)
            {
                codes.Add(Fnc1Code);
            }
        }
        if (characters > 48)
        {
            throw new ArgumentException("a GS1-128 barcode holds at most 48 characters", nameof(data));
        }
        return new Code128(data, codes.ToArray());
    }

    private static int[] CharacterCodes(string data)
    {
        if (data is null)
        {
            throw new ArgumentException("Code 128 data is a string", nameof(data));
        }
        if (data.Length == 0)
        {
            throw new ArgumentException("Code 128 needs at least one character", nameof(data));
        }
        if (data.Length > 10000)
        {
            throw new ArgumentException("Code 128 data is limited to 10,000 characters", nameof(data));
        }
        if (data.Any(c => c > 127))
        {
            throw new ArgumentException("Code 128 encodes ASCII characters only", nameof(data));
        }
        return data.Select(c => (int)c).ToArray();
    }

    /// <inheritdoc/>
    public override string Text => _text;

    /// <summary>The symbol values: start, data, check and stop.</summary>
    public IReadOnlyList<int> Values => _values;

    /// <summary>The value of the character <paramref name="ch"/> in code set A or B, or -1 if the set lacks it.</summary>
    private static int Value(int set, int ch)
    {
        if (set == SetA)
        {
            if (ch is >= 32 and <= 95)
            {
                return ch - 32;
            }
            return ch < 32 ? ch + 64 : -1;
        }
        return ch is >= 32 and <= 127 ? ch - 32 : -1;
    }

    private static bool IsDigit(int c) => c is >= 48 and <= 57;

    /// <summary>The symbol values with the fewest symbols, as the Python and Java versions choose them.</summary>
    private static int[] Encode(int[] codes)
    {
        int n = codes.Length;
        // For codes[i:] with code set s current: direct is the fewest symbols when the first one
        // encodes data (how says how), cost the fewest when it may switch sets first (to target).
        var direct = new int[n + 1, 3];
        var cost = new int[n + 1, 3];
        var how = new int[n, 3];
        var target = new int[n, 3];
        for (int i = n - 1; i >= 0; i--)
        {
            bool pair = i + 1 < n && IsDigit(codes[i]) && IsDigit(codes[i + 1]);
            for (int s = 0; s < 3; s++)
            {
                int best = Inf, kind = -1;
                if (codes[i] == Fnc1Code)
                {
                    best = 1 + cost[i + 1, s];
                    kind = Function;
                }
                else if (s == SetC)
                {
                    if (pair)
                    {
                        best = 1 + cost[i + 2, SetC];
                        kind = Pair;
                    }
                }
                else if (Value(s, codes[i]) >= 0)
                {
                    best = 1 + cost[i + 1, s];
                    kind = Char;
                }
                else
                {
                    best = 2 + cost[i + 1, s];
                    kind = Shifted;
                }
                direct[i, s] = best;
                how[i, s] = kind;
            }
            for (int s = 0; s < 3; s++)
            {
                int best = direct[i, s], to = -1;
                for (int t = 0; t < 3; t++)
                {
                    if (t != s && 1 + direct[i, t] < best)
                    {
                        best = 1 + direct[i, t];
                        to = t;
                    }
                }
                cost[i, s] = best;
                target[i, s] = to;
            }
        }
        int current = SetC;
        for (int s = 1; s < 3; s++)
        {
            if (direct[0, s] < direct[0, current])
            {
                current = s;
            }
        }
        var values = new List<int> { Start[current] };
        int at = 0;
        while (at < n)
        {
            if (at > 0 && target[at, current] >= 0)
            {
                int to = target[at, current];
                values.Add(to == SetC ? 99 : to == SetB ? 100 : 101);
                current = to;
            }
            switch (how[at, current])
            {
                case Pair:
                    values.Add((codes[at] - 48) * 10 + codes[at + 1] - 48);
                    at += 2;
                    break;
                case Char:
                    values.Add(Value(current, codes[at]));
                    at++;
                    break;
                case Function:
                    values.Add(Fnc1);
                    at++;
                    break;
                default:
                    values.Add(ShiftValue);
                    values.Add(Value(current == SetA ? SetB : SetA, codes[at]));
                    at++;
                    break;
            }
        }
        int check = values[0];
        for (int p = 1; p < values.Count; p++)
        {
            check += p * values[p];
        }
        values.Add(check % 103);
        values.Add(Stop);
        return values.ToArray();
    }
}

/// <summary>The error correction level of a QR Code: about 7%, 15%, 25% or 30% of the symbol can be restored.</summary>
public enum QRLevel
{
    /// <summary>About 7%.</summary>
    L,

    /// <summary>About 15%.</summary>
    M,

    /// <summary>About 25%.</summary>
    Q,

    /// <summary>About 30%.</summary>
    H,
}

/// <summary>
/// A QR Code (ISO/IEC 18004) of text or bytes. The smallest version (size) that holds the data at
/// the error correction level is used. Text of digits only is encoded in numeric mode, text of
/// digits, capitals and <c>" $%*+-./:"</c> in alphanumeric mode, and other text in byte mode: as
/// ISO 8859-1 if it can be, otherwise as UTF-8 with an ECI designator (26) saying so.
/// </summary>
public sealed class QRCode : Barcode
{
    // Error correction codewords in each block, and the number of blocks, by level (L, M, Q, H)
    // and version 1-40 (ISO/IEC 18004, table 9).
    private static readonly int[][] EcPerBlock =
    {
        new[] { 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28,
            28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30 },
        new[] { 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28 },
        new[] { 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30,
            28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30 },
        new[] { 17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28,
            30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30 },
    };

    private static readonly int[][] Blocks =
    {
        new[] { 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8,
            8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25 },
        new[] { 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49 },
        new[] { 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20,
            23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68 },
        new[] { 1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25,
            25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81 },
    };

    // The centers of the alignment patterns, by version (ISO/IEC 18004, annex E).
    private static readonly int[][] Alignment =
    {
        Array.Empty<int>(), new[] { 6, 18 }, new[] { 6, 22 }, new[] { 6, 26 }, new[] { 6, 30 }, new[] { 6, 34 },
        new[] { 6, 22, 38 }, new[] { 6, 24, 42 }, new[] { 6, 26, 46 }, new[] { 6, 28, 50 }, new[] { 6, 30, 54 },
        new[] { 6, 32, 58 }, new[] { 6, 34, 62 }, new[] { 6, 26, 46, 66 }, new[] { 6, 26, 48, 70 },
        new[] { 6, 26, 50, 74 }, new[] { 6, 30, 54, 78 }, new[] { 6, 30, 56, 82 }, new[] { 6, 30, 58, 86 },
        new[] { 6, 34, 62, 90 }, new[] { 6, 28, 50, 72, 94 }, new[] { 6, 26, 50, 74, 98 },
        new[] { 6, 30, 54, 78, 102 }, new[] { 6, 28, 54, 80, 106 }, new[] { 6, 32, 58, 84, 110 },
        new[] { 6, 30, 58, 86, 114 }, new[] { 6, 34, 62, 90, 118 }, new[] { 6, 26, 50, 74, 98, 122 },
        new[] { 6, 30, 54, 78, 102, 126 }, new[] { 6, 26, 52, 78, 104, 130 }, new[] { 6, 30, 56, 82, 108, 134 },
        new[] { 6, 34, 60, 86, 112, 138 }, new[] { 6, 30, 58, 86, 114, 142 }, new[] { 6, 34, 62, 90, 118, 146 },
        new[] { 6, 30, 54, 78, 102, 126, 150 }, new[] { 6, 24, 50, 76, 102, 128, 154 },
        new[] { 6, 28, 54, 80, 106, 132, 158 }, new[] { 6, 32, 58, 84, 110, 136, 162 },
        new[] { 6, 26, 54, 82, 110, 138, 166 }, new[] { 6, 30, 58, 86, 114, 142, 170 },
    };

    private const string Alphanumeric = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

    // GF(256) with the polynomial x^8 + x^4 + x^3 + x^2 + 1, for the Reed-Solomon codes.
    private static readonly int[] Exp = new int[512];
    private static readonly int[] Log = new int[256];

    static QRCode()
    {
        int v = 1;
        for (int i = 0; i < 255; i++)
        {
            Exp[i] = v;
            Log[v] = i;
            v <<= 1;
            if ((v & 0x100) != 0)
            {
                v ^= 0x11D;
            }
        }
        for (int i = 255; i < 512; i++)
        {
            Exp[i] = Exp[i - 255];
        }
    }

    private readonly string _text;
    private readonly bool[,] _modules;

    /// <summary>A QR Code of the text <paramref name="data"/> at <paramref name="level"/>.</summary>
    public QRCode(string data, QRLevel level = QRLevel.M)
        : this(TextBytes(data, out string mode, out bool eci), mode, eci, data, level)
    {
    }

    /// <summary>A QR Code of the bytes <paramref name="data"/>, in byte mode, at <paramref name="level"/>.</summary>
    public QRCode(byte[] data, QRLevel level = QRLevel.M)
        : this((byte[])(data ?? throw new ArgumentNullException(nameof(data))).Clone(), "byte", false,
            Encoding.Latin1.GetString(data), level)
    {
    }

    private QRCode(byte[] raw, string mode, bool eci, string text, QRLevel level)
    {
        if (!Enum.IsDefined(level))
        {
            throw new ArgumentException("level must be L, M, Q or H", nameof(level));
        }
        if (raw.Length > 7089)
        {
            throw new ArgumentException("too much data for a QR Code");
        }
        _text = text;
        Level = level;
        int found = 0, capacity = 0;
        List<bool>? bits = null;
        for (int v = 1; v <= 40; v++)
        {
            capacity = TotalCodewords(v) - EcPerBlock[(int)level][v - 1] * Blocks[(int)level][v - 1];
            bits = Segment(raw, mode, eci, v);
            if (bits.Count <= capacity * 8)
            {
                found = v;
                break;
            }
        }
        if (found == 0)
        {
            throw new ArgumentException($"too much data for a QR Code at level {level}");
        }
        Version = found;
        Size = 17 + 4 * found;
        (Mask, _modules) = Symbol(Codewords(bits!, capacity, level, found), level, found);
    }

    private static byte[] TextBytes(string data, out string mode, out bool eci)
    {
        if (data is null)
        {
            throw new ArgumentException("QR Code data is text or bytes", nameof(data));
        }
        eci = false;
        if (data.Length > 0 && data.All(c => c is >= '0' and <= '9'))
        {
            mode = "numeric";
        }
        else if (data.Length > 0 && data.All(c => Alphanumeric.Contains(c)))
        {
            mode = "alphanumeric";
        }
        else
        {
            mode = "byte";
        }
        if (data.All(c => c < 256))
        {
            return Encoding.Latin1.GetBytes(data);
        }
        eci = true;
        try
        {
            return new UTF8Encoding(false, true).GetBytes(data);
        }
        catch (EncoderFallbackException)
        {
            throw new ArgumentException("QR Code text has an unpaired surrogate", nameof(data));
        }
    }

    /// <inheritdoc/>
    public override string Text => _text;

    /// <summary>The error correction level.</summary>
    public QRLevel Level { get; }

    /// <summary>The version, 1 to 40.</summary>
    public int Version { get; }

    /// <summary>The number of modules on a side: 17 + 4 × version.</summary>
    public int Size { get; }

    /// <summary>The mask pattern applied, 0 to 7.</summary>
    public int Mask { get; }

    /// <summary>Whether the module in <paramref name="row"/> (from the top) and <paramref name="column"/> is dark.</summary>
    public bool IsDark(int row, int column) => _modules[row, column];

    /// <inheritdoc/>
    public override int Columns => Size;

    /// <inheritdoc/>
    public override int Rows => Size;

    internal override List<(int Row, int Column, int Length)> Runs() => ModuleRuns(_modules);

    /// <summary>All codewords of a version: its modules less the function patterns and the format and version information, in bytes.</summary>
    internal static int TotalCodewords(int version)
    {
        int size = 17 + 4 * version;
        int modules = size * size - 3 * 64 - 2 * (size - 16) - 31;
        int aligns = Alignment[version - 1].Length;
        if (aligns > 0)
        {
            modules -= 25 * (aligns * aligns - 3) - 10 * (aligns - 2);
        }
        if (version >= 7)
        {
            modules -= 36;
        }
        return modules / 8;
    }

    private static void Add(List<bool> bits, int value, int count)
    {
        for (int i = count - 1; i >= 0; i--)
        {
            bits.Add(((value >> i) & 1) == 1);
        }
    }

    internal static List<bool> Segment(byte[] raw, string mode, bool eci, int version)
    {
        int group = version <= 9 ? 0 : version <= 26 ? 1 : 2;
        var bits = new List<bool>();
        if (eci)
        {
            Add(bits, 0b0111, 4);
            Add(bits, 26, 8); // UTF-8
        }
        switch (mode)
        {
            case "numeric":
                Add(bits, 0b0001, 4);
                Add(bits, raw.Length, new[] { 10, 12, 14 }[group]);
                for (int i = 0; i < raw.Length; i += 3)
                {
                    int length = Math.Min(3, raw.Length - i);
                    int value = 0;
                    for (int j = 0; j < length; j++)
                    {
                        value = value * 10 + raw[i + j] - '0';
                    }
                    Add(bits, value, new[] { 4, 7, 10 }[length - 1]);
                }
                break;
            case "alphanumeric":
                Add(bits, 0b0010, 4);
                Add(bits, raw.Length, new[] { 9, 11, 13 }[group]);
                int k = 0;
                for (; k + 1 < raw.Length; k += 2)
                {
                    Add(bits, Alphanumeric.IndexOf((char)raw[k]) * 45 + Alphanumeric.IndexOf((char)raw[k + 1]), 11);
                }
                if (k < raw.Length)
                {
                    Add(bits, Alphanumeric.IndexOf((char)raw[k]), 6);
                }
                break;
            default:
                Add(bits, 0b0100, 4);
                Add(bits, raw.Length, new[] { 8, 16, 16 }[group]);
                foreach (byte b in raw)
                {
                    Add(bits, b, 8);
                }
                break;
        }
        return bits;
    }

    /// <summary>The data codewords, padded, split into blocks with their error correction, interleaved.</summary>
    internal static int[] Codewords(List<bool> bits, int capacity, QRLevel level, int version)
    {
        var data = new List<bool>(bits);
        int terminator = Math.Min(4, capacity * 8 - data.Count);
        for (int i = 0; i < terminator; i++)
        {
            data.Add(false);
        }
        while (data.Count % 8 != 0)
        {
            data.Add(false);
        }
        var words = new int[capacity];
        int count = data.Count / 8;
        for (int i = 0; i < count; i++)
        {
            int word = 0;
            for (int j = 0; j < 8; j++)
            {
                word = word << 1 | (data[i * 8 + j] ? 1 : 0);
            }
            words[i] = word;
        }
        int pad = 0xEC;
        for (int i = count; i < capacity; i++)
        {
            words[i] = pad;
            pad ^= 0xEC ^ 0x11;
        }
        int blocks = Blocks[(int)level][version - 1];
        int ec = EcPerBlock[(int)level][version - 1];
        int total = TotalCodewords(version);
        int shortBlocks = blocks - total % blocks;
        int shortLength = total / blocks - ec;
        var dataBlocks = new int[blocks][];
        int at = 0;
        for (int b = 0; b < blocks; b++)
        {
            int length = shortLength + (b < shortBlocks ? 0 : 1);
            dataBlocks[b] = words[at..(at + length)];
            at += length;
        }
        var ecBlocks = dataBlocks.Select(block => ReedSolomon(block, ec)).ToArray();
        var output = new List<int>(total);
        for (int i = 0; i <= shortLength; i++)
        {
            foreach (int[] block in dataBlocks)
            {
                if (i < block.Length)
                {
                    output.Add(block[i]);
                }
            }
        }
        for (int i = 0; i < ec; i++)
        {
            foreach (int[] block in ecBlocks)
            {
                output.Add(block[i]);
            }
        }
        return output.ToArray();
    }

    private static int[] Generator(int degree)
    {
        int[] g = { 1 };
        for (int i = 0; i < degree; i++)
        {
            var next = new int[g.Length + 1];
            for (int j = 0; j < g.Length; j++)
            {
                next[j] ^= g[j];
                if (g[j] != 0)
                {
                    next[j + 1] ^= Exp[Log[g[j]] + i];
                }
            }
            g = next;
        }
        return g[1..];
    }

    private static int[] ReedSolomon(int[] data, int degree)
    {
        int[] generator = Generator(degree);
        var remainder = new int[degree];
        foreach (int b in data)
        {
            int factor = b ^ remainder[0];
            Array.Copy(remainder, 1, remainder, 0, degree - 1);
            remainder[degree - 1] = 0;
            if (factor != 0)
            {
                int log = Log[factor];
                for (int i = 0; i < degree; i++)
                {
                    if (generator[i] != 0)
                    {
                        remainder[i] ^= Exp[log + Log[generator[i]]];
                    }
                }
            }
        }
        return remainder;
    }

    /// <summary><paramref name="value"/> followed by the BCH remainder of it shifted by <paramref name="bits"/>.</summary>
    internal static int Bch(int value, int generator, int bits)
    {
        int Length(int x) => 32 - System.Numerics.BitOperations.LeadingZeroCount((uint)x);
        int top = Length(generator) - 1;
        int remainder = value << bits;
        while (Length(remainder) > top)
        {
            remainder ^= generator << (Length(remainder) - 1 - top);
        }
        return value << bits | remainder;
    }

    private static int LevelBits(QRLevel level) => level switch
    {
        QRLevel.L => 1,
        QRLevel.M => 0,
        QRLevel.Q => 3,
        _ => 2,
    };

    private static (int Mask, bool[,] Modules) Symbol(int[] codewords, QRLevel level, int version)
    {
        int size = 17 + 4 * version;
        var dark = new bool[size, size];
        var function = new bool[size, size];
        void Put(int row, int column, bool value)
        {
            dark[row, column] = value;
            function[row, column] = true;
        }
        foreach (var (top, left) in new[] { (0, 0), (0, size - 7), (size - 7, 0) })
        {
            for (int r = -1; r < 8; r++)
            {
                for (int c = -1; c < 8; c++)
                {
                    int row = top + r, column = left + c;
                    if (row >= 0 && row < size && column >= 0 && column < size)
                    {
                        int ring = Math.Max(Math.Abs(r - 3), Math.Abs(c - 3));
                        Put(row, column, ring != 2 && ring != 4);
                    }
                }
            }
        }
        for (int i = 8; i < size - 8; i++)
        {
            Put(6, i, i % 2 == 0);
            Put(i, 6, i % 2 == 0);
        }
        int[] centers = Alignment[version - 1];
        if (centers.Length > 0)
        {
            int first = centers[0], last = centers[^1];
            foreach (int row in centers)
            {
                foreach (int column in centers)
                {
                    if ((row == first && column == first) || (row == first && column == last)
                        || (row == last && column == first))
                    {
                        continue;
                    }
                    for (int r = -2; r <= 2; r++)
                    {
                        for (int c = -2; c <= 2; c++)
                        {
                            Put(row + r, column + c, Math.Max(Math.Abs(r), Math.Abs(c)) != 1);
                        }
                    }
                }
            }
        }
        for (int i = 0; i < 9; i++)
        {
            function[8, i] = function[i, 8] = true;
        }
        for (int i = 0; i < 8; i++)
        {
            function[8, size - 1 - i] = function[size - 1 - i, 8] = true;
        }
        Put(size - 8, 8, true);
        if (version >= 7)
        {
            int info = Bch(version, 0x1F25, 12);
            for (int i = 0; i < 18; i++)
            {
                bool bit = ((info >> i) & 1) == 1;
                int a = size - 11 + i % 3, b = i / 3;
                Put(b, a, bit); // left of the top-right finder
                Put(a, b, bit); // above the bottom-left finder
            }
        }
        int index = 0, bitCount = codewords.Length * 8;
        for (int right = size - 1; right >= 1; right -= 2)
        {
            if (right == 6)
            {
                right = 5; // the vertical timing pattern
            }
            bool upward = ((right + 1) & 2) == 0;
            for (int step = 0; step < size; step++)
            {
                int row = upward ? size - 1 - step : step;
                for (int column = right; column >= right - 1; column--)
                {
                    if (!function[row, column])
                    {
                        dark[row, column] = index < bitCount && ((codewords[index >> 3] >> (7 - (index & 7))) & 1) == 1;
                        index++;
                    }
                }
            }
        }
        int bestPenalty = int.MaxValue, bestMask = 0;
        bool[,]? best = null;
        for (int m = 0; m < 8; m++)
        {
            var modules = (bool[,])dark.Clone();
            for (int row = 0; row < size; row++)
            {
                for (int column = 0; column < size; column++)
                {
                    if (!function[row, column] && Masked(m, row, column))
                    {
                        modules[row, column] = !modules[row, column];
                    }
                }
            }
            Format(modules, level, m);
            int penalty = Penalty(modules);
            if (penalty < bestPenalty)
            {
                bestPenalty = penalty;
                bestMask = m;
                best = modules;
            }
        }
        return (bestMask, best!);
    }

    /// <summary>Whether the mask pattern inverts the module in row i, column j (ISO/IEC 18004, table 10).</summary>
    private static bool Masked(int mask, int i, int j) => mask switch
    {
        0 => (i + j) % 2 == 0,
        1 => i % 2 == 0,
        2 => j % 3 == 0,
        3 => (i + j) % 3 == 0,
        4 => (i / 2 + j / 3) % 2 == 0,
        5 => (i * j) % 2 + (i * j) % 3 == 0,
        6 => ((i * j) % 2 + (i * j) % 3) % 2 == 0,
        _ => ((i + j) % 2 + (i * j) % 3) % 2 == 0,
    };

    private static void Format(bool[,] modules, QRLevel level, int mask)
    {
        int size = modules.GetLength(0);
        int info = Bch(LevelBits(level) << 3 | mask, 0x537, 10) ^ 0x5412;
        var bit = new bool[15];
        for (int i = 0; i < 15; i++)
        {
            bit[i] = ((info >> i) & 1) == 1;
        }
        for (int i = 0; i < 6; i++)
        {
            modules[i, 8] = bit[i];
        }
        modules[7, 8] = bit[6];
        modules[8, 8] = bit[7];
        modules[8, 7] = bit[8];
        for (int i = 9; i < 15; i++)
        {
            modules[8, 14 - i] = bit[i];
        }
        for (int i = 0; i < 8; i++)
        {
            modules[8, size - 1 - i] = bit[i];
        }
        for (int i = 8; i < 15; i++)
        {
            modules[size - 15 + i, 8] = bit[i];
        }
    }

    /// <summary>The mask penalty (ISO/IEC 18004, 7.8.3): runs, blocks, finder-like patterns, balance.</summary>
    private static int Penalty(bool[,] modules)
    {
        int size = modules.GetLength(0);
        int penalty = 0;
        var line = new bool[size];
        for (int pass = 0; pass < 2; pass++)
        {
            for (int k = 0; k < size; k++)
            {
                for (int i = 0; i < size; i++)
                {
                    line[i] = pass == 0 ? modules[k, i] : modules[i, k];
                }
                int run = 1;
                for (int i = 1; i <= size; i++)
                {
                    if (i < size && line[i] == line[i - 1])
                    {
                        run++;
                    }
                    else
                    {
                        if (run >= 5)
                        {
                            penalty += 3 + run - 5;
                        }
                        run = 1;
                    }
                }
                for (int i = 0; i + 6 < size; i++)
                {
                    if (line[i] && !line[i + 1] && line[i + 2] && line[i + 3] && line[i + 4] && !line[i + 5] && line[i + 6])
                    {
                        bool before = true, after = true;
                        for (int j = Math.Max(0, i - 4); j < i; j++)
                        {
                            before &= !line[j];
                        }
                        for (int j = i + 7; j < Math.Min(size, i + 11); j++)
                        {
                            after &= !line[j];
                        }
                        if (before || after)
                        {
                            penalty += 40;
                        }
                    }
                }
            }
        }
        int dark = 0;
        for (int r = 0; r < size; r++)
        {
            for (int c = 0; c < size; c++)
            {
                if (modules[r, c])
                {
                    dark++;
                }
                if (r + 1 < size && c + 1 < size)
                {
                    bool v = modules[r, c];
                    if (modules[r, c + 1] == v && modules[r + 1, c] == v && modules[r + 1, c + 1] == v)
                    {
                        penalty += 3;
                    }
                }
            }
        }
        int total = size * size;
        penalty += 10 * (Math.Abs(20 * dark - 10 * total) / total);
        return penalty;
    }
}
