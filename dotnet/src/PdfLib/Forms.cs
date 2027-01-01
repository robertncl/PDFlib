using System.Text;
using System.Text.RegularExpressions;

namespace PdfLib;

/// <summary>
/// Interactive forms (ISO 32000-1:2008, 12.7): making fields, reading the field tree, filling
/// fields in and flattening them. Fields are shown by widget annotations (12.5.6.19) with
/// appearance streams (12.5.5), written here, so they look the same in every viewer.
/// </summary>
internal static class Forms
{
    // Field flags (12.7.3.1, tables 221, 226, 228, 230), as bit values.
    internal const int ReadOnly = 1;
    internal const int Required = 1 << 1;
    internal const int Multiline = 1 << 12;
    internal const int Password = 1 << 13;
    internal const int NoToggleToOff = 1 << 14;
    internal const int Radio = 1 << 15;
    internal const int Pushbutton = 1 << 16;
    internal const int Combo = 1 << 17;
    internal const int Edit = 1 << 18;
    internal const int FileSelect = 1 << 20;
    internal const int MultiSelect = 1 << 21;
    internal const int Comb = 1 << 24;
    internal const int NoExport = 1 << 2;

    private const int Print = 4; // annotation flags (12.5.3)
    private const int NotSeen = 2 | 32; // the annotation flags Hidden and NoView (12.5.3)
    private static readonly double[] Selected = { 0.6, 0.75, 0.86 }; // the background of a chosen item in a list box
    private const double Kappa = 0.5522847498;
    internal const int MaxDepth = 64;
    internal const int MaxNodes = 100_000;
    // Fields can share what they name: an array of kids, or a parent with a long name. So these count every use.
    private const int MaxKids = 5 * MaxNodes;
    internal const long MaxNameBytes = 64 * 1024 * 1024; // of all the full names together, as the file has them
    private const int MaxStates = 10 * MaxNodes; // of all the buttons of groups together

    private const long MaxStreamBytes = 64 * 1024 * 1024; // of all the values that are streams together

    /// <summary>
    /// The most characters that the fields an editor fills in may draw together: a field draws its
    /// text, and a list box all of its options, in each place the field is shown. Those of text in
    /// several lines count five times, and so do the characters and the cells of a comb field.
    /// </summary>
    internal const long MaxFilledText = 5_000_000;
    private const int MaxComb = 1000; // cells of a comb field
    internal static readonly string[] InheritedKeys = { "FT", "Ff", "V", "DA", "Q", "Opt", "MaxLen" };
    // A number as content streams write them (7.3.3): no exponents, no "Infinity" or "NaN".
    private static readonly Regex Number = new(@"^[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)$", RegexOptions.CultureInvariant);
    private static readonly Regex Whitespace = new(@"[\x00\t\n\x0c\r ]+", RegexOptions.CultureInvariant); // 7.2.2

    /// <summary>Resource names for the standard fonts in the form's default resources (DR).</summary>
    private static readonly Dictionary<string, string> FontNames = new()
    {
        ["Helvetica"] = "Helv", ["Helvetica-Bold"] = "HeBo", ["Helvetica-Oblique"] = "HeOb",
        ["Helvetica-BoldOblique"] = "HeBO", ["Times-Roman"] = "TiRo", ["Times-Bold"] = "TiBo",
        ["Times-Italic"] = "TiIt", ["Times-BoldItalic"] = "TiBI", ["Courier"] = "Cour", ["Courier-Bold"] = "CoBo",
        ["Courier-Oblique"] = "CoOb", ["Courier-BoldOblique"] = "CoBO", ["Symbol"] = "Symb", ["ZapfDingbats"] = "ZaDb",
    };

    internal static PdfDictionary Copy(PdfDictionary source)
    {
        var copy = new PdfDictionary();
        foreach (var (key, value) in source)
        {
            copy.Set(key, value);
        }
        return copy;
    }

    // -- reading ---------------------------------------------------------------------------------

    internal sealed record Widget(PdfReference? Reference, PdfDictionary Dictionary);

    /// <summary>A terminal field as the editor needs it: where it lives and what it inherits.</summary>
    internal sealed record Node(string Name, PdfReference? Reference, PdfDictionary Dictionary,
        Dictionary<string, PdfObject> Inherited, List<Widget> Widgets)
    {
        internal PdfObject? Get(string key) => Inherited.TryGetValue(key, out PdfObject? value) ? value : null;

        internal string Kind()
        {
            PdfObject? ft = Get("FT");
            int flags = Flags(Get("Ff"));
            if (new PdfName("Tx").Equals(ft))
            {
                return "text";
            }
            if (new PdfName("Btn").Equals(ft))
            {
                return (flags & Pushbutton) != 0 ? "button" : (flags & Radio) != 0 ? "radio" : "checkbox";
            }
            if (new PdfName("Ch").Equals(ft))
            {
                return (flags & Combo) != 0 ? "combo" : "list";
            }
            return new PdfName("Sig").Equals(ft) ? "signature" : "";
        }
    }

    internal static int Flags(PdfObject? obj) => obj is PdfInteger i ? unchecked((int)i.Value) : 0;

    /// <summary>The terminal fields of the form, in the order of the field tree.</summary>
    internal static List<Node> FieldNodes(PdfReader reader) =>
        reader.Resolve(reader.Catalog.Get("AcroForm")) is PdfDictionary acro
            && reader.Resolve(acro.Get("Fields")) is PdfArray fields ? TreeNodes(reader, fields) : new List<Node>();

    /// <summary>
    /// The terminal fields of a tree, that of a form or of an FDF file. Loops, depth and size are
    /// bounded, so a damaged or hostile tree cannot hang the reader.
    /// </summary>
    internal static List<Node> TreeNodes(PdfReader reader, PdfArray fields)
    {
        var output = new List<Node>();
        var seen = new HashSet<int>();
        var stack = new Stack<(PdfObject Item, string ParentName, long ParentBytes, Dictionary<string, PdfObject> Inherited, int Depth)>();
        for (int i = fields.Count - 1; i >= 0; i--)
        {
            stack.Push((fields[i], "", 0, new Dictionary<string, PdfObject>(), 0));
        }
        int count = 0;
        long kidCount = 0;
        long nameBytes = 0;
        while (stack.Count > 0)
        {
            var (item, parentName, parentBytes, inherited, depth) = stack.Pop();
            if (++count > MaxNodes)
            {
                break;
            }
            if (item is PdfReference r && !seen.Add(r.Number))
            {
                continue;
            }
            if (reader.Resolve(item) is not PdfDictionary d)
            {
                continue;
            }
            var given = reader.Resolve(d.Get("T")) as PdfString;
            string partial = given?.ToText() ?? "";
            long size = parentBytes + (given?.Value.Length ?? 0);
            nameBytes += size;
            if (nameBytes > MaxNameBytes)
            {
                break;
            }
            string name = parentName.Length > 0 && partial.Length > 0 ? parentName + "." + partial
                : partial.Length == 0 ? parentName : partial;
            var mine = new Dictionary<string, PdfObject>(inherited);
            foreach (string key in InheritedKeys)
            {
                if (d.ContainsKey(key))
                {
                    mine[key] = reader.Resolve(d.Get(key));
                }
            }
            var kids = reader.Resolve(d.Get("Kids")) as PdfArray;
            kidCount += kids?.Count ?? 0;
            if (kidCount > MaxKids)
            {
                break;
            }
            List<PdfObject> kidItems = kids?.ToList() ?? new List<PdfObject>();
            List<PdfObject> resolved = kidItems.Select(k => reader.Resolve(k)).ToList();
            if (resolved.Any(k => k is PdfDictionary kd && kd.ContainsKey("T")))
            {
                if (depth + 1 < MaxDepth)
                {
                    for (int i = kidItems.Count - 1; i >= 0; i--)
                    {
                        if (resolved[i] is PdfDictionary kd && kd.ContainsKey("T"))
                        {
                            stack.Push((kidItems[i], name, size, mine, depth + 1));
                        }
                    }
                }
                continue;
            }
            PdfReference? reference = item as PdfReference;
            var widgets = new List<Widget>();
            if (kidItems.Count == 0)
            {
                widgets.Add(new Widget(reference, d));
            }
            else
            {
                for (int i = 0; i < kidItems.Count; i++)
                {
                    if (resolved[i] is PdfDictionary w)
                    {
                        widgets.Add(new Widget(kidItems[i] as PdfReference, w));
                    }
                }
            }
            output.Add(new Node(name, reference, d, mine, widgets));
        }
        return output;
    }

    /// <summary>Object number of each annotation listed by a page -> the page index.</summary>
    private static Dictionary<int, int> WidgetPages(PdfReader reader)
    {
        var pages = new Dictionary<int, int>();
        var seen = new HashSet<PdfArray>(ReferenceEqualityComparer.Instance); // pages can share one: the first counts
        for (int index = 0; index < reader.Pages.Count; index++)
        {
            if (reader.Resolve(reader.Pages[index].Get("Annots")) is PdfArray annots && seen.Add(annots))
            {
                foreach (PdfObject item in annots.Take(MaxNodes))
                {
                    if (item is PdfReference r)
                    {
                        pages.TryAdd(r.Number, index);
                    }
                }
            }
        }
        return pages;
    }

