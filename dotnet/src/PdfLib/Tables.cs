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

    /// <summary>The direction of its text, as for <see cref="Paragraph"/>.</summary>
    internal int BaseLevel { get; init; } = -1;
}

/// <summary>
/// Where drawing a table stopped. Pass it to <see cref="Page.DrawTable(Table, double, double, double, double, TableResult, bool)"/>
/// to go on from there, with the rest of a row that was split.
/// </summary>
/// <param name="Page">The page it ended on.</param>
/// <param name="NextRow">The index of the first body row not drawn yet, or not drawn whole (the number of body rows when all are).</param>
/// <param name="Bottom">The y coordinate of the table's bottom edge on that page.</param>
public sealed record TableResult(Page Page, int NextRow, double Bottom)
{
    /// <summary>For a row split between pages: how many lines of each of its cells are drawn.</summary>
    internal int[]? Lines { get; init; }

    /// <summary>Whether the row <see cref="NextRow"/> was split: part of it is drawn.</summary>
    public bool Split => Lines is not null;

    /// <summary>Equal when the page, the next row and the bottom are.</summary>
    public bool Equals(TableResult? other) =>
        other is not null && ReferenceEquals(Page, other.Page) && NextRow == other.NextRow && Bottom.Equals(other.Bottom);

    /// <inheritdoc/>
    public override int GetHashCode() => HashCode.Combine(System.Runtime.CompilerServices.RuntimeHelpers.GetHashCode(Page), NextRow, Bottom);
}

