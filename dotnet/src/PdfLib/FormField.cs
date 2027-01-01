namespace PdfLib;

/// <summary>
/// A field of a document's interactive form (ISO 32000-1:2008, 12.7.3); see <see cref="PdfReader.GetFields"/>.
/// </summary>
/// <param name="Name">The full name, its parts joined by periods.</param>
/// <param name="Kind"><c>"text"</c>, <c>"checkbox"</c>, <c>"radio"</c>, <c>"button"</c> (a push button),
/// <c>"combo"</c>, <c>"list"</c>, <c>"signature"</c>, or <c>""</c> if the file does not say.</param>
/// <param name="Value">The text, the chosen option, or the name of a button's state (<c>"Off"</c> when
/// not checked); null if it has none.</param>
/// <param name="Values">Every chosen option of a list box that allows several; otherwise the value alone.</param>
/// <param name="Options">A choice field's options (their export values), or the "on" states of check
/// boxes and radio buttons.</param>
/// <param name="Flags">The field flags (Ff).</param>
/// <param name="Widgets">Where the field is shown.</param>
/// <param name="Dictionary">The field dictionary.</param>
public sealed record FormField(string Name, string Kind, string? Value, IReadOnlyList<string> Values,
    IReadOnlyList<string> Options, int Flags, IReadOnlyList<FieldWidget> Widgets, PdfDictionary Dictionary)
{
    /// <summary>Whether the user may not change the field.</summary>
    public bool ReadOnly => (Flags & 1) != 0;

    /// <summary>Whether the field must have a value when the form is submitted.</summary>
    public bool Required => (Flags & 2) != 0;
}

/// <summary>Where a form field is shown.</summary>
/// <param name="Page">The page (zero-based), or null if no page lists the widget.</param>
/// <param name="Rect">Left, bottom, right, top; or null.</param>
public sealed record FieldWidget(int? Page, double[]? Rect);

/// <summary>
/// Options for a new form field; see the <c>Add</c> methods of <see cref="Page"/> for fields:
/// <c>new FieldOptions { Multiline = true, Size = 10 }</c>.
/// </summary>
public sealed class FieldOptions
{
    /// <summary>One of the standard 14 fonts, for the text of a text field or a choice; Helvetica by default.</summary>
    public Font Font { get; init; } = StandardFont.Of("Helvetica");

    /// <summary>Describes the field to people, also those who cannot see it (TU); null for none.</summary>
    public string? Tooltip { get; init; }

    /// <summary>The font size; 0 fits single-line text to the field. 12 by default.</summary>
    public double Size { get; init; } = 12;

    /// <summary>The color of the text, check mark or radio dot; black by default.</summary>
    public Color Color { get; init; } = Color.Black;

    /// <summary>The alignment of the text.</summary>
    public Align Align { get; init; } = Align.Left;

    /// <summary>A text field that takes several lines, wrapped to its width.</summary>
    public bool Multiline { get; init; }

    /// <summary>A text field whose text is shown as asterisks.</summary>
    public bool Password { get; init; }

    /// <summary>The most characters a text field takes; 0 for no limit.</summary>
    public int MaxLength { get; init; }

    /// <summary>
    /// A text field divided into <see cref="MaxLength"/> cells of the same width, one for each character.
    /// </summary>
    public bool Comb { get; init; }

    /// <summary>
    /// Scripts of a text field or combo box: they show a number or a date in some way, limit the value, or
    /// calculate it. Null for none.
    /// </summary>
    public FieldScripts? Scripts { get; init; }

    /// <summary>The color of the field's border, or null for none; black by default.</summary>
    public Color? Border { get; init; } = Color.Black;

    /// <summary>The color of the field's background, or null for none (the default).</summary>
    public Color? Background { get; init; }

    /// <summary>Whether the user may not change the field.</summary>
    public bool ReadOnly { get; init; }

    /// <summary>Whether the field must have a value when the form is submitted.</summary>
    public bool Required { get; init; }

    /// <summary>A combo box that also takes a value that is not one of its options.</summary>
    public bool Editable { get; init; }

    /// <summary>A list box in which any number of options can be chosen.</summary>
    public bool Multiple { get; init; }

    /// <summary>The options chosen at first in a list box that takes several; its value is then null.</summary>
    public IReadOnlyList<string> Chosen { get; init; } = Array.Empty<string>();
}
