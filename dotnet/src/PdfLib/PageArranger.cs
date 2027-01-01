namespace PdfLib;

/// <summary>
/// Pages that an <see cref="Editor"/> moves, deletes and adds. The page tree (ISO 32000-1:2008,
/// 7.7.3) becomes one node with every page, which then states itself what it inherited from the
/// nodes between. What belongs to a deleted page leaves the document with it: its annotations, their
/// form fields (12.7.3), the bookmarks (12.3.3) and named destinations (12.3.2.3) that open it, and
/// its content in the structure tree (14.7). Every other reference to the page becomes null. Each
/// page keeps its page label (12.4.2).
/// </summary>
internal sealed class PageArranger
{
    private const int MaxNodes = 1_000_000; // read of the form, of a name or number tree, and of the structure tree
    private const int MaxInheritDepth = 64;

    /// <summary>The document as the edit leaves it: <c>Current</c> gives an object, and <c>Put</c> replaces one.</summary>
    internal sealed record Output(Func<PdfObject?, PdfObject> Current, Action<PdfReference, PdfObject> Put,
        Func<PdfObject, PdfReference> Add);

    /// <summary>A bookmark, a form field or a structure element, with what is in it.</summary>
    private sealed class Node
    {
        internal Node(PdfDictionary dictionary, PdfReference? reference, Node? parent, int? page = null)
        {
            Dictionary = dictionary;
            Reference = reference;
            Parent = parent;
            Page = page;
        }

        internal PdfDictionary Dictionary;
        internal readonly PdfReference? Reference;
        internal readonly Node? Parent;
        internal List<object> Kids = new(); // nodes, and objects that are none
        internal int? Page; // an element's: the object number of the page its content is on; a bookmark's: the page's index
        internal double? Top;
        internal bool Lost; // something in it is gone
        internal bool Changed; // it is to be written again
        internal bool Gone;
        internal long Visible; // a bookmark's: how many below it show when it is open
    }

    private readonly PdfReader _reader;
    private readonly IReadOnlyList<(int? Source, PdfReference? Reference)> _order;
    private readonly Output _out;
    private readonly Action<PdfObject> _copied;
    private readonly PdfReference _catalogReference;
    private readonly PdfDictionary _catalog;
    private readonly IReadOnlyList<PdfReference?> _refs;
    private readonly HashSet<int> _deleted = new();
    private readonly HashSet<int> _gone = new(); // the deleted pages, by object number
    private readonly Dictionary<int, PdfReference> _dropped = new(); // their annotations
    private readonly HashSet<int> _listed = new(); // the annotations of the pages that stay
    private readonly HashSet<long> _keys = new(); // of the deleted pages and annotations, in the parent tree
    private readonly OutlineReader _destinations;

    /// <summary>
    /// Arranges the pages of <paramref name="reader"/> in <paramref name="order"/>: for each page, its
    /// index in the file (null for a new one) and its reference (null if it is no object of its own).
    /// </summary>
    internal PageArranger(PdfReader reader, IReadOnlyList<(int? Source, PdfReference? Reference)> order, Output output,
        Action<PdfObject> copied)
    {
        _reader = reader;
        _order = order;
        _out = output;
        _copied = copied;
        _catalogReference = (PdfReference)reader.Trailer.Get("Root")!;
        _catalog = Forms.Copy((PdfDictionary)output.Current(_catalogReference));
        _refs = reader.PageReferences;
        var kept = order.Where(s => s.Source is not null).Select(s => s.Source!.Value).ToHashSet();
        for (int i = 0; i < _refs.Count; i++)
        {
            if (!kept.Contains(i))
            {
                _deleted.Add(i);
                if (_refs[i] is { } reference)
                {
                    _gone.Add(reference.Number);
                }
            }
        }
        _destinations = new OutlineReader(reader);
    }

    internal void Write()
    {
        WriteLabels();
        WriteTree();
        if (_deleted.Count > 0)
        {
            DropAnnotations();
            foreach (int i in _deleted)
            {
                if (_refs[i] is { } reference)
                {
                    _out.Put(reference, PdfNull.Instance);
                }
            }
            PruneFields();
            PruneOutline();
            PruneDestinations();
            PruneStructure();
        }
        int last = -1;
        foreach (var (source, _) in _order)
        {
            if (source is int index)
            {
                if (index < last)
                {
                    OrderStructure();
                    break;
                }
                last = index;
            }
        }
        var old = (PdfDictionary)_out.Current(_catalogReference);
        if (old.Count != _catalog.Count || old.Any(e => !ReferenceEquals(_catalog.Get(e.Key), e.Value)))
        {
            _out.Put(_catalogReference, _catalog);
        }
    }