    /// <summary>The numbers of an array: a color, a rectangle or a matrix, so never more than six.</summary>
    internal static double[]? Numbers(Func<PdfObject?, PdfObject> resolve, PdfObject? obj)
    {
        if (resolve(obj) is not PdfArray { Count: <= 6 } array)
        {
            return null;
        }
        var output = new double[array.Count];
        for (int i = 0; i < output.Length; i++)
        {
            switch (resolve(array[i]))
            {
                case PdfInteger n:
                    output[i] = n.Value;
                    break;
                case PdfReal real:
                    output[i] = real.Value;
                    break;
                default:
                    return null;
            }
        }
        return output;
    }

    internal static double[]? RectOf(PdfReader reader, PdfDictionary d)
    {
        double[]? v = Numbers(o => reader.Resolve(o), d.Get("Rect"));
        if (v is not { Length: 4 })
        {
            return null;
        }
        return new[] { Math.Min(v[0], v[2]), Math.Min(v[1], v[3]), Math.Max(v[0], v[2]), Math.Max(v[1], v[3]) };
    }

    /// <summary>A string or a name as text, or null.</summary>
    internal static string? ValueText(PdfObject? obj) => obj switch
    {
        PdfString s => s.ToText(),
        PdfName n => PdfName.Text(n.Value),
        _ => null,
    };

    /// <summary>
    /// Reads the values of fields as text: strings, names, and text streams (7.9.3). A string without
    /// a byte order mark can be in an <paramref name="encoding"/> that an FDF file names.
    /// </summary>
    internal sealed class ValueReader(PdfReader reader, string? encoding = null)
    {
        // A stream or an array is read once, however many fields share it.
        private readonly Dictionary<PdfObject, string?> _streams = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<PdfObject, List<string>> _arrays = new(ReferenceEqualityComparer.Instance);
        private long _left = MaxStreamBytes;

        /// <summary>The texts of a value, which can be an array of them.</summary>
        internal IReadOnlyList<string> All(PdfObject? obj)
        {
            if (obj is not PdfArray array)
            {
                return Text(obj) is { } text ? new[] { text } : Array.Empty<string>();
            }
            if (!_arrays.TryGetValue(array, out List<string>? found))
            {
                _arrays[array] = found = array.Select(item => Text(reader.Resolve(item))).OfType<string>().ToList();
            }
            return found;
        }

        internal string? Text(PdfObject? obj)
        {
            switch (obj)
            {
                case PdfString s when encoding is not null:
                    return Decoded(s, encoding);
                case PdfStream stream:
                    if (!_streams.TryGetValue(stream, out string? found))
                    {
                        _streams[stream] = found = StreamText(stream);
                    }
                    return found;
                default:
                    return ValueText(obj);
            }
        }

        private static string Decoded(PdfString text, string encoding)
        {
            byte[] data = text.Value.ToArray();
            string name = Xml.Lower(encoding).Replace('-', '_');
            bool marked = data is [0xFE, 0xFF, ..] or [0xEF, 0xBB, 0xBF, ..];
            if (marked || (name != "utf_16" && data.All(b => b < 0x80)))
            {
                return text.ToText();
            }
            if (name is not ("utf_8" or "utf_16"))
            {
                throw new PdfUnsupportedException($"values in the encoding {encoding} are not supported");
            }
            byte[] mark = name == "utf_8" ? new byte[] { 0xEF, 0xBB, 0xBF } : new byte[] { 0xFE, 0xFF };
            return new PdfString(mark.Concat(data).ToArray()).ToText();
        }

        /// <summary>The text of a stream, or null if it is damaged or the streams are too long.</summary>
        private string? StreamText(PdfStream stream)
        {
            if (_left < 0)
            {
                return null;
            }
            byte[] data;
            try
            {
                data = reader.DecodeStream(stream);
            }
            catch (PdfException)
            {
                return null;
            }
            _left -= data.Length;
            return _left >= 0 ? new PdfString(data).ToText() : null;
        }
    }

    /// <summary>The normal appearances of a button's widget, by state.</summary>
    private static PdfDictionary? Looks(PdfReader reader, Widget widget) =>
        reader.Resolve(widget.Dictionary.Get("AP")) is PdfDictionary ap ? reader.Resolve(ap.Get("N")) as PdfDictionary : null;

    /// <summary>The names of the states of a button's widgets other than Off, or the first <paramref name="limit"/> of them.</summary>
    internal static List<string> OnStates(PdfReader reader, IEnumerable<Widget> widgets, int limit = int.MaxValue)
    {
        var states = new List<string>();
        var known = new HashSet<string> { "Off" };
        var seen = new HashSet<PdfDictionary>(ReferenceEqualityComparer.Instance); // widgets can share theirs
        foreach (Widget widget in widgets)
        {
            if (Looks(reader, widget) is PdfDictionary looks && seen.Add(looks))
            {
                states.AddRange(looks.Keys.Where(known.Add).Take(limit - states.Count));
                if (states.Count >= limit)
                {
                    break;
                }
            }
        }
        return states;
    }

    /// <summary>The names that <paramref name="text"/> may stand for: itself, or the one whose bytes are not UTF-8 and is shown so.</summary>
    private static List<string> StateNames(string text)
    {
        if (text.All(c => c <= 0xFF))
        {
            string name = PdfName.Decode(Encoding.Latin1.GetBytes(text));
            if (name != text && PdfName.Text(name) == text)
            {
                return new List<string> { text, name };
            }
        }
        return new List<string> { text };
    }

    /// <summary>A choice field's options as (export value, shown text).</summary>
    private static List<(string Export, string Shown)> ChoiceOptions(PdfReader reader, PdfObject? opt)
    {
        var output = new List<(string, string)>();
        if (opt is not PdfArray array)
        {
            return output;
        }
        foreach (PdfObject entry in array.Take(MaxNodes))
        {
            PdfObject item = reader.Resolve(entry);
            if (item is PdfString s)
            {
                output.Add((s.ToText(), s.ToText()));
            }
            else if (item is PdfArray { Count: 2 } pair && reader.Resolve(pair[0]) is PdfString export
                && reader.Resolve(pair[1]) is PdfString shown)
            {
                output.Add((export.ToText(), shown.ToText()));
            }
        }
        return output;
    }

    internal static List<FormField> Read(PdfReader reader)
    {
        Dictionary<int, int> pages = WidgetPages(reader);
        var output = new List<FormField>();
        // What an array or dictionary holds is read once, however many fields share it.
        var texts = new ValueReader(reader);
        var optionsOf = new Dictionary<PdfArray, List<string>>(ReferenceEqualityComparer.Instance);
        var statesOf = new Dictionary<PdfDictionary, List<string>>(ReferenceEqualityComparer.Instance);
        int states = 0;
        foreach (Node node in FieldNodes(reader))
        {
            string kind = node.Kind();
            IReadOnlyList<string> values = texts.All(node.Get("V"));
            string? value = values.Count > 0 ? values[0] : null;
            List<string>? options = null;
            if (kind is "checkbox" or "radio")
            {
                if (node.Widgets.Count == 1 && Looks(reader, node.Widgets[0]) is PdfDictionary looks)
                {
                    if (!statesOf.TryGetValue(looks, out options))
                    {
                        statesOf[looks] = options = OnStates(reader, node.Widgets).ConvertAll(PdfName.Text);
                    }
                }
                else if (states < MaxStates)
                {
                    options = OnStates(reader, node.Widgets).ConvertAll(PdfName.Text);
                    states += options.Count;
                }
            }
            else if (node.Get("Opt") is PdfArray opt && !optionsOf.TryGetValue(opt, out options))
            {
                optionsOf[opt] = options = ChoiceOptions(reader, opt).Select(o => o.Export).ToList();
            }
            var widgets = node.Widgets.Select(w => new FieldWidget(
                w.Reference is not null && pages.TryGetValue(w.Reference.Number, out int page) ? page : null,
                RectOf(reader, w.Dictionary))).ToList();
            output.Add(new FormField(node.Name, kind, value, values, options ?? new List<string>(), Flags(node.Get("Ff")), widgets,
                node.Dictionary));
        }
        return output;
    }

    // -- appearances -----------------------------------------------------------------------------

    /// <summary>The operator that sets a gray, RGB or CMYK color (8.6.8).</summary>
    internal static byte[] ColorOp(double[] color, bool stroke)
    {
        var output = new StringBuilder();
        foreach (double v in color)
        {
            output.Append(PdfReal.Format(v)).Append(' ');
        }
        output.Append(color.Length switch
        {
            1 => stroke ? "G" : "g",
            3 => stroke ? "RG" : "rg",
            _ => stroke ? "K" : "k",
        });
        return Encoding.ASCII.GetBytes(output.ToString());
    }

    private static double[]? Rgb(Color? color) => color is Color c ? new[] { c.Red, c.Green, c.Blue } : null;

