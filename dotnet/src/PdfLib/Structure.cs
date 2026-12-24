namespace PdfLib;

/// <summary>
/// Tagged PDF (ISO 32000-1 14.7 and 14.8): the structure tree, which gives a document's content its
/// reading order and its roles. In a tagged <see cref="Document"/>, each drawing call becomes one
/// structure element, in the order of the calls: text a paragraph (<c>P</c>), an image a
/// <c>Figure</c>, a table a <c>Table</c> of <c>TR</c> rows of <c>TH</c> and <c>TD</c> cells. Lines
/// and rectangles are artifacts, and so are table borders and the header rows repeated on later pages.
/// Links, other annotations and form fields are each held by a <c>Link</c>, <c>Annot</c> or <c>Form</c> element.
/// </summary>
internal static class Structure
{
    /// <summary>The standard structure types (14.8.4), which need no role map.</summary>
    internal static readonly HashSet<string> StandardTypes = new()
    {
        "Document", "Part", "Art", "Sect", "Div", "BlockQuote", "Caption", "TOC", "TOCI", "Index", "NonStruct",
        "Private", "P", "H", "H1", "H2", "H3", "H4", "H5", "H6", "L", "LI", "Lbl", "LBody", "Table", "TR", "TH",
        "TD", "THead", "TBody", "TFoot", "Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link", "Annot",
        "Ruby", "RB", "RT", "RP", "Warichu", "WT", "WP", "Figure", "Formula", "Form",
    };

    internal static void CheckTag(string tag, IReadOnlyDictionary<string, string> roles, bool artifact)
    {
        if (tag is null || !(StandardTypes.Contains(tag) || roles.ContainsKey(tag) || (artifact && tag == "Artifact")))
        {
            throw new ArgumentException($"'{tag}' is not a standard structure type (14.8.4)" + (artifact ? " or Artifact" : "")
                + "; give a type of your own a role with AddRole");
        }
    }

    /// <summary>Marked content on a page: its MCID.</summary>
    internal sealed record Content(Page Page, int Mcid);

    /// <summary>
    /// An annotation's place in the structure tree: a kid of an element that refers to the
    /// annotation (an object reference, 14.7.4.3).
    /// </summary>
    internal sealed class Place
    {
        internal Place(Page page) => Page = page;

        internal Page Page { get; }
    }

    /// <summary>
    /// The place in the structure tree of an annotation being added to <paramref name="page"/>, or
    /// null if its document is not tagged: in <paramref name="element"/>, or if that is null in the
    /// <paramref name="tag"/> element open now, or in a new one. A <c>Form</c> or <c>Annot</c> holds
    /// one annotation; a <c>Link</c> may hold several, for text on several lines.
    /// </summary>
    internal static Place? PlaceOf(Page page, string tag, Element? element = null)
    {
        Tags tags = page.Owner.Tags;
        if (!tags.On)
        {
            return null;
        }
        if (element is null)
        {
            element = page.Marked ?? tags.Current;
            if (element.Role != tag || (tag != "Link" && element.Kids.Exists(kid => kid is Place)))
            {
                element = new Element(tag, element);
            }
        }
        var made = new Place(page);
        element.Kids.Add(made);
        return made;
    }

    /// <summary>
    /// The annotations in the structure tree as they are written: their keys in the parent tree
    /// (StructParent), after those of the pages, and references.
    /// </summary>
    internal sealed class AnnotationKeys
    {
        internal AnnotationKeys(int first) => Next = first;

        internal int Next { get; set; }

        internal Dictionary<Place, (int Key, PdfReference Reference)> Written { get; } = new(ReferenceEqualityComparer.Instance);

        /// <summary>Adds <paramref name="annotation"/>, with its key if it has a place.</summary>
        internal PdfReference Write(Place? place, PdfDictionary annotation, Func<PdfObject, PdfReference> add)
        {
            if (place is null)
            {
                return add(annotation);
            }
            int key = Next++;
            annotation.Set("StructParent", key);
            PdfReference reference = add(annotation);
            Written[place] = (key, reference);
            return reference;
        }
    }

    /// <summary>A structure element: its type, parent, and kids, which are elements, marked content or annotations' places.</summary>
    internal sealed class Element
    {
        internal Element(string tag, Element? parent, string? alt = null, List<(string Key, object Value)>? attributes = null,
            string? role = null)
        {
            Tag = tag;
            Role = role ?? tag;
            Parent = parent;
            Alt = alt;
            Attributes = attributes;
            parent?.Kids.Add(this);
        }

