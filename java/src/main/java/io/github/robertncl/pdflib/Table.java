package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A table to draw with {@link Page#drawTable} or {@link Document#addTable}: rows of cells with
 * wrapped text, across as many pages as they need.
 *
 * <p>The columns have relative widths ({@code new Table(1, 2, 1)} makes the middle one twice as
 * wide). A cell may span several columns. Header rows are drawn again at the top of every page the
 * table continues on. Each row is as tall as its tallest cell. A row that does not fit on a page is
 * split between lines of its cells' text, when the caller asks for that: each part shows the lines
 * of each cell that fit, aligned to the top, and the rest goes on the next page.
 * The setters give the style of every cell, unless a row or cell says otherwise: header rows use
 * the header font and background. Setters return this table, so calls can be chained.
 */
public final class Table {

    private record Row(List<Cell> cells, Color background, boolean header) {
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
    private final List<Row> rows = new ArrayList<>();
    private PageOwner elementDocument; // with element: the Table element, when drawn in a tagged document
    private Structure.Element element;
    // A row split between pages, when tagged: its document, body row index, TR element and cells.
    private PageOwner splitDocument;
    private int splitRow;
    private Structure.Element splitTr;
    private List<Structure.Element> splitCells;
    // The layout of the row split last, so that a very tall row is wrapped once, not again on every
    // page it goes on.
    private Row splitLayoutRow;
    private double splitLayoutX;
    private double[] splitLayoutWidths;
    private Laid splitLayout;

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
        return (int) rows.stream().filter(Row::header).count();
    }

    public int getBodyRows() {
        return (int) rows.stream().filter(r -> !r.header()).count();
    }

    private void add(List<?> cells, Color background, boolean header) {
        List<Cell> row = new ArrayList<>();
        int spans = 0;
        for (Object c : cells) {
            Cell cell = c instanceof Cell given ? given : new Cell(String.valueOf(c));
            row.add(cell);
            spans += cell.colspan;
        }
        if (spans != weights.length) {
            throw new IllegalArgumentException("the row's cells span " + spans + " columns; the table has "
                    + weights.length);
        }
        rows.add(new Row(row, background, header));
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

    /** Adds a row: its cells (strings, or {@link Cell} for more control) must span every column. */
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
            List<TextLine> lines, double contentHeight, boolean split) {
    }

    /** Laid-out cells of a row, or of part of one: {@code number} is the body row index (-1 for a
     *  header) and {@code before} the lines of each cell drawn on earlier pages, or null. */
    private record Laid(List<Placed> cells, double height, Row row, int number, int[] before) {
    }

    private static double contentHeight(Font font, double size, double leading, int lines) {
        if (lines == 0) {
            return 0.0;
        }
        return (font.getAscent() - font.getDescent()) * size / 1000 + (lines - 1) * leading;
    }

    /** The height of a part of a row that shows {@code counts[i]} lines of each cell. */
    private double partHeight(Laid full, int[] counts) {
        double height = 0.0;
        for (int i = 0; i < counts.length; i++) {
            Placed p = full.cells().get(i);
            height = Math.max(height, contentHeight(p.font(), p.size(), p.leading(), counts[i]) + 2 * padding);
        }
        return height;
    }

    /** The lines {@code starts[i]} to {@code starts[i] + counts[i]} of each cell, and the height they need. */
    private Laid part(Laid full, int[] starts, int[] counts, int number, int[] before) {
        List<Placed> cells = new ArrayList<>();
        for (int i = 0; i < full.cells().size(); i++) {
            Placed p = full.cells().get(i);
            List<TextLine> lines = p.lines().subList(starts[i], starts[i] + counts[i]);
            double content = contentHeight(p.font(), p.size(), p.leading(), lines.size());
            cells.add(new Placed(p.cell(), p.x(), p.width(), p.font(), p.size(), p.leading(), lines, content, true));
        }
        return new Laid(cells, partHeight(full, counts), full.row(), number, before);
    }

    /**
     * How many of the lines left in each cell, from {@code starts}, fit between {@code y} and
     * {@code bottom}: the test is the one a whole row passes, so the counts agree with it.
     */
    private int[] fitting(Laid full, int[] starts, double y, double bottom) {
        int[] counts = new int[starts.length];
        for (int i = 0; i < starts.length; i++) {
            Placed p = full.cells().get(i);
            int left = p.lines().size() - starts[i];
            double space = y - bottom - 2 * padding - (p.font().getAscent() - p.font().getDescent()) * p.size() / 1000;
            int k = space < 0 ? 0 : Math.min(left, 1 + (int) Math.min(space / p.leading(), left));
            while (k > 0 && !fits(p, k, y, bottom)) {
                k--;
            }
            while (k < left && fits(p, k + 1, y, bottom)) {
                k++;
            }
            counts[i] = k;
        }
        return counts;
    }

    private boolean fits(Placed p, int lines, double y, double bottom) {
        return y - (contentHeight(p.font(), p.size(), p.leading(), lines) + 2 * padding) >= bottom;
    }

    private Laid layout(Row row, double x, double[] widths) {
        List<Placed> placed = new ArrayList<>();
        double height = 0.0;
        int column = 0;
        for (Cell cell : row.cells()) {
            double left = x;
            int before = rtl ? column + cell.colspan : 0;
            for (int i = before; i < (rtl ? widths.length : column); i++) {
                left += widths[i];
            }
            double width = 0.0;
            for (int i = column; i < column + cell.colspan; i++) {
                width += widths[i];
            }
            column += cell.colspan;
            double inner = width - 2 * padding;
            if (inner <= 0) {
                throw new IllegalArgumentException("a column is too narrow for the padding");
            }
            Font f = cell.font != null ? cell.font : row.header() ? headerFont : font;
            double s = cell.size != null ? cell.size : size;
            double lead = leading != null ? leading : s * 1.2;
            List<TextLine> lines = f.wrapLines(cell.text, s, inner, cell.base);
            double content = contentHeight(f, s, lead, lines.size());
            placed.add(new Placed(cell, left, width, f, s, lead, lines, content, false));
            height = Math.max(height, content + 2 * padding);
        }
        return new Laid(placed, height, row, -1, null);
    }

    /**
     * Draws the rows that fit; see {@link Page#drawTable}. With {@code nextTop}, the top of the table
     * on the pages to come, a row is split also when it would not fit whole on such a page.
     */
    TableResult draw(Page page, double x, double top, double width, double bottom, int start, int[] done,
            boolean split, Double nextTop) {
        if (!Double.isFinite(x) || !Double.isFinite(top) || !Double.isFinite(bottom)) {
            throw new IllegalArgumentException("x, top and bottom must be finite numbers");
        }
        positive(width, "width", false);
        List<Row> body = rows.stream().filter(r -> !r.header()).toList();
        if (start < 0 || start > body.size()) {
            throw new IllegalArgumentException("start must be a body row index from 0 to " + body.size());
        }
        if (done != null && (start == body.size() || done.length != body.get(start).cells().size())) {
            done = null; // not from this table: start the row from its beginning
        }
        double total = 0.0;
        for (double w : weights) {
            total += w;
        }
        double[] widths = new double[weights.length];
        for (int i = 0; i < weights.length; i++) {
            widths[i] = width * weights[i] / total;
        }
        List<Laid> headers = new ArrayList<>();
        double y = top;
        Double fresh = nextTop; // where rows start on a new page
        for (Row row : rows) {
            if (row.header()) {
                Laid laid = layout(row, x, widths);
                headers.add(laid);
                y -= laid.height();
                if (fresh != null) {
                    fresh -= laid.height();
                }
            }
        }
        if (y < bottom) {
            return new TableResult(page, start, top, done); // not even the header rows fit
        }
        List<Laid> drawn = new ArrayList<>();
        int index = start;
        int[] stopped = null; // lines of each cell drawn, if the last row drawn was split
        while (index < body.size()) {
            int[] before = index == start ? done : null;
            Laid full = before != null && splitLayout != null && splitLayoutRow == body.get(index) && splitLayoutX == x
                    && Arrays.equals(splitLayoutWidths, widths) ? splitLayout : layout(body.get(index), x, widths);
            int[] starts = new int[full.cells().size()];
            Laid laid = new Laid(full.cells(), full.height(), full.row(), index, null);
            if (before != null) { // the rest of a row split on an earlier page
                int[] counts = new int[starts.length];
                for (int i = 0; i < starts.length; i++) {
                    int lines = full.cells().get(i).lines().size();
                    starts[i] = Math.min(Math.max(before[i], 0), lines);
                    counts[i] = lines - starts[i];
                }
                laid = part(full, starts, counts, index, before);
            }
            if (y - laid.height() >= bottom) {
                drawn.add(laid);
                y -= laid.height();
                index++;
                continue;
            }
            if (split || (fresh != null && fresh - laid.height() < bottom)) { // draw the lines that fit; the rest goes on
                int[] counts = fitting(full, starts, y, bottom);
                if (Arrays.stream(counts).anyMatch(c -> c > 0)) {
                    Laid part = part(full, starts, counts, index, before);
                    drawn.add(part);
                    y -= part.height();
                    stopped = new int[counts.length];
                    for (int i = 0; i < counts.length; i++) {
                        stopped[i] = starts[i] + counts[i];
                    }
                    splitLayoutRow = body.get(index);
                    splitLayoutX = x;
                    splitLayoutWidths = widths;
                    splitLayout = full;
                }
            }
            break;
        }
        if (!body.isEmpty() && drawn.isEmpty()) {
            return new TableResult(page, start, top, done); // nothing drawn: no room for the next row, or none left
        }
        List<Laid> all = new ArrayList<>(headers);
        all.addAll(drawn);
        Map<Placed, String> resources = new IdentityHashMap<>(); // every font is checked before anything is drawn
        for (Laid laid : all) {
            for (Placed p : laid.cells()) {
                if (!p.cell().text.isEmpty()) {
                    resources.put(p, page.fontResource(p.font(), p.cell().text, p.lines()));
                }
            }
        }
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one element; its header rows on the later pages are artifacts.
        Structure.Element tableElement = null;
        boolean headersContent = true;
        if (Structure.tagging(page)) {
            if ((start > 0 || done != null) && element != null && elementDocument == page.owner()) {
                tableElement = element;
                headersContent = false;
            } else {
                tableElement = new Structure.Element("Table", page.owner().tags().current(), null, null);
                element = tableElement;
                elementDocument = page.owner();
            }
        }
        ContentBuilder c = page.getContent();
        c.saveState();
        y = top;
        for (Laid laid : all) {
            // A row split between pages is one TR element, its cells one element each.
            boolean goOn = tableElement != null && laid.before() != null && splitTr != null
                    && splitDocument == page.owner() && splitRow == laid.number();
            Tagged tagged = drawRow(page, laid, y, resources, tableElement,
                    !laid.row().header() || headersContent, goOn ? splitTr : null, goOn ? splitCells : null);
            if (tableElement != null && stopped != null && laid.number() == index) {
                splitDocument = page.owner();
                splitRow = index;
                splitTr = tagged.tr();
                splitCells = tagged.cells();
            }
            y -= laid.height();
        }
        c.restoreState();
        return new TableResult(page, index, y, stopped);
    }

    /** A row's TR element and its cells' elements, when tagged. */
    private record Tagged(Structure.Element tr, List<Structure.Element> cells) {
    }

    /**
     * Draws one row, or part of one, and returns its elements. {@code goOnTr} and {@code goOnCells}
     * are those of the row's part on an earlier page, to go on with.
     */
    private Tagged drawRow(Page page, Laid laid, double top, Map<Placed, String> resources,
            Structure.Element tableElement, boolean isContent, Structure.Element goOnTr,
            List<Structure.Element> goOnCells) {
        ContentBuilder c = page.getContent();
        double height = laid.height();
        Row row = laid.row();
        Structure.Element tr = null;
        List<Structure.Element> cells = new ArrayList<>();
        boolean artifact = false;
        if (tableElement != null) {
            if (isContent) {
                tr = goOnTr != null ? goOnTr : new Structure.Element("TR", tableElement, null, null);
            } else {
                artifact = Structure.begin(page, "Artifact");
            }
        }
        List<Color> backgrounds = new ArrayList<>();
        boolean anyBackground = false;
        for (Placed p : laid.cells()) {
            Color background = p.cell().background != null ? p.cell().background
                    : row.background() != null ? row.background() : row.header() ? headerBackground : null;
            backgrounds.add(background);
            anyBackground |= background != null;
        }
        if (anyBackground) {
            boolean marked = Structure.begin(page, "Artifact");
            for (int i = 0; i < backgrounds.size(); i++) {
                Color background = backgrounds.get(i);
                if (background != null) {
                    Placed p = laid.cells().get(i);
                    c.setFillRgb(background.red(), background.green(), background.blue())
                            .rectangle(p.x(), top - height, p.width(), height).fill();
                }
            }
            Structure.end(page, marked);
        }
        for (int i = 0; i < laid.cells().size(); i++) {
            Placed p = laid.cells().get(i);
            boolean drawsText = !p.cell().text.isEmpty() && !p.lines().isEmpty();
            boolean cell = false;
            if (tr != null) {
                if (goOnCells != null) { // the rest of a split row: its cells go on
                    Structure.Element made = goOnCells.get(i);
                    cells.add(made);
                    if (made != null && drawsText) {
                        cell = Structure.beginPart(page, made);
                    }
                } else {
                    Map<String, Object> attributes = Structure.cellAttributes(row.header(), p.cell().colspan);
                    // An empty cell, or one whose lines all go on the next page, has no content here.
                    Structure.Element made = new Structure.Element(row.header() ? "TH" : "TD", tr, null, attributes);
                    cells.add(made);
                    if (drawsText) {
                        cell = Structure.beginPart(page, made);
                    }
                }
            }
            if (!drawsText) {
                continue;
            }
            Page.VAlign v = p.split() ? Page.VAlign.TOP : p.cell().valign != null ? p.cell().valign : valign;
            double textTop = switch (v) {
                case TOP -> top - padding;
                case MIDDLE -> top - (height - p.contentHeight()) / 2;
                case BOTTOM -> top - height + padding + p.contentHeight();
            };
            Page.Align a = p.cell().align != null ? p.cell().align : align;
            Color fill = p.cell().color != null ? p.cell().color : color;
            c.setFillRgb(fill.red(), fill.green(), fill.blue());
            c.beginText().setFont(resources.get(p), p.size());
            double baseline = textTop - p.font().getAscent() * p.size() / 1000;
            for (TextLine line : p.lines()) {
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
        if (borderWidth > 0) {
            boolean marked = Structure.begin(page, "Artifact");
            c.setLineWidth(borderWidth).setStrokeRgb(borderColor.red(), borderColor.green(), borderColor.blue());
            for (Placed p : laid.cells()) {
                c.rectangle(p.x(), top - height, p.width(), height);
            }
            c.stroke();
            Structure.end(page, marked);
        }
        Structure.end(page, artifact);
        return new Tagged(tr, cells);
    }
}
