"""Writes a PDF file from indirect objects, implemented from ISO 32000-1:2008
section 7.5 ("File Structure"): header, body, cross-reference table, trailer.
"""

from __future__ import annotations

from typing import Any, BinaryIO

from .filters import flate_encode
from .objects import PdfDictionary, PdfName, PdfObject, PdfReference, PdfStream, PdfString, to_pdf
from .security import Permission, SecurityHandler

__all__ = ["PdfWriter", "SUPPORTED_VERSIONS"]

SUPPORTED_VERSIONS = ("1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "2.0")

# A comment line of bytes above 127 after the header tells file transfer
# tools that the file is binary (7.5.2).
_BINARY_MARKER = b"%\xe2\xe3\xcf\xd3\n"


class PdfWriter:
    """Collects indirect objects and writes them out as a complete PDF file.

    Example::

        writer = PdfWriter()
        pages = writer.reserve()
        page = writer.add({"Type": PdfName("Page"), "Parent": pages,
                           "MediaBox": [0, 0, 612, 792]})
        writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
        root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
        data = writer.to_bytes(root)
    """

    def __init__(self, version: str = "1.7", compress: bool = False) -> None:
        if version not in SUPPORTED_VERSIONS:
            raise ValueError(f"unsupported PDF version {version!r}")
        self.version = version
        #: Compress streams that have no filter with FlateDecode when writing
        #: (7.4.4), keeping any that would not get smaller. Off by default:
        #: the uncompressed file is the same, byte for byte, in Python, Java
        #: and .NET, while each platform's zlib may compress differently.
        self.compress = compress
        self._objects: list[PdfObject | None] = []
        self._security: SecurityHandler | None = None

    def reserve(self) -> PdfReference:
        """Allocate an object number now and supply its object later with :meth:`set`.

        Use this for objects that must be referenced before they can be built,
        such as a page tree node that its pages point back to.
        """
        self._objects.append(None)
        return PdfReference(len(self._objects))

    def set(self, ref: PdfReference, obj: Any) -> None:
        """Supply (or replace) the object behind a reference from this writer."""
        self._check(ref)
        self._objects[ref.number - 1] = to_pdf(obj)

    def add(self, obj: Any) -> PdfReference:
        """Add an indirect object and return a reference to it."""
        ref = self.reserve()
        self.set(ref, obj)
        return ref

    def get(self, ref: PdfReference) -> PdfObject | None:
        """Return the object behind a reference, or None if it has not been set."""
        self._check(ref)
        return self._objects[ref.number - 1]

    def __len__(self) -> int:
        return len(self._objects)

    def _check(self, ref: PdfReference) -> None:
        if ref.generation != 0 or not 1 <= ref.number <= len(self._objects):
            raise ValueError(f"{ref!r} was not allocated by this writer")

    def encrypt(self, user_password: str = "", owner_password: str | None = None,
                permissions: int = Permission.ALL) -> None:
        """Encrypt the file with AES-256 (the standard security handler, revision 6).

        Readers ask for a password unless ``user_password`` is empty. The owner
        password gives full access; without one, a random password is used, so
        nobody has owner access. ``permissions`` says what users may do (see
        :class:`~pdflib.security.Permission`). Needs PDF 1.7 or later; 1.7 files
        get Adobe's extension level 8 entry in the catalog, which marks AES-256.
        """
        if tuple(int(x) for x in self.version.split(".")) < (1, 7):
            raise ValueError("AES-256 encryption needs PDF 1.7 or later")
        self._security = SecurityHandler.create(user_password, owner_password, permissions)

    def to_bytes(self, root: PdfReference, info: PdfReference | None = None) -> bytes:
        """Return the complete file. ``root`` is the document catalog."""
        self._check(root)
        if info is not None:
            self._check(info)
        missing = [i + 1 for i, obj in enumerate(self._objects) if obj is None]
        if missing:
            raise ValueError(f"objects reserved but never set: {missing}")

        out = bytearray()
        out += b"%PDF-" + self.version.encode("ascii") + b"\n"
        out += _BINARY_MARKER

        security = self._security
        objects = list(self._objects)
        if self.compress:
            objects = [_compressed(obj) if isinstance(obj, PdfStream) else obj for obj in objects]
        if security is not None:
            catalog = objects[root.number - 1]
            if self.version == "1.7" and isinstance(catalog, PdfDictionary):
                catalog = PdfDictionary(catalog)
                extensions = catalog.get("Extensions")
                extensions = PdfDictionary(extensions) if isinstance(extensions, PdfDictionary) else PdfDictionary()
                extensions["ADBE"] = {"BaseVersion": PdfName("1.7"), "ExtensionLevel": 8}
                catalog["Extensions"] = extensions
                objects[root.number - 1] = catalog
            objects = [security.encrypt_object(obj, number) for number, obj in enumerate(objects, start=1)]
            assert security.dictionary is not None
            objects.append(security.dictionary)

        offsets: list[int] = []
        for number, obj in enumerate(objects, start=1):
            offsets.append(len(out))
            out += b"%d 0 obj\n" % number
            if isinstance(obj, PdfStream):
                obj.write_indirect(out)
            else:
                assert obj is not None
                obj.write_to(out)
            out += b"\nendobj\n"

        xref_offset = len(out)
        size = len(objects) + 1
        out += b"xref\n0 %d\n" % size
        # Each entry is exactly 20 bytes, ending in a two-byte EOL (7.5.4).
        out += b"0000000000 65535 f\r\n"
        for offset in offsets:
            out += b"%010d 00000 n\r\n" % offset

        trailer = PdfDictionary({"Size": size, "Root": root})
        if info is not None:
            trailer["Info"] = info
        if security is not None:
            trailer["Encrypt"] = PdfReference(len(objects))
            file_id = PdfString(security.file_id, hex=True)
            trailer["ID"] = [file_id, file_id]
        out += b"trailer\n"
        trailer.write_to(out)
        out += b"\nstartxref\n%d\n%%%%EOF\n" % xref_offset
        return bytes(out)

    def write(self, stream: BinaryIO, root: PdfReference, info: PdfReference | None = None) -> None:
        """Write the complete file to a binary stream."""
        stream.write(self.to_bytes(root, info))

    def save(self, path: str, root: PdfReference, info: PdfReference | None = None) -> None:
        """Write the complete file to ``path``."""
        with open(path, "wb") as f:
            self.write(f, root, info)


def _compressed(stream: PdfStream) -> PdfStream:
    """A FlateDecode copy of a stream that has no filter yet, if that is smaller.
    XMP metadata stays as it is, so that tools that do not read PDF can find it
    (14.3.2)."""
    d = stream.dictionary
    if "Filter" in d or d.get("Type") == PdfName("Metadata") or not stream.data:
        return stream
    data = flate_encode(stream.data)
    if len(data) >= len(stream.data):
        return stream
    dictionary = PdfDictionary(d)
    dictionary["Filter"] = PdfName("FlateDecode")
    return PdfStream(data, dictionary)
