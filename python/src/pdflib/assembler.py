"""Merging and splitting: new documents built from pages of existing ones.

Each page is copied with everything it uses: its content streams, fonts,
images, annotations and the attributes it inherits from the source page tree.
An object shared by several copied pages of one source (a font, an image) is
copied once. Links from a copied page to another copied page are kept; links
to pages left out become null.

Bookmarks (the outline) are kept: each source's entries that open a copied
page, and the entries above them, point to the copies. Form fields are kept
with the pages they are on, and so is the structure tree of a tagged source:
the elements with content on them. The layers that the pages use keep their
settings: whether each is hidden, say. Links by name get the page itself, since
named destinations are not copied; nor are other document-level features, such
as attachments. Pages of an encrypted source are copied decrypted; call
:meth:`Assembler.encrypt` to encrypt the result.
"""

from __future__ import annotations

import os
from typing import Iterable

from ._copier import PageCopier
from ._form_copier import MergedForm
from ._layer_copier import copied_settings
from ._tag_copier import MergedTags
from .document import DocumentInfo, _destination, _write_outline
from .objects import PdfDictionary, PdfName
from .outline import OutlineItem
from .reader import PdfReader
from .security import Permission
from .writer import PdfWriter

__all__ = ["Assembler", "merge", "split"]


