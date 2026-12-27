"""What the program of an embedded font says about the text of its characters,
for codes on which the PDF is silent (ISO 32000-1:2008, 9.6.6 and 9.10.2): the
encoding and glyph names of a Type 1 font (Adobe Type 1 Font Format, chapter 2)
or a CFF one (Adobe Technical Note 5176), and the ``cmap`` and ``post`` tables
of a TrueType or OpenType one (OpenType specification).

A program may be damaged, or claim more than it holds, so what cannot be read
is just not known, and the numbers of codes and glyphs that are read have limits.
"""

from __future__ import annotations

import re
from array import array
from struct import iter_unpack, unpack_from
from typing import TYPE_CHECKING, Iterator, Sequence

from ._encodings import CFF_NAMES, ENCODINGS, MAC_NAMES
from ._glyph_names import glyph_text
from .errors import PdfError
from .objects import PdfStream

if TYPE_CHECKING:
    from .reader import PdfReader

_MAX_CODES = 1 << 17  # of a cmap table, its segments included
_MAX_TABLES = 256  # of a font
_MAX_ENCODING = 1 << 16  # bytes of a Type 1 font in which its encoding is looked for, once it starts
_MAX_NAME = 127  # bytes; longer names say nothing (ISO 32000-1, Annex C)
_KEPT = 1 << 24  # about the bytes of memory for the programs that a document keeps from page to page
_DAMAGED_WORK = 1 << 20  # for a program that cannot be decoded: how much of it was is not known
_ISO_ADOBE = 229  # glyphs in the charset of CFF fonts that write none

# A word of PostScript, after white space: a comment, a name, a delimiter, or anything else.
_WORD = re.compile(rb"[\0-\x20]*(%[^\r\n]*|/?[^\0-\x20()<>\[\]{}/%]+|[/()<>\[\]{}])")
_ENCODING = re.compile(rb"/Encoding(?![^\0-\x20()<>\[\]{}/%])")
_INTEGER = re.compile(rb"(?:([0-9]{1,2})#)?([0-9A-Za-z]{1,8})")

# The cmap subtables whose codes are characters of Unicode, by platform and encoding, the largest first.
_UNICODE = ((3, 10), (0, 4), (3, 1), (0, 3), (0, 2), (0, 1), (0, 0))


class _Damaged(Exception):
    pass


def _number(data: bytes, start: int, size: int) -> int:
    if start < 0 or start + size > len(data):
        raise _Damaged
    return int.from_bytes(data[start : start + size], "big")


