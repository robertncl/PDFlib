using System.Text;

namespace PdfLib;

/// <summary>
/// An annotation read from a page (ISO 32000-1:2008, 12.5); see <see cref="PdfReader.GetAnnotations"/>.
/// Add annotations with the <c>Add</c> methods of <see cref="Page"/>.
/// </summary>
/// <param name="Subtype">Its type: <c>"Text"</c>, <c>"Highlight"</c>, <c>"Link"</c> ...</param>
/// <param name="Rect">Left, bottom, right, top; or null.</param>
/// <param name="Contents">Its text (Contents), or null.</param>
/// <param name="Author">Its author (T), or null.</param>
/// <param name="Color">Its color as 1, 3 or 4 components, or null.</param>
/// <param name="Uri">The web address a link opens, or null.</param>
/// <param name="Dictionary">The whole annotation dictionary.</param>
public sealed record Annotation(string Subtype, double[]? Rect, string? Contents, string? Author, double[]? Color,
    string? Uri, PdfDictionary Dictionary)
{
    /// <summary>Icons a note (a text annotation) can show (12.5.6.4).</summary>
    public static readonly IReadOnlyList<string> NoteIcons =
        new[] { "Comment", "Key", "Note", "Help", "NewParagraph", "Paragraph", "Insert" };

    private const int MaxAnnotations = 100_000;

    internal static List<Annotation> Read(PdfReader reader, int index)
    {
        PdfDictionary page = reader.Pages[index];
        var output = new List<Annotation>();
        if (reader.Resolve(page.Get("Annots")) is not PdfArray annots)
        {
            return output;
        }
        foreach (PdfObject item in annots.Take(MaxAnnotations))
        {
            if (reader.Resolve(item) is not PdfDictionary d)
            {
                continue;
            }
            string subtype = reader.Resolve(d.Get("Subtype")) is PdfName n ? n.Value : "";
            double[]? rect = Numbers(reader, d.Get("Rect"));
            rect = rect is { Length: 4 }
                ? new[] { Math.Min(rect[0], rect[2]), Math.Min(rect[1], rect[3]), Math.Max(rect[0], rect[2]), Math.Max(rect[1], rect[3]) }
                : null;
            double[]? color = Numbers(reader, d.Get("C"));
            if (color is not null && color.Length != 1 && color.Length != 3 && color.Length != 4)
            {
                color = null;
            }
            output.Add(new Annotation(subtype, rect, Text(reader, d.Get("Contents")), Text(reader, d.Get("T")), color,
                UriOf(reader, d), d));
        }
        return output;
    }

    private static double[]? Numbers(PdfReader reader, PdfObject? obj)
    {
        if (reader.Resolve(obj) is not PdfArray array)
        {
            return null;
        }
        var values = new double[array.Count];
        for (int i = 0; i < values.Length; i++)
        {
            switch (reader.Resolve(array[i]))
            {
                case PdfInteger n:
                    values[i] = n.Value;
                    break;
                case PdfReal r:
                    values[i] = r.Value;
                    break;
                default:
                    return null;
            }
        }
        return values;
    }

    private static string? Text(PdfReader reader, PdfObject? obj) => reader.Resolve(obj) is PdfString s ? s.ToText() : null;

    private static string? UriOf(PdfReader reader, PdfDictionary d)
    {
        if (reader.Resolve(d.Get("A")) is not PdfDictionary action || !new PdfName("URI").Equals(reader.Resolve(action.Get("S"))))
        {
            return null;
        }
        return reader.Resolve(action.Get("URI")) is PdfString s ? Encoding.Latin1.GetString(s.Value.Span) : null;
    }

    // -- writing ---------------------------------------------------------------------------------

    private const int Print = 4; // annotation flag (12.5.3)
    private const double Kappa = 0.5522847498; // a quarter circle of radius 1 as a Bézier curve

    internal static void Finite(params double[] values)
    {
        if (!values.All(double.IsFinite))
        {
            throw new ArgumentException("positions and sizes must be finite numbers");
        }
    }

    internal static double[] Box(double x, double y, double width, double height)
    {
        Finite(x, y, width, height);
        if (!(width > 0 && height > 0))
        {
            throw new ArgumentException("an annotation needs a positive width and height");
        }
        return new[] { x, y, x + width, y + height };
    }

    internal static PdfArray Array(params double[] values)
    {
        var output = new PdfArray();
        foreach (double v in values)
        {
            output.Add(v);
        }
        return output;
    }

    internal static PdfArray Array(Color color) => Array(color.Red, color.Green, color.Blue);

    private static void Ellipse(ContentBuilder c, double x1, double y1, double x2, double y2)
    {
        double cx = (x1 + x2) / 2;
        double cy = (y1 + y2) / 2;
        double rx = (x2 - x1) / 2;
        double ry = (y2 - y1) / 2;
        double kx = rx * Kappa;
        double ky = ry * Kappa;
        c.MoveTo(cx + rx, cy);
        c.CurveTo(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry);
        c.CurveTo(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy);
        c.CurveTo(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry);
        c.CurveTo(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy);
        c.ClosePath();
    }

    /// <summary>
    /// Writes each annotation's appearance stream, then the annotation; returns their references.
    /// <paramref name="layers"/> are the groups' references, for the OC entries.
    /// </summary>
    internal static List<PdfReference> Write(Func<PdfObject, PdfReference> add, IEnumerable<New> annotations,
        Dictionary<Layer, PdfReference> layers, Dictionary<Font, PdfReference> fonts, Structure.AnnotationKeys? keys = null)
    {
        keys ??= new Structure.AnnotationKeys(0); // it notes those in the structure tree
        var refs = new List<PdfReference>();
        foreach (New annotation in annotations)
        {
            if (annotation is TextBox { Font: TrueTypeFont font } box)
            {
                box.FontReference = fonts[font];
            }
            PdfDictionary d = annotation.ToDictionary(add);
            if (annotation.Layer is not null)
            {
                d.Set("OC", layers[annotation.Layer]);
            }
            refs.Add(keys.Write(annotation.Place, d, add));
        }
        return refs;
    }

    /// <summary>An annotation to write. Subclasses give the subtype, its own entries and the appearance.</summary>
    internal abstract class New
    {
        protected New(string subtype, double[] rect, string? contents, string? author, Color? color, double? opacity)
        {
            if (opacity is double o && !(o >= 0 && o <= 1))
            {
                throw new ArgumentException("opacity is a number from 0 to 1");
            }
            Subtype = subtype;
            Rect = rect;
            Contents = contents;
            Author = author;
            Color = color;
            Opacity = opacity;
        }

        public string Subtype { get; }
        public double[] Rect { get; }
        public string? Contents { get; }
        public string? Author { get; }
        public Color? Color { get; }
        public double? Opacity { get; }

        /// <summary>The layer open when the annotation was added, or null.</summary>
        internal Layer? Layer { get; set; }

        /// <summary>Its place in the structure tree, in a tagged document.</summary>
        internal Structure.Place? Place { get; set; }

        protected virtual void Entries(PdfDictionary d)
        {
        }

        protected abstract void Appearance(ContentBuilder c, PdfDictionary resources);

        protected virtual string? Blend => null;

        protected virtual bool WritesColor => true;

        internal PdfDictionary ToDictionary(Func<PdfObject, PdfReference> add)
        {
            var d = new PdfDictionary().Set("Type", new PdfName("Annot")).Set("Subtype", new PdfName(Subtype))
                .Set("Rect", Array(Rect)).Set("F", Print);
            if (Contents is not null)
            {
                d.Set("Contents", PdfString.Text(Contents));
            }
            if (Author is not null)
            {
                d.Set("T", PdfString.Text(Author));
            }
            if (Color is Color color && WritesColor)
            {
                d.Set("C", Array(color));
            }
            if (Opacity is double opacity)
            {
                d.Set("CA", opacity);
            }
            Entries(d);
            var resources = new PdfDictionary();
            var c = new ContentBuilder();
            var state = new PdfDictionary();
            if (Opacity is double o)
            {
                state.Set("CA", o).Set("ca", o);
            }
            if (Blend is string blend)
            {
                state.Set("BM", new PdfName(blend));
            }
            if (state.Count > 0)
            {
                state.Set("Type", new PdfName("ExtGState"));
                resources.Set("ExtGState", new PdfDictionary().Set("GS1", state));
                c.Raw(Encoding.ASCII.GetBytes("/GS1 gs"));
            }
            Appearance(c, resources);
            var form = new PdfDictionary().Set("Type", new PdfName("XObject")).Set("Subtype", new PdfName("Form"))
                .Set("BBox", Array(Rect));
            if (resources.Count > 0)
            {
                form.Set("Resources", resources);
            }
            d.Set("AP", new PdfDictionary().Set("N", add(new PdfStream(c.Data, form))));
            return d;
        }
    }

    internal sealed class Note : New
    {
        private readonly bool _open;
        private readonly string _icon;

        public Note(double x, double y, string text, string? author, Color? color, bool open, string icon, double? opacity)
            : base("Text", NoteRect(x, y, icon), text, author, color ?? new Color(1, 0.9, 0.2), opacity)
        {
            _open = open;
            _icon = icon;
        }

        private static double[] NoteRect(double x, double y, string icon)
        {
            Finite(x, y);
            if (!NoteIcons.Contains(icon))
            {
                throw new ArgumentException("icon is one of " + string.Join(", ", NoteIcons));
            }
            return new[] { x, y, x + 20, y + 18 };
        }

        protected override void Entries(PdfDictionary d) => d.Set("Name", new PdfName(_icon)).Set("Open", _open);

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            Color color = Color!.Value;
            c.SetLineWidth(1).SetStrokeGray(0).SetFillRgb(color.Red, color.Green, color.Blue);
            c.Rectangle(Rect[0] + 0.5, Rect[1] + 0.5, 19, 17).FillAndStroke();
            for (int i = 0; i < 3; i++)
            {
                c.MoveTo(Rect[0] + 4, Rect[3] - 5 - 4 * i).LineTo(Rect[2] - 4, Rect[3] - 5 - 4 * i);
            }
            c.Stroke();
        }
    }

    /// <summary>Highlight, Underline, StrikeOut or Squiggly (12.5.6.10).</summary>
    internal sealed class Markup : New
    {
        public Markup(string subtype, double[] rect, Color color, string? contents, string? author, double? opacity)
            : base(subtype, rect, contents, author, color, opacity)
        {
        }

        // The corners: upper left, upper right, lower left, lower right.
        protected override void Entries(PdfDictionary d) =>
            d.Set("QuadPoints", Array(Rect[0], Rect[3], Rect[2], Rect[3], Rect[0], Rect[1], Rect[2], Rect[1]));

        protected override string? Blend => Subtype == "Highlight" ? "Multiply" : null;

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            Color color = Color!.Value;
            double x1 = Rect[0], y1 = Rect[1], x2 = Rect[2];
            double height = Rect[3] - y1;
            if (Subtype == "Highlight")
            {
                c.SetFillRgb(color.Red, color.Green, color.Blue).Rectangle(x1, y1, x2 - x1, height).Fill();
                return;
            }
            double width = Math.Max(0.5, height / 14);
            c.SetLineWidth(width).SetStrokeRgb(color.Red, color.Green, color.Blue);
            if (Subtype == "Underline")
            {
                c.MoveTo(x1, y1 + width).LineTo(x2, y1 + width);
            }
            else if (Subtype == "StrikeOut")
            {
                c.MoveTo(x1, y1 + height * 0.4).LineTo(x2, y1 + height * 0.4);
            }
            else // Squiggly: a zigzag along the bottom
            {
                double step = Math.Max(1.0, height / 6);
                c.MoveTo(x1, y1 + width);
                double x = x1;
                bool up = true;
                while (x + step < x2)
                {
                    x += step;
                    c.LineTo(x, y1 + width + (up ? step : 0));
                    up = !up;
                }
                c.LineTo(x2, y1 + width + (up ? step : 0));
            }
            c.Stroke();
        }
    }

    /// <summary>Square or Circle (12.5.6.8).</summary>
    internal sealed class Shape : New
    {
        private readonly Color? _fill;
        private readonly double _lineWidth;

        public Shape(string subtype, double[] rect, Color? color, Color? fill, double lineWidth, string? contents,
            string? author, double? opacity) : base(subtype, rect, contents, author, color, opacity)
        {
            Finite(lineWidth);
            if (lineWidth < 0)
            {
                throw new ArgumentException("line width cannot be negative");
            }
            if (color is null && fill is null)
            {
                throw new ArgumentException("a shape needs a color, a fill or both");
            }
            _fill = fill;
            _lineWidth = lineWidth;
        }

        protected override void Entries(PdfDictionary d)
        {
            d.Set("BS", new PdfDictionary().Set("W", _lineWidth));
            if (_fill is Color fill)
            {
                d.Set("IC", Array(fill));
            }
        }

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            double half = Color is not null ? _lineWidth / 2 : 0;
            if (Color is Color color)
            {
                c.SetLineWidth(_lineWidth).SetStrokeRgb(color.Red, color.Green, color.Blue);
            }
            if (_fill is Color fill)
            {
                c.SetFillRgb(fill.Red, fill.Green, fill.Blue);
            }
            if (Subtype == "Square")
            {
                c.Rectangle(Rect[0] + half, Rect[1] + half, Rect[2] - Rect[0] - 2 * half, Rect[3] - Rect[1] - 2 * half);
            }
            else
            {
                Ellipse(c, Rect[0] + half, Rect[1] + half, Rect[2] - half, Rect[3] - half);
            }
            if (Color is not null && _fill is not null)
            {
                c.FillAndStroke();
            }
            else if (_fill is not null)
            {
                c.Fill();
            }
            else
            {
                c.Stroke();
            }
        }
    }

    internal sealed class Line : New
    {
        private readonly double[] _points;
        private readonly double _lineWidth;

        public Line(double x1, double y1, double x2, double y2, Color color, double lineWidth, string? contents,
            string? author, double? opacity) : base("Line", LineRect(x1, y1, x2, y2, lineWidth), contents, author, color, opacity)
        {
            _points = new[] { x1, y1, x2, y2 };
            _lineWidth = lineWidth;
        }

        private static double[] LineRect(double x1, double y1, double x2, double y2, double lineWidth)
        {
            Finite(x1, y1, x2, y2, lineWidth);
            if (!(lineWidth > 0))
            {
                throw new ArgumentException("line width must be positive");
            }
            double pad = lineWidth / 2 + 1;
            return new[] { Math.Min(x1, x2) - pad, Math.Min(y1, y2) - pad, Math.Max(x1, x2) + pad, Math.Max(y1, y2) + pad };
        }

        protected override void Entries(PdfDictionary d) =>
            d.Set("L", Array(_points)).Set("BS", new PdfDictionary().Set("W", _lineWidth));

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            Color color = Color!.Value;
            c.SetLineWidth(_lineWidth).SetStrokeRgb(color.Red, color.Green, color.Blue);
            c.MoveTo(_points[0], _points[1]).LineTo(_points[2], _points[3]).Stroke();
        }
    }

    internal sealed class Ink : New
    {
        private readonly double[][] _paths;
        private readonly double _lineWidth;

        public Ink(IReadOnlyList<IReadOnlyList<(double X, double Y)>> strokes, Color color, double lineWidth,
            string? contents, string? author, double? opacity)
            : base("Ink", InkRect(strokes, lineWidth), contents, author, color, opacity)
        {
            _paths = strokes.Select(s => s.SelectMany(p => new[] { p.X, p.Y }).ToArray()).ToArray();
            _lineWidth = lineWidth;
        }

        private static double[] InkRect(IReadOnlyList<IReadOnlyList<(double X, double Y)>> strokes, double lineWidth)
        {
            Finite(lineWidth);
            if (!(lineWidth > 0))
            {
                throw new ArgumentException("line width must be positive");
            }
            if (strokes is null || strokes.Count == 0 || strokes.Any(s => s is null || s.Count == 0))
            {
                throw new ArgumentException("ink needs at least one stroke, each of at least one point");
            }
            foreach (var stroke in strokes)
            {
                foreach (var (x, y) in stroke)
                {
                    Finite(x, y);
                }
            }
            double pad = lineWidth / 2 + 1;
            var points = strokes.SelectMany(s => s).ToList();
            return new[] { points.Min(p => p.X) - pad, points.Min(p => p.Y) - pad, points.Max(p => p.X) + pad, points.Max(p => p.Y) + pad };
        }

        protected override void Entries(PdfDictionary d)
        {
            var list = new PdfArray();
            foreach (double[] path in _paths)
            {
                list.Add(Array(path));
            }
            d.Set("InkList", list).Set("BS", new PdfDictionary().Set("W", _lineWidth));
        }

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            Color color = Color!.Value;
            c.SetLineWidth(_lineWidth).SetStrokeRgb(color.Red, color.Green, color.Blue);
            c.Raw(Encoding.ASCII.GetBytes("1 J 1 j")); // round caps and joins, as a pen draws
            foreach (double[] path in _paths)
            {
                c.MoveTo(path[0], path[1]);
                if (path.Length == 2)
                {
                    c.LineTo(path[0], path[1]);
                }
                for (int i = 2; i < path.Length; i += 2)
                {
                    c.LineTo(path[i], path[i + 1]);
                }
            }
            c.Stroke();
        }
    }

    /// <summary>FreeText (12.5.6.6) and Stamp (12.5.6.12): text shown on the page.</summary>
    internal sealed class TextBox : New
    {
        private readonly Font _font;
        private readonly string _text;
        private readonly double _size;
        private readonly Color? _border;
        private readonly Align _align;

        public TextBox(string subtype, double[] rect, string text, Font font, double size, Color color, Color? border,
            Align align, string? author, double? opacity) : base(subtype, rect, text, author, color, opacity)
        {
            Finite(size);
            if (!(size > 0))
            {
                throw new ArgumentException("font size must be positive");
            }
            _font = font;
            _font.Encode(text.Replace("\n", " ")); // fails now for characters the font cannot show
            _text = text;
            _size = size;
            _border = border;
            _align = align;
        }

        internal Font Font => _font;

        internal string Text => _text;

        /// <summary>The embedded font, while the annotation is written.</summary>
        internal PdfReference? FontReference { get; set; }

        private double Pad => Subtype == "Stamp" ? 4.0 : 2.0;

        /// <summary>The text as it is drawn, wrapped to the box.</summary>
        internal List<TextLine> Lines()
        {
            double width = Rect[2] - Rect[0] - 2 * Pad;
            return width > 0 ? _font.WrapLines(_text, _size, width) : new List<TextLine>();
        }

        // For FreeText, C would be the background (12.5.6.6).
        protected override bool WritesColor => Subtype == "Stamp";

        protected override void Entries(PdfDictionary d)
        {
            if (Subtype != "FreeText")
            {
                return;
            }
            Color color = Color!.Value;
            string da = $"/F1 {PdfReal.Format(_size)} Tf {PdfReal.Format(color.Red)} {PdfReal.Format(color.Green)} {PdfReal.Format(color.Blue)} rg";
            d.Set("DA", new PdfString(Encoding.ASCII.GetBytes(da)));
            d.Set("Q", (int)_align);
            if (_border is not null)
            {
                d.Set("BS", new PdfDictionary().Set("W", 1));
            }
        }

        protected override void Appearance(ContentBuilder c, PdfDictionary resources)
        {
            double x1 = Rect[0], y1 = Rect[1], x2 = Rect[2], y2 = Rect[3];
            Color color = Color!.Value;
            resources.Set("Font", new PdfDictionary().Set("F1",
                _font is StandardFont standard ? standard.ToDictionary() : FontReference));
            bool stamp = Subtype == "Stamp";
            Color? frame = stamp ? color : _border;
            if (frame is Color f)
            {
                c.SetLineWidth(stamp ? 2 : 1).SetStrokeRgb(f.Red, f.Green, f.Blue);
                double inset = stamp ? 1 : 0.5;
                c.Rectangle(x1 + inset, y1 + inset, x2 - x1 - 2 * inset, y2 - y1 - 2 * inset).Stroke();
            }
            double pad = Pad;
            double width = x2 - x1 - 2 * pad;
            if (width <= 0)
            {
                return;
            }
            List<TextLine> lines = Lines();
            double leading = _size * 1.2;
            double baseline;
            if (stamp) // centered both ways
            {
                double block = (lines.Count - 1) * leading + (_font.Ascent - _font.Descent) * _size / 1000;
                baseline = (y1 + y2) / 2 + block / 2 - _font.Ascent * _size / 1000;
            }
            else
            {
                baseline = y2 - pad - _font.Ascent * _size / 1000;
            }
            c.SaveState().Rectangle(x1, y1, x2 - x1, y2 - y1).Raw(Encoding.ASCII.GetBytes("W n"));
            c.SetFillRgb(color.Red, color.Green, color.Blue).BeginText().SetFont("F1", _size);
            foreach (TextLine line in lines)
            {
                double lineWidth = line.Width * _size / 1000;
                double offset = _align switch
                {
                    Align.Center => (width - lineWidth) / 2,
                    Align.Right => width - lineWidth,
                    _ => 0.0,
                };
                c.SetTextMatrix(1, 0, 0, 1, x1 + pad + offset, baseline);
                line.Show(c, _size);
                baseline -= leading;
            }
            c.EndText().RestoreState();
        }
    }
}