class Assembler:
    """Builds a document from pages of other documents.

    Example::

        out = Assembler()
        out.add_pages(PdfReader.open("a.pdf"))            # every page
        out.add_pages(PdfReader.open("b.pdf"), [2, 0])    # third page, then first
        out.save("combined.pdf")
    """

    def __init__(self, version: str = "1.7", compress: bool = False, object_streams: bool = False) -> None:
        PdfWriter(version, object_streams=object_streams)  # validates the version
        self.version = version
        #: Compress streams that have no filter; see :attr:`PdfWriter.compress`.
        self.compress = compress
        #: Use object streams and a cross-reference stream; see :attr:`PdfWriter.object_streams`.
        self.object_streams = object_streams
        self._pages: list[tuple[PdfReader, int, bool]] = []  # with whether to keep its form fields
        # Each add_pages call that keeps bookmarks: (reader, its first page's position, page indexes).
        self._outlines: list[tuple[PdfReader, int, list[int]]] = []
        # Each add_pages call that keeps tags: its first page's position, and that after its last.
        self._tagged: list[tuple[int, int]] = []
        self._encryption: tuple[str, str | None, int] | None = None
        self._split_outline: list[OutlineItem] = []  # bookmarks that split() worked out for this part

    @property
    def page_count(self) -> int:
        return len(self._pages)

    def add_pages(self, reader: PdfReader, pages: Iterable[int] | None = None, bookmarks: bool = True,
                  forms: bool = True, tags: bool = True) -> None:
        """Append pages of ``reader``, by zero-based index (all of them, in
        order, if ``pages`` is None). A page may be added more than once.

        With ``bookmarks``, the reader's bookmarks for these pages are added
        to the result's: those that open one of them, pointing to its first
        copy here, and those above them (which open their first entry's page
        if their own page is left out). A bookmark's view becomes the top of its page at the
        height it gave, or the whole page.

        With ``forms``, the form fields on these pages stay fields, each with
        the widgets it has on them. One at the top of the form that is called
        as a field of another reader's gets a new name: ``name_2``, ``name_3``
        and so on. A signed signature field is shown, but is no field any more:
        its signature is of the source file. Without ``forms``, all of the
        fields are only shown.

        With ``tags``, the structure tree of a tagged reader is kept: its elements with
        content on these pages, and those above them. One that has content on other pages too
        is kept without its title, texts and attached files, a table's summary and user properties,
        as they can say what is there. The elements of each call come after those of the call
        before it. A type, attribute class or ID that another reader has for something else gets a
        new name, as fields do. The result says that it is tagged (``MarkInfo``) if all of its
        pages come with tags."""
        count = len(reader._walk_pages())
        indexes = list(range(count)) if pages is None else list(pages)
        for index in indexes:
            if not isinstance(index, int) or not 0 <= index < count:
                raise IndexError(f"page index {index!r} is out of range for a document of {count} pages")
        if bookmarks and indexes:
            self._outlines.append((reader, len(self._pages), indexes))
        if tags and indexes:
            self._tagged.append((len(self._pages), len(self._pages) + len(indexes)))
        self._pages.extend((reader, index, forms) for index in indexes)

    def encrypt(self, user_password: str = "", owner_password: str | None = None,
                permissions: int = Permission.ALL) -> None:
        """Encrypt the file when it is written, with AES-256; see :meth:`PdfWriter.encrypt`.
        New keys are made each time the file is written."""
        self._encryption = (user_password, owner_password, permissions)

    def to_bytes(self, info: DocumentInfo | None = None) -> bytes:
        """Write the document.

        Objects are numbered in a fixed order: the page tree root, the pages,
        then the form fields that have kids, then each page's objects in the
        order the copy reaches them, then the rest of the form, the structure
        tree, the layers above those of the pages, the catalog and the info
        dictionary.
        """
        if not self._pages:
            raise ValueError("a document needs at least one page")
        writer = PdfWriter(self.version, self.compress, self.object_streams)
        root_pages = writer.reserve()
        targets = [writer.reserve() for _ in self._pages]
        copiers: dict[int, PageCopier] = {}
        sources: dict[int, list[tuple[PdfDictionary, bool]]] = {}  # pages, by the id of their reader
        for (reader, index, forms), target in zip(self._pages, targets):
            if id(reader) not in copiers:
                copiers[id(reader)] = PageCopier(reader, writer)
            ref, page = reader._walk_pages()[index]
            copiers[id(reader)].register_page(ref, target)
            sources.setdefault(id(reader), []).append((page, forms))
        form = MergedForm(writer)
        for key, pages in sources.items():
            if any(forms for _, forms in pages):
                copiers[key].fields = form.add(copiers[key], pages)
        tags = MergedTags(writer)
        for first, end in self._tagged:
            reader = self._pages[first][0]
            entries = []
            for i in range(first, end):
                ref = reader._walk_pages()[self._pages[i][1]][0]
                if ref is not None:
                    entries.append((self._pages[i][1], ref.number, targets[i]))
            tags.add(copiers[id(reader)], entries)
        for (reader, index, _), target in zip(self._pages, targets):
            copiers[id(reader)].copy_page(reader._walk_pages()[index][1], target, root_pages, tags.page_keys.get(target.number))
        writer.set(root_pages, {"Type": PdfName("Pages"), "Kids": targets, "Count": len(targets)})
        catalog_dict: dict = {"Type": PdfName("Catalog"), "Pages": root_pages}
        items = self._outline()
        if items:
            catalog_dict["Outlines"] = _write_outline(
                writer, items, lambda item: None if item.page is None else _destination(targets[item.page], item.top))
            catalog_dict["PageMode"] = PdfName("UseOutlines")
        form_ref = form.write()
        if form_ref is not None:
            catalog_dict["AcroForm"] = form_ref
        catalog_dict.update(tags.write(len(targets)))
        layers = copied_settings(copiers.values())
        if layers is not None:
            catalog_dict["OCProperties"] = layers.properties()
        catalog = writer.add(catalog_dict)
        info_dict = info.to_dictionary() if info is not None else None
        info_ref = writer.add(info_dict) if info_dict is not None else None
        if self._encryption is not None:
            writer.encrypt(*self._encryption)
        return writer.to_bytes(catalog, info_ref)

    def _outline(self) -> list[OutlineItem]:
        """The result's bookmarks: for each add_pages call, its reader's
        bookmarks with their pages renumbered to positions in the result."""
        read: dict[int, list[OutlineItem]] = {}
        out: list[OutlineItem] = list(self._split_outline)
        for reader, first, indexes in self._outlines:
            if id(reader) not in read:
                read[id(reader)] = reader.outline()
            position: dict[int, int] = {}
            for offset, index in enumerate(indexes):
                position.setdefault(index, first + offset)
            out.extend(_renumber(read[id(reader)], position))
        return out

    def save(self, path: str | os.PathLike[str], info: DocumentInfo | None = None) -> None:
        with open(path, "wb") as f:
            f.write(self.to_bytes(info))


