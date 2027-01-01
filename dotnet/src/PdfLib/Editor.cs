using System.Text;

namespace PdfLib;

/// <summary>
/// A page of a document being edited with an <see cref="Editor"/>. The <c>Draw</c> methods draw
/// over the page's content and <see cref="Under"/> draws beneath it, in the page's default
/// coordinates (points from the lower left corner of the media box's coordinate system, before
/// any rotation).
/// </summary>
public sealed class EditPage : Page
{
    /// <summary>What is drawn here goes under the page's content. Links, annotations and fields go to the page.</summary>
    private sealed class UnderLayer : Page
    {
        private readonly EditPage _page;

        internal UnderLayer(EditPage page) : base(page.Owner, page.Width, page.Height)
        {
            _page = page;
        }

        internal override double[] Area() => _page.Box.ToArray();

        /// <summary>Links, annotations and fields go on the page, in the layer open here.</summary>
        internal override Page AnnotationPage => _page;
    }

    private readonly double[] _box;
    private readonly UnderLayer _under;

    private readonly Editor _editor;

    internal EditPage(Editor editor, int? source, PdfReference reference, PdfDictionary dictionary, double[] box, int rotation)
        : base(editor, box[2] - box[0], box[3] - box[1])
    {
        _editor = editor;
        Source = source;
        Reference = reference;
        Dictionary = dictionary;
        _box = box;
        _rotation = rotation;
        _under = new UnderLayer(this);
    }

    /// <summary>Where the page is in the document now, from zero.</summary>
    /// <exception cref="InvalidOperationException">The page was deleted.</exception>
    public int Index => _editor.Position(this);

    /// <summary>The page's index in the file, or null for a new page.</summary>
    internal int? Source { get; }

    /// <summary>The media box: lower left x and y, upper right x and y.</summary>
    public IReadOnlyList<double> Box => _box;

    internal override double[] Area() => _box.ToArray();

    /// <summary>Draws under the page's content.</summary>
    public Page Under => _under;

    private int _rotation;

    /// <summary>
    /// How far the page is turned clockwise when shown: 0, 90, 180 or 270. Setting it turns the page
    /// to a multiple of 90 degrees.
    /// </summary>
    public override int Rotation
    {
        get => _rotation;
        set
        {
            if (value % 90 != 0)
            {
                throw new ArgumentException("a page turns by a multiple of 90 degrees", nameof(value));
            }
            _rotation = ((value % 360) + 360) % 360;
            RotationChanged = true;
        }
    }

    internal PdfReference Reference { get; set; }

    internal PdfDictionary Dictionary { get; }

    /// <summary>What it was inserted with, if it is a copy.</summary>
    internal Inserter.Insertion? Inserted { get; init; }

    /// <summary>Its index in the document it is a copy from.</summary>
    internal int InsertedIndex { get; init; }

    /// <summary>Whether the file says how big it is.</summary>
    internal bool Measured { get; init; } = true;

    internal bool RotationChanged { get; private set; }

    /// <summary>Turns the page clockwise by a multiple of 90 degrees (negative turns it back).</summary>
    public void Rotate(int degrees)
    {
        if (degrees % 90 != 0)
        {
            throw new ArgumentException("pages turn by multiples of 90 degrees", nameof(degrees));
        }
        _rotation = (((_rotation + degrees) % 360) + 360) % 360;
        RotationChanged = true;
    }

    internal bool Flatten { get; set; } // set by the editor when the page's fields are flattened

    internal bool Signature { get; set; } // set by the editor when a new signature field goes on the page

    internal Structure.Place? SignaturePlace { get; set; } // its place in the structure tree

    internal List<double[]> Redactions { get; } = new();

    internal bool Changed => RotationChanged || Boxes.Count > 0 || Links.Count > 0 || Annotations.Count > 0 || Fields.Count > 0 || Flatten
        || Signature || Content.Data.Length > 0 || _under.Content.Data.Length > 0 || Redactions.Count > 0
        || OnOpen is not null || OnClose is not null;

    /// <summary>
    /// Removes what lies in a rectangle of the page, and paints over it with <paramref name="fill"/>
    /// (black if not given; pass <paramref name="noFill"/> for nothing). The page's text, images and
    /// paths in the area are taken out of the file when it is saved, not just covered: glyphs that
    /// touch the area are taken out and the text after them keeps its place; decodable 8-bit images
    /// have the pixels under the area set to zero and other images under it are removed; subpaths
    /// under the area are removed, except that filled rectangles keep the parts outside it; forms
    /// that reach into it are rewritten as new copies. Annotations in the area are removed; a form
    /// field there is an error (flatten the form first). The document must be saved whole: an
    /// incremental save would keep what was removed.
    /// </summary>
    /// <param name="x">The left edge, in default user space.</param>
    /// <param name="y">The bottom edge.</param>
    /// <param name="width">The width.</param>
    /// <param name="height">The height.</param>
    /// <param name="fill">The color painted over the area; black if null.</param>
    /// <param name="noFill">Paint nothing over the area.</param>
    public void Redact(double x, double y, double width, double height, Paint? fill = null, bool noFill = false)
    {
        if (!double.IsFinite(x) || !double.IsFinite(y) || !double.IsFinite(width) || !double.IsFinite(height))
        {
            throw new ArgumentException("a redaction area needs finite numbers");
        }
        double x0 = Math.Min(x, x + width), x1 = Math.Max(x, x + width);
        double y0 = Math.Min(y, y + height), y1 = Math.Max(y, y + height);
        Redactions.Add(new[] { x0, y0, x1, y1 });
        if (!noFill)
        {
            DrawRect(x0, y0, x1 - x0, y1 - y0, fill: fill ?? Paint.Rgb(0, 0, 0), noStroke: true);
        }
    }
}

/// <summary>
/// Edits an existing document: draws over or under the content of its pages, rotates pages, adds
/// links, changes the document information, and moves, deletes and adds pages, then saves the result
/// whole or as an incremental update.
/// </summary>
/// <remarks>
/// <para>Implemented from ISO 32000-1:2008: incremental updates (7.5.6), page attributes and
/// inheritance (7.7.3.3, 7.7.3.4), form XObjects (8.10), link annotations (12.5.6.5) and
/// interactive forms (12.7): filling fields in and flattening them into the page.</para>
/// <para>What is drawn on a page goes into a form XObject with its own resources, so its font and
/// image names cannot clash with the page's. The page's own content is wrapped in <c>q</c> and
/// <c>Q</c>, so whatever graphics state it leaves behind does not move or color the new drawing.
/// Resources shared with other pages are copied, not changed.</para>
/// </remarks>
public sealed class Editor : IPageOwner
{
    private const int MaxInheritDepth = 64;
    private const int MaxScripts = 1_000_000; // nodes read of the name tree that new ones go in

    private const int Flattened = 50; // what one annotation of a page being flattened counts for
    private static readonly double[] DefaultBox = { 0, 0, 612, 792 }; // US Letter, for a page without a MediaBox

    private IReadOnlyList<PdfReference?> _refs;
    private readonly Dictionary<int, EditPage> _pages = new(); // those opened, by their index in the file
    private readonly List<(int? Source, EditPage? New)> _order; // the pages: new ones, or indexes in the file
    private Dictionary<object, int>? _positions; // in _order, found when first needed
    private readonly List<Font> _fonts = new(); // in order of first use; F1, F2, ...
    private readonly Dictionary<TrueTypeFont, Dictionary<int, string>> _glyphs = new(); // what each TrueType font draws
    private readonly List<Image> _images = new(); // images in order of first use; Im1, Im2, ...
    private Dictionary<string, Forms.Node>? _nodes; // the form's fields by full name, read when first needed
    private readonly List<(string Name, Forms.Fill Fill)> _fills = new(); // values set, in the order first set
    private readonly Dictionary<string, int> _fillOf = new(StringComparer.Ordinal); // the index of each in _fills
    private readonly Forms.Filling _filling;
    private bool _flatten;
    private int? _highestReference; // found when first needed
    private HashSet<string>? _fieldNames;
    private List<string> _fullNames = new(); // of the file's fields, sorted

    /// <summary>Edits the document <paramref name="reader"/> has read.</summary>
    public Editor(PdfReader reader)
    {
        Reader = reader;
        _filling = new Forms.Filling(reader);
        _refs = reader.PageReferences;
        _order = Enumerable.Range(0, _refs.Count).Select(i => ((int?)i, (EditPage?)null)).ToList();
    }

    /// <summary>The reader of the document being edited.</summary>
    public PdfReader Reader { get; }

    /// <summary>The document information: fields set here replace the document's; the others are kept.</summary>
    public DocumentInfo Info { get; } = new();

    /// <summary>The number of pages.</summary>
    public int PageCount => _order.Count;

    private void CheckIndex(int index, int end, string name)
    {
        if (index < 0 || index >= end)
        {
            throw new ArgumentOutOfRangeException(name, $"page index {index} is out of range for a document of {_order.Count} pages");
        }
    }

    internal int Position(EditPage page)
    {
        if (_positions is null)
        {
            _positions = new Dictionary<object, int>();
            for (int i = 0; i < _order.Count; i++)
            {
                _positions[(object?)_order[i].New ?? _order[i].Source!.Value] = i;
            }
        }
        return _positions.TryGetValue(page.Source is int source ? source : page, out int position)
            ? position : throw new InvalidOperationException("the page was deleted");
    }

    /// <summary>The new pages and those of the file that were opened, without the deleted ones, in order.</summary>
    private List<EditPage> Edited() =>
        _order.Select(s => s.New ?? _pages.GetValueOrDefault(s.Source!.Value)).Where(p => p is not null).ToList()!;

    /// <summary>Whether a page gets its object when the document is saved.</summary>
    private bool HasNoObject(EditPage page) => page.Source is not int source || _refs[source] is null;

    /// <summary>The object of a page in the order as it is saved, or null if it gets one from the PageArranger.</summary>
    private PdfReference? ReferenceOf((int? Source, EditPage? New) slot) =>
        (slot.New ?? _pages.GetValueOrDefault(slot.Source!.Value))?.Reference ?? _refs[slot.Source!.Value];

    /// <summary>
    /// Whether one of these pages is no object of its own, or is listed by the page tree again: then each
    /// page becomes an object, so that what is done to one is not done to the others.
    /// </summary>
    private bool SharePages(List<EditPage> edited)
    {
        var shared = new HashSet<PdfDictionary>(Reader.Pages.Where((_, i) => _refs[i] is null), ReferenceEqualityComparer.Instance);
        return edited.Exists(page => page.Source is not null && shared.Contains(page.Dictionary));
    }

    /// <summary>Whether pages were moved, deleted or added.</summary>
    private bool Arranged => _order.Count != _refs.Count || _order.Where((s, i) => s.Source != i).Any();

    /// <summary>
    /// Adds an empty page of the given size (A4 when none is given) before the page at
    /// <paramref name="index"/>, or after the last page if <paramref name="index"/> is
    /// <see cref="PageCount"/>, and returns it, to draw on as on any other.
    /// </summary>
    public EditPage InsertPage(int index, PageSize? size = null)
    {
        PageSize s = size ?? PageSize.A4;
        return InsertPage(index, s.Width, s.Height);
    }

