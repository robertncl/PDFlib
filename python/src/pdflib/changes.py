"""What changed in a document after it was signed (ISO 32000-1, 12.8.2.2 and 12.8.2.4).

A signature stays valid when an incremental update is appended to the file
(7.5.6): it is for the version before the update, which the file still holds.
So a reader that shows the newest version has to find out what the updates
did. Here both versions are opened and compared, object by object, from the
catalog down. What differs is sorted by what it means (a field filled in, an
annotation, other content of a page...) and by whether the signatures allow it.
What the file holds besides, which nothing refers to, is not seen and is no change.
"""

from __future__ import annotations

import enum
from dataclasses import dataclass
from typing import TYPE_CHECKING

from .errors import PdfError, PdfSyntaxError, PdfUnsupportedError
from .forms import _INHERITED, _Node, _field_nodes, _flags, _rect_of
from .navigation import MAX_ENTRIES, _tree_entries
from .objects import (
    NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfStream, PdfString, name_text,
)
from .signatures import Certification, FieldLock, SignatureInfo, read_certification, signature_lock
from .text import _inherited

if TYPE_CHECKING:
    from .reader import PdfReader

_STEPS = 1_000_000  # values compared at most, and so many more for each byte of the file
_STEPS_PER_BYTE = 4
_READ_ONLY = 1  # the field flag (Table 221)
_PAGE_ATTRIBUTES = ("Resources", "MediaBox", "CropBox", "Rotate")  # those that pages inherit (Table 30)
_VALUE = ("RV", "I")  # go with a field's value, besides V
_LOOK = ("AP", "AS", "DA", "M")  # change when a field is filled in


class ChangeKind(enum.Enum):
    """What a change after signing is about."""

    #: Validation data for the signatures (the DSS).
    VALIDATION_DATA = "validation data"
    #: A document time stamp was added.
    TIMESTAMP = "timestamp"
    #: A signature was added, in a new field or an empty one.
    SIGNATURE = "signature"
    #: A form field has another value.
    FIELD_VALUE = "field value"
    #: A form field looks different, with the same value.
    FIELD_APPEARANCE = "field appearance"
    #: A form field was added, removed or changed otherwise; a signed one in any way.
    FIELD = "field"
    #: An annotation was added, changed or removed.
    ANNOTATION = "annotation"
    #: The structure of a tagged document.
    STRUCTURE = "structure"
    #: The title, author and other information on the document, or its version.
    METADATA = "metadata"
    #: What a page shows, or which pages there are.
    PAGE = "page"
    #: Something else of the document, such as its bookmarks, scripts or attachments.
    OTHER = "other"


@dataclass(frozen=True)
class DocumentChange:
    """Something that changed in a document after it was signed."""

    kind: ChangeKind
    #: ``"added"``, ``"changed"`` or ``"removed"``.
    action: str
    #: The full name of the field, the type of the annotation, or the entry of the
    #: document's catalog or trailer, such as ``Outlines``; "" for a page.
    name: str
    #: The index of the page it is on, or None.
    page: int | None
    #: Whether the document's certification and the signature's field lock allow it. Without a
    #: certification, as if it allowed the most that one can: :attr:`Certification.ANNOTATIONS`.
    allowed: bool


