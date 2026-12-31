"""Reading a document's outline, the bookmarks a viewer shows beside the pages
(ISO 32000-1:2008, 12.3.3), and the destinations they open (12.3.2).

Untrusted files: each outline item and name tree node is read at most once, so
a loop in the ``First``/``Next`` links or in a name tree ends the walk rather
than running forever; the outline is read at most :data:`MAX_DEPTH` levels
deep and at most :data:`MAX_ITEMS` items in all.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import TYPE_CHECKING

from .objects import NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfReference, PdfString

if TYPE_CHECKING:
    from .reader import PdfReader

__all__ = ["OutlineItem"]

MAX_DEPTH = 64
MAX_ITEMS = 100_000
_MAX_NAME_TREE_DEPTH = 32


@dataclass
class OutlineItem:
    """An outline item (a bookmark): its title, the page it opens (a zero-based
    index, or None when it opens no page of this document), the top of the view
    on that page in points when the destination gives one, whether its children
    show, and its children."""

    title: str
    page: int | None
    top: float | None = None
    open: bool = False
    children: list["OutlineItem"] = field(default_factory=list)


def _number(obj: PdfObject | None) -> float | None:
    if isinstance(obj, (PdfInteger, PdfReal)):
        return float(obj.value)
    return None


class _OutlineReader:
    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.page_index: dict[int, int] = {}
        for i, ref in enumerate(reader.page_references):
            if ref is not None:
                self.page_index.setdefault(ref.number, i)
        self.seen: set[int] = set()
        self.count = 0
        self._names: dict[bytes, PdfObject] | None = None

    def read(self) -> list[OutlineItem]:
        outlines = self.reader.resolve(self.reader.catalog.get("Outlines"))
        if not isinstance(outlines, PdfDictionary):
            return []
        top: list[OutlineItem] = []
        # Items still to read: (reference or dictionary of the first child, list to add to, depth).
        stack: list[tuple[PdfObject | None, list[OutlineItem], int]] = [(outlines.get("First"), top, 0)]
        while stack:
            node, siblings, depth = stack.pop()
            pending: list[tuple[PdfObject | None, list[OutlineItem], int]] = []
            while node is not None and self.count < MAX_ITEMS:
                if isinstance(node, PdfReference):
                    if node.number in self.seen:
                        break  # a loop
                    self.seen.add(node.number)
                item = self.reader.resolve(node)
                if not isinstance(item, PdfDictionary):
                    break
                self.count += 1
                entry = self._item(item)
                siblings.append(entry)
                if depth + 1 < MAX_DEPTH and item.get("First") is not None:
                    pending.append((item.get("First"), entry.children, depth + 1))
                node = item.get("Next")
            # Read children after their siblings; the order within each list is kept.
            stack.extend(reversed(pending))
        return top

    def _item(self, item: PdfDictionary) -> OutlineItem:
        title = self.reader.resolve(item.get("Title"))
        count = self.reader.resolve(item.get("Count"))
        page, top = self._destination(item)
        return OutlineItem(
            title=title.to_text() if isinstance(title, PdfString) else "",
            page=page,
            top=top,
            open=isinstance(count, PdfInteger) and count.value > 0,
        )

    def _destination(self, item: PdfDictionary) -> tuple[int | None, float | None]:
        dest = self.reader.resolve(item.get("Dest"))
        if dest is None or not isinstance(dest, (PdfArray, PdfName, PdfString)):
            action = self.reader.resolve(item.get("A"))
            if isinstance(action, PdfDictionary) and self.reader.resolve(action.get("S")) == PdfName("GoTo"):
                dest = self.reader.resolve(action.get("D"))
        if isinstance(dest, (PdfName, PdfString)):
            dest = self._named(dest)
        if isinstance(dest, PdfDictionary):  # a named destination may be a dictionary with D (12.3.2.3)
            dest = self.reader.resolve(dest.get("D"))
        if not isinstance(dest, PdfArray) or len(dest) < 2:
            return None, None
        target = dest[0]
        page = self.page_index.get(target.number) if isinstance(target, PdfReference) else None
        kind = self.reader.resolve(dest[1])
        top = None
        if kind == PdfName("XYZ") and len(dest) > 3:
            top = _number(self.reader.resolve(dest[3]))
        elif kind in (PdfName("FitH"), PdfName("FitBH")) and len(dest) > 2:
            top = _number(self.reader.resolve(dest[2]))
        return page, top

    def _named(self, name: PdfName | PdfString) -> PdfObject | None:
        catalog = self.reader.catalog
        if isinstance(name, PdfName):
            # PDF 1.1: the catalog's Dests dictionary.
            dests = self.reader.resolve(catalog.get("Dests"))
            return self.reader.resolve(dests.get(name.value)) if isinstance(dests, PdfDictionary) else None
        if self._names is None:
            self._names = {}
            names = self.reader.resolve(catalog.get("Names"))
            if isinstance(names, PdfDictionary):
                self._read_name_tree(names.get("Dests"))
        return self.reader.resolve(self._names.get(name.value))

    def _read_name_tree(self, root: PdfObject | None) -> None:
        """Collects a name tree's entries (7.9.6) once, so each lookup is quick."""
        assert self._names is not None
        stack = [(root, 0)]
        visited: set[int] = set()
        lists: dict[int, PdfArray] = {}  # the arrays read, by id: nodes can share one
        while stack:
            ref, depth = stack.pop()
            if isinstance(ref, PdfReference):
                if ref.number in visited:
                    continue
                visited.add(ref.number)
            node = self.reader.resolve(ref)
            if not isinstance(node, PdfDictionary):
                continue
            pairs = self.reader.resolve(node.get("Names"))
            if isinstance(pairs, PdfArray) and id(pairs) not in lists:
                lists[id(pairs)] = pairs
                for i in range(0, len(pairs) - 1, 2):
                    key = self.reader.resolve(pairs[i])
                    if isinstance(key, PdfString):
                        self._names.setdefault(key.value, pairs[i + 1])
            kids = self.reader.resolve(node.get("Kids"))
            if isinstance(kids, PdfArray) and id(kids) not in lists and depth < _MAX_NAME_TREE_DEPTH:
                lists[id(kids)] = kids
                stack.extend((kid, depth + 1) for kid in reversed(list(kids)))


def explicit_destination(reader: "PdfReader", dest: PdfObject) -> PdfObject:
    """``dest``, or if it is a name, the array that the name stands for (12.3.2.3): a page and how to show it."""
    name = reader.resolve(dest)
    if not isinstance(name, (PdfName, PdfString)):
        return dest
    if reader._destinations is None:
        reader._destinations = _OutlineReader(reader)
    found = reader._destinations._named(name)
    if isinstance(found, PdfDictionary):
        found = reader.resolve(found.get("D"))
    if not isinstance(found, PdfArray) or len(found) < 2 or not isinstance(found[0], PdfReference):
        return dest
    view = [reader.resolve(found[i]) for i in range(1, min(6, len(found)))]  # at most FitR and its four numbers
    return PdfArray([found[0], *(v if isinstance(v, (PdfInteger, PdfReal)) or isinstance(v, PdfName) and len(v.value) <= 100
                                 else NULL for v in view)])


def read_outline(reader: "PdfReader") -> list[OutlineItem]:
    return _OutlineReader(reader).read()
