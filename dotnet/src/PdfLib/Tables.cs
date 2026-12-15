namespace PdfLib;

/// <summary>Vertical alignment, for the cells of a <see cref="Table"/>.</summary>
public enum VAlign
{
    /// <summary>Align to the top edge.</summary>
    Top,

    /// <summary>Center between the edges.</summary>
    Middle,

    /// <summary>Align to the bottom edge.</summary>
    Bottom,
}

/// <summary>
/// A cell of a <see cref="Table"/>: its text, the columns it spans, and its own style, where it
/// differs from the row's and the table's (null means: as the table says).
/// </summary>
public sealed class Cell
{
    private readonly int _colspan = 1;
    private readonly double? _size;

    /// <summary>Makes a cell holding <paramref name="text"/>.</summary>
    public Cell(string text) => Text = text ?? throw new ArgumentNullException(nameof(text));

    /// <summary>The cell's text; lines break at spaces and at newlines.</summary>
    public string Text { get; }

    /// <summary>How many columns the cell spans.</summary>
    public int Colspan
    {
        get => _colspan;
        init => _colspan = value >= 1 ? value : throw new ArgumentException("colspan is a positive whole number");
    }

    /// <summary>The cell's font.</summary>
    public Font? Font { get; init; }

    /// <summary>The cell's font size.</summary>
    public double? Size
    {
        get => _size;
        init => _size = value is double v ? Table.Positive(v, "size", false) : null;
    }

    /// <summary>The text color.</summary>
    public Color? Color { get; init; }

    /// <summary>The background color.</summary>
    public Color? Background { get; init; }

    /// <summary>The horizontal alignment.</summary>
    public Align? Align { get; init; }

    /// <summary>The vertical alignment.</summary>
    public VAlign? VAlign { get; init; }
}

/// <summary>Where drawing a table stopped.</summary>
/// <param name="Page">The page it ended on.</param>
/// <param name="NextRow">The index of the first body row not drawn yet (the number of body rows when all are).</param>
/// <param name="Bottom">The y coordinate of the table's bottom edge on that page.</param>
public sealed record TableResult(Page Page, int NextRow, double Bottom);

/// <summary>
/// A table to draw with <see cref="Page.DrawTable"/> or <see cref="Document.AddTable"/>: rows of
/// cells with wrapped text, across as many pages as they need.
/// </summary>
/// <remarks>
/// The columns have relative widths (<c>new Table(1, 2, 1)</c> makes the middle one twice as wide).
/// A cell may span several columns. Header rows are drawn again at the top of every page the table
/// continues on. Each row is as tall as its tallest cell; a row is never split between pages. The
/// properties give the style of every cell, unless a row or cell says otherwise: header rows use
/// the header font and background.
/// </remarks>
public sealed class Table
{
    private sealed record Row(List<Cell> Cells, Color? Background, bool Header);

    private readonly double[] _weights;
    private readonly List<Row> _rows = new();
    private double _size = 10;
    private double _padding = 4;
    private double? _leading;
    private double _borderWidth = 0.5;
    private Document? _elementDocument; // with _element: the Table element, when drawn in a tagged document
    private Structure.Element? _element;

    /// <summary>A table whose columns have these relative widths.</summary>
    public Table(params double[] widths)
    {
        if (widths.Length == 0)
        {
            throw new ArgumentException("a table needs at least one column");
        }
        foreach (double w in widths)
        {
            Positive(w, "a column width", false);
        }
        _weights = (double[])widths.Clone();
    }

    /// <summary>A table of <paramref name="count"/> columns, all as wide.</summary>
    public static Table Columns(int count) => count >= 1
        ? new Table(Enumerable.Repeat(1.0, count).ToArray())
        : throw new ArgumentException("a table needs at least one column");

    internal static double Positive(double value, string name, bool zero) =>
        double.IsFinite(value) && value >= 0 && (value != 0 || zero) ? value
            : throw new ArgumentException($"{name} must be a {(zero ? "non-negative" : "positive")} finite number");

    /// <summary>The font of body cells; Helvetica by default.</summary>
    public Font Font { get; set; } = StandardFont.Of("Helvetica");

    /// <summary>The font size; 10 by default.</summary>
    public double Size { get => _size; set => _size = Positive(value, "size", false); }

    /// <summary>The text color; black by default.</summary>
    public Color Color { get; set; } = Color.Black;

    /// <summary>The space between a cell's edges and its text; 4 by default.</summary>
    public double Padding { get => _padding; set => _padding = Positive(value, "padding", true); }

    /// <summary>The distance between baselines; 1.2 times the size when null.</summary>
    public double? Leading { get => _leading; set => _leading = value is double v ? Positive(v, "leading", false) : null; }

    /// <summary>The width of the cell borders; 0 draws none.</summary>
    public double BorderWidth { get => _borderWidth; set => _borderWidth = Positive(value, "border width", true); }

