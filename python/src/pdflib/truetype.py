"""Embedding TrueType fonts, subset to the glyphs a document uses.

The font is read from its tables as the OpenType specification describes them
(head, hhea, maxp, hmtx, loca, glyf, cmap, name, OS/2, post), and embedded as
ISO 32000-1:2008 describes: a Type 0 font with Identity-H encoding (9.7.5.2)
over a CIDFontType2 font whose CIDs are glyph indexes (9.7.4.2), a font
descriptor with the subset font program as FontFile2 (9.8, 9.9), and a
ToUnicode CMap so that text can be copied and searched (9.10.3).

Subsetting keeps the glyph indexes: glyphs that are not used, directly or as
parts of composite glyphs, become empty, so the subset is a valid font with
the same numbering. Fonts whose OS/2 table forbids embedding are refused;
fonts that forbid subsetting are embedded whole.

Fonts with CFF outlines are embedded as a CID-keyed CFF program of the glyphs
used (FontFile3, Subtype CIDFontType0C) under a CIDFontType0 font whose CIDs are
the original glyph numbers; or whole, as an OpenType font program, if the font
forbids subsetting or cannot be subset. A font of a collection (.ttc, .otc) is chosen by
index and written out as a font file of its own.

Text is shaped with the font's layout tables: see ``_layout`` for simple text
and ``_shaping`` for text that is written right to left, joined or in
syllables, or has combining marks. Not done: vertical writing.

Untrusted fonts: every read is checked against the table it reads from, and
composite glyphs are followed once each, so a damaged or hostile font raises
:class:`FontFormatError` instead of reading out of bounds or looping.
"""

from __future__ import annotations

import hashlib
import os
import struct
from typing import Callable

from . import _cff, _layout, _shaping, _unicode
from .objects import (PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfReference, PdfStream,
                      PdfString, to_pdf)

__all__ = ["TrueTypeFont", "FontFormatError"]

# OS/2 fsType bits (OpenType specification, OS/2 table).
_RESTRICTED = 0x0002
_NO_SUBSETTING = 0x0100
_BITMAP_ONLY = 0x0200

# Tables kept in the subset; the others (layout, hinting caches, signatures) are dropped.
_KEPT_TABLES = (b"OS/2", b"cmap", b"cvt ", b"fpgm", b"glyf", b"head", b"hhea", b"hmtx", b"loca", b"maxp",
                b"name", b"post", b"prep")


class FontFormatError(ValueError):
    """The bytes are not a TrueType font this library can embed."""


class _Reader:
    """Bounds-checked big-endian reads from one table."""

    __slots__ = ("data", "start", "end", "name", "entries")

    #: The most entries kept of one table. The offsets of a layout table can lead to the
    #: same entries again and again, so a small damaged font could ask for any number.
    MAX_ENTRIES = 500_000

    def __init__(self, data: bytes, start: int, end: int, name: str) -> None:
        self.data, self.start, self.end, self.name = data, start, end, name
        self.entries = 0

    def take(self, count: int) -> int:
        """``count``, noted as entries that are about to be read and kept."""
        self.entries += count
        if self.entries > self.MAX_ENTRIES:
            raise FontFormatError(f"the {self.name} table is too large")
        return count

    def _check(self, offset: int, size: int) -> int:
        if offset < 0 or self.start + offset + size > self.end:
            raise FontFormatError(f"the {self.name} table is too short")
        return self.start + offset

    def u8(self, offset: int) -> int:
        return self.data[self._check(offset, 1)]

    def u16(self, offset: int) -> int:
        return struct.unpack_from(">H", self.data, self._check(offset, 2))[0]

    def i16(self, offset: int) -> int:
        return struct.unpack_from(">h", self.data, self._check(offset, 2))[0]

    def u32(self, offset: int) -> int:
        return struct.unpack_from(">I", self.data, self._check(offset, 4))[0]

    def bytes(self, offset: int, size: int) -> bytes:
        position = self._check(offset, size)
        return self.data[position:position + size]

    @property
    def length(self) -> int:
        return self.end - self.start


