"""Tables: rows of cells with wrapped text, drawn on pages, across as many
pages as they need.

A table has columns of relative widths and rows of cells. A cell holds text,
wrapped to its width, and may span several columns. Header rows are drawn
again at the top of every page the table continues on. Each row is as tall as
its tallest cell. A row that does not fit on a page is split between lines of
its cells' text, when the caller asks for that: each part shows the lines of
each cell that fit, aligned to the top, and the rest goes on the next page.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field, replace
from typing import TYPE_CHECKING, Sequence

from .fonts import StandardFont
from ._shaping import TextLine
from .structure import _Element, begin, begin_part, end, marked, tagging
from .truetype import TrueTypeFont

if TYPE_CHECKING:
    from .document import Page

Color = tuple[float, float, float]
_ALIGNS = ("left", "center", "right")
_VALIGNS = ("top", "middle", "bottom")


def _color(color: Sequence[float] | None, name: str) -> Color | None:
    if color is None:
        return None
    if len(color) != 3 or not all(isinstance(v, (int, float)) and 0 <= v <= 1 for v in color):
        raise ValueError(f"{name} is three numbers from 0 to 1")
    return float(color[0]), float(color[1]), float(color[2])


def _positive(value: float, name: str, zero: bool = False) -> float:
    if not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0 or (value == 0 and not zero):
        raise ValueError(f"{name} must be a {'non-negative' if zero else 'positive'} finite number")
    return float(value)


class Cell:
    """A cell of a :class:`Table`: its text, the columns it spans, and its own
    style, where it differs from the row's and the table's (None means: as
    the table says)."""

    def __init__(self, text: str = "", *, colspan: int = 1, font: str | TrueTypeFont | None = None,
                 size: float | None = None, color: Color | None = None, background: Color | None = None,
                 align: str | None = None, valign: str | None = None) -> None:
        if not isinstance(text, str):
            raise TypeError("a cell's text is a string")
        if not isinstance(colspan, int) or colspan < 1:
            raise ValueError("colspan is a positive whole number")
        if align is not None and align not in _ALIGNS:
            raise ValueError(f"align must be left, center or right, got {align!r}")
        if valign is not None and valign not in _VALIGNS:
            raise ValueError(f"valign must be top, middle or bottom, got {valign!r}")
        self.text = text
        self.colspan = colspan
        self.font = _check_font(font) if font is not None else None
        self.size = _positive(size, "size") if size is not None else None
        self.color = _color(color, "color")
        self.background = _color(background, "background")
        self.align = align
        self.valign = valign
        self._base = -1  # the direction of its text, as for _shaping.Paragraph


def _check_font(font: str | StandardFont | TrueTypeFont) -> StandardFont | TrueTypeFont:
    from .document import _font

    return _font(font)


@dataclass
class _Row:
    cells: list[Cell]
    background: Color | None
    header: bool


@dataclass(frozen=True)
class TableResult:
    """Where drawing a table stopped: the page it ended on, the index of the
    first body row not drawn yet, or not drawn whole (the number of body rows
    when all are), and the y coordinate of the table's bottom edge on that
    page. Pass it as ``start`` to :meth:`Page.draw_table` to go on from there,
    with the rest of a row that was split."""

    page: "Page"
    next_row: int
    bottom: float
    # For a row split between pages: how many lines of each of its cells are drawn.
    _lines: tuple[int, ...] | None = field(default=None, repr=False, compare=False)

    @property
    def split(self) -> bool:
        """Whether the row ``next_row`` was split: part of it is drawn."""
        return self._lines is not None


class Table:
    """A table to draw with :meth:`Page.draw_table` or :meth:`Document.add_table`.

    ``columns`` is the number of columns, all as wide, or their relative
    widths (``[1, 2, 1]`` makes the middle one twice as wide). The other
    arguments are the style of every cell, unless a row or cell says
    otherwise: header rows use ``header_font`` and ``header_background``.
    ``leading`` (the distance between baselines) defaults to 1.2 times the
    size; ``border_width`` 0 draws no borders. With ``rtl``, the first column is
    the rightmost one.
    """

    def __init__(self, columns: int | Sequence[float], *, font: str | TrueTypeFont = "Helvetica",
                 size: float = 10, color: Color = (0, 0, 0), padding: float = 4, leading: float | None = None,
                 border_width: float = 0.5, border_color: Color = (0, 0, 0),
                 header_font: str | TrueTypeFont = "Helvetica-Bold", header_background: Color | None = (0.9, 0.9, 0.9),
                 align: str = "left", valign: str = "top", rtl: bool = False) -> None:
        if isinstance(columns, int):
            if columns < 1:
                raise ValueError("a table needs at least one column")
            weights = [1.0] * columns
        else:
            weights = [_positive(w, "a column width") for w in columns]
            if not weights:
                raise ValueError("a table needs at least one column")
        if align not in _ALIGNS:
            raise ValueError(f"align must be left, center or right, got {align!r}")
        if valign not in _VALIGNS:
            raise ValueError(f"valign must be top, middle or bottom, got {valign!r}")
        self.weights = weights
        self.font = _check_font(font)
        self.size = _positive(size, "size")
        self.color = _color(color, "color")
        self.padding = _positive(padding, "padding", zero=True)
        self.leading = _positive(leading, "leading") if leading is not None else None
        self.border_width = _positive(border_width, "border_width", zero=True)
        self.border_color = _color(border_color, "border_color")
        self.header_font = _check_font(header_font)
        self.header_background = _color(header_background, "header_background")
        self.align = align
        self.valign = valign
        self.rtl = bool(rtl)
        self._rows: list[_Row] = []
        self._element: tuple[object, _Element] | None = None  # (document, Table element) when tagged
        # A row split between pages, when tagged: (document, body row index, TR element, cell elements).
        self._split: tuple[object, int, _Element, list[_Element | None]] | None = None
        # The layout of the row split last: (row, x, widths, cells), so that a very tall row is
        # wrapped once, not again on every page it goes on.
        self._split_layout: tuple[_Row, float, list[float], list[_Placed]] | None = None

    @property
    def header_rows(self) -> int:
        return sum(1 for r in self._rows if r.header)

    @property
    def body_rows(self) -> int:
        return sum(1 for r in self._rows if not r.header)

    def _add(self, cells: Sequence[str | Cell], background: Color | None, header: bool) -> None:
        row = [c if isinstance(c, Cell) else Cell(c) for c in cells]
        spans = sum(c.colspan for c in row)
        if spans != len(self.weights):
            raise ValueError(f"the row's cells span {spans} columns; the table has {len(self.weights)}")
        self._rows.append(_Row(row, _color(background, "background"), header))

    def add_header_row(self, cells: Sequence[str | Cell], background: Color | None = None) -> None:
        """Add a row drawn at the top of the table on every page. Header rows
        come before the other rows."""
        if self.body_rows:
            raise ValueError("header rows come before the other rows")
        self._add(cells, background, True)

    def add_row(self, cells: Sequence[str | Cell], background: Color | None = None) -> None:
        """Add a row: its cells (text, or :class:`Cell` for more control) must
        span every column."""
        self._add(cells, background, False)


@dataclass
class _Placed:
    """A cell laid out: where it is, its style and its lines."""

    cell: Cell
    x: float
    width: float
    font: StandardFont | TrueTypeFont
    size: float
    leading: float
    lines: list[TextLine]
    content_height: float
    resource: str = ""
    split: bool = False  # part of a split row: aligned to the top


def _content_height(font: StandardFont | TrueTypeFont, size: float, leading: float, lines: int) -> float:
    if lines == 0:
        return 0.0
    return (font.ascent - font.descent) * size / 1000 + (lines - 1) * leading


def _part_height(table: Table, placed: list[_Placed], counts: list[int]) -> float:
    """The height of a part of a row that shows ``counts[i]`` lines of each cell."""
    height = 0.0
    for p, count in zip(placed, counts):
        height = max(height, _content_height(p.font, p.size, p.leading, count) + 2 * table.padding)
    return height


def _part(table: Table, placed: list[_Placed], starts: list[int], counts: list[int]) -> tuple[list[_Placed], float]:
    """The lines ``starts[i]`` to ``starts[i] + counts[i]`` of each cell, and the height they need."""
    part = []
    for p, start, count in zip(placed, starts, counts):
        lines = p.lines[start:start + count]
        part.append(replace(p, lines=lines, content_height=_content_height(p.font, p.size, p.leading, len(lines)),
                            split=True))
    return part, _part_height(table, placed, counts)


def _fitting(table: Table, placed: list[_Placed], starts: list[int], y: float, bottom: float) -> list[int]:
    """How many of the lines left in each cell, from ``starts``, fit between ``y`` and ``bottom``:
    the test is the one a whole row passes, so the counts agree with it."""
    counts = []
    for p, start in zip(placed, starts):
        left = len(p.lines) - start

        def fits(k: int) -> bool:
            return y - (_content_height(p.font, p.size, p.leading, k) + 2 * table.padding) >= bottom

        space = y - bottom - 2 * table.padding - (p.font.ascent - p.font.descent) * p.size / 1000
        k = 0 if space < 0 else min(left, 1 + int(min(space / p.leading, left)))
        while k > 0 and not fits(k):
            k -= 1
        while k < left and fits(k + 1):
            k += 1
        counts.append(k)
    return counts


def _layout(table: Table, row: _Row, x: float, widths: list[float]) -> tuple[list[_Placed], float]:
    from .document import wrap_lines

    placed = []
    height = 0.0
    column = 0
    for cell in row.cells:
        left = x
        for w in widths[column + cell.colspan:] if table.rtl else widths[:column]:
            left += w
        width = 0.0
        for w in widths[column:column + cell.colspan]:
            width += w
        column += cell.colspan
        inner = width - 2 * table.padding
        if inner <= 0:
            raise ValueError("a column is too narrow for the padding")
        font = cell.font or (table.header_font if row.header else table.font)
        size = cell.size or table.size
        leading = table.leading if table.leading is not None else size * 1.2
        lines = wrap_lines(font, cell.text, size, inner, cell._base)
        content = _content_height(font, size, leading, len(lines))
        placed.append(_Placed(cell, left, width, font, size, leading, lines, content))
        height = max(height, content + 2 * table.padding)
    return placed, height


def draw_table(page: "Page", table: Table, x: float, top: float, width: float, bottom: float,
               start: "int | TableResult", split: bool = False, next_top: float | None = None) -> TableResult:
    """Draws the rows that fit; see :meth:`Page.draw_table`. With ``next_top``, the top of the
    table on the pages to come, a row is split also when it would not fit whole on such a page."""
    for value, name in ((x, "x"), (top, "top"), (bottom, "bottom")):
        if not isinstance(value, (int, float)) or not math.isfinite(value):
            raise ValueError(f"{name} must be a finite number")
    _positive(width, "width")
    body = [r for r in table._rows if not r.header]
    done: tuple[int, ...] | None = None  # lines of each cell drawn already, if the first row was split
    if isinstance(start, TableResult):
        start, done = start.next_row, start._lines
    if not isinstance(start, int) or isinstance(start, bool) or not 0 <= start <= len(body):
        raise ValueError(f"start must be a body row index from 0 to {len(body)}")
    if done is not None and (start == len(body) or len(done) != len(body[start].cells)):
        done = None  # not from this table: start the row from its beginning
    total = 0.0
    for w in table.weights:
        total += w
    widths = [width * w / total for w in table.weights]
    headers = [_layout(table, r, x, widths) + (r,) for r in table._rows if r.header]
    y = top
    fresh = next_top  # where rows start on a new page
    for _, height, _ in headers:
        y -= height
        if fresh is not None:
            fresh -= height
    if y < bottom:
        return TableResult(page, start, top, done)  # not even the header rows fit
    rows = []  # (cells, height, row, body index, lines drawn before this part or None)
    index = start
    stopped: tuple[int, ...] | None = None  # lines of each cell drawn, if the last row drawn was split
    while index < len(body):
        before = done if index == start else None
        cached = table._split_layout
        if before is not None and cached is not None and cached[0] is body[index] and cached[1] == x \
                and cached[2] == widths:
            full, height = cached[3], 0.0  # the height of the rest is worked out below
        else:
            full, height = _layout(table, body[index], x, widths)
        placed = full
        starts = [0] * len(full)
        if before is not None:  # the rest of a row split on an earlier page
            starts = [min(d, len(p.lines)) for d, p in zip(before, full)]
            rest = [len(p.lines) - s for p, s in zip(full, starts)]
            height = _part_height(table, full, rest)
            if y - height >= bottom:
                placed, height = _part(table, full, starts, rest)
        if y - height >= bottom:
            rows.append((placed, height, body[index], index, before))
            y -= height
            index += 1
            continue
        if split or (fresh is not None and fresh - height < bottom):  # draw the lines that fit; the rest goes on
            counts = _fitting(table, full, starts, y, bottom)
            if any(counts):
                part, height = _part(table, full, starts, counts)
                rows.append((part, height, body[index], index, before))
                y -= height
                stopped = tuple(s + c for s, c in zip(starts, counts))
                table._split_layout = (body[index], x, widths, full)
        break
    if body and not rows:
        return TableResult(page, start, top, done)  # nothing drawn: no room for the next row, or none left
    drawn = [(placed, height, row, None, None) for placed, height, row in headers] + rows
    for placed, _, _, _, _ in drawn:  # every font is checked before anything is drawn
        for p in placed:
            if p.cell.text:
                p.resource = page._use_font(p.font, p.cell.text, p.lines)
    # In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
    # drawn on several pages is one element; its header rows on the later pages are artifacts.
    element = None
    headers_content = True
    if tagging(page):
        if (start > 0 or done is not None) and table._element is not None and table._element[0] is page.document:
            element = table._element[1]
            headers_content = False
        else:
            element = _Element("Table", page.document._current_group())
            table._element = (page.document, element)
    c = page.content
    c.save_state()
    y = top
    for placed, height, row, number, before in drawn:
        # A row split between pages is one TR element, its cells one element each.
        elements = None
        if element is not None and before is not None and table._split is not None:
            document, split_row, tr, cells = table._split
            if document is page.document and split_row == number:
                elements = (tr, cells)
        made = _draw_row(page, table, row, placed, y, height, element, not row.header or headers_content, elements)
        if element is not None and number is not None and stopped is not None and number == index:
            table._split = (page.document, number, *made)
        y -= height
    c.restore_state()
    return TableResult(page, index, y, stopped)


def _draw_row(page: "Page", table: Table, row: _Row, placed: list[_Placed], top: float, height: float,
              element: _Element | None, content: bool,
              elements: tuple[_Element, list[_Element | None]] | None = None) -> tuple[_Element | None, list[_Element | None]]:
    """Draws one row, or part of one; returns its TR element and its cells' elements, if tagged.
    ``elements`` are those of the row's part on an earlier page, to go on with."""
    c = page.content
    tr = None
    cells: list[_Element | None] = []
    artifact: _Element | None | bool = False
    if element is not None:
        if content:
            tr = elements[0] if elements is not None else _Element("TR", element)
        else:
            artifact = begin(page, "Artifact")
    backgrounds = [(p, p.cell.background or row.background or (table.header_background if row.header else None))
                   for p in placed]
    if any(b is not None for _, b in backgrounds):
        with marked(page, "Artifact"):
            for p, background in backgrounds:
                if background is not None:
                    c.set_fill_rgb(*background).rectangle(p.x, top - height, p.width, height).fill()
    for i, p in enumerate(placed):
        cell: _Element | None | bool = False  # marked content opened for the cell
        if tr is not None:
            if elements is not None:  # the rest of a split row: its cells go on
                made = elements[1][i]
                cells.append(made)
                if made is not None and p.cell.text and p.lines:
                    cell = made if begin_part(page, made) else False
            else:
                attributes: dict = {"O": "Table"}
                if row.header:
                    attributes["Scope"] = "Column"
                if p.cell.colspan > 1:
                    attributes["ColSpan"] = p.cell.colspan
                tag = "TH" if row.header else "TD"
                if p.cell.text and p.lines:
                    cell = begin(page, tag, attributes=attributes, parent=tr)
                    cells.append(cell if isinstance(cell, _Element) else None)
                else:  # an empty cell, or one whose lines all go on the next page
                    cells.append(_Element(tag, tr, attributes=attributes))
        if not p.cell.text or not p.lines:
            continue
        valign = "top" if p.split else p.cell.valign or table.valign
        if valign == "top":
            text_top = top - table.padding
        elif valign == "middle":
            text_top = top - (height - p.content_height) / 2
        else:
            text_top = top - height + table.padding + p.content_height
        align = p.cell.align or table.align
        c.set_fill_rgb(*(p.cell.color or table.color))  # type: ignore[misc]
        c.begin_text().set_font(p.resource, p.size)
        baseline = text_top - p.font.ascent * p.size / 1000
        for line in p.lines:
            line_width = line.width * p.size / 1000
            if align == "left":
                left = p.x + table.padding
            elif align == "center":
                left = p.x + (p.width - line_width) / 2
            else:
                left = p.x + p.width - table.padding - line_width
            if line.codes:
                line.show(c.set_text_matrix(1, 0, 0, 1, left, baseline), p.size)
            baseline -= p.leading
        c.end_text()
        end(page, cell)
    if table.border_width > 0:
        with marked(page, "Artifact"):
            c.set_line_width(table.border_width).set_stroke_rgb(*table.border_color)  # type: ignore[misc]
            for p in placed:
                c.rectangle(p.x, top - height, p.width, height)
            c.stroke()
    end(page, artifact)
    return tr, cells

