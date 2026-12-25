"""Text extraction, implemented from ISO 32000-1:2008 section 9 ("Text"):
text objects and operators (9.4), text state (9.3), simple fonts and their
encodings (9.6.6, Annex D), composite fonts and CMaps (9.7), and ToUnicode
CMaps (9.10).

The extractor runs a page's content stream, works out where each piece of
text lands on the page, and then reads the pieces back in lines, top to
bottom and left to right, adding a space where a gap is wider than about
half a space. Form XObjects are followed.

Untrusted files: the work for one page is capped at
:data:`MAX_OPERATIONS` content operators and :data:`MAX_CONTENT_BYTES` bytes
of content, counting those in forms each time a form is drawn, so a file of
forms that draw each other many times over cannot run for hours, and neither
can a small form of nothing but white space drawn again and again. Past either
cap, :class:`PdfSyntaxError` is raised. Each stream (contents, form or CMap) is
decoded once per page, however often it is used.
"""

from __future__ import annotations

import math
from dataclasses import dataclass, replace
from typing import TYPE_CHECKING, Callable, Iterator

from . import _cjk
from ._encodings import ENCODINGS, NAMES
from ._standard14 import FONTS as _STANDARD14
from ._standard14 import WIN_ANSI as _WIN_ANSI_CODES
from .errors import PdfError, PdfSyntaxError
from ._unicode import is_marks, is_sign, to_logical, to_visual
from .objects import (
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
)
from .parser import Parser, _OUT_OF_RANGE, _parse_number

if TYPE_CHECKING:
    from .reader import PdfReader

__all__ = ["TextChunk", "extract_text", "extract_chunks", "parse_content", "content_operations", "MAX_OPERATIONS",
           "MAX_CONTENT_BYTES"]

#: The most content operators run to extract one page's text.
MAX_OPERATIONS = 2_000_000
#: The most bytes of content read to extract one page's text: the page's
#: content streams, and each form's content every time the form is drawn.
MAX_CONTENT_BYTES = 256 * 1024 * 1024
_MAX_FORM_DEPTH = 16
_MAX_GLYPHS = 65536  # glyphs a font remembers; a composite font has billions of codes
_MAX_STATE_DEPTH = 256

Matrix = tuple  # (a, b, c, d, e, f)
_IDENTITY: Matrix = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


def _multiply(m: Matrix, n: Matrix) -> Matrix:
    """m x n, for row-vector matrices as PDF uses them (8.3.4)."""
    a, b, c, d, e, f = m
    p, q, r, s, t, u = n
    return (a * p + b * r, a * q + b * s, c * p + d * r, c * q + d * s, e * p + f * r + t, e * q + f * s + u)


# -- content streams -----------------------------------------------------------

def parse_content(data: bytes) -> Iterator[tuple[str, list[PdfObject]]]:
    """Yield ``(operator, operands)`` for each operation in a content stream (7.8.2).

    Inline images (``BI ... ID ... EI``) are yielded as one ``BI`` operation
    whose operand is the image dictionary; the image data is skipped. Parsing
    stops quietly at malformed data, as viewers do, keeping what came before.
    """
    for op, operands, _, _ in content_operations(data):
        yield op, operands


def content_operations(data: bytes) -> Iterator[tuple[str, list[PdfObject], int, int]]:
    """As :func:`parse_content`, with where each operation starts and ends in
    ``data``: from its first operand (or its operator) to the end of its
    operator, or of the image data for ``BI``."""
    parser = Parser(data)
    operands: list[PdfObject] = []
    n = len(data)
    start = -1
    while True:
        try:
            parser.skip_whitespace()
            if parser.pos >= n:
                return
            if start < 0:
                start = parser.pos
            c = data[parser.pos]
            if c in b"/(<[":
                operands.append(parser.parse_object())
                continue
            if c in b")>]{}":
                parser.pos += 1  # a stray delimiter
                continue
            token = parser.read_token()
            number = _parse_number(token)
            if number is not None and number is not _OUT_OF_RANGE:
                operands.append(number)
                continue
            if number is _OUT_OF_RANGE:
                operands.append(PdfReal(0.0))
                continue
            operator = token.decode("latin-1")
            if operator in ("true", "false", "null"):
                operands.append(Parser(token).parse_object())
                continue
            if operator == "BI":
                image = _inline_image(parser)
                yield "BI", [image], start, parser.pos
            else:
                yield operator, operands, start, parser.pos
            operands = []
            start = -1
        except PdfError:
            return


def _inline_image(parser: Parser) -> PdfDictionary:
    """Read an inline image's dictionary and skip its data, up to and including EI (8.9.7)."""
    data = parser.data
    image = PdfDictionary()
    while True:
        parser.skip_whitespace()
        if parser.pos >= len(data):
            raise PdfSyntaxError("inline image without ID")
        if data[parser.pos] == 0x2F:  # a key
            key = parser.parse_object()
            image[key.value] = parser.parse_object()  # type: ignore[union-attr]
            continue
        token = parser.read_token()
        if token != b"ID":
            raise PdfSyntaxError("inline image without ID")
        break
    pos = parser.pos + 1  # one white-space byte follows ID
    # The data ends at EI with white space before it and white space or the end after it.
    while True:
        found = data.find(b"EI", pos)
        if found < 0:
            parser.pos = len(data)
            return image
        before = data[found - 1] if found > 0 else 0x20
        after = data[found + 2] if found + 2 < len(data) else 0x20
        if before in b"\x00\t\n\x0c\r " and after in b"\x00\t\n\x0c\r ":
            parser.pos = found + 2
            return image
        pos = found + 1