class Program:
    """What is known of a font's glyphs, which are numbered."""

    def __init__(self, data: bytes) -> None:
        #: How much work reading it was, in codes, glyphs and words, and about how many bytes of memory it takes.
        self.work = 0
        self.size = 1000
        # The encoding of a simple font: whether it is StandardEncoding, or the names of the glyphs by their
        # codes, or the numbers of the strings that are the names, or those of the glyphs.
        self._standard = False
        self._code_names: dict[int, str] = {}
        self._code_strings: dict[int, int] = {}
        self._code_glyphs = [0] * 256
        self._characters = array("I")  # of the glyphs, 0 if there is none
        self._names: "_CffNames | _PostNames | None" = None
        self._cids: "array[int] | None" = None  # of the glyphs of a CFF font that has CIDs
        self._by_cid: "array[int] | None" = None  # the numbers of these glyphs
        try:
            if data[:4] in (b"\0\1\0\0", b"true", b"OTTO", b"ttcf"):
                self._read_tables(data)
            elif data[:1] == b"\1":
                self._read_cff(data)
            else:
                self._read_type1(data)
        except _Damaged:
            pass  # what was read before counts
        if self._cids is not None and self._characters:
            self._by_cid = array("H", bytes(1 << 17))
            for glyph in range(len(self._cids) - 1, 0, -1):
                self._by_cid[self._cids[glyph]] = glyph
            self.size += 1 << 17

    # -- text ------------------------------------------------------------------------

    def encoded(self, code: int, dingbats: bool) -> str:
        """The text of a code of a simple font by the program's own encoding, or "" if it does not say."""
        if self._standard:
            return _character(ENCODINGS["Standard"][code])
        name = self._code_names.get(code)
        if name is None and code in self._code_strings:
            name = self._names.string(self._code_strings[code])
        if name is not None:
            return glyph_text(name, dingbats) or ""
        return self._known(self._code_glyphs[code])

    def text(self, cid: int, is_glyph: bool) -> str:
        """The text of a character of a composite font, or "" if it is not known. ``is_glyph`` is whether
        the character has the number of its glyph even if the program has CIDs."""
        glyph = cid
        if not is_glyph and self._by_cid is not None:
            glyph = self._by_cid[cid] if cid < len(self._by_cid) else 0
        return self._known(glyph) or _character(self._point(glyph))

    def _point(self, glyph: int) -> int:
        return self._characters[glyph] if 0 < glyph < len(self._characters) else 0

    def _known(self, glyph: int) -> str:
        """The text of a glyph, but not a character for private use: that says nothing to others."""
        point = self._point(glyph)
        if point and not _is_private(point):
            return chr(point)
        name = self._names.get(glyph) if self._names is not None and glyph > 0 else None
        return glyph_text(name) or "" if name is not None else ""

    # -- Type 1 ----------------------------------------------------------------------

    def _read_type1(self, data: bytes) -> None:
        """Read ``/Encoding StandardEncoding def``, ``/Encoding 256 array dup 65 /A put ... def``, or an array
        of names in brackets."""
        found = _ENCODING.search(data)
        if found is None:
            return
        a = b = c = b""  # the words before
        count = comments = 0
        for match in _WORD.finditer(data[found.end() : found.end() + _MAX_ENCODING]):
            word = match[1]
            if word[:1] == b"%":
                comments += 1
                continue
            count += 1
            if count == 1:
                if word == b"StandardEncoding":
                    self._standard = True
                    break
                listed = word == b"["
            elif word == b"]" if listed else word in (b"def", b"readonly"):
                break
            elif listed:
                self._name_code(count - 2, word)
            elif word == b"put" and a == b"dup":
                self._name_code(_integer(b), c)
            a, b, c = b, c, word
        self.work += count + comments

    def _name_code(self, code: int, name: bytes) -> None:
        if 0 <= code <= 255 and name[:1] == b"/" and len(name) <= 1 + _MAX_NAME:
            self._code_names[code] = name[1:].decode("latin-1")
            self.size += 100

    # -- CFF -------------------------------------------------------------------------

    def _read_cff(self, data: bytes) -> None:
        fonts = _index_end(data, _number(data, 2, 1))  # the Top DICTs, after the names of the fonts
        top = _top_dict(data, *_index_item(data, fonts, 0))
        glyphs = _number(data, top[17], 2) if top.get(17, 0) > 0 else 0
        charset, encoding = top.get(15, 0), top.get(16, 0)
        numbers = array("H", [0])  # of the strings that name the glyphs, or their CIDs
        if charset > 2:
            _read_charset(data, charset, glyphs, numbers)
        elif charset == 0 and glyphs >= _ISO_ADOBE:
            numbers.extend(range(1, _ISO_ADOBE))
        # Else the program has not all the glyphs of the charset it names, so which ones they are is not known.
        self.work += len(numbers)
        self.size += 2 * len(numbers)
        if 0x0C1E in top:
            self._cids = numbers if charset > 2 else None
            return
        self._names = _CffNames(data, _index_end(data, fonts), numbers)
        self.size += self._names.size
        self._standard = encoding == 0
        if encoding > 1:
            self._read_cff_encoding(data, encoding, numbers)

    def _read_cff_encoding(self, data: bytes, start: int, numbers: "array[int]") -> None:
        kind, count = _number(data, start, 1), _number(data, start + 1, 1)
        position, glyph = start + 2, 1
        if kind & 0x7F > 1:
            return
        ranges = kind & 0x7F == 1
        for _ in range(count):
            code = _number(data, position, 1)
            left = _number(data, position + 1, 1) if ranges else 0
            position += 2 if ranges else 1
            for i in range(min(left + 1, len(numbers) - glyph, 256 - code)):
                self._code_strings[code + i] = numbers[glyph + i]
            glyph += left + 1
            self.work += left + 1
        if kind & 0x80:  # codes for glyphs that have others already
            for i in range(_number(data, position, 1)):
                self._code_strings[_number(data, position + 1 + 3 * i, 1)] = _number(data, position + 2 + 3 * i, 2)

    # -- TrueType and OpenType -------------------------------------------------------

    def _read_tables(self, data: bytes) -> None:
        start = _number(data, 12, 4) if data[:4] == b"ttcf" else 0
        tables: dict[bytes, tuple[int, int]] = {}
        for entry in range(start + 12, start + 12 + 16 * min(_number(data, start + 4, 2), _MAX_TABLES), 16):
            if entry + 16 <= len(data):
                tables.setdefault(data[entry : entry + 4], (_number(data, entry + 8, 4), _number(data, entry + 12, 4)))
        for tag, read in (b"CFF ", self._read_cff), (b"post", self._read_post), (b"cmap", self._read_cmap):
            if tag in tables:
                offset, length = tables[tag]
                try:
                    read(data[offset : offset + length])
                except _Damaged:
                    pass

    def _read_post(self, table: bytes) -> None:
        if self._names is None:
            self._names = names = _PostNames(table)
            self.work += names.count
            self.size += names.size

    def _read_cmap(self, table: bytes) -> None:
        subtables: dict[tuple[int, int], int] = {}
        for entry in range(4, 4 + 8 * min(_number(table, 2, 2), _MAX_TABLES), 8):
            if entry + 8 <= len(table):
                key = _number(table, entry, 2), _number(table, entry + 2, 2)
                subtables.setdefault(key, _number(table, entry + 4, 4))
        # The codes of a simple font (9.6.6.4). A symbol font has them from 0xF000 on, or as they are, or from
        # 0xF100 or 0xF200 on.
        glyphs = self._code_glyphs
        if (3, 0) in subtables:
            for code, glyph in self._codes(table, subtables[3, 0]):
                if code >> 8 == 0xF0 or code >> 8 in (0, 0xF1, 0xF2) and not glyphs[code & 0xFF]:
                    glyphs[code & 0xFF] = glyph
        if (1, 0) in subtables and not any(glyphs):
            for code, glyph in self._codes(table, subtables[1, 0]):
                if code <= 0xFF:
                    glyphs[code] = glyph
        for key in (*_UNICODE, (3, 0), (1, 0)):
            if key in subtables and not self._characters:
                self._read_characters(table, subtables[key], key == (1, 0))
        self.size += 4 * len(self._characters)

    def _read_characters(self, table: bytes, start: int, is_mac: bool) -> None:
        """Take the first character of each glyph, but one that others stand for only if there is no other."""
        points = self._characters
        for code, glyph in self._codes(table, start):
            if is_mac:
                code = ENCODINGS["MacRoman"][code] if code <= 0xFF else 0
            if code < 0x20 or 0x7F <= code < 0xA0 or 0xD800 <= code <= 0xDFFF or code & 0xFFFE == 0xFFFE:
                continue
            if glyph >= len(points):
                points.frombytes(bytes(points.itemsize * (glyph + 1 - len(points))))
            if not points[glyph] or _is_radical(points[glyph]) and not _is_radical(code) and not _is_private(code):
                points[glyph] = code

    def _codes(self, table: bytes, start: int) -> Iterator[tuple[int, int]]:
        """The codes of a cmap subtable that have a glyph, in order, with its number."""
        left = _MAX_CODES
        try:
            for first, glyphs in _segments(table, start):
                if not left:
                    break
                left -= 1
                for code, glyph in enumerate(glyphs[:left], first):
                    if glyph:
                        yield code, glyph
                left -= min(left, len(glyphs))
        except _Damaged:
            pass
        self.work += _MAX_CODES - left


