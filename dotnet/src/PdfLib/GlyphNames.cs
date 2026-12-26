using System.Text;

namespace PdfLib;

/// <summary>
/// The text that glyph names stand for, by the rules of the Adobe Glyph List Specification: the
/// names in the list, those of ligatures (<c>f_i</c>) and variants (<c>a.sc</c>) made of them,
/// and names such as <c>uni0041</c> and <c>u1F600</c>.
/// </summary>
internal static class GlyphNames
{
    // Each glyph shown can ask for its name again, so longer names than PDF has (Annex C), and those with more parts
    // that are not known, say nothing. In real files names have up to 20 characters and one such part.
    private const int MaxName = 127;
    private const int MaxUnknown = 4;

    /// <summary>The UTF-16 units, in hexadecimal digits, of the names in the lists; made when first asked for.</summary>
    private static readonly Lazy<Dictionary<string, string>> Names = new(() => Read(GlyphList.Names));
    private static readonly Lazy<Dictionary<string, string>> Dingbats = new(() => Read(GlyphList.Dingbats));

    private static Dictionary<string, string> Read(string[] lines)
    {
        var table = new Dictionary<string, string>();
        foreach (string line in lines)
        {
            string[] words = line.Split(' ');
            for (int i = 0; i < words.Length; i += 2)
            {
                table[words[i]] = words[i + 1];
            }
        }
        return table;
    }

    /// <summary>
    /// The text for a glyph name, or null if the name does not say. <paramref name="dingbats"/> is
    /// whether the font is ZapfDingbats, which has names of its own.
    /// </summary>
    internal static string? Text(string name, bool dingbats)
    {
        if (name.Length > MaxName)
        {
            return null;
        }
        int dot = name.IndexOf('.');
        var text = new StringBuilder();
        int unknown = 0;
        // 'a.sc' is a variant of 'a', and 'f_i' two letters in one glyph.
        foreach (string part in (dot < 0 ? name : name[..dot]).Split('_', StringSplitOptions.RemoveEmptyEntries))
        {
            int before = text.Length;
            string? units = dingbats ? Dingbats.Value.GetValueOrDefault(part) : null;
            units ??= Names.Value.GetValueOrDefault(part);
            if (units is null && part.StartsWith("uni", StringComparison.Ordinal))
            {
                units = part[3..];
            }
            if (units is not null)
            {
                AddUnits(text, units);
            }
            else if (part.StartsWith('u') && part.Length is >= 5 and <= 7)
            {
                int point = Hex(part.AsSpan(1), small: false);
                if (point is >= 0 and <= 0x10FFFF and not (>= 0xD800 and <= 0xDFFF))
                {
                    text.Append(char.ConvertFromUtf32(point));
                }
            }
            if (text.Length == before && ++unknown > MaxUnknown)
            {
                return null;
            }
        }
        return text.Length == 0 ? null : text.ToString();
    }

    /// <summary>Adds the UTF-16 units that the digits give, if they are four each and no surrogates.</summary>
    private static void AddUnits(StringBuilder text, string digits)
    {
        int before = text.Length;
        for (int i = 0; i < digits.Length; i += 4)
        {
            int unit = i + 4 <= digits.Length ? Hex(digits.AsSpan(i, 4), small: true) : -1;
            if (unit is < 0 or >= 0xD800 and <= 0xDFFF)
            {
                text.Length = before;
                return;
            }
            text.Append((char)unit);
        }
    }

    /// <summary>
    /// The number that hexadecimal digits give, or -1 if they are anything else;
    /// <paramref name="small"/> ones may count too.
    /// </summary>
    private static int Hex(ReadOnlySpan<char> text, bool small)
    {
        int value = 0;
        foreach (char c in text)
        {
            int digit = c is >= '0' and <= '9' ? c - '0' : c is >= 'A' and <= 'F' ? c - 'A' + 10
                : small && c is >= 'a' and <= 'f' ? c - 'a' + 10 : -1;
            if (digit < 0)
            {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }
}
