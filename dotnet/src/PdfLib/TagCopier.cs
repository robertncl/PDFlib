using System.Text;

namespace PdfLib;

/// <summary>An element of a structure tree, or some content of one.</summary>
internal sealed class TagNode
{
    internal const int None = -1;

    internal TagNode(int parent, int page, PdfDictionary? dictionary)
    {
        Parent = parent;
        Page = page;
        Dictionary = dictionary;
    }

    /// <summary>The index of the element it is in, or None.</summary>
    internal int Parent { get; }

    /// <summary>The object number of the page that its content is on.</summary>
    internal int Page { get; }

    /// <summary>An element's; null for content.</summary>
    internal PdfDictionary? Dictionary { get; }

    /// <summary>An element's object number.</summary>
    internal int Number { get; init; } = None;

    internal int Depth { get; init; }

    /// <summary>The index after the last node in it.</summary>
    internal int End { get; set; }

    /// <summary>How much content is in it; 1 for content.</summary>
    internal int Count { get; set; }

    /// <summary>None if the content is an object, such as an annotation.</summary>
    internal int Mcid { get; init; } = None;

    /// <summary>The object number of that object, or of the form that has the marked content.</summary>
    internal int Target { get; init; } = None;
}

/// <summary>The structure tree of a document, read once however many documents its pages go to.</summary>
internal sealed class TagTree
{
    private const int MaxNodes = 1_000_000; // a tree with more is not copied
    private const int MaxDepth = 200;
    private const int MaxLook = 100; // objects in an attribute class that is compared with another
    private const int MaxSpaces = 100;
    private const int None = TagNode.None;

    /// <summary>Longer names, IDs and languages keep what they are, as many elements may share one.</summary>
    internal const int MaxText = 200;

    private readonly PdfReader _reader;
    private readonly Dictionary<string, string> _roles = new();

    internal TagTree(PdfReader reader)
    {
        _reader = reader;
        PdfDictionary root = DictionaryOf(reader.Catalog.Get("StructTreeRoot"));
        Root = root;
        Language = reader.Resolve(reader.Catalog.Get("Lang")) is PdfString s && s.Value.Length <= MaxText ? s : null;
        RoleMap = DictionaryOf(root.Get("RoleMap"));
        ClassMap = DictionaryOf(root.Get("ClassMap"));
        if (reader.Resolve(root.Get("Namespaces")) is PdfArray listed)
        {
            Spaces.AddRange(listed.Take(MaxSpaces).OfType<PdfReference>().Select(r => r.Number));
        }
        if (Read())
        {
            Place();
        }
        else
        {
            Nodes.Clear();
            Numbers.Clear();
        }
    }

    private PdfDictionary Root { get; }

    internal PdfReader Reader => _reader;

    /// <summary>Whether the tree has something in it, but nothing that could be read.</summary>
    internal bool IsUnreadable => Nodes.Count == 0 && Root.ContainsKey("K") && _reader.Resolve(Root.Get("K")) is not PdfArray { Count: 0 };

    /// <summary>Each element before what is in it, in reading order.</summary>
    internal List<TagNode> Nodes { get; } = new();

    /// <summary>How much content there is.</summary>
    internal int Count { get; private set; }

    /// <summary>The object numbers of the elements.</summary>
    internal HashSet<int> Numbers { get; } = new();

    /// <summary>Indexes of the content on each page, by object number.</summary>
    internal Dictionary<int, List<int>> Pages { get; } = new();

    /// <summary>Indexes of elements without content, by the content they go with.</summary>
    internal Dictionary<int, List<int>> Followers { get; } = new();

    internal PdfDictionary RoleMap { get; }

    internal PdfDictionary ClassMap { get; }

    internal PdfString? Language { get; }

    /// <summary>The object numbers of namespaces (ISO 32000-2, 14.7.4).</summary>
    internal List<int> Spaces { get; } = new();

    private PdfDictionary DictionaryOf(PdfObject? obj) => _reader.Resolve(obj) as PdfDictionary ?? new PdfDictionary();

    private static int McidOf(PdfObject obj) => obj is PdfInteger { Value: >= 0 and <= int.MaxValue } i ? (int)i.Value : None;

    /// <summary>Reads the nodes. Returns false if there are too many.</summary>
    private bool Read()
    {
        long count = 0;
        var seen = new HashSet<PdfDictionary>(ReferenceEqualityComparer.Instance);
        var stack = new Stack<(PdfObject? Item, int Parent, int Page)>();
        stack.Push((Root.Get("K"), None, None));
        while (stack.Count > 0)
        {
            var (item, parent, page) = stack.Pop();
            PdfObject obj = _reader.Resolve(item);
            if (obj is PdfArray array) // K: there are no arrays in it
            {
                count += array.Count;
                if (count > MaxNodes)
                {
                    return false;
                }
                for (int i = array.Count - 1; i >= 0; i--)
                {
                    if (_reader.Resolve(array[i]) is not PdfArray)
                    {
                        stack.Push((array[i], parent, page));
                    }
                }
                continue;
            }
            if (parent >= 0 && McidOf(obj) != None)
            {
                Nodes.Add(new TagNode(parent, page, null) { Mcid = McidOf(obj) });
            }
            if (obj is not PdfDictionary d)
            {
                continue;
            }
            int own = d.Get("Pg") is PdfReference pg ? pg.Number : page;
            PdfObject kind = _reader.Resolve(d.Get("Type"));
            if (kind.Equals(new PdfName("MCR")))
            {
                int mcid = McidOf(_reader.Resolve(d.Get("MCID")));
                if (parent >= 0 && mcid != None)
                {
                    Nodes.Add(new TagNode(parent, own, null) { Mcid = mcid, Target = d.Get("Stm") is PdfReference form ? form.Number : None });
                }
            }
            else if (kind.Equals(new PdfName("OBJR")))
            {
                if (parent >= 0 && d.Get("Obj") is PdfReference target)
                {
                    if (own == None && _reader.Resolve(target) is PdfDictionary annotation && annotation.Get("P") is PdfReference on)
                    {
                        own = on.Number;
                    }
                    Nodes.Add(new TagNode(parent, own, null) { Target = target.Number });
                }
            }
            else if (_reader.Resolve(d.Get("S")) is PdfName)
            {
                int depth = parent >= 0 ? Nodes[parent].Depth + 1 : 0;
                int number = item is PdfReference reference ? reference.Number : None;
                if (depth >= MaxDepth || Numbers.Contains(number) || !seen.Add(d))
                {
                    continue;
                }
                if (number != None)
                {
                    Numbers.Add(number);
                }
                if (d.ContainsKey("K"))
                {
                    stack.Push((d.Get("K"), Nodes.Count, own));
                }
                Nodes.Add(new TagNode(parent, own, d) { Number = number, Depth = depth });
            }
        }
        return true;
    }

