"""PDF object model, implemented from ISO 32000-1:2008 section 7.3 ("Objects").

Every object knows how to serialize itself into the byte syntax a PDF file
uses. Streams are the one exception: the spec requires them to be indirect
objects, so they can only be written by :class:`pdflib.writer.PdfWriter`.
"""

from __future__ import annotations

import math
from collections.abc import Iterable, Iterator, Mapping, MutableMapping, MutableSequence
from typing import Any, Union, overload

__all__ = [
    "PdfObject",
    "PdfNull",
    "PdfBoolean",
    "PdfInteger",
    "PdfReal",
    "PdfString",
    "PdfName",
    "PdfArray",
    "PdfDictionary",
    "PdfStream",
    "PdfReference",
    "NULL",
    "TRUE",
    "FALSE",
    "to_pdf",
    "format_real",
]


class PdfObject:
    """Base class of every PDF object."""

    __slots__ = ()

    def write_to(self, out: bytearray) -> None:
        """Append this object's PDF syntax to ``out``."""
        raise NotImplementedError

    def to_bytes(self) -> bytes:
        """Return this object's PDF syntax."""
        out = bytearray()
        self.write_to(out)
        return bytes(out)


class PdfNull(PdfObject):
    """The ``null`` object (7.3.9). Use the :data:`NULL` singleton."""

    __slots__ = ()
    _instance: "PdfNull | None" = None

    def __new__(cls) -> "PdfNull":
        if cls._instance is None:
            cls._instance = super().__new__(cls)
        return cls._instance

    def write_to(self, out: bytearray) -> None:
        out += b"null"

    def __repr__(self) -> str:
        return "NULL"


class PdfBoolean(PdfObject):
    """A boolean object (7.3.2). Use :data:`TRUE` or :data:`FALSE`."""

    __slots__ = ("value",)

    def __init__(self, value: bool) -> None:
        self.value = bool(value)

    def write_to(self, out: bytearray) -> None:
        out += b"true" if self.value else b"false"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfBoolean) and other.value == self.value

    def __hash__(self) -> int:
        return hash(("bool", self.value))

    def __repr__(self) -> str:
        return "TRUE" if self.value else "FALSE"


class PdfInteger(PdfObject):
    """An integer object (7.3.3)."""

    __slots__ = ("value",)

    def __init__(self, value: int) -> None:
        if isinstance(value, bool) or not isinstance(value, int):
            raise TypeError(f"PdfInteger needs an int, got {type(value).__name__}")
        self.value = value

    def write_to(self, out: bytearray) -> None:
        out += str(self.value).encode("ascii")

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfInteger) and other.value == self.value

    def __hash__(self) -> int:
        return hash(("int", self.value))

    def __repr__(self) -> str:
        return f"PdfInteger({self.value})"


REAL_DECIMALS = 6


def format_real(value: float) -> str:
    """Format a real number the way PDF requires: plain decimal, no exponent.

    The value is rounded to six decimal places (half-to-even on the exact
    binary value) and trailing zeros are removed. ``-0`` is written as ``0``.
    """
    if not math.isfinite(value):
        raise ValueError(f"PDF cannot represent {value!r}")
    text = f"{value:.{REAL_DECIMALS}f}"
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    if text == "-0":
        text = "0"
    return text


class PdfReal(PdfObject):
    """A real number object (7.3.3), written without exponent notation."""

    __slots__ = ("value",)

    def __init__(self, value: float) -> None:
        value = float(value)
        if not math.isfinite(value):
            raise ValueError(f"PDF cannot represent {value!r}")
        self.value = value

    def write_to(self, out: bytearray) -> None:
        out += format_real(self.value).encode("ascii")

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfReal) and other.value == self.value

    def __hash__(self) -> int:
        return hash(("real", self.value))

    def __repr__(self) -> str:
        return f"PdfReal({self.value!r})"


_LITERAL_ESCAPES = {
    ord("\\"): b"\\\\",
    ord("("): b"\\(",
    ord(")"): b"\\)",
    ord("\n"): b"\\n",
    ord("\r"): b"\\r",
    ord("\t"): b"\\t",
    ord("\b"): b"\\b",
    ord("\f"): b"\\f",
}