# -- CMaps ---------------------------------------------------------------------

class CMap:
    """The parts of a CMap (9.7.5, 9.10.3) text extraction needs.

    ``codespace`` gives how many bytes each code has; ``unicode`` maps codes to
    text (ToUnicode); ``cids`` maps codes to CIDs (an embedded encoding CMap).
    """

    def __init__(self) -> None:
        self.codespace: list[tuple[int, int, int]] = []  # (byte count, low, high)
        self.unicode: dict[tuple[int, int], str] = {}  # (byte count, code) -> text
        self.cid_single: dict[tuple[int, int], int] = {}
        self.cid_ranges: list[tuple[int, int, int, int]] = []  # (byte count, low, high, first CID)

    @classmethod
    def parse(cls, data: bytes) -> "CMap":
        cmap = cls()
        for operator, operands in parse_content(data):
            if operator == "endcodespacerange":
                for low, high in _groups(operands, 2):
                    if isinstance(low, PdfString) and isinstance(high, PdfString) and \
                            1 <= len(low.value) == len(high.value) <= 4:
                        cmap.codespace.append((len(low.value), _int(low.value), _int(high.value)))
            elif operator == "endbfchar":
                for src, dst in _groups(operands, 2):
                    if isinstance(src, PdfString) and 1 <= len(src.value) <= 4:
                        text = _utf16(dst)
                        if text is not None:
                            cmap.unicode[(len(src.value), _int(src.value))] = text
            elif operator == "endbfrange":
                for low, high, dst in _groups(operands, 3):
                    cmap._bf_range(low, high, dst)
            elif operator == "endcidchar":
                for src, cid in _groups(operands, 2):
                    if isinstance(src, PdfString) and 1 <= len(src.value) <= 4 and isinstance(cid, PdfInteger):
                        cmap.cid_single[(len(src.value), _int(src.value))] = cid.value
            elif operator == "endcidrange":
                for low, high, cid in _groups(operands, 3):
                    if isinstance(low, PdfString) and isinstance(high, PdfString) and \
                            1 <= len(low.value) == len(high.value) <= 4 and isinstance(cid, PdfInteger):
                        cmap.cid_ranges.append((len(low.value), _int(low.value), _int(high.value), cid.value))
        return cmap

    def _bf_range(self, low: PdfObject, high: PdfObject, dst: PdfObject) -> None:
        if not (isinstance(low, PdfString) and isinstance(high, PdfString)):
            return
        size = len(low.value)
        if not 1 <= size == len(high.value) <= 4:
            return
        # Only the last byte varies within a range (9.10.3), so a range holds at most 256 codes.
        if low.value[:-1] != high.value[:-1] or low.value[-1] > high.value[-1]:
            return
        first = _int(low.value)
        count = high.value[-1] - low.value[-1] + 1
        if isinstance(dst, PdfArray):
            for i in range(min(count, len(dst))):
                text = _utf16(dst[i])
                if text is not None:
                    self.unicode[(size, first + i)] = text
        elif isinstance(dst, PdfString) and dst.value:
            base = dst.value
            for i in range(count):
                # The last byte of the destination is incremented for each code.
                value = base[:-1] + bytes([(base[-1] + i) & 0xFF])
                text = _utf16(PdfString(value))
                if text is not None:
                    self.unicode[(size, first + i)] = text

    def code_length(self, data: bytes, pos: int) -> int:
        """How many bytes the code starting at ``data[pos]`` has (9.7.6.2)."""
        if not self.codespace:
            return 2
        for length in (1, 2, 3, 4):
            if pos + length > len(data):
                break
            value = _int(data[pos : pos + length])
            for size, low, high in self.codespace:
                if size == length and _in_range(value, low, high, length):
                    return length
        # Not in any range: use the shortest length a range has (9.7.6.3).
        return min(size for size, _, _ in self.codespace)

    def cid(self, size: int, code: int) -> int | None:
        cid = self.cid_single.get((size, code))
        if cid is not None:
            return cid
        for range_size, low, high, first in self.cid_ranges:
            if range_size == size and low <= code <= high:
                return first + code - low
        return None


def _in_range(value: int, low: int, high: int, length: int) -> bool:
    """A code space range is checked byte by byte (9.7.6.2)."""
    for shift in range(8 * (length - 1), -1, -8):
        byte = (value >> shift) & 0xFF
        if not (low >> shift) & 0xFF <= byte <= (high >> shift) & 0xFF:
            return False
    return True


def _groups(items: list[PdfObject], size: int) -> Iterator[tuple[PdfObject, ...]]:
    for i in range(0, len(items) - size + 1, size):
        yield tuple(items[i : i + size])


def _int(data: bytes) -> int:
    return int.from_bytes(data, "big")


def _utf16(obj: PdfObject) -> str | None:
    """A ToUnicode destination: UTF-16BE bytes (9.10.3); a name gives a glyph name."""
    if isinstance(obj, PdfString):
        value = obj.value
        if len(value) % 2:
            value = value + b"\x00"
        return value.decode("utf-16-be", errors="replace")
    if isinstance(obj, PdfName):
        return _glyph_text(obj.value)
    return None