/// <summary>
/// A table to draw with <see cref="Page.DrawTable(Table, double, double, double, double, int)"/> or <see cref="Document.AddTable"/>: rows of
/// cells with wrapped text, across as many pages as they need.
/// </summary>
/// <remarks>
/// The columns have relative widths (<c>new Table(1, 2, 1)</c> makes the middle one twice as wide).
/// A cell may span several columns. Header rows are drawn again at the top of every page the table
/// continues on. Each row is as tall as its tallest cell. A row that does not fit on a page is split
/// between lines of its cells' text, when the caller asks for that: each part shows the lines of each
/// cell that fit, aligned to the top, and the rest goes on the next page. The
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
    private IPageOwner? _elementDocument; // with _element: the Table element, when drawn in a tagged document
    private Structure.Element? _element;
    // A row split between pages, when tagged: its document, body row index, TR element and cells.
    private IPageOwner? _splitDocument;
    private int _splitRow;
    private Structure.Element? _splitTr;
    private List<Structure.Element?>? _splitCells;
    // The layout of the row split last, so that a very tall row is wrapped once, not again on every
    // page it goes on.
    private (Row Row, double X, double[] Widths, Laid Laid)? _splitLayout;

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

    /// <summary>Whether the first column is the rightmost one (default no).</summary>
    public bool Rtl { get; set; }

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
        List<TextLine> Lines, double ContentHeight, bool Split = false);

    /// <summary>
    /// Laid-out cells of a row, or of part of one: <paramref name="Number"/> is the body row index
    /// (-1 for a header) and <paramref name="Before"/> the lines of each cell drawn on earlier pages, or null.
    /// </summary>
    private sealed record Laid(List<Placed> Cells, double Height, Row Row, int Number = -1, int[]? Before = null);

    /// <summary>A row's TR element and its cells' elements, when tagged.</summary>
    private sealed record Tagged(Structure.Element? Tr, List<Structure.Element?> Cells);

    private static double ContentHeight(Font font, double size, double leading, int lines) =>
        lines == 0 ? 0.0 : (font.Ascent - font.Descent) * size / 1000 + (lines - 1) * leading;

    /// <summary>The height of a part of a row that shows <c>counts[i]</c> lines of each cell.</summary>
    private double PartHeight(Laid full, int[] counts)
    {
        double height = 0.0;
        for (int i = 0; i < counts.Length; i++)
        {
            Placed p = full.Cells[i];
            height = Math.Max(height, ContentHeight(p.Font, p.Size, p.Leading, counts[i]) + 2 * _padding);
        }
        return height;
    }

    /// <summary>The lines <c>starts[i]</c> to <c>starts[i] + counts[i]</c> of each cell, and the height they need.</summary>
    private Laid Part(Laid full, int[] starts, int[] counts, int number, int[]? before)
    {
        var cells = new List<Placed>();
        for (int i = 0; i < full.Cells.Count; i++)
        {
            Placed p = full.Cells[i];
            List<TextLine> lines = p.Lines.GetRange(starts[i], counts[i]);
            cells.Add(p with { Lines = lines, ContentHeight = ContentHeight(p.Font, p.Size, p.Leading, lines.Count), Split = true });
        }
        return new Laid(cells, PartHeight(full, counts), full.Row, number, before);
    }

    /// <summary>
    /// How many of the lines left in each cell, from <paramref name="starts"/>, fit between
    /// <paramref name="y"/> and <paramref name="bottom"/>: the test is the one a whole row passes,
    /// so the counts agree with it.
    /// </summary>
    private int[] Fitting(Laid full, int[] starts, double y, double bottom)
    {
        var counts = new int[starts.Length];
        for (int i = 0; i < starts.Length; i++)
        {
            Placed p = full.Cells[i];
            int left = p.Lines.Count - starts[i];
            bool Fits(int k) => y - (ContentHeight(p.Font, p.Size, p.Leading, k) + 2 * _padding) >= bottom;
            double space = y - bottom - 2 * _padding - (p.Font.Ascent - p.Font.Descent) * p.Size / 1000;
            int k = space < 0 ? 0 : Math.Min(left, 1 + (int)Math.Min(space / p.Leading, left));
            while (k > 0 && !Fits(k))
            {
                k--;
            }
            while (k < left && Fits(k + 1))
            {
                k++;
            }
            counts[i] = k;
        }
        return counts;
    }

    private Laid Layout(Row row, double x, double[] widths)
    {
        var placed = new List<Placed>();
        double height = 0.0;
        int column = 0;
        foreach (Cell cell in row.Cells)
        {
            double left = x;
            for (int i = Rtl ? column + cell.Colspan : 0; i < (Rtl ? widths.Length : column); i++)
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
            List<TextLine> lines = f.WrapLines(cell.Text, s, inner, cell.BaseLevel);
            double content = ContentHeight(f, s, lead, lines.Count);
            placed.Add(new Placed(cell, left, width, f, s, lead, lines, content));
            height = Math.Max(height, content + 2 * _padding);
        }
        return new Laid(placed, height, row);
    }

    /// <summary>
    /// Draws the rows that fit; see <see cref="Page.DrawTable(Table, double, double, double, double, int)"/>.
    /// With <paramref name="nextTop"/>, the top of the table on the pages to come, a row is split
    /// also when it would not fit whole on such a page.
    /// </summary>
    internal TableResult Draw(Page page, double x, double top, double width, double bottom, int start, int[]? done = null,
        bool split = false, double? nextTop = null)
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
        if (done is not null && (start == body.Count || done.Length != body[start].Cells.Count))
        {
            done = null; // not from this table: start the row from its beginning
        }
        double total = 0.0;
        foreach (double w in _weights)
        {
            total += w;
        }
        double[] widths = _weights.Select(w => width * w / total).ToArray();
        var headers = new List<Laid>();
        double y = top;
        double? fresh = nextTop; // where rows start on a new page
        foreach (Row row in _rows.Where(r => r.Header))
        {
            Laid laid = Layout(row, x, widths);
            headers.Add(laid);
            y -= laid.Height;
            fresh -= laid.Height;
        }
        if (y < bottom)
        {
            return new TableResult(page, start, top) { Lines = done }; // not even the header rows fit
        }
        var drawn = new List<Laid>();
        int index = start;
        int[]? stopped = null; // lines of each cell drawn, if the last row drawn was split
        while (index < body.Count)
        {
            int[]? before = index == start ? done : null;
            Laid full = before is not null && _splitLayout is var (row, cachedX, cachedWidths, cached)
                && ReferenceEquals(row, body[index]) && cachedX == x && cachedWidths.SequenceEqual(widths)
                ? cached : Layout(body[index], x, widths);
            var starts = new int[full.Cells.Count];
            Laid laid = full with { Number = index };
            if (before is not null) // the rest of a row split on an earlier page
            {
                var rest = new int[starts.Length];
                for (int i = 0; i < starts.Length; i++)
                {
                    int lines = full.Cells[i].Lines.Count;
                    starts[i] = Math.Min(Math.Max(before[i], 0), lines);
                    rest[i] = lines - starts[i];
                }
                double restHeight = PartHeight(full, rest);
                laid = y - restHeight >= bottom ? Part(full, starts, rest, index, before)
                    : full with { Height = restHeight, Number = index, Before = before };
            }
            if (y - laid.Height >= bottom)
            {
                drawn.Add(laid);
                y -= laid.Height;
                index++;
                continue;
            }
            if (split || (fresh is double f && f - laid.Height < bottom)) // draw the lines that fit; the rest goes on
            {
                int[] counts = Fitting(full, starts, y, bottom);
                if (counts.Any(c => c > 0))
                {
                    Laid part = Part(full, starts, counts, index, before);
                    drawn.Add(part);
                    y -= part.Height;
                    stopped = starts.Zip(counts, (s, c) => s + c).ToArray();
                    _splitLayout = (body[index], x, widths, full);
                }
            }
            break;
        }
        if (body.Count > 0 && drawn.Count == 0)
        {
            return new TableResult(page, start, top) { Lines = done }; // nothing drawn: no room for the next row, or none left
        }
        var all = headers.Concat(drawn).ToList();
        var resources = new Dictionary<Placed, string>(ReferenceEqualityComparer.Instance); // every font is checked first
        foreach (Laid laid in all)
        {
            foreach (Placed p in laid.Cells)
            {
                if (p.Cell.Text.Length > 0)
                {
                    resources[p] = page.FontResource(p.Font, p.Cell.Text, p.Lines);
                }
            }
        }
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one element; its header rows on the later pages are artifacts.
        Structure.Element? tableElement = null;
        bool headersContent = true;
        if (Structure.Tagging(page))
        {
            if ((start > 0 || done is not null) && _element is not null && ReferenceEquals(_elementDocument, page.Owner))
            {
                tableElement = _element;
                headersContent = false;
            }
            else
            {
                tableElement = _element = new Structure.Element("Table", page.Owner.Tags.Current);
                _elementDocument = page.Owner;
            }
        }
        ContentBuilder c = page.Content;
        c.SaveState();
        y = top;
        foreach (Laid laid in all)
        {
            // A row split between pages is one TR element, its cells one element each.
            bool goOn = tableElement is not null && laid.Before is not null && _splitTr is not null
                && ReferenceEquals(_splitDocument, page.Owner) && _splitRow == laid.Number;
            Tagged tagged = DrawRow(page, laid, y, resources, tableElement, !laid.Row.Header || headersContent,
                goOn ? _splitTr : null, goOn ? _splitCells : null);
            if (tableElement is not null && stopped is not null && laid.Number == index)
            {
                _splitDocument = page.Owner;
                _splitRow = index;
                _splitTr = tagged.Tr;
                _splitCells = tagged.Cells;
            }
            y -= laid.Height;
        }
        c.RestoreState();
        return new TableResult(page, index, y) { Lines = stopped };
    }

    /// <summary>
    /// Draws one row, or part of one, and returns its elements. <paramref name="goOnTr"/> and
    /// <paramref name="goOnCells"/> are those of the row's part on an earlier page, to go on with.
    /// </summary>
    private Tagged DrawRow(Page page, Laid laid, double top, Dictionary<Placed, string> resources,
        Structure.Element? tableElement, bool isContent, Structure.Element? goOnTr, List<Structure.Element?>? goOnCells)
    {
        ContentBuilder c = page.Content;
        double height = laid.Height;
        Row row = laid.Row;
        Structure.Element? tr = null;
        var cells = new List<Structure.Element?>();
        bool artifact = false;
        if (tableElement is not null)
        {
            if (isContent)
            {
                tr = goOnTr ?? new Structure.Element("TR", tableElement);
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
        for (int i = 0; i < laid.Cells.Count; i++)
        {
            Placed p = laid.Cells[i];
            bool drawsText = p.Cell.Text.Length > 0 && p.Lines.Count > 0;
            bool cell = false;
            if (tr is not null)
            {
                if (goOnCells is not null) // the rest of a split row: its cells go on
                {
                    Structure.Element? made = goOnCells[i];
                    cells.Add(made);
                    if (made is not null && drawsText)
                    {
                        cell = Structure.BeginPart(page, made);
                    }
                }
                else
                {
                    // An empty cell, or one whose lines all go on the next page, has no content here.
                    var made = new Structure.Element(row.Header ? "TH" : "TD", tr, null,
                        Structure.CellAttributes(row.Header, p.Cell.Colspan));
                    cells.Add(made);
                    if (drawsText)
                    {
                        cell = Structure.BeginPart(page, made);
                    }
                }
            }
            if (!drawsText)
            {
                continue;
            }
            double textTop = (p.Split ? PdfLib.VAlign.Top : p.Cell.VAlign ?? VAlign) switch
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
            foreach (TextLine line in p.Lines)
            {
                double lineWidth = line.Width * p.Size / 1000;
                double left = a switch
                {
                    Align.Left => p.X + _padding,
                    Align.Center => p.X + (p.Width - lineWidth) / 2,
                    _ => p.X + p.Width - _padding - lineWidth,
                };
                if (line.Codes.Length > 0)
                {
                    line.Show(c.SetTextMatrix(1, 0, 0, 1, left, baseline), p.Size);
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
        return new Tagged(tr, cells);
    }
}
