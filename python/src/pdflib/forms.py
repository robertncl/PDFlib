"""Interactive forms: making fields, reading them, filling them in and flattening them.

Implemented from ISO 32000-1:2008, section 12.7 "Interactive Forms": the
interactive form dictionary (12.7.2), the field tree and inheritance (12.7.3),
text fields (12.7.4.3), push buttons, check boxes and radio buttons (12.7.4.2), choice fields
(12.7.4.4) and variable text with its default appearance string (12.7.3.3);
and from 12.5 the widget annotations that show fields on a page and their
appearance streams (12.5.5, 12.5.6.19).

Make fields with the ``add_`` methods of a page (:meth:`Page.add_text_field`
and the others); read them with :meth:`PdfReader.fields`; fill and flatten them
with :meth:`Editor.set_field` and :meth:`Editor.flatten_fields`.

Every field is written with appearance streams, so it shows its value in any
viewer without the viewer building one. Text is shown in one of the standard
14 fonts, or in a TrueType or OpenType font, which is embedded.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from itertools import count, islice
from typing import TYPE_CHECKING, Callable, Container, Iterable, Sequence

from .annotations import _box, _finite
from .content import ContentBuilder, _num
from .errors import PdfError, PdfUnsupportedError
from .field_scripts import FieldScripts
from .fonts import STANDARD_FONTS, StandardFont, standard_font
from ._shaping import TextLine
from . import _unicode
from .objects import (
    PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfReference, PdfStream, PdfString,
    decode_name, name_text,
)
from .parser import Parser
from .text import _Extractor

from .truetype import TrueTypeFont

if TYPE_CHECKING:
    from .actions import Action, Context
    from .reader import PdfReader
    from .structure import AnnotationKeys, _Place

__all__ = ["FormField", "FieldWidget"]

Color = Sequence[float]

# Field flags (12.7.3.1, tables 221, 226, 228, 230), as bit values.
READ_ONLY = 1 << 0
REQUIRED = 1 << 1
NO_EXPORT = 1 << 2
MULTILINE = 1 << 12
PASSWORD = 1 << 13
NO_TOGGLE_TO_OFF = 1 << 14
RADIO = 1 << 15
PUSHBUTTON = 1 << 16
COMBO = 1 << 17
EDIT = 1 << 18
FILE_SELECT = 1 << 20
MULTI_SELECT = 1 << 21
COMB = 1 << 24

_PRINT = 4  # annotation flag (12.5.3)
_NOT_SEEN = 2 | 32  # Hidden and NoView (12.5.3)
_ALIGNS = ("left", "center", "right")
_SELECTED = (0.6, 0.75, 0.86)  # the background of a chosen item in a list box
_KAPPA = 0.5522847498

# Resource names for the standard fonts in the form's default resources (DR).
_FONT_NAMES = {
    "Helvetica": "Helv", "Helvetica-Bold": "HeBo", "Helvetica-Oblique": "HeOb", "Helvetica-BoldOblique": "HeBO",
    "Times-Roman": "TiRo", "Times-Bold": "TiBo", "Times-Italic": "TiIt", "Times-BoldItalic": "TiBI",
    "Courier": "Cour", "Courier-Bold": "CoBo", "Courier-Oblique": "CoOb", "Courier-BoldOblique": "CoBO",
    "Symbol": "Symb", "ZapfDingbats": "ZaDb",
}


# -- reading -------------------------------------------------------------------


@dataclass(frozen=True)
class FieldWidget:
    """Where a field is shown: the page (zero-based, or None if no page lists
    the widget) and the rectangle (left, bottom, right, top)."""

    page: int | None
    rect: tuple[float, float, float, float] | None


@dataclass(frozen=True)
class FormField:
    """A field of a document's interactive form (12.7.3).

    ``kind`` is ``"text"``, ``"checkbox"``, ``"radio"``, ``"button"`` (a push
    button), ``"combo"``, ``"list"``, ``"signature"``, or ``""`` if the file
    does not say. ``value`` is the field's value: the text, the chosen option,
    or the name of a button's state (``"Off"`` when not checked); None if it
    has none. ``values`` lists every chosen option of a list box that allows
    several, and is ``(value,)`` otherwise. ``options`` are a choice field's
    options (their export values), or the "on" states of check boxes and radio
    buttons.
    """

    name: str
    kind: str
    value: str | None
    values: tuple[str, ...]
    options: tuple[str, ...]
    flags: int
    widgets: tuple[FieldWidget, ...]
    dictionary: PdfDictionary = field(repr=False, compare=False)

    @property
    def read_only(self) -> bool:
        return bool(self.flags & READ_ONLY)

    @property
    def required(self) -> bool:
        return bool(self.flags & REQUIRED)


_MAX_DEPTH = 64
_MAX_NODES = 100_000
# Fields can share what they name: an array of kids, or a parent with a long name. So these count every use.
_MAX_KIDS = 5 * _MAX_NODES
_MAX_NAME_BYTES = 64 * 1024 * 1024  # of all the full names together, as the file has them
_MAX_STATES = 10 * _MAX_NODES  # of all the buttons of groups together
_MAX_STREAM_BYTES = 64 * 1024 * 1024  # of all the values that are streams together
#: The most characters that the fields an editor fills in may draw together: a field draws its text, and a list
#: box all of its options, in each place the field is shown. Those of text in several lines count five times,
#: and so do the characters and the cells of a comb field.
MAX_FILLED_TEXT = 5_000_000
_MAX_COMB = 1000  # cells of a comb field
_INHERITED = ("FT", "Ff", "V", "DA", "Q", "Opt", "MaxLen")


@dataclass
class _Node:
    """A terminal field as the editor needs it: where it lives and what it inherits."""

    name: str
    ref: PdfReference | None
    dictionary: PdfDictionary
    inherited: dict[str, PdfObject]
    widgets: list[tuple[PdfReference | None, PdfDictionary]]

    def kind(self, reader: "PdfReader") -> str:
        ft = self.inherited.get("FT")
        flags = _flags(self.inherited.get("Ff"))
        if ft == PdfName("Tx"):
            return "text"
        if ft == PdfName("Btn"):
            return "button" if flags & PUSHBUTTON else "radio" if flags & RADIO else "checkbox"
        if ft == PdfName("Ch"):
            return "combo" if flags & COMBO else "list"
        if ft == PdfName("Sig"):
            return "signature"
        return ""


def _flags(obj: PdfObject | None) -> int:
    """Field flags as a signed 32-bit number, as Java and .NET hold them."""
    if not isinstance(obj, PdfInteger):
        return 0
    value = obj.value & 0xFFFFFFFF
    return value - (1 << 32) if value & 0x80000000 else value


def _field_nodes(reader: "PdfReader") -> list[_Node]:
    """The terminal fields of the form, in the order of the field tree."""
    acro = reader.resolve(reader.catalog.get("AcroForm"))
    if not isinstance(acro, PdfDictionary):
        return []
    fields = reader.resolve(acro.get("Fields"))
    return _tree_nodes(reader, fields) if isinstance(fields, PdfArray) else []


def _tree_nodes(reader: "PdfReader", fields: PdfArray) -> list[_Node]:
    """The terminal fields of a tree, that of a form or of an FDF file. Loops,
    depth and size are bounded, so a damaged or hostile tree cannot hang the reader."""
    out: list[_Node] = []
    seen: set[int] = set()
    count = kid_count = name_bytes = 0
    # Iterative depth-first walk, kept in document order: (item, parent name and its bytes, inherited, depth).
    stack: list[tuple[PdfObject, str, int, dict[str, PdfObject], int]] = [
        (f, "", 0, {}, 0) for f in reversed(list(fields))]
    while stack:
        item, parent_name, parent_bytes, inherited, depth = stack.pop()
        count += 1
        if count > _MAX_NODES:
            break
        if isinstance(item, PdfReference):
            if item.number in seen:
                continue
            seen.add(item.number)
        d = reader.resolve(item)
        if not isinstance(d, PdfDictionary):
            continue
        partial = reader.resolve(d.get("T"))
        partial_name = partial.to_text() if isinstance(partial, PdfString) else ""
        size = parent_bytes + (len(partial.value) if isinstance(partial, PdfString) else 0)
        name_bytes += size
        if name_bytes > _MAX_NAME_BYTES:
            break
        name = f"{parent_name}.{partial_name}" if parent_name and partial_name else partial_name or parent_name
        mine = dict(inherited)
        for key in _INHERITED:
            if key in d:
                mine[key] = reader.resolve(d[key])
        kids = reader.resolve(d.get("Kids"))
        if isinstance(kids, PdfArray):
            kid_count += len(kids)
            if kid_count > _MAX_KIDS:
                break
        kid_items = list(kids) if isinstance(kids, PdfArray) else []
        resolved = [reader.resolve(k) for k in kid_items]
        if any(isinstance(k, PdfDictionary) and "T" in k for k in resolved):
            if depth + 1 < _MAX_DEPTH:
                for kid, value in reversed(list(zip(kid_items, resolved))):
                    if isinstance(value, PdfDictionary) and "T" in value:
                        stack.append((kid, name, size, mine, depth + 1))
            continue
        ref = item if isinstance(item, PdfReference) else None
        if kid_items:
            widgets = [(k if isinstance(k, PdfReference) else None, v)
                       for k, v in zip(kid_items, resolved) if isinstance(v, PdfDictionary)]
        else:
            widgets = [(ref, d)]
        out.append(_Node(name, ref, d, mine, widgets))
    return out


def _widget_pages(reader: "PdfReader") -> dict[int, int]:
    """Object number of each annotation listed by a page -> the page index."""
    pages: dict[int, int] = {}
    seen: dict[int, PdfArray] = {}  # by id: pages can share an array, and the first one counts
    for index, page in enumerate(reader.pages):
        annots = reader.resolve(page.get("Annots"))
        if isinstance(annots, PdfArray) and id(annots) not in seen:
            seen[id(annots)] = annots
            for item in islice(annots, _MAX_NODES):
                if isinstance(item, PdfReference):
                    pages.setdefault(item.number, index)
    return pages


def _rect_of(reader: "PdfReader", d: PdfDictionary) -> tuple[float, float, float, float] | None:
    values = _numbers(reader, d.get("Rect"))
    if values is None or len(values) != 4:
        return None
    x1, y1, x2, y2 = values
    return min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)


def _numbers(reader: "PdfReader", obj: PdfObject | None) -> list[float] | None:
    return _numbers_with(reader.resolve, obj)


def _value_text(obj: PdfObject | None) -> str | None:
    if isinstance(obj, PdfString):
        return obj.to_text()
    return name_text(obj.value) if isinstance(obj, PdfName) else None


class _Values:
    """Reads the values of fields as text: strings, names, and text streams (7.9.3).
    A string without a byte order mark can be in an ``encoding`` that an FDF file names."""

    def __init__(self, reader: "PdfReader", encoding: str | None = None) -> None:
        self.reader = reader
        self.encoding = encoding
        # A stream or an array is read once, however many fields share it; by id, with the object.
        self._streams: dict[int, tuple[PdfStream, str | None]] = {}
        self._arrays: dict[int, tuple[PdfArray, tuple[str, ...]]] = {}
        self._left = _MAX_STREAM_BYTES

    def all(self, obj: PdfObject | None) -> tuple[str, ...]:
        """The texts of a value, which can be an array of them."""
        if not isinstance(obj, PdfArray):
            text = self.text(obj)
            return () if text is None else (text,)
        found = self._arrays.get(id(obj))
        if found is None:
            texts = (self.text(self.reader.resolve(item)) for item in obj)
            found = self._arrays[id(obj)] = (obj, tuple(t for t in texts if t is not None))
        return found[1]

    def text(self, obj: PdfObject | None) -> str | None:
        if isinstance(obj, PdfString) and self.encoding is not None:
            return self._decoded(obj)
        if not isinstance(obj, PdfStream):
            return _value_text(obj)
        found = self._streams.get(id(obj))
        if found is None:
            found = self._streams[id(obj)] = (obj, self._stream(obj))
        return found[1]

    def _decoded(self, string: PdfString) -> str:
        data = string.value
        encoding = self.encoding.lower().replace("-", "_")  # type: ignore[union-attr]
        if data.isascii() and encoding != "utf_16" or data[:2] == b"\xfe\xff" or data[:3] == b"\xef\xbb\xbf":
            return string.to_text()
        if encoding not in ("utf_8", "utf_16"):
            raise PdfUnsupportedError(f"values in the encoding {self.encoding} are not supported")
        return PdfString((b"\xef\xbb\xbf" if encoding == "utf_8" else b"\xfe\xff") + data).to_text()

    def _stream(self, stream: PdfStream) -> str | None:
        """The text of a stream, or None if it is damaged or the streams are too long."""
        if self._left < 0:
            return None
        try:
            data = self.reader.decode_stream(stream)
        except PdfError:
            return None
        self._left -= len(data)
        return PdfString(data).to_text() if self._left >= 0 else None


def _looks(reader: "PdfReader", widget: PdfDictionary) -> PdfDictionary | None:
    """The normal appearances of a button's widget, by state."""
    ap = reader.resolve(widget.get("AP"))
    normal = reader.resolve(ap.get("N")) if isinstance(ap, PdfDictionary) else None
    return normal if isinstance(normal, PdfDictionary) and not isinstance(normal, PdfStream) else None


