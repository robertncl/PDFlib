namespace PdfLib;

/// <summary>An outline item (a bookmark) read from a document (ISO 32000-1, 12.3.3).</summary>
/// <param name="Title">The title.</param>
/// <param name="Page">The page it opens, a zero-based index, or null when it opens no page of this document.</param>
/// <param name="Top">The top of the view on that page in points, when the destination gives one.</param>
/// <param name="Open">Whether its children show.</param>
/// <param name="Children">The items under it.</param>
public sealed record OutlineItem(string Title, int? Page, double? Top, bool Open, IReadOnlyList<OutlineItem> Children)
{
    /// <summary>Items are equal when their parts and children are equal.</summary>
    public bool Equals(OutlineItem? other) =>
        other is not null && Title == other.Title && Page == other.Page && Top == other.Top && Open == other.Open
        && Children.SequenceEqual(other.Children);

    /// <inheritdoc/>
    public override int GetHashCode() => HashCode.Combine(Title, Page, Top, Open, Children.Count);
}

/// <summary>
/// Reads a document's outline (12.3.3) and the destinations it opens (12.3.2).
/// </summary>
/// <remarks>
/// Untrusted files: each outline item and name tree node is read at most once, so a loop ends the
/// walk; the outline is read at most <see cref="MaxDepth"/> levels deep and at most
/// <see cref="MaxItems"/> items in all.
/// </remarks>
internal sealed class OutlineReader
{
    internal const int MaxDepth = 64;
    internal const int MaxItems = 100_000;
    private const int MaxNameTreeDepth = 32;

    /// <summary>An item being built: the parts of an <see cref="OutlineItem"/> and its children so far.</summary>
    private sealed record Node(string Title, int? Page, double? Top, bool Open)
    {
        public List<Node> Children { get; } = new();
    }

    private readonly PdfReader _reader;
    private readonly Dictionary<int, int> _pageIndex = new();
    private readonly HashSet<int> _seen = new();
    private int _count;
    private Dictionary<PdfString, PdfObject>? _names;

    internal OutlineReader(PdfReader reader)
    {
        _reader = reader;
        IReadOnlyList<PdfReference?> refs = reader.PageReferences;
        for (int i = 0; i < refs.Count; i++)
        {
            if (refs[i] is PdfReference r)
            {
                _pageIndex.TryAdd(r.Number, i);
            }
        }
    }

    internal List<OutlineItem> Read()
    {
        if (_reader.Resolve(_reader.Catalog.Get("Outlines")) is not PdfDictionary outlines)
        {
            return new List<OutlineItem>();
        }
        var top = new List<Node>();
        var stack = new Stack<(PdfObject? First, List<Node> Siblings, int Depth)>();
        stack.Push((outlines.Get("First"), top, 0));
        while (stack.Count > 0)
        {
            var (node, siblings, depth) = stack.Pop();
            var pending = new List<(PdfObject? First, List<Node> Siblings, int Depth)>();
            while (node is not null && _count < MaxItems)
            {
                if (node is PdfReference r && !_seen.Add(r.Number))
                {
                    break; // a loop
                }
                if (_reader.Resolve(node) is not PdfDictionary item)
                {
                    break;
                }
                _count++;
                Node entry = Item(item);
                siblings.Add(entry);
                if (depth + 1 < MaxDepth && item.Get("First") is not null)
                {
                    pending.Add((item.Get("First"), entry.Children, depth + 1));
                }
                node = item.Get("Next");
            }
            // Read children after their siblings; the order within each list is kept.
            for (int i = pending.Count - 1; i >= 0; i--)
            {
                stack.Push(pending[i]);
            }
        }
        return Build(top);
    }

    /// <summary>Turns the nodes into items; the recursion is at most MaxDepth deep.</summary>
    private static List<OutlineItem> Build(List<Node> nodes) =>
        nodes.Select(n => new OutlineItem(n.Title, n.Page, n.Top, n.Open, Build(n.Children))).ToList();

    private Node Item(PdfDictionary item)
    {
        PdfObject title = _reader.Resolve(item.Get("Title"));
        PdfObject count = _reader.Resolve(item.Get("Count"));
        var (page, top) = Destination(item);
        return new Node(title is PdfString s ? s.ToText() : "", page, top, count is PdfInteger c && c.Value > 0);
    }

    private static double? Number(PdfObject? obj) => obj switch
    {
        PdfInteger i => i.Value,
        PdfReal r => r.Value,
        _ => null,
    };

