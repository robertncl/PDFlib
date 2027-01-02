"""Reads PDF files, implemented from ISO 32000-1:2008 section 7.5 ("File
Structure"): cross-reference tables and streams (7.5.4, 7.5.8), object
streams (7.5.7) and incremental updates (7.5.6).

When the cross-reference information is missing or damaged, or does not lead
to any page, the reader rebuilds it by scanning the file for objects, as other
readers do. What makes no sense in a damaged object is left out.
"""

from __future__ import annotations

import bisect
import copy
import os
import re
from typing import TYPE_CHECKING, BinaryIO, Union

from . import _jbig2, filters
from ._cmap import CMaps
from ._programs import Programs
from .errors import PdfError, PdfPasswordError, PdfSyntaxError
from .objects import (
    NULL,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReference,
    PdfStream,
    PdfString,
)
from .outline import OutlineItem, _OutlineReader, read_outline
from .parser import Parser
from .security import Permission, SecurityHandler

if TYPE_CHECKING:
    from ._form_copier import FormTree
    from .form_data import FormData
    from .structure_reader import PageTexts, StructureElement
    from .recipients import CertificateKey
    from ._layer_copier import LayerTree
    from .validation import ValidationData
    from .actions import ActionInfo
    from .page_images import PageImage
    from .navigation import Attachment
    from .annotations import Annotation
    from .layers import LayerInfo
    from .forms import FormField
    from .signatures import CertificateInfo, SignatureInfo
    from .trust import TrustInfo
    from .changes import DocumentChange

__all__ = ["PdfReader"]

Source = Union[bytes, bytearray, memoryview, str, "os.PathLike[str]", BinaryIO]

# Cross-reference entries: ("f",) free; ("n", offset) in use;
# ("c", object stream number, index) compressed in an object stream.
_Entry = tuple
# A decoded object stream: its data, the number and offset of each object in it, where they end, and the offsets by
# number, filled in when they are needed.
_ObjectStream = tuple[bytes, list[tuple[int, int]], list[int], dict[int, int]]

_OBJECT_HEADER = re.compile(rb"(?<![0-9])([0-9]{1,10})[\x00\t\n\x0c\r ]+([0-9]{1,5})[\x00\t\n\x0c\r ]+obj(?![A-Za-z0-9])")
_TAIL_SEARCH = 4096
_MAX_OBJECT_NUMBER = 2**31 - 1  # object numbers are 32-bit in Java and .NET too
_MAX_NESTED_LOADS = 32  # objects being read at once; a few suffice for any real file
# Cross-reference streams and object streams are compressed, so a few hundred bytes can claim
# millions of objects. A file cannot hold more objects than it has bytes, so no more are
# listed than that (and never fewer than this many, for small files with sparse numbering).
_MIN_OBJECT_LIMIT = 1 << 18
#: Decoded object streams are kept to read more objects from them, up to this many bytes in all.
_OBJECT_STREAM_CACHE = 64 * 1024 * 1024
# A small file can hold object streams with a hundred million objects, or thousands of objects that are all the same
# long string. So there is a limit to what is read from object streams: this many objects, and so many more for each
# byte of the file. An escape or a parenthesis in a string counts as an object, and so do 16 bytes. (Of a thousand files
# from many programs, none has 25,000 objects by this count, or one for each byte.)
_COMPRESSED_OBJECTS = 1 << 20
_COMPRESSED_PER_BYTE = 4
_BYTES_PER_OBJECT = 16
# And to the bytes that are decoded for that, where an entry in the header of an object stream counts as 64.
_DECODED_BYTES = 1 << 28
_DECODED_PER_BYTE = 64
_BYTES_PER_ENTRY = 64
_HEADER_RUN = re.compile(rb"[0-9\t\n\x0c\r ]*")
_TOO_MUCH = "the object streams hold too much for the size of the file"
#: What JBIG2Globals streams define is kept for other images, up to this many pixels in all.
_GLOBALS_CACHE = 1 << 26


