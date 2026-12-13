using System.Collections.Concurrent;

namespace PdfLib;

/// <summary>
/// One of the standard 14 fonts (ISO 32000-1:2008, 9.6.2.2), which every PDF viewer provides,
/// so they need no embedding. The 12 Latin fonts use WinAnsiEncoding, which covers ASCII and most
/// of Latin-1 plus a few typographic characters (curly quotes, dashes, the euro sign). Symbol and
/// ZapfDingbats use their own built-in encodings: text for them is taken as raw codes, one
/// character (U+0000 to U+00FF) per code. Metrics are in thousandths of the font size.
/// </summary>
public sealed class StandardFont
{
    /// <summary>The names of the standard 14 fonts.</summary>
    public static readonly IReadOnlyList<string> Names = Standard14Data.Names;

    private static readonly Dictionary<int, int> WinAnsi = BuildWinAnsi();
    private static readonly ConcurrentDictionary<string, StandardFont> Cache = new();

    private readonly int[] _metrics;
    private readonly int[] _widths;

    private StandardFont(int index)
    {
        Name = Standard14Data.Names[index];
        IsSymbolic = Standard14Data.Symbolic[index];
        _metrics = Standard14Data.Metrics[index];
        _widths = Standard14Data.Widths[index];
    }

    /// <summary>The WinAnsiEncoding code for a Unicode code point, or null.</summary>
    internal static int? WinAnsiCode(int codePoint) => WinAnsi.TryGetValue(codePoint, out int code) ? code : null;

    private static Dictionary<int, int> BuildWinAnsi()
    {
        var map = new Dictionary<int, int>();
        for (int i = 0; i < Standard14Data.WinAnsi.Length; i += 2)
        {
            map[Standard14Data.WinAnsi[i]] = Standard14Data.WinAnsi[i + 1];
        }
        return map;
    }

    /// <summary>Returns the standard font called <paramref name="name"/>, such as "Helvetica-Bold".</summary>
    public static StandardFont Of(string name) => Cache.GetOrAdd(name, n =>
    {
        int index = Array.IndexOf(Standard14Data.Names, n);
        if (index < 0)
        {
            throw new ArgumentException($"'{n}' is not one of the standard 14 fonts: {string.Join(", ", Names)}");
        }
        return new StandardFont(index);
    });

    /// <summary>The font name.</summary>
    public string Name { get; }

    /// <summary>Whether the font uses its own built-in encoding (Symbol and ZapfDingbats).</summary>
    public bool IsSymbolic { get; }

    /// <summary>Height above the baseline, in thousandths of the size.</summary>
    public int Ascent => _metrics[0];

    /// <summary>Depth below the baseline (negative), in thousandths of the size.</summary>
    public int Descent => _metrics[1];

    /// <summary>Height of capital letters, in thousandths of the size.</summary>
    public int CapHeight => _metrics[2];

    /// <summary>The font bounding box: llx, lly, urx, ury.</summary>
    public IReadOnlyList<int> BBox => new[] { _metrics[3], _metrics[4], _metrics[5], _metrics[6] };

    /// <summary>Returns the character codes for <paramref name="text"/>.</summary>
    /// <exception cref="ArgumentException">A character is not in the font's encoding.</exception>
    public byte[] Encode(string text)
    {
        var output = new List<byte>(text.Length);
        foreach (var rune in text.EnumerateRunes())
        {
            int cp = rune.Value;
            int code;
            bool found;
            if (IsSymbolic)
            {
                found = cp < 256 && _widths[cp] != 0;
                code = cp;
            }
            else
            {
                found = WinAnsi.TryGetValue(cp, out code);
            }
            if (!found)
            {
                throw new ArgumentException($"{Name} cannot show '{rune}' (U+{cp:X4})");
            }
            output.Add((byte)code);
        }
        return output.ToArray();
    }

    /// <summary>Whether every character of <paramref name="text"/> is in the font's encoding.</summary>
    public bool CanEncode(string text)
    {
        try
        {
            Encode(text);
            return true;
        }
        catch (ArgumentException)
        {
            return false;
        }
    }

    /// <summary>Total advance width of character codes, in thousandths of the font size.</summary>
    public int CodeWidth(ReadOnlySpan<byte> codes)
    {
        int total = 0;
        foreach (byte c in codes)
        {
            total += _widths[c];
        }
        return total;
    }

    /// <summary>Advance width of <paramref name="text"/> at <paramref name="size"/> points, in points.</summary>
    public double Width(string text, double size) => CodeWidth(Encode(text)) * size / 1000;

    /// <summary>The font dictionary to put in a PDF file.</summary>
    public PdfDictionary ToDictionary()
    {
        var d = new PdfDictionary()
            .Set("Type", new PdfName("Font"))
            .Set("Subtype", new PdfName("Type1"))
            .Set("BaseFont", new PdfName(Name));
        if (!IsSymbolic)
        {
            d.Set("Encoding", new PdfName("WinAnsiEncoding"));
        }
        return d;
    }

    /// <summary>Breaks <paramref name="text"/> into encoded lines no wider than <paramref name="width"/> points.</summary>
    public List<byte[]> Wrap(string text, double size, double width)
    {
        double limit = width * 1000 / size; // in font units, to compare with integer widths
        var lines = new List<byte[]>();
        byte[] space = Encode(" ");
        int spaceWidth = CodeWidth(space);
        foreach (string paragraph in text.Split('\n'))
        {
            var line = new List<byte>();
            int lineWidth = 0;
            foreach (string word in paragraph.Split(' '))
            {
                byte[] codes = Encode(word);
                int wordWidth = CodeWidth(codes);
                if (line.Count > 0 && lineWidth + spaceWidth + wordWidth <= limit)
                {
                    line.AddRange(space);
                    line.AddRange(codes);
                    lineWidth += spaceWidth + wordWidth;
                    continue;
                }
                if (line.Count > 0)
                {
                    lines.Add(line.ToArray());
                }
                // Start a new line with this word, breaking it if it is too wide alone. Widths are
                // integers, so a running total gives the same cuts as measuring each prefix, in
                // linear rather than quadratic time.
                int start = 0;
                while (wordWidth > limit && codes.Length - start > 1)
                {
                    int cut = start + 1;
                    int cutWidth = CodeWidth(codes.AsSpan(start, 1));
                    while (cut < codes.Length)
                    {
                        int nextWidth = cutWidth + CodeWidth(codes.AsSpan(cut, 1));
                        if (nextWidth > limit)
                        {
                            break;
                        }
                        cutWidth = nextWidth;
                        cut++;
                    }
                    lines.Add(codes[start..cut]);
                    start = cut;
                    wordWidth -= cutWidth;
                }
                line = new List<byte>(codes[start..]);
                lineWidth = wordWidth;
            }
            lines.Add(line.ToArray());
        }
        return lines;
    }

    /// <inheritdoc/>
    public override string ToString() => $"StandardFont({Name})";
}