def _character(point: int) -> str:
    return chr(point) if point else ""


def _is_private(point: int) -> bool:
    return 0xE000 <= point <= 0xF8FF or point >= 0xF0000


def _is_radical(point: int) -> bool:
    """Whether it is a part of Chinese characters, which looks like the character for it."""
    return 0x2E80 <= point <= 0x2FDF


def _integer(word: bytes) -> int:
    """A number, which may have a base before it as in ``8#101``; -1 if it is not one."""
    match = _INTEGER.fullmatch(word)
    base = int(match[1] or 10) if match is not None else 0
    if not 2 <= base <= 36:
        return -1
    try:
        return int(match[2], base)
    except ValueError:
        return -1


# -- CFF ---------------------------------------------------------------------------------

def _index_end(data: bytes, start: int) -> int:
    """Where the INDEX at ``start`` ends."""
    count = _number(data, start, 2)
    return _index_item(data, start, count - 1)[1] if count else start + 2


def _index_item(data: bytes, start: int, i: int) -> tuple[int, int]:
    """Where an item of an INDEX starts and ends."""
    count, size = _number(data, start, 2), _number(data, start + 2, 1)
    if i >= count or not 1 <= size <= 4:
        raise _Damaged
    base = start + 2 + (count + 1) * size
    first = base + _number(data, start + 3 + i * size, size)
    last = base + _number(data, start + 3 + (i + 1) * size, size)
    if not base < first <= last <= len(data):
        raise _Damaged
    return first, last