        internal string Tag { get; }

        /// <summary>The standard type it stands for.</summary>
        internal string Role { get; }

        internal Element? Parent { get; }

        internal List<object> Kids { get; } = new();

        internal string? Alt { get; }

        internal List<(string Key, object Value)>? Attributes { get; }
    }

    /// <summary>What a document and an editor share: whether they are tagged, and the elements made so far.</summary>
    internal sealed class Tags
    {
        internal bool On { get; set; }

        internal Element Root { get; } = new("Document", null); // the element everything is in

        internal Stack<Element> Groups { get; } = new(); // open now

        internal Dictionary<string, string> Roles { get; } = new(); // structure types of its own -> standard types

        internal List<(string Name, string Role)> RoleOrder { get; } = new(); // those added here

        internal Element Current => Groups.TryPeek(out Element? top) ? top : Root;

        internal string RoleOf(string tag) => Roles.TryGetValue(tag, out string? role) ? role : tag;

        internal void AddRole(string name, string role)
        {
            if (string.IsNullOrEmpty(name) || StandardTypes.Contains(name) || name == "Artifact")
            {
                throw new ArgumentException("a structure type of your own needs a name that is not a standard one");
            }
            if (role is null || !StandardTypes.Contains(role))
            {
                throw new ArgumentException($"'{role}' is not a standard structure type (14.8.4)");
            }
            if (Roles.TryGetValue(name, out string? had))
            {
                if (had != role)
                {
                    throw new ArgumentException($"'{name}' has the role '{had}' already");
                }
                return;
            }
            Roles[name] = role;
            RoleOrder.Add((name, role));
        }

        internal StructureGroup Group(string tag, string? alt)
        {
            if (!On)
            {
                throw new InvalidOperationException("the document is not tagged; set Tagged first");
            }
            CheckTag(tag, Roles, false);
            var element = new Element(tag, Current, alt, role: RoleOf(tag));
            Groups.Push(element);
            return new StructureGroup(Groups, element);
        }

        /// <summary>Throws InvalidOperationException if a group, or marked content on a page, is still open.</summary>
        internal void CheckOpen(IEnumerable<Page> pages)
        {
            if (Groups.Count > 0)
            {
                throw new InvalidOperationException("a structure group is still open; close it first");
            }
            if (pages.Any(page => page.Marking))
            {
                throw new InvalidOperationException("marked content is still open on a page; close it first");
            }
        }
    }

    /// <summary>Whether drawing on <paramref name="page"/> now makes structure elements.</summary>
    internal static bool Tagging(Page page) => page.Owner.Tags.On && !page.Marking;

    /// <summary>
    /// Opens marked content for a new element of <paramref name="tag"/> (or an artifact) on
    /// <paramref name="page"/>, if its document is tagged and nothing is being marked already.
    /// Returns whether something was opened; the caller ends it with <see cref="End"/>.
    /// </summary>
    internal static bool Begin(Page page, string tag, string? alt = null, List<(string Key, object Value)>? attributes = null,
        Element? parent = null)
    {
        if (!Tagging(page))
        {
            return false;
        }
        page.Marking = true;
        if (tag == "Artifact")
        {
            page.Content.BeginMarkedContent("Artifact");
            return true;
        }
        var element = new Element(tag, parent ?? page.Owner.Tags.Current, alt, attributes, page.Owner.Tags.RoleOf(tag));
        int mcid = page.NextMcid++;
        element.Kids.Add(new Content(page, mcid));
        page.Marked = element;
        page.Content.BeginMarkedContent(tag, mcid);
        return true;
    }

    /// <summary>
    /// Opens marked content on <paramref name="page"/> that is one more part of
    /// <paramref name="element"/>, made earlier (a paragraph that goes on over lines and pages), if
    /// drawing on the page is tagged.
    /// </summary>
    internal static bool BeginPart(Page page, Element element)
    {
        if (!Tagging(page))
        {
            return false;
        }
        page.Marking = true;
        int mcid = page.NextMcid++;
        element.Kids.Add(new Content(page, mcid));
        page.Marked = element;
        page.Content.BeginMarkedContent(element.Tag, mcid);
        return true;
    }

    internal static void End(Page page, bool opened)
    {
        if (opened)
        {
            page.Marking = false;
            page.Marked = null;
            page.Content.EndMarkedContent();
        }
    }

