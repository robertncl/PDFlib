namespace PdfLib;

/// <summary>
/// Builds a document from pages of other documents: merging and splitting.
/// </summary>
/// <remarks>
/// Each page is copied with everything it uses: its content streams, fonts, images, annotations
/// and the attributes it inherits from the source page tree. An object shared by several copied
/// pages of one source (a font, an image) is copied once. Links from a copied page to another
/// copied page are kept; links to pages left out become null. Bookmarks are kept: the entries
/// that open a copied page, and those above them, point to the copies. Form fields are kept with the
/// pages they are on, and so is the structure tree of a tagged source: the elements with content on them.
/// The layers that the pages use keep their settings: whether each is hidden, say.
/// Links by name get the page itself, since named destinations are not copied; nor are other
/// document-level features, such as attachments. Pages of an encrypted source are copied decrypted; call <see cref="Encrypt"/> to encrypt the result.
/// <code>
/// var output = new Assembler();
/// output.AddPages(PdfReader.Open("a.pdf"));          // every page
/// output.AddPages(PdfReader.Open("b.pdf"), 2, 0);    // third page, then first
/// output.Save("combined.pdf");
/// </code>
/// </remarks>
public sealed class Assembler
{
    private readonly string _version;
    private readonly List<(PdfReader Reader, int Index, bool Forms)> _pages = new();
    // Each AddPages call that keeps bookmarks: its reader, its first page's position, its pages.
    private readonly List<(PdfReader Reader, int First, int[] Indexes)> _outlines = new();
    // Each AddPages call that keeps tags: its first page's position, and that after its last.
    private readonly List<(int First, int End)> _tagged = new();
    private (string User, string? Owner, Permission Permissions)? _encryption;
    private List<OutlineItem> _splitOutline = new(); // bookmarks that Split worked out for this part

    /// <summary>Makes an empty assembler that writes the given PDF version.</summary>
    public Assembler(string version = "1.7")
    {
        _ = new PdfWriter(version); // validates the version
        _version = version;
    }

    /// <summary>The number of pages added so far.</summary>
    public int PageCount => _pages.Count;

    /// <summary>Compresses streams that have no filter with FlateDecode; see <see cref="PdfWriter.Compress"/>.</summary>
    public bool Compress { get; set; }

    private bool _objectStreams;

    /// <summary>Uses object streams and a cross-reference stream; see <see cref="PdfWriter.ObjectStreams"/>.</summary>
    /// <exception cref="ArgumentException">Set for a version older than 1.5.</exception>
    public bool ObjectStreams
    {
        get => _objectStreams;
        set
        {
            if (value)
            {
                PdfWriter.CheckObjectStreams(_version);
            }
            _objectStreams = value;
        }
    }

    /// <summary>Appends every page of <paramref name="reader"/>, in order, with its bookmarks.</summary>
    public void AddPages(PdfReader reader) => AddPages(reader, bookmarks: true);

    /// <summary>Appends every page of <paramref name="reader"/>, in order; see <see cref="AddPages(PdfReader, int[], bool, bool, bool)"/>.</summary>
    public void AddPages(PdfReader reader, bool bookmarks, bool forms = true, bool tags = true) =>
        AddPages(reader, Enumerable.Range(0, CheckedCount(reader)).ToArray(), bookmarks, forms, tags);

    /// <summary>Appends pages of <paramref name="reader"/> by zero-based index, with their bookmarks. A page may be added more than once.</summary>
    public void AddPages(PdfReader reader, params int[] indexes) => AddPages(reader, indexes, true);

