using System.Text.RegularExpressions;

namespace PdfLib;

/// <summary>
/// A barcode of one row: bars and spaces of different widths, all whole numbers of modules.
/// <see cref="Page.DrawBarcode(LinearBarcode, double, double, double, Font, double?, double?, Paint?, string?)"/>
/// writes its text below the bars.
/// </summary>
public abstract class LinearBarcode : Barcode
{
    // How far a bar reaches when there is text: guards go down into it.
    private protected const int Normal = 0;
    private protected const int Guard = 1;
    private protected const int AddonBar = 2;
    private protected const int MaxLength = 10000;

    private readonly List<(int Width, int Reach)> _elements = new(); // bars and spaces, from a bar
    private readonly List<(string Text, double Center, int Columns, bool Above)> _pieces = new();
    private int _columns;

    private protected LinearBarcode()
    {
    }

    private protected void Add(string widths, int reach = Normal)
    {
        foreach (char c in widths)
        {
            _elements.Add((c - '0', reach));
            _columns += c - '0';
        }
    }

    /// <summary>Adds narrow (0) and wide (1) elements.</summary>
    private protected void AddElements(string pattern, int wide)
    {
        foreach (char c in pattern)
        {
            Add(c == '1' ? wide == 3 ? "3" : "2" : "1");
        }
    }

    private protected void AddPiece(string text, double center, int columns, bool above = false) =>
        _pieces.Add((text, center, columns, above));

    /// <summary>The whole text in the middle; what cannot be written is a space.</summary>
    private protected void Caption(string text) =>
        AddPiece(string.Concat(text.Select(c => c is >= ' ' and < (char)127 ? c : ' ')), _columns / 2.0, _columns);

    /// <summary>The text to write: what, the column of its center, the columns it has room in, and whether it goes above the bars.</summary>
    internal IReadOnlyList<(string Text, double Center, int Columns, bool Above)> Pieces => _pieces;

    /// <summary>The widths of the bars and spaces, alternately, from a bar, in modules.</summary>
    public IReadOnlyList<int> Widths => _elements.Select(e => e.Width).ToArray();

    /// <inheritdoc/>
    public sealed override int Columns => _columns;

    /// <inheritdoc/>
    public sealed override int Rows => 1;

    internal sealed override List<(int Row, int Column, int Length)> Runs() =>
        Bars().Select(b => (0, b.Column, b.Width)).ToList();

    private IEnumerable<(int Column, int Width, int Reach)> Bars()
    {
        int column = 0;
        for (int i = 0; i < _elements.Count; i++)
        {
            var (width, reach) = _elements[i];
            if (i % 2 == 0)
            {
                yield return (column, width, reach);
            }
            column += width;
        }
    }

    internal override double DefaultHeight(double width) => Math.Max(0.15 * width, 18);

    /// <summary>The font size of the text, if none is given and there is room for it.</summary>
    internal virtual double DefaultSize(double width) => 10;

    /// <summary>The bars with <paramref name="room"/> points left for the text: below them, and above those of an add-on.</summary>
    internal Shape ShapeAboveText(double x, double y, double width, double height, double room)
    {
        double module = width / _columns;
        var shape = new Shape();
        foreach (var (column, w, reach) in Bars())
        {
            double bottom = y + room, top = y + height;
            if (reach != Normal)
            {
                bottom -= Math.Min(5 * module, room);
            }
            if (reach == AddonBar)
            {
                top -= room;
            }
            shape.Rect(x + column * module, bottom, w * module, top - bottom);
        }
        return shape;
    }

    internal static bool IsDigits(string text) => text.All(c => c is >= '0' and <= '9');

    internal static void CheckDigits(string data, string name)
    {
        if (string.IsNullOrEmpty(data) || !IsDigits(data))
        {
            throw new ArgumentException($"{name} encodes digits only", nameof(data));
        }
        if (data.Length > MaxLength)
        {
            throw new ArgumentException($"{name} data is limited to 10,000 characters", nameof(data));
        }
    }

    private protected static void CheckText(string data, string name)
    {
        if (string.IsNullOrEmpty(data))
        {
            throw new ArgumentException($"{name} needs at least one character", nameof(data));
        }
        if (data.Length > MaxLength)
        {
            throw new ArgumentException($"{name} data is limited to 10,000 characters", nameof(data));
        }
    }