    /// <summary>How a field is drawn: its widget's size, border and background, and the text style.</summary>
    internal sealed record Look(double Width, double Height, Font Font, string FontName, double Size,
        double[] Color, int Align, double[]? Border, double BorderWidth, double[]? Background)
    {
        internal double Inset => Border is not null ? BorderWidth : 0.0;

        internal void Frame(ContentBuilder c, bool round)
        {
            double w = Width, h = Height, bw = BorderWidth;
            if (Background is not null)
            {
                c.Raw(ColorOp(Background, false));
                if (round)
                {
                    Circle(c, w / 2, h / 2, Math.Min(w, h) / 2);
                }
                else
                {
                    c.Rectangle(0, 0, w, h);
                }
                c.Fill();
            }
            if (Border is not null && bw > 0)
            {
                c.SetLineWidth(bw);
                c.Raw(ColorOp(Border, true));
                if (round)
                {
                    Circle(c, w / 2, h / 2, (Math.Min(w, h) - bw) / 2);
                }
                else
                {
                    c.Rectangle(bw / 2, bw / 2, w - bw, h - bw);
                }
                c.Stroke();
            }
        }
    }

    private static void Circle(ContentBuilder c, double cx, double cy, double r)
    {
        double k = r * Kappa;
        c.MoveTo(cx + r, cy);
        c.CurveTo(cx + r, cy + k, cx + k, cy + r, cx, cy + r);
        c.CurveTo(cx - k, cy + r, cx - r, cy + k, cx - r, cy);
        c.CurveTo(cx - r, cy - k, cx - k, cy - r, cx, cy - r);
        c.CurveTo(cx + k, cy - r, cx + r, cy - k, cx + r, cy);
        c.ClosePath();
    }

    /// <summary>The lines a text field of several lines shows.</summary>
    private static List<TextLine> TextLines(Look look, string text) => look.Font.WrapLines(text,
        look.Size != 0 ? look.Size : 12.0, Math.Max(look.Width - 2 * (look.Inset + 2), 1.0));

    /// <summary>
    /// The font size for a single line of text that fits the field: as tall as the field allows,
    /// at most 12 points, and narrow enough for the text.
    /// </summary>
    private static double AutoSize(Look look, TextLine line)
    {
        Font font = look.Font;
        double pad = look.Inset + 2;
        double size = (look.Height - 2 * pad) * 1000 / (font.Ascent - font.Descent);
        size = Math.Min(size, 12.0);
        if (line.Width > 0)
        {
            size = Math.Min(size, (look.Width - 2 * pad) * 1000 / line.Width);
        }
        return Math.Max(size, 1.0);
    }

    private static readonly byte[] Tx = Encoding.ASCII.GetBytes("/Tx BMC");
    private static readonly byte[] Clip = Encoding.ASCII.GetBytes("W n");
    private static readonly byte[] Emc = Encoding.ASCII.GetBytes("EMC");

    /// <summary>The number of cells of an existing text field (Table 228, Comb), or 0.</summary>
    internal static int CombOf(int flags, PdfObject? maxLength) =>
        (flags & Comb) != 0 && (flags & (Multiline | Password | FileSelect)) == 0
            && maxLength is PdfInteger { Value: > 0 and <= MaxComb } length ? (int)length.Value : 0;

    /// <summary>What is in each cell of a comb field, from left to right: a character, with the marks on it.</summary>
    internal static List<string> Cells(string text)
    {
        int[] chars = UnicodeText.CodePoints(text);
        var runs = new List<int[]>(); // start, end, level
        for (int i = 0; i < chars.Length; i++)
        {
            if (runs.Count > 0 && UnicodeText.IsMarks(UnicodeText.ToText(chars[i])))
            {
                runs[^1][1]++;
            }
            else
            {
                runs.Add(new[] { i, i + 1, 0 });
            }
        }
        if (UnicodeText.IsRtl(text))
        {
            var found = UnicodeText.Levels(chars, -1);
            int[] levels = UnicodeText.LineLevels(chars, found.Levels, found.Base);
            runs.ForEach(run => run[2] = levels[run[0]]);
            UnicodeText.Reorder(runs);
        }
        return runs.ConvertAll(run => run[1] == run[0] + 1 && (run[2] & 1) != 0
            ? UnicodeText.ToText(UnicodeText.Mirror(chars[run[0]]))
            : string.Concat(chars[run[0]..run[1]].Select(UnicodeText.ToText)));
    }

    /// <summary>Draws the text of a comb field, each character in the middle of its cell.</summary>
    private static void ShowCells(Look look, string text, int comb, ContentBuilder c)
    {
        Font font = look.Font;
        List<TextLine> lines = Cells(text).Take(comb).Select(font.Line).ToList();
        double cell = look.Width / comb;
        double size = look.Size;
        if (size == 0)
        {
            size = (look.Height - 2 * (look.Inset + 2)) * 1000 / (font.Ascent - font.Descent);
            size = Math.Min(size, 12.0);
            double widest = lines.Max(line => (double)line.Width);
            if (widest > 0)
            {
                size = Math.Min(size, cell * 1000 / widest);
            }
            size = Math.Max(size, 1.0);
        }
        int empty = comb - lines.Count;
        int first = look.Align == 0 ? 0 : look.Align == 1 ? empty / 2 : empty;
        double baseline = (look.Height - (font.Ascent - font.Descent) * size / 1000) / 2 - font.Descent * size / 1000;
        c.BeginText().SetFont(look.FontName, size).Raw(ColorOp(look.Color, false));
        for (int i = 0; i < lines.Count; i++)
        {
            TextLine line = lines[i];
            c.SetTextMatrix(1, 0, 0, 1, (first + i) * cell + (cell - line.Width * size / 1000) / 2, baseline);
            line.Show(c, size);
        }
        c.EndText();
    }

    /// <summary>
    /// Variable text in a field (12.7.3.3): the frame, then the text clipped to the field inside a
    /// marked-content sequence tagged Tx. <paramref name="comb"/> is the number of cells that the text is
    /// laid out in, one character in each, or 0.
    /// </summary>
    internal static byte[] TextAppearance(Look look, string text, bool multiline, int comb = 0)
    {
        var c = new ContentBuilder();
        look.Frame(c, false);
        if (comb > 1 && look.Border is not null && look.BorderWidth > 0)
        {
            for (int i = 1; i < comb; i++)
            {
                double x = i * look.Width / comb;
                c.MoveTo(x, 0).LineTo(x, look.Height);
            }
            c.Stroke();
        }
        c.Raw(Tx);
        double inset = look.Inset;
        double pad = inset + 2;
        Font font = look.Font;
        c.SaveState().Rectangle(inset, inset, look.Width - 2 * inset, look.Height - 2 * inset).Raw(Clip);
        if (text.Length > 0 && comb > 0)
        {
            ShowCells(look, text, comb, c);
        }
        else if (text.Length > 0)
        {
            double size;
            List<TextLine> lines;
            double baseline;
            if (multiline)
            {
                size = look.Size != 0 ? look.Size : 12.0;
                lines = TextLines(look, text);
                baseline = look.Height - pad - font.Ascent * size / 1000;
            }
            else
            {
                TextLine line = font.Line(text);
                size = look.Size != 0 ? look.Size : AutoSize(look, line);
                lines = new List<TextLine> { line };
                baseline = (look.Height - (font.Ascent - font.Descent) * size / 1000) / 2 - font.Descent * size / 1000;
            }
            c.BeginText().SetFont(look.FontName, size).Raw(ColorOp(look.Color, false));
            foreach (TextLine line in lines)
            {
                double x = Aligned(look, line, size);
                c.SetTextMatrix(1, 0, 0, 1, x, baseline);
                line.Show(c, size);
                baseline -= size * 1.2;
            }
            c.EndText();
        }
        c.RestoreState().Raw(Emc);
        return c.Data;
    }

    private static double Aligned(Look look, TextLine line, double size)
    {
        double pad = look.Inset + 2;
        if (look.Align == 0)
        {
            return pad;
        }
        double width = line.Width * size / 1000;
        return look.Align == 1 ? (look.Width - width) / 2 : look.Width - pad - width;
    }

    /// <summary>A list box: one option a line, the chosen one (-1 for none) on a colored band.</summary>
    internal static byte[] ListAppearance(Look look, IReadOnlyList<string> shown, IReadOnlyList<int> selected)
    {
        var c = new ContentBuilder();
        look.Frame(c, false);
        c.Raw(Tx);
        double inset = look.Inset;
        Font font = look.Font;
        double size = look.Size != 0 ? look.Size : 12.0;
        double leading = size * 1.2;
        c.SaveState().Rectangle(inset, inset, look.Width - 2 * inset, look.Height - 2 * inset).Raw(Clip);
        double top = look.Height - inset - 1;
        foreach (int i in selected)
        {
            c.SetFillRgb(Selected[0], Selected[1], Selected[2])
                .Rectangle(inset, top - (i + 1) * leading, look.Width - 2 * inset, leading).Fill();
        }
        if (shown.Count > 0)
        {
            c.BeginText().SetFont(look.FontName, size).Raw(ColorOp(look.Color, false));
            for (int i = 0; i < shown.Count; i++)
            {
                TextLine line = font.Line(shown[i]);
                double baseline = top - i * leading - (leading - (font.Ascent - font.Descent) * size / 1000) / 2
                    - font.Ascent * size / 1000;
                c.SetTextMatrix(1, 0, 0, 1, Aligned(look, line, size), baseline);
                line.Show(c, size);
            }
            c.EndText();
        }
        c.RestoreState().Raw(Emc);
        return c.Data;
    }

    internal static byte[] CheckAppearance(Look look, bool on)
    {
        var c = new ContentBuilder();
        look.Frame(c, false);
        if (on)
        {
            double w = look.Width, h = look.Height;
            c.SetLineWidth(Math.Min(w, h) * 0.1).Raw(ColorOp(look.Color, true)).Raw(Encoding.ASCII.GetBytes("1 J 1 j"));
            c.MoveTo(w * 0.2, h * 0.52).LineTo(w * 0.42, h * 0.28).LineTo(w * 0.8, h * 0.75).Stroke();
        }
        return c.Data;
    }

