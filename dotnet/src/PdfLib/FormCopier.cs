using System.Text;

namespace PdfLib;

/// <summary>The form of a document, read once however many documents its pages go to.</summary>
internal sealed class FormTree
{
    private const int MaxDepth = 64;
    private const int MaxNodes = 100_000;
    private const int MaxKids = 5 * MaxNodes; // counting an array of kids for every field that names it

    private static readonly HashSet<PdfName> NotFields = new() { new("Page"), new("Pages"), new("Catalog") };

    /// <summary>
    /// A field, or a widget of one: the number of its object, or null; its parent's index, or null; its place in
    /// the parent's kids; how many entries its own array of kids has; its type (FT) and whether it has a value,
    /// its own or inherited.
    /// </summary>
    internal sealed record Node(PdfDictionary Dictionary, int? Number, int? Parent, int Place, int Kids, PdfObject? Type, bool Filled)
    {
        internal bool Signed { get; } = Filled && FormCopier.Signature.Equals(Type);
    }

    private readonly Dictionary<PdfString, string?> _names = new(ReferenceEqualityComparer.Instance); // fonts by default appearance

    internal FormTree(PdfReader reader)
    {
        Reader = reader;
        PdfDictionary form = reader.Resolve(reader.Catalog.Get("AcroForm")) as PdfDictionary ?? new PdfDictionary();
        Fonts = (reader.Resolve(form.Get("DR")) is PdfDictionary resources ? reader.Resolve(resources.Get("Font")) : null)
            as PdfDictionary ?? new PdfDictionary();
        Appearance = reader.Resolve(form.Get("DA"));
        Align = reader.Resolve(form.Get("Q"));
        NeedAppearances = reader.Resolve(form.Get("NeedAppearances")) is PdfBoolean { Value: true };
        Read(form);
        if (Nodes.Count > 0 && reader.Resolve(form.Get("CO")) is PdfArray order)
        {
            for (int place = 0; place < order.Count; place++)
            {
                if (order[place] is PdfReference reference && Index.TryGetValue(reference.Number, out int i))
                {
                    Calculated.TryAdd(i, place);
                }
            }
        }
    }

    internal PdfReader Reader { get; }

    /// <summary>The fields and widgets, each before its kids, in the order of the form.</summary>
    internal List<Node> Nodes { get; } = new();

    /// <summary>Indexes in <see cref="Nodes"/>, by object number.</summary>
    internal Dictionary<int, int> Index { get; } = new();

    /// <summary>Places in the calculation order, by index in <see cref="Nodes"/>.</summary>
    internal Dictionary<int, int> Calculated { get; } = new();

    internal PdfDictionary Fonts { get; }

    internal PdfObject Appearance { get; }

    internal PdfObject Align { get; }

    internal bool NeedAppearances { get; }

    private void Read(PdfDictionary form)
    {
        if (Reader.Resolve(form.Get("Fields")) is not PdfArray fields)
        {
            return;
        }
        long kidsRead = fields.Count;
        var stack = new Stack<(PdfObject Item, int? Parent, int Place, int Depth)>();
        for (int place = fields.Count - 1; place >= 0; place--)
        {
            stack.Push((fields[place], null, place, 0));
        }
        while (stack.Count > 0 && Nodes.Count < MaxNodes)
        {
            var (item, parent, place, depth) = stack.Pop();
            int? number = (item as PdfReference)?.Number;
            if ((number is int known && Index.ContainsKey(known)) || Reader.Resolve(item) is not PdfDictionary d
                || (d.Get("Type") is PdfName kind && NotFields.Contains(kind)))
            {
                continue;
            }
            Node? above = parent is int p ? Nodes[p] : null;
            PdfObject? type = d.ContainsKey("FT") ? Reader.Resolve(d.Get("FT")) : above?.Type;
            bool filled = d.ContainsKey("V") ? Reader.Resolve(d.Get("V")) is not PdfNull : above?.Filled ?? false;
            PdfArray kids = Reader.Resolve(d.Get("Kids")) as PdfArray ?? new PdfArray();
            kidsRead += kids.Count;
            if (kidsRead > MaxKids)
            {
                break;
            }
            if (number is int own)
            {
                Index[own] = Nodes.Count;
            }
            if (depth + 1 < MaxDepth)
            {
                for (int i = kids.Count - 1; i >= 0; i--)
                {
                    stack.Push((kids[i], Nodes.Count, i, depth + 1));
                }
            }
            Nodes.Add(new Node(d, number, parent, place, kids.Count, type, filled));
        }
    }

