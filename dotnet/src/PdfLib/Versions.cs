namespace PdfLib;

/// <summary>
/// What changed in a document after it was signed (ISO 32000-1, 12.8.2.2 and 12.8.2.4).
/// </summary>
/// <remarks>
/// A signature stays valid when an incremental update is appended to the file (7.5.6): it is for the
/// version before the update, which the file still holds. So a reader that shows the newest version has
/// to find out what the updates did. Here both versions are opened and compared, object by object, from
/// the catalog down. What differs is sorted by what it means (a field filled in, an annotation, other
/// content of a page...) and by whether the signatures allow it. What the file holds besides, which
/// nothing refers to, is not seen and is no change.
/// </remarks>
internal sealed class Versions
{
    private const long Steps = 1_000_000; // values compared at most, and so many more for each byte of the file
    private const long StepsPerByte = 4;
    private const int ReadOnly = 1; // the field flag (Table 221)

    // The attributes that pages inherit (Table 30).
    private static readonly string[] PageAttributes = { "Resources", "MediaBox", "CropBox", "Rotate" };
    private static readonly string[] OtherKeys = { "FT", "Q", "Opt", "MaxLen" };
    private static readonly string[] TreeKeys = { "ParentTree", "IDTree" };
    private static readonly PdfName Sig = new("Sig");

    private readonly PdfReader _old;
    private readonly PdfReader _new;
    private readonly Graph _graph;
    private readonly Certification _level;
    private readonly bool _filling;
    private readonly FieldLock? _lock;
    private readonly Form _oldForm;
    private readonly Form _newForm;
    private readonly IReadOnlyList<PdfReader.PageEntry> _oldPages;
    private readonly IReadOnlyList<PdfReader.PageEntry> _newPages;

    // The page that lists each annotation, and the annotations of each page.
    private readonly Dictionary<int, int> _oldPlaces = new();
    private readonly Dictionary<int, int> _newPlaces = new();
    private readonly List<List<PdfObject>> _oldAnnotations;
    private readonly List<List<PdfObject>> _newAnnotations;

    // The object numbers of the pages, 0 for those that are no objects.
    private readonly List<int> _oldNumbers;
    private readonly List<int> _newNumbers;

    // What is compared, in order: the comparisons that it takes, the change it is if one finds a
    // difference, and other comparisons: if one of those does, that says enough.
    private readonly List<(List<int> Nodes, DocumentChange Change, List<int>? Unless)> _checks = new();

    private Versions(PdfReader old, PdfReader now, string name)
    {
        _old = old;
        _new = now;
        _graph = new Graph(old, now);
        _level = Signatures.ReadCertification(old)?.Allowed ?? Certification.Annotations;
        _filling = _level >= Certification.FormFilling;
        _oldForm = new Form(old);
        _newForm = new Form(now);
        PdfDictionary signature = _oldForm.Nodes.Where(node => node.Node.Name == name)
            .Select(node => node.Node.Get("V")).OfType<PdfDictionary>().FirstOrDefault()
            ?? throw new PdfSyntaxException("the signed version of the document does not have the signature");
        _lock = Signatures.LockOf(old, signature);
        _oldPages = old.WalkPages();
        _newPages = now.WalkPages();
        _oldAnnotations = AnnotationsOf(old, _oldPages, _oldPlaces);
        _newAnnotations = AnnotationsOf(now, _newPages, _newPlaces);
        _oldNumbers = _oldPages.Select(page => page.Reference?.Number ?? 0).ToList();
        _newNumbers = _newPages.Select(page => page.Reference?.Number ?? 0).ToList();
    }

