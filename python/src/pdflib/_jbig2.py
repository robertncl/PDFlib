"""Decoding of JBIG2 images (ITU-T T.88), for the JBIG2Decode filter (7.4.7).

All of the standard's regions: generic, refinement, text and halftone, with their symbol and
pattern dictionaries, coded arithmetically, with Huffman codes or as in Group 4 fax (MMR).
Not supported: the extended templates and colors of its later amendments.
"""

from __future__ import annotations

from collections import ChainMap
from typing import MutableMapping

from . import _ccitt, _mq
from .errors import PdfSyntaxError, PdfUnsupportedError

__all__: list[str] = []

#: The most work for one image, in pixels to decode or copy: room for A2 at 600 dots an inch.
MAX_WORK = 1 << 28
_ITEM = 64  # what reading a few numbers counts as
_REFERENCE = 8  # what naming a symbol in a list counts as
_MAX_SYMBOLS = 1 << 20
_MAX_SEGMENTS = 1 << 16
_MAX_LINES = 1 << 12  # of a custom Huffman table; the standard ones have 23 at most
_UNKNOWN = 0xFFFFFFFF
_OR, _AND, _XOR, _XNOR, _REPLACE = range(5)


class _Bitmap:
    """Rows of pixels, a byte each: 1 is black."""

    __slots__ = ("width", "height", "rows")

    def __init__(self, width: int, height: int, rows: list[bytearray] | None = None, value: int = 0) -> None:
        self.width, self.height = width, height
        self.rows = rows if rows is not None else [bytearray(bytes([value]) * width) for _ in range(height)]

    def draw(self, other: "_Bitmap", x: int, y: int, operator: int) -> None:
        """Combine ``other`` with this at (x, y) (T.88, 6.4.5 and 7.4.1.5)."""
        left, right = max(x, 0), min(x + other.width, self.width)
        if left >= right:
            return
        whole = left == x and right == x + other.width
        for i in range(max(-y, 0), min(other.height, self.height - y)):
            source = other.rows[i] if whole else other.rows[i][left - x:right - x]
            row = self.rows[y + i]
            if operator != _REPLACE:
                a, b = int.from_bytes(row[left:right], "big"), int.from_bytes(source, "big")
                if operator == _OR:
                    a |= b
                elif operator == _AND:
                    a &= b
                else:
                    a ^= b
                    if operator == _XNOR:
                        a ^= int.from_bytes(b"\x01" * (right - left), "big")
                source = a.to_bytes(right - left, "big")
            row[left:right] = source

    def cut(self, x: int, width: int) -> "_Bitmap":
        return _Bitmap(width, self.height, [row[x:x + width] for row in self.rows])


def _unpack(data: bytes, width: int, height: int) -> _Bitmap:
    size = (width + 7) // 8
    rows = []
    for y in range(height):
        value = int.from_bytes(data[y * size:(y + 1) * size].ljust(size, b"\0"), "big") >> size * 8 - width
        rows.append(bytearray(f"{value:0{width}b}".encode().translate(_DIGITS)) if width else bytearray())
    return _Bitmap(width, height, rows)


_DIGITS = bytes(i - 48 if i in (48, 49) else 0 for i in range(256))


# -- Huffman codes (annex B) -----------------------------------------------------------------

class _Bits:
    def __init__(self, data: bytes, position: int = 0) -> None:
        self.data = data
        self.position = 8 * position  # in bits

    def read(self, count: int) -> int:
        end = self.position + count
        if end > 8 * len(self.data):
            raise PdfSyntaxError("the JBIG2 data is cut off")
        value = int.from_bytes(self.data[self.position >> 3:end + 7 >> 3], "big") >> -end % 8 & (1 << count) - 1
        self.position = end
        return value

    def align(self) -> None:
        """Go to the next whole byte."""
        self.position = self.position + 7 & ~7

    def take(self, size: int) -> bytes:
        """The next so many whole bytes, or those there are."""
        if size < 0:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        self.align()
        start = self.position >> 3
        self.position += 8 * size
        return self.data[start:start + size]


class _Huffman:
    """Lines of (first value, length of the code, bits after it); of these, ``low`` is the number of
    the line for all lower values, and ``outside`` of the one for "out of band"."""

    def __init__(self, lines: list[tuple[int, int, int]], low: int = -1, outside: int = -1) -> None:
        self.low, self.outside = low, outside
        self.lines = lines
        self.codes: dict[tuple[int, int], int] = {}
        code = before = 0
        for i in sorted((i for i, line in enumerate(lines) if line[1]), key=lambda i: lines[i][1]):  # B.3
            length = lines[i][1]
            code <<= length - before
            before = length
            if length > 32 or code >> length:
                raise PdfSyntaxError("the JBIG2 data has a bad Huffman table")
            self.codes[length, code] = i
            code += 1

    def read(self, bits: _Bits) -> int | None:
        """The next value; None for out of band."""
        code = 0
        for length in range(1, 33):
            code = code << 1 | bits.read(1)
            i = self.codes.get((length, code))
            if i is not None:
                if i == self.outside:
                    return None
                first, _, extra = self.lines[i]
                offset = bits.read(extra)
                return first - offset if i == self.low else first + offset
        raise PdfSyntaxError("the JBIG2 data has a Huffman code that does not exist")