def _glyph_text(name: str) -> str | None:
    """The text for a glyph name: from the table, or uniXXXX / uXXXX[XX] (Annex D, AGL rules)."""
    cp = NAMES.get(name)
    if cp is not None:
        return chr(cp)
    base = name.split(".", 1)[0]  # 'a.sc' is a variant of 'a'
    if base != name:
        cp = NAMES.get(base)
        if cp is not None:
            return chr(cp)
    if base.startswith("uni") and len(base) >= 7 and (len(base) - 3) % 4 == 0:
        chars = []
        for i in range(3, len(base), 4):
            part = base[i : i + 4]
            if not _is_hex(part):
                return None
            value = int(part, 16)
            if 0xD800 <= value <= 0xDFFF:
                return None
            chars.append(chr(value))
        return "".join(chars)
    if base.startswith("u") and 5 <= len(base) <= 7 and _is_hex(base[1:]):
        value = int(base[1:], 16)
        if value <= 0x10FFFF and not 0xD800 <= value <= 0xDFFF:
            return chr(value)
    return None


def _is_hex(text: str) -> bool:
    return bool(text) and all(c in "0123456789ABCDEF" for c in text)


# -- fonts -----------------------------------------------------------------------

_STANDARD_ALIASES = {
    "Arial": "Helvetica", "Arial,Bold": "Helvetica-Bold", "Arial,Italic": "Helvetica-Oblique",
    "Arial,BoldItalic": "Helvetica-BoldOblique", "TimesNewRoman": "Times-Roman",
    "TimesNewRoman,Bold": "Times-Bold", "TimesNewRoman,Italic": "Times-Italic",
    "TimesNewRoman,BoldItalic": "Times-BoldItalic", "CourierNew": "Courier",
    "CourierNew,Bold": "Courier-Bold", "CourierNew,Italic": "Courier-Oblique",
    "CourierNew,BoldItalic": "Courier-BoldOblique",
}


def _parse_cmap(reader: "PdfReader", stream: PdfStream) -> "CMap | None":
    """An embedded CMap; None if it cannot be read."""
    try:
        return CMap.parse(reader.decode_stream(stream))
    except PdfError:
        return None