    internal (int? Page, double? Top) Destination(PdfDictionary item)
    {
        PdfObject? dest = _reader.Resolve(item.Get("Dest"));
        if (dest is not (PdfArray or PdfName or PdfString)
            && _reader.Resolve(item.Get("A")) is PdfDictionary action
            && new PdfName("GoTo").Equals(_reader.Resolve(action.Get("S"))))
        {
            dest = _reader.Resolve(action.Get("D"));
        }
        if (dest is PdfName or PdfString)
        {
            dest = Named(dest);
        }
        if (dest is PdfDictionary d) // a named destination may be a dictionary with D (12.3.2.3)
        {
            dest = _reader.Resolve(d.Get("D"));
        }
        if (dest is not PdfArray array || array.Count < 2)
        {
            return (null, null);
        }
        int? page = array[0] is PdfReference r && _pageIndex.TryGetValue(r.Number, out int index) ? index : null;
        PdfObject kind = _reader.Resolve(array[1]);
        double? top = null;
        if (new PdfName("XYZ").Equals(kind) && array.Count > 3)
        {
            top = Number(_reader.Resolve(array[3]));
        }
        else if ((new PdfName("FitH").Equals(kind) || new PdfName("FitBH").Equals(kind)) && array.Count > 2)
        {
            top = Number(_reader.Resolve(array[2]));
        }
        return (page, top);
    }

    /// <summary>The array that <paramref name="name"/> stands for (12.3.2.3), or <paramref name="dest"/> if it stands for none.</summary>
    internal PdfObject Explicit(PdfObject dest, PdfObject name)
    {
        PdfObject? found = Named(name);
        if (found is PdfDictionary d)
        {
            found = _reader.Resolve(d.Get("D"));
        }
        if (found is not PdfArray array || array.Count < 2 || array[0] is not PdfReference)
        {
            return dest;
        }
        var output = PdfArray.Of(array[0]);
        for (int i = 1; i < Math.Min(6, array.Count); i++) // at most FitR and its four numbers
        {
            PdfObject item = _reader.Resolve(array[i]);
            output.Add(item is PdfName { Value.Length: <= 100 } or PdfInteger or PdfReal ? item : PdfNull.Instance);
        }
        return output;
    }

    private PdfObject? Named(PdfObject name)
    {
        PdfDictionary catalog = _reader.Catalog;
        if (name is PdfName n)
        {
            // PDF 1.1: the catalog's Dests dictionary.
            return _reader.Resolve(catalog.Get("Dests")) is PdfDictionary dests ? _reader.Resolve(dests.Get(n.Value)) : null;
        }
        if (_names is null)
        {
            _names = new Dictionary<PdfString, PdfObject>();
            if (_reader.Resolve(catalog.Get("Names")) is PdfDictionary names)
            {
                ReadNameTree(names.Get("Dests"));
            }
        }
        return _names.TryGetValue((PdfString)name, out PdfObject? value) ? _reader.Resolve(value) : null;
    }

    /// <summary>Collects a name tree's entries (7.9.6) once, so each lookup is quick.</summary>
    private void ReadNameTree(PdfObject? root)
    {
        var stack = new Stack<(PdfObject? Node, int Depth)>();
        stack.Push((root, 0));
        var visited = new HashSet<int>();
        var lists = new HashSet<PdfArray>(ReferenceEqualityComparer.Instance); // those read: nodes can share one
        while (stack.Count > 0)
        {
            var (next, depth) = stack.Pop();
            if (next is PdfReference r && !visited.Add(r.Number))
            {
                continue;
            }
            if (_reader.Resolve(next) is not PdfDictionary node)
            {
                continue;
            }
            if (_reader.Resolve(node.Get("Names")) is PdfArray pairs && lists.Add(pairs))
            {
                for (int i = 0; i + 1 < pairs.Count; i += 2)
                {
                    if (_reader.Resolve(pairs[i]) is PdfString key)
                    {
                        _names!.TryAdd(key, pairs[i + 1]);
                    }
                }
            }
            if (_reader.Resolve(node.Get("Kids")) is PdfArray kids && depth < MaxNameTreeDepth && lists.Add(kids))
            {
                for (int i = kids.Count - 1; i >= 0; i--)
                {
                    stack.Push((kids[i], depth + 1));
                }
            }
        }
    }
}
