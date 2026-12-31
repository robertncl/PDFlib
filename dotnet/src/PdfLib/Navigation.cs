using System.Globalization;
using System.Text;

namespace PdfLib;

/// <summary>How a range of page labels numbers its pages (ISO 32000-1, 12.4.2, Table 159).</summary>
public enum PageLabelStyle
{
    /// <summary>1, 2, 3.</summary>
    Decimal,
    /// <summary>i, ii, iii.</summary>
    LowerRoman,
    /// <summary>I, II, III.</summary>
    UpperRoman,
    /// <summary>a to z, then aa to zz, and so on.</summary>
    LowerLetters,
    /// <summary>A to Z, then AA to ZZ, and so on.</summary>
    UpperLetters,
}

/// <summary>The page boxes besides the media box (ISO 32000-1, 14.11.2).</summary>
public enum PageBox
{
    /// <summary>The region shown and printed.</summary>
    Crop,
    /// <summary>The region to clip to in production, with bleed.</summary>
    Bleed,
    /// <summary>The finished page after trimming.</summary>
    Trim,
    /// <summary>The page's meaningful content.</summary>
    Art,
}

/// <summary>A file embedded in a document (ISO 32000-1, 7.11.4).</summary>
/// <param name="Name">The file's name.</param>
/// <param name="Data">Its contents.</param>
/// <param name="MimeType">Its MIME type, such as <c>text/csv</c>, or null if the file gives none.</param>
/// <param name="Description">Its description, or null.</param>
/// <param name="Relationship">How it relates to the document (<c>AFRelationship</c>), or null.</param>
public sealed record Attachment(string Name, byte[] Data, string? MimeType, string? Description, string? Relationship);

/// <summary>
/// How a viewer should show the document (ISO 32000-1, 12.2, Table 150). Settings left false or
/// null are not written, so the viewer's defaults apply.
/// </summary>
public sealed class ViewerPreferences
{
    private string? _direction;
    private string? _printScaling;
    private string? _duplex;

    /// <summary>Hides the viewer's tool bars.</summary>
    public bool HideToolbar { get; set; }

    /// <summary>Hides the viewer's menu bar.</summary>
    public bool HideMenubar { get; set; }

    /// <summary>Hides the window's user interface, leaving only the pages.</summary>
    public bool HideWindowUI { get; set; }

    /// <summary>Resizes the window to fit the first page.</summary>
    public bool FitWindow { get; set; }

    /// <summary>Puts the window in the middle of the screen.</summary>
    public bool CenterWindow { get; set; }

    /// <summary>Shows the information dictionary's title in the window's title bar, not the file name.</summary>
    public bool DisplayDocTitle { get; set; }

    /// <summary>The reading order: "L2R" or "R2L", or null.</summary>
    public string? Direction
    {
        get => _direction;
        set => _direction = Check(nameof(Direction), value, "L2R", "R2L");
    }

    /// <summary>"None" (print at actual size) or "AppDefault", or null.</summary>
    public string? PrintScaling
    {
        get => _printScaling;
        set => _printScaling = Check(nameof(PrintScaling), value, "None", "AppDefault");
    }

    /// <summary>"Simplex", "DuplexFlipShortEdge" or "DuplexFlipLongEdge", or null.</summary>
    public string? Duplex
    {
        get => _duplex;
        set => _duplex = Check(nameof(Duplex), value, "Simplex", "DuplexFlipShortEdge", "DuplexFlipLongEdge");
    }

    internal static string? Check(string what, string? value, params string[] allowed)
    {
        if (value is not null && Array.IndexOf(allowed, value) < 0)
        {
            throw new ArgumentException($"{what} must be null or one of {string.Join(", ", allowed)}, not '{value}'");
        }
        return value;
    }

    internal PdfDictionary? ToDictionary()
    {
        var d = new PdfDictionary();
        void Flag(string key, bool value)
        {
            if (value)
            {
                d.Set(key, PdfBoolean.True);
            }
        }
        Flag("HideToolbar", HideToolbar);
        Flag("HideMenubar", HideMenubar);
        Flag("HideWindowUI", HideWindowUI);
        Flag("FitWindow", FitWindow);
        Flag("CenterWindow", CenterWindow);
        Flag("DisplayDocTitle", DisplayDocTitle);
        if (Direction is not null)
        {
            d.Set("Direction", new PdfName(Direction));
        }
        if (PrintScaling is not null)
        {
            d.Set("PrintScaling", new PdfName(PrintScaling));
        }
        if (Duplex is not null)
        {
            d.Set("Duplex", new PdfName(Duplex));
        }
        return d.Count > 0 ? d : null;
    }
}

