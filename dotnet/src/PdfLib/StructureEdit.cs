namespace PdfLib;

/// <summary>Adds the elements an <see cref="Editor"/> makes to the structure tree a document has.</summary>
internal sealed class StructureEdit
{
    private const int MaxNodes = 1_000_000; // of an existing tree
    private const int MaxKey = 2_000_000_000; // in its parent tree

    /// <summary>Where the changed objects go; <c>Current</c> gives an object as this edit leaves it.</summary>
    internal sealed record Output(Func<PdfObject, PdfReference> Add, Func<PdfReference> Reserve,
        Action<PdfReference, PdfObject> Set, Action<PdfReference, PdfObject> Replace, Func<PdfObject?, PdfObject> Current);

    private readonly PdfReader _reader;
    private readonly Structure.Tags _tags;
    private readonly Dictionary<string, string> _fileRoles;
    private int _budget = MaxNodes;

    internal StructureEdit(PdfReader reader, Structure.Tags tags, Dictionary<string, string> fileRoles)
    {
        _reader = reader;
        _tags = tags;
        _fileRoles = fileRoles;
        Keys = new Structure.AnnotationKeys(NextKey());
    }

    /// <summary>The key in the parent tree of each page's drawing over or under it.</summary>
    internal Dictionary<Page, int> ParentKeys { get; } = new(ReferenceEqualityComparer.Instance);

    /// <summary>The forms of that drawing.</summary>
    internal Dictionary<Page, PdfReference> Streams { get; } = new(ReferenceEqualityComparer.Instance);

    internal Structure.AnnotationKeys Keys { get; }

    /// <summary>Takes a key in the parent tree for the marked content drawn on <paramref name="page"/>.</summary>
    internal void TakeKey(Page page) => ParentKeys[page] = Keys.Next++;

