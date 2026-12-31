namespace PdfLib;

/// <summary>Lists the actions of a file (ISO 32000-1:2008, 12.6).</summary>
/// <remarks>
/// Untrusted files: each script and list is read once however much refers to it, and a document with more than
/// <see cref="MaxActions"/> actions is refused, so that none can hide behind others.
/// </remarks>
internal sealed class ActionReader
{
    internal const int MaxActions = 500_000;
    private const int MaxLooked = 2_000_000; // actions, annotations, bookmarks and names looked at, in all
    private const int MaxScript = 50_000_000; // characters in all scripts together

    // The events of an additional-actions dictionary (Tables 194 to 197), in the order they are listed.
    private static readonly (string Key, string Trigger)[] AnnotationEvents =
    {
        ("E", "enter"), ("X", "exit"), ("D", "press"), ("U", "release"), ("Fo", "focus"), ("Bl", "blur"),
        ("PO", "page_open"), ("PC", "page_close"), ("PV", "page_shown"), ("PI", "page_hidden"),
    };
    private static readonly (string Key, string Trigger)[] FieldEvents =
        { ("K", "keystroke"), ("F", "format"), ("V", "validate"), ("C", "calculate") };
    private static readonly (string Key, string Trigger)[] PageEvents = { ("O", "open"), ("C", "close") };
    private static readonly (string Key, string Trigger)[] DocumentEvents =
        { ("WC", "will_close"), ("WS", "will_save"), ("DS", "did_save"), ("WP", "will_print"), ("DP", "did_print") };

    private readonly PdfReader _reader;
    private readonly OutlineReader _destinations;
    private readonly List<PdfActionInfo> _out = new();
    private readonly Dictionary<PdfObject, string?> _texts = new(ReferenceEqualityComparer.Instance); // null if unreadable
    private long _looked;
    private long _script; // characters in the scripts read

    internal ActionReader(PdfReader reader)
    {
        _reader = reader;
        _destinations = new OutlineReader(reader);
    }

    internal List<PdfActionInfo> Read()
    {
        PdfDictionary catalog = _reader.Catalog;
        PdfObject opening = _reader.Resolve(catalog.Get("OpenAction"));
        if (opening is PdfDictionary)
        {
            Actions(opening, "document", "open");
        }
        else if (opening is PdfArray or PdfName or PdfString)
        {
            _out.Add(new PdfActionInfo("document", "open", "GoTo", null, null, null, Target(opening), new PdfDictionary()));
        }
        Events(catalog, DocumentEvents, "document");
        Scripts();
        PagesAndFields();
        Bookmarks();
        return _out;
    }

    /// <summary>Counts things that are looked at.</summary>
    private void Look(int count = 1)
    {
        _looked += count;
        if (_looked > MaxLooked || _out.Count > MaxActions)
        {
            throw new PdfSyntaxException(
                $"the document has more than {MaxActions} actions or {MaxLooked} places to look for them");
        }
    }

    private void Events(PdfDictionary holder, (string Key, string Trigger)[] events, string place, int? page = null,
        string? name = null)
    {
        if (_reader.Resolve(holder.Get("AA")) is PdfDictionary additional)
        {
            foreach (var (key, trigger) in events)
            {
                if (additional.Get(key) is { } action)
                {
                    Actions(action, place, trigger, page, name);
                }
            }
        }
    }

    /// <summary>An action and those after it, in the order they happen.</summary>
    private void Actions(PdfObject first, string place, string trigger, int? page = null, string? name = null)
    {
        var stack = new Stack<PdfObject>();
        stack.Push(first);
        var seen = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        while (stack.TryPop(out PdfObject? next))
        {
            Look();
            if (_reader.Resolve(next) is not PdfDictionary d || !seen.Add(d))
            {
                continue;
            }
            if (_reader.Resolve(d.Get("S")) is PdfName kind)
            {
                _out.Add(new PdfActionInfo(place, trigger, kind.Value, page, name, Value(kind.Value, d), Target(kind.Value, d), d));
            }
            PdfObject following = _reader.Resolve(d.Get("Next"));
            if (following is PdfArray items)
            {
                Look(items.Count);
                for (int i = items.Count - 1; i >= 0; i--)
                {
                    stack.Push(items[i]);
                }
            }
            else
            {
                stack.Push(following);
            }
        }
    }

    /// <summary>The text that an action is about.</summary>
    private string? Value(string kind, PdfDictionary d) => kind switch
    {
        "URI" => Text(d.Get("URI")),
        "JavaScript" or "Rendition" => Text(d.Get("JS")),
        "Named" => (_reader.Resolve(d.Get("N")) as PdfName)?.Value,
        "Launch" => FilePath(d.Get("F")) ?? Text((_reader.Resolve(d.Get("Win")) as PdfDictionary)?.Get("F")),
        "GoToR" or "GoToE" or "SubmitForm" or "ImportData" or "Thread" => FilePath(d.Get("F")),
        _ => null,
    };

