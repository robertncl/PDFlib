namespace PdfLib;

/// <summary>
/// The structure tree a document has, while elements are added to it: in the document's one <c>Document</c> element, if
/// that is how it is made, or else at the top of the tree.
/// </summary>
internal sealed class TreeEdit
{
    private readonly StructureEdit.Output _output;
    private readonly PdfReference _treeReference;
    private readonly List<PdfObject> _kids; // what the element or tree has that others are added to
    private int _budget = StructureEdit.MaxNodes;

    /// <summary>
    /// <paramref name="roles"/> are the document's own structure types, with the standard types they stand for.
    /// </summary>
    internal TreeEdit(PdfReader reader, Dictionary<string, string> roles, StructureEdit.Output output)
    {
        _output = output;
        var catalogRef = (PdfReference)reader.Trailer.Get("Root")!;
        PdfObject? entry = ((PdfDictionary)output.Current(catalogRef)).Get("StructTreeRoot");
        Tree = Forms.Copy((PdfDictionary)output.Current(entry));
        if (entry is PdfReference given)
        {
            _treeReference = given;
        }
        else // a root that is no object of its own becomes one
        {
            _treeReference = output.Reserve();
            output.Put(catalogRef, Forms.Copy((PdfDictionary)output.Current(catalogRef)).Set("StructTreeRoot", _treeReference));
        }
        Parent = Tree;
        ParentReference = _treeReference;
        _kids = Items(Tree.Get("K"));
        if (_kids.Count == 1 && _kids[0] is PdfReference topRef && output.Current(topRef) is PdfDictionary top
            && output.Current(top.Get("S")) is PdfName type
            && (type.Value == "Document" || roles.GetValueOrDefault(type.Value) == "Document"))
        {
            Parent = Forms.Copy(top);
            ParentReference = topRef;
            _kids = Items(Parent.Get("K"));
        }
    }

    internal PdfDictionary Tree { get; }

    /// <summary>What the elements are added to.</summary>
    internal PdfDictionary Parent { get; }

    internal PdfReference ParentReference { get; }

    /// <summary>An object as the edit leaves it.</summary>
    internal PdfObject Current(PdfObject? obj) => _output.Current(obj);

    private List<PdfObject> Items(PdfObject? k)
    {
        PdfObject value = Current(k);
        return value is PdfArray array ? array.ToList()
            : k is null || value is PdfNull ? new List<PdfObject>() : new List<PdfObject> { k };
    }

    /// <summary>The index of the first page that <paramref name="item"/>, a kid in the tree, has content on, or null.</summary>
    private int? FirstPage(PdfObject item, Dictionary<int, int> pages)
    {
        var stack = new Stack<PdfObject>();
        stack.Push(item);
        var seen = new HashSet<int>();
        while (stack.Count > 0 && _budget > 0)
        {
            _budget--;
            PdfObject entry = stack.Pop();
            if (entry is PdfReference reference && !seen.Add(reference.Number))
            {
                continue;
            }
            if (Current(entry) is PdfDictionary d)
            {
                if (d.Get("Pg") is PdfReference pg && pages.TryGetValue(pg.Number, out int index))
                {
                    return index;
                }
                PdfObject kids = Current(d.Get("K"));
                if (kids is PdfArray array)
                {
                    _budget -= array.Count;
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
        }
        return null;
    }

    /// <summary>
    /// Adds elements, each after what was there of its page: the index of the page that it begins on, if it is on one, and
    /// the element. <paramref name="numbers"/> are the indexes of all pages by object number.
    /// </summary>
    internal void Place(List<(int? Page, PdfReference Element)> elements, Dictionary<int, int> numbers)
    {
        if (elements.Count == 0)
        {
            return;
        }
        // The last kid that begins on each page or before it: new elements go after it, in their order.
        var starts = new List<(int Page, int Kid)>();
        for (int i = 0; i < _kids.Count; i++)
        {
            if (FirstPage(_kids[i], numbers) is int first)
            {
                starts.Add((first, i));
            }
        }
        starts.Sort();
        var last = new List<int>();
        foreach (var (_, kid) in starts)
        {
            last.Add(last.Count > 0 ? Math.Max(kid, last[^1]) : kid);
        }
        var placed = new Dictionary<int, List<PdfObject>>();
        foreach (var (page, element) in elements)
        {
            int at = _kids.Count;
            if (page is int on && starts.Count > 0)
            {
                int before = starts.BinarySearch((on, int.MaxValue));
                before = before < 0 ? ~before : before; // how many begin on the page or before it
                at = before > 0 ? last[before - 1] + 1 : starts[0].Kid;
            }
            if (!placed.TryGetValue(at, out var list))
            {
                placed[at] = list = new List<PdfObject>();
            }
            list.Add(element);
        }
        var all = new PdfArray();
        for (int i = 0; i <= _kids.Count; i++)
        {
            if (placed.TryGetValue(i, out var added))
            {
                added.ForEach(o => all.Add(o));
            }
            if (i < _kids.Count)
            {
                all.Add(_kids[i]);
            }
        }
        Parent.Set("K", all);
    }

    /// <summary>Adds to a dictionary of the tree, such as the role map.</summary>
    internal void AddEntries(string key, PdfDictionary entries)
    {
        if (entries.Count > 0)
        {
            PdfDictionary all = Current(Tree.Get(key)) is PdfDictionary old ? Forms.Copy(old) : new PdfDictionary();
            foreach (var (name, value) in entries)
            {
                all.Set(name, value);
            }
            Tree.Set(key, all);
        }
    }

    /// <summary>
    /// Adds to the parent tree: keys that are above those it has, each with its value. <paramref name="nextKey"/> is the
    /// first that is free then.
    /// </summary>
    internal void AddParents(PdfArray nums, int nextKey)
    {
        if (nums.Count == 0)
        {
            return;
        }
        PdfObject? oldRef = Tree.Get("ParentTree");
        var old = Current(oldRef) as PdfDictionary;
        PdfDictionary parents = old is not null ? Forms.Copy(old) : new PdfDictionary();
        if (Current(parents.Get("Kids")) is PdfArray)
        {
            List<PdfObject> trees = Items(parents.Get("Kids"));
            trees.Add(_output.Add(new PdfDictionary().Set("Limits", new PdfArray(new[] { nums[0], nums[^2] })).Set("Nums", nums)));
            parents.Set("Kids", new PdfArray(trees));
        }
        else
        {
            parents.Set("Nums", new PdfArray(Items(parents.Get("Nums")).Concat(nums)));
        }
        if (oldRef is PdfReference reference && old is not null)
        {
            _output.Put(reference, parents);
        }
        else
        {
            Tree.Set("ParentTree", parents);
        }
        Tree.Set("ParentTreeNextKey", nextKey);
    }

    internal void Write()
    {
        if (!ReferenceEquals(Parent, Tree))
        {
            _output.Put(ParentReference, Parent);
        }
        _output.Put(_treeReference, Tree);
    }
}
