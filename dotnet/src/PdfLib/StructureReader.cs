using System.Text;

namespace PdfLib;

/// <summary>
/// Reads a tagged document's structure tree (ISO 32000-1, 14.7), and the text of its elements.
/// </summary>
/// <remarks>
/// Untrusted files: at most <see cref="MaxNodes"/> nodes are read, <see cref="MaxDepth"/> levels
/// deep, and each element once, so loops end and a small file cannot make a huge tree.
/// </remarks>
internal sealed class StructureReader
{
    internal const int MaxNodes = 1_000_000;
    internal const int MaxDepth = 200;
    private const int PagesKept = 64; // pages whose text is remembered for the next element

    /// <summary>Types whose text runs on in the line around it (14.8.4.4); an item's label and body are read together too.</summary>
    private static readonly HashSet<string> Inline = new()
    {
        "Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link", "Annot", "Ruby", "RB", "RT", "RP", "Warichu",
        "WT", "WP", "Lbl", "LBody",
    };

    private readonly PdfReader _reader;
    private int _nodes;
    private readonly HashSet<int> _seen = new();
    private readonly Dictionary<int, int> _pages = new();
    private readonly Dictionary<string, string> _roles = new();
    private PdfDictionary _roleMap = new();

    private StructureReader(PdfReader reader)
    {
        _reader = reader;
        int index = 0;
        foreach (PdfReference? reference in reader.PageReferences)
        {
            if (reference is not null)
            {
                _pages.TryAdd(reference.Number, index);
            }
            index++;
        }
    }

    internal static List<StructureElement> Read(PdfReader reader)
    {
        if (reader.Resolve(reader.Catalog.Get("StructTreeRoot")) is not PdfDictionary root)
        {
            return new List<StructureElement>();
        }
        var tree = new StructureReader(reader);
        if (reader.Resolve(root.Get("RoleMap")) is PdfDictionary map)
        {
            tree._roleMap = map;
        }
        return tree.Kids(root.Get("K"), null, tree.Text(reader.Catalog.Get("Lang")), 0).OfType<StructureElement>().ToList();
    }

    private string? Text(PdfObject? obj) => _reader.Resolve(obj) is PdfString value ? value.ToText() : null;

    /// <summary>The standard type <paramref name="name"/> stands for (14.7.3), or the last name its chain leads to.</summary>
    private string Role(string name)
    {
        if (!_roles.TryGetValue(name, out string? found))
        {
            _roles[name] = found = ResolveRole(_reader, _roleMap, name);
        }
        return found;
    }

    /// <summary>
    /// The standard type <paramref name="name"/> stands for (14.7.3), or the last name its chain leads to; itself if
    /// that is a loop. A file can use the name of a standard type for something else, so that is looked up as well.
    /// </summary>
    internal static string ResolveRole(PdfReader reader, PdfDictionary roleMap, string name)
    {
        string found = name;
        var seen = new HashSet<string> { name };
        while (seen.Count <= 32 && reader.Resolve(roleMap.Get(found)) is PdfName mapped && mapped.Value != found)
        {
            found = mapped.Value;
            if (!seen.Add(found))
            {
                return name;
            }
        }
        return found;
    }

    private int? PageOf(PdfObject? obj, int? otherwise) =>
        obj is PdfReference reference ? _pages.TryGetValue(reference.Number, out int index) ? index : null : otherwise;

