namespace PdfLib;

/// <summary>
/// Copies pages, with everything they use, from a <see cref="PdfReader"/> into a file that is written.
/// Internal: the public API is <see cref="Assembler"/> and <see cref="Editor.InsertPages"/>, which has its own writer.
/// </summary>
/// <remarks>
/// The copy follows references from the page (content streams, resources, annotations) and
/// gives every object it reaches a new number in the output, copying each object once. It does
/// not follow the page's Parent, nor references to pages, page tree nodes or the catalog that are
/// not being copied (such as link targets), which become null; otherwise one page would pull in
/// the whole source document. <see cref="FormCopier"/> and <see cref="TagCopier"/> say what is copied of
/// the form and of the structure tree. Stream lengths are not copied: the writer sets them. Copying is
/// iterative (a work queue, not recursion), so long chains of references cannot exhaust the stack.
/// </remarks>
internal sealed class PageCopier
{
    /// <summary>Page attributes a page can inherit from its ancestors in the page tree (7.7.3.4).</summary>
    internal static readonly string[] Inheritable = { "Resources", "MediaBox", "CropBox", "Rotate" };

    private const int MaxInheritDepth = 64;

    private static readonly HashSet<PdfName> SkippedTypes = new()
    {
        new("Page"), new("Pages"), new("Catalog"), new("StructElem"), new("StructTreeRoot"),
    };

    private readonly PdfReader _reader;
    private readonly Forms.Objects _writer;
    private readonly Dictionary<int, PdfReference> _map = new();
    private readonly Queue<(int Source, PdfReference Target)> _queue = new();
    // Resources in a page tree node itself: written as one object for all the pages that inherit them.
    private readonly Dictionary<PdfObject, PdfReference> _shared = new(ReferenceEqualityComparer.Instance);

    internal PageCopier(PdfReader reader, Forms.Objects writer)
    {
        _reader = reader;
        _writer = writer;
    }

    /// <summary>Says that the source page will be copied to <paramref name="target"/>, so references to it point to the copy.</summary>
    internal void RegisterPage(PdfReference? source, PdfReference target)
    {
        if (source is not null)
        {
            _map.TryAdd(source.Number, target); // a page copied twice: links go to the first copy
        }
    }

    internal PdfReader Reader => _reader;

    /// <summary>Those of these objects of the source that have a copy.</summary>
    internal HashSet<int> Copied(IReadOnlyCollection<int> numbers) => numbers.Count < _map.Count
        ? numbers.Where(_map.ContainsKey).ToHashSet() : _map.Keys.Where(numbers.Contains).ToHashSet();

    /// <summary>Copies an object that is no part of a page, with what it uses.</summary>
    internal PdfObject CopyObject(PdfObject obj)
    {
        PdfObject copy = CopyDirect(obj);
        Drain();
        return copy;
    }

    /// <summary>Writes a copy that the caller changed.</summary>
    internal void Write(PdfReference target, PdfObject copy) => _writer.Set(target, copy);

    /// <summary>Whether the pages go into the reader's own document: then the copies use the streams and layers it has.</summary>
    internal bool Within { get; set; }

    /// <summary>The form fields to copy, if any.</summary>
    internal FormCopier? Fields { get; set; }

    /// <summary>Draws the widgets that have no appearance, or an outdated one, if they are to be flattened.</summary>
    internal FieldLooks? Looks { get; init; }

    /// <summary>The structure elements to copy, if any.</summary>
    internal TagCopier? Tags { get; set; }

    /// <summary>The keys in the parent tree (14.7.4.4) of forms with marked content, by the source's object number.</summary>
    internal Dictionary<int, int> FormKeys { get; } = new();

    /// <summary>As <see cref="FormKeys"/>, for annotations and XObjects that are content themselves.</summary>
    internal Dictionary<int, int> ObjectKeys { get; } = new();

    /// <summary>The objects with keys that are copied.</summary>
    internal HashSet<int> Keyed { get; } = new();

    /// <summary>Reserves the copy of an object that the caller writes.</summary>
    internal PdfReference RegisterObject(int? number)
    {
        PdfReference reference = _writer.Reserve();
        if (number is int n)
        {
            _map.TryAdd(n, reference);
        }
        return reference;
    }

    /// <summary>Says that references to an object go to <paramref name="target"/> from now on.</summary>
    internal void MapObject(int number, PdfReference target) => _map[number] = target;

    internal PdfReference? CopyOf(int? number) => number is int n && _map.TryGetValue(n, out PdfReference? copy) ? copy : null;

    /// <summary>Copies <paramref name="page"/> into the object <paramref name="target"/> (reserved in the writer), under <paramref name="parent"/>.</summary>
    /// <remarks><paramref name="parentKey"/> is its key in the parent tree, if it has tags.</remarks>
    internal void CopyPage(PdfDictionary page, PdfReference target, PdfReference? parent, int? parentKey)
    {
        var merged = new PdfDictionary();
        foreach (var (key, value) in page)
        {
            if (key != "Parent")
            {
                merged.Set(key, value);
            }
        }
        var together = new List<(string Key, PdfObject Value)>();
        foreach (string key in Inheritable)
        {
            if (!merged.ContainsKey(key) && Inherited(page, key) is PdfObject inherited)
            {
                if (IsShort(inherited))
                {
                    merged.Set(key, inherited);
                }
                else
                {
                    together.Add((key, inherited));
                }
            }
        }
        if (!merged.ContainsKey("MediaBox") && !together.Exists(e => e.Key == "MediaBox"))
        {
            merged.Set("MediaBox", PdfArray.Of(0, 0, 612, 792)); // required; US Letter if missing
        }
        merged.Set("Type", new PdfName("Page"));
        var copy = (PdfDictionary)CopyDirect(merged);
        foreach (var (key, value) in together)
        {
            if (!_shared.TryGetValue(value, out PdfReference? shared))
            {
                _shared[value] = shared = _writer.Reserve();
                _writer.Set(shared, CopyDirect(value));
            }
            copy.Set(key, shared);
        }
        copy.Set("Parent", parent);
        if (parentKey is int own)
        {
            copy.Set("StructParents", own);
        }
        _writer.Set(target, copy);
        Drain();
    }