    private protected static void CheckWide(int wide)
    {
        if (wide is not (2 or 3))
        {
            throw new ArgumentException("wide must be 2 or 3 modules", nameof(wide));
        }
    }

    /// <summary>The check digit of all GS1 numbers: weights 3 and 1 from the right, modulo 10.</summary>
    internal static char Gs1CheckDigit(string digits)
    {
        int total = 0;
        for (int i = 0; i < digits.Length; i++)
        {
            total += (digits[^(i + 1)] - '0') * (i % 2 == 0 ? 3 : 1);
        }
        return (char)('0' + (10 - total % 10) % 10);
    }
}

/// <summary>What the barcodes on products in shops share: EAN and UPC (ISO/IEC 15420), with an add-on symbol if there is one.</summary>
public abstract class RetailBarcode : LinearBarcode
{
    // The widths of space, bar, space, bar of each digit in number set A (ISO/IEC 15420, table 1).
    // Set B is the same backwards, and set C the same with bars and spaces exchanged.
    private static readonly string[] SetA = { "3211", "2221", "2122", "1411", "1132", "1231", "1114", "1312", "1213", "3112" };
    private static readonly string[] Addon2Sets = { "AA", "AB", "BA", "BB" };
    private static readonly string[] Addon5Sets =
    {
        "BBAAA", "BABAA", "BAABA", "BAAAB", "ABBAA", "AABBA", "AAABB", "ABABA", "ABAAB", "AABAB",
    };
    private const string AddonGap = "9"; // modules between a symbol and its add-on, as a width: 7 to 12 are allowed

    private protected RetailBarcode(string digits, string? addon)
    {
        if (addon is not null && (addon.Length is not (2 or 5) || !IsDigits(addon)))
        {
            throw new ArgumentException("an add-on is a string of 2 or 5 digits", nameof(addon));
        }
        Digits = digits;
        Addon = addon;
    }

    /// <summary>The digits of the symbol, with the check digit.</summary>
    public string Digits { get; }

    /// <summary>The digits of the add-on symbol, or null.</summary>
    public string? Addon { get; }

    /// <inheritdoc/>
    public sealed override string Text => Addon is null ? Digits : Digits + " " + Addon;

    /// <summary><paramref name="data"/> with its check digit, which is added or checked.</summary>
    private protected static string Complete(string data, int length, string name)
    {
        CheckDigits(data, name);
        if (data.Length != length - 1 && data.Length != length)
        {
            throw new ArgumentException($"{name} needs {length - 1} digits, or {length} with the check digit", nameof(data));
        }
        string number = data[..(length - 1)];
        char check = Gs1CheckDigit(number);
        if (data.Length == length && data[^1] != check)
        {
            throw new ArgumentException($"the check digit of {data} should be {check}", nameof(data));
        }
        return number + check;
    }

    private protected void Digit(char digit, char set, int reach = Normal)
    {
        string widths = SetA[digit - '0'];
        Add(set == 'B' ? string.Concat(widths.Reverse()) : widths, reach);
    }

    /// <summary>Adds the add-on symbol of two or five digits, if there is one.</summary>
    private protected void Finish()
    {
        if (Addon is not { } addon)
        {
            return;
        }
        Add(AddonGap, AddonBar);
        int start = Columns;
        Add("112", AddonBar);
        int[] d = addon.Select(c => c - '0').ToArray();
        string sets = d.Length == 2
            ? Addon2Sets[(10 * d[0] + d[1]) % 4]
            : Addon5Sets[(3 * (d[0] + d[2] + d[4]) + 9 * (d[1] + d[3])) % 10];
        for (int i = 0; i < addon.Length; i++)
        {
            if (i > 0)
            {
                Add("11", AddonBar);
            }
            Digit(addon[i], sets[i], AddonBar);
        }
        AddPiece(addon, (start + Columns) / 2.0, Columns - start, true);
    }

    internal override double DefaultHeight(double width) => 70 * width / Columns;

    internal sealed override double DefaultSize(double width) => 11 * width / Columns;
}

/// <summary>An EAN-13 barcode, as on products in shops.</summary>
public sealed class EAN13 : RetailBarcode
{
    // Which of the six left digits are in number set B, by the first digit, which is not drawn as bars.
    private static readonly string[] Sets =
    {
        "AAAAAA", "AABABB", "AABBAB", "AABBBA", "ABAABB", "ABBAAB", "ABBBAA", "ABABAB", "ABABBA", "ABBABA",
    };

