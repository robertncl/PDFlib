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
    private const double GlyphBottom = -0.2;
    private const double GlyphTop = 0.8;
    private static readonly HashSet<string> Paint = new() { "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n" };
    private static readonly HashSet<string> Strokes = new() { "S", "s", "B", "B*", "b", "b*" };
    private static readonly HashSet<string> FillsOnly = new() { "f", "F", "f*" };

    private readonly PdfReader _reader;
    private readonly List<double[]> _areas;
    private readonly Func<PdfObject, PdfReference> _add;
    private readonly TextExtractor.Extractor _extractor;
    private readonly Stack<int> _forms = new();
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

    /// <summary>The marked content something was removed from: the form's object number (0 for the page) and MCID.</summary>
    internal HashSet<(int Form, long Mcid)> HitMarks { get; } = new();

    /// <summary>What images and forms the page drew are now, by object number: a copy, or null for no more.</summary>
    internal Dictionary<int, PdfReference?> Replaced { get; } = new();

    /// <summary>Notes that something was removed from the marked content open now.</summary>
    private void Removed()
    {
        _removals++;
        for (int i = _marks.Count - 1; i >= 0 && !_marks[i].Hit; i--) // if one is hit, so are those around it
        {
            _marks[i].Hit = true;
            if (_marks[i].Key is { } key)
            {
                HitMarks.Add(key);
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

    internal Redactor(PdfReader reader, List<double[]> areas, Func<PdfObject, PdfReference> add)
    {
        _reader = reader;
        _areas = areas;
        _add = add;
        _extractor = new TextExtractor.Extractor(reader);
    }

    private static (double X, double Y) Apply(double[] m, double x, double y) =>
        (x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5]);

    /// <summary>The bounding box of a rectangle mapped by <paramref name="m"/>.</summary>
    internal static double[] Box(double[] m, double x0, double y0, double x1, double y1)
    {
        double minX = double.PositiveInfinity, minY = double.PositiveInfinity;
        double maxX = double.NegativeInfinity, maxY = double.NegativeInfinity;
        foreach ((double cx, double cy) in new[] { (x0, y0), (x1, y0), (x0, y1), (x1, y1) })
        {
            (double px, double py) = Apply(m, cx, cy);
            minX = Math.Min(minX, px);
            minY = Math.Min(minY, py);
            maxX = Math.Max(maxX, px);
            maxY = Math.Max(maxY, py);
        }
        return new[] { minX, minY, maxX, maxY };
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
        return new[]
        {
            m[3] / det, -m[1] / det, -m[2] / det, m[0] / det, (m[2] * m[5] - m[3] * m[4]) / det,
            (m[1] * m[4] - m[0] * m[5]) / det,
        };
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

    // -- content -------------------------------------------------------------------

    internal Result Run(byte[] data, PdfDictionary? resources, double[] ctm)
    {
        var output = new MemoryStream();
        var newXObjects = new List<KeyValuePair<string, PdfObject>>();
        var keptNames = new HashSet<string>();
        var droppedNames = new HashSet<string>();
        var stack = new Stack<Saved>();
        var ts = new TextExtractor.TextState();
        double[] tm = TextExtractor.Identity;
        double[] tlm = TextExtractor.Identity;
        double lineWidth = 1;
        var path = new List<Subpath>();
        byte[] clip = Array.Empty<byte>();
        int start = _marks.Count;
        var listed = new List<Mark>(); // marked content with property lists, in this content
        var keptLists = new HashSet<string>(); // property lists still used as they are
        _extractor.CountBytes(data.Length);
        foreach (TextExtractor.Span span in TextExtractor.ContentOperations(data))
        {
            if (++_extractor.Operations > TextExtractor.OperationLimit)
            {
                throw new PdfSyntaxException($"page content runs more than {TextExtractor.OperationLimit} operators");
            }
            string op = span.Operation.Operator;
            IReadOnlyList<PdfObject> args = span.Operation.Operands;
            byte[] raw = data[span.Start..span.End];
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
                    break;
                case "Tf":
                    if (args.Count >= 2 && args[^2] is PdfName fontName)
                    {
                        ts.Font = _extractor.GetFont(resources, fontName.Value);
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
                    }
                    break;
                case "Tm":
                    if (TextExtractor.Numbers(args, 6) is { } tmValues)
                    {
                        tlm = tmValues;
                        tm = tmValues;
                    }
                    break;
                case "T*":
                    tlm = TextExtractor.Multiply(TextExtractor.Translate(0, -ts.Leading), tlm);
                    tm = tlm;
                    break;
                case "Tj" or "'" or "\"" or "TJ":
                {
                    string prefix = "";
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
                    (tm, byte[]? replaced) = Show(items, ts, tm, ctm);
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
                        string? kept = XObject(resources, name.Value, ctm, newXObjects);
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
        if (newXObjects.Count == 0 && droppedNames.Count == 0 && newLists.Count == 0)
        {
            return new Result(content, null);
        }
        // What is drawn no more leaves the resources, so that it leaves the file too (unless
        // something else still uses it).
        PdfDictionary changed = resources is not null ? Copy(resources) : new PdfDictionary();
        if (newXObjects.Count > 0 || droppedNames.Count > 0)
        {
            PdfDictionary xobjects = _reader.Resolve(changed.Get("XObject")) is PdfDictionary existing ? Copy(existing) : new PdfDictionary();
            foreach (string name in droppedNames)
            {
                xobjects.Remove(name);
            }
            foreach (var (key, value) in newXObjects)
            {
                xobjects.Set(key, value);
            }
            changed.Set("XObject", xobjects);
        }
        if (newLists.Count > 0)
        {
            var old = (PdfDictionary)_reader.Resolve(changed.Get("Properties"));
            PdfDictionary lists = Copy(old);
            foreach (var (name, newName) in newLists)
            {
                if (!keptLists.Contains(name))
                {
                    lists.Remove(name);
                }
                lists.Set(newName, WithoutWords((PdfDictionary)_reader.Resolve(old.Get(name))));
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
            double minX = sub.Points.Min(p => p.X), minY = sub.Points.Min(p => p.Y);
            double maxX = sub.Points.Max(p => p.X), maxY = sub.Points.Max(p => p.Y);
            double margin = 0;
            double[] m = sub.Ctm;
            if (stroke)
            {
                margin = lineWidth / 2 * Math.Max(Math.Max(double.Hypot(m[0], m[1]), double.Hypot(m[2], m[3])), 1e-9);
            }
            if (!Hits(new[] { minX - margin, minY - margin, maxX + margin, maxY + margin }, _areas))
            {
                kept.AddRange(sub.Raw);
                continue;
            }
            changed = true;
            Removed();
            if (fillOnly && sub.Rect is not null && Math.Abs(m[1]) < 1e-9 && Math.Abs(m[2]) < 1e-9 && m[0] != 0
                && m[3] != 0)
            {
                foreach (double[] piece in Subtract(new[] { minX, minY, maxX, maxY })) // back to the path's space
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

    /// <summary>Shows items as TJ does: the text matrix after it, and the replacement TJ (null if unchanged).</summary>
    private (double[] Tm, byte[]? Replaced) Show(IReadOnlyList<PdfObject> items, TextExtractor.TextState ts, double[] tm,
        double[] ctm)
    {
        TextExtractor.FontInfo? font = ts.Font;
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
                    tm = TextExtractor.Multiply(TextExtractor.Translate(-adjust / 1000 * size * scale, 0), tm);
                    parts.Add(adjust);
                }
                continue;
            }
            byte[] data = text.Value.ToArray();
            if (font is null) // no widths: the run is taken out if its start is near an area
            {
                double width = 0.5 * data.Length;
                double[] runBox = Box(TextExtractor.Multiply(TextExtractor.Multiply(sizeMatrix, tm), ctm), 0, GlyphBottom,
                    width, GlyphTop);
                if (Hits(runBox, _areas))
                {
                    changed = true;
                    Removed();
                    continue;
                }
                parts.Add(data);
                continue;
            }
            int pos = 0;
            var run = new MemoryStream();
            foreach ((int length, long code) in font.Split(data))
            {
                double width = font.Width(length, code);
                double tx = (width * size + ts.CharSpacing
                    + (TextExtractor.FontInfo.IsSpace(length, code) ? ts.WordSpacing : 0.0)) * scale;
                double[] glyphBox = Box(TextExtractor.Multiply(TextExtractor.Multiply(sizeMatrix, tm), ctm), 0, GlyphBottom,
                    Math.Max(width, 0.0), GlyphTop);
                if (Hits(glyphBox, _areas))
                {
                    changed = true;
                    Removed();
                    if (run.Length > 0)
                    {
                        parts.Add(run.ToArray());
                        run = new MemoryStream();
                    }
                    parts.Add(size * scale != 0 ? -tx * 1000 / (size * scale) : 0.0);
                }
                else
                {
                    run.Write(data, pos, length);
                }
                tm = TextExtractor.Multiply(TextExtractor.Translate(tx, 0), tm);
                pos += length;
            }
            if (run.Length > 0)
            {
                parts.Add(run.ToArray());
            }
        }
        if (!changed)
        {
            return (tm, null);
        }
        var merged = new List<object>();
        foreach (object part in parts)
        {
            object? last = merged.Count > 0 ? merged[^1] : null;
            if (part is double d && last is double l)
            {
                merged[^1] = l + d;
            }
            else if (part is byte[] b && last is byte[] lb)
            {
                merged[^1] = lb.Concat(b).ToArray();
            }
            else
            {
                merged.Add(part);
            }
        }
        var body = new StringBuilder("[");
        for (int i = 0; i < merged.Count; i++)
        {
            if (i > 0)
            {
                body.Append(' ');
            }
            body.Append(merged[i] is byte[] bytes ? "<" + Convert.ToHexString(bytes) + ">" : Num((double)merged[i]));
        }
        body.Append("] TJ");
        return (tm, Ascii(body.ToString()));
    }

    // -- XObjects ------------------------------------------------------------------

    /// <summary>The name to draw in place of <paramref name="name"/>: itself, a redacted copy, or null to draw nothing.</summary>
    private string? XObject(PdfDictionary? resources, string name, double[] ctm,
        List<KeyValuePair<string, PdfObject>> created)
    {
        PdfDictionary? xobjects = resources is not null && _reader.Resolve(resources.Get("XObject")) is PdfDictionary x
            ? x : null;
        PdfObject? reference = xobjects?.Get(name);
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
                Replaced.TryAdd(imageReference.Number, copy);
            }
            return copy is not null ? NewName(xobjects, name, created, copy) : null;
        }
        if (!new PdfName("Form").Equals(subtype))
        {
            return name;
        }
        double[]? matrix = null;
        if (_reader.Resolve(stream.Dictionary.Get("Matrix")) is PdfArray array)
        {
            matrix = TextExtractor.Numbers(array.Select(v => _reader.Resolve(v)).ToList(), 6);
        }
        double[] formCtm = TextExtractor.Multiply(matrix ?? TextExtractor.Identity, ctm);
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
                Replaced.TryAdd(formReference.Number, formCopy);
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
        return formCopy is not null ? NewName(xobjects, name, created, formCopy) : null;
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
        PdfDictionary dict = Without(stream.Dictionary, Stale);
        if (result.Resources is not null)
        {
            dict.Set("Resources", result.Resources);
        }
        dict.Set("Filter", new PdfName("FlateDecode"));
        return _add(new PdfStream(Filters.FlateEncode(result.Content), dict));
    }

    private static string NewName(PdfDictionary? xobjects, string name, List<KeyValuePair<string, PdfObject>> created,
        PdfReference reference)
    {
        foreach (var (existing, value) in created)
        {
            if (ReferenceEquals(value, reference))
            {
                return existing;
            }
        }
        int number = 1;
        while ((xobjects?.ContainsKey(name + "R" + number) ?? false) || created.Any(e => e.Key == name + "R" + number))
        {
            number++;
        }
        created.Add(new KeyValuePair<string, PdfObject>(name + "R" + number, reference));
        return name + "R" + number;
    }

    /// <summary>A copy of an image with the pixels under the areas set to zero; null if it cannot be changed that way.</summary>
    private PdfStream? BlankImage(PdfStream stream, double[] ctm)
    {
        PdfDictionary d = stream.Dictionary;
        bool painted = _reader.Resolve(d.Get("ImageMask")) is PdfBoolean { Value: true };
        Jpx.Info? jpx = PageImage.JpxSize(_reader, stream); // what the PDF says of its bits does not count (7.4.9)
        if (_reader.Resolve(d.Get("Width")) is not PdfInteger width
            || _reader.Resolve(d.Get("Height")) is not PdfInteger height
            || (painted ? new PdfInteger(1) : jpx is not null ? new PdfInteger(jpx.Bits) : _reader.Resolve(d.Get("BitsPerComponent"))) is not PdfInteger bits)
        {
            return null;
        }
        bool uncolored = jpx is not null && _reader.Resolve(d.Get("ColorSpace")) is PdfNull;
        int? n = painted ? 1 : !uncolored ? Components(d.Get("ColorSpace"))
            : PageImage.Spaces.ContainsKey(jpx!.Components) ? jpx.Components : null;
        bool single = bits.Value == 1 && n == 1;
        if (bits.Value != 8 && !single)
        {
            return null;
        }
        double[]? inverse = Invert(ctm);
        long w = width.Value, h = height.Value;
        if (n is null || inverse is null || w <= 0 || h <= 0 || w > int.MaxValue - 7 || h > int.MaxValue
            || w * h > int.MaxValue / n.Value)
        {
            return null;
        }
        // Samples of another size than the PDF says would be blanked in the wrong places.
        if (!PageImage.Sized(_reader, stream, w, h, n.Value, (int)bits.Value))
        {
            return null;
        }
        long size = single ? (w + 7) / 8 * h : w * h * n.Value;
        byte[]? samples = _extractor.Decoded(stream);
        if (samples is null || samples.Length < size)
        {
            return null;
        }
        _extractor.CountBytes(size); // copies count against the limit on work
        byte[] pixels = samples[..(int)size];
        byte[]? maskPixels = null;
        int mw = 0, mh = 0;
        PdfObject smaskObject = _reader.Resolve(d.Get("SMask"));
        if (smaskObject is PdfStream smask
            && _reader.Resolve(smask.Dictionary.Get("Width")) is PdfInteger maskWidth
            && _reader.Resolve(smask.Dictionary.Get("Height")) is PdfInteger maskHeight
            && _reader.Resolve(smask.Dictionary.Get("BitsPerComponent")) is PdfInteger { Value: 8 }
            && maskWidth.Value > 0 && maskHeight.Value > 0 && maskWidth.Value * maskHeight.Value <= int.MaxValue
            && PageImage.Sized(_reader, smask, maskWidth.Value, maskHeight.Value, 1, 8))
        {
            byte[]? maskData = _extractor.Decoded(smask);
            if (maskData is not null && maskData.Length >= maskWidth.Value * maskHeight.Value)
            {
                mw = (int)maskWidth.Value;
                mh = (int)maskHeight.Value;
                maskPixels = maskData[..(mw * mh)];
            }
        }
        // An explicit mask (8.9.6.3) can hold the shapes of what the image shows, such as scanned text.
        byte[]? stencilBits = null;
        int sw = 0, sh = 0;
        PdfObject stencilObject = _reader.Resolve(d.Get("Mask"));
        if (stencilObject is PdfStream stencil)
        {
            byte[]? stencilData = _extractor.Decoded(stencil);
            if (_reader.Resolve(stencil.Dictionary.Get("Width")) is not PdfInteger stencilWidth
                || _reader.Resolve(stencil.Dictionary.Get("Height")) is not PdfInteger stencilHeight
                || stencilData is null || stencilWidth.Value <= 0 || stencilHeight.Value <= 0
                || stencilWidth.Value > int.MaxValue - 7 || stencilHeight.Value > int.MaxValue
                || stencilData.Length < (stencilWidth.Value + 7) / 8 * stencilHeight.Value
                || !PageImage.Sized(_reader, stencil, stencilWidth.Value, stencilHeight.Value, 1, 1))
            {
                return null;
            }
            sw = (int)stencilWidth.Value;
            sh = (int)stencilHeight.Value;
            stencilBits = stencilData[..((sw + 7) / 8 * sh)];
        }
        foreach (double[] area in _areas)
        {
            double[] unit = Box(inverse, area[0], area[1], area[2], area[3]); // the area in the image's unit square
            if (single)
            {
                BlankBits(pixels, (int)w, (int)h, unit);
            }
            else
            {
                Blank(pixels, (int)w, (int)h, n.Value, unit);
            }
            if (maskPixels is not null)
            {
                Blank(maskPixels, mw, mh, 1, unit);
            }
            if (stencilBits is not null)
            {
                BlankBits(stencilBits, sw, sh, unit);
            }
        }
        PdfDictionary copy = Without(d, Stale.Concat(new[] { "SMask", "Alternates", "OPI" }));
        copy.Set("Filter", new PdfName("FlateDecode"));
        if (jpx is not null)
        {
            copy = Without(copy, new[] { "SMaskInData" });
            copy.Set("BitsPerComponent", bits);
            if (uncolored)
            {
                copy.Set("ColorSpace", new PdfName(PageImage.Spaces[n.Value]));
            }
        }
        if (maskPixels is not null)
        {
            PdfDictionary maskDict = Without(((PdfStream)smaskObject).Dictionary, Stale);
            maskDict.Set("Filter", new PdfName("FlateDecode"));
            copy.Set("SMask", _add(new PdfStream(Filters.FlateEncode(maskPixels), maskDict)));
        }
        if (stencilBits is not null)
        {
            PdfDictionary stencilDict = Without(((PdfStream)stencilObject).Dictionary, Stale);
            stencilDict.Set("Filter", new PdfName("FlateDecode"));
            copy.Set("Mask", _add(new PdfStream(Filters.FlateEncode(stencilBits), stencilDict)));
        }
        return new PdfStream(Filters.FlateEncode(pixels), copy);
    }

    private static void Blank(byte[] buffer, int width, int height, int step, double[] unit)
    {
        int c0 = (int)Math.Max(0, Math.Floor(unit[0] * width));
        int c1 = (int)Math.Min(width, Math.Ceiling(unit[2] * width));
        int r0 = (int)Math.Max(0, Math.Floor((1 - unit[3]) * height));
        int r1 = (int)Math.Min(height, Math.Ceiling((1 - unit[1]) * height));
        if (c0 >= c1 || r0 >= r1)
        {
            return;
        }
        for (int row = r0; row < r1; row++)
        {
            Array.Clear(buffer, (row * width + c0) * step, (c1 - c0) * step);
        }
    }

    /// <summary>As Blank, for one bit per pixel.</summary>
    private static void BlankBits(byte[] buffer, int width, int height, double[] unit)
    {
        int c0 = (int)Math.Max(0, Math.Floor(unit[0] * width));
        int c1 = (int)Math.Min(width, Math.Ceiling(unit[2] * width));
        int r0 = (int)Math.Max(0, Math.Floor((1 - unit[3]) * height));
        int r1 = (int)Math.Min(height, Math.Ceiling((1 - unit[1]) * height));
        for (int row = r0; row < r1 && c0 < c1; row++)
        {
            for (int column = c0; column < c1; column++)
            {
                buffer[row * ((width + 7) / 8) + column / 8] &= (byte)~(0x80 >> column % 8);
            }
        }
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