    /// <summary>
    /// Adds an empty page before the page at <paramref name="index"/>, or after the last page if
    /// <paramref name="index"/> is <see cref="PageCount"/>, and returns it, to draw on as on any other.
    /// </summary>
    public EditPage InsertPage(int index, double width, double height)
    {
        CheckIndex(index, _order.Count + 1, nameof(index));
        if (!(width > 0 && double.IsFinite(width) && height > 0 && double.IsFinite(height)))
        {
            throw new ArgumentException("a page needs a width and a height above zero");
        }
        PdfDictionary dictionary = new PdfDictionary()
            .Set("Type", new PdfName("Page"))
            .Set("MediaBox", PdfArray.Of(0, 0, width, height))
            .Set("Resources", new PdfDictionary());
        var page = new EditPage(this, null, new PdfReference(1), dictionary, new[] { 0, 0, width, height }, 0);
        _order.Insert(index, (null, page));
        _positions = null;
        return page;
    }

    /// <summary>
    /// Adds copies of pages of another document before the page at <paramref name="index"/>, or after the last page if
    /// <paramref name="index"/> is <see cref="PageCount"/>: the <paramref name="pages"/> of <paramref name="reader"/>, by
    /// zero-based index, or all of them. They can be changed with <see cref="Page"/> like the others.
    /// <paramref name="reader"/> can be the editor's own: this copies pages, as they are in the file, and the copies share its
    /// images and fonts.
    /// </summary>
    /// <remarks>
    /// They come with what <see cref="Assembler"/> keeps: links between them, the bookmarks that open them, their form
    /// fields (one that is called as another gets a new name, such as <c>name_2</c>) and, if this document is tagged, their
    /// structure elements. <paramref name="bookmarks"/>, <paramref name="forms"/> and <paramref name="tags"/> say which of
    /// these. Fields that come with the pages can be filled in when the document is saved and opened again.
    /// </remarks>
    public void InsertPages(int index, PdfReader reader, IEnumerable<int>? pages = null, bool bookmarks = true, bool forms = true,
        bool tags = true)
    {
        CheckIndex(index, _order.Count + 1, nameof(index));
        IReadOnlyList<PdfDictionary> listed = reader.Pages;
        List<int> indexes = (pages ?? Enumerable.Range(0, listed.Count)).ToList();
        foreach (int i in indexes)
        {
            if (i < 0 || i >= listed.Count)
            {
                throw new ArgumentOutOfRangeException(nameof(pages),
                    $"page index {i} is out of range for a document of {listed.Count} pages");
            }
        }
        var insertion = new Inserter.Insertion(reader, bookmarks, forms, tags);
        _order.InsertRange(index, indexes.Select(i =>
        {
            var (corners, rotation) = Measure(reader, listed[i]);
            return ((int?)null, (EditPage?)new EditPage(this, null, new PdfReference(1), listed[i],
                corners ?? (double[])DefaultBox.Clone(), rotation)
            {
                Inserted = insertion, InsertedIndex = i, Measured = corners is not null,
            });
        }).ToList());
        _positions = null;
    }

    /// <summary>Moves the page at <paramref name="index"/>, so that it is the page at <paramref name="to"/> afterwards.</summary>
    public void MovePage(int index, int to)
    {
        CheckIndex(index, _order.Count, nameof(index));
        CheckIndex(to, _order.Count, nameof(to));
        var slot = _order[index];
        _order.RemoveAt(index);
        _order.Insert(to, slot);
        _positions = null;
    }

    /// <summary>
    /// Deletes the page at <paramref name="index"/>, and what belongs to it: its annotations, its form
    /// fields (a field that is on other pages too stays there), the bookmarks and named destinations
    /// that open it, and its content in the structure tree. Links to it on other pages lead nowhere.
    /// </summary>
    /// <remarks>
    /// Saved whole, the document no longer has the page's content, unless other pages use it too; an
    /// incremental save keeps it in the earlier version of the document that stays in the file.
    /// </remarks>
    public void DeletePage(int index)
    {
        CheckIndex(index, _order.Count, nameof(index));
        CheckDeletable(_order[index]);
        _order.RemoveAt(index);
        _positions = null;
    }

    /// <summary>
    /// Keeps only the pages at <paramref name="indexes"/>, in that order, and deletes the others as
    /// <see cref="DeletePage"/> does.
    /// </summary>
    public void SelectPages(IEnumerable<int> indexes)
    {
        int[] chosen = indexes.ToArray();
        foreach (int index in chosen)
        {
            CheckIndex(index, _order.Count, nameof(indexes));
        }
        var keep = chosen.ToHashSet();
        if (keep.Count < chosen.Length)
        {
            throw new ArgumentException("a page can be selected only once", nameof(indexes));
        }
        for (int i = 0; i < _order.Count; i++)
        {
            if (!keep.Contains(i))
            {
                CheckDeletable(_order[i]);
            }
        }
        var order = chosen.Select(i => _order[i]).ToList();
        _order.Clear();
        _order.AddRange(order);
        _positions = null;
    }

    private void CheckDeletable((int? Source, EditPage? New) slot)
    {
        EditPage? page = slot.New ?? _pages.GetValueOrDefault(slot.Source!.Value);
        if (page is { Signature: true })
        {
            throw new InvalidOperationException("the page has the new signature field, so it cannot be deleted");
        }
        if (page is { Changed: true } && _tags.On)
        {
            throw new InvalidOperationException("the page has new tagged content, so it cannot be deleted in the same edit");
        }
    }

    private readonly Structure.Tags _tags = new(); // what is added; its root is not written itself
    private Dictionary<string, string> _fileRoles = new(); // structure types the document has already

    Structure.Tags IPageOwner.Tags => _tags;

    /// <summary>
    /// Whether what is added goes in the document's structure tree, as in a tagged
    /// <see cref="Document"/>: drawing calls make elements, and <see cref="PdfLib.Page.Mark"/> and
    /// <see cref="Group"/> name them. Off by default. The document must be tagged itself; set this
    /// before changing pages. New elements go after what the tree has of their page.
    /// </summary>
    /// <exception cref="InvalidOperationException">The document is not tagged, or pages were changed already.</exception>
    public bool Tagged
    {
        get => _tags.On;
        set
        {
            if (value && Reader.Resolve(Reader.Catalog.Get("StructTreeRoot")) is not PdfDictionary)
            {
                throw new InvalidOperationException("the document is not tagged: it has no structure tree to add to");
            }
            if (Edited().Exists(p => p.Changed))
            {
                throw new InvalidOperationException("set Tagged before changing pages");
            }
            if (value && !_tags.On)
            {
                _fileRoles = StructureEdit.FileRoles(Reader);
                foreach (var (name, role) in _fileRoles)
                {
                    _tags.Roles.TryAdd(name, role);
                }
            }
            _tags.On = value;
        }
    }

    /// <summary>Lets marks and groups take a structure type of your own; see <see cref="Document.AddRole"/>.</summary>
    public void AddRole(string name, string role) => _tags.AddRole(name, role);

    /// <summary>Opens a structure element that holds the elements made until it is disposed; see <see cref="Document.Group"/>.</summary>
    public StructureGroup Group(string tag, string? alt = null) => _tags.Group(tag, alt);

    /// <summary>A page attribute, from the page or the nearest page tree node that has it (7.7.3.4).</summary>
    internal static PdfObject Inherited(PdfReader reader, PdfDictionary page, string key)
    {
        PdfObject node = page;
        var seen = new HashSet<int>();
        for (int i = 0; i < MaxInheritDepth; i++)
        {
            if (node is not PdfDictionary dict)
            {
                break;
            }
            if (dict.ContainsKey(key))
            {
                return reader.Resolve(dict.Get(key));
            }
            if (dict.Get("Parent") is not PdfReference parent || !seen.Add(parent.Number))
            {
                break;
            }
            node = reader.Resolve(parent);
        }
        return PdfNull.Instance;
    }

    private static double? Number(PdfObject obj) => obj switch
    {
        PdfInteger i => i.Value,
        PdfReal r => r.Value,
        _ => null,
    };

    private static PdfDictionary Copy(PdfDictionary source)
    {
        var copy = new PdfDictionary();
        foreach (var (key, value) in source)
        {
            copy.Set(key, value);
        }
        return copy;
    }

    /// <summary>The page at <paramref name="index"/> (from zero), to draw on, rotate or add links to.</summary>
    public EditPage Page(int index)
    {
        CheckIndex(index, _order.Count, nameof(index));
        if (_order[index].New is { } added)
        {
            return added.Measured ? added : throw new PdfSyntaxException($"page {index} has an empty media box");
        }
        int source = _order[index].Source!.Value;
        if (!_pages.TryGetValue(source, out EditPage? page))
        {
            PdfReference reference = _refs[source] ?? new PdfReference(1); // or the object it gets when saved
            PdfDictionary dictionary = Reader.Pages[source];
            var (corners, rotation) = Measure(Reader, dictionary);
            page = new EditPage(this, source, reference, dictionary,
                corners ?? throw new PdfSyntaxException($"page {index} has an empty media box"), rotation);
            _pages[source] = page;
        }
        return page;
    }

    /// <summary>The corners of a page's media box, or null if it is empty, and how the page is turned.</summary>
    private static (double[]? Corners, int Rotation) Measure(PdfReader reader, PdfDictionary page)
    {
        double[] corners = (double[])DefaultBox.Clone();
        if (Inherited(reader, page, "MediaBox") is PdfArray box && box.Count == 4)
        {
            double?[] values = Enumerable.Range(0, 4).Select(i => Number(reader.Resolve(box[i]))).ToArray();
            if (values.All(v => v is not null))
            {
                corners = new[]
                {
                    Math.Min(values[0]!.Value, values[2]!.Value), Math.Min(values[1]!.Value, values[3]!.Value),
                    Math.Max(values[0]!.Value, values[2]!.Value), Math.Max(values[1]!.Value, values[3]!.Value),
                };
            }
        }
        int rotation = Inherited(reader, page, "Rotate") is PdfInteger r ? (int)(((r.Value % 360) + 360) % 360 / 90 * 90) : 0;
        return (corners[2] > corners[0] && corners[3] > corners[1] ? corners : null, rotation);
    }

    string IPageOwner.FontResource(Font font, string text, IEnumerable<TextLine>? lines) =>
        Font.Use(_fonts, _glyphs, font, text, lines);

    string IPageOwner.ImageResource(Image image)
    {
        int index = _images.FindIndex(i => ReferenceEquals(i, image));
        if (index < 0)
        {
            _images.Add(image);
            index = _images.Count - 1;
        }
        return "Im" + (index + 1);
    }

    // -- form fields ------------------------------------------------------------------------------

    private Dictionary<string, Forms.Node> FieldNodes()
    {
        if (_nodes is null)
        {
            _nodes = new Dictionary<string, Forms.Node>();
            foreach (Forms.Node node in Forms.FieldNodes(Reader))
            {
                _nodes.TryAdd(node.Name, node);
            }
        }
        return _nodes;
    }

    /// <summary>
    /// Fills in a text field or a choice, by its full name as <see cref="PdfReader.GetFields"/>
    /// gives it; for a check box, the name of a state; for a radio group, the value of a button
    /// (<c>"Off"</c> for none). The field gets a new appearance, drawn in the standard font its
    /// default appearance names (Helvetica if it names another font).
    /// <para>An encrypted document stays encrypted, with its own encryption dictionary, file
/// identifier and key, so the same passwords open it (7.6). Opened with the owner password,
/// anything may be changed; opened with the user password, only what its permissions allow (Table
/// 22): drawing, rotating, changing the information and flattening fields need
/// <see cref="Permission.Modify"/>, links and annotations need <see cref="Permission.Annotate"/>,
/// new form fields need both, and filling fields in needs <see cref="Permission.Annotate"/> or
/// <see cref="Permission.FillForms"/>. Otherwise <see cref="PdfPermissionException"/> is thrown.</para>
/// </summary>
    /// <exception cref="ArgumentException">There is no such field, or it cannot take the value.</exception>
    public void SetField(string name, string value) => SetFieldValue(name, value ?? throw new ArgumentNullException(nameof(value)));