    /// <summary><paramref name="root"/> and all in it, each before its kids; without recursion, as groups may nest deeply.</summary>
    internal static List<Element> Preorder(Element root)
    {
        var output = new List<Element>();
        var stack = new Stack<Element>();
        stack.Push(root);
        while (stack.Count > 0)
        {
            Element element = stack.Pop();
            output.Add(element);
            for (int i = element.Kids.Count - 1; i >= 0; i--)
            {
                if (element.Kids[i] is Element e)
                {
                    stack.Push(e);
                }
            }
        }
        return output;
    }

    /// <summary>Attributes of a table cell (14.8.5.7): the owner, the scope of a header, the columns spanned.</summary>
    internal static List<(string Key, object Value)> CellAttributes(bool header, int colspan, int rowspan)
    {
        var a = new List<(string, object)> { ("O", "Table") };
        if (header)
        {
            a.Add(("Scope", "Column"));
        }
        if (colspan > 1)
        {
            a.Add(("ColSpan", colspan));
        }
        if (rowspan > 1)
        {
            a.Add(("RowSpan", rowspan));
        }
        return a;
    }

    /// <summary>
    /// Writes <paramref name="elements"/>, whose references (and those of the elements they are in)
    /// are in <paramref name="refs"/>. Their entries in the parent tree go to <paramref name="nums"/>,
    /// and those of notes in the ID tree to <paramref name="notes"/>, if <paramref name="noteIds"/>.
    /// <paramref name="streams"/> are the forms that content drawn on a page being edited is in, and
    /// <paramref name="treeRef"/> the tree root, for an element in no other.
    /// </summary>
    internal static void WriteElements(IEnumerable<Element> elements, Dictionary<Element, PdfReference> refs,
        Action<PdfReference, PdfObject> set, Dictionary<Page, PdfReference> pageRefs, Dictionary<Page, int> parentKeys,
        AnnotationKeys annotations, bool noteIds, Dictionary<Page, PdfReference>? streams, PdfArray nums, PdfArray notes,
        PdfReference? treeRef = null)
    {
        var byMcid = new SortedDictionary<int, SortedDictionary<int, PdfReference>>(); // parent tree key -> MCID -> element
        var byKey = new SortedDictionary<int, PdfReference>(); // an annotation's parent tree key -> element
        foreach (Element element in elements)
        {
            var d = new PdfDictionary()
                .Set("Type", new PdfName("StructElem"))
                .Set("S", new PdfName(element.Tag))
                .Set("P", element.Parent is null ? treeRef! : refs[element.Parent]);
            if (noteIds && element.Role == "Note") // in the order of the names, as the tree must be
            {
                var id = new PdfString(System.Text.Encoding.ASCII.GetBytes($"note-{notes.Count / 2 + 1:D8}"));
                d.Set("ID", id);
                notes.Add(id);
                notes.Add(refs[element]);
            }
            Page? pg = element.Kids.OfType<Content>().FirstOrDefault()?.Page;
            if (pg is not null)
            {
                d.Set("Pg", pageRefs[pg]);
            }
            var kids = new PdfArray();
            foreach (object kid in element.Kids)
            {
                if (kid is Element e)
                {
                    kids.Add(refs[e]);
                    continue;
                }
                if (kid is Place place)
                {
                    var (annotationKey, annotation) = annotations.Written[place];
                    byKey[annotationKey] = refs[element];
                    kids.Add(new PdfDictionary().Set("Type", new PdfName("OBJR")).Set("Pg", pageRefs[place.Page])
                        .Set("Obj", annotation));
                    continue;
                }
                var c = (Content)kid;
                int key = parentKeys[c.Page];
                if (!byMcid.TryGetValue(key, out var mcids))
                {
                    byMcid[key] = mcids = new SortedDictionary<int, PdfReference>();
                }
                mcids[c.Mcid] = refs[element];
                if (streams is not null && streams.TryGetValue(c.Page, out PdfReference? stream))
                {
                    kids.Add(new PdfDictionary().Set("Type", new PdfName("MCR")).Set("Pg", pageRefs[c.Page])
                        .Set("Stm", stream).Set("MCID", c.Mcid));
                }
                else if (ReferenceEquals(c.Page, pg))
                {
                    kids.Add(new PdfInteger(c.Mcid));
                }
                else
                {
                    kids.Add(new PdfDictionary().Set("Type", new PdfName("MCR")).Set("Pg", pageRefs[c.Page]).Set("MCID", c.Mcid));
                }
            }
            if (kids.Count == 1)
            {
                d.Set("K", kids[0]);
            }
            else if (kids.Count > 1)
            {
                d.Set("K", kids);
            }
            if (element.Alt is not null)
            {
                d.Set("Alt", PdfString.Text(element.Alt));
            }
            if (element.Attributes is { Count: > 0 })
            {
                var a = new PdfDictionary();
                foreach (var (k, v) in element.Attributes)
                {
                    a.Set(k, v is string s ? new PdfName(s) : new PdfInteger((int)v));
                }
                d.Set("A", a);
            }
            set(refs[element], d);
        }
        foreach (var (key, mcids) in byMcid)
        {
            nums.Add(new PdfInteger(key));
            nums.Add(new PdfArray(mcids.Values));
        }
        foreach (var (key, owner) in byKey) // after the pages' keys
        {
            nums.Add(new PdfInteger(key));
            nums.Add(owner);
        }
    }