    /// <summary>
    /// An EAN-13 barcode of 12 digits, or of 13 with the check digit. <paramref name="addon"/> is
    /// the two or five digits of an add-on symbol, as on magazines and books.
    /// </summary>
    public EAN13(string data, string? addon = null)
        : base(Complete(data, 13, "EAN-13"), addon)
    {
        string digits = Digits, sets = Sets[digits[0] - '0'];
        Add("111", Guard);
        for (int i = 1; i < 7; i++)
        {
            Digit(digits[i], sets[i - 1]);
        }
        Add("11111", Guard);
        for (int i = 7; i < 13; i++)
        {
            Digit(digits[i], 'C');
        }
        Add("111", Guard);
        AddPiece(digits[..1], -6, 7);
        AddPiece(digits[1..7], 24, 42);
        AddPiece(digits[7..], 71, 42);
        Finish();
    }
}

/// <summary>An EAN-8 barcode, as on small products in shops.</summary>
public sealed class EAN8 : RetailBarcode
{
    /// <summary>An EAN-8 barcode of 7 digits, or of 8 with the check digit, and an add-on symbol of two or five digits.</summary>
    public EAN8(string data, string? addon = null)
        : base(Complete(data, 8, "EAN-8"), addon)
    {
        string digits = Digits;
        Add("111", Guard);
        for (int i = 0; i < 4; i++)
        {
            Digit(digits[i], 'A');
        }
        Add("11111", Guard);
        for (int i = 4; i < 8; i++)
        {
            Digit(digits[i], 'C');
        }
        Add("111", Guard);
        AddPiece(digits[..4], 17, 28);
        AddPiece(digits[4..], 50, 28);
        Finish();
    }

    internal override double DefaultHeight(double width) => 55 * width / Columns;
}

/// <summary>A UPC-A barcode, as on products in North America.</summary>
public sealed class UPCA : RetailBarcode
{
    /// <summary>A UPC-A barcode of 11 digits, or of 12 with the check digit, and an add-on symbol of two or five digits.</summary>
    public UPCA(string data, string? addon = null)
        : base(Complete(data, 12, "UPC-A"), addon)
    {
        string digits = Digits;
        Add("111", Guard);
        for (int i = 0; i < 6; i++)
        {
            Digit(digits[i], 'A', i == 0 ? Guard : Normal);
        }
        Add("11111", Guard);
        for (int i = 6; i < 12; i++)
        {
            Digit(digits[i], 'C', i == 11 ? Guard : Normal);
        }
        Add("111", Guard);
        AddPiece(digits[..1], -5, 7);
        AddPiece(digits[1..6], 27.5, 35);
        AddPiece(digits[6..11], 67.5, 35);
        AddPiece(digits[11..], 100, 7);
        Finish();
    }
}

/// <summary>A UPC-E barcode, the short form of a UPC-A number with enough zeros.</summary>
public sealed class UPCE : RetailBarcode
{
    // Which of the six digits are in number set B with number system 0, by the check digit; with
    // number system 1, A and B change places.
    private static readonly string[] Sets =
    {
        "BBBAAA", "BBABAA", "BBAABA", "BBAAAB", "BABBAA", "BAABBA", "BAAABB", "BABABA", "BABAAB", "BAABAB",
    };

    /// <summary>
    /// A UPC-E barcode of the 6 digits of the short form (number system 0), 7 with the number system
    /// before them, 8 with the check digit as well, or a UPC-A number of 11 or 12 digits that has a
    /// short form; and an add-on symbol of two or five digits.
    /// </summary>
    public UPCE(string data, string? addon = null)
        : base(Number(data), addon)
    {
        string digits = Digits, sets = Sets[digits[7] - '0'];
        Add("111", Guard);
        for (int i = 1; i < 7; i++)
        {
            Digit(digits[i], (sets[i - 1] == 'B') == (digits[0] == '0') ? 'B' : 'A');
        }
        Add("111111", Guard);
        AddPiece(digits[..1], -5, 7);
        AddPiece(digits[1..7], 24, 42);
        AddPiece(digits[7..], 56, 7);
        Finish();
    }