    /// <summary>
    /// As <see cref="SetField(string, string)"/>, with the text drawn in <paramref name="font"/>, which
    /// is embedded and becomes the field's font.
    /// </summary>
    public void SetField(string name, string value, TrueTypeFont font) => SetFieldValue(name,
        value ?? throw new ArgumentNullException(nameof(value)), font ?? throw new ArgumentNullException(nameof(font)));

    /// <summary>
    /// Chooses the options of a list box, by its full name: none if <paramref name="values"/> is
    /// empty, and more than one only if the list box takes several. (An empty text chooses none of a
    /// choice's options.) The options are drawn in
    /// <paramref name="font"/> if it is given, which is then embedded.
    /// </summary>
    /// <exception cref="ArgumentException">There is no such field, or it cannot take the values.</exception>
    public void SetField(string name, IEnumerable<string> values, TrueTypeFont? font = null) =>
        SetFieldValue(name, values?.ToList() ?? throw new ArgumentNullException(nameof(values)), font);

    /// <summary>Checks or unchecks a check box, by its full name.</summary>
    public void SetField(string name, bool isChecked) => SetFieldValue(name, isChecked);

    /// <summary>
    /// Fills in the fields that form data has values for, as <see cref="SetField(string, string)"/>
    /// does; those it lists without a value stay as they are. Text is drawn in <paramref name="font"/>
    /// if it is given, which is then embedded.
    /// </summary>
    /// <returns>
    /// The names of those that could not be set: the document has no such field, or it cannot take the value.
    /// </returns>
    public List<string> SetFields(FormData data, TrueTypeFont? font = null)
    {
        var failed = new List<string>();
        foreach (var (name, values) in data.Values)
        {
            if (values.Count == 0)
            {
                continue;
            }
            bool state = FieldNodes().TryGetValue(name, out Forms.Node? node) && node.Kind() is "checkbox" or "radio";
            try
            {
                SetFieldValue(name, values.Count == 1 ? values[0] : values, state ? null : font);
            }
            catch (ArgumentException)
            {
                failed.Add(name);
            }
        }
        return failed;
    }

    private void SetFieldValue(string name, object value, TrueTypeFont? font = null)
    {
        if (!FieldNodes().TryGetValue(name, out Forms.Node? node))
        {
            throw new ArgumentException($"the document has no field named '{name}'");
        }
        Forms.Fill fill = Forms.PlanFill(_filling, node, value, font);
        Forms.RecordText(this, fill.Font, fill.Texts, fill.Typed, fill.Lines);
        if (_fillOf.TryAdd(name, _fills.Count))
        {
            _fills.Add((name, fill));
        }
        else
        {
            _fills[_fillOf[name]] = (name, fill);
        }
    }

    /// <summary>
    /// Draws every form field into its page as it looks now, with the values set by
    /// <see cref="SetField(string, string)"/>, and removes the form: the result can no longer be
    /// filled in. Widgets that are not seen on the screen (hidden, or NoView) are dropped. A field that
    /// has no appearance in the file is drawn from its value, as SetField would draw it, and so are all
    /// texts and choices if the form asks viewers for that (NeedAppearances), since the file may then
    /// show old values. Saving throws an ArgumentException if the standard fonts cannot show such a value.
    /// </summary>
    public void FlattenFields() => _flatten = true;

    private readonly List<Layer> _layers = new();
    private readonly PdfAction.Acting _actions = new();

    /// <summary>What happens when a viewer opens the document, such as going to one of its pages. It is
    /// null if it was not set, whatever the file has.</summary>
    public PdfAction? OpenAction
    {
        get => _actions.Open;
        set => _actions.Open = PdfAction.Check(value, this);
    }

    /// <summary>
    /// Adds a script that viewers which run scripts run when they open the document (12.6.4.16), before the open
    /// action: for functions that the scripts of links and pages use. They run in the order of their names.
    /// It takes the place of a script of the file that has the name.
    /// </summary>
    public void AddScript(string name, string code) => _actions.AddScript(name, code);
    private readonly List<List<Layer>> _radioGroups = new();
    private readonly List<OptionalContent.StateChange> _layerChanges = new(); // existing layers' new states, in order
    // Certificates, OCSP responses and CRLs to add to the DSS.
    private readonly List<byte[]>[] _validation = { new(), new(), new() };

    /// <summary>
    /// Adds a layer to the document, after any it has; draw in it with <see cref="Page.Layer"/>.
    /// The arguments are as for <see cref="Document.AddLayer"/> (<paramref name="parent"/> is a
    /// layer added here). A file older than PDF 1.5 is marked 1.5.
    /// </summary>
    public Layer AddLayer(string name, bool visible = true, bool? printable = null, bool locked = false, Layer? parent = null)
    {
        var layer = new Layer(this, name, visible, printable, locked, parent);
        _layers.Add(layer);
        return layer;
    }

    /// <summary>As <see cref="Document.AddLayerRadioGroup"/>, for layers added here.</summary>
    public void AddLayerRadioGroup(IEnumerable<Layer> layers) => _radioGroups.Add(OptionalContent.CheckRadioGroup(layers, this));

    /// <summary>
    /// Shows or hides, when the document opens, the file's layer <paramref name="index"/> (in the
    /// list <see cref="PdfReader.GetLayers"/> gives). Showing a layer of a radio group hides the
    /// others in it. The default configuration's ON and OFF arrays (8.11.4.3) are changed; a
    /// layer's print setting, if it has one, still applies when printing.
    /// </summary>
    /// <exception cref="ArgumentOutOfRangeException">The file has no such layer.</exception>
    /// <exception cref="ArgumentException">The layer is a direct object, which the configuration cannot refer to.</exception>
    public void SetLayerVisible(int index, bool visible) =>
        _layerChanges.Add(new OptionalContent.StateChange(ExistingLayer(index), false, visible));

    /// <summary>
    /// Stops the user from showing or hiding the file's layer <paramref name="index"/> (in the list
    /// <see cref="PdfReader.GetLayers"/> gives), or lets them again (the configuration's Locked array).
    /// </summary>
    /// <exception cref="ArgumentOutOfRangeException">The file has no such layer.</exception>
    /// <exception cref="ArgumentException">The layer is a direct object.</exception>
    public void SetLayerLocked(int index, bool locked) =>
        _layerChanges.Add(new OptionalContent.StateChange(ExistingLayer(index), true, locked));

    private PdfReference ExistingLayer(int index)
    {
        List<PdfObject> groups = OptionalContent.Groups(Reader);
        if (index < 0 || index >= groups.Count)
        {
            throw new ArgumentOutOfRangeException(nameof(index),
                $"the document has {groups.Count} layers; there is no layer {index}");
        }
        return groups[index] as PdfReference
            ?? throw new ArgumentException("the layer is a direct object, which the configuration cannot refer to",
                nameof(index));
    }

    /// <summary>A signature to make: see <see cref="Sign(PdfLib.Signer, SignatureOptions?)"/>.</summary>
    /// <remarks>Signer is null for a document time stamp.</remarks>
    private sealed record Signing(Signer? Signer, string Name, Forms.Node? Node, EditPage? Page, double[] Rect,
        string? Reason, string? Location, string? ContactInfo, DateTimeOffset Time, TimestampAuthority? Timestamp,
        Certification? Certify, FieldLock? Lock);

    private Signing? _signing;

    /// <summary>
    /// Signs the document when it is written (12.8). The signature covers the whole file as
    /// written, so it is the last change: sign once an edit, and write incrementally to keep
    /// earlier signatures valid.
    /// </summary>
    /// <remarks>
    /// The options name an empty signature field of the document to sign, or the new field to make
    /// (Signature1, Signature2... by default) on a page (the first by default). A rectangle makes the
    /// new field visible, showing who signed and when; without one the signature is invisible. The
    /// signing time is now unless the options give one.
    /// </remarks>
    public void Sign(Signer signer, SignatureOptions? options = null)
    {
        ArgumentNullException.ThrowIfNull(signer);
        if (options?.Lock is not null && options.Field is not null
            && FieldNodes().TryGetValue(options.Field, out Forms.Node? named) && OwnLock(named) is not null)
        {
            throw new ArgumentException($"the field '{options.Field}' says itself which fields it locks: give no lock",
                nameof(options));
        }
        if (options?.Certify is not null
            && FieldNodes().Values.Any(node => node.Kind() == "signature" && node.Get("V") is not null))
        {
            throw new ArgumentException("a certification signature must be the document's first signature");
        }
        NewSignature(signer, options ?? new SignatureOptions());
    }

    /// <summary>What an empty signature field says that its signature is to lock (12.7.4.5), or null.</summary>
    private FieldLock? OwnLock(Forms.Node node) => FieldLock.Read(Reader, Reader.Resolve(node.Dictionary.Get("Lock")));

    /// <summary>
    /// Adds a document time stamp when the document is written (ISO 32000-2, 12.8.5; PAdES B-LTA):
    /// the authority's token covers the whole file, as a signature would, and proves it existed at
    /// that time. Like a signature, it is the last change of an edit. <paramref name="field"/> names
    /// an empty signature field to use, or the new, invisible field to make (Timestamp1... by default).
    /// </summary>
    public void Timestamp(TimestampAuthority authority, string? field = null)
    {
        ArgumentNullException.ThrowIfNull(authority);
        NewSignature(null, new SignatureOptions { Field = field, Timestamp = authority });
    }

    private void NewSignature(Signer? signer, SignatureOptions options)
    {
        if (_signing is not null)
        {
            throw new InvalidOperationException("a document is signed once an edit: save it, then sign it again");
        }
        DateTimeOffset now = DateTimeOffset.UtcNow;
        DateTimeOffset time = options.Time ?? new DateTimeOffset(now.Ticks - now.Ticks % TimeSpan.TicksPerSecond, TimeSpan.Zero);
        string? field = options.Field;
        Forms.Node? node = field is not null && FieldNodes().TryGetValue(field, out Forms.Node? found) ? found : null;
        if (node is not null)
        {
            if (node.Kind() != "signature")
            {
                throw new ArgumentException($"the field '{field}' is not a signature field");
            }
            if (node.Get("V") is not null)
            {
                throw new ArgumentException($"the field '{field}' is already signed");
            }
            if (options.Rect is not null)
            {
                throw new ArgumentException("an existing field keeps its place: give no rect");
            }
            if (node.Reference is null || node.Widgets.Count == 0)
            {
                throw new PdfUnsupportedException("the signature field is not an indirect object with a widget");
            }
            _signing = new Signing(signer, node.Name, node, null, new double[4], options.Reason, options.Location,
                options.ContactInfo, time, options.Timestamp, options.Certify,
                signer is null ? null : options.Lock ?? OwnLock(node));
            return;
        }
        IPageOwner owner = this;
        if (field is null)
        {
            string prefix = signer is not null ? "Signature" : "Timestamp";
            for (int number = 1; ; number++)
            {
                try
                {
                    owner.ClaimFieldName(prefix + number);
                    field = prefix + number;
                    break;
                }
                catch (ArgumentException)
                {
                    // taken: try the next number
                }
            }
        }
        else
        {
            Forms.CheckName(field);
            owner.ClaimFieldName(field);
        }
        double[] rect = options.Rect is var (x, y, w, h) ? Annotation.Box(x, y, w, h) : new double[4];
        EditPage target = Page(options.Page);
        if (options.Rect is not null)
        {
            target.SignaturePlace ??= Structure.PlaceOf(target, "Form");
        }
        target.Signature = true;
        _signing = new Signing(signer, field, null, target, rect, options.Reason, options.Location,
            options.ContactInfo, time, options.Timestamp, options.Certify, options.Lock);
    }

