namespace PdfLib;

/// <summary>
/// Copies pages of other documents that an <see cref="Editor"/> puts into its own, as <see cref="Assembler"/> copies them.
/// What comes with them joins what the document has: form fields its form (ISO 32000-1:2008, 12.7), structure elements its
/// structure tree (14.7), bookmarks its outline (12.3.3) and the settings of layers its configuration for them (8.11.4.3).
/// Names that the document uses for something else are changed in the copies.
/// </summary>
internal sealed class Inserter
{
    /// <summary>What one call of <see cref="Editor.InsertPages"/> asks for.</summary>
    internal sealed class Insertion
    {
        internal Insertion(PdfReader reader, bool bookmarks, bool forms, bool tags)
        {
            Reader = reader;
            Bookmarks = bookmarks;
            Forms = forms;
            Tags = tags;
        }

        internal PdfReader Reader { get; }

        internal bool Bookmarks { get; }

        internal bool Forms { get; }

        internal bool Tags { get; }

        internal Insertion Flattened() => new(Reader, Bookmarks, false, Tags) { IsFlattened = true };

        internal bool IsFlattened { get; private init; }
    }

    /// <summary>A page to copy: its place in the document, its reference there, and its index in its own document.</summary>
    internal sealed record Copied(int Place, PdfReference Target, Insertion Insertion, int Index);

    private readonly PdfReader _reader;
    private readonly List<Copied> _pages;
    private readonly Dictionary<int, int> _kept;
    private readonly StructureEdit.Output _output;
    private readonly Dictionary<PdfReader, PageCopier> _copiers = new(ReferenceEqualityComparer.Instance);
    private MergedTags? _tags;

    /// <summary>
    /// <paramref name="pages"/> are in the order of the document that <paramref name="reader"/> reads, and
    /// <paramref name="kept"/> are the pages it keeps: the index of each in the file, with its place.
    /// </summary>
    internal Inserter(PdfReader reader, List<Copied> pages, Dictionary<int, int> kept, StructureEdit.Output output)
    {
        _reader = reader;
        _pages = pages;
        _kept = kept;
        _output = output;
    }

    /// <summary>What the inserted fields add to the form dictionary, if there are any.</summary>
    internal PdfDictionary? Form { get; private set; }

    /// <summary>The inserted structure elements, if there are any.</summary>
    internal MergedTags? Tags => _tags is { Parts.Count: > 0 } ? _tags : null;

    /// <summary>
    /// Copies the pages and their fields, and says which elements go with them. <paramref name="names"/> are those of the
    /// fields that the edit adds, and <paramref name="firstKey"/> gives the first key its parent tree does not use.
    /// </summary>
    internal void CopyPages(IEnumerable<string> names, Func<int> firstKey)
    {
        Dictionary<PdfReader, PageCopier> copiers = _copiers;
        foreach (var (_, target, insertion, index) in _pages)
        {
            if (!copiers.TryGetValue(insertion.Reader, out PageCopier? copier))
            {
                copiers[insertion.Reader] = copier = new PageCopier(insertion.Reader, _output)
                {
                    Looks = insertion.IsFlattened ? new FieldLooks(insertion.Reader, _output.Add) : null,
                };
            }
            copier.RegisterPage(insertion.Reader.WalkPages()[index].Reference, target);
        }
        if (copiers.TryGetValue(_reader, out PageCopier? own))
        {
            own.Within = true;
            foreach (int index in _kept.Keys) // links on the copies go to the pages that are there
            {
                if (_reader.WalkPages()[index].Reference is { } page)
                {
                    own.RegisterPage(page, page);
                }
            }
        }
        var form = new MergedForm(_output);
        foreach (var group in _pages.GroupBy(page => page.Insertion.Reader).Where(g => g.Any(page => page.Insertion.Forms)))
        {
            if (form.IsEmpty)
            {
                form.Join(_reader.FormTree, names);
            }
            IReadOnlyList<PdfReader.PageEntry> all = group.Key.WalkPages();
            form.Add(group.Key, copiers[group.Key], group.Select(page => (all[page.Index].Page, page.Insertion.Forms)).ToList());
        }
        List<IGrouping<Insertion, Copied>> calls = _pages.Where(page => page.Insertion.Tags
            && page.Insertion.Reader.WalkPages()[page.Index].Reference is not null).GroupBy(page => page.Insertion).ToList();
        if (calls.Count > 0 && _reader.Resolve(_reader.Catalog.Get("StructTreeRoot")) is PdfDictionary)
        {
            if (_reader.TagTree.IsUnreadable)
            {
                throw new PdfSyntaxException("the structure tree cannot be read, so nothing can be added to it: "
                    + "insert the pages without their tags");
            }
            _tags = new MergedTags(_output);
            _tags.Join(_reader.TagTree, firstKey());
            foreach (var call in calls)
            {
                PdfReader source = call.Key.Reader;
                _tags.Add(source, copiers[source], call.Select(
                    page => (page.Index, source.WalkPages()[page.Index].Reference!.Number, page.Target)).ToList());
            }
        }
        foreach (var (_, target, insertion, index) in _pages)
        {
            copiers[insertion.Reader].CopyPage(insertion.Reader.WalkPages()[index].Page, target, null, _tags?.PageKey(target));
            var copy = (PdfDictionary)_output.Current(target);
            if (!copy.ContainsKey("Resources"))
            {
                copy.Set("Resources", new PdfDictionary()); // none, whatever the pages of this document inherit
            }
        }
        Form = form.WriteFields();
    }

