"""CMaps (ISO 32000-1:2008, 9.7.5 and 9.10.3): how many bytes each code of a
composite font has, which CIDs the codes stand for, and their text (ToUnicode).
They are in the file, or known by their names.

A CMap may map ranges of any length and any number of times over, so ranges
are kept as they are and looked up, not written out code by code.
"""

from __future__ import annotations

from bisect import bisect_right
from typing import TYPE_CHECKING

from . import _cjk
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
        # For each place in a code and each byte, the ranges that have the byte there: the bits of a number. And
        # those of each size. Set at once, when it is first needed, as threads share the CMaps known by name.
        self._bits: tuple[list[list[int]], list[int]] | None = None
        #: The size of all codes; 0 if they differ.
        self.only = 2

    def include(self, spaces: "CodeSpaces") -> None:
        """Add the ranges of another CMap."""
        for low, high in spaces._ranges:
            self.add(low, high)

    def add(self, low: bytes, high: bytes) -> None:
        if len(self._ranges) < _MAX_CODE_SPACES:
            self._ranges.append((low, high))
            self.only = len(low) if len(self._ranges) == 1 or self.only == len(low) else 0
            self._bits = None

    def _prepare(self) -> tuple[list[list[int]], list[int]]:
        having: list[list[int]] = []
        sized = [0] * 5
        for i, (low, _) in enumerate(self._ranges):
            sized[len(low)] |= 1 << i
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
            having.append(row)
        return having, sized

    def size(self, data: bytes, pos: int) -> int:
        """How many bytes the code at ``data[pos]`` has."""
        if self.only:
            return self.only
        if self._bits is None:
            self._bits = self._prepare()
        having, sized = self._bits
        found = -1  # the ranges that have the bytes so far
        for place in range(min(4, len(data) - pos)):
            now = found & having[place][data[pos + place]]
            if now & sized[place + 1]:
                return place + 1
            if not now:
                break
            found = now
        # Not in any range: the shortest of those that have the most bytes of it (9.7.6.3).
        return next(size for size in range(1, 5) if found & sized[size])


class CMap:
    """What extraction needs from a CMap. Codes are given by their :func:`code_key`."""

    def __init__(self) -> None:
        self.spaces = CodeSpaces()
        #: Whether text goes from top to bottom (its ``WMode``).
        self.vertical = False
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
        self._base: CMap | None = None

    def _use(self, base: "CMap | None") -> None:
        """Take what this CMap does not give from another one (9.7.5.3)."""
        if base is not None and self._base is None:
            self._base = base
            self.spaces.include(base.spaces)

    @property
    def collection(self) -> "_cjk.Collection | None":
        """The character collection of its CIDs, if it is known by the CMap's name."""
        return self._base.collection if self._base is not None else None

    @classmethod
    def parse(cls, data: bytes, base: "CMap | None" = None, vertical: bool = False) -> "CMap":
        """Read a CMap, which may be based on another one. ``vertical`` is what its dictionary says, which
        counts if the CMap itself does not say it."""
        cmap = cls()
        cmap.vertical = vertical
        cmap._use(base)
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
            elif operator == "usecmap" and operands and isinstance(operands[-1], PdfName):
                cmap._use(predefined(operands[-1].value))
            elif operator == "def" and operands[-2:-1] == [PdfName("WMode")] and isinstance(operands[-1], PdfInteger):
                cmap.vertical = operands[-1].value != 0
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
        return self._base.text(size, code) if self._base is not None else None

    def encoded_text(self, size: int, code: int) -> str | None:
        """The text of a code of a font that has this CMap as its encoding: only predefined ones give it."""
        if self._base is not None and self._own_cid(code_key(size, code)) is None:
            return self._base.encoded_text(size, code)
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
        cid = self._own_cid(key)
        return self._base.cid(key) if cid is None and self._base is not None else cid

    def _own_cid(self, key: int) -> int | None:
        cid = self._cids.get(key)
        if cid is None and self._cid_ranges:
            if self._find_cid is None:
                self._find_cid = Ranges([(first, last) for first, last, _ in self._cid_ranges])
            which = self._find_cid.find(key)
            if which >= 0:
                first, _, start = self._cid_ranges[which]
                cid = start + key - first
        if cid is None:  # some files have the operators for text in their encodings: these are then CIDs too
            text = self._entry(key)
            cid = ord(text) if text is not None and len(text) == 1 else None
        return cid


class _Identity(CMap):
    """Identity-H and Identity-V: codes of two bytes that are CIDs."""

    def __init__(self, vertical: bool) -> None:
        super().__init__()
        self.vertical = vertical

    def cid(self, key: int) -> int | None:
        return key & 0xFFFFFFFF