    void IPageOwner.ClaimFieldName(string name)
    {
        if (_fieldNames is null)
        {
            _fieldNames = new HashSet<string>(FieldNodes().Keys);
            _fullNames = _fieldNames.ToList();
            _fullNames.Sort(StringComparer.Ordinal);
        }
        // Taken too: the name of a field that others are in, which their full names start with.
        string inside = name + ".";
        int at = _fullNames.BinarySearch(inside, StringComparer.Ordinal);
        at = at < 0 ? ~at : at;
        if (at < _fullNames.Count && _fullNames[at].StartsWith(inside, StringComparison.Ordinal) || !_fieldNames.Add(name))
        {
            throw new ArgumentException($"the document already has a field named '{name}'");
        }
    }

    void IPageOwner.CheckPage(Page page)
    {
        if (page is not EditPage || page.Owner != this)
        {
            throw new ArgumentException("the page belongs to another document", nameof(page));
        }
    }

    // -- the changes ------------------------------------------------------------

    /// <summary>Adds the new layers and those of inserted pages to the catalog's OCProperties, keeping the file's own.</summary>
    private void WriteLayers(Changes c, Dictionary<Layer, PdfReference> refs, LayerSettings? inserted, PdfReference catalogRef,
        Func<PdfObject?, PdfObject> current)
    {
        var original = (PdfDictionary)current(catalogRef);
        PdfDictionary catalog = Copy(original);
        PdfObject? entry = catalog.Get("OCProperties");
        PdfObject existing = current(entry);
        PdfDictionary properties = existing is PdfDictionary d ? Copy(d) : new PdfDictionary();
        if (_layers.Count > 0 || inserted is not null)
        {
            var groups = new List<object?>();
            if (current(properties.Get("OCGs")) is PdfArray old)
            {
                groups.AddRange(old);
            }
            groups.AddRange(_layers.Select(layer => refs[layer]));
            groups.AddRange(inserted?.Groups ?? new List<PdfObject>());
            properties.Set("OCGs", new PdfArray(groups));
        }
        PdfObject? configEntry = properties.Get("D");
        PdfObject baseConfig = current(configEntry);
        PdfDictionary? changed = baseConfig as PdfDictionary;
        if (_layerChanges.Count > 0)
        {
            changed = OptionalContent.ChangeStates(changed ?? new PdfDictionary(), _layerChanges, o => current(o));
        }
        PdfDictionary config = OptionalContent.Configuration(_layers, _radioGroups, refs, false, changed,
            o => current(o));
        inserted?.AddTo(config, o => current(o));
        if (configEntry is PdfReference configRef && baseConfig is PdfDictionary)
        {
            c.Replaced[configRef.Number] = (configRef, config);
        }
        else
        {
            properties.Set("D", config);
        }
        if (entry is PdfReference entryRef && existing is PdfDictionary)
        {
            c.Replaced[entryRef.Number] = (entryRef, properties);
        }
        else
        {
            catalog.Set("OCProperties", properties);
        }
        if (string.CompareOrdinal(Reader.Version, "1.5") < 0)
        {
            catalog.Set("Version", new PdfName("1.5")); // optional content is PDF 1.5 (7.7.2)
        }
        if (!catalog.Equals(original))
        {
            c.Replaced[catalogRef.Number] = (catalogRef, catalog);
        }
    }

    /// <summary>
    /// Adds validation data to the document security store (DSS) for long-term validation of its
    /// signatures (PAdES B-LT): certificates (<see cref="CertificateInfo"/>, or DER), OCSP responses
    /// (RFC 6960) and certificate revocation lists (RFC 5280), each DER. Each is checked to be what
    /// it claims (an ArgumentException if not); what the DSS holds already is kept and not added
    /// again. Write incrementally to keep the signatures valid; a document time stamp after it
    /// (<see cref="Timestamp"/>) then protects the data too.
    /// </summary>
    public void AddValidationData(IEnumerable<object>? certificates = null, IEnumerable<byte[]>? ocspResponses = null,
        IEnumerable<byte[]>? crls = null)
    {
        List<byte[]>[] items = Validation.Prepare(certificates ?? Array.Empty<object>(),
            ocspResponses ?? Array.Empty<byte[]>(), crls ?? Array.Empty<byte[]>());
        for (int i = 0; i < 3; i++)
        {
            List<byte[]> unique = Validation.Unique(_validation[i].Concat(items[i]));
            _validation[i].Clear();
            _validation[i].AddRange(unique);
        }
    }

    /// <summary>
    /// Writes the open action into the catalog, and the scripts into the name tree that it has for them.
    /// </summary>
    private void WriteActions(Changes c, PdfAction.Context context, PdfReference catalogRef, Func<PdfObject?, PdfObject> current)
    {
        PdfDictionary catalog = Copy((PdfDictionary)current(catalogRef));
        if (_actions.Open is not null)
        {
            catalog.Set("OpenAction", _actions.Open.ToDictionary(context));
        }
        if (_actions.HasScripts)
        {
            PdfObject? entry = catalog.Get("Names");
            var old = current(entry) as PdfDictionary;
            PdfDictionary names = old is null ? new PdfDictionary() : Copy(old);
            var others = new Dictionary<PdfString, PdfObject>(); // a name is in the tree once: of several, the first counts
            if (names.Get("JavaScript") is { } root)
            {
                var seen = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
                int count = 0;
                foreach (var (name, value) in PageArranger.Pairs(current, root, "Names", () =>
                {
                    if (++count > MaxScripts)
                    {
                        throw new PdfSyntaxException($"the document has more than {MaxScripts} scripts: too many to add to");
                    }
                }))
                {
                    if (current(name) is PdfString key && seen.Add(key))
                    {
                        others.TryAdd(key, value);
                    }
                }
            }
            names.Set("JavaScript", c.Add(_actions.Tree(others)));
            if (entry is PdfReference reference && old is not null)
            {
                c.Put(reference, names);
            }
            else
            {
                catalog.Set("Names", names);
            }
        }
        c.Put(catalogRef, catalog);
    }

    /// <summary>Adds the validation data to the document's DSS, after what it already holds.</summary>
    private void WriteDss(Changes c, PdfReference catalogRef, Func<PdfObject?, PdfObject> current)
    {
        PdfDictionary catalog = Copy((PdfDictionary)current(catalogRef));
        PdfObject? entry = catalog.Get("DSS");
        PdfObject existing = current(entry);
        PdfDictionary dss = existing is PdfDictionary d ? Copy(d) : new PdfDictionary().Set("Type", new PdfName("DSS"));
        for (int i = 0; i < 3; i++)
        {
            string key = Validation.Keys[i];
            var array = new List<object?>();
            var held = new HashSet<byte[]>(Validation.Bytes.Comparer);
            if (existing is PdfDictionary old)
            {
                if (Reader.Resolve(old.Get(key)) is PdfArray whole)
                {
                    array.AddRange(whole); // kept whole, even past MaxItems
                }
                foreach (var (_, data) in Validation.Entries(Reader, old, key))
                {
                    held.Add(data);
                }
            }
            foreach (byte[] der in _validation[i])
            {
                if (held.Add(der))
                {
                    array.Add(c.Add(new PdfStream(der, new PdfDictionary())));
                }
            }
            if (array.Count > 0)
            {
                dss.Set(key, new PdfArray(array));
            }
        }
        if (entry is PdfReference reference && existing is PdfDictionary)
        {
            c.Replaced[reference.Number] = (reference, dss);
        }
        else
        {
            catalog.Set("DSS", dss);
            c.Replaced[catalogRef.Number] = (catalogRef, catalog);
        }
    }

    /// <summary>
    /// Rewrites a page's content without what lies in its redaction areas, into <paramref name="d"/>;
    /// returns the page's annotations without those in the areas.
    /// </summary>
    private List<PdfObject> Redact(EditPage page, PdfDictionary d, List<PdfObject> annots, Changes c,
        Func<PdfObject?, PdfObject> current, Copies copies, Dictionary<int, Redactor.Traces> redactors, HashSet<int> removed)
    {
        List<double[]> areas = page.Redactions;
        var kept = new List<PdfObject>();
        Dictionary<PdfArray, double[]>[] seen =
            { new(ReferenceEqualityComparer.Instance), new(ReferenceEqualityComparer.Instance) };
        foreach (PdfObject entry in annots)
        {
            if (current(entry) is PdfDictionary annot
                && Redactor.AnnotationBoxes(Reader, annot, seen).Any(box => Redactor.Hits(box, areas)))
            {
                if (new PdfName("Widget").Equals(annot.Get("Subtype")))
                {
                    throw new InvalidOperationException(
                        $"a form field lies under a redaction area on page {page.Index + 1}: flatten the form (FlattenFields), save, then redact");
                }
                if (entry is PdfReference reference)
                {
                    removed.Add(reference.Number);
                }
                continue;
            }
            kept.Add(entry);
        }
        // Pop-ups go with the annotations they belong to.
        var output = new List<PdfObject>();
        foreach (PdfObject entry in kept)
        {
            if (current(entry) is PdfDictionary annot && annot.Get("Parent") is PdfReference parent && removed.Contains(parent.Number))
            {
                if (entry is PdfReference popup)
                {
                    removed.Add(popup.Number);
                }
                continue;
            }
            output.Add(entry);
        }
        PdfDictionary? resources = Inherited(Reader, d, "Resources") as PdfDictionary;
        (Redactor.Result result, redactors[page.Reference.Number]) = Redactor.Redact(Reader, TextExtractor.PageContent(Reader, d),
            resources, areas, obj => c.Add(obj), copies.Count, page.Box.ToArray());
        d.Set("Contents", c.Add(new PdfStream(Filters.FlateEncode(result.Content),
            new PdfDictionary().Set("Filter", new PdfName("FlateDecode")))));
        if (result.Resources is not null)
        {
            d.Set("Resources", result.Resources);
        }
        else if (resources is not null)
        {
            d.Set("Resources", resources);
        }
        d.Remove("Thumb");
        d.Remove("PieceInfo"); // an application's own data, often the page as it was
        d.Remove("Metadata"); // these describe the page as it was, or hold what it was made from
        d.Remove("AF");
        return output;
    }

    private sealed class Changes
    {
        internal Changes(int start) => Start = start;

        internal int Start { get; }

        internal SortedDictionary<int, (PdfReference Reference, PdfObject Object)> Replaced { get; } = new();

        internal List<PdfObject> Added { get; } = new();

        internal PdfObject? Info { get; set; }

        internal PdfReference? Signature { get; set; } // the signature dictionary, whose value is filled in last