def _on_states(reader: "PdfReader", widgets: list[tuple[PdfReference | None, PdfDictionary]],
               limit: int | None = None) -> list[str]:
    """The names of the states of a button's widgets other than Off, or the first ``limit`` of them."""
    states: dict[str, None] = {}
    seen: set[int] = set()  # by id: widgets can share their appearances
    for _, widget in widgets:
        looks = _looks(reader, widget)
        if looks is not None and id(looks) not in seen:
            seen.add(id(looks))
            for key in looks:
                if limit is not None and len(states) >= limit:
                    return list(states)
                if key != "Off":
                    states.setdefault(key)
    return list(states)


def _state_names(text: str) -> tuple[str, ...]:
    """The names that ``text`` may stand for: itself, or the one whose bytes are not UTF-8 and is shown so."""
    try:
        name = decode_name(text.encode("latin-1"))
    except UnicodeEncodeError:
        return (text,)
    return (text, name) if name_text(name) == text != name else (text,)


def _choice_options(reader: "PdfReader", opt: PdfObject | None) -> list[tuple[str, str]]:
    """A choice field's options as (export value, shown text)."""
    out: list[tuple[str, str]] = []
    if not isinstance(opt, PdfArray):
        return out
    for item in islice(opt, _MAX_NODES):
        item = reader.resolve(item)
        if isinstance(item, PdfString):
            out.append((item.to_text(), item.to_text()))
        elif isinstance(item, PdfArray) and len(item) == 2:
            export, shown = (reader.resolve(v) for v in item)
            if isinstance(export, PdfString) and isinstance(shown, PdfString):
                out.append((export.to_text(), shown.to_text()))
    return out


def read_fields(reader: "PdfReader") -> list[FormField]:
    pages = _widget_pages(reader)
    out = []
    texts = _Values(reader)
    kept: dict[tuple[str, int], tuple[PdfObject, tuple[str, ...]]] = {}

    def once(key: str, obj: PdfObject, read: Callable[[], Iterable[str]]) -> tuple[str, ...]:
        """What an array or dictionary holds, read once however many fields share it."""
        found = kept.get((key, id(obj)))
        if found is None:
            found = kept[key, id(obj)] = (obj, tuple(read()))
        return found[1]

    states = 0
    for node in _field_nodes(reader):
        kind = node.kind(reader)
        values = texts.all(node.inherited.get("V"))
        value = values[0] if values else None
        opt = node.inherited.get("Opt")
        options: tuple[str, ...] = ()
        if kind in ("checkbox", "radio"):
            looks = _looks(reader, node.widgets[0][1]) if len(node.widgets) == 1 else None
            if looks is not None:
                options = once("N", looks, lambda: map(name_text, _on_states(reader, node.widgets)))
            elif states < _MAX_STATES:
                options = tuple(map(name_text, _on_states(reader, node.widgets)))
                states += len(options)
        elif isinstance(opt, PdfArray):
            options = once("Opt", opt, lambda: (export for export, _ in _choice_options(reader, opt)))
        widgets = tuple(FieldWidget(pages.get(ref.number) if ref is not None else None, _rect_of(reader, w))
                        for ref, w in node.widgets)
        out.append(FormField(node.name, kind, value, values, options, _flags(node.inherited.get("Ff")), widgets,
                             node.dictionary))
    return out


# -- appearances ---------------------------------------------------------------


def _color_op(color: Sequence[float], stroke: bool) -> bytes:
    """The operator that sets a gray, RGB or CMYK color (8.6.8)."""
    ops = {1: b"G" if stroke else b"g", 3: b"RG" if stroke else b"rg", 4: b"K" if stroke else b"k"}
    return b" ".join([_num(v) for v in color] + [ops[len(color)]])


@dataclass
class _Look:
    """How a field is drawn: its widget's size, border and background, and the text style."""

    width: float
    height: float
    font: StandardFont | TrueTypeFont
    font_name: str
    size: float  # 0 means: fit the field
    color: tuple[float, ...]
    align: int = 0
    border: tuple[float, ...] | None = (0.0,)
    border_width: float = 1.0
    background: tuple[float, ...] | None = None

    @property
    def inset(self) -> float:
        return self.border_width if self.border is not None else 0.0

    def frame(self, c: ContentBuilder, round: bool = False) -> None:
        w, h, bw = self.width, self.height, self.border_width
        if self.background is not None:
            c.raw(_color_op(self.background, False))
            if round:
                _circle(c, w / 2, h / 2, min(w, h) / 2)
            else:
                c.rectangle(0, 0, w, h)
            c.fill()
        if self.border is not None and bw > 0:
            c.set_line_width(bw)
            c.raw(_color_op(self.border, True))
            if round:
                _circle(c, w / 2, h / 2, (min(w, h) - bw) / 2)
            else:
                c.rectangle(bw / 2, bw / 2, w - bw, h - bw)
            c.stroke()


def _circle(c: ContentBuilder, cx: float, cy: float, r: float) -> None:
    k = r * _KAPPA
    c.move_to(cx + r, cy)
    c.curve_to(cx + r, cy + k, cx + k, cy + r, cx, cy + r)
    c.curve_to(cx - k, cy + r, cx - r, cy + k, cx - r, cy)
    c.curve_to(cx - r, cy - k, cx - k, cy - r, cx, cy - r)
    c.curve_to(cx + k, cy - r, cx + r, cy - k, cx + r, cy)
    c.close_path()