    private List<StructureKid> Kids(PdfObject? k, int? page, string? language, int depth)
    {
        var result = new List<StructureKid>();
        IEnumerable<PdfObject?> items = _reader.Resolve(k) is PdfArray array ? array : new[] { k };
        foreach (PdfObject? item in items)
        {
            if (++_nodes > MaxNodes)
            {
                break;
            }
            PdfObject obj = _reader.Resolve(item);
            if (obj is PdfInteger number)
            {
                result.Add(new StructureContent(page, number.Value));
                continue;
            }
            if (obj is not PdfDictionary d)
            {
                continue;
            }
            string kind = _reader.Resolve(d.Get("Type")) is PdfName type ? type.Value : "";
            if (kind == "MCR")
            {
                if (_reader.Resolve(d.Get("MCID")) is PdfInteger mcid)
                {
                    result.Add(new StructureContent(PageOf(d.Get("Pg"), page), mcid.Value,
                        d.Get("Stm") is PdfReference form ? form.Number : 0));
                }
                continue;
            }
            if (kind == "OBJR")
            {
                PdfObject target = _reader.Resolve(d.Get("Obj"));
                if ((target is PdfStream stream ? stream.Dictionary : target) is PdfDictionary dictionary)
                {
                    result.Add(new StructureObject(PageOf(d.Get("Pg"), page), dictionary));
                }
                continue;
            }
            if (_reader.Resolve(d.Get("S")) is not PdfName name || depth >= MaxDepth)
            {
                continue;
            }
            if (item is PdfReference reference && !_seen.Add(reference.Number))
            {
                continue;
            }
            result.Add(Element(d, name.Value, page, language, depth));
        }
        return result;
    }

    private StructureElement Element(PdfDictionary d, string name, int? page, string? language, int depth)
    {
        language = Text(d.Get("Lang")) ?? language;
        var attributes = new List<PdfDictionary>();
        PdfObject a = _reader.Resolve(d.Get("A"));
        IEnumerable<PdfObject> items = a is PdfArray array ? array : new[] { a };
        foreach (PdfObject item in items)
        {
            if (++_nodes > MaxNodes)
            {
                break;
            }
            if (_reader.Resolve(item) is PdfDictionary value)
            {
                attributes.Add(value);
            }
        }
        return new StructureElement(PdfName.Text(name), PdfName.Text(Role(name)), Text(d.Get("T")), Text(d.Get("Alt")), Text(d.Get("ActualText")),
            language, Text(d.Get("ID")), attributes, Kids(d.Get("K"), PageOf(d.Get("Pg"), page), language, depth + 1));
    }

    /// <summary>
    /// The text of pages by the marked content it is in, remembered for a few pages: elements are
    /// read one by one, and mostly in page order.
    /// </summary>
    internal sealed class PageTexts
    {
        private readonly PdfReader _reader;
        private readonly Dictionary<int, Dictionary<(int, long), List<TextChunk>>> _kept = new();
        private readonly Queue<int> _order = new();
        private int _read;
        private int? _pageCount;

        internal PageTexts(PdfReader reader) => _reader = reader;

        /// <summary>The text of <paramref name="element"/>, in the tree's order.</summary>
        internal string Text(StructureElement element)
        {
            _read = 0;
            var flow = new Flow();
            new TextReader(this, 2 * (_pageCount ??= _reader.PageReferences.Count) + 1000).Element(element, flow);
            flow.EndLine();
            return string.Join("\n", flow.Lines);
        }

        internal List<TextChunk> Get(StructureContent content, int limit)
        {
            if (content.Page is not int index)
            {
                return new List<TextChunk>();
            }
            if (!_kept.TryGetValue(index, out var page))
            {
                if (++_read > limit)
                {
                    throw new PdfSyntaxException("the structure tree goes back and forth between pages too often");
                }
                TextExtractor.Extractor extractor = TextExtractor.Extract(_reader, _reader.PageAt(index));
                page = new Dictionary<(int, long), List<TextChunk>>();
                foreach (var (chunk, marked) in extractor.Pieces())
                {
                    if (marked is { } mark)
                    {
                        if (!page.TryGetValue(mark, out var chunks))
                        {
                            page[mark] = chunks = new List<TextChunk>();
                        }
                        chunks.Add(chunk);
                    }
                }
                if (_kept.Count >= PagesKept)
                {
                    _kept.Remove(_order.Dequeue());
                }
                _kept[index] = page;
                _order.Enqueue(index);
            }
            return page.TryGetValue((content.Form, content.Mcid), out var found) ? found : new List<TextChunk>();
        }
    }

    private readonly record struct Piece(int Page, TextChunk Chunk);

    /// <summary>
    /// Text put together in the order of the structure: pieces on a line are joined as they stand,
    /// with a space where they are apart or the line ends.
    /// </summary>
    private sealed class Flow
    {
        private readonly StringBuilder _text = new();

        internal List<string> Lines { get; } = new();