    /// <summary>The color of the cell borders.</summary>
    public Color BorderColor { get; set; } = Color.Black;

    /// <summary>The font of header cells; Helvetica-Bold by default.</summary>
    public Font HeaderFont { get; set; } = StandardFont.Of("Helvetica-Bold");

    /// <summary>The background of header rows; null for none.</summary>
    public Color? HeaderBackground { get; set; } = new Color(0.9, 0.9, 0.9);

    /// <summary>The horizontal alignment of the text.</summary>
    public Align Align { get; set; } = Align.Left;

    /// <summary>The vertical alignment of the text.</summary>
    public VAlign VAlign { get; set; } = VAlign.Top;

    /// <summary>How many header rows the table has.</summary>
    public int HeaderRows => _rows.Count(r => r.Header);

    /// <summary>How many rows the table has besides its header rows.</summary>
    public int BodyRows => _rows.Count(r => !r.Header);

    private void Add(IEnumerable<object> cells, Color? background, bool header)
    {
        var row = cells.Select(c => c as Cell ?? new Cell(c?.ToString() ?? "")).ToList();
        int spans = row.Sum(c => c.Colspan);
        if (spans != _weights.Length)
        {
            throw new ArgumentException($"the row's cells span {spans} columns; the table has {_weights.Length}");
        }
        _rows.Add(new Row(row, background, header));
    }

    /// <summary>Adds a row drawn at the top of the table on every page. Header rows come before the other rows.</summary>
    public Table AddHeaderRow(params object[] cells) => AddHeaderRow(cells, null);

    /// <summary>Adds a header row with a background.</summary>
    public Table AddHeaderRow(IEnumerable<object> cells, Color? background)
    {
        if (BodyRows > 0)
        {
            throw new ArgumentException("header rows come before the other rows");
        }
        Add(cells, background, true);
        return this;
    }

    /// <summary>Adds a row: its cells (strings, or <see cref="Cell"/> for more control) must span every column.</summary>
    public Table AddRow(params object[] cells) => AddRow(cells, null);

    /// <summary>Adds a row with a background.</summary>
    public Table AddRow(IEnumerable<object> cells, Color? background)
    {
        Add(cells, background, false);
        return this;
    }

    // -- drawing --------------------------------------------------------------------

    /// <summary>A cell laid out: where it is, its style and its lines.</summary>
    private sealed record Placed(Cell Cell, double X, double Width, Font Font, double Size, double Leading,
        List<byte[]> Lines, double ContentHeight);

    private sealed record Laid(List<Placed> Cells, double Height, Row Row);

    private Laid Layout(Row row, double x, double[] widths)
    {
        var placed = new List<Placed>();
        double height = 0.0;
        int column = 0;
        foreach (Cell cell in row.Cells)
        {
            double left = x;
            for (int i = 0; i < column; i++)
            {
                left += widths[i];
            }
            double width = 0.0;
            for (int i = column; i < column + cell.Colspan; i++)
            {
                width += widths[i];
            }
            column += cell.Colspan;
            double inner = width - 2 * _padding;
            if (inner <= 0)
            {
                throw new ArgumentException("a column is too narrow for the padding");
            }
            Font f = cell.Font ?? (row.Header ? HeaderFont : Font);
            double s = cell.Size ?? _size;
            double lead = _leading ?? s * 1.2;
            List<byte[]> lines = f.Wrap(cell.Text, s, inner);
            double content = (f.Ascent - f.Descent) * s / 1000 + (lines.Count - 1) * lead;
            placed.Add(new Placed(cell, left, width, f, s, lead, lines, content));
            height = Math.Max(height, content + 2 * _padding);
        }
        return new Laid(placed, height, row);
    }