    /// <summary>Finds what is on each page, and which content the elements without any go with.</summary>
    private void Place()
    {
        int n = Nodes.Count;
        var full = new bool[n + 1]; // whether a node has content; the last is the root
        full[n] = true;
        var following = new int[n]; // the first content after each node
        int after = None;
        for (int i = n - 1; i >= 0; i--)
        {
            TagNode node = Nodes[i];
            following[i] = after;
            node.End = Math.Max(node.End, i + 1);
            if (node.Dictionary is null)
            {
                full[i] = true;
                node.Count = 1;
                after = i;
            }
            if (node.Parent >= 0)
            {
                TagNode above = Nodes[node.Parent];
                above.End = Math.Max(above.End, node.End);
                above.Count += node.Count;
                full[node.Parent] |= full[i];
            }
            else
            {
                Count += node.Count;
            }
        }
        int before = None;
        for (int i = 0; i < n; i++)
        {
            TagNode node = Nodes[i];
            if (node.Dictionary is null)
            {
                before = i;
                if (node.Page != None)
                {
                    ListOf(Pages, node.Page).Add(i);
                }
            }
            else if (!full[i] && full[node.Parent < 0 ? n : node.Parent])
            {
                int near = before > node.Parent ? before : following[i];
                if (near >= 0)
                {
                    ListOf(Followers, near).Add(i);
                }
            }
        }
    }

    internal static List<int> ListOf(Dictionary<int, List<int>> lists, int key)
    {
        if (!lists.TryGetValue(key, out List<int>? list))
        {
            lists[key] = list = new List<int>();
        }
        return list;
    }

    /// <summary>An entry of the mark information dictionary (14.7.1).</summary>
    internal bool Flag(string key) =>
        _reader.Resolve(DictionaryOf(_reader.Catalog.Get("MarkInfo")).Get(key)) is PdfBoolean { Value: true };

    internal string Role(string name)
    {
        if (!_roles.TryGetValue(name, out string? found))
        {
            _roles[name] = found = StructureReader.ResolveRole(_reader, RoleMap, name);
        }
        return found;
    }

    /// <summary>The bytes of a class's attributes, or null if they refer to other objects or are long.</summary>
    internal byte[]? Look(string name)
    {
        PdfObject value = _reader.Resolve(ClassMap.Get(name));
        var stack = new Stack<PdfObject>();
        stack.Push(value);
        int count = 0;
        while (stack.Count > 0)
        {
            PdfObject item = stack.Pop();
            count++;
            if (item is PdfReference or PdfStream || count + stack.Count > MaxLook
                || (item is PdfString s && s.Value.Length > MaxText) || (item is PdfName n && n.Value.Length > MaxText))
            {
                return null;
            }
            if (item is PdfDictionary d)
            {
                foreach (var (_, inner) in d)
                {
                    stack.Push(inner);
                }
            }
            else if (item is PdfArray a)
            {
                foreach (PdfObject inner in a)
                {
                    stack.Push(inner);
                }
            }
        }
        return value.ToBytes();
    }
}

/// <summary>
/// The structure tree that goes into a new document with the pages it describes: the elements of one source.
/// Internal: used by <see cref="Assembler"/>.
/// </summary>
/// <remarks>
/// <para>An element of a structure tree (ISO 32000-1, 14.7) is copied if some of its content is on a copied page, with
/// the elements above it, and with only that content. An element without any content, such as an empty table cell,
/// goes with the content before it in the element it is in, or else after it. An element that has content on other
/// pages too is cut: it does not keep its title, texts and attached files, nor a table's summary and user properties,
/// as they can say what is on the pages that are left out.</para>
/// <para>Each call that adds pages gets its own elements, so that the reading order of the result follows its pages.
/// What the trees name is kept apart: the later of two types, classes or IDs that have one name but not one meaning
/// gets a new name. The parent tree (14.7.4.4) is made anew.</para>
/// </remarks>
internal sealed class TagCopier
{
    private const int None = TagNode.None;

    /// <summary>The elements for pages that were added together: a copy of each page at most.</summary>
    internal sealed class Part
    {
        private readonly Dictionary<int, int>? _order; // the places of the pages, if the source has them in another order