    /// <summary>Replaces the dictionary that <paramref name="holder"/> has as <paramref name="key"/>, which is <paramref name="entry"/>.</summary>
    private void Save(PdfObject? entry, PdfDictionary holder, string key, PdfDictionary value)
    {
        if (entry is PdfReference reference)
        {
            _out.Put(reference, value);
        }
        else
        {
            holder.Set(key, value);
        }
    }

    // -- the page tree -------------------------------------------------------

    private void WriteTree()
    {
        PdfDictionary root;
        PdfReference rootReference;
        if (_catalog.Get("Pages") is PdfReference entry && _out.Current(entry) is PdfDictionary old
            && !_refs.Any(r => r is not null && r.Number == entry.Number))
        {
            root = Forms.Copy(old);
            rootReference = entry;
        }
        else // damaged: the tree is no object of its own, or it is a page itself
        {
            root = new PdfDictionary();
            rootReference = _out.Add(PdfNull.Instance);
            _catalog.Set("Pages", rootReference);
        }
        // Resources in the tree itself.
        var shared = new Dictionary<PdfObject, PdfReference>(ReferenceEqualityComparer.Instance);
        var kids = new PdfArray();
        foreach (var (source, given) in _order)
        {
            PdfReference? reference = given;
            var d = (PdfDictionary)(reference is not null ? _out.Current(reference) : _reader.Pages[source!.Value]);
            if (reference is not null && d.Get("Parent") is PdfReference parent && parent.Number == rootReference.Number)
            {
                kids.Add(reference); // it still inherits what it did
                continue;
            }
            if (reference is null)
            {
                _copied(d);
            }
            d = Forms.Copy(d);
            if (reference is null)
            {
                d.Remove("StructParents"); // it may be that of an equal page, and no element can name this one
            }
            if (source is null) // a new page takes nothing from the tree
            {
                if (root.ContainsKey("CropBox") && !d.ContainsKey("CropBox"))
                {
                    d.Set("CropBox", d.Get("MediaBox"));
                }
                if (root.ContainsKey("Rotate") && !d.ContainsKey("Rotate"))
                {
                    d.Set("Rotate", 0);
                }
            }
            else
            {
                foreach (string key in PageCopier.Inheritable)
                {
                    if (d.ContainsKey(key) || Inherited(d, key) is not { } value)
                    {
                        continue;
                    }
                    if (!shared.TryGetValue(value, out PdfReference? own))
                    {
                        _copied(value);
                        if (value is PdfDictionary)
                        {
                            shared[value] = own = _out.Add(value);
                        }
                    }
                    d.Set(key, own ?? value);
                }
            }
            d.Set("Parent", rootReference);
            if (reference is null)
            {
                reference = _out.Add(d);
            }
            else
            {
                _out.Put(reference, d);
            }
            kids.Add(reference);
        }
        root.Set("Type", new PdfName("Pages"));
        root.Set("Kids", kids);
        root.Set("Count", kids.Count);
        root.Remove("Parent");
        _out.Put(rootReference, root);
    }

    /// <summary>What <paramref name="page"/> has as <paramref name="key"/> from the nodes above it, as it stands there.</summary>
    private PdfObject? Inherited(PdfDictionary page, string key)
    {
        var seen = new HashSet<int>();
        PdfObject node = page;
        for (int i = 0; i < MaxInheritDepth; i++)
        {
            if (node is not PdfDictionary d || d.Get("Parent") is not PdfReference parent || !seen.Add(parent.Number))
            {
                return null;
            }
            node = _reader.Resolve(parent);
            if (node is PdfDictionary above && above.Get(key) is { } value)
            {
                return value;
            }
        }
        return null;
    }

    // -- page labels ---------------------------------------------------------

