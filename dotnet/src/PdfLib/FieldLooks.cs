namespace PdfLib;

/// <summary>
/// Draws the widgets of a document that have no appearance in it. A viewer draws those itself from the field's value,
/// so they are seen as well (12.7.3.3): text and choices, the marks of buttons and the captions of push buttons.
/// </summary>
internal sealed class FieldLooks
{
    private readonly PdfReader _reader;
    private readonly Forms.Filling _filling;
    private readonly Forms.ValueReader _values;
    private readonly Func<PdfObject, PdfReference> _add;
    private readonly Dictionary<string, PdfReference> _fonts = new(StringComparer.Ordinal);
    private long _total;

    internal FieldLooks(PdfReader reader, Func<PdfObject, PdfReference> add)
    {
        _reader = reader;
        _filling = new Forms.Filling(reader);
        _values = new Forms.ValueReader(reader);
        _add = add;
    }

    /// <summary>The appearance for a widget, or null if it has one or shows nothing.</summary>
    internal PdfReference? Draw(PdfDictionary widget)
    {
        if (_reader.Resolve(widget.Get("AP")) is PdfDictionary ap && _reader.Resolve(ap.Get("N")) is PdfDictionary or PdfStream)
        {
            return null;
        }
        var inherited = new Dictionary<string, PdfObject>(StringComparer.Ordinal);
        PdfObject at = widget;
        for (int i = 0; i < Forms.MaxDepth && at is PdfDictionary d; i++)
        {
            foreach (string key in Forms.InheritedKeys.Concat(new[] { "I", "TI" }))
            {
                if (d.ContainsKey(key) && !inherited.ContainsKey(key))
                {
                    inherited[key] = _reader.Resolve(d.Get(key));
                }
            }
            at = _reader.Resolve(d.Get("Parent"));
        }
        var node = new Forms.Node("", null, widget, inherited, new List<Forms.Widget>());
        string kind = node.Kind();
        if (kind is "" or "signature")
        {
            return null;
        }
        var (fontName, size, color, font, align) = Forms.StyleOf(_filling, node);
        var (look, matrix) = Forms.WidgetLook(_reader, widget, font, fontName, size, color, kind == "button" ? 1 : align);
        if (!(look.Width > 0 && look.Height > 0))
        {
            return null;
        }
        bool framed = look.Border is not null || look.Background is not null;
        if (kind is "checkbox" or "radio")
        {
            PdfObject? state = widget.ContainsKey("AS") ? _reader.Resolve(widget.Get("AS")) : node.Get("V");
            bool on = state is PdfName name && name.Value != "Off";
            if (!on && !framed)
            {
                return null;
            }
            byte[] mark = kind == "checkbox" ? Forms.CheckAppearance(look, on) : Forms.RadioAppearance(look, on);
            return _add(Forms.Form(mark, look.Width, look.Height, null, matrix));
        }
        byte[]? data;
        try
        {
            data = kind == "list" ? List(look, node, framed) : Text(look, node, kind, framed);
        }
        catch (ArgumentException e)
        {
            throw new ArgumentException($"field '{FullName(widget)}' has no appearance in the file and cannot be drawn: "
                + $"{e.Message}; SetField can draw text in an embedded font", e);
        }
        if (data is null)
        {
            return null;
        }
        if (!_fonts.TryGetValue(font.Name, out PdfReference? reference))
        {
            _fonts[font.Name] = reference = _add(font.ToDictionary());
        }
        PdfDictionary resources = new PdfDictionary().Set("Font", new PdfDictionary().Set(fontName, reference));
        return _add(Forms.Form(data, look.Width, look.Height, resources, matrix));
    }

