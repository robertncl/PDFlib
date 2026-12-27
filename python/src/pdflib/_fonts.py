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
from typing import TYPE_CHECKING, Iterable, Iterator, Sequence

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

Area = tuple[float, float, float, float]  # left, bottom, right, top
#: The area of a glyph, and how much further on what follows it may be than its advance says: 0 if that is known.
Box = tuple[float, float, float, float, float]
#: A code's number of bytes, its text as seen from left to right (None if nothing
#: says what it is), how far it goes along the line in text space before the font
#: size, whether word spacing applies to it (9.3.3), the length of its text in
#: UTF-16 if that is more than one, else 0, and where its glyph is around the text
#: position, also before the font size: only if the page wants no texts, else None.
Glyph = tuple[int, "str | None", float, bool, int, "Box | None"]
#: How a Type 3 font draws its glyphs: their descriptions, a box around all of them if the font gives a likely one,
#: and its matrix.
_Drawn = tuple["PdfDictionary | None", "Area | None", "list[float]"]

# How far a glyph reaches below and above its baseline, and Chinese characters in the middle of vertical lines; and
# a glyph of a Type 3 font when nothing says what it paints.
_BOTTOM, _TOP = -0.2, 0.8
_LOWEST, _HIGHEST = -0.5, 1.5
# How far a glyph reaches to the left and right that is 0 wide: it may be a mark on the one before it, or its width may
# just be wrong.
_BEFORE, _AFTER = -0.5, 1.0
_FOOT, _HEAD = -120.0, 880.0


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
        #: Whether text goes from top to bottom (9.7.4.3).
        self.vertical = False
        self._described = font  # the dictionary that has the font descriptor
        self._program: Program | None = None  # what the font's own program says, read when a text needs it
        self._program_wanted = True
        to_unicode = r(font.get("ToUnicode"))
        self._to_unicode = page.cmap(to_unicode) if isinstance(to_unicode, PdfStream) else None
        # Some files name a CMap where a stream should be: the codes are UTF-16.
        self._utf16 = isinstance(to_unicode, PdfName) and to_unicode.value.startswith("Identity")
        # Glyph space to text space: 1/1000, except Type 3 fonts, which give a FontMatrix.
        self.scale = 0.001
        type3 = font.get("Subtype") == PdfName("Type3")
        if type3:
            matrix = r(font.get("FontMatrix"))
            if isinstance(matrix, PdfArray) and len(matrix) == 6:
                value = number(r(matrix[0]))
                if value is not None and math.isfinite(value):
                    self.scale = value
        self._drawn: _Drawn | None = None  # how the glyphs of a Type 3 font are drawn, if the page needs their boxes
        #: How large the type is for a font size of 1: that large, but for some Type 3 fonts.
        self.em = 1.0
        #: The width of a space, or what stands for it: a quarter of an em.
        self.space = 0.0
        #: Whether it is known which bytes of a string are a code, so that one glyph can be told from the next.
        self.splits = True
        if self.composite:
            self._init_composite(font)
        else:
            self._init_simple(font)
            if type3:
                self.em = self._type3_em()
                if not page.texts:
                    self._drawn = self._type3_glyphs(font)
            text = self._to_unicode.text(1, 32) if self._to_unicode is not None else None
            if (self._encoded(32) if text is None else text) in (" ", "\u00a0"):  # not another glyph
                self.space = self.width(1, 32)
        if self.space <= 0:
            self.space = 0.25 * self.em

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

    def _type3_em(self) -> float:
        """How large an em of a Type 3 font is in text space. Its matrix may make its glyphs of any size, and
        nothing says how large they are meant to be, but letters are about half an em wide."""
        size = min(len(self._widths), 256)
        self._page.count(size // 8)
        widths = [abs((_resolved(self._reader, self._widths[i]) or 0.0) * self.scale) for i in range(size)]
        widths = sorted(width for width in widths if 0 < width < 1e6)
        median = widths[len(widths) // 2] if widths else 0.5
        return 1.0 if 0.2 <= median <= 1.5 else 2 * median

    def _type3_box(self, drawn: _Drawn, code: int, left: float, right: float) -> Area:
        """The box of a glyph of a Type 3 font: from ``left`` to ``right`` at least, with what its description says
        that it paints (9.6.5), or if that says nothing, what the font says that its glyphs paint."""
        glyphs, common, matrix = drawn
        name = self._differences.get(code)
        painted = self._page.painted(glyphs.get(name)) if glyphs is not None and name is not None else None
        painted = painted or common
        bottom, top = (_BOTTOM, _TOP) if painted is not None else (_LOWEST, _HIGHEST)
        if matrix[3] < 0:  # upside down, for a text matrix that turns it over again
            bottom, top = -top, -bottom
        bottom, top = bottom * self.em, top * self.em
        if painted is None:
            return left, bottom, right, top
        x0, y0, x1, y1 = mapped(matrix, *painted)
        return min(left, x0), min(bottom, y0), max(right, x1), max(top, y1)

    def _type3_glyphs(self, font: PdfDictionary) -> _Drawn:
        r = self._reader.resolve
        glyphs = r(font.get("CharProcs"))
        matrix = _numbers(self._reader, r(font.get("FontMatrix")), 6)
        if matrix is None:
            matrix = [self.scale, 0.0, 0.0, abs(self.scale), 0.0, 0.0]
        common = None
        box = _numbers(self._reader, r(font.get("FontBBox")), 4)
        if box is not None:
            x0, y0, x1, y1 = mapped(matrix, *box)
            if x0 < x1 and y0 < y1 and max(x1 - x0, y1 - y0) >= 0.1 * self.em:  # some have a box like a point
                common = box[0], box[1], box[2], box[3]
        return glyphs if isinstance(glyphs, PdfDictionary) else None, common, matrix

    # composite fonts (9.7)

    def _init_composite(self, font: PdfDictionary) -> None:
        r = self._reader.resolve
        self._encoding: CMap | None = IDENTITY  # None if it is not known
        encoding = r(font.get("Encoding"))
        if isinstance(encoding, PdfStream):
            cmap = self._page.cmap(encoding)
            self._encoding, self.splits = cmap or IDENTITY, cmap is not None
        elif isinstance(encoding, PdfName):
            self._encoding = predefined(encoding.value)
            self.splits = self._encoding is not None
        self.vertical = self._encoding.vertical if self._encoding is not None else encoding.value.endswith("-V")
        # Whether all codes have two bytes.
        self._pairs = self._encoding is None or self._encoding.spaces.only == 2
        # The character collection of the CIDs, if it is one whose text is known.
        self._collection = self._encoding.collection if self._encoding is not None else None
        self._default_width = 1000.0
        self._cid_widths: CidMetrics | None = None
        # In vertical lines: how far the glyphs go up, and how high above their origin the text position is.
        self._default_advance, self._default_height = -1000.0, 880.0
        self._cid_heights: CidMetrics | None = None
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
                self._cid_widths = self._page.cid_metrics(widths, 1)
            if self.vertical:
                heights = r(descendant.get("DW2"))
                if isinstance(heights, PdfArray) and len(heights) >= 2:
                    height, advance = number(r(heights[0])), number(r(heights[1]))
                    if height is not None and advance is not None:
                        self._default_advance, self._default_height = advance, height
                heights = r(descendant.get("W2"))
                if isinstance(heights, PdfArray):
                    self._cid_heights = self._page.cid_metrics(heights, 3)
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
        if text and (len(text) > 1 or text > "\uffff"):
            units = len(text.encode("utf-16-be", "surrogatepass")) // 2
            text = to_visual(text)
        advance, box = self._measure(size, code)
        glyph = (size, text, advance, size == 1 and code == 32, units, box)
        if self._page.glyphs < _MAX_GLYPHS:
            self._page.glyphs += 1
            self._known[key] = glyph
        return glyph

    def _text(self, size: int, code: int) -> str | None:
        """The text of a code; None if nothing says what it is."""
        if self._to_unicode is not None:
            text = self._to_unicode.text(size, code)
            if text is not None:
                return text  # which may be empty
        return self._text_by_encoding(size, code) or None

    def _text_by_encoding(self, size: int, code: int) -> str:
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
            return " " if code == 32 else ""  # a font needs no glyph for a space
        text = self._table[code] if name is None else glyph_text(name, self._dingbats)
        return text or self._fallback[code]

    def width(self, size: int, code: int) -> float:
        """How wide the glyph of a code is, in text space units (before the font size)."""
        if not self.composite:
            return self._simple_width(code) * self.scale
        found = self._cid_metrics(self._cid_widths, size, code)
        return (found[0] if found is not None else self._default_width) * self.scale

    def _cid_metrics(self, metrics: "CidMetrics | None", size: int, code: int) -> list[float] | None:
        if metrics is None or self._encoding is None:
            return None
        return metrics.get(self._encoding.cid(code_key(size, code)) or 0)

    def _measure(self, size: int, code: int) -> tuple[float, Box | None]:
        """How far a code goes along the line, and the box of its glyph if the page needs that."""
        width = self.width(size, code)
        if not self.vertical:
            if self._page.texts:
                return width, None
            if not self.composite:
                return width, self._simple_box(code, width)
            left, right = (min(width, 0.0), abs(width)) if width else (_BEFORE, _AFTER)
            return width, (left, _BOTTOM, right, _TOP, 0.0)
        # The glyph's origin is not at the text position but to the left of it and below: the glyph hangs from it.
        found = self._cid_metrics(self._cid_heights, size, code)
        advance = found[0] if found is not None else self._default_advance
        if self._page.texts:
            return advance * self.scale, None
        left = -found[1] * self.scale if found is not None else -width / 2
        height = found[2] if found is not None else self._default_height
        right = left + width
        if width <= 0:
            left, right = -0.5, 0.5
        if advance < 0:
            return advance * self.scale, (left, advance * self.scale, right, 0.0, 0.0)
        # Glyphs that lie on each other, or go up.
        return advance * self.scale, (left, min(_FOOT - height, 0.0) * self.scale,
                                      right, max(_HEAD - height, advance) * self.scale, 0.0)

    def _simple_box(self, code: int, width: float) -> Box:
        """The box of a glyph of a simple font: across its advance, or an em wide if nothing says how wide it is."""
        known = self._is_measured(code)
        end = width if known else self.em if self.scale >= 0 else -self.em
        left, right = (min(end, 0.0), abs(end)) if end else (_BEFORE * self.em, _AFTER * self.em)
        bottom, top = _BOTTOM, _TOP
        if self._drawn is not None:
            left, bottom, right, top = self._type3_box(self._drawn, code, left, right)
        return left, bottom, right, top, 0.0 if known else right if self.scale >= 0 else left

    def _is_measured(self, code: int) -> bool:
        """Whether something says how wide a glyph is: the font, or the metrics of the standard 14 fonts."""
        i = code - self._first
        if 0 <= i < len(self._widths) and _resolved(self._reader, self._widths[i]) is not None:
            return True
        if self._standard is None:
            return self._missing_width != 0
        symbolic, _, _, _, _, widths = self._standard
        char = self._encoded(code)
        if symbolic:  # unless its encoding is changed: the metrics are for its own
            return widths[code] > 0 and char == self._table[code]
        return len(char) == 1 and ord(char) in _WIN_ANSI_CODES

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


EVERYWHERE = (-math.inf, -math.inf, math.inf, math.inf)


def bounds(xs: Sequence[float], ys: Sequence[float]) -> Area:
    """The bounding box of some points: everywhere if one of them is too far out for a number."""
    if not (all(map(math.isfinite, xs)) and all(map(math.isfinite, ys))):
        return EVERYWHERE
    return min(xs), min(ys), max(xs), max(ys)


def mapped(matrix: Sequence[float], x0: float, y0: float, x1: float, y1: float) -> Area:
    """The bounding box of a rectangle mapped by a matrix."""
    a, b, c, d, e, f = matrix
    return bounds((x0 * a + y0 * c + e, x1 * a + y0 * c + e, x0 * a + y1 * c + e, x1 * a + y1 * c + e),
                  (x0 * b + y0 * d + f, x1 * b + y0 * d + f, x0 * b + y1 * d + f, x1 * b + y1 * d + f))


def _numbers(reader: "PdfReader", obj: PdfObject, count: int) -> list[float] | None:
    """The numbers of an array that has as many, and nothing else."""
    if not isinstance(obj, PdfArray) or len(obj) != count:
        return None
    values = [value for value in (_resolved(reader, item) for item in obj) if value is not None]
    return values if len(values) == count else None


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


class CidMetrics:
    """A ``W`` array (9.7.4.3): ``c [w1 w2 ...]`` or ``c_first c_last w``, or a
    ``W2`` array, which has three numbers in place of each width. Lists count
    before ranges, and earlier entries before later ones."""

    def __init__(self, reader: "PdfReader", array: PdfArray, count: int) -> None:
        self._reader = reader
        self._count = count
        self._lists: list[tuple[int, PdfArray]] = []
        self._numbers: list[list[float]] = []  # of the ranges
        lists, ranges = [], []
        r = reader.resolve
        i, end = 0, len(array)
        while i + 1 < end:
            first, following = r(array[i]), r(array[i + 1])
            if not isinstance(first, PdfInteger):
                break
            if isinstance(following, PdfArray):
                if len(following) >= count:
                    self._lists.append((first.value, following))
                    lists.append((first.value, first.value + len(following) // count - 1))
                i += 2
            elif i + 1 + count < end and isinstance(following, PdfInteger):
                numbers = [number(r(array[i + 2 + k])) for k in range(count)]
                if None not in numbers and first.value <= following.value:
                    self._numbers.append(numbers)  # type: ignore[arg-type]
                    ranges.append((first.value, following.value))
                i += 2 + count
            else:
                break
        self._in_lists = Ranges(lists)
        self._in_ranges = Ranges(ranges)

    def get(self, cid: int) -> list[float] | None:
        """The numbers for a CID, or None if the array does not give them."""
        i = self._in_lists.find(cid)
        if i >= 0:
            first, listed = self._lists[i]
            start = (cid - first) * self._count
            numbers = [_resolved(self._reader, listed[start + k]) for k in range(self._count)]
            if None not in numbers:
                return numbers  # type: ignore[return-value]
        i = self._in_ranges.find(cid)
        return self._numbers[i] if i >= 0 else None
