"""Text extraction, implemented from ISO 32000-1:2008 section 9 ("Text"):
text objects and operators (9.4) and text state (9.3). The fonts are read by
``_fonts`` and their CMaps by ``_cmap``.

The extractor runs a page's content stream, works out where each piece of
text lands on the page, and then reads the pieces back in lines, top to
bottom and left to right, adding a space where a gap is wider than about
half a space. Form XObjects are followed.

Untrusted files: the work for one page is capped at :data:`MAX_OPERATIONS`
content operators and :data:`MAX_CONTENT_BYTES` bytes of content, counting
those in forms each time a form is drawn, so a file of forms that draw each
other many times over cannot run for hours, and neither can a small form of
nothing but white space drawn again and again. Long operands, long strings and
fonts count as more operators, by the work they are. Past either cap,
:class:`PdfSyntaxError` is raised. Each stream (contents, form or CMap) is
decoded once per page, however often it is used.
"""

from __future__ import annotations

import math
from collections import defaultdict
from dataclasses import dataclass
from functools import lru_cache
from typing import TYPE_CHECKING, Iterator

from ._cmap import CMap
from ._content import operations
from ._fonts import Area, CidMetrics, Font, number, read_differences
from ._programs import _DAMAGED_WORK, Program
from ._unicode import is_marks, is_rtl, is_sign, to_logical, to_visual
from .errors import PdfError, PdfSyntaxError
from .objects import (
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReference,
    PdfStream,
    PdfString,
)

if TYPE_CHECKING:
    from .reader import PdfReader

__all__ = ["TextChunk", "extract_text", "extract_chunks", "parse_content", "content_operations", "MAX_OPERATIONS",
           "MAX_CONTENT_BYTES"]

#: The most content operators run to extract one page's text. These count as more
#: operators: every eight objects in the operands of one, every four bytes of text
#: shown, each string of a TJ operator, and each font (as a hundred).
MAX_OPERATIONS = 2_000_000
#: The most bytes of content read to extract one page's text: the page's
#: content streams, and each form's content every time the form is drawn.
MAX_CONTENT_BYTES = 256 * 1024 * 1024
# For the font programs of a page: their codes and glyphs, and a part of the bytes that are decoded and kept.
_MAX_PROGRAM_WORK = 1 << 23
_MAX_FORM_DEPTH = 16
_MAX_STATE_DEPTH = 256
_FONT_WORK = 100
_NEAR = 0.1  # of the font size: text shown again this near is the same text, made to look bold

#: Shown for a font that the resources do not have, as viewers do.
_DEFAULT_FONT = PdfDictionary({"Type": PdfName("Font"), "Subtype": PdfName("Type1"), "BaseFont": PdfName("Helvetica"),
                               "Encoding": PdfName("WinAnsiEncoding")})

Matrix = tuple  # (a, b, c, d, e, f)
_IDENTITY: Matrix = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


def _multiply(m: Matrix, n: Matrix) -> Matrix:
    """m x n, for row-vector matrices as PDF uses them (8.3.4)."""
    a, b, c, d, e, f = m
    p, q, r, s, t, u = n
    return (a * p + b * r, a * q + b * s, c * p + d * r, c * q + d * s, e * p + f * r + t, e * q + f * s + u)


@lru_cache(maxsize=64)  # most of the text on a page has one direction
def _direction(dx: float, dy: float) -> tuple[float, float] | None:
    """The vector of length 1 that points the same way, or None if the length is 0."""
    length = math.sqrt(dx * dx + dy * dy)
    return (dx / length, dy / length) if length else None


# -- content streams -----------------------------------------------------------

def parse_content(data: bytes) -> Iterator[tuple[str, list[PdfObject]]]:
    """Yield ``(operator, operands)`` for each operation in a content stream (7.8.2).

    Inline images (``BI ... ID ... EI``) are yielded as one ``BI`` operation
    whose operand is the image dictionary; the image data is skipped. Parsing
    stops quietly at malformed data, as viewers do, keeping what came before.
    """
    for op, operands, _, _, _ in operations(data):
        yield op, operands


def content_operations(data: bytes) -> Iterator[tuple[str, list[PdfObject], int, int]]:
    """As :func:`parse_content`, with where each operation starts and ends in
    ``data``: from its first operand (or its operator) to the end of its
    operator, or of the image data for ``BI``."""
    for op, operands, start, end, _ in operations(data):
        yield op, operands, start, end


# -- running content ---------------------------------------------------------------