def _assemble(tables: dict[bytes, bytes], version: int) -> bytes:
    """A font file of ``tables``, in tag order, with checksums and the head
    table's checkSumAdjustment set."""
    tags = sorted(tables)
    search = 1 << (len(tags).bit_length() - 1)
    out = bytearray(struct.pack(">IHHHH", version, len(tags), search * 16, search.bit_length() - 1,
                                len(tags) * 16 - search * 16))
    offset = 12 + 16 * len(tags)
    body = bytearray()
    head_offset = -1
    for tag in tags:
        table = tables[tag]
        if tag == b"head":
            head_offset = offset + len(body)
            table = table[:8] + b"\0\0\0\0" + table[12:]  # checkSumAdjustment, set below
        out += struct.pack(">4sIII", tag, _checksum(table), offset + len(body), len(table))
        body += table + b"\0" * (-len(table) % 4)
    font = out + body
    if head_offset >= 0:
        struct.pack_into(">I", font, head_offset + 8, (0xB1B0AFBA - _checksum(bytes(font))) & 0xFFFFFFFF)
    return bytes(font)


def _note(used: dict[int, str], glyphs: list[tuple[int, str]]) -> None:
    """Note the first text of each glyph, or the first that it draws alone: see :data:`_shaping.PART`."""
    for glyph, part in glyphs:
        old = used.get(glyph)
        if not old or old[0] == _shaping.PART and part and part[0] != _shaping.PART:
            used[glyph] = part