        internal Part(TagCopier source, List<(int Index, int Number, PdfReference Copy)> copies)
        {
            Source = source;
            bool inOrder = true;
            var places = new Dictionary<int, int>();
            for (int i = 0; i < copies.Count; i++)
            {
                Pages[copies[i].Number] = copies[i].Copy;
                PageNumbers.Add(copies[i].Number);
                places[copies[i].Number] = i;
                inOrder &= i == 0 || copies[i - 1].Index < copies[i].Index;
            }
            _order = inOrder ? null : places;
        }

        internal TagCopier Source { get; }

        /// <summary>The copies, by the object numbers in the source.</summary>
        internal Dictionary<int, PdfReference> Pages { get; } = new();

        internal List<int> PageNumbers { get; } = new();

        /// <summary>Indexes.</summary>
        internal List<int> Content { get; set; } = new();

        /// <summary>The indexes of the elements that are copied, and their copies.</summary>
        internal List<int> Elements { get; } = new();

        internal Dictionary<int, PdfReference> Refs { get; } = new();

        /// <summary>What each element here has; None: those at the top.</summary>
        internal Dictionary<int, List<int>> Kids { get; } = new();

        /// <summary>New ones, by the old.</summary>
        internal Dictionary<string, string> Ids { get; } = new(StringComparer.Ordinal);

        /// <summary>Attributes with new IDs, by the old; null: as before.</summary>
        internal Dictionary<PdfObject, PdfReference?> Changed { get; } = new(ReferenceEqualityComparer.Instance);

        /// <summary>The same, for elements that are cut.</summary>
        internal Dictionary<PdfObject, PdfReference?> Bare { get; } = new(ReferenceEqualityComparer.Instance);

        /// <summary>The elements here that have content on other pages too.</summary>
        internal HashSet<int> Cut { get; } = new();

        internal bool InOrder => _order is null;

        internal int Place(TagNode content) => _order is null ? 0 : _order[content.Page];
    }

    private readonly MergedTags _merged;
    private readonly PdfReader _reader;
    private readonly PageCopier _copier;
    private readonly Dictionary<string, PdfName> _types = new(); // the names in the result
    private readonly Dictionary<string, PdfName> _classes = new();
    // Changed ones, by the old; null: as before.
    private readonly Dictionary<PdfObject, PdfReference?> _classLists = new(ReferenceEqualityComparer.Instance);

    internal TagCopier(MergedTags merged, PdfReader reader, PageCopier copier)
    {
        _merged = merged;
        _reader = reader;
        _copier = copier;
        Tree = reader.TagTree;
    }

    internal TagTree Tree { get; }

    internal PageCopier Copier => _copier;

    /// <summary>Whether the object is an element of the source.</summary>
    internal bool IsElement(int number) => Tree.Numbers.Contains(number);

    /// <summary>Chooses the content on pages that are added together.</summary>
    internal void Add(List<(int Index, int Number, PdfReference Copy)> pages)
    {
        var copies = new List<List<(int Index, int Number, PdfReference Copy)>>(); // a page may be there more than once
        var times = new Dictionary<int, int>();
        foreach (var page in pages)
        {
            int time = times.GetValueOrDefault(page.Number);
            times[page.Number] = time + 1;
            if (time == copies.Count)
            {
                copies.Add(new());
            }
            copies[time].Add(page);
        }
        foreach (var copy in copies)
        {
            var part = new Part(this, copy);
            Choose(part);
            if (part.Content.Count > 0)
            {
                _merged.Parts.Add(part);
            }
        }
    }

    private void Choose(Part part)
    {
        var elsewhere = new List<TagNode>(); // not on the page itself
        foreach (int number in part.PageNumbers)
        {
            foreach (int i in Tree.Pages.TryGetValue(number, out List<int>? found) ? found : new List<int>())
            {
                TagNode node = Tree.Nodes[i];
                if (node.Target == None)
                {
                    int copy = part.Pages[number].Number;
                    if (!_merged.PageKeys.ContainsKey(copy))
                    {
                        _merged.PageKeys[copy] = _merged.TakeKey();
                    }
                }
                else if (Keys(node).ContainsKey(node.Target))
                {
                    continue; // it is copied once, so only the first part has it
                }
                else
                {
                    elsewhere.Add(node);
                }
                part.Content.Add(i);
            }
        }
        foreach (TagNode node in elsewhere)
        {
            if (!Keys(node).ContainsKey(node.Target))
            {
                Keys(node)[node.Target] = _merged.TakeKey();
            }
        }
        part.Content.Sort();
    }

    private Dictionary<int, int> Keys(TagNode node) => node.Mcid == None ? _copier.ObjectKeys : _copier.FormKeys;

    /// <summary>Finds a part's elements, when the pages are copied.</summary>
    internal void Arrange(Part part)
    {
        if (!part.InOrder) // the first pages first, so that an element is met with its first page
        {
            part.Content = part.Content.OrderBy(i => part.Place(Tree.Nodes[i])).ToList(); // keeps the order on a page
        }
        var kept = new Dictionary<int, int>(); // each node's place: that of the first page it has content on
        foreach (int i in part.Content)
        {
            TagNode node = Tree.Nodes[i];
            if (node.Target != None && !_copier.Keyed.Contains(node.Target))
            {
                continue; // the copy of the page does not have it
            }
            int place = part.Place(node);
            Keep(kept, i, place);
            foreach (int first in Tree.Followers.TryGetValue(i, out List<int>? followers) ? followers : new List<int>())
            {
                Keep(kept, first, place);
                for (int k = first; k < Tree.Nodes[first].End; k++)
                {
                    kept[k] = place;
                }
            }
        }
        var ids = new Dictionary<string, PdfReference>(StringComparer.Ordinal);
        var names = new List<string>();
        foreach (int i in kept.Keys.OrderBy(k => k))
        {
            TagNode node = Tree.Nodes[i];
            TagTree.ListOf(part.Kids, node.Parent).Add(i);
            if (node.Dictionary is null)
            {
                continue;
            }
            PdfReference reference = _copier.RegisterObject(node.Number == None ? null : node.Number);
            part.Elements.Add(i);
            part.Refs[i] = reference;
            if (_reader.Resolve(node.Dictionary.Get("ID")) is PdfString id && id.Value.Length <= TagTree.MaxText
                && ids.TryAdd(Key(id), reference))
            {
                names.Add(Key(id));
            }
        }
        if (!part.InOrder)
        {
            foreach (int parent in part.Kids.Keys.ToList())
            {
                part.Kids[parent] = part.Kids[parent].OrderBy(k => kept[k]).ToList();
            }
        }
        FindCut(part);
        _merged.TakeIds(names, ids, part);
    }