    internal static List<DocumentChange> ChangesSince(PdfReader reader, SignatureInfo signature)
    {
        if (!signature.Intact)
        {
            throw new ArgumentException("the signature is not for a version of the document: "
                + (signature.Problem ?? "its bytes are not intact"), nameof(signature));
        }
        if (signature.CoversDocument)
        {
            return new List<DocumentChange>();
        }
        PdfReader old = reader.VersionOf(signature.SignedLength);
        List<DocumentChange>? changes = old.IsRepaired || reader.IsRepaired ? null
            : new Versions(old, reader, signature.Name).Run();
        if (changes is null || old.IsRepaired || reader.IsRepaired) // perhaps while it was read
        {
            throw new PdfSyntaxException("a version of the document is damaged, so the versions cannot be compared");
        }
        return changes;
    }

    /// <summary>
    /// Compares values of two versions of a document, with all that they refer to. Each pair of objects is
    /// compared once; then what refers to a pair that differs, differs as well.
    /// </summary>
    private sealed class Graph
    {
        private readonly PdfReader _old;
        private readonly PdfReader _new;
        private readonly Dictionary<(int, int), int> _pairs = new();
        private readonly List<List<int>> _above = new(); // of each comparison, those that it is a part of
        private readonly List<bool> _differs = new();
        private readonly Stack<(int Node, int Old, int New)> _todo = new();
        private long _left;

        internal Graph(PdfReader old, PdfReader now)
        {
            _old = old;
            _new = now;
            _left = Steps + StepsPerByte * now.RawData.Length;
        }

        /// <summary>Objects that are compared by themselves: a reference to one is the same if its number is.</summary>
        internal HashSet<int> Apart { get; } = new();

        /// <summary>Begins a comparison, which <see cref="Finish"/> completes: its number, for <see cref="Differs"/>.</summary>
        internal int Compare(PdfObject? before, PdfObject? after)
        {
            int node = NewNode(false);
            Values(node, before ?? PdfNull.Instance, after ?? PdfNull.Instance);
            return node;
        }

        /// <summary>A comparison that finds a difference.</summary>
        internal int Mark() => NewNode(true);

        internal bool Differs(List<int> nodes) => nodes.Exists(node => _differs[node]);

        private int NewNode(bool differs)
        {
            _differs.Add(differs);
            _above.Add(new List<int>());
            return _differs.Count - 1;
        }

        private static PdfObject? Load(PdfReader reader, int number)
        {
            try
            {
                return reader.Get(number);
            }
            catch (PdfException)
            {
                return null;
            }
        }

        internal void Finish()
        {
            while (_todo.TryPop(out var next))
            {
                PdfObject? a = Load(_old, next.Old);
                PdfObject? b = Load(_new, next.New);
                if (a is not null && b is not null)
                {
                    Values(next.Node, a, b);
                }
                else if (a is not null || b is not null || !_old.SameEntry(_new, next.Old, next.New))
                {
                    _differs[next.Node] = true; // if neither can be read, they are the same in the same place
                }
            }
            var stack = new Stack<int>(Enumerable.Range(0, _differs.Count).Where(node => _differs[node]));
            while (stack.TryPop(out int node))
            {
                foreach (int above in _above[node])
                {
                    if (!_differs[above])
                    {
                        _differs[above] = true;
                        stack.Push(above);
                    }
                }
            }
        }

        internal void Spend(long steps)
        {
            _left -= steps;
            if (_left < 0)
            {
                throw new PdfUnsupportedException("the versions of the document take too long to compare");
            }
        }

