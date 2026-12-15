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
 * table continues on. Each row is as tall as its tallest cell; a row is never split between pages.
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
    private final List<Row> rows = new ArrayList<>();
    private Document elementDocument; // with element: the Table element, when drawn in a tagged document
    private Structure.Element element;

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
            List<byte[]> lines, double contentHeight) {
    }

    private record Laid(List<Placed> cells, double height, Row row) {
    }

    private Laid layout(Row row, double x, double[] widths) {
        List<Placed> placed = new ArrayList<>();
        double height = 0.0;
        int column = 0;
        for (Cell cell : row.cells()) {
            double left = x;
            for (int i = 0; i < column; i++) {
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
            List<byte[]> lines = f.wrap(cell.text, s, inner);
            double content = (f.getAscent() - f.getDescent()) * s / 1000 + (lines.size() - 1) * lead;
            placed.add(new Placed(cell, left, width, f, s, lead, lines, content));
            height = Math.max(height, content + 2 * padding);
        }
        return new Laid(placed, height, row);
    }

    TableResult draw(Page page, double x, double top, double width, double bottom, int start) {
        if (!Double.isFinite(x) || !Double.isFinite(top) || !Double.isFinite(bottom)) {
            throw new IllegalArgumentException("x, top and bottom must be finite numbers");
        }
        positive(width, "width", false);
        List<Row> body = rows.stream().filter(r -> !r.header()).toList();
        if (start < 0 || start > body.size()) {
            throw new IllegalArgumentException("start must be a body row index from 0 to " + body.size());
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
        for (Row row : rows) {
            if (row.header()) {
                Laid laid = layout(row, x, widths);
                headers.add(laid);
                y -= laid.height();
            }
        }
        if (y < bottom) {
            return new TableResult(page, start, top); // not even the header rows fit
        }
        List<Laid> drawn = new ArrayList<>();
        int index = start;
        while (index < body.size()) {
            Laid laid = layout(body.get(index), x, widths);
            if (y - laid.height() < bottom) {
                break;
            }
            drawn.add(laid);
            y -= laid.height();
            index++;
        }
        if (!body.isEmpty() && drawn.isEmpty()) {
            return new TableResult(page, start, top); // nothing drawn: no room for the next row, or none left
        }
        List<Laid> all = new ArrayList<>(headers);
        all.addAll(drawn);
        Map<Placed, String> resources = new IdentityHashMap<>(); // every font is checked before anything is drawn
        for (Laid laid : all) {
            for (Placed p : laid.cells()) {
                if (!p.cell().text.isEmpty()) {
                    resources.put(p, page.fontResource(p.font(), p.cell().text));
                }
            }
        }
        // In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
        // drawn on several pages is one element; its header rows on the later pages are artifacts.
        Structure.Element tableElement = null;
        boolean headersContent = true;
        if (Structure.tagging(page)) {
            if (start > 0 && element != null && elementDocument == page.getDocument()) {
                tableElement = element;
                headersContent = false;
            } else {
                tableElement = new Structure.Element("Table", page.getDocument().currentGroup(), null, null);
                element = tableElement;
                elementDocument = page.getDocument();
            }
        }
        ContentBuilder c = page.getContent();
        c.saveState();
        y = top;
        for (Laid laid : all) {
            drawRow(page, laid, y, resources, tableElement, !laid.row().header() || headersContent);
            y -= laid.height();
        }
        c.restoreState();
        return new TableResult(page, index, y);
    }

    private void drawRow(Page page, Laid laid, double top, Map<Placed, String> resources,
            Structure.Element tableElement, boolean isContent) {
        ContentBuilder c = page.getContent();
        double height = laid.height();
        Row row = laid.row();
        Structure.Element tr = null;
        boolean artifact = false;
        if (tableElement != null) {
            if (isContent) {
                tr = new Structure.Element("TR", tableElement, null, null);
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
        for (Placed p : laid.cells()) {
            boolean cell = false;
            if (tr != null) {
                Map<String, Object> attributes = Structure.cellAttributes(row.header(), p.cell().colspan);
                String tag = row.header() ? "TH" : "TD";
                if (p.cell().text.isEmpty()) {
                    new Structure.Element(tag, tr, null, attributes);
                    continue;
                }
                cell = Structure.begin(page, tag, null, attributes, tr);
            }
            if (p.cell().text.isEmpty()) {
                continue;
            }
            Page.VAlign v = p.cell().valign != null ? p.cell().valign : valign;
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
            for (byte[] codes : p.lines()) {
                double lineWidth = p.font().codeWidth(codes) * p.size() / 1000;
                double left = switch (a) {
                    case LEFT -> p.x() + padding;
                    case CENTER -> p.x() + (p.width() - lineWidth) / 2;
                    case RIGHT -> p.x() + p.width() - padding - lineWidth;
                };
                if (codes.length > 0) {
                    c.setTextMatrix(1, 0, 0, 1, left, baseline).showKerned(p.font().kerned(codes));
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
    }
}