@dataclass(frozen=True)
class TextChunk:
    """A run of text as placed on the page, in default user space (points).

    ``x``, ``y`` is where the first glyph's baseline starts and ``end_x``,
    ``end_y`` where the last glyph's advance ends. In lines from top to bottom,
    these are the middle of the line where the first glyph starts, and where
    the last one ends. ``size`` is the font size as it appears on the page
    (that of a Type 3 font may be a guess from its glyphs), and ``space_width``
    the width of a space in the chunk's font, also on the page.
    """

    #: The characters from left to right, so right-to-left text starts with its end.
    text: str
    x: float
    y: float
    end_x: float
    end_y: float
    size: float
    space_width: float

    def _gap(self) -> float:
        """How much room before the chunk stands for a space: half as much as a space has, but no more than an
        eighth of the size, as the font may have wide spaces, or another glyph where the space should be."""
        return min(self.space_width * 0.5, self.size * 0.125)


def _placed(chunk: TextChunk, x: float, y: float, end_x: float, end_y: float) -> TextChunk:
    return TextChunk(chunk.text, x, y, end_x, end_y, chunk.size, chunk.space_width)


class _TextState:
    __slots__ = ("font", "size", "char_spacing", "word_spacing", "scale", "leading", "rise")

    def __init__(self) -> None:
        self.font: Font | None = None
        self.size = 0.0
        self.char_spacing = 0.0
        self.word_spacing = 0.0
        self.scale = 1.0
        self.leading = 0.0
        self.rise = 0.0

    def moved(self, distance: float, tm: Matrix) -> Matrix:
        """The text matrix ``distance`` further on: along the line, but up in vertical writing (9.4.4)."""
        if self.font is not None and self.font.vertical:
            return _multiply((1.0, 0.0, 0.0, 1.0, 0.0, distance), tm)
        return _multiply((1.0, 0.0, 0.0, 1.0, distance * self.scale, 0.0), tm)

    def copy(self) -> "_TextState":
        other = _TextState()
        for slot in self.__slots__:
            setattr(other, slot, getattr(self, slot))
        return other


#: Operators that go to another line.
_MOVES = frozenset(("BT", "Td", "TD", "Tm", "T*", "'", '"', "cm", "Q"))


