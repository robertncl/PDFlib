namespace PdfLib;

/// <summary>
/// Takes out of the structure tree what repeats page content that a <see cref="Redactor"/> removed:
/// the words (<see cref="Redactor.Words"/>) of the elements it was in, and of those around them; the
/// removed annotations; and the originals of redacted forms.
/// </summary>
internal sealed class StructureRedactor
{
    private const int MaxNodes = 1_000_000;

    /// <summary>A structure element being looked at: its dictionary, and its kids as they will be.</summary>
    private sealed class Element
    {
        internal Element(PdfDictionary dictionary, PdfReference? reference, Element? parent, int? page)
        {
            Dictionary = dictionary;
            Reference = reference;
            Parent = parent;
            Page = page;
        }

        internal PdfDictionary Dictionary { get; set; }

        internal PdfReference? Reference { get; } // null if it is no object of its own

        internal Element? Parent { get; }

        internal int? Page { get; set; } // the object number of the page its content is on

        internal List<object> Kids { get; } = new(); // PdfObject, or Element for one that is no object of its own

        internal bool Touched { get; set; } // whether something in it was removed

        internal bool Changed { get; set; } // whether its kids changed
    }

    private readonly PdfReader _reader;
    private readonly Dictionary<int, Redactor.Traces> _pages;
    private readonly Redactor.Traces _anywhere = new(); // those of all the pages
    private readonly HashSet<int> _removed;
    private readonly Action<PdfObject> _copied;
    private readonly HashSet<int> _seen = new();
    private readonly List<Element> _elements = new();
    private int _nodes;

    private StructureRedactor(PdfReader reader, Dictionary<int, Redactor.Traces> pages, HashSet<int> removed,
        Action<PdfObject> copied)
    {
        _reader = reader;
        _pages = pages;
        _removed = removed;
        _copied = copied;
        foreach (Redactor.Traces traces in pages.Values)
        {
            _anywhere.HitMarks.UnionWith(traces.HitMarks);
            foreach (var (target, copy) in traces.Replaced)
            {
                _anywhere.Replaced.TryAdd(target, copy);
            }
        }
    }

    /// <summary>
    /// <paramref name="pages"/> are the redacted pages, by object number, and
    /// <paramref name="removed"/> the object numbers of the annotations taken off them.
    /// <paramref name="copied"/> counts what is copied of the file's objects. Changed objects go to
    /// <paramref name="replace"/>; returns a changed tree root that is no object of its own, else null.
    /// </summary>
    internal static PdfDictionary? Redact(PdfReader reader, Dictionary<int, Redactor.Traces> pages, HashSet<int> removed,
        Action<PdfObject> copied, Action<PdfReference, PdfDictionary> replace)
    {
        PdfObject? rootReference = reader.Catalog.Get("StructTreeRoot");
        if (reader.Resolve(rootReference) is not PdfDictionary root)
        {
            return null;
        }
        var tree = new StructureRedactor(reader, pages, removed, copied);
        var reference = rootReference as PdfReference;
        if (reference is not null)
        {
            tree._seen.Add(reference.Number);
        }
        tree.Visit(new Element(root, reference, null, null));
        tree.VisitLost(root.Get("ParentTree"));
        return tree.Rewrite(replace);
    }

    private void Count()
    {
        if (++_nodes > MaxNodes)
        {
            throw new PdfSyntaxException($"the structure tree has more than {MaxNodes} nodes: too many to redact");
        }
    }

    private static int? Number(PdfObject? obj, int? otherwise) => obj is PdfReference reference ? reference.Number : otherwise;

    /// <summary>What redacting <paramref name="page"/> left, or null; content that does not say its page may be on any.</summary>
    private Redactor.Traces? On(int? page) => page is int number ? _pages.GetValueOrDefault(number) : _anywhere;

    private void Visit(Element top)
    {
        var stack = new Stack<Element>();
        stack.Push(top);
        _elements.Add(top);
        while (stack.Count > 0)
        {
            Element element = stack.Pop();
            element.Page = Number(element.Dictionary.Get("Pg"), element.Page);
            if (element.Dictionary.Get("K") is not { } k)
            {
                continue;
            }
            IEnumerable<PdfObject> items = _reader.Resolve(k) is PdfArray array ? array : new[] { k };
            foreach (PdfObject item in items)
            {
                Count();
                bool hit = false;
                object? kid = item;
                PdfObject obj = _reader.Resolve(item);
                if (obj is PdfDictionary && item is not PdfReference)
                {
                    _copied(obj); // an array that elements share is written with each of them
                }
                if (obj is PdfInteger number)
                {
                    hit = On(element.Page)?.HitMarks.Contains((0, number.Value)) ?? false;
                }
                else if (obj is PdfDictionary d)
                {
                    string type = _reader.Resolve(d.Get("Type")) is PdfName name ? name.Value : "";
                    if (type is "MCR" or "OBJR")
                    {
                        bool marked = type == "MCR";
                        string entry = marked ? "Stm" : "Obj";
                        int target = Number(d.Get(entry), 0)!.Value;
                        Redactor.Traces? traces = On(Number(d.Get("Pg"), element.Page));
                        if (marked && _reader.Resolve(d.Get("MCID")) is PdfInteger mcid)
                        {
                            hit = traces?.HitMarks.Contains((target, mcid.Value)) ?? false;
                        }
                        PdfReference? copy = null;
                        bool replaced = traces?.Replaced.TryGetValue(target, out copy) ?? false;
                        bool gone = !marked && _removed.Contains(target);
                        if (!marked && (gone || replaced))
                        {
                            hit = true;
                        }
                        if (replaced || gone)
                        {
                            element.Changed = true;
                            kid = copy is not null ? Redactor.Without(d, Array.Empty<string>()).Set(entry, copy) : null;
                        }
                    }
                    else
                    {
                        var reference = item as PdfReference;
                        if (reference is null || _seen.Add(reference.Number))
                        {
                            var child = new Element(d, reference, element, element.Page);
                            _elements.Add(child);
                            stack.Push(child);
                            if (reference is null)
                            {
                                kid = child;
                            }
                        }
                    }
                }
                if (kid is not null)
                {
                    element.Kids.Add(kid);
                }
                for (Element? up = hit ? element : null; up is { Touched: false }; up = up.Parent)
                {
                    up.Touched = true;
                }
            }
        }
    }

