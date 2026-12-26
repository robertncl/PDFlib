"""CMaps (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each code of a
composite font has, which CIDs the codes stand for, and their text (ToUnicode).

A CMap may map ranges of any length and any number of times over, so ranges
are kept as they are and looked up, not written out code by code.
"""

from __future__ import annotations

from bisect import bisect_right
from typing import TYPE_CHECKING

from ._content import operations
from ._glyph_names import glyph_text
from .errors import PdfError
from .objects import PdfArray, PdfInteger, PdfName, PdfObject, PdfStream, PdfString, utf16

if TYPE_CHECKING:
    from .reader import PdfReader

#: The most operations of a CMap that are read, with one more for every two
#: objects in their operands: room for 262,144 codes. The rest is left out.
MAX_WORK = 1 << 18
_KEPT = 1 << 18  # operations of the CMaps a document keeps from page to page
_MAX_TEXT = 512  # bytes of text a code may stand for (9.10.3)
_MAX_CODE_SPACES = 1000


def code_key(size: int, code: int) -> int:
    """A code of ``size`` bytes as one number, which no code of another size has."""
    return size << 32 | code


def _key(code: bytes) -> int:
    return len(code) << 32 | int.from_bytes(code, "big")


class Ranges:
    """Finds the range that holds a number. Where several do, the first one counts."""

    def __init__(self, ranges: list[tuple[int, int]]) -> None:
        """``ranges`` are the first and last number of each, in order."""
        self._starts = [first for first, _ in ranges]
        self._ends = [last for _, last in ranges]
        self._which = list(range(len(ranges)))
        if any(end >= start for end, start in zip(self._ends, self._starts[1:])):  # out of order, or overlapping
            self._divide(ranges)

    def _divide(self, ranges: list[tuple[int, int]]) -> None:
        """Cut the numbers where a range starts or ends, and give each piece to the first range that holds it."""
        cuts = sorted({n for first, last in ranges for n in (first, last + 1)})
        place = {n: i for i, n in enumerate(cuts)}
        owner = [-1] * len(cuts)
        later = list(range(len(cuts) + 1))  # from a piece that has its range towards the next one that has none
        for which, (first, last) in enumerate(ranges):
            i, end = place[first], place[last + 1]
            while True:
                free = i
                while later[free] != free:
                    free = later[free]
                while later[i] != free:
                    later[i], i = free, later[i]
                if free >= end:
                    break
                owner[free] = which
                later[free] = i = free + 1
        pieces = [i for i, which in enumerate(owner) if which >= 0]
        self._starts = [cuts[i] for i in pieces]
        self._ends = [cuts[i + 1] - 1 for i in pieces]
        self._which = [owner[i] for i in pieces]

    def find(self, number: int) -> int:
        """The place of the range that holds ``number``, or -1."""
        i = bisect_right(self._starts, number) - 1
        return self._which[i] if i >= 0 and number <= self._ends[i] else -1


class CodeSpaces:
    """How many bytes each code has: as many as the code space range that holds
    it, byte by byte (9.7.6.2)."""

    def __init__(self) -> None:
        self._ranges: list[tuple[bytes, bytes]] = []
        self._ready = False
        #: The size of all codes; 0 if they differ.
        self.only = 2

    def add(self, low: bytes, high: bytes) -> None:
        if len(self._ranges) < _MAX_CODE_SPACES:
            self._ranges.append((low, high))
            self.only = len(low) if len(self._ranges) == 1 or self.only == len(low) else 0
            self._ready = False

    def _prepare(self) -> None:
        # For each place in a code and each byte, the ranges that have the byte there: the bits of a number.
        self._having: list[list[int]] = []
        self._sized = [0] * 5  # and those of each size
        for i, (low, _) in enumerate(self._ranges):
            self._sized[len(low)] |= 1 << i
        for place in range(4):
            turns = [0] * 257  # the ranges that start, or have ended, at each byte
            for i, (low, high) in enumerate(self._ranges):
                if place < len(low) and low[place] <= high[place]:
                    turns[low[place]] ^= 1 << i
                    turns[high[place] + 1] ^= 1 << i
            row, now = [], 0
            for turn in turns[:256]:
                now ^= turn
                row.append(now)
            self._having.append(row)
        self._ready = True

    def size(self, data: bytes, pos: int) -> int:
        """How many bytes the code at ``data[pos]`` has."""
        if self.only:
            return self.only
        if not self._ready:
            self._prepare()
        found = -1  # the ranges that have the bytes so far
        for place in range(min(4, len(data) - pos)):
            now = found & self._having[place][data[pos + place]]
            if now & self._sized[place + 1]:
                return place + 1
            if not now:
                break
            found = now
        # Not in any range: the shortest of those that have the most bytes of it (9.7.6.3).
        return next(size for size in range(1, 5) if found & self._sized[size])


