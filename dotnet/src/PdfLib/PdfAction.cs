using System.Text;

namespace PdfLib;

/// <summary>
/// What a click on a link, opening a page or opening the document does (ISO 32000-1:2008, 12.6). Make one with a
/// function here, and give it to a link, a bookmark, a page or the document.
/// </summary>
/// <example>
/// <code>
/// page.AddActionLink(72, 700, 90, 16, PdfAction.GoToFile("annex.pdf", 2), "The annex");
/// page.AddActionLink(72, 670, 90, 16, PdfAction.Named("Print"), "Print this");
/// doc.AddBookmark("Our web site", PdfAction.Uri("https://example.com"));
/// page.OnOpen = PdfAction.SetLayers(show: new[] { plan });
/// doc.OpenAction = PdfAction.GoTo(page, 500).Then(PdfAction.JavaScript("app.alert('Welcome');"));
/// doc.AddScript("helpers", "function twice(x) { return 2 * x; }");
/// </code>
/// </example>
/// <remarks>
/// An action can be used in several places of one document. <see cref="PdfReader.GetActions"/> lists those of a file.
/// </remarks>
public sealed class PdfAction
{
    /// <summary>Gives the references of the pages and layers that an action names, when it is written.</summary>
    internal sealed record Context(Func<Page, PdfReference> Page, Func<Layer, PdfReference> Layer);

    private static readonly string[] Names = { "NextPage", "PrevPage", "FirstPage", "LastPage", "Print" };

    private readonly Action<PdfDictionary, Context> _entries;
    private IReadOnlyList<Page> _pages = Array.Empty<Page>();
    private IReadOnlyList<Layer> _layers = Array.Empty<Layer>();
    private IReadOnlyList<PdfAction> _following = Array.Empty<PdfAction>();

    private PdfAction(string kind, Action<PdfDictionary, Context> entries)
    {
        Kind = kind;
        _entries = entries;
    }

    /// <summary>The type of the action, as the file has it: <c>"URI"</c>, <c>"JavaScript"</c>...</summary>
    public string Kind { get; }

    /// <summary>The command of a named action, such as <c>"NextPage"</c>; else null.</summary>
    public string? Command { get; private init; }

    /// <summary>What describes a link that has no other description, or null.</summary>
    internal string? Address { get; private init; }

    /// <summary>This action, and <paramref name="actions"/> after it (12.6.2, Next).</summary>
    public PdfAction Then(params PdfAction[] actions)
    {
        ArgumentNullException.ThrowIfNull(actions);
        if (actions.Any(action => action is null))
        {
            throw new ArgumentException("an action can be followed by actions only", nameof(actions));
        }
        return new PdfAction(Kind, _entries)
        {
            Command = Command,
            Address = Address,
            _pages = _pages,
            _layers = _layers,
            _following = _following.Concat(actions).ToArray(),
        };
    }

    // -- the types of actions --------------------------------------------------------------------

    /// <summary>
    /// Opens an address, such as that of a web page (12.6.4.7): printable ASCII, other characters percent-encoded.
    /// </summary>
    public static PdfAction Uri(string uri)
    {
        PdfString value = CheckUri(uri);
        return new PdfAction("URI", (d, _) => d.Set("URI", value)) { Address = uri };
    }

    private static PdfString CheckUri(string uri)
    {
        if (string.IsNullOrEmpty(uri) || uri.Any(c => c < 0x20 || c > 0x7E))
        {
            throw new ArgumentException("a link's URI is printable ASCII; percent-encode other characters", nameof(uri));
        }
        return new PdfString(Encoding.ASCII.GetBytes(uri));
    }

    /// <summary>
    /// Goes to a page of the document (12.6.4.2): with <paramref name="top"/>, to that height of it; else to the
    /// whole page.
    /// </summary>
    public static PdfAction GoTo(Page page, double? top = null)
    {
        ArgumentNullException.ThrowIfNull(page);
        Document.CheckTop(top);
        return new PdfAction("GoTo", (d, context) => d.Set("D", Document.Destination(context.Page(page), top)))
        {
            _pages = new[] { page },
        };
    }

    /// <summary>
    /// Goes to a page of another PDF file (12.6.4.3), by its index from zero: with <paramref name="top"/>, to that
    /// height of it. <paramref name="file"/> is a path from where this file is, with <c>/</c> between folders.
    /// <paramref name="newWindow"/> says whether to open it in a window of its own; null leaves that to the viewer.
    /// </summary>
    public static PdfAction GoToFile(string file, int page = 0, double? top = null, bool? newWindow = null)
    {
        CheckPath(file);
        if (page < 0)
        {
            throw new ArgumentOutOfRangeException(nameof(page), "a page of another file is its index, from zero");
        }
        Document.CheckTop(top);
        return new PdfAction("GoToR", (d, _) => Window(d.Set("F", FileOf(file)).Set("D", top is null
            ? PdfArray.Of(page, new PdfName("Fit")) : PdfArray.Of(page, new PdfName("XYZ"), null, top, null)), newWindow))
        {
            Address = file,
        };
    }

