namespace PdfLib;

/// <summary>
/// Draws the widgets of a document that have no appearance in it. A viewer draws those itself from the field's value,
/// so they are seen as well (12.7.3.3): text and choices, the marks of buttons and the captions of push buttons. If the
/// form has NeedAppearances, viewers do so for all text and choices: what the file has may show an old value.
/// An appearance with the text of the value is kept, as it may have a font that can show more.
/// </summary>
internal sealed class FieldLooks
{
    private readonly PdfReader _reader;
    private readonly Forms.Filling _filling;
    private readonly Forms.ValueReader _values;
    private readonly Func<PdfObject, PdfReference> _add;
    private readonly Dictionary<string, PdfReference> _fonts = new(StringComparer.Ordinal);
    private readonly bool _needed; // NeedAppearances
    private readonly Dictionary<PdfStream, string?> _pictures = new(ReferenceEqualityComparer.Instance); // the text of appearances
    private readonly TextExtractor.Extractor _extractor;
    private long _total;

    internal FieldLooks(PdfReader reader, Func<PdfObject, PdfReference> add)
    {
        _reader = reader;
        _filling = new Forms.Filling(reader);
        _values = new Forms.ValueReader(reader);
        _add = add;
        _extractor = new TextExtractor.Extractor(reader);
        _needed = reader.Resolve(reader.Catalog.Get("AcroForm")) is PdfDictionary form
            && reader.Resolve(form.Get("NeedAppearances")) is PdfBoolean { Value: true };
    }

    /// <summary>Whether a widget is seen otherwise than as the appearance that the file has for it, and the
    /// appearance for it then, or null if it shows nothing.</summary>
    internal (bool Otherwise, PdfReference? Look) Draw(PdfDictionary widget)
    {
        PdfObject? reference = (_reader.Resolve(widget.Get("AP")) as PdfDictionary)?.Get("N");
        PdfObject picture = _reader.Resolve(reference);
        bool pictured = picture is PdfDictionary or PdfStream;
        if (pictured && !_needed)
        {
            return (false, null);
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
        if (pictured && (kind is not ("text" or "combo" or "list") || IsRight(node, kind, reference!, picture)))
        {
            return (false, null);
        }
        return (true, kind is "" or "signature" ? null : Draw(node, kind, pictured));
    }

    /// <summary>Whether an appearance has the text of the field's value. Which options of a list are chosen is not
    /// told by its text.</summary>
    private bool IsRight(Forms.Node node, string kind, PdfObject reference, PdfObject picture)
    {
        if (kind == "list" || picture is not PdfStream stream)
        {
            return false;
        }
        string text = TextOf(node, kind);
        Count(Forms.CodePoints(text) + 1L);
        if (!_pictures.TryGetValue(stream, out string? found))
        {
            try
            {
                found = WithoutSpace(_extractor.FormText(reference));
            }
            catch (PdfException)
            {
                found = null;
            }
            _pictures[stream] = found;
        }
        return found == WithoutSpace(text);
    }

    private static string WithoutSpace(string text) => string.Concat(text.Where(c => c is not ((>= '\t' and <= ' ') or '\u00A0')));

    /// <summary>The text that a field shows, if it is not a list.</summary>
    private string TextOf(Forms.Node node, string kind)
    {
        string text = (kind == "button" ? Caption(node.Dictionary) : _values.Text(node.Get("V"))) ?? "";
        if (kind == "combo")
        {
            var (options, chosen) = Choice(node);
            return chosen.Count > 0 ? options.Shown[chosen[0]] : text;
        }
        return kind == "text" && (Forms.Flags(node.Get("Ff")) & Forms.Password) != 0 ? new string('*', Forms.CodePoints(text)) : text;
    }

    private PdfReference? Draw(Forms.Node node, string kind, bool pictured)
    {
        PdfDictionary widget = node.Dictionary;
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
            string why = pictured ? "has to be drawn anew (NeedAppearances)" : "has no appearance in the file";
            throw new ArgumentException($"field '{FullName(widget)}' {why} and cannot be drawn: "
                + $"{e.Message}; SetField can draw text in an embedded font", e);
        }
        if (data is null)
        {
            return null;
        }
        if (!_fonts.TryGetValue(font.Name, out PdfReference? resource))
        {
            _fonts[font.Name] = resource = _add(font.ToDictionary());
        }
        PdfDictionary resources = new PdfDictionary().Set("Font", new PdfDictionary().Set(fontName, resource));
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
        bool multiline = kind == "text" && (Forms.Flags(node.Get("Ff")) & Forms.Multiline) != 0;
        string text = TextOf(node, kind);
        if (text.Length == 0 && !framed)
        {
            return null;
        }
        int comb = kind == "text" ? Forms.CombOf(Forms.Flags(node.Get("Ff")), node.Get("MaxLen")) : 0;
        Count((Forms.CodePoints(text) + 1L + comb) * (multiline || comb > 0 ? 5 : 1));
        text = text.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n').Replace('\t', ' ');
        return Forms.TextAppearance(look, multiline ? text : text.Replace('\n', ' '), multiline, comb);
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