        internal Piece? Previous { get; set; }

        internal void Add(Piece piece, string added)
        {
            if (Previous is { } previous && Apart(previous, piece) && !(_text.Length > 0 && _text[^1] == ' ')
                && !added.StartsWith(' '))
            {
                _text.Append(' ');
            }
            _text.Append(added);
            Previous = piece;
        }

        private static bool Apart(Piece previous, Piece piece)
        {
            if (previous.Page != piece.Page)
            {
                return true;
            }
            TextChunk before = previous.Chunk, chunk = piece.Chunk;
            double dx = before.EndX - before.X, dy = before.EndY - before.Y;
            double length = Math.Sqrt(dx * dx + dy * dy);
            double ox = length > 1e-9 ? dx / length : 1.0, oy = length > 1e-9 ? dy / length : 0.0;
            double x = chunk.X - before.EndX, y = chunk.Y - before.EndY;
            double size = Math.Max(before.Size, chunk.Size);
            double along = ox * x + oy * y;
            return Math.Abs(ox * y - oy * x) > size * 0.5 || along > before.Gap || along < -size;
        }

        internal void EndLine(string? line = null)
        {
            string text = _text.ToString().Trim(' ');
            if (text.Length > 0)
            {
                Lines.Add(text);
            }
            if (!string.IsNullOrEmpty(line))
            {
                Lines.Add(line);
            }
            _text.Clear();
            Previous = null;
        }
    }

    private sealed class TextReader
    {
        private readonly PageTexts _texts;
        private readonly int _limit;
        private readonly HashSet<StructureContent> _seen = new(); // content is in one place: its text counts once

        internal TextReader(PageTexts texts, int limit)
        {
            _texts = texts;
            _limit = limit;
        }

        private List<TextChunk> Content(StructureContent content) =>
            _seen.Add(content) ? _texts.Get(content, _limit) : new List<TextChunk>();

        internal void Element(StructureElement element, Flow flow)
        {
            bool inline = Inline.Contains(element.Role);
            if (!inline)
            {
                flow.EndLine();
            }
            if (element.ActualText is not null)
            {
                Piece? start = null, end = null;
                Within(element, ref start, ref end);
                if (start is { } first && end is { } last && inline)
                {
                    flow.Add(new Piece(first.Page, new TextChunk(element.ActualText, first.Chunk.X, first.Chunk.Y,
                        last.Chunk.EndX, last.Chunk.EndY, first.Chunk.Size, first.Chunk.SpaceWidth)), element.ActualText);
                    flow.Previous = last;
                }
                else
                {
                    flow.EndLine(element.ActualText);
                }
            }
            else if (element.Role == "TR")
            {
                var cells = new List<string>();
                foreach (StructureKid kid in element.Kids)
                {
                    var cell = new Flow();
                    Kid(kid, cell);
                    cell.EndLine();
                    if (kid is not StructureObject)
                    {
                        cells.Add(string.Join(" ", cell.Lines));
                    }
                }
                flow.EndLine(string.Join("\t", cells));
            }
            else
            {
                foreach (StructureKid kid in element.Kids)
                {
                    Kid(kid, flow);
                }
            }
            if (!inline)
            {
                flow.EndLine();
            }
        }

        private void Kid(StructureKid kid, Flow flow)
        {
            if (kid is StructureElement element)
            {
                Element(element, flow);
            }
            else if (kid is StructureContent content)
            {
                foreach (TextChunk chunk in Content(content))
                {
                    flow.Add(new Piece(content.Page!.Value, chunk), chunk.Text);
                }
            }
        }

        /// <summary>Finds the first and last pieces of text in <paramref name="element"/>, whose content is then used up.</summary>
        private void Within(StructureElement element, ref Piece? start, ref Piece? end)
        {
            foreach (StructureKid kid in element.Kids)
            {
                if (kid is StructureElement inner)
                {
                    Within(inner, ref start, ref end);
                }
                else if (kid is StructureContent content)
                {
                    foreach (TextChunk chunk in Content(content))
                    {
                        end = new Piece(content.Page!.Value, chunk);
                        start ??= end;
                    }
                }
            }
        }
    }
}