    /// <summary>
    /// Appends pages of <paramref name="reader"/> by zero-based index. With
    /// <paramref name="bookmarks"/>, the reader's bookmarks for these pages are added to the
    /// result's: those that open one of them, pointing to its first copy here, and those above
    /// them (which open their first entry's page if their own page is left out). A bookmark's view becomes the top
    /// of its page at the height it gave, or the whole page.
    /// </summary>
    /// <remarks>
    /// With <paramref name="forms"/>, the form fields on these pages stay fields, each with the widgets it has
    /// on them. One at the top of the form that is called as a field of another reader's gets a new name:
    /// <c>name_2</c>, <c>name_3</c> and so on. A signed signature field is shown, but is no field any more: its
    /// signature is of the source file. Without <paramref name="forms"/>, all of the fields are only shown.
    /// <para>With <paramref name="tags"/>, the structure tree of a tagged reader is kept: its elements with content
    /// on these pages, and those above them. One that has content on other pages too is kept without
    /// its title, texts and attached files, a table's summary and user properties, as they can say what is there.
    /// The elements of each call come after those of the call before it. A type, attribute class or ID that another
    /// reader has for something else gets a new name, as fields do. The result says that it is tagged
    /// (<c>MarkInfo</c>) if all of its pages come with tags.</para>
    /// </remarks>
    public void AddPages(PdfReader reader, int[] indexes, bool bookmarks, bool forms = true, bool tags = true)
    {
        int count = CheckedCount(reader);
        foreach (int index in indexes)
        {
            if (index < 0 || index >= count)
            {
                throw new ArgumentOutOfRangeException(nameof(indexes),
                    $"page index {index} is out of range for a document of {count} pages");
            }
        }
        if (bookmarks && indexes.Length > 0)
        {
            _outlines.Add((reader, _pages.Count, (int[])indexes.Clone()));
        }
        if (tags && indexes.Length > 0)
        {
            _tagged.Add((_pages.Count, _pages.Count + indexes.Length));
        }
        foreach (int index in indexes)
        {
            _pages.Add((reader, index, forms));
        }
    }

    /// <summary>The result's bookmarks: for each AddPages call, its reader's bookmarks renumbered to positions in the result.</summary>
    private List<OutlineItem> Outline()
    {
        var read = new Dictionary<PdfReader, List<OutlineItem>>(ReferenceEqualityComparer.Instance);
        var output = new List<OutlineItem>(_splitOutline);
        foreach (var (reader, first, indexes) in _outlines)
        {
            if (!read.TryGetValue(reader, out var items))
            {
                read[reader] = items = reader.GetOutline();
            }
            var position = new Dictionary<int, int>();
            for (int offset = 0; offset < indexes.Length; offset++)
            {
                position.TryAdd(indexes[offset], first + offset);
            }
            output.AddRange(Renumber(items, position));
        }
        return output;
    }

    /// <summary>
    /// Copies of the items that open a page in <paramref name="position"/>, or have such an item
    /// below them, with pages renumbered; done without recursion, so deep outlines cannot
    /// overflow the stack.
    /// </summary>
    internal static List<OutlineItem> Renumber(List<OutlineItem> items, Dictionary<int, int> position)
    {
        var kept = new Dictionary<OutlineItem, OutlineItem>(ReferenceEqualityComparer.Instance);
        var stack = new Stack<(OutlineItem Item, bool Done)>();
        for (int i = items.Count - 1; i >= 0; i--)
        {
            stack.Push((items[i], false));
        }
        while (stack.Count > 0)
        {
            var (item, done) = stack.Pop();
            if (!done)
            {
                stack.Push((item, true));
                for (int i = item.Children.Count - 1; i >= 0; i--)
                {
                    stack.Push((item.Children[i], false));
                }
                continue;
            }
            var children = item.Children.Where(kept.ContainsKey).Select(c => kept[c]).ToList();
            int? page = item.Page is int p && position.TryGetValue(p, out int at) ? at : null;
            if (page is not null)
            {
                kept[item] = new OutlineItem(item.Title, page, item.Top, item.Open, children);
            }
            else if (children.Count > 0)
            {
                // Its own page is left out: it opens its first entry's page instead (whole page).
                kept[item] = new OutlineItem(item.Title, children[0].Page, null, item.Open, children);
            }
        }
        return items.Where(kept.ContainsKey).Select(i => kept[i]).ToList();
    }

    private static int CheckedCount(PdfReader reader) => reader.Pages.Count;

    /// <summary>
    /// Encrypts the file when it is written, with AES-256; see <see cref="PdfWriter.Encrypt"/>.
    /// New keys are made each time it is written.
    /// </summary>
    public void Encrypt(string userPassword = "", string? ownerPassword = null, Permission permissions = Permission.All)
    {
        _encryption = (userPassword ?? "", ownerPassword, permissions);
    }

