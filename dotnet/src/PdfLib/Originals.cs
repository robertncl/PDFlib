namespace PdfLib;

/// <summary>
/// Lets the originals of what a redaction removed leave the file.
/// <para>What a page draws under a redacted area is removed, or drawn from a copy (<see cref="Redactor"/>).
/// Its original stays in the file as long as the resources (ISO 32000-1, 7.8.3) of something else name
/// it, and those often name more than their content draws: many files have one dictionary of resources
/// for all pages. Here such names are taken off the resources of the pages, forms, patterns and Type 3
/// fonts whose content does not use them, and off the page tree if no page inherits them any more. A name
/// that content might use stays.</para>
/// </summary>
internal sealed class Originals
{
    /// <summary>The resources that a redaction removes or copies.</summary>
    private static readonly string[] Kinds = { "XObject", "Pattern", "ExtGState", "Shading" };

    /// <summary>The resources that content without resources of its own can be among.</summary>
    private static readonly string[] LooseKinds = { "XObject", "Pattern", "Font" };

    /// <summary>
    /// How often a content stream may be compared with a list of resources, with the names that both have.
    /// </summary>
    private const int MaxLookups = 5_000_000;

    private const int MaxInheritDepth = 64;

    /// <summary>The resources of one kind, such as XObjects, that name something that is gone.</summary>
    private sealed class Entries
    {
        internal Entries(PdfDictionary dictionary, HashSet<string> held)
        {
            Dictionary = dictionary;
            Held = held;
        }

        internal PdfDictionary Dictionary { get; }

        internal HashSet<string> Held { get; } // the names in question

        internal HashSet<string> Used { get; } = new(); // by the content that has these resources

        /// <summary>The content streams looked at, and arrays of them.</summary>
        internal HashSet<PdfObject> Read { get; } = new(ReferenceEqualityComparer.Instance);

        internal PdfReference? Reference { get; set; } // without the names that are not used
    }

    private sealed class Resources
    {
        internal Resources(PdfDictionary dictionary) => Dictionary = dictionary;

        internal PdfDictionary Dictionary { get; }

        internal List<(string Kind, Entries Entries)> Lists { get; } = new();

        internal List<int> Users { get; } = new(); // object numbers

        internal bool OnPage { get; set; } // whether a page has them
    }

    private readonly PdfReader _reader;
    private readonly HashSet<int> _gone;
    private readonly Func<PdfObject?, PdfObject> _current;
    private readonly Action<int, PdfObject> _put;
    private readonly Func<PdfObject, PdfReference> _add;
    private readonly HashSet<int> _pages;
    private readonly HashSet<string> _names = new(); // all names in question
    private long _lookups;

    /// <summary>The names in question that each content stream has.</summary>
    private readonly Dictionary<PdfStream, HashSet<string>?> _read = new(ReferenceEqualityComparer.Instance);

    /// <summary>
    /// <paramref name="gone"/> has the object numbers of what was removed or copied. <paramref name="current"/>
    /// gives an object as the edit leaves it, <paramref name="put"/> replaces one, and <paramref name="add"/> adds one.
    /// </summary>
    internal Originals(PdfReader reader, HashSet<int> gone, Func<PdfObject?, PdfObject> current, Action<int, PdfObject> put,
        Func<PdfObject, PdfReference> add)
    {
        _reader = reader;
        _gone = gone;
        _current = current;
        _put = put;
        _add = add;
        _pages = reader.PageReferences.OfType<PdfReference>().Select(r => r.Number).ToHashSet();
    }

    /// <summary>
    /// The numbers of the objects that a resource draws from: its own, a soft mask's form and a pattern's shading.
    /// </summary>
    internal static IEnumerable<int> HeldBy(PdfObject? value, Func<PdfObject?, PdfObject> current)
    {
        var parts = new List<PdfObject?> { value };
        if (current(value) is PdfDictionary d)
        {
            parts.Add(d.Get("SMask"));
            parts.Add((current(d.Get("SMask")) as PdfDictionary)?.Get("G"));
            parts.Add(d.Get("Shading"));
        }
        return parts.OfType<PdfReference>().Select(r => r.Number);
    }