    private void WriteLabels()
    {
        PdfObject? entry = _catalog.Get("PageLabels");
        if (_reader.Resolve(entry) is not PdfDictionary)
        {
            return; // the pages are numbered from 1 wherever they are
        }
        int count = _refs.Count;
        var ranges = Navigation.LabelRanges(_reader, count);
        var old = new List<(PageLabelStyle? Style, string Prefix, long Number)>(count);
        for (int i = 0; i < ranges.Count; i++)
        {
            var (first, style, prefix, start) = ranges[i];
            int end = i + 1 < ranges.Count ? ranges[i + 1].First : count;
            for (int page = first; page < end; page++)
            {
                old.Add((style, prefix, start + page - first));
            }
        }
        var labels = new List<Navigation.Label>();
        (PageLabelStyle? Style, string Prefix, long Number)? last = null;
        for (int i = 0; i < _order.Count; i++)
        {
            var label = _order[i].Source is int source ? old[source] : (null, "", 1);
            if (last is not var (style, prefix, number) || label.Style != style || label.Prefix != prefix
                || (style is not null && label.Number != number + 1))
            {
                labels.Add(new Navigation.Label(i, label.Style, label.Prefix,
                    label.Style is not null ? (int)Math.Min(label.Number, int.MaxValue) : 1));
            }
            last = label;
        }
        Save(entry, _catalog, "PageLabels", Navigation.PageLabelsTree(labels));
    }

    // -- what belongs to deleted pages ---------------------------------------