class _Predefined(CMap):
    """A CMap for Chinese, Japanese or Korean that is known by its name (9.7.5.2)."""

    def __init__(self, name: str, table: _cjk.Table) -> None:
        super().__init__()
        self.vertical = name.endswith("V")
        self._table = table
        # What a glyph for vertical writing means is what the horizontal one means: some arrows are drawn turned.
        self._plain = table.base if self.vertical and table.base is not None else table
        self._collection = _cjk.collection(table.collection)
        spaces = table.spaces
        #: The codes are the characters themselves, in this encoding.
        self._codec = None
        if name.startswith("Uni"):
            self._codec = "utf-8" if "UTF8" in name else "utf-32-be" if "UTF32" in name else "utf-16-be"
            spaces = _UNICODE_SPACES.get(self._codec, spaces)
        for low, high in spaces:
            self.spaces.add(bytes.fromhex(low), bytes.fromhex(high))

    @property
    def collection(self) -> "_cjk.Collection | None":
        return self._collection

    def _character(self, size: int, code: int) -> int | None:
        """The code of the character in Unicode, or None if there is no such character."""
        try:
            return ord(code.to_bytes(size, "big").decode(self._codec)) if self._codec else code
        except UnicodeDecodeError:
            return None

    def cid(self, key: int) -> int | None:
        code = self._character(key >> 32, key & 0xFFFFFFFF)
        return self._table.cid(code) if code is not None else None

    def encoded_text(self, size: int, code: int) -> str | None:
        """The text of a code: the character that it is or that its CID stands for, or U+FFFD if there is none."""
        character = self._character(size, code)
        if character is None:
            return "\ufffd"
        private = 0xE000 <= character <= 0xF8FF or character >= 0xF0000
        if self._codec and character >= 32 and not private:
            return chr(character)
        cid = self._plain.cid(character)
        text = self._collection.text(cid) if self._collection is not None and cid is not None else ""
        return text or (chr(character) if self._codec else "\ufffd")


# UniJIS-UTF8-H, UniJIS-UTF16-H and UniJIS-UTF32-H have one table. Those with UCS2 in their names have
# others, but files may have codes of four bytes for them too.
_UNICODE_SPACES = {
    "utf-8": [("00", "7F"), ("C080", "DFBF"), ("E08080", "EFBFBF"), ("F0808080", "F7BFBFBF")],
    "utf-16-be": [("0000", "D7FF"), ("D800DC00", "DBFFDFFF"), ("E000", "FFFF")],
}
#: The CMap for codes of two bytes that are CIDs.
IDENTITY = _Identity(False)
_PREDEFINED: dict[str, CMap] = {"Identity-H": IDENTITY, "Identity-V": _Identity(True)}


def predefined(name: str) -> CMap | None:
    """The predefined CMap with this name (9.7.5.2, Table 118), or None if there is none."""
    cmap = _PREDEFINED.get(name)
    if cmap is None:
        table = _cjk.table(name.replace("UTF8", "UTF32").replace("UTF16", "UTF32"))
        if table is not None:
            cmap = _PREDEFINED[name] = _Predefined(name, table)
    return cmap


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
        # By the stream's identity, and whether another CMap is based on it: then it is read without its own base.
        self._kept: dict[tuple[int, bool], tuple[PdfStream, bytes, CMap | None, int]] = {}
        self._work = 0

    def get(self, stream: PdfStream, is_base: bool = False) -> "tuple[CMap | None, int]":
        """The CMap in ``stream``, or None if it cannot be read, and how many bytes were read for it."""
        key = (id(stream), is_base)
        kept = self._kept.get(key)
        if kept is not None and kept[0] is stream and kept[1] is stream.data:
            return kept[2], kept[3]
        cmap, size = self._read(stream, is_base)
        work = 1 + (cmap.work if cmap is not None else 0)
        if self._work + work > _KEPT:
            self._kept.clear()
            self._work = 0
        if work <= _KEPT:
            self._kept[key] = (stream, stream.data, cmap, size)
            self._work += work
        return cmap, size

    def _read(self, stream: PdfStream, is_base: bool) -> "tuple[CMap | None, int]":
        try:
            data = self._reader.decode_stream(stream)
            base, size = None, 0
            use = self._reader.resolve(stream.dictionary.get("UseCMap"))
            if isinstance(use, PdfName):
                base = predefined(use.value)
            elif isinstance(use, PdfStream) and not is_base:
                base, size = self.get(use, True)
            mode = self._reader.resolve(stream.dictionary.get("WMode"))
            cmap = CMap.parse(data, base, isinstance(mode, PdfInteger) and mode.value != 0)
            if base is not None:
                cmap.work += base.work
            return cmap, len(data) + size
        except PdfError:
            return None, 0