    /// <summary>What the layers that were copied need in the document's configuration, when all else is copied; or null.</summary>
    internal LayerSettings? Layers() => LayerCopier.Copied(
        _pages.GroupBy(page => page.Insertion.Reader).Select(group => _copiers[group.Key]), _reader.LayerTree.ConfigIntents);

    /// <summary>Adds what the inserted fields need to a form dictionary, beside the fields themselves.</summary>
    internal void JoinForm(PdfDictionary form)
    {
        if (Form!.Get("DR") is PdfDictionary added)
        {
            PdfDictionary resources = _output.Current(form.Get("DR")) is PdfDictionary r ? Forms.Copy(r) : new PdfDictionary();
            PdfDictionary fonts = _output.Current(resources.Get("Font")) is PdfDictionary f ? Forms.Copy(f) : new PdfDictionary();
            foreach (var (name, font) in (PdfDictionary)added.Get("Font")!)
            {
                fonts.Set(name, font);
            }
            form.Set("DR", resources.Set("Font", fonts));
        }
        if (Form.Get("CO") is PdfArray order)
        {
            IEnumerable<PdfObject> old = _output.Current(form.Get("CO")) as PdfArray ?? new PdfArray();
            form.Set("CO", new PdfArray(old.Concat(order)));
        }
        if (Form.Get("NeedAppearances") is { } needed)
        {
            form.Set("NeedAppearances", needed);
        }
        if (Form.ContainsKey("SigFlags"))
        {
            form.Set("SigFlags", new PdfInteger((_output.Current(form.Get("SigFlags")) is PdfInteger flags ? flags.Value : 0) | 1));
        }
    }

    /// <summary>As <see cref="MergedTags.WriteInto"/>, for the inserted elements.</summary>
    internal List<(int? Page, PdfReference Element)> WriteTags(TreeEdit edit, PdfArray nums) => _tags!.WriteInto(
        edit, _reader.TagTree.Language, _pages.ToDictionary(page => page.Target.Number, page => page.Place), nums);

