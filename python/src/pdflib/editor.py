"""Editing an existing document: drawing over or under the content of its
pages, rotating pages, adding links and changing the document information,
moving, deleting and adding pages, then saving the result whole or as an
incremental update.

Implemented from ISO 32000-1:2008: incremental updates (7.5.6), page
attributes and inheritance (7.7.3.3, 7.7.3.4), form XObjects (8.10), link
annotations (12.5.6.5) and interactive forms (12.7): filling fields in and
flattening them into the page.

Example::

    editor = Editor(PdfReader.open("report.pdf"))
    page = editor.page(0)
    page.draw_text("DRAFT", 200, 400, font="Helvetica-Bold", size=72, color=(1, 0, 0))
    page.under.draw_rect(0, 0, page.width, page.height, fill=(1, 1, 0.9), stroke=None)
    page.rotate(90)
    editor.info.title = "Report (draft)"
    editor.save("report-draft.pdf", incremental=True)

What is drawn on a page goes into a form XObject with its own resources, so
its font and image names cannot clash with the page's. The page's own content
is wrapped in ``q`` and ``Q``, so whatever graphics state it leaves behind
does not move or color the new drawing. Resources shared with other pages are
copied, not changed.

An encrypted document stays encrypted, with its own encryption dictionary,
file identifier and key, so the same passwords open it (7.6). Opened with the
owner password, anything may be changed; opened with the user password, only
what its permissions allow (Table 22): drawing, rotating, changing the
information and flattening fields need "modify", links and annotations need
"annotate", new form fields need both, and filling fields in needs "annotate"
or "fill forms". Moving, deleting and adding pages needs "modify" or
"assemble". Otherwise :class:`PdfPermissionError` is raised.
"""

from __future__ import annotations

import itertools
import math
import os
import re
from bisect import bisect_left
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import TYPE_CHECKING

from .actions import Acting, Context, page_events, script_names
from .annotations import _box, write_annotations
from .forms import (
    _FieldFonts, _Fill, _Filling, _Node, _Objects, _check_name, _field_nodes, _form, _rect_of, apply_fills,
    FieldLooks, flatten_page, form_dictionary, plan_fill, record_text, write_fields,
)
from .form_data import FormData, _values
from .document import DocumentInfo, Page, PageSize, _destination, _use_font, _write_font
from .filters import flate_encode
from .colors import Spaces
from .graphics import Paint, ext_gstates, patterns, shadings
from .errors import PdfPermissionError, PdfSyntaxError, PdfUnsupportedError
from .fonts import StandardFont
from ._shaping import TextLine
from .truetype import TrueTypeFont
from .images import Image
from . import layers as _layers
from .layers import Layer
from .objects import (
    NULL, PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfNull, PdfObject, PdfReal, PdfReference,
    PdfStream, PdfString, encode_name, to_pdf,
)
from .content import _num
from .structure import StructureEdit, Tagging, TreeEdit, _Element, _Place, check_open, file_roles, next_key, place
from .reader import _MAX_OBJECT_NUMBER, PdfReader
from .security import Permission
from .text import page_content
from .signatures import (
    Certification, CertificateInfo, FieldLock, Signer, TimestampAuthority, appearance, appearance_lines, finish,
    finish_timestamp, read_certification, read_lock, read_locks, signature_dictionary, timestamp_dictionary,
)

if TYPE_CHECKING:
    from ._inserter import Inserter, Insertion
    from .redaction import Traces

__all__ = ["Editor", "EditPage"]

_MAX_INHERIT_DEPTH = 64
_MAX_SCRIPTS = 1_000_000  # nodes read of the name tree that new ones go in
#: The most entries of the file's arrays and dictionaries that an edit may copy: each changed page gets its own
#: annotations, resources and contents, though the file can have one list of them for all.
MAX_COPIED = 10_000_000
_FLATTENED = 50  # what one annotation of a page being flattened counts for
_DEFAULT_BOX = (0.0, 0.0, 612.0, 792.0)  # US Letter, for a page without a MediaBox


class _Copies:
    """Counts the entries that an edit copies of the file's arrays and dictionaries."""

    def __init__(self, what: str = "the edit copies") -> None:
        self._what = what
        self._total = 0
        self._weights: dict[int, tuple[PdfObject, int]] = {}  # of big ones, by id (kept, so the id stays its own)

    def count(self, obj: PdfObject, more: int = 0) -> None:
        """Counts a copy of ``obj``, with the arrays and dictionaries in it, and 100 bytes
        of a string or name as an entry; and ``more``."""
        entry = self._weights.get(id(obj)) or (obj, _weight(obj))
        if entry[1] > 100:
            self._weights[id(obj)] = entry
        self._total += entry[1] + more
        if self._total > MAX_COPIED:
            raise PdfSyntaxError(f"{self._what} more than {MAX_COPIED} entries of the file's arrays and dictionaries")


def _weight(obj: PdfObject) -> int:
    total = 0
    stack = [obj]
    while stack and total <= MAX_COPIED:
        item = stack.pop()
        if isinstance(item, PdfArray):
            total += len(item)
            stack += [value for value in item if type(value) not in _PLAIN]
        elif isinstance(item, PdfDictionary):
            total += len(item)
            if max(map(len, item), default=0) >= 25:
                total += sum(_hundreds(key) for key in item)
            stack += [value for value in item.values() if type(value) not in _PLAIN]
        elif isinstance(item, PdfString):
            total += len(item.value) // 100
        elif isinstance(item, PdfName):
            total += _hundreds(item.value)
    return total


_PLAIN = frozenset((PdfInteger, PdfReal, PdfReference, PdfBoolean, PdfNull))  # these hold nothing else


def _hundreds(name: str) -> int:
    return len(encode_name(name)) // 100 if len(name) >= 25 else 0


def _inherited(reader: PdfReader, page: PdfDictionary, key: str) -> PdfObject:
    """A page attribute, from the page or the nearest page tree node that has it (7.7.3.4)."""
    node: PdfObject = page
    seen: set[int] = set()
    for _ in range(_MAX_INHERIT_DEPTH):
        if not isinstance(node, PdfDictionary):
            break
        if key in node:
            return reader.resolve(node[key])
        parent = node.get("Parent")
        if not isinstance(parent, PdfReference) or parent.number in seen:
            break
        seen.add(parent.number)
        node = reader.resolve(parent)
    return NULL


