using System.Globalization;
using System.Numerics;

namespace PdfLib;

/// <summary>The <c>null</c> object (7.3.9).</summary>
public sealed class PdfNull : PdfObject
{
    /// <summary>The only null object.</summary>
    public static readonly PdfNull Instance = new();

    private PdfNull()
    {
    }

    /// <inheritdoc/>
    public override void WriteTo(Stream output) => WriteAscii(output, "null");

    /// <inheritdoc/>
    public override string ToString() => "null";
}

/// <summary>A boolean object (7.3.2).</summary>
public sealed class PdfBoolean : PdfObject
{
    /// <summary>The <c>true</c> object.</summary>
    public static readonly PdfBoolean True = new(true);

    /// <summary>The <c>false</c> object.</summary>
    public static readonly PdfBoolean False = new(false);

    private PdfBoolean(bool value) => Value = value;

    /// <summary>The value.</summary>
    public bool Value { get; }

    /// <summary>Returns <see cref="True"/> or <see cref="False"/>.</summary>
    public static PdfBoolean Of(bool value) => value ? True : False;

    /// <inheritdoc/>
    public override void WriteTo(Stream output) => WriteAscii(output, Value ? "true" : "false");

    /// <inheritdoc/>
    public override string ToString() => Value ? "true" : "false";
}

/// <summary>An integer object (7.3.3).</summary>
public sealed class PdfInteger : PdfObject, IEquatable<PdfInteger>
{
    /// <summary>Makes an integer object.</summary>
    public PdfInteger(long value) => Value = value;

    /// <summary>The value.</summary>
    public long Value { get; }

    /// <inheritdoc/>
    public override void WriteTo(Stream output) => WriteAscii(output, ToString());

    /// <inheritdoc/>
    public bool Equals(PdfInteger? other) => other is not null && other.Value == Value;

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfInteger);

    /// <inheritdoc/>
    public override int GetHashCode() => Value.GetHashCode();

    /// <inheritdoc/>
    public override string ToString() => Value.ToString(CultureInfo.InvariantCulture);
}

/// <summary>A real number object (7.3.3), written without exponent notation.</summary>
public sealed class PdfReal : PdfObject, IEquatable<PdfReal>
{
    /// <summary>Decimal places kept when a real is written.</summary>
    public const int Decimals = 6;

    private static readonly BigInteger Scale = BigInteger.Pow(10, Decimals);

    /// <summary>Makes a real number object.</summary>
    public PdfReal(double value)
    {
        if (!double.IsFinite(value))
        {
            throw new ArgumentException($"PDF cannot represent {value}");
        }
        Value = value;
    }

    /// <summary>The value.</summary>
    public double Value { get; }

    /// <summary>
    /// Formats a real number the way PDF requires: plain decimal, no exponent.
    /// The exact binary value is rounded half-to-even to six decimal places and
    /// trailing zeros are removed. Negative zero is written as <c>0</c>.
    /// </summary>
    public static string Format(double value)
    {
        if (!double.IsFinite(value))
        {
            throw new ArgumentException($"PDF cannot represent {value}");
        }

        // value = mantissa * 2^exponent, exactly.
        long bits = BitConverter.DoubleToInt64Bits(value);
        bool negative = bits < 0;
        int exponent = (int)((bits >> 52) & 0x7FF);
        long mantissa = bits & 0xFFFFFFFFFFFFFL;
        if (exponent == 0)
        {
            exponent = 1;
        }
        else
        {
            mantissa |= 1L << 52;
        }
        exponent -= 1075;

        // scaled = round(|value| * 10^6), half to even, using exact integer arithmetic.
        BigInteger numerator = new BigInteger(mantissa) * Scale;
        BigInteger scaled;
        if (exponent >= 0)
        {
            scaled = numerator << exponent;
        }
        else
        {
            BigInteger denominator = BigInteger.One << -exponent;
            scaled = BigInteger.DivRem(numerator, denominator, out BigInteger remainder);
            int half = (remainder * 2).CompareTo(denominator);
            if (half > 0 || (half == 0 && !scaled.IsEven))
            {
                scaled += 1;
            }
        }

        string digits = scaled.ToString(CultureInfo.InvariantCulture).PadLeft(Decimals + 1, '0');
        string whole = digits[..^Decimals];
        string fraction = digits[^Decimals..].TrimEnd('0');
        string text = fraction.Length > 0 ? whole + "." + fraction : whole;
        return negative && !scaled.IsZero ? "-" + text : text;
    }

    /// <inheritdoc/>
    public override void WriteTo(Stream output) => WriteAscii(output, Format(Value));

    /// <inheritdoc/>
    public bool Equals(PdfReal? other) => other is not null && other.Value.Equals(Value);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfReal);

    /// <inheritdoc/>
    public override int GetHashCode() => Value.GetHashCode();

    /// <inheritdoc/>
    public override string ToString() => Format(Value);
}

/// <summary>A reference to an indirect object (7.3.10), written <c>n g R</c>.</summary>
public sealed class PdfReference : PdfObject, IEquatable<PdfReference>
{
    /// <summary>Makes a reference.</summary>
    public PdfReference(int number, int generation = 0)
    {
        if (number < 1)
        {
            throw new ArgumentOutOfRangeException(nameof(number), "object numbers start at 1");
        }
        if (generation is < 0 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(generation), "generation must be between 0 and 65535");
        }
        Number = number;
        Generation = generation;
    }

    /// <summary>The object number.</summary>
    public int Number { get; }

    /// <summary>The generation number.</summary>
    public int Generation { get; }

    /// <inheritdoc/>
    public override void WriteTo(Stream output) => WriteAscii(output, ToString());

    /// <inheritdoc/>
    public bool Equals(PdfReference? other) =>
        other is not null && other.Number == Number && other.Generation == Generation;

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfReference);

    /// <inheritdoc/>
    public override int GetHashCode() => HashCode.Combine(Number, Generation);

    /// <inheritdoc/>
    public override string ToString() =>
        string.Create(CultureInfo.InvariantCulture, $"{Number} {Generation} R");
}