/// <summary>
/// Page labels (12.4.2), page layout and mode (7.7.2), and embedded files (7.11.4, 7.9.6; ISO
/// 19005-3 for PDF/A-3): writing them for <see cref="Document"/>, reading them for
/// <see cref="PdfReader"/>.
/// </summary>
/// <remarks>
/// Untrusted files: the number and name trees are read at most <see cref="MaxTreeDepth"/> levels
/// deep, each node once, and at most <see cref="MaxEntries"/> entries in all; a label's number is
/// written in decimal when letters or Roman numerals would be too long, and a label's prefix is cut
/// to <see cref="MaxPrefix"/> characters (code points), since it is repeated on every page of its
/// range. An attachment's data is decoded once, however many file specifications share it.
/// </remarks>
internal static class Navigation
{
    internal const int MaxTreeDepth = 32;
    internal const int MaxEntries = 100_000;
    /// <summary>The longest page label prefix read, in characters (code points).</summary>
    internal const int MaxPrefix = 256;
    private const int MaxLettered = 26 * 100;
    private const int MaxRoman = 4999;

    internal static readonly string[] PageLayouts =
        { "SinglePage", "OneColumn", "TwoColumnLeft", "TwoColumnRight", "TwoPageLeft", "TwoPageRight" };

    internal static readonly string[] PageModes =
        { "UseNone", "UseOutlines", "UseThumbs", "FullScreen", "UseOC", "UseAttachments" };

    internal static readonly string[] Relationships = { "Source", "Data", "Alternative", "Supplement", "Unspecified" };

    internal static string Code(PageLabelStyle style) => style switch
    {
        PageLabelStyle.Decimal => "D",
        PageLabelStyle.LowerRoman => "r",
        PageLabelStyle.UpperRoman => "R",
        PageLabelStyle.LowerLetters => "a",
        _ => "A",
    };

    internal static string Key(PageBox box) => box switch
    {
        PageBox.Crop => "CropBox",
        PageBox.Bleed => "BleedBox",
        PageBox.Trim => "TrimBox",
        _ => "ArtBox",
    };

    private static PageLabelStyle? StyleOf(string code) => code switch
    {
        "D" => PageLabelStyle.Decimal,
        "r" => PageLabelStyle.LowerRoman,
        "R" => PageLabelStyle.UpperRoman,
        "a" => PageLabelStyle.LowerLetters,
        "A" => PageLabelStyle.UpperLetters,
        _ => null,
    };

    internal sealed record Label(int Page, PageLabelStyle? Style, string Prefix, int Start)
    {
        internal PdfDictionary ToDictionary()
        {
            var d = new PdfDictionary();
            if (Style is PageLabelStyle style)
            {
                d.Set("S", new PdfName(Code(style)));
            }
            if (Prefix.Length > 0)
            {
                d.Set("P", PdfString.Text(Prefix));
            }
            if (Start != 1)
            {
                d.Set("St", Start);
            }
            return d;
        }
    }

    internal sealed record NewFile(string Name, byte[] Data, string? MimeType, string? Description, string? Relationship,
        DateTimeOffset? Modified);

    internal static Label NewLabel(int page, PageLabelStyle? style, string? prefix, int start)
    {
        if (page < 0)
        {
            throw new ArgumentOutOfRangeException(nameof(page), "a page label starts at a zero-based page index");
        }
        if (start < 1)
        {
            throw new ArgumentOutOfRangeException(nameof(start), "a page label's first number must be at least 1");
        }
        return new Label(page, style, prefix ?? "", start);
    }

    internal static NewFile NewAttachment(string name, byte[] data, string? mimeType, string? description,
        string? relationship, DateTimeOffset? modified)
    {
        if (string.IsNullOrEmpty(name))
        {
            throw new ArgumentException("an attachment needs a name");
        }
        ArgumentNullException.ThrowIfNull(data);
        if (mimeType is not null && (mimeType.Any(c => c >= 0x80) || !mimeType.Contains('/') || mimeType.Contains(' ')))
        {
            throw new ArgumentException($"not a MIME type: '{mimeType}'");
        }
        if (relationship is not null && Array.IndexOf(Relationships, relationship) < 0)
        {
            throw new ArgumentException(
                $"relationship must be one of {string.Join(", ", Relationships)}, not '{relationship}'");
        }
        return new NewFile(name, (byte[])data.Clone(), mimeType, description, relationship, modified);
    }

    /// <summary>The PageLabels number tree (7.9.7): one node with every range, by page.</summary>
    internal static PdfDictionary PageLabelsTree(IEnumerable<Label> labels)
    {
        var nums = new PdfArray();
        foreach (Label label in labels.OrderBy(l => l.Page))
        {
            nums.Add(label.Page);
            nums.Add(label.ToDictionary());
        }
        return new PdfDictionary().Set("Nums", nums);
    }