        private void Values(int node, PdfObject before, PdfObject after)
        {
            var stack = new Stack<(PdfObject, PdfObject)>();
            stack.Push((before, after));
            while (stack.TryPop(out var next))
            {
                Spend(1);
                var (a, b) = next;
                if (a is PdfReference refA && b is PdfReference refB)
                {
                    if (refA.Number == refB.Number && Apart.Contains(refA.Number))
                    {
                        continue;
                    }
                    if (!_pairs.TryGetValue((refA.Number, refB.Number), out int pair))
                    {
                        pair = NewNode(false);
                        _pairs[(refA.Number, refB.Number)] = pair;
                        _todo.Push((pair, refA.Number, refB.Number));
                    }
                    _above[pair].Add(node);
                    continue;
                }
                try
                {
                    a = _old.Resolve(a);
                    b = _new.Resolve(b);
                }
                catch (PdfException)
                {
                    _differs[node] = true;
                    return;
                }
                bool same = true;
                if (a is PdfStream streamA && b is PdfStream streamB)
                {
                    same = streamA.Raw.AsSpan().SequenceEqual(streamB.Raw);
                    if (same)
                    {
                        Entries(stack, streamA.Dictionary, streamB.Dictionary, "Length");
                    }
                }
                else if (a is PdfDictionary dictA && b is PdfDictionary dictB)
                {
                    Entries(stack, dictA, dictB, null);
                }
                else if (a is PdfArray arrayA && b is PdfArray arrayB && arrayA.Count == arrayB.Count)
                {
                    Spend(arrayA.Count);
                    for (int i = 0; i < arrayA.Count; i++)
                    {
                        stack.Push((arrayA[i], arrayB[i]));
                    }
                }
                else
                {
                    same = a.Equals(b);
                }
                if (!same)
                {
                    _differs[node] = true;
                    return;
                }
            }
        }

        private void Entries(Stack<(PdfObject, PdfObject)> stack, PdfDictionary before, PdfDictionary after, string? without)
        {
            Spend(before.Count + after.Count);
            foreach (var (key, value) in before)
            {
                if (key != without)
                {
                    stack.Push((value, after.Get(key) ?? PdfNull.Instance));
                }
            }
            foreach (var (key, value) in after)
            {
                if (key != without && !before.ContainsKey(key))
                {
                    stack.Push((PdfNull.Instance, value));
                }
            }
        }
    }

    /// <summary>The fields of a version's form: by object number, or by name those that are no objects.</summary>
    private sealed class Form
    {
        internal Form(PdfReader reader)
        {
            foreach (Forms.Node node in Forms.FieldNodes(reader))
            {
                object key = node.Reference is PdfReference reference ? reference.Number : node.Name;
                if (ByKey.TryAdd(key, node))
                {
                    Nodes.Add((key, node));
                }
                if (node.Reference is not null)
                {
                    Numbers.Add(node.Reference.Number);
                }
                Numbers.UnionWith(node.Widgets.Select(widget => widget.Reference).OfType<PdfReference>().Select(r => r.Number));
            }
        }

        internal Dictionary<object, Forms.Node> ByKey { get; } = new();

        internal List<(object Key, Forms.Node Node)> Nodes { get; } = new();

        internal HashSet<int> Numbers { get; } = new(); // of the fields and their widgets
    }

    private List<DocumentChange> Run()
    {
        _graph.Apart.UnionWith(_oldNumbers.Intersect(_newNumbers).Where(number => number != 0));
        _graph.Apart.UnionWith(_oldForm.Numbers.Intersect(_newForm.Numbers));
        _graph.Apart.UnionWith(_oldPlaces.Keys.Intersect(_newPlaces.Keys));
        foreach (var (a, b) in new[]
        {
            (_old.Trailer.Get("Root"), _new.Trailer.Get("Root")),
            (_old.Catalog.Get("AcroForm"), _new.Catalog.Get("AcroForm")),
            (_old.Catalog.Get("StructTreeRoot"), _new.Catalog.Get("StructTreeRoot")),
        })
        {
            if (a is PdfReference before && b is PdfReference after && before.Number == after.Number)
            {
                _graph.Apart.Add(before.Number);
            }
        }
        var elements = new List<(PdfDictionary Old, PdfDictionary New)>();
        int added = Elements(elements);
        ComparePages();
        CompareFields();
        CompareForm();
        CompareStructure(elements, added);
        CompareDocument();
        _graph.Finish();
        return _checks.Where(check => _graph.Differs(check.Nodes) && !(check.Unless is not null && _graph.Differs(check.Unless)))
            .Select(check => check.Change).ToList();
    }