class PdfReader:
    """Opens a PDF file and gives access to its objects.

    ``source`` is the file's bytes, a path, or a binary file object.
    Objects are parsed when first asked for and then cached.

    Example::

        reader = PdfReader("input.pdf")
        print(reader.version, len(reader.pages))
        title = reader.info.get("Title") if reader.info else None
    """

    def __init__(self, source: Source, password: "str | CertificateKey" = "") -> None:
        """Read a document from bytes, a path or a binary file object.

        An encrypted document is opened with ``password``, which may be its
        user or its owner password; PdfPasswordError if it is neither. A
        document encrypted for certificates opens with a
        :class:`~pdflib.CertificateKey` instead.
        """
        self.data = _read_source(source)
        header = self.data.find(b"%PDF-", 0, 1024 + 5)
        if header < 0 and _OBJECT_HEADER.search(self.data) is None:
            raise PdfSyntaxError("not a PDF file: no %PDF- header")
        self.header_version = self.data[header + 5 : header + 8].decode("latin-1") if header >= 0 else "1.7"

        self._structure_texts: "PageTexts | None" = None
        self._entries: dict[int, _Entry] = {}
        self._cache: dict[int, PdfObject] = {}
        self._object_streams: dict[int, _ObjectStream] = {}
        self._object_stream_bytes = 0
        self._streams_read: set[int] = set()  # the object streams that were decoded
        # Why an object, or an object stream, cannot be read. A damaged object can be long, and many can name it.
        self._failed: dict[int, PdfError] = {}
        self._failed_streams: dict[int, PdfError] = {}
        self._not_final = 0  # how often one could not be read for a reason that may be gone the next time
        self._objects_left = _COMPRESSED_OBJECTS + _COMPRESSED_PER_BYTE * len(self.data)
        self._decoding_left = _DECODED_BYTES + _DECODED_PER_BYTE * len(self.data)
        self._globals: dict[int, tuple[PdfStream, bytes, _jbig2.Shared]] = {}
        self._globals_size = 0
        self._cmaps = CMaps(self)
        self._programs = Programs(self)
        self._max_objects = max(len(self.data), _MIN_OBJECT_LIMIT)
        self._resolving: set[int] = set()
        # Sorted offsets where objects (or cross-reference sections) start. An
        # object is parsed only up to the next one, so a damaged object cannot
        # make every object scan the rest of the file.
        self._bounds: list[int] = [len(self.data)]
        self._pages: list[tuple[PdfReference | None, PdfDictionary]] | None = None
        self._page_list: list[PdfDictionary] | None = None
        self._lost_pages = False  # whether the file has to be written with new objects for some
        self._destinations: _OutlineReader | None = None  # for the named destinations, read once
        self._form: "FormTree | None" = None  # for copying fields, read once
        self._tags: "TagTree | None" = None  # for copying the structure tree, read once
        self._layers: "LayerTree | None" = None  # for copying the layers' settings, read once
        self.trailer = PdfDictionary()
        #: True when the cross-reference information had to be rebuilt.
        self.repaired = False
        # The newest cross-reference section, for incremental updates (7.5.6):
        # its offset (None after a rebuild) and whether it is a stream.
        self._startxref: int | None = None
        self._xref_is_stream = False

        try:
            startxref = self._find_startxref()
            sections = self._read_xref_chain(startxref)
            if not isinstance(self.trailer.get("Root"), PdfReference):
                raise PdfSyntaxError("trailer has no Root")
            self._set_bounds([e[1] for e in self._entries.values() if e[0] == "n"] + sections)
            self._startxref = startxref
            self._xref_is_stream = Parser(self.data, startxref).read_token() != b"xref"
        except PdfError:
            self._rebuild()

        self._security: SecurityHandler | None = None
        self._encrypt_number = 0
        if "Encrypt" in self.trailer:
            self._open_security(password)

    def _open_security(self, password: "str | CertificateKey") -> None:
        encrypt_ref = self.trailer.get("Encrypt")
        if isinstance(encrypt_ref, PdfReference):
            self._encrypt_number = encrypt_ref.number
        encrypt = self._direct(encrypt_ref, 5, {})
        if not isinstance(encrypt, PdfDictionary):
            raise PdfSyntaxError("the encryption dictionary is missing")
        ids = self.resolve(self.trailer.get("ID"))
        first_id = ids[0] if isinstance(ids, PdfArray) and len(ids) and isinstance(ids[0], PdfString) else None
        if isinstance(password, SecurityHandler):  # that of a later version
            self._security = password
        else:
            self._security = SecurityHandler.open(encrypt, first_id.value if first_id else b"", password)
        # Objects read so far (to find the catalog or the encryption dictionary) were not decrypted.
        self._forget_objects()
        if self.repaired:  # nor were the object streams, so what is in them was not found
            self._rebuild()
        self._pages = None
        self._page_list = None

    def _direct(self, obj: PdfObject | None, depth: int, done: dict[tuple[int, int], PdfObject]) -> PdfObject:
        """``obj`` with what it refers to in place of the references, down to ``depth`` levels.
        ``done`` keeps each object that was looked up, as many can refer to one."""
        key = (obj.number, depth) if isinstance(obj, PdfReference) else None
        if key is not None and key in done:
            return done[key]
        value = self.resolve(obj)
        if depth > 0 and isinstance(value, PdfDictionary):
            value = PdfDictionary({name: self._direct(item, depth - 1, done) for name, item in value.items()})
        elif depth > 0 and isinstance(value, PdfArray):
            value = PdfArray([self._direct(item, depth - 1, done) for item in value])
        if key is not None:
            done[key] = value
        return value

    def _forget_objects(self) -> None:
        self._cache.clear()
        self._failed.clear()
        self._failed_streams.clear()
        self._streams_read.clear()
        self._clear_object_streams()

    def _clear_object_streams(self) -> None:
        self._object_streams.clear()
        self._object_stream_bytes = 0

    @classmethod
    def open(cls, path: str | os.PathLike[str]) -> "PdfReader":
        with open(path, "rb") as f:
            return cls(f.read())

    # -- public API --------------------------------------------------------

    @property
    def is_encrypted(self) -> bool:
        return "Encrypt" in self.trailer

    @property
    def permissions(self) -> Permission:
        """What the document allows: everything if it is not encrypted or was
        opened with the owner password (see :class:`Permission`)."""
        if self._security is None:
            return Permission.ALL
        return Permission(self._security.permissions)

    @property
    def version(self) -> str:
        """The PDF version: the header's, unless the catalog declares a later one."""
        declared = self.catalog.get("Version")
        if isinstance(declared, PdfName) and _version_key(declared.value) > _version_key(self.header_version):
            return declared.value
        return self.header_version

    @property
    def catalog(self) -> PdfDictionary:
        root = self.resolve(self.trailer.get("Root"))
        if not (isinstance(root, PdfDictionary) and "Pages" in root):
            if not self.repaired:
                self._rebuild()
            root = self.resolve(self.trailer.get("Root"))  # another, if the file was repaired just now
        if not isinstance(root, PdfDictionary):
            raise PdfSyntaxError("the document catalog is missing")
        return root

    @property
    def info(self) -> PdfDictionary | None:
        info = self.resolve(self.trailer.get("Info"))
        return info if isinstance(info, PdfDictionary) else None

    @property
    def object_numbers(self) -> list[int]:
        """Numbers of all objects in use, in ascending order."""
        return sorted(n for n, e in self._entries.items() if e[0] != "f")

    def get(self, ref: PdfReference | int) -> PdfObject:
        """Return an indirect object by reference or number; null if it does not exist."""
        number = ref.number if isinstance(ref, PdfReference) else ref
        if not 1 <= number <= _MAX_OBJECT_NUMBER:
            return NULL
        cached = self._cache.get(number)
        if cached is not None:
            return cached
        failed = self._failed.get(number)
        if failed is not None:
            raise copy.copy(failed)
        if number in self._resolving:
            self._not_final += 1
            raise PdfSyntaxError(f"object {number} refers to itself while being read")
        if len(self._resolving) >= _MAX_NESTED_LOADS:
            # Each indirect /Length or object stream being read while another
            # object loads adds a level; a hostile chain would overflow the stack.
            self._not_final += 1
            raise PdfSyntaxError("objects refer to each other too deeply while being read")
        not_final = self._not_final
        self._resolving.add(number)
        try:
            obj = self._load(number)
        except PdfError as error:
            if self._not_final == not_final:
                self._failed[number] = copy.copy(error)  # without what it was raised from
            raise
        finally:
            self._resolving.discard(number)
        self._cache[number] = obj
        return obj

    def resolve(self, obj: PdfObject | None) -> PdfObject:
        """Follow ``obj`` if it is a reference; return it unchanged otherwise."""
        if obj is None:
            return NULL
        seen = 0
        while isinstance(obj, PdfReference):
            obj = self.get(obj)
            seen += 1
            if seen > 32:
                raise PdfSyntaxError("reference chain too long")
        return obj

    def decode_stream(self, stream: PdfStream) -> bytes:
        """Return a stream's data with its filters undone."""
        return self._decode(stream)

    def fields(self) -> list["FormField"]:
        """The fields of the document's interactive form, in the order of its
        field tree: see :class:`~pdflib.forms.FormField`. Empty if it has no form."""
        from .forms import read_fields

        return read_fields(self)

    def form_data(self) -> "FormData":
        """The values of the document's form, to write as an FDF or XFDF file: see
        :class:`~pdflib.form_data.FormData`. Left out are push buttons, signatures
        and the fields that say they are not to be exported."""
        from .form_data import FormData
        from .forms import NO_EXPORT

        data = FormData()
        for f in self.fields():
            if f.name and f.kind not in ("", "button", "signature") and not f.flags & NO_EXPORT \
                    and f.name not in data.values:
                data._add(f.name, f.values, f.kind in ("checkbox", "radio"))
        return data

    def signatures(self) -> list["SignatureInfo"]:
        """The document's signatures, each checked: see
        :class:`~pdflib.signatures.SignatureInfo`. Empty signature fields are left out."""
        from .signatures import read_signatures

        return read_signatures(self)

    def changes_since(self, signature: "SignatureInfo") -> list["DocumentChange"]:
        """What changed in the document after ``signature``, one of :meth:`signatures`, and whether
        the signatures allow it: see :class:`~pdflib.changes.DocumentChange`. Empty if nothing did that a
        reader of the document can notice.

        ValueError if the signature is not intact: then it is not known what was signed. PdfError
        if the versions cannot be compared, for which the document should not be trusted."""
        from .changes import changes_since

        return changes_since(self, signature)

    def check_trust(self, signature: "SignatureInfo", anchors: "bytes | str | Sequence[bytes]", *,
                    certificates: "Sequence[bytes | CertificateInfo]" = (), ocsp_responses: "Sequence[bytes]" = (),
                    crls: "Sequence[bytes]" = (), time: "datetime | None" = None,
                    allow_sha1: bool = False) -> "TrustInfo":
        """Whether the certificate of ``signature``, one of :meth:`signatures`, leads to one of ``anchors``,
        the certificates that the application trusts (PEM text or DER bytes, or several of them), and whether
        one on the way was revoked: see :class:`~pdflib.trust.TrustInfo`.

        Used are the certificates, OCSP responses and revocation lists in the signature and in the document's
        security store, and those given here. ``time`` is the present by default; a time stamp whose
        authority leads to one of ``anchors`` too shows that the signature is older. Certificates and
        answers that are signed with SHA-1 count only with ``allow_sha1``, for old documents."""
        from .trust import check_trust

        return check_trust(self, signature, anchors, certificates, ocsp_responses, crls, time, allow_sha1)

    def _version_of(self, length: int) -> "PdfReader":
        """The version of the document that the first ``length`` bytes of the file are, opened as this one is."""
        return PdfReader(self.data[:length], self._security or "")  # type: ignore[arg-type]

    def actions(self) -> list["ActionInfo"]:
        """What the document does when it is opened, clicked and used: its actions, those of the document first, then
        those of its scripts, pages, fields and bookmarks. See :class:`~pdflib.actions.ActionInfo`. Destinations
        that links and bookmarks have without an action are not listed. None is run."""
        from .actions import read_actions

        return read_actions(self)

    def annotations(self, page: int) -> list["Annotation"]:
        """The annotations on a page (zero-based index), in the order the page
        lists them: see :class:`~pdflib.annotations.Annotation`."""
        from .annotations import read_annotations

        return read_annotations(self, page)

    def _form_tree(self) -> "FormTree":
        from ._form_copier import FormTree

        if self._form is None:
            self._form = FormTree(self)
        return self._form

    def _layer_tree(self) -> "LayerTree":
        from ._layer_copier import LayerTree

        if self._layers is None:
            self._layers = LayerTree(self)
        return self._layers

    def _tag_tree(self) -> "TagTree":
        from ._tag_copier import TagTree

        if self._tags is None:
            self._tags = TagTree(self)
        return self._tags

    def outline(self) -> list[OutlineItem]:
        """The document's bookmarks (12.3.3), top-level items first, each with its children."""
        return read_outline(self)

    def images(self, page: int, decode: bool = False) -> list["PageImage"]:
        """The images of a page (index from 0), from its resources and those of
        the forms it uses: see :class:`~pdflib.page_images.PageImage`. With ``decode``,
        JPEG and JPEG 2000 images are decoded and come back as PNG."""
        from .page_images import page_images
        from .text import _inherited
        return page_images(self, _inherited(self, self._page_dicts()[page], "Resources"), decode)

    def page_labels(self) -> list[str]:
        """Each page's label (12.4.2), as a viewer shows it: ``"iv"``, ``"A-3"``...
        Pages the document does not label are numbered 1, 2, 3."""
        from .navigation import read_page_labels

        return read_page_labels(self)

    def layers(self) -> list["LayerInfo"]:
        """The document's layers (optional content groups, 8.11), in the order
        the catalog lists them, as the default configuration sets them up."""
        from .layers import read_layers

        return read_layers(self)

    def structure(self) -> list["StructureElement"]:
        """The top elements of a tagged document's structure tree (14.7), each
        with its kids: see :class:`~pdflib.structure_reader.StructureElement`.
        Usually one, a ``Document``. Empty if the document is not tagged."""
        from .structure_reader import read_structure

        return read_structure(self)

    def structure_text(self, element: "StructureElement") -> str:
        """The text of an element of :meth:`structure`, in the tree's reading
        order: a line for each paragraph, heading or other block, however many
        lines it takes on the page, and one for each table row, its cells
        separated by tabs. Actual text stands in for what it replaces;
        alternate text (``alt``) is left to the caller."""
        from .structure_reader import PageTexts, structure_text

        if self._structure_texts is None:
            self._structure_texts = PageTexts(self)
        return structure_text(self._structure_texts, element, len(self._page_dicts()))

    def validation_data(self) -> "ValidationData":
        """What the document security store (DSS) holds for long-term validation:
        see :class:`~pdflib.validation.ValidationData`."""
        from .validation import read_validation_data

        return read_validation_data(self)

    def attachments(self) -> list["Attachment"]:
        """The files embedded in the document (7.11.4), in name order."""
        from .navigation import read_attachments

        return read_attachments(self)

    def extract_text(self, page: int) -> str:
        """The text on a page (zero-based index), in reading order, a line of text per line.

        See :mod:`pdflib.text` for how the text is found and ordered.
        """
        from .text import extract_text

        return extract_text(self, self._page(page))

    def extract_chunks(self, page: int) -> list:
        """The text on a page as :class:`pdflib.text.TextChunk` objects, with their
        positions, in the order the page draws them."""
        from .text import extract_chunks

        return extract_chunks(self, self._page(page))

    def _page(self, index: int) -> PdfDictionary:
        pages = self._walk_pages()
        if not isinstance(index, int) or not 0 <= index < len(pages):
            raise IndexError(f"page index {index!r} is out of range for a document of {len(pages)} pages")
        return pages[index][1]

    @property
    def pages(self) -> list[PdfDictionary]:
        """The page dictionaries, in document order (a new list each time)."""
        return list(self._page_dicts())

    @property
    def page_references(self) -> list[PdfReference | None]:
        """References to the page objects, in document order (None for a page
        that is no object of its own, which the spec does not allow: one stored directly in
        its parent's Kids array, one that the page tree lists again, or one whose object
        turned out to be another one when the file had to be repaired)."""
        return [ref for ref, _ in self._walk_pages()]

    def _walk_pages(self) -> list[tuple[PdfReference | None, PdfDictionary]]:
        """The pages, found once and then remembered: the file does not change.
        The list is the reader's own, so that asking for one page costs no copy
        of them all: callers must not change it."""
        if self._pages is None:
            self._pages = self._find_pages()
        return self._pages

    def _page_dicts(self) -> list[PdfDictionary]:
        """The page dictionaries, as :meth:`_walk_pages` keeps them: do not change the list."""
        if self._page_list is None:
            self._page_list = [page for _, page in self._walk_pages()]
        return self._page_list

    def _find_pages(self) -> list[tuple[PdfReference | None, PdfDictionary]]:
        repaired = self.repaired
        pages = self._read_page_tree()
        if pages:
            return pages
        tree = self.resolve(self.catalog.get("Pages"))
        count = self.resolve(tree.get("Count")) if isinstance(tree, PdfDictionary) else None
        if isinstance(count, PdfInteger) and count.value <= 0:
            return pages  # none, as the file says
        if not repaired:
            if not self.repaired:
                self._rebuild()
            pages = self._read_page_tree()
        return pages or self._pages_without_tree()

    def _pages_without_tree(self) -> list[tuple[PdfReference | None, PdfDictionary]]:
        """The pages of a file whose page tree is lost, by their object numbers. They get a tree again,
        for what goes by that, such as saving the file."""
        pages: list[tuple[PdfReference | None, PdfDictionary]] = []
        root = self.trailer.get("Root")
        for number in self.object_numbers:
            try:
                obj = self.get(number)
            except PdfError:
                continue
            if isinstance(obj, PdfDictionary) and obj.get("Type") == PdfName("Page"):
                if isinstance(root, PdfReference) and root.number == number:  # the file says it is the catalog
                    pages.append((None, PdfDictionary(obj)))
                    obj["Type"] = PdfName("Catalog")
                    self._lost_pages = True
                else:
                    pages.append((PdfReference(number), obj))
        number = max(self._entries, default=0) + 1
        if pages and number <= _MAX_OBJECT_NUMBER:
            self._entries[number] = ("n", 0)
            self._cache[number] = PdfDictionary({
                "Type": PdfName("Pages"), "Kids": PdfArray([ref for ref, _ in pages if ref is not None]), "Count": len(pages)})
            self.catalog["Pages"] = PdfReference(number)
        return pages

    def _read_page_tree(self) -> list[tuple[PdfReference | None, PdfDictionary]]:
        pages: list[tuple[PdfReference | None, PdfDictionary]] = []
        root = self.trailer.get("Root")
        visited = {root.number} if isinstance(root, PdfReference) else set()  # the catalog is no page
        lists: dict[int, PdfArray] = {}  # the Kids arrays read, by id: nodes can share one
        found: dict[int, PdfDictionary] = {}  # the pages, by object number
        repeated = None
        stack: list[PdfObject] = [self.catalog.get("Pages", NULL)]
        while stack:
            item = stack.pop()
            if isinstance(item, PdfReference):
                if item.number in visited:
                    page = found.get(item.number)
                    if page is not None:  # listed again: one more page, that looks the same
                        if repeated is None:
                            from .editor import _Copies

                            repeated = _Copies("the pages that the page tree lists again have")
                        repeated.count(page, 1)
                        pages.append((None, page))
                    continue  # otherwise a cycle in the page tree
                visited.add(item.number)
            node = self.resolve(item)
            if not isinstance(node, PdfDictionary):
                continue
            node_type = node.get("Type")
            kids = self.resolve(node.get("Kids"))
            if node_type == PdfName("Pages") or (node_type is None and isinstance(kids, PdfArray)):
                if isinstance(kids, PdfArray) and id(kids) not in lists:
                    lists[id(kids)] = kids
                    stack.extend(reversed(list(kids)))
            else:
                pages.append((item if isinstance(item, PdfReference) else None, node))
                if isinstance(item, PdfReference):
                    found[item.number] = node
        return pages

    # -- loading objects ---------------------------------------------------

    def _load(self, number: int) -> PdfObject:
        entry = self._entries.get(number)
        if entry is None or entry[0] == "f":
            return NULL
        if entry[0] == "c":
            return self._load_compressed(number, entry[1], entry[2])
        try:
            return self._parse_at(entry[1], number)
        except PdfError as error:
            if self.repaired or isinstance(error, PdfPasswordError):
                raise
        # The offset was wrong: rebuild the table and try once more.
        self._not_final += 1
        self._rebuild()
        return self._load(number)

    def _parse_at(self, offset: int, number: int) -> PdfObject:
        if not 0 <= offset < len(self.data):
            raise PdfSyntaxError(f"object {number} offset is outside the file", offset)
        parser = Parser(self.data, offset, self._resolve_length, limit=_next_bound(self._bounds, offset))
        try:
            _, generation, obj = parser.parse_indirect(expected=number)
        except PdfSyntaxError:
            if not (parser.in_object and self.repaired):  # until then, its end may be a wrong one
                raise
            parser.reset(offset)
            _, generation, obj = parser.parse_indirect(expected=number)
        security = getattr(self, "_security", None)
        if security is not None and number != self._encrypt_number:
            obj = security.decrypt_object(obj, number, generation)
        return obj

    def _resolve_length(self, ref: PdfReference) -> PdfObject:
        try:
            return self.get(ref)
        except PdfError:
            return NULL

    def _load_compressed(self, number: int, stream_number: int, index: int) -> PdfObject:
        again = stream_number in self._streams_read and stream_number not in self._object_streams
        stream = self._object_stream(stream_number)
        if again:  # there was no room to keep it: all of it is read now, so that this is the last time
            for other, _ in stream[1]:
                entry = self._entries.get(other, ("f",))
                if (entry[0] == "c" and entry[1] == stream_number and other != number
                        and other not in self._cache and other not in self._failed):
                    try:
                        self._cache[other] = self._parse_compressed(other, stream, entry[2])
                    except PdfError as error:
                        self._failed[other] = copy.copy(error)
        return self._parse_compressed(number, stream, index)

    def _parse_compressed(self, number: int, stream: _ObjectStream, index: int) -> PdfObject:
        data, offsets, bounds, positions = stream
        position = None
        if index < len(offsets) and offsets[index][0] == number:
            position = offsets[index][1]
        else:  # the index was wrong; look the object up by number
            if not positions:
                for found, pos in offsets:
                    positions.setdefault(found, pos)
            position = positions.get(number)
        if position is None:
            return NULL
        if not 0 <= position < len(data):
            raise PdfSyntaxError(f"object {number} lies outside its object stream")
        left = self._objects_left
        end = _next_bound(bounds, position)
        parser = Parser(data, position, limit=min(end, position + _BYTES_PER_OBJECT * left))
        parser.left = left
        while True:
            try:
                obj = parser.parse_damaged() if parser.lenient else parser.parse_object()
                return NULL if obj is None else obj
            except PdfSyntaxError as error:
                if parser.left < 0 or parser.pos >= parser.end < end:
                    raise PdfSyntaxError(_TOO_MUCH) from error
                if parser.lenient:
                    raise
            finally:
                parser.left -= (parser.pos - position) // _BYTES_PER_OBJECT
                self._objects_left = max(0, parser.left - 1)
            parser.reset(position)

    def _object_stream(self, number: int) -> _ObjectStream:
        cached = self._object_streams.get(number)
        if cached is not None:
            return cached
        failed = self._failed_streams.get(number)
        if failed is not None:
            raise copy.copy(failed)
        not_final = self._not_final
        try:
            return self._open_object_stream(number)
        except PdfError as error:
            if self._not_final == not_final:
                self._failed_streams[number] = copy.copy(error)
            raise

    def _open_object_stream(self, number: int) -> _ObjectStream:
        stream = self.get(number)
        if not isinstance(stream, PdfStream):
            raise PdfSyntaxError(f"object {number} is not an object stream")
        count = self.resolve(stream.dictionary.get("N"))
        first = self.resolve(stream.dictionary.get("First"))
        if not isinstance(count, PdfInteger) or not isinstance(first, PdfInteger):
            raise PdfSyntaxError(f"object stream {number} lacks N or First")
        if count.value > self._max_objects:
            raise PdfSyntaxError(f"object stream {number} holds more objects than the file can")
        if self._decoding_left < 0:
            raise PdfSyntaxError(_TOO_MUCH)
        data = self._decode(stream)
        size = len(data) + _BYTES_PER_ENTRY * max(0, count.value)
        self._decoding_left -= size
        offsets = _read_header(data, count.value, first.value)
        # Each object ends where the next one starts.
        bounds = sorted({pos for _, pos in offsets} | {len(data)})
        # Keep decoded streams for the objects still to be read from them, but not without limit:
        # each can be hundreds of megabytes, and a hostile file can have many.
        if self._object_stream_bytes + size > _OBJECT_STREAM_CACHE:
            self._clear_object_streams()
        found = self._object_streams[number] = (data, offsets, bounds, {})
        self._object_stream_bytes += size
        self._streams_read.add(number)
        return found

    def _decode(self, stream: PdfStream) -> bytes:
        d = stream.dictionary
        parms = self.resolve(d.get("DecodeParms"))
        if isinstance(parms, PdfArray):
            parms = PdfArray([self.resolve(p) for p in parms[:filters.MAX_FILTERS]])
        return filters.decode_with(stream.data, self.resolve(d.get("Filter")), parms, filters.MAX_DECODED_SIZE,
                                   self._shared_segments)

    def _shared_segments(self, entry: PdfObject | None) -> _jbig2.Shared | None:
        """What a JBIG2Globals stream defines; often all images of a document share one."""
        stream = self.resolve(entry)
        if not isinstance(stream, PdfStream):
            return None
        kept = self._globals.get(id(stream))
        if kept is not None and kept[0] is stream and kept[1] is stream.data:
            return kept[2]
        d = stream.dictionary
        data = filters.decode(stream.data, self.resolve(d.get("Filter")), self.resolve(d.get("DecodeParms")))
        shared = _jbig2.Shared(data, filters.MAX_DECODED_SIZE)
        size = shared.work + len(data)
        if self._globals_size + size > _GLOBALS_CACHE:
            self._globals.clear()
            self._globals_size = 0
        self._globals[id(stream)] = (stream, stream.data, shared)
        self._globals_size += size
        return shared

    # -- cross-reference information ---------------------------------------

    def _find_startxref(self) -> int:
        tail_start = max(0, len(self.data) - _TAIL_SEARCH)
        found = self.data.rfind(b"startxref", tail_start)
        if found < 0:
            raise PdfSyntaxError("no startxref")
        parser = Parser(self.data, found + len(b"startxref"))
        return parser.read_int()

    def _read_xref_chain(self, offset: int) -> list[int]:
        """Read every section, newest first; return the offsets of the sections read."""
        seen: set[int] = set()
        self._xref_stream_bytes = 0
        self._xref_rows = 0
        first = True
        next_offset: int | None = offset
        while next_offset is not None:
            if next_offset in seen or not 0 <= next_offset < len(self.data):
                raise PdfSyntaxError("bad cross-reference offset", next_offset)
            seen.add(next_offset)
            trailer = self._read_xref_section(next_offset, seen)
            if first:
                self.trailer = trailer
                first = False
            prev = trailer.get("Prev")
            next_offset = prev.value if isinstance(prev, PdfInteger) else None
        return list(seen)

    def _read_xref_section(self, offset: int, seen: set[int]) -> PdfDictionary:
        """Read one table or stream; entries already known (from newer sections) win."""
        parser = Parser(self.data, offset)
        saved = parser.pos
        if parser.read_token() == b"xref":
            trailer = self._read_xref_table(parser)
            hybrid = trailer.get("XRefStm")
            if isinstance(hybrid, PdfInteger) and hybrid.value not in seen:  # 7.5.8.4: hybrid-reference file
                if not 0 <= hybrid.value < len(self.data):
                    raise PdfSyntaxError("bad XRefStm offset", hybrid.value)
                seen.add(hybrid.value)
                self._read_xref_stream(Parser(self.data, hybrid.value))
            return trailer
        parser.pos = saved
        return self._read_xref_stream(parser)

    def _read_xref_table(self, parser: Parser) -> PdfDictionary:
        while True:
            saved = parser.pos
            token = parser.read_token()
            if token == b"trailer":
                break
            parser.pos = saved
            start = parser.read_int()
            count = parser.read_int()
            for i in range(count):
                offset = parser.read_int()
                parser.read_int()  # generation
                kind = parser.read_token()
                if kind not in (b"n", b"f"):
                    raise parser.error("bad cross-reference entry")
                number = start + i
                if not 1 <= number <= _MAX_OBJECT_NUMBER:
                    continue
                if kind == b"n":
                    self._entries.setdefault(number, ("n", offset))
                else:
                    self._entries.setdefault(number, ("f",))
        trailer = parser.parse_object()
        if not isinstance(trailer, PdfDictionary):
            raise parser.error("trailer is not a dictionary")
        return trailer

    def _read_xref_stream(self, parser: Parser) -> PdfDictionary:
        _, _, stream = parser.parse_indirect()
        if not isinstance(stream, PdfStream) or stream.dictionary.get("Type") != PdfName("XRef"):
            raise parser.error("expected a cross-reference stream")
        d = stream.dictionary
        widths = d.get("W")
        size = d.get("Size")
        if not isinstance(widths, PdfArray) or len(widths) < 3 or not isinstance(size, PdfInteger):
            raise PdfSyntaxError("cross-reference stream lacks W or Size")
        w = [v.value if isinstance(v, PdfInteger) else -1 for v in list(widths)[:3]]
        if min(w) < 0 or max(w) > 8:
            raise PdfSyntaxError("cross-reference stream has bad W")
        index = d.get("Index")
        ranges = [0, size.value]
        if isinstance(index, PdfArray):
            ranges = [v.value if isinstance(v, PdfInteger) else 0 for v in index]

        # Sections never overlap in a sound file, so together they hold no more
        # than the file does; overlapping ones would make each read the same data.
        self._xref_stream_bytes += len(stream.data)
        if self._xref_stream_bytes > len(self.data):
            raise PdfSyntaxError("cross-reference streams overlap")
        row = sum(w)
        if row == 0:
            raise PdfSyntaxError("cross-reference stream has bad W")
        # No more rows than the file can have objects, so nothing more needs decoding.
        room = max(0, self._max_objects - self._xref_rows) * row
        data = filters.decode(stream.data, d.get("Filter"), d.get("DecodeParms"),
                              max_size=min(filters.MAX_DECODED_SIZE, room))
        pos = 0
        for start, count in zip(ranges[0::2], ranges[1::2]):
            for number in range(start, start + count):
                if pos + row > len(data):
                    return d
                self._xref_rows += 1
                fields = []
                for width in w:
                    fields.append(int.from_bytes(data[pos : pos + width], "big"))
                    pos += width
                kind = fields[0] if w[0] else 1  # type defaults to 1 when W[0] is 0
                if not 1 <= number <= _MAX_OBJECT_NUMBER or kind not in (0, 1, 2):
                    continue  # unknown types are ignored (7.5.8.3)
                if kind == 2 and fields[1] > _MAX_OBJECT_NUMBER:
                    continue
                if kind == 0:
                    self._entries.setdefault(number, ("f",))
                elif kind == 1:
                    self._entries.setdefault(number, ("n", fields[1]))
                else:
                    self._entries.setdefault(number, ("c", fields[1], fields[2]))
        return d

    def _rebuild(self) -> None:
        """Rebuild the cross-reference information by scanning the whole file."""
        self.repaired = True
        self._startxref = None  # the file's own sections are wrong: nothing to update
        self._entries.clear()
        self._forget_objects()
        # Pages already found stay as they are (see _check_pages): page numbers given out must not change.
        starts = []
        for match in _OBJECT_HEADER.finditer(self.data):
            starts.append(match.start())
            number = int(match.group(1))
            if 1 <= number <= _MAX_OBJECT_NUMBER:
                # Later definitions win: they come from incremental updates.
                self._entries[number] = ("n", match.start())
        trailers = [m.start() for m in re.finditer(rb"trailer[\x00\t\n\x0c\r ]*<<", self.data)]
        self._set_bounds(starts + trailers)

        trailer = None
        for start in trailers:
            parser = Parser(self.data, start + len(b"trailer"), limit=_next_bound(self._bounds, start))
            try:
                candidate = parser.parse_object()
            except PdfError:
                parser.reset(start + len(b"trailer"))
                try:
                    candidate = parser.parse_object()
                except PdfError:
                    continue
            if isinstance(candidate, PdfDictionary) and "Root" in candidate:
                trailer = candidate

        streams = []
        for number in list(self._entries):
            try:
                obj = self.get(number)
            except PdfError:
                continue
            if isinstance(obj, PdfStream):
                kind = obj.dictionary.get("Type")
                if kind == PdfName("XRef") and "Root" in obj.dictionary:
                    if trailer is None or "Root" not in trailer:
                        trailer = obj.dictionary
                elif kind == PdfName("ObjStm"):
                    streams.append(number)

        for stream_number in streams:
            try:
                _, offsets, _, _ = self._object_stream(stream_number)
            except PdfError:
                continue
            for index, (number, _) in enumerate(offsets):
                if len(self._entries) >= self._max_objects:
                    break
                if 1 <= number <= _MAX_OBJECT_NUMBER:
                    self._entries.setdefault(number, ("c", stream_number, index))

        self._check_pages()
        self.trailer = PdfDictionary(trailer.items() if trailer is not None else ())
        root = self.trailer.get("Root")
        if not isinstance(root, PdfReference) or not self._is_catalog(root):
            catalog = self._find_catalog()
            if catalog is not None:
                self.trailer["Root"] = catalog
            elif not isinstance(root, PdfReference):
                raise PdfSyntaxError("cannot find the document catalog")

    def _check_pages(self) -> None:
        """Take its reference from each page already found whose object is another one since the file was repaired."""
        for i, (ref, page) in enumerate(self._pages or ()):
            if ref is None:
                continue
            try:
                obj = self.get(ref)
            except PdfError:
                obj = NULL
            if not isinstance(obj, PdfDictionary) or obj.get("Type") != page.get("Type"):
                self._pages[i] = (None, page)  # type: ignore[index]
                self._lost_pages = True

    def _is_catalog(self, ref: PdfReference) -> bool:
        try:
            root = self.get(ref)
        except PdfError:
            return False
        return isinstance(root, PdfDictionary) and "Pages" in root

    def _set_bounds(self, offsets: list[int]) -> None:
        self._bounds = sorted({o for o in offsets if 0 <= o < len(self.data)} | {len(self.data)})

    def _find_catalog(self) -> PdfReference | None:
        found = None
        for number in sorted(self._entries):
            try:
                obj = self.get(number)
            except PdfError:
                continue
            if isinstance(obj, PdfDictionary) and obj.get("Type") == PdfName("Catalog"):
                if "Pages" in obj:
                    return PdfReference(number)
                found = found or PdfReference(number)
        return found


