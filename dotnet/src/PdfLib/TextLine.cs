namespace PdfLib;

/// <summary>One line of text in a font, ready to draw.</summary>
internal sealed class TextLine
{
    /// <summary>
    /// What is shown together: its rise, what it says if its glyphs do not tell (a digit, then the
    /// text), and its codes (<c>byte[]</c>) with the adjustments between them.
    /// </summary>
    internal sealed record Part(long Rise, string Said, List<object> Items);

    public TextLine(byte[] codes, long width, List<Part> parts, List<Layout.Shaped> glyphs)
    {
        Codes = codes;
        Width = width;
        Parts = parts;
        Glyphs = glyphs;
    }

    /// <summary>The character codes, from left to right.</summary>
    public byte[] Codes { get; }

    /// <summary>The width, in thousandths of the font size.</summary>
    public long Width { get; }

    public List<Part> Parts { get; }

    /// <summary>Each glyph with the text it stands for, if the text is complex; empty for simple text.</summary>
    public List<Layout.Shaped> Glyphs { get; }

    public static TextLine Simple(Font font, byte[] codes)
    {
        var parts = new List<Part>();
        if (codes.Length > 0)
        {
            parts.Add(new Part(0, "", font.Kerned(codes)));
        }
        return new TextLine(codes, font.CodeWidth(codes), parts, new List<Layout.Shaped>());
    }

    /// <summary>Shows the line at the text position; nothing for an empty line.</summary>
    public void Show(ContentBuilder c, double size)
    {
        long rise = 0;
        string said = "";
        foreach (Part part in Parts)
        {
            if (part.Said != said)
            {
                if (said.Length > 0)
                {
                    c.EndMarkedContent();
                }
                if (part.Said.Length > 0)
                {
                    c.BeginActualText(part.Said[1..]);
                }
                said = part.Said;
            }
            if (part.Rise != rise)
            {
                c.SetTextRise(part.Rise * size / 1000);
                rise = part.Rise;
            }
            c.ShowKerned(part.Items);
        }
        if (said.Length > 0)
        {
            c.EndMarkedContent();
        }
        if (rise != 0)
        {
            c.SetTextRise(0);
        }
    }
}
