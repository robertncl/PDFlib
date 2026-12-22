"""Reading a tagged document's structure tree (ISO 32000-1, 14.7): its elements,
with their roles, descriptions and content, and the text of each.

:meth:`PdfReader.structure <pdflib.PdfReader.structure>` gives the elements and
:meth:`PdfReader.structure_text <pdflib.PdfReader.structure_text>` an element's text.

Untrusted files: at most :data:`MAX_NODES` nodes are read, :data:`MAX_DEPTH` levels
deep, and each element once, so loops end and a small file cannot make a huge tree.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Union

from .errors import PdfSyntaxError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfStream, PdfString
from .structure import STANDARD_TYPES

if TYPE_CHECKING:
    from .reader import PdfReader
    from .text import TextChunk

__all__ = ["StructureElement", "StructureContent", "StructureObject"]

MAX_NODES = 1_000_000
MAX_DEPTH = 200
_PAGES_KEPT = 64  # pages whose text is remembered for the next element

#: Types whose text runs on in the line around it (14.8.4.4); an item's label and body are read together too.
_INLINE = frozenset(("Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link", "Annot", "Ruby", "RB", "RT",
                     "RP", "Warichu", "WT", "WP", "Lbl", "LBody"))


@dataclass(frozen=True)
class StructureContent:
    """Marked content of an element: the page (a zero-based index, or None if
    no page of the document), its MCID there, and the object number of the form
    XObject it is in (0 for the page itself)."""

    page: int | None
    mcid: int
    form: int = 0


@dataclass(frozen=True)
class StructureObject:
    """An object in an element, such as an annotation: the page it is on
    (or None) and its dictionary."""

    page: int | None
    dictionary: PdfDictionary = field(repr=False)


@dataclass(frozen=True)
class StructureElement:
    """An element of the structure tree (14.7.2).

    ``type`` is its type as the file names it, and ``role`` the standard type
    the role map gives for that (the same if it is standard). ``alt`` is its
    alternate text, ``actual_text`` the text it stands for, ``language`` its
    own language or that of what it is in. ``attributes`` are its attribute
    dictionaries (14.7.5), such as a table header's Scope. ``kids`` are its
    elements, content and objects, in reading order.
    """

    type: str
    role: str
    title: str | None
    alt: str | None
    actual_text: str | None
    language: str | None
    id: str | None
    attributes: tuple[PdfDictionary, ...] = field(repr=False)
    kids: tuple[Union["StructureElement", StructureContent, StructureObject], ...]

    @property
    def children(self) -> list["StructureElement"]:
        """The elements among its kids."""
        return [kid for kid in self.kids if isinstance(kid, StructureElement)]


class _TreeReader:
    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.nodes = 0
        self.seen: set[int] = set()
        self.pages: dict[int, int] = {}
        for index, ref in enumerate(reader.page_references):
            if ref is not None:
                self.pages.setdefault(ref.number, index)
        self.roles: dict[str, str] = {}

    def read(self) -> list[StructureElement]:
        r = self.reader.resolve
        root = r(self.reader.catalog.get("StructTreeRoot"))
        if not isinstance(root, PdfDictionary):
            return []
        role_map = r(root.get("RoleMap"))
        self.role_map = role_map if isinstance(role_map, PdfDictionary) else PdfDictionary()
        kids = self.kids(root.get("K"), None, self.text(self.reader.catalog.get("Lang")), 0)
        return [kid for kid in kids if isinstance(kid, StructureElement)]

    def text(self, obj: PdfObject | None) -> str | None:
        value = self.reader.resolve(obj)
        return value.to_text() if isinstance(value, PdfString) else None

    def role(self, name: str) -> str:
        """The standard type ``name`` stands for (14.7.3), or the last name its chain leads to."""
        found = self.roles.get(name)
        if found is None:
            found = name
            for _ in range(32):
                if found in STANDARD_TYPES:
                    break
                mapped = self.reader.resolve(self.role_map.get(found))
                if not isinstance(mapped, PdfName):
                    break
                found = mapped.value
            self.roles[name] = found
        return found

    def page(self, obj: PdfObject | None, default: int | None) -> int | None:
        return self.pages.get(obj.number) if isinstance(obj, PdfReference) else default

    def count(self) -> bool:
        self.nodes += 1
        return self.nodes <= MAX_NODES

    def kids(self, k: PdfObject | None, page: int | None, language: str | None, depth: int) -> list:
        r = self.reader.resolve
        out: list = []
        value = r(k)
        for item in value if isinstance(value, PdfArray) else [k]:
            if not self.count():
                break
            obj = r(item)
            if isinstance(obj, PdfInteger):
                out.append(StructureContent(page, obj.value))
                continue
            if not isinstance(obj, PdfDictionary):
                continue
            kind = r(obj.get("Type"))
            if kind == PdfName("MCR"):
                mcid = r(obj.get("MCID"))
                stream = obj.get("Stm")
                if isinstance(mcid, PdfInteger):
                    out.append(StructureContent(self.page(obj.get("Pg"), page), mcid.value,
                                                stream.number if isinstance(stream, PdfReference) else 0))
                continue
            if kind == PdfName("OBJR"):
                target = r(obj.get("Obj"))
                if isinstance(target, PdfStream):
                    target = target.dictionary
                if isinstance(target, PdfDictionary):
                    out.append(StructureObject(self.page(obj.get("Pg"), page), target))
                continue
            name = r(obj.get("S"))
            if not isinstance(name, PdfName) or depth >= MAX_DEPTH:
                continue
            if isinstance(item, PdfReference):
                if item.number in self.seen:
                    continue
                self.seen.add(item.number)
            out.append(self.element(obj, name.value, page, language, depth))
        return out

    def element(self, d: PdfDictionary, name: str, page: int | None, language: str | None,
                depth: int) -> StructureElement:
        r = self.reader.resolve
        own = self.text(d.get("Lang"))
        language = own if own is not None else language
        attributes = []
        a = r(d.get("A"))
        for item in a if isinstance(a, PdfArray) else [a]:
            if not self.count():
                break
            value = r(item)
            if isinstance(value, PdfDictionary):
                attributes.append(value)
        return StructureElement(
            type=name, role=self.role(name), title=self.text(d.get("T")), alt=self.text(d.get("Alt")),
            actual_text=self.text(d.get("ActualText")), language=language, id=self.text(d.get("ID")),
            attributes=tuple(attributes),
            kids=tuple(self.kids(d.get("K"), self.page(d.get("Pg"), page), language, depth + 1)))


def read_structure(reader: "PdfReader") -> list[StructureElement]:
    return _TreeReader(reader).read()


class PageTexts:
    """The text of pages by the marked content it is in, remembered for a few
    pages: elements are read one by one, and mostly in page order."""

    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.kept: dict[int, dict[tuple[int, int], list[TextChunk]]] = {}
        self.read = 0

    def get(self, content: StructureContent, limit: int) -> "list[TextChunk]":
        from .text import _extract

        if content.page is None:
            return []
        page = self.kept.get(content.page)
        if page is None:
            self.read += 1
            if self.read > limit:
                raise PdfSyntaxError("the structure tree goes back and forth between pages too often")
            extractor = _extract(self.reader, self.reader._page(content.page))
            page = {}
            for chunk, mark in zip(extractor.chunks, extractor.marks):
                if mark is not None and chunk.text:
                    page.setdefault(mark, []).append(chunk)
            if len(self.kept) >= _PAGES_KEPT:
                del self.kept[next(iter(self.kept))]
            self.kept[content.page] = page
        return page.get((content.form, content.mcid), [])


class _Flow:
    """Text put together in the order of the structure: pieces on a line are
    joined as they stand, with a space where they are apart or the line ends."""

    def __init__(self) -> None:
        self.lines: list[str] = []
        self.parts: list[str] = []
        self.previous: tuple[int, TextChunk] | None = None

    def add(self, page: int, chunk: "TextChunk", text: str) -> None:
        if self.previous is not None and self._apart(page, chunk):
            if not self.parts[-1].endswith(" ") and not text.startswith(" "):
                self.parts.append(" ")
        self.parts.append(text)
        self.previous = (page, chunk)

    def _apart(self, page: int, chunk: "TextChunk") -> bool:
        before_page, before = self.previous  # type: ignore[misc]
        if page != before_page:
            return True
        dx, dy = before.end_x - before.x, before.end_y - before.y
        length = math.sqrt(dx * dx + dy * dy)
        ox, oy = (dx / length, dy / length) if length > 1e-9 else (1.0, 0.0)
        x, y = chunk.x - before.end_x, chunk.y - before.end_y
        size = max(before.size, chunk.size)
        along = ox * x + oy * y
        return abs(ox * y - oy * x) > size * 0.5 or along > before.space_width * 0.5 or along < -size

    def end_line(self, text: str | None = None) -> None:
        for line in ("".join(self.parts).strip(" "), text):
            if line:
                self.lines.append(line)
        self.parts = []
        self.previous = None


class _TextReader:
    def __init__(self, texts: PageTexts, limit: int) -> None:
        self.texts = texts
        self.limit = limit
        self.seen: set[StructureContent] = set()  # marked content is in one place, so its text counts once

    def content(self, content: StructureContent) -> "list[TextChunk]":
        if content in self.seen:
            return []
        self.seen.add(content)
        return self.texts.get(content, self.limit)

    def element(self, element: StructureElement, flow: _Flow) -> None:
        inline = element.role in _INLINE
        if not inline:
            flow.end_line()
        if element.actual_text is not None:
            found = self.within(element)
            if found and inline:
                from .text import TextChunk

                (page, first), (last_page, last) = found[0], found[-1]
                chunk = TextChunk(element.actual_text, first.x, first.y, last.end_x, last.end_y, first.size,
                                  first.space_width)
                flow.add(page, chunk, element.actual_text)
                flow.previous = (last_page, last)
            else:
                flow.end_line(element.actual_text)
        elif element.role == "TR":
            cells = []
            for kid in element.kids:
                cell = _Flow()
                self.kid(kid, cell)
                cell.end_line()
                if not isinstance(kid, StructureObject):
                    cells.append(" ".join(cell.lines))
            flow.end_line("\t".join(cells))
        else:
            for kid in element.kids:
                self.kid(kid, flow)
        if not inline:
            flow.end_line()

    def kid(self, kid: object, flow: _Flow) -> None:
        if isinstance(kid, StructureElement):
            self.element(kid, flow)
        elif isinstance(kid, StructureContent):
            for chunk in self.content(kid):
                flow.add(kid.page, chunk, chunk.text)  # type: ignore[arg-type]

    def within(self, element: StructureElement) -> "list[tuple[int, TextChunk]]":
        """The first and last pieces of text in ``element``, whose content is then used up."""
        out: list = []
        for kid in element.kids:
            if isinstance(kid, StructureElement):
                found = self.within(kid)
            elif isinstance(kid, StructureContent):
                found = [(kid.page, chunk) for chunk in self.content(kid)]
            else:
                continue
            out = [*out, *found]
            out = out[:1] + out[-1:] if len(out) > 1 else out
        return out


def structure_text(texts: PageTexts, element: StructureElement, pages: int) -> str:
    texts.read = 0
    flow = _Flow()
    _TextReader(texts, 2 * pages + 1000).element(element, flow)
    flow.end_line()
    return "\n".join(flow.lines)