class _Font:
    """What extraction needs from a font: code lengths, text and widths."""

    def __init__(self, reader: "PdfReader", font: PdfDictionary,
                 cmap: "Callable[[PdfStream], CMap | None] | None" = None) -> None:
        r = reader.resolve
        if cmap is None:
            cmap = lambda stream: _parse_cmap(reader, stream)  # noqa: E731
        self._glyphs: dict[tuple[int, int], tuple[str, float, bool]] = {}
        self.composite = font.get("Subtype") == PdfName("Type0")
        self.to_unicode: CMap | None = None
        to_unicode = r(font.get("ToUnicode"))
        if isinstance(to_unicode, PdfStream):
            self.to_unicode = cmap(to_unicode)
        # Glyph space to text space: 1/1000, except Type 3 fonts, which give a FontMatrix.
        self.scale = 0.001
        if font.get("Subtype") == PdfName("Type3"):
            matrix = r(font.get("FontMatrix"))
            if isinstance(matrix, PdfArray) and len(matrix) == 6:
                value = _number(r(matrix[0]))
                if value is not None and math.isfinite(value):
                    self.scale = value
        if self.composite:
            self._init_composite(reader, font, cmap)
        else:
            self._init_simple(reader, font)

    # simple fonts (9.6)

    def _init_simple(self, reader: "PdfReader", font: PdfDictionary) -> None:
        r = reader.resolve
        base_font = r(font.get("BaseFont"))
        name = base_font.value if isinstance(base_font, PdfName) else ""
        if len(name) > 7 and name[6] == "+":  # a subset prefix, such as ABCDEF+
            name = name[7:]
        standard = _STANDARD_ALIASES.get(name, name)
        self.standard = _STANDARD14.get(standard)

        # The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding.
        if standard == "Symbol":
            table = list(ENCODINGS["Symbol"])
        elif standard == "ZapfDingbats":
            table = [0] * 256
        else:
            table = list(ENCODINGS["Standard"])
        encoding = r(font.get("Encoding"))
        differences = None
        if isinstance(encoding, PdfDictionary):
            base = r(encoding.get("BaseEncoding"))
            if isinstance(base, PdfName):
                table = self._base(base.value, table)
            differences = r(encoding.get("Differences"))
        elif isinstance(encoding, PdfName):
            table = self._base(encoding.value, table)
        self.codes = [chr(v) if v else "" for v in table]
        if isinstance(differences, PdfArray):
            code = 0
            for item in differences:
                item = r(item)
                if isinstance(item, PdfInteger):
                    code = item.value
                elif isinstance(item, PdfName):
                    if 0 <= code <= 255:
                        self.codes[code] = _glyph_text(item.value) or ""
                    code += 1

        self.widths: dict[int, float] = {}
        first = r(font.get("FirstChar"))
        widths = r(font.get("Widths"))
        if isinstance(first, PdfInteger) and isinstance(widths, PdfArray):
            for i, w in enumerate(widths):
                value = _number(r(w))
                if value is not None and 0 <= first.value + i <= 255:
                    self.widths[first.value + i] = value
        self.missing_width = 0.0
        descriptor = r(font.get("FontDescriptor"))
        if isinstance(descriptor, PdfDictionary):
            value = _number(r(descriptor.get("MissingWidth")))
            if value is not None:
                self.missing_width = value

    @staticmethod
    def _base(name: str, default: list[int]) -> list[int]:
        key = {"StandardEncoding": "Standard", "WinAnsiEncoding": "WinAnsi",
               "MacRomanEncoding": "MacRoman"}.get(name)
        return list(ENCODINGS[key]) if key else default

    # composite fonts (9.7)

    def _init_composite(self, reader: "PdfReader", font: PdfDictionary,
                        cmap: "Callable[[PdfStream], CMap | None]") -> None:
        r = reader.resolve
        self.encoding: CMap | None = None
        self.identity = True
        self.predefined: str | None = None  # the codes' encoding, for a predefined CJK CMap
        encoding = r(font.get("Encoding"))
        if isinstance(encoding, PdfStream):
            self.encoding = cmap(encoding)
            self.identity = self.encoding is None
        elif isinstance(encoding, PdfName):
            name = encoding.value
            self.identity = name in ("Identity-H", "Identity-V")
            # Other predefined CMaps (9.7.5.2, Table 118): the codes are text in a known encoding.
            self.predefined = None if self.identity else _cjk.kind(name)
        self.default_width = 1000.0
        self.cid_widths: dict[int, float] = {}
        self.cid_width_ranges: list[tuple[int, int, float]] = []
        descendants = r(font.get("DescendantFonts"))
        descendant = r(descendants[0]) if isinstance(descendants, PdfArray) and len(descendants) else None
        if isinstance(descendant, PdfDictionary):
            dw = _number(r(descendant.get("DW")))
            if dw is not None:
                self.default_width = dw
            w = r(descendant.get("W"))
            if isinstance(w, PdfArray):
                self._parse_w(reader, w)

    def _parse_w(self, reader: "PdfReader", w: PdfArray) -> None:
        """The W array (9.7.4.3): ``c [w1 w2 ...]`` or ``c_first c_last w``."""
        items = [reader.resolve(x) for x in w]
        i = 0
        while i + 1 < len(items):
            first = items[i]
            if not isinstance(first, PdfInteger):
                break
            following = items[i + 1]
            if isinstance(following, PdfArray):
                for j, value in enumerate(following):
                    number = _number(reader.resolve(value))
                    if number is not None:
                        self.cid_widths.setdefault(first.value + j, number)
                i += 2
            elif i + 2 < len(items) and isinstance(following, PdfInteger):
                number = _number(items[i + 2])
                if number is not None:
                    self.cid_width_ranges.append((first.value, following.value, number))
                i += 3
            else:
                break

    # common

    def split(self, data: bytes) -> list[tuple[int, int]]:
        """The codes in a string, as (byte count, code)."""
        if not self.composite:
            return [(1, b) for b in data]
        codes = []
        pos = 0
        cmap = self.encoding
        while pos < len(data):
            if cmap is not None:
                length = cmap.code_length(data, pos)
            elif self.predefined is not None:
                length = _cjk.code_length(self.predefined, data, pos)
            else:
                length = 2
            length = max(1, min(length, len(data) - pos))
            codes.append((length, _int(data[pos : pos + length])))
            pos += length
        return codes

    def text(self, size: int, code: int) -> str:
        if self.to_unicode is not None:
            text = self.to_unicode.unicode.get((size, code))
            if text is not None:
                return text
        if not self.composite:
            return self.codes[code]
        if self.predefined is not None:
            return _cjk.decode(self.predefined, code.to_bytes(size, "big"))
        return ""

    def width(self, size: int, code: int) -> float:
        """The glyph's advance in text space units (before the font size)."""
        if not self.composite:
            w = self.widths.get(code)
            if w is None:
                if self.standard is not None:
                    w = float(self._standard_width(code))
                else:
                    w = self.missing_width
            return w * self.scale
        cid = code
        if not self.identity and self.encoding is not None:
            found = self.encoding.cid(size, code)
            cid = found if found is not None else 0
        elif not self.identity:
            return self.default_width * self.scale  # a predefined CMap: the CID is not known
        w = self.cid_widths.get(cid)
        if w is None:
            w = self.default_width
            for low, high, value in self.cid_width_ranges:
                if low <= cid <= high:
                    w = value
                    break
        return w * self.scale

    def _standard_width(self, code: int) -> int:
        """Width from the standard 14 metrics, which are indexed by WinAnsi code (or built-in code)."""
        symbolic, _, _, _, _, widths = self.standard
        if symbolic:
            return widths[code]
        char = self.codes[code]
        if len(char) == 1:
            win = _WIN_ANSI_CODES.get(ord(char))
            if win is not None:
                return widths[win]
        return 0

    def is_space(self, size: int, code: int) -> bool:
        """Word spacing applies to the single-byte code 32 (9.3.3)."""
        return size == 1 and code == 32

    def glyph(self, size: int, code: int) -> tuple[str, float, bool]:
        """A code's text, width and whether word spacing applies, worked out once
        for each of the first :data:`_MAX_GLYPHS` codes the font shows."""
        key = (size, code)
        found = self._glyphs.get(key)
        if found is None:
            found = (self.text(size, code), self.width(size, code), self.is_space(size, code))
            if len(self._glyphs) < _MAX_GLYPHS:
                self._glyphs[key] = found
        return found