        internal PdfReference? SignatureWidget { get; set; }

        internal int? SignatureKey { get; set; } // the widget's in the parent tree

        internal PdfReference Add(PdfObject obj)
        {
            if ((long)Start + Added.Count + 1 >= int.MaxValue)
            {
                throw NoRoom();
            }
            Added.Add(obj);
            return new PdfReference(Start + Added.Count - 1);
        }

        internal PdfReference Reserve() => Add(PdfNull.Instance);

        internal void Set(PdfReference reference, PdfObject obj) => Added[reference.Number - Start] = obj;

        /// <summary>Replaces an object of the file or a new one.</summary>
        internal void Put(PdfReference reference, PdfObject obj)
        {
            if (reference.Number >= Start)
            {
                Set(reference, obj);
            }
            else
            {
                Replaced[reference.Number] = (reference, obj);
            }
        }
    }

    /// <summary>Copies the inserted pages, with their fields.</summary>
    private Inserter Insert(List<Inserter.Copied> copied, StructureEdit.Output output)
    {
        if (_flatten) // their fields are only shown, then drawn into the pages like the others
        {
            Dictionary<Inserter.Insertion, Inserter.Insertion> without = copied.Select(page => page.Insertion).Distinct()
                .ToDictionary(insertion => insertion, insertion => insertion.Flattened());
            copied = copied.Select(page => page with { Insertion = without[page.Insertion] }).ToList();
        }
        var kept = new Dictionary<int, int>();
        for (int i = 0; i < _order.Count; i++)
        {
            if (_order[i].Source is int source)
            {
                kept[source] = i;
            }
        }
        List<string> names = Edited().SelectMany(page => page.Fields).Select(field => field.Name).ToList();
        if (_signing is { Node: null })
        {
            names.Add(_signing.Name);
        }
        var inserter = new Inserter(Reader, copied, kept, output);
        inserter.CopyPages(names, () => StructureEdit.NextKey(Reader));
        if (_flatten)
        {
            Edited().Where(page => page.Inserted is not null).ToList().ForEach(page => page.Flatten = true);
        }
        return inserter;
    }

    /// <summary>
    /// The objects to write: replaced pages (by number), new objects (numbered from
    /// <paramref name="start"/>, in this order: new pages, what inserted pages use, fonts, images, layers, then for each changed page its forms,
    /// content and links, then the information dictionary), and the trailer's Info entry.
    /// </summary>
    private Changes GetChanges(int start)
    {
        var c = new Changes(start);
        // An object as this edit leaves it.
        PdfObject Current(PdfObject? obj)
        {
            if (obj is PdfReference r)
            {
                if (r.Number >= start)
                {
                    int i = r.Number - start;
                    return i < c.Added.Count ? c.Added[i] : PdfNull.Instance;
                }
                if (c.Replaced.TryGetValue(r.Number, out var replaced))
                {
                    return replaced.Object;
                }
            }
            return Reader.Resolve(obj);
        }
        foreach (EditPage page in Edited().Where(p => p.Source is null))
        {
            page.Reference = c.Reserve();
        }
        List<Inserter.Copied> copied = _order.Select((slot, i) => (Page: slot.New, Place: i))
            .Where(slot => slot.Page?.Inserted is not null)
            .Select(slot => new Inserter.Copied(slot.Place, slot.Page!.Reference, slot.Page.Inserted!, slot.Page.InsertedIndex)).ToList();
        if (copied.Count > 0 && Edited().Exists(p => p.Redactions.Count > 0))
        {
            throw new InvalidOperationException("pages cannot be inserted and redacted in one edit: save, then redact");
        }
        if (_flatten && Edited().Exists(p => p.Redactions.Count > 0))
        {
            throw new InvalidOperationException(
                "a document cannot be flattened and redacted in one edit: flatten, save, then redact");
        }
        if (_flatten && _signing is not null)
        {
            throw new InvalidOperationException(
                "a document cannot be flattened and signed in one edit: flatten, save, then sign");
        }
        if (_flatten)
        {
            if (Edited().Exists(p => p.Fields.Count > 0))
            {
                throw new InvalidOperationException("fields added in this edit cannot be flattened in it: save, then flatten");
            }
            // Whether an array has widgets, however many pages share it.
            var found = new Dictionary<PdfArray, bool>(ReferenceEqualityComparer.Instance);
            for (int index = 0; index < _order.Count; index++)
            {
                if (_order[index].Source is not int source
                    || Reader.Resolve(Reader.Pages[source].Get("Annots")) is not PdfArray pageAnnots)
                {
                    continue;
                }
                if (!found.TryGetValue(pageAnnots, out bool widgets))
                {
                    found[pageAnnots] = widgets = pageAnnots.Any(a => Reader.Resolve(a) is PdfDictionary ad
                        && new PdfName("Widget").Equals(ad.Get("Subtype")));
                }
                if (widgets)
                {
                    Page(index).Flatten = true;
                }
            }
        }
        var objects = new StructureEdit.Output(c.Add, c.Reserve, c.Set, c.Put, Current);
        foreach (EditPage page in Edited().Where(p => p.Source is not null && HasNoObject(p)))
        {
            page.Reference = c.Reserve();
        }
        Inserter? inserter = copied.Count > 0 ? Insert(copied, objects) : null;
        List<EditPage> changed = Edited().Where(p => HasNoObject(p) || p.Changed).ToList();
        var fontRefs = new Dictionary<Font, PdfReference>(ReferenceEqualityComparer.Instance);
        var imageRefs = new Dictionary<Image, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Font font in _fonts)
        {
            if (changed.Count > 0 || _fills.Exists(f => ReferenceEquals(f.Fill.Font, font)))
            {
                fontRefs[font] = Font.Write(c.Add, font, _glyphs);
            }
        }
        if (changed.Count > 0)
        {
            foreach (Image image in _images)
            {
                PdfStream xobject = image.XObject;
                if (image.SMask is not null)
                {
                    PdfDictionary dict = Copy(xobject.Dictionary);
                    dict.Set("SMask", c.Add(image.SMask));
                    xobject = new PdfStream(xobject.Data, dict);
                }
                imageRefs[image] = c.Add(xobject);
            }
        }
        var layerRefs = OptionalContent.WriteGroups(c.Add, _layers);
        PdfReference PageReference(Page page)
        {
            Position((EditPage)page); // an exception if it was deleted
            return ((EditPage)page).Reference;
        }
        var context = new PdfAction.Context(PageReference, layer => layerRefs[layer]);
        PdfObject catalogRef = Reader.Trailer.Get("Root")!;
        PdfDictionary catalog = Reader.Resolve(catalogRef) as PdfDictionary ?? new PdfDictionary();
        PdfObject? acroEntry = catalog.Get("AcroForm");
        PdfDictionary? acro = Reader.Resolve(acroEntry) as PdfDictionary;
        var taken = new List<string>();
        if (acro is not null && Reader.Resolve(acro.Get("DR")) is PdfDictionary dr
            && Reader.Resolve(dr.Get("Font")) is PdfDictionary drFonts)
        {
            taken.AddRange(drFonts.Keys);
        }
        var fieldFonts = new Forms.FieldFonts(c.Add, fontRefs, taken);
        if (inserter?.Form?.Get("DR") is PdfDictionary insertedResources)
        {
            fieldFonts.Reserve(((PdfDictionary)insertedResources.Get("Font")!).Keys);
        }
        var spaces = new WrittenSpaces(c.Add, false);
        Forms.ApplyFills(_fills.Select(f => f.Fill), c.Add, (reference, original) =>
        {
            if (!c.Replaced.TryGetValue(reference.Number, out var entry))
            {
                entry = (reference, Copy(original));
                c.Replaced[reference.Number] = entry;
            }
            return (PdfDictionary)entry.Object;
        }, fieldFonts);
        var formFields = new List<PdfReference>();
        MergedTags? insertedTags = inserter?.Tags;
        StructureEdit? structure = _tags.On
            ? new StructureEdit(_tags, _fileRoles, insertedTags?.NextKey ?? StructureEdit.NextKey(Reader)) : null;
        if (structure is not null)
        {
            foreach (Page layer in changed.SelectMany(p => new[] { p.Under, p }).Where(p => p.NextMcid > 0))
            {
                structure.TakeKey(layer);
            }
        }
        Structure.AnnotationKeys keys = structure?.Keys ?? new Structure.AnnotationKeys(0);
        var redactors = new Dictionary<int, Redactor.Traces>(); // of the redacted pages, by object number
        var removed = new HashSet<int>(); // the annotations removed from them
        var copies = new Copies();
        var looks = new FieldLooks(Reader, c.Add);
        HashSet<int> filled = _fills.SelectMany(f => f.Fill.Node.Widgets).Select(w => w.Reference).OfType<PdfReference>()
            .Select(r => r.Number).ToHashSet(); // the widgets with a new appearance
        foreach (EditPage page in changed)
        {
            bool isCopy = page.Inserted is not null;
            PdfDictionary d = Copy(isCopy ? (PdfDictionary)Current(page.Reference) : page.Dictionary);
            if (page.Source is not null && HasNoObject(page))
            {
                copies.Count(page.Dictionary);
                d.Remove("StructParents"); // see PageArranger
            }
            var annots = new List<PdfObject>();
            if ((isCopy ? Current(d.Get("Annots")) : Reader.Resolve(d.Get("Annots"))) is PdfArray existingAnnots)
            {
                copies.Count(existingAnnots, page.Flatten ? (long)existingAnnots.Count * Flattened : 0);
                annots.AddRange(existingAnnots);
            }
            var draws = new List<Forms.Draw>();
            if (page.Flatten)
            {
                annots = Forms.FlattenPage(Current, annots, c.Add, looks, isCopy ? null : filled, draws);
            }
            if (page.Redactions.Count > 0)
            {
                annots = Redact(page, d, annots, c, Current, copies, redactors, removed);
            }
            var layers = new List<(Page Layer, string Prefix)>();
            if (page.Under.Content.Data.Length > 0)
            {
                layers.Add((page.Under, "Under"));
            }
            if (page.Content.Data.Length > 0)
            {
                layers.Add((page, "Over"));
            }
            if (layers.Count > 0 || draws.Count > 0)
            {
                PdfDictionary resources = (isCopy ? Current(d.Get("Resources")) : Inherited(Reader, d, "Resources"))
                    as PdfDictionary ?? new PdfDictionary();
                PdfDictionary xobjects = Current(resources.Get("XObject")) as PdfDictionary ?? new PdfDictionary();
                copies.Count(resources);
                copies.Count(xobjects);
                resources = Copy(resources);
                xobjects = Copy(xobjects);
                var names = new Dictionary<string, string>();
                foreach (var (layer, prefix) in layers)
                {
                    var own = new PdfDictionary();
                    if (layer.FontMap.Count > 0)
                    {
                        var fontDict = new PdfDictionary();
                        foreach (var (resource, font) in layer.FontMap)
                        {
                            fontDict.Set(resource, fontRefs[font]);
                        }
                        own.Set("Font", fontDict);
                    }
                    if (layer.Images.Count > 0)
                    {
                        var imageDict = new PdfDictionary();
                        foreach (var (resource, image) in layer.Images)
                        {
                            imageDict.Set(resource, imageRefs[image]);
                        }
                        own.Set("XObject", imageDict);
                    }
                    if (layer.HasExtGStates)
                    {
                        own.Set("ExtGState", layer.ExtGStateResources(spaces));
                    }
                    if (layer.HasShadings)
                    {
                        own.Set("Shading", layer.ShadingResources(spaces));
                    }
                    if (layer.HasPatterns)
                    {
                        own.Set("Pattern", layer.PatternResources(spaces));
                    }
                    if (layer.ColorSpaces.Names.Count > 0)
                    {
                        own.Set("ColorSpace", spaces.Resources(layer.ColorSpaces));
                    }
                    if (layer.Layers.Count > 0)
                    {
                        own.Set("Properties", OptionalContent.PropertiesResources(layer.Layers, layerRefs));
                    }
                    IReadOnlyList<double> box = page.Box;
                    PdfDictionary formDict = new PdfDictionary()
                        .Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"))
                        .Set("BBox", PdfArray.Of(box[0], box[1], box[2], box[3])).Set("Resources", own);
                    if (structure is not null && structure.ParentKeys.TryGetValue(layer, out int formKey))
                    {
                        formDict.Set("StructParents", formKey);
                    }
                    PdfReference form = c.Add(new PdfStream(layer.Content.Data, formDict));
                    if (structure is not null)
                    {
                        structure.Streams[layer] = form;
                    }
                    int n = 1;
                    while (xobjects.ContainsKey(prefix + n))
                    {
                        n++;
                    }
                    names[prefix] = prefix + n;
                    xobjects.Set(prefix + n, form);
                }
                var flattened = new StringBuilder();
                int number = 1;
                foreach (Forms.Draw draw in draws)
                {
                    while (xobjects.ContainsKey("Fl" + number))
                    {
                        number++;
                    }
                    xobjects.Set("Fl" + number, draw.Form);
                    flattened.Append("q ");
                    foreach (double v in draw.Cm)
                    {
                        flattened.Append(PdfReal.Format(v)).Append(' ');
                    }
                    flattened.Append("cm /Fl").Append(number).Append(" Do Q\n");
                }
                resources.Set("XObject", xobjects);
                d.Set("Resources", resources);
                string before = names.TryGetValue("Under", out string? under) ? $"q /{under} Do Q\nq\n" : "q\n";
                string after = "\nQ\n" + flattened
                    + (names.TryGetValue("Over", out string? over) ? $"q /{over} Do Q\n" : "");
                PdfObject? contents = d.Get("Contents");
                PdfObject resolved = Current(contents);
                var items = new List<PdfObject>();
                if (resolved is PdfArray array)
                {
                    copies.Count(array);
                    items.AddRange(array);
                }
                else if (resolved is PdfStream)
                {
                    // Content streams are indirect objects (7.7.3.3); a direct one becomes one.
                    items.Add(contents is PdfReference ? contents : c.Add(resolved));
                }
                var newContents = new PdfArray();
                newContents.Add(c.Add(new PdfStream(Encoding.Latin1.GetBytes(before))));
                foreach (PdfObject item in items)
                {
                    newContents.Add(item);
                }
                newContents.Add(c.Add(new PdfStream(Encoding.Latin1.GetBytes(after))));
                d.Set("Contents", newContents);
            }
            if (page.RotationChanged)
            {
                d.Set("Rotate", page.Rotation);
            }
            page.PutBoxes(d);
            if (PdfAction.Events(page, context) is { } events)
            {
                PdfDictionary merged = Current(d.Get("AA")) is PdfDictionary old ? Copy(old) : new PdfDictionary();
                foreach (var (key, action) in events)
                {
                    merged.Set(key, action);
                }
                d.Set("AA", merged);
            }
            if (page.Links.Count > 0 || page.Annotations.Count > 0 || page.Fields.Count > 0 || page.Flatten
                || page.Signature || page.Redactions.Count > 0)
            {
                foreach (Page.Link link in page.Links)
                {
                    double[] r = link.Rect;
                    var annot = new PdfDictionary()
                        .Set("Type", new PdfName("Annot"))
                        .Set("Subtype", new PdfName("Link"))
                        .Set("Rect", PdfArray.Of(r[0], r[1], r[2], r[3]))
                        .Set("Border", PdfArray.Of(0, 0, 0));
                    if (link.Action is not null)
                    {
                        annot.Set("A", link.Action.ToDictionary(context));
                    }
                    else
                    {
                        annot.Set("Dest", Document.Destination(PageReference(link.Target!), link.Top));
                    }
                    if (link.Contents is not null)
                    {
                        annot.Set("Contents", PdfString.Text(link.Contents));
                    }
                    if (link.Layer is not null)
                    {
                        annot.Set("OC", layerRefs[link.Layer]);
                    }
                    annots.Add(keys.Write(link.Place, annot, c.Add));
                }
                annots.AddRange(Annotation.Write(c.Add, page.Annotations, layerRefs, fontRefs, keys));
                if (page.Fields.Count > 0)
                {
                    var widgets = new List<PdfReference>();
                    Forms.WriteFields(objects, page.Fields, page.Reference, fieldFonts, layerRefs, formFields, widgets, keys);
                    annots.AddRange(widgets);
                }
                if (page.Signature)
                {
                    c.SignatureWidget = c.Reserve(); // written last, once the signature dictionary is
                    if (structure is not null && page.SignaturePlace is not null)
                    {
                        c.SignatureKey = keys.Next++;
                        keys.Written[page.SignaturePlace] = (c.SignatureKey.Value, c.SignatureWidget);
                    }
                    formFields.Add(c.SignatureWidget);
                    annots.Add(c.SignatureWidget);
                }
                if (annots.Count > 0)
                {
                    d.Set("Annots", new PdfArray(annots));
                    if (structure is not null && !d.ContainsKey("Tabs"))
                    {
                        d.Set("Tabs", new PdfName("S"));
                    }
                }
                else
                {
                    d.Remove("Annots");
                }
            }
            c.Put(page.Reference, d);
        }

