package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A table to draw with {@link Page#drawTable} or {@link Document#addTable}: rows of cells with
 * wrapped text, across as many pages as they need.
 *
 * <p>The columns have relative widths ({@code new Table(1, 2, 1)} makes the middle one twice as
 * wide). A cell may span several columns and rows. Header rows are drawn again at the top of every
 * page the table continues on. Each row is as tall as its tallest cell; the last row of a cell that
 * spans several makes up the height the cell still needs. A row that does not fit on a page is split
 * between lines of its cells' text, when the caller asks for that: each part shows the lines of each
 * cell that fit, aligned to the top, and the rest goes on the next page. Rows that a cell joins stay
 * together, as if they were one row; where they are split, it is between rows if that is possible.
 *
 * <p>The setters give the style of every cell, unless a row or cell says otherwise: header rows use
 * the header font and background. Setters return this table, so calls can be chained.
 */
public final class Table {

    /**
     * The most work the tables of an HTML document may take beyond the cells it has, in steps. A cell
     * that fills up a row, or is drawn again on another page, takes 100; each column but the first that a
     * cell adds takes 50; a character of a header row drawn again, and a row that a cell of a row above
     * reaches into, 10; and a column of a row 2. Each cell the document has makes it 200 more.
     */
    static final long MAX_WORK = 100_000_000;

    /**
     * Counts the steps that tables take beyond the cells they are made from, up to {@link #MAX_WORK}: a
     * few bytes of HTML can ask for any number of columns, and header rows are drawn again on every page.
     */
    static final class Work {
        long steps;

        void add(long more) {
            steps += more;
            if (steps > MAX_WORK) {
                throw new IllegalArgumentException(
                        "the HTML's tables would take more than " + MAX_WORK + " steps beyond their cells");
            }
        }
    }

    /** A row: {@code columns} are the first column of each cell, and {@code above} the cells of rows
     *  above that reach into it. */
    private record Row(List<Cell> cells, Color background, boolean header, int[] columns, List<Key> above) {
    }

    /** A cell, by its row (among the header rows, or among the others) and its index there. */
    private record Key(int row, int index) {
    }

    /** The cell that covers a column in the rows to come, up to row {@code end}. */
    private record Cover(Key key, int end) {
    }

    private final double[] weights;
    private Font font = StandardFont.of("Helvetica");
    private double size = 10;
    private Color color = Color.BLACK;
    private double padding = 4;
    private Double leading;
    private double borderWidth = 0.5;
    private Color borderColor = Color.BLACK;
    private Font headerFont = StandardFont.of("Helvetica-Bold");
    private Color headerBackground = new Color(0.9, 0.9, 0.9);
    private Page.Align align = Page.Align.LEFT;
    private Page.VAlign valign = Page.VAlign.TOP;
    private boolean rtl;
    private final List<Row> headers = new ArrayList<>();
    private final List<Row> body = new ArrayList<>();
    private Cover[] covers;
    private PageOwner elementDocument; // with element: the Table element, when drawn in a tagged document
    private Structure.Element element;
    // What goes on on another page, when tagged: the document, the elements of the cells, and the row
    // that was split and its TR element, if one was.
    private PageOwner goingDocument;
    private Map<Key, Structure.Element> going = Map.of();
    private int goingRow;
    private Structure.Element goingTr;
    // The layout of rows with cells that go on, by row, so that a very tall cell is wrapped once, not
    // again on every page it goes on.
    private double keptX;
    private double[] keptWidths;
    private Map<Integer, List<Placed>> kept = Map.of();
    // The document that has the cells that go on, and so all their characters, and these cells.
    private PageOwner notedDocument;
    private Set<Key> noted = Set.of();
    Work work; // what counts its work, if there is a limit

    /** A table whose columns have these relative widths. */
    public Table(double... widths) {
        if (widths.length == 0) {
            throw new IllegalArgumentException("a table needs at least one column");
        }
        for (double w : widths) {
            positive(w, "a column width", false);
        }
        this.weights = widths.clone();
    }

    /** A table of {@code count} columns, all as wide. */
    public static Table columns(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("a table needs at least one column");
        }
        double[] widths = new double[count];
        Arrays.fill(widths, 1.0);
        return new Table(widths);
    }

    static double positive(double value, String name, boolean zero) {
        if (!Double.isFinite(value) || value < 0 || (value == 0 && !zero)) {
            throw new IllegalArgumentException(name + " must be a " + (zero ? "non-negative" : "positive")
                    + " finite number");
        }
        return value;
    }

    public Table font(String name) {
        this.font = StandardFont.of(name);
        return this;
    }

    public Table font(Font font) {
        this.font = java.util.Objects.requireNonNull(font, "font");
        return this;
    }

    public Table size(double size) {
        this.size = positive(size, "size", false);
        return this;
    }

    public Table color(Color color) {
        this.color = java.util.Objects.requireNonNull(color, "color");
        return this;
    }

    public Table padding(double padding) {
        this.padding = positive(padding, "padding", true);
        return this;
    }

    /** The distance between baselines; 1.2 times the size by default. */
    public Table leading(double leading) {
        this.leading = positive(leading, "leading", false);
        return this;
    }

    /** The width and color of the cell borders; a width of 0 draws none. */
    public Table border(double width, Color color) {
        this.borderWidth = positive(width, "border width", true);
        this.borderColor = java.util.Objects.requireNonNull(color, "color");
        return this;
    }

    public Table headerFont(String name) {
        this.headerFont = StandardFont.of(name);
        return this;
    }

    public Table headerFont(Font font) {
        this.headerFont = java.util.Objects.requireNonNull(font, "font");
        return this;
    }

    /** The background of header rows; null for none. */
    public Table headerBackground(Color background) {
        this.headerBackground = background;
        return this;
    }

    public Table align(Page.Align align) {
        this.align = java.util.Objects.requireNonNull(align, "align");
        return this;
    }

    public Table valign(Page.VAlign valign) {
        this.valign = java.util.Objects.requireNonNull(valign, "valign");
        return this;
    }

    /** Whether the first column is the rightmost one (default no). */
    public Table rtl(boolean rtl) {
        this.rtl = rtl;
        return this;
    }

    public int getHeaderRows() {
        return headers.size();
    }

    public int getBodyRows() {
        return body.size();
    }

    private void add(List<?> cells, Color background, boolean header) {
        List<Cell> row = new ArrayList<>();
        int spans = 0;
        for (Object c : cells) {
            Cell cell = c instanceof Cell given ? given : new Cell(String.valueOf(c));
            row.add(cell);
            spans += cell.colspan;
        }
        List<Row> rows = header ? headers : body;
        int number = rows.size();
        Cover[] covered = new Cover[weights.length];
        LinkedHashSet<Key> reaching = new LinkedHashSet<>();
        int free = 0;
        for (int i = 0; i < covered.length; i++) {
            if (number > 0 && covers[i] != null && covers[i].end() > number) {
                covered[i] = covers[i];
                reaching.add(covers[i].key());
            } else {
                free++;
            }
        }
        if (spans != free) {
            throw new IllegalArgumentException("the row's cells span " + spans + " columns; the table has "
                    + weights.length + (free < weights.length ? ", " + free
                            + " of them not covered by cells of rows above" : ""));
        }
        List<Key> above = new ArrayList<>(reaching);
        if (!above.isEmpty() && above.equals(rows.get(number - 1).above())) {
            above = rows.get(number - 1).above(); // one list for all the rows of a tall cell
        }
        int[] columns = new int[row.size()];
        int column = 0;
        for (int index = 0; index < columns.length; index++) {
            Cell cell = row.get(index);
            while (covered[column] != null) {
                column++;
            }
            columns[index] = column;
            Cover cover = new Cover(new Key(number, index), (int) Math.min((long) number + cell.rowspan, Integer.MAX_VALUE));
            for (int k = column; k < column + cell.colspan; k++) {
                if (covered[k] != null) {
                    throw new IllegalArgumentException("a cell that spans columns runs into a cell of a row above");
                }
                covered[k] = cover;
            }
            column += cell.colspan;
        }
        rows.add(new Row(row, background, header, columns, above));
        covers = covered;
    }

    /** Adds a row drawn at the top of the table on every page. Header rows come before the other rows. */
    public Table addHeaderRow(Object... cells) {
        return addHeaderRow(Arrays.asList(cells), null);
    }

    public Table addHeaderRow(List<?> cells, Color background) {
        if (getBodyRows() > 0) {
            throw new IllegalArgumentException("header rows come before the other rows");
        }
        add(cells, background, true);
        return this;
    }

    /** Adds a row: its cells (strings, or {@link Cell} for more control) must span every column,
     *  but for those that cells of rows above reach into. */
    public Table addRow(Object... cells) {
        return addRow(Arrays.asList(cells), null);
    }

    public Table addRow(List<?> cells, Color background) {
        add(cells, background, false);
        return this;
    }

    // -- drawing --------------------------------------------------------------------

    /** A cell laid out: where it is, its style and its lines. */
    private record Placed(Cell cell, double x, double width, Font font, double size, double leading,
            List<TextLine> lines) {
    }

    /** What a page shows of a cell: {@code count} lines from {@code first} on, from {@code top} down. */
    private static final class Shown {
        final Placed placed;
        final Row row;
        final Key key;
        final int end; // the row after its last one
        final int first;
        final double top;
        boolean part; // some of it is on another page: its text is aligned to the top
        int count;
        double height;
        String resource;

        Shown(Placed placed, Row row, Key key, int end, int first, double top, boolean part) {
            this.placed = placed;
            this.row = row;
            this.key = key;
            this.end = end;
            this.first = first;
            this.top = top;
            this.part = part;
        }

        int rest() {
            return placed.lines().size() - first;
        }

        List<TextLine> lines() {
            return placed.lines().subList(first, first + count);
        }
    }

    /** A row on a page: its number (-1 for a header), the cells that begin there, and its top. */
    private record Drawn(int number, Row row, List<Shown> cells, double top) {
    }

    private static double contentHeight(Placed p, int lines) {
        if (lines == 0) {
            return 0.0;
        }
        return (p.font().getAscent() - p.font().getDescent()) * p.size() / 1000 + (lines - 1) * p.leading();
    }

    /** The height of a cell that shows so many lines. */
    private double need(Shown shown, int lines) {
        return contentHeight(shown.placed, lines) + 2 * padding;
    }

    /**
     * How many of the lines left in a cell fit between its top and {@code bottom}: the test is the one
     * a whole row passes, so the count agrees with it.
     */
    private int fitting(Shown shown, double bottom) {
        Placed p = shown.placed;
        int left = shown.rest();
        double space = shown.top - bottom - 2 * padding
                - (p.font().getAscent() - p.font().getDescent()) * p.size() / 1000;
        int k = space < 0 ? 0 : Math.min(left, 1 + (int) Math.min(space / p.leading(), left));
        while (k > 0 && !(shown.top - need(shown, k) >= bottom)) {
            k--;
        }
        while (k < left && shown.top - need(shown, k + 1) >= bottom) {
            k++;
        }
        return k;
    }

    /** The height of row {@code number} from {@code y} down: that of its tallest cell, or what the
     *  cells from rows above that end with it still need. */
    private double rowHeight(List<Shown> own, List<Shown> above, int number, double y) {
        double height = 0.0;
        for (Shown shown : own) {
            if (shown.end == number + 1) {
                height = Math.max(height, need(shown, shown.rest()));
            }
        }
        for (Shown shown : above) {
            if (shown.end == number + 1) {
                height = Math.max(height, need(shown, shown.rest()) - (shown.top - y));
            }
        }
        return height;
    }

    /** The header rows or the body rows of the table, laid out as they are needed. */
    private final class Section {
        final List<Row> rows;
        final double x;
        final double[] widths;
        final Map<Key, Integer> done; // lines drawn on earlier pages, of cells that go on
        final Map<Integer, List<Placed>> placed = new HashMap<>();
        // Where the cells begin whose left neighbors are the columns from this one on, in a right-to-left table.
        private final Map<Integer, Double> lefts = new HashMap<>();
        private double[] evenLefts; // the same, if the columns are all as wide

        Section(List<Row> rows, double x, double[] widths, Map<Key, Integer> done) {
            this.rows = rows;
            this.x = x;
            this.widths = widths;
            this.done = done;
        }

        private List<Placed> layout(Row row) {
            List<Placed> placed = new ArrayList<>(row.cells().size());
            double edge = x; // the left edge of a column: that of the last cell, moved on
            int edgeColumn = 0;
            Placed blank = null; // the empty cell before, for the next ones
            double blankInner = 0.0;
            for (int index = 0; index < row.cells().size(); index++) {
                Cell cell = row.cells().get(index);
                int column = row.columns()[index];
                double left;
                if (rtl) {
                    left = left(column + cell.colspan);
                } else {
                    while (edgeColumn < column) {
                        edge += widths[edgeColumn++];
                    }
                    left = edge;
                }
                double width = 0.0;
                for (int i = column; i < column + cell.colspan; i++) {
                    width += widths[i];
                }
                double inner = width - 2 * padding;
                if (inner <= 0) {
                    throw new IllegalArgumentException("a column is too narrow for the padding");
                }
                Font f = cell.font != null ? cell.font : row.header() ? headerFont : font;
                double s = cell.size != null ? cell.size : size;
                double lead = leading != null ? leading : s * 1.2;
                List<TextLine> lines = cell.text.isEmpty() && blank != null && blank.font() == f && blank.size() == s
                        && blankInner == inner && blank.cell().base == cell.base ? blank.lines()
                                : f.wrapLines(cell.text, s, inner, cell.base);
                Placed made = new Placed(cell, left, width, f, s, lead, lines);
                placed.add(made);
                if (cell.text.isEmpty()) {
                    blank = made;
                    blankInner = inner;
                }
            }
            return placed;
        }

        /**
         * The left edge of a cell with the columns from {@code column} on at its left: their widths are
         * added in that order. If all are as wide, that is the edge of the column before, and one width more.
         */
        private double left(int column) {
            if (evenLefts == null) {
                boolean even = true;
                for (double w : widths) {
                    even &= w == widths[0];
                }
                evenLefts = new double[even ? widths.length + 1 : 0];
                double left = x;
                for (int i = widths.length; even && i >= 0; i--) {
                    evenLefts[i] = left;
                    left += i > 0 ? widths[i - 1] : 0.0;
                }
            }
            if (evenLefts.length > 0) {
                return evenLefts[column];
            }
            return lefts.computeIfAbsent(column, from -> {
                double left = x;
                for (int i = from; i < widths.length; i++) {
                    left += widths[i];
                }
                return left;
            });
        }

        List<Placed> layout(int number) {
            List<Placed> found = placed.get(number);
            if (found == null) {
                found = layout(rows.get(number));
                placed.put(number, found);
            }
            return found;
        }

        private Shown shown(Key key, double y) {
            Placed cell = layout(key.row()).get(key.index());
            int end = (int) Math.min((long) key.row() + cell.cell().rowspan, rows.size());
            int first = Math.min(done.getOrDefault(key, 0), cell.lines().size());
            return new Shown(cell, rows.get(key.row()), key, end, first, y, done.containsKey(key));
        }

        /** The cells of a row whose top is at {@code y}. */
        List<Shown> own(int number, double y) {
            List<Shown> found = new ArrayList<>();
            for (int index = 0; index < rows.get(number).cells().size(); index++) {
                found.add(shown(new Key(number, index), y));
            }
            return found;
        }

        /** The cells of rows above that reach into a row, from {@code y} on. */
        List<Shown> above(int number, double y) {
            List<Shown> found = new ArrayList<>();
            for (Key key : rows.get(number).above()) {
                found.add(shown(key, y));
            }
            return found;
        }

        /** Whether a row, and those that cells join to it, fit between {@code y} and {@code bottom}. */
        boolean fits(int number, double y, double bottom) {
            List<Shown> above = above(number, y);
            while (true) {
                List<Shown> own = own(number, y);
                y -= rowHeight(own, above, number, y);
                if (!(y >= bottom)) {
                    return false;
                }
                number++;
                if (number == rows.size() || rows.get(number).above().isEmpty()) {
                    return true;
                }
                above = reaching(above, own, number);
            }
        }
    }

    /** The cells that reach into row {@code number}. */
    private static List<Shown> reaching(List<Shown> above, List<Shown> own, int number) {
        List<Shown> found = new ArrayList<>();
        for (Shown shown : joined(above, own)) {
            if (shown.end > number) {
                found.add(shown);
            }
        }
        return found;
    }

    private static List<Shown> joined(List<Shown> first, List<Shown> second) {
        List<Shown> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    /** Ends the cells that end with a row, whose height is known now; returns those that go on. */
    private static List<Shown> finish(List<Shown> own, List<Shown> above, int number, double y, double height) {
        for (Shown shown : own) {
            if (shown.end == number + 1) {
                shown.count = shown.rest();
                shown.height = height;
            }
        }
        for (Shown shown : above) {
            if (shown.end == number + 1) {
                shown.count = shown.rest();
                shown.height = shown.top - y;
            }
        }
        return reaching(above, own, number + 1);
    }

    /** The lines drawn of the cells that go on in row {@code start}; empty if they are not of this table. */
    private Map<Key, Integer> known(int start, List<TableResult.Done> done) {
        if (done.isEmpty() || start == body.size()) {
            return Map.of();
        }
        Map<Key, Integer> found = new HashMap<>();
        Set<Key> above = new HashSet<>(body.get(start).above());
        int own = 0;
        for (TableResult.Done d : done) {
            Key key = new Key(d.row(), d.index());
            if (d.row() == start ? d.index() >= body.get(start).cells().size() : !above.contains(key)) {
                return Map.of();
            }
            own += d.row() == start ? 1 : 0;
            found.put(key, Math.max(d.lines(), 0));
        }
        return own == 0 || own == body.get(start).cells().size() ? found : Map.of();
    }

    /**
     * Draws the rows that fit; see {@link Page#drawTable}. With {@code nextTop}, the top of the table
     * on the pages to come, a row is split also when it would not fit whole on such a page.
     */
    TableResult draw(Page page, double x, double top, double width, double bottom, int start,
            List<TableResult.Done> given, boolean split, Double nextTop) {
        if (!Double.isFinite(x) || !Double.isFinite(top) || !Double.isFinite(bottom)) {
            throw new IllegalArgumentException("x, top and bottom must be finite numbers");
        }
        positive(width, "width", false);
        if (start < 0 || start > body.size()) {
            throw new IllegalArgumentException("start must be a body row index from 0 to " + body.size());
        }
        Map<Key, Integer> done = known(start, given);
        double total = 0.0;
        for (double w : weights) {
            total += w;
        }
        double[] widths = new double[weights.length];
        for (int i = 0; i < weights.length; i++) {
            widths[i] = width * weights[i] / total;
        }
        double y = top;
        Double fresh = nextTop; // where rows start on a new page
        List<Drawn> drawn = new ArrayList<>();
        Section header = new Section(headers, x, widths, Map.of());
        List<Shown> active = new ArrayList<>(); // cells that reach into the next row
        for (int number = 0; number < headers.size(); number++) {
            List<Shown> own = header.own(number, y);
            double height = rowHeight(own, active, number, y);
            drawn.add(new Drawn(-1, headers.get(number), own, y));
            y -= height;
            active = finish(own, active, number, y, height);
            if (fresh != null) {
                fresh -= height;
            }
        }
        if (y < bottom) {
            return new TableResult(page, start, top, given); // not even the header rows fit
        }
        Section section = new Section(body, x, widths, done);
        if (keptWidths != null && keptX == x && Arrays.equals(keptWidths, widths)) {
            section.placed.putAll(kept);
        }
        int index = start;
        List<Shown> going = new ArrayList<>(); // the cells that go on on another page
        if (start < body.size()) {
            active = section.above(start, y);
        }
        List<Shown> first = active;
        if (work != null && (start > 0 || !done.isEmpty())) { // what is drawn again: the headers, and the cells that go on
            for (Drawn row : drawn) {
                for (Shown shown : row.cells()) {
                    long codes = 0;
                    for (TextLine line : shown.placed.lines()) {
                        codes += line.codes.length;
                    }
                    work.add(100 + 10 * codes);
                }
            }
            work.add(100L * done.size());
        }
        while (index < body.size()) {
            if ((index == start || body.get(index).above().isEmpty()) // rows that cells join stay together,
                    && !section.fits(index, y, bottom) && !split // if they fit on a page
                    && (fresh == null || section.fits(index, fresh, bottom))) {
                break;
            }
            if (work != null) {
                work.add(10L * active.size());
            }
            List<Shown> own = section.own(index, y);
            double height = rowHeight(own, active, index, y);
            if (y - height >= bottom) {
                drawn.add(new Drawn(index, body.get(index), joined(first, own), y));
                first = List.of();
                y -= height;
                active = finish(own, active, index, y, height);
                index++;
                continue;
            }
            if (split || (fresh != null && fresh - height < bottom)) { // draw the lines that fit; the rest goes on
                // Lines of the row's own cells; only of those from above if it has none, or is the first on the page.
                boolean alone = drawn.size() == headers.size() || own.stream().noneMatch(s -> s.rest() > 0);
                boolean any = false;
                for (Shown shown : own) {
                    shown.count = fitting(shown, bottom);
                    any |= shown.count > 0;
                }
                for (Shown shown : active) {
                    shown.count = fitting(shown, bottom);
                    any |= alone && shown.count > fitting(shown, y);
                }
                if (any) {
                    going = joined(active, own);
                    height = 0.0;
                    for (Shown shown : going) {
                        height = Math.max(height, need(shown, shown.count) - (shown.top - y));
                    }
                    drawn.add(new Drawn(index, body.get(index), joined(first, own), y));
                    y -= height;
                    for (Shown shown : active) {
                        shown.height = shown.top - y;
                    }
                    for (Shown shown : own) {
                        shown.height = height;
                    }
                }
            }
            break;
        }
        if (!body.isEmpty() && drawn.size() == headers.size()) {
            return new TableResult(page, start, top, given); // nothing drawn: no room for the next row, or none left
        }
        if (going.isEmpty()) { // the page ends between rows, perhaps inside cells that join them
            going = active;
            for (Shown shown : going) {
                shown.count = fitting(shown, y);
                shown.height = shown.top - y;
            }
        }
        keptX = x;
        keptWidths = widths;
        kept = new HashMap<>();
        List<TableResult.Done> stopped = new ArrayList<>();
        for (Shown shown : going) {
            shown.part = true;
            kept.put(shown.key.row(), section.layout(shown.key.row()));
            stopped.add(new TableResult.Done(shown.key.row(), shown.key.index(), shown.first + shown.count));
        }
        for (Drawn row : drawn) { // every font is checked before anything is drawn
            for (Shown shown : row.cells()) {
                Placed p = shown.placed;
                if (!p.cell().text.isEmpty()) {
                    boolean known = row.number() >= 0 && done.containsKey(shown.key) && notedDocument == page.owner()
                            && noted.contains(shown.key);
                    shown.resource = page.fontResource(p.font(), known ? "" : p.cell().text, shown.lines());
                }
            }
        }
        notedDocument = page.owner();
        noted = new HashSet<>();
        for (Shown shown : going) {
            noted.add(shown.key);
        }
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one element; its header rows on the later pages are artifacts.
        Structure.Element tableElement = null;
        boolean headersContent = true;
        Map<Key, Structure.Element> before = Map.of(); // the elements of cells that go on from an earlier page
        int beforeRow = -1;
        Structure.Element beforeTr = null;
        if (Structure.tagging(page)) {
            if ((start > 0 || !done.isEmpty()) && element != null && elementDocument == page.owner()) {
                tableElement = element;
                headersContent = false;
                if (!done.isEmpty() && goingDocument == page.owner()) {
                    before = this.going;
                    beforeRow = goingRow;
                    beforeTr = goingTr;
                }
            } else {
                tableElement = new Structure.Element("Table", page.owner().tags().current(), null, null);
                element = tableElement;
                elementDocument = page.owner();
            }
        }
        Map<Key, Structure.Element> elements = new HashMap<>();
        Structure.Element stoppedTr = null;
        ContentBuilder c = page.getContent();
        c.saveState();
        for (Drawn row : drawn) {
            boolean content = !row.row().header() || headersContent;
            // A row split between pages is one TR element, its cells one element each.
            Structure.Element tr = null;
            if (tableElement != null && content) {
                tr = beforeTr != null && row.number() == beforeRow ? beforeTr
                        : new Structure.Element("TR", tableElement, null, null);
            }
            drawRow(page, row, tr, tableElement != null && !content, before, elements);
            if (row.number() == index) {
                stoppedTr = tr;
            }
        }
        c.restoreState();
        if (tableElement != null && !going.isEmpty()) {
            goingDocument = page.owner();
            this.going = elements;
            goingRow = index;
            goingTr = stoppedTr;
        }
        return new TableResult(page, index, y, stopped);
    }

    /** Draws the cells that begin in a row on this page. With {@code tr}, the row's element, those
     *  whose elements are in {@code before} go on, and the others get one, which goes into {@code elements}. */
    private void drawRow(Page page, Drawn drawn, Structure.Element tr, boolean repeated,
            Map<Key, Structure.Element> before, Map<Key, Structure.Element> elements) {
        ContentBuilder c = page.getContent();
        double top = drawn.top();
        boolean artifact = repeated && Structure.begin(page, "Artifact");
        List<Color> backgrounds = new ArrayList<>();
        boolean anyBackground = false;
        for (Shown s : drawn.cells()) {
            Color background = s.placed.cell().background != null ? s.placed.cell().background
                    : s.row.background() != null ? s.row.background() : s.row.header() ? headerBackground : null;
            backgrounds.add(background);
            anyBackground |= background != null;
        }
        if (anyBackground) {
            boolean marked = Structure.begin(page, "Artifact");
            for (int i = 0; i < backgrounds.size(); i++) {
                Color background = backgrounds.get(i);
                if (background != null) {
                    Shown s = drawn.cells().get(i);
                    c.setFillRgb(background.red(), background.green(), background.blue())
                            .rectangle(s.placed.x(), top - s.height, s.placed.width(), s.height).fill();
                }
            }
            Structure.end(page, marked);
        }
        for (Shown s : drawn.cells()) {
            Placed p = s.placed;
            List<TextLine> lines = s.lines();
            boolean drawsText = !p.cell().text.isEmpty() && !lines.isEmpty();
            boolean cell = false;
            if (tr != null) {
                Structure.Element made = s.row.header() ? null : before.get(s.key); // the rest of a cell
                if (made == null) {
                    // An empty cell, or one whose lines all go on the next page, has no content here.
                    made = new Structure.Element(s.row.header() ? "TH" : "TD", tr, null,
                            Structure.cellAttributes(s.row.header(), p.cell().colspan, s.end - s.key.row()));
                }
                if (!s.row.header()) {
                    elements.put(s.key, made);
                }
                if (drawsText) {
                    cell = Structure.beginPart(page, made);
                }
            }
            if (!drawsText) {
                continue;
            }
            double content = contentHeight(p, lines.size());
            Page.VAlign v = s.part ? Page.VAlign.TOP : p.cell().valign != null ? p.cell().valign : valign;
            double textTop = switch (v) {
                case TOP -> top - padding;
                case MIDDLE -> top - (s.height - content) / 2;
                case BOTTOM -> top - s.height + padding + content;
            };
            Page.Align a = p.cell().align != null ? p.cell().align : align;
            Color fill = p.cell().color != null ? p.cell().color : color;
            c.setFillRgb(fill.red(), fill.green(), fill.blue());
            c.beginText().setFont(s.resource, p.size());
            double baseline = textTop - p.font().getAscent() * p.size() / 1000;
            for (TextLine line : lines) {
                double lineWidth = line.width * p.size() / 1000;
                double left = switch (a) {
                    case LEFT -> p.x() + padding;
                    case CENTER -> p.x() + (p.width() - lineWidth) / 2;
                    case RIGHT -> p.x() + p.width() - padding - lineWidth;
                };
                if (line.codes.length > 0) {
                    line.show(c.setTextMatrix(1, 0, 0, 1, left, baseline), p.size());
                }
                baseline -= p.leading();
            }
            c.endText();
            Structure.end(page, cell);
        }
        if (borderWidth > 0 && !drawn.cells().isEmpty()) {
            boolean marked = Structure.begin(page, "Artifact");
            c.setLineWidth(borderWidth).setStrokeRgb(borderColor.red(), borderColor.green(), borderColor.blue());
            for (Shown s : drawn.cells()) {
                c.rectangle(s.placed.x(), top - s.height, s.placed.width(), s.height);
            }
            c.stroke();
            Structure.end(page, marked);
        }
        Structure.end(page, artifact);
    }
}