def _renumber(items: list[OutlineItem], position: dict[int, int]) -> list[OutlineItem]:
    """Copies of the items that open a page in ``position``, or have such an
    item below them, with pages renumbered (an item whose page is left out
    opens its first child's); done without recursion, so deep
    outlines cannot overflow the stack."""
    # Walk the tree in post-order, building each kept copy once its children are done.
    kept: dict[int, OutlineItem | None] = {}
    stack: list[tuple[OutlineItem, bool]] = [(item, False) for item in reversed(items)]
    while stack:
        item, done = stack.pop()
        if not done:
            stack.append((item, True))
            stack.extend((child, False) for child in reversed(item.children))
            continue
        children = [kept[id(c)] for c in item.children if kept.get(id(c)) is not None]
        page = position.get(item.page) if item.page is not None else None
        if page is not None:
            kept[id(item)] = OutlineItem(item.title, page, item.top, item.open, children)  # type: ignore[arg-type]
        elif children:
            # Its own page is left out: it opens its first entry's page instead (whole page).
            kept[id(item)] = OutlineItem(item.title, children[0].page, None, item.open, children)  # type: ignore[arg-type]
        else:
            kept[id(item)] = None
    return [kept[id(item)] for item in items if kept[id(item)] is not None]  # type: ignore[misc]


def merge(readers: Iterable[PdfReader], info: DocumentInfo | None = None, compress: bool = False,
          object_streams: bool = False) -> bytes:
    """Return one document holding every page of ``readers``, in order."""
    out = Assembler(compress=compress, object_streams=object_streams)
    for reader in readers:
        out.add_pages(reader)
    return out.to_bytes(info)


def split(reader: PdfReader, size: int = 1, compress: bool = False, object_streams: bool = False) -> list[bytes]:
    """Return ``reader``'s pages as documents of ``size`` pages each (the last may have fewer)."""
    if size < 1:
        raise ValueError("size must be at least 1")
    count = len(reader.pages)
    outlines = _split_outline(reader.outline(), count, size)
    parts = []
    for start in range(0, count, size):
        out = Assembler(compress=compress, object_streams=object_streams)
        out.add_pages(reader, range(start, min(start + size, count)), bookmarks=False)
        out._split_outline = outlines[start // size]
        parts.append(out.to_bytes())
    return parts


def _split_outline(items: list[OutlineItem], count: int, size: int) -> list[list[OutlineItem]]:
    """The bookmarks of each part of :func:`split`, as :func:`_renumber` gives them for
    the part's pages, found in one walk of the tree: renumbering the whole tree for
    every part would take time proportional to parts times bookmarks."""
    # In post-order: for each item, its copy in each part that keeps it.
    kept: dict[int, dict[int, OutlineItem]] = {}
    stack: list[tuple[OutlineItem, bool]] = [(item, False) for item in reversed(items)]
    while stack:
        item, done = stack.pop()
        if not done:
            stack.append((item, True))
            stack.extend((child, False) for child in reversed(item.children))
            continue
        children: dict[int, list[OutlineItem]] = {}
        for child in item.children:
            for part, copy in kept[id(child)].items():
                children.setdefault(part, []).append(copy)
        own = item.page // size if item.page is not None and 0 <= item.page < count else None
        copies: dict[int, OutlineItem] = {}
        if own is not None:
            copies[own] = OutlineItem(item.title, item.page - own * size, item.top, item.open,  # type: ignore[operator]
                                      children.get(own, []))
        for part, below in children.items():
            if part != own:
                # Its own page is in another part: here it opens its first entry's page (whole page).
                copies[part] = OutlineItem(item.title, below[0].page, None, item.open, below)
        kept[id(item)] = copies
    parts: list[list[OutlineItem]] = [[] for _ in range(0, count, size)]
    for item in items:
        for part, copy in kept[id(item)].items():
            parts[part].append(copy)
    return parts