def _pdf_doc_encoding() -> tuple[str, ...]:
    """PDFDocEncoding (Annex D.3): Latin-1 except for these codes."""
    table = [chr(i) for i in range(256)]
    for code, char in zip(range(0x18, 0x20), "\u02d8\u02c7\u02c6\u02d9\u02dd\u02db\u02da\u02dc"):
        table[code] = char
    upper = ("\u2022\u2020\u2021\u2026\u2014\u2013\u0192\u2044\u2039\u203a\u2212\u2030\u201e\u201c\u201d"
             "\u2018\u2019\u201a\u2122\ufb01\ufb02\u0141\u0152\u0160\u0178\u017d\u0131\u0142\u0153\u0161"
             "\u017e\ufffd\u20ac")
    for code, char in zip(range(0x80, 0xA1), upper):
        table[code] = char
    table[0x7F] = table[0xAD] = "\ufffd"
    return tuple(table)


_PDF_DOC = _pdf_doc_encoding()
# For str.translate, after decoding as Latin-1: only the codes that differ.
_PDF_DOC_TABLE = {code: char for code, char in enumerate(_PDF_DOC) if char != chr(code)}


def utf16(data: bytes) -> str:
    """Decode UTF-16BE. Halves of surrogate pairs on their own and an odd last
    byte become U+FFFD each."""
    if len(data) % 2:
        return data[:-1].decode("utf-16-be", "replace") + "\ufffd"
    return data.decode("utf-16-be", "replace")


class PdfString(PdfObject):
    """A string object (7.3.4): a sequence of bytes.

    It is written as a literal string ``(...)`` unless ``hex`` is true, in
    which case it is written as a hexadecimal string ``<...>``.
    """

    __slots__ = ("value", "hex", "_text", "_latin1")

    def __init__(self, value: bytes | bytearray, hex: bool = False) -> None:
        if not isinstance(value, (bytes, bytearray)):
            raise TypeError("PdfString holds bytes; use PdfString.text() for text")
        self.value = bytes(value)
        self.hex = hex
        self._text: tuple[bytes, str] | None = None
        self._latin1: tuple[bytes, str] | None = None

    @classmethod
    def text(cls, text: str) -> "PdfString":
        """Make a text string (7.9.2.2).

        ASCII text is stored as is, since ASCII is a subset of PDFDocEncoding.
        Any other text is stored as UTF-16BE with a byte order mark.
        """
        try:
            return cls(text.encode("ascii"))
        except UnicodeEncodeError:
            return cls(b"\xfe\xff" + text.encode("utf-16-be"))

    def to_text(self) -> str:
        """Read a text string (7.9.2.2): UTF-16BE or UTF-8 after a byte order
        mark, otherwise PDFDocEncoding (Annex D.3). Bytes that are not valid
        become U+FFFD.

        The text is worked out once and kept: in a file, many objects can
        refer to one string, and each would otherwise get its own copy."""
        value = self.value
        if self._text is not None and self._text[0] is value:
            return self._text[1]
        if value[:2] == b"\xfe\xff":
            text = utf16(value[2:])
        elif value[:3] == b"\xef\xbb\xbf":
            text = value[3:].decode("utf-8", "replace")
        else:
            text = value.decode("latin-1").translate(_PDF_DOC_TABLE)
        self._text = (value, text)
        return text

    def _characters(self) -> str:
        """The bytes as characters, as in a URI; kept like :meth:`to_text`."""
        if self._latin1 is None or self._latin1[0] is not self.value:
            self._latin1 = (self.value, self.value.decode("latin-1"))
        return self._latin1[1]

    def write_to(self, out: bytearray) -> None:
        if self.hex:
            out += b"<" + self.value.hex().upper().encode("ascii") + b">"
            return
        out += b"("
        for byte in self.value:
            escaped = _LITERAL_ESCAPES.get(byte)
            if escaped is not None:
                out += escaped
            else:
                out.append(byte)
        out += b")"

    def __eq__(self, other: object) -> bool:
        # Literal and hex forms are two spellings of the same string.
        return isinstance(other, PdfString) and other.value == self.value

    def __hash__(self) -> int:
        return hash(("str", self.value))

    def __repr__(self) -> str:
        return f"PdfString({self.value!r}{', hex=True' if self.hex else ''})"


# Bytes that may appear unescaped in a name: regular characters (7.2.2)
# in the printable ASCII range, other than the escape character '#'.
_DELIMITERS = b"()<>[]{}/%"
_NAME_PLAIN = frozenset(
    b for b in range(0x21, 0x7F) if b not in _DELIMITERS and b != ord("#")
)