    private void DropAnnotations()
    {
        var read = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance); // the lists: pages can share one
        IEnumerable<PdfObject> Annotations(PdfDictionary page) =>
            _out.Current(page.Get("Annots")) is PdfArray annots && read.Add(annots) ? annots : Enumerable.Empty<PdfObject>();
        foreach (var (source, reference) in _order)
        {
            PdfObject page = reference is not null ? _out.Current(reference) : _reader.Pages[source!.Value];
            foreach (PdfObject item in Annotations((PdfDictionary)page))
            {
                if (item is PdfReference annotation)
                {
                    _listed.Add(annotation.Number);
                }
            }
        }
        foreach (int i in _deleted)
        {
            PdfDictionary page = _reader.Pages[i];
            if (_refs[i] is not null)
            {
                NoteKey(page, "StructParents");
            }
            foreach (PdfObject item in Annotations(page))
            {
                var annotation = item as PdfReference;
                if (annotation is not null && _listed.Contains(annotation.Number))
                {
                    continue;
                }
                NoteKey(_out.Current(item), "StructParent");
                if (annotation is not null)
                {
                    _dropped[annotation.Number] = annotation;
                }
            }
        }
        foreach (PdfReference reference in _dropped.Values)
        {
            _out.Put(reference, PdfNull.Instance);
        }
    }

    private void NoteKey(PdfObject holder, string name)
    {
        if (holder is PdfDictionary d && _out.Current(d.Get(name)) is PdfInteger key)
        {
            _keys.Add(key.Value);
        }
    }

    private bool IsGone(PdfObject? obj) => obj is PdfReference reference && _gone.Contains(reference.Number);

    private bool IsDropped(PdfReference? reference) => reference is not null && _dropped.ContainsKey(reference.Number);

    private static Action Counter(string what)
    {
        int nodes = 0;
        return () =>
        {
            if (++nodes > MaxNodes)
            {
                throw new PdfSyntaxException($"the {what} has more than {MaxNodes} nodes: too many to delete pages");
            }
        };
    }

    private static PdfArray Written(List<object> kids) => new(kids.Select(k => k is Node node ? node.Reference ?? (PdfObject)node.Dictionary : k));

    /// <summary>
    /// Takes the fields of the deleted pages out of the form. A field that is on other pages too
    /// stays there.
    /// </summary>
    private void PruneFields()
    {
        PdfObject? entry = _catalog.Get("AcroForm");
        if (_out.Current(entry) is not PdfDictionary acro)
        {
            return;
        }
        Action count = Counter("form");
        var top = new Node(new PdfDictionary().Set("Kids", acro.Get("Fields")), null, null);
        var nodes = new List<Node> { top };
        var stack = new Stack<Node>(nodes);
        var seen = new HashSet<int>();
        while (stack.TryPop(out Node? node))
        {
            if (_out.Current(node.Dictionary.Get("Kids")) is not PdfArray kids)
            {
                continue;
            }
            foreach (PdfObject item in kids)
            {
                count();
                var reference = item as PdfReference;
                // Looked at below even if its annotation is gone: it may hold other fields.
                PdfObject obj = IsDropped(reference) ? _reader.Resolve(item) : _out.Current(item);
                if (obj is not PdfDictionary d || (reference is not null && !seen.Add(reference.Number)))
                {
                    node.Kids.Add(item);
                    continue;
                }
                var kid = new Node(d, reference, node);
                node.Kids.Add(kid);
                nodes.Add(kid);
                stack.Push(kid);
            }
        }
        for (int i = nodes.Count - 1; i >= 0; i--) // kids before the fields they are in
        {
            Node node = nodes[i];
            int had = node.Kids.Count;
            node.Lost = node.Kids.RemoveAll(k => k is Node { Gone: true }) > 0;
            if (node == top)
            {
                break;
            }
            PdfDictionary d = node.Dictionary;
            if (had > 0)
            {
                node.Gone = node.Kids.Count == 0;
            }
            else
            {
                node.Gone = IsDropped(node.Reference)
                    || (new PdfName("Widget").Equals(_out.Current(d.Get("Subtype"))) && IsGone(d.Get("P"))
                        && !(node.Reference is not null && _listed.Contains(node.Reference.Number)));
            }
            if (node.Gone)
            {
                if (node.Reference is not null)
                {
                    _out.Put(node.Reference, PdfNull.Instance);
                }
            }
            else if (node.Lost || node.Changed || IsDropped(node.Reference))
            {
                node.Dictionary = Forms.Copy(d).Set("Kids", Written(node.Kids));
                if (node.Reference is not null)
                {
                    _out.Put(node.Reference, node.Dictionary);
                }
                else
                {
                    node.Parent!.Changed = true;
                }
            }
        }
        if (!top.Lost && !top.Changed)
        {
            return;
        }
        PdfDictionary form = Forms.Copy(acro);
        form.Set("Fields", Written(top.Kids));
        if (_out.Current(form.Get("CO")) is PdfArray calculated)
        {
            _copied(calculated);
            form.Set("CO", new PdfArray(calculated.Where(item => _out.Current(item) is not PdfNull)));
        }
        Save(entry, _catalog, "AcroForm", form);
    }

    /// <summary>Whether a destination or an action opens a deleted page.</summary>
    private bool OpensDeleted(PdfObject? obj)
    {
        PdfObject value = _reader.Resolve(obj);
        PdfDictionary d = new PdfDictionary().Set("Dest", value);
        if (value is PdfDictionary action)
        {
            d.Set("A", action);
            if (action.ContainsKey("D") && !action.ContainsKey("S")) // a named destination (12.3.2.3)
            {
                d.Set("Dest", action.Get("D"));
            }
        }
        return _destinations.Destination(d).Page is int page && _deleted.Contains(page);
    }

    private bool IsOpen(PdfDictionary bookmark) => _out.Current(bookmark.Get("Count")) is PdfInteger { Value: > 0 };

    /// <summary>
    /// Takes the bookmarks that open deleted pages out of the outline. One with other bookmarks
    /// below it stays, and opens the first one's page.
    /// </summary>
    private void PruneOutline()
    {
        PdfObject? entry = _catalog.Get("Outlines");
        if (_out.Current(entry) is not PdfDictionary outlines)
        {
            return;
        }
        var top = new Node(outlines, entry as PdfReference, null);
        var nodes = new List<Node> { top };
        var stack = new Stack<(Node Node, int Depth)>();
        stack.Push((top, 0));
        var seen = new HashSet<int>();
        while (stack.TryPop(out var next))
        {
            var (node, depth) = next;
            PdfObject? item = node.Dictionary.Get("First");
            while (item is PdfReference reference && !seen.Contains(reference.Number))
            {
                seen.Add(reference.Number);
                if (_out.Current(item) is not PdfDictionary d)
                {
                    break;
                }
                if (nodes.Count > OutlineReader.MaxItems || depth == OutlineReader.MaxDepth)
                {
                    return; // too much to read: it stays as it is, but opens deleted pages no more
                }
                var kid = new Node(d, reference, node);
                node.Kids.Add(kid);
                nodes.Add(kid);
                stack.Push((kid, depth + 1));
                item = d.Get("Next");
            }
            if (item is not null and not PdfReference)
            {
                return; // not as an outline is made
            }
        }
        for (int n = nodes.Count - 1; n >= 0; n--) // those below before those above them
        {
            Node node = nodes[n];
            int had = node.Kids.Count;
            List<Node> kids = node.Kids.Cast<Node>().Where(k => !k.Gone).ToList();
            node.Lost = kids.Count < had;
            PdfDictionary d = node.Dictionary;
            bool open = true;
            if (node != top)
            {
                open = IsOpen(d);
                (node.Page, node.Top) = _destinations.Destination(d);
                bool opensDeleted = node.Page is int page && _deleted.Contains(page);
                if (kids.Count == 0 && (opensDeleted || (node.Lost && !d.ContainsKey("Dest") && !d.ContainsKey("A"))))
                {
                    node.Gone = true;
                    _out.Put(node.Reference!, PdfNull.Instance);
                    continue;
                }
                if (opensDeleted)
                {
                    d = Forms.Copy(d);
                    d.Remove("A");
                    d.Remove("Dest");
                    (node.Page, node.Top) = (kids[0].Page, kids[0].Top);
                    if (node.Page is int first && _refs[first] is { } target)
                    {
                        d.Set("Dest", Document.Destination(target, node.Top));
                    }
                    node.Changed = true;
                }
            }
            foreach (Node kid in kids)
            {
                node.Visible += 1 + (IsOpen(kid.Dictionary) ? kid.Visible : 0);
            }
            if (node.Lost || kids.Exists(k => k.Lost))
            {
                node.Lost = true; // so those above count again too
                d = Forms.Copy(d);
                d.Remove("First");
                d.Remove("Last");
                d.Remove("Count");
                if (kids.Count > 0)
                {
                    d.Set("First", kids[0].Reference);
                    d.Set("Last", kids[^1].Reference);
                    d.Set("Count", open ? node.Visible : -node.Visible);
                }
                node.Changed = true;
            }
            for (int i = 0; kids.Count < had && i < kids.Count; i++)
            {
                Node kid = kids[i];
                PdfReference? before = i > 0 ? kids[i - 1].Reference : null;
                PdfReference? after = i + 1 < kids.Count ? kids[i + 1].Reference : null;
                if ((kid.Dictionary.Get("Prev") as PdfReference)?.Number != before?.Number
                    || (kid.Dictionary.Get("Next") as PdfReference)?.Number != after?.Number)
                {
                    kid.Dictionary = Forms.Copy(kid.Dictionary);
                    kid.Dictionary.Remove("Prev");
                    kid.Dictionary.Set("Prev", before);
                    kid.Dictionary.Remove("Next");
                    kid.Dictionary.Set("Next", after);
                    _out.Put(kid.Reference!, kid.Dictionary);
                }
            }
            node.Kids = kids.ToList<object>();
            node.Dictionary = d;
            if (node.Changed && node != top)
            {
                _out.Put(node.Reference!, d);
            }
        }
        if (top.Kids.Count > 0)
        {
            if (top.Changed)
            {
                Save(entry, _catalog, "Outlines", top.Dictionary);
            }
        }
        else if (top.Lost)
        {
            _catalog.Remove("Outlines");
            if (new PdfName("UseOutlines").Equals(_out.Current(_catalog.Get("PageMode"))))
            {
                _catalog.Remove("PageMode");
            }
        }
    }

    /// <summary>
    /// The entries of a name tree (<paramref name="key"/> is "Names") or a number tree ("Nums"), all of
    /// them (7.9.6).
    /// </summary>
    private List<(PdfObject Key, PdfObject Value)> Pairs(PdfObject root, string key) =>
        Pairs(_out.Current, root, key, Counter(key == "Names" ? "name tree" : "number tree"));

    /// <summary>As the other, for any edit; <paramref name="count"/> is called for each entry.</summary>
    internal static List<(PdfObject Key, PdfObject Value)> Pairs(Func<PdfObject?, PdfObject> current, PdfObject root, string key,
        Action count)
    {
        var pairs = new List<(PdfObject, PdfObject)>();
        var stack = new Stack<PdfObject>();
        stack.Push(root);
        var seen = new HashSet<int>();
        while (stack.TryPop(out PdfObject? entry))
        {
            if ((entry is PdfReference reference && !seen.Add(reference.Number)) || current(entry) is not PdfDictionary node)
            {
                continue;
            }
            if (current(node.Get(key)) is PdfArray items)
            {
                for (int i = 0; i + 1 < items.Count; i += 2)
                {
                    count();
                    pairs.Add((items[i], items[i + 1]));
                }
            }
            if (current(node.Get("Kids")) is PdfArray kids)
            {
                for (int i = kids.Count - 1; i >= 0; i--)
                {
                    count();
                    stack.Push(kids[i]);
                }
            }
        }
        return pairs;
    }

    /// <summary>
    /// Takes entries out of the name or number tree that <paramref name="holder"/> has as
    /// <paramref name="name"/>, which becomes one node. Returns whether <paramref name="holder"/>
    /// itself was changed.
    /// </summary>
    private bool Filter(PdfDictionary holder, string name, string key, Func<PdfObject, PdfObject, bool> drop)
    {
        if (holder.Get(name) is not { } entry || _out.Current(entry) is not PdfDictionary)
        {
            return false;
        }
        var pairs = Pairs(entry, key);
        var kept = new PdfArray();
        foreach (var (k, value) in pairs)
        {
            if (!drop(k, value))
            {
                kept.Add(k).Add(value);
            }
        }
        if (kept.Count == 2 * pairs.Count)
        {
            return false;
        }
        Save(entry, holder, name, new PdfDictionary().Set(key, kept));
        return entry is not PdfReference;
    }

    private void PruneDestinations()
    {
        if (OpensDeleted(_catalog.Get("OpenAction")))
        {
            _catalog.Remove("OpenAction");
        }
        if (_out.Current(_catalog.Get("Dests")) is PdfDictionary old)
        {
            var kept = new PdfDictionary();
            foreach (var (name, value) in old)
            {
                if (!OpensDeleted(value))
                {
                    kept.Set(name, value);
                }
            }
            if (kept.Count < old.Count)
            {
                Save(_catalog.Get("Dests"), _catalog, "Dests", kept);
            }
        }
        PdfObject? entry = _catalog.Get("Names");
        if (_out.Current(entry) is PdfDictionary oldNames)
        {
            PdfDictionary names = Forms.Copy(oldNames);
            if (Filter(names, "Dests", "Names", (_, value) => OpensDeleted(value)))
            {
                Save(entry, _catalog, "Names", names);
            }
        }
    }

    /// <summary>Takes the content of the deleted pages out of the structure tree, with the elements it leaves empty.</summary>
    private void PruneStructure()
    {
        PdfObject? entry = _catalog.Get("StructTreeRoot");
        if (_out.Current(entry) is not PdfDictionary old)
        {
            return;
        }
        Action count = Counter("structure tree");
        var top = new Node(old, entry as PdfReference, null);
        var nodes = new List<Node> { top };
        var stack = new Stack<Node>(nodes);
        var seen = new HashSet<int>();
        if (top.Reference is not null)
        {
            seen.Add(top.Reference.Number);
        }
        while (stack.TryPop(out Node? node))
        {
            if (node.Dictionary.Get("Pg") is PdfReference nodePage)
            {
                node.Page = nodePage.Number;
            }
            if (node.Dictionary.Get("K") is not { } k)
            {
                continue;
            }
            foreach (PdfObject item in _out.Current(k) is PdfArray array ? array : (IEnumerable<PdfObject>)new[] { k })
            {
                count();
                PdfObject obj = _out.Current(item);
                if (obj is PdfInteger)
                {
                    if (node.Page is int number && _gone.Contains(number))
                    {
                        node.Lost = true;
                        continue;
                    }
                }
                else if (obj is PdfDictionary d)
                {
                    PdfObject type = _out.Current(d.Get("Type"));
                    if (new PdfName("MCR").Equals(type) || new PdfName("OBJR").Equals(type))
                    {
                        int? page = d.Get("Pg") is PdfReference own ? own.Number : node.Page;
                        if ((page is int number && _gone.Contains(number)) || IsDropped(d.Get("Obj") as PdfReference))
                        {
                            node.Lost = true;
                            continue;
                        }
                    }
                    else
                    {
                        var reference = item as PdfReference;
                        if (reference is null || seen.Add(reference.Number))
                        {
                            if (reference is null)
                            {
                                _copied(d); // an array that elements share is written with each of them
                            }
                            var kid = new Node(d, reference, node, node.Page);
                            node.Kids.Add(kid);
                            nodes.Add(kid);
                            stack.Push(kid);
                            continue;
                        }
                    }
                }
                node.Kids.Add(item);
            }
        }
        var removed = new HashSet<int>();
        for (int i = nodes.Count - 1; i >= 0; i--) // kids before the elements they are in
        {
            Node node = nodes[i];
            node.Lost |= node.Kids.RemoveAll(kid => kid is Node { Gone: true }) > 0;
            if (node.Lost && node.Kids.Count == 0 && node != top)
            {
                node.Gone = true;
                if (node.Reference is not null)
                {
                    removed.Add(node.Reference.Number);
                    _out.Put(node.Reference, PdfNull.Instance);
                }
                continue;
            }
            bool pageGone = IsGone(node.Dictionary.Get("Pg"));
            if (!node.Lost && !node.Changed && !pageGone)
            {
                continue;
            }
            PdfDictionary d = node.Dictionary = Forms.Copy(node.Dictionary);
            if (pageGone)
            {
                d.Remove("Pg");
            }
            d.Remove("K");
            if (node.Kids.Count > 0)
            {
                PdfArray kids = Written(node.Kids);
                d.Set("K", kids.Count == 1 ? kids[0] : kids);
            }
            if (node.Reference is not null)
            {
                _out.Put(node.Reference, d);
            }
            else if (node.Parent is not null)
            {
                node.Parent.Changed = true;
            }
        }
        PdfDictionary root = Forms.Copy(top.Dictionary);
        bool IsLost(PdfObject value) => value is PdfReference reference && removed.Contains(reference.Number);
        bool changed = Filter(root, "ParentTree", "Nums", (key, value) => IsLost(value)
            || (_out.Current(key) is PdfInteger number && _keys.Contains(number.Value)));
        changed |= Filter(root, "IDTree", "Names", (_, value) => IsLost(value));
        if (changed || top.Changed || top.Lost)
        {
            Save(entry, _catalog, "StructTreeRoot", root);
        }
    }

    /// <summary>Puts the parts of the structure tree in the order of the pages they begin on.</summary>
    private void OrderStructure()
    {
        PdfObject? parentEntry = _catalog.Get("StructTreeRoot");
        PdfObject parent = _out.Current(parentEntry);
        PdfObject kids = PdfNull.Instance;
        for (int i = 0; i < OutlineReader.MaxDepth; i++) // down to where the document's parts are
        {
            PdfObject? k = (parent as PdfDictionary)?.Get("K");
            kids = _out.Current(k);
            PdfObject? only = kids is PdfArray { Count: 1 } single ? single[0] : k;
            if (kids is PdfArray { Count: not 1 } || only is not PdfReference)
            {
                break;
            }
            parentEntry = only;
            parent = _out.Current(only);
        }
        if (kids is not PdfArray { Count: >= 2 } parts || parent is not PdfDictionary old)
        {
            return;
        }
        var positions = new Dictionary<int, int>();
        for (int i = 0; i < _order.Count; i++)
        {
            if (_order[i].Reference is { } reference)
            {
                positions.TryAdd(reference.Number, i);
            }
        }
        long budget = MaxNodes;
        var places = new List<(int Place, PdfObject Kid)>();
        bool sorted = true;
        int last = -1;
        foreach (PdfObject kid in parts)
        {
            int place = FirstPage(kid, positions, ref budget) ?? last; // without a page, it goes with what is before it
            sorted &= place >= last;
            last = place;
            places.Add((place, kid));
        }
        if (sorted)
        {
            return;
        }
        PdfDictionary changed = Forms.Copy(old).Set("K", new PdfArray(places.OrderBy(p => p.Place).Select(p => p.Kid)));
        Save(parentEntry, _catalog, "StructTreeRoot", changed);
    }

    /// <summary>The place of the first page that <paramref name="item"/>, a kid in the tree, has content on, or null.</summary>
    private int? FirstPage(PdfObject item, Dictionary<int, int> positions, ref long budget)
    {
        var stack = new Stack<PdfObject>();
        stack.Push(item);
        var seen = new HashSet<int>();
        while (budget > 0 && stack.TryPop(out PdfObject? entry))
        {
            budget--;
            if ((entry is PdfReference reference && !seen.Add(reference.Number)) || _out.Current(entry) is not PdfDictionary d)
            {
                continue;
            }
            if (d.Get("Pg") is PdfReference page && positions.TryGetValue(page.Number, out int position))
            {
                return position;
            }
            PdfObject kids = _out.Current(d.Get("K"));
            if (kids is PdfArray array)
            {
                budget -= array.Count;
                for (int i = array.Count - 1; i >= 0; i--)
                {
                    stack.Push(array[i]);
                }
            }
            else if (kids is PdfDictionary)
            {
                stack.Push(d.Get("K")!);
            }
        }
        return null;
    }
}