class _Graph:
    """Compares values of two versions of a document, with all that they refer to. Each pair of
    objects is compared once; then what refers to a pair that differs, differs as well."""

    def __init__(self, old: "PdfReader", new: "PdfReader") -> None:
        self.old = old
        self.new = new
        #: Objects that are compared by themselves: a reference to one is the same if its number is.
        self.apart: set[int] = set()
        self._pairs: dict[tuple[int, int], int] = {}
        self._above: list[list[int]] = []  # of each comparison, those that it is a part of
        self._differs: list[bool] = []
        self._todo: list[tuple[int, int, int]] = []
        self._left = _STEPS + _STEPS_PER_BYTE * len(new.data)

    def compare(self, old: PdfObject | None, new: PdfObject | None) -> int:
        """Begins a comparison, which :meth:`finish` completes: its number in :attr:`_differs`."""
        node = self._node()
        self._values(node, NULL if old is None else old, NULL if new is None else new)
        return node

    def mark(self) -> int:
        """A comparison that finds a difference."""
        self._differs.append(True)
        self._above.append([])
        return len(self._differs) - 1

    def differs(self, nodes: list[int]) -> bool:
        return any(self._differs[node] for node in nodes)

    def _node(self) -> int:
        self._differs.append(False)
        self._above.append([])
        return len(self._differs) - 1

    def finish(self) -> None:
        while self._todo:
            node, old, new = self._todo.pop()
            a = b = None
            try:
                a = self.old.get(old)
            except PdfError:
                pass
            try:
                b = self.new.get(new)
            except PdfError:
                pass
            if a is not None and b is not None:
                self._values(node, a, b)
            elif a is not None or b is not None or self.old._entries.get(old) != self.new._entries.get(new):
                self._differs[node] = True  # if neither can be read, they are the same if they are in the same place
        stack = [node for node, differs in enumerate(self._differs) if differs]
        while stack:
            for above in self._above[stack.pop()]:
                if not self._differs[above]:
                    self._differs[above] = True
                    stack.append(above)

    def spend(self, steps: int) -> None:
        self._left -= steps
        if self._left < 0:
            raise PdfUnsupportedError("the versions of the document take too long to compare")

    def _values(self, node: int, old: PdfObject, new: PdfObject) -> None:
        stack: list[tuple[PdfObject, PdfObject]] = [(old, new)]
        while stack:
            self.spend(1)
            a, b = stack.pop()
            if isinstance(a, PdfReference) and isinstance(b, PdfReference):
                if a.number == b.number and a.number in self.apart:
                    continue
                key = a.number, b.number
                pair = self._pairs.get(key)
                if pair is None:
                    pair = self._pairs[key] = self._node()
                    self._todo.append((pair, a.number, b.number))
                self._above[pair].append(node)
                continue
            try:
                a = self.old.resolve(a)
                b = self.new.resolve(b)
            except PdfError:
                self._differs[node] = True
                return
            if isinstance(a, PdfStream) and isinstance(b, PdfStream):
                if a.data != b.data:
                    self._differs[node] = True
                    return
                self._entries(stack, a.dictionary, b.dictionary, ("Length",))
            elif isinstance(a, PdfDictionary) and isinstance(b, PdfDictionary):
                self._entries(stack, a, b, ())
            elif isinstance(a, PdfArray) and isinstance(b, PdfArray) and len(a) == len(b):
                self.spend(len(a))
                stack.extend(zip(a, b))
            elif a != b:
                self._differs[node] = True
                return

    def _entries(self, stack: list[tuple[PdfObject, PdfObject]], old: PdfDictionary, new: PdfDictionary,
                 without: tuple[str, ...]) -> None:
        self.spend(len(old) + len(new))
        for key, value in old.items():
            if key not in without:
                stack.append((value, new.get(key, NULL)))
        for key, value in new.items():
            if key not in old and key not in without:
                stack.append((NULL, value))


def _names(d: PdfDictionary) -> set[str]:
    return set(d)


def _items(reader: "PdfReader", obj: PdfObject | None) -> list[PdfObject]:
    """The kids of a structure element, which can be one without an array."""
    value = reader.resolve(obj)
    if isinstance(value, PdfArray):
        return list(value)
    return [] if obj is None or value is NULL else [obj]


class _Form:
    """The fields of a version's form: by object number, or by name those that are no objects."""

    def __init__(self, reader: "PdfReader") -> None:
        self.nodes: dict[int | str, _Node] = {}
        self.numbers: set[int] = set()  # of the fields and their widgets
        for node in _field_nodes(reader):
            self.nodes.setdefault(node.ref.number if node.ref is not None else node.name, node)
            if node.ref is not None:
                self.numbers.add(node.ref.number)
            self.numbers.update(ref.number for ref, _ in node.widgets if ref is not None)


