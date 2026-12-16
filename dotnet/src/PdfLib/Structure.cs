namespace PdfLib;

/// <summary>
/// Tagged PDF (ISO 32000-1 14.7 and 14.8): the structure tree, which gives a document's content its
/// reading order and its roles. In a tagged <see cref="Document"/>, each drawing call becomes one
/// structure element, in the order of the calls: text a paragraph (<c>P</c>), an image a
/// <c>Figure</c>, a table a <c>Table</c> of <c>TR</c> rows of <c>TH</c> and <c>TD</c> cells. Lines
/// and rectangles are artifacts, and so are table borders and the header rows repeated on later pages.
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

    internal static void CheckTag(string tag, bool artifact)
    {
        if (tag is null || !(StandardTypes.Contains(tag) || (artifact && tag == "Artifact")))
        {
            throw new ArgumentException($"'{tag}' is not a standard structure type (14.8.4)" + (artifact ? " or Artifact" : ""));
        }
    }

    /// <summary>Marked content on a page: its MCID.</summary>
    internal sealed record Content(Page Page, int Mcid);

    /// <summary>A structure element: its type, parent, and kids, which are elements or marked content.</summary>
    internal sealed class Element
    {
        internal Element(string tag, Element? parent, string? alt = null, List<(string Key, object Value)>? attributes = null)
        {
            Tag = tag;
            Parent = parent;
            Alt = alt;
            Attributes = attributes;
            parent?.Kids.Add(this);
        }

        internal string Tag { get; }

        internal Element? Parent { get; }

        internal List<object> Kids { get; } = new();

        internal string? Alt { get; }

        internal List<(string Key, object Value)>? Attributes { get; }
    }

    /// <summary>Whether drawing on <paramref name="page"/> now makes structure elements.</summary>
    internal static bool Tagging(Page page) => page.Document is { Tagged: true } && !page.Marking;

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
        var element = new Element(tag, parent ?? page.Document!.CurrentGroup, alt, attributes);
        int mcid = page.NextMcid++;
        element.Kids.Add(new Content(page, mcid));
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
        page.Content.BeginMarkedContent(element.Tag, mcid);
        return true;
    }

    internal static void End(Page page, bool opened)
    {
        if (opened)
        {
            page.Marking = false;
            page.Content.EndMarkedContent();
        }
    }

    private static void Preorder(Element element, List<Element> output)
    {
        output.Add(element);
        foreach (object kid in element.Kids)
        {
            if (kid is Element e)
            {
                Preorder(e, output);
            }
        }
    }

    /// <summary>Attributes of a table cell (14.8.5.7): the owner, the scope of a header, the columns spanned.</summary>
    internal static List<(string Key, object Value)> CellAttributes(bool header, int colspan)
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
        return a;
    }

    /// <summary>Writes the structure tree root, the elements (in pre-order) and the parent tree.</summary>
    internal static PdfReference Write(Element root, PdfWriter writer, Dictionary<Page, PdfReference> pageRefs,
        Dictionary<Page, int> parentKeys)
    {
        PdfReference treeRef = writer.Reserve();
        var elements = new List<Element>();
        Preorder(root, elements);
        var refs = new Dictionary<Element, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Element e in elements)
        {
            refs[e] = writer.Reserve();
        }
        var byMcid = new SortedDictionary<int, SortedDictionary<int, PdfReference>>(); // parent tree key -> MCID -> element
        foreach (Element element in elements)
        {
            var d = new PdfDictionary()
                .Set("Type", new PdfName("StructElem"))
                .Set("S", new PdfName(element.Tag))
                .Set("P", element.Parent is null ? treeRef : refs[element.Parent]);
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
                var c = (Content)kid;
                int key = parentKeys[c.Page];
                if (!byMcid.TryGetValue(key, out var mcids))
                {
                    byMcid[key] = mcids = new SortedDictionary<int, PdfReference>();
                }
                mcids[c.Mcid] = refs[element];
                if (ReferenceEquals(c.Page, pg))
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
            writer.Set(refs[element], d);
        }
        var nums = new PdfArray();
        foreach (var (key, mcids) in byMcid)
        {
            nums.Add(new PdfInteger(key));
            nums.Add(new PdfArray(mcids.Values));
        }
        PdfReference parentTree = writer.Add(new PdfDictionary().Set("Nums", nums));
        writer.Set(treeRef, new PdfDictionary()
            .Set("Type", new PdfName("StructTreeRoot"))
            .Set("K", refs[root])
            .Set("ParentTree", parentTree)
            .Set("ParentTreeNextKey", parentKeys.Count));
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
