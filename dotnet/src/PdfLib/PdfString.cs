using System.Text;

namespace PdfLib;

/// <summary>
/// A string object (7.3.4): a sequence of bytes. It is written as a literal string
/// <c>(...)</c>, or as a hexadecimal string <c>&lt;...&gt;</c> when <see cref="IsHex"/> is true.
/// </summary>
public sealed class PdfString : PdfObject, IEquatable<PdfString>
{
    private readonly byte[] _value;
    private string? _text; // ToText(), once worked out; the value never changes
    private string? _characters; // the same for Characters()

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

    /// <summary>PDFDocEncoding (Annex D.3): Latin-1 except for these codes.</summary>
    private static readonly char[] PdfDoc = BuildPdfDoc();

    /// <summary><paramref name="text"/> in PDFDocEncoding, or null if it has a character that is not in it.</summary>
    internal static byte[]? ToPdfDoc(string text)
    {
        var output = new byte[text.Length];
        for (int i = 0; i < output.Length; i++)
        {
            int code = text[i] == '\ufffd' ? -1 : Array.IndexOf(PdfDoc, text[i]);
            if (code < 0)
            {
                return null;
            }
            output[i] = (byte)code;
        }
        return output;
    }

    private static char[] BuildPdfDoc()
    {
        var table = new char[256];
        for (int i = 0; i < 256; i++)
        {
            table[i] = (char)i;
        }
        "\u02d8\u02c7\u02c6\u02d9\u02dd\u02db\u02da\u02dc".CopyTo(0, table, 0x18, 8);
        const string upper = "\u2022\u2020\u2021\u2026\u2014\u2013\u0192\u2044\u2039\u203a\u2212\u2030\u201e\u201c\u201d"
            + "\u2018\u2019\u201a\u2122\ufb01\ufb02\u0141\u0152\u0160\u0178\u017d\u0131\u0142\u0153\u0161"
            + "\u017e\ufffd\u20ac";
        upper.CopyTo(0, table, 0x80, upper.Length);
        table[0x7F] = '\ufffd';
        table[0xAD] = '\ufffd';
        return table;
    }

    /// <summary>
    /// Reads a text string (7.9.2.2): UTF-16BE or UTF-8 after a byte order mark, otherwise
    /// PDFDocEncoding (Annex D.3). Bytes that are not valid become U+FFFD.
    /// </summary>
    /// <remarks>
    /// The text is worked out once and kept: in a file, many objects can refer to one string,
    /// and each would otherwise get its own copy.
    /// </remarks>
    public string ToText() => _text ??= DecodeText();

    /// <summary>The bytes as characters, as in a URI; kept like <see cref="ToText"/>.</summary>
    internal string Characters() => _characters ??= System.Text.Encoding.Latin1.GetString(_value);

    private string DecodeText()
    {
        ReadOnlySpan<byte> value = _value;
        if (value.Length >= 2 && value[0] == 0xFE && value[1] == 0xFF)
        {
            return System.Text.Encoding.BigEndianUnicode.GetString(value[2..]);
        }
        if (value.Length >= 3 && value[0] == 0xEF && value[1] == 0xBB && value[2] == 0xBF)
        {
            return System.Text.Encoding.UTF8.GetString(value[3..]);
        }
        var chars = new char[value.Length];
        for (int i = 0; i < value.Length; i++)
        {
            chars[i] = PdfDoc[value[i]];
        }
        return new string(chars);
    }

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
/// escaped as <c>#XX</c>. A name in a file can hold bytes that are not UTF-8: each of those is one
/// character from U+DC80 to U+DCFF in the value, a surrogate on its own, and is written as the byte it was.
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

    /// <summary>
    /// The value of the name with these bytes. Names are byte sequences, normally UTF-8 (7.3.5). A byte that is
    /// not part of UTF-8 text becomes a surrogate, U+DC80 to U+DCFF, so that two names never become one and the
    /// bytes can be written again.
    /// </summary>
    internal static string Decode(ReadOnlySpan<byte> raw)
    {
        if (raw.IndexOfAnyInRange((byte)0x80, (byte)0xFF) < 0)
        {
            return Encoding.Latin1.GetString(raw);
        }
        var output = new StringBuilder(raw.Length);
        while (raw.Length > 0)
        {
            if (Rune.DecodeFromUtf8(raw, out Rune rune, out int length) == System.Buffers.OperationStatus.Done)
            {
                output.Append(rune.ToString());
            }
            else
            {
                output.Append((char)(0xDC00 | raw[0]));
                length = 1;
            }
            raw = raw[length..];
        }
        return output.ToString();
    }

    /// <summary>The bytes of the name with this value.</summary>
    internal static byte[] Encode(string value)
    {
        int at = Kept(value, 0);
        if (at < 0)
        {
            return Encoding.UTF8.GetBytes(value);
        }
        var output = new List<byte>(value.Length);
        int from = 0;
        for (; at >= 0; from = at + 1, at = Kept(value, from))
        {
            output.AddRange(Encoding.UTF8.GetBytes(value[from..at]));
            output.Add((byte)value[at]);
        }
        output.AddRange(Encoding.UTF8.GetBytes(value[from..]));
        return output.ToArray();
    }

    /// <summary>Where the first character from <paramref name="i"/> on is that stands for a byte; -1 if there is none.</summary>
    private static int Kept(string value, int i)
    {
        for (; i < value.Length; i++)
        {
            if (char.IsSurrogatePair(value, i))
            {
                i++;
            }
            else if (value[i] is >= '\uDC80' and <= '\uDCFF')
            {
                return i;
            }
        }
        return -1;
    }

    /// <summary>A name's value as text to show: as Latin-1 if its bytes are not UTF-8.</summary>
    internal static string Text(string value) => Kept(value, 0) < 0 ? value : Encoding.Latin1.GetString(Encode(value));

    private static bool IsPlain(byte b) =>
        b is >= 0x21 and <= 0x7E && b != (byte)'#' && !Delimiters.Contains((char)b);

    /// <inheritdoc/>
    public override void WriteTo(Stream output)
    {
        output.WriteByte((byte)'/');
        foreach (byte b in Encode(Value))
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