    internal static byte[] RadioAppearance(Look look, bool on)
    {
        var c = new ContentBuilder();
        look.Frame(c, true);
        if (on)
        {
            c.Raw(ColorOp(look.Color, false));
            Circle(c, look.Width / 2, look.Height / 2, Math.Min(look.Width, look.Height) * 0.25);
            c.Fill();
        }
        return c.Data;
    }

    internal static PdfStream Form(byte[] data, double width, double height, PdfDictionary? resources = null,
        double[]? matrix = null)
    {
        var d = new PdfDictionary().Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"))
            .Set("BBox", PdfArray.Of(0, 0, width, height));
        if (matrix is not null)
        {
            d.Set("Matrix", Annotation.Array(matrix));
        }
        if (resources is not null)
        {
            d.Set("Resources", resources);
        }
        return new PdfStream(data, d);
    }

    // -- new fields ------------------------------------------------------------------------------

    /// <summary>What field writing needs from a writer: add an object, or reserve a number and set it later.</summary>
    internal record Objects(Func<PdfObject, PdfReference> Add, Func<PdfReference> Reserve,
        Action<PdfReference, PdfObject> Set)
    {
        /// <summary>Those of a new file.</summary>
        internal static Objects Of(PdfWriter writer) => new(o => writer.Add(o), writer.Reserve, (r, o) => writer.Set(r, o));
    }

    /// <summary>The fonts of the form's default resources (DR): resource name and font object, by font name.</summary>
    internal sealed class FieldFonts
    {
        private readonly Func<PdfObject, PdfReference> _add;
        private readonly HashSet<string> _taken;
        private readonly Dictionary<Font, PdfReference> _embedded; // the embedded fonts' references

        internal FieldFonts(Func<PdfObject, PdfReference> add, Dictionary<Font, PdfReference> embedded,
            IEnumerable<string>? taken = null)
        {
            _add = add;
            _embedded = embedded;
            _taken = new HashSet<string>(taken ?? Array.Empty<string>());
        }

        /// <summary>Says that other fonts of the form have these names.</summary>
        internal void Reserve(IEnumerable<string> names) => _taken.UnionWith(names);

        // Font -> (resource name, reference), in order of first use.
        internal List<(Font Font, string Name, PdfReference Reference)> Used { get; } = new();

        internal (string Name, PdfReference Reference) Use(Font font)
        {
            foreach (var entry in Used)
            {
                if (ReferenceEquals(entry.Font, font))
                {
                    return (entry.Name, entry.Reference);
                }
            }
            string baseName = font is TrueTypeFont ? "Emb" : FontNames[font.Name];
            string name = baseName;
            int number = 1;
            while (_taken.Contains(name))
            {
                number++;
                name = baseName + number;
            }
            PdfReference reference;
            if (font is StandardFont standard)
            {
                reference = _add(standard.ToDictionary());
            }
            else
            {
                _taken.Add(name);
                reference = _embedded[font];
            }
            Used.Add((font, name, reference));
            return (name, reference);
        }
    }

    internal static void CheckName(string name)
    {
        if (string.IsNullOrEmpty(name))
        {
            throw new ArgumentException("a field needs a name");
        }
        if (name.Contains('.'))
        {
            throw new ArgumentException("a field name cannot contain '.', which separates the parts of a full name");
        }
    }

    /// <summary>
    /// Notes in <paramref name="owner"/> what an embedded font draws in a field:
    /// <paramref name="texts"/>, and if a person may type in it (<paramref name="typed"/>) the
    /// characters of Basic Latin and Latin-1 the font has. <paramref name="lines"/> are those the first
    /// text is broken into, if it is.
    /// </summary>
    internal static void RecordText(IPageOwner owner, Font? font, IEnumerable<string> texts, bool typed,
        List<TextLine>? lines)
    {
        if (font is not TrueTypeFont)
        {
            return;
        }
        foreach (string text in texts)
        {
            owner.FontResource(font, text, lines);
            lines = null;
        }
        for (int c = 0x20; typed && c < 0x100; c++)
        {
            string text = ((char)c).ToString();
            if (c is < 0x7F or >= 0xA0 && font.CanEncode(text))
            {
                owner.FontResource(font, text);
            }
        }
    }

    /// <summary>A field made on a page. Subclasses write its widget dictionaries and appearances.</summary>
    internal abstract class NewField
    {
        protected NewField(string name, Font? font, double size, FieldOptions o)
        {
            CheckName(name);
            Name = name;
            Font = font;
            Tooltip = o.Tooltip;
            Annotation.Finite(size);
            if (size < 0)
            {
                throw new ArgumentException("font size cannot be negative (0 fits the text to the field)");
            }
            Size = size;
            Color = Rgb(o.Color)!;
            Border = Rgb(o.Border);
            Background = Rgb(o.Background);
            FieldFlags = (o.ReadOnly ? ReadOnly : 0) | (o.Required ? Required : 0);
        }

        private static long _made;

        /// <summary>When it was made, among the others.</summary>
        internal long Order { get; } = Interlocked.Increment(ref _made);

        internal FieldScripts? Scripts { get; init; }

        /// <summary>What a push button does.</summary>
        internal PdfAction? Action { get; init; }

        /// <summary>The pages and layers that the action names, while the field is written.</summary>
        internal PdfAction.Context? Context { get; set; }

        /// <summary>Where it was written last.</summary>
        internal PdfReference? Reference { get; set; }

        /// <summary>The text on a push button.</summary>
        internal virtual string Caption => "";

        internal string Name { get; }
        internal string? Tooltip { get; }
        internal Font? Font { get; }
        protected double Size { get; }
        protected double[] Color { get; }
        protected double[]? Border { get; }
        protected double[]? Background { get; }
        protected int FieldFlags { get; set; }

        /// <summary>The layer open when the field was added, or null.</summary>
        internal Layer? Layer { get; set; }

        /// <summary>The layer's group, while the field is written.</summary>
        internal PdfReference? Oc { get; set; }

        /// <summary>Its widgets' places in the structure tree, in a tagged document.</summary>
        internal List<Structure.Place> Places { get; } = new();

        /// <summary>The parent tree key of the widget written next, while the field is; -1 for none.</summary>
        internal int NextKey { get; set; } = -1;

        internal virtual int WidgetCount => 1;

        /// <summary>What the field shows in its font.</summary>
        internal virtual IEnumerable<string> Texts => Array.Empty<string>();

        /// <summary>Whether a person may type in the field.</summary>
        internal virtual bool Typed => false;

        /// <summary>The lines the first of the texts is broken into, if it is.</summary>
        internal virtual List<TextLine>? Lines() => null;

        /// <summary><paramref name="d"/> with the field's name and its description (TU).</summary>
        protected PdfDictionary Named(PdfDictionary d)
        {
            d.Set("T", PdfString.Text(Name));
            if (Tooltip is not null)
            {
                d.Set("TU", PdfString.Text(Tooltip));
            }
            return d;
        }

        protected Look MakeLook(double width, double height, string fontName, int align) =>
            new(width, height, Font ?? StandardFont.Of("Helvetica"), fontName, Size, Color, align, Border, 1.0,
                Background);

        protected void WidgetEntries(PdfDictionary d, double[] rect, PdfReference page)
        {
            d.Set("Rect", Annotation.Array(rect)).Set("F", Print).Set("P", page);
            var mk = new PdfDictionary();
            if (Border is not null)
            {
                mk.Set("BC", Annotation.Array(Border));
            }
            if (Background is not null)
            {
                mk.Set("BG", Annotation.Array(Background));
            }
            if (Caption.Length > 0)
            {
                mk.Set("CA", PdfString.Text(Caption));
            }
            if (mk.Count > 0)
            {
                d.Set("MK", mk);
            }
            if (Border is not null)
            {
                d.Set("BS", new PdfDictionary().Set("W", 1).Set("S", new PdfName("S")));
            }
            if (Oc is not null)
            {
                d.Set("OC", Oc);
            }
            if (NextKey >= 0)
            {
                d.Set("StructParent", NextKey++);
            }
            if (Scripts is not null)
            {
                d.Set("AA", Scripts.ToDictionary());
            }
            if (Action is not null)
            {
                d.Set("A", Action.ToDictionary(Context!));
            }
        }

        protected PdfString Da(string fontName) => new(Encoding.Latin1.GetBytes(
            $"/{fontName} {PdfReal.Format(Size)} Tf {PdfReal.Format(Color[0])} {PdfReal.Format(Color[1])} {PdfReal.Format(Color[2])} rg"));

        protected PdfDictionary NewWidget(string ft)
        {
            PdfDictionary d = Named(new PdfDictionary().Set("Type", new PdfName("Annot"))
                .Set("Subtype", new PdfName("Widget")).Set("FT", new PdfName(ft)));
            if (FieldFlags != 0)
            {
                d.Set("Ff", FieldFlags);
            }
            return d;
        }

        /// <summary>Writes the field; returns its reference and its widgets'.</summary>
        internal abstract (PdfReference Field, List<PdfReference> Widgets) Write(Objects objects, PdfReference page,
            FieldFonts fonts);
    }

