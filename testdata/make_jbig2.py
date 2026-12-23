"""Writes the JBIG2 images in testdata/jbig2, one for each part of the standard (ITU-T T.88), as
PDF holds them: NAME.jb2 is the image's data, NAME.globals its JBIG2Globals if it has any, and
NAME.raw the decoded image as PDFium decodes it (pip install pypdfium2), rows of bits, black 0.
sample.pdf holds some of them.

    PYTHONPATH=python/src python testdata/make_jbig2.py
"""

from __future__ import annotations

import pathlib
import random

from pdflib import _ccitt, _jbig2, _mq

Bits = list[list[int]]  # rows of pixels


# -- arithmetic coding (T.88, annexes A and E) -----------------------------------------------

class Encoder:
    def __init__(self) -> None:
        self.a, self.c, self.left, self.out = 0x8000, 0, 12, bytearray(b"\0")
        self.contexts: dict[str, bytearray] = {}

    def bit(self, contexts: bytearray, i: int, value: int) -> None:
        context = contexts[i]
        q = _mq.QE[context]
        self.a -= q
        if value == context & 1:
            if self.a & 0x8000:
                self.c += q
                return
            if self.a < q:
                self.a = q
            else:
                self.c += q
            contexts[i] = _mq.MORE[context]
        else:
            if self.a < q:
                self.c += q
            else:
                self.a = q
            contexts[i] = _mq.LESS[context]
        while not self.a & 0x8000:
            self.a <<= 1
            self.c <<= 1
            self.left -= 1
            if self.left == 0:
                self.byte()

    def byte(self) -> None:
        if self.out[-1] != 0xFF and self.c >= 0x8000000:
            self.out[-1] += 1
            self.c &= 0x7FFFFFF
        if self.out[-1] == 0xFF:
            self.out.append(self.c >> 20)
            self.c &= 0xFFFFF
            self.left = 7
        else:
            self.out.append(self.c >> 19 & 0xFF)
            self.c &= 0x7FFFF
            self.left = 8

    def finish(self) -> bytes:
        most = self.c + self.a
        self.c |= 0xFFFF
        if self.c >= most:
            self.c -= 0x8000
        self.c <<= self.left
        self.byte()
        self.c <<= self.left
        self.byte()
        if self.out[-1] != 0xFF:
            self.out.append(0xFF)
        return bytes(self.out[1:]) + b"\xac"

    def number(self, kind: str, value: int | None) -> None:
        contexts = self.contexts.setdefault(kind, bytearray(512))
        size = abs(value or 0)
        i = next(i for i, (_, first) in reversed(list(enumerate(_jbig2._PREFIXES))) if size >= first)
        count, first = _jbig2._PREFIXES[i]
        bits = [int(value is None or value < 0)] + [1] * i + [0] * (i < 5)
        bits += [size - first >> n & 1 for n in reversed(range(count))]
        previous = 1
        for bit in bits:
            self.bit(contexts, previous, bit)
            previous = previous << 1 | bit if previous < 256 else (previous << 1 | bit) & 511 | 256

    def symbol(self, value: int, size: int) -> None:
        contexts = self.contexts.setdefault("symbol", bytearray(2 << size))
        previous = 1
        for n in reversed(range(size)):
            self.bit(contexts, previous, value >> n & 1)
            previous = previous << 1 | value >> n & 1


# -- Huffman codes ---------------------------------------------------------------------------

class BitWriter:
    def __init__(self) -> None:
        self.bits = ""

    def write(self, value: int, count: int) -> None:
        self.bits += f"{value:0{count}b}" if count else ""

    def bytes(self, data: bytes = b"") -> bytes:
        self.bits += "0" * (-len(self.bits) % 8)
        self.bits += "".join(f"{b:08b}" for b in data)
        return bytes(int(self.bits[i:i + 8], 2) for i in range(0, len(self.bits), 8))

    def number(self, table: _jbig2._Huffman, value: int | None) -> None:
        for (length, code), i in table.codes.items():
            first, _, extra = table.lines[i]
            if value is None:
                if i != table.outside:
                    continue
                offset = 0
            elif i == table.outside:
                continue
            else:
                offset = first - value if i == table.low else value - first
                if not 0 <= offset < 1 << extra:
                    continue
            self.write(code, length)
            self.write(offset, extra)
            return
        raise ValueError(value)