    /// <summary>
    /// Writes the document. Objects are numbered in a fixed order: the page tree root, the pages,
    /// then the form fields that have kids, then each page's objects in the order the copy reaches them,
    /// then the rest of the form, the structure tree, the layers above those of the pages, the catalog and info.
    /// </summary>
    public byte[] ToBytes(DocumentInfo? info = null)
    {
        if (_pages.Count == 0)
        {
            throw new InvalidOperationException("a document needs at least one page");
        }
        var writer = new PdfWriter(_version, Compress, ObjectStreams);
        Forms.Objects objects = Forms.Objects.Of(writer);
        PdfReference rootPages = writer.Reserve();
        var targets = new List<PdfReference>();
        for (int i = 0; i < _pages.Count; i++)
        {
            targets.Add(writer.Reserve());
        }
        var sources = new Dictionary<PdfReader, (PageCopier Copier, IReadOnlyList<PdfReader.PageEntry> Tree,
            List<(PdfDictionary Page, bool Forms)> Pages)>(ReferenceEqualityComparer.Instance);
        var readers = new List<PdfReader>(); // in the order of their first pages
        for (int i = 0; i < _pages.Count; i++)
        {
            var (reader, index, forms) = _pages[i];
            if (!sources.TryGetValue(reader, out var source))
            {
                source = (new PageCopier(reader, objects), reader.WalkPages(), new());
                sources[reader] = source;
                readers.Add(reader);
            }
            source.Copier.RegisterPage(source.Tree[index].Reference, targets[i]);
            source.Pages.Add((source.Tree[index].Page, forms));
        }
        var form = new MergedForm(objects);
        foreach (PdfReader reader in readers)
        {
            var source = sources[reader];
            if (source.Pages.Exists(p => p.Forms))
            {
                form.Add(reader, source.Copier, source.Pages);
            }
        }
        var tags = new MergedTags(objects);
        foreach (var (first, end) in _tagged)
        {
            PdfReader reader = _pages[first].Reader;
            var added = new List<(int Index, int Number, PdfReference Copy)>();
            for (int i = first; i < end; i++)
            {
                if (sources[reader].Tree[_pages[i].Index].Reference is { } page)
                {
                    added.Add((_pages[i].Index, page.Number, targets[i]));
                }
            }
            tags.Add(reader, sources[reader].Copier, added);
        }
        for (int i = 0; i < _pages.Count; i++)
        {
            var (reader, index, _) = _pages[i];
            var source = sources[reader];
            source.Copier.CopyPage(source.Tree[index].Page, targets[i], rootPages, tags.PageKey(targets[i]));
        }
        writer.Set(rootPages, new PdfDictionary()
            .Set("Type", new PdfName("Pages"))
            .Set("Kids", new PdfArray(targets))
            .Set("Count", targets.Count));
        var catalogDict = new PdfDictionary()
            .Set("Type", new PdfName("Catalog"))
            .Set("Pages", rootPages);
        List<OutlineItem> outline = Outline();
        if (outline.Count > 0)
        {
            catalogDict.Set("Outlines", Document.WriteOutline<OutlineItem>(writer, outline, i => i.Title, i => i.Open,
                i => i.Children, i => i.Page is int p ? Document.Destination(targets[p], i.Top) : null));
            catalogDict.Set("PageMode", new PdfName("UseOutlines"));
        }
        if (form.Write() is { } formReference)
        {
            catalogDict.Set("AcroForm", formReference);
        }
        tags.Write(targets.Count, catalogDict);
        if (LayerCopier.Copied(readers.Select(reader => sources[reader].Copier), LayerTree.View) is { } layers)
        {
            catalogDict.Set("OCProperties", layers.Properties());
        }
        PdfReference catalog = writer.Add(catalogDict);
        PdfDictionary? infoDict = info?.ToDictionary();
        PdfReference? infoRef = infoDict is null ? null : writer.Add(infoDict);
        if (_encryption is var (user, owner, permissions))
        {
            writer.Encrypt(user, owner, permissions);
        }
        return writer.ToBytes(catalog, infoRef);
    }