    private void Check(List<int> nodes, ChangeKind kind, string action, string name, int? page, bool allowed,
        List<int>? unless = null) =>
        _checks.Add((nodes, new DocumentChange(kind, action, name, page, allowed), unless));

    private void Found(ChangeKind kind, string action, string name, int? page, bool allowed, List<int>? unless = null) =>
        Check(new List<int> { _graph.Mark() }, kind, action, name, page, allowed, unless);

    /// <summary>Compares an entry of a dictionary, which is a change by itself.</summary>
    private void Entry(PdfDictionary before, PdfDictionary after, string key, ChangeKind kind, int? page, bool allowed)
    {
        PdfObject? a = before.Get(key);
        PdfObject? b = after.Get(key);
        string action = a is null ? "added" : b is null ? "removed" : "changed";
        Check(new List<int> { _graph.Compare(a, b) }, kind, action, key, page, allowed);
    }

    private static IEnumerable<string> Names(PdfDictionary a, PdfDictionary b) =>
        a.Keys.Union(b.Keys).OrderBy(key => key, StringComparer.Ordinal);

    // -- pages and annotations ------------------------------------------------------

    private List<List<PdfObject>> AnnotationsOf(PdfReader reader, IReadOnlyList<PdfReader.PageEntry> pages,
        Dictionary<int, int> places)
    {
        var output = new List<List<PdfObject>>();
        for (int index = 0; index < pages.Count; index++)
        {
            List<PdfObject> items = reader.Resolve(pages[index].Page.Get("Annots")) is PdfArray annots
                ? annots.ToList() : new List<PdfObject>();
            _graph.Spend(items.Count);
            foreach (PdfReference reference in items.OfType<PdfReference>())
            {
                places.TryAdd(reference.Number, index);
            }
            output.Add(items);
        }
        return output;
    }

    private void ComparePages()
    {
        if (!_oldNumbers.SequenceEqual(_newNumbers))
        {
            Found(ChangeKind.Page, "changed", "", null, false);
        }
        var indexes = new Dictionary<int, int>();
        for (int i = 0; i < _newNumbers.Count; i++)
        {
            indexes.TryAdd(_newNumbers[i], i);
        }
        for (int before = 0; before < _oldNumbers.Count; before++)
        {
            int number = _oldNumbers[before];
            int after = indexes.TryGetValue(number, out int index) ? index : -1;
            if (number == 0) // no object of its own: the page in the same place
            {
                after = before < _newNumbers.Count && _newNumbers[before] == 0 ? before : -1;
            }
            if (after < 0)
            {
                continue;
            }
            PdfDictionary a = _oldPages[before].Page;
            PdfDictionary b = _newPages[after].Page;
            List<int> nodes = PageAttributes.Select(key => _graph.Compare(TextExtractor.Inherited(_old, a, key),
                TextExtractor.Inherited(_new, b, key))).ToList();
            foreach (string key in Names(a, b))
            {
                if (PageAttributes.Contains(key) || key is "Annots" or "Parent" or "LastModified"
                    || (key == "Tabs" && !a.ContainsKey(key)))
                {
                    continue; // the editor says Tabs of a tagged page when it adds an annotation
                }
                nodes.Add(_graph.Compare(a.Get(key), b.Get(key)));
            }
            Check(nodes, ChangeKind.Page, "changed", "", after, false);
            Entry(a, b, "LastModified", ChangeKind.Metadata, after, _filling);
            CompareAnnotations(_oldAnnotations[before], _newAnnotations[after], after);
        }
    }

