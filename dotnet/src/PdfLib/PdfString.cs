using System.Text;

namespace PdfLib;

/// <summary>
/// A string object (7.3.4): a sequence of bytes. It is written as a literal string
/// <c>(...)</c>, or as a hexadecimal string <c>&lt;...&gt;</c> when <see cref="IsHex"/> is true.
/// </summary>
public sealed class PdfString : PdfObject, IEquatable<PdfString>
{
    private readonly byte[] _value;

    /// <summary>Makes a string object from bytes.</summary>
    public PdfString(byte[] value, bool hex = false)
    {
        _value = (byte[])value.Clone();
        IsHex = hex;
    }

    /// <summary>The bytes of the string.</summary>
    public ReadOnlyMemory<byte> Value => _value;

    /// <summary>Whether the string is written in hexadecimal form.</summary>
    public bool IsHex { get; }

    /// <summary>
    /// Makes a text string (7.9.2.2). ASCII text is stored as is, since ASCII is a subset
    /// of PDFDocEncoding; any other text is stored as UTF-16BE with a byte order mark.
    /// </summary>
    public static PdfString Text(string text)
    {
        if (text.All(c => c < 0x80))
        {
            return new PdfString(Encoding.ASCII.GetBytes(text));
        }
        byte[] utf16 = Encoding.BigEndianUnicode.GetBytes(text);
        byte[] bytes = new byte[utf16.Length + 2];
        bytes[0] = 0xFE;
        bytes[1] = 0xFF;
        utf16.CopyTo(bytes, 2);
        return new PdfString(bytes);
    }

    /// <inheritdoc/>
    public override void WriteTo(Stream output)
    {
        if (IsHex)
        {
            WriteAscii(output, "<" + Convert.ToHexString(_value) + ">");
            return;
        }
        output.WriteByte((byte)'(');
        foreach (byte b in _value)
        {
            string? escape = b switch
            {
                (byte)'\\' => "\\\\",
                (byte)'(' => "\\(",
                (byte)')' => "\\)",
                (byte)'\n' => "\\n",
                (byte)'\r' => "\\r",
                (byte)'\t' => "\\t",
                (byte)'\b' => "\\b",
                (byte)'\f' => "\\f",
                _ => null,
            };
            if (escape is null)
            {
                output.WriteByte(b);
            }
            else
            {
                WriteAscii(output, escape);
            }
        }
        output.WriteByte((byte)')');
    }

    /// <summary>Literal and hex forms are two spellings of the same string, so they are equal.</summary>
    public bool Equals(PdfString? other) => other is not null && other._value.AsSpan().SequenceEqual(_value);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfString);

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        var hash = new HashCode();
        hash.AddBytes(_value);
        return hash.ToHashCode();
    }

    /// <inheritdoc/>
    public override string ToString() => Encoding.Latin1.GetString(ToBytes());
}

/// <summary>
/// A name object (7.3.5), such as <c>/Type</c>. The name is given without the leading slash.
/// Its UTF-8 bytes are written, with any byte that is not a regular printable character
/// escaped as <c>#XX</c>.
/// </summary>
public sealed class PdfName : PdfObject, IEquatable<PdfName>
{
    private const string Delimiters = "()<>[]{}/%";
    private const string HexDigits = "0123456789ABCDEF";

    /// <summary>Makes a name object.</summary>
    public PdfName(string value)
    {
        if (value.Contains('\0'))
        {
            throw new ArgumentException("a PDF name cannot contain a null byte", nameof(value));
        }
        Value = value;
    }

    /// <summary>The name, without the leading slash.</summary>
    public string Value { get; }

    private static bool IsPlain(byte b) =>
        b is >= 0x21 and <= 0x7E && b != (byte)'#' && !Delimiters.Contains((char)b);

    /// <inheritdoc/>
    public override void WriteTo(Stream output)
    {
        output.WriteByte((byte)'/');
        foreach (byte b in Encoding.UTF8.GetBytes(Value))
        {
            if (IsPlain(b))
            {
                output.WriteByte(b);
            }
            else
            {
                output.WriteByte((byte)'#');
                output.WriteByte((byte)HexDigits[b >> 4]);
                output.WriteByte((byte)HexDigits[b & 0xF]);
            }
        }
    }

    /// <inheritdoc/>
    public bool Equals(PdfName? other) => other is not null && other.Value == Value;

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfName);

    /// <inheritdoc/>
    public override int GetHashCode() => Value.GetHashCode(StringComparison.Ordinal);

    /// <inheritdoc/>
    public override string ToString() => "/" + Value;
}