class _Comparison:
    def __init__(self, old: "PdfReader", new: "PdfReader", name: str) -> None:
        self._old = old
        self._new = new
        self._graph = _Graph(old, new)
        certified = read_certification(old)
        self._level = certified[0] if certified is not None else Certification.ANNOTATIONS
        self._filling = self._level >= Certification.FORM_FILLING
        self._lock: FieldLock | None = None
        self._old_form, self._new_form = _Form(old), _Form(new)
        signature = next((value for node in self._old_form.nodes.values() if node.name == name
                          and isinstance(value := node.inherited.get("V"), PdfDictionary)), None)
        if signature is None:
            raise PdfSyntaxError("the signed version of the document does not have the signature")
        self._lock = signature_lock(old, signature)
        self._old_pages, self._new_pages = old._walk_pages(), new._walk_pages()
        # The page that lists each annotation, and the annotations of each page.
        self._old_places: dict[int, int] = {}
        self._new_places: dict[int, int] = {}
        self._old_annotations = self._annotations(old, self._old_pages, self._old_places)
        self._new_annotations = self._annotations(new, self._new_pages, self._new_places)
        # The object numbers of the pages, 0 for those that are no objects.
        self._numbers = [[ref.number if ref is not None else 0 for ref, _ in pages]
                         for pages in (self._old_pages, self._new_pages)]
        # What is compared, in order: the comparisons that it takes, the change it is if one finds a
        # difference, and other comparisons: if one of those does, that says enough.
        self._checks: list[tuple[list[int], DocumentChange, list[int]]] = []

    def run(self) -> list[DocumentChange]:
        graph, old, new = self._graph, self._old, self._new
        graph.apart |= ({ref.number for ref, _ in self._old_pages if ref is not None}
                        & {ref.number for ref, _ in self._new_pages if ref is not None})
        graph.apart |= self._old_form.numbers & self._new_form.numbers
        graph.apart |= self._old_places.keys() & self._new_places.keys()
        for a, b in ((old.trailer.get("Root"), new.trailer.get("Root")),
                     (old.catalog.get("AcroForm"), new.catalog.get("AcroForm")),
                     (old.catalog.get("StructTreeRoot"), new.catalog.get("StructTreeRoot"))):
            if isinstance(a, PdfReference) and isinstance(b, PdfReference) and a.number == b.number:
                graph.apart.add(a.number)
        elements, parts = self._elements()
        self._compare_pages()
        self._compare_fields()
        self._compare_form()
        self._compare_structure(elements, parts)
        self._compare_document()
        graph.finish()
        return [change for nodes, change, others in self._checks if graph.differs(nodes) and not graph.differs(others)]

    def _check(self, nodes: list[int], kind: ChangeKind, action: str, name: str, page: int | None,
               allowed: bool, unless: list[int] | None = None) -> None:
        self._checks.append((nodes, DocumentChange(kind, action, name, page, allowed), unless or []))

    def _found(self, kind: ChangeKind, action: str, name: str, page: int | None, allowed: bool) -> None:
        self._check([self._graph.mark()], kind, action, name, page, allowed)

    def _entry(self, old: PdfDictionary, new: PdfDictionary, key: str, kind: ChangeKind, page: int | None,
               allowed: bool) -> None:
        """Compares an entry of a dictionary, which is a change by itself."""
        a, b = old.get(key), new.get(key)
        action = "added" if a is None else "removed" if b is None else "changed"
        self._check([self._graph.compare(a, b)], kind, action, key, page, allowed)

    # -- pages and annotations ------------------------------------------------------

    def _annotations(self, reader: "PdfReader", pages: "list[tuple[PdfReference | None, PdfDictionary]]",
                     places: dict[int, int]) -> list[list[PdfObject]]:
        out = []
        for index, (_, page) in enumerate(pages):
            annots = reader.resolve(page.get("Annots"))
            items = list(annots) if isinstance(annots, PdfArray) else []
            self._graph.spend(len(items))
            for item in items:
                if isinstance(item, PdfReference):
                    places.setdefault(item.number, index)
            out.append(items)
        return out

    def _compare_pages(self) -> None:
        graph, old, new = self._graph, self._old, self._new
        numbers = self._numbers
        if numbers[0] != numbers[1]:
            self._found(ChangeKind.PAGE, "changed", "", None, False)
        indexes: dict[int, int] = {}
        for index, number in enumerate(numbers[1]):
            indexes.setdefault(number, index)
        for before, number in enumerate(numbers[0]):
            if number == 0:  # no object of its own: the page in the same place
                after = before if before < len(numbers[1]) and numbers[1][before] == 0 else None
            else:
                after = indexes.get(number)
            if after is None:
                continue
            a, b = self._old_pages[before][1], self._new_pages[after][1]
            nodes = [graph.compare(_inherited(old, a, key), _inherited(new, b, key)) for key in _PAGE_ATTRIBUTES]
            for key in sorted(_names(a) | _names(b)):
                if (key in _PAGE_ATTRIBUTES or key in ("Annots", "Parent", "LastModified")
                        or key == "Tabs" and key not in a):
                    continue  # the editor says Tabs of a tagged page when it adds an annotation
                nodes.append(graph.compare(a.get(key), b.get(key)))
            self._check(nodes, ChangeKind.PAGE, "changed", "", after, False)
            self._entry(a, b, "LastModified", ChangeKind.METADATA, after, self._filling)
            self._compare_annotations(self._old_annotations[before], self._new_annotations[after], after)

    def _compare_annotations(self, old: list[PdfObject], new: list[PdfObject], page: int) -> None:
        """Compares the annotations of a page but for the widgets of fields, which are compared with those."""
        before = {item.number: item for item in old if isinstance(item, PdfReference)}
        after = {item.number: item for item in new if isinstance(item, PdfReference)}
        pairs: list[tuple[PdfObject | None, PdfObject | None]] = [
            (item, after.get(number)) for number, item in before.items() if number not in self._old_form.numbers]
        pairs += [(None, item) for number, item in after.items()
                  if number not in before and number not in self._new_form.numbers]
        direct = [[item for item in items if not isinstance(item, PdfReference)] for items in (old, new)]
        for i in range(max(map(len, direct))):
            pairs.append((direct[0][i] if i < len(direct[0]) else None, direct[1][i] if i < len(direct[1]) else None))
        for a, b in pairs:
            value_a, value_b = self._read(self._old, a), self._read(self._new, b)
            if value_a is None or value_b is None:  # one cannot be read
                nodes = [self._graph.mark()]
            else:
                nodes = [self._graph.compare(value_a, value_b)]
            shown = value_b if isinstance(value_b, PdfDictionary) else value_a
            subtype = shown.get("Subtype") if isinstance(shown, PdfDictionary) else None
            name = name_text(subtype.value) if isinstance(subtype, PdfName) else ""
            widget = name == "Widget"
            self._check(nodes, ChangeKind.FIELD if widget else ChangeKind.ANNOTATION,
                        "added" if a is None else "removed" if b is None else "changed", "" if widget else name, page,
                        not widget and self._level >= Certification.ANNOTATIONS)

    @staticmethod
    def _read(reader: "PdfReader", obj: PdfObject | None) -> PdfObject | None:
        try:
            return reader.resolve(obj)
        except PdfError:
            return None

    # -- the form ---------------------------------------------------------------------

    def _compare_fields(self) -> None:
        old, new = self._old_form.nodes, self._new_form.nodes
        parents: set[tuple[int, int]] = set()
        for key, node in new.items():
            page = next((self._new_places[ref.number] for ref, _ in node.widgets
                         if ref is not None and ref.number in self._new_places), None)
            before = old.get(key)
            if before is not None:
                self._compare_field(before, node, page, parents)
            elif node.inherited.get("FT") == PdfName("Sig") and isinstance(node.inherited.get("V"), PdfDictionary):
                self._signed([self._graph.mark()], node, page, True)
            else:
                self._found(ChangeKind.FIELD, "added", node.name, page, False)
        for key, node in old.items():
            if key not in new:
                self._found(ChangeKind.FIELD, "removed", node.name, None, False)

    def _signed(self, nodes: list[int], node: _Node, page: int | None, allowed: bool) -> None:
        """A signature or time stamp that was added."""
        value = node.inherited["V"]
        assert isinstance(value, PdfDictionary)
        stamp = self._new.resolve(value.get("SubFilter")) == PdfName("ETSI.RFC3161")
        seen = False
        for _, widget in node.widgets:
            rect = _rect_of(self._new, widget)
            seen = seen or rect is not None and rect[0] < rect[2] and rect[1] < rect[3]
        # One that is seen changes the page, which only the level for signatures allows.
        enough = stamp and not seen or self._filling
        self._check(nodes, ChangeKind.TIMESTAMP if stamp else ChangeKind.SIGNATURE, "added", node.name, page,
                    allowed and enough)

    def _compare_field(self, old: _Node, new: _Node, page: int | None, parents: set[tuple[int, int]]) -> None:
        graph = self._graph
        value = [graph.compare(old.inherited.get("V"), new.inherited.get("V"))]
        look = [graph.compare(old.inherited.get("DA"), new.inherited.get("DA"))]
        rest = [graph.compare(old.inherited.get(key), new.inherited.get(key)) for key in ("FT", "Q", "Opt", "MaxLen")]
        flags, now = _flags(old.inherited.get("Ff")), _flags(new.inherited.get("Ff"))
        if old.name != new.name or now not in (flags, flags | _READ_ONLY):
            rest.append(graph.mark())
        pairs = [(old.dictionary, new.dictionary, True)]
        if [ref.number if ref is not None else 0 for ref, _ in old.widgets] != \
                [ref.number if ref is not None else 0 for ref, _ in new.widgets]:
            rest.append(graph.mark())
        for (ref, a), (_, b) in zip(old.widgets, new.widgets):
            if ref is not None and self._place(ref, 0) != self._place(ref, 1):
                rest.append(graph.mark())  # on another page
            if a is not old.dictionary or b is not new.dictionary:
                pairs.append((a, b, False))
        above_a, above_b = self._parent(self._old, old.dictionary), self._parent(self._new, new.dictionary)
        while above_a != above_b or above_a and (above_a, above_b) not in parents:
            if above_a != above_b:
                rest.append(graph.mark())
                break
            parents.add((above_a, above_b))
            a, b = self._old.get(above_a), self._new.get(above_b)
            if not isinstance(a, PdfDictionary) or not isinstance(b, PdfDictionary):
                break
            pairs.append((a, b, True))
            above_a, above_b = self._parent(self._old, a), self._parent(self._new, b)
        for a, b, is_field in pairs:
            for key in sorted(_names(a) | _names(b)):
                if key in ("Kids", "Parent") or is_field and key in _INHERITED:
                    continue
                part = value if key in _VALUE else look if key in _LOOK else rest
                part.append(graph.compare(a.get(key), b.get(key)))
        if isinstance(old.inherited.get("V"), PdfDictionary) and old.inherited.get("FT") == PdfName("Sig"):
            self._check(value + look + rest, ChangeKind.FIELD, "changed", new.name, page, False)
            return
        self._check(rest, ChangeKind.FIELD, "changed", new.name, page, False)
        if now != flags:  # read-only now, as programs make the fields that a signature locks
            self._check([graph.mark()], ChangeKind.FIELD, "changed", new.name, page, self._filling, rest)
        unlocked = self._lock is None or not self._lock.covers(old.name)
        if new.inherited.get("FT") == PdfName("Sig") and isinstance(new.inherited.get("V"), PdfDictionary):
            self._signed(value, new, page, unlocked)
            return
        allowed = unlocked and self._filling
        before, after = (node.inherited.get("V") for node in (old, new))
        empty = (None, NULL)
        self._check(value, ChangeKind.FIELD_VALUE, "added" if before in empty else "removed" if after in empty else
                    "changed", new.name, page, allowed)
        self._check(look, ChangeKind.FIELD_APPEARANCE, "changed", new.name, page, allowed, value)

    def _place(self, ref: PdfReference, version: int) -> tuple[int, int] | None:
        """The page that lists a widget: its object number, or its index if it is no object."""
        index = (self._new_places if version else self._old_places).get(ref.number)
        if index is None:
            return None
        number = self._numbers[version][index]
        return number, 0 if number else index

    @staticmethod
    def _parent(reader: "PdfReader", d: PdfDictionary) -> int:
        """The number of the field that a field is below, or 0."""
        parent = d.get("Parent")
        return parent.number if isinstance(parent, PdfReference) else 0

    def _compare_form(self) -> None:
        """Compares what the form says for all its fields."""
        old, new = (self._dictionary(reader, reader.catalog.get("AcroForm")) for reader in (self._old, self._new))
        nodes = []
        for key in sorted(_names(old) | _names(new)):
            if key in ("Fields", "SigFlags", "NeedAppearances") or key in ("DR", "DA") and key not in old:
                continue
            if key == "DR":  # fonts for the fields that were filled in can be added
                nodes += self._kept(old.get(key), new.get(key), 2)
            else:
                nodes.append(self._graph.compare(old.get(key), new.get(key)))
        self._check(nodes, ChangeKind.OTHER, "changed", "AcroForm", None, False)

    def _kept(self, old: PdfObject | None, new: PdfObject | None, levels: int) -> list[int]:
        """Compares the entries that a dictionary had, and not those that were added: to it, or
        to the dictionaries in it, down to ``levels``."""
        a, b = self._old.resolve(old), self._new.resolve(new)
        if not isinstance(a, PdfDictionary) or not isinstance(b, PdfDictionary):
            return [self._graph.compare(old, new)] if a is not NULL else []
        nodes = []
        for key, value in a.items():
            nodes += self._kept(value, b.get(key), levels - 1) if levels > 1 else \
                [self._graph.compare(value, b.get(key))]
        return nodes

    @staticmethod
    def _dictionary(reader: "PdfReader", obj: PdfObject | None) -> PdfDictionary:
        d = reader.resolve(obj)
        return d if isinstance(d, PdfDictionary) else PdfDictionary()

    # -- the structure of a tagged document ------------------------------------------

    def _elements(self) -> tuple[list[tuple[PdfDictionary, PdfDictionary]], int]:
        """The structure elements of the signed version, each with what it is now, and the number of kids that were
        added; or -1 if some are gone. A reference to an element is the same if its number is."""
        graph, apart = self._graph, self._graph.apart
        old, new = (reader.resolve(reader.catalog.get("StructTreeRoot")) for reader in (self._old, self._new))
        if not isinstance(old, PdfDictionary) or not isinstance(new, PdfDictionary):
            return [], 0
        pairs = [(old, new)]
        done: set[int] = set()
        added = 0
        for a, b in pairs:  # which grows
            before, after = _items(self._old, a.get("K")), _items(self._new, b.get("K"))
            graph.spend(len(before) + len(after) + 1)
            added += len(after) - len(before)
            at = 0
            for kid in before:
                direct = isinstance(kid, PdfDictionary)
                while at < len(after) and not (isinstance(after[at], PdfDictionary) if direct else
                                               _same_kid(kid, after[at])):
                    at += 1
                if at == len(after):
                    return pairs, -1
                if direct:
                    pairs.append((kid, after[at]))  # type: ignore[arg-type]
                elif isinstance(kid, PdfReference) and kid.number not in done:
                    done.add(kid.number)
                    value, other = self._read(self._old, kid), self._read(self._new, kid)
                    if isinstance(value, PdfDictionary) and isinstance(other, PdfDictionary):
                        apart.add(kid.number)
                        pairs.append((value, other))
                    elif value != other:
                        return pairs, -1
                at += 1
        return pairs, added

    def _compare_structure(self, elements: list[tuple[PdfDictionary, PdfDictionary]], added: int) -> None:
        old, new = self._old.catalog, self._new.catalog
        if not elements:  # one of the versions has no structure, or neither has
            self._entry(old, new, "StructTreeRoot", ChangeKind.STRUCTURE, None, False)
            return
        graph = self._graph
        nodes = [graph.mark()] if added < 0 else []
        for i, (a, b) in enumerate(elements):
            for key in sorted(_names(a) | _names(b)):
                if key == "K" or i == 0 and key in ("ParentTree", "ParentTreeNextKey", "RoleMap", "ClassMap", "IDTree"):
                    continue
                nodes.append(graph.compare(a.get(key), b.get(key)))
        a, b = elements[0]
        nodes += self._kept(a.get("RoleMap"), b.get("RoleMap"), 1) + self._kept(a.get("ClassMap"), b.get("ClassMap"), 1)
        for name, entries in (("ParentTree", "Nums"), ("IDTree", "Names")):
            before = _tree_entries(self._old, a.get(name), entries)
            now: dict[int | bytes, PdfObject] = {}
            for key, value in _tree_entries(self._new, b.get(name), entries):
                if isinstance(key, (PdfInteger, PdfString)):
                    now.setdefault(key.value, value)
            graph.spend(len(before) + len(now))
            if len(before) >= MAX_ENTRIES:  # not all were read
                nodes.append(graph.compare(a.get(name), b.get(name)))
            for key, value in before:
                if isinstance(key, (PdfInteger, PdfString)):
                    nodes.append(graph.compare(value, now.get(key.value)))
        self._check(nodes, ChangeKind.STRUCTURE, "changed", "StructTreeRoot", None, False)
        if added > 0:
            self._check([graph.mark()], ChangeKind.STRUCTURE, "added", "StructTreeRoot", None, True, nodes)

    # -- the rest -----------------------------------------------------------------------

    def _compare_document(self) -> None:
        old, new = self._old.catalog, self._new.catalog
        self._entry(old, new, "DSS", ChangeKind.VALIDATION_DATA, None, True)
        for key in ("Extensions", "Version"):  # which the other additions may need
            self._entry(old, new, key, ChangeKind.METADATA, None, True)
        # Programs that fill in a form write when they did.
        self._entry(old, new, "Metadata", ChangeKind.METADATA, None, self._filling)
        self._entry(self._old.trailer, self._new.trailer, "Info", ChangeKind.METADATA, None, self._filling)
        for key in sorted(_names(old) | _names(new)):
            if key not in ("AcroForm", "DSS", "Extensions", "Metadata", "Pages", "StructTreeRoot", "Type", "Version"):
                self._entry(old, new, key, ChangeKind.OTHER, None, False)
        self._entry(self._old.trailer, self._new.trailer, "Encrypt", ChangeKind.OTHER, None, False)


def _same_kid(a: PdfObject, b: PdfObject) -> bool:
    if isinstance(a, PdfReference):
        return isinstance(b, PdfReference) and a.number == b.number
    return not isinstance(b, (PdfArray, PdfStream)) and a == b


def changes_since(reader: "PdfReader", signature: SignatureInfo) -> list[DocumentChange]:
    if not signature.intact:
        raise ValueError("the signature is not for a version of the document: "
                         f"{signature.problem or 'its bytes are not intact'}")
    if signature.covers_document:
        return []
    damaged = "a version of the document is damaged, so the versions cannot be compared"
    old = reader._version_of(signature.signed_length)
    if old.repaired or reader.repaired:
        raise PdfSyntaxError(damaged)
    changes = _Comparison(old, reader, signature.name).run()
    if old.repaired or reader.repaired:  # while it was read
        raise PdfSyntaxError(damaged)
    return changes