# Tables B.1 to B.15: first value/length of the code/bits after it; the lines for lower and higher values
# have 32 of these, and out of band is marked "o", lower "l".
_STANDARD = """
0/1/4 16/2/8 272/3/16 65808/3/32
0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 75/6/32 o0/6/0
-256/8/8 0/1/0 1/2/0 2/3/0 3/4/3 11/5/6 l-257/8/32 75/7/32 o0/6/0
1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 76/5/32
-255/7/8 1/1/0 2/2/0 3/3/0 4/4/3 12/5/6 l-256/7/32 76/6/32
-2048/5/10 -1024/4/9 -512/4/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/2/7 128/3/7 256/3/8 512/4/9 1024/4/10 l-2049/6/32 2048/6/32
-1024/4/9 -512/3/8 -256/4/7 -128/5/6 -64/5/5 -32/4/5 0/4/5 32/5/5 64/5/6 128/4/7 256/3/8 512/3/9 1024/3/10 l-1025/5/32 2048/5/32
-15/8/3 -7/9/1 -5/8/1 -3/9/0 -2/7/0 -1/4/0 0/2/1 2/5/0 3/6/0 4/3/4 20/6/1 22/4/4 38/4/5 70/5/6 134/5/7 262/6/7 390/7/8 646/6/10 l-16/9/32 1670/9/32 o0/2/0
-31/8/4 -15/9/2 -11/8/2 -7/9/1 -5/7/1 -3/4/1 -1/3/1 1/3/1 3/5/1 5/6/1 7/3/5 39/6/2 43/4/5 75/4/6 139/5/7 267/5/8 523/6/8 779/7/9 1291/6/11 l-32/9/32 3339/9/32 o0/2/0
-21/7/4 -5/8/0 -4/7/0 -3/5/0 -2/2/2 2/5/0 3/6/0 4/7/0 5/8/0 6/2/6 70/5/5 102/6/5 134/6/6 198/6/7 326/6/8 582/6/9 1094/6/10 2118/7/11 l-22/8/32 4166/8/32 o0/2/0
1/1/0 2/2/1 4/4/0 5/4/1 7/5/1 9/5/2 13/6/2 17/7/2 21/7/3 29/7/4 45/7/5 77/7/6 141/7/32
1/1/0 2/2/0 3/3/1 5/5/0 6/5/1 8/6/1 10/7/0 11/7/1 13/7/2 17/7/3 25/7/4 41/8/5 73/8/32
1/1/0 2/3/0 3/4/0 4/5/0 5/4/1 7/3/3 15/6/1 17/6/2 21/6/3 29/6/4 45/6/5 77/7/6 141/7/32
-2/3/0 -1/3/0 0/1/0 1/3/0 2/3/0
-24/7/4 -8/6/2 -4/5/1 -2/4/0 -1/3/0 0/1/0 1/3/0 2/4/0 3/5/1 5/6/2 9/7/4 l-25/7/32 25/7/32
""".strip().split("\n")
_tables: dict[int, _Huffman] = {}


def _standard(number: int) -> _Huffman:
    if number not in _tables:
        words = _STANDARD[number - 1].split()
        lines = [tuple(int(v) for v in word.lstrip("lo").split("/")) for word in words]
        low, outside = (next((i for i, word in enumerate(words) if word[0] == kind), -1) for kind in "lo")
        _tables[number] = _Huffman(lines, low, outside)  # type: ignore[arg-type]
    return _tables[number]


def _custom_table(data: bytes) -> _Huffman:
    """A code table segment (B.2)."""
    if len(data) < 9:
        raise PdfSyntaxError("the JBIG2 data is cut off")
    flags = data[0]
    length_size, range_size = (flags >> 1 & 7) + 1, (flags >> 4 & 7) + 1
    low, high = (int.from_bytes(data[i:i + 4], "big", signed=True) for i in (1, 5))
    bits = _Bits(data, 9)
    lines = []
    current = low
    while current < high:
        length, extra = bits.read(length_size), bits.read(range_size)
        if extra > 32 or len(lines) == _MAX_LINES:
            raise PdfSyntaxError("the JBIG2 data has a bad Huffman table")
        lines.append((current, length, extra))
        current += 1 << extra
    lines.append((low - 1, bits.read(length_size), 32))
    lines.append((high, bits.read(length_size), 32))
    if flags & 1:
        lines.append((0, bits.read(length_size), 0))
    return _Huffman(lines, len(lines) - (3 if flags & 1 else 2), len(lines) - 1 if flags & 1 else -1)


# -- arithmetic coding of numbers (annex A) --------------------------------------------------

# How many bits follow each prefix, and what to add to them (table A.1).
_PREFIXES = ((2, 0), (4, 4), (6, 20), (8, 84), (12, 340), (32, 4436))


class _Numbers:
    """The contexts for numbers of each kind."""

    def __init__(self) -> None:
        self.contexts: dict[str, bytearray] = {}

    def read(self, decoder: _mq.Decoder, kind: str) -> int | None:
        """The next number of a kind; None for out of band."""
        contexts = self.contexts.setdefault(kind, bytearray(512))
        previous = 1

        def bit() -> int:
            nonlocal previous
            value = decoder.bit(contexts, previous)
            previous = previous << 1 | value if previous < 256 else (previous << 1 | value) & 511 | 256
            return value

        negative = bit()
        i = 0
        while i < 5 and bit():
            i += 1
        count, offset = _PREFIXES[i]
        value = 0
        for _ in range(count):
            value = value << 1 | bit()
        value += offset
        if negative:
            return -value if value else None
        return value

    def symbol(self, decoder: _mq.Decoder, size: int) -> int:
        """The number of a symbol, of ``size`` bits (A.3)."""
        contexts = self.contexts.setdefault("symbol", bytearray(2 << size))
        previous = 1
        for _ in range(size):
            previous = previous << 1 | decoder.bit(contexts, previous)
        return previous - (1 << size)


# -- regions ---------------------------------------------------------------------------------

