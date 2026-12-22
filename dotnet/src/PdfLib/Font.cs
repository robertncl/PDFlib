namespace PdfLib;

/// <summary>
/// A font to draw text with: a <see cref="StandardFont"/> or a <see cref="TrueTypeFont"/>. Metrics
/// are in thousandths of the font size.
/// </summary>
public abstract class Font
{
    /// <summary>The standard font called <paramref name="name"/>, such as "Helvetica-Bold".</summary>
    /// <exception cref="ArgumentException">There is no such standard font.</exception>
    public static implicit operator Font(string name) => StandardFont.Of(name);

    private protected Font()
    {
    }

    /// <summary>The font's name: a standard font's, or a TrueType font's PostScript name.</summary>
    public abstract string Name { get; }

    /// <summary>Height above the baseline, in thousandths of the size.</summary>
    public abstract int Ascent { get; }

    /// <summary>Depth below the baseline (negative), in thousandths of the size.</summary>
    public abstract int Descent { get; }

    /// <summary>Height of capital letters, in thousandths of the size.</summary>
    public abstract int CapHeight { get; }

    /// <summary>Bytes per character code.</summary>
    internal abstract int CodeSize { get; }

    /// <summary>Returns the character codes for <paramref name="text"/>.</summary>
    /// <exception cref="ArgumentException">The font cannot show a character.</exception>
    public abstract byte[] Encode(string text);

    /// <summary>Whether the font can show every character of <paramref name="text"/>.</summary>
    public virtual bool CanEncode(string text)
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
    public abstract int CodeWidth(ReadOnlySpan<byte> codes);

    /// <summary>Advance width of <paramref name="text"/> at <paramref name="size"/> points, in points.</summary>
    public virtual double Width(string text, double size) => CodeWidth(Encode(text)) * size / 1000;

    /// <summary>
    /// The kerning between the last code of <paramref name="left"/> and the first of
    /// <paramref name="right"/>, in thousandths of the font size: none for the standard fonts.
    /// </summary>
    internal virtual int Kern(ReadOnlySpan<byte> left, ReadOnlySpan<byte> right) => 0;

    /// <summary>
    /// <paramref name="codes"/> as TJ operands (9.4.3): runs of codes (<c>byte[]</c>) with, between
    /// them, the adjustment to make (<c>int</c>). The standard fonts are not kerned.
    /// </summary>
    internal virtual List<object> Kerned(byte[] codes) => new() { codes };

    /// <summary>
    /// Breaks <paramref name="text"/> into encoded lines no wider than <paramref name="width"/>
    /// points: at spaces and newlines, and between characters for a word too wide alone.
    /// </summary>
    public List<byte[]> Wrap(string text, double size, double width)
    {
        double limit = width * 1000 / size; // in font units, to compare with integer widths
        int step = CodeSize;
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
                if (line.Count > 0)
                {
                    ReadOnlySpan<byte> tail = System.Runtime.InteropServices.CollectionsMarshal.AsSpan(line)[^Math.Min(step, line.Count)..];
                    int joined = lineWidth + Kern(tail, space) + spaceWidth + Kern(space, codes) + wordWidth; // kerning included, as it is drawn
                    if (joined <= limit)
                    {
                        line.AddRange(space);
                        line.AddRange(codes);
                        lineWidth = joined;
                        continue;
                    }
                }
                if (line.Count > 0)
                {
                    lines.Add(line.ToArray());
                }
                // Start a new line with this word, breaking it if it is too wide alone. Widths are
                // integers, so a running total gives the same cuts as measuring each prefix, in
                // linear rather than quadratic time.
                int start = 0;
                while (wordWidth > limit && codes.Length - start > step)
                {
                    int cut = start + step;
                    int cutWidth = CodeWidth(codes.AsSpan(start, step));
                    while (cut < codes.Length)
                    {
                        int nextWidth = cutWidth + Kern(codes.AsSpan(cut - step, step), codes.AsSpan(cut))
                            + CodeWidth(codes.AsSpan(cut, step));
                        if (nextWidth > limit)
                        {
                            break;
                        }
                        cutWidth = nextWidth;
                        cut += step;
                    }
                    lines.Add(codes[start..cut]);
                    wordWidth -= cutWidth + Kern(codes.AsSpan(cut - step, step), codes.AsSpan(cut));
                    start = cut;
                }
                line = new List<byte>(codes[start..]);
                lineWidth = wordWidth;
            }
            lines.Add(line.ToArray());
        }
        return lines;
    }

    /// <summary>
    /// The resource name for <paramref name="font"/> in <paramref name="fonts"/> (F1, F2, ... in
    /// order of first use), noting the glyphs <paramref name="text"/> draws if it is a TrueType
    /// font, to embed them.
    /// </summary>
    internal static string Use(List<Font> fonts, Dictionary<TrueTypeFont, Dictionary<int, string>> glyphs,
        Font font, string text)
    {
        int index = fonts.FindIndex(f => ReferenceEquals(f, font));
        if (index < 0)
        {
            fonts.Add(font);
            index = fonts.Count - 1;
        }
        if (font is TrueTypeFont tt)
        {
            if (!glyphs.TryGetValue(tt, out var used))
            {
                glyphs[tt] = used = new Dictionary<int, string>();
            }
            tt.Record(used, text);
        }
        return "F" + (index + 1);
    }

    /// <summary>Adds the objects of <paramref name="font"/> with <paramref name="add"/>; returns the font dictionary's reference.</summary>
    internal static PdfReference Write(Func<PdfObject, PdfReference> add, Font font,
        Dictionary<TrueTypeFont, Dictionary<int, string>> glyphs) => font switch
        {
            TrueTypeFont tt => tt.Write(add, glyphs.TryGetValue(tt, out var used) ? used : new()),
            StandardFont standard => add(standard.ToDictionary()),
            _ => throw new InvalidOperationException("unknown font type"),
        };
}