    /// <summary>The first key the parent tree does not use (14.7.4.4).</summary>
    private int NextKey()
    {
        var root = (PdfDictionary)_reader.Resolve(_reader.Catalog.Get("StructTreeRoot"));
        long highest = _reader.Resolve(root.Get("ParentTreeNextKey")) is PdfInteger { Value: > 0 and <= MaxKey } given
            ? given.Value - 1 : -1;
        var stack = new Stack<PdfObject>();
        if (root.Get("ParentTree") is { } parentTree)
        {
            stack.Push(parentTree);
        }
        var seen = new HashSet<int>();
        long nodes = 0;
        while (stack.Count > 0)
        {
            PdfObject entry = stack.Pop();
            if (entry is PdfReference reference && !seen.Add(reference.Number))
            {
                continue;
            }
            if (_reader.Resolve(entry) is not PdfDictionary node)
            {
                continue;
            }
            nodes++;
            if (_reader.Resolve(node.Get("Kids")) is PdfArray kids)
            {
                nodes += kids.Count;
                foreach (PdfObject kid in kids)
                {
                    stack.Push(kid);
                }
            }
            if (_reader.Resolve(node.Get("Nums")) is PdfArray nums)
            {
                nodes += nums.Count;
                for (int i = 0; i < nums.Count; i += 2)
                {
                    if (_reader.Resolve(nums[i]) is PdfInteger key)
                    {
                        highest = Math.Max(highest, key.Value);
                    }
                }
            }
            if (nodes > MaxNodes)
            {
                throw new PdfSyntaxException($"the parent tree has more than {MaxNodes} entries");
            }
        }
        if (highest >= MaxKey)
        {
            throw new PdfSyntaxException("the parent tree leaves no room for new keys");
        }
        return (int)highest + 1;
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
            if (_reader.Resolve(entry) is PdfDictionary d)
            {
                if (d.Get("Pg") is PdfReference pg && pages.TryGetValue(pg.Number, out int index))
                {
                    return index;
                }
                PdfObject kids = _reader.Resolve(d.Get("K"));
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

    private static List<PdfObject> Items(Output output, PdfObject? k)
    {
        PdfObject value = output.Current(k);
        return value is PdfArray array ? array.ToList()
            : k is null || value is PdfNull ? new List<PdfObject>() : new List<PdfObject> { k };
    }

    private static PdfDictionary Copy(PdfDictionary d) => Redactor.Without(d, Array.Empty<string>());

    /// <summary>
    /// Writes the new elements into the document's one <c>Document</c> element, if that is how it is
    /// made, or else at the top of the tree: each after what was there of its page.
    /// <paramref name="pageRefs"/> and <paramref name="indexes"/> are the edited pages' references and
    /// indexes, and <paramref name="numbers"/> all pages' indexes by object number.
    /// </summary>
    internal void Write(Output output, Dictionary<Page, PdfReference> pageRefs, Dictionary<Page, int> indexes,
        Dictionary<int, int> numbers)
    {
        Structure.Element root = _tags.Root;
        List<(string Name, string Role)> newRoles = _tags.RoleOrder.Where(r => !_fileRoles.ContainsKey(r.Name)).ToList();
        if (root.Kids.Count == 0 && newRoles.Count == 0)
        {
            return;
        }
        var catalogRef = (PdfReference)_reader.Trailer.Get("Root")!;
        PdfObject? entry = ((PdfDictionary)output.Current(catalogRef)).Get("StructTreeRoot");
        PdfDictionary tree = Copy((PdfDictionary)output.Current(entry));
        PdfReference treeRef;
        if (entry is PdfReference given)
        {
            treeRef = given;
        }
        else // a root that is no object of its own becomes one
        {
            treeRef = output.Reserve();
            output.Replace(catalogRef, Copy((PdfDictionary)output.Current(catalogRef)).Set("StructTreeRoot", treeRef));
        }

        List<PdfObject> kids = Items(output, tree.Get("K"));
        PdfDictionary parent = tree;
        PdfReference parentRef = treeRef;
        if (kids.Count == 1 && kids[0] is PdfReference topRef && output.Current(topRef) is PdfDictionary top
            && output.Current(top.Get("S")) is PdfName type
            && (type.Value == "Document" || (_fileRoles.TryGetValue(type.Value, out string? topRole) && topRole == "Document")))
        {
            parent = Copy(top);
            parentRef = topRef;
            kids = Items(output, parent.Get("K"));
        }

        List<Structure.Element> elements = Structure.Preorder(root);
        elements.RemoveAt(0);
        var refs = new Dictionary<Structure.Element, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Structure.Element element in elements)
        {
            refs[element] = output.Reserve();
        }
        refs[root] = parentRef;
        var nums = new PdfArray();
        Structure.WriteElements(elements, refs, output.Set, pageRefs, ParentKeys, Keys, false, Streams, nums, new PdfArray());

        // The last kid that begins on each page or before it: new elements go after it, in their order.
        var starts = new List<(int Page, int Kid)>();
        for (int i = 0; i < kids.Count && root.Kids.Count > 0; i++)
        {
            if (FirstPage(kids[i], numbers) is int first)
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
        foreach (Structure.Element element in root.Kids)
        {
            Page? on = Structure.Preorder(element).SelectMany(e => e.Kids)
                .Select(kid => kid is Structure.Content c ? c.Page : (kid as Structure.Place)?.Page).FirstOrDefault(p => p is not null);
            int at = kids.Count;
            if (on is not null && starts.Count > 0)
            {
                int before = starts.BinarySearch((indexes[on], int.MaxValue));
                before = before < 0 ? ~before : before; // how many begin on the page or before it
                at = before > 0 ? last[before - 1] + 1 : starts[0].Kid;
            }
            if (!placed.TryGetValue(at, out var list))
            {
                placed[at] = list = new List<PdfObject>();
            }
            list.Add(refs[element]);
        }
        if (placed.Count > 0)
        {
            var all = new PdfArray();
            for (int i = 0; i <= kids.Count; i++)
            {
                if (placed.TryGetValue(i, out var added))
                {
                    added.ForEach(o => all.Add(o));
                }
                if (i < kids.Count)
                {
                    all.Add(kids[i]);
                }
            }
            parent.Set("K", all);
        }
        if (newRoles.Count > 0)
        {
            PdfDictionary roles = output.Current(tree.Get("RoleMap")) is PdfDictionary map ? Copy(map) : new PdfDictionary();
            foreach (var (name, role) in newRoles)
            {
                roles.Set(name, new PdfName(role));
            }
            tree.Set("RoleMap", roles);
        }
        if (nums.Count > 0)
        {
            PdfObject? oldRef = tree.Get("ParentTree");
            var old = output.Current(oldRef) as PdfDictionary;
            PdfDictionary parents = old is not null ? Copy(old) : new PdfDictionary();
            if (output.Current(parents.Get("Kids")) is PdfArray)
            {
                List<PdfObject> trees = Items(output, parents.Get("Kids"));
                trees.Add(output.Add(new PdfDictionary().Set("Limits", new PdfArray(new[] { nums[0], nums[^2] })).Set("Nums", nums)));
                parents.Set("Kids", new PdfArray(trees));
            }
            else
            {
                parents.Set("Nums", new PdfArray(Items(output, parents.Get("Nums")).Concat(nums)));
            }
            if (oldRef is PdfReference reference && old is not null)
            {
                output.Replace(reference, parents);
            }
            else
            {
                tree.Set("ParentTree", parents);
            }
            tree.Set("ParentTreeNextKey", Keys.Next);
        }
        if (!ReferenceEquals(parent, tree))
        {
            output.Replace(parentRef, parent);
        }
        if (ReferenceEquals(treeRef, entry))
        {
            output.Replace(treeRef, tree);
        }
        else
        {
            output.Set(treeRef, tree);
        }
    }

    /// <summary>The document's role map: its own structure types, with the standard types they stand for.</summary>
    internal static Dictionary<string, string> FileRoles(PdfReader reader)
    {
        var result = new Dictionary<string, string>();
        if (reader.Resolve(reader.Catalog.Get("StructTreeRoot")) is PdfDictionary root
            && reader.Resolve(root.Get("RoleMap")) is PdfDictionary map)
        {
            foreach (var (name, _) in map)
            {
                string found = StructureReader.ResolveRole(reader, map, name);
                if (!Structure.StandardTypes.Contains(name) && Structure.StandardTypes.Contains(found))
                {
                    result[name] = found;
                }
            }
        }
        return result;
    }
}