    internal sealed class TextField : NewField
    {
        private readonly double[] _rect;
        private readonly string _value;
        private readonly int _align;
        private readonly int _maxLength;

        internal TextField(string name, double[] rect, string? value, FieldOptions o) : base(name, o.Font, o.Size, o)
        {
            if (o.MaxLength < 0)
            {
                throw new ArgumentException("max length is a whole number of at least 1 (0 for no limit)");
            }
            value ??= "";
            if (o.MaxLength > 0 && CodePoints(value) > o.MaxLength)
            {
                throw new ArgumentException($"the value is longer than max length ({o.MaxLength})");
            }
            if (o.Comb && (o.MaxLength == 0 || o.MaxLength > MaxComb || o.Multiline || o.Password))
            {
                throw new ArgumentException(
                    $"a comb field needs a max length of at most {MaxComb}, and cannot be multiline or a password");
            }
            // Fails now for characters the font cannot show; only a multiline field takes line breaks.
            Font!.Encode(o.Multiline ? value.Replace("\n", "") : value);
            _rect = rect;
            _value = value;
            _align = (int)o.Align;
            _maxLength = o.MaxLength;
            FieldFlags |= (o.Multiline ? Multiline : 0) | (o.Password ? Password : 0) | (o.Comb ? Comb : 0);
            Scripts = o.Scripts;
        }

        internal override IEnumerable<string> Texts => (FieldFlags & Comb) != 0 ? Cells(_value).Append(" ")
            : new[] { (FieldFlags & Password) != 0 ? "*" : _value, " " };

        internal override List<TextLine>? Lines() => (FieldFlags & Multiline) == 0 || (FieldFlags & Password) != 0 ? null
            : TextLines(MakeLook(_rect[2] - _rect[0], _rect[3] - _rect[1], "", _align), _value);

        internal override bool Typed => (FieldFlags & ReadOnly) == 0;

        internal override (PdfReference, List<PdfReference>) Write(Objects objects, PdfReference page, FieldFonts fonts)
        {
            var (fontName, fontRef) = fonts.Use(Font!);
            Look look = MakeLook(_rect[2] - _rect[0], _rect[3] - _rect[1], fontName, _align);
            string shown = (FieldFlags & Password) != 0 ? new string('*', CodePoints(_value)) : _value;
            byte[] data = TextAppearance(look, shown, (FieldFlags & Multiline) != 0,
                (FieldFlags & Comb) != 0 ? _maxLength : 0);
            PdfReference normal = objects.Add(Form(data, look.Width, look.Height,
                new PdfDictionary().Set("Font", new PdfDictionary().Set(fontName, fontRef))));
            PdfDictionary d = NewWidget("Tx");
            if (_value.Length > 0)
            {
                d.Set("V", PdfString.Text(_value));
            }
            d.Set("DA", Da(fontName));
            if (_align != 0)
            {
                d.Set("Q", _align);
            }
            if (_maxLength > 0)
            {
                d.Set("MaxLen", _maxLength);
            }
            WidgetEntries(d, _rect, page);
            d.Set("AP", new PdfDictionary().Set("N", normal));
            PdfReference reference = objects.Add(d);
            return (reference, new List<PdfReference> { reference });
        }
    }

    internal sealed class PushButton : NewField
    {
        private readonly double[] _rect;

        internal PushButton(string name, double[] rect, string caption, PdfAction? action, FieldOptions o)
            : base(name, o.Font, o.Size, o)
        {
            NoScripts(o);
            ArgumentNullException.ThrowIfNull(caption);
            Font!.Encode(caption);
            _rect = rect;
            Caption = caption;
            Action = action;
            FieldFlags = (FieldFlags & ~Required) | Pushbutton;
        }

        internal override string Caption { get; }

        internal override IEnumerable<string> Texts => new[] { Caption };

        internal override (PdfReference, List<PdfReference>) Write(Objects objects, PdfReference page, FieldFonts fonts)
        {
            var (fontName, fontRef) = fonts.Use(Font!);
            Look look = MakeLook(_rect[2] - _rect[0], _rect[3] - _rect[1], fontName, 1);
            PdfReference normal = objects.Add(Form(TextAppearance(look, Caption, false), look.Width, look.Height,
                new PdfDictionary().Set("Font", new PdfDictionary().Set(fontName, fontRef))));
            PdfDictionary d = NewWidget("Btn").Set("DA", Da(fontName));
            WidgetEntries(d, _rect, page);
            d.Set("AP", new PdfDictionary().Set("N", normal));
            PdfReference reference = objects.Add(d);
            return (reference, new List<PdfReference> { reference });
        }
    }

    /// <summary>Scripts of other fields would never run, or not as meant.</summary>
    private static void NoScripts(FieldOptions o)
    {
        if (o.Scripts is not null)
        {
            throw new ArgumentException("scripts are for text fields and combo boxes");
        }
    }

    internal sealed class Checkbox : NewField
    {
        private readonly double[] _rect;
        private readonly bool _checked;

        internal Checkbox(string name, double x, double y, double size, bool isChecked, FieldOptions o)
            : base(name, null, 0, o)
        {
            NoScripts(o);
            _rect = Annotation.Box(x, y, size, size);
            _checked = isChecked;
        }

        internal override (PdfReference, List<PdfReference>) Write(Objects objects, PdfReference page, FieldFonts fonts)
        {
            Look look = MakeLook(_rect[2] - _rect[0], _rect[3] - _rect[1], "", 0);
            PdfReference on = objects.Add(Form(CheckAppearance(look, true), look.Width, look.Height));
            PdfReference off = objects.Add(Form(CheckAppearance(look, false), look.Width, look.Height));
            var state = new PdfName(_checked ? "Yes" : "Off");
            PdfDictionary d = NewWidget("Btn");
            d.Set("V", state);
            WidgetEntries(d, _rect, page);
            d.Set("AS", state);
            d.Set("AP", new PdfDictionary().Set("N", new PdfDictionary().Set("Yes", on).Set("Off", off)));
            PdfReference reference = objects.Add(d);
            return (reference, new List<PdfReference> { reference });
        }
    }

    internal sealed class RadioGroup : NewField
    {
        private readonly List<(string Value, double[] Rect)> _buttons = new();
        private readonly string? _selected;

        internal override int WidgetCount => _buttons.Count;

        internal RadioGroup(string name, IReadOnlyList<(string Value, double X, double Y)> buttons, string? selected,
            double size, FieldOptions o) : base(name, null, 0, o)
        {
            NoScripts(o);
            if (buttons is null || buttons.Count == 0)
            {
                throw new ArgumentException("a radio group needs at least one button");
            }
            foreach (var (value, x, y) in buttons)
            {
                if (string.IsNullOrEmpty(value) || value == "Off")
                {
                    throw new ArgumentException("each radio button needs a value, which cannot be 'Off'");
                }
                if (_buttons.Any(b => b.Value == value))
                {
                    throw new ArgumentException($"two radio buttons have the value '{value}'");
                }
                _buttons.Add((value, Annotation.Box(x, y, size, size)));
            }
            if (selected is not null && _buttons.All(b => b.Value != selected))
            {
                throw new ArgumentException($"'{selected}' is not the value of one of the buttons");
            }
            _selected = selected;
            FieldFlags |= Radio | NoToggleToOff;
        }

        internal override (PdfReference, List<PdfReference>) Write(Objects objects, PdfReference page, FieldFonts fonts)
        {
            PdfReference parent = objects.Reserve();
            var kids = new List<PdfReference>();
            foreach (var (value, rect) in _buttons)
            {
                Look look = MakeLook(rect[2] - rect[0], rect[3] - rect[1], "", 0);
                PdfReference on = objects.Add(Form(RadioAppearance(look, true), look.Width, look.Height));
                PdfReference off = objects.Add(Form(RadioAppearance(look, false), look.Width, look.Height));
                var d = new PdfDictionary().Set("Type", new PdfName("Annot")).Set("Subtype", new PdfName("Widget"))
                    .Set("Parent", parent);
                WidgetEntries(d, rect, page);
                d.Set("AS", new PdfName(value == _selected ? value : "Off"));
                d.Set("AP", new PdfDictionary().Set("N", new PdfDictionary().Set(value, on).Set("Off", off)));
                kids.Add(objects.Add(d));
            }
            objects.Set(parent, Named(new PdfDictionary().Set("FT", new PdfName("Btn")))
                .Set("Ff", FieldFlags).Set("V", new PdfName(_selected ?? "Off")).Set("Kids", new PdfArray(kids)));
            return (parent, kids);
        }
    }

    internal sealed class Choice : NewField
    {
        private readonly double[] _rect;
        private readonly List<string> _options;
        private readonly List<string> _values; // the chosen options, or what a combo box shows
        private readonly List<int> _indexes; // a list box's chosen options, in ascending order
        private readonly bool _combo;