def _number(obj: PdfObject | None) -> float | None:
    if isinstance(obj, PdfInteger):
        return float(obj.value)
    if isinstance(obj, PdfReal):
        return obj.value
    return None


# -- running content ---------------------------------------------------------------

@dataclass(frozen=True)
class TextChunk:
    """A run of text as placed on the page, in default user space (points).

    ``x``, ``y`` is where the first glyph's baseline starts and ``end_x``,
    ``end_y`` where the last glyph's advance ends. ``size`` is the font size
    as it appears on the page, and ``space_width`` the width of a space in
    the chunk's font, also on the page.
    """

    #: The characters from left to right, so right-to-left text starts with its end.
    text: str
    x: float
    y: float
    end_x: float
    end_y: float
    size: float
    space_width: float


class _TextState:
    __slots__ = ("font", "size", "char_spacing", "word_spacing", "scale", "leading", "rise")

    def __init__(self) -> None:
        self.font: _Font | None = None
        self.size = 0.0
        self.char_spacing = 0.0
        self.word_spacing = 0.0
        self.scale = 1.0
        self.leading = 0.0
        self.rise = 0.0

    def copy(self) -> "_TextState":
        other = _TextState()
        for slot in self.__slots__:
            setattr(other, slot, getattr(self, slot))
        return other


#: Operators that go to another line.
_MOVES = frozenset(("BT", "Td", "TD", "Tm", "T*", "'", '"', "cm", "Q"))