class _Extractor:
    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.chunks: list[TextChunk] = []
        # For each chunk, the marked content it is in: the form's object number (0 for the page), and the MCID.
        self.marks: list[tuple[int, int] | None] = []
        # And the line it is shown on, a number for each time the content moves to one; how far text rise moves
        # it from that line; and the direction of the line.
        self.places: list[tuple[int, float, float, tuple[float, float]]] = []
        self._line = 0
        self._open: list[tuple[int, int] | None] = []  # of the marked content open now
        # The replacement text in force (14.9.4): how many marks were open before its own, and the text; and
        # the chunk that has it, once something is shown.
        self._actual: tuple[int, str] | None = None
        self._actual_chunk = -1
        self.operations = 0
        self.content_bytes = 0
        self.glyphs = 0  # that the fonts remember
        self.texts = True  # whether the text of glyphs is wanted, not only their widths
        self.program_work = 0  # for the programs of fonts, on top of the content's
        self._form_stack: list[int] = []
        # What was read for the page, by the identity of the object it was read from (kept with it, so
        # that the identity stays its own): fonts, decoded streams, CMaps, and arrays that fonts share.
        self._fonts: dict[int, tuple[PdfDictionary, Font | None]] = {}
        self._decoded: dict[int, tuple[PdfStream, bytes | None]] = {}
        self._cmaps: dict[int, tuple[PdfStream, CMap | None]] = {}
        self._differences: dict[int, tuple[PdfArray, dict[int, str]]] = {}
        self._cid_metrics: dict[tuple[int, int], tuple[PdfArray, CidMetrics]] = {}
        self._programs: dict[int, tuple[PdfStream, Program | None]] = {}
        self._glyph_numbers: dict[int, tuple[PdfStream, bytes | None]] = {}
        self._painted: dict[int, tuple[PdfStream, Area | None]] = {}

    def count(self, work: int) -> None:
        """Count work as a number of operators."""
        self.operations += work
        if self.operations > MAX_OPERATIONS:
            raise PdfSyntaxError(f"page content runs more than {MAX_OPERATIONS} operators")

    def count_bytes(self, size: int) -> None:
        self.content_bytes += size
        if self.content_bytes > MAX_CONTENT_BYTES:
            raise PdfSyntaxError(f"page content runs more than {MAX_CONTENT_BYTES} bytes")

    def decoded(self, stream: PdfStream) -> bytes | None:
        """A stream's data, decoded the first time it is asked for; None if it cannot be."""
        entry = self._decoded.get(id(stream))
        if entry is None:
            try:
                data: bytes | None = self.reader.decode_stream(stream)
            except PdfError:
                data = None
            entry = self._decoded[id(stream)] = (stream, data)
        return entry[1]

    def cmap(self, stream: PdfStream) -> CMap | None:
        entry = self._cmaps.get(id(stream))
        if entry is None:
            cmap, size = self.reader._cmaps.get(stream)
            self.count_bytes(size)
            self.count(cmap.work if cmap is not None else 0)
            entry = self._cmaps[id(stream)] = (stream, cmap)
        return entry[1]

    def differences(self, array: PdfArray) -> dict[int, str]:
        entry = self._differences.get(id(array))
        if entry is None:
            self.count(len(array) // 8)
            entry = self._differences[id(array)] = (array, read_differences(self.reader, array))
        return entry[1]

    def cid_metrics(self, array: PdfArray, count: int) -> CidMetrics:
        key = id(array), count
        entry = self._cid_metrics.get(key)
        if entry is None:
            self.count(len(array) // 8)
            entry = self._cid_metrics[key] = (array, CidMetrics(self.reader, array, count))
        return entry[1]

    def painted(self, description: PdfObject | None) -> Area | None:
        """The box that the description of a glyph of a Type 3 font starts with (9.6.5); None if it has none, or
        one without an area, as some files have for all their glyphs."""
        try:
            stream = self.reader.resolve(description)
        except PdfError:
            return None
        if not isinstance(stream, PdfStream):
            return None
        entry = self._painted.get(id(stream))
        if entry is None:
            box: Area | None = None
            data = self.decoded(stream) or b""
            self.count_bytes(len(data))
            for op, args, _, _, size in operations(data):
                self.count(1 + size // 8)
                values = [number(arg) for arg in args[-4:]]
                if op == "d1" and len(args) >= 6 and None not in values:
                    x0, y0, x1, y1 = values
                    box = (x0, y0, x1, y1) if x0 != x1 and y0 != y1 else None  # type: ignore[assignment]
                break
            entry = self._painted[id(stream)] = (stream, box)
        return entry[1]

    def program(self, stream: PdfStream) -> Program | None:
        """What the program of a font says; None if it cannot be read. Text can be read without it, so once
        the page has done much work for programs, the others count as if they could not be."""
        entry = self._programs.get(id(stream))
        if entry is None:
            program = None
            if self.program_work < _MAX_PROGRAM_WORK:
                program, work = self.reader._programs.get(stream)
                self.program_work += work
            entry = self._programs[id(stream)] = (stream, program)
        return entry[1]

    def glyph_numbers(self, stream: PdfStream) -> bytes | None:
        """The glyphs of the CIDs in a ``CIDToGIDMap`` (9.7.4.2), of two bytes each; None if it cannot be read."""
        entry = self._glyph_numbers.get(id(stream))
        if entry is None:
            data = None
            if self.program_work < _MAX_PROGRAM_WORK:
                try:
                    data = self.reader.decode_stream(stream)
                    self.program_work += len(data) // 32
                    data = data[: 1 << 17]
                except PdfError:
                    self.program_work += _DAMAGED_WORK
            entry = self._glyph_numbers[id(stream)] = (stream, data)
        return entry[1]

    def run(self, data: bytes, resources: PdfDictionary | None, ctm: Matrix) -> None:
        r = self.reader.resolve
        stack: list[tuple[Matrix, _TextState]] = []
        ts = _TextState()
        tm: Matrix = _IDENTITY
        tlm: Matrix = _IDENTITY
        self.count_bytes(len(data))
        base = len(self._open)
        for op, args, _, _, size in operations(data):
            self.count(1 + size // 8)
            if op in _MOVES:
                self._line += 1
            if op == "q":
                if len(stack) < _MAX_STATE_DEPTH:
                    stack.append((ctm, ts.copy()))
            elif op == "Q":
                if stack:
                    ctm, ts = stack.pop()
            elif op == "cm":
                m = _matrix(args)
                if m is not None:
                    ctm = _multiply(m, ctm)
            elif op == "BT":
                tm = tlm = _IDENTITY
            elif op == "gs":
                self.set_font(ts, self.graphics_state(resources, args))
            elif op == "Tf":
                if len(args) >= 2 and isinstance(args[-2], PdfName):
                    ts.font = self._font(resources, args[-2].value, _DEFAULT_FONT)
                    value = number(args[-1])
                    ts.size = value if value is not None else 0.0
            elif op in ("Tc", "Tw", "Tz", "TL", "Ts"):
                value = number(args[-1]) if args else None
                if value is not None:
                    if op == "Tc":
                        ts.char_spacing = value
                    elif op == "Tw":
                        ts.word_spacing = value
                    elif op == "Tz":
                        ts.scale = value / 100
                    elif op == "TL":
                        ts.leading = value
                    else:
                        ts.rise = value
            elif op in ("Td", "TD"):
                nums = _numbers(args, 2)
                if nums is not None:
                    if op == "TD":
                        ts.leading = -nums[1]
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, nums[0], nums[1]), tlm)
            elif op == "Tm":
                m = _matrix(args)
                if m is not None:
                    tlm = tm = m
            elif op == "T*":
                tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
            elif op in ("Tj", "'", '"', "TJ"):
                if op == "'":
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                elif op == '"':
                    nums = _numbers(args[:2], 2) if len(args) >= 3 else None
                    if nums is not None:
                        ts.word_spacing, ts.char_spacing = nums
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                if not args:
                    continue
                if op == "TJ":
                    items = args[-1]
                    if not isinstance(items, PdfArray):
                        continue
                    for item in items:
                        if isinstance(item, PdfString):
                            self.count(1)
                            tm = self._show(item.value, ts, tm, ctm)
                        else:
                            adjust = number(item)
                            if adjust is not None and ts.font is not None:
                                tm = ts.moved(-adjust / 1000 * ts.size, tm)
                elif isinstance(args[-1], PdfString):
                    tm = self._show(args[-1].value, ts, tm, ctm)
            elif op == "Do":
                if args and isinstance(args[-1], PdfName):
                    self._form(resources, args[-1].value, ctm)
            elif op in ("BMC", "BDC"):
                mark = self._mcid(resources, args[-1]) if op == "BDC" and args else None
                if self._actual is None and op == "BDC" and args:
                    text = self._actual_text(resources, args[-1])
                    if text is not None:
                        self._actual, self._actual_chunk = (len(self._open), text), -1
                self._open.append(mark if mark is not None else self._open[-1] if self._open else None)
            elif op == "EMC":
                if len(self._open) > base:
                    self._open.pop()
                    self._close_actual()
        del self._open[base:]
        self._close_actual()

    def _close_actual(self) -> None:
        if self._actual is not None and len(self._open) <= self._actual[0]:
            self._actual = None

    def _properties(self, resources: PdfDictionary | None, properties: PdfObject) -> PdfObject | None:
        """A property list, given itself or by its name in the resources."""
        r = self.reader.resolve
        if isinstance(properties, PdfName):
            lists = r(resources.get("Properties")) if resources is not None else None
            return r(lists.get(properties.value)) if isinstance(lists, PdfDictionary) else None
        return properties

    def _actual_text(self, resources: PdfDictionary | None, properties: PdfObject) -> str | None:
        """The text that marked content stands for, if its property list says so."""
        found = self._properties(resources, properties)
        text = self.reader.resolve(found.get("ActualText")) if isinstance(found, PdfDictionary) else None
        if not isinstance(text, PdfString):
            return None
        self.count_bytes(len(text.value))  # a short name may stand for a long text, any number of times
        return text.to_text()

    def _mcid(self, resources: PdfDictionary | None, properties: PdfObject) -> tuple[int, int] | None:
        """The marked content a property list, or the name of one, identifies (14.7.4.2)."""
        r = self.reader.resolve
        properties = self._properties(resources, properties)  # type: ignore[assignment]
        mcid = r(properties.get("MCID")) if isinstance(properties, PdfDictionary) else None
        if not isinstance(mcid, PdfInteger):
            return None
        return self._form_stack[-1] if self._form_stack else 0, mcid.value

    def _show(self, data: bytes, ts: _TextState, tm: Matrix, ctm: Matrix) -> Matrix:
        font = ts.font
        if font is None or not data:
            return tm
        self.count(len(data) // 4)
        parts = []
        units = 0  # of long texts that single codes stand for
        size, scale, char_spacing, word_spacing = ts.size, ts.scale, ts.char_spacing, ts.word_spacing
        vertical = font.vertical
        gap = min(font.space * 0.5, font.em * 0.125) if self._actual is None else math.inf
        start = a, b, c, d, e, f = tm
        whole = True
        for _, text, advance, space, long, _ in font.glyphs(data):
            if text:
                parts.append(text)
                units += long
            elif text is None and abs(advance) > gap:
                # Nothing says what this glyph stands for, but it leaves a gap: what follows is another piece.
                here = (a, b, c, d, e, f)
                if parts:
                    self.count(1)
                    self._add("".join(parts), ts, start, here, ctm)
                    parts, whole = [], False
                start = a, b, c, d, e, f = ts.moved(advance * size + (char_spacing + (word_spacing if space else 0.0)), here)
                continue
            tx, ty = advance * size + (char_spacing + (word_spacing if space else 0.0)), 0.0
            if vertical:
                tx, ty = 0.0, tx
            else:
                tx *= scale
            # tm = ts.moved(tx, tm), written out: the same arithmetic, without a call a glyph.
            a, b, c, d, e, f = (1.0 * a + 0.0 * c, 1.0 * b + 0.0 * d, 0.0 * a + 1.0 * c, 0.0 * b + 1.0 * d,
                                tx * a + ty * c + e, tx * b + ty * d + f)
        self.count(units // 4)
        end = (a, b, c, d, e, f)
        if parts or whole:
            self._add("".join(parts), ts, start if parts else tm, end, ctm)
        return end

    def _add(self, text: str, ts: _TextState, tm: Matrix, end_tm: Matrix, ctm: Matrix) -> None:
        """Keep text that starts at one text matrix, and ends at the other."""
        font = ts.font
        size_matrix = (ts.size * ts.scale, 0.0, 0.0, ts.size, 0.0, ts.rise)
        start, end = _multiply(_multiply(size_matrix, tm), ctm), _multiply(_multiply(size_matrix, end_tm), ctm)
        # The size on the page: the length of the text space's vertical unit.
        size = _length(start[2], start[3]) * font.em
        along = (-start[2], -start[3]) if font.vertical else (start[0], start[1])  # the line, but for its length
        space_width = font.space * _length(*along)
        if not math.isfinite(start[4] + start[5] + end[4] + end[5] + size + space_width):
            return  # so far out, or so large, that numbers cannot say where it is
        rise_x, rise_y = ts.rise * (tm[2] * ctm[0] + tm[3] * ctm[2]), ts.rise * (tm[2] * ctm[1] + tm[3] * ctm[3])
        if self._actual is not None:
            if self._actual_chunk >= 0:  # the text is there already
                self._widen(self._actual_chunk, start[4] - rise_x, start[5] - rise_y, end[4] - rise_x, end[5] - rise_y)
                return
            text = to_visual(self._actual[1])
            self._actual_chunk = len(self.chunks)
        self.chunks.append(TextChunk(text, start[4], start[5], end[4], end[5], size, space_width))
        self.marks.append(self._open[-1] if self._open else None)
        # Text without a size has the direction in which it goes.
        direction = _direction(*along) or _direction(end[4] - start[4], end[5] - start[5]) or (0.0, 0.0)
        self.places.append((self._line, rise_x, rise_y, direction))

    def _widen(self, index: int, x: float, y: float, end_x: float, end_y: float) -> None:
        """Make a chunk reach from (x, y) to (end_x, end_y) too, places on the line itself, if they are on its line."""
        chunk = self.chunks[index]
        _, rise_x, rise_y, _ = self.places[index]
        x, y, end_x, end_y = x + rise_x, y + rise_y, end_x + rise_x, end_y + rise_y
        dx, dy = end_x - x, end_y - y
        length = math.sqrt(dx * dx + dy * dy)
        if length <= 1e-9:
            return  # a mark
        ox, oy = dx / length, dy / length
        if abs(ox * (y - chunk.y) - oy * (x - chunk.x)) > 0.5 * chunk.size:
            return
        if ox * (x - chunk.x) + oy * (y - chunk.y) < 0:
            chunk = _placed(chunk, x, y, chunk.end_x, chunk.end_y)
        if ox * (end_x - chunk.end_x) + oy * (end_y - chunk.end_y) > 0:
            chunk = _placed(chunk, chunk.x, chunk.y, end_x, end_y)
        self.chunks[index] = chunk

    def pieces(self) -> list[tuple[TextChunk, tuple[int, int] | None]]:
        """The chunks, each with its marked content, where those that one line of the
        content shows without a space between them are one, on the line itself: marks
        go back over their letter, and connected letters may be above the line. What
        is shown twice, to look bold, is there once."""
        repeated = self._repeated()
        out: list[tuple[TextChunk, tuple[int, int] | None]] = []
        texts: list[list[str]] = []  # of each piece
        waiting: list[int] = []  # marks shown before the letter they are on
        last: tuple[int, tuple[int, int] | None] | None = None  # the line and marked content of the last piece
        ox = oy = end = 0.0  # its direction, and where it ends, in that direction from where it started
        for i in range(len(self.chunks) + 1):
            place = (self.places[i][0], self.marks[i]) if i < len(self.chunks) else None
            if waiting and (self.places[waiting[0]][0], self.marks[waiting[0]]) != place:  # no letter came
                out.append((self._on_line(waiting[0]), self.marks[waiting[0]]))
                texts.append([self.chunks[k].text for k in waiting])
                waiting = []
                last = None
            if place is None or not self.chunks[i].text or i in repeated:
                continue
            chunk = self._on_line(i)
            dx, dy = self.places[i][3]
            width = dx * (chunk.end_x - chunk.x) + dy * (chunk.end_y - chunk.y)
            is_mark = width <= 1e-9 or is_marks(chunk.text)  # or it goes back
            if last == place:
                first = out[-1][0]
                start = ox * (chunk.x - first.x) + oy * (chunk.y - first.y)
                if 0.0 <= start <= end + chunk._gap():
                    stop = ox * (chunk.end_x - first.x) + oy * (chunk.end_y - first.y)
                    if stop > end and not is_mark:
                        end = stop
                        out[-1] = _placed(first, first.x, first.y, chunk.end_x, chunk.end_y), place[1]
                    texts[-1] += _marked([self.chunks[k].text for k in waiting], chunk.text)
                    waiting = []
                    continue
            if is_mark:
                waiting.append(i)
                continue
            out.append((chunk, place[1]))
            texts.append(_marked([self.chunks[k].text for k in waiting], chunk.text))
            waiting = []
            last, ox, oy, end = place, dx, dy, width
        return [(TextChunk("".join(text), chunk.x, chunk.y, chunk.end_x, chunk.end_y, chunk.size, chunk.space_width),
                 mark) for (chunk, mark), text in zip(out, texts)]

    def _repeated(self) -> set[int]:
        """The chunks that show the same text as one before them, of the same size and at nearly the same place."""
        kinds: dict[tuple, list[int]] = defaultdict(list)
        for i, (chunk, mark) in enumerate(zip(self.chunks, self.marks)):
            kinds[chunk.text, chunk.size, chunk.space_width, mark].append(i)
        chunks, floor = self.chunks, math.floor
        repeated: set[int] = set()
        before: dict[int, int] = {}  # for a chunk that counts, the one before it in its square of the page
        for (_, size, space_width, _), which in kinds.items():
            if len(which) == 1 or not (size > 0 and space_width > 0):
                continue
            near = _NEAR * min(size, 4 * space_width)
            side = 4 * near
            if side == math.inf:
                continue
            last: dict[int, int] = {}  # in each square, by its numbers across and up
            for i in which:
                x, y = chunks[i].x, chunks[i].y
                if not (abs(x) < 1e9 * side and abs(y) < 1e9 * side):
                    continue
                p, q, right, top = (floor((x - near) / side), floor((y - near) / side),
                                    floor((x + near) / side), floor((y + near) / side))
                squares = [(p << 32) + q]
                if right != p:
                    squares.append((right << 32) + q)
                if top != q:
                    squares += [square + 1 for square in squares]
                for square in squares:
                    other = last.get(square, -1)
                    while other >= 0:
                        dx, dy = x - chunks[other].x, y - chunks[other].y
                        if dx * dx + dy * dy <= near * near:
                            repeated.add(i)
                            break
                        other = before.get(other, -1)
                if i not in repeated:
                    square = (floor(x / side) << 32) + floor(y / side)
                    if square in last:
                        before[i] = last[square]
                    last[square] = i
        return repeated

    def _on_line(self, index: int) -> TextChunk:
        """A chunk as it would be without text rise."""
        chunk = self.chunks[index]
        _, x, y, _ = self.places[index]
        if x == 0.0 and y == 0.0:
            return chunk
        return _placed(chunk, chunk.x - x, chunk.y - y, chunk.end_x - x, chunk.end_y - y)

    def form_text(self, form: PdfObject | None) -> str:
        """The text that a form XObject shows by itself, in reading order. The limits of a page are for all
        the forms that are asked for together."""
        for of_last in (self.chunks, self.marks, self.places, self._open):
            of_last.clear()  # type: ignore[attr-defined]
        self._actual = None
        if form is not None:
            self._form(PdfDictionary({"XObject": PdfDictionary({"X": form})}), "X", _IDENTITY)
        return _layout([chunk for chunk, _ in self.pieces()])

    def _font(self, resources: PdfDictionary | None, name: str, default: PdfDictionary | None = None) -> Font | None:
        """The font with a name in the resources, or ``default`` if it is not there; None if it cannot be read."""
        r = self.reader.resolve
        fonts = r(resources.get("Font")) if resources is not None else None
        font = r(fonts.get(name)) if isinstance(fonts, PdfDictionary) else default
        if not isinstance(font, PdfDictionary):
            font = default
        return None if font is None else self._load(font)

    def graphics_state(self, resources: PdfDictionary | None, args: list[PdfObject]) -> PdfDictionary | None:
        """The graphics state parameters that a ``gs`` operation names."""
        r = self.reader.resolve
        states = r(resources.get("ExtGState")) if resources is not None else None
        if not isinstance(states, PdfDictionary) or not args or not isinstance(args[-1], PdfName):
            return None
        state = r(states.get(args[-1].value))
        return state if isinstance(state, PdfDictionary) else None

    def set_font(self, ts: _TextState, state: PdfDictionary | None) -> None:
        """The font and size that graphics state parameters may set (8.4.5)."""
        r = self.reader.resolve
        entry = r(state.get("Font")) if state is not None else None
        if isinstance(entry, PdfArray) and len(entry) == 2:
            font, size = r(entry[0]), number(r(entry[1]))
            if isinstance(font, PdfDictionary) and size is not None:
                ts.font, ts.size = self._load(font), size

    def _load(self, font: PdfDictionary) -> Font | None:
        entry = self._fonts.get(id(font))
        if entry is None:
            self.count(_FONT_WORK)
            try:
                entry = (font, Font(self.reader, font, self))
            except PdfError:
                self.count(0)  # fails again if the font took more than the page may
                self.count_bytes(0)
                entry = (font, None)
            self._fonts[id(font)] = entry
        return entry[1]

    def _form(self, resources: PdfDictionary | None, name: str, ctm: Matrix) -> None:
        r = self.reader.resolve
        xobjects = r(resources.get("XObject")) if resources is not None else None
        if not isinstance(xobjects, PdfDictionary):
            return
        ref = xobjects.get(name)
        form = r(ref)
        if not isinstance(form, PdfStream) or form.dictionary.get("Subtype") != PdfName("Form"):
            return
        key = ref.number if isinstance(ref, PdfReference) else -1
        if key in self._form_stack or len(self._form_stack) >= _MAX_FORM_DEPTH:
            return  # a form that draws itself, or nesting too deep
        matrix = form_matrix(self.reader, form)
        own = r(form.dictionary.get("Resources"))
        data = self.decoded(form)
        if data is None:
            return
        self._form_stack.append(key)
        try:
            self.run(data, own if isinstance(own, PdfDictionary) else resources, _multiply(matrix, ctm))
        finally:
            self._form_stack.pop()


def _marked(before: list[str], text: str) -> list[str]:
    """``text`` with the marks that were shown before it, which are on its first
    letter. They follow that letter, but in right-to-left text, as seen from left
    to right, it follows them."""
    if not before or is_rtl(text):
        return [*before, text]
    marks = [mark for mark in before if is_marks(mark)]
    return [*(other for other in before if not is_marks(other)), text[0], *marks, text[1:]]


def _numbers(args: list[PdfObject], count: int) -> list[float] | None:
    if len(args) < count:
        return None
    values = [number(a) for a in args[-count:]]
    if any(v is None for v in values):
        return None
    return values  # type: ignore[return-value]


def _matrix(args: list[PdfObject]) -> Matrix | None:
    values = _numbers(args, 6)
    return tuple(values) if values is not None else None


def form_matrix(reader: "PdfReader", form: PdfStream) -> Matrix:
    """A form's matrix: the first six numbers of its ``Matrix`` array (8.10.2)."""
    array = reader.resolve(form.dictionary.get("Matrix"))
    values = [reader.resolve(array[i]) for i in range(6)] if isinstance(array, PdfArray) and len(array) >= 6 else []
    return _matrix(values) or _IDENTITY


# -- reading order ---------------------------------------------------------------------

def _length(x: float, y: float) -> float:
    """The length of a vector, to the last digit the same in every language, as math.hypot is not."""
    return math.sqrt(x * x + y * y)


def _along(place: float) -> float:
    """A place on a line, to a millionth of a point: what starts at the same place in slanted text must not get
    another order by what is lost in turning it."""
    return math.floor(place * 1e6 + 0.5) / 1e6 if abs(place) < 1e9 else place


def _layout(chunks: list[TextChunk]) -> str:
    """Put chunks in reading order: by direction, then lines top to bottom, then left to right."""
    placed = []
    for index, chunk in enumerate(chunks):
        if not chunk.text:
            continue
        dx, dy = chunk.end_x - chunk.x, chunk.end_y - chunk.y
        length = _length(dx, dy)
        ox, oy = (dx / length, dy / length) if length > 1e-9 else (1.0, 0.0)
        # Text direction in whole degrees, so slightly rotated text shares a direction.
        # (floor(x + 0.5) here and + 0.0 below give the same results in Java and .NET,
        # whose rounding and ordering of -0.0 differ from Python's.)
        direction = math.floor(math.atan2(oy, ox) * 180.0 / math.pi + 0.5) % 360
        # Distance from the line through the origin, perpendicular to the text: lines.
        perpendicular = ox * chunk.y - oy * chunk.x
        start = _along(ox * chunk.x + oy * chunk.y)
        end = _along(ox * chunk.end_x + oy * chunk.end_y)
        placed.append((direction, 0.0 - perpendicular + 0.0, start, index, end, chunk))
    placed.sort(key=lambda p: (p[0], p[1], p[2], p[3]))

    lines: list[list[tuple]] = []
    line_direction = None
    line_position = 0.0
    line_size = 0.0
    for item in placed:
        direction, position, _, _, _, chunk = item
        # Half of the larger size, as for raised text, but a large initial does not draw in the lines beside it.
        tolerance = min(max(line_size, chunk.size) * 0.5, min(line_size, chunk.size))
        if lines and direction == line_direction and position - line_position <= tolerance:
            lines[-1].append(item)
            line_size = max(line_size, chunk.size)
        else:
            lines.append([item])
            line_direction, line_position, line_size = direction, position, chunk.size

    out = []
    for line in lines:
        line.sort(key=lambda p: (p[2], p[3]))
        text = ""
        marks: list[str] = []  # that the letter after them is under
        previous_end = None
        for i, (_, _, start, _, end, chunk) in enumerate(line):
            if previous_end is not None and text and not text.endswith(" ") and not chunk.text.startswith(" "):
                if start - previous_end > chunk._gap() and not is_sign(ord(chunk.text[0])):
                    text += " "
            following = line[i + 1][2] if i + 1 < len(line) else None
            if following is not None and (following < end or not text and following == end) and is_marks(chunk.text):
                marks.append(chunk.text)
            else:
                text += "".join(_marked(marks, chunk.text))
                marks = []
            previous_end = end if previous_end is None else max(previous_end, end)
        out.append(to_logical(text))
    return "\n".join(out)


def extract_chunks(reader: "PdfReader", page: PdfDictionary) -> list[TextChunk]:
    """The text on a page, as chunks in the order the content draws them."""
    return _extract(reader, page).chunks


def _extract(reader: "PdfReader", page: PdfDictionary) -> _Extractor:
    resources = _inherited(reader, page, "Resources")
    extractor = _Extractor(reader)
    extractor.run(page_content(reader, page), resources if isinstance(resources, PdfDictionary) else None, _IDENTITY)
    return extractor


def page_content(reader: "PdfReader", page: PdfDictionary) -> bytes:
    """A page's content streams as one (7.8.2)."""
    contents = reader.resolve(page.get("Contents"))
    data = bytearray()
    decoded: dict[int, tuple[PdfStream, bytes]] = {}  # a page may list one stream many times
    for item in contents if isinstance(contents, PdfArray) else [contents]:
        stream = reader.resolve(item)
        if isinstance(stream, PdfStream):
            if id(stream) not in decoded:
                decoded[id(stream)] = (stream, reader.decode_stream(stream))
            part = decoded[id(stream)][1]
            if len(data) + len(part) + 1 > MAX_CONTENT_BYTES:
                raise PdfSyntaxError(f"page content runs more than {MAX_CONTENT_BYTES} bytes")
            data += part
            data += b"\n"  # streams split at token boundaries
    return bytes(data)


def extract_text(reader: "PdfReader", page: PdfDictionary) -> str:
    """The text on a page, in reading order, one line per line of text."""
    return _layout([chunk for chunk, _ in _extract(reader, page).pieces()])


def _inherited(reader: "PdfReader", page: PdfDictionary, key: str) -> PdfObject | None:
    node: PdfObject | None = page
    seen: set[int] = set()
    for _ in range(64):
        if not isinstance(node, PdfDictionary):
            return None
        if key in node:
            return reader.resolve(node[key])
        parent = node.get("Parent")
        if not isinstance(parent, PdfReference) or parent.number in seen:
            return None
        seen.add(parent.number)
        node = reader.resolve(parent)
    return None