        var rootRef = (PdfReference)catalogRef;
        if (redactors.Count > 0)
        {
            PdfDictionary? treeRoot = StructureRedactor.Redact(Reader, redactors, removed, copies.Count,
                (reference, obj) => c.Replaced[reference.Number] = (reference, obj));
            if (treeRoot is not null)
            {
                PdfDictionary root = Copy((PdfDictionary)Current(rootRef));
                root.Set("StructTreeRoot", treeRoot);
                c.Replaced[rootRef.Number] = (rootRef, root);
            }
            foreach (int number in removed) // whatever else refers to them, such as replies
            {
                c.Replaced[number] = (new PdfReference(number), PdfNull.Instance);
            }
        }

        // The form: gone when flattened, or with the new fields added.
        if (_flatten && acroEntry is not null)
        {
            PdfDictionary root = Copy((PdfDictionary)Current(rootRef));
            root.Remove("AcroForm");
            c.Replaced[rootRef.Number] = (rootRef, root);
        }
        else if (formFields.Count > 0 || fieldFonts.Used.Count > 0 || _signing is not null || inserter?.Form is not null)
        {
            if (inserter?.Form is { } inserted)
            {
                formFields.InsertRange(0, ((PdfArray)inserted.Get("Fields")!).Cast<PdfReference>());
            }
            PdfDictionary form = Forms.FormDictionary(formFields, fieldFonts, acro, Current);
            if (inserter?.Form is not null)
            {
                inserter.JoinForm(form);
            }
            if (_signing is not null)
            {
                // SignaturesExist and AppendOnly (12.7.2, Table 219).
                long flags = Current(form.Get("SigFlags")) is PdfInteger f ? f.Value : 0;
                form.Set("SigFlags", new PdfInteger(flags | 3));
            }
            if (acroEntry is PdfReference acroRef && acro is not null)
            {
                c.Replaced[acroRef.Number] = (acroRef, form);
            }
            else
            {
                PdfDictionary root = Copy((PdfDictionary)Current(rootRef));
                root.Set("AcroForm", form);
                c.Replaced[rootRef.Number] = (rootRef, root);
            }
        }

        if (Arranged || Reader.HasLostPages || SharePages(changed))
        {
            var slots = _order.Select(s => (s.Source, ReferenceOf(s))).ToList();
            new PageArranger(Reader, slots, new PageArranger.Output(Current, c.Put, c.Add), o => copies.Count(o)).Write();
            if (_signing is { Node.Reference: { } signed } && Current(signed) is PdfNull)
            {
                throw new InvalidOperationException("the signature field is on a page that was deleted");
            }
        }

        if (structure is { IsEmpty: false } || insertedTags is not null)
        {
            var tree = new TreeEdit(Reader, _tags.On ? _fileRoles : StructureEdit.FileRoles(Reader), objects);
            var top = new List<(int? Page, PdfReference Element)>();
            var nums = new PdfArray();
            int nextKey = 0;
            if (insertedTags is not null)
            {
                top.AddRange(inserter!.WriteTags(tree, nums));
                nextKey = insertedTags.NextKey;
            }
            if (structure is not null)
            {
                var pageRefs = new Dictionary<Page, PdfReference>(ReferenceEqualityComparer.Instance);
                var indexes = new Dictionary<Page, int>(ReferenceEqualityComparer.Instance);
                foreach (EditPage page in Edited())
                {
                    pageRefs[page] = pageRefs[page.Under] = page.Reference;
                    indexes[page] = indexes[page.Under] = page.Index;
                }
                top.AddRange(structure.Write(tree, objects, pageRefs, indexes, nums));
                nextKey = structure.Keys.Next;
            }
            if (insertedTags is not null) // in the order of the pages
            {
                top = top.OrderBy(element => element.Page ?? _order.Count).ToList();
            }
            var numbers = new Dictionary<int, int>();
            for (int i = 0; i < _order.Count; i++)
            {
                if (ReferenceOf(_order[i]) is { } reference)
                {
                    numbers.TryAdd(reference.Number, i);
                }
            }
            tree.Place(top, numbers);
            tree.AddParents(nums, nextKey);
            tree.Write();
            var root = (PdfDictionary)Current(rootRef);
            if (insertedTags?.Marks(Current(root.Get("MarkInfo")) as PdfDictionary ?? new PdfDictionary()) is { } marks)
            {
                c.Put(rootRef, Copy(root).Set("MarkInfo", marks));
            }
        }
        inserter?.WriteOutline(rootRef);

        HashSet<int> gone = redactors.Values.SelectMany(traces => traces.Gone).ToHashSet();
        if (gone.Count > 0)
        {
            new Originals(Reader, gone, Current, (number, obj) =>
            {
                if (number >= c.Start)
                {
                    c.Added[number - c.Start] = obj;
                }
                else
                {
                    c.Replaced[number] = (c.Replaced.TryGetValue(number, out var old) ? old.Reference : new PdfReference(number), obj);
                }
            }, c.Add).Drop();
        }

        LayerSettings? insertedLayers = inserter?.Layers();
        if (_layers.Count > 0 || _layerChanges.Count > 0 || insertedLayers is not null)
        {
            WriteLayers(c, layerRefs, insertedLayers, rootRef, Current);
        }
        if (_actions.Any)
        {
            WriteActions(c, context, rootRef, Current);
        }
        if (_validation.Any(items => items.Count > 0))
        {
            WriteDss(c, rootRef, Current);
        }

        c.Info = Reader.Trailer.Get("Info");
        PdfDictionary? fields = Info.ToDictionary();
        if (fields is not null)
        {
            PdfDictionary merged = Reader.Resolve(c.Info) is PdfDictionary existing ? Copy(existing) : new PdfDictionary();
            foreach (var (key, value) in fields)
            {
                merged.Set(key, value);
            }
            c.Info = c.Add(merged);
        }