class CMap:
    """What extraction needs from a CMap. Codes are given by their :func:`code_key`."""

    def __init__(self) -> None:
        self.spaces = CodeSpaces()
        #: How much work reading it was: its operations, and one more for every two objects in them.
        self.work = 0
        # Text: single codes, by the place of what they stand for in a list, and ranges: the first and last
        # code, how long the list was before (the last entry for a code counts), and what they stand for.
        self._singles: dict[int, int] = {}
        self._texts: list[bytes | str] = []
        self._ranges: list[tuple[int, int, int, PdfArray | bytes]] = []
        self._find_range: Ranges | None = None
        self._cids: dict[int, int] = {}
        self._cid_ranges: list[tuple[int, int, int]] = []  # the first and last code, and the CID of the first
        self._find_cid: Ranges | None = None

    @classmethod
    def parse(cls, data: bytes) -> "CMap":
        cmap = cls()
        for operator, operands, _, _, size in operations(data):
            work = cmap.work + 1 + size // 2
            if work > MAX_WORK:
                break
            cmap.work = work
            if operator == "endcodespacerange":
                for i in range(0, len(operands) - 1, 2):
                    low, high = operands[i], operands[i + 1]
                    if _is_code(low) and _is_code(high) and len(low.value) == len(high.value):
                        cmap.spaces.add(low.value, high.value)
            elif operator == "endbfchar":
                for i in range(0, len(operands) - 1, 2):
                    code, to = operands[i], operands[i + 1]
                    text = to.value if isinstance(to, PdfString) else _text(to)
                    if _is_code(code) and text is not None:
                        cmap._singles[_key(code.value)] = len(cmap._texts)
                        cmap._texts.append(text)
            elif operator == "endbfrange":
                for i in range(0, len(operands) - 2, 3):
                    if _is_code(operands[i]) and _is_code(operands[i + 1]):
                        cmap._add_range(operands[i].value, operands[i + 1].value, operands[i + 2])
            elif operator == "endcidchar":
                for i in range(0, len(operands) - 1, 2):
                    code, cid = operands[i], operands[i + 1]
                    if _is_code(code) and _is_cid(cid):
                        cmap._cids[_key(code.value)] = cid.value
            elif operator == "endcidrange":
                for i in range(0, len(operands) - 2, 3):
                    low, high, cid = operands[i : i + 3]
                    if _is_code(low) and _is_code(high) and len(low.value) == len(high.value) and _is_cid(cid):
                        first, last = _key(low.value), _key(high.value)
                        if first <= last:
                            cmap._cid_ranges.append((first, last, cid.value))
        return cmap

    def _add_range(self, low: bytes, high: bytes, to: PdfObject) -> None:
        # Only the last byte may vary within a range (9.10.3), but files have ranges of all kinds.
        first, last = _key(low), _key(high)
        if len(low) != len(high) or first > last:
            return
        if isinstance(to, PdfArray):
            last = min(last, first + len(to) - 1)
            if first <= last:
                self._ranges.append((first, last, len(self._texts), to))
        elif isinstance(to, PdfString) and to.value:
            self._ranges.append((first, last, len(self._texts), to.value))

    def text(self, size: int, code: int) -> str | None:
        """The text of a code, or None if the CMap does not give it. Some CMaps give
        codes of another size than those shown, such as one byte for fonts with two."""
        for other in (size, 1, 2, 3, 4):
            if code >> 8 * other == 0:
                text = self._entry(code_key(other, code))
                if text is not None and (not text or text.strip("\0")):  # U+0000 stands for a glyph without text
                    return text.replace("\0", "")
        return None

    def _entry(self, key: int) -> str | None:
        single = self._singles.get(key, -1)
        if self._ranges:
            if self._find_range is None:  # the last one counts
                self._find_range = Ranges([(first, last) for first, last, _, _ in reversed(self._ranges)])
            which = self._find_range.find(key)
            if which >= 0:
                first, _, before, to = self._ranges[-1 - which]
                if before > single:
                    if isinstance(to, PdfArray):
                        text = _text(to[key - first])
                    else:
                        text = _advanced(to, key - first)
                    if text is not None:
                        return text
        return _text(self._texts[single]) if single >= 0 else None

    def cid(self, key: int) -> int | None:
        """The CID of a code, or None if the CMap does not give it."""
        cid = self._cids.get(key)
        if cid is None and self._cid_ranges:
            if self._find_cid is None:
                self._find_cid = Ranges([(first, last) for first, last, _ in self._cid_ranges])
            which = self._find_cid.find(key)
            if which >= 0:
                first, _, start = self._cid_ranges[which]
                cid = start + key - first
        return cid


