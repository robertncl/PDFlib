"""Annotations (ISO 32000-1:2008, 12.5): notes, highlights and other markup
that sits on top of a page and that viewers let people see, hide and reply to.

Add them with the ``add_`` methods of a page (:class:`~pdflib.document.Page`,
also of a page being edited); read a page's annotations with
:meth:`PdfReader.annotations <pdflib.reader.PdfReader.annotations>`.

Every annotation is written with an appearance stream (12.5.5), so that it looks
the same in every viewer, and with the Print flag, so that it prints. Sizes and
positions are in points, in the page's default coordinates.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Callable, Sequence

from .content import ContentBuilder, _num
from .fonts import StandardFont
from ._shaping import TextLine
from .objects import (PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfReference, PdfStream,
                      PdfString, name_text)

from .truetype import TrueTypeFont

if TYPE_CHECKING:
    from .reader import PdfReader
    from .structure import AnnotationKeys, _Place

__all__ = ["Annotation", "NOTE_ICONS"]

Color = tuple[float, float, float]
Add = Callable[[Any], PdfReference]

#: Icons a note (a text annotation) can show (12.5.6.4).
NOTE_ICONS = ("Comment", "Key", "Note", "Help", "NewParagraph", "Paragraph", "Insert")

_PRINT = 4  # annotation flag (12.5.3)
_KAPPA = 0.5522847498  # control point distance for a quarter circle of radius 1, as Bézier curves


@dataclass(frozen=True)
class Annotation:
    """An annotation read from a page: its type (``"Text"``, ``"Highlight"``,
    ``"Link"`` ...), its rectangle (left, bottom, right, top) or None, its text
    (Contents) and author (T), its color as 1, 3 or 4 components, the web
    address a link opens, and the whole dictionary for anything else."""

    subtype: str
    rect: tuple[float, float, float, float] | None
    contents: str | None
    author: str | None
    color: tuple[float, ...] | None
    uri: str | None
    dictionary: PdfDictionary


def _finite(*values: float) -> None:
    if not all(isinstance(v, (int, float)) and math.isfinite(v) for v in values):
        raise ValueError("positions and sizes must be finite numbers")


def _box(x: float, y: float, width: float, height: float) -> tuple[float, float, float, float]:
    _finite(x, y, width, height)
    if width <= 0 or height <= 0:
        raise ValueError("an annotation needs a positive width and height")
    return float(x), float(y), float(x) + float(width), float(y) + float(height)


def _color(color: Sequence[float] | None, name: str = "color") -> Color | None:
    if color is None:
        return None
    if len(color) != 3 or not all(isinstance(v, (int, float)) and 0 <= v <= 1 for v in color):
        raise ValueError(f"{name} is three numbers from 0 to 1")
    return float(color[0]), float(color[1]), float(color[2])


def _opacity(opacity: float | None) -> float | None:
    if opacity is None:
        return None
    if not (isinstance(opacity, (int, float)) and 0 <= opacity <= 1):
        raise ValueError("opacity is a number from 0 to 1")
    return float(opacity)


def _ellipse(c: ContentBuilder, x1: float, y1: float, x2: float, y2: float) -> None:
    """An ellipse inside the box, as four Bézier curves."""
    cx, cy, rx, ry = (x1 + x2) / 2, (y1 + y2) / 2, (x2 - x1) / 2, (y2 - y1) / 2
    kx, ky = rx * _KAPPA, ry * _KAPPA
    c.move_to(cx + rx, cy)
    c.curve_to(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry)
    c.curve_to(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy)
    c.curve_to(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry)
    c.curve_to(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy)
    c.close_path()


class _New:
    """An annotation to write. Subclasses give the subtype, the entries
    particular to it and the appearance."""

    subtype = ""

    def __init__(self, rect: tuple[float, float, float, float], contents: str | None, author: str | None,
                 color: Color | None, opacity: float | None) -> None:
        self.rect = rect
        self.contents = None if contents is None else str(contents)
        self.author = None if author is None else str(author)
        self.color = color
        self.opacity = _opacity(opacity)
        self.layer: object = None  # the Layer open when the annotation was added
        self.font: StandardFont | TrueTypeFont | None = None  # of the text it shows
        self.font_ref: PdfReference | None = None  # the embedded font, while the annotation is written
        self.place: "_Place | None" = None  # its place in the structure tree, in a tagged document

    def entries(self, d: dict) -> None:
        """Entries particular to the subtype."""

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        raise NotImplementedError

    def blend(self) -> str | None:
        return None

    def to_dictionary(self, add: Add) -> dict:
        """The annotation dictionary; ``add`` writes its appearance stream."""
        d: dict = {"Type": PdfName("Annot"), "Subtype": PdfName(self.subtype), "Rect": list(self.rect),
                   "F": _PRINT}
        if self.contents is not None:
            d["Contents"] = PdfString.text(self.contents)
        if self.author is not None:
            d["T"] = PdfString.text(self.author)
        if self.color is not None:
            d["C"] = list(self.color)
        if self.opacity is not None:
            d["CA"] = self.opacity
        self.entries(d)
        resources: dict = {}
        c = ContentBuilder()
        state: dict = {}
        if self.opacity is not None:
            state["CA"] = self.opacity
            state["ca"] = self.opacity
        if self.blend() is not None:
            state["BM"] = PdfName(self.blend())  # type: ignore[arg-type]
        if state:
            state["Type"] = PdfName("ExtGState")
            resources["ExtGState"] = {"GS1": state}
            c.raw(b"/GS1 gs")
        self.appearance(c, resources)
        form = {"Type": PdfName("XObject"), "Subtype": PdfName("Form"), "BBox": list(self.rect)}
        if resources:
            form["Resources"] = resources
        stream = PdfStream(c.data, PdfDictionary(form))
        d["AP"] = {"N": add(stream)}
        return d


class _Note(_New):
    subtype = "Text"

    def __init__(self, x: float, y: float, text: str, author: str | None, color: Color | None, open: bool,
                 icon: str, opacity: float | None) -> None:
        _finite(x, y)
        if icon not in NOTE_ICONS:
            raise ValueError(f"icon is one of {', '.join(NOTE_ICONS)}")
        super().__init__((float(x), float(y), float(x) + 20, float(y) + 18), text, author,
                         color or (1.0, 0.9, 0.2), opacity)
        self.open = bool(open)
        self.icon = icon

    def entries(self, d: dict) -> None:
        d["Name"] = PdfName(self.icon)
        d["Open"] = self.open

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        x1, y1, x2, y2 = self.rect
        r, g, b = self.color  # type: ignore[misc]
        c.set_line_width(1).set_stroke_gray(0).set_fill_rgb(r, g, b)
        c.rectangle(x1 + 0.5, y1 + 0.5, 19, 17).fill_and_stroke()
        for i in range(3):  # lines of text on the note
            c.move_to(x1 + 4, y2 - 5 - 4 * i).line_to(x2 - 4, y2 - 5 - 4 * i)
        c.stroke()


class _Markup(_New):
    """Highlight, Underline, StrikeOut or Squiggly (12.5.6.10)."""

    def __init__(self, subtype: str, rect: tuple[float, float, float, float], contents: str | None,
                 author: str | None, color: Color | None, opacity: float | None) -> None:
        super().__init__(rect, contents, author, color, opacity)
        self.subtype = subtype

    def entries(self, d: dict) -> None:
        x1, y1, x2, y2 = self.rect
        # The corners of the quadrilateral: upper left, upper right, lower left, lower right.
        d["QuadPoints"] = [x1, y2, x2, y2, x1, y1, x2, y1]

    def blend(self) -> str | None:
        return "Multiply" if self.subtype == "Highlight" else None

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        x1, y1, x2, y2 = self.rect
        r, g, b = self.color  # type: ignore[misc]
        height = y2 - y1
        if self.subtype == "Highlight":
            c.set_fill_rgb(r, g, b).rectangle(x1, y1, x2 - x1, height).fill()
            return
        width = max(0.5, height / 14)
        c.set_line_width(width).set_stroke_rgb(r, g, b)
        if self.subtype == "Underline":
            c.move_to(x1, y1 + width).line_to(x2, y1 + width)
        elif self.subtype == "StrikeOut":
            c.move_to(x1, y1 + height * 0.4).line_to(x2, y1 + height * 0.4)
        else:  # Squiggly: a zigzag along the bottom
            step = max(1.0, height / 6)
            c.move_to(x1, y1 + width)
            x, up = x1, True
            while x + step < x2:
                x += step
                c.line_to(x, y1 + width + (step if up else 0))
                up = not up
            c.line_to(x2, y1 + width + (step if up else 0))
        c.stroke()


class _Shape(_New):
    """Square or Circle (12.5.6.8)."""

    def __init__(self, subtype: str, rect: tuple[float, float, float, float], color: Color | None,
                 fill: Color | None, line_width: float, contents: str | None, author: str | None,
                 opacity: float | None) -> None:
        _finite(line_width)
        if line_width < 0:
            raise ValueError("line width cannot be negative")
        if color is None and fill is None:
            raise ValueError("a shape needs a color, a fill or both")
        super().__init__(rect, contents, author, color, opacity)
        self.subtype = subtype
        self.fill = fill
        self.line_width = float(line_width)

    def entries(self, d: dict) -> None:
        d["BS"] = {"W": self.line_width}
        if self.fill is not None:
            d["IC"] = list(self.fill)

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        x1, y1, x2, y2 = self.rect
        half = self.line_width / 2 if self.color is not None else 0
        if self.color is not None:
            c.set_line_width(self.line_width).set_stroke_rgb(*self.color)
        if self.fill is not None:
            c.set_fill_rgb(*self.fill)
        if self.subtype == "Square":
            c.rectangle(x1 + half, y1 + half, x2 - x1 - 2 * half, y2 - y1 - 2 * half)
        else:
            _ellipse(c, x1 + half, y1 + half, x2 - half, y2 - half)
        if self.color is not None and self.fill is not None:
            c.fill_and_stroke()
        elif self.fill is not None:
            c.fill()
        else:
            c.stroke()


class _Line(_New):
    subtype = "Line"

    def __init__(self, x1: float, y1: float, x2: float, y2: float, color: Color, line_width: float,
                 contents: str | None, author: str | None, opacity: float | None) -> None:
        _finite(x1, y1, x2, y2, line_width)
        if line_width <= 0:
            raise ValueError("line width must be positive")
        pad = line_width / 2 + 1
        rect = (min(x1, x2) - pad, min(y1, y2) - pad, max(x1, x2) + pad, max(y1, y2) + pad)
        super().__init__(tuple(float(v) for v in rect), contents, author, color, opacity)  # type: ignore[arg-type]
        self.points = (float(x1), float(y1), float(x2), float(y2))
        self.line_width = float(line_width)

    def entries(self, d: dict) -> None:
        d["L"] = list(self.points)
        d["BS"] = {"W": self.line_width}

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        x1, y1, x2, y2 = self.points
        c.set_line_width(self.line_width).set_stroke_rgb(*self.color)  # type: ignore[misc]
        c.move_to(x1, y1).line_to(x2, y2).stroke()


class _Ink(_New):
    subtype = "Ink"

    def __init__(self, strokes: Sequence[Sequence[tuple[float, float]]], color: Color, line_width: float,
                 contents: str | None, author: str | None, opacity: float | None) -> None:
        _finite(line_width)
        if line_width <= 0:
            raise ValueError("line width must be positive")
        paths = [[(float(x), float(y)) for x, y in stroke] for stroke in strokes]
        if not paths or any(not path for path in paths):
            raise ValueError("ink needs at least one stroke, each of at least one point")
        for path in paths:
            for point in path:
                _finite(*point)
        pad = line_width / 2 + 1
        xs = [x for path in paths for x, _ in path]
        ys = [y for path in paths for _, y in path]
        rect = (min(xs) - pad, min(ys) - pad, max(xs) + pad, max(ys) + pad)
        super().__init__(rect, contents, author, color, opacity)
        self.paths = paths
        self.line_width = float(line_width)

    def entries(self, d: dict) -> None:
        d["InkList"] = [[v for point in path for v in point] for path in self.paths]
        d["BS"] = {"W": self.line_width}

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        c.set_line_width(self.line_width).set_stroke_rgb(*self.color)  # type: ignore[misc]
        c.raw(b"1 J 1 j")  # round caps and joins, as a pen draws
        for path in self.paths:
            c.move_to(*path[0])
            for point in path[1:] or path[:1]:
                c.line_to(*point)
        c.stroke()


class _Text(_New):
    """FreeText (12.5.6.6) and Stamp (12.5.6.12): text shown on the page."""

    def __init__(self, subtype: str, rect: tuple[float, float, float, float], text: str,
                 font: str | StandardFont | TrueTypeFont, size: float, color: Color, border: Color | None, align: str,
                 author: str | None, opacity: float | None) -> None:
        from .document import _font  # imported here: document imports this module

        _finite(size)
        if size <= 0:
            raise ValueError("font size must be positive")
        if align not in ("left", "center", "right"):
            raise ValueError("align must be left, center or right")
        super().__init__(rect, text, author, color, opacity)
        self.font: StandardFont | TrueTypeFont = _font(font)
        self.font.encode(text.replace("\n", " "))  # fails now for characters the font cannot show
        self.subtype = subtype
        self.text = str(text)
        self.size = float(size)
        self.border = border
        self.align = align
        self.pad = 4.0 if subtype == "Stamp" else 2.0

    def entries(self, d: dict) -> None:
        if self.subtype == "FreeText":
            r, g, b = self.color  # type: ignore[misc]
            d["DA"] = PdfString(b"/F1 " + _num(self.size) + b" Tf " + b" ".join(_num(v) for v in (r, g, b)) + b" rg")
            d["Q"] = ("left", "center", "right").index(self.align)
            # Only the border's color: C would be the background (12.5.6.6).
            d.pop("C", None)
            if self.border is not None:
                d["BS"] = {"W": 1}

    def lines(self) -> list[TextLine]:
        """The text as it is drawn, wrapped to the box."""
        from .document import wrap_lines  # imported here: document imports this module

        width = self.rect[2] - self.rect[0] - 2 * self.pad
        return wrap_lines(self.font, self.text, self.size, width) if width > 0 else []

    def appearance(self, c: ContentBuilder, resources: dict) -> None:
        x1, y1, x2, y2 = self.rect
        font = self.font
        resources["Font"] = {"F1": font.to_dictionary() if isinstance(font, StandardFont) else self.font_ref}
        border = self.border if self.subtype == "FreeText" else self.color
        if border is not None:
            c.set_line_width(2 if self.subtype == "Stamp" else 1).set_stroke_rgb(*border)
            inset = 1 if self.subtype == "Stamp" else 0.5
            c.rectangle(x1 + inset, y1 + inset, x2 - x1 - 2 * inset, y2 - y1 - 2 * inset).stroke()
        pad = self.pad
        width = x2 - x1 - 2 * pad
        if width <= 0:
            return
        lines = self.lines()
        leading = self.size * 1.2
        if self.subtype == "Stamp":  # centered both ways
            block = (len(lines) - 1) * leading + (font.ascent - font.descent) * self.size / 1000
            baseline = (y1 + y2) / 2 + block / 2 - font.ascent * self.size / 1000
        else:
            baseline = y2 - pad - font.ascent * self.size / 1000
        c.save_state().rectangle(x1, y1, x2 - x1, y2 - y1).raw(b"W n")  # clip to the box
        c.set_fill_rgb(*self.color).begin_text().set_font("F1", self.size)  # type: ignore[misc]
        for line in lines:
            line_width = line.width * self.size / 1000
            offset = {"left": 0.0, "center": (width - line_width) / 2, "right": width - line_width}[self.align]
            c.set_text_matrix(1, 0, 0, 1, x1 + pad + offset, baseline)
            line.show(c, self.size)
            baseline -= leading
        c.end_text().restore_state()


def write_annotations(add: Add, annotations: Sequence[_New], layers: dict[int, PdfReference],
                      fonts: "dict[Any, PdfReference]", keys: "AnnotationKeys | None" = None) -> list[PdfReference]:
    """Write each annotation's appearance stream, then the annotation; return their references.
    ``layers`` are the groups' references, by id of their Layer, for the OC entries;
    ``fonts`` the embedded fonts'; ``keys`` notes those in the structure tree."""
    refs = []
    for annotation in annotations:
        annotation.font_ref = fonts.get(annotation.font)
        d = annotation.to_dictionary(add)
        if annotation.layer is not None:
            d["OC"] = layers[id(annotation.layer)]
        refs.append(add(d) if keys is None else keys.write(annotation.place, d, add))
    return refs


