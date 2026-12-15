"""Tables: rows of cells with wrapped text, drawn on pages, across as many
pages as they need.

A table has columns of relative widths and rows of cells. A cell holds text,
wrapped to its width, and may span several columns. Header rows are drawn
again at the top of every page the table continues on. Each row is as tall as
its tallest cell; a row is never split between pages.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import TYPE_CHECKING, Sequence

from .fonts import StandardFont
from .structure import _Element, begin, end, marked, tagging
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
    first body row not drawn yet (the number of body rows when all are), and
    the y coordinate of the table's bottom edge on that page."""

    page: "Page"
    next_row: int
    bottom: float


class Table:
    """A table to draw with :meth:`Page.draw_table` or :meth:`Document.add_table`.

    ``columns`` is the number of columns, all as wide, or their relative
    widths (``[1, 2, 1]`` makes the middle one twice as wide). The other
    arguments are the style of every cell, unless a row or cell says
    otherwise: header rows use ``header_font`` and ``header_background``.
    ``leading`` (the distance between baselines) defaults to 1.2 times the
    size; ``border_width`` 0 draws no borders.
    """

    def __init__(self, columns: int | Sequence[float], *, font: str | TrueTypeFont = "Helvetica",
                 size: float = 10, color: Color = (0, 0, 0), padding: float = 4, leading: float | None = None,
                 border_width: float = 0.5, border_color: Color = (0, 0, 0),
                 header_font: str | TrueTypeFont = "Helvetica-Bold", header_background: Color | None = (0.9, 0.9, 0.9),
                 align: str = "left", valign: str = "top") -> None:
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
        self._rows: list[_Row] = []
        self._element: tuple[object, _Element] | None = None  # (document, Table element) when tagged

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
    lines: list[bytes]
    content_height: float
    resource: str = ""


def _layout(table: Table, row: _Row, x: float, widths: list[float]) -> tuple[list[_Placed], float]:
    from .document import wrap_text

    placed = []
    height = 0.0
    column = 0
    for cell in row.cells:
        left = x
        for w in widths[:column]:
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
        lines = wrap_text(font, cell.text, size, inner)
        content = (font.ascent - font.descent) * size / 1000 + (len(lines) - 1) * leading
        placed.append(_Placed(cell, left, width, font, size, leading, lines, content))
        height = max(height, content + 2 * table.padding)
    return placed, height


def draw_table(page: "Page", table: Table, x: float, top: float, width: float, bottom: float,
               start: int) -> TableResult:
    for value, name in ((x, "x"), (top, "top"), (bottom, "bottom")):
        if not isinstance(value, (int, float)) or not math.isfinite(value):
            raise ValueError(f"{name} must be a finite number")
    _positive(width, "width")
    body = [r for r in table._rows if not r.header]
    if not isinstance(start, int) or not 0 <= start <= len(body):
        raise ValueError(f"start must be a body row index from 0 to {len(body)}")
    total = 0.0
    for w in table.weights:
        total += w
    widths = [width * w / total for w in table.weights]
    headers = [_layout(table, r, x, widths) + (r,) for r in table._rows if r.header]
    y = top
    for _, height, _ in headers:
        y -= height
    if y < bottom:
        return TableResult(page, start, top)  # not even the header rows fit
    rows = []
    index = start
    while index < len(body):
        placed, height = _layout(table, body[index], x, widths)
        if y - height < bottom:
            break
        rows.append((placed, height, body[index]))
        y -= height
        index += 1
    if body and not rows:
        return TableResult(page, start, top)  # nothing drawn: no room for the next row, or none left
    drawn = [*headers, *rows]
    for placed, _, _ in drawn:  # every font is checked before anything is drawn
        for p in placed:
            if p.cell.text:
                p.resource = page._use_font(p.font, p.cell.text)
    # In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
    # drawn on several pages is one element; its header rows on the later pages are artifacts.
    element = None
    headers_content = True
    if tagging(page):
        if start > 0 and table._element is not None and table._element[0] is page.document:
            element = table._element[1]
            headers_content = False
        else:
            element = _Element("Table", page.document._current_group())
            table._element = (page.document, element)
    c = page.content
    c.save_state()
    y = top
    for placed, height, row in drawn:
        _draw_row(page, table, row, placed, y, height, element, not row.header or headers_content)
        y -= height
    c.restore_state()
    return TableResult(page, index, y)


def _draw_row(page: "Page", table: Table, row: _Row, placed: list[_Placed], top: float, height: float,
              element: _Element | None, content: bool) -> None:
    c = page.content
    tr = None
    artifact: _Element | None | bool = False
    if element is not None:
        if content:
            tr = _Element("TR", element)
        else:
            artifact = begin(page, "Artifact")
    backgrounds = [(p, p.cell.background or row.background or (table.header_background if row.header else None))
                   for p in placed]
    if any(b is not None for _, b in backgrounds):
        with marked(page, "Artifact"):
            for p, background in backgrounds:
                if background is not None:
                    c.set_fill_rgb(*background).rectangle(p.x, top - height, p.width, height).fill()
    for p in placed:
        cell = None
        if tr is not None:
            attributes: dict = {"O": "Table"}
            if row.header:
                attributes["Scope"] = "Column"
            if p.cell.colspan > 1:
                attributes["ColSpan"] = p.cell.colspan
            if not p.cell.text:
                _Element("TH" if row.header else "TD", tr, attributes=attributes)
                continue
            cell = begin(page, "TH" if row.header else "TD", attributes=attributes, parent=tr)
        if not p.cell.text:
            continue
        valign = p.cell.valign or table.valign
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
        for codes in p.lines:
            line_width = p.font.code_width(codes) * p.size / 1000
            if align == "left":
                left = p.x + table.padding
            elif align == "center":
                left = p.x + (p.width - line_width) / 2
            else:
                left = p.x + p.width - table.padding - line_width
            if codes:
                c.set_text_matrix(1, 0, 0, 1, left, baseline).show_kerned(p.font.kerned(codes))
            baseline -= p.leading
        c.end_text()
        if cell is not None:
            end(page, cell)
    if table.border_width > 0:
        with marked(page, "Artifact"):
            c.set_line_width(table.border_width).set_stroke_rgb(*table.border_color)  # type: ignore[misc]
            for p in placed:
                c.rectangle(p.x, top - height, p.width, height)
            c.stroke()
    end(page, artifact)

