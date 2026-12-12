namespace PdfLib;

/// <summary>An RGB color, each component from 0 to 1.</summary>
public readonly record struct Color
{
    /// <summary>Black.</summary>
    public static readonly Color Black = new(0, 0, 0);

    /// <summary>White.</summary>
    public static readonly Color White = new(1, 1, 1);

    /// <summary>Makes a color; each component must be from 0 to 1.</summary>
    public Color(double red, double green, double blue)
    {
        if (!(red is >= 0 and <= 1 && green is >= 0 and <= 1 && blue is >= 0 and <= 1))
        {
            throw new ArgumentException($"a color is three numbers from 0 to 1, got ({red}, {green}, {blue})");
        }
        Red = red;
        Green = green;
        Blue = blue;
    }

    /// <summary>The red component.</summary>
    public double Red { get; }

    /// <summary>The green component.</summary>
    public double Green { get; }

    /// <summary>The blue component.</summary>
    public double Blue { get; }
}

/// <summary>A page size in points.</summary>
public readonly record struct PageSize(double Width, double Height)
{
    /// <summary>ISO A3.</summary>
    public static readonly PageSize A3 = new(841.89, 1190.55);

    /// <summary>ISO A4.</summary>
    public static readonly PageSize A4 = new(595.28, 841.89);

    /// <summary>ISO A5.</summary>
    public static readonly PageSize A5 = new(419.53, 595.28);

    /// <summary>US Letter.</summary>
    public static readonly PageSize Letter = new(612, 792);

    /// <summary>US Legal.</summary>
    public static readonly PageSize Legal = new(612, 1008);
}

/// <summary>Horizontal alignment for <see cref="Page.DrawTextBox"/>.</summary>
public enum Align
{
    /// <summary>Align to the left edge.</summary>
    Left,

    /// <summary>Center between the edges.</summary>
    Center,

    /// <summary>Align to the right edge.</summary>
    Right,
}

/// <summary>The document information dictionary (14.3.3). Empty fields are left out.</summary>
public sealed class DocumentInfo
{
    /// <summary>The document title.</summary>
    public string? Title { get; set; }

    /// <summary>The author.</summary>
    public string? Author { get; set; }

    /// <summary>The subject.</summary>
    public string? Subject { get; set; }

    /// <summary>Keywords.</summary>
    public string? Keywords { get; set; }

    /// <summary>The application that created the original content.</summary>
    public string? Creator { get; set; }

    /// <summary>The application that produced the PDF.</summary>
    public string? Producer { get; set; }

    /// <summary>The dictionary to write, or null when every field is empty.</summary>
    public PdfDictionary? ToDictionary()
    {
        var d = new PdfDictionary();
        foreach (var (key, value) in new[]
        {
            ("Title", Title), ("Author", Author), ("Subject", Subject),
            ("Keywords", Keywords), ("Creator", Creator), ("Producer", Producer),
        })
        {
            if (!string.IsNullOrEmpty(value))
            {
                d.Set(key, PdfString.Text(value));
            }
        }
        return d.Count > 0 ? d : null;
    }
}