    /// <summary>Whether every page can have its own copy of a value: it is a number, a reference or a box.</summary>
    private static bool IsShort(PdfObject value) =>
        value is PdfNull or PdfInteger or PdfReal or PdfReference
        || (value is PdfArray { Count: <= 4 } box && box.All(item => item is PdfNull or PdfInteger or PdfReal or PdfReference));

    private PdfObject? Inherited(PdfDictionary page, string key)
    {
        var seen = new HashSet<int>();
        PdfDictionary node = page;
        for (int i = 0; i < MaxInheritDepth; i++)
        {
            if (node.Get("Parent") is not PdfReference parentRef || !seen.Add(parentRef.Number))
            {
                return null;
            }
            if (_reader.Resolve(parentRef) is not PdfDictionary parent)
            {
                return null;
            }
            if (parent.ContainsKey(key))
            {
                return parent.Get(key);
            }
            node = parent;
        }
        return null;
    }

    private PdfObject CopyReference(PdfReference reference)
    {
        if (_map.TryGetValue(reference.Number, out PdfReference? mapped))
        {
            return mapped;
        }
        PdfObject target = _reader.Get(reference);
        if (target is PdfNull || Fields?.LeftOut(reference.Number) == true)
        {
            return PdfNull.Instance;
        }
        if (target is PdfDictionary dict && dict.Get("Type") is PdfName type && SkippedTypes.Contains(type))
        {
            return PdfNull.Instance; // a page that is not being copied, the source page tree or catalog, or the structure tree
        }
        if (Tags?.IsElement(reference.Number) == true)
        {
            return PdfNull.Instance; // an element that is not being copied
        }
        if (Within && ((target is PdfStream && !FormKeys.ContainsKey(reference.Number) && !ObjectKeys.ContainsKey(reference.Number))
            || _reader.LayerTree.Groups.ContainsKey(reference.Number)))
        {
            return reference;
        }
        PdfReference created = _writer.Reserve();
        _map[reference.Number] = created;
        _queue.Enqueue((reference.Number, created));
        return created;
    }

    /// <summary>Copies a direct object; references in it are queued, not followed now.</summary>
    internal PdfObject CopyDirect(PdfObject obj)
    {
        switch (obj)
        {
            case PdfReference reference:
                return CopyReference(reference);
            case PdfStream stream:
            {
                var dictionary = new PdfDictionary();
                foreach (var (key, value) in stream.Dictionary)
                {
                    if (key is not ("Length" or "StructParent" or "StructParents"))
                    {
                        dictionary.Set(key, CopyDirect(value));
                    }
                }
                return new PdfStream(stream.Data, dictionary);
            }
            case PdfDictionary dict:
            {
                var copy = new PdfDictionary();
                // A widget annotation's Parent is its form field: following it would pull in the whole
                // AcroForm field tree. FormCopier says which fields are copied.
                bool widget = new PdfName("Widget").Equals(dict.Get("Subtype"));
                // Named destinations are not copied, so a link by name gets the page itself.
                string? named = new PdfName("Link").Equals(dict.Get("Subtype")) ? "Dest"
                    : new PdfName("GoTo").Equals(dict.Get("S")) ? "D" : null;
                var (redrawn, look) = widget && Looks is not null ? Looks.Draw(dict) : (false, null);
                foreach (var (key, value) in dict)
                {
                    if ((widget && key == "Parent") || (redrawn && key == "AP") || key is "StructParent" or "StructParents")
                    {
                        continue; // the parent tree is not copied
                    }
                    copy.Set(key, CopyDirect(key == named ? _reader.ExplicitDestination(value) : value));
                }
                if (look is not null)
                {
                    copy.Set("AP", new PdfDictionary().Set("N", look));
                }
                return copy;
            }
            case PdfArray array:
            {
                var copy = new PdfArray();
                foreach (PdfObject item in array)
                {
                    copy.Add(CopyDirect(item));
                }
                return copy;
            }
            default:
                return obj; // numbers, strings, names, booleans and null are immutable
        }
    }

    internal void Drain()
    {
        while (_queue.Count > 0)
        {
            var (source, target) = _queue.Dequeue();
            PdfObject copy = Fields?.CopyWidget(source) ?? CopyDirect(_reader.Get(source));
            SetKey(copy, "StructParents", source, FormKeys);
            SetKey(copy, "StructParent", source, ObjectKeys);
            _writer.Set(target, copy);
        }
    }

    private void SetKey(PdfObject copy, string name, int number, Dictionary<int, int> keys)
    {
        PdfDictionary? d = copy is PdfStream stream ? stream.Dictionary : copy as PdfDictionary;
        if (d is not null && keys.TryGetValue(number, out int key))
        {
            d.Set(name, key);
            Keyed.Add(number);
        }
    }
}
