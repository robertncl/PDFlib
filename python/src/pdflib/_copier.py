"""Copies pages, with everything they use, from a PdfReader into a PdfWriter.

Internal: the public API is :class:`pdflib.Assembler` and :meth:`pdflib.Editor.insert_pages`,
which has its own writer.

The copy follows references from the page (content streams, resources,
annotations) and gives every object it reaches a new number in the output,
copying each object once. A widget annotation's Parent (its form field) is not
followed: that would pull in the whole AcroForm field tree. Which fields are
copied is for :mod:`pdflib._form_copier` to say, and :mod:`pdflib._tag_copier`
copies the structure tree. It does not follow the page's Parent, nor references
to pages, page tree nodes or the catalog that are not being copied (such as link
targets), which become null; otherwise one page would pull in the whole source
document. Stream lengths are not copied: the writer sets them.

Copying is iterative (a work queue, not recursion), so long chains of
references cannot exhaust the stack.
"""

from __future__ import annotations

from collections import deque
from collections.abc import KeysView
from typing import TYPE_CHECKING

from .objects import (
    NULL,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReal,
    PdfReference,
    PdfStream,
)
from .outline import explicit_destination
from .reader import PdfReader
from .writer import PdfWriter

if TYPE_CHECKING:
    from ._form_copier import FormCopier
    from ._tag_copier import TagCopier
    from .forms import FieldLooks

__all__ = ["PageCopier", "INHERITABLE"]

_SKIPPED_TYPES = (PdfName("Page"), PdfName("Pages"), PdfName("Catalog"), PdfName("StructElem"), PdfName("StructTreeRoot"))
_WIDGET = PdfName("Widget")
_LINK = PdfName("Link")
_GO_TO = PdfName("GoTo")

_KEYS = ("StructParent", "StructParents")  # in the source's parent tree, which is not copied

#: Page attributes a page can inherit from its ancestors in the page tree (7.7.3.4).
INHERITABLE = ("Resources", "MediaBox", "CropBox", "Rotate")

_MAX_INHERIT_DEPTH = 64

# Used when neither a page nor its ancestors give a MediaBox, which the spec requires.
_DEFAULT_MEDIA_BOX = (0, 0, 612, 792)


def _is_short(value: PdfObject) -> bool:
    """Whether every page can have its own copy of a value: it is a number, a reference or a box."""
    items = value if isinstance(value, PdfArray) else [value]
    return len(items) <= 4 and all(item is NULL or isinstance(item, (PdfInteger, PdfReal, PdfReference)) for item in items)


