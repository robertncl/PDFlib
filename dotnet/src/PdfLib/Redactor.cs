using System.Text;

namespace PdfLib;

/// <summary>
/// Redaction: rewrites content streams without what lies in areas of the page (in default user
/// space). Glyphs that touch an area are taken out of the text, and the text after them keeps its
/// place; images have the pixels under an area set to zero when they can be decoded (8-bit gray,
/// RGB or CMYK), and are removed whole otherwise, as inline images are; subpaths under an area are
/// removed, except that filled rectangles that are not rotated or skewed keep the parts outside the
/// areas; forms that reach into an area are rewritten as new copies. See
/// <see cref="EditPage.Redact"/>.
/// </summary>
internal sealed class Redactor
{
    private static readonly double[] Everywhere =
        { double.NegativeInfinity, double.NegativeInfinity, double.PositiveInfinity, double.PositiveInfinity };
    private static readonly HashSet<string> Paint = new() { "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n" };
    private static readonly HashSet<string> Strokes = new() { "S", "s", "B", "B*", "b", "b*" };
    private static readonly HashSet<string> FillsOnly = new() { "f", "F", "f*" };

    private readonly PdfReader _reader;
    private readonly List<double[]> _areas;
    private readonly Func<PdfObject, PdfReference> _add;
    private readonly Action<PdfObject> _copied;
    private readonly TextExtractor.Extractor _extractor; // fonts, decoded forms and the limits on work
    private readonly Stack<int> _forms = new();
    // The images seen: null if they cannot be blanked.
    private readonly Dictionary<PdfStream, Picture?> _pictures = new(ReferenceEqualityComparer.Instance);
    // The samples of the last image, soft mask and stencil mask; and how much they all decoded to.
    private readonly (PdfStream? Stream, byte[]? Samples)[] _last = new (PdfStream?, byte[]?)[3];
    private readonly PageImage.Lookups _lookups = new();
    // Copies made, by stream and matrix: an image or form drawn again the same way is copied once
    // (null: drawn no more).
    private readonly Dictionary<PdfStream, Dictionary<(double, double, double, double, double, double), PdfReference?>> _copies =
        new(ReferenceEqualityComparer.Instance);

    /// <summary>Entries of property lists (14.6) and structure elements (14.7.2) that can repeat their content.</summary>
    internal static readonly string[] Words = { "Alt", "ActualText", "E", "T", "Contents", "Phoneme", "AF" };

    /// <summary>Entries of a stream that are not for a copy with other data.</summary>
    private static readonly string[] Stale = { "Filter", "DecodeParms", "Length", "PieceInfo", "Metadata", "AF", "Ref" };

    /// <summary>
    /// Marked content open while the content is rewritten: the form it is in and its MCID, where its
    /// BDC operation is in the output, and its property list with the name it has in the resources.
    /// </summary>
    private sealed record Mark((int, long)? Key, int Start, int End, PdfObject? Tag, PdfDictionary? Properties, string? Name)
    {
        internal bool Hit { get; set; } // whether something in it was removed
    }

    private readonly List<Mark> _marks = new(); // open now, through the forms being rewritten
    private int _removals; // how often something was removed
    private readonly Dictionary<PdfStream, HashSet<(double, double, double, double, double, double)>> _emptied =
        new(ReferenceEqualityComparer.Instance); // the copies that something was removed from

    /// <summary>What redacting a page leaves to do in the structure tree.</summary>
    internal sealed class Traces
    {
        /// <summary>The marked content something was removed from: the form's object number (0 for the page) and MCID.</summary>
        internal HashSet<(int Form, long Mcid)> HitMarks { get; } = new();

        /// <summary>What images and forms the page drew are now, by object number: a copy, or null for no more.</summary>
        internal Dictionary<int, PdfReference?> Replaced { get; } = new();
    }

    internal Traces Found { get; } = new();

    /// <summary>Notes that something was removed from the marked content open now.</summary>
    private void Removed()
    {
        _removals++;
        for (int i = _marks.Count - 1; i >= 0 && !_marks[i].Hit; i--) // if one is hit, so are those around it
        {
            _marks[i].Hit = true;
            if (_marks[i].Key is { } key)
            {
                Found.HitMarks.Add(key);
            }
        }
    }

    private Mark MakeMark(string op, IReadOnlyList<PdfObject> args, PdfDictionary? resources, int start, int end)
    {
        PdfObject? properties = op == "BDC" && args.Count > 0 ? args[^1] : null;
        string? name = null;
        if (properties is PdfName n)
        {
            name = n.Value;
            properties = resources is not null && _reader.Resolve(resources.Get("Properties")) is PdfDictionary lists
                ? _reader.Resolve(lists.Get(name)) : null;
        }
        if (properties is not PdfDictionary d)
        {
            return new Mark(null, start, end, null, null, null);
        }
        (int, long)? key = _reader.Resolve(d.Get("MCID")) is PdfInteger mcid
            ? (_forms.Count > 0 ? _forms.Peek() : 0, mcid.Value) : null;
        return new Mark(key, start, end, args[0], d, name);
    }

    internal static PdfDictionary WithoutWords(PdfDictionary d) => Without(d, Words);

    internal static PdfDictionary Without(PdfDictionary d, IEnumerable<string> keys)
    {
        PdfDictionary copy = Copy(d);
        foreach (string key in keys)
        {
            copy.Remove(key);
        }
        return copy;
    }

    /// <summary>The content and the resources it needs (null if unchanged).</summary>
    internal readonly record struct Result(byte[] Content, PdfDictionary? Resources);