    /// <summary>The page that an action goes to.</summary>
    private int? Target(string kind, PdfDictionary d)
    {
        if (kind == "GoTo")
        {
            return Target(d.Get("D"));
        }
        return kind == "GoToR" && _reader.Resolve(d.Get("D")) is PdfArray { Count: > 0 } view
            && _reader.Resolve(view[0]) is PdfInteger { Value: >= 0 and <= int.MaxValue } page ? (int)page.Value : null;
    }

    private int? Target(PdfObject? dest) => _destinations.Destination(new PdfDictionary().Set("Dest", dest)).Page;

    /// <summary>The path or address of a file specification: a string or a dictionary (7.11).</summary>
    private string? FilePath(PdfObject? value) => _reader.Resolve(value) is PdfDictionary spec
        ? new[] { "UF", "F", "Unix", "Mac", "DOS" }.Select(key => Text(spec.Get(key))).FirstOrDefault(text => text is not null)
        : Text(value);

    /// <summary>A string, or the text of a stream, read once however much shares it.</summary>
    private string? Text(PdfObject? value)
    {
        PdfObject obj = _reader.Resolve(value);
        if (obj is not (PdfString or PdfStream))
        {
            return null;
        }
        if (!_texts.TryGetValue(obj, out string? text))
        {
            try
            {
                text = (obj as PdfString ?? new PdfString(_reader.DecodeStream((PdfStream)obj))).ToText();
            }
            catch (PdfException)
            {
                text = null; // damaged, or in a filter that is not known: the action is listed without it
            }
            _script += text?.Length ?? 0;
            if (_script > MaxScript)
            {
                throw new PdfSyntaxException($"the document's scripts have more than {MaxScript} characters");
            }
            _texts[obj] = text;
        }
        return text;
    }

    // -- where they are --------------------------------------------------------------------------

    /// <summary>The scripts of the document (12.6.4.16): the JavaScript name tree.</summary>
    private void Scripts()
    {
        if ((_reader.Resolve(_reader.Catalog.Get("Names")) as PdfDictionary)?.Get("JavaScript") is not { } root)
        {
            return;
        }
        var stack = new Stack<PdfObject>();
        stack.Push(root);
        var seen = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        while (stack.TryPop(out PdfObject? next))
        {
            Look();
            if (_reader.Resolve(next) is not PdfDictionary node || !seen.Add(node))
            {
                continue;
            }
            if (_reader.Resolve(node.Get("Names")) is PdfArray pairs && seen.Add(pairs))
            {
                for (int i = 0; i + 1 < pairs.Count; i += 2)
                {
                    Actions(pairs[i + 1], "script", "open", null, Text(pairs[i]));
                }
            }
            if (_reader.Resolve(node.Get("Kids")) is PdfArray kids && seen.Add(kids))
            {
                for (int i = kids.Count - 1; i >= 0; i--)
                {
                    stack.Push(kids[i]);
                }
            }
        }
    }

    /// <summary>What pages and their annotations do, then what those fields do that are not annotations of a page.</summary>
    private void PagesAndFields()
    {
        var seen = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        List<Forms.Node> nodes = Forms.FieldNodes(_reader);
        var names = new Dictionary<int, string>(); // the fields' by the object numbers of their widgets
        foreach (Forms.Node node in nodes)
        {
            foreach (Forms.Widget widget in node.Widgets)
            {
                if (widget.Reference is { } reference)
                {
                    names.TryAdd(reference.Number, node.Name);
                }
            }
        }
        int index = -1;
        foreach (PdfDictionary page in _reader.Pages)
        {
            index++;
            Look();
            Events(page, PageEvents, "page", index);
            if (_reader.Resolve(page.Get("Annots")) is not PdfArray annotations || !seen.Add(annotations))
            {
                continue;
            }
            foreach (PdfObject item in annotations)
            {
                Look();
                if (_reader.Resolve(item) is not PdfDictionary d || !seen.Add(d))
                {
                    continue;
                }
                string? name = item is PdfReference reference && names.TryGetValue(reference.Number, out string? found) ? found : null;
                bool field = new PdfName("Widget").Equals(_reader.Resolve(d.Get("Subtype")));
                string place = field ? "field" : "annotation";
                if (d.Get("A") is { } action)
                {
                    Actions(action, place, "click", index, name);
                }
                Events(d, AnnotationEvents, place, index, name);
                if (field)
                {
                    Events(d, FieldEvents, place, index, name);
                }
            }
        }
        foreach (Forms.Node node in nodes)
        {
            if (seen.Add(node.Dictionary))
            {
                Events(node.Dictionary, FieldEvents, "field", null, node.Name);
            }
        }
    }

    private void Bookmarks()
    {
        if (_reader.Resolve(_reader.Catalog.Get("Outlines")) is not PdfDictionary outlines)
        {
            return;
        }
        var stack = new Stack<PdfObject?>();
        stack.Push(outlines.Get("First"));
        var seen = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        while (stack.TryPop(out PdfObject? next))
        {
            Look();
            if (_reader.Resolve(next) is not PdfDictionary item || !seen.Add(item))
            {
                continue;
            }
            if (item.Get("A") is { } action)
            {
                Actions(action, "bookmark", "click", null, Text(item.Get("Title")));
            }
            stack.Push(item.Get("Next"));
            stack.Push(item.Get("First"));
        }
    }
}