def _top_dict(data: bytes, start: int, end: int) -> dict[int, int]:
    """The first operand of each operator, those of two bytes as 0x0C00 and the second one. Real numbers are 0."""
    entries: dict[int, int] = {}
    first: int | None = None
    i = start
    while i < end:
        byte = data[i]
        i += 1
        if byte <= 21:
            if byte == 12:
                byte = 0x0C00 | _number(data, i, 1)
                i += 1
            entries[byte] = first or 0
            first = None
            continue
        value = 0
        if byte == 28 or byte == 29:
            size = 2 if byte == 28 else 4
            value = _number(data, i, size)
            value -= value >> (8 * size - 1) << (8 * size)
            i += size
        elif byte == 30:
            while i < end and data[i] & 0x0F != 0x0F and data[i] >> 4 != 0x0F:
                i += 1
            i += 1
        elif 32 <= byte <= 246:
            value = byte - 139
        elif 247 <= byte <= 254:
            value = (byte - 247 & 3) * 256 + _number(data, i, 1) + 108
            value = value if byte <= 250 else -value
            i += 1
        if first is None:
            first = value
    return entries


def _read_charset(data: bytes, start: int, glyphs: int, numbers: "array[int]") -> None:
    """Add the numbers of the glyphs after the first one, which are given one by one, or in ranges with a
    count of one or two bytes."""
    size = _number(data, start, 1)
    position = start + 1
    while size <= 2 and len(numbers) < glyphs and position + 2 + size <= len(data):
        first = _number(data, position, 2)
        last = first + (_number(data, position + 2, size) if size else 0)
        numbers.extend(range(first, min(last, 0xFFFF, first + glyphs - len(numbers) - 1) + 1))
        position += 2 + size


class _CffNames:
    """The names of the glyphs of a CFF font."""

    def __init__(self, data: bytes, strings: int, numbers: "array[int]") -> None:
        self._numbers = numbers
        self._strings = data[strings : _index_end(data, strings)]
        self.size = len(self._strings)

    def get(self, glyph: int) -> str | None:
        return self.string(self._numbers[glyph]) if glyph < len(self._numbers) else None

    def string(self, number: int) -> str | None:
        """A string that all fonts have, or one of the font's own."""
        if number < len(CFF_NAMES):
            return CFF_NAMES[number]
        try:
            start, end = _index_item(self._strings, 0, number - len(CFF_NAMES))
        except _Damaged:
            return None
        return self._strings[start:end].decode("latin-1") if end - start <= _MAX_NAME else None


# -- TrueType ----------------------------------------------------------------------------