    /// <summary>The resource name of the font in a default appearance string (12.7.3.3), or null.</summary>
    internal string? FontName(PdfObject? appearance)
    {
        if (appearance is not PdfString text || text.Value.Length > FormCopier.MaxText)
        {
            return null;
        }
        if (!_names.TryGetValue(text, out string? name))
        {
            List<string> tokens = FormCopier.Tokens(text);
            int at = FormCopier.FontAt(tokens);
            _names[text] = name = at >= 0 ? NameOf(tokens[at]) : null;
        }
        return name;
    }

    /// <summary>The name a word of a default appearance string is.</summary>
    internal static string? NameOf(string token)
    {
        try
        {
            return (new Parser(Encoding.Latin1.GetBytes(token)).ParseObject() as PdfName)?.Value;
        }
        catch (PdfException)
        {
            return null;
        }
    }
}

/// <summary>
/// The form fields of one document that go into a new one with the pages they are on. Internal: used by
/// <see cref="Assembler"/>.
/// </summary>
/// <remarks>
/// <para>A field (ISO 32000-1:2008, 12.7.3) is copied if one of its widgets is on a copied page, with the
/// fields above it and with only those of its widgets. Fields at the top of two documents may have the same
/// name; the later one gets a new name, or the two would be one field (12.7.3.2). Their fonts come along, and
/// what they took from the form dictionary itself (12.7.2) is written in them.</para>
/// <para>A signature that is already made covers the document it was made in, so its field is not copied: the
/// page shows its picture only.</para>
/// </remarks>
internal sealed class FormCopier
{
    // In bytes. Longer names are not compared and longer default appearances not copied from the form: many
    // fields may share one.
    internal const int MaxText = 1000;

    internal static readonly PdfName Signature = new("Sig");
    private static readonly PdfName Button = new("Btn");
    private static readonly HashSet<string> FieldKeys = new() { "FT", "T", "TU", "TM", "Ff", "V", "DV", "Lock", "SV" }; // not of a widget itself
    private static readonly HashSet<string> WidgetKeys = new() { "MK", "H", "DA", "Q", "DR", "A", "AA" }; // not of other annotations that are only seen
    private static readonly char[] WhiteSpace = { '\0', '\t', '\n', '\f', '\r', ' ' }; // white-space characters (7.2.2)

    private readonly PdfReader _reader;
    private readonly PageCopier _copier;
    private readonly FormTree _tree;
    private readonly SortedSet<int> _kept = new();
    private readonly HashSet<int> _shown = new(); // widgets on pages that are copied without their fields
    private readonly List<int> _top = new();
    private readonly SortedDictionary<int, List<int>> _kids = new();
    private readonly List<(int Node, PdfReference Reference)> _above = new(); // the fields that have kids, written when the pages are
    private readonly Dictionary<int, PdfReference> _aboveByNode = new();
    private readonly Dictionary<int, PdfDictionary> _changes = new(); // what is different in the copies

    internal FormCopier(MergedForm form, PdfReader reader, PageCopier copier, List<(PdfDictionary Page, bool Forms)> pages)
    {
        _reader = reader;
        _copier = copier;
        _tree = reader.FormTree;
        var read = new HashSet<PdfObject>[] { new(ReferenceEqualityComparer.Instance), new(ReferenceEqualityComparer.Instance) }; // pages can share the array
        foreach (var (page, forms) in pages)
        {
            if (_tree.Nodes.Count == 0 || reader.Resolve(page.Get("Annots")) is not PdfArray annots || !read[forms ? 1 : 0].Add(annots))
            {
                continue;
            }
            foreach (PdfObject item in annots)
            {
                if (item is not PdfReference reference || !_tree.Index.TryGetValue(reference.Number, out int found))
                {
                    continue;
                }
                if (!forms)
                {
                    _shown.Add(found);
                    continue;
                }
                int? i = found;
                while (i is int node && !_tree.Nodes[node].Signed && _kept.Add(node))
                {
                    i = _tree.Nodes[node].Parent;
                }
            }
        }
        foreach (int i in _kept)
        {
            if (_tree.Nodes[i].Parent is not int parent)
            {
                _top.Add(i);
                continue;
            }
            if (!_kids.TryGetValue(parent, out List<int>? kids))
            {
                _kids[parent] = kids = new List<int>();
            }
            kids.Add(i);
        }
        foreach (int i in _kids.Keys)
        {
            PdfReference reference = copier.RegisterObject(_tree.Nodes[i].Number);
            _above.Add((i, reference));
            _aboveByNode[i] = reference;
        }
        Rename(form);
        UseFonts(form);
        foreach (var (i, kids) in _kids)
        {
            if (Button.Equals(_tree.Nodes[i].Type) && _tree.Nodes[i].Kids != kids.Count)
            {
                KeepOptions(i, kids);
            }
        }
    }

