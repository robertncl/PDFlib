"""Writes a PDF file from indirect objects, implemented from ISO 32000-1:2008
section 7.5 ("File Structure"): header, body, cross-reference table, trailer;
or, more compactly, object streams (7.5.7) and a cross-reference stream (7.5.8).
"""

from __future__ import annotations

import hashlib
from collections.abc import Sequence
from typing import TYPE_CHECKING, Any, BinaryIO

from .filters import flate_encode
from .objects import PdfDictionary, PdfName, PdfObject, PdfReference, PdfStream, PdfString, to_pdf
from .security import Permission, SecurityHandler

if TYPE_CHECKING:
    from .signatures import CertificateInfo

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

    def __init__(self, version: str = "1.7", compress: bool = False, object_streams: bool = False) -> None:
        if version not in SUPPORTED_VERSIONS:
            raise ValueError(f"unsupported PDF version {version!r}")
        if object_streams and _version(version) < (1, 5):
            raise ValueError("object streams need PDF 1.5 or later")
        self.version = version
        #: Compress streams that have no filter with FlateDecode when writing
        #: (7.4.4), keeping any that would not get smaller. Off by default:
        #: the uncompressed file is the same, byte for byte, in Python, Java
        #: and .NET, while each platform's zlib may compress differently.
        self.compress = compress
        #: Put objects other than streams into object streams (7.5.7), of up to
        #: 100 objects each, and write a cross-reference stream (7.5.8) in
        #: place of the table. Files get much smaller, above all with
        #: :attr:`compress`; readers older than PDF 1.5 cannot open them.
        self.object_streams = object_streams
        #: Write a file identifier (the trailer's ID, 14.4) even when not
        #: encrypting: the MD5 digest of the file up to the trailer, so the same
        #: content always gets the same identifier. PDF/A requires one.
        self.identify = False
        self._objects: list[PdfObject | None] = []
        self._security: SecurityHandler | None = None
        self._recipients: list[tuple[list[CertificateInfo], int, bool]] = []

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
        if _version(self.version) < (1, 7):
            raise ValueError("AES-256 encryption needs PDF 1.7 or later")
        self._security = SecurityHandler.create(user_password, owner_password, permissions)
        self._recipients = []

    def encrypt_for(self, certificates: "bytes | str | CertificateInfo | Sequence[bytes | str | CertificateInfo]",
                    permissions: int = Permission.ALL, *, oaep: bool = False) -> None:
        """Encrypt the file for certificates, with AES-256 (the public-key security
        handler, adbe.pkcs7.s5): it opens with the private key of any of them,
        with ``permissions``. Call it again to add certificates with other
        permissions. Certificates are PEM text, DER bytes or
        :class:`~pdflib.CertificateInfo`, with RSA keys or with EC keys on P-256,
        P-384 or P-521. RSA keys get RSAES-PKCS1-v1_5, which every reader knows,
        or with ``oaep`` RSAES-OAEP with SHA-256. Needs PDF 1.7 or later. It replaces password encryption (:meth:`encrypt`)."""
        from .recipients import recipient_certificates

        if _version(self.version) < (1, 7):
            raise ValueError("AES-256 encryption needs PDF 1.7 or later")
        self._recipients.append((recipient_certificates(certificates), int(permissions), oaep))
        self._security = SecurityHandler.create_for(self._recipients)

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
        if self.object_streams:
            self._write_compact(out, objects, root, info)
            return bytes(out)
        if security is not None:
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
        elif self.identify:
            file_id = PdfString(hashlib.md5(out).digest(), hex=True)
            trailer["ID"] = [file_id, file_id]
        out += b"trailer\n"
        trailer.write_to(out)
        out += b"\nstartxref\n%d\n%%%%EOF\n" % xref_offset
        return bytes(out)

    def _write_compact(self, out: bytearray, objects: list[PdfObject | None], root: PdfReference,
                       info: PdfReference | None) -> None:
        """The body as object streams, then a cross-reference stream. Numbering:
        the objects (1 to N), the encryption dictionary, the object streams,
        the cross-reference stream. Streams and the encryption dictionary stay
        outside object streams (7.5.7), and so does the catalog of an encrypted file; objects inside one are encrypted with
        it, not one by one (7.6.2), and the cross-reference stream is never
        encrypted (7.6.1)."""
        security = self._security
        count = len(objects)
        # Encrypted, the catalog stays outside too: some readers (PdfPig) load it
        # before they set up decryption.
        loose = [n for n, obj in enumerate(objects, start=1)
                 if isinstance(obj, PdfStream) or (security is not None and n == root.number)]
        outside = set(loose)
        packed = [n for n in range(1, count + 1) if n not in outside]
        next_number = count + 1
        encrypt_number = None
        if security is not None:
            encrypt_number = next_number
            next_number += 1
        # entries[n] = (type, field 2, field 3), for every object number 1..size-1
        entries: dict[int, tuple[int, int, int]] = {}
        streams: list[tuple[int, PdfStream]] = []
        for start in range(0, len(packed), _OBJECTS_PER_STREAM):
            group = packed[start:start + _OBJECTS_PER_STREAM]
            number = next_number
            next_number += 1
            header = bytearray()
            body = bytearray()
            for index, member in enumerate(group):
                entries[member] = (2, number, index)
                if index:
                    header += b" "
                    body += b"\n"
                header += b"%d %d" % (member, len(body))
                obj = objects[member - 1]
                assert obj is not None
                obj.write_to(body)
            header += b"\n"
            stream = PdfStream(bytes(header + body), PdfDictionary(
                {"Type": PdfName("ObjStm"), "N": len(group), "First": len(header)}))
            if self.compress:
                stream = _compressed(stream)
            streams.append((number, stream))
        xref_number = next_number
        size = xref_number + 1

        def write(number: int, obj: PdfObject) -> None:
            entries[number] = (1, len(out), 0)
            if security is not None and number != encrypt_number:
                obj = security.encrypt_object(obj, number)
            out.extend(b"%d 0 obj\n" % number)
            if isinstance(obj, PdfStream):
                obj.write_indirect(out)
            else:
                obj.write_to(out)
            out.extend(b"\nendobj\n")

        for number in loose:
            obj = objects[number - 1]
            assert obj is not None
            write(number, obj)
        if security is not None:
            assert security.dictionary is not None and encrypt_number is not None
            write(encrypt_number, security.dictionary)
        for number, stream in streams:
            write(number, stream)
        xref_offset = len(out)
        entries[xref_number] = (1, xref_offset, 0)
        width = max(1, (max(f for _, f, _ in entries.values()).bit_length() + 7) // 8)
        rows = bytearray(b"\x00" + b"\x00" * width + b"\xff\xff")  # object 0: free, generation 65535
        for number in range(1, size):
            kind, field2, field3 = entries[number]
            rows += bytes([kind]) + field2.to_bytes(width, "big") + field3.to_bytes(2, "big")
        dictionary = PdfDictionary({"Type": PdfName("XRef"), "Size": size, "Root": root})
        if info is not None:
            dictionary["Info"] = info
        if security is not None:
            dictionary["Encrypt"] = PdfReference(encrypt_number)  # type: ignore[arg-type]
            file_id = PdfString(security.file_id, hex=True)
            dictionary["ID"] = [file_id, file_id]
        elif self.identify:
            file_id = PdfString(hashlib.md5(out).digest(), hex=True)
            dictionary["ID"] = [file_id, file_id]
        dictionary["W"] = [1, width, 2]
        xref = PdfStream(bytes(rows), dictionary)
        if self.compress:
            xref = _compressed(xref)
        out += b"%d 0 obj\n" % xref_number
        xref.write_indirect(out)
        out += b"\nendobj\nstartxref\n%d\n%%%%EOF\n" % xref_offset

    def write(self, stream: BinaryIO, root: PdfReference, info: PdfReference | None = None) -> None:
        """Write the complete file to a binary stream."""
        stream.write(self.to_bytes(root, info))

    def save(self, path: str, root: PdfReference, info: PdfReference | None = None) -> None:
        """Write the complete file to ``path``."""
        with open(path, "wb") as f:
            self.write(f, root, info)


_OBJECTS_PER_STREAM = 100


def _version(version: str) -> tuple[int, ...]:
    return tuple(int(x) for x in version.split("."))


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