    private byte[]? List(Forms.Look look, Forms.Node node, bool framed)
    {
        var (options, chosen) = Choice(node);
        int top = node.Get("TI") is PdfInteger first ? (int)Math.Clamp(first.Value, 0, options.Shown.Count) : 0; // the option at the top
        double rows = Math.Min(look.Height / ((look.Size != 0 ? look.Size : 12.0) * 1.2), options.Shown.Count - top);
        List<string> shown = options.Shown.GetRange(top, Math.Min((int)rows + 1, options.Shown.Count - top)); // no more than fit
        if (shown.Count == 0 && !framed)
        {
            return null;
        }
        Count(shown.Sum(option => Forms.CodePoints(option) + 1L));
        return Forms.ListAppearance(look, shown, chosen.Where(i => i >= top && i < top + shown.Count).Select(i => i - top).ToList());
    }

    private byte[]? Text(Forms.Look look, Forms.Node node, string kind, bool framed)
    {
        int flags = Forms.Flags(node.Get("Ff"));
        bool multiline = kind == "text" && (flags & Forms.Multiline) != 0;
        string text = (kind == "button" ? Caption(node.Dictionary) : _values.Text(node.Get("V"))) ?? "";
        if (kind == "combo")
        {
            var (options, chosen) = Choice(node);
            text = chosen.Count > 0 ? options.Shown[chosen[0]] : text;
        }
        else if (kind == "text" && (flags & Forms.Password) != 0)
        {
            text = new string('*', Forms.CodePoints(text));
        }
        if (text.Length == 0 && !framed)
        {
            return null;
        }
        Count((Forms.CodePoints(text) + 1L) * (multiline ? 5 : 1));
        text = text.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n').Replace('\t', ' ');
        return Forms.TextAppearance(look, multiline ? text : text.Replace('\n', ' '), multiline);
    }

    /// <summary>
    /// The options of a choice, and which are chosen. Where some have the same export value, I says which of them; it
    /// does not count if it disagrees with V (12.7.4.4).
    /// </summary>
    private (Forms.Options Options, List<int> Chosen) Choice(Forms.Node node)
    {
        Forms.Options options = _filling.OptionsOf(node.Get("Opt"));
        var listed = node.Get("I") as PdfArray;
        var several = node.Get("V") as PdfArray;
        Count((several?.Count ?? 0L) + (listed?.Count ?? 0L));
        IEnumerable<PdfObject> value = several is not null ? several.Select(v => _reader.Resolve(v)) : new[] { node.Get("V") ?? PdfNull.Instance };
        HashSet<string> values = value.Select(_values.Text).OfType<string>().ToHashSet(StringComparer.Ordinal);
        if (listed is not null && values.Count > 0)
        {
            List<long> places = listed.Select(i => _reader.Resolve(i) is PdfInteger place ? place.Value : -1).ToList();
            if (places.TrueForAll(i => i >= 0 && i < options.Export.Count)
                && values.SetEquals(places.Select(i => options.Export[(int)i])))
            {
                return (options, places.Distinct().Order().Select(i => (int)i).ToList());
            }
        }
        return (options, values.Where(options.Index.ContainsKey).Select(text => options.Index[text]).Order().ToList());
    }

    private void Count(long characters)
    {
        _total += characters;
        if (_total > Forms.MaxFilledText)
        {
            throw new ArgumentException("the fields would draw too much text");
        }
    }

    /// <summary>The text on a push button (12.5.6.19), if it does not show its icon only.</summary>
    private string? Caption(PdfDictionary widget) =>
        _reader.Resolve(widget.Get("MK")) is PdfDictionary mk && _reader.Resolve(mk.Get("TP")) is not PdfInteger { Value: 1 }
            ? Forms.ValueText(_reader.Resolve(mk.Get("CA"))) : null;

    private string FullName(PdfDictionary widget)
    {
        var names = new List<string>();
        PdfObject at = widget;
        for (int i = 0; i < Forms.MaxDepth && at is PdfDictionary d; i++)
        {
            if (Forms.ValueText(_reader.Resolve(d.Get("T"))) is { Length: > 0 } name)
            {
                names.Insert(0, name);
            }
            at = _reader.Resolve(d.Get("Parent"));
        }
        return string.Join(".", names);
    }
}