def _segments(table: bytes, start: int) -> Iterator[tuple[int, Sequence[int]]]:
    """The segments of a cmap subtable: their first code, and the glyphs of the codes from it on, as far as
    the table goes. What overlaps the segment before is left out."""
    kind = _number(table, start, 2)
    following = 0
    if kind == 0:
        yield 0, table[start + 6 : start + 262]
    elif kind == 4:
        count = _number(table, start + 6, 2) // 2
        starts = start + 16 + 2 * count  # the ends of the segments are before
        lists = (_numbers(table, at, count) for at in (start + 14, starts, starts + 2 * count, starts + 4 * count))
        for i, (last, first, delta, offset) in enumerate(zip(*lists)):
            begin, count_here = max(first, following), max(0, last + 1 - max(first, following))
            if offset:
                place = starts + 4 * count + 2 * i + offset + 2 * (begin - first)
                glyphs = [g + delta & 0xFFFF if g else 0 for g in _numbers(table, place, count_here)]
                yield begin, glyphs + [0] * (count_here - len(glyphs))
            else:
                yield begin, [code + delta & 0xFFFF for code in range(begin, last + 1)]
            following = max(following, last + 1)
    elif kind == 6:
        yield _number(table, start + 6, 2), _numbers(table, start + 10, _number(table, start + 8, 2))
    elif kind == 12:
        count = min(_number(table, start + 12, 4), (len(table) - start - 16) // 12)
        for first, last, glyph in iter_unpack(">III", table[start + 16 : start + 16 + 12 * count]):
            begin = max(first, following)
            glyph += begin - first
            yield begin, range(glyph, min(glyph + min(last, 0x10FFFF) - begin, 0xFFFF) + 1)
            following = max(following, last + 1)


def _numbers(data: bytes, start: int, count: int) -> tuple[int, ...]:
    """Numbers of two bytes, as many as there are."""
    count = max(0, min(count, (len(data) - start) // 2))
    return unpack_from(f">{count}H", data, start) if count else ()


class _PostNames:
    """The names of the glyphs in a ``post`` table."""

    def __init__(self, table: bytes) -> None:
        self._glyphs = _number(table, 32, 2) if table[:4] == b"\0\2\0\0" else 0
        self._places = array("I")  # of the names that are not in the Macintosh order
        place = 34 + 2 * self._glyphs
        while place < len(table) and len(self._places) < self._glyphs:
            self._places.append(place)
            place += 1 + table[place]
        self._table = table[:place]
        self.count = len(self._places)
        self.size = len(self._table) + 4 * self.count

    def get(self, glyph: int) -> str | None:
        if glyph >= self._glyphs or 36 + 2 * glyph > len(self._table):
            return None
        i = _number(self._table, 34 + 2 * glyph, 2)
        if i < len(MAC_NAMES):
            return MAC_NAMES[i]
        if i - len(MAC_NAMES) >= self.count:
            return None
        place = self._places[i - len(MAC_NAMES)]
        return self._table[place + 1 : place + 1 + self._table[place]].decode("latin-1")


class Programs:
    """The font programs of a document, kept from page to page, as most pages
    have the same fonts. Only streams are kept, whose data cannot change unnoticed."""

    def __init__(self, reader: "PdfReader") -> None:
        self._reader = reader
        self._kept: dict[int, tuple[PdfStream, bytes, Program | None, int]] = {}
        self._size = 0

    def get(self, stream: PdfStream) -> "tuple[Program | None, int]":
        """The program in ``stream``, or None if it cannot be decoded, and how much work it was to read."""
        kept = self._kept.get(id(stream))
        if kept is not None and kept[0] is stream and kept[1] is stream.data:
            return kept[2], kept[3]
        program, work = None, _DAMAGED_WORK
        try:
            data = self._reader.decode_stream(stream)
            program = Program(data)
            work = len(data) // 32 + program.work + program.size // 16
        except PdfError:
            pass
        size = program.size if program is not None else 100
        if self._size + size > _KEPT:
            self._kept.clear()
            self._size = 0
        if size <= _KEPT:
            self._kept[id(stream)] = (stream, stream.data, program, work)
            self._size += size
        return program, work