    /// <summary>
    /// Adds the bookmarks of the inserted pages, those of each call together: after the last bookmark at the top of the
    /// outline that opens a page before them, or before all.
    /// </summary>
    internal void WriteOutline(PdfReference catalogRef)
    {
        var read = new Dictionary<PdfReader, List<OutlineItem>>(ReferenceEqualityComparer.Instance);
        var groups = new List<(int Place, List<OutlineItem> Items)>();
        foreach (var call in _pages.Where(page => page.Insertion.Bookmarks).GroupBy(page => page.Insertion))
        {
            var places = new Dictionary<int, int>(); // the first copy of each page
            foreach (Copied page in call)
            {
                places.TryAdd(page.Index, page.Place);
            }
            PdfReader source = call.Key.Reader;
            if (!read.TryGetValue(source, out List<OutlineItem>? all))
            {
                read[source] = all = source.GetOutline().ToList();
            }
            List<OutlineItem> items = Assembler.Renumber(all, places);
            if (items.Count > 0)
            {
                groups.Add((places.Values.Min(), items));
            }
        }
        if (groups.Count == 0)
        {
            return;
        }
        var catalog = (PdfDictionary)_output.Current(catalogRef);
        PdfObject? entry = catalog.Get("Outlines");
        var old = _output.Current(entry) as PdfDictionary;
        PdfDictionary root = old is not null ? Forms.Copy(old) : new PdfDictionary().Set("Type", new PdfName("Outlines"));
        PdfReference rootRef;
        if (entry is PdfReference reference && old is not null)
        {
            rootRef = reference;
        }
        else
        {
            rootRef = _output.Reserve();
            _output.Put(catalogRef, Forms.Copy(catalog).Set("Outlines", rootRef));
        }
        var (existing, starts) = TopBookmarks(root);
        var targets = _pages.ToDictionary(page => page.Place, page => page.Target);
        long shown = 0;
        // How many bookmarks at the top come before each group.
        foreach (var gap in groups.OrderBy(group => group.Place).GroupBy(group => CountUpTo(starts, group.Place)))
        {
            PdfReference? before = gap.Key > 0 ? existing[gap.Key - 1] : null;
            PdfReference? after = gap.Key < existing.Count ? existing[gap.Key] : null;
            List<OutlineItem> items = gap.SelectMany(group => group.Items).ToList();
            var (refs, count) = Document.WriteOutlineItems<OutlineItem>(_output, items, i => i.Title, i => i.Open,
                i => i.Children, i => Document.Destination(targets[i.Page!.Value], i.Top), rootRef, before, after);
            shown += count;
            if (before is not null)
            {
                _output.Put(before, Forms.Copy((PdfDictionary)_output.Current(before)).Set("Next", refs[0]));
            }
            else
            {
                root.Set("First", refs[0]);
            }
            if (after is not null)
            {
                _output.Put(after, Forms.Copy((PdfDictionary)_output.Current(after)).Set("Prev", refs[^1]));
            }
            else
            {
                root.Set("Last", refs[^1]);
            }
        }
        long number = _output.Current(root.Get("Count")) is PdfInteger { Value: > 0 and <= int.MaxValue } n ? n.Value : existing.Count;
        root.Set("Count", new PdfInteger(shown + number));
        _output.Put(rootRef, root);
    }

    /// <summary>How many of the ascending <paramref name="values"/> are not above <paramref name="limit"/>.</summary>
    private static int CountUpTo(List<int> values, int limit)
    {
        int count = 0, end = values.Count;
        while (count < end)
        {
            int middle = (count + end) / 2;
            if (values[middle] <= limit)
            {
                count = middle + 1;
            }
            else
            {
                end = middle;
            }
        }
        return count;
    }

    /// <summary>
    /// The bookmarks at the top of the outline, and for each the last place of a page that it or one before it opens (-1 if
    /// there is none).
    /// </summary>
    private (List<PdfReference> Found, List<int> Last) TopBookmarks(PdfDictionary root)
    {
        var found = new List<PdfReference>();
        var last = new List<int>();
        var destinations = new OutlineReader(_reader);
        var seen = new HashSet<int>();
        PdfObject? item = root.Get("First");
        while (item is PdfReference reference && !seen.Contains(reference.Number) && found.Count < OutlineReader.MaxItems
            && _output.Current(reference) is PdfDictionary d)
        {
            seen.Add(reference.Number);
            int place = destinations.Destination(d).Page is int page && _kept.TryGetValue(page, out int at) ? at : -1;
            found.Add(reference);
            last.Add(last.Count > 0 ? Math.Max(place, last[^1]) : place);
            item = d.Get("Next");
        }
        return (found, last);
    }
}