    /// <summary>
    /// Finds the elements of a part that have content on other pages too. One without any content counts as the
    /// element it is in, or as cut if it says that it is on another page.
    /// </summary>
    private void FindCut(Part part)
    {
        var here = new Dictionary<int, int> { [None] = 0 }; // how much content of each element is on the pages
        foreach (int number in part.PageNumbers)
        {
            foreach (int i in Tree.Pages.TryGetValue(number, out List<int>? found) ? found : new List<int>())
            {
                int above = Tree.Nodes[i].Parent;
                for (int at = above; here.TryAdd(at, 0); at = Tree.Nodes[at].Parent)
                {
                }
                here[above]++;
            }
        }
        foreach (int i in here.Keys.Where(k => k != None).OrderByDescending(k => k).ToList())
        {
            here[Tree.Nodes[i].Parent] += here[i];
        }
        if (here[None] < Tree.Count)
        {
            part.Cut.Add(None);
        }
        foreach (int i in part.Elements) // each after the one it is in
        {
            TagNode node = Tree.Nodes[i];
            if (node.Count > 0 ? here.GetValueOrDefault(i) < node.Count : part.Cut.Contains(node.Parent)
                || (node.Dictionary!.Get("Pg") is PdfReference page && !part.Pages.ContainsKey(page.Number)))
            {
                part.Cut.Add(i);
            }
        }
    }

    private void Keep(Dictionary<int, int> kept, int node, int place)
    {
        for (int at = node; at >= 0 && kept.TryAdd(at, place); at = Tree.Nodes[at].Parent)
        {
        }
    }

    /// <summary>Writes a part's elements, when all parts are arranged. Returns those at the top.</summary>
    internal IEnumerable<PdfReference> Write(Part part)
    {
        foreach (int i in part.Elements) // of several copies of an element, the part's own is referred to
        {
            if (Tree.Nodes[i].Number != None)
            {
                _copier.MapObject(Tree.Nodes[i].Number, part.Refs[i]);
            }
        }
        foreach (int i in part.Elements)
        {
            _merged.Writer.Set(part.Refs[i], Copy(part, i, part.Refs[i]));
        }
        _copier.Drain();
        return part.Kids.TryGetValue(None, out List<int>? top) ? top.Select(i => part.Refs[i]) : Array.Empty<PdfReference>();
    }

    private PdfDictionary Copy(Part part, int index, PdfReference reference)
    {
        TagNode node = Tree.Nodes[index];
        bool cut = part.Cut.Contains(index);
        var d = new PdfDictionary();
        foreach (var (key, value) in node.Dictionary!)
        {
            if (cut && Redactor.Words.Contains(key))
            {
                continue;
            }
            PdfObject? changed = key switch
            {
                "S" => Type(value, node.Dictionary.ContainsKey("NS")),
                "ID" => _reader.Resolve(value) is PdfString id && part.Ids.TryGetValue(Key(id), out string? own) ? Id(own) : null,
                "A" => Attributes(part, value, cut),
                "C" => ClassList(value),
                "P" or "K" or "Pg" => PdfNull.Instance,
                _ => null,
            };
            d.Set(key, changed ?? _copier.CopyDirect(value));
        }
        d.Set("P", node.Parent >= 0 ? part.Refs[node.Parent] : _merged.Root);
        if (node.Parent < 0 && !d.ContainsKey("Lang") && _merged.LanguagesDiffer && Tree.Language is not null)
        {
            d.Set("Lang", Tree.Language);
        }
        if (part.Pages.TryGetValue(node.Page, out PdfReference? page))
        {
            d.Set("Pg", page);
        }
        var items = new PdfArray();
        foreach (int kid in part.Kids.TryGetValue(index, out List<int>? kids) ? kids : new List<int>())
        {
            TagNode content = Tree.Nodes[kid];
            items.Add(content.Dictionary is not null ? part.Refs[kid] : Content(part, content, node, reference));
        }
        if (items.Count > 0)
        {
            d.Set("K", items.Count == 1 ? items[0] : items);
        }
        return d;
    }

    /// <summary>What an element has for some content of its. Notes the element for the parent tree.</summary>
    private PdfObject Content(Part part, TagNode content, TagNode element, PdfReference reference)
    {
        PdfReference page = part.Pages[content.Page];
        if (content.Mcid == None)
        {
            _merged.ParentObjects.TryAdd(_copier.ObjectKeys[content.Target], reference);
            return new PdfDictionary().Set("Type", new PdfName("OBJR")).Set("Pg", page).Set("Obj", _copier.CopyOf(content.Target));
        }
        int key = content.Target == None ? _merged.PageKeys[page.Number] : _copier.FormKeys[content.Target];
        if (!_merged.Parents.TryGetValue(key, out Dictionary<int, PdfReference>? parents))
        {
            _merged.Parents[key] = parents = new Dictionary<int, PdfReference>();
        }
        parents.TryAdd(content.Mcid, reference);
        if (content.Target == None && content.Page == element.Page)
        {
            return new PdfInteger(content.Mcid);
        }
        PdfDictionary d = new PdfDictionary().Set("Type", new PdfName("MCR")).Set("Pg", page);
        if (content.Target != None)
        {
            d.Set("Stm", _copier.CopyOf(content.Target));
        }
        return d.Set("MCID", content.Mcid);
    }