def _measure(reader: PdfReader, page: PdfDictionary) -> tuple[tuple[float, float, float, float] | None, int]:
    """The corners of a page's media box, or None if it is empty, and how the page is turned."""
    box = _inherited(reader, page, "MediaBox")
    values = [_number(reader.resolve(v)) for v in box] if isinstance(box, PdfArray) and len(box) == 4 else []
    corners = _DEFAULT_BOX
    if values and all(v is not None for v in values):
        x1, y1, x2, y2 = values  # type: ignore[misc]
        corners = (min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
    rotate = _inherited(reader, page, "Rotate")
    return (corners if corners[2] > corners[0] and corners[3] > corners[1] else None,
            rotate.value % 360 // 90 * 90 if isinstance(rotate, PdfInteger) else 0)


def _number(obj: PdfObject) -> float | None:
    return float(obj.value) if isinstance(obj, (PdfInteger, PdfReal)) else None


class _Under(Page):
    """What is drawn here goes under the page's content. Links go to the page."""

    def __init__(self, page: "EditPage") -> None:
        super().__init__(page.document, page.width, page.height)
        self._page = page

    def _area(self) -> tuple[float, float, float, float]:
        return self._page.box

    def _target(self) -> Page:
        return self._page  # links, annotations and fields go on the page, in the layer open here


class EditPage(Page):
    """A page of a document being edited. The ``draw_`` methods draw over the
    page's content, :attr:`under` draws beneath it, in the page's default
    coordinates (points from the lower left corner of the media box's
    coordinate system, before any rotation)."""

    def __init__(self, editor: "Editor", source: int | None, ref: PdfReference, dictionary: PdfDictionary,
                 box: tuple[float, float, float, float], rotation: int) -> None:
        super().__init__(editor, box[2] - box[0], box[3] - box[1])
        self._source = source  # its index in the file, or None for a new page
        self._copied: tuple[Insertion, int] | None = None  # what it was inserted with, and its index in its document
        self._measured = True  # the file says how big it is
        self.box = box
        self._ref = ref
        self._dictionary = dictionary
        self._rotation = rotation
        self._rotated = False
        self._flatten = False  # set by the editor when the page's fields are flattened
        self._signature = False  # set by the editor when a new signature field goes on the page
        self._signature_place: _Place | None = None  # its place in the structure tree
        self._redactions: list[tuple[float, float, float, float]] = []
        #: Draws under the page's content.
        self.under = _Under(self)

    @property
    def index(self) -> int:
        """Where the page is in the document now, from zero. A ValueError if it was deleted."""
        return self.document._position(self)  # type: ignore[attr-defined]

    @property
    def rotation(self) -> int:
        """How far the page is turned clockwise when shown: 0, 90, 180 or 270."""
        return self._rotation

    @rotation.setter
    def rotation(self, degrees: int) -> None:
        if not isinstance(degrees, int) or degrees % 90:
            raise ValueError("a page turns by a multiple of 90 degrees")
        self._rotation = degrees % 360
        self._rotated = True

    def rotate(self, degrees: int) -> None:
        """Turn the page clockwise by a multiple of 90 degrees (negative turns it back)."""
        if not isinstance(degrees, int) or degrees % 90:
            raise ValueError("pages turn by multiples of 90 degrees")
        self._rotation = (self._rotation + degrees) % 360
        self._rotated = True

    def _area(self) -> tuple[float, float, float, float]:
        return self.box

    def _changed(self) -> bool:
        return bool(self._rotated or self._boxes or self.links or self.annotations or self.fields or self._flatten
                    or self._signature or self.content.data or self.under.content.data or self._redactions
                    or self._on_open or self._on_close)

    def redact(self, x: float, y: float, width: float, height: float,
               fill: Paint | None = (0, 0, 0)) -> None:
        """Remove what lies in a rectangle of the page, and paint over it with
        ``fill`` (None for nothing). The page's text, images and paths in the
        area are taken out of the file when it is saved, not just covered; see
        :mod:`pdflib.redaction` for how. Annotations in the area are removed;
        a form field there is an error (flatten the form first). The document
        must be saved whole: an incremental save would keep what was removed."""
        values = [float(v) for v in (x, y, width, height)]
        if not all(math.isfinite(v) for v in values):
            raise ValueError("a redaction area needs finite numbers")
        x0, x1 = sorted((values[0], values[0] + values[2]))
        y0, y1 = sorted((values[1], values[1] + values[3]))
        self._redactions.append((x0, y0, x1, y1))
        if fill is not None:
            self.draw_rect(x0, y0, x1 - x0, y1 - y0, stroke=None, fill=fill)


@dataclass
class _Signing:
    signer: Signer | None  # None for a document time stamp
    name: str
    node: _Node | None  # the empty signature field to sign, or None for a new one
    page: EditPage | None  # the page of a new field
    rect: tuple[float, float, float, float]
    reason: str | None
    location: str | None
    contact_info: str | None
    time: datetime
    timestamp: TimestampAuthority | None = None
    certify: Certification | None = None
    lock: FieldLock | None = None


class Editor(Acting, Tagging):
    """Edits an existing document: see the module documentation."""

    def __init__(self, reader: PdfReader) -> None:
        self.reader = reader
        #: Fields set here replace the document's; the others are kept.
        self.info = DocumentInfo()
        self._refs = reader.page_references
        self._pages: dict[int, EditPage] = {}  # those opened, by their index in the file
        self._order: list[EditPage | int] = list(range(len(self._refs)))  # the pages: new ones, or indexes in the file
        self._positions: dict[EditPage | int, int] | None = None  # in _order, found when first needed
        self._fonts: dict[str | TrueTypeFont, str] = {}  # font -> resource name, in order of first use
        self._glyphs: dict[TrueTypeFont, dict[int, str]] = {}  # the glyphs each TrueType font draws
        self._images: dict[int, tuple[str, Image]] = {}  # id(image) -> (resource name, image)
        self._nodes: dict[str, _Node] | None = None  # the form's fields by full name, read when first needed
        self._fills: dict[str, _Fill] = {}  # values set, by field name, in the order first set
        self._filling = _Filling(reader)
        self._flatten = False
        self._field_names: set[str] | None = None
        self._full_names: list[str] = []  # of the file's fields, sorted
        self._signing: _Signing | None = None
        self._highest_reference: int | None = None  # found when first needed
        self._layers: list[Layer] = []
        self._radio_groups: list[list[Layer]] = []
        self._layer_changes: list[tuple[PdfReference, str, bool]] = []  # existing layers' new states, in order
        self._start_actions()
        self._tagged = False
        self._structure = _Element("Document", None)  # holds what is added; not written itself
        self._groups: list[_Element] = []
        self._roles: dict[str, str] = {}
        self._file_roles: dict[str, str] = {}  # those the document has already
        self._validation: list[list[bytes]] = [[], [], []]  # certificates, OCSP responses, CRLs to add to the DSS

    @classmethod
    def open(cls, path: str | os.PathLike[str], password: str = "") -> "Editor":
        return cls(PdfReader(path, password))

    @property
    def page_count(self) -> int:
        return len(self._order)

    def _slot(self, index: int, end: int | None = None) -> int:
        count = len(self._order)
        if not isinstance(index, int) or not 0 <= index < (count if end is None else end):
            raise IndexError(f"page index {index} is out of range for a document of {count} pages")
        return index

    def _position(self, page: EditPage) -> int:
        if self._positions is None:
            self._positions = {slot: i for i, slot in enumerate(self._order)}
        position = self._positions.get(page if page._source is None else page._source)
        if position is None:
            raise ValueError("the page was deleted")
        return position

    def _edited(self) -> list[EditPage]:
        """The new pages and those of the file that were opened, without the deleted ones, in order."""
        pages = (slot if isinstance(slot, EditPage) else self._pages.get(slot) for slot in self._order)
        return [page for page in pages if page is not None]

    def _arranged(self) -> bool:
        """Whether pages were moved, deleted or added."""
        return len(self._order) != len(self._refs) or any(slot != i for i, slot in enumerate(self._order))

    def _reference(self, slot: EditPage | int) -> PdfReference | None:
        """The object of a page in ``_order`` as it is saved, or None if it gets one from the :class:`Arranger`."""
        page = slot if isinstance(slot, EditPage) else self._pages.get(slot)
        return page._ref if page is not None else self._refs[slot]  # type: ignore[index]

    def _share_pages(self, edited: list[EditPage]) -> bool:
        """Whether one of these pages is no object of its own, or is listed by the page tree again: then each
        page becomes an object, so that what is done to one is not done to the others."""
        dicts = self.reader._page_dicts()
        shared = {id(dicts[i]) for i, ref in enumerate(self._refs) if ref is None}
        return any(page._source is not None and id(page._dictionary) in shared for page in edited)

    def insert_page(self, index: int, width: float = PageSize.A4[0], height: float = PageSize.A4[1]) -> EditPage:
        """Add an empty page before the page at ``index``, or after the last page if
        ``index`` is :attr:`page_count`, and return it, to draw on as on any other."""
        self._slot(index, len(self._order) + 1)
        width, height = float(width), float(height)
        if not (0 < width < math.inf and 0 < height < math.inf):
            raise ValueError("a page needs a width and a height above zero")
        dictionary = PdfDictionary({"Type": PdfName("Page"), "MediaBox": [0, 0, width, height],
                                    "Resources": PdfDictionary()})
        page = EditPage(self, None, PdfReference(1), dictionary, (0.0, 0.0, width, height), 0)
        self._order.insert(index, page)
        self._positions = None
        return page

    def insert_pages(self, index: int, reader: PdfReader, pages: Iterable[int] | None = None, *,
                     bookmarks: bool = True, forms: bool = True, tags: bool = True) -> None:
        """Add copies of pages of another document before the page at ``index``, or
        after the last page if ``index`` is :attr:`page_count`: the ``pages`` of
        ``reader``, by zero-based index, or all of them. They can be changed with
        :meth:`page` like the others. ``reader`` can be the editor's own: this
        copies pages, as they are in the file, and the copies share its images and fonts.

        They come with what :meth:`Assembler.add_pages` keeps: links between them,
        the bookmarks that open them, their form fields (one that is called as another
        gets a new name, such as ``name_2``) and, if this document is tagged, their
        structure elements. ``bookmarks``, ``forms`` and ``tags`` say which of these.
        Fields that come with the pages can be filled in when the document is saved
        and opened again."""
        from ._inserter import Insertion

        self._slot(index, len(self._order) + 1)
        listed = reader._walk_pages()
        indexes = list(range(len(listed))) if pages is None else list(pages)
        for i in indexes:
            if not isinstance(i, int) or not 0 <= i < len(listed):
                raise IndexError(f"page index {i!r} is out of range for a document of {len(listed)} pages")
        insertion = Insertion(reader, bookmarks, forms, tags)
        new: list[EditPage | int] = []
        for i in indexes:
            corners, rotation = _measure(reader, listed[i][1])
            page = EditPage(self, None, PdfReference(1), listed[i][1], corners or _DEFAULT_BOX, rotation)
            page._copied = (insertion, i)
            page._measured = corners is not None
            new.append(page)
        self._order[index:index] = new
        self._positions = None

    def move_page(self, index: int, to: int) -> None:
        """Move the page at ``index``, so that it is the page at ``to`` afterwards."""
        self._slot(index)
        self._slot(to)
        self._order.insert(to, self._order.pop(index))
        self._positions = None

    def delete_page(self, index: int) -> None:
        """Delete the page at ``index``, and what belongs to it: its annotations, its
        form fields (a field that is on other pages too stays there), the bookmarks
        and named destinations that open it, and its content in the structure tree.
        Links to it on other pages lead nowhere.

        Saved whole, the document no longer has the page's content, unless other
        pages use it too; an incremental save keeps it in the earlier version of
        the document that stays in the file."""
        slot = self._order[self._slot(index)]
        self._check_deletable(slot)
        del self._order[index]
        self._positions = None

    def select_pages(self, indexes: Iterable[int]) -> None:
        """Keep only the pages at ``indexes``, in that order, and delete the others
        as :meth:`delete_page` does. ``select_pages(reversed(range(n)))`` turns
        the order of a document of ``n`` pages around."""
        chosen = [self._slot(index) for index in indexes]
        if len(set(chosen)) < len(chosen):
            raise ValueError("a page can be selected only once")
        keep = set(chosen)
        for i, slot in enumerate(self._order):
            if i not in keep:
                self._check_deletable(slot)
        self._order = [self._order[i] for i in chosen]
        self._positions = None

    def _check_deletable(self, slot: EditPage | int) -> None:
        page = slot if isinstance(slot, EditPage) else self._pages.get(slot)
        if page is not None and page._signature:
            raise ValueError("the page has the new signature field, so it cannot be deleted")
        if page is not None and self._tagged and page._changed():
            raise ValueError("the page has new tagged content, so it cannot be deleted in the same edit")

    def page(self, index: int) -> EditPage:
        """The page at ``index`` (from zero), to draw on, rotate or add links to."""
        slot = self._order[self._slot(index)]
        if isinstance(slot, EditPage):
            if not slot._measured:
                raise PdfSyntaxError(f"page {index} has an empty media box")
            return slot
        page = self._pages.get(slot)
        if page is None:
            ref = self._refs[slot] or PdfReference(1)  # or the object it gets when saved
            dictionary = self.reader._page_dicts()[slot]
            corners, rotation = _measure(self.reader, dictionary)
            if corners is None:
                raise PdfSyntaxError(f"page {index} has an empty media box")
            page = self._pages[slot] = EditPage(self, slot, ref, dictionary, corners, rotation)
        return page

    @property
    def tagged(self) -> bool:
        """Whether what is added goes in the document's structure tree, as in a
        tagged :class:`~pdflib.Document`: drawing calls make elements, and
        :meth:`Page.mark` and :meth:`group` name them. Off by default. The
        document must be tagged itself; set this before changing pages. New
        elements go after what the tree has of their page."""
        return self._tagged

    @tagged.setter
    def tagged(self, value: bool) -> None:
        if value and not isinstance(self.reader.resolve(self.reader.catalog.get("StructTreeRoot")), PdfDictionary):
            raise ValueError("the document is not tagged: it has no structure tree to add to")
        if any(page._changed() for page in self._edited()):
            raise ValueError("set tagged before changing pages")
        if value and not self._tagged:
            self._file_roles = file_roles(self.reader)
            self._roles = {**self._file_roles, **self._roles}
        self._tagged = bool(value)

    # Used by the drawing methods of Page.
    def _use_font(self, font: StandardFont | TrueTypeFont, text: str, lines: list[TextLine] | None = None) -> str:
        return _use_font(self._fonts, self._glyphs, font, text, lines)

    def _image_resource(self, image: Image) -> str:
        entry = self._images.get(id(image))
        if entry is None:
            entry = self._images[id(image)] = (f"Im{len(self._images) + 1}", image)
        return entry[0]

    # -- form fields ------------------------------------------------------------

    def _fields(self) -> dict[str, _Node]:
        if self._nodes is None:
            self._nodes = {}
            for node in _field_nodes(self.reader):
                self._nodes.setdefault(node.name, node)
        return self._nodes

    def set_field(self, name: str, value: str | bool | Sequence[str], font: TrueTypeFont | None = None) -> None:
        """Fill in the field with the full name ``name`` (as :meth:`PdfReader.fields`
        gives it): text for a text field or a choice; True, False or a state name
        for a check box; the value of a button for a radio group (``"Off"`` for
        none); a sequence of options for a list box, with more than one only if
        the list box takes several. An empty text or sequence chooses none. The
        field gets a new appearance, drawn in the standard font its default
        appearance names (Helvetica if it names another font), or in ``font``,
        which is then embedded and becomes the field's font.

        Raises ValueError if there is no such field or it cannot take the value."""
        node = self._fields().get(name)
        if node is None:
            raise ValueError(f"the document has no field named {name!r}")
        if font is not None and not isinstance(font, TrueTypeFont):
            raise TypeError("font is a TrueTypeFont")
        fill = self._fills[name] = plan_fill(self._filling, node, value, font)
        record_text(self._use_font, fill.font, fill.texts, fill.typed, fill.lines)

    def set_fields(self, data: FormData, font: TrueTypeFont | None = None) -> list[str]:
        """Fill in the fields that form data has values for, as :meth:`set_field`
        does; those it lists without a value stay as they are. Fields that show text are
        drawn in ``font`` if given.

        Returns the names of those that could not be set: the document has no such
        field, or it cannot take the value."""
        failed = []
        for name, value in data.values.items():
            values = _values(value)
            if not values:
                continue
            node = self._fields().get(name)
            shows_text = node is not None and node.kind(self.reader) not in ("checkbox", "radio")
            try:
                self.set_field(name, values[0] if len(values) == 1 else values, font if shows_text else None)
            except ValueError:
                failed.append(name)
        return failed

    def add_layer(self, name: str, visible: bool = True, *, printable: bool | None = None, locked: bool = False,
                  parent: Layer | None = None) -> Layer:
        """Add a layer to the document, after any it has; draw in it with
        :meth:`EditPage.layer`. The arguments are as for :meth:`Document.add_layer`
        (``parent`` is a layer added here). A file older than PDF 1.5 is marked 1.5."""
        layer = Layer(self, name, visible, printable, locked, parent)
        self._layers.append(layer)
        return layer

    def add_layer_radio_group(self, layers: Sequence[Layer]) -> None:
        """As :meth:`Document.add_layer_radio_group`, for layers added here."""
        self._radio_groups.append(_layers.check_radio_group(layers, self))

    def set_layer_visible(self, index: int, visible: bool) -> None:
        """Show or hide, when the document opens, the file's layer ``index`` (in the list
        :meth:`PdfReader.layers` gives). Showing a layer of a radio group hides the others in
        it. The default configuration's ON and OFF arrays (8.11.4.3) are changed; a layer's
        print setting, if it has one, still applies when printing."""
        self._layer_changes.append((self._existing_layer(index), "visible", bool(visible)))

    def set_layer_locked(self, index: int, locked: bool) -> None:
        """Stop the user from showing or hiding the file's layer ``index`` (in the list
        :meth:`PdfReader.layers` gives), or let them again (the configuration's Locked array)."""
        self._layer_changes.append((self._existing_layer(index), "locked", bool(locked)))

    def _existing_layer(self, index: int) -> PdfReference:
        if isinstance(index, bool) or not isinstance(index, int):
            raise TypeError("index must be an int")
        refs = _layers.layer_refs(self.reader)
        if not 0 <= index < len(refs):
            raise IndexError(f"the document has {len(refs)} layers; there is no layer {index}")
        ref = refs[index]
        if not isinstance(ref, PdfReference):
            raise ValueError("the layer is a direct object, which the configuration cannot refer to")
        return ref

    def add_validation_data(self, certificates: Sequence[bytes | CertificateInfo] = (),
                            ocsp_responses: Sequence[bytes] = (), crls: Sequence[bytes] = ()) -> None:
        """Add validation data to the document security store (DSS) for long-term
        validation of its signatures (PAdES B-LT): certificates (DER, or as
        :class:`CertificateInfo`), OCSP responses (RFC 6960) and certificate
        revocation lists (RFC 5280), each DER. Each is checked to be what it
        claims (a ValueError if not); what the DSS holds already is kept and not
        added again. Write incrementally to keep the signatures valid; a document
        time stamp after it (:meth:`timestamp`) then protects the data too."""
        from .validation import prepare

        for kept, items in zip(self._validation, prepare(certificates, ocsp_responses, crls)):
            kept.extend(item for item in items if item not in kept)

    def flatten_fields(self) -> None:
        """Draw every form field into its page as it looks now, with the values
        set by :meth:`set_field`, and remove the form: the result can no longer
        be filled in. Widgets that are not seen on the screen (hidden,
        or NoView) are dropped. A field that has no appearance
        in the file is drawn from its value, as :meth:`set_field` would draw it,
        and so are all texts and choices if the form asks viewers for that
        (NeedAppearances), since the file may then show old values.

        Saving then raises ValueError if the standard fonts cannot show such a value."""
        self._flatten = True

    def sign(self, signer: Signer, field: str | None = None, *, page: int = 0,
             rect: tuple[float, float, float, float] | None = None, reason: str | None = None,
             location: str | None = None, contact_info: str | None = None, time: datetime | None = None,
             timestamp: TimestampAuthority | None = None, certify: Certification | None = None,
             lock: FieldLock | None = None) -> None:
        """Sign the document when it is written (12.8). The signature covers the
        whole file as written, so it is the last change: sign once an edit, and
        write incrementally to keep earlier signatures valid.

        ``field`` names an empty signature field of the document to sign, or the
        new field to make (``Signature1``, ``Signature2``... by default) on page
        ``page``. ``rect`` (x, y, width, height) makes the new field visible,
        showing who signed and when; without it the signature is invisible.
        ``time`` is the signing time (now by default; a time without a zone is
        UTC); ``reason``, ``location`` and ``contact_info`` are recorded with it.
        With ``timestamp``, the authority stamps the signature as it is made
        (PAdES B-T): the token proves the signature existed at that time.

        ``certify`` makes it a certification signature (12.8.2.2), which says
        what others may change afterwards: the author's, and so the document's
        first signature.

        ``lock`` names the form fields that must keep their values from then on
        (12.8.2.4). An empty signature field of the document can name them
        itself; they are then locked without it."""
        if not isinstance(signer, Signer):
            raise TypeError("signer must be a Signer")
        if timestamp is not None and not isinstance(timestamp, TimestampAuthority):
            raise TypeError("timestamp must be a TimestampAuthority")
        if lock is not None and not isinstance(lock, FieldLock):
            raise TypeError("lock must be a FieldLock")
        node = self._fields().get(field) if field is not None else None
        own = read_lock(self.reader, self.reader.resolve(node.dictionary.get("Lock"))) if node is not None else None
        if own is not None and lock is not None:
            raise ValueError(f"the field {field!r} says itself which fields it locks: give no lock")
        if certify is not None:
            certify = Certification(certify)
            if any(node.kind(self.reader) == "signature" and node.inherited.get("V") is not None
                   for node in self._fields().values()):
                raise ValueError("a certification signature must be the document's first signature")
        self._new_signature(signer, field, page, rect, reason, location, contact_info, time, timestamp)
        assert self._signing is not None
        self._signing.certify = certify
        self._signing.lock = lock or own

    def timestamp(self, authority: TimestampAuthority, field: str | None = None) -> None:
        """Add a document time stamp when the document is written (ISO 32000-2,
        12.8.5; PAdES B-LTA): the authority's token covers the whole file, as a
        signature would, and proves it existed at that time. Like a signature,
        it is the last change of an edit. ``field`` names an empty signature
        field to use, or the new, invisible field to make (``Timestamp1``... by
        default)."""
        if not isinstance(authority, TimestampAuthority):
            raise TypeError("authority must be a TimestampAuthority")
        self._new_signature(None, field, 0, None, None, None, None, None, authority)

    def _new_signature(self, signer: Signer | None, field: str | None, page: int,
                       rect: tuple[float, float, float, float] | None, reason: str | None, location: str | None,
                       contact_info: str | None, time: datetime | None,
                       timestamp: TimestampAuthority | None) -> None:
        if self._signing is not None:
            raise ValueError("a document is signed once an edit: save it, then sign it again")
        if time is None:
            time = datetime.now(timezone.utc).replace(microsecond=0)
        elif time.tzinfo is None:
            time = time.replace(tzinfo=timezone.utc)
        node = self._fields().get(field) if field is not None else None
        if node is not None:
            if node.kind(self.reader) != "signature":
                raise ValueError(f"the field {field!r} is not a signature field")
            if node.inherited.get("V") is not None:
                raise ValueError(f"the field {field!r} is already signed")
            if rect is not None:
                raise ValueError("an existing field keeps its place: give no rect")
            if node.ref is None or not node.widgets:
                raise PdfUnsupportedError("the signature field is not an indirect object with a widget")
            self._signing = _Signing(signer, node.name, node, None, (0.0, 0.0, 0.0, 0.0), reason, location,
                                     contact_info, time, timestamp)
            return
        if field is None:
            number = 1
            while True:
                field = f"{'Signature' if signer is not None else 'Timestamp'}{number}"
                try:
                    self._claim_field_name(field)
                    break
                except ValueError:
                    number += 1
        else:
            _check_name(field)
            self._claim_field_name(field)
        box = _box(*rect) if rect is not None else (0.0, 0.0, 0.0, 0.0)
        target = self.page(page)
        if rect is not None and target._signature_place is None:
            target._signature_place = place(target, "Form")
        target._signature = True
        self._signing = _Signing(signer, field, None, target, box, reason, location, contact_info, time, timestamp)

    def _claim_field_name(self, name: str) -> None:
        if self._field_names is None:
            self._field_names = set(self._fields())
            self._full_names = sorted(self._field_names)
        # Taken too: the name of a field that others are in, which their full names start with.
        at = bisect_left(self._full_names, name + ".")
        if name in self._field_names or at < len(self._full_names) and self._full_names[at].startswith(name + "."):
            raise ValueError(f"the document already has a field named {name!r}")
        self._field_names.add(name)

    def _check_page(self, page: Page) -> None:
        if not isinstance(page, EditPage) or page.document is not self:
            raise ValueError("the page belongs to another document")

    # -- the changes ------------------------------------------------------------

    def _changes(self, start: int) -> tuple[dict[int, tuple[PdfReference, PdfObject]], list[PdfObject], PdfObject | None]:
        """The objects to write: replaced objects (by number), new objects (numbered
        from ``start``, in this order: new pages, what inserted pages use, fonts, images, layers, the appearances of
        filled fields, then for each changed page its forms, content, links,
        annotations and new fields, then the information dictionary), and the
        trailer's Info entry."""
        new: list[PdfObject] = []

        def add(obj: object) -> PdfReference:
            new.append(to_pdf(obj))
            return PdfReference(start + len(new) - 1)

        def reserve() -> PdfReference:
            new.append(NULL)
            return PdfReference(start + len(new) - 1)

        def set_new(ref: PdfReference, obj: object) -> None:
            new[ref.number - start] = to_pdf(obj)

        reader = self.reader
        replaced: dict[int, tuple[PdfReference, PdfObject]] = {}
        edited = self._edited()
        for page in edited:
            if page._source is None:
                page._ref = reserve()

        def put(ref: PdfReference, obj: PdfObject) -> None:
            if ref.number >= start:
                set_new(ref, obj)
            else:
                replaced[ref.number] = (ref, obj)

        def current(obj: PdfObject | None) -> PdfObject:
            """An object as this edit leaves it."""
            if isinstance(obj, PdfReference):
                if obj.number >= start:
                    return new[obj.number - start] if obj.number - start < len(new) else NULL
                if obj.number in replaced:
                    return replaced[obj.number][1]
            return reader.resolve(obj)

        signing = self._signing
        copied = [(i, page._ref, *page._copied) for i, page in enumerate(self._order)
                  if isinstance(page, EditPage) and page._copied is not None]
        if copied and any(p._redactions for p in edited):
            raise ValueError("pages cannot be inserted and redacted in one edit: save, then redact")
        if self._flatten and any(p._redactions for p in edited):
            raise ValueError("a document cannot be flattened and redacted in one edit: flatten, save, then redact")
        if self._flatten and signing is not None:
            raise ValueError("a document cannot be flattened and signed in one edit: flatten, save, then sign")
        signature_widget: PdfReference | None = None
        signature_key: int | None = None  # in the parent tree
        if self._flatten:
            if any(p.fields for p in edited):
                raise ValueError("fields added in this edit cannot be flattened in it: save, then flatten")
            found: dict[int, tuple[PdfArray, bool]] = {}  # by id: whether an array has widgets, however many share it
            page_dicts = reader._page_dicts()
            for index, slot in enumerate(self._order):
                if isinstance(slot, EditPage):
                    continue
                annots = reader.resolve(page_dicts[slot].get("Annots"))
                if not isinstance(annots, PdfArray):
                    continue
                if id(annots) not in found:
                    found[id(annots)] = (annots, any(
                        isinstance(d, PdfDictionary) and d.get("Subtype") == PdfName("Widget")
                        for d in (reader.resolve(a) for a in annots)))
                if found[id(annots)][1]:
                    self.page(index)._flatten = True
            edited = self._edited()
        for page in edited:
            if page._source is not None and self._refs[page._source] is None:
                page._ref = reserve()
        inserter = self._insert(copied, reserve, set_new, add, current) if copied else None
        pages = [page for page in edited if page._source is None or page._changed() or self._refs[page._source] is None]
        font_refs = {key: _write_font(add, key, self._glyphs) for key in self._fonts
                     if pages or any(f.font is key for f in self._fills.values())}
        image_refs: dict[int, PdfReference] = {}
        for _, image in self._images.values():
            if not pages:
                break
            xobject = image.xobject
            if image.smask is not None:
                xobject = PdfStream(xobject.data, PdfDictionary(xobject.dictionary))
                xobject.dictionary["SMask"] = add(image.smask)
            image_refs[id(image)] = add(xobject)
        layer_refs = _layers.write_groups(add, self._layers)

        def page_ref(page: Page) -> PdfReference:
            self._position(page)  # a ValueError if it was deleted
            return page._ref  # type: ignore[attr-defined]

        context = Context(page_ref, lambda layer: layer_refs[id(layer)])
        objects = _Objects(add, reserve, set_new)
        catalog_ref = reader.trailer["Root"]
        catalog = reader.resolve(catalog_ref)
        catalog = catalog if isinstance(catalog, PdfDictionary) else PdfDictionary()
        acro_entry = catalog.get("AcroForm")
        acro = reader.resolve(acro_entry)
        acro = acro if isinstance(acro, PdfDictionary) else None
        dr = reader.resolve(acro.get("DR")) if acro is not None else None
        taken = reader.resolve(dr.get("Font")) if isinstance(dr, PdfDictionary) else None
        spaces = Spaces(add)
        field_fonts = _FieldFonts(add, font_refs, dict(taken) if isinstance(taken, PdfDictionary) else None)
        inserted_form = inserter.form if inserter is not None else None
        if inserted_form is not None and "DR" in inserted_form:
            field_fonts.reserve(inserted_form["DR"]["Font"])  # type: ignore[index]
        apply_fills(reader, list(self._fills.values()), add, replaced, field_fonts)
        structure = None
        if self._tagged:
            inserted = inserter.tags if inserter is not None else None
            structure = StructureEdit(self, self._file_roles,
                                      inserted.next_key if inserted is not None else next_key(reader))
        if structure is not None:
            for page in pages:
                for layer in (page.under, page):
                    if layer._next_mcid:
                        structure.key(layer)
        keys = structure.keys if structure is not None else None
        form_fields: list[PdfReference] = []
        redactors: dict[int, Traces] = {}  # of the redacted pages, by object number
        removed: set[int] = set()  # the annotations removed from them
        copies = _Copies()
        looks = FieldLooks(reader, add)
        filled = {ref.number for fill in self._fills.values() for ref, _ in fill.node.widgets if ref is not None}
        for page in pages:
            d = PdfDictionary(page._dictionary if page._copied is None else current(page._ref))  # type: ignore[arg-type]
            if page._source is not None and self._refs[page._source] is None:
                copies.count(page._dictionary)
                d.pop("StructParents", None)  # see Arranger
            existing = current(d.get("Annots")) if page._copied is not None else reader.resolve(d.get("Annots"))
            if isinstance(existing, PdfArray):
                copies.count(existing, len(existing) * _FLATTENED if page._flatten else 0)
            annots = list(existing) if isinstance(existing, PdfArray) else []
            draws: list[tuple[PdfReference, list[float]]] = []
            if page._flatten:
                annots, draws = flatten_page(current, annots, add, looks, filled if page._copied is None else None)
            if page._redactions:
                annots = self._redact(page, d, annots, add, current, copies.count, redactors, removed)
            layers = [(layer, prefix) for layer, prefix in ((page.under, "Under"), (page, "Over"))
                      if layer.content.data]
            if layers or draws:
                resources = _inherited(reader, d, "Resources") if page._copied is None else current(d["Resources"])
                resources = resources if isinstance(resources, PdfDictionary) else PdfDictionary()
                xobjects = current(resources.get("XObject"))
                xobjects = xobjects if isinstance(xobjects, PdfDictionary) else PdfDictionary()
                copies.count(resources)
                copies.count(xobjects)
                resources = PdfDictionary(resources)
                xobjects = PdfDictionary(xobjects)
                names = {}
                for layer, prefix in layers:
                    own = PdfDictionary()
                    if layer.fonts:
                        own["Font"] = PdfDictionary({r: font_refs[n] for r, n in layer.fonts.items()})
                    if layer.images:
                        own["XObject"] = PdfDictionary({r: image_refs[id(i)] for r, i in layer.images.items()})
                    if layer.ext_gstates or layer.blend_modes or layer.soft_masks:
                        own["ExtGState"] = ext_gstates(layer.ext_gstates, layer.blend_modes, layer.soft_masks, spaces)
                    if layer.shadings:
                        own["Shading"] = shadings(layer.shadings, spaces)
                    if layer.patterns:
                        own["Pattern"] = patterns(layer.patterns, spaces)
                    if layer.color_spaces:
                        own["ColorSpace"] = spaces.resources(layer.color_spaces)
                    if layer.properties:
                        own["Properties"] = _layers.properties_resources(layer.properties, layer_refs)
                    form_dict = PdfDictionary({
                        "Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                        "BBox": list(page.box), "Resources": own})
                    if structure is not None and id(layer) in structure.parent_keys:
                        form_dict["StructParents"] = structure.parent_keys[id(layer)]
                    form = add(PdfStream(layer.content.data, form_dict))
                    if structure is not None:
                        structure.streams[id(layer)] = form
                    number = 1
                    while f"{prefix}{number}" in xobjects:
                        number += 1
                    names[prefix] = f"{prefix}{number}"
                    xobjects[names[prefix]] = form
                flattened = bytearray()
                number = 1
                for form, cm in draws:
                    while f"Fl{number}" in xobjects:
                        number += 1
                    xobjects[f"Fl{number}"] = form
                    flattened += b"q " + b" ".join(_num(v) for v in cm) + b" cm /Fl%d Do Q\n" % number
                resources["XObject"] = xobjects
                d["Resources"] = resources
                before = b"q /%s Do Q\nq\n" % names["Under"].encode() if "Under" in names else b"q\n"
                after = b"\nQ\n" + bytes(flattened) + (b"q /%s Do Q\n" % names["Over"].encode() if "Over" in names else b"")
                contents = d.get("Contents")
                resolved = current(contents)
                if isinstance(resolved, PdfArray):
                    copies.count(resolved)
                    items = list(resolved)
                elif isinstance(resolved, PdfStream):
                    # Content streams are indirect objects (7.7.3.3); a direct one becomes one.
                    items = [contents if isinstance(contents, PdfReference) else add(resolved)]
                else:
                    items = []
                d["Contents"] = [add(PdfStream(before)), *items, add(PdfStream(after))]
            if page._rotated:
                d["Rotate"] = page.rotation
            page._put_boxes(d)
            events = page_events(page, context)
            if events:
                old = current(d.get("AA"))
                d["AA"] = PdfDictionary({**(old if isinstance(old, PdfDictionary) else {}), **events})
            if page.links or page.annotations or page.fields or page._flatten or page._signature or page._redactions:
                for rect, action, target, top, contents, layer, position in page.links:
                    annot: dict = {"Type": PdfName("Annot"), "Subtype": PdfName("Link"), "Rect": list(rect),
                                   "Border": [0, 0, 0]}
                    if action is not None:
                        annot["A"] = action._dictionary(context)
                    else:
                        annot["Dest"] = _destination(page_ref(target), top)
                    if contents is not None:
                        annot["Contents"] = PdfString.text(contents)
                    if layer is not None:
                        annot["OC"] = layer_refs[id(layer)]
                    annots.append(keys.write(position, annot, add) if keys is not None else add(annot))
                annots.extend(write_annotations(add, page.annotations, layer_refs, font_refs, keys))
                if page.fields:
                    refs, widgets = write_fields(objects, page.fields, page._ref, field_fonts, layer_refs, keys)
                    form_fields.extend(refs)
                    annots.extend(widgets)
                if page._signature:
                    signature_widget = reserve()  # written last, once the signature dictionary is
                    if keys is not None and page._signature_place is not None:
                        signature_key = keys.take()
                        keys.written[id(page._signature_place)] = (signature_key, signature_widget)
                    form_fields.append(signature_widget)
                    annots.append(signature_widget)
                if annots:
                    d["Annots"] = annots
                    if structure is not None and "Tabs" not in d:
                        d["Tabs"] = PdfName("S")
                elif "Annots" in d:
                    del d["Annots"]
            put(page._ref, d)

        if redactors:
            from .redaction import redact_structure

            redact_structure(reader, redactors, removed, replaced, copies.count)
            for number in removed:  # whatever else refers to them, such as replies
                replaced[number] = (PdfReference(number), NULL)

        # The form: gone when flattened, or with the new fields added.
        if self._flatten and acro_entry is not None:
            changed = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
            del changed["AcroForm"]
            replaced[catalog_ref.number] = (catalog_ref, changed)
        elif form_fields or field_fonts.used or signing is not None or inserted_form is not None:
            if inserted_form is not None:
                form_fields = [*inserted_form["Fields"], *form_fields]  # type: ignore[misc]
            form = form_dictionary(form_fields, field_fonts, acro, current)
            if inserter is not None and inserted_form is not None:
                inserter.join_form(form)
            if signing is not None:
                # SignaturesExist and AppendOnly (12.7.2, Table 219).
                flags = current(form.get("SigFlags"))
                form["SigFlags"] = (flags.value if isinstance(flags, PdfInteger) else 0) | 3
            if isinstance(acro_entry, PdfReference) and acro is not None:
                replaced[acro_entry.number] = (acro_entry, form)
            else:
                changed = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
                changed["AcroForm"] = form
                replaced[catalog_ref.number] = (catalog_ref, changed)

        if self._arranged() or reader._lost_pages or self._share_pages(pages):
            from ._arrange import Arranger

            Arranger(reader, [(None if isinstance(slot, EditPage) else slot, self._reference(slot)) for slot in self._order], current, put, add, copies.count).write()
            if signing is not None and signing.node is not None and current(signing.node.ref) is NULL:
                raise ValueError("the signature field is on a page that was deleted")

        inserted_tags = inserter is not None and inserter.tags is not None and bool(inserter.tags.parts)
        if structure is not None and (self._structure.kids or structure.new_roles()) or inserted_tags:
            edit = TreeEdit(reader, self._file_roles if self._tagged else file_roles(reader), reserve, set_new, add, current,
                            lambda ref, obj: replaced.__setitem__(ref.number, (ref, obj)))
            top: list[tuple[int | None, PdfReference]] = []
            nums: list[object] = []
            key = 0
            if inserter is not None and inserter.tags is not None and inserted_tags:
                top, nums = inserter.write_tags(edit)
                key = inserter.tags.next_key
            if structure is not None:
                both = [(layer, page) for page in edited for layer in (page.under, page)]
                more, parents = structure.write(edit, reserve, set_new, {id(layer): page._ref for layer, page in both},
                                                {id(layer): page.index for layer, page in both})
                top, nums, key = top + more, nums + parents, structure.keys.next
            if inserted_tags:  # in the order of the pages
                top.sort(key=lambda item: len(self._order) if item[0] is None else item[0])
            edit.place(top, {ref.number: i for i, slot in reversed(list(enumerate(self._order)))
                             if (ref := self._reference(slot)) is not None})
            edit.add_parents(nums, key)
            edit.write()
            if inserter is not None and inserted_tags:
                changed = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
                marks = inserter.marks(changed)
                if marks is not None:
                    changed["MarkInfo"] = marks
                    replaced[catalog_ref.number] = (catalog_ref, changed)
        if inserter is not None:
            inserter.write_outline(catalog_ref, put)

        gone = {number for traces in redactors.values() for number in traces.gone}
        if gone:
            from ._originals import Originals

            def set_object(number: int, obj: PdfObject) -> None:
                if number >= start:
                    new[number - start] = obj
                else:
                    replaced[number] = (replaced[number][0] if number in replaced else PdfReference(number), obj)

            Originals(reader, gone, current, set_object, add).drop()

        inserted_layers = inserter.layers() if inserter is not None else None
        if self._layers or self._layer_changes or inserted_layers is not None:
            self._write_layers(layer_refs, inserted_layers, catalog_ref, current, replaced)
        if self._open_action is not None or self._scripts:
            self._write_actions(context, catalog_ref, current, replaced, add)
        if any(self._validation):
            from .validation import write_dss

            write_dss(reader, self._validation, add, current, catalog_ref, replaced)

        info = reader.trailer.get("Info")
        fields = self.info.to_dictionary()
        if fields is not None:
            merged = reader.resolve(info)
            merged = PdfDictionary(merged) if isinstance(merged, PdfDictionary) else PdfDictionary()
            for key, value in fields.items():
                merged[key] = value
            info = add(merged)

        # The signature: its dictionary, then its field or widgets.
        signature: PdfReference | None = None
        if signing is not None:
            if signing.signer is not None:
                signature = add(signature_dictionary(signing.signer, signing.time, signing.reason, signing.location,
                                                     signing.contact_info, signing.timestamp, signing.certify,
                                                     signing.lock, catalog_ref))
                if signing.certify is not None:
                    changed = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
                    perms = current(changed.get("Perms"))
                    changed["Perms"] = perms = PdfDictionary(perms) if isinstance(perms, PdfDictionary) else PdfDictionary()
                    perms["DocMDP"] = signature
                    replaced[catalog_ref.number] = (catalog_ref, changed)
                lines = appearance_lines(signing.signer, signing.time, signing.reason, signing.location)
            else:
                assert signing.timestamp is not None
                signature = add(timestamp_dictionary(signing.timestamp))
                lines = []

            def look(width: float, height: float) -> PdfReference:
                if width <= 0 or height <= 0:
                    return add(_form(b"", 0, 0))
                font = add(StandardFont("Helvetica").to_dictionary())
                return add(_form(appearance(lines, width, height), width, height,
                                 PdfDictionary({"Font": PdfDictionary({"Helv": font})})))

            if signing.node is None:
                assert signature_widget is not None and signing.page is not None
                x1, y1, x2, y2 = signing.rect
                widget_dict: dict[str, object] = {
                    "Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "FT": PdfName("Sig"),
                    "T": PdfString.text(signing.name), "V": signature, "F": 132, "Rect": list(signing.rect),
                    "P": signing.page._ref, "AP": {"N": look(x2 - x1, y2 - y1)}}
                if signing.lock is not None:
                    widget_dict["Lock"] = add(signing.lock._dictionary("SigFieldLock"))  # never direct (Table 232)
                if signature_key is not None:
                    widget_dict["StructParent"] = signature_key
                set_new(signature_widget, widget_dict)
            else:
                node = signing.node
                assert node.ref is not None
                field_dict = PdfDictionary(current(node.ref))  # type: ignore[arg-type]
                field_dict["V"] = signature
                replaced[node.ref.number] = (node.ref, field_dict)
                for widget_ref, widget in node.widgets:
                    rect = _rect_of(reader, widget)
                    if widget_ref is None or rect is None:
                        continue
                    target = field_dict if widget_ref.number == node.ref.number else PdfDictionary(current(widget_ref))  # type: ignore[arg-type]
                    target["AP"] = PdfDictionary({"N": look(rect[2] - rect[0], rect[3] - rect[1])})
                    replaced[widget_ref.number] = (widget_ref, target)
        return replaced, new, info, signature

    def _insert(self, copied: list[tuple[int, PdfReference, "Insertion", int]], reserve: Callable[[], PdfReference],
                set_new: Callable[[PdfReference, object], None], add: Callable[[object], PdfReference],
                current: Callable[[PdfObject | None], PdfObject]) -> "Inserter":
        """Copies the pages of other documents, with their fields."""
        from ._inserter import Inserter, Insertion, Writer

        if self._flatten:  # their fields are only shown, then drawn into the pages like the others
            without: dict[int, Insertion] = {}
            for _, _, old, _ in copied:
                without.setdefault(id(old), Insertion(old.reader, old.bookmarks, False, old.tags, True))
            copied = [(place, ref, without[id(old)], index) for place, ref, old, index in copied]
        kept = {i: slot for i, slot in enumerate(self._order) if isinstance(slot, int)}
        inserter = Inserter(self.reader, copied, kept, Writer(reserve, set_new, add), current)
        names = [field.name for page in self._edited() for field in page.fields]
        if self._signing is not None and self._signing.node is None:
            names.append(self._signing.name)
        inserter.copy_pages(names, lambda: next_key(self.reader))
        if self._flatten:
            for slot in self._order:
                if isinstance(slot, EditPage) and slot._copied is not None:
                    slot._flatten = True
        return inserter

    def _write_layers(self, refs: dict[int, PdfReference], inserted: "_layers.Settings | None", catalog_ref: PdfReference,
                      current: Callable[[PdfObject | None], PdfObject],
                      replaced: dict[int, tuple[PdfReference, PdfObject]]) -> None:
        """Add the new layers and those of inserted pages to the catalog's OCProperties, keeping
        the file's own, and change the states of its own as asked."""
        catalog = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
        entry = catalog.get("OCProperties")
        existing = current(entry)
        properties = PdfDictionary(existing) if isinstance(existing, PdfDictionary) else PdfDictionary()
        added = [refs[id(layer)] for layer in self._layers] + (inserted.groups if inserted is not None else [])
        if added:
            groups = current(properties.get("OCGs"))
            properties["OCGs"] = PdfArray([*(groups if isinstance(groups, PdfArray) else ()), *added])
        config_entry = properties.get("D")
        config = current(config_entry)
        base = config if isinstance(config, PdfDictionary) else None
        if self._layer_changes:
            base = _layers.change_states(base if base is not None else PdfDictionary(), self._layer_changes,
                                         current)
        config = _layers.configuration(self._layers, self._radio_groups, refs, False, base, current)
        if inserted is not None:
            inserted.add_to(config, current)
        if isinstance(config_entry, PdfReference) and isinstance(current(config_entry), PdfDictionary):
            replaced[config_entry.number] = (config_entry, config)
        else:
            properties["D"] = config
        if isinstance(entry, PdfReference) and isinstance(existing, PdfDictionary):
            replaced[entry.number] = (entry, properties)
        else:
            catalog["OCProperties"] = properties
        if self.reader.version < "1.5":
            catalog["Version"] = PdfName("1.5")  # optional content is PDF 1.5 (7.7.2)
        if catalog != current(catalog_ref):
            replaced[catalog_ref.number] = (catalog_ref, catalog)

    def _write_actions(self, context: Context, catalog_ref: PdfReference, current: Callable[[PdfObject | None], PdfObject],
                       replaced: dict[int, tuple[PdfReference, PdfObject]], add: Callable[[object], PdfReference]) -> None:
        """Write the open action into the catalog, and the scripts into the name tree that it has for them."""
        catalog = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
        if self._open_action is not None:
            catalog["OpenAction"] = self._open_action._dictionary(context)
        if self._scripts:
            from ._arrange import tree_pairs

            entry = catalog.get("Names")
            old = current(entry)
            names = PdfDictionary(old) if isinstance(old, PdfDictionary) else PdfDictionary()
            count = itertools.count(1)

            def step() -> None:
                if next(count) > _MAX_SCRIPTS:
                    raise PdfSyntaxError(f"the document has more than {_MAX_SCRIPTS} scripts: too many to add to")

            others: dict[bytes, PdfObject] = {}  # a name is in the tree once: of several, the first counts
            for name, value in tree_pairs(current, names.get("JavaScript"), "Names", step):
                key = current(name)
                if isinstance(key, PdfString):
                    others.setdefault(key.value, value)
            names["JavaScript"] = add({"Names": script_names(self._scripts, others.items())})
            if isinstance(entry, PdfReference) and isinstance(old, PdfDictionary):
                replaced[entry.number] = (entry, names)
            else:
                catalog["Names"] = names
        replaced[catalog_ref.number] = (catalog_ref, catalog)

    def _redact(self, page: EditPage, d: PdfDictionary, annots: list[PdfObject],
                add: Callable[[object], PdfReference], current: Callable[[PdfObject | None], PdfObject],
                copied: Callable[[PdfObject], None], redactors: "dict[int, Traces]", removed: set[int]
                ) -> list[PdfObject]:
        """Rewrite a page's content without what lies in its redaction areas, into ``d``;
        the page's annotations without those in the areas. Notes the page in ``redactors``
        and the annotations taken out in ``removed``."""
        from .redaction import _hits, annotation_boxes, redact_page

        reader = self.reader
        areas = page._redactions
        kept: list[PdfObject] = []
        seen: dict = {}
        for entry in annots:
            annot = current(entry)
            boxes = annotation_boxes(reader, annot, seen) if isinstance(annot, PdfDictionary) else []
            if any(_hits(box, areas) for box in boxes):
                if annot.get("Subtype") == PdfName("Widget"):
                    raise ValueError(f"a form field lies under a redaction area on page {page.index + 1}: "
                                     "flatten the form (flatten_fields), save, then redact")
                if isinstance(entry, PdfReference):
                    removed.add(entry.number)
                continue
            kept.append(entry)
        # Pop-ups go with the annotations they belong to.
        annots = []
        for entry in kept:
            annot = current(entry)
            parent = annot.get("Parent") if isinstance(annot, PdfDictionary) else None
            if isinstance(parent, PdfReference) and parent.number in removed:
                if isinstance(entry, PdfReference):
                    removed.add(entry.number)
                continue
            annots.append(entry)
        resources = _inherited(reader, d, "Resources")
        resources = resources if isinstance(resources, PdfDictionary) else None
        content, changed, redactors[page._ref.number] = redact_page(reader, page_content(reader, d), resources, areas,
                                                                    add, copied, page.box)
        d["Contents"] = add(PdfStream(flate_encode(content), PdfDictionary({"Filter": PdfName("FlateDecode")})))
        if changed is not None:
            d["Resources"] = changed
        elif resources is not None:
            d["Resources"] = resources
        d.pop("Thumb", None)
        d.pop("PieceInfo", None)  # an application's own data, often the page as it was
        d.pop("Metadata", None)  # these describe the page as it was, or hold what it was made from
        d.pop("AF", None)
        return annots

    def _check_permissions(self) -> None:
        """Raises PdfPermissionError if the changes need a permission the document
        does not give (it gives every one to its owner and when not encrypted)."""
        allowed = self.reader.permissions
        pages = self._edited()
        needs = []
        if (self._flatten or self.info.to_dictionary() is not None or self._layers or self._layer_changes
                or any(p._redactions for p in pages)
                or self._open_action or self._scripts
                or any(p._rotated or p._boxes or p.content.data or p.under.content.data or p._on_open or p._on_close
                       for p in pages)):
            needs.append((Permission.MODIFY, "change its content", Permission.MODIFY))
        if self._arranged():
            needs.append((Permission.MODIFY | Permission.ASSEMBLE, "move, delete or add pages", None))
        if any(p.links or p.annotations for p in pages):
            needs.append((Permission.ANNOTATE, "add annotations", Permission.ANNOTATE))
        if any(p.fields for p in pages):
            needs.append((Permission.MODIFY | Permission.ANNOTATE, "add form fields",
                          Permission.MODIFY | Permission.ANNOTATE))
        if self._fills:
            needs.append((Permission.ANNOTATE | Permission.FILL_FORMS, "fill in its form", None))
        if self._signing is not None and self._signing.node is None:
            needs.append((Permission.MODIFY | Permission.ANNOTATE, "add a signature field",
                          Permission.MODIFY | Permission.ANNOTATE))
        elif self._signing is not None:
            needs.append((Permission.ANNOTATE | Permission.FILL_FORMS, "sign it", None))
        if any(self._validation):
            needs.append((Permission.ANNOTATE | Permission.FILL_FORMS, "add validation data", None))
        for bits, what, all_of in needs:
            ok = (allowed & all_of) == all_of if all_of is not None else bool(allowed & bits)
            if not ok:
                raise PdfPermissionError(f"the document's permissions do not allow you to {what}; "
                                         "open it with the owner password")

    def _check_certification(self) -> None:
        """Raises PdfPermissionError if a signature locks a field that was filled in
        (12.8.2.4), or the document is certified and its signature does not allow the
        changes (12.8.2.2): an update would make it invalid."""
        filled = [*self._fills]
        if self._signing is not None and self._signing.node is not None:
            filled.append(self._signing.name)
        if filled:
            for lock in read_locks(self.reader):
                for name in filled:
                    if lock.covers(name):
                        raise PdfPermissionError(f"a signature of the document locks the field {name!r}; "
                                                 "saved whole, the document loses its signatures")
        certified = read_certification(self.reader)
        if certified is None:
            return
        allowed = certified[0]
        pages = self._edited()
        refused = None
        if (self._flatten or self.info.to_dictionary() is not None or self._layers or self._layer_changes
                or self._open_action or self._scripts
                or any(p._rotated or p._boxes or p.content.data or p.under.content.data or p._on_open or p._on_close
                       for p in pages)):
            refused = "change its content"
        elif self._arranged():
            refused = "move, delete or add pages"
        elif any(p.fields for p in pages):
            refused = "add form fields"
        elif any(p.links or p.annotations for p in pages) and allowed < Certification.ANNOTATIONS:
            refused = "add annotations"
        elif self._fills and allowed < Certification.FORM_FILLING:
            refused = "fill in its form"
        elif self._signing is not None and self._signing.signer is not None and allowed < Certification.FORM_FILLING:
            refused = "sign it"
        if refused is not None:
            raise PdfPermissionError(f"the document's certification signature does not allow you to {refused}; "
                                     "saved whole, the document loses its signatures")

    def _seal(self, number: int, generation: int, obj: PdfObject) -> PdfObject:
        """An object as it is written: encrypted with the document's keys, if it is
        encrypted, except for the encryption dictionary itself (7.6.1)."""
        if number == self.reader._encrypt_number and number != 0:
            return obj
        return self._encrypt(number, generation, obj)

    def _encrypt(self, number: int, generation: int, obj: PdfObject) -> PdfObject:
        """An object encrypted as object ``number``, if the document is encrypted."""
        security = self.reader._security
        return obj if security is None else security.encrypt_object(obj, number, generation)

    def _first_new_number(self, incremental: bool) -> int:
        """The number of the first new object: above every object of the file and
        every number its objects refer to, so that a reference to an object that
        does not exist (which means null, 7.3.10) cannot come to mean a new one.
        An update must also stay above the file's Size; a whole file is numbered
        anew, so a hostile Size does not matter to it."""
        if self._highest_reference is None:
            highest = _highest_reference(self.reader)
            self.reader.catalog  # that read all objects, and if one made the reader repair the file it may be gone
            self._highest_reference = highest
        numbers = self.reader.object_numbers
        start = max((numbers[-1] + 1) if numbers else 1, self._highest_reference + 1)
        size = self.reader.trailer.get("Size")
        if incremental and isinstance(size, PdfInteger):
            start = max(start, size.value)
        return start

    # -- writing --------------------------------------------------------------

    def to_bytes(self, incremental: bool = False) -> bytes:
        """The edited document. With ``incremental``, the original file is kept
        byte for byte and the changes are appended to it as an update (7.5.6),
        which keeps earlier versions and signatures intact; otherwise the
        document is written anew, with only the objects it still uses."""
        if not self._order and self._refs:
            raise ValueError("a document needs at least one page")
        edited = self._edited()
        self._check_permissions()
        if incremental and any(p._redactions for p in edited):
            raise ValueError("redaction needs the document saved whole: an incremental save keeps what was removed")
        if incremental:
            self._check_certification()
        for page in edited:
            if page._scopes or page.under._scopes:
                raise ValueError("a scope (opacity, transform, clip or layer) is still open on a page; close it first")
        check_open(self, [layer for page in edited for layer in (page.under, page)])
        start = self._first_new_number(incremental)
        self._refs = self.reader.page_references  # if that repaired the file, a page may have lost its object
        no_room = PdfSyntaxError("the file's object numbers leave no room for new objects")
        if start >= _MAX_OBJECT_NUMBER:
            raise no_room
        replaced, new, info, signature = self._changes(start)
        if start + len(new) >= _MAX_OBJECT_NUMBER:  # with room for an update's cross-reference stream
            raise no_room
        write = self._incremental if incremental else self._whole
        out, offsets = write(start, replaced, new, info)
        if signature is not None:
            signing = self._signing
            assert signing is not None
            if signing.signer is not None:
                finish(out, offsets[signature.number], signing.signer, signing.timestamp)
            else:
                assert signing.timestamp is not None
                finish_timestamp(out, offsets[signature.number], signing.timestamp)
        return bytes(out)

    def save(self, path: str | os.PathLike[str], incremental: bool = False) -> None:
        with open(path, "wb") as f:
            f.write(self.to_bytes(incremental))

    def _trailer(self, size: int, info: PdfObject | None,
                 renumber: Callable[[PdfObject], PdfObject] = lambda obj: obj) -> PdfDictionary:
        trailer = PdfDictionary({"Size": size, "Root": renumber(self.reader.trailer["Root"])})
        if info is not None:
            trailer["Info"] = renumber(info)
        encrypt = self.reader.trailer.get("Encrypt")
        if encrypt is not None:
            trailer["Encrypt"] = renumber(encrypt)
        file_id = self.reader.trailer.get("ID")
        if file_id is not None:
            trailer["ID"] = file_id
        return trailer

    def _whole(self, start: int, replaced: dict[int, tuple[PdfReference, PdfObject]], new: list[PdfObject],
               info: PdfObject | None) -> tuple[bytearray, dict[int, int]]:
        """The document written anew, with only the objects it still uses. They are
        numbered 1, 2, 3... in the order of their numbers in the edit, so the
        cross-reference table has no gaps however sparse the file's numbers were.
        The offsets returned are by those numbers in the edit."""
        reader = self.reader
        objects: dict[int, tuple[bool, PdfObject]] = {}  # number in the edit -> (the encryption dictionary?, object)
        stack: list[PdfObject] = [reader.trailer["Root"]]
        if info is not None:
            stack.append(info)
        if isinstance(reader.trailer.get("Encrypt"), PdfReference):
            stack.append(reader.trailer["Encrypt"])
        while stack:
            obj = stack.pop()
            if isinstance(obj, PdfReference):
                if obj.number in objects:
                    continue
                if obj.number >= start:
                    if obj.number - start >= len(new):
                        continue  # no such object: the reference means null
                    target = new[obj.number - start]
                elif obj.number in replaced:
                    target = replaced[obj.number][1]
                else:
                    target = reader.get(obj)
                if target is NULL:
                    continue  # a reference to nothing means null (7.3.10)
                encryption = obj.number == reader._encrypt_number and obj.number != 0 and obj.number < start
                objects[obj.number] = (encryption, target)
                stack.append(target)
            elif isinstance(obj, PdfDictionary):
                stack.extend(obj.values())
            elif isinstance(obj, PdfArray):
                stack.extend(obj)
            elif isinstance(obj, PdfStream):
                stack.extend(obj.dictionary.values())

        numbers = {old: i + 1 for i, old in enumerate(sorted(objects))}

        def renumber(obj: PdfObject) -> PdfObject:
            if isinstance(obj, PdfReference):
                number = numbers.get(obj.number)
                return PdfReference(number) if number is not None else NULL
            if isinstance(obj, PdfDictionary):
                return PdfDictionary({key: renumber(value) for key, value in obj.items()})
            if isinstance(obj, PdfArray):
                return PdfArray([renumber(item) for item in obj])
            if isinstance(obj, PdfStream):
                return PdfStream(obj.data, renumber(obj.dictionary))
            return obj

        # A damaged header is not worth keeping; the catalog's version still counts.
        version = reader.header_version if re.fullmatch(r"[0-9]\.[0-9]", reader.header_version) else "1.7"
        out = bytearray(b"%PDF-" + version.encode("ascii") + b"\n%\xe2\xe3\xcf\xd3\n")
        size = len(objects) + 1
        offsets: dict[int, int] = {}
        positions = [0] * size
        for old, number in numbers.items():
            encryption, obj = objects[old]
            obj = renumber(obj)
            offsets[old] = positions[number] = len(out)
            _write_object(out, number, 0, obj if encryption else self._encrypt(number, 0, obj))
        xref = len(out)
        out += b"xref\n0 %d\n0000000000 65535 f\r\n" % size
        for number in range(1, size):
            out += b"%010d 00000 n\r\n" % positions[number]
        out += b"trailer\n"
        self._trailer(size, info, renumber).write_to(out)
        out += b"\nstartxref\n%d\n%%%%EOF\n" % xref
        return out, offsets

    def _incremental(self, start: int, replaced: dict[int, tuple[PdfReference, PdfObject]], new: list[PdfObject],
                     info: PdfObject | None) -> tuple[bytearray, dict[int, int]]:
        reader = self.reader
        if reader._startxref is None:
            raise PdfSyntaxError("the file's cross-reference information is damaged, so it cannot be "
                                 "updated in place; save it whole instead")
        out = bytearray(reader.data)
        if not out.endswith(b"\n"):
            out += b"\n"
        entries: list[tuple[int, int, int]] = []  # number, generation, offset
        for number in sorted(replaced):
            ref, obj = replaced[number]
            entries.append((number, ref.generation, len(out)))
            _write_object(out, number, ref.generation, self._seal(number, ref.generation, obj))
        for i, obj in enumerate(new):
            entries.append((start + i, 0, len(out)))
            _write_object(out, start + i, 0, self._seal(start + i, 0, obj))
        old_size = reader.trailer.get("Size")
        size = max(start + len(new), old_size.value if isinstance(old_size, PdfInteger) else 0)
        xref = len(out)
        if reader._xref_is_stream:
            # The update is a cross-reference stream too, which lists itself (7.5.8).
            number = size
            size += 1
            entries.append((number, 0, xref))
            trailer = self._trailer(size, info)
            trailer["Prev"] = reader._startxref
            width = max(1, (xref.bit_length() + 7) // 8)
            data = bytearray()
            for _, generation, offset in entries:
                data += b"\x01" + offset.to_bytes(width, "big") + generation.to_bytes(2, "big")
            stream = PdfStream(bytes(data), PdfDictionary({"Type": PdfName("XRef")}))
            for key, value in trailer.items():
                stream.dictionary[key] = value
            stream.dictionary["Index"] = [v for run in _runs(entries) for v in run]
            stream.dictionary["W"] = [1, width, 2]
            _write_object(out, number, 0, stream)
        else:
            # Object 0 heads the list of free entries (7.5.4); listing it first
            # also keeps readers from guessing that the numbering is shifted.
            out += b"xref\n0 1\n0000000000 65535 f\r\n"
            position = 0
            for first, count in _runs(entries):
                out += b"%d %d\n" % (first, count)
                for _, generation, offset in entries[position:position + count]:
                    out += b"%010d %05d n\r\n" % (offset, generation)
                position += count
            trailer = self._trailer(size, info)
            trailer["Prev"] = reader._startxref
            out += b"trailer\n"
            trailer.write_to(out)
        out += b"\nstartxref\n%d\n%%%%EOF\n" % xref
        return out, {number: offset for number, _, offset in entries}


def _highest_reference(reader: PdfReader) -> int:
    """The highest object number that the objects in use refer to, whether or not
    that object exists (0 if none)."""
    highest = 0
    seen: set[int] = set()
    stack: list[PdfObject] = [reader.trailer]
    while stack:
        obj = stack.pop()
        if isinstance(obj, PdfReference):
            if 1 <= obj.number <= _MAX_OBJECT_NUMBER and obj.number not in seen:
                seen.add(obj.number)
                highest = max(highest, obj.number)
                stack.append(reader.get(obj))
        elif isinstance(obj, PdfDictionary):
            stack.extend(obj.values())
        elif isinstance(obj, PdfArray):
            stack.extend(obj)
        elif isinstance(obj, PdfStream):
            stack.extend(obj.dictionary.values())
    return highest


def _runs(entries: list[tuple[int, int, int]]) -> list[tuple[int, int]]:
    """Runs of consecutive object numbers, as (first, count), for xref subsections."""
    runs: list[tuple[int, int]] = []
    for number, _, _ in entries:
        if runs and runs[-1][0] + runs[-1][1] == number:
            runs[-1] = (runs[-1][0], runs[-1][1] + 1)
        else:
            runs.append((number, 1))
    return runs


def _write_object(out: bytearray, number: int, generation: int, obj: PdfObject) -> None:
    out += b"%d %d obj\n" % (number, generation)
    if isinstance(obj, PdfStream):
        # A copy: writing fills in Length, and the reader's object stays as it was.
        PdfStream(obj.data, PdfDictionary(obj.dictionary)).write_indirect(out)
    else:
        obj.write_to(out)
    out += b"\nendobj\n"
