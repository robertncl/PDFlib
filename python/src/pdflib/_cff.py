"""Subsetting of CFF outlines (Adobe Technical Notes 5176, CFF, and 5177, Type 2
charstrings).

The subset is a CID-keyed CFF font program that has only the glyphs kept, the
CID of each being its glyph number in the original font, so nothing else in the
PDF depends on the subset. Glyphs are followed through the subroutines they
call; the numbers of subroutines stay, and those not called become empty. A
glyph whose program does something unusual (arithmetic, an accented letter made
of two others, an error) is not followed: then the font is embedded whole.
"""

from __future__ import annotations

import struct
from typing import Iterable, Sequence

__all__: list[str] = []

# DICT operators (Technical Note 5176, tables 9, 10 and 23). Two-byte ones are 12 << 8 | the second byte.
_FONT_BBOX, _CHARSET, _CHARSTRINGS, _PRIVATE, _SUBRS = 5, 15, 17, 18, 19
_PAINT_TYPE, _CHARSTRING_TYPE, _FONT_MATRIX, _STROKE_WIDTH = 0x0C05, 0x0C06, 0x0C07, 0x0C08
_ROS, _CID_COUNT, _FD_ARRAY, _FD_SELECT, _FONT_NAME = 0x0C1E, 0x0C22, 0x0C24, 0x0C25, 0x0C26

_STANDARD_STRINGS = 391
_RETURN, _ENDCHAR = b"\x0b", b"\x0e"
_MAX_DEPTH = 10  # of subroutine calls (Technical Note 5177, appendix B)
_MAX_STACK = 513
#: The most operators and numbers to read when following glyphs; subroutines can multiply them.
MAX_STEPS = 5_000_000


class CffError(ValueError):
    """The CFF table is damaged, or of a kind that cannot be subset."""


class _Unusual(Exception):
    """A glyph that is not followed."""


#: (operator, its operands, its bytes with the operands)
_Dict = list[tuple[int, list["int | None"], bytes]]
_Index = list[tuple[int, int]]


class _Following:
    """The subroutines called by the glyphs followed so far."""

    def __init__(self, global_subrs: _Index) -> None:
        self.steps = 0
        self.global_subrs = global_subrs
        self.global_used: set[int] = set()
        self.local_used: dict[int, set[int]] = {}