    /// <summary>
    /// An element's type (14.7.3), with a new name if another document has it for something else, or null for a copy.
    /// One in a namespace keeps its name: that says what it is.
    /// </summary>
    private PdfName? Type(PdfObject value, bool inSpace)
    {
        string name = ((PdfName)_reader.Resolve(value)).Value;
        if (name.Length > TagTree.MaxText)
        {
            return null;
        }
        if (inSpace)
        {
            _merged.AddRole(name, Tree.Role(name));
            return null;
        }
        if (!_types.TryGetValue(name, out PdfName? type))
        {
            string role = Tree.Role(name).Length <= TagTree.MaxText ? Tree.Role(name) : name;
            if (!Structure.StandardTypes.Contains(role) && role != name) // another document can have a type of that name
            {
                role = _merged.TypeName(role, role, Tree);
            }
            _types[name] = type = new PdfName(_merged.TypeName(name, role, Tree));
        }
        return type.Value == name ? null : type;
    }

    /// <summary>
    /// An element's attribute classes (14.7.5.2), a name or an array of names and revision numbers, or null if
    /// they do not have new names.
    /// </summary>
    private PdfObject? ClassList(PdfObject value)
    {
        PdfObject old = _reader.Resolve(value);
        if (old is not PdfArray array)
        {
            return old is PdfName name && ClassName(name) is var now && !ReferenceEquals(now, name) ? now : null;
        }
        if (!_classLists.TryGetValue(old, out PdfReference? reference))
        {
            _classLists[old] = reference = Changed(array, item => item is PdfName n ? ClassName(n) : item is PdfInteger ? item : null);
        }
        return reference;
    }

    /// <summary>A new array of what <paramref name="now"/> gives for each item, or null if that is the item itself for all. An item that
    /// stays is copied as it is in the array: many arrays can refer to one long name.</summary>
    private PdfReference? Changed(PdfArray array, Func<PdfObject, PdfObject?> now)
    {
        List<PdfObject?> changed = array.Select(item => _reader.Resolve(item))
            .Select(was => now(was) is var to && ReferenceEquals(to, was) ? null : to ?? PdfNull.Instance).ToList();
        if (changed.TrueForAll(to => to is null))
        {
            return null;
        }
        var list = new PdfArray();
        for (int i = 0; i < array.Count; i++)
        {
            list.Add(changed[i] ?? _copier.CopyDirect(array[i]));
        }
        return _merged.Writer.Add(list);
    }

    private PdfName ClassName(PdfName name)
    {
        if (!Tree.ClassMap.ContainsKey(name.Value) || name.Value.Length > TagTree.MaxText)
        {
            return name;
        }
        if (!_classes.TryGetValue(name.Value, out PdfName? now))
        {
            _classes[name.Value] = now = new PdfName(_merged.ClassName(name.Value, this));
        }
        return now.Equals(name) ? name : now;
    }

    /// <summary>
    /// An element's attributes, a dictionary or an array (14.7.5), or null if they are as before: see <see cref="Attribute"/>.
    /// </summary>
    private PdfObject? Attributes(Part part, PdfObject value, bool cut)
    {
        PdfObject old = _reader.Resolve(value);
        if (part.Ids.Count == 0 && !cut)
        {
            return null;
        }
        if (old is not PdfArray array)
        {
            return Attribute(part, old, cut);
        }
        Dictionary<PdfObject, PdfReference?> done = cut ? part.Bare : part.Changed;
        if (!done.TryGetValue(old, out PdfReference? reference))
        {
            List<PdfObject?> found = array.Select(item => Attribute(part, _reader.Resolve(item), cut)).ToList();
            if (found.Exists(now => now is not null))
            {
                var list = new PdfArray();
                for (int i = 0; i < array.Count; i++)
                {
                    if (found[i] is PdfNull || (i > 0 && found[i - 1] is PdfNull && _reader.Resolve(array[i]) is PdfInteger))
                    {
                        continue; // left out, with its revision number
                    }
                    list.Add(found[i] ?? _copier.CopyDirect(array[i]));
                }
                reference = _merged.Writer.Add(list);
            }
            done[old] = reference;
        }
        return reference;
    }

    /// <summary>
    /// Some attributes, if they have new Headers or are of an element that is cut and say what is in it; else null.
    /// Then a table's summary and a field's description are left out, and user properties are PdfNull.
    /// </summary>
    private PdfObject? Attribute(Part part, PdfObject old, bool cut)
    {
        if ((cut && old is PdfStream stream ? stream.Dictionary : old) is not PdfDictionary d)
        {
            return null;
        }
        if (cut && new PdfName("UserProperties").Equals(_reader.Resolve(d.Get("O"))))
        {
            return PdfNull.Instance;
        }
        PdfReference? headers = Headers(part, d);
        bool says = cut && (d.ContainsKey("Summary") || d.ContainsKey("Desc"));
        if (headers is null && !says)
        {
            return null;
        }
        Dictionary<PdfObject, PdfReference?> done = says ? part.Bare : part.Changed;
        if (!done.TryGetValue(old, out PdfReference? reference))
        {
            var copy = new PdfDictionary();
            foreach (var (key, value) in d)
            {
                bool without = (headers is not null && key == "Headers") || (says && key is ("Summary" or "Desc"));
                copy.Set(key, without ? PdfNull.Instance : _copier.CopyDirect(value));
            }
            if (headers is not null)
            {
                copy.Set("Headers", headers);
            }
            done[old] = reference = _merged.Writer.Add(copy);
        }
        return reference;
    }