def _auto_size(look: _Look, line: TextLine) -> float:
    """The font size for a single line of text that fits the field: as tall as the
    field allows, at most 12 points, and narrow enough for the text."""
    font = look.font
    pad = look.inset + 2
    size = (look.height - 2 * pad) * 1000 / (font.ascent - font.descent)
    size = min(size, 12.0)
    if line.width > 0:
        size = min(size, (look.width - 2 * pad) * 1000 / line.width)
    return max(size, 1.0)


def _text_lines(look: _Look, text: str, multiline: bool) -> tuple[list[TextLine], float]:
    """The lines a text field shows, and their size."""
    from .document import wrap_lines

    if multiline:
        size = look.size or 12.0
        return wrap_lines(look.font, text, size, max(look.width - 2 * (look.inset + 2), 1.0)), size
    line = look.font.line(text)
    return [line], look.size or _auto_size(look, line)


def _comb(flags: int, max_length: PdfObject | None) -> int:
    """The number of cells of an existing text field (Table 228, Comb), or 0."""
    if not flags & COMB or flags & (MULTILINE | PASSWORD | FILE_SELECT) or not isinstance(max_length, PdfInteger):
        return 0
    return max_length.value if 0 < max_length.value <= _MAX_COMB else 0


def _cells(text: str) -> list[str]:
    """What is in each cell of a comb field, from left to right: a character, with the marks on it."""
    cells: list[str] = []
    starts: list[int] = []
    for i, char in enumerate(text):
        if cells and _unicode.is_marks(char):
            cells[-1] += char
        else:
            cells.append(char)
            starts.append(i)
    if not _unicode.is_rtl(text):
        return cells
    chars = [ord(c) for c in text]
    found, base = _unicode.levels(chars)
    found = _unicode.line_levels(chars, found, base)
    return [chr(_unicode.mirror(ord(cell))) if level & 1 and len(cell) == 1 else cell
            for cell, level in _unicode.reorder([(cell, found[i]) for cell, i in zip(cells, starts)])]


def _show_cells(look: _Look, text: str, comb: int, c: ContentBuilder) -> None:
    """Draws the text of a comb field, each character in the middle of its cell."""
    font = look.font
    lines = [font.line(cell) for cell in _cells(text)[:comb]]
    cell = look.width / comb
    size = look.size
    if not size:
        size = min((look.height - 2 * (look.inset + 2)) * 1000 / (font.ascent - font.descent), 12.0)
        widest = max(line.width for line in lines)
        if widest > 0:
            size = min(size, cell * 1000 / widest)
        size = max(size, 1.0)
    empty = comb - len(lines)
    first = 0 if look.align == 0 else empty // 2 if look.align == 1 else empty
    baseline = (look.height - (font.ascent - font.descent) * size / 1000) / 2 - font.descent * size / 1000
    c.begin_text().set_font(look.font_name, size).raw(_color_op(look.color, False))
    for i, line in enumerate(lines):
        c.set_text_matrix(1, 0, 0, 1, (first + i) * cell + (cell - line.width * size / 1000) / 2, baseline)
        line.show(c, size)
    c.end_text()


def _text_appearance(look: _Look, text: str, multiline: bool, comb: int = 0) -> bytes:
    """Variable text in a field (12.7.3.3): the frame, then the text clipped to the
    field inside a marked-content sequence tagged Tx. ``comb`` is the number of cells
    that the text is laid out in, one character in each, or 0."""
    c = ContentBuilder()
    look.frame(c)
    if comb > 1 and look.border is not None and look.border_width > 0:
        for i in range(1, comb):
            x = i * look.width / comb
            c.move_to(x, 0).line_to(x, look.height)
        c.stroke()
    c.raw(b"/Tx BMC")
    inset = look.inset
    pad = inset + 2
    font = look.font
    c.save_state().rectangle(inset, inset, look.width - 2 * inset, look.height - 2 * inset).raw(b"W n")
    if text and comb:
        _show_cells(look, text, comb, c)
    elif text:
        lines, size = _text_lines(look, text, multiline)
        if multiline:
            baseline = look.height - pad - font.ascent * size / 1000
        else:
            baseline = (look.height - (font.ascent - font.descent) * size / 1000) / 2 - font.descent * size / 1000
        c.begin_text().set_font(look.font_name, size).raw(_color_op(look.color, False))
        for line in lines:
            x = _aligned(look, line, size)
            c.set_text_matrix(1, 0, 0, 1, x, baseline)
            line.show(c, size)
            baseline -= size * 1.2
        c.end_text()
    c.restore_state().raw(b"EMC")
    return c.data


def _aligned(look: _Look, line: TextLine, size: float) -> float:
    pad = look.inset + 2
    if look.align == 0:
        return pad
    width = line.width * size / 1000
    return (look.width - width) / 2 if look.align == 1 else look.width - pad - width


def _list_appearance(look: _Look, shown: Sequence[str], selected: Sequence[int]) -> bytes:
    """A list box: one option a line, the chosen ones on a colored band."""
    c = ContentBuilder()
    look.frame(c)
    c.raw(b"/Tx BMC")
    inset = look.inset
    font = look.font
    size = look.size or 12.0
    leading = size * 1.2
    c.save_state().rectangle(inset, inset, look.width - 2 * inset, look.height - 2 * inset).raw(b"W n")
    top = look.height - inset - 1
    for i in selected:
        c.set_fill_rgb(*_SELECTED).rectangle(inset, top - (i + 1) * leading, look.width - 2 * inset, leading).fill()
    if shown:
        c.begin_text().set_font(look.font_name, size).raw(_color_op(look.color, False))
        for i, text in enumerate(shown):
            line = font.line(text)
            baseline = top - i * leading - (leading - (font.ascent - font.descent) * size / 1000) / 2 \
                - font.ascent * size / 1000
            c.set_text_matrix(1, 0, 0, 1, _aligned(look, line, size), baseline)
            line.show(c, size)
        c.end_text()
    c.restore_state().raw(b"EMC")
    return c.data


def _check_appearance(look: _Look, on: bool) -> bytes:
    c = ContentBuilder()
    look.frame(c)
    if on:
        w, h = look.width, look.height
        c.set_line_width(min(w, h) * 0.1).raw(_color_op(look.color, True)).raw(b"1 J 1 j")
        c.move_to(w * 0.2, h * 0.52).line_to(w * 0.42, h * 0.28).line_to(w * 0.8, h * 0.75).stroke()
    return c.data


def _radio_appearance(look: _Look, on: bool) -> bytes:
    c = ContentBuilder()
    look.frame(c, round=True)
    if on:
        c.raw(_color_op(look.color, False))
        _circle(c, look.width / 2, look.height / 2, min(look.width, look.height) * 0.25)
        c.fill()
    return c.data


def _form(data: bytes, width: float, height: float, resources: PdfDictionary | None = None,
          matrix: list[float] | None = None) -> PdfStream:
    d = PdfDictionary({"Type": PdfName("XObject"), "Subtype": PdfName("Form"), "BBox": [0, 0, width, height]})
    if matrix is not None:
        d["Matrix"] = matrix
    if resources is not None:
        d["Resources"] = resources
    return PdfStream(data, d)


# -- new fields ------------------------------------------------------------------


class _Objects:
    """What field writing needs from a writer: add an object, or reserve a number
    and set its object later."""

    def __init__(self, add: Callable[[object], PdfReference], reserve: Callable[[], PdfReference],
                 set: Callable[[PdfReference, object], None]) -> None:
        self.add = add
        self.reserve = reserve
        self.set = set


def _rgb(color: Color | None, name: str) -> tuple[float, float, float] | None:
    if color is None:
        return None
    if len(color) != 3 or not all(isinstance(v, (int, float)) and 0 <= v <= 1 for v in color):
        raise ValueError(f"{name} is three numbers from 0 to 1")
    return float(color[0]), float(color[1]), float(color[2])


def _check_name(name: str) -> str:
    if not isinstance(name, str) or not name:
        raise ValueError("a field needs a name")
    if "." in name:
        raise ValueError("a field name cannot contain '.', which separates the parts of a full name")
    return name


#: What an embedded font holds, if it can, for people to type in a field: Basic Latin and Latin-1.
_TYPED = [chr(c) for c in (*range(0x20, 0x7F), *range(0xA0, 0x100))]


def record_text(use: Callable[..., object], font: StandardFont | TrueTypeFont | None,
                texts: Sequence[str], typed: bool, lines: list[TextLine] | None = None) -> None:
    """Notes with ``use`` what an embedded font draws in a field: ``texts``,
    and if a person may type in it (``typed``) the characters of ``_TYPED``.
    ``lines`` are those the first text is broken into, if it is."""
    if isinstance(font, TrueTypeFont):
        if lines is not None:
            use(font, texts[0], lines)
            texts = texts[1:]
        for text in [*texts, *(c for c in _TYPED if typed and font.can_encode(c))]:
            use(font, text)


_made = count()