def decode_name(raw: bytes) -> str:
    """The value of the name with these bytes. Names are byte sequences, normally UTF-8 (7.3.5). A byte that
    is not part of UTF-8 text becomes a surrogate, U+DC80 to U+DCFF, so that two names never become one and
    the bytes can be written again."""
    return raw.decode("utf-8", "surrogateescape")


def encode_name(value: str) -> bytes:
    """The bytes of the name with this value."""
    return value.encode("utf-8", "surrogateescape")


def name_text(value: str) -> str:
    """A name's value as text to show: as Latin-1 if its bytes are not UTF-8."""
    if value.isascii() or not any("\udc80" <= c <= "\udcff" for c in value):
        return value
    return encode_name(value).decode("latin-1")


class PdfName(PdfObject):
    """A name object (7.3.5), such as ``/Type``.

    The name is given without the leading slash. Its UTF-8 bytes are written,
    with any byte that is not a regular printable character escaped as ``#XX``.
    A name in a file can hold bytes that are not UTF-8: each of those is one
    character from U+DC80 to U+DCFF in ``value``, as Python's ``surrogateescape``
    has it, and is written as the byte it was.
    """

    __slots__ = ("value",)

    def __init__(self, value: str) -> None:
        if not isinstance(value, str):
            raise TypeError(f"PdfName needs a str, got {type(value).__name__}")
        if "\x00" in value:
            raise ValueError("a PDF name cannot contain a null byte")
        self.value = value

    def write_to(self, out: bytearray) -> None:
        out += b"/"
        for byte in encode_name(self.value):
            if byte in _NAME_PLAIN:
                out.append(byte)
            else:
                out += b"#%02X" % byte

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfName) and other.value == self.value

    def __hash__(self) -> int:
        return hash(("name", self.value))

    def __repr__(self) -> str:
        return f"PdfName({self.value!r})"


class PdfReference(PdfObject):
    """A reference to an indirect object (7.3.10), written ``n g R``."""

    __slots__ = ("number", "generation")

    def __init__(self, number: int, generation: int = 0) -> None:
        if number < 1:
            raise ValueError("object numbers start at 1")
        if not 0 <= generation <= 65535:
            raise ValueError("generation must be between 0 and 65535")
        self.number = number
        self.generation = generation

    def write_to(self, out: bytearray) -> None:
        out += b"%d %d R" % (self.number, self.generation)

    def __eq__(self, other: object) -> bool:
        return (
            isinstance(other, PdfReference)
            and other.number == self.number
            and other.generation == self.generation
        )

    def __hash__(self) -> int:
        return hash(("ref", self.number, self.generation))

    def __repr__(self) -> str:
        return f"PdfReference({self.number}, {self.generation})"


NULL = PdfNull()
TRUE = PdfBoolean(True)
FALSE = PdfBoolean(False)

PdfConvertible = Union[PdfObject, None, bool, int, float, bytes, list, tuple, dict]


def to_pdf(value: Any) -> PdfObject:
    """Convert a Python value to a PDF object.

    ``None``, ``bool``, ``int``, ``float``, ``bytes``, ``list``/``tuple`` and
    ``dict`` are converted. ``str`` is refused, because it could mean either a
    name or a text string: use :class:`PdfName` or :meth:`PdfString.text`.
    """
    if isinstance(value, PdfObject):
        return value
    if value is None:
        return NULL
    if isinstance(value, bool):
        return TRUE if value else FALSE
    if isinstance(value, int):
        return PdfInteger(value)
    if isinstance(value, float):
        return PdfReal(value)
    if isinstance(value, (bytes, bytearray)):
        return PdfString(value)
    if isinstance(value, (list, tuple)):
        return PdfArray(value)
    if isinstance(value, dict):
        return PdfDictionary(value)
    if isinstance(value, str):
        raise TypeError("a str is ambiguous: use PdfName(...) or PdfString.text(...)")
    raise TypeError(f"cannot convert {type(value).__name__} to a PDF object")


def _write_direct(value: PdfObject, out: bytearray) -> None:
    if isinstance(value, PdfStream):
        raise ValueError("a stream must be an indirect object: add it to the writer and use its reference")
    value.write_to(out)