    /// <summary>The IDs of a cell's headers (14.8.5.7), or null if there are no new ones.</summary>
    private PdfReference? Headers(Part part, PdfDictionary d)
    {
        if (part.Ids.Count == 0 || _reader.Resolve(d.Get("Headers")) is not PdfArray headers)
        {
            return null;
        }
        if (!part.Changed.TryGetValue(headers, out PdfReference? changed))
        {
            part.Changed[headers] = changed = Changed(headers, item => item is not PdfString id ? null
                : part.Ids.TryGetValue(Key(id), out string? own) ? Id(own) : item);
        }
        return changed;
    }

    /// <summary>An ID as text: a character for each byte.</summary>
    internal static string Key(PdfString id) => Encoding.Latin1.GetString(id.Value.Span);

    internal static PdfString Id(string key) => new(Encoding.Latin1.GetBytes(key));
}

/// <summary>The structure tree of the result, made of those of the documents that its pages are from.</summary>
internal sealed class MergedTags
{
    private const int MaxHoles = 5000; // places without content in the parent tree for each part, beyond the usual

    private readonly Dictionary<PdfReader, TagCopier> _sources = new(ReferenceEqualityComparer.Instance);
    private readonly List<TagCopier> _tagged = new(); // the sources with elements
    private int _pages; // how many are of tagged documents
    private int _firstKey; // that of the elements
    private int _nextKey;
    private HashSet<string> _knownTypes = new(); // those the document has that the elements join
    // What the types that are not standard stand for: themselves if nothing.
    private readonly Dictionary<string, string> _types = new();
    private readonly List<string> _typeOrder = new();
    private readonly Dictionary<(string Name, string Role), string> _newTypes = new();
    private readonly Dictionary<string, int> _lastTypes = new(); // the number last given to a name
    private readonly Dictionary<string, (TagTree Tree, string Name)> _classes = new(); // each one's document and its name there
    private readonly List<(string Name, TagCopier Source, string Own)> _newClasses = new(); // those of them that are copied
    private readonly Dictionary<string, int> _lastClasses = new();
    // A character for each byte; null: one that the document has that the elements join.
    private readonly Dictionary<string, PdfReference?> _ids = new(StringComparer.Ordinal);
    private readonly Dictionary<string, int> _lastIds = new(StringComparer.Ordinal);

    internal MergedTags(Forms.Objects writer) => Writer = writer;

    internal Forms.Objects Writer { get; }

    /// <summary>The first key that the parent tree does not use with the elements in it.</summary>
    internal int NextKey => _nextKey;

    /// <summary>
    /// Says that the elements join those of a document, whose parent tree has no keys from <paramref name="firstKey"/> on.
    /// </summary>
    internal void Join(TagTree tree, int firstKey)
    {
        _firstKey = _nextKey = firstKey;
        foreach (string name in tree.RoleMap.Keys)
        {
            _types[name] = tree.Role(name);
        }
        foreach (PdfDictionary element in tree.Nodes.Select(n => n.Dictionary).OfType<PdfDictionary>())
        {
            if (tree.Reader.Resolve(element.Get("S")) is PdfName kind && !Structure.StandardTypes.Contains(kind.Value))
            {
                _types.TryAdd(kind.Value, kind.Value);
            }
            if (tree.Reader.Resolve(element.Get("ID")) is PdfString id && id.Value.Length <= TagTree.MaxText)
            {
                _ids[TagCopier.Key(id)] = null;
            }
        }
        _knownTypes = _types.Keys.ToHashSet();
        foreach (string name in tree.ClassMap.Keys)
        {
            _classes[name] = (tree, name);
        }
    }

    /// <summary>In the order of the pages.</summary>
    internal List<TagCopier.Part> Parts { get; } = new();

    /// <summary>What the parent tree has for some keys: the elements of marked content by MCID.</summary>
    internal Dictionary<int, Dictionary<int, PdfReference>> Parents { get; } = new();

    /// <summary>What the parent tree has for the other keys: an element.</summary>
    internal Dictionary<int, PdfReference> ParentObjects { get; } = new();

    /// <summary>By the object number of the page.</summary>
    internal Dictionary<int, int> PageKeys { get; } = new();

    internal bool LanguagesDiffer { get; private set; }

    /// <summary>The root of the tree, from when it is written.</summary>
    internal PdfReference? Root { get; private set; }

    /// <summary>The elements for pages that are added together, before these are copied.</summary>
    internal void Add(PdfReader reader, PageCopier copier, List<(int Index, int Number, PdfReference Copy)> added)
    {
        if (!_sources.TryGetValue(reader, out TagCopier? source))
        {
            _sources[reader] = copier.Tags = source = new TagCopier(this, reader, copier);
            if (source.Tree.Nodes.Count > 0)
            {
                _tagged.Add(source);
            }
        }
        if (source.Tree.Nodes.Count > 0)
        {
            _pages += added.Count;
            source.Add(added);
        }
    }

    internal int TakeKey() => _nextKey++;

    /// <summary>The key in the parent tree for the copy of a page, if it has tags.</summary>
    internal int? PageKey(PdfReference page) => PageKeys.TryGetValue(page.Number, out int key) ? key : null;