        internal Choice(string name, double[] rect, IReadOnlyList<string> options, string? value, bool combo,
            FieldOptions o) : base(name, o.Font, o.Size, o)
        {
            if (options is null || options.Count == 0)
            {
                throw new ArgumentException("a choice field needs at least one option");
            }
            if (options.Distinct().Count() != options.Count)
            {
                throw new ArgumentException("the options must differ");
            }
            foreach (string option in options)
            {
                Font!.Encode(option);
            }
            var index = new Dictionary<string, int>(StringComparer.Ordinal);
            foreach (string option in options)
            {
                index.Add(option, index.Count);
            }
            IReadOnlyList<string> given = value is not null ? new[] { value } : Array.Empty<string>();
            if (!combo && o.Chosen.Count > 0)
            {
                given = value is null ? o.Chosen
                    : throw new ArgumentException("give the chosen option or the chosen options, not both");
            }
            var byIndex = new SortedDictionary<int, string>();
            foreach (string v in given)
            {
                if (!index.ContainsKey(v) && !(combo && o.Editable))
                {
                    throw new ArgumentException($"'{v}' is not one of the options");
                }
                Font!.Encode(v);
                byIndex[index.GetValueOrDefault(v, -1)] = v;
            }
            if (byIndex.Count > 1 && !o.Multiple)
            {
                throw new ArgumentException("a list box takes one option, unless it is made with Multiple");
            }
            _rect = rect;
            _options = options.ToList();
            _values = byIndex.Values.ToList();
            _indexes = combo ? new List<int>() : byIndex.Keys.ToList();
            _combo = combo;
            if (!combo)
            {
                NoScripts(o);
            }
            Scripts = o.Scripts;
            FieldFlags |= (combo ? Combo : 0) | (combo && o.Editable ? Edit : 0) | (!combo && o.Multiple ? MultiSelect : 0);
        }

        internal override IEnumerable<string> Texts => _options.Concat(_values.DefaultIfEmpty(""));

        internal override bool Typed => (FieldFlags & Edit) != 0 && (FieldFlags & ReadOnly) == 0;

        internal override (PdfReference, List<PdfReference>) Write(Objects objects, PdfReference page, FieldFonts fonts)
        {
            var (fontName, fontRef) = fonts.Use(Font!);
            Look look = MakeLook(_rect[2] - _rect[0], _rect[3] - _rect[1], fontName, 0);
            byte[] data = _combo ? TextAppearance(look, _values.FirstOrDefault(""), false)
                : ListAppearance(look, _options, _indexes);
            PdfReference normal = objects.Add(Form(data, look.Width, look.Height,
                new PdfDictionary().Set("Font", new PdfDictionary().Set(fontName, fontRef))));
            PdfDictionary d = NewWidget("Ch");
            if (_values.Count > 0)
            {
                d.Set("V", Values(_values));
            }
            d.Set("DA", Da(fontName));
            d.Set("Opt", new PdfArray(_options.Select(o => (object?)PdfString.Text(o))));
            if (_indexes.Count > 0)
            {
                d.Set("I", new PdfArray(_indexes.Select(i => (object?)i)));
            }
            WidgetEntries(d, _rect, page);
            d.Set("AP", new PdfDictionary().Set("N", normal));
            PdfReference reference = objects.Add(d);
            return (reference, new List<PdfReference> { reference });
        }
    }

    /// <summary>
    /// Writes a page's new fields: adds the fields' references to <paramref name="fieldRefs"/> (for
    /// the form's Fields) and the widgets' to <paramref name="widgetRefs"/> (for the page's Annots).
    /// </summary>
    internal static void WriteFields(Objects objects, IEnumerable<NewField> fields, PdfReference page,
        FieldFonts fonts, Dictionary<Layer, PdfReference> layers, List<PdfReference> fieldRefs,
        List<PdfReference> widgetRefs, Structure.AnnotationKeys? keys = null, PdfAction.Context? context = null)
    {
        keys ??= new Structure.AnnotationKeys(0); // it notes the widgets in the structure tree
        foreach (NewField field in fields)
        {
            int first = keys.Next;
            field.NextKey = field.Places.Count == 0 ? -1 : first;
            keys.Next += field.Places.Count;
            field.Oc = field.Layer is null ? null : layers[field.Layer];
            field.Context = context;
            var (reference, widgets) = field.Write(objects, page, fonts);
            field.Reference = reference;
            fieldRefs.Add(reference);
            widgetRefs.AddRange(widgets);
            for (int i = 0; i < field.Places.Count; i++)
            {
                keys.Written[field.Places[i]] = (first + i, widgets[i]);
            }
        }
    }

    /// <summary>
    /// The interactive form dictionary (12.7.2): an existing one with the new fields and fonts added, or a new one.
    /// Those of the fields <paramref name="made"/> that are calculated are so in the order that they were made in (CO).
    /// </summary>
    internal static PdfDictionary FormDictionary(List<PdfReference> fields, FieldFonts fonts, PdfDictionary? existing,
        Func<PdfObject?, PdfObject> resolve, IEnumerable<NewField> made)
    {
        PdfDictionary d = existing is not null ? Copy(existing) : new PdfDictionary();
        var all = new PdfArray();
        if (resolve(d.Get("Fields")) is PdfArray old)
        {
            foreach (PdfObject item in old)
            {
                all.Add(item);
            }
        }
        foreach (PdfReference field in fields)
        {
            all.Add(field);
        }
        d.Set("Fields", all);
        List<NewField> calculated = made.Where(f => f.Scripts?.Calculate is not null).OrderBy(f => f.Order).ToList();
        if (calculated.Count > 0)
        {
            d.Set("CO", new PdfArray((resolve(d.Get("CO")) as PdfArray ?? Enumerable.Empty<PdfObject>())
                .Concat(calculated.Select(f => f.Reference!))));
        }
        if (fonts.Used.Count > 0)
        {
            PdfDictionary dr = resolve(d.Get("DR")) is PdfDictionary r ? Copy(r) : new PdfDictionary();
            PdfDictionary fontDict = resolve(dr.Get("Font")) is PdfDictionary f ? Copy(f) : new PdfDictionary();
            foreach (var (_, name, reference) in fonts.Used)
            {
                fontDict.Set(name, reference);
            }
            dr.Set("Font", fontDict);
            d.Set("DR", dr);
        }
        return d;
    }

    // -- filling and flattening ------------------------------------------------------------------

    /// <summary>
    /// The font resource name, size and color of a default appearance string (12.7.3.3), such as
    /// <c>/Helv 0 Tf 0 g</c>. Unreadable parts get defaults.
    /// </summary>
    internal static (string? FontName, double Size, double[] Color) ParseDa(PdfObject? da)
    {
        string? fontName = null;
        double size = 0;
        double[] color = { 0.0 };
        if (da is not PdfString s)
        {
            return (null, 0, color);
        }
        List<string> tokens = Whitespace.Split(Encoding.Latin1.GetString(s.Value.Span))
            .Where(t => t.Length > 0).Take(1000).ToList();
        for (int i = 0; i < tokens.Count; i++)
        {
            string token = tokens[i];
            if (token == "Tf" && i >= 2 && tokens[i - 2].StartsWith('/') && Number.IsMatch(tokens[i - 1]))
            {
                fontName = FormTree.NameOf(tokens[i - 2]);
                size = Math.Abs(double.Parse(tokens[i - 1], System.Globalization.CultureInfo.InvariantCulture));
            }
            else if (token is "g" or "rg" or "k")
            {
                int count = token == "g" ? 1 : token == "rg" ? 3 : 4;
                if (i >= count && tokens.Skip(i - count).Take(count).All(t => Number.IsMatch(t)))
                {
                    color = tokens.Skip(i - count).Take(count).Select(t =>
                        Math.Min(1.0, Math.Max(0.0, double.Parse(t, System.Globalization.CultureInfo.InvariantCulture))))
                        .ToArray();
                }
            }
        }
        if (size > 10_000)
        {
            size = 0;
        }
        return (fontName, size, color);
    }

    /// <summary>The standard font to draw a field's text with: the one its default appearance names, if standard; else Helvetica.</summary>
    private static StandardFont StandardFor(PdfReader reader, PdfDictionary acro, string? fontName)
    {
        if (fontName is not null && reader.Resolve(acro.Get("DR")) is PdfDictionary dr
            && reader.Resolve(dr.Get("Font")) is PdfDictionary fonts
            && reader.Resolve(fonts.Get(fontName)) is PdfDictionary font
            && reader.Resolve(font.Get("BaseFont")) is PdfName baseFont)
        {
            string name = baseFont.Value;
            if (name.Length > 7 && name[6] == '+')
            {
                name = name[7..];
            }
            if (StandardFont.Names.Contains(name))
            {
                return StandardFont.Of(name);
            }
        }
        return StandardFont.Of("Helvetica");
    }

    private static double[]? Clamped(double[]? values) =>
        values is { Length: 1 or 3 or 4 } ? values.Select(v => Math.Min(1.0, Math.Max(0.0, v))).ToArray() : null;

    /// <summary>The look of an existing widget, and the appearance's Matrix for a rotated one (or null).</summary>
    /// <summary>How a field's text is drawn: the font's resource name, the size, the color, a standard font and the alignment.</summary>
    internal static (string FontName, double Size, double[] Color, StandardFont Font, int Align) StyleOf(Filling filling, Node node)
    {
        PdfReader reader = filling.Reader;
        PdfDictionary acro = reader.Resolve(reader.Catalog.Get("AcroForm")) as PdfDictionary ?? new PdfDictionary();
        var (daFont, size, color) = filling.StyleOf(
            node.Inherited.ContainsKey("DA") ? node.Get("DA") : reader.Resolve(acro.Get("DA")));
        // An empty name is allowed, but some readers do not find it.
        string fontName = string.IsNullOrEmpty(daFont) ? "Helv" : daFont;
        PdfObject? q = node.Inherited.ContainsKey("Q") ? node.Get("Q") : reader.Resolve(acro.Get("Q"));
        int align = q is PdfInteger qi && qi.Value is >= 0 and <= 2 ? (int)qi.Value : 0;
        return (fontName, size, color, StandardFor(reader, acro, fontName), align);
    }