    /// <summary>Compares the annotations of a page but for the widgets of fields, which are compared with those.</summary>
    private void CompareAnnotations(List<PdfObject> oldItems, List<PdfObject> newItems, int page)
    {
        List<int> before = oldItems.OfType<PdfReference>().Select(item => item.Number).Distinct().ToList();
        List<int> after = newItems.OfType<PdfReference>().Select(item => item.Number).Distinct().ToList();
        var hadBefore = new HashSet<int>(before);
        var hasNow = new HashSet<int>(after);
        var pairs = new List<(PdfObject? Old, PdfObject? New)>();
        pairs.AddRange(before.Where(number => !_oldForm.Numbers.Contains(number)).Select(number =>
            ((PdfObject?)new PdfReference(number), hasNow.Contains(number) ? (PdfObject?)new PdfReference(number) : null)));
        pairs.AddRange(after.Where(number => !hadBefore.Contains(number) && !_newForm.Numbers.Contains(number))
            .Select(number => ((PdfObject?)null, (PdfObject?)new PdfReference(number))));
        List<PdfObject> directA = oldItems.Where(item => item is not PdfReference).ToList();
        List<PdfObject> directB = newItems.Where(item => item is not PdfReference).ToList();
        for (int i = 0; i < Math.Max(directA.Count, directB.Count); i++)
        {
            pairs.Add((i < directA.Count ? directA[i] : null, i < directB.Count ? directB[i] : null));
        }
        foreach (var (oldItem, newItem) in pairs)
        {
            PdfObject? a = TryResolve(_old, oldItem);
            PdfObject? b = TryResolve(_new, newItem);
            int node = a is null || b is null ? _graph.Mark() : _graph.Compare(a, b); // null: one cannot be read
            PdfObject? shown = b is PdfDictionary ? b : a;
            string name = shown is PdfDictionary d && d.Get("Subtype") is PdfName subtype ? PdfName.Text(subtype.Value) : "";
            bool widget = name == "Widget";
            Check(new List<int> { node }, widget ? ChangeKind.Field : ChangeKind.Annotation,
                oldItem is null ? "added" : newItem is null ? "removed" : "changed", widget ? "" : name, page,
                !widget && _level >= Certification.Annotations);
        }
    }

    private static PdfObject? TryResolve(PdfReader reader, PdfObject? obj)
    {
        try
        {
            return reader.Resolve(obj);
        }
        catch (PdfException)
        {
            return null;
        }
    }

    // -- the form ---------------------------------------------------------------------

    private static bool IsSigned(Forms.Node node) => Sig.Equals(node.Get("FT")) && node.Get("V") is PdfDictionary;

    private void CompareFields()
    {
        var parents = new HashSet<int>();
        foreach (var (key, node) in _newForm.Nodes)
        {
            int? page = null;
            foreach (Forms.Widget widget in node.Widgets)
            {
                if (page is null && widget.Reference is not null && _newPlaces.TryGetValue(widget.Reference.Number, out int index))
                {
                    page = index;
                }
            }
            if (_oldForm.ByKey.TryGetValue(key, out Forms.Node? before))
            {
                CompareField(before, node, page, parents);
            }
            else if (IsSigned(node))
            {
                Signed(new List<int> { _graph.Mark() }, node, page, true);
            }
            else
            {
                Found(ChangeKind.Field, "added", node.Name, page, false);
            }
        }
        foreach (var (key, node) in _oldForm.Nodes)
        {
            if (!_newForm.ByKey.ContainsKey(key))
            {
                Found(ChangeKind.Field, "removed", node.Name, null, false);
            }
        }
    }

    /// <summary>A signature or time stamp that was added.</summary>
    private void Signed(List<int> nodes, Forms.Node node, int? page, bool allowed)
    {
        bool stamp = _new.Resolve(((PdfDictionary)node.Get("V")!).Get("SubFilter")) is PdfName { Value: "ETSI.RFC3161" };
        bool seen = node.Widgets.Exists(widget =>
            Forms.RectOf(_new, widget.Dictionary) is double[] rect && rect[0] < rect[2] && rect[1] < rect[3]);
        // One that is seen changes the page, which only the level for signatures allows.
        Check(nodes, stamp ? ChangeKind.Timestamp : ChangeKind.Signature, "added", node.Name, page,
            allowed && ((stamp && !seen) || _filling));
    }

