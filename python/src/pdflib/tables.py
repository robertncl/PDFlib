"""Tables: rows of cells with wrapped text, drawn on pages, across as many
pages as they need.

A table has columns of relative widths and rows of cells. A cell holds text,
wrapped to its width, and may span several columns and rows. Header rows are
drawn again at the top of every page the table continues on. Each row is as
tall as its tallest cell; the last row of a cell that spans several makes up
the height the cell still needs. A row that does not fit on a page is split
between lines of its cells' text, when the caller asks for that: each part
shows the lines of each cell that fit, aligned to the top, and the rest goes on
the next page. Rows that a cell joins stay together, as if they were one row;
where they are split, it is between rows if that is possible.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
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
#: The most work the tables of an HTML document may take beyond the cells it has, in steps. A cell that fills up a
#: row, or is drawn again on another page, takes 100; each column but the first that a cell adds takes 50; a
#: character of a header row drawn again, and a row that a cell of a row above reaches into, 10; and a column of a
#: row 2. Each cell the document has makes it 200 more.
MAX_TABLE_WORK = 100_000_000


class _Work:
    """Counts the steps that tables take beyond the cells they are made from, up to :data:`MAX_TABLE_WORK`: a few
    bytes of HTML can ask for any number of columns, and header rows are drawn again on every page."""

    def __init__(self) -> None:
        self.steps = 0

    def add(self, steps: int) -> None:
        self.steps += steps
        if self.steps > MAX_TABLE_WORK:
            raise ValueError(f"the HTML's tables would take more than {MAX_TABLE_WORK} steps beyond their cells")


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
    """A cell of a :class:`Table`: its text, the columns and rows it spans, and
    its own style, where it differs from the row's and the table's (None
    means: as the table says). A cell that spans more rows than there are ends
    with the header rows, or with the table."""

    def __init__(self, text: str = "", *, colspan: int = 1, rowspan: int = 1, font: str | TrueTypeFont | None = None,
                 size: float | None = None, color: Color | None = None, background: Color | None = None,
                 align: str | None = None, valign: str | None = None) -> None:
        if not isinstance(text, str):
            raise TypeError("a cell's text is a string")
        if not isinstance(colspan, int) or colspan < 1:
            raise ValueError("colspan is a positive whole number")
        if not isinstance(rowspan, int) or rowspan < 1:
            raise ValueError("rowspan is a positive whole number")
        if align is not None and align not in _ALIGNS:
            raise ValueError(f"align must be left, center or right, got {align!r}")
        if valign is not None and valign not in _VALIGNS:
            raise ValueError(f"valign must be top, middle or bottom, got {valign!r}")
        self.text = text
        self.colspan = colspan
        self.rowspan = rowspan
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
    columns: list[int]  # the first column of each cell
    above: list[tuple[int, int]]  # the cells of rows above that reach into it: row, index in the row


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
    # The cells that go on: row, index in the row, and how many of their lines are drawn.
    _done: tuple[tuple[int, int, int], ...] = field(default=(), repr=False, compare=False)

    @property
    def split(self) -> bool:
        """Whether the row ``next_row`` was split: part of it is drawn."""
        return any(row == self.next_row for row, _, _ in self._done)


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
        self._headers: list[_Row] = []
        self._body: list[_Row] = []
        # For each column, the cell that covers it in the rows to come: its row, index and the row after its last.
        self._covers: list[tuple[int, int, int] | None] = [None] * len(weights)
        self._element: tuple[object, _Element] | None = None  # (document, Table element) when tagged
        # What goes on on another page, when tagged: the document, the elements of the cells, by row and
        # index, and the row that was split and its TR element, if one was.
        self._going: tuple[object, dict[tuple[int, int], _Element | None], int, _Element | None] | None = None
        # The layout of rows with cells that go on: (x, widths, cells by row), so that a very tall
        # cell is wrapped once, not again on every page it goes on.
        self._kept: tuple[float, list[float], dict[int, list[_Placed]]] | None = None
        # And the document that has these cells, and so all their characters, with their rows and indexes there.
        self._noted: tuple[object, set[tuple[int, int]]] | None = None
        self._work: _Work | None = None  # what counts its work, if there is a limit

    @property
    def header_rows(self) -> int:
        return len(self._headers)

    @property
    def body_rows(self) -> int:
        return len(self._body)

    def _add(self, cells: Sequence[str | Cell], background: Color | None, header: bool) -> None:
        row = [c if isinstance(c, Cell) else Cell(c) for c in cells]
        rows = self._headers if header else self._body
        number = len(rows)
        covers = [c if c is not None and c[2] > number else None for c in self._covers] if number \
            else [None] * len(self.weights)
        above = list(dict.fromkeys(c[:2] for c in covers if c is not None))
        if above and above == rows[-1].above:
            above = rows[-1].above  # one list for all the rows of a tall cell
        spans = sum(c.colspan for c in row)
        free = sum(1 for c in covers if c is None)
        if spans != free:
            raise ValueError(f"the row's cells span {spans} columns; the table has {len(self.weights)}"
                             + (f", {free} of them not covered by cells of rows above" if above else ""))
        columns = []
        column = 0
        for index, cell in enumerate(row):
            while covers[column] is not None:
                column += 1
            columns.append(column)
            for k in range(column, column + cell.colspan):
                if covers[k] is not None:
                    raise ValueError("a cell that spans columns runs into a cell of a row above")
                covers[k] = (number, index, number + cell.rowspan)
            column += cell.colspan
        rows.append(_Row(row, _color(background, "background"), header, columns, above))
        self._covers = covers

    def add_header_row(self, cells: Sequence[str | Cell], background: Color | None = None) -> None:
        """Add a row drawn at the top of the table on every page. Header rows
        come before the other rows."""
        if self.body_rows:
            raise ValueError("header rows come before the other rows")
        self._add(cells, background, True)

    def add_row(self, cells: Sequence[str | Cell], background: Color | None = None) -> None:
        """Add a row: its cells (text, or :class:`Cell` for more control) must
        span every column, but for those that cells of rows above reach into."""
        self._add(cells, background, False)


@dataclass(eq=False)
class _Placed:
    """A cell laid out: where it is, its style and its lines."""

    cell: Cell
    x: float
    width: float
    font: StandardFont | TrueTypeFont
    size: float
    leading: float
    lines: list[TextLine]


@dataclass(eq=False)
class _Shown:
    """What a page shows of a cell: ``count`` lines from ``first`` on, from ``top`` down."""

    placed: _Placed
    row: _Row
    key: tuple[int, int]  # its row and its index there
    end: int  # the row after its last one
    first: int
    top: float
    part: bool  # some of it is on another page: its text is aligned to the top
    count: int = 0
    height: float = 0.0
    resource: str = ""

    @property
    def rest(self) -> int:
        return len(self.placed.lines) - self.first


def _content_height(p: _Placed, lines: int) -> float:
    if lines == 0:
        return 0.0
    return (p.font.ascent - p.font.descent) * p.size / 1000 + (lines - 1) * p.leading


def _need(table: Table, shown: _Shown, lines: int) -> float:
    """The height of a cell that shows so many lines."""
    return _content_height(shown.placed, lines) + 2 * table.padding


def _fitting(table: Table, shown: _Shown, bottom: float) -> int:
    """How many of the lines left in a cell fit between its top and ``bottom``: the test is
    the one a whole row passes, so the count agrees with it."""
    p = shown.placed
    left = shown.rest

    def fits(k: int) -> bool:
        return shown.top - _need(table, shown, k) >= bottom

    space = shown.top - bottom - 2 * table.padding - (p.font.ascent - p.font.descent) * p.size / 1000
    k = 0 if space < 0 else min(left, 1 + int(min(space / p.leading, left)))
    while k > 0 and not fits(k):
        k -= 1
    while k < left and fits(k + 1):
        k += 1
    return k


def _row_height(table: Table, own: list[_Shown], above: list[_Shown], number: int, y: float) -> float:
    """The height of row ``number`` from ``y`` down: that of its tallest cell, or what the cells
    from rows above that end with it still need."""
    height = 0.0
    for shown in own:
        if shown.end == number + 1:
            height = max(height, _need(table, shown, shown.rest))
    for shown in above:
        if shown.end == number + 1:
            height = max(height, _need(table, shown, shown.rest) - (shown.top - y))
    return height


class _Section:
    """The header rows or the body rows of a table, laid out as they are needed."""

    def __init__(self, table: Table, rows: list[_Row], x: float, widths: list[float],
                 done: dict[tuple[int, int], int]) -> None:
        self.table = table
        self.rows = rows
        self.x = x
        self.widths = widths
        self.done = done  # lines drawn on earlier pages, of cells that go on
        self.placed: dict[int, list[_Placed]] = {}
        # Where the cells begin whose left neighbors are the columns from this one on, in a right-to-left table.
        self.lefts: dict[int, float] = {}
        self.even = bool(widths) and widths.count(widths[0]) == len(widths)  # its columns are all as wide

    def layout(self, number: int) -> list[_Placed]:
        found = self.placed.get(number)
        if found is None:
            found = self.placed[number] = self._layout(self.rows[number])
        return found

    def _layout(self, row: _Row) -> list[_Placed]:
        from .document import wrap_lines

        table, widths = self.table, self.widths
        placed: list[_Placed] = []
        edge, edge_column = self.x, 0  # the left edge of a column: that of the last cell, moved on
        blank: tuple[tuple, list[TextLine]] | None = None  # the layout of the empty cell before, for the next ones
        for cell, column in zip(row.cells, row.columns):
            if table.rtl:
                left = self._left(column + cell.colspan)
            else:
                while edge_column < column:
                    edge += widths[edge_column]
                    edge_column += 1
                left = edge
            width = 0.0
            for w in widths[column:column + cell.colspan]:
                width += w
            inner = width - 2 * table.padding
            if inner <= 0:
                raise ValueError("a column is too narrow for the padding")
            font = cell.font or (table.header_font if row.header else table.font)
            size = cell.size or table.size
            leading = table.leading if table.leading is not None else size * 1.2
            key = (font, size, inner, cell._base)
            if cell.text:
                lines = wrap_lines(font, cell.text, size, inner, cell._base)
            elif blank is not None and blank[0] == key:
                lines = blank[1]
            else:
                lines = wrap_lines(font, "", size, inner, cell._base)
                blank = (key, lines)
            placed.append(_Placed(cell, left, width, font, size, leading, lines))
        return placed

    def _left(self, column: int) -> float:
        """The left edge of a cell with the columns from ``column`` on at its left: their widths are added
        in that order. If all are as wide, that is the edge of the column before, and one width more."""
        left = self.lefts.get(column)
        if left is None:
            if self.even:
                left = self.x
                self.lefts[len(self.widths)] = left
                for i in range(len(self.widths) - 1, -1, -1):
                    left += self.widths[i]
                    self.lefts[i] = left
                return self.lefts[column]
            left = self.x
            for w in self.widths[column:]:
                left += w
            self.lefts[column] = left
        return left

    def _shown(self, number: int, index: int, y: float) -> _Shown:
        placed = self.layout(number)[index]
        end = min(number + placed.cell.rowspan, len(self.rows))
        first = min(self.done.get((number, index), 0), len(placed.lines))
        return _Shown(placed, self.rows[number], (number, index), end, first, y, (number, index) in self.done)

    def own(self, number: int, y: float) -> list[_Shown]:
        """The cells of a row whose top is at ``y``."""
        return [self._shown(number, index, y) for index in range(len(self.rows[number].cells))]

    def above(self, number: int, y: float) -> list[_Shown]:
        """The cells of rows above that reach into a row, from ``y`` on."""
        return [self._shown(row, index, y) for row, index in self.rows[number].above]

    def fits(self, number: int, y: float, bottom: float) -> bool:
        """Whether a row, and those that cells join to it, fit between ``y`` and ``bottom``."""
        above = self.above(number, y)
        while True:
            own = self.own(number, y)
            y -= _row_height(self.table, own, above, number, y)
            if not y >= bottom:
                return False
            number += 1
            if number == len(self.rows) or not self.rows[number].above:
                return True
            above = [s for s in above + own if s.end > number]


#: A row on a page: its number, itself, the cells that begin there, and its top and height.
_Drawn = tuple[int, _Row, "list[_Shown]", float, float]


def _finish(own: list[_Shown], above: list[_Shown], number: int, y: float, height: float) -> list[_Shown]:
    """Ends the cells that end with a row, whose height is known now; returns those that go on."""
    for shown in own:
        if shown.end == number + 1:
            shown.count = shown.rest
            shown.height = height
    for shown in above:
        if shown.end == number + 1:
            shown.count = shown.rest
            shown.height = shown.top - y
    return [s for s in above + own if s.end > number + 1]


def _known(body: list[_Row], start: int, done: Sequence[tuple[int, int, int]]) -> dict[tuple[int, int], int]:
    """The lines drawn of the cells that go on in row ``start``; empty if they are not of this table."""
    found = {(row, index): max(lines, 0) for row, index, lines in done}
    if not found or start == len(body):
        return {}
    own = [index for row, index in found if row == start]
    if own and sorted(own) != list(range(len(body[start].cells))):
        return {}
    above = set(body[start].above)
    return found if all(key[0] == start or key in above for key in found) else {}


def draw_table(page: "Page", table: Table, x: float, top: float, width: float, bottom: float,
               start: "int | TableResult", split: bool = False, next_top: float | None = None) -> TableResult:
    """Draws the rows that fit; see :meth:`Page.draw_table`. With ``next_top``, the top of the
    table on the pages to come, a row is split also when it would not fit whole on such a page."""
    for value, name in ((x, "x"), (top, "top"), (bottom, "bottom")):
        if not isinstance(value, (int, float)) or not math.isfinite(value):
            raise ValueError(f"{name} must be a finite number")
    _positive(width, "width")
    body = table._body
    given: tuple[tuple[int, int, int], ...] = ()
    if isinstance(start, TableResult):
        start, given = start.next_row, start._done
    if not isinstance(start, int) or isinstance(start, bool) or not 0 <= start <= len(body):
        raise ValueError(f"start must be a body row index from 0 to {len(body)}")
    done = _known(body, start, given)
    total = 0.0
    for w in table.weights:
        total += w
    widths = [width * w / total for w in table.weights]
    y = top
    fresh = next_top  # where rows start on a new page
    drawn: list[_Drawn] = []
    header = _Section(table, table._headers, x, widths, {})
    active: list[_Shown] = []  # cells that reach into the next row
    for number, row in enumerate(table._headers):
        own = header.own(number, y)
        height = _row_height(table, own, active, number, y)
        drawn.append((-1, row, own, y, height))
        y -= height
        active = _finish(own, active, number, y, height)
        if fresh is not None:
            fresh -= height
    if y < bottom:
        return TableResult(page, start, top, given)  # not even the header rows fit
    section = _Section(table, body, x, widths, done)
    if table._kept is not None and table._kept[0] == x and table._kept[1] == widths:
        section.placed.update(table._kept[2])
    noted = table._noted[1] if table._noted is not None and table._noted[0] is page.document else set()
    index = start
    going: list[_Shown] = []  # the cells that go on on another page
    if start < len(body):
        active = section.above(start, y)
    first = active
    work = table._work
    if work is not None and (start or done):  # what is drawn again: the header rows, and the cells that go on
        for _, _, cells, _, _ in drawn:
            for shown in cells:
                work.add(100 + 10 * sum(len(line.codes) for line in shown.placed.lines))
        work.add(100 * len(done))
    while index < len(body):
        if index == start or not body[index].above:  # rows that cells join stay together, if they fit on a page
            if not section.fits(index, y, bottom) and not split \
                    and (fresh is None or section.fits(index, fresh, bottom)):
                break
        if work is not None:
            work.add(10 * len(active))
        own = section.own(index, y)
        height = _row_height(table, own, active, index, y)
        if y - height >= bottom:
            drawn.append((index, body[index], first + own, y, height))
            first = []
            y -= height
            active = _finish(own, active, index, y, height)
            index += 1
            continue
        if split or (fresh is not None and fresh - height < bottom):  # draw the lines that fit; the rest goes on
            counts = [_fitting(table, shown, bottom) for shown in active + own]
            # Lines of the row's own cells; only of those from above if it has none, or is the first on the page.
            alone = len(drawn) == len(table._headers) or not any(shown.rest for shown in own)
            if any(counts[len(active):]) or alone and any(
                    count > _fitting(table, shown, y) for count, shown in zip(counts, active)):
                height = 0.0
                for count, shown in zip(counts, active + own):
                    height = max(height, _need(table, shown, count) - (shown.top - y))
                drawn.append((index, body[index], first + own, y, height))
                first = []
                y -= height
                for count, shown in zip(counts, active + own):
                    shown.count = count
                    shown.height = shown.top - y
                for shown in own:
                    shown.height = height
                going = active + own
        break
    if body and len(drawn) == len(table._headers):
        return TableResult(page, start, top, given)  # nothing drawn: no room for the next row, or none left
    if not going:  # the page ends between rows, perhaps inside cells that join them
        going = active
        for shown in going:
            shown.count = _fitting(table, shown, y)
            shown.height = shown.top - y
    for shown in going:
        shown.part = True
    table._kept = (x, widths, {s.key[0]: section.layout(s.key[0]) for s in going}) if going else None
    for number, _, cells, _, _ in drawn:  # every font is checked before anything is drawn
        for shown in cells:
            p = shown.placed
            if p.cell.text:
                known = number >= 0 and shown.key in done and shown.key in noted
                shown.resource = page._use_font(p.font, "" if known else p.cell.text,
                                                p.lines[shown.first:shown.first + shown.count])
    table._noted = (page.document, {s.key for s in going}) if going else None
    # In a tagged document the table is a Table element of TR rows of TH and TD cells. A table
    # drawn on several pages is one element; its header rows on the later pages are artifacts.
    element = None
    headers_content = True
    before: dict[tuple[int, int], _Element | None] = {}  # the elements of cells that go on from an earlier page
    before_row, before_tr = -1, None
    if tagging(page):
        if (start > 0 or done) and table._element is not None and table._element[0] is page.document:
            element = table._element[1]
            headers_content = False
            if done and table._going is not None and table._going[0] is page.document:
                _, before, before_row, before_tr = table._going
        else:
            element = _Element("Table", page.document._current_group())
            table._element = (page.document, element)
    elements: dict[tuple[int, int], _Element | None] = {}
    going_tr = None
    c = page.content
    c.save_state()
    for number, row, cells, row_top, height in drawn:
        content = not row.header or headers_content
        # A row split between pages is one TR element, its cells one element each.
        tr = None
        if element is not None and content:
            tr = before_tr if before_tr is not None and number == before_row else _Element("TR", element)
        _draw_row(page, table, cells, row_top, tr, element is not None and not content, before,
                  elements if number >= 0 else {})
        if number == index:
            going_tr = tr
    c.restore_state()
    if element is not None and going:
        table._going = (page.document, {s.key: elements.get(s.key) for s in going}, index, going_tr)
    return TableResult(page, index, y, tuple((*s.key, s.first + s.count) for s in going))


def _draw_row(page: "Page", table: Table, cells: list[_Shown], top: float, tr: _Element | None, repeated: bool,
              before: dict[tuple[int, int], _Element | None], elements: dict[tuple[int, int], _Element | None]) -> None:
    """Draws the cells that begin in a row on this page. With ``tr``, the row's element, those
    whose elements are in ``before`` go on, and the others get one, which goes into ``elements``."""
    c = page.content
    artifact = begin(page, "Artifact") if repeated else False
    backgrounds = [(s, s.placed.cell.background or s.row.background
                    or (table.header_background if s.row.header else None)) for s in cells]
    if any(b is not None for _, b in backgrounds):
        with marked(page, "Artifact"):
            for s, background in backgrounds:
                if background is not None:
                    c.set_fill_rgb(*background).rectangle(s.placed.x, top - s.height, s.placed.width, s.height).fill()
    for s in cells:
        p = s.placed
        lines = p.lines[s.first:s.first + s.count]
        cell: _Element | None | bool = False  # marked content opened for the cell
        if tr is not None:
            if s.key in before and not s.row.header:  # the rest of a cell
                made = elements[s.key] = before[s.key]
                if made is not None and p.cell.text and lines:
                    cell = made if begin_part(page, made) else False
            else:
                attributes: dict = {"O": "Table"}
                if s.row.header:
                    attributes["Scope"] = "Column"
                if p.cell.colspan > 1:
                    attributes["ColSpan"] = p.cell.colspan
                if s.end - s.key[0] > 1:
                    attributes["RowSpan"] = s.end - s.key[0]
                tag = "TH" if s.row.header else "TD"
                if p.cell.text and lines:
                    cell = begin(page, tag, attributes=attributes, parent=tr)
                    elements[s.key] = cell if isinstance(cell, _Element) else None
                else:  # an empty cell, or one whose lines all go on the next page
                    elements[s.key] = _Element(tag, tr, attributes=attributes)
        if not p.cell.text or not lines:
            continue
        content = _content_height(p, len(lines))
        valign = "top" if s.part else p.cell.valign or table.valign
        if valign == "top":
            text_top = top - table.padding
        elif valign == "middle":
            text_top = top - (s.height - content) / 2
        else:
            text_top = top - s.height + table.padding + content
        align = p.cell.align or table.align
        c.set_fill_rgb(*(p.cell.color or table.color))  # type: ignore[misc]
        c.begin_text().set_font(s.resource, p.size)
        baseline = text_top - p.font.ascent * p.size / 1000
        for line in lines:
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
    if table.border_width > 0 and cells:
        with marked(page, "Artifact"):
            c.set_line_width(table.border_width).set_stroke_rgb(*table.border_color)  # type: ignore[misc]
            for s in cells:
                c.rectangle(s.placed.x, top - s.height, s.placed.width, s.height)
            c.stroke()
    end(page, artifact)