class _NewField:
    """A field made on a page. Subclasses write its widget dictionaries and appearances."""

    def __init__(self, name: str, font: str | StandardFont | TrueTypeFont | None, size: float, color: Color,
                 border: Color | None, background: Color | None, read_only: bool, required: bool,
                 tooltip: str | None) -> None:
        from .document import _font

        self.name = _check_name(name)
        self.font = _font(font) if font is not None else None
        self.tooltip = None if tooltip is None else str(tooltip)
        _finite(size)
        if size < 0:
            raise ValueError("font size cannot be negative (0 fits the text to the field)")
        self.size = float(size)
        self.color = _rgb(color, "color")
        if self.color is None:
            raise ValueError("color is three numbers from 0 to 1")
        self.border = _rgb(border, "border")
        self.background = _rgb(background, "background")
        self.flags = (READ_ONLY if read_only else 0) | (REQUIRED if required else 0)
        self.order = next(_made)  # when it was made, among the others
        self.scripts: FieldScripts | None = None
        self.action: Action | None = None  # of a push button
        self.context: Context | None = None  # the pages and layers that the action names, while the field is written
        self.ref: PdfReference | None = None  # where it was written last
        self.layer: object = None  # the Layer open when the field was added
        self.oc: PdfReference | None = None  # its group, while the field is written
        self.places: list[_Place | None] = []  # its widgets' places in the structure tree, in a tagged document
        self.keys: list[int] = []  # their keys in the parent tree not yet written, while the field is

    def look(self, width: float, height: float, font_name: str = "", align: int = 0) -> _Look:
        return _Look(width, height, self.font or standard_font("Helvetica"), font_name, self.size, self.color,
                     align, self.border, 1.0, self.background)

    def widget_entries(self, d: PdfDictionary, rect: Sequence[float], page: PdfReference) -> None:
        d["Rect"] = list(rect)
        d["F"] = _PRINT
        d["P"] = page
        mk = PdfDictionary()
        if self.border is not None:
            mk["BC"] = list(self.border)
        if self.background is not None:
            mk["BG"] = list(self.background)
        if self.caption():
            mk["CA"] = PdfString.text(self.caption())
        if mk:
            d["MK"] = mk
        if self.border is not None:
            d["BS"] = {"W": 1, "S": PdfName("S")}
        if self.oc is not None:
            d["OC"] = self.oc
        if self.keys:
            d["StructParent"] = self.keys.pop(0)
        if self.scripts is not None:
            d["AA"] = self.scripts._dictionary()
        if self.action is not None and self.context is not None:
            d["A"] = self.action._dictionary(self.context)

    def widget_count(self) -> int:
        return 1

    def caption(self) -> str:
        """The text on a push button."""
        return ""

    def texts(self) -> list[str]:
        """What the field shows in its font."""
        return []

    def lines(self) -> list[TextLine] | None:
        """The lines the first of the texts is broken into, if it is."""
        return None

    def typed(self) -> bool:
        """Whether a person may type in the field."""
        return False

    def named(self, d: PdfDictionary) -> PdfDictionary:
        """``d`` with the field's name and its description (TU)."""
        d["T"] = PdfString.text(self.name)
        if self.tooltip is not None:
            d["TU"] = PdfString.text(self.tooltip)
        return d

    def da(self, font_name: str) -> PdfString:
        r, g, b = self.color  # type: ignore[misc]
        return PdfString(b"/%s %s Tf %s %s %s rg" % (font_name.encode("latin-1"), _num(self.size), _num(r), _num(g),
                                                       _num(b)))

    def write(self, objects: _Objects, page: PdfReference,
              fonts: "_FieldFonts") -> tuple[PdfReference, list[PdfReference]]:
        """Writes the field; returns its reference and its widgets'."""
        raise NotImplementedError


class _FieldFonts:
    """The fonts of the form's default resources (DR), by standard font name or
    embedded font: the resource name and the font object. ``embedded`` are the
    embedded fonts' references."""

    def __init__(self, add: Callable[[object], PdfReference], embedded: dict[str | TrueTypeFont, PdfReference],
                 taken: dict[str, PdfObject] | None = None) -> None:
        self._add = add
        self._embedded = embedded
        self._taken = set(taken or {})  # resource names: the edited file's, and those of embedded fonts
        self.used: dict[str | TrueTypeFont, tuple[str, PdfReference]] = {}

    def reserve(self, names: Iterable[str]) -> None:
        """Say that other fonts of the form have these names."""
        self._taken.update(names)

    def use(self, font: StandardFont | TrueTypeFont) -> tuple[str, PdfReference]:
        key = font if isinstance(font, TrueTypeFont) else font.name
        entry = self.used.get(key)
        if entry is None:
            base = "Emb" if isinstance(font, TrueTypeFont) else _FONT_NAMES[font.name]
            name, number = base, 1
            while name in self._taken:
                number += 1
                name = f"{base}{number}"
            if isinstance(font, TrueTypeFont):
                self._taken.add(name)
                entry = self.used[key] = (name, self._embedded[font])
            else:
                entry = self.used[key] = (name, self._add(font.to_dictionary()))
        return entry


class _TextField(_NewField):
    def __init__(self, name: str, rect: tuple[float, float, float, float], value: str,
                 font: str | StandardFont | TrueTypeFont, size: float, color: Color, align: str, multiline: bool,
                 password: bool, max_length: int | None, border: Color | None, background: Color | None,
                 read_only: bool, required: bool, tooltip: str | None, comb: bool = False,
                 scripts: FieldScripts | None = None) -> None:
        super().__init__(name, font, size, color, border, background, read_only, required, tooltip)
        if align not in _ALIGNS:
            raise ValueError("align is 'left', 'center' or 'right'")
        if max_length is not None and (not isinstance(max_length, int) or max_length < 1):
            raise ValueError("max_length is a whole number of at least 1")
        value = str(value)
        if max_length is not None and len(value) > max_length:
            raise ValueError(f"the value is longer than max_length ({max_length})")
        if comb and (max_length is None or max_length > _MAX_COMB or multiline or password):
            raise ValueError(f"a comb field needs a max_length of at most {_MAX_COMB}, "
                             "and cannot be multiline or a password")
        # Fails now for characters the font cannot show; only a multiline field takes line breaks.
        self.font.encode(value.replace("\n", "") if multiline else value)  # type: ignore[union-attr]
        self.rect = rect
        self.value = value
        self.align = _ALIGNS.index(align)
        self.max_length = max_length
        self.flags |= (MULTILINE if multiline else 0) | (PASSWORD if password else 0) | (COMB if comb else 0)
        self.scripts = _check_scripts(scripts)

    def texts(self) -> list[str]:
        if self.flags & COMB:
            return [*_cells(self.value), " "]
        return ["*" if self.flags & PASSWORD else self.value, " "]

    def lines(self) -> list[TextLine] | None:
        if not self.flags & MULTILINE or self.flags & PASSWORD:
            return None
        look = self.look(self.rect[2] - self.rect[0], self.rect[3] - self.rect[1])
        return _text_lines(look, self.value, True)[0]

    def typed(self) -> bool:
        return not self.flags & READ_ONLY

    def write(self, objects: _Objects, page: PdfReference,
              fonts: _FieldFonts) -> tuple[PdfReference, list[PdfReference]]:
        font_name, font_ref = fonts.use(self.font)  # type: ignore[arg-type]
        x1, y1, x2, y2 = self.rect
        look = self.look(x2 - x1, y2 - y1, font_name, self.align)
        shown = "*" * len(self.value) if self.flags & PASSWORD else self.value
        data = _text_appearance(look, shown, bool(self.flags & MULTILINE),
                                self.max_length or 0 if self.flags & COMB else 0)
        normal = objects.add(_form(data, look.width, look.height, PdfDictionary({"Font": {font_name: font_ref}})))
        d = self.named(PdfDictionary({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "FT": PdfName("Tx")}))
        if self.flags:
            d["Ff"] = self.flags
        if self.value:
            d["V"] = PdfString.text(self.value)
        d["DA"] = self.da(font_name)
        if self.align:
            d["Q"] = self.align
        if self.max_length is not None:
            d["MaxLen"] = self.max_length
        self.widget_entries(d, self.rect, page)
        d["AP"] = {"N": normal}
        ref = objects.add(d)
        return ref, [ref]


class _PushButton(_NewField):
    def __init__(self, name: str, rect: tuple[float, float, float, float], caption: str, action: Action | None,
                 font: str | StandardFont | TrueTypeFont, size: float, color: Color, border: Color | None,
                 background: Color | None, read_only: bool, tooltip: str | None) -> None:
        super().__init__(name, font, size, color, border, background, read_only, False, tooltip)
        self._caption = str(caption)
        self.font.encode(self._caption)  # type: ignore[union-attr]
        self.rect = rect
        self.action = action
        self.flags |= PUSHBUTTON

    def caption(self) -> str:
        return self._caption

    def texts(self) -> list[str]:
        return [self._caption]

    def write(self, objects: _Objects, page: PdfReference,
              fonts: _FieldFonts) -> tuple[PdfReference, list[PdfReference]]:
        font_name, font_ref = fonts.use(self.font)  # type: ignore[arg-type]
        look = self.look(self.rect[2] - self.rect[0], self.rect[3] - self.rect[1], font_name, 1)
        normal = objects.add(_form(_text_appearance(look, self._caption, False), look.width, look.height,
                                   PdfDictionary({"Font": {font_name: font_ref}})))
        d = self.named(PdfDictionary({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "FT": PdfName("Btn")}))
        d["Ff"] = self.flags
        d["DA"] = self.da(font_name)
        self.widget_entries(d, self.rect, page)
        d["AP"] = {"N": normal}
        ref = objects.add(d)
        return ref, [ref]