    /// <summary>
    /// Writes each file's stream and file specification, in the order they were attached; returns
    /// the EmbeddedFiles name tree and the file specifications.
    /// </summary>
    internal static (PdfDictionary Tree, List<PdfReference> Specs) WriteFiles(Func<PdfObject, PdfReference> add,
        List<NewFile> files, bool pdfa3)
    {
        var specs = new List<(byte[] Key, PdfReference Ref)>();
        foreach (NewFile f in files)
        {
            var parameters = new PdfDictionary().Set("Size", f.Data.Length);
            if (f.Modified is DateTimeOffset modified)
            {
                parameters.Set("ModDate", new PdfString(Encoding.ASCII.GetBytes(Signatures.PdfDate(modified))));
            }
            PdfReference streamRef = add(new PdfStream(f.Data, new PdfDictionary()
                .Set("Type", new PdfName("EmbeddedFile"))
                .Set("Subtype", new PdfName(f.MimeType ?? "application/octet-stream"))
                .Set("Params", parameters)));
            PdfString name = PdfString.Text(f.Name);
            var spec = new PdfDictionary().Set("Type", new PdfName("Filespec")).Set("F", name).Set("UF", name)
                .Set("EF", new PdfDictionary().Set("F", streamRef).Set("UF", streamRef));
            if (!string.IsNullOrEmpty(f.Description))
            {
                spec.Set("Desc", PdfString.Text(f.Description));
            }
            if (f.Relationship is not null || pdfa3)
            {
                spec.Set("AFRelationship", new PdfName(f.Relationship ?? "Unspecified"));
            }
            specs.Add((name.Value.ToArray(), add(spec)));
        }
        var names = new PdfArray();
        // Name trees are sorted by key (7.9.6); OrderBy is stable, as Python's sort.
        foreach (var (key, reference) in specs.OrderBy(s => s.Key, ByteComparer.Instance))
        {
            names.Add(new PdfString(key));
            names.Add(reference);
        }
        return (new PdfDictionary().Set("Names", names), specs.Select(s => s.Ref).ToList());
    }

    private sealed class ByteComparer : IComparer<byte[]>
    {
        internal static readonly ByteComparer Instance = new();

        public int Compare(byte[]? x, byte[]? y) => x.AsSpan().SequenceCompareTo(y.AsSpan());
    }

    // -- reading ------------------------------------------------------------------

    /// <summary>
    /// The (key, value) pairs of a name tree (<paramref name="key"/> "Names") or number tree
    /// ("Nums"), in tree order, each node read once.
    /// </summary>
    internal static List<(PdfObject? Key, PdfObject? Value)> TreeEntries(PdfReader reader, PdfObject? root, string key)
    {
        var output = new List<(PdfObject?, PdfObject?)>();
        var stack = new Stack<(PdfObject? Ref, int Depth)>();
        stack.Push((root, 0));
        var visited = new HashSet<int>();
        var lists = new HashSet<PdfArray>(ReferenceEqualityComparer.Instance); // those read: nodes can share one
        while (stack.Count > 0 && output.Count < MaxEntries)
        {
            var (reference, depth) = stack.Pop();
            if (reference is PdfReference r && !visited.Add(r.Number))
            {
                continue;
            }
            if (reader.Resolve(reference) is not PdfDictionary node)
            {
                continue;
            }
            if (reader.Resolve(node.Get(key)) is PdfArray pairs && lists.Add(pairs))
            {
                for (int i = 0; i + 1 < pairs.Count && i < 2 * MaxEntries; i += 2)
                {
                    output.Add((reader.Resolve(pairs[i]), pairs[i + 1]));
                }
            }
            if (reader.Resolve(node.Get("Kids")) is PdfArray kids && depth < MaxTreeDepth && lists.Add(kids))
            {
                for (int i = kids.Count - 1; i >= 0; i--)
                {
                    stack.Push((kids[i], depth + 1));
                }
            }
        }
        return output.Count > MaxEntries ? output.GetRange(0, MaxEntries) : output;
    }

    private static string Roman(int number)
    {
        int[] values = { 1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1 };
        string[] letters = { "m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i" };
        var output = new StringBuilder();
        for (int i = 0; i < values.Length; i++)
        {
            for (; number >= values[i]; number -= values[i])
            {
                output.Append(letters[i]);
            }
        }
        return output.ToString();
    }

    /// <summary>A page's label: its range's prefix, then its number in the range's style.</summary>
    internal static string FormatLabel(PageLabelStyle? style, string prefix, long number)
    {
        if (style is not PageLabelStyle s)
        {
            return prefix;
        }
        string text;
        bool roman = s is PageLabelStyle.LowerRoman or PageLabelStyle.UpperRoman;
        bool letters = s is PageLabelStyle.LowerLetters or PageLabelStyle.UpperLetters;
        if (roman && number <= MaxRoman)
        {
            text = Roman((int)number);
        }
        else if (letters && number <= MaxLettered)
        {
            // a to z, then aa to zz, and so on (Table 159).
            text = new string((char)('a' + (number - 1) % 26), (int)((number - 1) / 26 + 1));
        }
        else
        {
            text = number.ToString(CultureInfo.InvariantCulture);
        }
        bool upper = s is PageLabelStyle.UpperRoman or PageLabelStyle.UpperLetters;
        return prefix + (upper ? text.ToUpperInvariant() : text);
    }