    /// <summary>The number system, the six digits and the check digit.</summary>
    private static string Number(string data)
    {
        CheckDigits(data, "UPC-E");
        if (data.Length is 11 or 12)
        {
            string number = Complete(data, 12, "UPC-A");
            return (Shortened(number[..11])
                ?? throw new ArgumentException($"the UPC-A number {number} has no UPC-E form", nameof(data))) + number[11];
        }
        if (data.Length is < 6 or > 8)
        {
            throw new ArgumentException("UPC-E needs 6, 7 or 8 digits, or a UPC-A number", nameof(data));
        }
        string brief = data.Length == 6 ? "0" + data : data[..7];
        if (brief[0] > '1')
        {
            throw new ArgumentException("UPC-E has the number systems 0 and 1 only", nameof(data));
        }
        char check = Gs1CheckDigit(Expanded(brief));
        if (data.Length == 8 && data[7] != check)
        {
            throw new ArgumentException($"the check digit of {data} should be {check}", nameof(data));
        }
        return brief + check;
    }

    /// <summary>The 11 digits of the UPC-A number that a UPC-E number of 7 digits stands for.</summary>
    private static string Expanded(string brief)
    {
        string system = brief[..1], d = brief[1..];
        return d[5] switch
        {
            <= '2' => system + d[..2] + d[5] + "0000" + d[2..5],
            '3' => system + d[..3] + "00000" + d[3..5],
            '4' => system + d[..4] + "00000" + d[4],
            _ => system + d[..5] + "0000" + d[5],
        };
    }

    /// <summary>The UPC-E number of 7 digits that stands for a UPC-A number, or null.</summary>
    private static string? Shortened(string number)
    {
        if (number[0] > '1')
        {
            return null;
        }
        string n = number[1..];
        string[] tries = { n[..2] + n[7..] + n[2], n[..3] + n[8..] + "3", n[..4] + n[9..] + "4", n[..5] + n[9] };
        return tries.Select(d => number[0] + d).FirstOrDefault(brief => Expanded(brief) == number);
    }
}

/// <summary>A Code 39 barcode (ISO/IEC 16388): digits, capital letters, spaces and <c>- . $ / + %</c>.</summary>
public sealed class Code39 : LinearBarcode
{
    private const string Characters = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-. $/+%";

    // The nine elements of each character, bar first: 1 is wide (ISO/IEC 16388, table 1).
    private static readonly string[] Patterns =
    {
        "000110100", "100100001", "001100001", "101100000", "000110001", "100110000", "001110000", "000100101",
        "100100100", "001100100", "100001001", "001001001", "101001000", "000011001", "100011000", "001011000",
        "000001101", "100001100", "001001100", "000011100", "100000011", "001000011", "101000010", "000010011",
        "100010010", "001010010", "000000111", "100000110", "001000110", "000010110", "110000001", "011000001",
        "111000000", "010010001", "110010000", "011010000", "010000101", "110000100", "011000100", "010101000",
        "010100010", "010001010", "000101010",
    };
    private const string Star = "010010100"; // the start and stop character

    private readonly string _text;

    /// <summary>
    /// A Code 39 barcode. With <paramref name="fullAscii"/>, any ASCII character is allowed: the
    /// others are encoded as two characters, and the reader must be set to expect that.
    /// <paramref name="checkCharacter"/> adds a check character (modulo 43). <paramref name="wide"/>
    /// is the width of the wide elements in modules, 2 or 3.
    /// </summary>
    public Code39(string data, bool fullAscii = false, bool checkCharacter = false, int wide = 3)
    {
        CheckText(data, "Code 39");
        CheckWide(wide);
        if (!fullAscii && data.Any(c => !Characters.Contains(c)))
        {
            throw new ArgumentException("Code 39 encodes digits, capital letters, spaces and - . $ / + % only", nameof(data));
        }
        if (data.Any(c => c > 127))
        {
            throw new ArgumentException("full ASCII Code 39 encodes ASCII characters only", nameof(data));
        }
        _text = data;
        string encoded = fullAscii ? string.Concat(data.Select(FullAscii)) : data;
        AddElements(Star, wide);
        int sum = 0;
        foreach (char c in encoded)
        {
            int value = Characters.IndexOf(c);
            sum += value;
            Add("1");
            AddElements(Patterns[value], wide);
        }
        if (checkCharacter)
        {
            Add("1");
            AddElements(Patterns[sum % 43], wide);
        }
        Add("1");
        AddElements(Star, wide);
        Caption(data);
    }

    /// <inheritdoc/>
    public override string Text => _text;