def _read_header(data: bytes, count: int, first: int) -> list[tuple[int, int]]:
    """The number and the offset in ``data`` of each object of an object stream."""
    end = _HEADER_RUN.match(data).end()  # type: ignore[union-attr]
    if end < len(data) and data[end - 1 : end].isdigit():  # not all of the last token
        end = data.rfind(b" ", 0, end) + 1
    numbers = data[:end].split(None, 2 * count)[: 2 * count] if count > 0 else []
    if len(numbers) == 2 * count and max(map(len, numbers), default=0) <= 18:
        return [(int(number), first + int(offset)) for number, offset in zip(numbers[::2], numbers[1::2])]
    parser = Parser(data)
    return [(parser.read_int(), first + parser.read_int()) for _ in range(count)]


def _next_bound(bounds: list[int], offset: int) -> int:
    """The first bound after ``offset`` (bounds always end with the data's length)."""
    i = bisect.bisect_right(bounds, offset)
    return bounds[i] if i < len(bounds) else bounds[-1]


def _read_source(source: Source) -> bytes:
    if isinstance(source, (bytes, bytearray, memoryview)):
        return bytes(source)
    if isinstance(source, (str, os.PathLike)):
        with open(source, "rb") as f:
            return f.read()
    return source.read()


def _version_key(version: str) -> tuple[int, ...]:
    try:
        return tuple(int(part) for part in version.split("."))
    except ValueError:
        return (0,)