    /// <summary>
    /// Opens a file with the application that it is for (12.6.4.5); viewers ask the user first, or refuse. The
    /// arguments are as for <see cref="GoToFile"/>.
    /// </summary>
    public static PdfAction Launch(string file, bool? newWindow = null)
    {
        CheckPath(file);
        return new PdfAction("Launch", (d, _) => Window(d.Set("F", FileOf(file)), newWindow)) { Address = file };
    }

    /// <summary>
    /// Does what a command of the viewer does (12.6.4.11): <c>"NextPage"</c>, <c>"PrevPage"</c>,
    /// <c>"FirstPage"</c>, <c>"LastPage"</c>, or <c>"Print"</c>, which the standard does not name but viewers know.
    /// </summary>
    public static PdfAction Named(string name)
    {
        if (!Names.Contains(name))
        {
            throw new ArgumentException($"a named action is one of {string.Join(", ", Names)}, got '{name}'", nameof(name));
        }
        return new PdfAction("Named", (d, _) => d.Set("N", new PdfName(name))) { Command = name };
    }

    /// <summary>Runs a script (12.6.4.16), if the viewer runs scripts; many do not.</summary>
    public static PdfAction JavaScript(string code)
    {
        if (string.IsNullOrEmpty(code))
        {
            throw new ArgumentException("a script needs code", nameof(code));
        }
        return new PdfAction("JavaScript", (d, _) => d.Set("JS", PdfString.Text(code)));
    }

    /// <summary>
    /// Sends the values of the form to an address (12.7.5.2) as <c>"fdf"</c>, <c>"xfdf"</c>, <c>"html"</c> (as a web
    /// page's form does) or <c>"pdf"</c> (the whole file). <paramref name="fields"/> are the full names of those to
    /// send, or with <paramref name="exclude"/> of those not to send; without it, all are sent.
    /// <paramref name="includeEmpty"/> sends those without a value too.
    /// </summary>
    public static PdfAction SubmitForm(string uri, string format = "fdf", IEnumerable<string>? fields = null,
        bool exclude = false, bool includeEmpty = false)
    {
        PdfString url = CheckUri(uri);
        int flags = format switch // the bits of the flags (Table 237)
        {
            "fdf" => 0,
            "html" => 1 << 2,
            "xfdf" => 1 << 5,
            "pdf" => 1 << 8,
            _ => throw new ArgumentException($"a form is sent as one of fdf, html, xfdf, pdf, got '{format}'", nameof(format)),
        };
        flags |= (includeEmpty ? 1 << 1 : 0) | (exclude ? 1 : 0);
        string[] names = CheckFields(fields, exclude);
        return new PdfAction("SubmitForm", (d, _) => Fields(d.Set("F", new PdfDictionary()
            .Set("Type", new PdfName("Filespec")).Set("FS", new PdfName("URL")).Set("F", url)), names, flags))
        {
            Address = uri,
        };
    }

    /// <summary>
    /// Gives the fields their default values again (12.7.5.3): those with the full names <paramref name="fields"/>,
    /// or with <paramref name="exclude"/> all but those; without it, all.
    /// </summary>
    public static PdfAction ResetForm(IEnumerable<string>? fields = null, bool exclude = false)
    {
        string[] names = CheckFields(fields, exclude);
        return new PdfAction("ResetForm", (d, _) => Fields(d, names, exclude ? 1 : 0));
    }

    /// <summary>Hides form fields, by their full names, or shows them (12.6.4.10).</summary>
    public static PdfAction Hide(IEnumerable<string> fields, bool hidden = true)
    {
        string[] names = fields.ToArray();
        if (names.Length == 0)
        {
            throw new ArgumentException("name the fields to hide or show", nameof(fields));
        }
        return new PdfAction("Hide", (d, _) => d.Set("T", Texts(names)).Set("H", hidden ? PdfBoolean.True : PdfBoolean.False));
    }

    /// <summary>
    /// Shows and hides layers of the document, and changes those in <paramref name="toggle"/> from the one to the
    /// other (12.6.4.12).
    /// </summary>
    public static PdfAction SetLayers(IEnumerable<Layer>? show = null, IEnumerable<Layer>? hide = null,
        IEnumerable<Layer>? toggle = null)
    {
        var listed = new[] { ("ON", show), ("OFF", hide), ("Toggle", toggle) }
            .Select(entry => (State: entry.Item1, Layers: (entry.Item2 ?? Enumerable.Empty<Layer>()).ToArray())).ToArray();
        Layer[] all = listed.SelectMany(entry => entry.Layers).ToArray();
        if (all.Length == 0 || all.Contains(null!))
        {
            throw new ArgumentException("name the layers to show or hide");
        }
        return new PdfAction("SetOCGState", (d, context) => d.Set("State", new PdfArray(listed
            .Where(entry => entry.Layers.Length > 0)
            .SelectMany(entry => entry.Layers.Select(layer => (object)context.Layer(layer)).Prepend(new PdfName(entry.State))))))
        {
            _layers = all,
        };
    }

    // -- writing ---------------------------------------------------------------------------------