def _is_code(obj: PdfObject) -> bool:
    return isinstance(obj, PdfString) and 1 <= len(obj.value) <= 4


def _is_cid(obj: PdfObject) -> bool:
    return isinstance(obj, PdfInteger) and 0 <= obj.value <= 0x7FFFFFFF


def _text(to: "PdfObject | bytes | str") -> str | None:
    """What a code stands for: UTF-16BE (9.10.3), or a glyph name; None if it is neither."""
    if isinstance(to, str):
        return to
    if isinstance(to, PdfString):
        to = to.value
    if isinstance(to, bytes):
        if len(to) > _MAX_TEXT:
            return None
        return utf16(b"\x00" + to if len(to) == 1 else to + b"\x00" if len(to) % 2 else to)
    return glyph_text(to.value) if isinstance(to, PdfName) else None


def _advanced(to: bytes, offset: int) -> str | None:
    """What a code in a range stands for: the text of the first code, with its last
    character that much further on. None if there is no such character."""
    text = _text(to)
    if not text:
        return text
    last = ord(text[-1]) + offset
    if last > (0xFFFF if text[-1] <= "\uffff" else 0x10FFFF):
        return None
    return text[:-1] + ("\ufffd" if 0xD800 <= last <= 0xDFFF else chr(last))


class CMaps:
    """The CMaps of a document's fonts, kept from page to page, as most pages
    have the same fonts. Only streams are kept, whose data cannot change unnoticed."""

    def __init__(self, reader: "PdfReader") -> None:
        self._reader = reader
        self._kept: dict[int, tuple[PdfStream, bytes, CMap | None, int]] = {}  # by the stream's identity
        self._work = 0

    def get(self, stream: PdfStream) -> "tuple[CMap | None, int]":
        """The CMap in ``stream``, or None if it cannot be read, and how many bytes were read for it."""
        kept = self._kept.get(id(stream))
        if kept is not None and kept[0] is stream and kept[1] is stream.data:
            return kept[2], kept[3]
        cmap, size = None, 0
        try:
            data = self._reader.decode_stream(stream)
            cmap, size = CMap.parse(data), len(data)
        except PdfError:
            pass
        work = 1 + (cmap.work if cmap is not None else 0)
        if self._work + work > _KEPT:
            self._kept.clear()
            self._work = 0
        if work <= _KEPT:
            self._kept[id(stream)] = (stream, stream.data, cmap, size)
            self._work += work
        return cmap, size