class _Checkbox(_NewField):
    def __init__(self, name: str, x: float, y: float, size: float, checked: bool, color: Color,
                 border: Color | None, background: Color | None, read_only: bool, required: bool,
                 tooltip: str | None) -> None:
        super().__init__(name, None, 0, color, border, background, read_only, required, tooltip)
        self.rect = _box(x, y, size, size)
        self.checked = bool(checked)

    def write(self, objects: _Objects, page: PdfReference,
              fonts: _FieldFonts) -> tuple[PdfReference, list[PdfReference]]:
        look = self.look(self.rect[2] - self.rect[0], self.rect[3] - self.rect[1])
        on = objects.add(_form(_check_appearance(look, True), look.width, look.height))
        off = objects.add(_form(_check_appearance(look, False), look.width, look.height))
        state = PdfName("Yes" if self.checked else "Off")
        d = self.named(PdfDictionary({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "FT": PdfName("Btn")}))
        if self.flags:
            d["Ff"] = self.flags
        d["V"] = state
        self.widget_entries(d, self.rect, page)
        d["AS"] = state
        d["AP"] = {"N": {"Yes": on, "Off": off}}
        ref = objects.add(d)
        return ref, [ref]


class _RadioGroup(_NewField):
    def __init__(self, name: str, buttons: Sequence[tuple[str, float, float]], selected: str | None, size: float,
                 color: Color, border: Color | None, background: Color | None, read_only: bool,
                 required: bool, tooltip: str | None) -> None:
        super().__init__(name, None, 0, color, border, background, read_only, required, tooltip)
        if not buttons:
            raise ValueError("a radio group needs at least one button")
        self.buttons = []
        for value, x, y in buttons:
            if not isinstance(value, str) or not value or value == "Off":
                raise ValueError("each radio button needs a value, which cannot be 'Off'")
            if any(value == v for v, _ in self.buttons):
                raise ValueError(f"two radio buttons have the value {value!r}")
            self.buttons.append((value, _box(x, y, size, size)))
        if selected is not None and selected not in [v for v, _ in self.buttons]:
            raise ValueError(f"{selected!r} is not the value of one of the buttons")
        self.selected = selected
        self.flags |= RADIO | NO_TOGGLE_TO_OFF

    def widget_count(self) -> int:
        return len(self.buttons)

    def write(self, objects: _Objects, page: PdfReference,
              fonts: _FieldFonts) -> tuple[PdfReference, list[PdfReference]]:
        parent = objects.reserve()
        kids = []
        for value, rect in self.buttons:
            look = self.look(rect[2] - rect[0], rect[3] - rect[1])
            on = objects.add(_form(_radio_appearance(look, True), look.width, look.height))
            off = objects.add(_form(_radio_appearance(look, False), look.width, look.height))
            d = PdfDictionary({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "Parent": parent})
            self.widget_entries(d, rect, page)
            d["AS"] = PdfName(value if value == self.selected else "Off")
            d["AP"] = {"N": {value: on, "Off": off}}
            kids.append(objects.add(d))
        d = self.named(PdfDictionary({"FT": PdfName("Btn")}))
        d["Ff"] = self.flags
        d["V"] = PdfName(self.selected if self.selected is not None else "Off")
        d["Kids"] = kids
        objects.set(parent, d)
        return parent, kids


class _Choice(_NewField):
    def __init__(self, name: str, rect: tuple[float, float, float, float], options: Sequence[str],
                 value: str | Sequence[str] | None, combo: bool, editable: bool,
                 font: str | StandardFont | TrueTypeFont, size: float, color: Color, border: Color | None,
                 background: Color | None, read_only: bool, required: bool, tooltip: str | None,
                 multiple: bool = False, scripts: FieldScripts | None = None) -> None:
        super().__init__(name, font, size, color, border, background, read_only, required, tooltip)
        options = [str(o) for o in options]
        if not options:
            raise ValueError("a choice field needs at least one option")
        if len(set(options)) != len(options):
            raise ValueError("the options must differ")
        for option in options:
            self.font.encode(option)  # type: ignore[union-attr]
        index = {option: i for i, option in enumerate(options)}
        values = [] if value is None else \
            [str(v) for v in value] if isinstance(value, Sequence) and not (combo or isinstance(value, str)) else [str(value)]
        for v in values:
            if v not in index and not (combo and editable):
                raise ValueError(f"{v!r} is not one of the options")
            self.font.encode(v)  # type: ignore[union-attr]
        self.rect = rect
        self.options = options
        self.indexes = [] if combo else sorted({index[v] for v in values})  # a list box's chosen options
        if len(self.indexes) > 1 and not multiple:
            raise ValueError("a list box takes one option, unless it is made with multiple=True")
        self.values = values if combo else [options[i] for i in self.indexes]
        self.combo = combo
        self.scripts = _check_scripts(scripts)
        self.flags |= (COMBO if combo else 0) | (EDIT if combo and editable else 0) | (MULTI_SELECT if multiple else 0)

    def texts(self) -> list[str]:
        return [*self.options, *(self.values or [""])]

    def typed(self) -> bool:
        return bool(self.flags & EDIT) and not self.flags & READ_ONLY

    def write(self, objects: _Objects, page: PdfReference,
              fonts: _FieldFonts) -> tuple[PdfReference, list[PdfReference]]:
        font_name, font_ref = fonts.use(self.font)  # type: ignore[arg-type]
        x1, y1, x2, y2 = self.rect
        look = self.look(x2 - x1, y2 - y1, font_name)
        if self.combo:
            data = _text_appearance(look, self.values[0] if self.values else "", False)
        else:
            data = _list_appearance(look, self.options, self.indexes)
        normal = objects.add(_form(data, look.width, look.height, PdfDictionary({"Font": {font_name: font_ref}})))
        d = self.named(PdfDictionary({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "FT": PdfName("Ch")}))
        if self.flags:
            d["Ff"] = self.flags
        if self.values:
            texts = [PdfString.text(v) for v in self.values]
            d["V"] = texts[0] if len(texts) == 1 else texts
        d["DA"] = self.da(font_name)
        d["Opt"] = [PdfString.text(o) for o in self.options]
        if self.indexes:
            d["I"] = self.indexes
        self.widget_entries(d, self.rect, page)
        d["AP"] = {"N": normal}
        ref = objects.add(d)
        return ref, [ref]


def _check_scripts(scripts: FieldScripts | None) -> FieldScripts | None:
    if scripts is not None and not isinstance(scripts, FieldScripts):
        raise TypeError("scripts are FieldScripts")
    return scripts


def write_fields(objects: _Objects, fields: Sequence[_NewField], page: PdfReference,
                 fonts: _FieldFonts, layers: dict[int, PdfReference] | None = None,
                 tree: "AnnotationKeys | None" = None,
                 context: "Context | None" = None) -> tuple[list[PdfReference], list[PdfReference]]:
    """Writes a page's new fields; returns the fields' references (for the form's
    Fields) and the widgets' (for the page's Annots). ``layers`` are the groups'
    references, by id of their Layer, for the widgets' OC entries; ``tree``
    notes the widgets in the structure tree, and ``context`` gives what the
    actions of push buttons name."""
    field_refs: list[PdfReference] = []
    widget_refs: list[PdfReference] = []
    for f in fields:
        f.oc = None if f.layer is None or layers is None else layers[id(f.layer)]
        keys = [tree.take() for _ in f.places] if tree is not None else []
        f.keys = list(keys)
        f.context = context
        ref, widgets = f.write(objects, page, fonts)
        f.ref = ref
        for place, key, widget in zip(f.places, keys, widgets):
            tree.written[id(place)] = (key, widget)  # type: ignore[union-attr]
        field_refs.append(ref)
        widget_refs.extend(widgets)
    return field_refs, widget_refs


def form_dictionary(fields: list[PdfReference], fonts: _FieldFonts, existing: PdfDictionary | None = None,
                    resolve: Callable[[PdfObject | None], PdfObject] = lambda o: o,  # type: ignore
                    made: Iterable[_NewField] = ()) -> PdfDictionary:
    """The interactive form dictionary (12.7.2): an existing one with the new
    fields and fonts added, or a new one. Those of the fields ``made`` that are
    calculated are so in the order that they were made in (CO)."""
    d = PdfDictionary(existing) if existing is not None else PdfDictionary()
    old = resolve(d.get("Fields"))
    d["Fields"] = [*(old if isinstance(old, PdfArray) else []), *fields]
    calculated = [f for f in made if f.scripts is not None and f.scripts.calculate is not None]
    if calculated:
        order = resolve(d.get("CO"))
        d["CO"] = [*(order if isinstance(order, PdfArray) else []),
                   *(f.ref for f in sorted(calculated, key=lambda f: f.order))]
    if fonts.used:
        dr = resolve(d.get("DR"))
        dr = PdfDictionary(dr) if isinstance(dr, PdfDictionary) else PdfDictionary()
        font_dict = resolve(dr.get("Font"))
        font_dict = PdfDictionary(font_dict) if isinstance(font_dict, PdfDictionary) else PdfDictionary()
        for name, ref in fonts.used.values():
            font_dict[name] = ref
        dr["Font"] = font_dict
        d["DR"] = dr
    return d


# -- filling and flattening ------------------------------------------------------