    /// <summary>The one or two characters that stand for an ASCII character in full ASCII Code 39 (ISO/IEC 16388, annex A).</summary>
    private static string FullAscii(char c) => c switch
    {
        >= 'a' and <= 'z' => "+" + (char)(c - 32),
        '\0' => "%U",
        <= (char)26 => "$" + (char)(c + 64),
        <= (char)31 => "%" + (char)(c - 27 + 'A'),
        ' ' or '-' or '.' or (>= '0' and <= '9') or (>= 'A' and <= 'Z') => c.ToString(),
        <= '/' => "/" + (char)(c + 32),
        ':' => "/Z",
        '@' => "%V",
        '`' => "%W",
        <= '?' => "%" + (char)(c - 59 + 'F'),
        <= '_' => "%" + (char)(c - 91 + 'K'),
        _ => "%" + (char)(c - 123 + 'P'),
    };
}

/// <summary>
/// An Interleaved 2 of 5 barcode (ISO/IEC 16390) of an even number of digits, as on cartons: ITF-14
/// is one of 14 digits.
/// </summary>
public sealed class ITF : LinearBarcode
{
    private static readonly string[] Patterns =
    {
        "00110", "10001", "01001", "11000", "00101", "10100", "01100", "00011", "10010", "01010",
    };

    private readonly string _text;

    /// <summary>
    /// An Interleaved 2 of 5 barcode. <paramref name="checkDigit"/> adds the check digit of GS1
    /// numbers, so 13 digits make an ITF-14 symbol. <paramref name="wide"/> is the width of the wide
    /// elements in modules, 2 or 3.
    /// </summary>
    public ITF(string data, bool checkDigit = false, int wide = 3)
    {
        CheckDigits(data, "Interleaved 2 of 5");
        CheckWide(wide);
        _text = checkDigit ? data + Gs1CheckDigit(data) : data;
        if (_text.Length % 2 != 0)
        {
            throw new ArgumentException(
                "Interleaved 2 of 5 needs an even number of digits, with the check digit if there is one", nameof(data));
        }
        Add("1111");
        for (int i = 0; i < _text.Length; i += 2)
        {
            string bars = Patterns[_text[i] - '0'], spaces = Patterns[_text[i + 1] - '0'];
            for (int k = 0; k < 5; k++)
            {
                AddElements($"{bars[k]}{spaces[k]}", wide);
            }
        }
        AddElements("100", wide);
        Caption(_text);
    }

    /// <inheritdoc/>
    public override string Text => _text;
}

/// <summary>A Codabar barcode (EN 798): digits and <c>- $ : / . +</c>, between two of the letters A to D.</summary>
public sealed class Codabar : LinearBarcode
{
    private const string Characters = "0123456789-$:/.+ABCD";
    private static readonly string[] Patterns =
    {
        "0000011", "0000110", "0001001", "1100000", "0010010", "1000010", "0100001", "0100100", "0110000", "1001000",
        "0001100", "0011000", "1000101", "1010001", "1010100", "0010101", "0011010", "0101001", "0001011", "0001110",
    };

    private readonly string _text;

    /// <summary>
    /// A Codabar barcode. <paramref name="start"/> and <paramref name="stop"/> are the characters
    /// around the data, each one of A, B, C and D. <paramref name="wide"/> is the width of the wide
    /// elements in modules, 2 or 3.
    /// </summary>
    public Codabar(string data, char start = 'A', char stop = 'A', int wide = 3)
    {
        CheckText(data, "Codabar");
        if (data.Any(c => Characters.IndexOf(c) is < 0 or >= 16))
        {
            throw new ArgumentException("Codabar encodes digits and - $ : / . + only", nameof(data));
        }
        if (start is < 'A' or > 'D' || stop is < 'A' or > 'D')
        {
            throw new ArgumentException("Codabar starts and stops with A, B, C or D");
        }
        CheckWide(wide);
        _text = data;
        string all = start + data + stop;
        for (int i = 0; i < all.Length; i++)
        {
            if (i > 0)
            {
                Add("1");
            }
            AddElements(Patterns[Characters.IndexOf(all[i])], wide);
        }
        Caption(data);
    }

    /// <inheritdoc/>
    public override string Text => _text;
}

/// <summary>An MSI barcode (Modified Plessey) of digits, as on shelves in shops.</summary>
public sealed class MSI : LinearBarcode
{
    private readonly string _text;