def custom_table(lines: list[tuple[int, int]], low: int, low_length: int, high_length: int, outside: int) -> bytes:
    """A table segment's data: lines of (length of the code, bits after it)."""
    w = BitWriter()
    high = low
    for length, extra in lines:
        w.write(length, 4)
        w.write(extra, 4)
        high += 1 << extra
    w.write(low_length, 4)
    w.write(high_length, 4)
    if outside:
        w.write(outside, 4)
    return bytes([(3 << 4) | (3 << 1) | bool(outside)]) + be(low) + be(high) + w.bytes()


# -- regions ---------------------------------------------------------------------------------

def at(image: Bits, x: int, y: int) -> int:
    return image[y][x] if 0 <= y < len(image) and 0 <= x < len(image[y]) else 0


# The pixels of each template's context, the most significant bit first; None: an adaptive one, the last first.
def template(number: int) -> list[tuple[int, int] | None]:
    text = ("a -1:-2 0:-2 1:-2 a a -2:-1 -1:-1 0:-1 1:-1 2:-1 a -4:0 -3:0 -2:0 -1:0",
            "-1:-2 0:-2 1:-2 2:-2 -2:-1 -1:-1 0:-1 1:-1 2:-1 a -3:0 -2:0 -1:0",
            "-1:-2 0:-2 1:-2 -2:-1 -1:-1 0:-1 1:-1 a -2:0 -1:0",
            "-3:-1 -2:-1 -1:-1 0:-1 1:-1 a -4:0 -3:0 -2:0 -1:0")[number]
    return [None if word == "a" else tuple(map(int, word.split(":"))) for word in text.split()]  # type: ignore


USUAL = [[(3, -1), (-3, -1), (2, -2), (-2, -2)], [(3, -1)], [(2, -1)], [(2, -1)]]
SAME = [0x9B25, 0x0795, 0x00E5, 0x0195]


def generic(e: Encoder, image: Bits, number: int, typical: bool = False, adaptive: list | None = None,
            skip: Bits | None = None, name: str = "generic") -> None:
    contexts = e.contexts.setdefault(name, bytearray(1 << 16))
    adaptive = adaptive or USUAL[number]
    order = iter(reversed(adaptive))
    pixels = [next(order) if p is None else p for p in template(number)]
    was = 0
    for y, row in enumerate(image):
        if typical:
            same = int(row == (image[y - 1] if y else [0] * len(row)))
            e.bit(contexts, SAME[number], same ^ was)
            was = same
            if same:
                continue
        for x, value in enumerate(row):
            if skip and skip[y][x]:
                assert not value
                continue
            i = 0
            for dx, dy in pixels:
                i = i << 1 | at(image, x + dx, y + dy)
            e.bit(contexts, i, value)


def refine(e: Encoder, image: Bits, reference: Bits, dx: int, dy: int, number: int, typical: bool = False,
           adaptive: list | None = None) -> None:
    contexts = e.contexts.setdefault("refinement", bytearray(1 << 13))
    (x1, y1), (x2, y2) = adaptive or [(-1, -1), (-1, -1)]
    was = 0
    for y, row in enumerate(image):
        def around(x: int) -> list[int]:
            return [at(reference, x - dx + i, y - dy + j) for j in (-1, 0, 1) for i in (-1, 0, 1)]
        same = 0
        if typical:
            same = int(all(len(set(around(x))) > 1 or around(x)[4] == value for x, value in enumerate(row)))
            e.bit(contexts, 0x80 if number else 0x100, same ^ was)
            was = same
        for x, value in enumerate(row):
            r = around(x)
            if same and len(set(r)) == 1:
                continue
            mine = [at(image, x, y - 1), at(image, x + 1, y - 1), at(image, x - 1, y)]
            if number:
                bits = [r[1], r[3], r[4], r[5], r[7], r[8], at(image, x - 1, y - 1), *mine]
            else:
                bits = [at(reference, x - dx + x2, y - dy + y2), r[1], r[2], r[3], r[4], r[5], r[6], r[7], r[8],
                        at(image, x + x1, y + y1), *mine]
            i = 0
            for bit in bits:
                i = i << 1 | bit
            e.bit(contexts, i, value)