    internal void Drop()
    {
        var byEntries = new Dictionary<PdfDictionary, Entries>(ReferenceEqualityComparer.Instance);
        var byDictionary = new Dictionary<PdfDictionary, Resources>(ReferenceEqualityComparer.Instance);
        var lists = new List<Entries>();
        var found = new List<Resources>();
        var loose = new List<PdfObject>(); // forms, patterns and fonts without resources
        foreach ((int number, PdfObject obj) in Reachable())
        {
            if (!_pages.Contains(number) && !Draws(obj))
            {
                continue;
            }
            if (ResourcesOf(number, obj) is not PdfDictionary dictionary)
            {
                if (!_pages.Contains(number))
                {
                    loose.Add(obj);
                }
                continue;
            }
            if (!byDictionary.TryGetValue(dictionary, out Resources? resources))
            {
                resources = new Resources(dictionary);
                foreach (string kind in Kinds)
                {
                    if (_current(dictionary.Get(kind)) is not PdfDictionary entries)
                    {
                        continue;
                    }
                    if (!byEntries.TryGetValue(entries, out Entries? list))
                    {
                        list = new Entries(entries, entries.Where(e => HeldBy(e.Value, _current).Any(_gone.Contains))
                            .Select(e => e.Key).ToHashSet());
                        byEntries[entries] = list;
                        lists.Add(list);
                    }
                    if (list.Held.Count > 0)
                    {
                        resources.Lists.Add((kind, list));
                    }
                }
                byDictionary[dictionary] = resources;
                found.Add(resources);
            }
            resources.Users.Add(number);
            resources.OnPage |= _pages.Contains(number);
        }
        foreach (Entries list in lists)
        {
            _names.UnionWith(list.Held);
        }
        if (_names.Count > 0)
        {
            DropNames(lists, found, loose);
        }
        DropInherited();
    }