    internal PdfReader Reader => _reader;

    internal FormTree Tree => _tree;

    internal PageCopier Copier => _copier;

    internal static List<string> Tokens(PdfString appearance) =>
        Encoding.Latin1.GetString(appearance.Value.ToArray()).Split(WhiteSpace, StringSplitOptions.RemoveEmptyEntries).ToList();

    /// <summary>Where the name of the font is: <c>/Name size Tf</c>, the last if there are more; -1 if there is none.</summary>
    internal static int FontAt(List<string> tokens)
    {
        for (int i = tokens.Count - 1; i > 1; i--)
        {
            if (tokens[i] == "Tf" && tokens[i - 2].StartsWith('/'))
            {
                return i - 2;
            }
        }
        return -1;
    }

    private void Change(int i, string key, PdfObject value)
    {
        if (!_changes.TryGetValue(i, out PdfDictionary? changes))
        {
            _changes[i] = changes = new PdfDictionary();
        }
        changes.Set(key, value);
    }

    /// <summary>New names for the fields at the top that are called as one of another document.</summary>
    private void Rename(MergedForm form)
    {
        var names = new List<(int Node, string Name)>();
        foreach (int i in _top)
        {
            if (_reader.Resolve(_tree.Nodes[i].Dictionary.Get("T")) is PdfString name && name.Value.Length <= MaxText)
            {
                names.Add((i, name.ToText()));
            }
        }
        var own = names.Select(n => n.Name).ToHashSet();
        var renamed = new Dictionary<string, PdfString>();
        var added = new List<string>();
        foreach (var (i, text) in names)
        {
            if (!form.Names.Contains(text))
            {
                continue;
            }
            if (!renamed.TryGetValue(text, out PdfString? value))
            {
                string name = MergedForm.Free(text, form.LastNames, form.Names.Contains, own.Contains);
                added.Add(name);
                renamed[text] = value = PdfString.Text(name);
            }
            Change(i, "T", value);
        }
        form.Names.UnionWith(own);
        form.Names.UnionWith(added);
    }

    /// <summary>The fonts of the kept fields, and what fields at the top took from the form dictionary.</summary>
    private void UseFonts(MergedForm form)
    {
        var names = new Dictionary<string, string>(); // in the result, by the name here
        var appearances = new Dictionary<PdfObject, PdfString>(ReferenceEqualityComparer.Instance); // changed ones
        foreach (int i in _kept)
        {
            FormTree.Node node = _tree.Nodes[i];
            PdfObject appearance = _reader.Resolve(node.Dictionary.Get("DA"));
            if (node.Parent is null)
            {
                if (appearance is PdfNull && _tree.Appearance is PdfString text && text.Value.Length <= MaxText)
                {
                    appearance = text;
                    Change(i, "DA", text);
                }
                if (!node.Dictionary.ContainsKey("Q") && (_tree.Align is PdfInteger || form.Aligned))
                {
                    Change(i, "Q", _tree.Align as PdfInteger ?? new PdfInteger(0));
                }
            }
            string? name = _tree.FontName(appearance);
            if (name is null || !_tree.Fonts.ContainsKey(name))
            {
                continue;
            }
            if (!names.TryGetValue(name, out string? to))
            {
                names[name] = to = form.Font(name, this);
            }
            if (to != name)
            {
                if (!appearances.TryGetValue(appearance, out PdfString? changed))
                {
                    List<string> tokens = Tokens((PdfString)appearance);
                    tokens[FontAt(tokens)] = Encoding.Latin1.GetString(new PdfName(to).ToBytes());
                    appearances[appearance] = changed = new PdfString(Encoding.Latin1.GetBytes(string.Join(" ", tokens)));
                }
                Change(i, "DA", changed);
            }
        }
    }