# -- reading ------------------------------------------------------------------

_MAX_ANNOTATIONS = 100_000


def read_annotations(reader: "PdfReader", index: int) -> list[Annotation]:
    page = reader._page_dicts()[index]
    annots = reader.resolve(page.get("Annots"))
    out: list[Annotation] = []
    if not isinstance(annots, PdfArray):
        return out
    for item in list(annots)[:_MAX_ANNOTATIONS]:
        d = reader.resolve(item)
        if not isinstance(d, PdfDictionary):
            continue
        subtype = reader.resolve(d.get("Subtype"))
        out.append(Annotation(
            subtype=name_text(subtype.value) if isinstance(subtype, PdfName) else "",
            rect=_rect(reader, d.get("Rect")),
            contents=_text(reader, d.get("Contents")),
            author=_text(reader, d.get("T")),
            color=_numbers(reader, d.get("C")),
            uri=_uri(reader, d),
            dictionary=d,
        ))
    return out


def _numbers(reader: "PdfReader", obj: PdfObject | None) -> tuple[float, ...] | None:
    array = reader.resolve(obj)
    if not isinstance(array, PdfArray) or len(array) not in (1, 3, 4):
        return None
    values = [reader.resolve(v) for v in array]
    if not all(isinstance(v, (PdfInteger, PdfReal)) for v in values):
        return None
    return tuple(float(v.value) for v in values)  # type: ignore[union-attr]


def _rect(reader: "PdfReader", obj: PdfObject | None) -> tuple[float, float, float, float] | None:
    array = reader.resolve(obj)
    if not isinstance(array, PdfArray) or len(array) != 4:
        return None
    values = [reader.resolve(v) for v in array]
    if not all(isinstance(v, (PdfInteger, PdfReal)) for v in values):
        return None
    x1, y1, x2, y2 = (float(v.value) for v in values)  # type: ignore[union-attr]
    return min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)


def _text(reader: "PdfReader", obj: PdfObject | None) -> str | None:
    value = reader.resolve(obj)
    return value.to_text() if isinstance(value, PdfString) else None


def _uri(reader: "PdfReader", d: PdfDictionary) -> str | None:
    action = reader.resolve(d.get("A"))
    if not isinstance(action, PdfDictionary) or reader.resolve(action.get("S")) != PdfName("URI"):
        return None
    uri = reader.resolve(action.get("URI"))
    return uri._characters() if isinstance(uri, PdfString) else None