    /// <summary>
    /// The name in the result for a type that stands for <paramref name="role"/>, which is itself if that is nothing
    /// else. The names of standard types only stand for themselves here.
    /// </summary>
    internal string TypeName(string name, string role, TagTree tree)
    {
        bool standard = Structure.StandardTypes.Contains(name);
        if (!standard && _types.TryAdd(name, role))
        {
            _typeOrder.Add(name);
        }
        if ((standard ? name : _types[name]) == role)
        {
            return name;
        }
        if (!_newTypes.TryGetValue((name, role), out string? to))
        {
            _newTypes[(name, role)] = to = MergedForm.Free(name, _lastTypes, _types.ContainsKey, tree.RoleMap.ContainsKey);
            _types[to] = role == name ? to : role;
            _typeOrder.Add(to);
        }
        return to;
    }

    /// <summary>What a type in a namespace stands for, for readers that do not know namespaces.</summary>
    internal void AddRole(string name, string role)
    {
        if (!Structure.StandardTypes.Contains(name) && Structure.StandardTypes.Contains(role) && _types.TryAdd(name, role))
        {
            _typeOrder.Add(name);
        }
    }

    /// <summary>The name in the result for a class. Documents share one that has the same attributes in both.</summary>
    internal string ClassName(string name, TagCopier source)
    {
        string to = name;
        if (_classes.TryGetValue(name, out var other))
        {
            if ((ReferenceEquals(other.Tree, source.Tree) && other.Name == name)
                || (source.Tree.Look(name) is { } look && other.Tree.Look(other.Name) is { } first && look.AsSpan().SequenceEqual(first)))
            {
                return name;
            }
            to = MergedForm.Free(name, _lastClasses, _classes.ContainsKey, source.Tree.ClassMap.ContainsKey);
        }
        _classes[to] = (source.Tree, name);
        _newClasses.Add((to, source, name));
        return to;
    }

    /// <summary>Notes the IDs of a part's elements (14.7.2), with new ones for those that another part has.</summary>
    internal void TakeIds(List<string> names, Dictionary<string, PdfReference> own, TagCopier.Part part)
    {
        foreach (string name in names)
        {
            string to = name;
            if (_ids.ContainsKey(name))
            {
                part.Ids[name] = to = MergedForm.Free(name, _lastIds, _ids.ContainsKey, own.ContainsKey);
            }
            _ids[to] = own[name];
        }
    }

    /// <summary>Writes the tree when all pages of the result are copied, and adds the catalog's entries.</summary>
    internal void Write(int count, PdfDictionary catalog)
    {
        if (Parts.Count == 0)
        {
            return;
        }
        // How the catalog describes the result holds for pages without tags too.
        bool everywhere = _pages == count;
        PdfString? language = _tagged[0].Tree.Language;
        LanguagesDiffer = !everywhere || !_tagged.TrueForAll(s => Equals(s.Tree.Language, language));
        Root = Writer.Reserve();
        foreach (TagCopier.Part part in Parts)
        {
            part.Source.Arrange(part);
        }
        var top = new PdfArray();
        foreach (TagCopier.Part part in Parts)
        {
            foreach (PdfReference element in part.Source.Write(part))
            {
                top.Add(element);
            }
        }
        PdfDictionary tree = new PdfDictionary()
            .Set("Type", new PdfName("StructTreeRoot"))
            .Set("K", top.Count == 1 ? top[0] : top)
            .Set("ParentTree", Writer.Add(new PdfDictionary().Set("Nums", ParentTree())))
            .Set("ParentTreeNextKey", _nextKey);
        if (_ids.Count > 0)
        {
            var names = new PdfArray();
            foreach (string name in _ids.Keys.OrderBy(n => n, StringComparer.Ordinal))
            {
                names.Add(TagCopier.Id(name)).Add(_ids[name]);
            }
            tree.Set("IDTree", Writer.Add(new PdfDictionary().Set("Names", names)));
        }
        PdfDictionary roles = NewRoles();
        if (roles.Count > 0)
        {
            tree.Set("RoleMap", roles);
        }
        if (_newClasses.Count > 0)
        {
            tree.Set("ClassMap", NewClasses());
        }
        PdfArray spaces = NewSpaces();
        if (spaces.Count > 0)
        {
            tree.Set("Namespaces", spaces);
        }
        Writer.Set(Root, tree);
        catalog.Set("StructTreeRoot", Root);
        var flags = new PdfDictionary();
        if (everywhere && _tagged.TrueForAll(s => s.Tree.Flag("Marked")))
        {
            flags.Set("Marked", true);
        }
        foreach (string key in new[] { "Suspects", "UserProperties" })
        {
            if (_tagged.Exists(s => s.Tree.Flag(key)))
            {
                flags.Set(key, true);
            }
        }
        if (flags.Count > 0)
        {
            catalog.Set("MarkInfo", flags);
        }
        if (!LanguagesDiffer && language is not null)
        {
            catalog.Set("Lang", language);
        }
    }