    /// <summary>Looks at elements the tree has lost, that the parent tree still leads to.</summary>
    private void VisitLost(PdfObject? parentTree)
    {
        var trees = new Stack<PdfObject>();
        var lost = new List<PdfReference>();
        var arrays = new HashSet<int>(); // of those, by object number
        if (parentTree is not null)
        {
            trees.Push(parentTree);
        }
        while (trees.Count > 0)
        {
            PdfObject entry = trees.Pop();
            Count();
            if (entry is PdfReference reference && !_seen.Add(reference.Number))
            {
                continue;
            }
            if (_reader.Resolve(entry) is not PdfDictionary node)
            {
                continue;
            }
            if (_reader.Resolve(node.Get("Kids")) is PdfArray kids)
            {
                foreach (PdfObject kid in kids)
                {
                    Count();
                    trees.Push(kid);
                }
            }
            if (_reader.Resolve(node.Get("Nums")) is PdfArray nums)
            {
                foreach (PdfObject item in nums)
                {
                    Count();
                    if (_reader.Resolve(item) is PdfArray owners)
                    {
                        if (item is not PdfReference shared || arrays.Add(shared.Number))
                        {
                            lost.AddRange(owners.OfType<PdfReference>());
                        }
                    }
                    else if (item is PdfReference owner)
                    {
                        lost.Add(owner);
                    }
                }
            }
        }
        foreach (PdfReference reference in lost)
        {
            Count();
            if (!_seen.Contains(reference.Number) && _reader.Resolve(reference) is PdfDictionary d)
            {
                _seen.Add(reference.Number);
                Visit(new Element(d, reference, null, null));
            }
        }
    }

    private PdfDictionary? Rewrite(Action<PdfReference, PdfDictionary> replace)
    {
        PdfDictionary? root = null;
        for (int i = _elements.Count - 1; i >= 0; i--) // kids before the elements they are in
        {
            Element element = _elements[i];
            if (!element.Touched && !element.Changed)
            {
                continue;
            }
            PdfDictionary d = Redactor.Without(element.Dictionary, element.Touched ? Redactor.Words : Array.Empty<string>());
            if (element.Touched && d.Get("A") is { } a)
            {
                _copied(_reader.Resolve(a));
                if (WithoutDescribed(a) is { } attributes)
                {
                    d.Set("A", attributes);
                }
                else
                {
                    d.Remove("A");
                }
            }
            var kids = new PdfArray(element.Kids.Select(kid => kid is Element e ? e.Dictionary : (PdfObject)kid));
            if (kids.Count == 0)
            {
                d.Remove("K");
            }
            else
            {
                d.Set("K", kids.Count == 1 ? kids[0] : kids);
            }
            element.Dictionary = d;
            if (element.Reference is not null)
            {
                replace(element.Reference, d);
            }
            else if (element.Parent is not null)
            {
                element.Parent.Changed = true;
            }
            else
            {
                root = d;
            }
        }
        return root;
    }

    /// <summary>
    /// An element's attributes (14.7.5) without a table's summary, a field's description and user
    /// properties, which can repeat its content; null if none are left.
    /// </summary>
    private PdfObject? WithoutDescribed(PdfObject a)
    {
        var array = _reader.Resolve(a) as PdfArray;
        var kept = new PdfArray();
        IEnumerable<PdfObject> items = array is not null ? array : new[] { a };
        foreach (PdfObject item in items)
        {
            PdfObject value = _reader.Resolve(item);
            if ((value is PdfStream stream ? stream.Dictionary : value) is PdfDictionary d)
            {
                if (new PdfName("UserProperties").Equals(_reader.Resolve(d.Get("O"))))
                {
                    continue;
                }
                if (d.ContainsKey("Summary") || d.ContainsKey("Desc"))
                {
                    kept.Add(Redactor.Without(d, new[] { "Summary", "Desc" }));
                    continue;
                }
            }
            kept.Add(item);
        }
        return array is not null ? kept : kept.Count == 0 ? null : kept[0];
    }
}