    /// <summary>
    /// The options of a button that loses widgets. They are in the order of its widgets, and the widgets' states
    /// may be called by their place in it (12.7.4.2.3, 12.7.4.2.4): 0, 1 and so on.
    /// </summary>
    private void KeepOptions(int i, List<int> kids)
    {
        FormTree.Node node = _tree.Nodes[i];
        List<FormTree.Node> widgets = kids.Select(kid => _tree.Nodes[kid]).ToList();
        if (_reader.Resolve(node.Dictionary.Get("Opt")) is not PdfArray options || options.Count != node.Kids)
        {
            return;
        }
        // Buttons may share the array. A long option is not copied for each: they keep the whole array.
        List<PdfObject> own = widgets.Select(widget => options[widget.Place]).ToList();
        if (!own.TrueForAll(o => o is PdfReference || (o is PdfString text && text.Value.Length <= MaxText)))
        {
            return;
        }
        Change(i, "Opt", new PdfArray(own));
        var names = new Dictionary<string, string>();
        for (int place = 0; place < widgets.Count; place++)
        {
            names[$"{widgets[place].Place}"] = $"{place}";
        }
        var looks = new List<PdfDictionary>();
        foreach (FormTree.Node widget in widgets)
        {
            if (WidgetLook(widget, names) is not { } look)
            {
                return; // the states are called otherwise
            }
            looks.Add(look);
        }
        for (int k = 0; k < widgets.Count; k++)
        {
            Change(kids[k], "AP", looks[k]);
            if (_reader.Resolve(widgets[k].Dictionary.Get("AS")) is PdfName state && names.TryGetValue(state.Value, out string? to))
            {
                Change(kids[k], "AS", new PdfName(to));
            }
        }
        foreach (string key in new[] { "V", "DV" })
        {
            if (_reader.Resolve(node.Dictionary.Get(key)) is PdfName value)
            {
                Change(i, key, new PdfName(names.GetValueOrDefault(value.Value, "Off"))); // the chosen one may be left out
            }
        }
    }

    /// <summary>
    /// The widget's appearances with the new names of its states, or null if it has no state called by its place,
    /// or more than a button needs: many widgets may share them.
    /// </summary>
    private PdfDictionary? WidgetLook(FormTree.Node widget, Dictionary<string, string> names)
    {
        if (_reader.Resolve(widget.Dictionary.Get("AP")) is not PdfDictionary { Count: <= 3 } look)
        {
            return null;
        }
        var result = new PdfDictionary();
        foreach (var (key, value) in look)
        {
            if (key is not ("N" or "R" or "D"))
            {
                return null;
            }
            if (_reader.Resolve(value) is not PdfDictionary states)
            {
                if (value is not PdfReference)
                {
                    return null;
                }
                result.Set(key, value); // a stream
                continue;
            }
            var renamed = new PdfDictionary();
            foreach (var (name, form) in states)
            {
                if (states.Count > 2 || form is not PdfReference || name.Length > MaxText)
                {
                    return null;
                }
                renamed.Set(names.GetValueOrDefault(name, name), form);
            }
            result.Set(key, renamed);
        }
        return _reader.Resolve(look.Get("N")) is PdfDictionary normal && normal.ContainsKey($"{widget.Place}") ? result : null;
    }

    /// <summary>Whether the object is a field, or a widget, that is not copied.</summary>
    internal bool LeftOut(int number) => _tree.Index.TryGetValue(number, out int i) && !_kept.Contains(i) && !_shown.Contains(i)
        && !_tree.Nodes[i].Signed;

    /// <summary>The copy of a widget on a copied page, or null if the object is none.</summary>
    internal PdfObject? CopyWidget(int number) => _tree.Index.TryGetValue(number, out int i) ? Copy(i) : null;

    /// <summary>Whether the widget of a signature shows something: a stamp without an appearance is drawn as a viewer likes.</summary>
    private bool HasPicture(PdfDictionary widget) =>
        _reader.Resolve(widget.Get("AP")) is PdfDictionary look && _reader.Resolve(look.Get("N")) is PdfStream;