    /// <summary>Writes the document to a file.</summary>
    public void Save(string path, DocumentInfo? info = null) => File.WriteAllBytes(path, ToBytes(info));

    /// <summary>Returns one document holding every page of <paramref name="readers"/>, in order.</summary>
    public static byte[] Merge(IEnumerable<PdfReader> readers, DocumentInfo? info = null, bool compress = false,
        bool objectStreams = false)
    {
        var output = new Assembler { Compress = compress, ObjectStreams = objectStreams };
        foreach (PdfReader reader in readers)
        {
            output.AddPages(reader);
        }
        return output.ToBytes(info);
    }

    /// <summary>Returns <paramref name="reader"/>'s pages as documents of <paramref name="size"/> pages each (the last may have fewer).</summary>
    public static List<byte[]> Split(PdfReader reader, int size = 1, bool compress = false, bool objectStreams = false)
    {
        if (size < 1)
        {
            throw new ArgumentOutOfRangeException(nameof(size), "size must be at least 1");
        }
        int count = reader.Pages.Count;
        List<List<OutlineItem>> outlines = SplitOutline(reader.GetOutline(), count, size);
        var parts = new List<byte[]>();
        for (int start = 0; start < count; start += size)
        {
            var output = new Assembler { Compress = compress, ObjectStreams = objectStreams };
            output.AddPages(reader, Enumerable.Range(start, Math.Min(size, count - start)).ToArray(), false);
            output._splitOutline = outlines[start / size];
            parts.Add(output.ToBytes());
        }
        return parts;
    }

    /// <summary>
    /// The bookmarks of each part of <see cref="Split"/>, as <c>Renumber</c> gives them for the
    /// part's pages, found in one walk of the tree: renumbering the whole tree for every part
    /// would take time proportional to parts times bookmarks.
    /// </summary>
    private static List<List<OutlineItem>> SplitOutline(List<OutlineItem> items, int count, int size)
    {
        // In post-order: for each item, its copy in each part that keeps it, by part.
        var kept = new Dictionary<OutlineItem, Dictionary<int, OutlineItem>>(ReferenceEqualityComparer.Instance);
        var stack = new Stack<(OutlineItem Item, bool Done)>();
        for (int i = items.Count - 1; i >= 0; i--)
        {
            stack.Push((items[i], false));
        }
        while (stack.Count > 0)
        {
            var (item, done) = stack.Pop();
            if (!done)
            {
                stack.Push((item, true));
                for (int i = item.Children.Count - 1; i >= 0; i--)
                {
                    stack.Push((item.Children[i], false));
                }
                continue;
            }
            var children = new Dictionary<int, List<OutlineItem>>();
            foreach (OutlineItem child in item.Children)
            {
                foreach (var (part, copy) in kept[child])
                {
                    if (!children.TryGetValue(part, out var list))
                    {
                        children[part] = list = new List<OutlineItem>();
                    }
                    list.Add(copy);
                }
            }
            int? own = item.Page is int page && page >= 0 && page < count ? page / size : null;
            var copies = new Dictionary<int, OutlineItem>();
            if (own is int ownPart)
            {
                copies[ownPart] = new OutlineItem(item.Title, item.Page - ownPart * size, item.Top, item.Open,
                    children.TryGetValue(ownPart, out var below) ? below : new List<OutlineItem>());
            }
            foreach (var (part, below) in children)
            {
                if (part != own)
                {
                    // Its own page is in another part: here it opens its first entry's page (whole page).
                    copies[part] = new OutlineItem(item.Title, below[0].Page, null, item.Open, below);
                }
            }
            kept[item] = copies;
        }
        var parts = new List<List<OutlineItem>>();
        for (int start = 0; start < count; start += size)
        {
            parts.Add(new List<OutlineItem>());
        }
        foreach (OutlineItem item in items)
        {
            foreach (var (part, copy) in kept[item])
            {
                parts[part].Add(copy);
            }
        }
        return parts;
    }
}
