namespace PdfLib;

/// <summary>Adds the elements an <see cref="Editor"/> makes to the structure tree a document has.</summary>
internal sealed class StructureEdit
{
    internal const int MaxNodes = 1_000_000; // of an existing tree
    private const int MaxKey = 2_000_000_000; // in its parent tree

    /// <summary>
    /// Where the changed objects go: <c>Put</c> replaces one, and <c>Current</c> gives one as this edit leaves it.
    /// </summary>
    internal sealed record Output(Func<PdfObject, PdfReference> Add, Func<PdfReference> Reserve,
        Action<PdfReference, PdfObject> Set, Action<PdfReference, PdfObject> Put, Func<PdfObject?, PdfObject> Current)
        : Forms.Objects(Add, Reserve, Set);

    private readonly Structure.Tags _tags;
    private readonly Dictionary<string, string> _fileRoles;

    /// <summary><paramref name="firstKey"/> is the first key that the parent tree does not use: see <see cref="NextKey"/>.</summary>
    internal StructureEdit(Structure.Tags tags, Dictionary<string, string> fileRoles, int firstKey)
    {
        _tags = tags;
        _fileRoles = fileRoles;
        Keys = new Structure.AnnotationKeys(firstKey);
    }

    /// <summary>The key in the parent tree of each page's drawing over or under it.</summary>
    internal Dictionary<Page, int> ParentKeys { get; } = new(ReferenceEqualityComparer.Instance);

    /// <summary>The forms of that drawing.</summary>
    internal Dictionary<Page, PdfReference> Streams { get; } = new(ReferenceEqualityComparer.Instance);

    internal Structure.AnnotationKeys Keys { get; }

    /// <summary>Whether nothing is to be written.</summary>
    internal bool IsEmpty => _tags.Root.Kids.Count == 0 && NewRoles().Count == 0;

    /// <summary>Takes a key in the parent tree for the marked content drawn on <paramref name="page"/>.</summary>
    internal void TakeKey(Page page) => ParentKeys[page] = Keys.Next++;

    /// <summary>The first key the parent tree of a document does not use (14.7.4.4).</summary>
    internal static int NextKey(PdfReader reader)
    {
        var root = (PdfDictionary)reader.Resolve(reader.Catalog.Get("StructTreeRoot"));
        long highest = reader.Resolve(root.Get("ParentTreeNextKey")) is PdfInteger { Value: > 0 and <= MaxKey } given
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
            if (reader.Resolve(entry) is not PdfDictionary node)
            {
                continue;
            }
            nodes++;
            if (reader.Resolve(node.Get("Kids")) is PdfArray kids)
            {
                nodes += kids.Count;
                foreach (PdfObject kid in kids)
                {
                    stack.Push(kid);
                }
            }
            if (reader.Resolve(node.Get("Nums")) is PdfArray nums)
            {
                nodes += nums.Count;
                for (int i = 0; i < nums.Count; i += 2)
                {
                    if (reader.Resolve(nums[i]) is PdfInteger key)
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

    private PdfDictionary NewRoles()
    {
        var roles = new PdfDictionary();
        foreach (var (name, role) in _tags.RoleOrder.Where(r => !_fileRoles.ContainsKey(r.Name)))
        {
            roles.Set(name, new PdfName(role));
        }
        return roles;
    }

    /// <summary>
    /// Writes the new elements. Returns those at the top, as <see cref="TreeEdit.Place"/> takes them, and adds to
    /// <paramref name="nums"/> what they add to the parent tree. <paramref name="pageRefs"/> and
    /// <paramref name="indexes"/> are the edited pages' references and indexes.
    /// </summary>
    internal List<(int? Page, PdfReference Element)> Write(TreeEdit tree, Output output, Dictionary<Page, PdfReference> pageRefs,
        Dictionary<Page, int> indexes, PdfArray nums)
    {
        Structure.Element root = _tags.Root;
        List<Structure.Element> elements = Structure.Preorder(root);
        elements.RemoveAt(0);
        var refs = new Dictionary<Structure.Element, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Structure.Element element in elements)
        {
            refs[element] = output.Reserve();
        }
        refs[root] = tree.ParentReference;
        Structure.WriteElements(elements, refs, output.Set, pageRefs, ParentKeys, Keys, false, Streams, nums, new PdfArray());
        var top = new List<(int? Page, PdfReference Element)>();
        foreach (Structure.Element element in root.Kids)
        {
            Page? on = Structure.Preorder(element).SelectMany(e => e.Kids)
                .Select(kid => kid is Structure.Content c ? c.Page : (kid as Structure.Place)?.Page).FirstOrDefault(p => p is not null);
            top.Add((on is null ? null : indexes[on], refs[element]));
        }
        tree.AddEntries("RoleMap", NewRoles());
        return top;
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
