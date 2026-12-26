using System.Text;

namespace PdfLib;

/// <summary>
/// The text that glyph names stand for: those of the standard encodings (ISO 32000-1:2008, Annex
/// D), and names such as <c>uni0041</c> and <c>u1F600</c>.
/// </summary>
internal static class GlyphNames
{
    private const int MaxUnits = 256; // of UTF-16 in a name that starts with "uni"

    /// <summary>The text for a glyph name, or null if the name does not say.</summary>
    internal static string? Text(string name)
    {
        int index = Array.BinarySearch(EncodingData.Names, name, StringComparer.Ordinal);
        if (index >= 0)
        {
            return char.ConvertFromUtf32(EncodingData.NameCodes[index]);
        }
        int dot = name.IndexOf('.');
        string start = dot < 0 ? name : name[..dot]; // 'a.sc' is a variant of 'a'
        if (dot >= 0)
        {
            index = Array.BinarySearch(EncodingData.Names, start, StringComparer.Ordinal);
            if (index >= 0)
            {
                return char.ConvertFromUtf32(EncodingData.NameCodes[index]);
            }
        }
        int length = start.Length;
        if (start.StartsWith("uni", StringComparison.Ordinal) && length >= 7 && (length - 3) % 4 == 0 && length <= 3 + 4 * MaxUnits)
        {
            var chars = new StringBuilder();
            for (int i = 3; i < length; i += 4)
            {
                int value = Hex(start.AsSpan(i, 4));
                if (value is < 0 or >= 0xD800 and <= 0xDFFF)
                {
                    return null;
                }
                chars.Append((char)value);
            }
            return chars.ToString();
        }
        if (start.StartsWith('u') && length is >= 5 and <= 7)
        {
            int value = Hex(start.AsSpan(1));
            if (value is >= 0 and <= 0x10FFFF and not (>= 0xD800 and <= 0xDFFF))
            {
                return char.ConvertFromUtf32(value);
            }
        }
        return null;
    }

    /// <summary>The number that upper case hexadecimal digits give, or -1 if they are anything else.</summary>
    private static int Hex(ReadOnlySpan<char> text)
    {
        int value = 0;
        foreach (char c in text)
        {
            int digit = c is >= '0' and <= '9' ? c - '0' : c is >= 'A' and <= 'F' ? c - 'A' + 10 : -1;
            if (digit < 0)
            {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }
}
