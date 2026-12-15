using System.Text;

namespace PdfLib;

/// <summary>
/// Predefined CJK CMaps (ISO 32000-1 9.7.5.2, Table 118) for text extraction. A composite font may
/// name a predefined CMap as its Encoding instead of embedding one. The codes in its strings are
/// then text in a known character encoding: Unicode (UTF-16, UTF-8, UTF-32), Shift-JIS, EUC-JP,
/// GBK, GB 18030, Big Five or Korean (UHC). Without a ToUnicode map, extraction splits the codes by
/// that encoding's byte structure and decodes them with .NET's code pages, so no CMap data has to
/// ship with the library. CMaps whose codes are the 7-bit forms of JIS X 0208, GB 2312 or KS X 1001
/// (such as <c>H</c>, <c>GB-H</c> and <c>KSC-H</c>) are read as their EUC forms. What this does not
/// give is the CID of each code: glyph widths then fall back to the font's default width.
/// </summary>
internal static class Cjk
{
    /// <summary>The encoding of the codes of the predefined CMap <paramref name="name"/>, or null if unknown.</summary>
    internal static string? Kind(string name)
    {
        string baseName;
        if (name.EndsWith("-H", StringComparison.Ordinal) || name.EndsWith("-V", StringComparison.Ordinal))
        {
            baseName = name[..^2];
        }
        else if (name is "H" or "V")
        {
            baseName = "";
        }
        else
        {
            return null;
        }
        if (baseName.StartsWith("Uni", StringComparison.Ordinal))
        {
            if (baseName.Contains("UTF16", StringComparison.Ordinal) || baseName.Contains("UCS2", StringComparison.Ordinal))
            {
                return "utf16";
            }
            if (baseName.Contains("UTF8", StringComparison.Ordinal))
            {
                return "utf8";
            }
            return baseName.Contains("UTF32", StringComparison.Ordinal) ? "utf32" : null;
        }
        if (baseName.Contains("RKSJ", StringComparison.Ordinal))
        {
            return "sjis";
        }
        return baseName switch
        {
            "EUC" => "eucjp",
            "" or "Ext" or "Add" or "NWP" => "jis",
            _ when baseName.StartsWith("GBK2K", StringComparison.Ordinal) => "gb18030",
            _ when baseName.StartsWith("GBK", StringComparison.Ordinal) || baseName.StartsWith("GBpc-EUC", StringComparison.Ordinal)
                || baseName.StartsWith("GB-EUC", StringComparison.Ordinal) => "gbk",
            "GB" => "gb",
            _ when baseName.StartsWith("HKscs", StringComparison.Ordinal) => "big5hkscs",
            _ when baseName.StartsWith("B5", StringComparison.Ordinal) || baseName.StartsWith("ETen", StringComparison.Ordinal)
                || baseName.StartsWith("ETHK", StringComparison.Ordinal) => "big5",
            "KSC-EUC" or "KSCpc-EUC" or "KSCms-UHC" or "KSCms-UHC-HW" => "uhc",
            "KSC" => "ksc",
            _ => null,
        };
    }

    /// <summary>The length of the code at <paramref name="pos"/>, by the byte structure of encoding <paramref name="kind"/>.</summary>
    internal static int CodeLength(string kind, ReadOnlySpan<byte> data, int pos)
    {
        int b = data[pos];
        switch (kind)
        {
            case "jis" or "gb" or "ksc":
                return 2;
            case "utf16":
                return b is >= 0xD8 and <= 0xDB ? 4 : 2;
            case "utf32":
                return 4;
            case "utf8":
                return b < 0xC0 ? 1 : b < 0xE0 ? 2 : b < 0xF0 ? 3 : 4;
            case "sjis":
                return b is >= 0x81 and <= 0x9F or >= 0xE0 and <= 0xFC ? 2 : 1;
            case "eucjp":
                return b == 0x8F ? 3 : b == 0x8E || b is >= 0xA1 and <= 0xFE ? 2 : 1;
            case "gb18030":
                if (b is >= 0x81 and <= 0xFE)
                {
                    return pos + 1 < data.Length && data[pos + 1] is >= 0x30 and <= 0x39 ? 4 : 2;
                }
                return 1;
            default: // gbk, big5, uhc
                return b is >= 0x81 and <= 0xFE ? 2 : 1;
        }
    }

    private static Encoding? Strict(string kind)
    {
        int codePage = kind switch
        {
            "sjis" => 932,
            "eucjp" or "jis" => 51932,
            "gbk" or "gb" => 936,
            "gb18030" => 54936,
            "big5" or "big5hkscs" => 950, // .NET has no HKSCS code page: Big Five without the Hong Kong additions
            "uhc" or "ksc" => 949,
            _ => 0,
        };
        return kind switch
        {
            "utf16" => new UnicodeEncoding(bigEndian: true, byteOrderMark: false, throwOnInvalidBytes: true),
            "utf8" => new UTF8Encoding(false, throwOnInvalidBytes: true),
            "utf32" => new UTF32Encoding(bigEndian: true, byteOrderMark: false, throwOnInvalidCharacters: true),
            _ => CodePagesEncodingProvider.Instance.GetEncoding(codePage, EncoderFallback.ExceptionFallback,
                DecoderFallback.ExceptionFallback),
        };
    }

    /// <summary>The text of one code; U+FFFD if the code page cannot decode it.</summary>
    internal static string Decode(string kind, byte[] code)
    {
        byte[] bytes = (byte[])code.Clone();
        if (kind is "jis" or "gb" or "ksc")
        {
            for (int i = 0; i < bytes.Length; i++)
            {
                bytes[i] |= 0x80; // the 7-bit form to EUC
            }
        }
        try
        {
            return Strict(kind)?.GetString(bytes) ?? "�";
        }
        catch (DecoderFallbackException)
        {
            return "�";
        }
        catch (ArgumentException)
        {
            return "�";
        }
    }
}
