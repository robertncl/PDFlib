"""Page labels (ISO 32000-1:2008, 12.4.2), viewer preferences (12.2), page
layout and mode (7.7.2), and embedded file attachments (7.11.4, 7.9.6; and
ISO 19005-3 for PDF/A-3).

Write them with :class:`pdflib.Document`::

    doc.add_page_label(0, "roman")               # i, ii, iii... from the first page
    doc.add_page_label(4, "decimal", prefix="A-")  # A-1, A-2... from the fifth
    doc.page_layout = "TwoColumnLeft"
    doc.viewer_preferences = ViewerPreferences(display_doc_title=True)
    doc.attach_file("data.csv", b"a,b\\n1,2\\n", mime_type="text/csv")

and read them with :meth:`pdflib.PdfReader.page_labels` and
:meth:`pdflib.PdfReader.attachments`.

Untrusted files: the number and name trees are read at most
:data:`MAX_TREE_DEPTH` levels deep, each node once, and at most
:data:`MAX_ENTRIES` entries in all; a label's number is capped so that
writing it as letters or Roman numerals stays short, and a label's prefix is
cut to :data:`MAX_PREFIX` characters, since it is repeated on every page of its
range. An attachment's data is decoded once, however many file
specifications share it.
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import TYPE_CHECKING

from .objects import (
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReference,
    PdfStream,
    PdfString,
    name_text,
)

if TYPE_CHECKING:
    from .reader import PdfReader

__all__ = ["Attachment", "ViewerPreferences", "LABEL_STYLES", "PAGE_LAYOUTS", "PAGE_MODES", "RELATIONSHIPS"]

MAX_TREE_DEPTH = 32
MAX_ENTRIES = 100_000
#: The longest page label prefix read, in characters (code points).
MAX_PREFIX = 256
# Labels past this number are written in decimal: "Z" repeated a million times is no label.
_MAX_LETTERED = 26 * 100
_MAX_ROMAN = 4999

#: Page label styles (Table 159), by the names this library uses.
LABEL_STYLES = {"decimal": "D", "roman": "r", "ROMAN": "R", "letters": "a", "LETTERS": "A"}
#: Values of the catalog's PageLayout (Table 28).
PAGE_LAYOUTS = ("SinglePage", "OneColumn", "TwoColumnLeft", "TwoColumnRight", "TwoPageLeft", "TwoPageRight")
#: Values of the catalog's PageMode (Table 28).
PAGE_MODES = ("UseNone", "UseOutlines", "UseThumbs", "FullScreen", "UseOC", "UseAttachments")
#: How an attachment relates to the document (ISO 32000-2 Table 43; PDF/A-3 needs one).
RELATIONSHIPS = ("Source", "Data", "Alternative", "Supplement", "Unspecified")


@dataclass
class ViewerPreferences:
    """How a viewer should show the document (12.2, Table 150). Fields left as
    False or None are not written, so the viewer's defaults apply."""

    hide_toolbar: bool = False
    hide_menubar: bool = False
    hide_window_ui: bool = False
    fit_window: bool = False
    center_window: bool = False
    #: Show the information dictionary's title in the window's title bar, not the file name.
    display_doc_title: bool = False
    #: Reading order: ``"L2R"`` or ``"R2L"``.
    direction: str | None = None
    #: ``"None"`` (print at actual size) or ``"AppDefault"``.
    print_scaling: str | None = None
    #: ``"Simplex"``, ``"DuplexFlipShortEdge"`` or ``"DuplexFlipLongEdge"``.
    duplex: str | None = None

    _FLAGS = (("HideToolbar", "hide_toolbar"), ("HideMenubar", "hide_menubar"), ("HideWindowUI", "hide_window_ui"),
              ("FitWindow", "fit_window"), ("CenterWindow", "center_window"),
              ("DisplayDocTitle", "display_doc_title"))
    _CHOICES = (("Direction", "direction", ("L2R", "R2L")), ("PrintScaling", "print_scaling", ("None", "AppDefault")),
                ("Duplex", "duplex", ("Simplex", "DuplexFlipShortEdge", "DuplexFlipLongEdge")))

    def to_dictionary(self) -> PdfDictionary | None:
        d = PdfDictionary()
        for key, attr in self._FLAGS:
            if getattr(self, attr):
                d[key] = True
        for key, attr, allowed in self._CHOICES:
            value = getattr(self, attr)
            if value is not None:
                if value not in allowed:
                    raise ValueError(f"{attr} must be one of {', '.join(allowed)}, not {value!r}")
                d[key] = PdfName(value)
        return d if len(d) else None


@dataclass
class Attachment:
    """A file embedded in a document (7.11.4)."""

    name: str
    data: bytes
    #: The MIME type, such as ``text/csv``, if the file gives one.
    mime_type: str | None = None
    description: str | None = None
    #: How it relates to the document (``AFRelationship``), if the file says.
    relationship: str | None = None