# For each template (6.2.5.3): how many pixels of the row 2 above, how far right of the current one they
# go; the same for the row above; how many before the current one; the bits of the adaptive pixels, and
# where those are by default; and the context of the bit that says a row is like the one above.
_TEMPLATES = (
    (5, 2, 7, 3, 4, (4, 10, 11, 15), ((3, -1), (-3, -1), (2, -2), (-2, -2)), 0x9B25),
    (4, 2, 6, 3, 3, (3,), ((3, -1),), 0x0795),
    (3, 1, 5, 2, 2, (2,), ((2, -1),), 0x00E5),
    (0, 0, 6, 2, 4, (4,), ((2, -1),), 0x0195),
)
_CONTEXTS = (1 << 16, 1 << 13, 1 << 10, 1 << 10)

_Adaptive = tuple[tuple[int, int], ...]


class _Text:
    """The parameters of a text region (table 9)."""

    huffman = refine = transposed = default = False
    width = height = instances = 0
    strip_bits = 0
    corner = 1  # top left
    operator = _OR
    offset = 0
    template = 0
    adaptive: _Adaptive = ()
    symbols: list[_Bitmap] = []
    code_size = 0
    codes: _Huffman | None = None
    tables: list[_Huffman] = []  # first S, delta S, delta T, RDW, RDH, RDX, RDY, size


class _Symbols:
    """A symbol dictionary: the symbols it exports, and contexts for the next to go on with."""

    def __init__(self, symbols: list[_Bitmap], generic: bytearray, refinement: bytearray) -> None:
        self.symbols, self.generic, self.refinement = symbols, generic, refinement


class _Segment:
    def __init__(self, number: int, kind: int, refers: list[int], data: bytes) -> None:
        self.number, self.kind, self.refers, self.data = number, kind, refers, data


def _signed(data: bytes, at: int, size: int) -> int:
    return int.from_bytes(data[at:at + size], "big", signed=True)