class PageCopier:
    """Copies pages of one reader into one writer, sharing objects between them."""

    def __init__(self, reader: PdfReader, writer: PdfWriter) -> None:
        self.reader = reader
        self.writer = writer
        self._map: dict[int, PdfReference] = {}
        # Resources and long values in a page tree node itself, by id: written as one object for all the
        # pages that inherit them.
        self._shared: dict[int, tuple[PdfObject, PdfReference]] = {}
        self._queue: deque[tuple[int, PdfReference]] = deque()
        #: The form fields to copy, if any.
        self.fields: "FormCopier | None" = None
        #: Draws the widgets that have no appearance, or an outdated one, if they are to be flattened.
        self.looks: "FieldLooks | None" = None
        #: The structure elements to copy, if any.
        self.tags: "TagCopier | None" = None
        #: The keys in the parent tree (14.7.4.4) of forms with marked content and of annotations and
        #: XObjects that are content themselves, by the source's object number.
        self.form_keys: dict[int, int] = {}
        self.object_keys: dict[int, int] = {}
        self.keyed: set[int] = set()  # those of them that are copied
        #: Whether the pages go into the reader's own document: then the copies use the streams and layers it has.
        self.within = False

    def register_page(self, source: PdfReference | None, target: PdfReference) -> None:
        """Say that the source page will be copied to ``target``, so references
        to it (from annotations, say) point to the copy."""
        if source is not None:
            self._map.setdefault(source.number, target)  # a page copied twice: links go to the first copy

    def register_object(self, number: int | None) -> PdfReference:
        """Reserve the copy of an object that the caller writes."""
        ref = self.writer.reserve()
        if number is not None:
            self._map.setdefault(number, ref)
        return ref

    def map_object(self, number: int | None, target: PdfReference) -> None:
        """Say that references to an object go to ``target`` from now on."""
        if number is not None:
            self._map[number] = target

    def copy_of(self, number: int | None) -> PdfReference | None:
        return self._map.get(number) if number is not None else None

    def copied(self) -> KeysView[int]:
        """The numbers of the source's objects that have a copy."""
        return self._map.keys()

    def copy_object(self, obj: PdfObject) -> PdfObject:
        """Copy an object that is no part of a page, with what it uses."""
        copy = self._copy_direct(obj)
        self._drain()
        return copy

    def copy_page(self, page: PdfDictionary, target: PdfReference, parent: PdfReference,
                  parent_key: int | None = None) -> None:
        """Copy ``page`` into the object ``target`` (reserved in the writer), under ``parent``. ``parent_key``
        is its key in the parent tree, if it has tags."""
        merged = PdfDictionary()
        shared: dict[str, PdfObject] = {}
        for key, value in page.items():
            if key != "Parent":
                merged[key] = value
        for key in INHERITABLE:
            if key not in merged:
                inherited = self._inherited(page, key)
                if inherited is not None:
                    (merged if _is_short(inherited) else shared)[key] = inherited
        if "MediaBox" not in merged and "MediaBox" not in shared:
            merged["MediaBox"] = list(_DEFAULT_MEDIA_BOX)
        merged["Type"] = PdfName("Page")
        copy = self._copy_direct(merged)
        assert isinstance(copy, PdfDictionary)
        for key, value in shared.items():
            if id(value) not in self._shared:
                self._shared[id(value)] = (value, self.writer.reserve())
                self.writer.set(self._shared[id(value)][1], self._copy_direct(value))
            copy[key] = self._shared[id(value)][1]
        copy["Parent"] = parent
        if parent_key is not None:
            copy["StructParents"] = parent_key
        self.writer.set(target, copy)
        self._drain()

    def _inherited(self, page: PdfDictionary, key: str) -> PdfObject | None:
        seen: set[int] = set()
        node = page
        for _ in range(_MAX_INHERIT_DEPTH):
            parent_ref = node.get("Parent")
            if not isinstance(parent_ref, PdfReference) or parent_ref.number in seen:
                return None
            seen.add(parent_ref.number)
            parent = self.reader.resolve(parent_ref)
            if not isinstance(parent, PdfDictionary):
                return None
            if key in parent:
                return parent[key]
            node = parent
        return None

    def _copy_reference(self, ref: PdfReference) -> PdfObject:
        mapped = self._map.get(ref.number)
        if mapped is not None:
            return mapped
        target = self.reader.get(ref)
        if target is NULL or self.fields is not None and self.fields.left_out(ref.number):
            return NULL
        if isinstance(target, PdfDictionary) and target.get("Type") in _SKIPPED_TYPES:
            return NULL  # a page that is not being copied, the source page tree or catalog, or the structure tree
        if self.tags is not None and ref.number in self.tags.tree.numbers:
            return NULL  # an element that is not being copied
        if self.within and (isinstance(target, PdfStream) and ref.number not in self.form_keys and (
                ref.number not in self.object_keys) or ref.number in self.reader._layer_tree().groups):
            return ref
        new = self.writer.reserve()
        self._map[ref.number] = new
        self._queue.append((ref.number, new))
        return new

    def _copy_direct(self, obj: PdfObject) -> PdfObject:
        """Copy a direct object; references in it are queued, not followed now."""
        if isinstance(obj, PdfReference):
            return self._copy_reference(obj)
        if isinstance(obj, PdfStream):
            dictionary = PdfDictionary()
            for key, value in obj.dictionary.items():
                if key != "Length" and key not in _KEYS:
                    dictionary[key] = self._copy_direct(value)
            return PdfStream(obj.data, dictionary)
        if isinstance(obj, PdfDictionary):
            copy = PdfDictionary()
            widget = obj.get("Subtype") == _WIDGET
            # Named destinations are not copied, so a link by name gets the page itself.
            named = "Dest" if obj.get("Subtype") == _LINK else "D" if obj.get("S") == _GO_TO else None
            redrawn, look = self.looks.draw(obj) if widget and self.looks is not None else (False, None)
            for key, value in obj.items():
                if widget and key == "Parent" or redrawn and key == "AP" or key in _KEYS:
                    continue  # see the module docstring
                copy[key] = self._copy_direct(explicit_destination(self.reader, value) if key == named else value)
            if look is not None:
                copy["AP"] = PdfDictionary({"N": look})
            return copy
        if isinstance(obj, PdfArray):
            return PdfArray([self._copy_direct(item) for item in obj])
        return obj  # numbers, strings, names, booleans and null are immutable

    def _drain(self) -> None:
        while self._queue:
            number, new = self._queue.popleft()
            field = self.fields.copy(number) if self.fields is not None else None
            copy = field if field is not None else self._copy_direct(self.reader.get(number))
            for keys, name in ((self.form_keys, "StructParents"), (self.object_keys, "StructParent")):
                if number in keys and isinstance(copy, (PdfDictionary, PdfStream)):
                    (copy.dictionary if isinstance(copy, PdfStream) else copy)[name] = PdfInteger(keys[number])
                    self.keyed.add(number)
            self.writer.set(new, copy)
