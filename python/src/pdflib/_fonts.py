"""What reading text needs from the fonts of a page (ISO 32000-1:2008): the
codes in a string, their text and their widths. Simple fonts and their
encodings (9.6), and composite fonts (9.7).

Fonts may share large arrays, and a file can hold very many fonts, so a font
looks up only what the text shown with it needs.
"""

from __future__ import annotations

import math
from itertools import chain
from struct import unpack
from typing import TYPE_CHECKING, Iterable, Iterator

from . import _cjk
from ._cmap import IDENTITY, CMap, Ranges, code_key, predefined
from ._encodings import ENCODINGS
from ._glyph_names import glyph_text
from ._programs import Program
from ._standard14 import FONTS as _STANDARD14
from ._standard14 import WIN_ANSI as _WIN_ANSI_CODES
from ._unicode import to_visual
from .errors import PdfError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfStream, PdfString, utf16

if TYPE_CHECKING:
    from .reader import PdfReader
    from .text import _Extractor

_MAX_GLYPHS = 1 << 16  # glyphs the fonts of a page remember; a composite font has billions of codes
_AT_ONCE = 1 << 16  # bytes of a string whose glyphs are listed at once
_NONSYMBOLIC = 1 << 5  # the flag of a font descriptor for fonts with the usual Latin letters

_STANDARD_ALIASES = {
    "Arial": "Helvetica", "Arial,Bold": "Helvetica-Bold", "Arial,Italic": "Helvetica-Oblique",
    "Arial,BoldItalic": "Helvetica-BoldOblique", "TimesNewRoman": "Times-Roman",
    "TimesNewRoman,Bold": "Times-Bold", "TimesNewRoman,Italic": "Times-Italic",
    "TimesNewRoman,BoldItalic": "Times-BoldItalic", "CourierNew": "Courier",
    "CourierNew,Bold": "Courier-Bold", "CourierNew,Italic": "Courier-Oblique",
    "CourierNew,BoldItalic": "Courier-BoldOblique",
}
# The text of the 256 codes of each encoding a simple font can start from.
_TABLES = {name: tuple(chr(cp) if cp else "" for cp in ENCODINGS[key]) for name, key in (
    ("StandardEncoding", "Standard"), ("WinAnsiEncoding", "WinAnsi"), ("MacRomanEncoding", "MacRoman"))}
_OWN_TABLES = {name: tuple(chr(cp) if cp else "" for cp in ENCODINGS[name]) for name in ("Symbol", "ZapfDingbats")}
_NO_TABLE = ("",) * 256

#: A code's number of bytes, its text as seen from left to right, its width in
#: text space before the font size, whether word spacing applies to it (9.3.3),
#: and the length of its text in UTF-16 if that is more than one, else 0.
Glyph = tuple[int, str, float, bool, int]


def number(obj: PdfObject | None) -> float | None:
    if isinstance(obj, PdfInteger):
        return float(obj.value)
    if isinstance(obj, PdfReal):
        return obj.value
    return None