class _Extractor:
    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.chunks: list[TextChunk] = []
        # For each chunk, the marked content it is in: the form's object number (0 for the page), and the MCID.
        self.marks: list[tuple[int, int] | None] = []
        # And the line it is shown on, a number for each time the content moves to one; and how far text rise
        # moves it from that line.
        self.places: list[tuple[int, float, float]] = []
        self._line = 0
        self._open: list[tuple[int, int] | None] = []  # of the marked content open now
        # The replacement text in force (14.9.4): how many marks were open before its own, and the text; and
        # the chunk that has it, once something is shown.
        self._actual: tuple[int, str] | None = None
        self._actual_chunk = -1
        self.operations = 0
        self.content_bytes = 0
        self._fonts: dict[int, _Font | None] = {}  # by id of the font dictionary
        self._form_stack: list[int] = []
        # Decoded streams and parsed CMaps, by id of the stream (kept with it, so the id stays its own).
        self._decoded: dict[int, tuple[PdfStream, bytes | None]] = {}
        self._cmaps: dict[int, tuple[PdfStream, CMap | None]] = {}

    def count_bytes(self, size: int) -> None:
        self.content_bytes += size
        if self.content_bytes > MAX_CONTENT_BYTES:
            raise PdfSyntaxError(f"page content runs more than {MAX_CONTENT_BYTES} bytes")

    def decoded(self, stream: PdfStream) -> bytes | None:
        """A stream's data, decoded the first time it is asked for; None if it cannot be."""
        entry = self._decoded.get(id(stream))
        if entry is None:
            try:
                data: bytes | None = self.reader.decode_stream(stream)
            except PdfError:
                data = None
            entry = self._decoded[id(stream)] = (stream, data)
        return entry[1]

    def cmap(self, stream: PdfStream) -> CMap | None:
        entry = self._cmaps.get(id(stream))
        if entry is None:
            entry = self._cmaps[id(stream)] = (stream, _parse_cmap(self.reader, stream))
        return entry[1]

    def run(self, data: bytes, resources: PdfDictionary | None, ctm: Matrix) -> None:
        r = self.reader.resolve
        stack: list[tuple[Matrix, _TextState]] = []
        ts = _TextState()
        tm: Matrix = _IDENTITY
        tlm: Matrix = _IDENTITY
        self.count_bytes(len(data))
        base = len(self._open)
        for op, args in parse_content(data):
            self.operations += 1
            if self.operations > MAX_OPERATIONS:
                raise PdfSyntaxError(f"page content runs more than {MAX_OPERATIONS} operators")
            if op in _MOVES:
                self._line += 1
            if op == "q":
                if len(stack) < _MAX_STATE_DEPTH:
                    stack.append((ctm, ts.copy()))
            elif op == "Q":
                if stack:
                    ctm, ts = stack.pop()
            elif op == "cm":
                m = _matrix(args)
                if m is not None:
                    ctm = _multiply(m, ctm)
            elif op == "BT":
                tm = tlm = _IDENTITY
            elif op == "Tf":
                if len(args) >= 2 and isinstance(args[-2], PdfName):
                    ts.font = self._font(resources, args[-2].value)
                    size = _number(args[-1])
                    ts.size = size if size is not None else 0.0
            elif op in ("Tc", "Tw", "Tz", "TL", "Ts"):
                value = _number(args[-1]) if args else None
                if value is not None:
                    if op == "Tc":
                        ts.char_spacing = value
                    elif op == "Tw":
                        ts.word_spacing = value
                    elif op == "Tz":
                        ts.scale = value / 100
                    elif op == "TL":
                        ts.leading = value
                    else:
                        ts.rise = value
            elif op in ("Td", "TD"):
                nums = _numbers(args, 2)
                if nums is not None:
                    if op == "TD":
                        ts.leading = -nums[1]
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, nums[0], nums[1]), tlm)
            elif op == "Tm":
                m = _matrix(args)
                if m is not None:
                    tlm = tm = m
            elif op == "T*":
                tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
            elif op in ("Tj", "'", '"', "TJ"):
                if op == "'":
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                elif op == '"':
                    nums = _numbers(args[:2], 2) if len(args) >= 3 else None
                    if nums is not None:
                        ts.word_spacing, ts.char_spacing = nums
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                if not args:
                    continue
                if op == "TJ":
                    items = args[-1]
                    if not isinstance(items, PdfArray):
                        continue
                    for item in items:
                        if isinstance(item, PdfString):
                            tm = self._show(item.value, ts, tm, ctm)
                        else:
                            adjust = _number(item)
                            if adjust is not None and ts.font is not None:
                                tx = -adjust / 1000 * ts.size * ts.scale
                                tm = _multiply((1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                elif isinstance(args[-1], PdfString):
                    tm = self._show(args[-1].value, ts, tm, ctm)
            elif op == "Do":
                if args and isinstance(args[-1], PdfName):
                    self._form(resources, args[-1].value, ctm)
            elif op in ("BMC", "BDC"):
                mark = self._mcid(resources, args[-1]) if op == "BDC" and args else None
                if self._actual is None and op == "BDC" and args:
                    text = self._actual_text(resources, args[-1])
                    if text is not None:
                        self._actual, self._actual_chunk = (len(self._open), text), -1
                self._open.append(mark if mark is not None else self._open[-1] if self._open else None)
            elif op == "EMC":
                if len(self._open) > base:
                    self._open.pop()
                    self._close_actual()
        del self._open[base:]
        self._close_actual()

    def _close_actual(self) -> None:
        if self._actual is not None and len(self._open) <= self._actual[0]:
            self._actual = None

    def _properties(self, resources: PdfDictionary | None, properties: PdfObject) -> PdfObject | None:
        """A property list, given itself or by its name in the resources."""
        r = self.reader.resolve
        if isinstance(properties, PdfName):
            lists = r(resources.get("Properties")) if resources is not None else None
            return r(lists.get(properties.value)) if isinstance(lists, PdfDictionary) else None
        return properties

    def _actual_text(self, resources: PdfDictionary | None, properties: PdfObject) -> str | None:
        """The text that marked content stands for, if its property list says so."""
        found = self._properties(resources, properties)
        text = self.reader.resolve(found.get("ActualText")) if isinstance(found, PdfDictionary) else None
        if not isinstance(text, PdfString):
            return None
        self.count_bytes(len(text.value))  # a short name may stand for a long text, any number of times
        return text.to_text()

    def _mcid(self, resources: PdfDictionary | None, properties: PdfObject) -> tuple[int, int] | None:
        """The marked content a property list, or the name of one, identifies (14.7.4.2)."""
        r = self.reader.resolve
        properties = self._properties(resources, properties)  # type: ignore[assignment]
        mcid = r(properties.get("MCID")) if isinstance(properties, PdfDictionary) else None
        if not isinstance(mcid, PdfInteger):
            return None
        return self._form_stack[-1] if self._form_stack else 0, mcid.value

    def _show(self, data: bytes, ts: _TextState, tm: Matrix, ctm: Matrix) -> Matrix:
        font = ts.font
        if font is None:
            return tm
        codes = font.split(data)
        if not codes:
            return tm
        size_matrix = (ts.size * ts.scale, 0.0, 0.0, ts.size, 0.0, ts.rise)
        start = _multiply(_multiply(size_matrix, tm), ctm)
        parts = []
        glyph, size, scale = font.glyph, ts.size, ts.scale
        char_spacing, word_spacing = ts.char_spacing, ts.word_spacing
        a, b, c, d, e, f = tm
        for length, code in codes:
            text, width, space = glyph(length, code)
            parts.append(text if len(text) < 2 else to_visual(text))
            tx = (width * size + (char_spacing + (word_spacing if space else 0.0))) * scale
            # tm = _multiply((1, 0, 0, 1, tx, 0), tm), written out: the same arithmetic, without a call a glyph.
            a, b, c, d, e, f = (1.0 * a + 0.0 * c, 1.0 * b + 0.0 * d, 0.0 * a + 1.0 * c, 0.0 * b + 1.0 * d,
                                tx * a + 0.0 * c + e, tx * b + 0.0 * d + f)
        tm = (a, b, c, d, e, f)
        end = _multiply(_multiply(size_matrix, tm), ctm)
        # The size on the page: the length of the text space's vertical unit.
        size = math.hypot(start[2], start[3])
        space = font.width(1, 32) if not font.composite else 0.0
        if space <= 0:
            space = 0.25 * (1000 * font.scale if font.scale > 0 else 1)
        space_width = space * math.hypot(start[0], start[1])
        text = "".join(parts)
        rise_x, rise_y = ts.rise * (tm[2] * ctm[0] + tm[3] * ctm[2]), ts.rise * (tm[2] * ctm[1] + tm[3] * ctm[3])
        if self._actual is not None:
            if self._actual_chunk >= 0:  # the text is there already
                self._widen(self._actual_chunk, start[4] - rise_x, start[5] - rise_y, end[4] - rise_x, end[5] - rise_y)
                return tm
            text = to_visual(self._actual[1])
            self._actual_chunk = len(self.chunks)
        self.chunks.append(TextChunk(text, start[4], start[5], end[4], end[5], size, space_width))
        self.marks.append(self._open[-1] if self._open else None)
        self.places.append((self._line, rise_x, rise_y))
        return tm

    def _widen(self, index: int, x: float, y: float, end_x: float, end_y: float) -> None:
        """Make a chunk reach from (x, y) to (end_x, end_y) too, places on the line itself, if they are on its line."""
        chunk = self.chunks[index]
        _, rise_x, rise_y = self.places[index]
        x, y, end_x, end_y = x + rise_x, y + rise_y, end_x + rise_x, end_y + rise_y
        dx, dy = end_x - x, end_y - y
        length = math.sqrt(dx * dx + dy * dy)
        if length <= 1e-9:
            return  # a mark
        ox, oy = dx / length, dy / length
        if abs(ox * (y - chunk.y) - oy * (x - chunk.x)) > 0.5 * chunk.size:
            return
        if ox * (x - chunk.x) + oy * (y - chunk.y) < 0:
            chunk = replace(chunk, x=x, y=y)
        if ox * (end_x - chunk.end_x) + oy * (end_y - chunk.end_y) > 0:
            chunk = replace(chunk, end_x=end_x, end_y=end_y)
        self.chunks[index] = chunk

    def pieces(self) -> list[tuple[TextChunk, tuple[int, int] | None]]:
        """The chunks, each with its marked content, where those that one line of the
        content shows without a space between them are one, on the line itself: marks
        go back over their letter, and connected letters may be above the line."""
        out: list[tuple[TextChunk, tuple[int, int] | None]] = []
        texts: list[list[str]] = []  # of each piece
        waiting: list[int] = []  # marks shown before the letter they are on
        last: tuple[int, tuple[int, int] | None] | None = None  # the line and marked content of the last piece
        end = 0.0  # where that ends, along the line from where it started
        for i in range(len(self.chunks) + 1):
            place = (self.places[i][0], self.marks[i]) if i < len(self.chunks) else None
            if waiting and (self.places[waiting[0]][0], self.marks[waiting[0]]) != place:  # no letter came
                out.append((self._on_line(waiting[0]), self.marks[waiting[0]]))
                texts.append([self.chunks[k].text for k in waiting])
                waiting = []
                last = None
            if place is None or not self.chunks[i].text:
                continue
            chunk = self._on_line(i)
            dx, dy = chunk.end_x - chunk.x, chunk.end_y - chunk.y
            width = math.sqrt(dx * dx + dy * dy)
            is_mark = width <= 1e-9 or is_marks(chunk.text)
            if last == place:
                first = out[-1][0]
                dx, dy = first.end_x - first.x, first.end_y - first.y
                length = math.sqrt(dx * dx + dy * dy)
                ox, oy = dx / length, dy / length
                start = ox * (chunk.x - first.x) + oy * (chunk.y - first.y)
                if 0.0 <= start <= end + chunk.space_width * 0.5:
                    if start + width > end and not is_mark:
                        end = start + width
                        out[-1] = replace(first, end_x=chunk.end_x, end_y=chunk.end_y), place[1]
                    texts[-1] += [*(self.chunks[k].text for k in waiting), chunk.text]
                    waiting = []
                    continue
            if is_mark:
                waiting.append(i)
                continue
            out.append((chunk, place[1]))
            texts.append([*(self.chunks[k].text for k in waiting), chunk.text])
            waiting = []
            last, end = place, width
        return [(replace(chunk, text="".join(text)), mark) for (chunk, mark), text in zip(out, texts)]

    def _on_line(self, index: int) -> TextChunk:
        """A chunk as it would be without text rise."""
        chunk = self.chunks[index]
        _, x, y = self.places[index]
        if x == 0.0 and y == 0.0:
            return chunk
        return replace(chunk, x=chunk.x - x, y=chunk.y - y, end_x=chunk.end_x - x, end_y=chunk.end_y - y)

    def _font(self, resources: PdfDictionary | None, name: str) -> _Font | None:
        r = self.reader.resolve
        fonts = r(resources.get("Font")) if resources is not None else None
        if not isinstance(fonts, PdfDictionary):
            return None
        font = r(fonts.get(name))
        if not isinstance(font, PdfDictionary):
            return None
        key = id(font)
        if key not in self._fonts:
            try:
                self._fonts[key] = _Font(self.reader, font, self.cmap)
            except PdfError:
                self._fonts[key] = None
        return self._fonts[key]

    def _form(self, resources: PdfDictionary | None, name: str, ctm: Matrix) -> None:
        r = self.reader.resolve
        xobjects = r(resources.get("XObject")) if resources is not None else None
        if not isinstance(xobjects, PdfDictionary):
            return
        ref = xobjects.get(name)
        form = r(ref)
        if not isinstance(form, PdfStream) or form.dictionary.get("Subtype") != PdfName("Form"):
            return
        key = ref.number if isinstance(ref, PdfReference) else -1
        if key in self._form_stack or len(self._form_stack) >= _MAX_FORM_DEPTH:
            return  # a form that draws itself, or nesting too deep
        matrix = form_matrix(self.reader, form)
        own = r(form.dictionary.get("Resources"))
        data = self.decoded(form)
        if data is None:
            return
        self._form_stack.append(key)
        try:
            self.run(data, own if isinstance(own, PdfDictionary) else resources, _multiply(matrix, ctm))
        finally:
            self._form_stack.pop()


def _numbers(args: list[PdfObject], count: int) -> list[float] | None:
    if len(args) < count:
        return None
    values = [_number(a) for a in args[-count:]]
    if any(v is None for v in values):
        return None
    return values  # type: ignore[return-value]


def _matrix(args: list[PdfObject]) -> Matrix | None:
    values = _numbers(args, 6)
    return tuple(values) if values is not None else None


def form_matrix(reader: "PdfReader", form: PdfStream) -> Matrix:
    """A form's matrix: the first six numbers of its ``Matrix`` array (8.10.2)."""
    array = reader.resolve(form.dictionary.get("Matrix"))
    values = [reader.resolve(array[i]) for i in range(6)] if isinstance(array, PdfArray) and len(array) >= 6 else []
    return _matrix(values) or _IDENTITY


# -- reading order ---------------------------------------------------------------------

def _layout(chunks: list[TextChunk]) -> str:
    """Put chunks in reading order: by direction, then lines top to bottom, then left to right."""
    placed = []
    for index, chunk in enumerate(chunks):
        if not chunk.text:
            continue
        dx, dy = chunk.end_x - chunk.x, chunk.end_y - chunk.y
        length = math.hypot(dx, dy)
        ox, oy = (dx / length, dy / length) if length > 1e-9 else (1.0, 0.0)
        # Text direction in whole degrees, so slightly rotated text shares a direction.
        # (floor(x + 0.5) and the + 0.0 below give the same results in Java and .NET,
        # whose rounding and ordering of -0.0 differ from Python's.)
        direction = math.floor(math.atan2(oy, ox) * 180.0 / math.pi + 0.5) % 360
        # Distance from the line through the origin, perpendicular to the text: lines.
        perpendicular = ox * chunk.y - oy * chunk.x
        start = ox * chunk.x + oy * chunk.y + 0.0
        end = ox * chunk.end_x + oy * chunk.end_y + 0.0
        placed.append((direction, 0.0 - perpendicular + 0.0, start, index, end, chunk))
    placed.sort(key=lambda p: (p[0], p[1], p[2], p[3]))

    lines: list[list[tuple]] = []
    line_direction = None
    line_position = 0.0
    line_size = 0.0
    for item in placed:
        direction, position, _, _, _, chunk = item
        tolerance = max(line_size, chunk.size) * 0.5
        if lines and direction == line_direction and position - line_position <= tolerance:
            lines[-1].append(item)
            line_size = max(line_size, chunk.size)
        else:
            lines.append([item])
            line_direction, line_position, line_size = direction, position, chunk.size

    out = []
    for line in lines:
        line.sort(key=lambda p: (p[2], p[3]))
        text = ""
        previous_end = None
        for _, _, start, _, end, chunk in line:
            if previous_end is not None and text and not text.endswith(" ") and not chunk.text.startswith(" "):
                if start - previous_end > chunk.space_width * 0.5 and not is_sign(ord(chunk.text[0])):
                    text += " "
            text += chunk.text
            previous_end = end if previous_end is None else max(previous_end, end)
        out.append(to_logical(text))
    return "\n".join(out)


def extract_chunks(reader: "PdfReader", page: PdfDictionary) -> list[TextChunk]:
    """The text on a page, as chunks in the order the content draws them."""
    return _extract(reader, page).chunks


def _extract(reader: "PdfReader", page: PdfDictionary) -> _Extractor:
    resources = _inherited(reader, page, "Resources")
    extractor = _Extractor(reader)
    extractor.run(page_content(reader, page), resources if isinstance(resources, PdfDictionary) else None, _IDENTITY)
    return extractor


def page_content(reader: "PdfReader", page: PdfDictionary) -> bytes:
    """A page's content streams as one (7.8.2)."""
    contents = reader.resolve(page.get("Contents"))
    data = bytearray()
    decoded: dict[int, tuple[PdfStream, bytes]] = {}  # a page may list one stream many times
    for item in contents if isinstance(contents, PdfArray) else [contents]:
        stream = reader.resolve(item)
        if isinstance(stream, PdfStream):
            if id(stream) not in decoded:
                decoded[id(stream)] = (stream, reader.decode_stream(stream))
            part = decoded[id(stream)][1]
            if len(data) + len(part) + 1 > MAX_CONTENT_BYTES:
                raise PdfSyntaxError(f"page content runs more than {MAX_CONTENT_BYTES} bytes")
            data += part
            data += b"\n"  # streams split at token boundaries
    return bytes(data)


def extract_text(reader: "PdfReader", page: PdfDictionary) -> str:
    """The text on a page, in reading order, one line per line of text."""
    return _layout([chunk for chunk, _ in _extract(reader, page).pieces()])


def _inherited(reader: "PdfReader", page: PdfDictionary, key: str) -> PdfObject | None:
    node: PdfObject | None = page
    seen: set[int] = set()
    for _ in range(64):
        if not isinstance(node, PdfDictionary):
            return None
        if key in node:
            return reader.resolve(node[key])
        parent = node.get("Parent")
        if not isinstance(parent, PdfReference) or parent.number in seen:
            return None
        seen.add(parent.number)
        node = reader.resolve(parent)
    return None