    private PdfDictionary Copy(int i)
    {
        FormTree.Node node = _tree.Nodes[i];
        var d = new PdfDictionary();
        bool picture = node.Signed && HasPicture(node.Dictionary);
        foreach (var (key, value) in node.Dictionary)
        {
            if (key is not ("Kids" or "Parent") && !(node.Signed && FieldKeys.Contains(key)) && !(picture && WidgetKeys.Contains(key)))
            {
                d.Set(key, value);
            }
        }
        if (picture) // it has no field any more, and some viewers do not draw a widget without one
        {
            d.Set("Subtype", new PdfName("Stamp"));
        }
        if (_changes.TryGetValue(i, out PdfDictionary? changes))
        {
            foreach (var (key, value) in changes)
            {
                d.Set(key, value);
            }
        }
        var copy = (PdfDictionary)_copier.CopyDirect(d);
        if (_kept.Contains(i))
        {
            if (node.Parent is int parent)
            {
                copy.Set("Parent", _aboveByNode[parent]);
            }
            if (_kids.TryGetValue(i, out List<int>? kids))
            {
                copy.Set("Kids", new PdfArray(References(kids)));
            }
        }
        return copy;
    }

    private IEnumerable<PdfReference> References(IEnumerable<int> nodes) => nodes
        .Select(i => _aboveByNode.TryGetValue(i, out PdfReference? above) ? above : _copier.CopyOf(_tree.Nodes[i].Number))
        .OfType<PdfReference>();

    /// <summary>Writes the fields that have kids, and returns the fields at the top.</summary>
    internal IEnumerable<PdfReference> Write(Forms.Objects writer)
    {
        foreach (var (i, reference) in _above)
        {
            writer.Set(reference, Copy(i));
        }
        return References(_top);
    }

    /// <summary>The calculated fields, in their order.</summary>
    internal IEnumerable<PdfReference> Calculated() => _tree.Calculated.Count == 0 ? Enumerable.Empty<PdfReference>()
        : References(_kept.Where(_tree.Calculated.ContainsKey).OrderBy(i => _tree.Calculated[i]));

    internal bool HasFields => _kept.Count > 0;

    internal bool HasSignatures => _kept.Any(i => Signature.Equals(_tree.Nodes[i].Type));

    internal bool NeedAppearances => _tree.NeedAppearances;
}

/// <summary>The form of a new document, made of those of the documents that its pages are from.</summary>
internal sealed class MergedForm
{
    private static readonly string[] OwnLook = { "FontDescriptor", "DescendantFonts", "CharProcs", "Widths", "ToUnicode" };

    private readonly Forms.Objects _writer;
    private readonly List<FormCopier> _sources = new();
    private readonly Dictionary<string, int> _lastFonts = new();
    private readonly Dictionary<string, (FormTree Tree, string Name)> _fonts = new(); // each one's document and its name there
    private readonly List<(string Name, FormCopier Source, string Own)> _newFonts = new(); // those of them that are copied

    internal MergedForm(Forms.Objects writer) => _writer = writer;

    /// <summary>Whether the form has an alignment for all fields that have none.</summary>
    internal bool Aligned { get; private set; }

    internal bool IsEmpty => _sources.Count == 0;

    /// <summary>The names of the fields at the top.</summary>
    internal HashSet<string> Names { get; } = new();

    /// <summary>The number last given to a name.</summary>
    internal Dictionary<string, int> LastNames { get; } = new();

    /// <summary>Says that the fields join those of a document, and new ones with these <paramref name="names"/>.</summary>
    internal void Join(FormTree tree, IEnumerable<string> names)
    {
        Names.UnionWith(names);
        foreach (FormTree.Node node in tree.Nodes.Where(n => n.Parent is null))
        {
            if (tree.Reader.Resolve(node.Dictionary.Get("T")) is PdfString name && name.Value.Length <= FormCopier.MaxText)
            {
                Names.Add(name.ToText());
            }
        }
        foreach (string name in tree.Fonts.Keys)
        {
            _fonts[name] = (tree, name);
        }
        Aligned = tree.Align is PdfInteger;
    }