    internal TableResult Draw(Page page, double x, double top, double width, double bottom, int start)
    {
        if (!double.IsFinite(x) || !double.IsFinite(top) || !double.IsFinite(bottom))
        {
            throw new ArgumentException("x, top and bottom must be finite numbers");
        }
        Positive(width, "width", false);
        var body = _rows.Where(r => !r.Header).ToList();
        if (start < 0 || start > body.Count)
        {
            throw new ArgumentException($"start must be a body row index from 0 to {body.Count}");
        }
        double total = 0.0;
        foreach (double w in _weights)
        {
            total += w;
        }
        double[] widths = _weights.Select(w => width * w / total).ToArray();
        var headers = new List<Laid>();
        double y = top;
        foreach (Row row in _rows.Where(r => r.Header))
        {
            Laid laid = Layout(row, x, widths);
            headers.Add(laid);
            y -= laid.Height;
        }
        if (y < bottom)
        {
            return new TableResult(page, start, top); // not even the header rows fit
        }
        var drawn = new List<Laid>();
        int index = start;
        while (index < body.Count)
        {
            Laid laid = Layout(body[index], x, widths);
            if (y - laid.Height < bottom)
            {
                break;
            }
            drawn.Add(laid);
            y -= laid.Height;
            index++;
        }
        if (body.Count > 0 && drawn.Count == 0)
        {
            return new TableResult(page, start, top); // nothing drawn: no room for the next row, or none left
        }
        var all = headers.Concat(drawn).ToList();
        var resources = new Dictionary<Placed, string>(ReferenceEqualityComparer.Instance); // every font is checked first
        foreach (Laid laid in all)
        {
            foreach (Placed p in laid.Cells)
            {
                if (p.Cell.Text.Length > 0)
                {
                    resources[p] = page.FontResource(p.Font, p.Cell.Text);
                }
            }
        }
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one element; its header rows on the later pages are artifacts.
        Structure.Element? tableElement = null;
        bool headersContent = true;
        if (Structure.Tagging(page))
        {
            if (start > 0 && _element is not null && ReferenceEquals(_elementDocument, page.Document))
            {
                tableElement = _element;
                headersContent = false;
            }
            else
            {
                tableElement = _element = new Structure.Element("Table", page.Document!.CurrentGroup);
                _elementDocument = page.Document;
            }
        }
        ContentBuilder c = page.Content;
        c.SaveState();
        y = top;
        foreach (Laid laid in all)
        {
            DrawRow(page, laid, y, resources, tableElement, !laid.Row.Header || headersContent);
            y -= laid.Height;
        }
        c.RestoreState();
        return new TableResult(page, index, y);
    }

    private void DrawRow(Page page, Laid laid, double top, Dictionary<Placed, string> resources,
        Structure.Element? tableElement, bool isContent)
    {
        ContentBuilder c = page.Content;
        double height = laid.Height;
        Row row = laid.Row;
        Structure.Element? tr = null;
        bool artifact = false;
        if (tableElement is not null)
        {
            if (isContent)
            {
                tr = new Structure.Element("TR", tableElement);
            }
            else
            {
                artifact = Structure.Begin(page, "Artifact");
            }
        }
        var backgrounds = laid.Cells
            .Select(p => p.Cell.Background ?? row.Background ?? (row.Header ? HeaderBackground : null)).ToList();
        if (backgrounds.Any(b => b is not null))
        {
            bool marked = Structure.Begin(page, "Artifact");
            for (int i = 0; i < backgrounds.Count; i++)
            {
                if (backgrounds[i] is Color b)
                {
                    Placed p = laid.Cells[i];
                    c.SetFillRgb(b.Red, b.Green, b.Blue).Rectangle(p.X, top - height, p.Width, height).Fill();
                }
            }
            Structure.End(page, marked);
        }
        foreach (Placed p in laid.Cells)
        {
            bool cell = false;
            if (tr is not null)
            {
                var attributes = Structure.CellAttributes(row.Header, p.Cell.Colspan);
                string tag = row.Header ? "TH" : "TD";
                if (p.Cell.Text.Length == 0)
                {
                    _ = new Structure.Element(tag, tr, null, attributes);
                    continue;
                }
                cell = Structure.Begin(page, tag, null, attributes, tr);
            }
            if (p.Cell.Text.Length == 0)
            {
                continue;
            }
            double textTop = (p.Cell.VAlign ?? VAlign) switch
            {
                VAlign.Top => top - _padding,
                VAlign.Middle => top - (height - p.ContentHeight) / 2,
                _ => top - height + _padding + p.ContentHeight,
            };
            Align a = p.Cell.Align ?? Align;
            Color fill = p.Cell.Color ?? Color;
            c.SetFillRgb(fill.Red, fill.Green, fill.Blue);
            c.BeginText().SetFont(resources[p], p.Size);
            double baseline = textTop - p.Font.Ascent * p.Size / 1000;
            foreach (byte[] codes in p.Lines)
            {
                double lineWidth = p.Font.CodeWidth(codes) * p.Size / 1000;
                double left = a switch
                {
                    Align.Left => p.X + _padding,
                    Align.Center => p.X + (p.Width - lineWidth) / 2,
                    _ => p.X + p.Width - _padding - lineWidth,
                };
                if (codes.Length > 0)
                {
                    c.SetTextMatrix(1, 0, 0, 1, left, baseline).ShowKerned(p.Font.Kerned(codes));
                }
                baseline -= p.Leading;
            }
            c.EndText();
            Structure.End(page, cell);
        }
        if (_borderWidth > 0)
        {
            bool marked = Structure.Begin(page, "Artifact");
            c.SetLineWidth(_borderWidth).SetStrokeRgb(BorderColor.Red, BorderColor.Green, BorderColor.Blue);
            foreach (Placed p in laid.Cells)
            {
                c.Rectangle(p.X, top - height, p.Width, height);
            }
            c.Stroke();
            Structure.End(page, marked);
        }
        Structure.End(page, artifact);
    }
}
