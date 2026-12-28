"""Redaction: removing what lies in areas of a page, not just covering it.

For each page with areas to redact, the page's content is rewritten:

* Glyphs that touch an area are taken out of the text, and the text after
  them keeps its place (a ``TJ`` adjustment stands in for each glyph taken out).
  A glyph's box runs from 0.2 em below its baseline to 0.8 em above it, across
  its advance width; in vertical lines it is as wide as the glyph, and as high
  as its advance.
* Images under an area have the pixels under it set to zero when they can be
  decoded (8-bit gray, RGB or CMYK, by any filter pdflib decodes, or
  1-bit of one component); others are removed whole. Inline images under an area are
  removed whole.
* Subpaths under an area are removed, except that filled rectangles of a page
  that is not rotated or skewed keep the parts outside the areas.
* Forms (XObjects) that reach into an area are rewritten the same way, as new
  copies; the originals are left for other pages that use them. So are the
  forms that soft masks are made of, and the cells of tiling patterns that
  paint under an area, unless a whole cell shows elsewhere in what they paint.
  What the page paints elsewhere with such a pattern gets a copy without what
  is under the areas too: it does not show that, but would keep it in the file.
* Gradients (``sh``) are clipped to what is outside the areas; those that can
  be a picture, made of a mesh or a table, are removed whole.
* Subpaths of a clip that lie inside an area are removed.

Then the areas are painted over (black by default). The editor removes the
annotations under the areas (by their rectangles and the points they are drawn
through) and the page's thumbnail, and refuses form fields
under them and incremental saves, which would keep the old content in the file.

What says in words what was removed goes too: the alternate and actual text,
expansions and titles of the marked content something was removed from, and of
its structure elements and those around them (:func:`redact_structure`).
"""

from __future__ import annotations

import itertools
import math
from typing import TYPE_CHECKING, Callable, NamedTuple

from ._content import operations
from ._fonts import _BOTTOM, _TOP, Area
from ._fonts import EVERYWHERE as _EVERYWHERE
from ._fonts import bounds as _bounds
from ._fonts import mapped as _box
from ._fonts import number as _number
from ._originals import held_by
from .content import _num
from .errors import PdfError, PdfSyntaxError
from .filters import flate_encode
from .objects import (
    PdfArray,
    PdfBoolean,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfNull,
    PdfObject,
    PdfReference,
    PdfStream,
    PdfString,
)
from .page_images import SPACES, _Lookups, _names, jpx_size, sized
from .text import (
    Matrix,
    _IDENTITY,
    _Extractor,
    _length,
    _matrix,
    _multiply,
    _numbers,
    _TextState,
    form_matrix,
)

if TYPE_CHECKING:
    from .reader import PdfReader

_MAX_FORM_DEPTH = 16
_MAX_STATE_DEPTH = 256
_PAINT = {"S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n"}
_STROKES = {"S", "s", "B", "B*", "b", "b*"}
_FILLS = {"f", "F", "f*", "B", "B*", "b", "b*"}
#: The operators that set the color to fill and to stroke with (8.6.8).
_FILL_COLORS = {"g", "rg", "k", "cs", "sc", "scn"}
_STROKE_COLORS = {"G", "RG", "K", "CS", "SC", "SCN"}
_NOWHERE: Area = (math.inf, math.inf, -math.inf, -math.inf)
#: A gradient that nothing clips is clipped to this far from the origin.
_FAR = 100_000.0
#: The cell of a pattern that is under the areas more often than this is emptied.
_MAX_CELLS = 16
#: How often a page is done, to find the patterns that something is removed from after they are used as they are.
_MAX_PASSES = 4


def _apply(m: Matrix, x: float, y: float) -> tuple[float, float]:
    a, b, c, d, e, f = m
    return x * a + y * c + e, x * b + y * d + f


def _further(loose: Area | None, x: float, y: float) -> Area:
    """How far from its place text may be, if it was as far as ``loose`` and may be up to (x, y) further on."""
    x0, y0, x1, y1 = loose or (0.0, 0.0, 0.0, 0.0)
    return x0 + min(x, 0.0), y0 + min(y, 0.0), x1 + max(x, 0.0), y1 + max(y, 0.0)


def _hits(box: Area, areas: list[Area]) -> bool:
    return any(box[0] <= a[2] and a[0] <= box[2] and box[1] <= a[3] and a[1] <= box[3] for a in areas)


def _invert(m: Matrix) -> Matrix | None:
    a, b, c, d, e, f = m
    det = a * d - b * c
    if abs(det) < 1e-12:
        return None
    inverse = d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det
    return inverse if math.isfinite(det) and all(map(math.isfinite, inverse)) else None


def _subtract(rect: Area, areas: list[Area]) -> list[Area]:
    """What is left of ``rect`` outside ``areas``, as rectangles."""
    pieces = [rect]
    for a in areas:
        out = []
        for x0, y0, x1, y1 in pieces:
            if not (x0 < a[2] and a[0] < x1 and y0 < a[3] and a[1] < y1):
                out.append((x0, y0, x1, y1))
                continue
            if y0 < a[1]:
                out.append((x0, y0, x1, a[1]))
            if a[3] < y1:
                out.append((x0, a[3], x1, y1))
            low, high = max(y0, a[1]), min(y1, a[3])
            if x0 < a[0]:
                out.append((x0, low, a[0], high))
            if a[2] < x1:
                out.append((a[2], low, x1, high))
        pieces = out
    return pieces


def _around(*areas: Area) -> Area:
    """The bounds of some rectangles."""
    return (min(a[0] for a in areas), min(a[1] for a in areas), max(a[2] for a in areas), max(a[3] for a in areas))


def _meet(a: Area, b: Area) -> Area:
    """Where two rectangles overlap: of no size if they do not."""
    x0, y0 = max(a[0], b[0]), max(a[1], b[1])
    return x0, y0, max(x0, min(a[2], b[2])), max(y0, min(a[3], b[3]))


def _hex(data: bytes) -> bytes:
    return b"<" + data.hex().upper().encode() + b">"


#: Entries of property lists (14.6) and structure elements (14.7.2) that can repeat their content.
_WORDS = ("Alt", "ActualText", "E", "T", "Contents", "Phoneme", "AF")
_MAX_NODES = 1_000_000
#: Not for a copy with other data: how the old data was stored, and what describes, holds or replaces the original.
_STALE = ("Filter", "DecodeParms", "Length", "PieceInfo", "Metadata", "AF", "Ref")


class _Mark:
    """Marked content open while the content is rewritten: the form it is in and
    its MCID, where its BDC operation is in the output, and its property list."""

    __slots__ = ("key", "start", "end", "tag", "properties", "name", "hit")

    def __init__(self, key: tuple[int, int] | None, start: int, end: int, tag: PdfObject,
                 properties: PdfDictionary | None, name: str | None) -> None:
        self.key = key
        self.start = start
        self.end = end
        self.tag = tag
        self.properties = properties
        self.name = name
        self.hit = False  # whether something in it was removed


class _Subpath:
    __slots__ = ("raw", "points", "rect", "ctm")

    def __init__(self, ctm: Matrix) -> None:
        self.raw: list[bytes] = []
        self.points: list[tuple[float, float]] = []  # on the page
        self.rect: tuple[float, float, float, float] | None = None  # x, y, w, h of a lone "re"
        self.ctm = ctm


class _Ink(NamedTuple):
    """A pattern to paint with. Its operation is written when something is painted with it."""

    name: str
    before: bytes  # the operands before the name: the color of an uncolored pattern
    op: bytes
    pattern: PdfObject
    number: int  # of its object
    written: str | None = None  # the pattern the content written so far has set


class _Left(NamedTuple):
    """What stays painted of a path: the bounds of its parts, and whether it fills them and all of them shows."""

    pieces: list[Area]
    exact: bool


class _Names:
    """The resources of one kind, such as XObjects, that a content stream uses, and those in place of its own."""

    def __init__(self, own: PdfObject) -> None:
        self.own = own if isinstance(own, PdfDictionary) else PdfDictionary()
        self.kept: set[str] = set()  # still used as they are
        self.dropped: set[str] = set()  # used no more, or replaced by copies
        self.added: dict[str, PdfReference] = {}
        self._names: dict[int, str] = {}  # by object number
        self._last: dict[str, int] = {}  # the last number given to each of the content's own names

    def new(self, name: str, ref: PdfReference) -> str:
        """The name of ``ref``, which is used in place of ``name``."""
        if ref.number not in self._names:
            number = self._last.get(name, 0) + 1
            while f"{name}R{number}" in self.own or f"{name}R{number}" in self.added:
                number += 1
            self._last[name] = number
            self._names[ref.number] = f"{name}R{number}"
            self.added[f"{name}R{number}"] = ref
        return self._names[ref.number]


