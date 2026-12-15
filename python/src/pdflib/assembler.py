"""Merging and splitting: new documents built from pages of existing ones.

Each page is copied with everything it uses: its content streams, fonts,
images, annotations and the attributes it inherits from the source page tree.
An object shared by several copied pages of one source (a font, an image) is
copied once. Links from a copied page to another copied page are kept; links
to pages left out become null.

Document-level features (outlines, named destinations, forms, the structure
tree) are not copied. Pages of an encrypted source are copied decrypted; call
:meth:`Assembler.encrypt` to encrypt the result.
"""

from __future__ import annotations

import os
from typing import Iterable

from ._copier import PageCopier
from .document import DocumentInfo
from .objects import PdfDictionary, PdfName, PdfReference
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
        self._pages: list[tuple[PdfReader, int]] = []
        self._encryption: tuple[str, str | None, int] | None = None

    @property
    def page_count(self) -> int:
        return len(self._pages)

    def add_pages(self, reader: PdfReader, pages: Iterable[int] | None = None) -> None:
        """Append pages of ``reader``, by zero-based index (all of them, in
        order, if ``pages`` is None). A page may be added more than once."""
        count = len(reader.pages)
        indexes = list(range(count)) if pages is None else list(pages)
        for index in indexes:
            if not isinstance(index, int) or not 0 <= index < count:
                raise IndexError(f"page index {index!r} is out of range for a document of {count} pages")
        self._pages.extend((reader, index) for index in indexes)

    def encrypt(self, user_password: str = "", owner_password: str | None = None,
                permissions: int = Permission.ALL) -> None:
        """Encrypt the file when it is written, with AES-256; see :meth:`PdfWriter.encrypt`.
        New keys are made each time the file is written."""
        self._encryption = (user_password, owner_password, permissions)

    def to_bytes(self, info: DocumentInfo | None = None) -> bytes:
        """Write the document.

        Objects are numbered in a fixed order: the page tree root, the pages,
        then each page's objects in the order the copy reaches them, then the
        catalog and info dictionary.
        """
        if not self._pages:
            raise ValueError("a document needs at least one page")
        writer = PdfWriter(self.version, self.compress, self.object_streams)
        root_pages = writer.reserve()
        targets = [writer.reserve() for _ in self._pages]
        sources: dict[int, tuple[PageCopier, list[tuple[PdfReference | None, PdfDictionary]]]] = {}
        for (reader, index), target in zip(self._pages, targets):
            if id(reader) not in sources:
                sources[id(reader)] = (PageCopier(reader, writer), reader._walk_pages())
            copier, pages = sources[id(reader)]
            copier.register_page(pages[index][0], target)
        for (reader, index), target in zip(self._pages, targets):
            copier, pages = sources[id(reader)]
            copier.copy_page(pages[index][1], target, root_pages)
        writer.set(root_pages, {"Type": PdfName("Pages"), "Kids": targets, "Count": len(targets)})
        catalog = writer.add({"Type": PdfName("Catalog"), "Pages": root_pages})
        info_dict = info.to_dictionary() if info is not None else None
        info_ref = writer.add(info_dict) if info_dict is not None else None
        if self._encryption is not None:
            writer.encrypt(*self._encryption)
        return writer.to_bytes(catalog, info_ref)

    def save(self, path: str | os.PathLike[str], info: DocumentInfo | None = None) -> None:
        with open(path, "wb") as f:
            f.write(self.to_bytes(info))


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
    parts = []
    for start in range(0, count, size):
        out = Assembler(compress=compress, object_streams=object_streams)
        out.add_pages(reader, range(start, min(start + size, count)))
        parts.append(out.to_bytes())
    return parts
