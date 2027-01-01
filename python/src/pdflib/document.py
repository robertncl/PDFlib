"""A high-level API for making documents: pages, text, lines and rectangles.

Example::

    doc = Document()
    doc.info.title = "Hello"
    page = doc.add_page(*PageSize.A4)
    page.draw_text("Hello, world", 72, 770, font="Helvetica-Bold", size=24)
    page.draw_text_box(LOREM, 72, 740, width=450, size=11, align="left")
    doc.save("hello.pdf")
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from datetime import datetime
from typing import TYPE_CHECKING, Any, Callable, Iterator, Mapping, Sequence

from .actions import Action, Acting, Context, check_action, page_events, script_names
from .barcodes import Barcode, LinearBarcode
from .annotations import _Ink, _Line, _Markup, _New, _Note, _Shape, _Text, _box, _color, write_annotations
from .colors import ColorSpace, SpaceColor, Spaces, UsedSpaces
from .content import ContentBuilder
from .forms import (
    _Checkbox, _Choice, _FieldFonts, _NewField, _Objects, _PushButton, _RadioGroup, _TextField, form_dictionary,
    record_text, write_fields,
)
from .field_scripts import FieldScripts
from .fonts import StandardFont, standard_font
from ._shaping import Paragraph, TextLine
from ._unicode import is_complex
from .graphics import (
    BLEND_MODES,
    Gradient,
    GraphicsScope,
    Matrix,
    Paint,
    Pattern,
    Shape,
    SoftMask,
    area_in,
    check_paint,
    ext_gstates,
    multiply,
    patterns,
    set_paint,
    shadings,
    stroke_style,
)
from .truetype import TrueTypeFont
from .images import Image
from . import layers as _layers
from .layers import Layer, LayerScope
from .security import Permission
from .objects import PdfDictionary, PdfName, PdfObject, PdfReference, PdfStream, PdfString
from .structure import (
    AnnotationKeys, MarkedContent, Tagging, _Element, _Place, begin, check_open, check_tag, marked, place, write_structure,
)
from .navigation import (
    PAGE_LAYOUTS,
    PAGE_MODES,
    ViewerPreferences,
    _File,
    _Label,
    check_choice,
    page_labels_tree,
    write_files,
)
from .writer import PdfWriter

if TYPE_CHECKING:
    from .signatures import CertificateInfo
    from .svg import Svg
    from .tables import Table, TableResult

__all__ = ["Bookmark", "Document", "Page", "PageSize", "DocumentInfo", "wrap_text"]

Color = Sequence[float]


class PageSize:
    """Common page sizes as (width, height) in points."""

    A3 = (841.89, 1190.55)
    A4 = (595.28, 841.89)
    A5 = (419.53, 595.28)
    LETTER = (612.0, 792.0)
    LEGAL = (612.0, 1008.0)


@dataclass
class DocumentInfo:
    """The document information dictionary (14.3.3). Empty fields are left out."""

    title: str | None = None
    author: str | None = None
    subject: str | None = None
    keywords: str | None = None
    creator: str | None = None
    producer: str | None = None

    _KEYS = (("Title", "title"), ("Author", "author"), ("Subject", "subject"),
             ("Keywords", "keywords"), ("Creator", "creator"), ("Producer", "producer"))

    def to_dictionary(self) -> PdfDictionary | None:
        d = PdfDictionary()
        for key, attr in self._KEYS:
            value = getattr(self, attr)
            if value:
                d[key] = PdfString.text(value)
        return d if len(d) else None


def _check_fill(value: "Paint | Pattern") -> "tuple[float, ...] | SpaceColor | Pattern":
    """A color or a pattern (a tiling pattern or a gradient) to stroke or fill with."""
    return value if isinstance(value, Pattern) else check_paint(value)


class Page:
    """A page of a :class:`Document`. Draw on it with the ``draw_`` methods,
    or use :attr:`content` for direct access to the content stream."""

    def __init__(self, document: "Document", width: float, height: float) -> None:
        if width <= 0 or height <= 0:
            raise ValueError("page width and height must be positive")
        self.document = document
        self.width = float(width)
        self.height = float(height)
        self.content = ContentBuilder()
        # Resource name -> font (a standard font's name, or a TrueTypeFont), in order of first use.
        self.fonts: dict[str, str | TrueTypeFont] = {}
        self.images: dict[str, Image] = {}  # resource name -> image, in order of first use
        # Link annotations (12.5.6.5): (rectangle, URI or None, target page or None, top or None, description
        # or None), then the layer open when it was added and its place in the structure tree.
        self._on_open: Action | None = None
        self._on_close: Action | None = None
        self.links: list[tuple[tuple[float, float, float, float], Action | None, Page | None, float | None,
                               str | None, Layer | None, _Place | None]] = []
        # Other annotations, in the order they were added (12.5).
        self.annotations: list[_New] = []
        # Form fields made on this page, in the order they were added (12.7).
        self.fields: list[_NewField] = []
        self._next_mcid = 0  # the next marked-content identifier, in a tagged document (14.7.4.4)
        self._marking = False  # whether marked content is open
        self._marked: _Element | None = None  # its structure element; None also in an artifact
        #: Graphics state parameter dictionaries (8.4.5) this page uses: resource name -> opacity.
        self.ext_gstates: dict[str, float] = {}
        #: Blend modes this page uses (ExtGState BM): resource name -> PDF name, in order of first use.
        self.blend_modes: dict[str, str] = {}
        #: Soft masks this page uses (ExtGState SMask): resource name -> mask, in order of first use.
        self.soft_masks: dict[str, SoftMask] = {}
        #: Shading resources (8.7.4.3) this page uses: resource name -> gradient, in order of first use.
        self.shadings: dict[str, Gradient] = {}
        #: Pattern resources (8.7.3) this page uses: resource name -> (pattern, its matrix), in order of first use.
        self.patterns: dict[str, tuple[Pattern, Matrix]] = {}
        self._spaces = UsedSpaces()
        # The resource of each pattern drawn with each matrix, to find it again at once.
        self._pattern_names: dict[tuple[int, Matrix], str] = {}
        # The same for gradients that fill shapes, and for soft masks with their boxes.
        self._shading_names: dict[int, str] = {}
        self._mask_names: dict[tuple[int, tuple[float, ...]], str] = {}
        self._scopes: list[GraphicsScope] = []  # opacity, transformation, clipping and layers, innermost last
        #: Layers (optional content groups) this page draws in: resource name -> layer, in order of first use.
        self.properties: dict[str, Layer] = {}
        self._cmyk = False  # whether a CMYK color was used, which PDF/A with an sRGB intent forbids
        self._rotation = 0
        self._boxes: dict[str, tuple[float, float, float, float]] = {}  # CropBox... -> (x, y, width, height)

    @property
    def rotation(self) -> int:
        """How far a viewer turns the page clockwise when it shows it: 0, 90, 180 or 270 degrees (Rotate, 7.7.3.3)."""
        return self._rotation

    @rotation.setter
    def rotation(self, degrees: int) -> None:
        if not isinstance(degrees, int) or degrees % 90:
            raise ValueError("a page turns by a multiple of 90 degrees")
        self._rotation = degrees % 360

    def _box(self, key: str) -> tuple[float, float, float, float] | None:
        return self._boxes.get(key)

    def _set_box(self, key: str, box: tuple[float, float, float, float] | None) -> None:
        if box is None:
            self._boxes.pop(key, None)
            return
        x, y, width, height = (float(v) for v in box)
        _check_finite(x, y, width, height)
        if width <= 0 or height <= 0:
            raise ValueError("a page box needs a positive width and height")
        self._boxes[key] = (x, y, width, height)

    def _put_boxes(self, page_dict: dict) -> None:
        """The page boxes set, as PDF arrays (lower left and upper right corners), in the spec's order."""
        for key in ("CropBox", "BleedBox", "TrimBox", "ArtBox"):
            box = self._boxes.get(key)
            if box is not None:
                page_dict[key] = [box[0], box[1], box[0] + box[2], box[1] + box[3]]

    #: The region shown and printed (CropBox, 14.11.2), as (x, y, width, height), or None for the whole page.
    crop_box = property(lambda self: self._box("CropBox"), lambda self, box: self._set_box("CropBox", box))
    #: The region to clip to in production, with bleed (BleedBox), or None.
    bleed_box = property(lambda self: self._box("BleedBox"), lambda self, box: self._set_box("BleedBox", box))
    #: The finished page after trimming (TrimBox), or None.
    trim_box = property(lambda self: self._box("TrimBox"), lambda self, box: self._set_box("TrimBox", box))
    #: The page's meaningful content (ArtBox), or None.
    art_box = property(lambda self: self._box("ArtBox"), lambda self, box: self._set_box("ArtBox", box))

    def mark(self, tag: str, alt: str | None = None) -> MarkedContent:
        """In a tagged document, make what is drawn on this page until the
        returned object is closed one structure element of type ``tag`` (a
        standard structure type, such as ``"H1"``, ``"Figure"`` or ``"Span"``),
        with alternate text ``alt``; or, with ``tag="Artifact"``, mark it as
        decoration that is not part of the content. Drawing calls inside make
        no elements of their own. Use it in a ``with`` statement::

            with page.mark("H1"):
                page.draw_text("Results", 72, 760, size=20)
        """
        if not getattr(self.document, "_tagged", False):
            raise ValueError("the document is not tagged; set Document.tagged first")
        check_tag(tag, getattr(self.document, "_roles", {}))
        if self._marking:
            raise ValueError("marked content is already open on this page")
        begin(self, tag, alt)
        return MarkedContent(self)

    def _use_font(self, font: StandardFont | TrueTypeFont, text: str, lines: list[TextLine] | None = None) -> str:
        """The resource name of ``font``, which draws ``text`` on this page."""
        resource = self.document._use_font(font, text, lines)
        self.fonts[resource] = font.name if isinstance(font, StandardFont) else font
        return resource

    def add_link(self, x: float, y: float, width: float, height: float, uri: str,
                 contents: str | None = None) -> None:
        """Make the rectangle with its lower left corner at (x, y) a link that
        opens ``uri``, such as a web address (a URI action, 12.6.4.7). The
        rectangle is not drawn; draw text or a shape there to show it.
        ``contents`` describes the link for people who cannot see it (Contents).

        In a tagged document, open a ``Link`` around the text and the link, so
        that they are read together::

            with page.mark("Link"):
                page.draw_text("our site", 72, 700)
                page.add_link(72, 697, 44, 14, "https://example.com", "Our web site")
        """
        self.add_action_link(x, y, width, height, Action.uri(uri), contents)

    @property
    def on_open(self) -> Action | None:
        """What happens when a viewer opens the page (12.6.3): see :mod:`pdflib.actions`."""
        return self._on_open

    @on_open.setter
    def on_open(self, action: Action | None) -> None:
        self._on_open = check_action(action, self.document)

    @property
    def on_close(self) -> Action | None:
        """What happens when a viewer goes from the page to another one."""
        return self._on_close

    @on_close.setter
    def on_close(self, action: Action | None) -> None:
        self._on_close = check_action(action, self.document)

    def add_action_link(self, x: float, y: float, width: float, height: float, action: Action,
                        contents: str | None = None) -> None:
        """Make the rectangle with its lower left corner at (x, y) a link that
        does ``action`` when it is clicked: see :mod:`pdflib.actions`.
        ``contents`` describes the link, as in :meth:`add_link`."""
        if action is None:
            raise TypeError("the link needs an action")
        check_action(action, self.document)
        self._link((_link_rect(x, y, width, height), action, None, None, _contents(contents)))

    def add_page_link(self, x: float, y: float, width: float, height: float, target: Page,
                      top: float | None = None, contents: str | None = None) -> None:
        """Make the rectangle with its lower left corner at (x, y) a link to a
        page of this document. With ``top``, the view opens with that height of
        the page at its top edge; otherwise the whole page shows.
        ``contents`` describes the link, as in :meth:`add_link`."""
        self.document._check_page(target)
        self._link((_link_rect(x, y, width, height), None, target, _check_top(top), _contents(contents)))

    def _link(self, link: tuple, element: _Element | None = None) -> None:
        """Add a link, in ``element`` of the structure tree or the one :func:`~pdflib.structure.place` finds."""
        self._target().links.append((*link, _layers.current(self), place(self, "Link", element)))

    def _target(self) -> "Page":
        """The page that links, annotations and fields added to this one go on."""
        return self

    # -- annotations (12.5): see the annotations module ---------------------

    def _annotate(self, annotation: _New) -> None:
        if isinstance(annotation, _Text) and isinstance(annotation.font, TrueTypeFont):
            self.document._use_font(annotation.font, annotation.text + " ", annotation.lines())
        annotation.layer = _layers.current(self)
        annotation.place = place(self, "Annot")
        self._target().annotations.append(annotation)

    def add_note(self, x: float, y: float, text: str, author: str | None = None,
                 color: Color | None = None, open: bool = False, icon: str = "Note",
                 opacity: float | None = None) -> None:
        """A note (a text annotation, 12.5.6.4): an icon at (x, y), 20 by 18
        points, that opens ``text`` in a pop-up. ``icon`` is one of
        :data:`~pdflib.annotations.NOTE_ICONS`; ``open`` shows the pop-up at first."""
        self._annotate(_Note(x, y, text, author, _color(color), open, icon, opacity))

    def _markup(self, subtype: str, x: float, y: float, width: float, height: float, color: Color,
                contents: str | None, author: str | None, opacity: float | None) -> None:
        self._annotate(_Markup(subtype, _box(x, y, width, height), contents, author, _color(color), opacity))

    def add_highlight(self, x: float, y: float, width: float, height: float, color: Color = (1, 1, 0),
                      contents: str | None = None, author: str | None = None, opacity: float | None = None) -> None:
        """Highlight the rectangle, as with a marker pen (12.5.6.10)."""
        self._markup("Highlight", x, y, width, height, color, contents, author, opacity)

    def add_underline(self, x: float, y: float, width: float, height: float, color: Color = (1, 0, 0),
                      contents: str | None = None, author: str | None = None, opacity: float | None = None) -> None:
        """Underline the text in the rectangle (12.5.6.10)."""
        self._markup("Underline", x, y, width, height, color, contents, author, opacity)

    def add_strikeout(self, x: float, y: float, width: float, height: float, color: Color = (1, 0, 0),
                      contents: str | None = None, author: str | None = None, opacity: float | None = None) -> None:
        """Strike out the text in the rectangle (12.5.6.10)."""
        self._markup("StrikeOut", x, y, width, height, color, contents, author, opacity)

    def add_squiggly(self, x: float, y: float, width: float, height: float, color: Color = (1, 0, 0),
                     contents: str | None = None, author: str | None = None, opacity: float | None = None) -> None:
        """Underline the text in the rectangle with a wavy line (12.5.6.10)."""
        self._markup("Squiggly", x, y, width, height, color, contents, author, opacity)

    def add_square(self, x: float, y: float, width: float, height: float, color: Color | None = (1, 0, 0),
                   fill: Color | None = None, line_width: float = 1, contents: str | None = None,
                   author: str | None = None, opacity: float | None = None) -> None:
        """A rectangle annotation (Square, 12.5.6.8): outlined in ``color``
        (None for no outline) and filled with ``fill`` (None for no fill)."""
        self._annotate(_Shape("Square", _box(x, y, width, height), _color(color), _color(fill, "fill"),
                              line_width, contents, author, opacity))

    def add_circle(self, x: float, y: float, width: float, height: float, color: Color | None = (1, 0, 0),
                   fill: Color | None = None, line_width: float = 1, contents: str | None = None,
                   author: str | None = None, opacity: float | None = None) -> None:
        """An ellipse annotation (Circle, 12.5.6.8) inside the rectangle; see :meth:`add_square`."""
        self._annotate(_Shape("Circle", _box(x, y, width, height), _color(color), _color(fill, "fill"),
                              line_width, contents, author, opacity))

    def add_line(self, x1: float, y1: float, x2: float, y2: float, color: Color = (1, 0, 0),
                 line_width: float = 1, contents: str | None = None, author: str | None = None,
                 opacity: float | None = None) -> None:
        """A line annotation (12.5.6.7) from (x1, y1) to (x2, y2)."""
        self._annotate(_Line(x1, y1, x2, y2, _color(color), line_width, contents, author, opacity))  # type: ignore[arg-type]

    def add_ink(self, strokes: Sequence[Sequence[tuple[float, float]]], color: Color = (1, 0, 0),
                line_width: float = 2, contents: str | None = None, author: str | None = None,
                opacity: float | None = None) -> None:
        """Freehand drawing (an ink annotation, 12.5.6.13): each stroke is a
        list of (x, y) points joined by straight lines."""
        self._annotate(_Ink(strokes, _color(color), line_width, contents, author, opacity))  # type: ignore[arg-type]

    def add_free_text(self, x: float, y: float, width: float, height: float, text: str, font: str | StandardFont | TrueTypeFont = "Helvetica",
                      size: float = 12, color: Color = (0, 0, 0), border: Color | None = None,
                      align: str = "left", author: str | None = None, opacity: float | None = None) -> None:
        """Text shown in a box on the page (FreeText, 12.5.6.6), wrapped to its
        width. An embedded font is written with the characters used. ``border`` is the box's outline color."""
        self._annotate(_Text("FreeText", _box(x, y, width, height), text, font, size, _color(color),  # type: ignore[arg-type]
                             _color(border, "border"), align, author, opacity))

    def add_stamp(self, x: float, y: float, width: float, height: float, text: str, color: Color = (0.8, 0, 0),
                  font: str | StandardFont | TrueTypeFont = "Helvetica-Bold", author: str | None = None, opacity: float | None = None) -> None:
        """A rubber stamp (12.5.6.12): ``text`` in a frame, centered, as large
        as fits on one line."""
        x1, y1, x2, y2 = _box(x, y, width, height)
        f = _font(font)
        text_width = f.line(text).width
        size = min(height * 0.6, (width - 8) * 1000 / max(1, text_width))
        if size <= 0:
            raise ValueError("the stamp is too small for its text")
        self._annotate(_Text("Stamp", (x1, y1, x2, y2), text, font, size, _color(color), None, "center",  # type: ignore[arg-type]
                             author, opacity))

    # -- form fields (12.7): see the forms module --------------------------------

    def _add_field(self, field: _NewField) -> None:
        self.document._claim_field_name(field.name)
        record_text(self.document._use_font, field.font, field.texts(), field.typed(), field.lines())
        field.layer = _layers.current(self)
        if getattr(self.document, "_tagged", False):
            field.places = [place(self, "Form") for _ in range(field.widget_count())]
        self._target().fields.append(field)

    def add_text_field(self, name: str, x: float, y: float, width: float, height: float, value: str = "", *,
                       font: str | StandardFont | TrueTypeFont = "Helvetica", size: float = 12, color: Color = (0, 0, 0), align: str = "left",
                       multiline: bool = False, password: bool = False, max_length: int | None = None,
                       border: Color | None = (0, 0, 0), background: Color | None = None,
                       read_only: bool = False, required: bool = False,
                       tooltip: str | None = None, comb: bool = False, scripts: FieldScripts | None = None) -> None:
        """A text field (12.7.4.3) named ``name``, unique in the document and
        without periods. ``size`` 0 fits the text to the field. ``border`` and
        ``background`` color the box (None for none); ``max_length`` limits the
        number of characters. ``tooltip`` describes the field to people, also those
        who cannot see it (TU), as for every kind of field. ``comb`` divides the field
        into ``max_length`` cells of the same width, one for each character. ``scripts``
        show a number or a date in some way, limit the value, or calculate it: see
        :class:`~pdflib.FieldScripts`.

        ``font`` is a standard font's name or a TrueTypeFont, which is embedded with
        the characters of the value and, for people to type, those of Latin-1."""
        self._add_field(_TextField(name, _box(x, y, width, height), value, font, size, color, align, multiline,
                                   password, max_length, border, background, read_only, required, tooltip, comb,
                                   scripts))

    def add_push_button(self, name: str, x: float, y: float, width: float, height: float, caption: str,
                        action: Action | None = None, *, font: str | StandardFont | TrueTypeFont = "Helvetica",
                        size: float = 12, color: Color = (0, 0, 0), border: Color | None = (0, 0, 0),
                        background: Color | None = None, read_only: bool = False,
                        tooltip: str | None = None) -> None:
        """A push button (12.7.4.2.2), with ``caption`` in the middle. A click on it does ``action``,
        such as ``Action.submit_form``, ``Action.reset_form`` or ``Action.javascript``. The rest is as
        for :meth:`add_text_field`; a push button has no value."""
        self._add_field(_PushButton(name, _box(x, y, width, height), caption, check_action(action, self.document),
                                    font, size, color, border, background, read_only, tooltip))

    def add_checkbox(self, name: str, x: float, y: float, size: float = 12, checked: bool = False, *,
                     color: Color = (0, 0, 0), border: Color | None = (0, 0, 0), background: Color | None = None,
                     read_only: bool = False, required: bool = False,
                       tooltip: str | None = None) -> None:
        """A check box (12.7.4.2.3), ``size`` points square. Its states are
        ``Yes`` and ``Off``; ``color`` is the check mark's."""
        self._add_field(_Checkbox(name, x, y, size, checked, color, border, background, read_only, required, tooltip))

    def add_radio_group(self, name: str, buttons: Sequence[tuple[str, float, float]], selected: str | None = None,
                        size: float = 12, *, color: Color = (0, 0, 0), border: Color | None = (0, 0, 0),
                        background: Color | None = None, read_only: bool = False, required: bool = False,
                       tooltip: str | None = None) -> None:
        """Radio buttons (12.7.4.2.4), of which one at most is on: each button is
        ``(value, x, y)``, ``size`` points square; ``selected`` is the value of
        the one that is on at first."""
        self._add_field(_RadioGroup(name, buttons, selected, size, color, border, background, read_only, required, tooltip))

    def add_combo_box(self, name: str, x: float, y: float, width: float, height: float, options: Sequence[str],
                      value: str | None = None, *, editable: bool = False, font: str | StandardFont | TrueTypeFont = "Helvetica",
                      size: float = 12, color: Color = (0, 0, 0), border: Color | None = (0, 0, 0),
                      background: Color | None = None, read_only: bool = False, required: bool = False,
                      tooltip: str | None = None, scripts: FieldScripts | None = None) -> None:
        """A drop-down list (a combo box, 12.7.4.4). With ``editable`` the user
        may also type a value that is not an option. ``scripts`` are as for :meth:`add_text_field`."""
        self._add_field(_Choice(name, _box(x, y, width, height), options, value, True, editable, font, size, color,
                                border, background, read_only, required, tooltip, scripts=scripts))

    def add_list_box(self, name: str, x: float, y: float, width: float, height: float, options: Sequence[str],
                     value: str | Sequence[str] | None = None, *, multiple: bool = False,
                     font: str | StandardFont | TrueTypeFont = "Helvetica", size: float = 12,
                     color: Color = (0, 0, 0), border: Color | None = (0, 0, 0), background: Color | None = None,
                     read_only: bool = False, required: bool = False,
                     tooltip: str | None = None) -> None:
        """A list of options to choose one from, or any number with ``multiple``
        (a list box, 12.7.4.4). ``value`` is the option chosen at first, or a
        sequence of them."""
        self._add_field(_Choice(name, _box(x, y, width, height), options, value, False, False, font, size, color,
                                border, background, read_only, required, tooltip, multiple))

    def draw_text(self, text: str, x: float, y: float, font: str | TrueTypeFont = "Helvetica", size: float = 12,
                  color: Paint | None = None) -> float:
        """Draw one line of text with its baseline starting at (x, y).

        ``font`` is the name of a standard font or a :class:`TrueTypeFont`.
        Returns the text's width in points.
        """
        _check_size(size)
        f = _font(font)
        line = f.line(text)
        resource = self._use_font(f, text)
        c = self.content
        with marked(self, "P"):
            c.save_state()
            if color is not None:
                self._paint(color, stroke=False)
            line.show(c.begin_text().set_font(resource, size).move_text(x, y), size)
            c.end_text()
            c.restore_state()
        return line.width * size / 1000

    def draw_text_box(self, text: str, x: float, y: float, width: float, font: str | TrueTypeFont = "Helvetica",
                      size: float = 12, leading: float | None = None, align: str = "left",
                      color: Paint | None = None) -> float:
        """Draw text wrapped to ``width`` points.

        ``y`` is the top of the box; the first baseline sits one font ascent
        below it. Lines break at spaces, and at ``\\n``; a word wider than the
        box is broken between characters. ``align`` is ``"left"``,
        ``"center"`` or ``"right"``. ``leading`` (the distance between
        baselines) defaults to 1.2 times the size.

        Returns the y coordinate of the bottom of the last line.
        """
        if align not in ("left", "center", "right"):
            raise ValueError(f"align must be left, center or right, got {align!r}")
        if width <= 0:
            raise ValueError("width must be positive")
        _check_size(size)
        f = _font(font)
        if leading is None:
            leading = size * 1.2
        lines = wrap_lines(f, text, size, width)
        resource = self._use_font(f, text, lines)
        c = self.content
        with marked(self, "P"):
            c.save_state()
            if color is not None:
                self._paint(color, stroke=False)
            c.begin_text().set_font(resource, size)
            baseline = y - f.ascent * size / 1000
            for line in lines:
                line_width = line.width * size / 1000
                if align == "center":
                    offset = (width - line_width) / 2
                elif align == "right":
                    offset = width - line_width
                else:
                    offset = 0.0
                c.set_text_matrix(1, 0, 0, 1, x + offset, baseline)
                line.show(c, size)
                baseline -= leading
            c.end_text().restore_state()
        return baseline + leading + f.descent * size / 1000

    def draw_table(self, table: "Table", x: float, top: float, width: float, bottom: float = 0,
                   start: "int | TableResult" = 0, split: bool = False) -> "TableResult":
        """Draw ``table`` with its top left corner at (x, ``top``), ``width``
        points wide: its header rows, then its other rows from ``start`` (an
        index among the rows that are not headers, or the result of the last
        call, to go on where it stopped) for as long as they fit above
        ``bottom``. Returns where it stopped: the next row to draw, on another
        page, and the y of the table's bottom edge.

        With ``split``, the row that does not fit is split: the lines of its
        cells that fit are drawn, and the returned result goes on with the
        rest (give the same width next time). Otherwise nothing of that row is
        drawn, and nothing at all if not even one row fits.
        :meth:`Document.add_table` adds pages as needed."""
        from .tables import draw_table

        return draw_table(self, table, x, top, width, bottom, start, split)

    def draw_image(self, image: Image, x: float, y: float, width: float | None = None,
                   height: float | None = None) -> None:
        """Draw ``image`` with its lower-left corner at (x, y).

        Without ``width`` and ``height``, each pixel is one point. With only
        one of them, the other follows from the image's aspect ratio. An image
        drawn several times, on any pages, is stored once.
        """
        if width is None and height is None:
            width, height = float(image.width), float(image.height)
        elif width is None:
            width = height * image.width / image.height
        elif height is None:
            height = width * image.height / image.width
        if width <= 0 or height <= 0:
            raise ValueError("image width and height must be positive")
        resource = self.document._image_resource(image)
        self.images[resource] = image
        with marked(self, "Figure"):
            self.content.save_state().transform(width, 0, 0, height, x, y).draw_xobject(resource).restore_state()

    def draw_svg(self, svg: "Svg", x: float, y: float, width: float | None = None,
                 height: float | None = None) -> None:
        """Draw ``svg`` (an :class:`Svg`) as vector graphics with its lower-left
        corner at (x, y). Without ``width`` and ``height`` it is drawn at its own
        size; with only one of them, the other follows from its aspect ratio;
        with both, its ``preserveAspectRatio`` decides how it fits."""
        from .svg import Svg

        if not isinstance(svg, Svg):
            raise TypeError("draw_svg needs an Svg")
        svg.draw(self, x, y, width, height)

    def draw_barcode(self, barcode: Barcode, x: float, y: float, width: float, height: float | None = None,
                     color: Paint = (0, 0, 0), alt: str | None = None, *,
                     font: str | TrueTypeFont | None = None, font_size: float | None = None) -> None:
        """Draw ``barcode`` (such as a :class:`Code128`, :class:`EAN13` or
        :class:`QRCode`) with its lower-left corner at (x, y), ``width`` points
        wide. ``height`` is, by default, what makes the modules of a matrix square, the nominal
        height for EAN and UPC, and 15% of the width (at least 18 points) for
        other linear barcodes. ``color`` is the dark modules' paint: a color or
        a :class:`Pattern`. Leave the quiet zone around it clear: 11 modules on
        either side of EAN and UPC, 10 beside other linear barcodes, 4 all round
        a QR Code, 1 round Data Matrix, 2 round PDF417, 1/8 inch beside POSTNET
        and PLANET, which are 1/8 inch high if 22 of their bars are an inch wide.

        With ``font``, the text of a linear barcode is written below its bars,
        ``font_size`` points high (by default, as large as is usual and fits).
        It is part of ``height``, or added to the default height. EAN-13 and
        UPC have digits in the quiet zone, beside the bars.

        In a tagged document the barcode is a ``Figure`` whose alternate
        description is ``alt``, by default the text it encodes."""
        if not isinstance(barcode, Barcode):
            raise TypeError("barcode must be a Barcode, such as a Code128 or a QRCode")
        fill = _check_fill(color)
        c = self.content
        if font is not None:
            if not isinstance(barcode, LinearBarcode):
                raise ValueError("only linear barcodes are written with their text")
            self._draw_barcode_with_text(barcode, x, y, width, height, fill, alt, _font(font), font_size)
            return
        shape = barcode.shape(x, y, width, barcode._default_height(width) if height is None else height)
        with marked(self, "Figure", alt if alt is not None else barcode.text):
            c.save_state()
            self._paint(fill, stroke=False)
            shape.write(c)
            c.fill()
            c.restore_state()

    def _draw_barcode_with_text(self, barcode: LinearBarcode, x: float, y: float, width: float,
                                height: float | None, fill: "tuple[float, ...] | Pattern", alt: str | None, font: StandardFont | TrueTypeFont,
                                size: float | None) -> None:
        for value, name in ((width, "width"), (1 if height is None else height, "height")):
            if not isinstance(value, (int, float)) or not value > 0 or value == float("inf"):
                raise ValueError(f"{name} must be a positive finite number")
        module = width / barcode.columns
        lines = [(font.line(text), center, columns, above) for text, center, columns, above in barcode._pieces]
        if size is None:
            size = barcode._default_size(width)
            for line, _, columns, _ in lines:
                if line.width > 0:
                    size = min(size, columns * module * 1000 / line.width)
        _check_size(size)
        room = 1.1 * size
        if height is None:
            height = barcode._default_height(width) + room
        if height <= 2 * room:
            raise ValueError("the text leaves no room for the bars")
        shape = barcode._shape_above_text(x, y, width, height, room)
        c = self.content
        with marked(self, "Figure", alt if alt is not None else barcode.text):
            c.save_state()
            self._paint(fill, stroke=False)
            shape.write(c)
            c.fill()
            c.begin_text()
            for (text, _, _, _), (line, center, _, above) in zip(barcode._pieces, lines):
                c.set_font(self._use_font(font, text), size)
                baseline = y + 0.25 * size + (height - room if above else 0)
                c.set_text_matrix(1, 0, 0, 1, x + center * module - line.width * size / 2000, baseline)
                line.show(c, size)
            c.end_text().restore_state()

    def draw_line(self, x1: float, y1: float, x2: float, y2: float, width: float = 1,
                  color: Paint | None = None, *, dash: Sequence[float] | None = None, dash_phase: float = 0,
                  cap: str | None = None) -> None:
        """Draw a straight line, ``width`` points wide, in ``color`` (black by
        default). ``dash`` and ``cap`` are as for :meth:`draw_shape`."""
        c = self.content
        stroke = _check_fill(color) if color is not None else None
        with marked(self, "Artifact"):
            c.save_state()
            stroke_style(c, width, dash, dash_phase, cap, None)
            if stroke is not None:
                self._paint(stroke, stroke=True)
            c.move_to(x1, y1).line_to(x2, y2).stroke().restore_state()

    def draw_rect(self, x: float, y: float, width: float, height: float, stroke: Paint | None = (0, 0, 0),
                  fill: Paint | None = None, line_width: float = 1, *, radius: float = 0,
                  dash: Sequence[float] | None = None, dash_phase: float = 0, cap: str | None = None,
                  join: str | None = None) -> None:
        """Draw a rectangle with its lower-left corner at (x, y). Pass
        ``stroke=None`` for no outline and a ``fill`` color to fill it. With
        ``radius``, the corners are rounded. ``dash``, ``cap`` and ``join`` are
        as for :meth:`draw_shape`."""
        if radius:
            self.draw_shape(Shape().rect(x, y, width, height, radius), stroke, fill, line_width, dash=dash,
                            dash_phase=dash_phase, cap=cap, join=join)
            return
        if stroke is None and fill is None:
            return
        stroke_color = _check_fill(stroke) if stroke is not None else None
        fill_color = _check_fill(fill) if fill is not None else None
        c = self.content
        with marked(self, "Artifact"):
            c.save_state()
            if stroke_color is not None:
                if dash is None and cap is None and join is None:
                    c.set_line_width(line_width)
                else:
                    stroke_style(c, line_width, dash, dash_phase, cap, join)
                self._paint(stroke_color, stroke=True)
            if fill_color is not None:
                self._paint(fill_color, stroke=False)
            c.rectangle(x, y, width, height)
            if stroke_color is not None and fill_color is not None:
                c.fill_and_stroke()
            elif fill_color is not None:
                c.fill()
            else:
                c.stroke()
            c.restore_state()

    def draw_shape(self, shape: Shape, stroke: Paint | None = (0, 0, 0), fill: Paint | None = None,
                   line_width: float = 1, *, even_odd: bool = False, dash: Sequence[float] | None = None,
                   dash_phase: float = 0, cap: str | None = None, join: str | None = None) -> None:
        """Stroke ``shape`` with ``stroke`` (black by default; None for no
        outline) and fill it with ``fill`` (None by default). Each is a color
        or a :class:`Pattern`: a :class:`TilingPattern`, or a gradient spread
        over the page in the coordinates in force (8.7.3).

        ``line_width`` is the outline's width in points. ``dash`` is a dash
        pattern: lengths of dashes and gaps, in turn, such as ``[3, 2]``,
        starting ``dash_phase`` points into it. ``cap`` is how open ends look
        (``"butt"``, ``"round"`` or ``"square"``) and ``join`` how corners look
        (``"miter"``, ``"round"`` or ``"bevel"``). With ``even_odd``, areas
        where subpaths overlap an even number of times are not filled
        (8.5.3.3.3); otherwise the nonzero winding rule decides.
        """
        if not isinstance(shape, Shape) or shape.empty:
            raise ValueError("draw_shape needs a Shape with at least one subpath")
        if stroke is None and fill is None:
            return
        stroke_color = _check_fill(stroke) if stroke is not None else None
        fill_color = _check_fill(fill) if fill is not None else None
        c = self.content
        with marked(self, "Artifact"):
            c.save_state()
            if stroke_color is not None:
                stroke_style(c, line_width, dash, dash_phase, cap, join)
                self._paint(stroke_color, stroke=True)
            if fill_color is not None:
                self._paint(fill_color, stroke=False)
            shape.write(c)
            if stroke_color is not None and fill_color is not None:
                c.fill_and_stroke_even_odd() if even_odd else c.fill_and_stroke()
            elif fill_color is not None:
                c.fill_even_odd() if even_odd else c.fill()
            else:
                c.stroke()
            c.restore_state()

    def fill_gradient(self, shape: Shape, gradient: Gradient, even_odd: bool = False) -> None:
        """Fill ``shape`` with ``gradient`` (a :class:`LinearGradient` or
        :class:`RadialGradient`), whose coordinates are on the page, like the
        shape's. With ``even_odd``, areas where subpaths overlap an even number of
        times are not filled."""
        if not isinstance(shape, Shape) or shape.empty:
            raise ValueError("fill_gradient needs a Shape with at least one subpath")
        if not isinstance(gradient, Gradient):
            raise TypeError("gradient must be a LinearGradient or a RadialGradient")
        resource = self._shading_names.get(id(gradient))
        if resource is None:
            resource = self._shading_names[id(gradient)] = f"Sh{len(self.shadings) + 1}"
            self.shadings[resource] = gradient
        if gradient.cmyk:
            self._cmyk = True
        c = self.content
        with marked(self, "Artifact"):
            c.save_state()
            shape.write(c)
            c.clip(even_odd).end_path()
            c.paint_shading(resource)
            c.restore_state()

    def draw_circle(self, x: float, y: float, radius: float, stroke: Paint | None = (0, 0, 0),
                    fill: Paint | None = None, line_width: float = 1, **style: Any) -> None:
        """Draw a circle centered at (x, y). Colors and ``style`` are as for :meth:`draw_shape`."""
        self.draw_shape(Shape().circle(x, y, radius), stroke, fill, line_width, **style)

    def draw_ellipse(self, x: float, y: float, width: float, height: float, stroke: Paint | None = (0, 0, 0),
                     fill: Paint | None = None, line_width: float = 1, **style: Any) -> None:
        """Draw the ellipse that fits the rectangle with its lower-left corner at
        (x, y). Colors and ``style`` are as for :meth:`draw_shape`."""
        self.draw_shape(Shape().ellipse(x, y, width, height), stroke, fill, line_width, **style)

    def draw_polygon(self, points: Sequence[tuple[float, float]], stroke: Paint | None = (0, 0, 0),
                     fill: Paint | None = None, line_width: float = 1, **style: Any) -> None:
        """Draw the closed polygon through ``points``, (x, y) pairs. Colors and
        ``style`` are as for :meth:`draw_shape`."""
        self.draw_shape(Shape().polygon(points), stroke, fill, line_width, **style)

    def draw_polyline(self, points: Sequence[tuple[float, float]], color: Paint = (0, 0, 0),
                      line_width: float = 1, **style: Any) -> None:
        """Draw straight lines through ``points``, (x, y) pairs, without closing
        them. ``style`` is as for :meth:`draw_shape`."""
        self.draw_shape(Shape().polygon(points, close=False), color, None, line_width, **style)

    def opacity(self, alpha: float) -> GraphicsScope:
        """Make what is drawn on this page until the returned scope is closed
        partly transparent: ``alpha`` from 0 (invisible) to 1 (opaque), for
        strokes and fills, text and images (11.3.7.2)::

            with page.opacity(0.3), page.rotated(45, 300, 400):
                page.draw_text("DRAFT", 200, 400, size=80)
        """
        alpha = float(alpha)
        if not 0 <= alpha <= 1:
            raise ValueError("opacity is a number from 0 to 1")
        resource = next((name for name, value in self.ext_gstates.items() if value == alpha), None)
        if resource is None:
            resource = f"GS{len(self.ext_gstates) + 1}"
            self.ext_gstates[resource] = alpha
        self.content.save_state().set_graphics_state(resource)
        return GraphicsScope(self)

    def blend(self, mode: str) -> GraphicsScope:
        """Blend what is drawn on this page until the returned scope is closed
        with what is under it by ``mode`` (11.3.5): ``"normal"``,
        ``"multiply"``, ``"screen"``, ``"overlay"``, ``"darken"``,
        ``"lighten"``, ``"color-dodge"``, ``"color-burn"``, ``"hard-light"``,
        ``"soft-light"``, ``"difference"``, ``"exclusion"``, ``"hue"``,
        ``"saturation"``, ``"color"`` or ``"luminosity"``::

            with page.blend("multiply"):
                page.draw_shape(Shape().circle(200, 400, 80), stroke=None, fill=(1, 0.8, 0))
        """
        if mode not in BLEND_MODES:
            raise ValueError(f"unknown blend mode {mode!r}; one of {', '.join(BLEND_MODES)}")
        name = BLEND_MODES[mode]
        resource = next((r for r, value in self.blend_modes.items() if value == name), None)
        if resource is None:
            resource = f"BM{len(self.blend_modes) + 1}"
            self.blend_modes[resource] = name
        self.content.save_state().set_graphics_state(resource)
        return GraphicsScope(self)

    def soft_mask(self, gradient: Gradient) -> GraphicsScope:
        """Fade what is drawn on this page until the returned scope is closed by
        ``gradient``, a gray :class:`LinearGradient` or :class:`RadialGradient`:
        where it is 1 the drawing shows, where it is 0 it is hidden, and in
        between it is partly transparent (a luminosity soft mask, 11.6.5.2). Its
        coordinates are those in force when the scope opens, like a drawing's,
        and it covers the page::

            fade = LinearGradient(72, 0, 522, 0, [(0, 1), (1, 0)])
            with page.soft_mask(fade):
                page.draw_image(photo, 72, 400, 450, 300)
        """
        if not isinstance(gradient, Gradient):
            raise TypeError("gradient must be a LinearGradient or a RadialGradient")
        if not gradient.gray:
            raise ValueError("a soft mask's gradient is gray: 0 hides, 1 shows")
        bbox = area_in(self._matrix(), self._area())
        key = (id(gradient), tuple(bbox))
        resource = self._mask_names.get(key)
        if resource is None:
            resource = self._mask_names[key] = f"SM{len(self.soft_masks) + 1}"
            self.soft_masks[resource] = SoftMask(gradient, bbox)
        self.content.save_state().set_graphics_state(resource)
        return GraphicsScope(self)

    def _area(self) -> tuple[float, float, float, float]:
        """The page's area (x0, y0, x1, y1) in its default coordinates."""
        return 0.0, 0.0, self.width, self.height

    def _matrix(self) -> Matrix:
        """The transformation the open scopes apply, from the coordinates
        drawn in to the page's."""
        matrix: Matrix = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        for scope in self._scopes:
            if scope.matrix is not None:
                matrix = multiply(scope.matrix, matrix)
        return matrix

    def transform(self, a: float, b: float, c: float, d: float, e: float, f: float) -> GraphicsScope:
        """Transform what is drawn on this page until the returned scope is
        closed by the matrix [a b c d e f] (8.3.4): a point (x, y) is drawn at
        (a·x + c·y + e, b·x + d·y + f)."""
        _check_finite(a, b, c, d, e, f)
        if a * d - b * c == 0:
            raise ValueError("the matrix cannot be inverted")
        self.content.save_state().transform(a, b, c, d, e, f)
        return GraphicsScope(self, (float(a), float(b), float(c), float(d), float(e), float(f)))

    def rotated(self, degrees: float, x: float = 0, y: float = 0) -> GraphicsScope:
        """Rotate what is drawn on this page until the returned scope is closed
        by ``degrees`` counterclockwise about (x, y)."""
        _check_finite(degrees, x, y)
        if degrees % 90 == 0:  # exact, rather than nearly 0 or 1
            cos, sin = ((1.0, 0.0), (0.0, 1.0), (-1.0, 0.0), (0.0, -1.0))[int(degrees % 360) // 90]
        else:
            radians = degrees * (math.pi / 180)
            cos, sin = math.cos(radians), math.sin(radians)
        return self.transform(cos, sin, -sin, cos, x - cos * x + sin * y, y - sin * x - cos * y)

    def layer(self, layer: Layer) -> LayerScope:
        """Draw in ``layer`` (from :meth:`Document.add_layer`) until the returned
        scope is closed: what is drawn shows, hides and prints with the layer
        (8.11.3.2), and so do the annotations, links and form fields added. Use
        it in a ``with`` statement; it nests with the other scopes, and marked
        content opened inside it must close first::

            with page.layer(notes):
                page.draw_text("Check these figures", 72, 700)
        """
        return _layers.begin(self, layer)

    def clip(self, shape: Shape, even_odd: bool = False) -> GraphicsScope:
        """Draw only inside ``shape`` on this page until the returned scope is
        closed (8.5.4). With ``even_odd``, areas where subpaths overlap an even
        number of times are outside."""
        if not isinstance(shape, Shape) or shape.empty:
            raise ValueError("clip needs a Shape with at least one subpath")
        c = self.content
        c.save_state()
        shape.write(c)
        c.clip(even_odd).end_path()
        return GraphicsScope(self)

    @property
    def color_spaces(self) -> dict[str, ColorSpace]:
        """The color spaces this page uses besides the devices': resource name -> space, in order of first use."""
        return self._spaces.names

    def _paint(self, color: "Paint | SpaceColor | Pattern", stroke: bool) -> None:
        if isinstance(color, Pattern):
            matrix = self._matrix()
            key = (id(color), matrix)  # the pattern stays alive in self.patterns, so its id is its own
            resource = self._pattern_names.get(key)
            if resource is None:
                resource = f"P{len(self.patterns) + 1}"
                self.patterns[resource] = (color, matrix)
                self._pattern_names[key] = resource
            if color.cmyk:
                self._cmyk = True
            (self.content.set_stroke_pattern if stroke else self.content.set_fill_pattern)(resource)
            return
        if set_paint(self.content, check_paint(color), stroke, self._spaces):
            self._cmyk = True


def _link_rect(x: float, y: float, width: float, height: float) -> tuple[float, float, float, float]:
    values = (float(x), float(y), float(width), float(height))
    if not all(math.isfinite(v) for v in values) or values[2] <= 0 or values[3] <= 0:
        raise ValueError("a link needs a finite position and a positive width and height")
    return values[0], values[1], values[0] + values[2], values[1] + values[3]


def _check_finite(*values: float) -> None:
    if not all(math.isfinite(v) for v in values):
        raise ValueError("the numbers must be finite")


def _contents(contents: str | None) -> str | None:
    if contents is not None and not isinstance(contents, str):
        raise TypeError("a link's contents is a string")
    return contents or None


def _check_top(top: float | None) -> float | None:
    if top is None:
        return None
    if not math.isfinite(top):
        raise ValueError("top must be a finite number")
    return float(top)


class Bookmark:
    """An entry in the document outline, the bookmarks a viewer shows beside
    the pages (12.3.3). Make one with :meth:`Document.add_bookmark` and add
    entries under it with :meth:`add`."""

    def __init__(self, document: "Document", title: str, page: Page | Action, top: float | None, open: bool) -> None:
        if isinstance(page, Action):
            check_action(page, document)
            if top is not None:
                raise ValueError("a bookmark with an action has no top: the action says where to go")
        else:
            document._check_page(page)
        self.document = document
        self.title = str(title)
        #: The page that it opens, or None if it has an action.
        self.page = None if isinstance(page, Action) else page
        self.action = page if isinstance(page, Action) else None
        self.top = _check_top(top)
        self.open = bool(open)
        self.children: list[Bookmark] = []

    def add(self, title: str, page: Page | Action, top: float | None = None, open: bool = True) -> "Bookmark":
        """Add an entry under this one, as :meth:`Document.add_bookmark` does; ``open`` says
        whether its own entries show at first."""
        child = Bookmark(self.document, title, page, top, open)
        self.children.append(child)
        return child


def _destination(page_ref: PdfReference, top: float | None) -> list:
    """An explicit destination (12.3.2.2): the top of the view at ``top``, or the whole page."""
    if top is None:
        return [page_ref, PdfName("Fit")]
    return [page_ref, PdfName("XYZ"), None, top, None]


def _write_outline(writer: PdfWriter, items: Sequence[Any],
                   destination: Callable[[Any], list | PdfDictionary | None]) -> PdfReference:
    """Write an outline (12.3.3): its root, then the items in order, each before
    its children. Items have ``title``, ``open`` and ``children``;
    ``destination`` gives each one's destination, or the dictionary of its action, or None for none."""
    root = writer.reserve()
    refs, total = _write_outline_items(writer, items, destination, root)
    writer.set(root, {"Type": PdfName("Outlines"), "First": refs[0], "Last": refs[-1], "Count": total})
    return root


def _write_outline_items(writer: Any, items: Sequence[Any],
                         destination: Callable[[Any], list | PdfDictionary | None], root: PdfReference,
                         before: PdfReference | None = None, after: PdfReference | None = None) -> tuple[
                             list[PdfReference], int]:
    """Write items at the top of an outline, between two that it has. Returns their
    references, and how many items they show."""
    # (item, its reference, its parent's, its siblings, its place among them), each before its children
    order: list[tuple[Any, PdfReference, PdfReference, Sequence[Any], int]] = []
    stack = [(items[i], root, items, i) for i in reversed(range(len(items)))]
    while stack:
        item, parent, siblings, index = stack.pop()
        ref = writer.reserve()
        order.append((item, ref, parent, siblings, index))
        children = item.children
        stack.extend((children[i], ref, children, i) for i in reversed(range(len(children))))
    refs = {id(entry[0]): entry[1] for entry in order}
    # Visible descendants of each item: for the Count entries, children before parents.
    visible: dict[int, int] = {}
    for item, *_ in reversed(order):
        visible[id(item)] = sum(1 + (visible[id(c)] if c.open else 0) for c in item.children)
    # A long title that several items have, as a small file can make very many do, is written once.
    times: dict[int, int] = {}
    for item, *_ in order:
        if len(item.title) > 100:
            times[id(item.title)] = times.get(id(item.title), 0) + 1
    titles: dict[int, PdfReference] = {}
    for item, ref, parent, siblings, index in order:
        key = id(item.title)
        if times.get(key, 0) > 1 and key not in titles:
            titles[key] = writer.add(PdfString.text(item.title))
        entry: dict = {"Title": titles.get(key) or PdfString.text(item.title), "Parent": parent}
        top = siblings is items
        prev = refs[id(siblings[index - 1])] if index > 0 else before if top else None
        following = refs[id(siblings[index + 1])] if index + 1 < len(siblings) else after if top else None
        if prev is not None:
            entry["Prev"] = prev
        if following is not None:
            entry["Next"] = following
        if item.children:
            entry["First"] = refs[id(item.children[0])]
            entry["Last"] = refs[id(item.children[-1])]
            entry["Count"] = visible[id(item)] if item.open else -visible[id(item)]
        dest = destination(item)
        if dest is not None:
            entry["A" if isinstance(dest, PdfDictionary) else "Dest"] = dest
        writer.set(ref, entry)
    return [refs[id(item)] for item in items], sum(1 + (visible[id(b)] if b.open else 0) for b in items)


def _check_size(size: float) -> None:
    if not (math.isfinite(size) and size > 0):
        raise ValueError(f"font size must be a positive finite number, got {size!r}")


def _font(font: str | StandardFont | TrueTypeFont) -> StandardFont | TrueTypeFont:
    if isinstance(font, str):
        return standard_font(font)
    if isinstance(font, (StandardFont, TrueTypeFont)):
        return font
    raise TypeError(f"font must be a standard font's name or a TrueTypeFont, not {type(font).__name__}")


def wrap_text(font: StandardFont | TrueTypeFont, text: str, size: float, width: float) -> list[bytes]:
    """Break ``text`` into encoded lines no wider than ``width`` points."""
    return [line.codes for line in wrap_lines(font, text, size, width)]


def wrap_lines(font: StandardFont | TrueTypeFont, text: str, size: float, width: float,
               base: int = -1) -> list[TextLine]:
    """Break ``text`` into lines no wider than ``width`` points; ``base`` as in :class:`Paragraph`."""
    step = font.code_size
    limit = width * 1000 / size  # in font units, to compare with integer widths
    space = font.encode(" ")
    space_width = font.code_width(space)
    out: list[TextLine] = []
    for paragraph in text.split("\n"):
        if base == 1 or isinstance(font, TrueTypeFont) and is_complex(paragraph):
            out += _wrap_complex(Paragraph(font, paragraph, base=base), limit, space_width)
            continue
        lines: list[bytes] = []
        line = bytearray()
        line_width = 0
        for word in paragraph.split(" "):
            codes = font.encode(word)
            word_width = font.code_width(codes)
            joined = line_width + font.kern_between(bytes(line[-step:]), space) + space_width \
                + font.kern_between(space, codes) + word_width  # kerning included, as it is drawn
            if line and joined <= limit:
                line += space
                line += codes
                line_width = joined
                continue
            if line:
                lines.append(bytes(line))
            # Start a new line with this word, breaking it if it is too wide alone.
            # Widths are integers, so a running total gives the same cuts as
            # measuring each prefix, in linear rather than quadratic time.
            start = 0
            while word_width > limit and len(codes) - start > step:
                cut = start + step
                cut_width = font.code_width(codes[start:cut])
                while cut < len(codes):
                    next_width = cut_width + font.kern_between(codes[cut - step:cut], codes[cut:cut + step]) \
                        + font.code_width(codes[cut:cut + step])
                    if next_width > limit:
                        break
                    cut_width = next_width
                    cut += step
                lines.append(codes[start:cut])
                word_width -= cut_width + font.kern_between(codes[cut - step:cut], codes[cut:cut + step])
                start = cut
            line, line_width = bytearray(codes[start:]), word_width
        lines.append(bytes(line))
        out += [TextLine.simple(font, codes) for codes in lines]
    return out


def _wrap_complex(paragraph: Paragraph, limit: float, space_width: int) -> list[TextLine]:
    """Break complex text at spaces. Its words are measured alone, to find how many
    fit, and the line then as a whole, as its words may change each other."""
    chars = paragraph.chars
    words: list[tuple[int, int, int]] = []  # start, end, width
    start = 0
    for i in range(len(chars) + 1):
        if i == len(chars) or chars[i] == 0x20:
            words.append((start, i, paragraph.line(start, i).width))
            start = i + 1
    lines: list[TextLine] = []
    k = 0
    while k < len(words):
        first = words[k][0]
        count, total = 1, words[k][2]
        while k + count < len(words) and total + space_width + words[k + count][2] <= limit:
            total += space_width + words[k + count][2]
            count += 1
        line = paragraph.line(first, words[k + count - 1][1])
        if line.width > limit and count > 1:
            low, high = 1, count - 1  # the most words that do fit
            line = paragraph.line(first, words[k][1])
            while low < high:
                middle = (low + high + 1) // 2
                shorter = paragraph.line(first, words[k + middle - 1][1])
                if shorter.width <= limit:
                    low, line = middle, shorter
                else:
                    high = middle - 1
            count = low
        if line.width > limit:  # one word, too wide alone: as much of it as fits, and the rest as a word again
            start, end, _ = words[k]
            cuts = [*(i for i in range(first + 1, end) if paragraph.can_break(i)), end]
            low = 0
            while True:
                low, line = paragraph.longest(start, cuts, low, limit)
                if low == len(cuts) - 1:
                    break
                lines.append(line)
                start = cuts[low]
                low += 1
            words[k] = start, end, line.width
            if start != first and line.width <= limit:
                continue
        lines.append(line)
        k += count
    return lines


def _use_font(fonts: dict[str | TrueTypeFont, str], glyphs: dict[TrueTypeFont, dict[int, str]],
              font: StandardFont | TrueTypeFont, text: str, lines: list[TextLine] | None = None) -> str:
    """The resource name for ``font`` (F1, F2, ... in order of first use), noting
    the glyphs ``text`` draws if it is a TrueType font, to embed them. ``lines`` are
    those the text was broken into."""
    key: str | TrueTypeFont = font.name if isinstance(font, StandardFont) else font
    resource = fonts.get(key)
    if resource is None:
        resource = fonts[key] = f"F{len(fonts) + 1}"
    if isinstance(font, TrueTypeFont):
        font._record(glyphs.setdefault(font, {}), text, lines)
    return resource


def _write_font(add: Callable[[PdfObject], PdfReference], key: str | TrueTypeFont,
                glyphs: dict[TrueTypeFont, dict[int, str]]) -> PdfReference:
    if isinstance(key, str):
        return add(standard_font(key).to_dictionary())
    return key._write(add, glyphs.get(key, {}))


class Document(Acting, Tagging):
    """A new PDF document built from pages. ``save`` or ``to_bytes`` writes it."""

    def __init__(self, version: str = "1.7", compress: bool = False, object_streams: bool = False) -> None:
        PdfWriter(version, object_streams=object_streams)  # validates the version
        self.version = version
        #: Compress the page content with FlateDecode; see :attr:`PdfWriter.compress`.
        self.compress = compress
        #: Use object streams and a cross-reference stream; see :attr:`PdfWriter.object_streams`.
        self.object_streams = object_streams
        self.info = DocumentInfo()
        self.pages: list[Page] = []
        # Font (a standard font's name, or a TrueTypeFont) -> resource name, in order of first use.
        self._fonts: dict[str | TrueTypeFont, str] = {}
        self._glyphs: dict[TrueTypeFont, dict[int, str]] = {}  # the glyphs each TrueType font draws
        self._field_names: set[str] = set()
        self._images: dict[int, tuple[str, Image]] = {}  # id(image) -> (resource name, image)
        self._encryption: tuple[str, str | None, int] | None = None
        self._recipients: list[tuple[object, int, bool]] = []
        self.bookmarks: list[Bookmark] = []
        #: The natural language of the text, such as ``"en-US"`` (BCP 47; the catalog's Lang, 14.9.2).
        self.language: str | None = None
        self._tagged = False
        self._pdfa: str | None = None
        self._pdfua = False
        self._roles: dict[str, str] = {}  # structure types of the document's own -> standard types
        self._structure = _Element("Document", None)
        self._groups: list[_Element] = []
        self._labels: dict[int, _Label] = {}  # page labels by their first page
        self._files: list[_File] = []
        self._start_actions()
        #: How a viewer lays out the pages (PageLayout, 7.7.2): one of :data:`pdflib.navigation.PAGE_LAYOUTS`.
        self.page_layout: str | None = None
        #: What a viewer shows when it opens the document (PageMode): one of
        #: :data:`pdflib.navigation.PAGE_MODES`; by default the bookmarks, if there are any.
        self.page_mode: str | None = None
        self.viewer_preferences: ViewerPreferences | None = None
        self._layers: list[Layer] = []
        self._radio_groups: list[list[Layer]] = []

    @property
    def tagged(self) -> bool:
        """Whether the document is tagged (14.8): see :mod:`pdflib.structure`.
        Set it before adding pages."""
        return self._tagged

    @tagged.setter
    def tagged(self, value: bool) -> None:
        if self.pages:
            raise ValueError("set tagged before adding pages")
        self._tagged = bool(value)

    @property
    def pdfa(self) -> str | None:
        """The PDF/A level the document is written to, or None: ``"2B"``,
        ``"2U"``, ``"3B"`` or ``"3U"``, or for tagged documents ``"2A"`` or
        ``"3A"`` (see :mod:`pdflib.pdfa`). Writing then
        adds the XMP metadata, an sRGB output intent and a file identifier, and
        raises ValueError for what PDF/A does not allow, such as standard
        (not embedded) fonts or encryption."""
        return self._pdfa

    @pdfa.setter
    def pdfa(self, level: str | None) -> None:
        from .pdfa import check_level

        self._pdfa = None if level is None else check_level(level)

    @property
    def pdfua(self) -> bool:
        """Whether the document is written as PDF/UA-1, for people who use
        assistive technology (see :mod:`pdflib.pdfua`). Set it before adding
        pages: it makes the document tagged. Writing then adds the XMP metadata,
        shows the title in the window's title bar, and raises ValueError for
        what does not conform, such as a figure without alternate text, a
        skipped heading level or a font that is not embedded."""
        return self._pdfua

    @pdfua.setter
    def pdfua(self, value: bool) -> None:
        if value and not self._tagged:
            if self.pages:
                raise ValueError("set pdfua before adding pages")
            self._tagged = True
        self._pdfua = bool(value)

    def add_bookmark(self, title: str, page: Page | Action, top: float | None = None, open: bool = True) -> Bookmark:
        """Add a top-level bookmark that opens ``page`` of this document (with
        ``top``, at that height), or does an :class:`~pdflib.Action` given instead of
        the page. Add entries under it with :meth:`Bookmark.add`."""
        bookmark = Bookmark(self, title, page, top, open)
        self.bookmarks.append(bookmark)
        return bookmark

    def _actions(self) -> Iterator[Action]:
        """Every action of the document that is not of a page or a script."""
        if self._open_action is not None:
            yield self._open_action
        stack = list(self.bookmarks)
        while stack:
            bookmark = stack.pop()
            if bookmark.action is not None:
                yield bookmark.action
            stack.extend(bookmark.children)

    def add_layer(self, name: str, visible: bool = True, *, printable: bool | None = None, locked: bool = False,
                  parent: Layer | None = None) -> Layer:
        """Make a layer (an optional content group, 8.11): content drawn in it
        with :meth:`Page.layer` shows or hides with it. ``visible`` is whether
        it shows when the document opens; ``printable``, if not None, whether
        it prints, whatever is shown (not allowed in PDF/A); ``locked`` stops
        the user from showing or hiding it; ``parent`` nests it under another
        layer in the viewer's list. See :mod:`pdflib.layers`."""
        layer = Layer(self, name, visible, printable, locked, parent)
        self._layers.append(layer)
        return layer

    def add_layer_radio_group(self, layers: Sequence[Layer]) -> None:
        """Make showing one of ``layers`` hide the others (RBGroups, 8.11.4.3):
        at most one of them may be visible to start with."""
        self._radio_groups.append(_layers.check_radio_group(layers, self))

    def add_page_label(self, page: int, style: str | None = "decimal", prefix: str = "", start: int = 1) -> None:
        """Label the pages from ``page`` (a zero-based index) up to the next label's
        page (12.4.2): ``prefix``, then a number from ``start`` in ``style``:
        ``"decimal"`` (1, 2, 3), ``"roman"`` (i, ii), ``"ROMAN"`` (I, II),
        ``"letters"`` (a to z, then aa to zz...), ``"LETTERS"``, or None for the
        prefix alone. Pages before the first label are numbered 1, 2, 3."""
        self._labels[page] = _Label(page, style, prefix, start)

    def attach_file(self, name: str, data: bytes, mime_type: str | None = None, description: str | None = None,
                    relationship: str | None = None, modified: datetime | None = None) -> None:
        """Embed a file in the document (7.11.4), listed by ``name`` in the viewer's
        attachments. ``relationship`` (``"Source"``, ``"Data"``, ``"Alternative"``,
        ``"Supplement"`` or ``"Unspecified"``) says how it relates to the
        document, as PDF/A-3 needs (it is ``"Unspecified"`` there by default);
        ``modified`` is recorded as its modification date."""
        if any(f.name == name for f in self._files):
            raise ValueError(f"the document already has an attachment named {name!r}")
        self._files.append(_File(name, data, mime_type, description, relationship, modified))

    def add_table(self, table: "Table", x: float, top: float, width: float, bottom: float = 36,
                  page: Page | None = None, next_top: float | None = None, split_rows: bool = False) -> "TableResult":
        """Draw ``table`` from ``top`` on ``page`` (a new page if None), and go on
        on new pages of the same size, starting at ``next_top`` (``top`` by
        default), until every row is drawn; header rows repeat on each page.
        Returns the last page and the y of the table's bottom edge on it.

        A row that does not fit on a page goes to the next one whole, unless it
        would not fit on a new page either: then it is split at once, between
        lines of its cells' text, over as many pages as it needs. With
        ``split_rows``, every row that reaches the end of a page is split there.
        Rows that a cell joins (``rowspan``) count as one row here, but are split
        between them where that is possible.

        Raises ValueError if the header rows and one line of a row do not fit
        on a page."""
        if page is None:
            page = self.add_page()
        self._check_page(page)
        return self._add_table(table, x, top, width, bottom, page, next_top, split_rows, None)

    def _add_table(self, table: "Table", x: float, top: float, width: float, bottom: float, page: Page,
                   next_top: float | None, split_rows: bool, next_page: "Callable[[], Page] | None") -> "TableResult":
        """As :meth:`add_table`, on the pages that ``next_page`` gives (new ones if None)."""
        from .tables import draw_table

        rest = next_top if next_top is not None else top
        result = draw_table(page, table, x, top, width, bottom, 0, split_rows, rest)
        while result.next_row < table.body_rows:
            before = result
            page = next_page() if next_page is not None else self.add_page(page.width, page.height)
            result = draw_table(page, table, x, rest, width, bottom, before, split_rows, rest)
            if result.next_row == before.next_row and result._done == before._done:  # not even on a new page
                raise ValueError(f"row {before.next_row} of the table, with the header rows, "
                                 "does not fit on a page, not even one line of it")
        return result

    def add_html(self, html: str, *, width: float = PageSize.A4[0], height: float = PageSize.A4[1],
                 margin: float | Sequence[float] = 54, font: str = "Helvetica", size: float = 12,
                 fonts: Mapping[str, TrueTypeFont | Sequence[TrueTypeFont | None]] | None = None,
                 base_dir: str | None = None, bookmarks: bool = True) -> Page:
        """Lay out an HTML document, with its CSS, on new pages of ``width``
        by ``height`` points. Returns the last page. See :mod:`pdflib.html`
        for the HTML and CSS it understands.

        ``margin`` is the page margin in points: one number, or four (top,
        right, bottom, left). ``font`` and ``size`` are the text's default
        font family and size: ``Helvetica``, ``Times`` or ``Courier`` (or
        ``sans-serif``, ``serif``, ``monospace``), or a family in ``fonts``.
        ``fonts`` maps family names, as CSS ``font-family`` gives them, to a
        :class:`TrueTypeFont` or to up to four: regular, bold, italic, bold
        italic. Standard fonts show only the Windows-1252 characters; others
        show as ``?``.

        Images come from ``data:`` URIs, and from files under ``base_dir``
        (paths relative to it, never outside it) if it is given. Nothing is
        fetched over a network. With ``bookmarks``, headings are bookmarked.

        Raises ValueError if a table's header rows and one line of a row do not
        fit on a page.
        """
        from .html import render

        if isinstance(margin, (int, float)):
            margins: Sequence[float] = [float(margin)] * 4
        else:
            margins = [float(m) for m in margin]
        return render(self, html, width=float(width), height=float(height), margins=margins, font=font,
                      size=float(size), fonts=fonts, base_dir=base_dir, bookmarks=bookmarks)

    def _check_page(self, page: Page) -> None:
        if not isinstance(page, Page) or page.document is not self:
            raise ValueError("the page belongs to another document")

    def add_page(self, width: float = PageSize.A4[0], height: float = PageSize.A4[1]) -> Page:
        page = Page(self, width, height)
        self.pages.append(page)
        return page

    def _use_font(self, font: StandardFont | TrueTypeFont, text: str, lines: list[TextLine] | None = None) -> str:
        return _use_font(self._fonts, self._glyphs, font, text, lines)

    def _image_resource(self, image: Image) -> str:
        entry = self._images.get(id(image))
        if entry is None:
            entry = self._images[id(image)] = (f"Im{len(self._images) + 1}", image)
        return entry[0]

    def _claim_field_name(self, name: str) -> None:
        if name in self._field_names:
            raise ValueError(f"the document already has a field named {name!r}")
        self._field_names.add(name)

    def _build(self) -> tuple[PdfWriter, PdfReference, PdfReference | None]:
        """Lay out the objects. The order is fixed so every language writes the same bytes:
        page tree root, the pages, fonts, images (each soft mask before its image),
        layers, then per page its content, links, annotations and fields (each field's
        font before its first field), and what its resources use for the first time,
        then the outline, catalog and info."""
        writer = PdfWriter(self.version, self.compress, self.object_streams)
        pages_ref = writer.reserve()
        page_refs = {id(page): writer.reserve() for page in self.pages}  # links may point ahead
        font_refs = {key: _write_font(writer.add, key, self._glyphs) for key in self._fonts}
        image_refs = {}
        for _, image in self._images.values():
            xobject = image.xobject
            if image.smask is not None:
                xobject = PdfStream(xobject.data, PdfDictionary(xobject.dictionary))
                xobject.dictionary["SMask"] = writer.add(image.smask)
            image_refs[id(image)] = writer.add(xobject)
        layer_refs: dict[int, PdfReference] = {}
        oc_properties = None
        if self._layers:
            if self.version < "1.5":
                raise ValueError("layers (optional content) need PDF 1.5 or later")
            layer_refs, oc_properties = _layers.write_properties(writer.add, self._layers, self._radio_groups,
                                                                 bool(self._pdfa))
        spaces = Spaces(writer.add, bool(self._pdfa))
        kids = []
        # In a tagged document, each page with marked content has a key in the parent tree (14.7.4.4).
        parent_keys: dict[int, int] = {}
        if self._tagged:
            for page in self.pages:
                if page._next_mcid:
                    parent_keys[id(page)] = len(parent_keys)
        annotation_keys = AnnotationKeys(len(parent_keys))
        objects = _Objects(writer.add, writer.reserve, writer.set)
        field_fonts = _FieldFonts(writer.add, font_refs)
        context = Context(lambda page: page_refs[id(page)], lambda layer: layer_refs[id(layer)])
        form_fields: list[PdfReference] = []
        for page in self.pages:
            content = writer.add(PdfStream(page.content.data))
            annots = []
            for rect, action, target, top, contents, layer, position in page.links:
                annot = {"Type": PdfName("Annot"), "Subtype": PdfName("Link"), "Rect": list(rect), "Border": [0, 0, 0]}
                if self._pdfa:
                    annot["F"] = 4  # printed (ISO 19005-2 6.3.2)
                if action is not None:
                    annot["A"] = action._dictionary(context)
                else:
                    annot["Dest"] = _destination(page_refs[id(target)], top)
                if contents is None and self._pdfua:
                    contents = action._address if action is not None else None  # each needs one (ISO 14289-1 7.18.5)
                if contents is not None:
                    annot["Contents"] = PdfString.text(contents)
                if layer is not None:
                    annot["OC"] = layer_refs[id(layer)]
                annots.append(annotation_keys.write(position, annot, writer.add))
            annots.extend(write_annotations(writer.add, page.annotations, layer_refs, font_refs, annotation_keys))
            if page.fields:
                refs, widgets = write_fields(objects, page.fields, page_refs[id(page)], field_fonts, layer_refs,
                                             annotation_keys, context)
                form_fields.extend(refs)
                annots.extend(widgets)
            resources = PdfDictionary()
            if page.fonts:
                resources["Font"] = PdfDictionary({r: font_refs[n] for r, n in page.fonts.items()})
            if page.images:
                resources["XObject"] = PdfDictionary({r: image_refs[id(i)] for r, i in page.images.items()})
            if page.ext_gstates or page.blend_modes or page.soft_masks:
                resources["ExtGState"] = ext_gstates(page.ext_gstates, page.blend_modes, page.soft_masks, spaces)
            if page.shadings:
                resources["Shading"] = shadings(page.shadings, spaces)
            if page.patterns:
                resources["Pattern"] = patterns(page.patterns, spaces)
            if page.color_spaces:
                resources["ColorSpace"] = spaces.resources(page.color_spaces)
            if page.properties:
                resources["Properties"] = _layers.properties_resources(page.properties, layer_refs)
            page_dict = {
                "Type": PdfName("Page"),
                "Parent": pages_ref,
                "MediaBox": [0, 0, page.width, page.height],
                "Resources": resources,
                "Contents": content,
            }
            page._put_boxes(page_dict)
            events = page_events(page, context)
            if events:
                page_dict["AA"] = events
            if page._rotation:
                page_dict["Rotate"] = page._rotation
            if annots:
                page_dict["Annots"] = annots
            if id(page) in parent_keys:
                page_dict["StructParents"] = parent_keys[id(page)]
            if self._tagged and annots:
                page_dict["Tabs"] = PdfName("S")  # tab through the annotations in structure order
            kids.append(page_refs[id(page)])
            writer.set(page_refs[id(page)], page_dict)
        writer.set(pages_ref, {"Type": PdfName("Pages"), "Kids": kids, "Count": len(kids)})
        tree = None
        if self._tagged:
            tree = write_structure(self._structure, writer.reserve, writer.set, writer.add, page_refs, parent_keys,
                                   annotation_keys, self._pdfua, self._roles)
        pdfa_entries = {}
        if self._pdfa:
            from . import pdfa

            profile = writer.add(pdfa.profile_stream())
            pdfa_entries = {"Metadata": writer.add(pdfa.metadata_stream(self.info, self._pdfa, self._pdfua)),
                            "OutputIntents": [pdfa.output_intent(profile)]}
            writer.identify = True
        elif self._pdfua:
            from . import pdfa

            pdfa_entries = {"Metadata": writer.add(pdfa.metadata_stream(self.info, None, True))}
        files = None
        if self._files:
            files = write_files(writer.add, self._files, bool(self._pdfa and self._pdfa.startswith("3")))
        catalog = {"Type": PdfName("Catalog"), "Pages": pages_ref}
        if self.bookmarks:
            catalog["Outlines"] = _write_outline(
                writer, self.bookmarks, lambda b: b.action._dictionary(context) if b.action is not None else _destination(
                    page_refs[id(b.page)], b.top))
            catalog["PageMode"] = PdfName("UseOutlines")
        if self._labels:
            if max(self._labels) >= len(self.pages):
                raise ValueError(f"a page label starts at page {max(self._labels)}, past the last page")
            catalog["PageLabels"] = page_labels_tree(list(self._labels.values()))
        if check_choice("page_layout", self.page_layout, PAGE_LAYOUTS) is not None:
            catalog["PageLayout"] = PdfName(self.page_layout)
        if check_choice("page_mode", self.page_mode, PAGE_MODES) is not None:
            catalog["PageMode"] = PdfName(self.page_mode)
        preferences = self.viewer_preferences.to_dictionary() if self.viewer_preferences is not None else None
        if self._pdfua:
            preferences = preferences if preferences is not None else PdfDictionary()
            preferences["DisplayDocTitle"] = True
        if preferences is not None:
            catalog["ViewerPreferences"] = preferences
        if files is not None:
            catalog["Names"] = PdfDictionary({"EmbeddedFiles": files[0]})
            if self._pdfa:
                catalog["AF"] = files[1]  # associated files (ISO 19005-3 6.8)
        if self._scripts:
            catalog.setdefault("Names", PdfDictionary())["JavaScript"] = {"Names": script_names(self._scripts)}
        if self._open_action is not None:
            catalog["OpenAction"] = self._open_action._dictionary(context)
        if form_fields:
            catalog["AcroForm"] = form_dictionary(form_fields, field_fonts,
                                                  made=[f for page in self.pages for f in page.fields])
        if oc_properties is not None:
            catalog["OCProperties"] = oc_properties
        if self.language:
            catalog["Lang"] = PdfString.text(self.language)
        if tree is not None:
            catalog["MarkInfo"] = {"Marked": True}
            catalog["StructTreeRoot"] = tree
        catalog.update(pdfa_entries)
        root = writer.add(catalog)
        info_dict = self.info.to_dictionary()
        info = writer.add(info_dict) if info_dict is not None else None
        return writer, root, info

    def encrypt(self, user_password: str = "", owner_password: str | None = None,
                permissions: int = Permission.ALL) -> None:
        """Encrypt the file when it is written, with AES-256; see :meth:`PdfWriter.encrypt`.
        New keys are made each time the file is written."""
        self._encryption = (user_password, owner_password, permissions)
        self._recipients: list[tuple[object, int, bool]] = []

    def encrypt_for(self, certificates: "bytes | str | CertificateInfo | Sequence[bytes | str | CertificateInfo]",
                    permissions: int = Permission.ALL, *, oaep: bool = False) -> None:
        """Encrypt the file when it is written for certificates, with AES-256; see
        :meth:`PdfWriter.encrypt_for`. Call it again to add certificates with other
        permissions. It replaces password encryption (:meth:`encrypt`)."""
        from .recipients import recipient_certificates

        recipient_certificates(certificates)  # checked now
        if not self._recipients:
            self._encryption = None
        self._recipients.append((certificates, permissions, oaep))

    def to_bytes(self) -> bytes:
        if not self.pages:
            raise ValueError("a document needs at least one page")
        check_open(self, self.pages)
        if any(page._scopes for page in self.pages):
            raise ValueError("a scope (opacity, transform, clip or layer) is still open on a page; close it first")
        if self._pdfa:
            from .pdfa import check

            check(self)
        if self._pdfua:
            from .pdfua import check as check_pdfua

            check_pdfua(self)
        writer, root, info = self._build()
        if self._encryption is not None:
            writer.encrypt(*self._encryption)
        for certificates, permissions, oaep in self._recipients:
            writer.encrypt_for(certificates, permissions, oaep=oaep)  # type: ignore[arg-type]
        return writer.to_bytes(root, info)

    def save(self, path: str) -> None:
        with open(path, "wb") as f:
            f.write(self.to_bytes())