    private void DropNames(List<Entries> lists, List<Resources> found, List<PdfObject> loose)
    {
        // Content without resources uses those of what draws it. If that is not a page, it may be
        // those of the page all the same (7.8.3), and then it could be any page.
        // By the entries of some resources, the loose content in them:
        var listed = new Dictionary<PdfDictionary, List<PdfObject>>(ReferenceEqualityComparer.Instance);
        var byPage = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance); // loose content that pages list
        var byOther = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        foreach (Resources resources in found)
        {
            Entries[] all = resources.Lists.Select(l => l.Entries).ToArray();
            if (all.Length > 0)
            {
                resources.Users.ForEach(number => Note(_current(new PdfReference(number)), all));
            }
            foreach (string kind in LooseKinds)
            {
                if (_current(resources.Dictionary.Get(kind)) is not PdfDictionary entries)
                {
                    continue;
                }
                if (!listed.TryGetValue(entries, out List<PdfObject>? here))
                {
                    here = entries.Select(e => _current(e.Value)).Where(v => Draws(v) && ResourcesOf(0, v) is null).ToList();
                    listed[entries] = here;
                }
                foreach (PdfObject obj in here)
                {
                    Count(1);
                    (resources.OnPage ? byPage : byOther).Add(obj);
                    Note(obj, all);
                }
            }
        }
        var anywhere = new Entries(new PdfDictionary(), _names);
        foreach (PdfObject obj in loose.Where(obj => byOther.Contains(obj) || !byPage.Contains(obj)))
        {
            Note(obj, new[] { anywhere });
        }
        foreach (Entries list in lists)
        {
            HashSet<string> unused = list.Held.Where(n => !list.Used.Contains(n) && !anywhere.Used.Contains(n)).ToHashSet();
            if (unused.Count > 0)
            {
                PdfDictionary left = Copy(list.Dictionary);
                foreach (string name in unused)
                {
                    left.Remove(name);
                }
                list.Reference = _add(left);
            }
        }
        foreach (Resources resources in found)
        {
            if (resources.Lists.All(l => l.Entries.Reference is null))
            {
                continue;
            }
            PdfDictionary dictionary = Copy(resources.Dictionary);
            foreach ((string kind, Entries list) in resources.Lists)
            {
                if (list.Reference is not null)
                {
                    dictionary.Set(kind, list.Reference);
                }
            }
            PdfReference shared = _add(dictionary);
            foreach (int number in resources.Users)
            {
                PdfObject obj = _current(new PdfReference(number));
                PdfDictionary d = Copy(DictionaryOf(obj)!);
                d.Set("Resources", shared);
                _put(number, obj is PdfStream stream ? new PdfStream(stream.Data, d) : d);
            }
        }
    }

    private static PdfDictionary Copy(PdfDictionary source)
    {
        var copy = new PdfDictionary();
        foreach ((string key, PdfObject value) in source)
        {
            copy.Set(key, value);
        }
        return copy;
    }

    private static PdfDictionary? DictionaryOf(PdfObject? obj) => (obj as PdfStream)?.Dictionary ?? obj as PdfDictionary;

    /// <summary>
    /// The objects that the document uses, by number, but those that are gone, and what only they use: if
    /// something draws them after all, they keep what they have.
    /// </summary>
    private SortedDictionary<int, PdfObject> Reachable()
    {
        var found = new SortedDictionary<int, PdfObject>();
        var stack = new Stack<PdfObject?>();
        stack.Push(_reader.Trailer.Get("Root"));
        while (stack.Count > 0)
        {
            PdfObject? obj = stack.Pop();
            if (obj is PdfReference reference)
            {
                if (!_gone.Contains(reference.Number) && !found.ContainsKey(reference.Number))
                {
                    stack.Push(found[reference.Number] = _current(reference));
                }
            }
            else if (obj is PdfArray array)
            {
                foreach (PdfObject item in array)
                {
                    stack.Push(item);
                }
            }
            else if (DictionaryOf(obj) is PdfDictionary d)
            {
                foreach ((_, PdfObject value) in d)
                {
                    stack.Push(value);
                }
            }
        }
        return found;
    }

    /// <summary>Whether an object is a form, a tiling pattern or a Type 3 font.</summary>
    private bool Draws(PdfObject obj)
    {
        if (DictionaryOf(obj) is not PdfDictionary d)
        {
            return false;
        }
        PdfObject subtype = _current(d.Get("Subtype"));
        return obj is PdfStream
            ? d.ContainsKey("Resources") || subtype.Equals(new PdfName("Form"))
                || _current(d.Get("PatternType")).Equals(new PdfInteger(1))
            : subtype.Equals(new PdfName("Type3"));
    }

    /// <summary>What a content stream, a page or a Type 3 font has as resources; null if it has none.</summary>
    private PdfObject? ResourcesOf(int number, PdfObject obj)
    {
        PdfDictionary? d = DictionaryOf(obj);
        for (int i = 0; i < MaxInheritDepth && d is not null; i++)
        {
            if (d.ContainsKey("Resources"))
            {
                return _current(d.Get("Resources"));
            }
            if (!_pages.Contains(number) || d.Get("Parent") is not PdfReference parent)
            {
                break;
            }
            d = _current(parent) as PdfDictionary;
        }
        return null;
    }

    /// <summary>Notes the names that the content of <paramref name="obj"/> uses.</summary>
    private void Note(PdfObject obj, IReadOnlyList<Entries> all)
    {
        if (all.Count == 0)
        {
            return;
        }
        PdfObject content = obj is PdfDictionary d
            ? _current(d.Get(d.ContainsKey("CharProcs") ? "CharProcs" : "Contents")) : obj;
        List<Entries> lists = all.Where(list => !list.Read.Contains(content)).ToList();
        IEnumerable<PdfObject> items = content is PdfDictionary procedures ? procedures.Select(e => e.Value)
            : content as PdfArray ?? (IEnumerable<PdfObject>)new[] { content };
        foreach (PdfObject item in items)
        {
            if (_current(item) is not PdfStream stream)
            {
                continue;
            }
            foreach (Entries list in lists)
            {
                Count(1);
                if (list.Read.Add(stream))
                {
                    HashSet<string> found = NamesIn(stream) ?? list.Held;
                    Count(Math.Min(found.Count, list.Held.Count));
                    (HashSet<string> few, HashSet<string> many) =
                        found.Count < list.Held.Count ? (found, list.Held) : (list.Held, found);
                    list.Used.UnionWith(few.Where(many.Contains));
                }
            }
        }
        foreach (Entries list in lists)
        {
            list.Read.Add(content);
        }
    }

    private void Count(int more)
    {
        _lookups += more;
        if (_lookups > MaxLookups)
        {
            throw new PdfSyntaxException(
                $"it takes more than {MaxLookups} lookups to find what still uses the redacted resources");
        }
    }

    /// <summary>
    /// Which of the names in question a content stream has, if only in a string; null if it cannot be read.
    /// </summary>
    private HashSet<string>? NamesIn(PdfStream stream)
    {
        if (!_read.TryGetValue(stream, out HashSet<string>? found))
        {
            try
            {
                found = NamesIn(_reader.DecodeStream(stream));
            }
            catch (PdfException)
            {
                found = null;
            }
            _read[stream] = found;
        }
        return found;
    }

    private HashSet<string> NamesIn(byte[] data)
    {
        var found = new HashSet<string>();
        var raw = new List<byte>();
        for (int i = 0; i < data.Length; i++)
        {
            if (data[i] != '/')
            {
                continue;
            }
            raw.Clear();
            for (; i + 1 < data.Length && !"\0\t\n\f\r ()<>[]{}/%".Contains((char)data[i + 1]); i++)
            {
                byte value = data[i + 1];
                if (value == '#' && i + 3 < data.Length && char.IsAsciiHexDigit((char)data[i + 2])
                    && char.IsAsciiHexDigit((char)data[i + 3]))
                {
                    value = Convert.ToByte($"{(char)data[i + 2]}{(char)data[i + 3]}", 16);
                    i += 2;
                }
                if (value != 0)
                {
                    raw.Add(value);
                }
            }
            string name = Parser.DecodeName(raw.ToArray());
            if (_names.Contains(name))
            {
                found.Add(name);
            }
        }
        return found;
    }

    /// <summary>Takes resources that no page inherits off the page tree.</summary>
    private void DropInherited()
    {
        var above = new SortedSet<int>(); // the nodes above the pages
        var walked = new HashSet<int>(); // those up to the first with resources
        var used = new HashSet<int>();
        IReadOnlyList<PdfDictionary> all = _reader.Pages;
        IReadOnlyList<PdfReference?> references = _reader.PageReferences;
        for (int i = 0; i < all.Count; i++)
        {
            PdfObject page = references[i] is PdfReference own ? _current(own) : all[i];
            foreach (bool inherits in new[] { false, true })
            {
                PdfObject node = page;
                ISet<int> seen = inherits ? walked : above;
                while (node is PdfDictionary d && !(inherits && d.ContainsKey("Resources"))
                    && d.Get("Parent") is PdfReference parent && seen.Add(parent.Number))
                {
                    node = _current(parent);
                    if (inherits && node is PdfDictionary p && p.ContainsKey("Resources"))
                    {
                        used.Add(parent.Number);
                    }
                }
            }
        }
        foreach (int number in above.Where(n => !used.Contains(n) && !_pages.Contains(n)))
        {
            if (_current(new PdfReference(number)) is PdfDictionary node && node.ContainsKey("Resources"))
            {
                PdfDictionary copy = Copy(node);
                copy.Remove("Resources");
                _put(number, copy);
            }
        }
    }
}