def _parse_da(da: PdfObject | None) -> tuple[str | None, float, tuple[float, ...]]:
    """The font resource name, size and color of a default appearance string
    (12.7.3.3), such as ``/Helv 0 Tf 0 g``. Unreadable parts get defaults."""
    font_name: str | None = None
    size = 0.0
    color: tuple[float, ...] = (0.0,)
    if not isinstance(da, PdfString):
        return font_name, size, color
    tokens = [t for t in _WHITESPACE.split(da.value.decode("latin-1")) if t][:1000]
    for i, token in enumerate(tokens):
        if token == "Tf" and i >= 2 and tokens[i - 2].startswith("/") and _NUMBER.match(tokens[i - 1]):
            font_name = _name_of(tokens[i - 2])
            size = abs(float(tokens[i - 1]))
        elif token in ("g", "rg", "k"):
            count = {"g": 1, "rg": 3, "k": 4}[token]
            if i >= count and all(_NUMBER.match(t) for t in tokens[i - count:i]):
                color = tuple(min(1.0, max(0.0, float(t))) for t in tokens[i - count:i])
    if size > 10_000:
        size = 0.0
    return font_name, size, color


def _name_of(token: str) -> str | None:
    """The name a word of a default appearance string is."""
    try:
        name = Parser(token.encode("latin-1")).parse_object()
    except PdfError:
        return None
    return name.value if isinstance(name, PdfName) else None


# A number as content streams write them (7.3.3): no exponents, no "inf" or "nan".
_NUMBER = re.compile(r"[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)\Z")
_WHITESPACE = re.compile(r"[\x00\t\n\x0c\r ]+")  # white-space characters (7.2.2)


def _standard_for(reader: "PdfReader", acro: PdfDictionary, font_name: str | None) -> StandardFont:
    """The standard font to draw a field's text with: the one its default
    appearance names, if that is a standard font, else Helvetica."""
    if font_name is not None:
        dr = reader.resolve(acro.get("DR"))
        fonts = reader.resolve(dr.get("Font")) if isinstance(dr, PdfDictionary) else None
        font = reader.resolve(fonts.get(font_name)) if isinstance(fonts, PdfDictionary) else None
        base = reader.resolve(font.get("BaseFont")) if isinstance(font, PdfDictionary) else None
        if isinstance(base, PdfName):
            name = base.value.split("+", 1)[1] if len(base.value) > 7 and base.value[6] == "+" else base.value
            if name in STANDARD_FONTS:
                return standard_font(name)
    return standard_font("Helvetica")


def _style(filling: "_Filling", inherited: dict[str, PdfObject]) -> \
        tuple[str, float, tuple[float, ...], StandardFont, int]:
    """How a field's text is drawn: the font's resource name, the size, the color, a standard font and the alignment."""
    reader = filling.reader
    acro = reader.resolve(reader.catalog.get("AcroForm"))
    acro = acro if isinstance(acro, PdfDictionary) else PdfDictionary()
    font_name, size, color = filling.style(inherited.get("DA", reader.resolve(acro.get("DA"))))
    font_name = font_name or "Helv"  # also for an empty name, which some readers do not find
    q = inherited.get("Q", reader.resolve(acro.get("Q")))
    align = q.value if isinstance(q, PdfInteger) and q.value in (0, 1, 2) else 0
    return font_name, size, color, _standard_for(reader, acro, font_name), align


def _widget_look(reader: "PdfReader", widget: PdfDictionary, font: StandardFont | TrueTypeFont, font_name: str, size: float,
                 color: tuple[float, ...], align: int) -> tuple[_Look, list[float] | None]:
    """The look of an existing widget, and the appearance's Matrix for a rotated one."""
    rect = _rect_of(reader, widget) or (0.0, 0.0, 0.0, 0.0)
    width, height = rect[2] - rect[0], rect[3] - rect[1]
    mk = reader.resolve(widget.get("MK"))
    border = background = None
    rotation = 0
    if isinstance(mk, PdfDictionary):
        bc = _numbers(reader, mk.get("BC"))
        bg = _numbers(reader, mk.get("BG"))
        border = tuple(min(1.0, max(0.0, v)) for v in bc) if bc and len(bc) in (1, 3, 4) else None
        background = tuple(min(1.0, max(0.0, v)) for v in bg) if bg and len(bg) in (1, 3, 4) else None
        r = reader.resolve(mk.get("R"))
        rotation = r.value % 360 // 90 * 90 if isinstance(r, PdfInteger) else 0
    border_width = 1.0
    bs = reader.resolve(widget.get("BS"))
    if isinstance(bs, PdfDictionary):
        w = reader.resolve(bs.get("W"))
        if isinstance(w, (PdfInteger, PdfReal)) and 0 <= w.value < 100:
            border_width = float(w.value)
    matrix = None
    if rotation in (90, 270):
        width, height = height, width
    if rotation:
        matrix = {90: [0, 1, -1, 0, 0, 0], 180: [-1, 0, 0, -1, 0, 0], 270: [0, -1, 1, 0, 0, 0]}[rotation]
    return _Look(width, height, font, font_name, size, color, align, border, border_width, background), matrix


class _Options:
    """The options of a choice field, as a fill needs them."""

    def __init__(self, options: list[tuple[str, str]]) -> None:
        self.export = [export for export, _ in options]
        self.shown = [shown for _, shown in options]
        self.index: dict[str, int] = {}  # by export value, the first of each
        for i, (export, _) in enumerate(options):
            self.index.setdefault(export, i)
        self.characters = sum(len(shown) + 1 for shown in self.shown)


class _Filling:
    """What filling the fields of a document shares: options and default appearance
    strings, each read once however many fields name it, and how much text is drawn."""

    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        # By id, with the object, so that the id stays its own.
        self._options: dict[int, tuple[PdfObject | None, _Options]] = {}
        self._styles: dict[int, tuple[PdfObject | None, tuple[str | None, float, tuple[float, ...]]]] = {}
        self._drawn: dict[str, int] = {}
        self._total = 0

    def options(self, opt: PdfObject | None) -> _Options:
        found = self._options.get(id(opt))
        if found is None:
            found = self._options[id(opt)] = (opt, _Options(_choice_options(self.reader, opt)))
        return found[1]

    def style(self, da: PdfObject | None) -> tuple[str | None, float, tuple[float, ...]]:
        found = self._styles.get(id(da))
        if found is None:
            found = self._styles[id(da)] = (da, _parse_da(da))
        return found[1]

    def count(self, node: _Node, characters: int) -> None:
        """Count what a field draws, in place of what it drew before; raises ValueError if it is too much."""
        self._total -= self._drawn.pop(node.name, 0)
        amount = max(1, len(node.widgets)) * characters
        if self._total + amount > MAX_FILLED_TEXT:
            raise ValueError(f"filling field {node.name!r} would draw too much text")
        self._drawn[node.name] = amount
        self._total += amount


class _Fill:
    """A value set on an existing field, worked out when it is set: the field's
    new dictionary and each widget's."""

    def __init__(self, node: _Node, value: PdfObject, widget_states: list[PdfName | None],
                 appearances: list[tuple[bytes, _Look, list[float] | None]] | None,
                 font: StandardFont | TrueTypeFont | None, font_name: str | None, indexes: Sequence[int] = (),
                 texts: Sequence[str] = (), typed: bool = False, lines: list[TextLine] | None = None) -> None:
        self.node = node
        self.value = value
        self.widget_states = widget_states  # for buttons: each widget's new AS
        self.appearances = appearances  # for text and choices: each widget's new appearance
        self.font = font
        self.font_name = font_name
        self.indexes = indexes  # a choice's chosen options, in ascending order
        self.texts = texts  # what it shows
        self.typed = typed  # whether a person may type in the field
        self.lines = lines  # those the first of the texts is broken into, for every widget