class _Raster:
    """The samples of an image or a mask that can be blanked: components of 8 bits, or one of 1 bit."""

    __slots__ = ("stream", "width", "height", "components", "bits", "codec")

    def __init__(self, stream: PdfStream, width: int, height: int, components: int, bits: int, codec: bool) -> None:
        self.stream = stream
        self.width = width
        self.height = height
        self.components = components
        self.bits = bits
        self.codec = codec  # whether its last filter decodes a sample at a time

    @property
    def size(self) -> int:
        return self.width * self.height * self.components if self.bits == 8 else (self.width + 7) // 8 * self.height

    def blank(self, samples: bytearray, u0: float, v0: float, u1: float, v1: float) -> None:
        """Zero the samples in a part of the image's unit square."""
        if self.bits == 8:
            _blank(samples, self.width, self.height, self.components, u0, v0, u1, v1)
        else:
            _blank_bits(samples, self.width, self.height, u0, v0, u1, v1)


class _Picture:
    """An image that can be blanked, wherever it is drawn, and its masks."""

    __slots__ = ("image", "smask", "stencil", "jpx")

    def __init__(self, image: _Raster, jpx: bool) -> None:
        self.image = image
        self.smask: _Raster | None = None
        self.stencil: _Raster | None = None
        self.jpx = jpx


class Traces:
    """What redacting a page leaves to do in the structure tree and in other resources."""

    __slots__ = ("hit_marks", "replaced", "gone")

    def __init__(self) -> None:
        #: The marked content something was removed from: the form's object number (0 for the page) and MCID.
        self.hit_marks: set[tuple[int, int]] = set()
        #: What images and forms the page drew are now, by object number: a copy, or None for no more.
        self.replaced: dict[int, PdfReference | None] = {}
        #: The object numbers of the resources that something was removed from, or that are drawn no more.
        self.gone: set[int] = set()