    internal static (Look Look, double[]? Matrix) WidgetLook(PdfReader reader, PdfDictionary widget, Font font,
        string fontName, double size, double[] color, int align)
    {
        double[] rect = RectOf(reader, widget) ?? new double[4];
        double width = rect[2] - rect[0];
        double height = rect[3] - rect[1];
        double[]? border = null;
        double[]? background = null;
        int rotation = 0;
        if (reader.Resolve(widget.Get("MK")) is PdfDictionary mk)
        {
            border = Clamped(Numbers(o => reader.Resolve(o), mk.Get("BC")));
            background = Clamped(Numbers(o => reader.Resolve(o), mk.Get("BG")));
            if (reader.Resolve(mk.Get("R")) is PdfInteger r)
            {
                rotation = (int)(((r.Value % 360) + 360) % 360 / 90 * 90);
            }
        }
        double borderWidth = 1.0;
        if (reader.Resolve(widget.Get("BS")) is PdfDictionary bs)
        {
            double value = reader.Resolve(bs.Get("W")) switch
            {
                PdfInteger i => i.Value,
                PdfReal real => real.Value,
                _ => -1,
            };
            if (value >= 0 && value < 100)
            {
                borderWidth = value;
            }
        }
        if (rotation is 90 or 270)
        {
            (width, height) = (height, width);
        }
        double[]? matrix = rotation switch
        {
            90 => new double[] { 0, 1, -1, 0, 0, 0 },
            180 => new double[] { -1, 0, 0, -1, 0, 0 },
            270 => new double[] { 0, -1, 1, 0, 0, 0 },
            _ => null,
        };
        return (new Look(width, height, font, fontName, size, color, align, border, borderWidth, background), matrix);
    }

    /// <summary>A value set on an existing field, worked out when it is set.</summary>
    internal sealed record Fill(Node Node, PdfObject Value, List<PdfName> WidgetStates,
        List<(byte[] Data, Look Look, double[]? Matrix)>? Appearances, Font? Font, string? FontName, IReadOnlyList<int> Indexes)
    {
        /// <summary>What it shows.</summary>
        internal IReadOnlyList<string> Texts { get; init; } = Array.Empty<string>();

        /// <summary>Whether a person may type in the field.</summary>
        internal bool Typed { get; init; }

        /// <summary>Those the first of the texts is broken into, for every widget.</summary>
        internal List<TextLine>? Lines { get; init; }
    }

    /// <summary>The options of a choice field, as a fill needs them.</summary>
    internal sealed class Options
    {
        internal readonly List<string> Export = new();
        internal readonly List<string> Shown = new();
        internal readonly Dictionary<string, int> Index = new(StringComparer.Ordinal); // by export value, the first of each
        internal readonly long Characters;

        internal Options(List<(string Export, string Shown)> options)
        {
            foreach (var (export, shown) in options)
            {
                Index.TryAdd(export, Shown.Count);
                Export.Add(export);
                Shown.Add(shown);
                Characters += CodePoints(shown) + 1;
            }
        }
    }

    /// <summary>
    /// What filling the fields of a document shares: options and default appearance strings, each
    /// read once however many fields name it, and how much text is drawn.
    /// </summary>
    internal sealed class Filling
    {
        internal readonly PdfReader Reader;
        private readonly Dictionary<object, Options> _options = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<object, (string? FontName, double Size, double[] Color)> _styles =
            new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<string, long> _drawn = new(StringComparer.Ordinal);
        private long _total;

        internal Filling(PdfReader reader) => Reader = reader;

        internal Options OptionsOf(PdfObject? opt)
        {
            if (!_options.TryGetValue(opt ?? PdfNull.Instance, out Options? found))
            {
                found = _options[opt ?? PdfNull.Instance] = new Options(ChoiceOptions(Reader, opt));
            }
            return found;
        }

        internal (string? FontName, double Size, double[] Color) StyleOf(PdfObject? da)
        {
            if (!_styles.TryGetValue(da ?? PdfNull.Instance, out var found))
            {
                found = _styles[da ?? PdfNull.Instance] = ParseDa(da);
            }
            return found;
        }

        /// <summary>Counts what a field draws, in place of what it drew before; throws if it is too much.</summary>
        internal void Count(Node node, long characters)
        {
            _drawn.Remove(node.Name, out long before);
            _total -= before;
            long amount = Math.Max(1, node.Widgets.Count) * characters;
            if (_total + amount > MaxFilledText)
            {
                throw new ArgumentException($"filling field '{node.Name}' would draw too much text");
            }
            _drawn[node.Name] = amount;
            _total += amount;
        }
    }

    internal static int CodePoints(string text)
    {
        int count = text.Length;
        for (int i = 1; i < text.Length; i++)
        {
            if (char.IsSurrogatePair(text[i - 1], text[i]))
            {
                count--;
            }
        }
        return count;
    }

    /// <summary>The value of a choice: the text of one option, or an array of several or none.</summary>
    private static PdfObject Values(IReadOnlyCollection<string> options) => options.Count == 1
        ? PdfString.Text(options.First()) : new PdfArray(options.Select(o => (object?)PdfString.Text(o)));

    /// <summary>Checks a value (a string, a bool or a list of options) for a field and works out what changes.</summary>
    /// <exception cref="ArgumentException">The field cannot take the value.</exception>
    internal static Fill PlanFill(Filling filling, Node node, object value, TrueTypeFont? embedded = null)
    {
        PdfReader reader = filling.Reader;
        string kind = node.Kind();
        if (embedded is not null && kind is ("checkbox" or "radio"))
        {
            throw new ArgumentException($"field '{node.Name}' shows no text, so it takes no font");
        }
        if (node.Reference is null)
        {
            throw new ArgumentException($"field '{node.Name}' is not an indirect object, so it cannot be changed");
        }
        if (node.Widgets.Any(w => w.Reference is null))
        {
            throw new ArgumentException($"a widget of field '{node.Name}' is not an indirect object, so it cannot be changed");
        }
        if (kind is "checkbox" or "radio")
        {
            List<string> first = OnStates(reader, node.Widgets, 1);
            bool bare = kind == "checkbox" && first.Count == 0; // no appearances: any state may be the one that is on
            string state = value switch
            {
                bool when kind == "radio" =>
                    throw new ArgumentException($"field '{node.Name}' is a radio group: give the value of a button"),
                true => first.FirstOrDefault("Yes"),
                false => "Off",
                string text => text,
                _ => throw new ArgumentException("a check box or radio button takes a bool or the name of a state"),
            };
            List<string> names = StateNames(state);
            var own = node.Widgets
                .Select(w => bare ? state : Looks(reader, w) is PdfDictionary looks ? names.Find(looks.ContainsKey) : null).ToList();
            string? shownState = own.Find(s => s is not null);
            if (value is string && state != "Off" && shownState is null)
            {
                List<string> states = OnStates(reader, node.Widgets, 21).ConvertAll(PdfName.Text);
                if (states.Count > 20)
                {
                    states[20] = "...";
                }
                throw new ArgumentException(
                    $"field '{node.Name}' has no state '{value}'; it has: {string.Join(", ", states.Append("Off"))}");
            }
            return new Fill(node, new PdfName(shownState ?? state), own.ConvertAll(s => new PdfName(s ?? "Off")), null, null, null, Array.Empty<int>());
        }
        if (kind is not ("text" or "combo" or "list"))
        {
            throw new ArgumentException(
                $"field '{node.Name}' is a {(kind.Length == 0 ? "field of unknown type" : kind)}, which cannot be filled in");
        }
        int flags = Flags(node.Get("Ff"));
        // The options given for a list box.
        IReadOnlyList<string>? chosen = value is string one ? new[] { one } : kind == "list" ? value as IReadOnlyList<string> : null;
        if (kind == "list" && value is "" && !filling.OptionsOf(node.Get("Opt")).Index.ContainsKey(""))
        {
            chosen = Array.Empty<string>();
        }
        if (chosen is null)
        {
            throw new ArgumentException($"field '{node.Name}' takes text");
        }
        var (fontName, daSize, daColor, standard, align) = StyleOf(filling, node);
        Font font = embedded is not null ? embedded : standard;
        bool multiline = kind == "text" && (flags & Multiline) != 0;
        int comb = kind == "text" ? CombOf(flags, node.Get("MaxLen")) : 0;
        IReadOnlyList<int> indexes = Array.Empty<int>();
        Options? options = null;
        string shown;
        PdfObject newValue;
        if (kind == "list")
        {
            options = filling.OptionsOf(node.Get("Opt"));
            var byIndex = new SortedDictionary<int, string>();
            foreach (string text in chosen)
            {
                if (!options.Index.TryGetValue(text, out int index))
                {
                    throw new ArgumentException($"'{text}' is not one of the options of field '{node.Name}'");
                }
                byIndex[index] = text;
            }
            if (byIndex.Count > 1 && (flags & MultiSelect) == 0)
            {
                throw new ArgumentException($"field '{node.Name}' takes one option");
            }
            filling.Count(node, options.Characters);
            indexes = byIndex.Keys.ToList();
            shown = string.Concat(indexes.Select(i => options.Shown[i]));
            newValue = Values(byIndex.Values);
        }
        else
        {
            shown = chosen[0];
            newValue = PdfString.Text(shown);
            int length = CodePoints(shown);
            if (kind == "text")
            {
                if (node.Get("MaxLen") is PdfInteger { Value: > 0 } maxLen && length > maxLen.Value) // 0 is no limit
                {
                    throw new ArgumentException($"field '{node.Name}' takes at most {maxLen.Value} characters");
                }
                filling.Count(node, (length + 1L + comb) * (multiline || comb > 0 ? 5 : 1));
                if ((flags & Password) != 0)
                {
                    shown = new string('*', length);
                }
                if (multiline) // a carriage return is a line break too, and how many programs write one
                {
                    shown = shown.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n');
                }
            }
            else
            {
                options = filling.OptionsOf(node.Get("Opt"));
                if (options.Index.TryGetValue(shown, out int index))
                {
                    indexes = new[] { index };
                    shown = options.Shown[index];
                }
                else if (shown.Length > 0 && (flags & Edit) == 0)
                {
                    throw new ArgumentException($"'{value}' is not one of the options of field '{node.Name}'");
                }
                filling.Count(node, CodePoints(shown) + 1L);
            }
        }
        font.Encode(multiline ? shown.Replace("\n", "") : shown); // throws for characters it cannot show
        if (embedded is not null && multiline)
        {
            font.Encode(" "); // to wrap lines with
        }
        var appearances = new List<(byte[], Look, double[]?)>();
        List<TextLine>? lines = multiline ? new() : null;
        foreach (Widget w in node.Widgets)
        {
            var (look, matrix) = WidgetLook(reader, w.Dictionary, font, fontName, daSize, daColor, align);
            byte[] data = kind == "list" ? ListAppearance(look, options!.Shown, indexes)
                : TextAppearance(look, shown, multiline, comb);
            if (kind != "list")
            {
                lines?.AddRange(TextLines(look, shown));
            }
            appearances.Add((data, look, matrix));
        }
        return new Fill(node, newValue, new List<PdfName>(), appearances, font, fontName, indexes)
        {
            Texts = kind == "list" ? options!.Shown : multiline ? new List<string> { shown, " " }
                : comb > 0 ? Cells(shown) : new List<string> { shown },
            Lines = lines,
            Typed = (flags & ReadOnly) == 0 && (kind == "text" || (kind == "combo" && (flags & Edit) != 0)),
        };
    }