class _Label:
    __slots__ = ("page", "style", "prefix", "start")

    def __init__(self, page: int, style: str | None, prefix: str, start: int) -> None:
        if not isinstance(page, int) or page < 0:
            raise ValueError("a page label starts at a zero-based page index")
        if style is not None and style not in LABEL_STYLES:
            raise ValueError(f"style must be None or one of {', '.join(LABEL_STYLES)}, not {style!r}")
        if not isinstance(start, int) or start < 1:
            raise ValueError("a page label's first number must be at least 1")
        if not isinstance(prefix, str):
            raise TypeError("prefix must be a string")
        self.page, self.style, self.prefix, self.start = page, style, prefix, start

    def to_dictionary(self) -> PdfDictionary:
        d = PdfDictionary()
        if self.style is not None:
            d["S"] = PdfName(LABEL_STYLES[self.style])
        if self.prefix:
            d["P"] = PdfString.text(self.prefix)
        if self.start != 1:
            d["St"] = self.start
        return d


class _File:
    __slots__ = ("name", "data", "mime_type", "description", "relationship", "modified")

    def __init__(self, name: str, data: bytes, mime_type: str | None, description: str | None,
                 relationship: str | None, modified: datetime | None) -> None:
        if not isinstance(name, str) or not name:
            raise ValueError("an attachment needs a name")
        if not isinstance(data, (bytes, bytearray)):
            raise TypeError("an attachment's data must be bytes")
        if mime_type is not None and (not mime_type.isascii() or "/" not in mime_type or " " in mime_type):
            raise ValueError(f"not a MIME type: {mime_type!r}")
        if relationship is not None and relationship not in RELATIONSHIPS:
            raise ValueError(f"relationship must be one of {', '.join(RELATIONSHIPS)}, not {relationship!r}")
        self.name, self.data, self.mime_type = name, bytes(data), mime_type
        self.description, self.relationship, self.modified = description, relationship, modified


def check_choice(what: str, value: str | None, allowed: tuple[str, ...]) -> str | None:
    if value is not None and value not in allowed:
        raise ValueError(f"{what} must be None or one of {', '.join(allowed)}, not {value!r}")
    return value


def page_labels_tree(labels: list[_Label]) -> PdfDictionary:
    """The PageLabels number tree (7.9.7): one node with every range, by page."""
    nums: list[PdfObject] = []
    for label in sorted(labels, key=lambda label: label.page):
        nums += [PdfInteger(label.page), label.to_dictionary()]
    return PdfDictionary({"Nums": PdfArray(nums)})


def write_files(add, files: list[_File], pdfa_3: bool) -> tuple[PdfDictionary, list[PdfReference]]:
    """Write each file's stream and file specification, in the order they were
    attached; return the EmbeddedFiles name tree and the file specifications."""
    from .signatures import pdf_date

    specs: list[tuple[bytes, PdfReference]] = []
    for f in files:
        params = PdfDictionary({"Size": len(f.data)})
        if f.modified is not None:
            params["ModDate"] = PdfString(pdf_date(f.modified).encode("ascii"))
        stream = PdfStream(f.data, {"Type": PdfName("EmbeddedFile"),
                                    "Subtype": PdfName(f.mime_type or "application/octet-stream"),
                                    "Params": params})
        stream_ref = add(stream)
        name = PdfString.text(f.name)
        spec = PdfDictionary({"Type": PdfName("Filespec"), "F": name, "UF": name,
                              "EF": {"F": stream_ref, "UF": stream_ref}})
        if f.description:
            spec["Desc"] = PdfString.text(f.description)
        if f.relationship is not None or pdfa_3:
            spec["AFRelationship"] = PdfName(f.relationship or "Unspecified")
        specs.append((name.value, add(spec)))
    names: list[PdfObject] = []
    for key, ref in sorted(specs, key=lambda entry: entry[0]):  # name trees are sorted by key (7.9.6)
        names += [PdfString(key), ref]
    return PdfDictionary({"Names": PdfArray(names)}), [ref for _, ref in specs]


# -- reading ------------------------------------------------------------------


def _tree_entries(reader: "PdfReader", root: PdfObject | None, key: str) -> list[tuple[PdfObject, PdfObject]]:
    """The (key, value) pairs of a name tree (``key`` "Names") or number tree
    ("Nums"), in tree order, each node read once."""
    out: list[tuple[PdfObject, PdfObject]] = []
    stack: list[tuple[PdfObject | None, int]] = [(root, 0)]
    visited: set[int] = set()
    lists: dict[int, PdfArray] = {}  # the arrays read, by id: nodes can share one
    while stack and len(out) < MAX_ENTRIES:
        ref, depth = stack.pop()
        if isinstance(ref, PdfReference):
            if ref.number in visited:
                continue
            visited.add(ref.number)
        node = reader.resolve(ref)
        if not isinstance(node, PdfDictionary):
            continue
        pairs = reader.resolve(node.get(key))
        if isinstance(pairs, PdfArray) and id(pairs) not in lists:
            lists[id(pairs)] = pairs
            for i in range(0, min(len(pairs) - 1, 2 * MAX_ENTRIES), 2):
                out.append((reader.resolve(pairs[i]), pairs[i + 1]))
        kids = reader.resolve(node.get("Kids"))
        if isinstance(kids, PdfArray) and id(kids) not in lists and depth < MAX_TREE_DEPTH:
            lists[id(kids)] = kids
            stack.extend((kid, depth + 1) for kid in reversed(list(kids)))
    return out[:MAX_ENTRIES]