        // The signature: its dictionary, then its field or widgets.
        if (_signing is Signing signing)
        {
            List<string> lines;
            if (signing.Signer is Signer signer)
            {
                c.Signature = c.Add(Signatures.SignatureDictionary(signer, signing.Time, signing.Reason,
                    signing.Location, signing.ContactInfo, signing.Timestamp, signing.Certify,
                    signing.Lock, rootRef));
                if (signing.Certify is not null)
                {
                    PdfDictionary changedCatalog = Copy((PdfDictionary)Current(rootRef));
                    PdfDictionary perms = Current(changedCatalog.Get("Perms")) is PdfDictionary had ? Copy(had) : new PdfDictionary();
                    changedCatalog.Set("Perms", perms.Set("DocMDP", c.Signature));
                    c.Replaced[rootRef.Number] = (rootRef, changedCatalog);
                }
                lines = Signatures.AppearanceLines(signer, signing.Time, signing.Reason, signing.Location);
            }
            else
            {
                c.Signature = c.Add(Signatures.TimestampDictionary(signing.Timestamp!));
                lines = new List<string>();
            }
            if (signing.Node is null)
            {
                double[] r = signing.Rect;
                PdfDictionary widget = new PdfDictionary()
                    .Set("Type", new PdfName("Annot"))
                    .Set("Subtype", new PdfName("Widget"))
                    .Set("FT", new PdfName("Sig"))
                    .Set("T", PdfString.Text(signing.Name))
                    .Set("V", c.Signature)
                    .Set("F", 132)
                    .Set("Rect", PdfArray.Of(r[0], r[1], r[2], r[3]))
                    .Set("P", signing.Page!.Reference)
                    .Set("AP", new PdfDictionary().Set("N", SignatureLook(c, lines, r[2] - r[0], r[3] - r[1])));
                if (signing.Lock is not null) // an indirect object (Table 232)
                {
                    widget.Set("Lock", c.Add(signing.Lock.Dictionary("SigFieldLock")));
                }
                if (c.SignatureKey is int signatureKey)
                {
                    widget.Set("StructParent", signatureKey);
                }
                c.Set(c.SignatureWidget!, widget);
            }
            else
            {
                Forms.Node node = signing.Node;
                PdfReference fieldRef = node.Reference!;
                PdfDictionary field = Copy((PdfDictionary)Current(fieldRef));
                field.Set("V", c.Signature);
                c.Replaced[fieldRef.Number] = (fieldRef, field);
                foreach (Forms.Widget widget in node.Widgets)
                {
                    if (widget.Reference is not PdfReference widgetRef || Forms.RectOf(Reader, widget.Dictionary) is not double[] rect)
                    {
                        continue;
                    }
                    PdfDictionary target = widgetRef.Number == fieldRef.Number ? field : Copy((PdfDictionary)Current(widgetRef));
                    target.Set("AP", new PdfDictionary().Set("N", SignatureLook(c, lines, rect[2] - rect[0], rect[3] - rect[1])));
                    c.Replaced[widgetRef.Number] = (widgetRef, target);
                }
            }
        }
        return c;
    }

    /// <summary>A signature widget's appearance: empty when it has no size.</summary>
    private static PdfReference SignatureLook(Changes c, List<string> lines, double width, double height)
    {
        if (width <= 0 || height <= 0)
        {
            return c.Add(Forms.Form(Array.Empty<byte>(), 0, 0));
        }
        PdfReference font = c.Add(StandardFont.Of("Helvetica").ToDictionary());
        return c.Add(Forms.Form(Signatures.Appearance(lines, width, height), width, height,
            new PdfDictionary().Set("Font", new PdfDictionary().Set("Helv", font))));
    }

    /// <summary>
    /// The number of the first new object: above every object of the file and every number its
    /// objects refer to, so that a reference to an object that does not exist (which means null,
    /// 7.3.10) cannot come to mean a new one. An update must also stay above the file's Size; a
    /// whole file is numbered anew, so a hostile Size does not matter to it.
    /// </summary>
    private long FirstNewNumber(bool incremental)
    {
        if (_highestReference is null)
        {
            int highest = HighestReference(Reader);
            _ = Reader.Catalog; // that read all objects, and if one made the reader repair the file it may be gone
            _highestReference = highest;
        }
        IReadOnlyList<int> numbers = Reader.ObjectNumbers;
        long start = Math.Max(numbers.Count == 0 ? 1 : numbers[^1] + 1L, _highestReference.Value + 1L);
        if (incremental && Reader.Trailer.Get("Size") is PdfInteger size)
        {
            start = Math.Max(start, size.Value);
        }
        return start;
    }

    private static PdfSyntaxException NoRoom() =>
        new("the file's object numbers leave no room for new objects");

    /// <summary>
    /// The highest object number that the objects in use refer to, whether or not that object
    /// exists (0 if none).
    /// </summary>
    private static int HighestReference(PdfReader reader)
    {
        int highest = 0;
        var seen = new HashSet<int>();
        var stack = new Stack<PdfObject?>();
        stack.Push(reader.Trailer);
        while (stack.Count > 0)
        {
            switch (stack.Pop())
            {
                case PdfReference reference:
                    if (reference.Number >= 1 && seen.Add(reference.Number))
                    {
                        highest = Math.Max(highest, reference.Number);
                        stack.Push(reader.Get(reference));
                    }
                    break;
                case PdfDictionary d:
                    foreach (var (_, value) in d)
                    {
                        stack.Push(value);
                    }
                    break;
                case PdfArray a:
                    foreach (PdfObject item in a)
                    {
                        stack.Push(item);
                    }
                    break;
                case PdfStream s:
                    foreach (var (_, value) in s.Dictionary)
                    {
                        stack.Push(value);
                    }
                    break;
            }
        }
        return highest;
    }

    // -- writing --------------------------------------------------------------

    /// <summary>
    /// The edited document. With <paramref name="incremental"/>, the original file is kept byte
    /// for byte and the changes are appended to it as an update (7.5.6), which keeps earlier
    /// versions and signatures intact; otherwise the document is written anew, with only the
    /// objects it still uses.
    /// </summary>
    public byte[] ToBytes(bool incremental = false)
    {
        if (_order.Count == 0 && _refs.Count > 0)
        {
            throw new InvalidOperationException("a document needs at least one page");
        }
        List<EditPage> edited = Edited();
        CheckPermissions();
        if (incremental)
        {
            CheckCertification();
        }
        if (incremental && edited.Exists(p => p.Redactions.Count > 0))
        {
            throw new InvalidOperationException(
                "redaction needs the document saved whole: an incremental save keeps what was removed");
        }
        if (edited.Exists(p => p.Scopes.Count > 0 || p.Under.Scopes.Count > 0))
        {
            throw new InvalidOperationException(
                "a scope (opacity, transform, clip or layer) is still open on a page; close it first");
        }
        _tags.CheckOpen(edited.SelectMany(p => new[] { p, p.Under }));
        long start = FirstNewNumber(incremental);
        _refs = Reader.PageReferences; // if that repaired the file, a page may have lost its object
        if (start >= int.MaxValue)
        {
            throw NoRoom();
        }
        Changes c = GetChanges((int)start);
        if (start + c.Added.Count >= int.MaxValue) // with room for an update's cross-reference stream
        {
            throw NoRoom();
        }
        var offsets = new Dictionary<int, long>();
        byte[] output = incremental ? Incremental(c, offsets) : Whole(c, offsets);
        if (c.Signature is PdfReference signature)
        {
            if (_signing!.Signer is Signer signer)
            {
                Signatures.Finish(output, (int)offsets[signature.Number], signer, _signing.Timestamp);
            }
            else
            {
                Signatures.FinishTimestamp(output, (int)offsets[signature.Number], _signing.Timestamp!);
            }
        }
        return output;
    }

    /// <summary>Writes the edited document to <paramref name="path"/>; see <see cref="ToBytes"/>.</summary>
    public void Save(string path, bool incremental = false) => File.WriteAllBytes(path, ToBytes(incremental));

    /// <summary>
    /// Throws PdfPermissionException if a signature locks a field that was filled in (12.8.2.4), or the
    /// document is certified and its signature does not allow the changes (12.8.2.2): an update would
    /// make it invalid.
    /// </summary>
    private void CheckCertification()
    {
        List<string> filled = _fills.Select(fill => fill.Name).ToList();
        if (_signing is { Node: not null })
        {
            filled.Add(_signing.Name);
        }
        if (filled.Count > 0)
        {
            foreach (FieldLock locked in Signatures.Locks(Reader))
            {
                if (filled.Find(locked.Covers) is string name)
                {
                    throw new PdfPermissionException($"a signature of the document locks the field '{name}'; "
                        + "saved whole, the document loses its signatures");
                }
            }
        }
        if (Signatures.ReadCertification(Reader) is not var (allowed, _))
        {
            return;
        }
        List<EditPage> edited = Edited();
        string? refused = null;
        if (_flatten || Info.ToDictionary() is not null || _layers.Count > 0 || _layerChanges.Count > 0
            || _actions.Any || edited.Exists(p => p.RotationChanged || p.Boxes.Count > 0 || p.Content.Data.Length > 0
                || p.Under.Content.Data.Length > 0 || p.OnOpen is not null || p.OnClose is not null))
        {
            refused = "change its content";
        }
        else if (Arranged)
        {
            refused = "move, delete or add pages";
        }
        else if (edited.Exists(p => p.Fields.Count > 0))
        {
            refused = "add form fields";
        }
        else if (allowed < Certification.Annotations && edited.Exists(p => p.Links.Count > 0 || p.Annotations.Count > 0))
        {
            refused = "add annotations";
        }
        else if (allowed < Certification.FormFilling && _fills.Count > 0)
        {
            refused = "fill in its form";
        }
        else if (allowed < Certification.FormFilling && _signing is { Signer: not null })
        {
            refused = "sign it";
        }
        if (refused is not null)
        {
            throw new PdfPermissionException($"the document's certification signature does not allow you to {refused}; "
                + "saved whole, the document loses its signatures");
        }
    }

    /// <summary>
    /// Throws PdfPermissionException if the changes need a permission the document does not give
    /// (it gives every one to its owner and when not encrypted).
    /// </summary>
    private void CheckPermissions()
    {
        Permission allowed = Reader.Permissions;
        List<EditPage> edited = Edited();
        bool modify = _flatten || Info.ToDictionary() is not null || _layers.Count > 0 || _layerChanges.Count > 0
            || _actions.Any || edited.Exists(p => p.Redactions.Count > 0 || p.RotationChanged || p.Boxes.Count > 0
                || p.Content.Data.Length > 0 || p.Under.Content.Data.Length > 0 || p.OnOpen is not null || p.OnClose is not null);
        bool annotate = edited.Exists(p => p.Links.Count > 0 || p.Annotations.Count > 0);
        bool newFields = edited.Exists(p => p.Fields.Count > 0);
        string? refused = null;
        if (modify && (allowed & Permission.Modify) == 0)
        {
            refused = "change its content";
        }
        else if (Arranged && (allowed & (Permission.Modify | Permission.Assemble)) == 0)
        {
            refused = "move, delete or add pages";
        }
        else if (annotate && (allowed & Permission.Annotate) == 0)
        {
            refused = "add annotations";
        }
        else if (newFields && (allowed & (Permission.Modify | Permission.Annotate)) != (Permission.Modify | Permission.Annotate))
        {
            refused = "add form fields";
        }
        else if (_fills.Count > 0 && (allowed & (Permission.Annotate | Permission.FillForms)) == 0)
        {
            refused = "fill in its form";
        }
        else if (_signing is { Node: null } && (allowed & (Permission.Modify | Permission.Annotate))
            != (Permission.Modify | Permission.Annotate))
        {
            refused = "add a signature field";
        }
        else if (_signing is { Node: not null } && (allowed & (Permission.Annotate | Permission.FillForms)) == 0)
        {
            refused = "sign it";
        }
        else if (_validation.Any(items => items.Count > 0) && (allowed & (Permission.Annotate | Permission.FillForms)) == 0)
        {
            refused = "add validation data";
        }
        if (refused is not null)
        {
            throw new PdfPermissionException(
                $"the document's permissions do not allow you to {refused}; open it with the owner password");
        }
    }

    /// <summary>
    /// An object as it is written: encrypted with the document's keys, if it is encrypted, except
    /// for the encryption dictionary itself (7.6.1).
    /// </summary>
    private PdfObject Seal(int number, int generation, PdfObject obj) =>
        number == Reader.EncryptNumber && number != 0 ? obj : Encrypt(number, generation, obj);

    /// <summary>An object encrypted as object <paramref name="number"/>, if the document is encrypted.</summary>
    private PdfObject Encrypt(int number, int generation, PdfObject obj) =>
        Reader.Security is SecurityHandler security ? security.EncryptObject(obj, number, generation) : obj;

    private PdfDictionary Trailer(int size, PdfObject? info, Func<PdfObject?, PdfObject?>? renumber = null)
    {
        renumber ??= obj => obj;
        var trailer = new PdfDictionary().Set("Size", size).Set("Root", renumber(Reader.Trailer.Get("Root")));
        if (info is not null)
        {
            trailer.Set("Info", renumber(info));
        }
        if (Reader.Trailer.Get("Encrypt") is PdfObject encrypt)
        {
            trailer.Set("Encrypt", renumber(encrypt));
        }
        if (Reader.Trailer.Get("ID") is PdfObject fileId)
        {
            trailer.Set("ID", fileId);
        }
        return trailer;
    }

    /// <summary>
    /// The document written anew, with only the objects it still uses. They are numbered 1, 2, 3...
    /// in the order of their numbers in the edit, so the cross-reference table has no gaps however
    /// sparse the file's numbers were. <paramref name="offsets"/> is filled by those numbers in the edit.
    /// </summary>
    private byte[] Whole(Changes c, Dictionary<int, long> offsets)
    {
        var objects = new SortedDictionary<int, (bool Encryption, PdfObject Object)>();
        var stack = new Stack<PdfObject?>();
        stack.Push(Reader.Trailer.Get("Root"));
        if (c.Info is not null)
        {
            stack.Push(c.Info);
        }
        if (Reader.Trailer.Get("Encrypt") is PdfReference encryptRef)
        {
            stack.Push(encryptRef);
        }
        while (stack.Count > 0)
        {
            PdfObject? obj = stack.Pop();
            switch (obj)
            {
                case PdfReference reference:
                {
                    int number = reference.Number;
                    if (objects.ContainsKey(number))
                    {
                        continue;
                    }
                    PdfObject target;
                    if (number >= c.Start)
                    {
                        if (number - c.Start >= c.Added.Count)
                        {
                            continue; // no such object: the reference means null
                        }
                        target = c.Added[number - c.Start];
                    }
                    else if (c.Replaced.TryGetValue(number, out var replaced))
                    {
                        target = replaced.Object;
                    }
                    else
                    {
                        target = Reader.Get(reference);
                    }
                    if (target is PdfNull)
                    {
                        continue; // a reference to nothing means null (7.3.10)
                    }
                    bool encryption = number == Reader.EncryptNumber && number != 0 && number < c.Start;
                    objects[number] = (encryption, target);
                    stack.Push(target);
                    break;
                }
                case PdfDictionary d:
                    foreach (var (_, value) in d)
                    {
                        stack.Push(value);
                    }
                    break;
                case PdfArray a:
                    foreach (PdfObject item in a)
                    {
                        stack.Push(item);
                    }
                    break;
                case PdfStream s:
                    foreach (var (_, value) in s.Dictionary)
                    {
                        stack.Push(value);
                    }
                    break;
            }
        }

        var numbers = new Dictionary<int, int>();
        foreach (int old in objects.Keys)
        {
            numbers[old] = numbers.Count + 1;
        }
        PdfObject? Renumber(PdfObject? obj)
        {
            switch (obj)
            {
                case PdfReference reference:
                    return numbers.TryGetValue(reference.Number, out int number)
                        ? new PdfReference(number) : PdfNull.Instance;
                case PdfDictionary d:
                {
                    var copy = new PdfDictionary();
                    foreach (var (key, value) in d)
                    {
                        copy.Set(key, Renumber(value)!);
                    }
                    return copy;
                }
                case PdfArray a:
                {
                    var copy = new PdfArray();
                    foreach (PdfObject item in a)
                    {
                        copy.Add(Renumber(item)!);
                    }
                    return copy;
                }
                case PdfStream s:
                    return new PdfStream(s.Data, (PdfDictionary)Renumber(s.Dictionary)!);
                default:
                    return obj;
            }
        }

        using var output = new MemoryStream();
        // A damaged header is not worth keeping; the catalog's version still counts.
        string header = Reader.HeaderVersion;
        bool sound = header.Length == 3 && char.IsAsciiDigit(header[0]) && header[1] == '.' && char.IsAsciiDigit(header[2]);
        PdfObject.WriteAscii(output, "%PDF-" + (sound ? header : "1.7") + "\n");
        output.Write(new byte[] { (byte)'%', 0xE2, 0xE3, 0xCF, 0xD3, (byte)'\n' });
        int size = objects.Count + 1;
        var positions = new long[size];
        foreach (var (old, (encryption, original)) in objects)
        {
            int number = numbers[old];
            PdfObject obj = Renumber(original)!;
            offsets[old] = positions[number] = output.Position;
            WriteObject(output, number, 0, encryption ? obj : Encrypt(number, 0, obj));
        }
        long xref = output.Position;
        PdfObject.WriteAscii(output, $"xref\n0 {size}\n0000000000 65535 f\r\n");
        for (int number = 1; number < size; number++)
        {
            PdfObject.WriteAscii(output, $"{positions[number]:D10} 00000 n\r\n");
        }
        PdfObject.WriteAscii(output, "trailer\n");
        Trailer(size, c.Info, Renumber).WriteTo(output);
        PdfObject.WriteAscii(output, $"\nstartxref\n{xref}\n%%EOF\n");
        return output.ToArray();
    }

    private byte[] Incremental(Changes c, Dictionary<int, long> offsets)
    {
        if (Reader.StartXref is not long startXref)
        {
            throw new PdfSyntaxException("the file's cross-reference information is damaged, so it cannot be "
                + "updated in place; save it whole instead");
        }
        byte[] original = Reader.RawData;
        using var output = new MemoryStream(original.Length + 4096);
        output.Write(original);
        if (original.Length == 0 || original[^1] != '\n')
        {
            output.WriteByte((byte)'\n');
        }
        var entries = new List<(int Number, int Generation, long Offset)>();
        foreach (var (number, (reference, obj)) in c.Replaced)
        {
            entries.Add((number, reference.Generation, output.Position));
            WriteObject(output, number, reference.Generation, Seal(number, reference.Generation, obj));
        }
        for (int i = 0; i < c.Added.Count; i++)
        {
            entries.Add((c.Start + i, 0, output.Position));
            WriteObject(output, c.Start + i, 0, Seal(c.Start + i, 0, c.Added[i]));
        }
        // Below int.MaxValue: ToBytes checked that the update has room.
        int oldSize = Reader.Trailer.Get("Size") is PdfInteger s ? (int)s.Value : 0;
        int size = Math.Max(c.Start + c.Added.Count, oldSize);
        long xref = output.Position;
        if (Reader.XrefIsStream)
        {
            // The update is a cross-reference stream too, which lists itself (7.5.8).
            int number = size;
            size++;
            entries.Add((number, 0, xref));
            PdfDictionary trailer = Trailer(size, c.Info).Set("Prev", startXref);
            int width = Math.Max(1, (64 - System.Numerics.BitOperations.LeadingZeroCount((ulong)xref) + 7) / 8);
            using var data = new MemoryStream();
            foreach (var (_, generation, offset) in entries)
            {
                data.WriteByte(1);
                for (int shift = 8 * (width - 1); shift >= 0; shift -= 8)
                {
                    data.WriteByte((byte)(offset >> shift));
                }
                data.WriteByte((byte)(generation >> 8));
                data.WriteByte((byte)generation);
            }
            var dict = new PdfDictionary().Set("Type", new PdfName("XRef"));
            foreach (var (key, value) in trailer)
            {
                dict.Set(key, value);
            }
            var index = new PdfArray();
            foreach (var (first, count) in Runs(entries))
            {
                index.Add(new PdfInteger(first));
                index.Add(new PdfInteger(count));
            }
            dict.Set("Index", index).Set("W", PdfArray.Of(1, width, 2));
            WriteObject(output, number, 0, new PdfStream(data.ToArray(), dict));
        }
        else
        {
            // Object 0 heads the list of free entries (7.5.4); listing it first also keeps readers
            // from guessing that the numbering is shifted.
            PdfObject.WriteAscii(output, "xref\n0 1\n0000000000 65535 f\r\n");
            int position = 0;
            foreach (var (first, count) in Runs(entries))
            {
                PdfObject.WriteAscii(output, $"{first} {count}\n");
                foreach (var (_, generation, offset) in entries.GetRange(position, count))
                {
                    PdfObject.WriteAscii(output, $"{offset:D10} {generation:D5} n\r\n");
                }
                position += count;
            }
            PdfObject.WriteAscii(output, "trailer\n");
            Trailer(size, c.Info).Set("Prev", startXref).WriteTo(output);
        }
        PdfObject.WriteAscii(output, $"\nstartxref\n{xref}\n%%EOF\n");
        foreach (var (number, _, offset) in entries)
        {
            offsets[number] = offset;
        }
        return output.ToArray();
    }

    /// <summary>Runs of consecutive object numbers, as (first, count), for xref subsections.</summary>
    private static List<(int First, int Count)> Runs(List<(int Number, int Generation, long Offset)> entries)
    {
        var runs = new List<(int First, int Count)>();
        foreach (var (number, _, _) in entries)
        {
            if (runs.Count > 0 && runs[^1].First + runs[^1].Count == number)
            {
                runs[^1] = (runs[^1].First, runs[^1].Count + 1);
            }
            else
            {
                runs.Add((number, 1));
            }
        }
        return runs;
    }

    private static void WriteObject(Stream output, int number, int generation, PdfObject obj)
    {
        PdfObject.WriteAscii(output, $"{number} {generation} obj\n");
        if (obj is PdfStream stream)
        {
            // A copy: writing fills in Length, and the reader's object stays as it was.
            new PdfStream(stream.Data, Copy(stream.Dictionary)).WriteIndirect(output);
        }
        else
        {
            obj.WriteTo(output);
        }
        PdfObject.WriteAscii(output, "\nendobj\n");
    }
}