    /// <summary>This action and those after it.</summary>
    internal IEnumerable<PdfAction> All()
    {
        var stack = new Stack<PdfAction>();
        stack.Push(this);
        while (stack.TryPop(out PdfAction? action))
        {
            yield return action;
            for (int i = action._following.Count - 1; i >= 0; i--)
            {
                stack.Push(action._following[i]);
            }
        }
    }

    /// <summary>
    /// Returns <paramref name="action"/>, which may be null, unless it names a page or layer that is not
    /// <paramref name="owner"/>'s.
    /// </summary>
    internal static PdfAction? Check(PdfAction? action, IPageOwner owner)
    {
        foreach (PdfAction next in action?.All() ?? Enumerable.Empty<PdfAction>())
        {
            foreach (Page page in next._pages)
            {
                owner.CheckPage(page);
            }
            if (next._layers.Any(layer => layer.Owner != owner))
            {
                throw new ArgumentException("the layer belongs to another document", nameof(action));
            }
        }
        return action;
    }

    internal PdfDictionary ToDictionary(Context context)
    {
        var d = new PdfDictionary().Set("S", new PdfName(Kind));
        _entries(d, context);
        if (_following.Count > 0)
        {
            d.Set("Next", _following.Count == 1 ? _following[0].ToDictionary(context)
                : new PdfArray(_following.Select(action => action.ToDictionary(context))));
        }
        return d;
    }

    /// <summary>The additional actions (12.6.3) of a page, or null if it has none.</summary>
    internal static PdfDictionary? Events(Page page, Context context)
    {
        if (page.OnOpen is null && page.OnClose is null)
        {
            return null;
        }
        var events = new PdfDictionary();
        if (page.OnOpen is not null)
        {
            events.Set("O", page.OnOpen.ToDictionary(context));
        }
        return page.OnClose is null ? events : events.Set("C", page.OnClose.ToDictionary(context));
    }

    private static string[] CheckFields(IEnumerable<string>? fields, bool exclude)
    {
        string[] names = fields?.ToArray() ?? Array.Empty<string>();
        if (names.Length == 0 && (exclude || fields is not null))
        {
            throw new ArgumentException(exclude ? "name the fields to exclude"
                : "name at least one field, or leave the fields out for all of them", nameof(fields));
        }
        return names;
    }

    /// <summary>The entries that say which fields an action on a form is for, none if for all, and how.</summary>
    private static void Fields(PdfDictionary d, string[] names, int flags)
    {
        if (names.Length > 0)
        {
            d.Set("Fields", Texts(names));
        }
        if (flags != 0)
        {
            d.Set("Flags", flags);
        }
    }

    private static PdfArray Texts(string[] names) => new(names.Select(PdfString.Text));

    private static void CheckPath(string file)
    {
        if (string.IsNullOrEmpty(file))
        {
            throw new ArgumentException("the action needs the path of a file", nameof(file));
        }
    }

    /// <summary>A file specification (7.11.3).</summary>
    private static PdfDictionary FileOf(string file) => new PdfDictionary().Set("Type", new PdfName("Filespec"))
        .Set("F", PdfString.Text(file)).Set("UF", PdfString.Text(file));

    private static void Window(PdfDictionary d, bool? newWindow)
    {
        if (newWindow is bool value)
        {
            d.Set("NewWindow", value ? PdfBoolean.True : PdfBoolean.False);
        }
    }

    /// <inheritdoc/>
    public override string ToString() => $"PdfAction({Kind})";

    /// <summary>The actions of a document as a whole, new or edited.</summary>
    internal sealed class Acting
    {
        private readonly Dictionary<PdfString, PdfObject> _scripts = new();

        internal PdfAction? Open { get; set; }

        internal bool HasScripts => _scripts.Count > 0;

        internal bool Any => Open is not null || HasScripts;

        internal void AddScript(string name, string code)
        {
            if (string.IsNullOrEmpty(name))
            {
                throw new ArgumentException("a script of the document needs a name", nameof(name));
            }
            PdfDictionary script = JavaScript(code).ToDictionary(null!);
            if (!_scripts.TryAdd(PdfString.Text(name), script))
            {
                throw new ArgumentException($"the document already has a script called '{name}'", nameof(name));
            }
        }

        /// <summary>
        /// The names and actions of a JavaScript name tree (7.7.4), in the order that it needs.
        /// <paramref name="others"/> are those that the document has: one with the name of a new one is left out.
        /// </summary>
        internal PdfDictionary Tree(IEnumerable<KeyValuePair<PdfString, PdfObject>> others)
        {
            List<KeyValuePair<PdfString, PdfObject>> all = _scripts
                .Concat(others.Where(other => !_scripts.ContainsKey(other.Key))).ToList();
            all.Sort((a, b) => a.Key.Value.Span.SequenceCompareTo(b.Key.Value.Span));
            return new PdfDictionary().Set("Names", new PdfArray(all.SelectMany(entry =>
                new object[] { new PdfString(entry.Key.Value.ToArray()), entry.Value })));
        }
    }
}