def _roman(number: int) -> str:
    out = []
    for value, letters in ((1000, "m"), (900, "cm"), (500, "d"), (400, "cd"), (100, "c"), (90, "xc"),
                           (50, "l"), (40, "xl"), (10, "x"), (9, "ix"), (5, "v"), (4, "iv"), (1, "i")):
        count, number = divmod(number, value)
        out.append(letters * count)
    return "".join(out)


def format_label(style: str | None, prefix: str, number: int) -> str:
    """A page's label: its range's prefix, then its number in the range's style."""
    if style is None:
        return prefix
    if style in ("roman", "ROMAN") and number <= _MAX_ROMAN:
        text = _roman(number)
    elif style in ("letters", "LETTERS") and number <= _MAX_LETTERED:
        # a to z, then aa to zz, and so on (Table 159).
        text = chr(ord("a") + (number - 1) % 26) * ((number - 1) // 26 + 1)
    else:
        text = str(number)
    return prefix + (text.upper() if style in ("ROMAN", "LETTERS") else text)


def label_ranges(reader: "PdfReader", count: int) -> list[tuple[int, str | None, str, int]]:
    """The document's page label ranges, which cover its ``count`` pages in order:
    each one's first page, style, prefix and first number."""
    ranges: list[tuple[int, str | None, str, int]] = []  # first page, style, prefix, first number
    styles = {code: name for name, code in LABEL_STYLES.items()}
    for key, value in _tree_entries(reader, reader.catalog.get("PageLabels"), "Nums"):
        label = reader.resolve(value)
        if not isinstance(key, PdfInteger) or not 0 <= key.value < count or not isinstance(label, PdfDictionary):
            continue
        style = reader.resolve(label.get("S"))
        prefix = reader.resolve(label.get("P"))
        start = reader.resolve(label.get("St"))
        ranges.append((key.value, styles.get(style.value) if isinstance(style, PdfName) else None,
                       prefix.to_text()[:MAX_PREFIX] if isinstance(prefix, PdfString) else "",
                       start.value if isinstance(start, PdfInteger) and 1 <= start.value <= 2**31 - 1 else 1))
    ranges.sort(key=lambda r: r[0])
    if not ranges or ranges[0][0] != 0:
        ranges.insert(0, (0, "decimal", "", 1))  # pages before any range: numbered from 1
    return ranges


def read_page_labels(reader: "PdfReader") -> list[str]:
    count = len(reader.pages)
    ranges = label_ranges(reader, count)
    labels: list[str] = []
    for i, (first, style, prefix, start) in enumerate(ranges):
        end = ranges[i + 1][0] if i + 1 < len(ranges) else count
        labels.extend(format_label(style, prefix, start + page - first) for page in range(first, end))
    return labels[:count]


def read_attachments(reader: "PdfReader") -> list[Attachment]:
    names = reader.resolve(reader.catalog.get("Names"))
    if not isinstance(names, PdfDictionary):
        return []
    out = []
    decoded: dict[int, tuple[PdfStream, bytes]] = {}  # by id of the stream: file specifications may share one
    for key, value in _tree_entries(reader, names.get("EmbeddedFiles"), "Names"):
        spec = reader.resolve(value)
        if not isinstance(spec, PdfDictionary):
            continue
        files = reader.resolve(spec.get("EF"))
        if not isinstance(files, PdfDictionary):
            continue
        stream = reader.resolve(files.get("UF")) if "UF" in files else reader.resolve(files.get("F"))
        if not isinstance(stream, PdfStream):
            continue
        name = None
        for entry in ("UF", "F"):
            text = reader.resolve(spec.get(entry))
            if isinstance(text, PdfString):
                name = text.to_text()
                break
        if name is None:
            name = key.to_text() if isinstance(key, PdfString) else ""
        subtype = reader.resolve(stream.dictionary.get("Subtype"))
        description = reader.resolve(spec.get("Desc"))
        relationship = reader.resolve(spec.get("AFRelationship"))
        if id(stream) not in decoded:
            decoded[id(stream)] = (stream, reader.decode_stream(stream))
        data = decoded[id(stream)][1]
        out.append(Attachment(name, data,
                              name_text(subtype.value) if isinstance(subtype, PdfName) else None,
                              description.to_text() if isinstance(description, PdfString) else None,
                              name_text(relationship.value) if isinstance(relationship, PdfName) else None))
    return out