def _checksum(data: bytes) -> int:
    data += b"\0" * (-len(data) % 4)
    return sum(struct.unpack(">%dI" % (len(data) // 4), data)) & 0xFFFFFFFF


class TrueTypeFont:
    """A TrueType font to draw text with, embedded in the documents that use it.

    Pass it where a drawing method takes a font name::

        font = TrueTypeFont.open("NotoSans-Regular.ttf")
        page.draw_text("Привет, 世界", 72, 700, font=font, size=14)

    Metrics are in thousandths of the font size, like those of the standard
    fonts. Only the glyphs that are drawn are embedded.
    """

    #: Bytes per character code: glyph indexes, two bytes each (Identity-H).
    code_size = 2

    def __init__(self, data: bytes, index: int = 0) -> None:
        data = bytes(data)
        self._data = data
        if len(data) < 12:
            raise FontFormatError("not a TrueType font: too short")
        start = 0
        if data[:4] == b"ttcf":  # a collection: pick one of its fonts by index
            fonts = struct.unpack_from(">I", data, 8)[0]
            if not isinstance(index, int) or not 0 <= index < fonts or 12 + 4 * fonts > len(data):
                raise FontFormatError(f"the collection has {fonts} fonts; there is no font {index}")
            start = struct.unpack_from(">I", data, 12 + 4 * index)[0]
            if start + 12 > len(data):
                raise FontFormatError("the collection's font directory lies past its end")
        elif index != 0:
            raise FontFormatError("not a font collection: the only font is font 0")
        version = data[start:start + 4]
        if version not in (b"\x00\x01\x00\x00", b"true", b"OTTO"):
            raise FontFormatError("not a TrueType or OpenType font")
        #: Whether the outlines are CFF (an OpenType .otf font), not TrueType.
        self.cff = version == b"OTTO"
        count = struct.unpack_from(">H", data, start + 4)[0]
        if start + 12 + 16 * count > len(data):
            raise FontFormatError("the font's table directory is cut off")
        self._tables: dict[bytes, tuple[int, int]] = {}
        for i in range(count):
            tag, _, offset, length = struct.unpack_from(">4sIII", data, start + 12 + 16 * i)
            if offset + length > len(data):
                raise FontFormatError(f"the {tag.decode('latin-1')!r} table runs past the end of the font")
            self._tables.setdefault(tag, (offset, length))
        outlines = (b"CFF ",) if self.cff else (b"loca", b"glyf")
        for tag in (b"head", b"hhea", b"maxp", b"hmtx", *outlines, b"cmap"):
            if tag not in self._tables:
                raise FontFormatError(f"the font has no {tag.decode('latin-1')!r} table")

        head = self._table(b"head")
        self.units_per_em = head.u16(18)
        if not 16 <= self.units_per_em <= 16384:
            raise FontFormatError("the font's units per em are out of range")
        self._bbox = tuple(head.i16(o) for o in (36, 38, 40, 42))
        self._long_loca = head.i16(50) != 0

        self.num_glyphs = self._table(b"maxp").u16(4)
        if self.num_glyphs == 0:
            raise FontFormatError("the font has no glyphs")
        hhea = self._table(b"hhea")
        ascender, descender = hhea.i16(4), hhea.i16(6)
        metrics = hhea.u16(34)
        if not 1 <= metrics <= self.num_glyphs:
            raise FontFormatError("the font's horizontal metrics count is out of range")
        hmtx = self._table(b"hmtx")
        self._advances = [hmtx.u16(4 * min(g, metrics - 1)) for g in range(self.num_glyphs)]

        self._loca: list[int] = []
        if not self.cff:
            loca = self._table(b"loca")
            glyf_length = self._tables[b"glyf"][1]
            if self._long_loca:
                self._loca = [loca.u32(4 * i) for i in range(self.num_glyphs + 1)]
            else:
                self._loca = [loca.u16(2 * i) * 2 for i in range(self.num_glyphs + 1)]
            for i in range(self.num_glyphs):
                if not self._loca[i] <= self._loca[i + 1] <= glyf_length:
                    raise FontFormatError(f"glyph {i} lies outside the glyf table")

        fs_type = 0
        cap_height = None
        if b"OS/2" in self._tables:
            os2 = self._table(b"OS/2")
            fs_type = os2.u16(8)
            if os2.u16(0) >= 2 and os2.length >= 90:
                cap_height = os2.i16(88)
        if fs_type & 0x000F == _RESTRICTED:
            raise FontFormatError("the font's license does not allow embedding it (OS/2 fsType)")
        if fs_type & _BITMAP_ONLY:
            raise FontFormatError("the font's license allows embedding only its bitmaps (OS/2 fsType)")
        self._subset = not fs_type & _NO_SUBSETTING
        self._outlines: _cff.Cff | None = None
        if self.cff:
            offset, length = self._tables[b"CFF "]
            try:
                self._outlines = _cff.Cff(data[offset:offset + length], self.num_glyphs)
                self._identity = self._outlines.identity()
            except _cff.CffError as e:
                raise FontFormatError(str(e)) from None

        italic_angle = 0
        fixed_pitch = False
        if b"post" in self._tables:
            post = self._table(b"post")
            italic_angle = struct.unpack(">i", post.bytes(4, 4))[0]
            fixed_pitch = post.u32(12) != 0
        self._italic_angle = italic_angle  # 16.16 fixed point
        self._fixed_pitch = fixed_pitch

        #: The font's PostScript name, from its name table.
        self.name = self._postscript_name()
        self.ascent = self._scale(ascender)
        self.descent = self._scale(descender)
        self.cap_height = self._scale(cap_height if cap_height is not None else ascender)
        self._cmap = self._find_cmap()
        self._glyph_cache: dict[int, int] = {}
        self._blocks: dict[int, dict[int, str]] = {}  # the first character of each glyph, by 256 characters
        #: Whether to use the font's ligatures (GSUB ``liga``). Set it before drawing with the font.
        self.ligatures = True
        #: Whether to kern (GPOS ``kern``, else the ``kern`` table). Set it before drawing with the font.
        self.kerning = True
        self._substitutions: _layout.Substitutions | None = None
        self._kerns: _layout.Kerning | None = None
        self._pair_cache: dict[tuple[int, int], int] = {}
        self._shaping: tuple[_shaping.GlyphClasses, _shaping.Substitutions, _shaping.Positions] | None = None

    @classmethod
    def open(cls, path: str | os.PathLike[str], index: int = 0) -> "TrueTypeFont":
        """Read a .ttf or .otf font, or font ``index`` of a .ttc or .otc collection."""
        with open(path, "rb") as f:
            return cls(f.read(), index)

    def _table(self, tag: bytes) -> _Reader:
        offset, length = self._tables[tag]
        return _Reader(self._data, offset, offset + length, tag.decode("latin-1").strip())

    def _scale(self, value: int) -> int:
        """Font units to thousandths of an em, rounded to the nearest (halves up)."""
        return (value * 1000 + self.units_per_em // 2) // self.units_per_em  # floor division

    def _postscript_name(self) -> str:
        if b"name" not in self._tables:
            return "Font"
        name = self._table(b"name")
        count, strings = name.u16(2), name.u16(4)
        found = None
        for platform in (3, 1):
            for i in range(count):
                record = 6 + 12 * i
                if name.u16(record) != platform or name.u16(record + 6) != 6:
                    continue
                raw = name.bytes(strings + name.u16(record + 10), name.u16(record + 8))
                found = raw.decode("utf-16-be", "replace") if platform == 3 else raw.decode("latin-1")
                break
            if found is not None:
                break
        # A PDF name made of printable ASCII without delimiters (9.6.2.1, 7.3.5).
        clean = "".join(c for c in (found or "") if "!" <= c <= "~" and c not in "[](){}<>/%#")[:63]
        return clean or "Font"

    def _find_cmap(self) -> tuple[int, int, int]:
        """The Unicode subtable: (format, offset in the cmap table, length)."""
        cmap = self._table(b"cmap")
        count = cmap.u16(2)
        subtables: dict[tuple[int, int], int] = {}
        for i in range(count):
            platform, encoding, offset = cmap.u16(4 + 8 * i), cmap.u16(6 + 8 * i), cmap.u32(8 + 8 * i)
            subtables.setdefault((platform, encoding), offset)
        for key in ((3, 10), (0, 6), (0, 4), (3, 1), (0, 3), (0, 2), (0, 1), (0, 0)):
            offset = subtables.get(key)
            if offset is None:
                continue
            fmt = cmap.u16(offset)
            if fmt == 12:
                return 12, offset, cmap.u32(offset + 4)
            if fmt == 4:
                return 4, offset, cmap.u16(offset + 2)
        raise FontFormatError("the font has no Unicode character map (cmap format 4 or 12)")

    def glyph(self, code_point: int) -> int:
        """The glyph for a Unicode code point, or 0 (the missing glyph) when there is none."""
        cached = self._glyph_cache.get(code_point)
        if cached is None:
            cached = self._glyph_cache[code_point] = self._lookup(code_point)
        return cached

    def _lookup(self, c: int) -> int:
        fmt, offset, length = self._cmap
        cmap = self._table(b"cmap")
        if fmt == 12:
            groups = cmap.u32(offset + 12)
            if 16 + 12 * groups > length:
                raise FontFormatError("the cmap table is too short")
            low, high = 0, groups - 1
            while low <= high:
                middle = (low + high) // 2
                record = offset + 16 + 12 * middle
                start, end = cmap.u32(record), cmap.u32(record + 4)
                if c < start:
                    high = middle - 1
                elif c > end:
                    low = middle + 1
                else:
                    glyph = cmap.u32(record + 8) + c - start
                    return glyph if glyph < self.num_glyphs else 0
            return 0
        if c > 0xFFFF:
            return 0
        segments = cmap.u16(offset + 6) // 2
        ends, starts = offset + 14, offset + 16 + 2 * segments
        deltas, ranges = starts + 2 * segments, starts + 4 * segments
        low, high = 0, segments - 1
        while low < high:  # the first segment whose end is at least c
            middle = (low + high) // 2
            if cmap.u16(ends + 2 * middle) < c:
                low = middle + 1
            else:
                high = middle
        if segments == 0 or cmap.u16(ends + 2 * low) < c or cmap.u16(starts + 2 * low) > c:
            return 0
        start = cmap.u16(starts + 2 * low)
        delta = cmap.u16(deltas + 2 * low)
        range_offset = cmap.u16(ranges + 2 * low)
        if range_offset == 0:
            glyph = (c + delta) & 0xFFFF
        else:
            glyph = cmap.u16(ranges + 2 * low + range_offset + 2 * (c - start))
            if glyph != 0:
                glyph = (glyph + delta) & 0xFFFF
        return glyph if glyph < self.num_glyphs else 0

    # -- the font interface the drawing methods use ---------------------------

    def _layout(self) -> tuple[_layout.Substitutions, _layout.Kerning]:
        """The font's ligatures and kerning, read at first use. A damaged layout
        table is left out: the font then draws without it."""
        if self._substitutions is None or self._kerns is None:
            try:
                self._substitutions = _layout.Substitutions(self._optional(b"GSUB"), self.num_glyphs)
            except FontFormatError:
                self._substitutions = _layout.Substitutions(None, self.num_glyphs)
            try:
                self._kerns = _layout.Kerning(self._optional(b"GPOS"), self._optional(b"kern"))
            except FontFormatError:
                self._kerns = _layout.Kerning(None, None)
        return self._substitutions, self._kerns

    def _optional(self, tag: bytes) -> _Reader | None:
        return self._table(tag) if tag in self._tables else None

    def _shape(self, text: str, strict: bool = True) -> list[tuple[int, str]]:
        """The glyphs that draw ``text``, each with the text it stands for. With
        ``strict``, a character the font has no glyph for raises ValueError.
        Ligatures form within runs of text between spaces."""
        glyphs = []
        for char in text:
            glyph = self.glyph(ord(char))
            if glyph == 0 and strict:
                raise ValueError(f"{self.name} has no glyph for {char!r} (U+{ord(char):04X})")
            glyphs.append((glyph, char))
        if not self.ligatures:
            return glyphs
        substitutions, _ = self._layout()
        if not substitutions.lookups:
            return glyphs
        out: list[tuple[int, str]] = []
        start = 0
        for i, (_, char) in enumerate([*glyphs, (0, " ")]):
            if char == " ":
                out += substitutions.apply(glyphs[start:i])
                out += glyphs[i:i + 1]
                start = i + 1
        return out

    def _glyphs(self, text: str) -> list[int]:
        return [g for g, _ in self._shape(text)]

    def encode(self, text: str) -> bytes:
        """The character codes for ``text``: glyph indexes, two bytes each, after
        ligatures are formed; from left to right, so those of right-to-left text
        start with its end.

        Raises ValueError for a character the font has no glyph for.
        """
        if _unicode.is_complex(text):
            return _shaping.Paragraph(self, text).line(0, len(text)).codes
        return b"".join(struct.pack(">H", g) for g in self._glyphs(text))

    def line(self, text: str) -> _shaping.TextLine:
        """``text`` as a line to draw. Raises ValueError like :meth:`encode`."""
        if _unicode.is_complex(text):
            return _shaping.Paragraph(self, text).line(0, len(text))
        return _shaping.TextLine.simple(self, self.encode(text))

    def _record(self, used: dict[int, str], text: str, lines: "list[_shaping.TextLine] | None" = None) -> None:
        """Note the glyphs ``text`` draws, each with the first text it stood for.
        ``lines`` are those it was broken into, if it was."""
        for line in text.split("\n"):
            if not _unicode.is_complex(line):
                glyphs = self._shape(line, strict=False)
            elif lines is None:
                glyphs = _shaping.Paragraph(self, line, strict=False).line(0, len(line)).glyphs
            else:
                continue
            _note(used, glyphs)
        for shaped in lines or ():
            _note(used, shaped.glyphs)

    def _drawn_for(self, glyph: int, near: int) -> str:
        """The first character with ``glyph`` in the block of 256 that ``near`` is in; empty if none has it."""
        block = self._blocks.get(near >> 8)
        if block is None:
            block = self._blocks[near >> 8] = {}
            for c in range(near & ~0xFF, (near | 0xFF) + 1):
                block.setdefault(self.glyph(c), chr(c))
        return block.get(glyph, "") if glyph else ""

    def _has(self, c: int) -> bool:
        """Whether complex text can have character ``c``."""
        return self.glyph(c) != 0 or _unicode.is_ignorable(c) or _shaping.has_parts(self, c)

    def can_encode(self, text: str) -> bool:
        if _unicode.is_complex(text):
            return all(self._has(ord(c)) for c in text)
        return all(self.glyph(ord(c)) != 0 for c in text)

    def _tables_for_shaping(self) -> "tuple[_shaping.GlyphClasses, _shaping.Substitutions, _shaping.Positions]":
        """The tables for complex text, read at first use. A damaged one is left out."""
        if self._shaping is None:
            try:
                gdef = _shaping.GlyphClasses(self._optional(b"GDEF"))
            except FontFormatError:
                gdef = _shaping.GlyphClasses(None)
            try:
                gsub = _shaping.Substitutions(self._optional(b"GSUB"), gdef, self.num_glyphs)
            except FontFormatError:
                gsub = _shaping.Substitutions(None, gdef, self.num_glyphs)
            try:
                gpos = _shaping.Positions(self._optional(b"GPOS"), gdef, self.num_glyphs)
            except FontFormatError:
                gpos = _shaping.Positions(None, gdef, self.num_glyphs)
            self._shaping = gdef, gsub, gpos
        return self._shaping

    def _width(self, glyph: int) -> int:
        return self._scale(self._advances[glyph])

    def _pair(self, left: int, right: int) -> int:
        """The kerning between two glyphs, in thousandths of the font size."""
        if not self.kerning:
            return 0
        key = (left, right)
        value = self._pair_cache.get(key)
        if value is None:
            _, kerns = self._layout()
            value = self._pair_cache[key] = 0 if kerns.empty else self._scale(kerns.pair(left, right))
        return value

    def kern_between(self, left: bytes, right: bytes) -> int:
        """The kerning between the last code of ``left`` and the first of
        ``right``, in thousandths of the font size."""
        if len(left) < 2 or len(right) < 2:
            return 0
        return self._pair(struct.unpack_from(">H", left, len(left) - 2)[0], struct.unpack_from(">H", right)[0])

    def kerned(self, codes: bytes) -> list[bytes | int]:
        """``codes`` split where kerning moves the next glyph: runs of codes with,
        between them, the adjustment to make (a TJ operand, 9.4.3)."""
        glyphs = [g for (g,) in struct.iter_unpack(">H", codes[: len(codes) // 2 * 2])]
        parts: list[bytes | int] = []
        start = 0
        for i in range(1, len(glyphs)):
            kern = self._pair(glyphs[i - 1], glyphs[i])
            if kern:
                parts += [codes[2 * start:2 * i], -kern]
                start = i
        parts.append(codes[2 * start:])
        return parts

    def code_width(self, codes: bytes) -> int:
        """Total advance width of character codes, kerning included, in thousandths of the font size."""
        glyphs = [g for (g,) in struct.iter_unpack(">H", codes[: len(codes) // 2 * 2])]
        width = sum(self._width(g) for g in glyphs)
        if self.kerning:
            width += sum(self._pair(a, b) for a, b in zip(glyphs, glyphs[1:]))
        return width

    def width(self, text: str, size: float) -> float:
        """Advance width of ``text`` at ``size`` points, in points."""
        return self.line(text).width * size / 1000

    def __repr__(self) -> str:
        return f"TrueTypeFont({self.name!r})"

    # -- embedding --------------------------------------------------------------

    def _kept_glyphs(self, used: dict[int, str]) -> list[int]:
        """Glyph 0, the glyphs drawn, and every glyph they are built from, sorted."""
        if not self._subset:
            return list(range(self.num_glyphs))
        if self._outlines is not None:
            return sorted({0, *used})
        kept: set[int] = set()
        work = [0, *used]
        glyf = self._table(b"glyf")
        while work:
            glyph = work.pop()
            if glyph in kept:
                continue
            kept.add(glyph)
            start, end = self._loca[glyph], self._loca[glyph + 1]
            if end - start < 10 or glyf.i16(start) >= 0:
                continue
            position = start + 10  # a composite glyph: follow its components
            while True:
                flags, component = glyf.u16(position), glyf.u16(position + 2)
                if component < self.num_glyphs and component not in kept:
                    work.append(component)
                position += 4 + (4 if flags & 0x0001 else 2)
                if flags & 0x0008:
                    position += 2
                elif flags & 0x0040:
                    position += 4
                elif flags & 0x0080:
                    position += 8
                if not flags & 0x0020 or position >= end:
                    break
        return sorted(kept)

    def subset(self, text: str) -> bytes:
        """The font program to embed for ``text``: the same font, with the same
        glyph numbers, keeping only the outlines that ``text`` needs. For a font
        with CFF outlines, a CFF font whose CIDs are the glyph numbers."""
        used: dict[int, str] = {}
        self._record(used, text)
        kept = self._kept_glyphs(used)
        return self._cff_subset(kept) or self._program(set(kept))

    def _cff_subset(self, kept: list[int]) -> bytes | None:
        """The CFF font of the glyphs ``kept``; None if the font is not CFF or must be embedded whole."""
        return self._outlines.subset(kept) if self._outlines is not None and self._subset else None

    def _program(self, kept: set[int]) -> bytes:
        if self._outlines is not None:  # the whole font, as a font file of its own (it may come from a collection)
            tables = {tag: self._data[offset:offset + length]
                      for tag, (offset, length) in self._tables.items() if tag != b"DSIG"}
            if not self._identity:  # a PDF names the glyphs of a CID-keyed font by CID
                tables[b"CFF "] = self._outlines.whole()
            return _assemble(tables, 0x4F54544F)
        glyf = bytearray()
        loca = []
        for glyph in range(self.num_glyphs):
            loca.append(len(glyf))
            if glyph in kept:
                start, end = self._loca[glyph], self._loca[glyph + 1]
                glyf += self._table(b"glyf").bytes(start, end - start)
                glyf += b"\0" * (-len(glyf) % 4)
        loca.append(len(glyf))
        tables: dict[bytes, bytes] = {}
        for tag in _KEPT_TABLES:
            if tag in self._tables:
                offset, length = self._tables[tag]
                tables[tag] = self._data[offset:offset + length]
        tables[b"glyf"] = bytes(glyf)
        tables[b"loca"] = b"".join(struct.pack(">I", offset) for offset in loca)
        head = bytearray(tables[b"head"])
        struct.pack_into(">I", head, 8, 0)  # checkSumAdjustment, set below
        struct.pack_into(">h", head, 50, 1)  # long loca offsets
        tables[b"head"] = bytes(head)
        return _assemble(tables, 0x00010000)

    def _tag(self, kept: list[int]) -> str:
        """Six capital letters that name the subset (9.6.4), from the glyphs it keeps."""
        digest = hashlib.sha256(b"".join(struct.pack(">H", g) for g in kept)).digest()
        return "".join(chr(ord("A") + b % 26) for b in digest[:6])

    @staticmethod
    def _to_unicode(used: dict[int, str]) -> bytes:
        entries = sorted(used.items())
        out = bytearray(b"/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
                        b"/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n"
                        b"/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n"
                        b"1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n")
        for i in range(0, len(entries), 100):  # at most 100 entries a block (9.10.3)
            block = entries[i:i + 100]
            out += b"%d beginbfchar\n" % len(block)
            for glyph, text in block:
                # Without text it is a part of a letter that another glyph stands for.
                text = text.removeprefix(_shaping.PART) or "\u200b"
                out += b"<%04X> <%s>\n" % (glyph, text.encode("utf-16-be").hex().upper().encode("ascii"))
            out += b"endbfchar\n"
        out += b"endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n"
        return bytes(out)

    def _widths(self, used: dict[int, str]) -> PdfArray:
        """The W array (9.7.4.3): runs of consecutive glyphs and their widths."""
        out: list = []
        run: list[int] = []
        previous = -2
        for glyph in sorted(used):
            if glyph != previous + 1 and run:
                out += [run[0], [self._width(g) for g in run]]
                run = []
            run.append(glyph)
            previous = glyph
        if run:
            out += [run[0], [self._width(g) for g in run]]
        return PdfArray(out)

    def _write(self, add: Callable[[PdfObject], PdfReference], used: dict[int, str]) -> PdfReference:
        """Add the objects of the font, embedding the glyphs in ``used``, with
        ``add``; return the Type 0 font's reference. The order is fixed, so every
        language writes the same bytes: font program, descriptor, CIDFont,
        ToUnicode CMap, Type 0 font."""
        kept = self._kept_glyphs(used)
        program = self._cff_subset(kept)
        subset = program is not None or self._subset and not self.cff
        name = PdfName(f"{self._tag(kept)}+{self.name}" if subset else self.name)
        if program is None:
            program = self._program(set(kept))
        if self.cff:  # a bare CFF font, or a whole OpenType font (9.9, Table 126)
            kind = PdfName("CIDFontType0C" if subset else "OpenType")
            font_file = add(PdfStream(program, PdfDictionary({"Subtype": kind})))
        else:
            font_file = add(PdfStream(program, PdfDictionary({"Length1": len(program)})))
        flags = 4 | (1 if self._fixed_pitch else 0) | (64 if self._italic_angle else 0)  # symbolic (9.8.2)
        descriptor = add(to_pdf({
            "Type": PdfName("FontDescriptor"),
            "FontName": name,
            "Flags": flags,
            "FontBBox": [self._scale(v) for v in self._bbox],
            "ItalicAngle": PdfInteger(self._italic_angle >> 16) if self._italic_angle % 65536 == 0
            else PdfReal(self._italic_angle / 65536),
            "Ascent": self.ascent,
            "Descent": self.descent,
            "CapHeight": self.cap_height,
            "StemV": 80,
            "FontFile3" if self.cff else "FontFile2": font_file,
        }))
        cid_font = {
            "Type": PdfName("Font"),
            # CFF outlines make a CIDFontType0, whose CIDs are the glyph numbers of the font's CFF.
            "Subtype": PdfName("CIDFontType0" if self.cff else "CIDFontType2"),
            "BaseFont": name,
            "CIDSystemInfo": {"Registry": PdfString(b"Adobe"), "Ordering": PdfString(b"Identity"), "Supplement": 0},
            "FontDescriptor": descriptor,
            "W": self._widths(used),
        }
        if not self.cff:
            cid_font["CIDToGIDMap"] = PdfName("Identity")
        cid_font = add(to_pdf(cid_font))
        to_unicode = add(PdfStream(self._to_unicode(used)))
        return add(to_pdf({
            "Type": PdfName("Font"),
            "Subtype": PdfName("Type0"),
            "BaseFont": name,
            "Encoding": PdfName("Identity-H"),
            "DescendantFonts": [cid_font],
            "ToUnicode": to_unicode,
        }))