class Cff:
    """The first font of a CFF table."""

    def __init__(self, data: bytes, glyphs: int) -> None:
        self.data = data
        if len(data) < 4 or data[0] != 1:
            raise CffError("the CFF table is not of version 1")
        names, position = self._index(data[2])
        tops, position = self._index(position)
        _, position = self._index(position)  # strings
        self._global_subrs, _ = self._index(position)
        if not names or not tops:
            raise CffError("the CFF table has no font")
        self._name = data[names[0][0]:names[0][1]]
        self._top = self._dict(*tops[0])
        kind = self._operand(self._top, _CHARSTRING_TYPE)
        if kind is not None and kind != 2:
            raise CffError("the CFF table has charstrings of another type than 2")
        self._charstrings, _ = self._index(self._offset(_CHARSTRINGS))
        if len(self._charstrings) < glyphs:
            raise CffError("the CFF table has fewer glyphs than the font")
        self._glyphs = glyphs
        #: Whether the font is CID-keyed: then a PDF names its glyphs by the CIDs of its charset.
        self.cid_keyed = any(op == _ROS for op, _, _ in self._top)
        fonts = [self._top]
        #: The Font DICT of each glyph.
        self._select = [0] * glyphs
        if self.cid_keyed:
            array, _ = self._index(self._offset(_FD_ARRAY))
            fonts = [self._dict(start, end) for start, end in array]
            self._select = self._fd_select(self._offset(_FD_SELECT), len(fonts))
        self._fonts = fonts
        self._privates: list[_Dict] = []
        self._local_subrs: list[_Index] = []
        for font in fonts:
            size, start = self._private(font)
            private = self._dict(start, start + size)
            subrs = self._operand(private, _SUBRS)
            self._privates.append(private)
            self._local_subrs.append(self._index(start + subrs)[0] if subrs else [])

    # -- reading -------------------------------------------------------------------

    def _bytes(self, start: int, size: int) -> bytes:
        if start < 0 or start + size > len(self.data):
            raise CffError("the CFF table is too short")
        return self.data[start:start + size]

    def _u16(self, position: int) -> int:
        return int.from_bytes(self._bytes(position, 2), "big")

    def _index(self, position: int) -> tuple[_Index, int]:
        """The start and end of each item of an INDEX, and the end of the INDEX."""
        count = self._u16(position)
        if count == 0:
            return [], position + 2
        size = self._bytes(position + 2, 1)[0]
        if not 1 <= size <= 4:
            raise CffError("the CFF table has an INDEX with a bad offset size")
        raw = self._bytes(position + 3, (count + 1) * size)
        base = position + 2 + (count + 1) * size
        offsets = [base + int.from_bytes(raw[i:i + size], "big") for i in range(0, len(raw), size)]
        if offsets[0] != base + 1 or offsets[-1] > len(self.data) or any(
                a > b for a, b in zip(offsets, offsets[1:])):
            raise CffError("the CFF table has an INDEX with bad offsets")
        return list(zip(offsets, offsets[1:])), offsets[-1]

    def _dict(self, start: int, end: int) -> _Dict:
        data = self._bytes(start, end - start)
        out: _Dict = []
        operands: list[int | None] = []
        i = begin = 0
        while i < len(data):
            b = data[i]
            i += 1
            if b <= 21:
                if b == 12:
                    if i >= len(data):
                        raise CffError("the CFF table has a DICT that is cut off")
                    b = 0x0C00 | data[i]
                    i += 1
                out.append((b, operands, data[begin:i]))
                operands = []
                begin = i
                continue
            if b == 30:  # a real number: nibbles, up to an F
                while i < len(data) and data[i] & 0x0F != 0x0F and data[i] >> 4 != 0x0F:
                    i += 1
                i += 1
                operands.append(None)
            elif b == 28:
                operands.append(int.from_bytes(data[i:i + 2], "big", signed=True))
                i += 2
            elif b == 29:
                operands.append(int.from_bytes(data[i:i + 4], "big", signed=True))
                i += 4
            elif 32 <= b <= 246:
                operands.append(b - 139)
            elif 247 <= b <= 254:
                if i < len(data):
                    operands.append((b - 247) * 256 + data[i] + 108 if b <= 250 else -(b - 251) * 256 - data[i] - 108)
                i += 1
            else:
                raise CffError("the CFF table has a DICT with a reserved byte")
            if i > len(data):
                raise CffError("the CFF table has a DICT that is cut off")
        return out

    @staticmethod
    def _operand(entries: _Dict, operator: int) -> int | None:
        """The last operand of ``operator``; None if it is missing or not an integer."""
        for op, operands, _ in reversed(entries):
            if op == operator:
                return operands[-1] if operands else None
        return None

    def _offset(self, operator: int) -> int:
        value = self._operand(self._top, operator)
        if value is None or value <= 0:
            raise CffError("the CFF table lacks a part")
        return value

    @staticmethod
    def _private(font: _Dict) -> tuple[int, int]:
        """The size and offset of the Private DICT."""
        for op, operands, _ in reversed(font):
            if op == _PRIVATE:
                if len(operands) != 2 or operands[0] is None or operands[1] is None or operands[0] < 0:
                    raise CffError("the CFF table has a bad Private DICT")
                return operands[0], operands[1]
        return 0, 0

    def _fd_select(self, position: int, fonts: int) -> list[int]:
        kind = self._bytes(position, 1)[0]
        if kind == 0:
            out = list(self._bytes(position + 1, self._glyphs))
        elif kind == 3:
            out = []
            ranges = self._u16(position + 1)
            for i in range(ranges):
                at = position + 3 + 3 * i
                first, after = self._u16(at), self._u16(at + 3)
                if first != len(out) and len(out) < self._glyphs or after <= first:
                    raise CffError("the CFF table has a bad FDSelect")
                out += self._bytes(at + 2, 1) * (min(after, self._glyphs) - len(out))
        else:
            raise CffError("the CFF table has an FDSelect of an unknown format")
        if len(out) != self._glyphs or max(out) >= fonts:
            raise CffError("the CFF table has a bad FDSelect")
        return out

    def identity(self) -> bool:
        """Whether the CID of each glyph is its glyph number, or it has no CID."""
        if not self.cid_keyed:
            return True
        position = self._operand(self._top, _CHARSET)
        if position is None or position <= 2:  # a predefined charset, which is not for CIDs
            return False
        kind = self._bytes(position, 1)[0]
        position += 1
        glyph = 1
        while glyph < self._glyphs:
            if self._u16(position) != glyph:
                return False
            if kind == 0:
                glyph += 1
                position += 2
            elif kind == 1:
                glyph += self._bytes(position + 2, 1)[0] + 1
                position += 3
            elif kind == 2:
                glyph += self._u16(position + 2) + 1
                position += 4
            else:
                raise CffError("the CFF table has a charset of an unknown format")
        return True

    # -- following glyphs ----------------------------------------------------------

    def _follow(self, state: _Following, start: int, end: int, font: int, stack: list[int], stems: int,
                depth: int) -> tuple[int, bool]:
        """Read a charstring or subroutine, noting the subroutines it calls. ``stack``
        holds the operands: only their number matters, and the last, which may be the
        number of a subroutine. Returns the number of stem hints so far, and whether
        the glyph has ended."""
        data = self.data
        i = start
        while i < end:
            state.steps += 1
            if state.steps > MAX_STEPS or len(stack) > _MAX_STACK:
                raise _Unusual
            b = data[i]
            i += 1
            if b >= 32 or b == 28:  # a number
                if b == 28:
                    size = 2
                elif b <= 246:
                    stack.append(b - 139)
                    continue
                else:
                    size = 4 if b == 255 else 1
                if i + size > end:
                    raise _Unusual
                if b == 28:
                    stack.append(int.from_bytes(data[i:i + 2], "big", signed=True))
                elif b == 255:  # 16.16 fixed point
                    stack.append(int.from_bytes(data[i:i + 2], "big", signed=True))
                elif b <= 250:
                    stack.append((b - 247) * 256 + data[i] + 108)
                else:
                    stack.append(-(b - 251) * 256 - data[i] - 108)
                i += size
            elif b in (10, 29):  # callsubr, callgsubr
                subrs = self._local_subrs[font] if b == 10 else state.global_subrs
                bias = 107 if len(subrs) < 1240 else 1131 if len(subrs) < 33900 else 32768
                if not stack or depth >= _MAX_DEPTH:
                    raise _Unusual
                number = stack.pop() + bias
                if not 0 <= number < len(subrs):
                    raise _Unusual
                (state.local_used.setdefault(font, set()) if b == 10 else state.global_used).add(number)
                stems, ended = self._follow(state, *subrs[number], font, stack, stems, depth + 1)
                if ended:
                    return stems, True
            elif b == 11:  # return
                return stems, False
            elif b == 14:  # endchar; with 4 operands, a letter and an accent
                if len(stack) >= 4:
                    raise _Unusual
                return stems, True
            elif b in (1, 3, 18, 23):  # hstem, vstem, hstemhm, vstemhm
                stems += len(stack) // 2
                stack.clear()
            elif b in (19, 20):  # hintmask, cntrmask: a bit for each stem follows
                stems += len(stack) // 2
                stack.clear()
                i += (stems + 7) // 8
            elif b in (4, 5, 6, 7, 8, 21, 22, 24, 25, 26, 27, 30, 31):  # lines, curves, moves
                stack.clear()
            elif b == 12 and i < end and data[i] in (0, 34, 35, 36, 37):  # dotsection and flexes
                i += 1
                stack.clear()
            else:
                raise _Unusual
        return stems, False

    # -- writing -------------------------------------------------------------------

    def subset(self, glyphs: Iterable[int]) -> bytes | None:
        """A CID-keyed CFF font of ``glyphs`` and glyph 0; None if one cannot be followed."""
        kept = sorted({0, *glyphs})
        state = _Following(self._global_subrs)
        try:
            for glyph in kept:
                self._follow(state, *self._charstrings[glyph], self._select[glyph], [], 0, 0)
        except _Unusual:
            return None
        return self._build(kept, state)

    def whole(self) -> bytes:
        """The same font, with the glyph numbers as CIDs."""
        return self._build(range(self._glyphs), None)

    def _subrs(self, subrs: _Index, used: set[int] | None) -> bytes:
        return _write_index([self.data[start:end] if used is None or i in used else _RETURN
                             for i, (start, end) in enumerate(subrs)] if used is None or used else [])

    def _build(self, kept: Sequence[int], state: _Following | None) -> bytes:
        """``state`` says which subroutines to keep; None keeps all."""
        fonts = sorted({self._select[glyph] for glyph in kept})
        front = (b"\x01\x00\x04\x04" + _write_index([self._name]))
        strings = _write_index([b"Adobe", b"Identity", self._name])
        global_subrs = self._subrs(self._global_subrs, state.global_used if state else None)
        copied = b"".join(_last(self._top, op) for op in (_FONT_BBOX, _PAINT_TYPE, _FONT_MATRIX, _STROKE_WIDTH))
        charset = b"\x02" + b"".join(struct.pack(">HH", first, count - 1) for first, count, _ in
                                     _runs([(glyph, 0) for glyph in kept[1:]]))
        runs = _runs([(i, self._select[glyph]) for i, glyph in enumerate(kept)])
        select = (b"\x03" + struct.pack(">H", len(runs))
                  + b"".join(struct.pack(">HB", first, fonts.index(font)) for first, _, font in runs)
                  + struct.pack(">H", len(kept)))
        charstrings = _write_index([self.data[slice(*self._charstrings[glyph])] for glyph in kept])
        privates = []
        for font in fonts:
            private = b"".join(raw for op, _, raw in self._privates[font] if op != _SUBRS)
            size = len(private)
            subrs = self._subrs(self._local_subrs[font],
                                state.local_used.get(font, set()) if state else None)
            if len(subrs) > 2:  # right after the Private DICT, from whose start the offset counts
                size += 6
                private += _number(size) + bytes([_SUBRS]) + subrs
            privates.append((size, private))

        def top(charset_at: int, select_at: int, charstrings_at: int, fonts_at: int) -> bytes:
            return _write_index([
                _number(_STANDARD_STRINGS) + _number(_STANDARD_STRINGS + 1) + _number(0) + b"\x0c\x1e" + copied
                + _number(kept[-1] + 1) + b"\x0c\x22" + _number(charset_at) + bytes([_CHARSET])
                + _number(select_at) + b"\x0c\x25" + _number(charstrings_at) + bytes([_CHARSTRINGS])
                + _number(fonts_at) + b"\x0c\x24"])

        def font_array(position: int) -> bytes:
            items = []
            for font, (size, private) in zip(fonts, privates):
                items.append((_last(self._fonts[font], _FONT_MATRIX) if self.cid_keyed else b"")
                             + _number(_STANDARD_STRINGS + 2) + b"\x0c\x26"
                             + _number(size) + _number(position) + bytes([_PRIVATE]))
                position += len(private)
            return _write_index(items)

        # Numbers take 5 bytes each, so the lengths do not depend on the offsets.
        charset_at = len(front) + len(top(0, 0, 0, 0)) + len(strings) + len(global_subrs)
        select_at = charset_at + len(charset)
        charstrings_at = select_at + len(select)
        fonts_at = charstrings_at + len(charstrings)
        privates_at = fonts_at + len(font_array(0))
        return b"".join((front, top(charset_at, select_at, charstrings_at, fonts_at), strings, global_subrs, charset,
                         select, charstrings, font_array(privates_at), *(private for _, private in privates)))


def _last(entries: _Dict, operator: int) -> bytes:
    """The bytes of the last ``operator``, with its operands; none if it is missing."""
    return next((raw for op, _, raw in reversed(entries) if op == operator), b"")


def _runs(items: list[tuple[int, int]]) -> list[tuple[int, int, int]]:
    """Runs of consecutive numbers with the same value: (first number, how many, value)."""
    out: list[tuple[int, int, int]] = []
    for number, value in items:
        if out and out[-1][0] + out[-1][1] == number and out[-1][2] == value:
            out[-1] = (out[-1][0], out[-1][1] + 1, value)
        else:
            out.append((number, 1, value))
    return out


def _number(value: int) -> bytes:
    """An integer in a DICT, always 5 bytes."""
    return b"\x1d" + struct.pack(">i", value)


def _write_index(items: list[bytes]) -> bytes:
    if not items:
        return b"\0\0"
    end = 1 + sum(map(len, items))
    size = (end.bit_length() + 7) // 8
    offsets = [1]
    for item in items:
        offsets.append(offsets[-1] + len(item))
    return (struct.pack(">HB", len(items), size) + b"".join(o.to_bytes(size, "big") for o in offsets)
            + b"".join(items))