class Font:
    """A font as extraction sees it, for one page."""

    def __init__(self, reader: "PdfReader", font: PdfDictionary, page: "_Extractor") -> None:
        r = reader.resolve
        self._reader = reader
        self._page = page
        self._known: dict[int, Glyph] = {}
        self.composite = font.get("Subtype") == PdfName("Type0")
        self._described = font  # the dictionary that has the font descriptor
        self._program: Program | None = None  # what the font's own program says, read when a text needs it
        self._program_wanted = True
        to_unicode = r(font.get("ToUnicode"))
        self._to_unicode = page.cmap(to_unicode) if isinstance(to_unicode, PdfStream) else None
        # Some files name a CMap where a stream should be: the codes are UTF-16.
        self._utf16 = isinstance(to_unicode, PdfName) and to_unicode.value.startswith("Identity")
        # Glyph space to text space: 1/1000, except Type 3 fonts, which give a FontMatrix.
        self.scale = 0.001
        if font.get("Subtype") == PdfName("Type3"):
            matrix = r(font.get("FontMatrix"))
            if isinstance(matrix, PdfArray) and len(matrix) == 6:
                value = number(r(matrix[0]))
                if value is not None and math.isfinite(value):
                    self.scale = value
        #: The width of a space, or what stands for it: a quarter of the font's size.
        self.space = 0.0
        if self.composite:
            self._init_composite(font)
        else:
            self._init_simple(font)
            self.space = self.width(1, 32)
        if self.space <= 0:
            self.space = 0.25 * (1000 * self.scale if self.scale > 0 else 1)

    # simple fonts (9.6)

    def _init_simple(self, font: PdfDictionary) -> None:
        r = self._reader.resolve
        base_font = r(font.get("BaseFont"))
        name = base_font.value if isinstance(base_font, PdfName) else ""
        if len(name) > 7 and name[6] == "+":  # a subset prefix, such as ABCDEF+
            name = name[7:]
        standard = _STANDARD_ALIASES.get(name, name)
        self._standard = _STANDARD14.get(standard)

        self._missing_width = 0.0
        flags = 0
        descriptor = r(font.get("FontDescriptor"))
        if isinstance(descriptor, PdfDictionary):
            value = number(r(descriptor.get("MissingWidth")))
            if value is not None:
                self._missing_width = value
            bits = r(descriptor.get("Flags"))
            flags = bits.value if isinstance(bits, PdfInteger) else 0

        # The base encoding: the font's own for Symbol and ZapfDingbats, else StandardEncoding. The glyphs of a
        # TrueType font are chosen by its program, which is mostly made for WinAnsiEncoding, unless the font is
        # said to be nonsymbolic (9.6.6.4).
        is_true_type = font.get("Subtype") == PdfName("TrueType") and not flags & _NONSYMBOLIC
        table = _OWN_TABLES.get(standard, _TABLES["WinAnsiEncoding" if is_true_type else "StandardEncoding"])
        self._dingbats = standard == "ZapfDingbats"
        self._fallback = _NO_TABLE if standard in _OWN_TABLES else _TABLES["WinAnsiEncoding"]
        encoding = r(font.get("Encoding"))
        self._differences: dict[int, str] = {}
        if isinstance(encoding, PdfDictionary):
            base = r(encoding.get("BaseEncoding"))
            differences = r(encoding.get("Differences"))
            if isinstance(differences, PdfArray):
                self._differences = self._page.differences(differences)
        else:
            base = encoding
        named = _TABLES.get(base.value) if isinstance(base, PdfName) else None
        self._table = named or table
        self._program_wanted = named is None

        first = r(font.get("FirstChar"))
        widths = r(font.get("Widths"))
        self._first = first.value if isinstance(first, PdfInteger) else 0
        self._widths = widths if isinstance(first, PdfInteger) and isinstance(widths, PdfArray) else PdfArray()

    # composite fonts (9.7)

    def _init_composite(self, font: PdfDictionary) -> None:
        r = self._reader.resolve
        self._encoding: CMap | None = IDENTITY  # None if it is not known
        encoding = r(font.get("Encoding"))
        if isinstance(encoding, PdfStream):
            self._encoding = self._page.cmap(encoding) or IDENTITY
        elif isinstance(encoding, PdfName):
            self._encoding = predefined(encoding.value)
        # Whether all codes have two bytes.
        self._pairs = self._encoding is None or self._encoding.spaces.only == 2
        # The character collection of the CIDs, if it is one whose text is known.
        self._collection = self._encoding.collection if self._encoding is not None else None
        self._default_width = 1000.0
        self._cid_widths: CidWidths | None = None
        self._shows_glyphs = False  # whether the CIDs are numbers of glyphs, or are made into them by a map
        self._glyph_numbers: bytes | None = None  # that map
        descendants = r(font.get("DescendantFonts"))
        descendant = r(descendants[0]) if isinstance(descendants, PdfArray) and len(descendants) else None
        if isinstance(descendant, PdfDictionary):
            self._described = descendant
            self._shows_glyphs = descendant.get("Subtype") == PdfName("CIDFontType2")
            width = number(r(descendant.get("DW")))
            if width is not None:
                self._default_width = width
            widths = r(descendant.get("W"))
            if isinstance(widths, PdfArray):
                self._cid_widths = self._page.cid_widths(widths)
            system = r(descendant.get("CIDSystemInfo"))
            ordering = r(system.get("Ordering")) if isinstance(system, PdfDictionary) else None
            if self._collection is None and isinstance(ordering, PdfString):
                self._collection = _cjk.collection(ordering.value.decode("latin-1"))

    def _from_program(self, cid: int) -> str:
        """The text of a character by the font's own program (9.7.4.2)."""
        program = self._embedded()
        if program is None:
            return ""
        if self._glyph_numbers is not None:
            number = self._glyph_numbers[2 * cid : 2 * cid + 2]
            cid = int.from_bytes(number, "big") if len(number) == 2 else 0
        return program.text(cid, self._shows_glyphs)

    # common

    def _embedded(self) -> Program | None:
        """What the program of the font says, if it is embedded and can be read."""
        if self._program_wanted:
            self._program_wanted = False
            try:
                self._program = self._read_program()
            except PdfError:
                pass
        return self._program

    def _read_program(self) -> Program | None:
        r = self._reader.resolve
        descriptor = r(self._described.get("FontDescriptor"))
        if not isinstance(descriptor, PdfDictionary):
            return None
        for key in "FontFile", "FontFile2", "FontFile3":
            stream = r(descriptor.get(key))
            if isinstance(stream, PdfStream):
                glyphs = r(self._described.get("CIDToGIDMap")) if self.composite and self._shows_glyphs else None
                if isinstance(glyphs, PdfStream):
                    self._glyph_numbers = self._page.glyph_numbers(glyphs)
                    if self._glyph_numbers is None:
                        return None  # which glyphs are shown is not known
                return self._page.program(stream)
        return None

    def glyphs(self, data: bytes) -> Iterable[Glyph]:
        """The glyphs of a string."""
        known = self._known.get
        glyph = self._glyph
        if self.composite and not self._pairs:
            return self._mixed(data)
        if len(data) > _AT_ONCE:
            return chain.from_iterable(self.glyphs(data[i : i + _AT_ONCE]) for i in range(0, len(data), _AT_ONCE))
        if not self.composite:
            return [known(code) or glyph(1, code, code) for code in data]
        half = len(data) // 2
        found = [known(code) or glyph(2, code, code) for code in unpack(f">{half}H", data[: 2 * half])]
        if len(data) % 2:
            found.append(known(data[-1] | 1 << 32) or glyph(1, data[-1], data[-1] | 1 << 32))
        return found

    def _mixed(self, data: bytes) -> Iterator[Glyph]:
        """The glyphs of a string whose codes have different sizes."""
        pos, end = 0, len(data)
        while pos < end:
            size = min(self._encoding.spaces.size(data, pos), end - pos)
            code = int.from_bytes(data[pos : pos + size], "big")
            key = size << 32 | code
            yield self._known.get(key) or self._glyph(size, code, key)
            pos += size

    def _glyph(self, size: int, code: int, key: int) -> Glyph:
        text = self._text(size, code) if self._page.texts else ""
        units = 0
        if len(text) > 1 or text > "\uffff":
            units = len(text.encode("utf-16-be", "surrogatepass")) // 2
            text = to_visual(text)
        glyph = (size, text, self.width(size, code), size == 1 and code == 32, units)
        if self._page.glyphs < _MAX_GLYPHS:
            self._page.glyphs += 1
            self._known[key] = glyph
        return glyph

    def _text(self, size: int, code: int) -> str:
        if self._to_unicode is not None:
            text = self._to_unicode.text(size, code)
            if text is not None:
                return text
        if not self.composite:
            program = self._embedded() if code not in self._differences else None
            return program is not None and program.encoded(code, self._dingbats) or self._encoded(code)
        if self._encoding is not None:
            text = self._encoding.encoded_text(size, code)
            if text is not None:
                return text
        if self._utf16 and size == 2 and code:
            return utf16(code.to_bytes(2, "big"))
        if self._encoding is None:
            return ""
        cid = self._encoding.cid(code_key(size, code)) or 0
        return self._from_program(cid) or (self._collection.text(cid) if self._collection is not None else "")

    def _encoded(self, code: int) -> str:
        """The text of a code of a simple font by the encoding that the PDF gives.
        Where that says nothing the code is taken for text, as other readers do:
        glyphs made for one document often have just numbers for names."""
        name = self._differences.get(code)
        if name == ".notdef":
            return ""
        text = self._table[code] if name is None else glyph_text(name, self._dingbats)
        return text or self._fallback[code]

    def width(self, size: int, code: int) -> float:
        """A code's advance in text space units (before the font size)."""
        if not self.composite:
            width = self._simple_width(code)
        else:
            width = None
            if self._encoding is not None and self._cid_widths is not None:
                width = self._cid_widths.get(self._encoding.cid(code_key(size, code)) or 0)
            if width is None:
                width = self._default_width
        return width * self.scale

    def _simple_width(self, code: int) -> float:
        i = code - self._first
        if 0 <= i < len(self._widths):
            width = _resolved(self._reader, self._widths[i])
            if width is not None:
                return width
        if self._standard is None:
            return self._missing_width
        # The metrics of the standard 14 fonts are by WinAnsi code, or by the font's own.
        symbolic, _, _, _, _, widths = self._standard
        if symbolic:
            return float(widths[code])
        char = self._encoded(code)
        win = _WIN_ANSI_CODES.get(ord(char)) if len(char) == 1 else None
        return float(widths[win]) if win is not None else 0.0