    private void CompareField(Forms.Node before, Forms.Node after, int? page, HashSet<int> parents)
    {
        var value = new List<int> { _graph.Compare(before.Get("V"), after.Get("V")) };
        var look = new List<int> { _graph.Compare(before.Get("DA"), after.Get("DA")) };
        List<int> rest = OtherKeys.Select(key => _graph.Compare(before.Get(key), after.Get(key))).ToList();
        int flags = Forms.Flags(before.Get("Ff"));
        int newFlags = Forms.Flags(after.Get("Ff"));
        if (before.Name != after.Name || (newFlags != flags && newFlags != (flags | ReadOnly)))
        {
            rest.Add(_graph.Mark());
        }
        var pairs = new List<(PdfDictionary Old, PdfDictionary New, bool IsField)> { (before.Dictionary, after.Dictionary, true) };
        if (!before.Widgets.Select(widget => widget.Reference?.Number ?? 0)
                .SequenceEqual(after.Widgets.Select(widget => widget.Reference?.Number ?? 0)))
        {
            rest.Add(_graph.Mark());
        }
        foreach (var (a, b) in before.Widgets.Zip(after.Widgets))
        {
            if (a.Reference is not null
                && Place(a.Reference, _oldPlaces, _oldNumbers) != Place(a.Reference, _newPlaces, _newNumbers))
            {
                rest.Add(_graph.Mark()); // on another page
            }
            if (!ReferenceEquals(a.Dictionary, before.Dictionary) || !ReferenceEquals(b.Dictionary, after.Dictionary))
            {
                pairs.Add((a.Dictionary, b.Dictionary, false));
            }
        }
        PdfDictionary oldField = before.Dictionary;
        PdfDictionary newField = after.Dictionary;
        while (true) // the fields that it is below
        {
            int aboveA = (oldField.Get("Parent") as PdfReference)?.Number ?? 0;
            int aboveB = (newField.Get("Parent") as PdfReference)?.Number ?? 0;
            if (aboveA != aboveB)
            {
                rest.Add(_graph.Mark());
                break;
            }
            if (aboveA == 0 || !parents.Add(aboveA))
            {
                break;
            }
            if (_old.Get(aboveA) is not PdfDictionary nextA || _new.Get(aboveB) is not PdfDictionary nextB)
            {
                break;
            }
            (oldField, newField) = (nextA, nextB);
            pairs.Add((nextA, nextB, true));
        }
        foreach (var (a, b, isField) in pairs)
        {
            foreach (string key in Names(a, b))
            {
                if (key is "Kids" or "Parent" || (isField && Forms.InheritedKeys.Contains(key)))
                {
                    continue;
                }
                // What goes with a field's value, and what changes when it is filled in.
                List<int> part = key is "RV" or "I" ? value : key is "AP" or "AS" or "DA" or "M" ? look : rest;
                part.Add(_graph.Compare(a.Get(key), b.Get(key)));
            }
        }
        if (IsSigned(before))
        {
            Check(value.Concat(look).Concat(rest).ToList(), ChangeKind.Field, "changed", after.Name, page, false);
            return;
        }
        Check(rest, ChangeKind.Field, "changed", after.Name, page, false);
        if (newFlags != flags) // read-only now, as programs make the fields that a signature locks
        {
            Found(ChangeKind.Field, "changed", after.Name, page, _filling, rest);
        }
        bool unlocked = _lock is null || !_lock.Covers(before.Name);
        if (IsSigned(after))
        {
            Signed(value, after, page, unlocked);
            return;
        }
        bool allowed = unlocked && _filling;
        Check(value, ChangeKind.FieldValue, before.Get("V") is null or PdfNull ? "added"
            : after.Get("V") is null or PdfNull ? "removed" : "changed", after.Name, page, allowed);
        Check(look, ChangeKind.FieldAppearance, "changed", after.Name, page, allowed, value);
    }

    /// <summary>The page that lists a widget: its object number, or its index if it is no object; null if none does.</summary>
    private static (int Number, int Index)? Place(PdfReference widget, Dictionary<int, int> places, List<int> numbers) =>
        !places.TryGetValue(widget.Number, out int index) ? null
            : (numbers[index], numbers[index] != 0 ? 0 : index);