    /// <summary>
    /// Writes the elements into the tree of the document they join, when all else is copied. <paramref name="language"/>
    /// is that document's, and <paramref name="places"/> are the places of the copied pages, by object number. Returns the
    /// elements at the top, each with the place of the page it begins on, and adds to <paramref name="nums"/> what they add
    /// to the parent tree.
    /// </summary>
    internal List<(int? Page, PdfReference Element)> WriteInto(TreeEdit edit, PdfString? language, Dictionary<int, int> places,
        PdfArray nums)
    {
        LanguagesDiffer = edit.Parent.ContainsKey("Lang")
            || _sources.Values.Any(s => s.Tree.Language is { } own && !own.Equals(language));
        Root = edit.ParentReference;
        foreach (TagCopier.Part part in Parts)
        {
            part.Source.Arrange(part);
        }
        var top = new List<(int? Page, PdfReference Element)>();
        foreach (TagCopier.Part part in Parts)
        {
            List<PdfReference> refs = part.Source.Write(part).ToList();
            List<int> highest = part.Kids.GetValueOrDefault(TagNode.None) ?? new List<int>();
            List<int> starts = highest.OrderBy(i => i).ToList();
            var first = new Dictionary<int, int>(); // the place of the first page that each of them has content on
            foreach (int i in part.Content)
            {
                int before = starts.BinarySearch(i);
                before = before < 0 ? ~before - 1 : before;
                int at = starts.Count > 0 ? starts[Math.Max(0, before)] : TagNode.None;
                int place = places[part.Pages[part.Source.Tree.Nodes[i].Page].Number];
                first[at] = first.TryGetValue(at, out int earlier) ? Math.Min(earlier, place) : place;
            }
            top.AddRange(highest.Zip(refs, (i, element) => (first.TryGetValue(i, out int place) ? place : (int?)null, element)));
        }
        foreach (PdfObject item in ParentTree())
        {
            nums.Add(item);
        }
        if (_ids.Values.Any(id => id is not null))
        {
            AddIds(edit);
        }
        edit.AddEntries("RoleMap", NewRoles());
        edit.AddEntries("ClassMap", NewClasses());
        PdfArray spaces = NewSpaces();
        if (spaces.Count > 0)
        {
            IEnumerable<PdfObject> old = edit.Current(edit.Tree.Get("Namespaces")) as PdfArray ?? new PdfArray();
            edit.Tree.Set("Namespaces", new PdfArray(old.Concat(spaces)));
        }
        return top;
    }

    /// <summary>Adds to the tree of the elements' IDs, which becomes one node.</summary>
    private void AddIds(TreeEdit edit)
    {
        int count = 0;
        var names = new List<(string Name, PdfObject Value)>();
        if (edit.Tree.Get("IDTree") is { } entry)
        {
            foreach (var (key, value) in PageArranger.Pairs(edit.Current, entry, "Names", () =>
            {
                if (++count > StructureEdit.MaxNodes)
                {
                    throw new PdfSyntaxException($"the name tree has more than {StructureEdit.MaxNodes} nodes: too many to add to");
                }
            }))
            {
                if (edit.Current(key) is PdfString name)
                {
                    names.Add((TagCopier.Key(name), value));
                }
            }
        }
        names.AddRange(_ids.Where(id => id.Value is not null).Select(id => (id.Key, (PdfObject)id.Value!)));
        var all = new PdfArray();
        foreach (var (name, value) in names.OrderBy(n => n.Name, StringComparer.Ordinal)) // keeps the order of the same ones
        {
            all.Add(TagCopier.Id(name)).Add(value);
        }
        edit.Tree.Set("IDTree", Writer.Add(new PdfDictionary().Set("Names", all)));
    }

    /// <summary>
    /// The mark information dictionary (14.7.1) of the document with what is true of the elements that join it too, or null
    /// if that is not new.
    /// </summary>
    internal PdfDictionary? Marks(PdfDictionary old)
    {
        PdfDictionary marks = Forms.Copy(old);
        bool changed = false;
        foreach (string key in new[] { "Suspects", "UserProperties" }.Where(key => _sources.Values.Any(s => s.Tree.Flag(key))))
        {
            changed |= old.Get(key) is not PdfBoolean { Value: true };
            marks.Set(key, true);
        }
        return changed ? marks : null;
    }

    private PdfDictionary NewRoles()
    {
        var roles = new PdfDictionary();
        foreach (string name in _typeOrder.Where(n => _types[n] != n && !_knownTypes.Contains(n)))
        {
            roles.Set(name, new PdfName(_types[name]));
        }
        return roles;
    }

    private PdfDictionary NewClasses()
    {
        var map = new PdfDictionary();
        foreach (var (name, source, own) in _newClasses)
        {
            map.Set(name, source.Copier.CopyDirect(source.Tree.ClassMap.Get(own)!));
        }
        return map;
    }

    /// <summary>The namespaces that elements are in. The last to be asked for: it ends the copying.</summary>
    private PdfArray NewSpaces()
    {
        var spaces = new PdfArray();
        foreach (TagCopier source in _tagged)
        {
            source.Copier.Drain();
            foreach (int number in source.Tree.Spaces)
            {
                if (source.Copier.CopyOf(number) is { } space)
                {
                    spaces.Add(space);
                }
            }
        }
        return spaces;
    }

    /// <summary>The keys and values of the parent tree, when the elements are written.</summary>
    private PdfArray ParentTree()
    {
        var nums = new PdfArray();
        long spare = (long)MaxHoles * Parts.Count;
        for (int key = _firstKey; key < _nextKey; key++)
        {
            if (Parents.TryGetValue(key, out Dictionary<int, PdfReference>? content))
            {
                long length = content.Keys.Max() + 1L, plenty = (16L * content.Count) + 256;
                if (length > plenty) // a small file can use large numbers on each page
                {
                    length = Math.Min(length, plenty + spare);
                    spare -= length - plenty;
                }
                var entry = new PdfArray();
                for (int mcid = 0; mcid < length; mcid++)
                {
                    entry.Add(content.TryGetValue(mcid, out PdfReference? element) ? element : PdfNull.Instance);
                }
                nums.Add(key).Add(entry);
            }
            else if (ParentObjects.TryGetValue(key, out PdfReference? element))
            {
                nums.Add(key).Add(element);
            }
        }
        return nums;
    }
}