def _resolved(reader: "PdfReader", obj: PdfObject) -> float | None:
    try:
        return number(reader.resolve(obj))
    except PdfError:
        return None


def read_differences(reader: "PdfReader", array: PdfArray) -> dict[int, str]:
    """The glyph names that a ``Differences`` array gives to codes (9.6.6.1)."""
    names: dict[int, str] = {}
    code = 0
    for item in array:
        item = reader.resolve(item)
        if isinstance(item, PdfInteger):
            code = item.value
        elif isinstance(item, PdfName):
            if 0 <= code <= 255:
                names[code] = item.value
            code += 1
    return names


class CidWidths:
    """A ``W`` array (9.7.4.3): ``c [w1 w2 ...]`` or ``c_first c_last w``. Lists
    count before ranges, and earlier entries before later ones."""

    def __init__(self, reader: "PdfReader", array: PdfArray) -> None:
        self._reader = reader
        self._lists: list[tuple[int, PdfArray]] = []
        self._widths: list[float] = []  # of the ranges
        lists, ranges = [], []
        r = reader.resolve
        i, end = 0, len(array)
        while i + 1 < end:
            first, following = r(array[i]), r(array[i + 1])
            if not isinstance(first, PdfInteger):
                break
            if isinstance(following, PdfArray):
                if len(following):
                    self._lists.append((first.value, following))
                    lists.append((first.value, first.value + len(following) - 1))
                i += 2
            elif i + 2 < end and isinstance(following, PdfInteger):
                width = number(r(array[i + 2]))
                if width is not None and first.value <= following.value:
                    self._widths.append(width)
                    ranges.append((first.value, following.value))
                i += 3
            else:
                break
        self._in_lists = Ranges(lists)
        self._in_ranges = Ranges(ranges)

    def get(self, cid: int) -> float | None:
        i = self._in_lists.find(cid)
        if i >= 0:
            first, widths = self._lists[i]
            width = _resolved(self._reader, widths[cid - first])
            if width is not None:
                return width
        i = self._in_ranges.find(cid)
        return self._widths[i] if i >= 0 else None