    /// <summary>The fields on <paramref name="pages"/>, before these are copied: each page with whether its fields are kept.</summary>
    internal void Add(PdfReader reader, PageCopier copier, List<(PdfDictionary Page, bool Forms)> pages)
    {
        var source = new FormCopier(this, reader, copier, pages);
        copier.Fields = source;
        _sources.Add(source);
    }

    /// <summary><paramref name="name"/> with the first number, from 2, that neither the result nor the document has.</summary>
    internal static string Free(string name, Dictionary<string, int> last, Func<string, bool> taken, Func<string, bool> own)
    {
        int number = (last.TryGetValue(name, out int given) ? given : 1) + 1;
        while (taken($"{name}_{number}") || own($"{name}_{number}"))
        {
            number++;
        }
        last[name] = number;
        return $"{name}_{number}";
    }

    /// <summary>The name in the result for a font of a document. Documents share a standard font.</summary>
    internal string Font(string name, FormCopier source)
    {
        string to = name;
        if (_fonts.TryGetValue(name, out var other))
        {
            if ((ReferenceEquals(other.Tree, source.Tree) && other.Name == name)
                || (Look(source.Reader, source.Tree.Fonts.Get(name)) is { } look
                    && Look(other.Tree.Reader, other.Tree.Fonts.Get(other.Name)) is { } first && look.SequenceEqual(first)))
            {
                return name;
            }
            to = Free(name, _lastFonts, _fonts.ContainsKey, source.Tree.Fonts.ContainsKey);
        }
        _fonts[to] = (source.Tree, name);
        _newFonts.Add((to, source, name));
        return to;
    }

    /// <summary>What a font without a program or widths of its own looks like (9.6.2), or null for any other font.</summary>
    private static List<PdfObject>? Look(PdfReader reader, PdfObject? font)
    {
        if (reader.Resolve(font) is not PdfDictionary d || OwnLook.Any(d.ContainsKey))
        {
            return null;
        }
        var look = new List<PdfObject> { reader.Resolve(d.Get("Subtype")), reader.Resolve(d.Get("BaseFont")) };
        PdfObject encoding = reader.Resolve(d.Get("Encoding"));
        if (encoding is PdfDictionary e)
        {
            look.Add(reader.Resolve(e.Get("BaseEncoding")));
            PdfObject differences = reader.Resolve(e.Get("Differences"));
            if (differences is PdfArray items)
            {
                look.AddRange(items.Select(item => reader.Resolve(item)));
            }
            else
            {
                look.Add(differences);
            }
        }
        else
        {
            look.Add(encoding);
        }
        return look.All(o => o is PdfNull or PdfName or PdfInteger) ? look : null;
    }

    /// <summary>Writes the fields when the pages are copied. Returns the form dictionary, or null if there are no fields.</summary>
    internal PdfReference? Write() => WriteFields() is { } form ? _writer.Add(form) : null;

    /// <summary>As <see cref="Write"/>, for a form dictionary that the caller writes.</summary>
    internal PdfDictionary? WriteFields()
    {
        var fields = new PdfArray();
        var order = new PdfArray();
        bool signatures = false, needAppearances = false;
        foreach (FormCopier source in _sources.Where(s => s.HasFields))
        {
            foreach (PdfReference field in source.Write(_writer))
            {
                fields.Add(field);
            }
            foreach (PdfReference field in source.Calculated())
            {
                order.Add(field);
            }
            signatures |= source.HasSignatures;
            needAppearances |= source.NeedAppearances;
        }
        if (fields.Count == 0)
        {
            return null;
        }
        PdfDictionary form = new PdfDictionary().Set("Fields", fields);
        if (_newFonts.Count > 0)
        {
            var d = new PdfDictionary();
            foreach (var (name, source, own) in _newFonts)
            {
                d.Set(name, source.Copier.CopyDirect(source.Tree.Fonts.Get(own)!));
            }
            form.Set("DR", new PdfDictionary().Set("Font", d));
        }
        foreach (FormCopier source in _sources)
        {
            source.Copier.Drain();
        }
        if (order.Count > 0)
        {
            form.Set("CO", order);
        }
        if (needAppearances)
        {
            form.Set("NeedAppearances", true);
        }
        if (signatures)
        {
            form.Set("SigFlags", 1); // SignaturesExist (Table 219)
        }
        return form;
    }
}