    /// <summary>Writes the new field and widget dictionaries (and appearances); <paramref name="changed"/> gives each object's new copy.</summary>
    internal static void ApplyFills(IEnumerable<Fill> fills, Func<PdfObject, PdfReference> add,
        Func<PdfReference, PdfDictionary, PdfDictionary> changed, FieldFonts fieldFonts)
    {
        var fonts = new Dictionary<string, PdfReference>();
        foreach (Fill fill in fills)
        {
            Node node = fill.Node;
            PdfDictionary field = changed(node.Reference!, node.Dictionary);
            field.Set("V", fill.Value);
            if (fill.Indexes.Count > 0)
            {
                field.Set("I", new PdfArray(fill.Indexes.Select(i => (object?)i)));
            }
            else
            {
                field.Remove("I");
            }
            field.Remove("RV"); // the old value as rich text (12.7.3.4)
            PdfString? da = null; // names the embedded font, if the field is filled with one
            PdfReference? embeddedRef = null;
            if (fill.Font is TrueTypeFont)
            {
                (string name, embeddedRef) = fieldFonts.Use(fill.Font);
                if (fill.Appearances!.Count > 0)
                {
                    Look look = fill.Appearances[0].Look;
                    da = new PdfString(Encoding.Latin1.GetBytes(
                        $"/{name} {PdfReal.Format(look.Size)} Tf {Encoding.Latin1.GetString(ColorOp(look.Color, false))}"));
                    field.Set("DA", da);
                }
            }
            for (int i = 0; i < node.Widgets.Count; i++)
            {
                Widget widget = node.Widgets[i];
                PdfDictionary w = changed(widget.Reference!, widget.Dictionary);
                if (fill.Appearances is null)
                {
                    w.Set("AS", fill.WidgetStates[i]);
                    continue;
                }
                var (data, look, matrix) = fill.Appearances[i];
                PdfReference? fontRef = embeddedRef;
                if (embeddedRef is not null && w.ContainsKey("DA"))
                {
                    w.Set("DA", da!);
                }
                if (fontRef is null && !fonts.TryGetValue(fill.Font!.Name, out fontRef))
                {
                    fontRef = fonts[fill.Font.Name] = add(((StandardFont)fill.Font).ToDictionary());
                }
                w.Set("AP", new PdfDictionary().Set("N", add(Form(data, look.Width, look.Height,
                    new PdfDictionary().Set("Font", new PdfDictionary().Set(fill.FontName!, fontRef)), matrix))));
            }
        }
    }

    internal sealed record Draw(PdfReference Form, double[] Cm);

    /// <summary>
    /// Splits a page's annotations: returns those that stay, and adds to <paramref name="draws"/>
    /// the widgets to draw in the page instead, in the order of the page's annotations.
    /// <paramref name="resolve"/> sees the edit's new and changed objects, and
    /// <paramref name="looks"/> draws the widgets that have no appearance, or an outdated one;
    /// <paramref name="current"/> has the object numbers of those that got theirs in this edit, and is
    /// null if all did. The matrix maps the appearance's box, after its own Matrix, onto the widget's rectangle, as a viewer does (12.5.5).
    /// </summary>
    internal static List<PdfObject> FlattenPage(Func<PdfObject?, PdfObject> resolve, IEnumerable<PdfObject> annots,
        Func<PdfObject, PdfReference> add, FieldLooks looks, HashSet<int>? current, List<Draw> draws)
    {
        var keep = new List<PdfObject>();
        foreach (PdfObject item in annots)
        {
            if (resolve(item) is not PdfDictionary d || !new PdfName("Widget").Equals(resolve(d.Get("Subtype"))))
            {
                keep.Add(item);
                continue;
            }
            if (resolve(d.Get("F")) is PdfInteger f && (f.Value & NotSeen) != 0)
            {
                continue;
            }
            PdfObject? normalRef = resolve(d.Get("AP")) is PdfDictionary ap ? ap.Get("N") : null;
            PdfObject normal = resolve(normalRef);
            bool isNew = current is null || (item is PdfReference reference && current.Contains(reference.Number));
            if ((!isNew || normal is not (PdfDictionary or PdfStream)) && looks.Draw(d) is (true, var look))
            {
                normalRef = look;
                normal = resolve(normalRef);
            }
            if (normal is PdfDictionary states)
            {
                normalRef = resolve(d.Get("AS")) is PdfName state ? states.Get(state.Value) : null;
                normal = resolve(normalRef);
            }
            if (normal is not PdfStream stream)
            {
                continue;
            }
            double[]? rect = Numbers(resolve, d.Get("Rect"));
            double[]? bbox = Numbers(resolve, stream.Dictionary.Get("BBox"));
            double[]? matrix = Numbers(resolve, stream.Dictionary.Get("Matrix"));
            if (rect is not { Length: 4 } || bbox is not { Length: 4 })
            {
                continue;
            }
            double x1 = Math.Min(rect[0], rect[2]), y1 = Math.Min(rect[1], rect[3]);
            double x2 = Math.Max(rect[0], rect[2]), y2 = Math.Max(rect[1], rect[3]);
            if (matrix is not { Length: 6 })
            {
                matrix = new double[] { 1, 0, 0, 1, 0, 0 };
            }
            double minX = double.PositiveInfinity, minY = double.PositiveInfinity;
            double maxX = double.NegativeInfinity, maxY = double.NegativeInfinity;
            foreach (var (px, py) in new[] { (bbox[0], bbox[1]), (bbox[2], bbox[1]), (bbox[0], bbox[3]), (bbox[2], bbox[3]) })
            {
                double x = matrix[0] * px + matrix[2] * py + matrix[4];
                double y = matrix[1] * px + matrix[3] * py + matrix[5];
                minX = Math.Min(minX, x);
                maxX = Math.Max(maxX, x);
                minY = Math.Min(minY, y);
                maxY = Math.Max(maxY, y);
            }
            double boxW = maxX - minX, boxH = maxY - minY;
            if (!(boxW > 0 && boxH > 0))
            {
                continue;
            }
            double sx = (x2 - x1) / boxW;
            double sy = (y2 - y1) / boxH;
            double[] cm = { sx, 0, 0, sy, x1 - minX * sx, y1 - minY * sy };
            PdfReference form;
            if (!new PdfName("Form").Equals(resolve(stream.Dictionary.Get("Subtype"))) || normalRef is not PdfReference r)
            {
                // Only a form XObject can be drawn with Do; an appearance stream may lack the entries.
                PdfDictionary fixedDict = Copy(stream.Dictionary);
                fixedDict.Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"));
                form = add(new PdfStream(stream.Data, fixedDict));
            }
            else
            {
                form = r;
            }
            draws.Add(new Draw(form, cm));
        }
        return keep;
    }
}