    private static PdfDictionary DictionaryOf(PdfReader reader, PdfObject? obj) =>
        reader.Resolve(obj) as PdfDictionary ?? new PdfDictionary();

    /// <summary>Compares what the form says for all its fields.</summary>
    private void CompareForm()
    {
        PdfDictionary before = DictionaryOf(_old, _old.Catalog.Get("AcroForm"));
        PdfDictionary after = DictionaryOf(_new, _new.Catalog.Get("AcroForm"));
        var nodes = new List<int>();
        foreach (string key in Names(before, after))
        {
            if (key is "Fields" or "SigFlags" or "NeedAppearances" || (key is "DR" or "DA" && !before.ContainsKey(key)))
            {
                continue;
            }
            if (key == "DR") // fonts for the fields that were filled in can be added
            {
                Kept(nodes, before.Get(key), after.Get(key), 2);
            }
            else
            {
                nodes.Add(_graph.Compare(before.Get(key), after.Get(key)));
            }
        }
        Check(nodes, ChangeKind.Other, "changed", "AcroForm", null, false);
    }

    /// <summary>
    /// Compares the entries that a dictionary had, and not those that were added: to it, or to the
    /// dictionaries in it, down to <paramref name="levels"/>.
    /// </summary>
    private void Kept(List<int> nodes, PdfObject? before, PdfObject? after, int levels)
    {
        PdfObject a = _old.Resolve(before);
        if (a is PdfDictionary dictA && _new.Resolve(after) is PdfDictionary dictB)
        {
            foreach (var (key, value) in dictA)
            {
                if (levels > 1)
                {
                    Kept(nodes, value, dictB.Get(key), levels - 1);
                }
                else
                {
                    nodes.Add(_graph.Compare(value, dictB.Get(key)));
                }
            }
        }
        else if (a is not PdfNull)
        {
            nodes.Add(_graph.Compare(before, after));
        }
    }

    // -- the structure of a tagged document ------------------------------------------

    /// <summary>The kids of a structure element, which can be one without an array.</summary>
    private static List<PdfObject> Kids(PdfReader reader, PdfDictionary element)
    {
        PdfObject? kids = element.Get("K");
        return reader.Resolve(kids) switch
        {
            PdfArray array => array.ToList(),
            PdfNull => new List<PdfObject>(),
            _ => new List<PdfObject> { kids! },
        };
    }

    private static bool SameKid(PdfObject a, PdfObject b) => a switch
    {
        PdfDictionary => b is PdfDictionary,
        PdfReference reference => b is PdfReference other && other.Number == reference.Number,
        _ => b is not (PdfArray or PdfStream) && a.Equals(b),
    };

    /// <summary>
    /// Collects the structure elements of the signed version, each with what it is now: the number of kids
    /// that were added, or -1 if some are gone. A reference to an element is the same if its number is.
    /// </summary>
    private int Elements(List<(PdfDictionary Old, PdfDictionary New)> pairs)
    {
        if (_old.Resolve(_old.Catalog.Get("StructTreeRoot")) is not PdfDictionary first
            || _new.Resolve(_new.Catalog.Get("StructTreeRoot")) is not PdfDictionary second)
        {
            return 0;
        }
        pairs.Add((first, second));
        var done = new HashSet<int>();
        int added = 0;
        for (int i = 0; i < pairs.Count; i++) // which grows
        {
            List<PdfObject> before = Kids(_old, pairs[i].Old);
            List<PdfObject> after = Kids(_new, pairs[i].New);
            _graph.Spend(before.Count + after.Count + 1);
            added += after.Count - before.Count;
            int at = 0;
            foreach (PdfObject kid in before)
            {
                while (at < after.Count && !SameKid(kid, after[at]))
                {
                    at++;
                }
                if (at == after.Count)
                {
                    return -1;
                }
                if (kid is PdfDictionary direct)
                {
                    pairs.Add((direct, (PdfDictionary)after[at]));
                }
                else if (kid is PdfReference reference && done.Add(reference.Number))
                {
                    PdfObject? a = TryResolve(_old, kid);
                    PdfObject? b = TryResolve(_new, kid);
                    if (a is PdfDictionary dictA && b is PdfDictionary dictB)
                    {
                        _graph.Apart.Add(reference.Number);
                        pairs.Add((dictA, dictB));
                    }
                    else if (!Equals(a, b))
                    {
                        return -1;
                    }
                }
                at++;
            }
        }
        return added;
    }