def plan_fill(filling: _Filling, node: _Node, value: str | bool | Sequence[str],
              embedded: TrueTypeFont | None = None) -> _Fill:
    """Checks a value for a field and works out what changes; raises ValueError if
    the field cannot take it. The text is drawn with ``embedded`` if given."""
    reader = filling.reader
    kind = node.kind(reader)
    if embedded is not None and kind in ("checkbox", "radio"):
        raise ValueError(f"field {node.name!r} shows no text, so it takes no font")
    if node.ref is None:
        raise ValueError(f"field {node.name!r} is not an indirect object, so it cannot be changed")
    if any(ref is None for ref, _ in node.widgets):
        raise ValueError(f"a widget of field {node.name!r} is not an indirect object, so it cannot be changed")
    if kind in ("checkbox", "radio"):
        first = _on_states(reader, node.widgets, 1)
        if isinstance(value, bool):
            if kind == "radio":
                raise ValueError(f"field {node.name!r} is a radio group: give the value of a button")
            state = (first or ["Yes"])[0] if value else "Off"
        elif isinstance(value, str):
            state = value
        else:
            raise ValueError("a check box or radio button takes True, False or the name of a state")
        names = _state_names(state)
        shown_state: str | None = None
        widget_states = []
        bare = kind == "checkbox" and not first  # it has no appearances, so any state may be the one that is on
        known = isinstance(value, bool) or state == "Off"
        for _, widget in node.widgets:
            looks = _looks(reader, widget)
            own = state if bare else None if looks is None else next((name for name in names if name in looks), None)
            shown_state = shown_state or own
            widget_states.append(PdfName("Off" if own is None else own))
        if not known and shown_state is None:
            states = _on_states(reader, node.widgets, 21)
            listed = ", ".join([name_text(name) for name in states[:20]] + (["..."] if len(states) > 20 else []) + ["Off"])
            raise ValueError(f"field {node.name!r} has no state {value!r}; it has: {listed}")
        return _Fill(node, PdfName(state if shown_state is None else shown_state), widget_states, None, None, None)
    if kind not in ("text", "combo", "list"):
        raise ValueError(f"field {node.name!r} is a {kind or 'field of unknown type'}, which cannot be filled in")
    flags = _flags(node.inherited.get("Ff"))
    chosen: list[str] | None = None  # what a list box is given as a sequence
    if kind == "list" and isinstance(value, Sequence) and not isinstance(value, str):
        chosen = list(value)
    elif kind == "list" and value == "" and "" not in filling.options(node.inherited.get("Opt")).index:
        chosen = []
    if not (isinstance(value, str) if chosen is None else all(isinstance(v, str) for v in chosen)):
        raise ValueError(f"field {node.name!r} takes text")
    font_name, size, color, standard, align = _style(filling, node.inherited)
    font: StandardFont | TrueTypeFont = embedded if embedded is not None else standard
    multiline = kind == "text" and bool(flags & MULTILINE)
    comb = _comb(flags, node.inherited.get("MaxLen")) if kind == "text" else 0
    indexes: list[int] = []
    options = None
    new_value: PdfObject
    if kind == "list":
        options = filling.options(node.inherited.get("Opt"))
        for text in [value] if chosen is None else chosen:
            if text not in options.index:
                raise ValueError(f"{text!r} is not one of the options of field {node.name!r}")
        by_index = {options.index[text]: text for text in ([value] if chosen is None else chosen)}
        indexes = sorted(by_index)
        if len(indexes) > 1 and not flags & MULTI_SELECT:
            raise ValueError(f"field {node.name!r} takes one option")
        filling.count(node, options.characters)
        shown = "".join(options.shown[i] for i in indexes)
        texts = [PdfString.text(by_index[i]) for i in indexes]
        new_value = texts[0] if len(texts) == 1 else PdfArray(texts)
    else:
        shown = value  # type: ignore[assignment]
        new_value = PdfString.text(shown)
        if kind == "text":
            max_len = node.inherited.get("MaxLen")
            if isinstance(max_len, PdfInteger) and 0 < max_len.value < len(shown):  # 0 is no limit
                raise ValueError(f"field {node.name!r} takes at most {max_len.value} characters")
            filling.count(node, (len(shown) + 1 + comb) * (5 if multiline or comb else 1))
            if flags & PASSWORD:
                shown = "*" * len(shown)
            if multiline:  # a carriage return is a line break too, and how many programs write one
                shown = shown.replace("\r\n", "\n").replace("\r", "\n")
        else:
            options = filling.options(node.inherited.get("Opt"))
            index = options.index.get(shown)
            if index is not None:
                indexes = [index]
                shown = options.shown[index]
            elif shown and not flags & EDIT:
                raise ValueError(f"{value!r} is not one of the options of field {node.name!r}")
            filling.count(node, len(shown) + 1)
    font.encode(shown.replace("\n", "") if multiline else shown)  # raises ValueError for characters it cannot show
    if embedded is not None and multiline:
        font.encode(" ")  # to wrap lines with
    appearances = []
    lines: list[TextLine] | None = [] if multiline else None
    for _, widget in node.widgets:
        look, matrix = _widget_look(reader, widget, font, font_name, size, color, align)
        if kind == "list":
            data = _list_appearance(look, options.shown, indexes)  # type: ignore[union-attr]
        else:
            data = _text_appearance(look, shown, multiline, comb)
        if lines is not None:
            lines += _text_lines(look, shown, True)[0]
        appearances.append((data, look, matrix))
    drawn = options.shown if kind == "list" and options is not None \
        else [shown, " "] if multiline else _cells(shown) if comb else [shown]
    typed = not flags & READ_ONLY and (kind == "text" or kind == "combo" and bool(flags & EDIT))
    return _Fill(node, new_value, [], appearances, font, font_name, indexes, drawn, typed, lines)


def apply_fills(reader: "PdfReader", fills: Sequence[_Fill], add: Callable[[object], PdfReference],
                replaced: dict[int, tuple[PdfReference, PdfObject]], field_fonts: _FieldFonts) -> None:
    """Writes the new field and widget dictionaries (and appearances) into ``replaced``.
    A field filled with an embedded font names it, from ``field_fonts``, in its default appearance."""
    fonts: dict[str, PdfReference] = {}

    def changed(ref: PdfReference, original: PdfDictionary) -> PdfDictionary:
        entry = replaced.get(ref.number)
        if entry is None:
            entry = replaced[ref.number] = (ref, PdfDictionary(original))
        return entry[1]  # type: ignore[return-value]

    for fill in fills:
        node = fill.node
        field_dict = changed(node.ref, node.dictionary)  # type: ignore[arg-type]
        field_dict["V"] = fill.value
        if fill.indexes:
            field_dict["I"] = list(fill.indexes)
        elif "I" in field_dict:
            del field_dict["I"]
        if "RV" in field_dict:  # the old value as rich text (12.7.3.4)
            del field_dict["RV"]
        da = None
        if isinstance(fill.font, TrueTypeFont):
            look = fill.appearances[0][1] if fill.appearances else None
            name, embedded_ref = field_fonts.use(fill.font)
            if look is not None:
                da = PdfString(b"/%s %s Tf %s" % (name.encode("latin-1"), _num(look.size), _color_op(look.color, False)))
                field_dict["DA"] = da
        for i, (ref, widget) in enumerate(node.widgets):
            w = changed(ref, widget)  # type: ignore[arg-type]
            if fill.appearances is None:
                w["AS"] = fill.widget_states[i]
                continue
            data, look, matrix = fill.appearances[i]
            if isinstance(fill.font, TrueTypeFont):
                font_ref: PdfReference | None = embedded_ref
                if "DA" in w:
                    w["DA"] = da  # type: ignore[assignment]
            else:
                font_ref = fonts.get(fill.font.name)  # type: ignore[union-attr]
                if font_ref is None:
                    font_ref = fonts[fill.font.name] = add(fill.font.to_dictionary())  # type: ignore[union-attr]
            w["AP"] = {"N": add(_form(data, look.width, look.height,
                                      PdfDictionary({"Font": {fill.font_name: font_ref}}), matrix))}