class Redactor:
    """Rewrites content streams without what lies in ``areas``.

    ``add`` makes an object of the new file, and ``copied`` counts what is copied from the old one:
    many copies can be made of one big object."""

    def __init__(self, reader: "PdfReader", areas: list[Area], add: Callable[[PdfObject], PdfReference],
                 copied: Callable[[PdfObject], None], page: Area = _EVERYWHERE,
                 found: dict[int, PdfObject] | None = None) -> None:
        self.reader = reader
        self.areas = areas
        self.page = page  # the part of the page that shows
        self.add = add
        self.copied = copied
        self.traces = Traces()
        self.extractor = _Extractor(reader)  # fonts, decoded forms and the limits on work
        self.extractor.texts = False
        # The images seen, by id (kept, so the id stays its own): None if they cannot be blanked.
        self._pictures: dict[int, tuple[PdfStream, _Picture | None]] = {}
        # The samples of the last image, soft mask and stencil mask; and how much they all decoded to.
        self._last: list[tuple[PdfStream, bytes | None] | None] = [None, None, None]
        self._lookups = _Lookups()
        self._forms: list[int] = []
        # Copies made, by stream and matrix: an image or form drawn again the same way is copied
        # once (None: drawn no more).
        self._copies: dict[tuple[int, bool, tuple[float, ...]], PdfReference | None] = {}
        self._marks: list[_Mark] = []  # the marked content open now, through the forms being rewritten
        self._removals = 0  # how often something was removed
        self._emptied: set[tuple[int, bool, tuple[float, ...]]] = set()  # the copies that something was removed from
        # Copies of patterns by the cells under the areas, and of graphics states by the matrix; None if
        # nothing in them is under the areas. With the originals, so that their ids stay their own.
        self._cells: dict[tuple, tuple[PdfObject, PdfReference | None]] = {}
        self._states: dict[tuple, tuple[PdfObject, PdfReference | None]] = {}
        # Patterns and meshes that something was removed from, and those used as they are, by id. One that is
        # used as it is before something is removed from it means that the page has to be done again.
        self.found: dict[int, PdfObject] = found if found is not None else {}
        self._plain: dict[int, PdfObject] = {}
        self.again = False

    def _removed(self) -> None:
        """Notes that something was removed from the marked content open now."""
        self._removals += 1
        for mark in reversed(self._marks):
            if mark.hit:
                break  # and so are those around it
            mark.hit = True
            if mark.key is not None:
                self.traces.hit_marks.add(mark.key)

    def _mark(self, op: str, args: list[PdfObject], resources: PdfDictionary | None, start: int, end: int) -> _Mark:
        r = self.reader.resolve
        properties: PdfObject | None = args[-1] if op == "BDC" and args else None
        name = None
        if isinstance(properties, PdfName):
            name = properties.value
            lists = r(resources.get("Properties")) if resources is not None else None
            properties = r(lists.get(name)) if isinstance(lists, PdfDictionary) else None
        if not isinstance(properties, PdfDictionary):
            return _Mark(None, start, end, args[0] if args else PdfName("Span"), None, None)
        mcid = r(properties.get("MCID"))
        key = (self._forms[-1] if self._forms else 0, mcid.value) if isinstance(mcid, PdfInteger) else None
        return _Mark(key, start, end, args[0], properties, name)

    # -- content -------------------------------------------------------------------

    def run(self, data: bytes, resources: PdfDictionary | None, ctm: Matrix, visible: Area = _EVERYWHERE,
            clear: bool = False            ) -> tuple[bytes, PdfDictionary | None]:
        """``data`` without what lies in the areas, and the resources it needs: None if they are ``resources``
        unchanged, else a new dictionary. It shows in ``visible`` only, and in all of it if it is ``clear``."""
        r = self.reader.resolve
        out = bytearray()
        names = {kind: _Names(r(resources.get(kind)) if resources is not None else PdfNull())
                 for kind in ("XObject", "Pattern", "ExtGState", "Shading")}
        origin = ctm  # where patterns start (8.7.3.1)
        fill: _Ink | None = None
        stroke: _Ink | None = None
        stack: list[tuple[Matrix, _TextState, float, Area, bool, _Ink | None, _Ink | None]] = []
        ts = _TextState()
        tm = tlm = _IDENTITY
        loose: Area | None = None  # how far from there text may be, if something before it has no known width
        line_width = 1.0
        path: list[_Subpath] = []
        corner: tuple[float, float] | None = None  # where a path goes on after a rectangle
        clip = b""
        base = len(self._marks)
        marks: list[_Mark] = []  # with property lists, in this content
        kept_lists: set[str] = set()  # property lists still used as they are
        self.extractor.count_bytes(len(data))
        for op, args, start, end, length in operations(data):
            self.extractor.count(1 + length // 8)
            raw = data[start:end]
            if op in ("m", "l", "c", "v", "y", "h", "re"):
                if op == "m" or op == "re" or not path:
                    path.append(_Subpath(ctm))
                sub = path[-1]
                if not sub.raw and len(path) > 1 and op not in ("m", "re") and corner is not None:
                    sub.points.append(corner)
                sub.raw.append(raw)
                nums = [_number(a) for a in args]
                coords = [v for v in nums if v is not None]
                if op == "re" and len(coords) >= 4:
                    x, y, w, h = coords[-4:]
                    sub.points += [_apply(ctm, px, py) for px, py in ((x, y), (x + w, y), (x, y + h), (x + w, y + h))]
                    sub.rect = (x, y, w, h)
                    corner = sub.points[0]
                    path.append(_Subpath(ctm))  # a rectangle closes its subpath (8.5.2.1)
                else:
                    sub.points += [_apply(ctm, coords[i], coords[i + 1]) for i in range(0, len(coords) - 1, 2)]
                continue
            if op in ("W", "W*"):
                clip = raw
                continue
            if op in _PAINT:
                painted, touched, pieces = self._paint(op, raw, path, clip, line_width)
                if fill and op in _FILLS or stroke and op in _STROKES:
                    left = _Left([_meet(piece, visible) for piece in pieces],
                                 clear and op not in _STROKES and self._lone(path) is not None)
                    if not pieces and touched != _NOWHERE:
                        left = None  # type: ignore[assignment]
                    if fill and op in _FILLS:
                        fill, setting = self._ink(fill, touched, left, origin, names["Pattern"])
                        out += setting
                    if stroke and op in _STROKES:
                        stroke, setting = self._ink(stroke, touched, left, origin, names["Pattern"])
                        out += setting
                out += painted
                if clip and any(sub.points for sub in path):
                    visible = _meet(visible, _around(*(self._reach(sub, 0.0) for sub in path)))
                    clear = clear and self._lone(path) is not None
                path, clip = [], b""
                continue
            if path:  # a path not painted: drop it, as viewers do
                path, clip = [], b""
            if op == "q":
                if len(stack) < _MAX_STATE_DEPTH:
                    stack.append((ctm, ts.copy(), line_width, visible, clear, fill, stroke))
            elif op == "Q":
                if stack:
                    ctm, ts, line_width, visible, clear, fill, stroke = stack.pop()
            elif op == "cm":
                m = _matrix(args)
                if m is not None:
                    ctm = _multiply(m, ctm)
            elif op == "w":
                value = _number(args[-1]) if args else None
                if value is not None:
                    line_width = value
            elif op in _FILL_COLORS or op in _STROKE_COLORS:
                ink = self._pattern_ink(args, op, names["Pattern"]) if op in ("scn", "SCN") else None
                if op in _FILL_COLORS:
                    fill = ink
                else:
                    stroke = ink
                if ink is not None:
                    continue
            elif op == "gs":
                state = self.extractor.graphics_state(resources, args)
                if state is not None:
                    self.extractor.set_font(ts, state)
                    value = _number(r(state.get("LW")))
                    if value is not None:
                        line_width = value
                    clear = clear and not isinstance(r(state.get("SMask")), PdfDictionary)
                    if not self._state(args[-1].value, state, resources, ctm, names["ExtGState"], out):  # type: ignore
                        continue
            elif op == "sh":
                if args and isinstance(args[-1], PdfName):
                    out += self._shade(raw, args[-1].value, ctm, visible, names["Shading"])
                    continue
            elif op == "BT":
                tm, loose = _IDENTITY, None
                tlm = tm
            elif op == "Tf":
                if len(args) >= 2 and isinstance(args[-2], PdfName):
                    ts.font = self.extractor._font(resources, args[-2].value)
                    size = _number(args[-1])
                    ts.size = size if size is not None else 0.0
            elif op in ("Tc", "Tw", "Tz", "TL", "Ts"):
                value = _number(args[-1]) if args else None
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
                    loose = None
            elif op == "Tm":
                m = _matrix(args)
                if m is not None:
                    tlm = tm = m
                    loose = None
            elif op == "T*":
                tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                loose = None
            elif op in ("Tj", "'", '"', "TJ"):
                prefix = b""
                if op in ("'", '"'):
                    loose = None
                if op == "'":
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                    prefix = b"T*\n"
                elif op == '"':
                    nums = _numbers(args[:2], 2) if len(args) >= 3 else None
                    if nums is not None:
                        ts.word_spacing, ts.char_spacing = nums
                        prefix = _num(nums[0]) + b" Tw " + _num(nums[1]) + b" Tc "
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                    prefix += b"T*\n"
                if not args:
                    continue
                items = args[-1] if op == "TJ" else PdfArray([args[-1]])
                if not isinstance(items, PdfArray):
                    continue
                tm, loose, replacement = self._show(items, ts, tm, loose, ctm)
                fill, stroke, setting = self._inks(fill, stroke, replacement is not None, origin, names["Pattern"],
                                                   replacement is None or b"<" in replacement)
                out += setting
                if replacement is None:
                    out += raw + b"\n"
                else:
                    out += prefix + replacement + b"\n"
                continue
            elif op == "Do":
                if args and isinstance(args[-1], PdfName):
                    name = args[-1].value
                    xobjects = names["XObject"]
                    kept = self._xobject(resources, name, ctm, xobjects, visible, clear)
                    (xobjects.kept if kept == name else xobjects.dropped).add(name)
                    if (fill or stroke) and self._takes_color(r(xobjects.own.get(name))):
                        fill, stroke, setting = self._inks(fill, stroke, kept != name, origin, names["Pattern"],
                                                           kept is not None)
                        out += setting
                    if kept is not None:
                        out += PdfName(kept).to_bytes() + b" Do\n"
                continue
            elif op == "BI":
                if _hits(_box(ctm, 0, 0, 1, 1), self.areas):
                    self._removed()
                    continue
                if (fill or stroke) and args and isinstance(args[0], PdfDictionary) and PdfBoolean(True) in (
                        r(args[0].get("IM")), r(args[0].get("ImageMask"))):
                    fill, stroke, setting = self._inks(fill, stroke, False, origin, names["Pattern"])
                    out += setting
            elif op in ("BMC", "BDC"):
                self._marks.append(self._mark(op, args, resources, len(out), len(out) + len(raw)))
                if self._marks[-1].properties is not None:
                    marks.append(self._marks[-1])
            elif op == "EMC":
                if len(self._marks) > base:
                    self._marks.pop()
            elif op == "DP":
                if args and isinstance(args[-1], PdfName):
                    kept_lists.add(args[-1].value)
            out += raw + b"\n"
        del self._marks[base:]
        content, new_lists = self._strip_marks(out, marks, kept_lists, resources)
        used = {}
        for kind, own in names.items():
            own.dropped -= own.kept
            if own.added or own.dropped:
                used[kind] = own
        if not used and not new_lists:
            return content, None
        # What is drawn no more leaves the resources, so that it leaves the file too
        # (unless something else still uses it).
        changed = self._copy(resources) if resources is not None else PdfDictionary()
        for kind, own in used.items():
            entries = self._copy(own.own)
            for name in own.dropped:
                self.traces.gone |= held_by(entries.pop(name, None), r)
            for name, ref in own.added.items():
                entries[name] = ref
            changed[kind] = entries
        if new_lists:
            lists = self._copy(r(changed["Properties"]))  # type: ignore[arg-type]
            for name, (new_name, properties) in new_lists.items():
                if name not in kept_lists:
                    lists.pop(name, None)
                lists[new_name] = properties
            changed["Properties"] = lists
        return content, changed

    def _copy(self, d: PdfDictionary) -> PdfDictionary:
        self.copied(d)
        return PdfDictionary(d)

    def _strip_marks(self, out: bytearray, marks: list[_Mark], kept: set[str], resources: PdfDictionary | None
                     ) -> tuple[bytes, dict[str, tuple[str, PdfDictionary]]]:
        """The content with the words taken out of the property lists of marked content that something
        was removed from. Lists named in the resources get stripped copies: by name, the copy and its name."""
        copies: dict[str, tuple[str, PdfDictionary]] = {}
        stripped = bytearray()
        at = 0
        for mark in marks:
            assert mark.properties is not None
            if not mark.hit or not any(key in mark.properties for key in _WORDS):
                if mark.name is not None:
                    kept.add(mark.name)
                continue
            stripped += out[at:mark.start] + mark.tag.to_bytes() + b" "
            at = mark.end
            if mark.name is None:
                stripped += _without_words(mark.properties).to_bytes() + b" BDC"
                continue
            if mark.name not in copies:
                assert resources is not None
                taken = self.reader.resolve(resources.get("Properties"))
                number = 1
                while f"{mark.name}R{number}" in taken:  # type: ignore[operator]
                    number += 1
                self.copied(mark.properties)
                copies[mark.name] = (f"{mark.name}R{number}", _without_words(mark.properties))
            stripped += PdfName(copies[mark.name][0]).to_bytes() + b" BDC"
        return bytes(stripped + out[at:]), copies

    # -- patterns, masks and gradients -------------------------------------------------

    def _pattern_ink(self, args: list[PdfObject], op: str, patterns: _Names) -> _Ink | None:
        if not args or not isinstance(args[-1], PdfName):
            return None
        ref = patterns.own.get(args[-1].value)
        pattern = self.reader.resolve(ref)
        if not isinstance(pattern, (PdfStream, PdfDictionary)):
            return None
        before = b"".join(arg.to_bytes() + b" " for arg in args[:-1])
        return _Ink(args[-1].value, before, op.encode(), pattern, ref.number if isinstance(ref, PdfReference) else -1)

    @staticmethod
    def _reach(sub: _Subpath, line_width: float) -> Area:
        """What painting a subpath can touch."""
        if not sub.points:
            return _NOWHERE
        a, b, c, d, _, _ = sub.ctm
        margin = line_width / 2 * max(_length(a, b), _length(c, d), 1e-9) if line_width else 0.0
        if not math.isfinite(margin):
            return _EVERYWHERE
        x0, y0, x1, y1 = _bounds([p[0] for p in sub.points], [p[1] for p in sub.points])
        return x0 - margin, y0 - margin, x1 + margin, y1 + margin

    @staticmethod
    def _lone(path: list[_Subpath]) -> _Subpath | None:
        """The rectangle that a path is, if it is one that is not rotated or skewed."""
        subs = [sub for sub in path if sub.raw]
        if len(subs) == 1 and subs[0].rect and abs(subs[0].ctm[1]) < 1e-9 and abs(subs[0].ctm[2]) < 1e-9:
            return subs[0]
        return None

    def _takes_color(self, stream: PdfObject) -> bool:
        """Whether an XObject paints with the color that is set where it is drawn."""
        if not isinstance(stream, PdfStream):
            return False
        mask = self.reader.resolve(stream.dictionary.get("ImageMask"))
        return mask == PdfBoolean(True) or stream.dictionary.get("Subtype") == PdfName("Form")

    def _inks(self, fill: _Ink | None, stroke: _Ink | None, hit: bool, origin: Matrix, patterns: _Names,
              left: bool = True) -> tuple[_Ink | None, _Ink | None, bytes]:
        """Both patterns, set for text or an XObject; ``hit`` if some of it is under the areas, and ``left`` if
        some is not."""
        setting = b""
        region = None if hit else _NOWHERE
        what = _Left([], False) if left else None
        if fill is not None:
            fill, setting = self._ink(fill, region, what, origin, patterns)
        if stroke is not None:
            stroke, more = self._ink(stroke, region, what, origin, patterns)
            setting += more
        return fill, stroke, setting

    def _ink(self, ink: _Ink, region: Area | None, left: _Left | None, origin: Matrix, patterns: _Names
             ) -> tuple[_Ink, bytes]:
        """The pattern to paint with, and the operation that sets it if it is not set. What was painted under the
        areas is in ``region``: nowhere, or not known if it is None. ``left`` is what stays painted, if any does."""
        hit = region is None or region != _NOWHERE
        name = ink.name
        picture = self._picture_of(ink.pattern)
        if hit or id(picture) in self.found:
            ref = self._pattern(ink, picture, region if hit else None, left, origin, hit)
            if ref is not None and left is not None:
                name = patterns.new(ink.name, ref)
        elif picture is not None:
            self._plain[id(picture)] = picture
        if left is None:
            patterns.dropped.add(ink.name)
            return ink, b""
        (patterns.kept if name == ink.name else patterns.dropped).add(ink.name)
        if name == ink.written:
            return ink, b""
        setting = ink.before + PdfName(name).to_bytes() + b" " + ink.op + b"\n"
        self.extractor.count(len(setting) // 8)  # one color can be set again after each Q
        return ink._replace(written=name), setting

    def _picture_of(self, pattern: PdfObject) -> PdfObject | None:
        """What can hold a picture in a pattern: a cell or a mesh; None for a gradient, as the path that it paints is
        cut or removed."""
        if isinstance(pattern, PdfStream):
            return pattern
        shading = self.reader.resolve(pattern.get("Shading"))  # type: ignore[attr-defined]
        return shading if self._can_be_picture(shading) else None

    def _found(self, picture: PdfObject) -> None:
        """Notes that something is removed from a pattern or mesh."""
        if id(picture) in self._plain and id(picture) not in self.found:
            self.again = True
        self.found[id(picture)] = picture

    def _pattern(self, ink: _Ink, picture: PdfObject | None, region: Area | None, left: _Left | None, origin: Matrix,
                 hit: bool) -> PdfReference | None:
        """The copy to use in place of a pattern; None if nothing in it is only under the areas. It is ``hit`` if
        what it paints is under them, or it was elsewhere."""
        if picture is None:
            return None
        r = self.reader.resolve
        pattern = ink.pattern
        cells: list[tuple[float, float]] | None = None
        matrix, box, step = _IDENTITY, _NOWHERE, (0.0, 0.0)
        if isinstance(pattern, PdfStream):
            matrix = _multiply(form_matrix(self.reader, pattern), origin)
            inverse = _invert(matrix)
            d = pattern.dictionary
            own = self._corners(d.get("BBox"))
            x_step, y_step = _number(r(d.get("XStep"))), _number(r(d.get("YStep")))
            if inverse is not None and own is not None and x_step and y_step:
                box, step = own, (abs(x_step), abs(y_step))
                cells = self._cells_hit(box, step, inverse, region)
                if cells is None and not hit:
                    return None  # it repeats too often to be only there
                # Small cells need only fit in the bounds of what is painted.
                if left is not None and (left.exact or cells is None):
                    if self._shows(box, step, matrix, inverse, left.pieces):
                        return None
        key = (id(pattern),) if cells is None else (id(pattern), matrix, *cells)
        if key not in self._cells:
            self._cells[key] = (pattern, self._cell(ink, matrix, box, step, cells))
        ref = self._cells[key][1]
        if ref is not None:
            self._found(picture)
        return ref

    def _corners(self, value: PdfObject | None) -> Area | None:
        """A rectangle's corners, the lower left one first; None if it is none."""
        r = self.reader.resolve
        array = r(value)
        nums = [_number(r(v)) for v in array] if isinstance(array, PdfArray) and len(array) == 4 else [None]
        if any(v is None for v in nums):
            return None
        x0, y0, x1, y1 = nums
        return min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1)  # type: ignore[type-var, return-value]

    def _can_be_picture(self, shading: PdfObject | None) -> bool:
        """Whether a shading is made of a mesh (a stream), or of a table with two inputs (8.7.4.5)."""
        r = self.reader.resolve
        shading = r(shading)
        if not isinstance(shading, PdfDictionary) or _number(r(shading.get("ShadingType"))) != 1:
            return isinstance(shading, PdfStream)
        value = r(shading.get("Function"))
        return any(isinstance(f, PdfStream) and _number(r(f.dictionary.get("FunctionType"))) == 0
                   for f in (map(r, value) if isinstance(value, PdfArray) else (value,)))

    def _shows(self, box: Area, step: tuple[float, float], matrix: Matrix, inverse: Matrix, pieces: list[Area]) -> bool:
        """Whether a whole cell shows in one of the pieces, by the cells around its middle."""
        self.extractor.count(len(pieces))
        for piece in pieces:
            piece = _meet(piece, self.page)
            x, y = _apply(inverse, (piece[0] + piece[2]) / 2, (piece[1] + piece[3]) / 2)
            i, j = (x - box[0]) / step[0], (y - box[1]) / step[1]
            if not (math.isfinite(i) and math.isfinite(j)):
                continue
            i, j = float(math.floor(i)), float(math.floor(j))
            for di in (-1.0, 0.0, 1.0):
                for dj in (-1.0, 0.0, 1.0):
                    place = (1.0, 0.0, 0.0, 1.0, (i + di) * step[0], (j + dj) * step[1])
                    cell = _box(_multiply(place, matrix), *box)
                    if piece[0] <= cell[0] and piece[1] <= cell[1] and cell[2] <= piece[2] and cell[3] <= piece[3]:
                        return True
        return False

    def _cells_hit(self, box: Area, step: tuple[float, float], inverse: Matrix, region: Area | None
                   ) -> list[tuple[float, float]] | None:
        """The cells, by column and row, that an area touches in ``region``; None if there are too many."""
        cells: dict[tuple[float, float], None] = {}
        for area in self.areas:
            if region is not None:
                if not _hits(region, [area]):
                    continue
                area = _meet(region, area)
            x0, y0, x1, y1 = _box(inverse, *area)
            ends = ((x0 - box[2]) / step[0], (x1 - box[0]) / step[0], (y0 - box[3]) / step[1], (y1 - box[1]) / step[1])
            if not all(map(math.isfinite, ends)):
                return None
            i0, j0 = float(math.ceil(ends[0])), float(math.ceil(ends[2]))
            columns, rows = float(math.floor(ends[1])) - i0 + 1, float(math.floor(ends[3])) - j0 + 1
            if columns * rows > _MAX_CELLS:
                return None
            cells.update(((i0 + i, j0 + j), None) for j in range(int(rows)) for i in range(int(columns)))
            if len(cells) > _MAX_CELLS:
                return None
        return list(cells)

    def _cell(self, ink: _Ink, matrix: Matrix, box: Area, step: tuple[float, float],
              cells: list[tuple[float, float]] | None              ) -> PdfReference | None:
        """A copy of a pattern without what is under the areas in ``cells``, or empty if they are None; None if
        nothing is."""
        pattern = ink.pattern
        if not isinstance(pattern, PdfStream):  # a mesh of colors, which can be a picture: a pattern that shows nothing
            self._removed()
            return self.add(PdfStream(b"", PdfDictionary({
                "Type": PdfName("Pattern"), "PatternType": 1, "PaintType": 1, "TilingType": 1, "BBox": [0, 0, 1, 1],
                "XStep": 1, "YStep": 1, "Resources": PdfDictionary()})))
        data = self.extractor.decoded(pattern) if cells is not None else None
        resources = self.reader.resolve(pattern.dictionary.get("Resources"))
        if data is None or not isinstance(resources, PdfDictionary) or ink.number in self._forms \
                or len(self._forms) >= _MAX_FORM_DEPTH:
            self._removed()
            data, resources = b"", PdfDictionary()
        else:
            before = self._removals
            self._forms.append(ink.number)
            try:
                for i, j in cells:  # type: ignore[union-attr]
                    place = _multiply((1.0, 0.0, 0.0, 1.0, i * step[0], j * step[1]), matrix)
                    data, changed = self.run(data, resources, place, _box(place, *box))
                    resources = changed if changed is not None else resources
            finally:
                self._forms.pop()
            if self._removals == before:
                return None
        d = self._fresh(pattern)
        d["Resources"] = resources
        return self.add(PdfStream(flate_encode(data), d))

    def _state(self, name: str, state: PdfDictionary, resources: PdfDictionary | None, ctm: Matrix, states: _Names,
               out: bytearray) -> bool:
        """Whether a graphics state can be used as it is. If its soft mask (11.6.5.2) draws under the areas,
        a copy is used, and the operation is written."""
        r = self.reader.resolve
        mask = r(state.get("SMask"))
        ref = mask.get("G") if isinstance(mask, PdfDictionary) else None
        form = r(ref)
        copy = None
        if isinstance(form, PdfStream):
            matrix = _multiply(form_matrix(self.reader, form), ctm)
            if _hits(self._form_box(form, matrix), self.areas):
                own = isinstance(r(form.dictionary.get("Resources")), PdfDictionary)
                key = (id(state), matrix) if own and all(map(math.isfinite, matrix)) else None
                if key is not None and key in self._states:
                    copy = self._states[key][1]
                else:
                    copy = self._masked(state, mask, form, ref, resources, matrix)  # type: ignore[arg-type]
                    if key is not None:
                        self._states[key] = (state, copy)
        if copy is None:
            states.kept.add(name)
            return True
        states.dropped.add(name)
        out += PdfName(states.new(name, copy)).to_bytes() + b" gs\n"
        return False

    def _masked(self, state: PdfDictionary, mask: PdfDictionary, form: PdfStream, ref: PdfObject,
                resources: PdfDictionary | None, matrix: Matrix) -> PdfReference | None:
        """A copy of a graphics state whose soft mask is without what is under the areas; None if nothing is."""
        before = self._removals
        number = ref.number if isinstance(ref, PdfReference) else -1
        drawn = None
        if number not in self._forms and len(self._forms) < _MAX_FORM_DEPTH:
            drawn = self._form(form, number, self.reader.resolve(form.dictionary.get("Resources")), resources, matrix,
                               False)
            if self._removals == before:
                return None
        if drawn is None:  # it cannot be read, or draws itself
            d = self._fresh(form)
            d["Resources"] = PdfDictionary()
            drawn = self.add(PdfStream(flate_encode(b""), d))
        state, mask = self._copy(state), self._copy(mask)
        mask["G"] = drawn
        state["SMask"] = mask
        return self.add(state)

    def _shade(self, raw: bytes, name: str, ctm: Matrix, visible: Area, shadings: _Names) -> bytes:
        """The operation that paints a gradient, clipped to what is outside the areas."""
        shading = self.reader.resolve(shadings.own.get(name))
        picture = self._can_be_picture(shading)
        if not _hits(visible, self.areas) and not (picture and id(shading) in self.found):
            if picture:
                self._plain[id(shading)] = shading
            shadings.kept.add(name)
            return raw + b"\n"
        self._removed()
        inverse = _invert(ctm)
        pieces: list[Area] = []
        if picture:
            self._found(shading)
        elif inverse is not None:
            pieces = _subtract(_meet(visible, (-_FAR, -_FAR, _FAR, _FAR)), self.areas)
        if not pieces:
            shadings.dropped.add(name)
            return b""
        shadings.kept.add(name)
        self.extractor.count(4 * len(pieces))
        out = b"q\n"
        for x0, y0, x1, y1 in pieces:
            for (x, y), op in zip(((x0, y0), (x1, y0), (x1, y1), (x0, y1)), (b" m ", b" l ", b" l ", b" l h\n")):
                x, y = _apply(inverse, x, y)  # type: ignore[arg-type]
                out += _num(x) + b" " + _num(y) + op
        return out + b"W n\n" + raw + b"\nQ\n"

    # -- paths ---------------------------------------------------------------------

    def _clipping(self, path: list[_Subpath]) -> bytes:
        """A path to clip with, without the subpaths that lie inside an area."""
        subpaths = [s for s in path if s.raw]
        kept: list[bytes] = []
        dropped = False
        for i, sub in enumerate(subpaths):
            x0, y0, x1, y1 = self._reach(sub, 0.0)
            goes_on = i + 1 < len(subpaths) and not subpaths[i + 1].raw[0].endswith((b"m", b"re"))
            if sub.points and not goes_on and any(a[0] <= x0 and a[1] <= y0 and x1 <= a[2] and y1 <= a[3]
                                                  for a in self.areas):
                dropped = True
            else:
                kept.extend(sub.raw)
        if dropped:
            self._removed()
        return b"\n".join(kept) if kept or not dropped else b"0 0 0 0 re"

    def _paint(self, op: str, raw: bytes, path: list[_Subpath], clip: bytes, line_width: float
               ) -> tuple[bytes, Area, list[Area]]:
        """The operations that paint what is outside the areas; the bounds of the subpaths that touched them; and
        those of what is left."""
        subpaths = [s for s in path if s.raw]
        whole = b"\n".join(raw for s in subpaths for raw in s.raw)
        clipping = self._clipping(path) if clip else whole
        if op == "n":
            return clipping + b"\n" + (clip + b" " if clip else b"") + raw + b"\n", _NOWHERE, []
        touched = _NOWHERE
        pieces: list[Area] = []
        kept: list[bytes] = []
        changed = False
        for sub in subpaths:
            if not sub.points:
                kept.extend(sub.raw)
                continue
            bounds = self._reach(sub, line_width if op in _STROKES else 0.0)
            if not _hits(bounds, self.areas):
                kept.extend(sub.raw)
                pieces.append(bounds)
                continue
            changed = True
            touched = _around(touched, bounds)
            self._removed()
            a, b, c, d, e, f = sub.ctm
            if op not in _STROKES and sub.rect and abs(b) < 1e-9 and abs(c) < 1e-9 and a and d and bounds != _EVERYWHERE:
                left = _subtract(bounds, self.areas)
                pieces += left
                for x0, y0, x1, y1 in left:  # back to the path's own space
                    ux0, ux1 = sorted(((x0 - e) / a, (x1 - e) / a))
                    uy0, uy1 = sorted(((y0 - f) / d, (y1 - f) / d))
                    kept.append(b" ".join(_num(v) for v in (ux0, uy0, ux1 - ux0, uy1 - uy0)) + b" re")
        if not changed and clipping == whole:
            return whole + b"\n" + (clip + b" " if clip else b"") + raw + b"\n", touched, pieces
        out = b""
        if kept:
            out += b"\n".join(kept) + b"\n" + raw + b"\n"
        if clip:  # the clip takes effect after painting (8.5.4), so it can follow on its own
            out += clipping + b"\n" + clip + b" n\n"
        return out, touched, pieces

    # -- text ----------------------------------------------------------------------

    def _show(self, items: PdfArray, ts: _TextState, tm: Matrix, loose: Area | None,
              ctm: Matrix) -> tuple[Matrix, Area | None, bytes | None]:
        """Shows ``items`` as TJ does: the text matrix after it, how far from there
        text may be (None if it is just there), and the replacement TJ operation if
        glyphs were taken out (None if not)."""
        font = ts.font
        size, scale = ts.size, ts.scale
        size_matrix = (size * scale, 0.0, 0.0, size, 0.0, ts.rise)
        vertical = font is not None and font.vertical
        parts: list[bytes | float] = []
        changed = False
        for item in items:
            if not isinstance(item, PdfString):
                adjust = _number(item)
                if adjust is not None:
                    tm = ts.moved(-adjust / 1000 * size, tm)
                    parts.append(adjust)
                continue
            data = item.value
            self.extractor.count(1 + len(data) // 4)
            if not data:
                continue
            if font is None and not size and self._forms:  # what the page has set around the form: not known here
                loose = _EVERYWHERE
            if font is None or not font.splits:
                # Its glyphs cannot be told apart, so it is kept or taken out whole. All that is known of its length is
                # that a glyph takes a byte or more, and is up to 1 em wide.
                for distance in (len(data) * size * (-1.0 if vertical else 1.0), len(data) * ts.char_spacing,
                                 data.count(b" ") * ts.word_spacing):
                    loose = _further(loose, *((0.0, distance) if vertical else (distance * scale, 0.0)))
                own = (-0.5, 0.0, 0.5, 0.0) if vertical else (0.0, _BOTTOM, 0.0, _TOP)
                if self._near(own, ts, loose, tm, ctm):  # type: ignore[arg-type]
                    changed = True
                    self._removed()
                else:
                    parts.append(data)
                continue
            pos = 0
            run = bytearray()
            for length, _, advance, space, _, (left, bottom, right, top, more) in font.glyphs(data):  # type: ignore[misc]
                distance = advance * size + ts.char_spacing + (ts.word_spacing if space else 0.0)
                if loose is None:
                    hit = _hits(_box(_multiply(_multiply(size_matrix, tm), ctm), left, bottom, right, top), self.areas)
                else:
                    hit = self._near((left, bottom, right, top), ts, loose, tm, ctm)
                if more:
                    loose = _further(loose, more * size * scale, 0.0)
                if hit:
                    changed = True
                    self._removed()
                    if run:
                        parts.append(bytes(run))
                        run = bytearray()
                    if font.vertical:
                        adjust = -distance * 1000 / size if size else 0.0
                    else:
                        adjust = -(distance * scale) * 1000 / (size * scale) if size * scale else 0.0
                    parts.append(adjust if math.isfinite(adjust) else 0.0)
                else:
                    run += data[pos:pos + length]
                tm = ts.moved(distance, tm)
                pos += length
            if run:
                parts.append(bytes(run))
        if not changed:
            return tm, loose, None
        body: list[bytes] = []
        for text, group in itertools.groupby(parts, lambda part: isinstance(part, bytes)):  # neighbors are joined
            if text:
                body.append(_hex(b"".join(group)))  # type: ignore[arg-type]
            else:
                total = float(next(group))
                for adjust in group:
                    total += adjust  # type: ignore[operator]
                body.append(_num(total))
        return tm, loose, b"[" + b" ".join(body) + b"] TJ"

    def _near(self, box: Area, ts: _TextState, loose: Area, tm: Matrix, ctm: Matrix) -> bool:
        """Whether a glyph that may be as far from its place as ``loose`` says touches an area."""
        x0, y0, x1, y1 = _box((ts.size * ts.scale, 0.0, 0.0, ts.size, 0.0, ts.rise), *box)
        return _hits(_box(_multiply(tm, ctm), x0 + loose[0], y0 + loose[1], x1 + loose[2], y1 + loose[3]), self.areas)

    # -- XObjects ------------------------------------------------------------------

    def _xobject(self, resources: PdfDictionary | None, name: str, ctm: Matrix, names: _Names, visible: Area,
                 clear: bool) -> str | None:
        """The name to draw in place of ``name``: itself, a redacted copy, or None to draw nothing."""
        r = self.reader.resolve
        xobjects = r(resources.get("XObject")) if resources is not None else None
        ref = xobjects.get(name) if isinstance(xobjects, PdfDictionary) else None
        stream = r(ref)
        if not isinstance(stream, PdfStream):
            return name
        subtype = stream.dictionary.get("Subtype")
        if subtype == PdfName("Image"):
            if not _hits(_box(ctm, 0, 0, 1, 1), self.areas):
                return name
            key = self._copy_key(stream, ctm)
            if key is None or key not in self._copies:
                blanked = self._blank_image(stream, ctm)
                copy = self.add(blanked) if blanked is not None else None
                if key is not None:
                    self._copies[key] = copy
            else:
                copy = self._copies[key]
            self._removed()
            if isinstance(ref, PdfReference):
                self.traces.replaced.setdefault(ref.number, copy)
            return names.new(name, copy) if copy is not None else None
        if subtype != PdfName("Form"):
            return name
        form_ctm = _multiply(form_matrix(self.reader, stream), ctm)
        box = self._form_box(stream, form_ctm)
        if not _hits(box, self.areas):
            return name
        clear = clear and _around(visible, box) == visible and abs(form_ctm[1]) < 1e-9 and abs(form_ctm[2]) < 1e-9
        key = ref.number if isinstance(ref, PdfReference) else -1
        if key in self._forms or len(self._forms) >= _MAX_FORM_DEPTH:
            self._removed()
            return None  # a form that draws itself, or nested too deep: drawn no more
        own = r(stream.dictionary.get("Resources"))
        copy_key = self._copy_key(stream, form_ctm, clear) if isinstance(own, PdfDictionary) else None
        if copy_key is not None and copy_key in self._copies:
            copy = self._copies[copy_key]
            if copy_key in self._emptied:
                self._removed()
            return names.new(name, copy) if copy is not None else None
        before = self._removals
        drawn = self._form(stream, key, own, resources, form_ctm, clear)
        if self._removals > before:
            self._removed()
            if copy_key is not None:
                self._emptied.add(copy_key)
        if copy_key is not None:
            self._copies[copy_key] = drawn
        if isinstance(ref, PdfReference):
            self.traces.replaced.setdefault(ref.number, drawn)
        return names.new(name, drawn) if drawn is not None else None

    def _form_box(self, stream: PdfStream, form_ctm: Matrix) -> Area:
        """What a form is clipped to (8.10.1), on the page."""
        box = self._corners(stream.dictionary.get("BBox"))
        return _EVERYWHERE if box is None else _box(form_ctm, *box)

    def _form(self, stream: PdfStream, key: int, own: PdfObject, resources: PdfDictionary | None,
              form_ctm: Matrix, clear: bool) -> PdfReference | None:
        """A redacted copy of a form; None if it cannot be read."""
        data = self.extractor.decoded(stream)
        if data is None:
            self._removed()
            return None
        self._forms.append(key)
        try:
            content, changed = self.run(data, own if isinstance(own, PdfDictionary) else resources, form_ctm,
                                        self._form_box(stream, form_ctm), clear)
        finally:
            self._forms.pop()
        d = self._fresh(stream)
        if changed is not None:
            d["Resources"] = changed
        return self.add(PdfStream(flate_encode(content), d))

    def _fresh(self, stream: PdfStream) -> PdfDictionary:
        """The dictionary of a copy of ``stream`` with other data, compressed."""
        d = self._copy(stream.dictionary)
        for entry in _STALE:
            d.pop(entry, None)
        d["Filter"] = PdfName("FlateDecode")
        return d

    @staticmethod
    def _copy_key(stream: PdfStream, ctm: Matrix, clear: bool = False) -> tuple[int, bool, tuple[float, ...]] | None:
        if not all(math.isfinite(v) for v in ctm):
            return None
        return id(stream), clear, tuple(v + 0.0 for v in ctm)  # + 0.0: -0.0 and 0.0 are the same

    def _picture(self, stream: PdfStream) -> _Picture | None:
        """What an image's samples are; None if it cannot be blanked."""
        if id(stream) not in self._pictures:
            self._pictures[id(stream)] = (stream, self._look(stream))
        return self._pictures[id(stream)][1]

    def _look(self, stream: PdfStream) -> _Picture | None:
        r = self.reader.resolve
        d = stream.dictionary
        width, height, bits = r(d.get("Width")), r(d.get("Height")), r(d.get("BitsPerComponent"))
        n = _components(self.reader, d.get("ColorSpace"))
        if r(d.get("ImageMask")) == PdfBoolean(True):
            bits, n = PdfInteger(1), 1
        jpx = jpx_size(self.reader, stream)
        if jpx is not None:  # what the PDF says of the bits does not count (7.4.9)
            bits = PdfInteger(jpx[3])
            if r(d.get("ColorSpace")) == PdfNull():
                n = jpx[2] if jpx[2] in SPACES else None
        if not (isinstance(width, PdfInteger) and isinstance(height, PdfInteger) and isinstance(bits, PdfInteger)):
            return None
        if n is None or not (bits.value == 8 or bits.value == 1 and n == 1):
            return None
        image = self._raster(stream, width, height, n, bits.value)
        if image is None:
            return None
        picture = _Picture(image, jpx is not None)
        smask = r(d.get("SMask"))
        if isinstance(smask, PdfStream) and r(smask.dictionary.get("BitsPerComponent")) == PdfInteger(8):
            picture.smask = self._raster(smask, r(smask.dictionary.get("Width")),
                                         r(smask.dictionary.get("Height")), 1, 8)
        # An explicit mask (8.9.6.3) can hold the shapes of what the image shows, such as scanned text.
        stencil = r(d.get("Mask"))
        if isinstance(stencil, PdfStream):
            picture.stencil = self._raster(stencil, r(stencil.dictionary.get("Width")),
                                           r(stencil.dictionary.get("Height")), 1, 1)
            if picture.stencil is None:
                return None
        return picture

    def _raster(self, stream: PdfStream, width: PdfObject, height: PdfObject, components: int, bits: int
                ) -> _Raster | None:
        """An image or mask of this size, or None if its own data has another: the wrong places would be blanked."""
        if not (isinstance(width, PdfInteger) and isinstance(height, PdfInteger)
                and 0 < width.value < 2**31 and 0 < height.value < 2**31
                and sized(self.reader, stream, width.value, height.value, components, bits)):
            return None
        codec = _names(self.reader, stream.dictionary)[-1:] in (["JBIG2Decode"], ["JPXDecode"])
        raster = _Raster(stream, width.value, height.value, components, bits, codec)
        return raster if raster.size < 2**31 else None

    def _samples(self, place: int, raster: _Raster) -> bytearray | None:
        """A copy of the samples of an image (place 0), soft mask (1) or stencil mask (2); None if
        they cannot be decoded, or are too few."""
        kept = self._last[place]
        if kept is None or kept[0] is not raster.stream:
            self._last[place] = None  # before the next one takes its room
            try:
                data = self._lookups.decode(self.reader, raster.stream, raster.bits if raster.codec else 8)
            except PdfError:
                kept = (raster.stream, None)
            else:
                self._lookups.check()
                kept = (raster.stream, data)
            self._last[place] = kept
        if kept[1] is None or len(kept[1]) < raster.size:
            return None
        self.extractor.count_bytes(raster.size)  # copies count against the limit on work
        return bytearray(memoryview(kept[1])[:raster.size])

    def _blank_image(self, stream: PdfStream, ctm: Matrix) -> PdfStream | None:
        """A copy of an image with the pixels under the areas set to zero; None if the
        image cannot be decoded and changed that way."""
        picture, inverse = self._picture(stream), _invert(ctm)
        if picture is None or inverse is None:
            return None
        found: list[tuple[str, _Raster, bytearray]] = []  # with the entry of the image each mask is in
        rasters = (("", picture.image), ("SMask", picture.smask), ("Mask", picture.stencil))
        for place, (entry, raster) in enumerate(rasters):
            samples = self._samples(place, raster) if raster is not None else None
            if samples is not None and raster is not None:
                found.append((entry, raster, samples))
            elif raster is not None and entry != "SMask":
                self._pictures[id(stream)] = (stream, None)  # it cannot be blanked anywhere else either
                return None
        for area in self.areas:
            unit = _box(inverse, *area)  # the area in the image's unit square
            for _, raster, samples in found:
                raster.blank(samples, *unit)
        copy = self._fresh(stream)
        for entry in ("SMask", "Alternates", "OPI"):
            copy.pop(entry, None)
        if picture.jpx:
            copy.pop("SMaskInData", None)
            copy["BitsPerComponent"] = PdfInteger(picture.image.bits)
            if self.reader.resolve(stream.dictionary.get("ColorSpace")) == PdfNull():
                copy["ColorSpace"] = PdfName(SPACES[picture.image.components])
        for entry, raster, samples in found[1:]:
            copy[entry] = self.add(PdfStream(flate_encode(bytes(samples)), self._fresh(raster.stream)))
        return PdfStream(flate_encode(bytes(found[0][2])), copy)


def _covered(width: int, height: int, u0: float, v0: float, u1: float, v1: float) -> tuple[int, int, range]:
    """The columns and rows of an image that a part of its unit square touches."""
    u0, v0, u1, v1 = (min(max(v, 0.0), 1.0) for v in (u0, v0, u1, v1))
    return (math.floor(u0 * width), math.ceil(u1 * width),
            range(math.floor((1 - v1) * height), math.ceil((1 - v0) * height)))


def _blank(buffer: bytearray, width: int, height: int, step: int, u0: float, v0: float, u1: float, v1: float) -> None:
    """Zero the pixels, of ``step`` bytes, in a part of the image's unit square."""
    c0, c1, rows = _covered(width, height, u0, v0, u1, v1)
    if c0 < c1:
        for row in rows:
            at = (row * width + c0) * step
            buffer[at:at + (c1 - c0) * step] = bytes((c1 - c0) * step)


def _blank_bits(buffer: bytearray, width: int, height: int, u0: float, v0: float, u1: float, v1: float) -> None:
    """As ``_blank``, for one bit a pixel."""
    c0, c1, rows = _covered(width, height, u0, v0, u1, v1)
    if c0 >= c1:
        return
    size, first, last = (width + 7) // 8, c0 // 8, (c1 - 1) // 8
    keep = ((1 << 8 * (last + 1 - first)) - 1) ^ ((1 << c1 - c0) - 1) << 8 * (last + 1) - c1
    for row in rows:
        at, end = row * size + first, row * size + last + 1
        buffer[at:end] = (int.from_bytes(buffer[at:end], "big") & keep).to_bytes(end - at, "big")


def _components(reader: "PdfReader", value: PdfObject | None) -> int | None:
    """The components per pixel of a color space whose samples can simply be zeroed."""
    space = reader.resolve(value)
    if isinstance(space, PdfName):
        return {"DeviceGray": 1, "DeviceRGB": 3, "DeviceCMYK": 4, "G": 1, "RGB": 3, "CMYK": 4}.get(space.value)
    if isinstance(space, PdfArray) and space:
        kind = reader.resolve(space[0])
        if kind == PdfName("ICCBased") and len(space) > 1:
            profile = reader.resolve(space[1])
            if isinstance(profile, PdfStream):
                count = reader.resolve(profile.dictionary.get("N"))
                if isinstance(count, PdfInteger) and count.value in (1, 3, 4):
                    return count.value
        if kind in (PdfName("Indexed"), PdfName("Separation")):
            return 1
        if kind in (PdfName("CalGray"),):
            return 1
        if kind in (PdfName("CalRGB"), PdfName("Lab")):
            return 3
    return None


def redact_page(reader: "PdfReader", data: bytes, resources: PdfDictionary | None, areas: list[Area],
                add: Callable[[PdfObject], PdfReference], copied: Callable[[PdfObject], None], page: Area
                ) -> tuple[bytes, PdfDictionary | None, Traces]:
    """The content of a page, which shows in ``page``, without what lies in ``areas``; see :class:`Redactor`,
    whose decoded images and fonts are not kept for the next page."""
    found: dict[int, PdfObject] = {}
    for _ in range(_MAX_PASSES):
        redactor = Redactor(reader, areas, add, copied, page, found)
        content, changed = redactor.run(data, resources, _IDENTITY, _EVERYWHERE, True)
        if not redactor.again:
            break
    return content, changed, redactor.traces


def annotation_boxes(reader: "PdfReader", annot: PdfDictionary, seen: dict[tuple[int, bool], tuple[PdfArray, Area]]
                     ) -> list[Area]:
    """Where an annotation may show: its rectangle, and the bounds of the points that it is drawn through (12.5.6),
    which viewers draw wherever they are if it has no appearance. ``seen`` keeps the bounds of arrays."""
    r = reader.resolve

    def bounds(array: PdfArray, deep: bool) -> Area:
        key = id(array), deep
        if key not in seen:
            items = [r(v) for v in array]
            nums = [n for n in map(_number, items) if n is not None]
            box = _NOWHERE
            if len(nums) > 1:
                box = _bounds(nums[: len(nums) // 2 * 2 : 2], nums[1::2])
            for item in items if deep else ():
                if isinstance(item, PdfArray):  # a stroke of an ink annotation, or a step of a path
                    box = _around(box, bounds(item, False))
            seen[key] = array, box
        return seen[key][1]

    boxes = []
    points = _NOWHERE
    for key in ("QuadPoints", "L", "CL", "Vertices", "InkList", "Path"):
        array = r(annot.get(key))
        if isinstance(array, PdfArray):
            points = _around(points, bounds(array, key in ("InkList", "Path")))
    if points != _NOWHERE:
        style = r(annot.get("BS"))
        width = _number(r(style.get("W"))) if isinstance(style, PdfDictionary) else None
        margin = abs(width if width is not None else 1.0) / 2
        boxes.append((points[0] - margin, points[1] - margin, points[2] + margin, points[3] + margin))
    rect = r(annot.get("Rect"))
    nums = [_number(r(v)) for v in rect] if isinstance(rect, PdfArray) and len(rect) == 4 else [None]
    if all(v is not None for v in nums):
        x0, y0, x1, y1 = nums
        boxes.append((min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1)))  # type: ignore[type-var, arg-type]
    return boxes


class _Element:
    """A structure element being looked at: its dictionary, and its kids as they will be."""

    __slots__ = ("dictionary", "ref", "parent", "page", "kids", "touched", "changed")

    def __init__(self, dictionary: PdfDictionary, ref: PdfReference | None, parent: "_Element | None",
                 page: int | None) -> None:
        self.dictionary = dictionary
        self.ref = ref
        self.parent = parent
        self.page = page  # the object number of the page its content is on
        self.kids: list[PdfObject | _Element] = []
        self.touched = False  # whether something in it was removed
        self.changed = False  # whether its kids changed


def redact_structure(reader: "PdfReader", pages: dict[int, Traces], removed: set[int],
                     replaced: dict[int, tuple[PdfReference, PdfObject]], copied: Callable[[PdfObject], None]) -> None:
    """Takes out of the structure tree what repeats the content that was removed:
    the words (:data:`_WORDS`) of the elements it was in, and of those around
    them; the removed annotations; and the originals of redacted forms.
    ``pages`` are the redacted pages, by object number, and ``removed`` the
    object numbers of the annotations taken off them."""
    r = reader.resolve
    root_ref = reader.catalog.get("StructTreeRoot")
    root = r(root_ref)
    if not isinstance(root, PdfDictionary):
        return
    seen: set[int] = set()
    nodes = 0
    anywhere = Traces()  # those of all the pages
    for traces in pages.values():
        anywhere.hit_marks |= traces.hit_marks
        for target, copy in traces.replaced.items():
            anywhere.replaced.setdefault(target, copy)

    def count() -> None:
        nonlocal nodes
        nodes += 1
        if nodes > _MAX_NODES:
            raise PdfSyntaxError(f"the structure tree has more than {_MAX_NODES} nodes: too many to redact")

    def number(obj: PdfObject | None, default: int | None) -> int | None:
        return obj.number if isinstance(obj, PdfReference) else default

    def on(page: int | None) -> Traces | None:
        return anywhere if page is None else pages.get(page)  # content that does not say its page may be on any

    def visit(top: _Element) -> list[_Element]:
        found = [top]
        stack = [top]
        while stack:
            element = stack.pop()
            element.page = number(element.dictionary.get("Pg"), element.page)
            k = element.dictionary.get("K")
            value = r(k)
            for item in value if isinstance(value, PdfArray) else [k] if k is not None else []:
                count()
                obj = r(item)
                hit = False
                if isinstance(obj, PdfDictionary) and not isinstance(item, PdfReference):
                    copied(obj)  # an array that elements share is written with each of them
                if isinstance(obj, PdfInteger):
                    traces = on(element.page)
                    hit = traces is not None and (0, obj.value) in traces.hit_marks
                elif isinstance(obj, PdfDictionary) and r(obj.get("Type")) in (PdfName("MCR"), PdfName("OBJR")):
                    marked = r(obj.get("Type")) == PdfName("MCR")
                    entry = "Stm" if marked else "Obj"
                    target = number(obj.get(entry), 0)
                    traces = on(number(obj.get("Pg"), element.page))
                    mcid = r(obj.get("MCID"))
                    if marked and isinstance(mcid, PdfInteger):
                        hit = traces is not None and (target, mcid.value) in traces.hit_marks
                    gone = traces is not None and target in traces.replaced
                    if not marked and (target in removed or gone):
                        hit = True
                    if gone or (not marked and target in removed):
                        element.changed = True
                        copy = traces.replaced[target] if gone else None  # type: ignore[union-attr, index]
                        item = PdfDictionary(obj) if copy is not None else None
                        if copy is not None:
                            item[entry] = copy  # type: ignore[index]
                elif isinstance(obj, PdfDictionary):
                    ref = item if isinstance(item, PdfReference) else None
                    if ref is None or ref.number not in seen:
                        if ref is not None:
                            seen.add(ref.number)
                        child = _Element(obj, ref, element, element.page)
                        found.append(child)
                        stack.append(child)
                        if ref is None:
                            item = child
                if item is not None:
                    element.kids.append(item)
                up: _Element | None = element if hit else None
                while up is not None and not up.touched:
                    up.touched = True
                    up = up.parent
        return found

    if isinstance(root_ref, PdfReference):
        seen.add(root_ref.number)
    top = _Element(root, root_ref if isinstance(root_ref, PdfReference) else None, None, None)
    elements = visit(top)
    # Elements the tree has lost, that the parent tree still leads to.
    trees = [root.get("ParentTree")]
    lost: list[PdfReference] = []
    arrays: set[int] = set()  # of those, by object number
    while trees:
        entry = trees.pop()
        count()
        if isinstance(entry, PdfReference):
            if entry.number in seen:
                continue
            seen.add(entry.number)
        node = r(entry)
        if not isinstance(node, PdfDictionary):
            continue
        for key, into in (("Kids", trees), ("Nums", lost)):
            items = r(node.get(key))
            for item in items if isinstance(items, PdfArray) else ():
                count()
                if key == "Nums" and isinstance(item, PdfReference) and isinstance(r(item), PdfArray):
                    if item.number in arrays:
                        continue
                    arrays.add(item.number)
                    item = r(item)
                for inner in item if key == "Nums" and isinstance(item, PdfArray) else [item]:
                    if isinstance(inner, PdfReference) or key == "Kids":
                        into.append(inner)
    for ref in lost:
        count()
        obj = r(ref)
        if ref.number not in seen and isinstance(obj, PdfDictionary):
            seen.add(ref.number)
            elements += visit(_Element(obj, ref, None, None))

    described: dict[int, tuple[PdfObject, PdfObject | None]] = {}  # by id of the attributes, which elements can share
    for element in reversed(elements):  # kids before the elements they are in
        if not element.touched and not element.changed:
            continue
        d = _without_words(element.dictionary) if element.touched else PdfDictionary(element.dictionary)
        if element.touched and "A" in d:
            value = r(d["A"])
            copied(value)
            if id(value) not in described:
                described[id(value)] = (value, _without_described(reader, d["A"]))
            attributes = described[id(value)][1]
            if attributes is None:
                del d["A"]
            else:
                d["A"] = attributes
        kids = [kid.dictionary if isinstance(kid, _Element) else kid for kid in element.kids]
        if kids:
            d["K"] = kids[0] if len(kids) == 1 else PdfArray(kids)
        else:
            d.pop("K", None)
        element.dictionary = d
        if element.ref is not None:
            replaced[element.ref.number] = (element.ref, d)
        elif element.parent is not None:
            element.parent.changed = True
        else:  # a root that is no object of its own
            catalog_ref = reader.trailer["Root"]
            catalog = PdfDictionary(replaced[catalog_ref.number][1] if catalog_ref.number in replaced  # type: ignore
                                    else reader.catalog)
            catalog["StructTreeRoot"] = d
            replaced[catalog_ref.number] = (catalog_ref, catalog)  # type: ignore[union-attr, assignment]


def _without_words(d: PdfDictionary) -> PdfDictionary:
    copy = PdfDictionary(d)
    for key in _WORDS:
        if key in copy:
            del copy[key]
    return copy


def _without_described(reader: "PdfReader", a: PdfObject) -> PdfObject | None:
    """An element's attributes (14.7.5) without a table's summary, a field's
    description and user properties, which can repeat its content."""
    value = reader.resolve(a)
    kept: list[PdfObject] = []
    for item in value if isinstance(value, PdfArray) else [a]:
        d = reader.resolve(item)
        if isinstance(d, PdfStream):
            d = d.dictionary
        if isinstance(d, PdfDictionary):
            if reader.resolve(d.get("O")) == PdfName("UserProperties"):
                continue
            if "Summary" in d or "Desc" in d:
                item = PdfDictionary({k: v for k, v in d.items() if k not in ("Summary", "Desc")})
        kept.append(item)
    if not isinstance(value, PdfArray):
        return kept[0] if kept else None
    return PdfArray(kept)