    /// <summary>
    /// <paramref name="add"/> makes an object of the new file, and <paramref name="copied"/> counts what is
    /// copied from the old one: many copies can be made of one big object.
    /// </summary>
    internal Redactor(PdfReader reader, List<double[]> areas, Func<PdfObject, PdfReference> add, Action<PdfObject> copied)
    {
        _reader = reader;
        _areas = areas;
        _add = add;
        _copied = copied;
        _extractor = new TextExtractor.Extractor(reader) { Boxes = true };
    }

    private static (double X, double Y) Apply(double[] m, double x, double y) =>
        (x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5]);

    /// <summary>The bounding box of a rectangle mapped by <paramref name="m"/>.</summary>
    internal static double[] Box(double[] m, double x0, double y0, double x1, double y1) =>
        Bounds(new[] { Apply(m, x0, y0), Apply(m, x1, y0), Apply(m, x0, y1), Apply(m, x1, y1) });

    /// <summary>The bounding box of some points: everywhere if one of them is too far out for a number.</summary>
    private static double[] Bounds(IReadOnlyList<(double X, double Y)> points)
    {
        double minX = double.PositiveInfinity, minY = double.PositiveInfinity;
        double maxX = double.NegativeInfinity, maxY = double.NegativeInfinity;
        for (int i = 0; i < points.Count; i++)
        {
            (double px, double py) = points[i];
            if (!double.IsFinite(px) || !double.IsFinite(py))
            {
                return Everywhere;
            }
            minX = Math.Min(minX, px);
            minY = Math.Min(minY, py);
            maxX = Math.Max(maxX, px);
            maxY = Math.Max(maxY, py);
        }
        return new[] { minX, minY, maxX, maxY };
    }

    /// <summary>
    /// How far from its place text may be, if it was as far as <paramref name="loose"/> and may be up to (x, y)
    /// further on.
    /// </summary>
    private static double[] Further(double[]? loose, double x, double y)
    {
        loose ??= new double[4];
        return new[]
        {
            loose[0] + Math.Min(x, 0.0), loose[1] + Math.Min(y, 0.0), loose[2] + Math.Max(x, 0.0), loose[3] + Math.Max(y, 0.0),
        };
    }

    internal static bool Hits(double[] box, List<double[]> areas)
    {
        foreach (double[] a in areas)
        {
            if (box[0] <= a[2] && a[0] <= box[2] && box[1] <= a[3] && a[1] <= box[3])
            {
                return true;
            }
        }
        return false;
    }

    private static double[]? Invert(double[] m)
    {
        double det = m[0] * m[3] - m[1] * m[2];
        if (Math.Abs(det) < 1e-12)
        {
            return null;
        }
        double[] inverse =
        {
            m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det,
            (m[1] * m[4] - m[0] * m[5]) / det,
        };
        return double.IsFinite(det) && inverse.All(double.IsFinite) ? inverse : null;
    }

    /// <summary>What is left of <paramref name="rect"/> outside the areas, as rectangles.</summary>
    private List<double[]> Subtract(double[] rect)
    {
        var pieces = new List<double[]> { rect };
        foreach (double[] a in _areas)
        {
            var output = new List<double[]>();
            foreach (double[] p in pieces)
            {
                double x0 = p[0], y0 = p[1], x1 = p[2], y1 = p[3];
                if (!(x0 < a[2] && a[0] < x1 && y0 < a[3] && a[1] < y1))
                {
                    output.Add(p);
                    continue;
                }
                if (y0 < a[1])
                {
                    output.Add(new[] { x0, y0, x1, a[1] });
                }
                if (a[3] < y1)
                {
                    output.Add(new[] { x0, a[3], x1, y1 });
                }
                double low = Math.Max(y0, a[1]);
                double high = Math.Min(y1, a[3]);
                if (x0 < a[0])
                {
                    output.Add(new[] { x0, low, a[0], high });
                }
                if (a[2] < x1)
                {
                    output.Add(new[] { a[2], low, x1, high });
                }
            }
            pieces = output;
        }
        return pieces;
    }

    private static string Num(double value) => PdfReal.Format(value);

    private static byte[] Ascii(string text) => Encoding.Latin1.GetBytes(text);

    private sealed class Subpath
    {
        internal readonly List<byte[]> Raw = new();
        internal readonly List<(double X, double Y)> Points = new(); // on the page
        internal double[]? Rect; // x, y, w, h of a lone "re"
        internal readonly double[] Ctm;

        internal Subpath(double[] ctm)
        {
            Ctm = ctm;
        }
    }

    private readonly record struct Saved(double[] Ctm, TextExtractor.TextState Text, double LineWidth);

    /// <summary>The names of the XObjects that a content stream draws in place of its own.</summary>
    private sealed class Names
    {
        private readonly PdfDictionary _taken;
        private readonly HashSet<string> _new = new();
        private readonly Dictionary<int, string> _names = new(); // by object number
        private readonly Dictionary<string, int> _last = new(); // the last number given to each name of the content's own

        internal Names(PdfObject? taken)
        {
            _taken = taken as PdfDictionary ?? new PdfDictionary();
        }

        internal List<(string Name, PdfReference Reference)> Added { get; } = new();

        /// <summary>The name of <paramref name="reference"/>, which is drawn in place of <paramref name="name"/>.</summary>
        internal string Of(string name, PdfReference reference)
        {
            if (!_names.TryGetValue(reference.Number, out string? found))
            {
                int number = _last.GetValueOrDefault(name) + 1;
                while (_taken.ContainsKey(name + "R" + number) || _new.Contains(name + "R" + number))
                {
                    number++;
                }
                _last[name] = number;
                _names[reference.Number] = found = name + "R" + number;
                _new.Add(found);
                Added.Add((found, reference));
            }
            return found;
        }
    }

    // -- content -------------------------------------------------------------------

    internal Result Run(byte[] data, PdfDictionary? resources, double[] ctm)
    {
        var output = new MemoryStream();
        var names = new Names(_reader.Resolve(resources?.Get("XObject")));
        var keptNames = new HashSet<string>();
        var droppedNames = new HashSet<string>();
        var stack = new Stack<Saved>();
        var ts = new TextExtractor.TextState();
        double[] tm = TextExtractor.Identity;
        double[] tlm = TextExtractor.Identity;
        double[]? loose = null; // how far from there text may be, if something before it has no known width
        double lineWidth = 1;
        var path = new List<Subpath>();
        byte[] clip = Array.Empty<byte>();
        int start = _marks.Count;
        var listed = new List<Mark>(); // marked content with property lists, in this content
        var keptLists = new HashSet<string>(); // property lists still used as they are
        _extractor.CountBytes(data.Length);
        var operations = new ContentReader(data);
        while (operations.Next())
        {
            _extractor.Count(1 + operations.Size / 8);
            string op = operations.Operator;
            IReadOnlyList<PdfObject> args = operations.Operands;
            byte[] raw = data[operations.Start..operations.End];
            if (op is "m" or "l" or "c" or "v" or "y" or "h" or "re")
            {
                if (op is "m" or "re" || path.Count == 0)
                {
                    path.Add(new Subpath(ctm));
                }
                Subpath sub = path[^1];
                sub.Raw.Add(raw);
                var coords = new List<double>();
                foreach (PdfObject arg in args)
                {
                    if (TextExtractor.Number(arg) is double value)
                    {
                        coords.Add(value);
                    }
                }
                if (op == "re" && coords.Count >= 4)
                {
                    int k = coords.Count - 4;
                    double x = coords[k], y = coords[k + 1], w = coords[k + 2], h = coords[k + 3];
                    foreach ((double cx, double cy) in new[] { (x, y), (x + w, y), (x, y + h), (x + w, y + h) })
                    {
                        sub.Points.Add(Apply(ctm, cx, cy));
                    }
                    sub.Rect = new[] { x, y, w, h };
                    path.Add(new Subpath(ctm)); // a rectangle closes its subpath (8.5.2.1)
                }
                else
                {
                    for (int i = 0; i + 1 < coords.Count; i += 2)
                    {
                        sub.Points.Add(Apply(ctm, coords[i], coords[i + 1]));
                    }
                }
                continue;
            }
            if (op is "W" or "W*")
            {
                clip = raw;
                continue;
            }
            if (Paint.Contains(op))
            {
                output.Write(PaintPath(op, raw, path, clip, lineWidth));
                path = new List<Subpath>();
                clip = Array.Empty<byte>();
                continue;
            }
            if (path.Count > 0) // a path not painted: drop it, as viewers do
            {
                path = new List<Subpath>();
                clip = Array.Empty<byte>();
            }
            switch (op)
            {
                case "q":
                    if (stack.Count < TextExtractor.MaxStateDepth)
                    {
                        stack.Push(new Saved(ctm, ts.Copy(), lineWidth));
                    }
                    break;
                case "Q":
                    if (stack.Count > 0)
                    {
                        Saved saved = stack.Pop();
                        ctm = saved.Ctm;
                        ts = saved.Text;
                        lineWidth = saved.LineWidth;
                    }
                    break;
                case "cm":
                    if (TextExtractor.Numbers(args, 6) is { } m)
                    {
                        ctm = TextExtractor.Multiply(m, ctm);
                    }
                    break;
                case "w":
                    if (args.Count > 0 && TextExtractor.Number(args[^1]) is double width)
                    {
                        lineWidth = width;
                    }
                    break;
                case "BT":
                    tm = TextExtractor.Identity;
                    tlm = TextExtractor.Identity;
                    loose = null;
                    break;
                case "Tf":
                    if (args.Count >= 2 && args[^2] is PdfName fontName)
                    {
                        ts.Font = _extractor.GetFont(resources, fontName.Value, null);
                        ts.Size = TextExtractor.Number(args[^1]) ?? 0.0;
                    }
                    break;
                case "Tc" or "Tw" or "Tz" or "TL" or "Ts":
                    if (args.Count > 0 && TextExtractor.Number(args[^1]) is double v)
                    {
                        switch (op)
                        {
                            case "Tc": ts.CharSpacing = v; break;
                            case "Tw": ts.WordSpacing = v; break;
                            case "Tz": ts.Scale = v / 100; break;
                            case "TL": ts.Leading = v; break;
                            default: ts.Rise = v; break;
                        }
                    }
                    break;
                case "Td" or "TD":
                    if (TextExtractor.Numbers(args, 2) is { } d)
                    {
                        if (op == "TD")
                        {
                            ts.Leading = -d[1];
                        }
                        tlm = TextExtractor.Multiply(TextExtractor.Translate(d[0], d[1]), tlm);
                        tm = tlm;
                        loose = null;
                    }
                    break;
                case "Tm":
                    if (TextExtractor.Numbers(args, 6) is { } tmValues)
                    {
                        tlm = tmValues;
                        tm = tmValues;
                        loose = null;
                    }
                    break;
                case "T*":
                    tlm = TextExtractor.Multiply(TextExtractor.Translate(0, -ts.Leading), tlm);
                    tm = tlm;
                    loose = null;
                    break;
                case "Tj" or "'" or "\"" or "TJ":
                {
                    string prefix = "";
                    if (op is "'" or "\"")
                    {
                        loose = null;
                    }
                    if (op == "'")
                    {
                        tlm = TextExtractor.Multiply(TextExtractor.Translate(0, -ts.Leading), tlm);
                        tm = tlm;
                        prefix = "T*\n";
                    }
                    else if (op == "\"")
                    {
                        double[]? spacing = args.Count >= 3 ? TextExtractor.Numbers(args.Take(2).ToList(), 2) : null;
                        if (spacing is not null)
                        {
                            ts.WordSpacing = spacing[0];
                            ts.CharSpacing = spacing[1];
                            prefix = Num(spacing[0]) + " Tw " + Num(spacing[1]) + " Tc ";
                        }
                        tlm = TextExtractor.Multiply(TextExtractor.Translate(0, -ts.Leading), tlm);
                        tm = tlm;
                        prefix += "T*\n";
                    }
                    if (args.Count == 0)
                    {
                        continue;
                    }
                    IReadOnlyList<PdfObject> items;
                    if (op == "TJ")
                    {
                        if (args[^1] is not PdfArray array)
                        {
                            continue;
                        }
                        items = array;
                    }
                    else
                    {
                        items = new[] { args[^1] };
                    }
                    (tm, loose, byte[]? replaced) = Show(items, ts, tm, loose, ctm);
                    if (replaced is null)
                    {
                        output.Write(raw);
                    }
                    else
                    {
                        output.Write(Ascii(prefix));
                        output.Write(replaced);
                    }
                    output.WriteByte((byte)'\n');
                    continue;
                }
                case "Do":
                    if (args.Count > 0 && args[^1] is PdfName name)
                    {
                        string? kept = XObject(resources, name.Value, ctm, names);
                        if (kept == name.Value)
                        {
                            keptNames.Add(kept);
                        }
                        else
                        {
                            droppedNames.Add(name.Value);
                        }
                        if (kept is not null)
                        {
                            output.Write(new PdfName(kept).ToBytes());
                            output.Write(Ascii(" Do\n"));
                        }
                    }
                    continue;
                case "BI":
                    if (Hits(Box(ctm, 0, 0, 1, 1), _areas))
                    {
                        Removed();
                        continue;
                    }
                    break;
                case "BMC" or "BDC":
                    Mark mark = MakeMark(op, args, resources, (int)output.Length, (int)output.Length + raw.Length);
                    _marks.Add(mark);
                    if (mark.Properties is not null)
                    {
                        listed.Add(mark);
                    }
                    break;
                case "EMC":
                    if (_marks.Count > start)
                    {
                        _marks.RemoveAt(_marks.Count - 1);
                    }
                    break;
                case "DP":
                    if (args.Count > 0 && args[^1] is PdfName listName)
                    {
                        keptLists.Add(listName.Value);
                    }
                    break;
            }
            output.Write(raw);
            output.WriteByte((byte)'\n');
        }
        _marks.RemoveRange(start, _marks.Count - start);
        var newLists = new List<(string Name, string NewName)>(); // stripped property lists
        byte[] content = StripMarks(output.ToArray(), listed, keptLists, resources, newLists);
        droppedNames.ExceptWith(keptNames);
        if (names.Added.Count == 0 && droppedNames.Count == 0 && newLists.Count == 0)
        {
            return new Result(content, null);
        }
        // What is drawn no more leaves the resources, so that it leaves the file too (unless
        // something else still uses it).
        PdfDictionary changed = resources is not null ? CountedCopy(resources) : new PdfDictionary();
        if (names.Added.Count > 0 || droppedNames.Count > 0)
        {
            PdfDictionary xobjects = _reader.Resolve(changed.Get("XObject")) is PdfDictionary existing
                ? CountedCopy(existing) : new PdfDictionary();
            foreach (string name in droppedNames)
            {
                xobjects.Remove(name);
            }
            foreach (var (name, reference) in names.Added)
            {
                xobjects.Set(name, reference);
            }
            changed.Set("XObject", xobjects);
        }
        if (newLists.Count > 0)
        {
            var old = (PdfDictionary)_reader.Resolve(changed.Get("Properties"));
            PdfDictionary lists = CountedCopy(old);
            foreach (var (name, newName) in newLists)
            {
                if (!keptLists.Contains(name))
                {
                    lists.Remove(name);
                }
                var list = (PdfDictionary)_reader.Resolve(old.Get(name));
                _copied(list);
                lists.Set(newName, WithoutWords(list));
            }
            changed.Set("Properties", lists);
        }
        return new Result(content, changed);
    }

    /// <summary>
    /// The content with the words taken out of the property lists of marked content that something
    /// was removed from. Lists named in the resources get stripped copies, whose names go in
    /// <paramref name="copies"/>.
    /// </summary>
    private byte[] StripMarks(byte[] content, List<Mark> listed, HashSet<string> kept, PdfDictionary? resources,
        List<(string Name, string NewName)> copies)
    {
        var stripped = new MemoryStream();
        var names = new Dictionary<string, string>();
        int at = 0;
        foreach (Mark mark in listed)
        {
            if (!mark.Hit || !Words.Any(mark.Properties!.ContainsKey))
            {
                if (mark.Name is not null)
                {
                    kept.Add(mark.Name);
                }
                continue;
            }
            stripped.Write(content, at, mark.Start - at);
            stripped.Write(mark.Tag!.ToBytes());
            stripped.WriteByte((byte)' ');
            at = mark.End;
            if (mark.Name is null)
            {
                stripped.Write(WithoutWords(mark.Properties!).ToBytes());
            }
            else
            {
                if (!names.TryGetValue(mark.Name, out string? newName))
                {
                    var taken = (PdfDictionary)_reader.Resolve(resources!.Get("Properties"));
                    int number = 1;
                    while (taken.ContainsKey(mark.Name + "R" + number))
                    {
                        number++;
                    }
                    names[mark.Name] = newName = mark.Name + "R" + number;
                    copies.Add((mark.Name, newName));
                }
                stripped.Write(new PdfName(newName).ToBytes());
            }
            stripped.Write(Ascii(" BDC"));
        }
        stripped.Write(content, at, content.Length - at);
        return stripped.ToArray();
    }

    private PdfDictionary CountedCopy(PdfDictionary source)
    {
        _copied(source);
        return Copy(source);
    }

    private static PdfDictionary Copy(PdfDictionary source)
    {
        var copy = new PdfDictionary();
        foreach (var (key, value) in source)
        {
            copy.Set(key, value);
        }
        return copy;
    }

    // -- paths ---------------------------------------------------------------------

    private byte[] PaintPath(string op, byte[] raw, List<Subpath> path, byte[] clip, double lineWidth)
    {
        List<Subpath> subpaths = path.Where(s => s.Raw.Count > 0).ToList();
        byte[] whole = Join(subpaths.SelectMany(s => s.Raw).ToList());
        if (op == "n")
        {
            return Painted(whole, clip, raw);
        }
        bool stroke = Strokes.Contains(op);
        bool fillOnly = FillsOnly.Contains(op);
        var kept = new List<byte[]>();
        bool changed = false;
        foreach (Subpath sub in subpaths)
        {
            if (sub.Points.Count == 0)
            {
                kept.AddRange(sub.Raw);
                continue;
            }
            double[] bounds = Bounds(sub.Points);
            double margin = 0;
            double[] m = sub.Ctm;
            if (stroke)
            {
                margin = lineWidth / 2 * Math.Max(Math.Max(TextExtractor.Length(m[0], m[1]), TextExtractor.Length(m[2], m[3])), 1e-9);
            }
            if (double.IsFinite(margin)
                && !Hits(new[] { bounds[0] - margin, bounds[1] - margin, bounds[2] + margin, bounds[3] + margin }, _areas))
            {
                kept.AddRange(sub.Raw);
                continue;
            }
            changed = true;
            Removed();
            if (fillOnly && sub.Rect is not null && Math.Abs(m[1]) < 1e-9 && Math.Abs(m[2]) < 1e-9 && m[0] != 0
                && m[3] != 0 && !ReferenceEquals(bounds, Everywhere))
            {
                foreach (double[] piece in Subtract(bounds)) // back to the path's own space
                {
                    double ux0 = (piece[0] - m[4]) / m[0], ux1 = (piece[2] - m[4]) / m[0];
                    double uy0 = (piece[1] - m[5]) / m[3], uy1 = (piece[3] - m[5]) / m[3];
                    double lowX = Math.Min(ux0, ux1), lowY = Math.Min(uy0, uy1);
                    kept.Add(Ascii($"{Num(lowX)} {Num(lowY)} {Num(Math.Max(ux0, ux1) - lowX)} {Num(Math.Max(uy0, uy1) - lowY)} re"));
                }
            }
        }
        if (!changed)
        {
            return Painted(whole, clip, raw);
        }
        var output = new MemoryStream();
        if (kept.Count > 0)
        {
            output.Write(Join(kept));
            output.WriteByte((byte)'\n');
            output.Write(raw);
            output.WriteByte((byte)'\n');
        }
        if (clip.Length > 0) // the clip takes effect after painting (8.5.4), so it can follow on its own
        {
            output.Write(whole);
            output.WriteByte((byte)'\n');
            output.Write(clip);
            output.Write(Ascii(" n\n"));
        }
        return output.ToArray();
    }

    private static byte[] Join(List<byte[]> parts)
    {
        var output = new MemoryStream();
        for (int i = 0; i < parts.Count; i++)
        {
            if (i > 0)
            {
                output.WriteByte((byte)'\n');
            }
            output.Write(parts[i]);
        }
        return output.ToArray();
    }

    private static byte[] Painted(byte[] whole, byte[] clip, byte[] raw)
    {
        var output = new MemoryStream();
        output.Write(whole);
        output.WriteByte((byte)'\n');
        if (clip.Length > 0)
        {
            output.Write(clip);
            output.WriteByte((byte)' ');
        }
        output.Write(raw);
        output.WriteByte((byte)'\n');
        return output.ToArray();
    }

    // -- text ----------------------------------------------------------------------

    /// <summary>
    /// Shows items as TJ does: the text matrix after it, how far from there text may be (null if it is just there),
    /// and the replacement TJ (null if unchanged).
    /// </summary>
    private (double[] Tm, double[]? Loose, byte[]? Replaced) Show(IReadOnlyList<PdfObject> items, TextExtractor.TextState ts,
        double[] tm, double[]? loose, double[] ctm)
    {
        PageFont? font = ts.Font;
        double size = ts.Size;
        double scale = ts.Scale;
        double[] sizeMatrix = { size * scale, 0, 0, size, 0, ts.Rise };
        var parts = new List<object>(); // byte[] or double
        bool changed = false;
        foreach (PdfObject item in items)
        {
            if (item is not PdfString text)
            {
                if (TextExtractor.Number(item) is double adjust)
                {
                    tm = ts.Moved(-adjust / 1000 * size, tm);
                    parts.Add(adjust);
                }
                continue;
            }
            byte[] data = text.Value.ToArray();
            _extractor.Count(1 + data.Length / 4);
            if (data.Length == 0)
            {
                continue;
            }
            if (font is not { Splits: true })
            {
                // Its glyphs cannot be told apart, so it is kept or taken out whole. All that is known of its length is
                // that a glyph takes a byte or more, and is up to 1 em wide.
                bool vertical = font is { IsVertical: true };
                foreach (double distance in new[] { data.Length * size * (vertical ? -1 : 1), data.Length * ts.CharSpacing,
                    data.Count(b => b == ' ') * ts.WordSpacing })
                {
                    loose = vertical ? Further(loose, 0, distance) : Further(loose, distance * scale, 0);
                }
                if (Near(vertical ? (-0.5, 0, 0.5, 0) : (0, PageFont.Bottom, 0, PageFont.Top), ts, loose!, tm, ctm))
                {
                    changed = true;
                    Removed();
                }
                else
                {
                    parts.Add(data);
                }
                continue;
            }
            int pos = 0;
            var run = new MemoryStream();
            PageFont.Glyphs glyphs = font.GlyphsOf(data);
            while (glyphs.Next())
            {
                double distance = glyphs.Advance * size + ts.CharSpacing + (glyphs.IsSpace ? ts.WordSpacing : 0.0);
                (double left, double bottom, double right, double top, double further) = glyphs.Box;
                bool hit = loose is not null ? Near((left, bottom, right, top), ts, loose, tm, ctm)
                    : Hits(Box(TextExtractor.Multiply(TextExtractor.Multiply(sizeMatrix, tm), ctm), left, bottom, right, top), _areas);
                if (further != 0)
                {
                    loose = Further(loose, further * size * scale, 0);
                }
                if (hit)
                {
                    changed = true;
                    Removed();
                    if (run.Length > 0)
                    {
                        parts.Add(run.ToArray());
                        run = new MemoryStream();
                    }
                    double adjusted = font.IsVertical ? size != 0 ? -distance * 1000 / size : 0.0
                        : size * scale != 0 ? -(distance * scale) * 1000 / (size * scale) : 0.0;
                    parts.Add(double.IsFinite(adjusted) ? adjusted : 0.0);
                }
                else
                {
                    run.Write(data, pos, glyphs.Size);
                }
                tm = ts.Moved(distance, tm);
                pos += glyphs.Size;
            }
            if (run.Length > 0)
            {
                parts.Add(run.ToArray());
            }
        }
        if (!changed)
        {
            return (tm, loose, null);
        }
        var body = new StringBuilder("[");
        for (int i = 0; i < parts.Count;) // neighbors of the same kind are joined
        {
            if (i > 0)
            {
                body.Append(' ');
            }
            if (parts[i] is double total)
            {
                while (++i < parts.Count && parts[i] is double next)
                {
                    total += next;
                }
                body.Append(Num(total));
                continue;
            }
            body.Append('<');
            for (; i < parts.Count && parts[i] is byte[] bytes; i++)
            {
                body.Append(Convert.ToHexString(bytes));
            }
            body.Append('>');
        }
        body.Append("] TJ");
        return (tm, loose, Ascii(body.ToString()));
    }

    /// <summary>Whether a glyph that may be as far from its place as <paramref name="loose"/> says touches an area.</summary>
    private bool Near((double, double, double, double) own, TextExtractor.TextState ts, double[] loose, double[] tm, double[] ctm)
    {
        (double left, double bottom, double right, double top) = own;
        double[] b = Box(new[] { ts.Size * ts.Scale, 0, 0, ts.Size, 0, ts.Rise }, left, bottom, right, top);
        return Hits(Box(TextExtractor.Multiply(tm, ctm), b[0] + loose[0], b[1] + loose[1], b[2] + loose[2], b[3] + loose[3]),
            _areas);
    }

    // -- XObjects ------------------------------------------------------------------

    /// <summary>The name to draw in place of <paramref name="name"/>: itself, a redacted copy, or null to draw nothing.</summary>
    private string? XObject(PdfDictionary? resources, string name, double[] ctm, Names names)
    {
        PdfObject? reference = (_reader.Resolve(resources?.Get("XObject")) as PdfDictionary)?.Get(name);
        if (_reader.Resolve(reference) is not PdfStream stream)
        {
            return name;
        }
        PdfObject? subtype = stream.Dictionary.Get("Subtype");
        if (new PdfName("Image").Equals(subtype))
        {
            if (!Hits(Box(ctm, 0, 0, 1, 1), _areas))
            {
                return name;
            }
            var imageKey = CopyKey(ctm);
            PdfReference? copy;
            if (imageKey is null || !Cached(stream, imageKey.Value, out copy))
            {
                PdfStream? blanked = BlankImage(stream, ctm);
                copy = blanked is not null ? _add(blanked) : null;
                if (imageKey is not null)
                {
                    Cache(stream, imageKey.Value, copy);
                }
            }
            Removed();
            if (reference is PdfReference imageReference)
            {
                Found.Replaced.TryAdd(imageReference.Number, copy);
            }
            return copy is not null ? names.Of(name, copy) : null;
        }
        if (!new PdfName("Form").Equals(subtype))
        {
            return name;
        }
        double[] formCtm = TextExtractor.Multiply(TextExtractor.FormMatrix(_reader, stream), ctm);
        if (_reader.Resolve(stream.Dictionary.Get("BBox")) is PdfArray bbox && bbox.Count == 4)
        {
            double?[] nums = bbox.Select(v => TextExtractor.Number(_reader.Resolve(v))).ToArray();
            if (nums.All(v => v is not null))
            {
                double a = nums[0]!.Value, b = nums[1]!.Value, c = nums[2]!.Value, e = nums[3]!.Value;
                if (!Hits(Box(formCtm, Math.Min(a, c), Math.Min(b, e), Math.Max(a, c), Math.Max(b, e)), _areas))
                {
                    return name;
                }
            }
        }
        int key = reference is PdfReference r ? r.Number : -1;
        if (_forms.Contains(key) || _forms.Count >= TextExtractor.MaxFormDepth)
        {
            Removed();
            return null; // a form that draws itself, or nested too deep: drawn no more
        }
        PdfObject own = _reader.Resolve(stream.Dictionary.Get("Resources"));
        var copyKey = own is PdfDictionary ? CopyKey(formCtm) : null;
        if (copyKey is null || !Cached(stream, copyKey.Value, out PdfReference? formCopy))
        {
            int before = _removals;
            formCopy = Form(stream, key, own, resources, formCtm);
            if (_removals > before)
            {
                Removed();
                if (copyKey is not null)
                {
                    if (!_emptied.TryGetValue(stream, out var matrices))
                    {
                        _emptied[stream] = matrices = new();
                    }
                    matrices.Add(copyKey.Value);
                }
            }
            if (reference is PdfReference formReference)
            {
                Found.Replaced.TryAdd(formReference.Number, formCopy);
            }
            if (copyKey is not null)
            {
                Cache(stream, copyKey.Value, formCopy);
            }
        }
        else if (_emptied.TryGetValue(stream, out var matrices) && matrices.Contains(copyKey.Value))
        {
            Removed();
        }
        return formCopy is not null ? names.Of(name, formCopy) : null;
    }

    private bool Cached(PdfStream stream, (double, double, double, double, double, double) key, out PdfReference? copy)
    {
        copy = null;
        return _copies.TryGetValue(stream, out var byMatrix) && byMatrix.TryGetValue(key, out copy);
    }

    private void Cache(PdfStream stream, (double, double, double, double, double, double) key, PdfReference? copy)
    {
        if (!_copies.TryGetValue(stream, out var byMatrix))
        {
            _copies[stream] = byMatrix = new();
        }
        byMatrix[key] = copy;
    }

    /// <summary>The matrix as a key, or null if it is not finite; -0.0 and 0.0 are the same.</summary>
    private static (double, double, double, double, double, double)? CopyKey(double[] m) =>
        m.All(double.IsFinite) ? (m[0] + 0.0, m[1] + 0.0, m[2] + 0.0, m[3] + 0.0, m[4] + 0.0, m[5] + 0.0) : null;

    /// <summary>A redacted copy of a form; null if it cannot be read.</summary>
    private PdfReference? Form(PdfStream stream, int key, PdfObject own, PdfDictionary? resources, double[] formCtm)
    {
        byte[]? data = _extractor.Decoded(stream);
        if (data is null)
        {
            Removed();
            return null;
        }
        _forms.Push(key);
        Result result;
        try
        {
            result = Run(data, own as PdfDictionary ?? resources, formCtm);
        }
        finally
        {
            _forms.Pop();
        }
        PdfDictionary dict = Fresh(stream);
        if (result.Resources is not null)
        {
            dict.Set("Resources", result.Resources);
        }
        return _add(new PdfStream(Filters.FlateEncode(result.Content), dict));
    }

    /// <summary>The dictionary of a copy of <paramref name="stream"/> with other data, compressed.</summary>
    private PdfDictionary Fresh(PdfStream stream)
    {
        _copied(stream.Dictionary);
        return Without(stream.Dictionary, Stale).Set("Filter", new PdfName("FlateDecode"));
    }

    // -- images --------------------------------------------------------------------

    /// <summary>
    /// The samples of an image or a mask that can be blanked: components of 8 bits, or one of 1 bit.
    /// <c>Codec</c> says whether its last filter decodes a sample at a time.
    /// </summary>
    private sealed record Raster(PdfStream Stream, int Width, int Height, int Components, int Bits, bool Codec)
    {
        internal long RowSize => Bits == 8 ? (long)Width * Components : (Width + 7L) / 8;

        /// <summary>Zeroes the samples in a part of the image's unit square.</summary>
        internal void Blank(byte[] samples, double[] unit)
        {
            double[] u = unit.Select(v => Math.Min(Math.Max(v, 0.0), 1.0)).ToArray();
            int c0 = (int)Math.Floor(u[0] * Width), c1 = (int)Math.Ceiling(u[2] * Width);
            int r0 = (int)Math.Floor((1 - u[3]) * Height), r1 = (int)Math.Ceiling((1 - u[1]) * Height);
            for (int row = r0; row < r1 && c0 < c1; row++)
            {
                int at = (int)(row * RowSize);
                if (Bits == 8)
                {
                    Array.Clear(samples, at + c0 * Components, (c1 - c0) * Components);
                    continue;
                }
                int first = at + c0 / 8, last = at + (c1 - 1) / 8;
                int head = 0xFF >> (c0 % 8), tail = 0xFF << (7 - (c1 - 1) % 8); // what goes of the first byte, and of the last
                if (first == last)
                {
                    samples[first] &= (byte)~(head & tail);
                    continue;
                }
                samples[first] &= (byte)~head;
                Array.Clear(samples, first + 1, last - first - 1);
                samples[last] &= (byte)~tail;
            }
        }
    }

    /// <summary>An image that can be blanked, wherever it is drawn, and its masks.</summary>
    private sealed record Picture(Raster Image, Raster? Smask, Raster? Stencil, bool Jpx);

    /// <summary>What an image's samples are; null if it cannot be blanked.</summary>
    private Picture? Look(PdfStream stream)
    {
        PdfDictionary d = stream.Dictionary;
        bool painted = _reader.Resolve(d.Get("ImageMask")) is PdfBoolean { Value: true };
        Jpx.Info? jpx = PageImage.JpxSize(_reader, stream); // what the PDF says of its bits does not count (7.4.9)
        PdfObject bits = painted ? new PdfInteger(1) : jpx is not null ? new PdfInteger(jpx.Bits)
            : _reader.Resolve(d.Get("BitsPerComponent"));
        bool uncolored = jpx is not null && _reader.Resolve(d.Get("ColorSpace")) is PdfNull;
        int? n = painted ? 1 : !uncolored ? Components(d.Get("ColorSpace"))
            : PageImage.Spaces.ContainsKey(jpx!.Components) ? jpx.Components : null;
        if (n is null || bits is not PdfInteger { Value: 8 } && !(bits is PdfInteger { Value: 1 } && n == 1)
            || MakeRaster(stream, n.Value, bits is PdfInteger { Value: 8 } ? 8 : 1) is not { } image)
        {
            return null;
        }
        Raster? smask = _reader.Resolve(d.Get("SMask")) is PdfStream soft
            && _reader.Resolve(soft.Dictionary.Get("BitsPerComponent")) is PdfInteger { Value: 8 } ? MakeRaster(soft, 1, 8) : null;
        // An explicit mask (8.9.6.3) can hold the shapes of what the image shows, such as scanned text.
        Raster? stencil = null;
        if (_reader.Resolve(d.Get("Mask")) is PdfStream mask)
        {
            stencil = MakeRaster(mask, 1, 1);
            if (stencil is null)
            {
                return null;
            }
        }
        return new Picture(image, smask, stencil, jpx is not null);
    }

    /// <summary>An image or mask, or null if its own data has another size: it would be blanked in the wrong places.</summary>
    private Raster? MakeRaster(PdfStream stream, int components, int bits)
    {
        if (_reader.Resolve(stream.Dictionary.Get("Width")) is not PdfInteger { Value: > 0 and <= int.MaxValue } width
            || _reader.Resolve(stream.Dictionary.Get("Height")) is not PdfInteger { Value: > 0 and <= int.MaxValue } height)
        {
            return null;
        }
        bool codec = PageImage.Names(_reader, stream.Dictionary).LastOrDefault() is "JBIG2Decode" or "JPXDecode";
        var raster = new Raster(stream, (int)width.Value, (int)height.Value, components, bits, codec);
        return raster.RowSize <= int.MaxValue / raster.Height
            && PageImage.Sized(_reader, stream, raster.Width, raster.Height, components, bits) ? raster : null;
    }

    /// <summary>
    /// A copy of the samples of an image (place 0), soft mask (1) or stencil mask (2); null if they
    /// cannot be decoded, or are too few.
    /// </summary>
    private byte[]? Samples(int place, Raster raster)
    {
        if (!ReferenceEquals(_last[place].Stream, raster.Stream))
        {
            _last[place] = (raster.Stream, null); // before the next one takes its room
            try
            {
                _last[place].Samples = _lookups.Decode(_reader, raster.Stream, raster.Codec ? raster.Bits : 8);
            }
            catch (PdfException)
            {
                return null;
            }
            _lookups.Check();
        }
        int size = (int)raster.RowSize * raster.Height;
        if (_last[place].Samples is not { } samples || samples.Length < size)
        {
            return null;
        }
        _extractor.CountBytes(size); // copies count against the limit on work
        return samples[..size];
    }

    /// <summary>A copy of an image with the pixels under the areas set to zero; null if it cannot be changed that way.</summary>
    private PdfStream? BlankImage(PdfStream stream, double[] ctm)
    {
        if (!_pictures.TryGetValue(stream, out Picture? picture))
        {
            _pictures[stream] = picture = Look(stream);
        }
        double[]? inverse = Invert(ctm);
        if (picture is null || inverse is null)
        {
            return null;
        }
        byte[]? pixels = Samples(0, picture.Image);
        byte[]? maskPixels = pixels is not null && picture.Smask is not null ? Samples(1, picture.Smask) : null;
        byte[]? stencilBits = pixels is not null && picture.Stencil is not null ? Samples(2, picture.Stencil) : null;
        if (pixels is null || picture.Stencil is not null && stencilBits is null)
        {
            _pictures[stream] = null; // it cannot be blanked anywhere else either
            return null;
        }
        foreach (double[] area in _areas)
        {
            double[] unit = Box(inverse, area[0], area[1], area[2], area[3]); // the area in the image's unit square
            picture.Image.Blank(pixels, unit);
            if (maskPixels is not null)
            {
                picture.Smask!.Blank(maskPixels, unit);
            }
            if (stencilBits is not null)
            {
                picture.Stencil!.Blank(stencilBits, unit);
            }
        }
        PdfDictionary copy = Without(Fresh(stream), new[] { "SMask", "Alternates", "OPI" });
        if (picture.Jpx)
        {
            copy.Remove("SMaskInData");
            copy.Set("BitsPerComponent", new PdfInteger(picture.Image.Bits));
            if (_reader.Resolve(stream.Dictionary.Get("ColorSpace")) is PdfNull)
            {
                copy.Set("ColorSpace", new PdfName(PageImage.Spaces[picture.Image.Components]));
            }
        }
        if (maskPixels is not null)
        {
            copy.Set("SMask", _add(new PdfStream(Filters.FlateEncode(maskPixels), Fresh(picture.Smask!.Stream))));
        }
        if (stencilBits is not null)
        {
            copy.Set("Mask", _add(new PdfStream(Filters.FlateEncode(stencilBits), Fresh(picture.Stencil!.Stream))));
        }
        return new PdfStream(Filters.FlateEncode(pixels), copy);
    }

    /// <summary>The components per pixel of a color space whose samples can simply be zeroed.</summary>
    private int? Components(PdfObject? value)
    {
        PdfObject space = _reader.Resolve(value);
        if (space is PdfName name)
        {
            return name.Value switch
            {
                "DeviceGray" or "G" => 1,
                "DeviceRGB" or "RGB" => 3,
                "DeviceCMYK" or "CMYK" => 4,
                _ => null,
            };
        }
        if (space is PdfArray array && array.Count > 0)
        {
            PdfObject kind = _reader.Resolve(array[0]);
            if (new PdfName("ICCBased").Equals(kind) && array.Count > 1
                && _reader.Resolve(array[1]) is PdfStream profile
                && _reader.Resolve(profile.Dictionary.Get("N")) is PdfInteger { Value: 1 or 3 or 4 } count)
            {
                return (int)count.Value;
            }
            if (new PdfName("Indexed").Equals(kind) || new PdfName("Separation").Equals(kind)
                || new PdfName("CalGray").Equals(kind))
            {
                return 1;
            }
            if (new PdfName("CalRGB").Equals(kind) || new PdfName("Lab").Equals(kind))
            {
                return 3;
            }
        }
        return null;
    }
}