def mmr(image: Bits, end: bool = True) -> bytes:
    w = BitWriter()
    width = len(image[0])
    runs = [{run: code for code, run in table.items()} for table in _ccitt._RUNS]
    modes = {mode: code for code, mode in _ccitt._MODES.items()}

    def run(length: int, color: int) -> None:
        while length >= 64:
            step = min(length // 64 * 64, 2560)
            w.write(runs[color][step][1], runs[color][step][0])
            length -= step
        w.write(runs[color][length][1], runs[color][length][0])

    def change(row: list[int], start: int, color: int) -> int:
        while start < width and row[start] == color:
            start += 1
        return start

    above = [0] * width
    for row in image:
        a0, color = -1, 0
        while a0 < width:
            a1 = change(row, max(a0, 0), color)
            b1 = a0 + 1
            while b1 < width and not (above[b1] != color and (above[b1 - 1] if b1 else 0) == color):
                b1 += 1
            b2 = change(above, b1, color ^ 1)
            if b2 < a1:
                w.write(modes["P"][1], modes["P"][0])
                a0 = b2
            elif abs(a1 - b1) <= 3:
                w.write(modes[a1 - b1][1], modes[a1 - b1][0])
                a0, color = a1, color ^ 1
            else:
                a2 = change(row, a1, color ^ 1)
                w.write(modes["H"][1], modes["H"][0])
                run(a1 - max(a0, 0), color)
                run(a2 - a1, color ^ 1)
                a0 = a2
        above = row
    if end:
        w.write(0x001001, 24)
    return w.bytes()


# -- segments --------------------------------------------------------------------------------

def be(value: int, size: int = 4) -> bytes:
    return (value & (1 << 8 * size) - 1).to_bytes(size, "big")


def places(adaptive: list) -> bytes:
    return b"".join(be(x, 1) + be(y, 1) for x, y in adaptive)


def segment(number: int, kind: int, data: bytes, refers: tuple[int, ...] = (), page: int = 1,
            length: int | None = None) -> bytes:
    count = bytes([len(refers) << 5]) if len(refers) < 5 else be(7 << 29 | len(refers)) + bytes((len(refers) + 8) // 8)
    size = 1 if number <= 256 else 2 if number <= 65536 else 4
    return (be(number) + bytes([kind]) + count + b"".join(be(r, size) for r in refers) + bytes([page])
            + be(len(data) if length is None else length) + data)


def page(width: int, height: int, flags: int = 0, stripes: int = 0) -> bytes:
    return segment(0, 48, be(width) + be(height) + bytes(8) + bytes([flags]) + be(stripes, 2))


def region(width: int, height: int, x: int = 0, y: int = 0, operator: int = 0) -> bytes:
    return be(width) + be(height) + be(x) + be(y) + bytes([operator])


def generic_data(image: Bits, number: int, typical: bool = False, adaptive: list | None = None,
                 x: int = 0, y: int = 0, operator: int = 0) -> bytes:
    e = Encoder()
    generic(e, image, number, typical, adaptive)
    return (region(len(image[0]), len(image), x, y, operator) + bytes([number << 1 | typical << 3])
            + places(adaptive or USUAL[number]) + e.finish())


def mmr_data(image: Bits, x: int = 0, y: int = 0, operator: int = 0, end: bool = True) -> bytes:
    return region(len(image[0]), len(image), x, y, operator) + b"\1" + mmr(image, end)


def refinement_data(image: Bits, reference: Bits, number: int, typical: bool, dx: int = 0, dy: int = 0,
                    adaptive: list | None = None, x: int = 0, y: int = 0, operator: int = 0) -> bytes:
    e = Encoder()
    refine(e, image, reference, dx, dy, number, typical, adaptive)
    return (region(len(image[0]), len(image), x, y, operator) + bytes([number | typical << 1])
            + (b"" if number else places(adaptive or [(-1, -1), (-1, -1)])) + e.finish())


class Text:
    """How a text region is coded; ``placed`` holds strips of (T, instances), each of these a tuple of
    (S step from the one before, T in the strip, symbol, None or (its refined image, dx, dy))."""

    def __init__(self, symbols: list[Bits], placed: list, corner: int = 1, transposed: bool = False,
                 strip_bits: int = 0, offset: int = 0, operator: int = 0, default: int = 0, refined: bool = False,
                 number: int = 0, adaptive: list | None = None, choices: int = 0, tables: list | None = None) -> None:
        self.symbols, self.placed, self.corner, self.transposed = symbols, placed, corner, transposed
        self.strip_bits, self.offset, self.operator, self.default = strip_bits, offset, operator, default
        self.refined, self.number, self.adaptive = refined, number, adaptive or [(-1, -1), (-1, -1)]
        self.choices, self.tables = choices, tables
        self.count = sum(len(strip) for _, strip in placed)

    def flags(self, huffman: bool) -> bytes:
        out = be(huffman | self.refined << 1 | self.strip_bits << 2 | self.corner << 4 | self.transposed << 6
                 | self.operator << 7 | self.default << 9 | (self.offset & 31) << 10 | self.number << 15, 2)
        if huffman:
            out += be(self.choices, 2)
        if self.refined and not self.number:
            out += places(self.adaptive)
        return out + be(self.count)

    def code(self, e: Encoder | None, w: BitWriter | None, size: int, codes: _jbig2._Huffman | None = None) -> None:
        def number(kind: str, table: int, value: int | None) -> None:
            if w:
                w.number(self.tables[table], value)
            else:
                e.number(kind, value)

        strips = 1 << self.strip_bits
        start = int(w is not None and self.tables[2].lines[0][0] == 1)  # these codes have no 0
        number("IADT", 2, start)
        t, first = -start * strips, 0
        for strip, instances in self.placed:
            number("IADT", 2, (strip - t) // strips)
            t = strip
            for i, (s, inside, symbol, refined) in enumerate(instances):
                if i == 0:
                    number("IAFS", 0, s - first)
                    first = s
                else:
                    number("IADS", 1, s - self.offset)
                if strips > 1:
                    if w:
                        w.write(inside, self.strip_bits)
                    else:
                        e.number("IAIT", inside)
                if not w:
                    e.symbol(symbol, size)
                elif codes:
                    w.number(codes, symbol)
                else:
                    w.write(symbol, size)
                if not self.refined:
                    continue
                if w:
                    w.write(int(refined is not None), 1)
                else:
                    e.number("IARI", int(refined is not None))
                if refined is None:
                    continue
                image, dx, dy = refined
                old = self.symbols[symbol]
                wider, higher = len(image[0]) - len(old[0]), len(image) - len(old)
                for kind, table, value in (("IARDW", 3, wider), ("IARDH", 4, higher), ("IARDX", 5, dx), ("IARDY", 6, dy)):
                    number(kind, table, value)
                inner = e
                if w:
                    inner = Encoder()
                    inner.contexts = self.contexts  # type: ignore[attr-defined]
                refine(inner, image, old, (wider >> 1) + dx, (higher >> 1) + dy, self.number, False, self.adaptive)
                if w:
                    data = inner.finish()
                    w.number(self.tables[7], len(data))
                    w.bytes(data)
            number("IADS", 1, None)


def text_data(text: Text, width: int, height: int, huffman: bool = False, x: int = 0, y: int = 0,
              operator: int = 0) -> bytes:
    head = region(width, height, x, y, operator) + text.flags(huffman)
    count = len(text.symbols)
    if not huffman:
        e = Encoder()
        text.code(e, None, (count - 1).bit_length() if count > 1 else 0)
        return head + e.finish()
    # codes of 1, 2, 3... bits, so that every length is in use; the last two are as long
    w = BitWriter()
    lengths = [min(i + 1, max(count - 1, 1)) for i in range(count)]
    used = sorted(set(lengths))
    size = max((len(used) - 1).bit_length(), 1)
    for i in range(35):
        w.write(size if i in used else 0, 4)
    codes = _jbig2._Huffman([(i, size if i in used else 0, 0) for i in range(35)])
    for length in lengths:
        w.number(codes, length)
    w.bytes()
    text.contexts = {}  # type: ignore[attr-defined]
    text.code(None, w, 0, _jbig2._Huffman([(i, length, 0) for i, length in enumerate(lengths)]))
    return head + w.bytes()


def symbols_data(new: list[Bits], old: list[Bits] = [], huffman: bool = False, number: int = 0, aggregates: list | None = None,
                 refinement: int = 0, adaptive: list | None = None, exported: list[int] | None = None,
                 choices: int = 0, tables: list | None = None, packed: bool = True, keep: bool = False,
                 before: dict | None = None) -> tuple[bytes, dict]:
    """A dictionary of symbols sorted by height; ``aggregates`` has for each how it is made of others:
    (symbol, dx, dy) for one refined, or a Text. Also returns the contexts, for one that goes on with them."""
    exported = [0] * len(old) + [1] * len(new) if exported is None else exported
    adaptive = adaptive or USUAL[number]
    spots = [(-1, -1), (-1, -1)]
    head = be(huffman | bool(aggregates) << 1 | choices << 2 | (before is not None) << 8 | keep << 9 | number << 10
              | refinement << 12, 2)
    if not huffman:
        head += places(adaptive)
    if aggregates and not refinement:
        head += places(spots)
    head += be(sum(exported)) + be(len(new))
    size = (len(old) + len(new) - 1).bit_length() if len(old) + len(new) > 1 else 0
    e, w = (None, BitWriter()) if huffman else (Encoder(), None)
    kept: dict = {k: bytearray(v) for k, v in (before or {}).items()}
    if e:
        e.contexts = kept
    else:
        size = max(size, 1)
    height = 0
    i = 0
    while i < len(new):
        def number_(kind: str, table: int, value: int | None) -> None:
            if w:
                w.number(tables[table], value)
            else:
                e.number(kind, value)
        number_("IADH", 0, len(new[i]) - height)
        height = len(new[i])
        width = 0
        row = []
        while i < len(new) and len(new[i]) == height:
            image = new[i]
            number_("IADW", 1, len(image[0]) - width)
            width = len(image[0])
            if not aggregates:
                if w:
                    row.append(image)
                else:
                    generic(e, image, number, False, adaptive)
            else:
                how = aggregates[i]
                number_("IAAI", 3, 1 if isinstance(how, tuple) else how.count)
                if isinstance(how, tuple):
                    which, dx, dy = how
                    if w:
                        w.write(which, size)
                        w.number(_jbig2._standard(15), dx)
                        w.number(_jbig2._standard(15), dy)
                        inner = Encoder()
                        inner.contexts = kept
                        refine(inner, image, (old + new)[which], dx, dy, refinement)
                        data = inner.finish()
                        w.number(_jbig2._standard(1), len(data))
                        w.bytes(data)
                    else:
                        e.symbol(which, size)
                        e.number("IARDX", dx)
                        e.number("IARDY", dy)
                        refine(e, image, (old + new)[which], dx, dy, refinement)
                else:
                    how.symbols = old + new
                    how.refined, how.number = True, refinement
                    how.tables = [_jbig2._standard(n) for n in (6, 8, 11, 15, 15, 15, 15, 1)]
                    how.contexts = kept
                    how.code(e, w, size)
            i += 1
        number_("IADW", 1, None)
        if row:
            together = [sum((image[y] for image in row), []) for y in range(height)]
            data = mmr(together, False) if packed else pack(together)
            w.number(tables[2], len(data) if packed else 0)
            w.bytes(data)
    runs = []
    value = 0
    for flag in exported:
        if flag != value or not runs:
            runs += [0] * (2 if not runs and flag else 1)
            value = flag
        runs[-1] += 1
    for run in runs:
        if w:
            w.number(_jbig2._standard(1), run)
        else:
            e.number("IAEX", run)
    kept = {k: v for k, v in kept.items() if k in ("generic", "refinement")}
    return head + (w.bytes() if w else e.finish()), kept


def pack(image: Bits) -> bytes:
    size = (len(image[0]) + 7) // 8
    return b"".join(int("".join(map(str, row)).ljust(8 * size, "0"), 2).to_bytes(size, "big") for row in image)


def patterns_data(patterns: list[Bits], number: int = 0, packed: bool = False) -> bytes:
    width, height = len(patterns[0][0]), len(patterns[0])
    together = [sum((p[y] for p in patterns), []) for y in range(height)]
    head = bytes([packed | number << 1, width, height]) + be(len(patterns) - 1)
    if packed:
        return head + mmr(together)
    e = Encoder()
    generic(e, together, number, False, [(-width, 0), (-3, -1), (2, -2), (-2, -2)][:4 if number == 0 else 1])
    return head + e.finish()


def halftone_data(values: list[list[int]], patterns: list[Bits], width: int, height: int, left: int, top: int,
                  step_x: int, step_y: int, number: int = 0, packed: bool = False, skipping: bool = False,
                  operator: int = 0, default: int = 0, x: int = 0, y: int = 0, combine: int = 0) -> bytes:
    wide, high = len(patterns[0][0]), len(patterns[0])
    skip = None
    if skipping:
        skip = []
        for m, row in enumerate(values):
            skip.append([])
            for n in range(len(row)):
                px, py = left + m * step_y + n * step_x >> 8, top + m * step_x - n * step_y >> 8
                skip[-1].append(int(px + wide <= 0 or px >= width or py + high <= 0 or py >= height))
        values = [[0 if s else v for s, v in zip(a, b)] for a, b in zip(skip, values)]
    head = (region(width, height, x, y, combine)
            + bytes([packed | number << 1 | skipping << 3 | operator << 4 | default << 7])
            + be(len(values[0])) + be(len(values)) + be(left) + be(top) + be(step_x, 2) + be(step_y, 2))
    e = Encoder()
    out = b""
    for bit in reversed(range((len(patterns) - 1).bit_length())):
        plane = [[(v ^ v >> 1) >> bit & 1 for v in row] for row in values]
        if packed:
            out += mmr(plane)
        else:
            generic(e, plane, number, False, [(3 if number <= 1 else 2, -1), (-3, -1), (2, -2), (-2, -2)][
                :4 if number == 0 else 1], skip)
    return head + (out if packed else e.finish())


# -- the images ------------------------------------------------------------------------------

def pdf(width: int, height: int, data: bytes, shared: bytes) -> bytes:
    objects = [b"<</Type/Catalog/Pages 2 0 R>>", b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
               b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Contents 4 0 R/Resources<</XObject<</I 5 0 R>>>>>>",
               b"<</Length 20>>stream\n9 0 0 9 0 0 cm /I Do\nendstream",
               b"<</Type/XObject/Subtype/Image/Width %d/Height %d/BitsPerComponent 1/ColorSpace/DeviceGray/Filter"
               b"/JBIG2Decode/DecodeParms<</JBIG2Globals 6 0 R>>/Length %d>>stream\n%b\nendstream"
               % (width, height, len(data), data),
               b"<</Length %d>>stream\n%b\nendstream" % (len(shared), shared)]
    return assemble(objects)


def assemble(objects: list[bytes]) -> bytes:
    out, offsets = b"%PDF-1.5\n", []
    for i, body in enumerate(objects):
        offsets.append(len(out))
        out += b"%d 0 obj%b\nendobj\n" % (i + 1, body)
    table = b"".join(b"%010d 00000 n \n" % o for o in offsets)
    return (out + b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1) + table
            + b"trailer<</Size %d/Root 1 0 R>>startxref\n%d\n%%%%EOF" % (len(objects) + 1, len(out)))


def sample(folder: pathlib.Path, width: int, height: int) -> bytes:
    """A page with images, 2 points a pixel: G; T, with globals and another filter; M, a stencil
    mask; and W, whose size is not what the PDF says."""
    def stream(entries: bytes, data: bytes) -> bytes:
        return b"<<%b/Length %d>>stream\n%b\nendstream" % (entries, len(data), data)

    def image(entries: bytes, w: int, h: int, name: str, filters: bytes = b"/Filter/JBIG2Decode") -> bytes:
        data = (folder / f"{name}.jb2").read_bytes()
        if b"ASCIIHex" in filters:
            data = data.hex().encode() + b">"
        return stream(b"/Type/XObject/Subtype/Image/Width %d/Height %d/BitsPerComponent 1%b%b"
                      % (w, h, entries, filters), data)

    content = b"".join(b"q %d 0 0 %d 10 %d cm /%b Do Q\n" % (2 * width, 2 * height, 10 + 100 * i, name)
                       for i, name in enumerate((b"G", b"T", b"M", b"W")))
    gray = b"/ColorSpace/DeviceGray"
    objects = [b"<</Type/Catalog/Pages 2 0 R>>", b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
               b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 400]/Contents 4 0 R/Resources<</XObject<<"
               b"/G 5 0 R/T 6 0 R/M 7 0 R/W 8 0 R>>>>>>",
               stream(b"", content),
               image(gray, width, height, "generic-0"),
               image(gray, width, height, "text-1", b"/Filter[/ASCIIHexDecode/JBIG2Decode]"
                                                    b"/DecodeParms[null<</JBIG2Globals 9 0 R>>]"),
               image(b"/ImageMask true", width, height, "mmr"),
               image(gray, width + 3, height, "generic-1"),  # rows of as many bytes
               stream(b"/Filter/ASCIIHexDecode", (folder / "text-1.globals").read_bytes().hex().encode() + b">")]
    return assemble(objects)


def main() -> None:
    import pypdfium2

    r = random.Random(88)
    folder = pathlib.Path(__file__).parent / "jbig2"
    folder.mkdir(exist_ok=True)
    width, height = 53, 37

    def picture(w: int, h: int) -> Bits:  # a ring and a bar, with specks
        return [[int(20 < (2 * x - w) ** 2 * h // w + (2 * y - h) ** 2 * w // h < w * h // 2 or w // 3 < x < w // 2
                     or r.random() < 0.03) for x in range(w)] for y in range(h)]

    def change(image: Bits, w: int, h: int, dx: int = 0, dy: int = 0) -> Bits:
        return [[at(image, x - dx, y - dy) ^ (r.random() < 0.04) for x in range(w)] for y in range(h)]

    def write(name: str, *segments: bytes, shared: bytes = b"", first: bytes = page(width, height)) -> None:
        data = first + b"".join(segments)
        document = pypdfium2.PdfDocument(pdf(width, height, data, shared))
        drawn = next(iter(document[0].get_objects())).get_bitmap().to_pil().convert("1", dither=0)
        assert drawn.size == (width, height)
        raw = drawn.tobytes()
        assert _jbig2.decode(data, shared, 1 << 20) == raw, name
        (folder / f"{name}.jb2").write_bytes(data)
        (folder / f"{name}.raw").write_bytes(raw)
        if shared:
            (folder / f"{name}.globals").write_bytes(shared)

    ring = picture(width, height)
    for number in range(4):
        write(f"generic-{number}", segment(1, 38, generic_data([row[:] for row in ring[:18]] + ring[17:-1], number, True)))
    write("adaptive", segment(1, 38, generic_data(ring[:19], 0, False, [(-7, 0), (5, -2), (-12, -1), (0, -5)])),
          segment(2, 38, generic_data(ring[19:], 2, True, [(-9, -2)], 0, 19)))
    write("mmr", segment(1, 38, mmr_data(ring)))
    # regions over each other with each operator; then one of a height told at its end, and stripes
    write("operators", *(segment(i + 1, 38, (mmr_data if i % 2 else lambda *a: generic_data(a[0], 1, False, None, *a[1:]))(
        picture(24, 20), 9 * i - 5, 7 * i - 6, i)) for i in range(5)), first=page(width, height, 1 << 2))
    data = generic_data(ring[:20], 3)
    write("stripes", segment(1, 38, data + be(20), length=0xFFFFFFFF),
          segment(2, 50, be(19)), segment(3, 38, mmr_data(ring[20:], 0, 20)), segment(4, 50, be(36)),
          first=page(width, 0xFFFFFFFF, 0, 0x8000 | 20))

    shapes = [[[int(x == 0 or y == bar or x == w - 1 and y > bar) for x in range(w)] for y in range(h)]  # like letters
              for w, h, bar in ((5, 6, 0), (7, 6, 5), (4, 8, 3), (9, 8, 4), (6, 11, 7))]
    spots = [(0, [(2, 1, 0, None), (3, 0, 3, None), (-1, 2, 1, None)]), (12, [(5, 3, 4, None), (4, 0, 2, None)]),
             (24, [(1, 1, 3, None), (3, 0, 0, None), (2, 2, 4, None), (2, 0, 1, None)])]
    for number in range(4):
        plain = segment(1, 0, symbols_data(shapes, number=number)[0], page=0)
        text = Text(shapes, spots, number, number % 2 == 1, 2, [0, -3, 5, 1][number], [0, 2, 0, 3][number])
        write(f"text-{number}", segment(3, 6, text_data(text, width, height), (1,)), shared=plain)

    def redrawn(symbol: int, wider: int, higher: int, dx: int, dy: int) -> tuple:
        old = shapes[symbol]
        return (change(old, len(old[0]) + wider, len(old) + higher, (wider >> 1) + dx, (higher >> 1) + dy), dx, dy)

    changed = [(4, [(2, 0, 0, None), (3, 0, 3, redrawn(3, 1, -1, 0, 1)), (2, 0, 1, redrawn(1, 0, 0, 0, 0))]),
               (20, [(8, 0, 4, redrawn(4, -1, 1, -1, 0)), (4, 0, 2, None)])]
    plain = segment(1, 0, symbols_data(shapes)[0], page=0)
    write("text-refined-0", segment(3, 6, text_data(Text(shapes, changed, refined=True, adaptive=[(-3, -1), (2, -2)]),
                                                    width, height), (1,)), shared=plain)
    write("text-refined-1", segment(3, 6, text_data(Text(shapes, changed, refined=True, number=1), width, height), (1,)),
          shared=plain)

    # symbols made of others, a dictionary that goes on with the contexts of another, and one that exports some
    more = [change(shapes[2], 5, 11, 0, 1), change(shapes[4], 6, 12)]
    for number in (0, 1):
        first, contexts = symbols_data(shapes[:4], number=2)
        both = Text([], [(0, [(0, 0, 0, None), (2, 0, 1, (shapes[1], 0, 0))])])
        joined = [[0] * 14 for _ in range(12)]
        for symbol, left in ((0, 0), (1, 6)):
            for y, row in enumerate(shapes[symbol]):
                for x, value in enumerate(row):
                    joined[y][x + left] |= value
        second, _ = symbols_data([more[0], joined], shapes[:4], number=2, refinement=number,
                                 aggregates=[(2, 0, 1), both], exported=[1, 0, 1, 0, 1, 1])
        found = [shapes[0], shapes[2], more[0], joined]
        write(f"aggregates-{number}", segment(3, 6, text_data(
            Text(found, [(3, [(1, 0, i, None) for i in range(4)])]), width, height), (2,)),
            shared=segment(1, 0, first, page=0) + segment(2, 0, second, (1,), 0))
    first, contexts = symbols_data(shapes[:2], number=1, keep=True)
    second, _ = symbols_data(shapes[2:], shapes[:2], number=1, before=contexts, exported=[1] * 5)
    write("contexts", segment(3, 6, text_data(Text(shapes, spots, 0, False, 2), width, height), (2,)),
          shared=segment(1, 0, first, page=0) + segment(2, 0, second, (1,), 0))

    # Huffman codes, of the standard's tables and others
    tables = [_jbig2._standard(n) for n in (4, 2, 1, 1)]
    other = [_jbig2._standard(n) for n in (5, 3, 1, 1)]
    own = custom_table([(3, 3)] * 5 + [(4, 6)], -16, 5, 5, 4)
    code = segment(2, 53, own, page=0)
    use = [_jbig2._standard(n) for n in (6, 8, 11, 14, 14, 15, 15, 1)]
    use[2] = _jbig2._custom_table(own)
    dictionary = segment(1, 0, symbols_data(shapes, huffman=True, tables=tables)[0], page=0)
    write("huffman", segment(3, 6, text_data(Text(shapes, spots, 1, False, 2, choices=3 << 4, tables=use), width, height,
                                             True), (1, 2)), shared=dictionary + code)
    use = [_jbig2._custom_table(own)] * 3 + [_jbig2._standard(n) for n in (15, 15, 14, 14, 1)]
    dictionary = segment(1, 0, symbols_data(shapes, huffman=True, tables=other, choices=5, packed=False)[0], page=0)
    write("huffman-refined", segment(6, 6, text_data(
        Text(shapes, changed, refined=True, choices=0x3F | 5 << 6, tables=use), width, height, True), (1, 2, 4, 5)),
        shared=dictionary + code + segment(4, 53, own, page=0) + segment(5, 53, own, page=0))
    both = Text([], [(0, [(0, 0, 0, None), (2, 0, 1, (shapes[1], 0, 0))])])
    second, _ = symbols_data([more[0], joined], shapes[:4], True, 0, [(2, 0, 1), both], 0, tables=tables,
                             exported=[1] * 6)
    found = shapes[:4] + [more[0], joined]
    write("huffman-aggregates", segment(3, 6, text_data(Text(found, [(9, [(1, 0, i, None) for i in range(6)])]),
                                                        width, height), (2,)),
          shared=segment(1, 0, symbols_data(shapes[:4])[0], page=0) + segment(2, 0, second, (1,), 0))

    dots = [[[int((2 * x - 3) ** 2 + (2 * y - 3) ** 2 < 2.5 * i) for x in range(4)] for y in range(4)] for i in range(9)]
    values = [[(m * 3 + n * n) % 9 for n in range(14)] for m in range(10)]
    write("halftone", segment(3, 22, halftone_data(values, dots, width, height, 0, 0, 1024, 0, 0), (1,)),
          shared=segment(1, 16, patterns_data(dots, 0), page=0))
    write("halftone-turned", segment(3, 22, halftone_data(values, dots, width, height, -900, 2700, 980, 300, 2,
                                                          skipping=True, operator=2, default=1), (1,)),
          shared=segment(1, 16, patterns_data(dots, 3), page=0))
    write("halftone-mmr", segment(3, 22, halftone_data(values, dots, width, height, 0, 0, 1024, 0, packed=True), (1,)),
          shared=segment(1, 16, patterns_data(dots, packed=True), page=0))

    rough = change(ring, width, height)
    write("refinement-0", segment(1, 36, generic_data(rough, 0)),
          segment(2, 42, refinement_data(ring, rough, 0, True, adaptive=[(2, -3), (-4, 3)]), (1,)))
    write("refinement-1", segment(1, 38, generic_data(rough, 0)), segment(2, 42, refinement_data(
        ring, rough, 1, False, operator=4)))
    (folder / "sample.pdf").write_bytes(sample(folder, width, height))


if __name__ == "__main__":
    main()