class _Decoder:
    def __init__(self, max_size: int) -> None:
        self.max_size = max_size  # of the page, in bytes
        self.work = 0
        self.page: _Bitmap | None = None
        self.default = 0
        self.growing = False  # the page's height is not known yet
        self.results: MutableMapping[int, _Symbols | list[_Bitmap] | _Bitmap | _Huffman] = {}

    def spend(self, amount: int) -> None:
        """Count work, so that a small file cannot ask for hours of it."""
        self.work += amount
        if self.work > MAX_WORK:
            raise PdfSyntaxError("the JBIG2 image is too large")

    def allow(self, width: int, height: int) -> None:
        """Count a new bitmap. Rows cost memory of their own."""
        self.spend((width + 32) * (height + 1))

    def allow_page(self, width: int, height: int) -> None:
        if (width + 7) // 8 * height > self.max_size:
            raise PdfSyntaxError(f"the decoded data is larger than {self.max_size} bytes")

    def listed(self, dictionaries: list[_Symbols]) -> list[_Bitmap]:
        """The symbols of some dictionaries, or of one many times."""
        count = sum(len(d.symbols) for d in dictionaries)
        if count > _MAX_SYMBOLS:
            raise PdfSyntaxError("the JBIG2 image has too many symbols")
        self.spend(count * _REFERENCE)
        return [symbol for d in dictionaries for symbol in d.symbols]

    # -- generic regions (6.2)

    def generic(self, decoder: _mq.Decoder, contexts: bytearray, width: int, height: int, template: int,
                typical: bool, adaptive: _Adaptive, skip: _Bitmap | None = None) -> _Bitmap:
        self.allow(width, height)
        count2, ahead2, count1, ahead1, count0, places, usual, same_context = _TEMPLATES[template]
        shift1, shift2 = count0, count0 + count1
        mask2, mask1, mask0 = (1 << count2) - 1, (1 << count1) - 1, (1 << count0) - 1
        moved = [(1 << place, x, y) for place, (x, y), normal in zip(places, adaptive, usual) if (x, y) != normal]
        keep = ~sum(bit for bit, _, _ in moved)
        # In an area of one color the context stays the same, and many pixels can be decoded at once.
        steady = {} if moved or skip is not None else {
            v2 * mask2 << shift2 | v1 * mask1 << shift1 | v0 * mask0: (v0, 1 - v1, 1 - v2)
            for v2 in (0, 1) for v1 in (0, 1) for v0 in (0, 1)}
        empty = bytes(width + 8)
        rows: list[bytearray] = []
        same = 0
        qe, more, less = _mq.QE, _mq.MORE, _mq.LESS
        for y in range(height):
            if typical:
                same ^= decoder.bit(contexts, same_context)
                if same:
                    rows.append(bytearray(rows[-1]) if rows else bytearray(width))
                    continue
            above = rows[y - 1] + b"\0\0\0\0" if y > 0 else empty
            above2 = rows[y - 2] + b"\0\0\0\0" if y > 1 else empty
            line0 = 0
            line1 = sum(above[i] << ahead1 - i for i in range(ahead1 + 1))
            line2 = sum(above2[i] << ahead2 - i for i in range(ahead2 + 1)) & mask2
            row = bytearray(width)
            rows.append(row)
            others = [(bit, x, rows[y + dy]) for bit, x, dy in moved if 0 <= y + dy <= y]
            skipped = skip.rows[y] if skip is not None else None
            a, c, left = decoder.a, decoder.c, decoder.left
            start = 0
            while start < width:
                for x in range(start, width):
                    if skipped is not None and skipped[x]:
                        symbol = 0
                    else:
                        i = line2 << shift2 | line1 << shift1 | line0
                        if moved:
                            i &= keep
                            for bit, dx, other in others:
                                if 0 <= x + dx < width and other[x + dx]:
                                    i |= bit
                        # the arithmetic decoder, here for speed
                        context = contexts[i]
                        q = qe[context]
                        a -= q
                        if c >> 16 >= q and a & 0x8000:
                            c -= q << 16
                            symbol = context & 1
                            if q < 0x300 and i in steady:
                                before, other1, other2 = steady[i]
                                run = min((a - 0x8000) // q, (c >> 16) // q, width - 1 - x) if symbol == before else 0
                                if run > 8:
                                    end = above.find(other1, x + ahead1 + 1, x + ahead1 + 1 + run)
                                    if end >= 0:
                                        run = end - x - ahead1 - 1
                                    end = above2.find(other2, x + ahead2 + 1, x + ahead2 + 1 + run) if mask2 else -1
                                    if end >= 0:
                                        run = end - x - ahead2 - 1
                                    a -= run * q
                                    c -= run * q << 16
                                    start = x + run + 1
                                    if symbol:
                                        row[x:start] = b"\1" * (run + 1)
                                    line1 = (line1 << 1 | above[start + ahead1]) & mask1
                                    if mask2:
                                        line2 = (line2 << 1 | above2[start + ahead2]) & mask2
                                    break
                        else:
                            if c >> 16 < q:
                                likely = a < q
                                a = q
                            else:
                                likely = a >= q
                                c -= q << 16
                            if likely:
                                symbol = context & 1
                                contexts[i] = more[context]
                            else:
                                symbol = context & 1 ^ 1
                                contexts[i] = less[context]
                            while True:
                                if left == 0:
                                    decoder.c = c
                                    decoder.fill()
                                    c, left = decoder.c, decoder.left
                                a <<= 1
                                c <<= 1
                                left -= 1
                                if a & 0x8000:
                                    c &= 0xFFFFFFFF
                                    break
                        if symbol:
                            row[x] = 1
                    line0 = (line0 << 1 | symbol) & mask0
                    line1 = (line1 << 1 | above[x + ahead1 + 1]) & mask1
                    if mask2:
                        line2 = (line2 << 1 | above2[x + ahead2 + 1]) & mask2
                else:
                    break
            decoder.a, decoder.c, decoder.left = a, c, left
        return _Bitmap(width, height, rows)

    def mmr(self, data: bytes, width: int, height: int) -> tuple[_Bitmap, int]:
        self.allow(width, height)
        if width == 0:
            return _Bitmap(width, height), 0
        packed, read = _ccitt.decode_mmr(data, width, height)
        return _unpack(packed, width, height), read

    # -- refinement (6.3)

    def refine(self, decoder: _mq.Decoder, contexts: bytearray, width: int, height: int, template: int,
               reference: _Bitmap, dx: int, dy: int, typical: bool, adaptive: _Adaptive) -> _Bitmap:
        self.allow(width, height)
        self.spend(3 * width * height)  # slower than others
        out = _Bitmap(width, height)
        blank = bytes(reference.width + 4)
        # the reference's rows with 2 pixels around them
        around = [b"\0\0" + row + b"\0\0" for row in reference.rows]
        end = reference.width + 3

        def line(y: int) -> bytes:
            return around[y] if 0 <= y < reference.height else blank

        same = 0
        centre = 0x100 if template == 0 else 0x80
        for y in range(height):
            if typical:
                same ^= decoder.bit(contexts, centre)
            row = out.rows[y]
            above = b"\0" + (out.rows[y - 1] if y else bytes(width)) + b"\0"
            up, level, down = line(y - dy - 1), line(y - dy), line(y - dy + 1)
            before = 0
            for x in range(width):
                at = min(max(x - dx + 2, 0), end)
                if 1 <= at < end:
                    u0, u1, u2 = up[at - 1:at + 2]
                    m0, m1, m2 = level[at - 1:at + 2]
                    d0, d1, d2 = down[at - 1:at + 2]
                else:
                    u0 = u1 = u2 = m0 = m1 = m2 = d0 = d1 = d2 = 0
                if same and u0 == u1 == u2 == m0 == m1 == m2 == d0 == d1 == d2:
                    before = row[x] = m1
                    continue
                i = before | above[x + 2] << 1 | above[x + 1] << 2
                if template:
                    i |= above[x] << 3 | d2 << 4 | d1 << 5 | m2 << 6 | m1 << 7 | m0 << 8 | u1 << 9
                else:
                    (x1, y1), (x2, y2) = adaptive
                    i |= d2 << 4 | d1 << 5 | d0 << 6 | m2 << 7 | m1 << 8 | m0 << 9 | u2 << 10 | u1 << 11
                    if 0 <= y + y1 < height and 0 <= x + x1 < width and out.rows[y + y1][x + x1]:
                        i |= 1 << 3
                    x2 += x - dx
                    y2 += y - dy
                    if 0 <= y2 < reference.height and 0 <= x2 < reference.width and reference.rows[y2][x2]:
                        i |= 1 << 12
                before = row[x] = decoder.bit(contexts, i)
        return out

    # -- text regions (6.4)

    def text(self, p: _Text, decoder: _mq.Decoder | None, numbers: _Numbers, contexts: bytearray,
             bits: _Bits | None) -> _Bitmap:
        self.allow(p.width, p.height)
        region = _Bitmap(p.width, p.height, value=int(p.default))

        def number(kind: str, table: int) -> int | None:
            if bits is not None:
                return p.tables[table].read(bits)
            assert decoder is not None
            return numbers.read(decoder, kind)

        def certain(kind: str, table: int) -> int:
            value = number(kind, table)
            if value is None:
                raise PdfSyntaxError("the JBIG2 data has a number out of band")
            return value

        strips = 1 << p.strip_bits
        strip = -certain("IADT", 2) * strips
        first = 0
        done = 0
        while done < p.instances:
            self.spend(_ITEM)
            strip += certain("IADT", 2) * strips
            first += certain("IAFS", 0)
            current = first
            while True:
                offset = 0
                if strips > 1:
                    offset = bits.read(p.strip_bits) if bits is not None else certain("IAIT", 0)
                t = strip + offset
                if bits is None:
                    assert decoder is not None
                    number_ = numbers.symbol(decoder, p.code_size)
                elif p.codes is not None:
                    number_ = p.codes.read(bits) or 0
                else:
                    number_ = bits.read(p.code_size)
                if number_ >= len(p.symbols):
                    raise PdfSyntaxError("the JBIG2 data has a symbol that does not exist")
                symbol = p.symbols[number_]
                if p.refine and (bits.read(1) if bits is not None else certain("IARI", 0)):
                    symbol = self.refined(p, symbol, decoder, contexts, bits, certain)
                self.spend(symbol.width * symbol.height + _ITEM)
                # the corners: 0 bottom left, 1 top left, 2 bottom right, 3 top right
                right, bottom = p.corner >= 2, p.corner in (0, 2)
                size = (symbol.height if p.transposed else symbol.width) - 1
                if bottom if p.transposed else right:
                    current += size
                x, y = (t, current) if p.transposed else (current, t)
                region.draw(symbol, x - symbol.width + 1 if right else x, y - symbol.height + 1 if bottom else y,
                            p.operator)
                if not (bottom if p.transposed else right):
                    current += size
                done += 1
                if done > p.instances:
                    raise PdfSyntaxError("the JBIG2 data has too many symbols in a text region")
                step = number("IADS", 1)
                if step is None:
                    break
                current += step + p.offset
        return region

    def refined(self, p: _Text, symbol: _Bitmap, decoder: _mq.Decoder | None, contexts: bytearray,
                bits: _Bits | None, certain) -> _Bitmap:
        """A symbol refined before it is drawn (6.4.11)."""
        wider, higher = certain("IARDW", 3), certain("IARDH", 4)
        dx, dy = certain("IARDX", 5), certain("IARDY", 6)
        width, height = symbol.width + wider, symbol.height + higher
        if width < 0 or height < 0:
            raise PdfSyntaxError("the JBIG2 data has a symbol of negative size")
        if bits is not None:
            size = certain("", 7)
            decoder = _mq.Decoder(bits.take(size))
        assert decoder is not None
        return self.refine(decoder, contexts, width, height, p.template, symbol, (wider >> 1) + dx, (higher >> 1) + dy,
                           False, p.adaptive)

    # -- symbol dictionaries (6.5 and 7.4.2)

    def symbols(self, segment: _Segment) -> _Symbols:
        data = segment.data
        flags = int.from_bytes(data[:2], "big")
        huffman, aggregate = bool(flags & 1), bool(flags & 2)
        template, refinement_template = flags >> 10 & 3, flags >> 12 & 1
        at = 2
        adaptive: _Adaptive = ()
        refinement_adaptive: _Adaptive = ()
        if not huffman:
            adaptive, at = _adaptive(data, at, 4 if template == 0 else 1)
        if aggregate and not refinement_template:
            refinement_adaptive, at = _adaptive(data, at, 2)
        if len(data) < at + 8:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        exported, count = int.from_bytes(data[at:at + 4], "big"), int.from_bytes(data[at + 4:at + 8], "big")
        at += 8
        dictionaries = [r for r in (self.results.get(n) for n in segment.refers) if isinstance(r, _Symbols)]
        custom = [r for r in (self.results.get(n) for n in segment.refers) if isinstance(r, _Huffman)]
        symbols = self.listed(dictionaries)
        known = len(symbols)
        if count > _MAX_SYMBOLS:
            raise PdfSyntaxError("the JBIG2 image has too many symbols")
        code_size = (known + count - 1).bit_length() if known + count > 1 else 0
        generic, refinement = bytearray(_CONTEXTS[template]), bytearray(1 << 13)
        if flags & 0x100 and dictionaries:
            generic = bytearray(dictionaries[-1].generic).ljust(_CONTEXTS[template], b"\0")
            refinement = bytearray(dictionaries[-1].refinement)
        numbers = _Numbers()
        bits: _Bits | None = None
        decoder: _mq.Decoder | None = None
        tables: list[_Huffman] = []
        if huffman:
            bits = _Bits(data, at)
            code_size = max(code_size, 1)
            for choice, usual in ((flags >> 2 & 3, (4, 5)), (flags >> 4 & 3, (2, 3)), (flags >> 6 & 1, (1,)),
                                  (flags >> 7 & 1, (1,))):
                tables.append(_choose(choice, usual, custom))
        else:
            decoder = _mq.Decoder(data[at:])

        def number(kind: str, table: int) -> int | None:
            if bits is not None:
                return tables[table].read(bits)
            assert decoder is not None
            return numbers.read(decoder, kind)

        text = _Text()  # table 17
        text.huffman, text.refine, text.code_size, text.symbols = huffman, True, code_size, symbols
        text.template, text.adaptive = refinement_template, refinement_adaptive
        if huffman:
            text.tables = [_standard(i) for i in (6, 8, 11, 15, 15, 15, 15, 1)]
        height = 0
        while len(symbols) < known + count:
            self.spend(_ITEM)
            height += number("IADH", 0) or 0
            width = total = 0
            widths: list[int] = []
            while True:
                step = number("IADW", 1)
                if step is None:
                    break
                if len(symbols) + len(widths) >= known + count:
                    raise PdfSyntaxError("the JBIG2 image has more symbols than it says")
                width += step
                if width < 0 or height < 0:
                    raise PdfSyntaxError("the JBIG2 data has a symbol of negative size")
                if huffman and not aggregate:
                    widths.append(width)
                    total += width
                    self.spend(_ITEM)
                elif not aggregate:
                    assert decoder is not None
                    symbols.append(self.generic(decoder, generic, width, height, template, False, adaptive))
                else:
                    instances = number("IAAI", 3) or 0
                    if instances != 1:
                        text.width, text.height, text.instances = width, height, instances
                        symbols.append(self.text(text, decoder, numbers, refinement, bits))
                        continue
                    if bits is not None:
                        which = bits.read(code_size)
                        dx, dy = (_standard(15).read(bits) or 0 for _ in range(2))
                        inner = _mq.Decoder(bits.take(_standard(1).read(bits) or 0))
                    else:
                        assert decoder is not None
                        inner = decoder
                        which = numbers.symbol(decoder, code_size)
                        dx, dy = numbers.read(decoder, "IARDX") or 0, numbers.read(decoder, "IARDY") or 0
                    if which >= len(symbols):
                        raise PdfSyntaxError("the JBIG2 data has a symbol that does not exist")
                    symbols.append(self.refine(inner, refinement, width, height, refinement_template, symbols[which],
                                               dx, dy, False, refinement_adaptive))
            if huffman and not aggregate and widths:  # the symbols of a height, side by side (6.5.9)
                assert bits is not None
                size = tables[2].read(bits) or 0
                if size == 0:
                    self.allow(total, height)
                    size = (total + 7) // 8 * height
                    packed = bits.take(size)
                    if len(packed) < size:
                        raise PdfSyntaxError("the JBIG2 data is cut off")
                    together = _unpack(packed, total, height)
                else:
                    together, _ = self.mmr(bits.take(size), total, height)
                x = 0
                for width in widths:
                    symbols.append(together.cut(x, width))
                    x += width

        out: list[_Bitmap] = []  # those exported: runs of no and yes (6.5.10)
        i, export = 0, False
        while i < len(symbols):
            self.spend(_ITEM)
            run = _standard(1).read(bits) if bits is not None else number("IAEX", 0)
            if run is None or run < 0 or i + run > len(symbols) or run == 0 and i > 0:
                raise PdfSyntaxError("the JBIG2 data exports symbols that do not exist")
            if export:
                out += symbols[i:i + run]
            i += run
            export = not export
        if len(out) != exported:
            raise PdfSyntaxError("the JBIG2 data does not export the symbols it says")
        return _Symbols(out, generic, refinement)

    # -- the other segments (7.4)

    def text_region(self, segment: _Segment, width: int, height: int) -> _Bitmap:
        data = segment.data
        if len(data) < 19:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        flags = data[17] << 8 | data[18]
        at = 19
        p = _Text()
        p.width, p.height = width, height
        p.huffman, p.refine = bool(flags & 1), bool(flags & 2)
        p.strip_bits, p.corner, p.transposed = flags >> 2 & 3, flags >> 4 & 3, bool(flags & 0x40)
        p.operator, p.default = flags >> 7 & 3, bool(flags & 0x200)
        p.offset = (flags >> 10 & 31 ^ 16) - 16
        p.template = flags >> 15
        choices = 0
        if p.huffman:
            choices = int.from_bytes(data[at:at + 2], "big")
            at += 2
        if p.refine and not p.template:
            p.adaptive, at = _adaptive(data, at, 2)
        if len(data) < at + 4:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        p.instances = int.from_bytes(data[at:at + 4], "big")
        at += 4
        found = [self.results.get(n) for n in segment.refers]
        p.symbols = self.listed([d for d in found if isinstance(d, _Symbols)])
        p.code_size = (len(p.symbols) - 1).bit_length() if len(p.symbols) > 1 else 0
        contexts = bytearray(1 << 13)
        if not p.huffman:
            return self.text(p, _mq.Decoder(data[at:]), _Numbers(), contexts, None)
        custom = [r for r in found if isinstance(r, _Huffman)]
        for shift, usual in ((0, (6, 7)), (2, (8, 9, 10)), (4, (11, 12, 13)), (6, (14, 15)), (8, (14, 15)),
                             (10, (14, 15)), (12, (14, 15))):
            p.tables = p.tables + [_choose(choices >> shift & 3, usual, custom)]
        p.tables = p.tables + [_choose(choices >> 14 & 1, (1,), custom)]
        bits = _Bits(data, at)
        p.codes = _symbol_codes(bits, len(p.symbols))
        return self.text(p, None, _Numbers(), contexts, bits)

    def generic_region(self, segment: _Segment, width: int, height: int) -> _Bitmap:
        data = segment.data
        flags = data[17] if len(data) > 17 else 0
        if flags & 1:
            return self.mmr(data[18:], width, height)[0]
        if flags & 0x10:
            raise PdfUnsupportedError("JBIG2 images with extended templates are not supported")
        template = flags >> 1 & 3
        adaptive, at = _adaptive(data, 18, 4 if template == 0 else 1)
        return self.generic(_mq.Decoder(data[at:]), bytearray(_CONTEXTS[template]), width, height, template,
                            bool(flags & 8), adaptive)

    def refinement_region(self, segment: _Segment, width: int, height: int, x: int, y: int) -> _Bitmap:
        data = segment.data
        flags = data[17] if len(data) > 17 else 0
        at = 18
        adaptive: _Adaptive = ()
        if not flags & 1:
            adaptive, at = _adaptive(data, at, 2)
        reference = next((r for r in (self.results.get(n) for n in segment.refers) if isinstance(r, _Bitmap)), None)
        if reference is None:  # what the page has there
            if self.page is None:
                raise PdfSyntaxError("the JBIG2 image has no page")
            self.allow(width, height)
            reference = _Bitmap(width, height)
            reference.draw(self.page, -x, -y, _REPLACE)
        return self.refine(_mq.Decoder(data[at:]), bytearray(1 << 13), width, height, flags & 1, reference, 0, 0,
                           bool(flags & 2), adaptive)

    def patterns(self, segment: _Segment) -> list[_Bitmap]:
        """A pattern dictionary (6.7 and 7.4.4)."""
        data = segment.data
        if len(data) < 7:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        flags, width, height = data[0], data[1], data[2]
        count = int.from_bytes(data[3:7], "big") + 1
        if count > _MAX_SYMBOLS or width == 0 or height == 0:
            raise PdfSyntaxError("the JBIG2 data has a bad pattern dictionary")
        if flags & 1:
            together, _ = self.mmr(data[7:], width * count, height)
        else:
            template = flags >> 1 & 3
            adaptive: _Adaptive = ((-width, 0), (-3, -1), (2, -2), (-2, -2))[:4 if template == 0 else 1]
            together = self.generic(_mq.Decoder(data[7:]), bytearray(_CONTEXTS[template]), width * count, height,
                                    template, False, adaptive)
        return [together.cut(i * width, width) for i in range(count)]

    def halftone(self, segment: _Segment, width: int, height: int) -> _Bitmap:
        """A halftone region (6.6 and 7.4.5)."""
        data = segment.data
        if len(data) < 38:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        flags = data[17]
        across, down = int.from_bytes(data[18:22], "big"), int.from_bytes(data[22:26], "big")
        left, top = _signed(data, 26, 4), _signed(data, 30, 4)
        step_x, step_y = int.from_bytes(data[34:36], "big"), int.from_bytes(data[36:38], "big")
        patterns = next((r for r in (self.results.get(n) for n in segment.refers) if isinstance(r, list)), None)
        if patterns is None:
            raise PdfSyntaxError("the JBIG2 data has a halftone without patterns")
        self.allow(width, height)
        region = _Bitmap(width, height, value=flags >> 7)
        self.allow(across, down)
        high, wide = patterns[0].height, patterns[0].width
        self.spend(across * down * (wide * high + _ITEM))

        def places(row: int) -> list[tuple[int, int]]:
            return [(left + row * step_y + column * step_x >> 8, top + row * step_x - column * step_y >> 8)
                    for column in range(across)]

        skip = None
        if flags & 8:
            skip = _Bitmap(across, down, [bytearray(
                x + wide <= 0 or x >= width or y + high <= 0 or y >= height for x, y in places(row)) for row in range(down)])
        # the patterns' numbers, a bitmap for each bit, in Gray code (annex C)
        template = flags >> 1 & 3
        adaptive: _Adaptive = ((3 if template <= 1 else 2, -1), (-3, -1), (2, -2), (-2, -2))[:4 if template == 0 else 1]
        contexts = bytearray(_CONTEXTS[template])
        rest = data[38:]
        decoder = _mq.Decoder(rest)
        values = [[0] * across for _ in range(down)]
        previous: _Bitmap | None = None
        for _ in range((len(patterns) - 1).bit_length()):
            if flags & 1:
                plane, read = self.mmr(rest, across, down)
                rest = rest[read:]
            else:
                plane = self.generic(decoder, contexts, across, down, template, False, adaptive, skip)
            if previous is not None:
                plane.draw(previous, 0, 0, _XOR)
            previous = plane
            values = [[v << 1 | bit for v, bit in zip(line, row)] for line, row in zip(values, plane.rows)]
        for row, line in enumerate(values):
            for (x, y), value in zip(places(row), line):
                region.draw(patterns[min(value, len(patterns) - 1)], x, y, flags >> 4 & 7)
        return region

    # -- the page

    def run(self, segments: list[_Segment]) -> None:
        for segment in segments:
            kind, data = segment.kind, segment.data
            if kind == 0:
                self.results[segment.number] = self.symbols(segment)
            elif kind == 16:
                self.results[segment.number] = self.patterns(segment)
            elif kind == 53:
                table = self.results[segment.number] = _custom_table(data)
                self.spend(4 * _ITEM * len(table.lines))
            elif kind == 48:
                if self.page is not None:
                    raise PdfSyntaxError("the JBIG2 image has two pages")
                width, height, flags = _page_size(data)
                self.default = flags >> 2 & 1
                self.growing = height == _UNKNOWN
                height = 0 if self.growing else height
                self.allow_page(width, height)
                self.allow(width, height)
                self.page = _Bitmap(width, height, value=self.default)
            elif kind == 50:
                if self.growing and len(data) >= 4:
                    self.grow(int.from_bytes(data[:4], "big") + 1)
            elif kind in (4, 6, 7, 20, 22, 23, 36, 38, 39, 40, 42, 43):
                self.region(segment)

    def grow(self, height: int) -> None:
        page = self.page
        assert page is not None
        if height > page.height:
            self.allow_page(page.width, height)
            self.allow(page.width, height - page.height)
            page.rows += _Bitmap(page.width, height - page.height, value=self.default).rows
            page.height = height

    def region(self, segment: _Segment) -> None:
        data, kind = segment.data, segment.kind
        if len(data) < 17:
            raise PdfSyntaxError("the JBIG2 data is cut off")
        width, height = int.from_bytes(data[:4], "big"), int.from_bytes(data[4:8], "big")
        x, y, operator = _signed(data, 8, 4), _signed(data, 12, 4), data[16] & 7
        if operator > _REPLACE:
            raise PdfSyntaxError("the JBIG2 data has an unknown operator")
        if kind < 16:
            region = self.text_region(segment, width, height)
        elif kind < 32:
            region = self.halftone(segment, width, height)
        elif kind < 40:
            region = self.generic_region(segment, width, height)
        else:
            region = self.refinement_region(segment, width, height, x, y)
        if kind & 3 == 0:  # an intermediate region, for another segment to refine
            self.results[segment.number] = region
            return
        if self.page is None:
            raise PdfSyntaxError("the JBIG2 image has no page")
        if self.growing:
            self.grow(y + height)
        self.page.draw(region, x, y, operator)


def _adaptive(data: bytes, at: int, count: int) -> tuple[_Adaptive, int]:
    """The places of adaptive pixels, and where the data goes on. They come before the current pixel."""
    if len(data) < at + 2 * count:
        raise PdfSyntaxError("the JBIG2 data is cut off")
    places = tuple((_signed(data, at + 2 * i, 1), _signed(data, at + 2 * i + 1, 1)) for i in range(count))
    return places, at + 2 * count


def _choose(choice: int, usual: tuple[int, ...], custom: list[_Huffman]) -> _Huffman:
    """The standard table chosen, or the next custom one."""
    if choice < len(usual):
        return _standard(usual[choice])
    if not custom:
        raise PdfSyntaxError("a JBIG2 Huffman table is missing")
    return custom.pop(0)


def _symbol_codes(bits: _Bits, count: int) -> _Huffman:
    """The codes for symbols, whose lengths are themselves coded (7.4.3.1.7)."""
    lengths = _Huffman([(i, bits.read(4), 0) for i in range(35)])
    out: list[int] = []
    while len(out) < count:
        value = lengths.read(bits)
        assert value is not None
        if value < 32:
            out.append(value)
        elif value == 32:
            if not out:
                raise PdfSyntaxError("the JBIG2 data repeats a code length before the first")
            out += [out[-1]] * (bits.read(2) + 3)
        else:
            out += [0] * (bits.read(3) + 3 if value == 33 else bits.read(7) + 11)
    if len(out) > count:
        raise PdfSyntaxError("the JBIG2 data has too many code lengths")
    bits.align()
    return _Huffman([(i, length, 0) for i, length in enumerate(out)])


def _page_size(data: bytes) -> tuple[int, int, int]:
    if len(data) < 19:
        raise PdfSyntaxError("the JBIG2 data is cut off")
    return int.from_bytes(data[:4], "big"), int.from_bytes(data[4:8], "big"), data[16]


def _segments(data: bytes) -> list[_Segment]:
    """The segments (7.2), each header followed by its data."""
    out = []
    at = 0
    while at + 11 <= len(data):
        number = int.from_bytes(data[at:at + 4], "big")
        kind, large = data[at + 4] & 63, bool(data[at + 4] & 0x40)
        count = data[at + 5] >> 5
        at += 6
        if count == 7:
            count = int.from_bytes(data[at - 1:at + 3], "big") & 0x1FFFFFFF
            at += 3 + (count + 8) // 8
        size = 1 if number <= 256 else 2 if number <= 65536 else 4
        end = at + count * size
        if end + (8 if large else 5) > len(data):
            raise PdfSyntaxError("the JBIG2 data is cut off")
        if len(out) == _MAX_SEGMENTS:
            raise PdfSyntaxError("the JBIG2 data has too many segments")
        refers = [int.from_bytes(data[i:i + size], "big") for i in range(at, end, size)]
        at = end + (4 if large else 1)
        length = int.from_bytes(data[at:at + 4], "big")
        at += 4
        if length == _UNKNOWN and kind in (38, 39):  # a generic region that says at its end how high it is (7.2.7)
            mark = b"\0\0" if len(data) > at + 17 and data[at + 17] & 1 else b"\xff\xac"
            found = data.find(mark, at + 18)
            if found < 0 or found + 6 > len(data):
                raise PdfSyntaxError("the JBIG2 data is cut off")
            out.append(_Segment(number, kind, refers,
                                data[at:at + 4] + data[found + 2:found + 6] + data[at + 8:found + 2]))
            at = found + 6
            continue
        out.append(_Segment(number, kind, refers, data[at:at + length]))  # of the last maybe a part
        at += length
    return out


def size(data: bytes) -> tuple[int, int]:
    """The width and height of the page."""
    width = height = -1
    last = 0
    for segment in _segments(data):
        if segment.kind == 48 and width < 0:
            width, height, _ = _page_size(segment.data)
        elif segment.kind == 50 and len(segment.data) >= 4:
            last = max(last, int.from_bytes(segment.data[:4], "big") + 1)
    if height == _UNKNOWN:  # the ends of its stripes tell
        height = last
    if width < 0:
        raise PdfSyntaxError("the JBIG2 image has no page")
    return width, height


class Shared:
    """What the segments of a JBIG2Globals stream define, for all the images that use them."""

    def __init__(self, data: bytes, max_size: int) -> None:
        decoder = _Decoder(max_size)
        decoder.run(_segments(data))
        self.results, self.work = decoder.results, decoder.work
        #: The stream itself if it has a page, which each image then goes on with.
        self.data = data if decoder.page is not None else b""


def decode(data: bytes, shared: Shared | None, max_size: int) -> bytes:
    """The page, one bit a pixel, rows padded to bytes; black is 0, as in PDF."""
    decoder = _Decoder(max_size)
    if shared is not None and shared.data:
        decoder.run(_segments(shared.data))
    elif shared is not None:
        decoder.results, decoder.work = ChainMap({}, shared.results), shared.work
    decoder.run(_segments(data))
    page = decoder.page
    if page is None:
        raise PdfSyntaxError("the JBIG2 image has no page")
    if page.width == 0:
        return b""
    padding = -page.width % 8
    ink = bytes.maketrans(b"\0\1", b"10")
    size = (page.width + 7) // 8
    return b"".join([(int(row.translate(ink), 2) << padding).to_bytes(size, "big") for row in page.rows])