class PdfArray(PdfObject, MutableSequence):
    """An array object (7.3.6)."""

    __slots__ = ("_items",)

    def __init__(self, items: Iterable[Any] = ()) -> None:
        self._items: list[PdfObject] = [to_pdf(item) for item in items]

    @overload
    def __getitem__(self, index: int) -> PdfObject: ...
    @overload
    def __getitem__(self, index: slice) -> list[PdfObject]: ...
    def __getitem__(self, index):  # type: ignore[no-untyped-def]
        return self._items[index]

    def __setitem__(self, index, value):  # type: ignore[no-untyped-def]
        if isinstance(index, slice):
            self._items[index] = [to_pdf(v) for v in value]
        else:
            self._items[index] = to_pdf(value)

    def __delitem__(self, index):  # type: ignore[no-untyped-def]
        del self._items[index]

    def __len__(self) -> int:
        return len(self._items)

    def insert(self, index: int, value: Any) -> None:
        self._items.insert(index, to_pdf(value))

    def write_to(self, out: bytearray) -> None:
        out += b"["
        for i, item in enumerate(self._items):
            if i:
                out += b" "
            _write_direct(item, out)
        out += b"]"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfArray) and other._items == self._items

    __hash__ = None  # type: ignore[assignment]

    def __repr__(self) -> str:
        return f"PdfArray({self._items!r})"


def _key(key: Any) -> str:
    if isinstance(key, PdfName):
        return key.value
    if isinstance(key, str):
        return key
    raise TypeError(f"dictionary keys are names, got {type(key).__name__}")


class PdfDictionary(PdfObject, MutableMapping):
    """A dictionary object (7.3.7).

    Keys are names. They can be given as :class:`PdfName` or as ``str``
    (without the slash) and are always returned as ``str``. Entries keep the
    order they were added in. Setting an entry to ``None`` or :data:`NULL`
    removes it, because the spec treats a null value as an absent entry.
    """

    __slots__ = ("_entries",)

    def __init__(self, entries: Mapping[Any, Any] | Iterable[tuple[Any, Any]] = ()) -> None:
        self._entries: dict[str, PdfObject] = {}
        if isinstance(entries, PdfDictionary):
            self._entries.update(entries._entries)
            return
        items = entries.items() if isinstance(entries, Mapping) else entries
        for key, value in items:
            self[key] = value

    def __getitem__(self, key: Any) -> PdfObject:
        return self._entries[_key(key)]

    def __setitem__(self, key: Any, value: Any) -> None:
        value = to_pdf(value)
        if value is NULL:
            self._entries.pop(_key(key), None)
        else:
            self._entries[_key(key)] = value

    def __delitem__(self, key: Any) -> None:
        del self._entries[_key(key)]

    def __iter__(self) -> Iterator[str]:
        return iter(self._entries)

    def __len__(self) -> int:
        return len(self._entries)

    def __contains__(self, key: object) -> bool:
        try:
            return _key(key) in self._entries
        except TypeError:
            return False

    def write_to(self, out: bytearray) -> None:
        out += b"<<"
        for key, value in self._entries.items():
            out += b" "
            PdfName(key).write_to(out)
            out += b" "
            _write_direct(value, out)
        out += b" >>"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, PdfDictionary) and other._entries == self._entries

    __hash__ = None  # type: ignore[assignment]

    def __repr__(self) -> str:
        return f"PdfDictionary({self._entries!r})"


class PdfStream(PdfObject):
    """A stream object (7.3.8): a dictionary followed by raw bytes.

    The ``Length`` entry is filled in when the stream is written. The data is
    written exactly as given; this class applies no filters.
    """

    __slots__ = ("dictionary", "data")

    def __init__(self, data: bytes = b"", dictionary: PdfDictionary | Mapping[Any, Any] | None = None) -> None:
        if not isinstance(data, (bytes, bytearray)):
            raise TypeError("stream data must be bytes")
        self.data = bytes(data)
        if dictionary is None:
            dictionary = PdfDictionary()
        elif not isinstance(dictionary, PdfDictionary):
            dictionary = PdfDictionary(dictionary)
        self.dictionary = dictionary

    def write_to(self, out: bytearray) -> None:
        raise ValueError("a stream must be an indirect object: add it to the writer and use its reference")

    def write_indirect(self, out: bytearray) -> None:
        """Write the stream as the body of an indirect object."""
        self.dictionary["Length"] = len(self.data)
        self.dictionary.write_to(out)
        out += b"\nstream\n"
        out += self.data
        out += b"\nendstream"

    def __eq__(self, other: object) -> bool:
        return (
            isinstance(other, PdfStream)
            and other.data == self.data
            and other.dictionary == self.dictionary
        )

    __hash__ = None  # type: ignore[assignment]

    def __repr__(self) -> str:
        return f"PdfStream({len(self.data)} bytes, {self.dictionary!r})"
