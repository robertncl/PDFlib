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
/// A cell of a <see cref="Table"/>: its text, the columns and rows it spans, and its own style,
/// where it differs from the row's and the table's (null means: as the table says). A cell that spans more
/// rows than there are ends with the header rows, or with the table.
/// </summary>
public sealed class Cell
{
    private readonly int _colspan = 1;
    private readonly int _rowspan = 1;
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

    /// <summary>How many rows the cell spans.</summary>
    public int Rowspan
    {
        get => _rowspan;
        init => _rowspan = value >= 1 ? value : throw new ArgumentException("rowspan is a positive whole number");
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
    /// <summary>A cell that goes on: its row, its index there, and how many of its lines are drawn.</summary>
    internal sealed record Done(int Row, int Index, int Lines);

    /// <summary>The cells that go on on another page.</summary>
    internal List<Done> Cells { get; init; } = new();

    /// <summary>Whether the row <see cref="NextRow"/> was split: part of it is drawn.</summary>
    public bool Split => Cells.Any(c => c.Row == NextRow);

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
/// A cell may span several columns and rows. Header rows are drawn again at the top of every page the
/// table continues on. Each row is as tall as its tallest cell; the last row of a cell that spans
/// several makes up the height the cell still needs. A row that does not fit on a page is split
/// between lines of its cells' text, when the caller asks for that: each part shows the lines of each
/// cell that fit, aligned to the top, and the rest goes on the next page. Rows that a cell joins stay
/// together, as if they were one row; where they are split, it is between rows if that is possible. The
/// properties give the style of every cell, unless a row or cell says otherwise: header rows use
/// the header font and background.
/// </remarks>
public sealed class Table
{
    /// <summary>
    /// The most work the tables of an HTML document may take beyond the cells it has, in steps. A cell
    /// that fills up a row, or is drawn again on another page, takes 100; each column but the first that a
    /// cell adds takes 50; a character of a header row drawn again, and a row that a cell of a row above
    /// reaches into, 10; and a column of a row 2. Each cell the document has makes it 200 more.
    /// </summary>
    internal const long MaxWork = 100_000_000;

    /// <summary>
    /// Counts the steps that tables take beyond the cells they are made from, up to <see cref="MaxWork"/>: a
    /// few bytes of HTML can ask for any number of columns, and header rows are drawn again on every page.
    /// </summary>
    internal sealed class Work
    {
        public long Steps { get; private set; }

        public void Add(long more)
        {
            Steps += more;
            if (Steps > MaxWork)
            {
                throw new ArgumentException($"the HTML's tables would take more than {MaxWork} steps beyond their cells");
            }
        }
    }

    /// <summary>A row: <c>Columns</c> are the first column of each cell, and <c>Above</c> the cells of rows above that
    /// reach into it.</summary>
    private sealed record Row(List<Cell> Cells, Color? Background, bool Header, int[] Columns, List<Key> Above);

    /// <summary>A cell, by its row (among the header rows, or among the others) and its index there.</summary>
    private readonly record struct Key(int Row, int Index);

    private readonly double[] _weights;
    private readonly List<Row> _headers = new();
    private readonly List<Row> _body = new();
    private (Key Key, int End)?[] _covers = Array.Empty<(Key, int)?>(); // the cell that covers a column, up to a row
    private double _size = 10;
    private double _padding = 4;
    private double? _leading;
    private double _borderWidth = 0.5;
    private IPageOwner? _elementDocument; // with _element: the Table element, when drawn in a tagged document
    private Structure.Element? _element;
    // What goes on on another page, when tagged: the document, the elements of the cells, and the row that
    // was split and its TR element, if one was.
    private IPageOwner? _goingDocument;
    private Dictionary<Key, Structure.Element> _going = new();
    private int _goingRow;
    private Structure.Element? _goingTr;
    // The layout of rows with cells that go on, by row, so that a very tall cell is wrapped once, not again
    // on every page it goes on.
    private double _keptX;
    private double[]? _keptWidths;
    private Dictionary<int, List<Placed>> _kept = new();
    // The document that has the cells that go on, and so all their characters, and these cells.
    private IPageOwner? _notedDocument;
    private HashSet<Key> _noted = new();

    /// <summary>What counts its work, if there is a limit.</summary>
    internal Work? Counted { get; set; }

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
    public int HeaderRows => _headers.Count;

    /// <summary>How many rows the table has besides its header rows.</summary>
    public int BodyRows => _body.Count;

    private void Add(IEnumerable<object> cells, Color? background, bool header)
    {
        var row = cells.Select(c => c as Cell ?? new Cell(c?.ToString() ?? "")).ToList();
        int spans = row.Sum(c => c.Colspan);
        List<Row> rows = header ? _headers : _body;
        int number = rows.Count;
        var covered = new (Key Key, int End)?[_weights.Length];
        for (int i = 0; i < covered.Length && number > 0; i++)
        {
            covered[i] = _covers[i] is (_, int end) && end > number ? _covers[i] : null;
        }
        int free = covered.Count(c => c is null);
        if (spans != free)
        {
            throw new ArgumentException($"the row's cells span {spans} columns; the table has {_weights.Length}"
                + (free < _weights.Length ? $", {free} of them not covered by cells of rows above" : ""));
        }
        List<Key> above = covered.Where(c => c is not null).Select(c => c!.Value.Key).Distinct().ToList();
        if (above.Count > 0 && above.SequenceEqual(rows[number - 1].Above))
        {
            above = rows[number - 1].Above; // one list for all the rows of a tall cell
        }
        var columns = new int[row.Count];
        int column = 0;
        for (int index = 0; index < columns.Length; index++)
        {
            Cell cell = row[index];
            while (covered[column] is not null)
            {
                column++;
            }
            columns[index] = column;
            for (int k = column; k < column + cell.Colspan; k++)
            {
                if (covered[k] is not null)
                {
                    throw new ArgumentException("a cell that spans columns runs into a cell of a row above");
                }
                covered[k] = (new Key(number, index), (int)Math.Min((long)number + cell.Rowspan, int.MaxValue));
            }
            column += cell.Colspan;
        }
        rows.Add(new Row(row, background, header, columns, above));
        _covers = covered;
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

    /// <summary>Adds a row: its cells (strings, or <see cref="Cell"/> for more control) must span every column,
    /// but for those that cells of rows above reach into.</summary>
    public Table AddRow(params object[] cells) => AddRow(cells, null);

    /// <summary>Adds a row with a background.</summary>
    public Table AddRow(IEnumerable<object> cells, Color? background)
    {
        Add(cells, background, false);
        return this;
    }

    // -- drawing --------------------------------------------------------------------

    /// <summary>A cell laid out: where it is, its style and its lines.</summary>
    private sealed record Placed(Cell Cell, double X, double Width, Font Font, double Size, double Leading, List<TextLine> Lines);

    /// <summary>What a page shows of a cell: <c>Count</c> lines from <c>First</c> on, from <c>Top</c> down.</summary>
    private sealed class Shown
    {
        public Shown(Placed placed, Row row, Key key, int end, int first, double top, bool part)
        {
            Placed = placed;
            Row = row;
            Key = key;
            End = end;
            First = first;
            Top = top;
            Part = part;
        }

        public Placed Placed { get; }

        public Row Row { get; }

        public Key Key { get; }

        /// <summary>The row after its last one.</summary>
        public int End { get; }

        public int First { get; }

        public double Top { get; }

        /// <summary>Some of it is on another page: its text is aligned to the top.</summary>
        public bool Part { get; set; }

        public int Count { get; set; }

        public double Height { get; set; }

        public string Resource { get; set; } = "";

        public int Rest => Placed.Lines.Count - First;

        public List<TextLine> Lines => Placed.Lines.GetRange(First, Count);
    }

    /// <summary>A row on a page: its number (-1 for a header), the cells that begin there, and its top.</summary>
    private sealed record Drawn(int Number, Row Row, List<Shown> Cells, double Top);

    private static double ContentHeight(Placed p, int lines)
    {
        if (lines == 0)
        {
            return 0.0;
        }
        return (p.Font.Ascent - p.Font.Descent) * p.Size / 1000 + (lines - 1) * p.Leading;
    }

    /// <summary>The height of a cell that shows so many lines.</summary>
    private double Need(Shown shown, int lines)
    {
        return ContentHeight(shown.Placed, lines) + 2 * _padding;
    }

    /// <summary>How many of the lines left in a cell fit between its top and <c>bottom</c>: the test is the one a
    /// whole row passes, so the count agrees with it.</summary>
    private int Fitting(Shown shown, double bottom)
    {
        Placed p = shown.Placed;
        int left = shown.Rest;
        double space = shown.Top - bottom - 2 * _padding
            - (p.Font.Ascent - p.Font.Descent) * p.Size / 1000;
        int k = space < 0 ? 0 : Math.Min(left, 1 + (int)Math.Min(space / p.Leading, left));
        while (k > 0 && !(shown.Top - Need(shown, k) >= bottom))
        {
            k--;
        }
        while (k < left && shown.Top - Need(shown, k + 1) >= bottom)
        {
            k++;
        }
        return k;
    }

    /// <summary>The height of row <c>number</c> from <c>y</c> down: that of its tallest cell, or what the cells
    /// from rows above that end with it still need.</summary>
    private double RowHeight(List<Shown> own, List<Shown> above, int number, double y)
    {
        double height = 0.0;
        foreach (Shown shown in own)
        {
            if (shown.End == number + 1)
            {
                height = Math.Max(height, Need(shown, shown.Rest));
            }
        }
        foreach (Shown shown in above)
        {
            if (shown.End == number + 1)
            {
                height = Math.Max(height, Need(shown, shown.Rest) - (shown.Top - y));
            }
        }
        return height;
    }

    /// <summary>The header rows or the body rows of the table, laid out as they are needed.</summary>
    private sealed class Section
    {
        private readonly Table _table;
        private readonly List<Row> _rows;
        private readonly double _x;
        private readonly double[] _widths;
        private readonly Dictionary<Key, int> _done; // lines drawn on earlier pages, of cells that go on
        private readonly Dictionary<int, List<Placed>> _placed;
        // Where the cells begin whose left neighbors are the columns from this one on, in a right-to-left table.
        private readonly Dictionary<int, double> _lefts = new();
        private double[]? _evenLefts; // the same, if the columns are all as wide

        public Section(Table table, List<Row> rows, double x, double[] widths, Dictionary<Key, int> done,
            Dictionary<int, List<Placed>> placed)
        {
            _table = table;
            _rows = rows;
            _x = x;
            _widths = widths;
            _done = done;
            _placed = placed;
        }

        public List<Placed> Layout(int number)
        {
            if (!_placed.TryGetValue(number, out List<Placed>? found))
            {
                _placed[number] = found = Layout(_rows[number]);
            }
            return found;
        }

        private List<Placed> Layout(Row row)
        {
            List<Placed> placed = new(row.Cells.Count);
            double edge = _x; // the left edge of a column: that of the last cell, moved on
            int edgeColumn = 0;
            Placed? blank = null; // the empty cell before, for the next ones
            double blankInner = 0.0;
            for (int index = 0; index < row.Cells.Count; index++)
            {
                Cell cell = row.Cells[index];
                int column = row.Columns[index];
                double left;
                if (_table.Rtl)
                {
                    left = Left(column + cell.Colspan);
                }
                else
                {
                    while (edgeColumn < column)
                    {
                        edge += _widths[edgeColumn++];
                    }
                    left = edge;
                }
                double width = 0.0;
                for (int i = column; i < column + cell.Colspan; i++)
                {
                    width += _widths[i];
                }
                double inner = width - 2 * _table._padding;
                if (inner <= 0)
                {
                    throw new ArgumentException("a column is too narrow for the padding");
                }
                Font f = cell.Font ?? (row.Header ? _table.HeaderFont : _table.Font);
                double s = cell.Size ?? _table._size;
                double lead = _table._leading ?? s * 1.2;
                bool empty = cell.Text.Length == 0;
                List<TextLine> lines = empty && blank is not null && ReferenceEquals(blank.Font, f) && blank.Size == s
                    && blankInner == inner && blank.Cell.BaseLevel == cell.BaseLevel
                        ? blank.Lines : f.WrapLines(cell.Text, s, inner, cell.BaseLevel);
                Placed made = new Placed(cell, left, width, f, s, lead, lines);
                placed.Add(made);
                if (empty)
                {
                    blank = made;
                    blankInner = inner;
                }
            }
            return placed;
        }

        /// <summary>
        /// The left edge of a cell with the columns from <c>column</c> on at its left: their widths are
        /// added in that order. If all are as wide, that is the edge of the column before, and one width more.
        /// </summary>
        private double Left(int column)
        {
            double left = _x;
            if (_evenLefts is null)
            {
                bool even = Array.TrueForAll(_widths, w => w == _widths[0]);
                _evenLefts = new double[even ? _widths.Length + 1 : 0];
                for (int i = _widths.Length; even && i >= 0; i--)
                {
                    _evenLefts[i] = left;
                    left += i > 0 ? _widths[i - 1] : 0.0;
                }
                left = _x;
            }
            if (_evenLefts.Length > 0)
            {
                return _evenLefts[column];
            }
            if (!_lefts.TryGetValue(column, out double found))
            {
                for (int i = column; i < _widths.Length; i++)
                {
                    left += _widths[i];
                }
                _lefts[column] = found = left;
            }
            return found;
        }

        private Shown Show(Key key, double y)
        {
            Placed cell = Layout(key.Row)[key.Index];
            int end = (int)Math.Min((long)key.Row + cell.Cell.Rowspan, _rows.Count);
            int first = Math.Min(_done.GetValueOrDefault(key, 0), cell.Lines.Count);
            return new Shown(cell, _rows[key.Row], key, end, first, y, _done.ContainsKey(key));
        }

        /// <summary>The cells of a row whose top is at <c>y</c>.</summary>
        public List<Shown> Own(int number, double y)
        {
            List<Shown> found = new();
            for (int index = 0; index < _rows[number].Cells.Count; index++)
            {
                found.Add(Show(new Key(number, index), y));
            }
            return found;
        }

        /// <summary>The cells of rows above that reach into a row, from <c>y</c> on.</summary>
        public List<Shown> Above(int number, double y)
        {
            List<Shown> found = new();
            foreach (Key key in _rows[number].Above)
            {
                found.Add(Show(key, y));
            }
            return found;
        }

        /// <summary>Whether a row, and those that cells join to it, fit between <c>y</c> and
        /// <c>bottom</c>.</summary>
        public bool Fits(int number, double y, double bottom)
        {
            List<Shown> above = Above(number, y);
            while (true)
            {
                List<Shown> own = Own(number, y);
                y -= _table.RowHeight(own, above, number, y);
                if (!(y >= bottom))
                {
                    return false;
                }
                number++;
                if (number == _rows.Count || _rows[number].Above.Count == 0)
                {
                    return true;
                }
                above = Reaching(above, own, number);
            }
        }
    }

    /// <summary>The cells that reach into row <c>number</c>.</summary>
    private static List<Shown> Reaching(List<Shown> above, List<Shown> own, int number)
    {
        List<Shown> found = new();
        foreach (Shown shown in Joined(above, own))
        {
            if (shown.End > number)
            {
                found.Add(shown);
            }
        }
        return found;
    }

    private static List<Shown> Joined(List<Shown> first, List<Shown> second)
    {
        List<Shown> all = new(first);
        all.AddRange(second);
        return all;
    }

    /// <summary>Ends the cells that end with a row, whose height is known now; returns those that go on.</summary>
    private static List<Shown> Finish(List<Shown> own, List<Shown> above, int number, double y, double height)
    {
        foreach (Shown shown in own)
        {
            if (shown.End == number + 1)
            {
                shown.Count = shown.Rest;
                shown.Height = height;
            }
        }
        foreach (Shown shown in above)
        {
            if (shown.End == number + 1)
            {
                shown.Count = shown.Rest;
                shown.Height = shown.Top - y;
            }
        }
        return Reaching(above, own, number + 1);
    }

    /// <summary>The lines drawn of the cells that go on in row <c>start</c>; empty if they are not of this
    /// table.</summary>
    private Dictionary<Key, int> Known(int start, List<TableResult.Done> done)
    {
        if (done.Count == 0 || start == _body.Count)
        {
            return new();
        }
        Dictionary<Key, int> found = new();
        HashSet<Key> above = new(_body[start].Above);
        int own = 0;
        foreach (TableResult.Done d in done)
        {
            Key key = new Key(d.Row, d.Index);
            if (d.Row == start ? d.Index >= _body[start].Cells.Count : !above.Contains(key))
            {
                return new();
            }
            own += d.Row == start ? 1 : 0;
            found[key] = Math.Max(d.Lines, 0);
        }
        return own == 0 || own == _body[start].Cells.Count ? found : new();
    }

    /// <summary>Draws the rows that fit; see <see cref="Page.DrawTable(Table, double, double, double, double,
    /// int)"/>. With <c>nextTop</c>, the top of the table on the pages to come, a row is split also when it would
    /// not fit whole on such a page.</summary>
    internal TableResult Draw(Page page, double x, double top, double width, double bottom, int start,
            List<TableResult.Done> given, bool split = false, double? nextTop = null)
    {
        if (!double.IsFinite(x) || !double.IsFinite(top) || !double.IsFinite(bottom))
        {
            throw new ArgumentException("x, top and bottom must be finite numbers");
        }
        Positive(width, "width", false);
        if (start < 0 || start > _body.Count)
        {
            throw new ArgumentException($"start must be a body row index from 0 to {_body.Count}");
        }
        Dictionary<Key, int> done = Known(start, given);
        double total = 0.0;
        foreach (double w in _weights)
        {
            total += w;
        }
        double[] widths = new double[_weights.Length];
        for (int i = 0; i < _weights.Length; i++)
        {
            widths[i] = width * _weights[i] / total;
        }
        double y = top;
        double? fresh = nextTop; // where rows start on a new page
        List<Drawn> drawn = new();
        Section header = new Section(this, _headers, x, widths, new(), new());
        List<Shown> active = new(); // cells that reach into the next row
        for (int number = 0; number < _headers.Count; number++)
        {
            List<Shown> own = header.Own(number, y);
            double height = RowHeight(own, active, number, y);
            drawn.Add(new Drawn(-1, _headers[number], own, y));
            y -= height;
            active = Finish(own, active, number, y, height);
            fresh -= height;
        }
        if (y < bottom)
        {
            return new TableResult(page, start, top) { Cells = given }; // not even the header rows fit
        }
        bool same = _keptWidths is not null && _keptX == x && _keptWidths.SequenceEqual(widths);
        Section section = new Section(this, _body, x, widths, done, same ? new(_kept) : new());
        int index = start;
        List<Shown> going = new(); // the cells that go on on another page
        if (start < _body.Count)
        {
            active = section.Above(start, y);
        }
        List<Shown> first = active;
        if (Counted is not null && (start > 0 || done.Count > 0)) // what is drawn again: the headers, and the cells that go on
        {
            foreach (Drawn row in drawn)
            {
                foreach (Shown shown in row.Cells)
                {
                    long codes = 0;
                    foreach (TextLine line in shown.Placed.Lines)
                    {
                        codes += line.Codes.Length;
                    }
                    Counted.Add(100 + 10 * codes);
                }
            }
            Counted.Add(100L * done.Count);
        }
        while (index < _body.Count)
        {
            if ((index == start || _body[index].Above.Count == 0) // rows that cells join stay together,
                && !section.Fits(index, y, bottom) && !split // if they fit on a page
                && (fresh is not double f || section.Fits(index, f, bottom)))
            {
                break;
            }
            Counted?.Add(10L * active.Count);
            List<Shown> own = section.Own(index, y);
            double height = RowHeight(own, active, index, y);
            if (y - height >= bottom)
            {
                drawn.Add(new Drawn(index, _body[index], Joined(first, own), y));
                first = new();
                y -= height;
                active = Finish(own, active, index, y, height);
                index++;
                continue;
            }
            if (split || (fresh is double next && next - height < bottom)) // draw the lines that fit; the rest goes on
            {
                // Lines of the row's own cells; only of those from above if it has none, or is the first on the page.
                bool alone = drawn.Count == _headers.Count || own.All(s => s.Rest == 0);
                bool any = false;
                foreach (Shown shown in own)
                {
                    shown.Count = Fitting(shown, bottom);
                    any |= shown.Count > 0;
                }
                foreach (Shown shown in active)
                {
                    shown.Count = Fitting(shown, bottom);
                    any |= alone && shown.Count > Fitting(shown, y);
                }
                if (any)
                {
                    going = Joined(active, own);
                    height = 0.0;
                    foreach (Shown shown in going)
                    {
                        height = Math.Max(height, Need(shown, shown.Count) - (shown.Top - y));
                    }
                    drawn.Add(new Drawn(index, _body[index], Joined(first, own), y));
                    y -= height;
                    foreach (Shown shown in active)
                    {
                        shown.Height = shown.Top - y;
                    }
                    foreach (Shown shown in own)
                    {
                        shown.Height = height;
                    }
                }
            }
            break;
        }
        if (_body.Count > 0 && drawn.Count == _headers.Count)
        {
            return new TableResult(page, start, top) { Cells = given }; // nothing drawn: no room for the next row, or none left
        }
        if (going.Count == 0) // the page ends between rows, perhaps inside cells that join them
        {
            going = active;
            foreach (Shown shown in going)
            {
                shown.Count = Fitting(shown, y);
                shown.Height = shown.Top - y;
            }
        }
        _keptX = x;
        _keptWidths = widths;
        _kept = new();
        List<TableResult.Done> stopped = new();
        foreach (Shown shown in going)
        {
            shown.Part = true;
            _kept[shown.Key.Row] = section.Layout(shown.Key.Row);
            stopped.Add(new TableResult.Done(shown.Key.Row, shown.Key.Index, shown.First + shown.Count));
        }
        foreach (Drawn row in drawn) // every font is checked before anything is drawn
        {
            foreach (Shown shown in row.Cells)
            {
                Placed p = shown.Placed;
                if (p.Cell.Text.Length > 0)
                {
                    bool known = row.Number >= 0 && done.ContainsKey(shown.Key)
                        && ReferenceEquals(_notedDocument, page.Owner) && _noted.Contains(shown.Key);
                    shown.Resource = page.FontResource(p.Font, known ? "" : p.Cell.Text, shown.Lines);
                }
            }
        }
        _notedDocument = page.Owner;
        _noted = new(going.Select(shown => shown.Key));
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one _element; its header rows on the later pages are artifacts.
        Structure.Element? tableElement = null;
        bool headersContent = true;
        Dictionary<Key, Structure.Element> before = new(); // the elements of cells that go on from an earlier page
        int beforeRow = -1;
        Structure.Element? beforeTr = null;
        if (Structure.Tagging(page))
        {
            if ((start > 0 || done.Count > 0) && _element is not null && ReferenceEquals(_elementDocument, page.Owner))
            {
                tableElement = _element;
                headersContent = false;
                if (done.Count > 0 && ReferenceEquals(_goingDocument, page.Owner))
                {
                    before = _going;
                    beforeRow = _goingRow;
                    beforeTr = _goingTr;
                }
            }
            else
            {
                tableElement = new Structure.Element("Table", page.Owner.Tags.Current);
                _element = tableElement;
                _elementDocument = page.Owner;
            }
        }
        Dictionary<Key, Structure.Element> elements = new();
        Structure.Element? stoppedTr = null;
        ContentBuilder c = page.Content;
        c.SaveState();
        foreach (Drawn row in drawn)
        {
            bool content = !row.Row.Header || headersContent;
            // A row split between pages is one TR element, its cells one element each.
            Structure.Element? tr = null;
            if (tableElement is not null && content)
            {
                tr = beforeTr is not null && row.Number == beforeRow ? beforeTr
                    : new Structure.Element("TR", tableElement);
            }
            DrawRow(page, row, tr, tableElement is not null && !content, before, elements);
            if (row.Number == index)
            {
                stoppedTr = tr;
            }
        }
        c.RestoreState();
        if (tableElement is not null && going.Count > 0)
        {
            _goingDocument = page.Owner;
            _going = elements;
            _goingRow = index;
            _goingTr = stoppedTr;
        }
        return new TableResult(page, index, y) { Cells = stopped };
    }

    /// <summary>Draws the cells that begin in a row on this page. With <c>tr</c>, the row's element, those whose
    /// elements are in <c>before</c> go on, and the others get one, which goes into <c>elements</c>.</summary>
    private void DrawRow(Page page, Drawn drawn, Structure.Element? tr, bool repeated,
            Dictionary<Key, Structure.Element> before, Dictionary<Key, Structure.Element> elements)
    {
        ContentBuilder c = page.Content;
        double top = drawn.Top;
        bool artifact = repeated && Structure.Begin(page, "Artifact");
        var backgrounds = drawn.Cells
        .Select(s => s.Placed.Cell.Background ?? s.Row.Background ?? (s.Row.Header ? HeaderBackground : null)).ToList();
        if (backgrounds.Any(b => b is not null))
        {
            bool marked = Structure.Begin(page, "Artifact");
            for (int i = 0; i < backgrounds.Count; i++)
            {
                if (backgrounds[i] is Color background)
                {
                    Shown s = drawn.Cells[i];
                    c.SetFillRgb(background.Red, background.Green, background.Blue)
                        .Rectangle(s.Placed.X, top - s.Height, s.Placed.Width, s.Height).Fill();
                }
            }
            Structure.End(page, marked);
        }
        foreach (Shown s in drawn.Cells)
        {
            Placed p = s.Placed;
            List<TextLine> lines = s.Lines;
            bool drawsText = p.Cell.Text.Length > 0 && lines.Count > 0;
            bool cell = false;
            if (tr is not null)
            {
                Structure.Element? made = s.Row.Header ? null : before.GetValueOrDefault(s.Key); // the rest of a cell
                if (made is null)
                {
                    // An empty cell, or one whose lines all go on the next page, has no content here.
                    made = new Structure.Element(s.Row.Header ? "TH" : "TD", tr, null,
                            Structure.CellAttributes(s.Row.Header, p.Cell.Colspan, s.End - s.Key.Row));
                }
                if (!s.Row.Header)
                {
                    elements[s.Key] = made;
                }
                if (drawsText)
                {
                    cell = Structure.BeginPart(page, made);
                }
            }
            if (!drawsText)
            {
                continue;
            }
            double content = ContentHeight(p, lines.Count);
            double textTop = (s.Part ? PdfLib.VAlign.Top : p.Cell.VAlign ?? VAlign) switch
            {
                VAlign.Top => top - _padding,
                VAlign.Middle => top - (s.Height - content) / 2,
                _ => top - s.Height + _padding + content,
            };
            Align a = p.Cell.Align ?? Align;
            Color fill = p.Cell.Color ?? Color;
            c.SetFillRgb(fill.Red, fill.Green, fill.Blue);
            c.BeginText().SetFont(s.Resource, p.Size);
            double baseline = textTop - p.Font.Ascent * p.Size / 1000;
            foreach (TextLine line in lines)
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
        if (_borderWidth > 0 && drawn.Cells.Count > 0)
        {
            bool marked = Structure.Begin(page, "Artifact");
            c.SetLineWidth(_borderWidth).SetStrokeRgb(BorderColor.Red, BorderColor.Green, BorderColor.Blue);
            foreach (Shown s in drawn.Cells)
            {
                c.Rectangle(s.Placed.X, top - s.Height, s.Placed.Width, s.Height);
            }
            c.Stroke();
            Structure.End(page, marked);
        }
        Structure.End(page, artifact);
    }
}
