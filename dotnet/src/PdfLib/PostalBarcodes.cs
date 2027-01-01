namespace PdfLib;

/// <summary>
/// The barcodes of the United States Postal Service with bars of two heights that stand on one line:
/// <see cref="POSTNET"/> and <see cref="PLANET"/>. They are written from USPS's description of them (Domestic
/// Mail Manual, 708.4). USPS sorts mail by the Intelligent Mail barcode today.
/// </summary>
public abstract class PostalBarcode : Barcode
{
    // Which of a digit's five bars are tall in POSTNET; in PLANET these are the short ones.
    private static readonly string[] TallBars =
    {
        "11000", "00011", "00101", "00110", "01001", "01010", "01100", "10001", "10010", "10100",
    };

    // 22 bars an inch, 0.020 inch wide and 0.125 or 0.050 inch tall.
    private const int Bar = 4;
    private const int Pitch = 9;
    private const int AllRows = 5;
    private const int Short = 2;
    private const double NominalHeight = 24.75; // in modules of the width, of which 198 are an inch

    private readonly string _text;
    private readonly bool[] _tall;

    private protected PostalBarcode(string data, string name, int[] lengths, char tallMark)
    {
        LinearBarcode.CheckDigits(data, name);
        if (lengths.Contains(data.Length))
        {
            _text = data + CheckDigit(data);
        }
        else if (lengths.Contains(data.Length - 1))
        {
            char check = CheckDigit(data[..^1]);
            if (data[^1] != check)
            {
                throw new ArgumentException($"the check digit of {data} should be {check}", nameof(data));
            }
            _text = data;
        }
        else
        {
            throw new ArgumentException(
                $"{name} needs {string.Join(", ", lengths[..^1])} or {lengths[^1]} digits, or one more with the check digit",
                nameof(data));
        }
        _tall = _text.SelectMany(c => TallBars[c - '0']).Select(b => b == tallMark).Prepend(true).Append(true).ToArray();
    }

    /// <summary>What makes the sum of all digits a multiple of 10.</summary>
    private static char CheckDigit(string digits) => (char)('0' + (10 - digits.Sum(c => c - '0') % 10) % 10);

    /// <summary>For each bar whether it is a tall one.</summary>
    public IReadOnlyList<bool> Tall => Array.AsReadOnly(_tall);

    /// <inheritdoc/>
    public sealed override string Text => _text;

    /// <inheritdoc/>
    public sealed override int Columns => (_tall.Length - 1) * Pitch + Bar;

    /// <inheritdoc/>
    public sealed override int Rows => AllRows;

    internal sealed override List<(int Row, int Column, int Length)> Runs()
    {
        var runs = new List<(int, int, int)>();
        for (int row = 0; row < AllRows; row++)
        {
            for (int i = 0; i < _tall.Length; i++)
            {
                if (_tall[i] || row >= AllRows - Short)
                {
                    runs.Add((row, i * Pitch, Bar));
                }
            }
        }
        return runs;
    }

    internal sealed override List<(int Row, int Column, int Length, int Height)> Rectangles() =>
        _tall.Select((tall, i) => (tall ? 0 : AllRows - Short, i * Pitch, Bar, tall ? AllRows : Short)).ToList();

    internal sealed override double DefaultHeight(double width) => NominalHeight * width / Columns;
}

/// <summary>A POSTNET barcode of a ZIP Code (5 digits), ZIP+4 (9) or delivery point (11).</summary>
public sealed class POSTNET : PostalBarcode
{
    /// <summary>A barcode of <paramref name="data"/>, to which the check digit is added, or checked if it is given.</summary>
    public POSTNET(string data)
        : base(data, "POSTNET", new[] { 5, 9, 11 }, '1')
    {
    }
}

/// <summary>A PLANET barcode of 11 or 13 digits, for tracking mail.</summary>
public sealed class PLANET : PostalBarcode
{
    /// <summary>A barcode of <paramref name="data"/>, to which the check digit is added, or checked if it is given.</summary>
    public PLANET(string data)
        : base(data, "PLANET", new[] { 11, 13 }, '0')
    {
    }
}