    /// <summary>
    /// Writes the structure tree root, the elements (in pre-order) and the parent tree;
    /// <paramref name="noteIds"/> gives each Note an ID, as PDF/UA asks;
    /// <paramref name="roles"/> is the role map (14.7.3).
    /// </summary>
    internal static PdfReference Write(Element root, PdfWriter writer, Dictionary<Page, PdfReference> pageRefs,
        Dictionary<Page, int> parentKeys, AnnotationKeys annotations, bool noteIds = false,
        List<(string Name, string Role)>? roles = null)
    {
        PdfReference treeRef = writer.Reserve();
        List<Element> elements = Preorder(root);
        var refs = new Dictionary<Element, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Element e in elements)
        {
            refs[e] = writer.Reserve();
        }
        var nums = new PdfArray();
        var notes = new PdfArray(); // the names in the IDTree: each Note's ID and element
        WriteElements(elements, refs, (reference, obj) => writer.Set(reference, obj), pageRefs, parentKeys, annotations,
            noteIds, null, nums, notes, treeRef);
        PdfReference parentTree = writer.Add(new PdfDictionary().Set("Nums", nums));
        PdfDictionary tree = new PdfDictionary()
            .Set("Type", new PdfName("StructTreeRoot"))
            .Set("K", refs[root])
            .Set("ParentTree", parentTree)
            .Set("ParentTreeNextKey", annotations.Next);
        if (notes.Count > 0)
        {
            tree.Set("IDTree", new PdfDictionary().Set("Names", notes));
        }
        if (roles is { Count: > 0 })
        {
            var map = new PdfDictionary();
            foreach (var (name, role) in roles)
            {
                map.Set(name, new PdfName(role));
            }
            tree.Set("RoleMap", map);
        }
        writer.Set(treeRef, tree);
        return treeRef;
    }
}

/// <summary>
/// Content being marked by <see cref="Page.Mark"/>: what is drawn on the page until it is disposed
/// belongs to one structure element (or is an artifact). Use it in a <c>using</c> statement.
/// </summary>
public sealed class MarkedContent : IDisposable
{
    private readonly Page _page;
    private bool _open = true;

    internal MarkedContent(Page page) => _page = page;

    /// <summary>Ends the marked content; ending it again does nothing.</summary>
    public void Dispose()
    {
        if (_open)
        {
            _open = false;
            Structure.End(_page, true);
        }
    }
}

/// <summary>
/// An open structure element made by <see cref="Document.Group"/>: elements made until it is
/// disposed go inside it. Use it in a <c>using</c> statement.
/// </summary>
public sealed class StructureGroup : IDisposable
{
    private readonly Stack<Structure.Element> _stack;
    private readonly Structure.Element _element;
    private bool _open = true;

    internal StructureGroup(Stack<Structure.Element> stack, Structure.Element element)
    {
        _stack = stack;
        _element = element;
    }

    /// <summary>Closes the group; closing it again does nothing.</summary>
    /// <exception cref="InvalidOperationException">A group opened inside this one is still open.</exception>
    public void Dispose()
    {
        if (!_open)
        {
            return;
        }
        if (!_stack.TryPeek(out var top) || !ReferenceEquals(top, _element))
        {
            throw new InvalidOperationException("close the groups opened inside this one first");
        }
        _stack.Pop();
        _open = false;
    }
}