    private void CompareStructure(List<(PdfDictionary Old, PdfDictionary New)> elements, int added)
    {
        if (elements.Count == 0) // one of the versions has no structure, or neither has
        {
            Entry(_old.Catalog, _new.Catalog, "StructTreeRoot", ChangeKind.Structure, null, false);
            return;
        }
        var nodes = new List<int>();
        if (added < 0)
        {
            nodes.Add(_graph.Mark());
        }
        for (int i = 0; i < elements.Count; i++)
        {
            var (before, after) = elements[i];
            foreach (string key in Names(before, after))
            {
                if (key != "K" && !(i == 0 && key is "ParentTree" or "ParentTreeNextKey" or "RoleMap" or "ClassMap" or "IDTree"))
                {
                    nodes.Add(_graph.Compare(before.Get(key), after.Get(key)));
                }
            }
        }
        var (a, b) = elements[0];
        Kept(nodes, a.Get("RoleMap"), b.Get("RoleMap"), 1);
        Kept(nodes, a.Get("ClassMap"), b.Get("ClassMap"), 1);
        foreach (string name in TreeKeys)
        {
            string entries = name == "IDTree" ? "Names" : "Nums";
            var before = Navigation.TreeEntries(_old, a.Get(name), entries);
            var after = new Dictionary<PdfObject, PdfObject?>();
            foreach (var (key, value) in Navigation.TreeEntries(_new, b.Get(name), entries))
            {
                if (key is PdfInteger or PdfString)
                {
                    after.TryAdd(key, value);
                }
            }
            _graph.Spend(before.Count + after.Count);
            if (before.Count >= Navigation.MaxEntries) // not all were read
            {
                nodes.Add(_graph.Compare(a.Get(name), b.Get(name)));
            }
            foreach (var (key, value) in before)
            {
                if (key is PdfInteger or PdfString)
                {
                    nodes.Add(_graph.Compare(value, after.TryGetValue(key, out PdfObject? now) ? now : null));
                }
            }
        }
        Check(nodes, ChangeKind.Structure, "changed", "StructTreeRoot", null, false);
        if (added > 0)
        {
            Found(ChangeKind.Structure, "added", "StructTreeRoot", null, true, nodes);
        }
    }

    // -- the rest -----------------------------------------------------------------------

    private void CompareDocument()
    {
        PdfDictionary before = _old.Catalog;
        PdfDictionary after = _new.Catalog;
        Entry(before, after, "DSS", ChangeKind.ValidationData, null, true);
        Entry(before, after, "Extensions", ChangeKind.Metadata, null, true); // which the other additions may need
        Entry(before, after, "Version", ChangeKind.Metadata, null, true);
        // Programs that fill in a form write when they did.
        Entry(before, after, "Metadata", ChangeKind.Metadata, null, _filling);
        Entry(_old.Trailer, _new.Trailer, "Info", ChangeKind.Metadata, null, _filling);
        foreach (string key in Names(before, after))
        {
            if (key is not ("AcroForm" or "DSS" or "Extensions" or "Metadata" or "Pages" or "StructTreeRoot" or "Type"
                or "Version"))
            {
                Entry(before, after, key, ChangeKind.Other, null, false);
            }
        }
        Entry(_old.Trailer, _new.Trailer, "Encrypt", ChangeKind.Other, null, false);
    }
}