    /// <summary>
    /// The document's page label ranges, which cover its <paramref name="count"/> pages in order: each
    /// one's first page, style, prefix and first number.
    /// </summary>
    internal static List<(int First, PageLabelStyle? Style, string Prefix, long Start)> LabelRanges(PdfReader reader, int count)
    {
        var ranges = new List<(int First, PageLabelStyle? Style, string Prefix, long Start)>();
        foreach (var (key, value) in TreeEntries(reader, reader.Catalog.Get("PageLabels"), "Nums"))
        {
            if (key is not PdfInteger k || k.Value < 0 || k.Value >= count || reader.Resolve(value) is not PdfDictionary label)
            {
                continue;
            }
            PageLabelStyle? style = reader.Resolve(label.Get("S")) is PdfName s ? StyleOf(s.Value) : null;
            string prefix = reader.Resolve(label.Get("P")) is PdfString p ? CutPrefix(p.ToText()) : "";
            long start = reader.Resolve(label.Get("St")) is PdfInteger st && st.Value >= 1 && st.Value <= int.MaxValue
                ? st.Value : 1;
            ranges.Add(((int)k.Value, style, prefix, start));
        }
        ranges = ranges.OrderBy(r => r.First).ToList(); // stable, as Python's sort
        if (ranges.Count == 0 || ranges[0].First != 0)
        {
            ranges.Insert(0, (0, PageLabelStyle.Decimal, "", 1)); // pages before any range: numbered from 1
        }
        return ranges;
    }

    internal static List<string> ReadPageLabels(PdfReader reader)
    {
        int count = reader.Pages.Count;
        var ranges = LabelRanges(reader, count);
        var labels = new List<string>();
        for (int i = 0; i < ranges.Count; i++)
        {
            var (first, style, prefix, start) = ranges[i];
            int end = i + 1 < ranges.Count ? ranges[i + 1].First : count;
            for (int page = first; page < end; page++)
            {
                labels.Add(FormatLabel(style, prefix, start + page - first));
            }
        }
        return labels.Count > count ? labels.GetRange(0, count) : labels;
    }

    /// <summary>The first <see cref="MaxPrefix"/> code points of a prefix.</summary>
    private static string CutPrefix(string prefix)
    {
        int end = 0;
        for (int count = 0; end < prefix.Length && count < MaxPrefix; count++)
        {
            end += char.IsSurrogatePair(prefix, end) ? 2 : 1;
        }
        return end < prefix.Length ? prefix[..end] : prefix;
    }

    internal static List<Attachment> ReadAttachments(PdfReader reader)
    {
        var output = new List<Attachment>();
        if (reader.Resolve(reader.Catalog.Get("Names")) is not PdfDictionary names)
        {
            return output;
        }
        // File specifications may share a stream: decode it once.
        var decoded = new Dictionary<PdfStream, byte[]>(ReferenceEqualityComparer.Instance);
        foreach (var (key, value) in TreeEntries(reader, names.Get("EmbeddedFiles"), "Names"))
        {
            if (reader.Resolve(value) is not PdfDictionary spec || reader.Resolve(spec.Get("EF")) is not PdfDictionary files)
            {
                continue;
            }
            PdfObject? file = files.ContainsKey("UF") ? reader.Resolve(files.Get("UF")) : reader.Resolve(files.Get("F"));
            if (file is not PdfStream stream)
            {
                continue;
            }
            string? name = null;
            foreach (string entry in new[] { "UF", "F" })
            {
                if (reader.Resolve(spec.Get(entry)) is PdfString text)
                {
                    name = text.ToText();
                    break;
                }
            }
            name ??= key is PdfString k ? k.ToText() : "";
            string? mimeType = reader.Resolve(stream.Dictionary.Get("Subtype")) is PdfName s ? PdfName.Text(s.Value) : null;
            string? description = reader.Resolve(spec.Get("Desc")) is PdfString d ? d.ToText() : null;
            string? relationship = reader.Resolve(spec.Get("AFRelationship")) is PdfName r ? PdfName.Text(r.Value) : null;
            if (!decoded.TryGetValue(stream, out byte[]? data))
            {
                data = reader.DecodeStream(stream);
                decoded[stream] = data;
            }
            output.Add(new Attachment(name, data, mimeType, description, relationship));
        }
        return output;
    }
}