class FieldLooks:
    """Draws the widgets of a document that have no appearance in it. A viewer draws those itself from the field's
    value, so they are seen as well (12.7.3.3): text and choices, the marks of buttons and the captions of push buttons.
    If the form has NeedAppearances, viewers do so for all text and choices: what the file has may show an old value.
    An appearance with the text of the value is kept, as it may have a font that can show more."""

    def __init__(self, reader: "PdfReader", add: Callable[[object], PdfReference]) -> None:
        self._filling = _Filling(reader)
        self._values = _Values(reader)
        self._add = add
        self._fonts: dict[str, PdfReference] = {}
        self._total = 0
        acro = reader.resolve(reader.catalog.get("AcroForm"))
        self._needed = isinstance(acro, PdfDictionary) and reader.resolve(acro.get("NeedAppearances")) == PdfBoolean(True)

        # The text of the appearances, by the identity of their streams, which are kept with it.
        self._pictures: dict[int, tuple[PdfObject, str | None]] = {}
        self._extractor = _Extractor(reader)

    def draw(self, widget: PdfDictionary) -> tuple[bool, PdfReference | None]:
        """Whether a widget is seen otherwise than as the appearance that the file has for it, and
        the appearance for it then, or None if it shows nothing."""
        reader = self._filling.reader
        ap = reader.resolve(widget.get("AP"))
        ref = ap.get("N") if isinstance(ap, PdfDictionary) else None
        picture = reader.resolve(ref)
        pictured = isinstance(picture, (PdfDictionary, PdfStream))
        if pictured and not self._needed:
            return False, None
        inherited: dict[str, PdfObject] = {}
        d: PdfObject = widget
        for _ in range(_MAX_DEPTH):
            if not isinstance(d, PdfDictionary):
                break
            for key in (*_INHERITED, "I", "TI"):
                if key in d and key not in inherited:
                    inherited[key] = reader.resolve(d[key])
            d = reader.resolve(d.get("Parent"))
        kind = _Node("", None, widget, inherited, []).kind(reader)
        if pictured and (kind not in ("text", "combo", "list") or self._is_right(widget, kind, inherited, ref, picture)):
            return False, None
        return True, self._draw(widget, kind, inherited, pictured) if kind not in ("", "signature") else None

    def _is_right(self, widget: PdfDictionary, kind: str, inherited: dict[str, PdfObject], ref: PdfObject | None,
                  picture: PdfObject) -> bool:
        """Whether an appearance has the text of the field's value. Which options of a list are chosen is not told
        by its text."""
        if kind == "list" or not isinstance(picture, PdfStream):
            return False
        text = self._text(widget, kind, inherited)
        self._count(len(text) + 1)
        if id(picture) not in self._pictures:
            try:
                found: str | None = self._extractor.form_text(ref).translate(_NO_SPACE)
            except PdfError:
                found = None
            self._pictures[id(picture)] = picture, found
        return self._pictures[id(picture)][1] == text.translate(_NO_SPACE)

    def _text(self, widget: PdfDictionary, kind: str, inherited: dict[str, PdfObject]) -> str:
        """The text that a field shows, if it is not a list."""
        if kind == "button":
            return _caption(self._filling.reader, widget)
        text = self._values.text(inherited.get("V")) or ""
        if kind == "combo":
            options, chosen = self._chosen(inherited)
            return options.shown[chosen[0]] if chosen else text
        return "*" * len(text) if _flags(inherited.get("Ff")) & PASSWORD else text

    def _draw(self, widget: PdfDictionary, kind: str, inherited: dict[str, PdfObject], pictured: bool) -> PdfReference | None:
        reader = self._filling.reader
        font_name, size, color, font, align = _style(self._filling, inherited)
        look, matrix = _widget_look(reader, widget, font, font_name, size, color, 1 if kind == "button" else align)
        comb = _comb(_flags(inherited.get("Ff")), inherited.get("MaxLen")) if kind == "text" else 0
        if not (look.width > 0 and look.height > 0):
            return None
        framed = look.border is not None or look.background is not None
        if kind in ("checkbox", "radio"):
            state = inherited.get("V") if "AS" not in widget else reader.resolve(widget["AS"])
            on = isinstance(state, PdfName) and state.value != "Off"
            if not (on or framed):
                return None
            data = _check_appearance(look, on) if kind == "checkbox" else _radio_appearance(look, on)
            return self._add(_form(data, look.width, look.height, None, matrix))
        multiline = kind == "text" and bool(_flags(inherited.get("Ff")) & MULTILINE)
        shown: Sequence[str] = ()  # of a list box
        try:
            if kind == "list":
                options, chosen = self._chosen(inherited)
                first = inherited.get("TI")  # the option at the top
                top = min(max(first.value, 0), len(options.shown)) if isinstance(first, PdfInteger) else 0
                rows = min(look.height / ((look.size or 12.0) * 1.2), len(options.shown) - top)
                shown = options.shown[top:top + int(rows) + 1]  # no more than fit
                if not (shown or framed):
                    return None
                self._count(sum(map(len, shown)) + len(shown))
                data = _list_appearance(look, shown, [i - top for i in chosen if top <= i < top + len(shown)])
            else:
                text = self._text(widget, kind, inherited)
                if not (text or framed):
                    return None
                self._count((len(text) + 1 + comb) * (5 if multiline or comb else 1))
                text = _LINE_END.sub("\n" if multiline else " ", text).replace("\t", " ")
                data = _text_appearance(look, text, multiline, comb)
        except ValueError as error:
            why = "has to be drawn anew (NeedAppearances)" if pictured else "has no appearance in the file"
            raise ValueError(f"field {_full_name(reader, widget)!r} {why} and cannot be drawn: "
                             f"{error}; set_field can draw text in an embedded font") from error
        if font.name not in self._fonts:
            self._fonts[font.name] = self._add(font.to_dictionary())
        resources = PdfDictionary({"Font": {font_name: self._fonts[font.name]}})
        return self._add(_form(data, look.width, look.height, resources, matrix))

    def _chosen(self, inherited: dict[str, PdfObject]) -> tuple[_Options, list[int]]:
        """The options of a choice, and which are chosen. Where some have the same export value, I says which of
        them; it does not count if it disagrees with V (12.7.4.4)."""
        reader = self._filling.reader
        options = self._filling.options(inherited.get("Opt"))
        value, listed = inherited.get("V"), inherited.get("I")
        self._count(sum(len(a) for a in (value, listed) if isinstance(a, PdfArray)))
        texts = [self._values.text(reader.resolve(v)) for v in (value if isinstance(value, PdfArray) else [value])]
        values = {text for text in texts if text is not None}
        if isinstance(listed, PdfArray) and values:
            places = [i.value if isinstance(i, PdfInteger) else -1 for i in map(reader.resolve, listed)]
            if all(0 <= i < len(options.export) for i in places) and {options.export[i] for i in places} == values:
                return options, sorted(set(places))
        return options, sorted(options.index[text] for text in values if text in options.index)

    def _count(self, characters: int) -> None:
        self._total += characters
        if self._total > MAX_FILLED_TEXT:
            raise ValueError("the fields would draw too much text")


_LINE_END = re.compile(r"\r\n|\r|\n")
_NO_SPACE = dict.fromkeys([*range(0x09, 0x21), 0xA0])


def _caption(reader: "PdfReader", widget: PdfDictionary) -> str:
    """The text on a push button (12.5.6.19), if it does not show its icon only."""
    mk = reader.resolve(widget.get("MK"))
    if not isinstance(mk, PdfDictionary) or reader.resolve(mk.get("TP")) == PdfInteger(1):
        return ""
    return _value_text(reader.resolve(mk.get("CA"))) or ""


def _full_name(reader: "PdfReader", widget: PdfDictionary) -> str:
    names: list[str] = []
    d: PdfObject = widget
    for _ in range(_MAX_DEPTH):
        if not isinstance(d, PdfDictionary):
            break
        name = _value_text(reader.resolve(d.get("T")))
        if name:
            names.insert(0, name)
        d = reader.resolve(d.get("Parent"))
    return ".".join(names)


def flatten_page(resolve: Callable[[PdfObject | None], PdfObject], annots: Sequence[PdfObject],
                 add: Callable[[object], PdfReference],
                 looks: FieldLooks, current: Container[int] | None) -> tuple[
                     list[PdfObject], list[tuple[PdfReference, list[float]]]]:
    """Splits a page's annotations into those that stay and the widgets to draw in
    the page instead: (appearance form XObject, matrix for ``cm``) pairs, in the
    order of the page's annotations. ``resolve`` sees the edit's new and changed
    objects, so a field filled in the same edit is drawn with its new value.
    ``looks`` draws the widgets that have no appearance, or an outdated one; ``current``
    has the object numbers of those that got theirs in this edit, and is None if all did.

    The matrix maps the appearance's box, after its own Matrix, onto the
    widget's rectangle, as a viewer does (12.5.5)."""
    keep: list[PdfObject] = []
    draws: list[tuple[PdfReference, list[float]]] = []
    for item in annots:
        d = resolve(item)
        if not isinstance(d, PdfDictionary) or resolve(d.get("Subtype")) != PdfName("Widget"):
            keep.append(item)
            continue
        flags = resolve(d.get("F"))
        if isinstance(flags, PdfInteger) and flags.value & _NOT_SEEN:
            continue
        ap = resolve(d.get("AP"))
        normal_ref = ap.get("N") if isinstance(ap, PdfDictionary) else None
        normal = resolve(normal_ref)
        new = current is None or isinstance(item, PdfReference) and item.number in current
        if not new or not isinstance(normal, (PdfDictionary, PdfStream)):
            otherwise, look = looks.draw(d)
            if otherwise:
                normal_ref, normal = look, resolve(look)
        if isinstance(normal, PdfDictionary):
            state = resolve(d.get("AS"))
            normal_ref = normal.get(state.value) if isinstance(state, PdfName) else None
            normal = resolve(normal_ref)
        if not isinstance(normal, PdfStream):
            continue
        rect = _numbers_with(resolve, d.get("Rect"))
        bbox = _numbers_with(resolve, normal.dictionary.get("BBox"))
        matrix = _numbers_with(resolve, normal.dictionary.get("Matrix"))
        if rect is None or len(rect) != 4 or bbox is None or len(bbox) != 4:
            continue
        x1, y1 = min(rect[0], rect[2]), min(rect[1], rect[3])
        x2, y2 = max(rect[0], rect[2]), max(rect[1], rect[3])
        if matrix is None or len(matrix) != 6:
            matrix = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0]
        a, b, c, m_d, e, f = matrix
        xs = []
        ys = []
        for x, y in ((bbox[0], bbox[1]), (bbox[2], bbox[1]), (bbox[0], bbox[3]), (bbox[2], bbox[3])):
            xs.append(a * x + c * y + e)
            ys.append(b * x + m_d * y + f)
        box_w = max(xs) - min(xs)
        box_h = max(ys) - min(ys)
        if not (box_w > 0 and box_h > 0):
            continue
        sx = (x2 - x1) / box_w
        sy = (y2 - y1) / box_h
        cm = [sx, 0.0, 0.0, sy, x1 - min(xs) * sx, y1 - min(ys) * sy]
        if resolve(normal.dictionary.get("Subtype")) != PdfName("Form") or not isinstance(normal_ref, PdfReference):
            # Only a form XObject can be drawn with Do; an appearance stream may lack the entries.
            fixed = PdfStream(normal.data, PdfDictionary(normal.dictionary))
            fixed.dictionary["Type"] = PdfName("XObject")
            fixed.dictionary["Subtype"] = PdfName("Form")
            normal_ref = add(fixed)
        draws.append((normal_ref, cm))
    return keep, draws


def _numbers_with(resolve: Callable[[PdfObject | None], PdfObject], obj: PdfObject | None) -> list[float] | None:
    """The numbers of an array: a color, a rectangle or a matrix, so never more than six."""
    array = resolve(obj)
    if not isinstance(array, PdfArray) or len(array) > 6:
        return None
    out = []
    for item in array:
        value = resolve(item)
        if not isinstance(value, (PdfInteger, PdfReal)):
            return None
        out.append(float(value.value))
    return out