    /// <summary>
    /// An MSI barcode. <paramref name="checkDigits"/> adds no check digit (0), one (modulo 10) or two
    /// (modulo 10 twice): the reader has to be set to expect them.
    /// </summary>
    public MSI(string data, int checkDigits = 0)
    {
        CheckDigits(data, "MSI");
        if (checkDigits is < 0 or > 2)
        {
            throw new ArgumentException("check_digits must be 0, 1 or 2", nameof(checkDigits));
        }
        _text = data;
        for (int i = 0; i < checkDigits; i++)
        {
            _text += CheckDigit(_text);
        }
        // A bit is a narrow bar and a wide space (0), or a wide bar and a narrow space (1).
        Add("21");
        foreach (char digit in _text)
        {
            for (int bit = 8; bit > 0; bit >>= 1)
            {
                Add((digit - '0' & bit) != 0 ? "21" : "12");
            }
        }
        Add("121");
        Caption(_text);
    }

    /// <inheritdoc/>
    public override string Text => _text;

    /// <summary>Luhn's check digit: every second digit from the last one on is doubled, and its digits added.</summary>
    private static char CheckDigit(string digits)
    {
        int total = 0;
        for (int i = 0; i < digits.Length; i++)
        {
            int d = (digits[^(i + 1)] - '0') * (i % 2 == 0 ? 2 : 1);
            total += d > 9 ? d - 9 : d;
        }
        return (char)('0' + (10 - total % 10) % 10);
    }
}

/// <summary>GS1 element strings: application identifiers and their values.</summary>
internal static class Gs1
{
    private static readonly Regex Identifier = new(@"\(([0-9]{2,4})\)", RegexOptions.CultureInvariant);
    private const string Characters = "!\"%&'()*+,-./0123456789:;<=>?ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz";

    /// <summary>
    /// The length of application identifier and value together where it is fixed, by the first two
    /// digits (GS1 General Specifications, "Element strings with predefined length"), or 0. The
    /// others end with FNC1.
    /// </summary>
    private static int Length(string identifier) => ((identifier[0] - '0') * 10 + identifier[1] - '0') switch
    {
        0 => 20,
        1 or 2 or 3 or 41 => 16,
        4 => 18,
        >= 11 and <= 19 => 8,
        20 => 4,
        >= 31 and <= 36 => 10,
        _ => 0,
    };

    /// <summary>
    /// The element strings of GS1 data, without the parentheses, each with whether nothing need
    /// separate it from the next.
    /// </summary>
    internal static List<(string Text, bool Last)> Elements(string data)
    {
        if (data is null)
        {
            throw new ArgumentException("GS1 data is a string", nameof(data));
        }
        if (data.Length > 10000)
        {
            throw new ArgumentException("GS1 data is limited to 10,000 characters", nameof(data));
        }
        MatchCollection found = Identifier.Matches(data);
        if (found.Count == 0 || found[0].Index != 0)
        {
            throw new ArgumentException(
                "GS1 data starts with an application identifier in parentheses, such as \"(01)\"", nameof(data));
        }
        var elements = new List<(string, bool)>();
        for (int i = 0; i < found.Count; i++)
        {
            bool last = i + 1 == found.Count;
            int start = found[i].Index + found[i].Length;
            string identifier = found[i].Groups[1].Value;
            string value = data[start..(last ? data.Length : found[i + 1].Index)];
            if (value.Length == 0)
            {
                throw new ArgumentException($"the application identifier ({identifier}) has no value", nameof(data));
            }
            if (value.Any(c => !Characters.Contains(c)))
            {
                throw new ArgumentException($"the value of ({identifier}) has a character that GS1 does not allow", nameof(data));
            }
            int length = Length(identifier);
            if (length > 0)
            {
                if (identifier.Length + value.Length != length || !LinearBarcode.IsDigits(value))
                {
                    throw new ArgumentException($"the value of ({identifier}) needs {length - identifier.Length} digits", nameof(data));
                }
                if (identifier is "00" or "01" or "02" && value[^1] != LinearBarcode.Gs1CheckDigit(value[..^1]))
                {
                    throw new ArgumentException(
                        $"the check digit of ({identifier}) should be {LinearBarcode.Gs1CheckDigit(value[..^1])}", nameof(data));
                }
            }
            elements.Add((identifier + value, length > 0 || last));
        }
        return elements;
    }
}
