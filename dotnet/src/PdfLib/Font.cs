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

    /// <summary><paramref name="text"/> as a line to draw.</summary>
    internal virtual TextLine Line(string text) => TextLine.Simple(this, Encode(text));

    /// <summary>
    /// Breaks <paramref name="text"/> into encoded lines no wider than <paramref name="width"/>
    /// points: at spaces and newlines, and between characters for a word too wide alone.
    /// </summary>
    public List<byte[]> Wrap(string text, double size, double width) =>
        WrapLines(text, size, width).Select(line => line.Codes).ToList();

    /// <summary>As <see cref="Wrap"/>, with the lines ready to draw.</summary>
    internal List<TextLine> WrapLines(string text, double size, double width)
    {
        double limit = width * 1000 / size; // in font units, to compare with integer widths
        byte[] space = Encode(" ");
        var lines = new List<TextLine>();
        foreach (string paragraph in text.Split('\n'))
        {
            if (this is TrueTypeFont font && UnicodeText.IsComplex(paragraph))
            {
                lines.AddRange(WrapComplex(new Paragraph(font, paragraph, true), limit, CodeWidth(space)));
            }
            else
            {
                lines.AddRange(WrapSimple(paragraph, limit, space).Select(codes => TextLine.Simple(this, codes)));
            }
        }
        return lines;
    }

    /// <summary>Breaks text without line breaks, drawn one glyph after another.</summary>
    private List<byte[]> WrapSimple(string paragraph, double limit, byte[] space)
    {
        int step = CodeSize;
        int spaceWidth = CodeWidth(space);
        var lines = new List<byte[]>();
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
        return lines;
    }

    /// <summary>
    /// Breaks complex text at spaces. Its words are measured alone, to find how many fit, and the
    /// line then as a whole, as its words may change each other.
    /// </summary>
    private static List<TextLine> WrapComplex(Paragraph paragraph, double limit, int spaceWidth)
    {
        int[] chars = paragraph.Chars;
        var words = new List<(int Start, int End, long Width)>();
        int begin = 0;
        for (int i = 0; i <= chars.Length; i++)
        {
            if (i == chars.Length || chars[i] == ' ')
            {
                words.Add((begin, i, paragraph.Line(begin, i).Width));
                begin = i + 1;
            }
        }
        var lines = new List<TextLine>();
        int k = 0;
        while (k < words.Count)
        {
            int first = words[k].Start;
            int count = 1;
            long total = words[k].Width;
            while (k + count < words.Count && total + spaceWidth + words[k + count].Width <= limit)
            {
                total += spaceWidth + words[k + count].Width;
                count++;
            }
            TextLine line = paragraph.Line(first, words[k + count - 1].End);
            if (line.Width > limit && count > 1)
            {
                int low = 1; // the most words that do fit
                int high = count - 1;
                line = paragraph.Line(first, words[k].End);
                while (low < high)
                {
                    int middle = (low + high + 1) / 2;
                    TextLine shorter = paragraph.Line(first, words[k + middle - 1].End);
                    if (shorter.Width <= limit)
                    {
                        low = middle;
                        line = shorter;
                    }
                    else
                    {
                        high = middle - 1;
                    }
                }
                count = low;
            }
            if (line.Width > limit) // one word, too wide alone: as much as fits, and the rest as a word again
            {
                int start = first;
                int end = words[k].End;
                var cuts = new List<int>();
                for (int i = first + 1; i < end; i++)
                {
                    if (paragraph.CanBreak(i))
                    {
                        cuts.Add(i);
                    }
                }
                cuts.Add(end);
                int low = 0;
                while (true)
                {
                    line = paragraph.Line(start, cuts[low]);
                    int reach = 1;
                    while (low + reach < cuts.Count) // look twice as far each time, then between
                    {
                        TextLine longer = paragraph.Line(start, cuts[low + reach]);
                        if (longer.Width > limit)
                        {
                            break;
                        }
                        low += reach;
                        line = longer;
                        reach *= 2;
                    }
                    int high = Math.Min(low + reach, cuts.Count) - 1;
                    while (low < high)
                    {
                        int middle = (low + high + 1) / 2;
                        TextLine longer = paragraph.Line(start, cuts[middle]);
                        if (longer.Width <= limit)
                        {
                            low = middle;
                            line = longer;
                        }
                        else
                        {
                            high = middle - 1;
                        }
                    }
                    if (low == cuts.Count - 1)
                    {
                        break;
                    }
                    lines.Add(line);
                    start = cuts[low];
                    low++;
                }
                words[k] = (start, end, line.Width);
                if (start != first && line.Width <= limit)
                {
                    continue;
                }
            }
            lines.Add(line);
            k += count;
        }
        return lines;
    }

    /// <summary>
    /// The resource name for <paramref name="font"/> in <paramref name="fonts"/> (F1, F2, ... in
    /// order of first use), noting the glyphs <paramref name="text"/> draws if it is a TrueType
    /// font, to embed them. <paramref name="lines"/> are those the text was broken into, if it was.
    /// </summary>
    internal static string Use(List<Font> fonts, Dictionary<TrueTypeFont, Dictionary<int, string>> glyphs,
        Font font, string text, IEnumerable<TextLine>? lines)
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
            tt.Record(used, text, lines);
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
