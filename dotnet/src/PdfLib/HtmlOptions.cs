namespace PdfLib;

/// <summary>
/// Options for <see cref="Document.AddHtml"/>: the page size and margins, the default font,
/// TrueType font families, where images come from, and whether headings become bookmarks.
/// </summary>
public sealed class HtmlOptions
{
    internal readonly Dictionary<string, TrueTypeFont?[]> Fonts = new();
    internal readonly List<string> FontOrder = new();

    /// <summary>The page size (A4 by default).</summary>
    public PageSize PageSize { get; set; } = PageSize.A4;

    /// <summary>The top page margin in points (54 by default).</summary>
    public double MarginTop { get; set; } = 54;

    /// <summary>The right page margin in points (54 by default).</summary>
    public double MarginRight { get; set; } = 54;

    /// <summary>The bottom page margin in points (54 by default).</summary>
    public double MarginBottom { get; set; } = 54;

    /// <summary>The left page margin in points (54 by default).</summary>
    public double MarginLeft { get; set; } = 54;

    /// <summary>
    /// The default font family: <c>Helvetica</c>, <c>Times</c> or <c>Courier</c> (or
    /// <c>sans-serif</c>, <c>serif</c>, <c>monospace</c>), or a family added with <see cref="AddFont"/>.
    /// </summary>
    public string Font { get; set; } = "Helvetica";

    /// <summary>The default font size in points (12 by default).</summary>
    public double Size { get; set; } = 12;

    /// <summary>
    /// The folder images may come from: <c>img</c> paths are relative to it, and never lead
    /// outside it. Without one, only <c>data:</c> URIs are read. Nothing is fetched over a network.
    /// </summary>
    public string? BaseDirectory { get; set; }

    /// <summary>Whether headings become bookmarks (true by default).</summary>
    public bool Bookmarks { get; set; } = true;

    /// <summary>Sets the same margin on every side.</summary>
    public HtmlOptions SetMargins(double margin) => SetMargins(margin, margin, margin, margin);

    /// <summary>Sets the page margins in points.</summary>
    public HtmlOptions SetMargins(double top, double right, double bottom, double left)
    {
        MarginTop = top;
        MarginRight = right;
        MarginBottom = bottom;
        MarginLeft = left;
        return this;
    }

    /// <summary>
    /// A TrueType font family, by the name CSS <c>font-family</c> gives it: regular, bold, italic
    /// and bold italic; null for a missing one.
    /// </summary>
    public HtmlOptions AddFont(string family, TrueTypeFont regular, TrueTypeFont? bold = null,
        TrueTypeFont? italic = null, TrueTypeFont? boldItalic = null)
    {
        ArgumentNullException.ThrowIfNull(family);
        ArgumentNullException.ThrowIfNull(regular);
        if (!Fonts.ContainsKey(family))
        {
            FontOrder.Add(family);
        }
        Fonts[family] = new[] { regular, bold, italic, boldItalic };
        return this;
    }
}
