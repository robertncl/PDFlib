"""Decoding of JPEG 2000 images (ITU-T T.800), for the JPXDecode filter (7.4.9).

All of the standard's part 1: both wavelets, the five progressions and changes of them, tiles
and their parts, precincts, layers, subsampled components, regions of interest and every style
of code-blocks; palettes, channel definitions and sYCC colors of JP2 files. Components of more
than 16 bits are not supported. A damaged image is decoded as far as it goes.
"""

from __future__ import annotations

import math

from . import _mq
from .errors import PdfSyntaxError, PdfUnsupportedError

__all__: list[str] = []

#: The most samples: so many, and more by the size of the data, as a few bytes must not cost much work.
_FREE_SAMPLES = 1 << 24
_SAMPLES_A_BYTE = 1 << 10
_MAX_SAMPLES = 1 << 28
#: The most steps through resolutions, precincts and code-blocks; and more by the size of the data.
_FREE_STEPS = 1 << 22
_STEPS_A_BYTE = 8
_MOST_PAST = 64  # bytes to go on for past the end of a code-block's data
_MAX_PLANES = 30


class _Component:
    def __init__(self, bits: int, dx: int, dy: int) -> None:
        self.bits, self.dx, self.dy = bits, dx, dy


class _Style:
    """How a component of a tile is coded (tables A.15 and A.20)."""

    def __init__(self, data: bytes, custom: bool) -> None:
        if len(data) < 5:
            raise PdfSyntaxError("the JPEG 2000 data is cut off")
        self.levels = data[0]
        self.block_w, self.block_h = (data[1] & 15) + 2, (data[2] & 15) + 2
        self.style, self.reversible = data[3], data[4] == 1
        if self.levels > 32 or self.block_w > 10 or self.block_h > 10 or self.block_w + self.block_h > 12:
            raise PdfSyntaxError("the JPEG 2000 image has a bad coding style")
        self.precincts = [(15, 15)] * (self.levels + 1)
        if custom:
            if len(data) < 6 + self.levels:
                raise PdfSyntaxError("the JPEG 2000 data is cut off")
            self.precincts = [(b & 15, b >> 4) for b in data[5:6 + self.levels]]
            if any(0 in p for p in self.precincts[1:]):
                raise PdfSyntaxError("the JPEG 2000 image has a bad coding style")


class _Steps:
    """The quantization of a component (tables A.28 to A.30)."""

    def __init__(self, data: bytes) -> None:
        if not data:
            raise PdfSyntaxError("the JPEG 2000 data is cut off")
        self.guard, self.derived = data[0] >> 5, data[0] & 31 == 1
        if data[0] & 31 == 0:
            self.values = [(b >> 3, 0) for b in data[1:]]
        else:
            self.values = [(data[i] >> 3, (data[i] & 7) << 8 | data[i + 1]) for i in range(1, len(data) - 1, 2)]

    def step(self, band: int) -> tuple[int, int]:
        """The exponent and mantissa for a band: 0 is LL, then three for each level."""
        if self.derived and self.values:
            exponent, mantissa = self.values[0]
            return max(exponent - max(band - 1, 0) // 3, 0), mantissa
        if band >= len(self.values):
            raise PdfSyntaxError("the JPEG 2000 image has no step size for a band")
        return self.values[band]


class _Settings:
    """What the markers of a header say."""

    def __init__(self) -> None:
        self.order, self.layers, self.mix = 0, 1, False
        self.style: _Style | None = None
        self.styles: dict[int, _Style] = {}
        self.steps: _Steps | None = None
        self.own_steps: dict[int, _Steps] = {}
        self.shifts: dict[int, int] = {}
        self.changes: list[tuple[int, int, int, int, int, int]] = []

    def copy(self) -> "_Settings":
        new = _Settings()
        new.__dict__.update({k: v.copy() if isinstance(v, (dict, list)) else v for k, v in self.__dict__.items()})
        return new

    def read(self, marker: int, data: bytes, components: int) -> None:
        wide = 2 if components > 256 else 1
        if marker == 0x52:  # COD
            if len(data) < 5:
                raise PdfSyntaxError("the JPEG 2000 data is cut off")
            self.order, self.layers, self.mix = data[1], data[2] << 8 | data[3], data[4] != 0
            self.style = _Style(data[5:], bool(data[0] & 1))
            self.styles.clear()
        elif marker == 0x53:  # COC
            self.styles[_number(data, 0, wide)] = _Style(data[wide + 1:], bool(_number(data, wide, 1) & 1))
        elif marker == 0x5C:  # QCD
            self.steps = _Steps(data)
            self.own_steps.clear()
        elif marker == 0x5D:  # QCC
            self.own_steps[_number(data, 0, wide)] = _Steps(data[wide:])
        elif marker == 0x5E:  # RGN
            self.shifts[_number(data, 0, wide)] = _number(data, wide + 1, 1)
        elif marker == 0x5F:  # POC
            size = 5 + 2 * wide
            for at in range(0, len(data) - size + 1, size):
                end = _number(data, at + 4 + wide, wide)
                self.changes.append((data[at], _number(data, at + 1, wide), _number(data, at + 1 + wide, 2),
                                     data[at + 3 + wide], end or components, data[at + 4 + 2 * wide]))


class _Tile:
    def __init__(self, settings: _Settings) -> None:
        self.settings = settings
        self.data = bytearray()
        self.headers: bytearray | None = None  # packet headers apart from the packets


def _number(data: bytes, at: int, size: int) -> int:
    if at + size > len(data):
        raise PdfSyntaxError("the JPEG 2000 data is cut off")
    return int.from_bytes(data[at:at + size], "big")


# -- packets (annex B) -----------------------------------------------------------------------

class _HeaderBits:
    def __init__(self, data: bytes | bytearray, position: int) -> None:
        self.data, self.position = data, position
        self.byte = self.left = 0

    def bit(self) -> int:
        if self.left == 0:
            if self.position >= len(self.data):
                raise PdfSyntaxError("the JPEG 2000 data is cut off")
            self.left = 7 if self.byte == 0xFF else 8
            self.byte = self.data[self.position]
            self.position += 1
        self.left -= 1
        return self.byte >> self.left & 1

    def bits(self, count: int) -> int:
        value = 0
        for _ in range(count):
            value = value << 1 | self.bit()
        return value

    def finish(self) -> int:
        """Where the data goes on."""
        if self.byte == 0xFF:
            self.position += 1  # a stuffed byte
        return self.position


class _TagTree:
    """B.10.2."""

    def __init__(self, width: int, height: int) -> None:
        self.levels: list[tuple[int, list[int], bytearray]] = []  # width, least values so far, whether known
        while True:
            self.levels.append((width, [0] * (width * height), bytearray(width * height)))
            if width * height <= 1:
                break
            width, height = (width + 1) // 2, (height + 1) // 2

    def read(self, bits: _HeaderBits, x: int, y: int, below: int) -> int:
        """The value at a leaf if less than ``below``, and else ``below`` or more."""
        least = 0
        for level in range(len(self.levels) - 1, -1, -1):
            width, values, known = self.levels[level]
            i = (y >> level) * width + (x >> level)
            if values[i] < least:
                values[i] = least
            while not known[i] and values[i] < below:
                if bits.bit():
                    known[i] = 1
                else:
                    values[i] += 1
            least = values[i]
        return least


class _Block:
    """A code-block: ``segments`` holds [passes, data] for each codeword segment."""

    __slots__ = ("x", "y", "width", "height", "planes", "passes", "size_bits", "segments")

    def __init__(self, x: int, y: int, width: int, height: int) -> None:
        self.x, self.y, self.width, self.height = x, y, width, height  # in its band
        self.planes = self.passes = 0
        self.size_bits = 3
        self.segments: list[list] = []


class _Band:
    """A subband: ``kind`` is 0 for LL, 1 HL, 2 LH, 3 HH."""

    def __init__(self, kind: int, number: int, box: tuple[int, int, int, int]) -> None:
        self.kind, self.number = kind, number
        self.x0, self.y0, self.x1, self.y1 = box
        self.blocks: list[_Block] = []


class _Precinct:
    """For each band the code-blocks of a precinct."""

    def __init__(self, resolution: "_Resolution", column: int, row: int, style: _Style) -> None:
        self.bands: list[tuple[_Band, int, int, _TagTree, _TagTree, dict[int, _Block], tuple[int, ...]]] = []
        halved = 1 if resolution.number else 0
        px, py = resolution.px - halved, resolution.py - halved
        w, h = min(style.block_w, px), min(style.block_h, py)
        for band in resolution.bands:
            x0, x1 = max(column << px, band.x0), min(column + 1 << px, band.x1)
            y0, y1 = max(row << py, band.y0), min(row + 1 << py, band.y1)
            if x0 >= x1 or y0 >= y1:
                continue
            left, top = x0 >> w, y0 >> h
            across, down = (x1 - 1 >> w) + 1 - left, (y1 - 1 >> h) + 1 - top
            resolution.tile.image.spend(across * down)
            self.bands.append((band, across, down, _TagTree(across, down), _TagTree(across, down), {},
                               (left, top, w, h, x0, y0, x1, y1)))


class _Resolution:
    def __init__(self, number: int, box: tuple[int, int, int, int], size: tuple[int, int], tile: "_TileDecoder") -> None:
        self.number, self.tile = number, tile
        self.x0, self.y0, self.x1, self.y1 = box
        self.px, self.py = size
        self.bands: list[_Band] = []
        empty = self.x0 >= self.x1 or self.y0 >= self.y1
        self.left, self.top = self.x0 >> self.px, self.y0 >> self.py
        self.across = 0 if empty else (self.x1 - 1 >> self.px) + 1 - self.left
        self.down = 0 if empty else (self.y1 - 1 >> self.py) + 1 - self.top
        self.precincts: dict[int, _Precinct] = {}
        self.done: dict[int, int] = {}  # by precinct, how many layers have been read


def _up(a: int, b: int) -> int:
    return -(-a // b)


class _TileDecoder:
    def __init__(self, image: "_Image", tile: _Tile, box: tuple[int, int, int, int]) -> None:
        self.image, self.tile, self.box = image, tile, box
        self.settings = tile.settings
        self.resolutions: list[list[_Resolution]] = []
        self.styles: list[_Style] = []
        for c, component in enumerate(image.components):
            style = self.settings.styles.get(c, self.settings.style)
            if style is None:
                raise PdfSyntaxError("the JPEG 2000 image has no coding style")
            self.styles.append(style)
            x0, y0 = _up(box[0], component.dx), _up(box[1], component.dy)
            x1, y1 = _up(box[2], component.dx), _up(box[3], component.dy)
            found = []
            image.spend(style.levels + 1)
            for r in range(style.levels + 1):
                d = 1 << style.levels - r
                resolution = _Resolution(r, (_up(x0, d), _up(y0, d), _up(x1, d), _up(y1, d)), style.precincts[r], self)
                size = d if r == 0 else 2 * d
                for kind in (0,) if r == 0 else (1, 2, 3):
                    ox, oy = (kind & 1) * d, (kind >> 1) * d
                    resolution.bands.append(_Band(kind, 0 if r == 0 else 3 * r - 3 + kind, (
                        _up(x0 - ox, size), _up(y0 - oy, size), _up(x1 - ox, size), _up(y1 - oy, size))))
                found.append(resolution)
            self.resolutions.append(found)

    def order(self, progression: int, components: range, levels: range) -> list[tuple[int, int, int]]:
        """The precincts (component, resolution, number) in the order of a progression, for one layer
        in LRCP, and for all of the layers in others (B.12)."""
        out = []
        for c in components:
            component = self.image.components[c]
            for r in levels:
                if r >= len(self.resolutions[c]):
                    break
                resolution = self.resolutions[c][r]
                scale = self.styles[c].levels - r
                self.image.spend(resolution.across * resolution.down)
                for k in range(resolution.across * resolution.down):
                    x = max((resolution.left + k % resolution.across << resolution.px + scale) * component.dx, self.box[0])
                    y = max((resolution.top + k // resolution.across << resolution.py + scale) * component.dy,
                            self.box[1])
                    out.append(((r, c, k) if progression <= 1 else (r, y, x, c, k) if progression == 2
                                else (y, x, c, r, k) if progression == 3 else (c, y, x, r, k), (c, r, k)))
        out.sort()
        return [place for _, place in out]

    def packets(self) -> None:
        """Read the packets, as far as there are any."""
        settings = self.settings
        count = len(self.image.components)
        changes = settings.changes or [(0, 0, settings.layers, 33, count, settings.order)]
        self.position = self.header_position = 0
        for first_level, first, layers, last_level, last, progression in changes:
            if progression > 4:
                raise PdfSyntaxError("the JPEG 2000 image has an unknown progression")
            layers = min(layers, settings.layers)
            components, levels = range(first, min(last, count)), range(first_level, min(last_level, 33))
            places = self.order(progression, components, levels)
            if progression == 0:
                sequence = ((layer, place) for layer in range(layers) for place in places)
            elif progression == 1:
                groups = [[p for p in places if p[1] == r] for r in levels]
                sequence = ((layer, place) for group in groups if group for layer in range(layers) for place in group)
            else:
                sequence = ((layer, place) for place in places for layer in range(layers))
            for layer, (c, r, k) in sequence:
                resolution = self.resolutions[c][r]
                if layer < resolution.done.get(k, 0):
                    continue
                if self.position >= len(self.tile.data) and self.tile.headers is None:
                    return
                resolution.done[k] = layer + 1
                self.packet(resolution, k, layer, self.styles[c])

    def packet(self, resolution: _Resolution, k: int, layer: int, style: _Style) -> None:
        data = self.tile.data
        if data[self.position:self.position + 2] == b"\xff\x91":  # SOP
            self.position += 6
        apart = self.tile.headers
        bits = _HeaderBits(data, self.position) if apart is None else _HeaderBits(apart, self.header_position)
        found: list[tuple[_Block, list[tuple[list, int]]]] = []
        if bits.bit():
            precinct = resolution.precincts.get(k)
            if precinct is None:
                precinct = resolution.precincts[k] = _Precinct(
                    resolution, resolution.left + k % resolution.across, resolution.top + k // resolution.across, style)
            for band, across, down, inclusion, zeros, blocks, (left, top, w, h, x0, y0, x1, y1) in precinct.bands:
                self.image.spend(across * down)
                for i in range(across * down):
                    x, y = i % across, i // across
                    block = blocks.get(i)
                    if block is None:
                        if inclusion.read(bits, x, y, layer + 1) > layer:
                            continue
                        bx, by = max(left + x << w, x0), max(top + y << h, y0)
                        block = blocks[i] = _Block(bx - band.x0, by - band.y0, min(left + x + 1 << w, x1) - bx,
                                                   min(top + y + 1 << h, y1) - by)
                        planes = 0
                        while zeros.read(bits, x, y, planes + 1) > planes:
                            planes += 1
                            if planes > 80:
                                raise PdfSyntaxError("the JPEG 2000 image has a damaged packet")
                        block.planes = planes
                        band.blocks.append(block)
                    elif not bits.bit():
                        continue
                    found.append((block, self.lengths(bits, block, style.style)))
        end = bits.finish()
        source = data if apart is None else apart
        if source[end:end + 2] == b"\xff\x92":  # EPH
            end += 2
        if apart is None:
            self.position = end
        else:
            self.header_position = end
        for block, parts in found:
            for segment, size in parts:
                segment[1] += data[self.position:self.position + size]
                self.position += size

    @staticmethod
    def lengths(bits: _HeaderBits, block: _Block, style: int) -> list[tuple[list, int]]:
        """The segments a packet adds to a block, and how much data for each (B.10.6 and B.10.7)."""
        if not bits.bit():
            passes = 1
        elif not bits.bit():
            passes = 2
        else:
            passes = 3 + bits.bits(2)
            if passes == 6:
                passes += bits.bits(5)
                if passes == 37:
                    passes += bits.bits(7)
        while bits.bit():
            block.size_bits += 1
        out = []
        while passes:
            if not block.segments or block.segments[-1][0] == _room(block.passes - block.segments[-1][0], style):
                block.segments.append([0, bytearray()])
            segment = block.segments[-1]
            count = min(passes, _room(block.passes - segment[0], style) - segment[0])
            size = block.size_bits + count.bit_length() - 1
            if size > 32:
                raise PdfSyntaxError("the JPEG 2000 image has a damaged packet")
            segment[0] += count
            block.passes += count
            passes -= count
            out.append((segment, bits.bits(size)))
        return out

    # -- from code-blocks to samples

    def samples(self, c: int) -> tuple[int, int, int, int, list[list] | None]:
        """A component's part in this tile: its box, and its rows, or None if all are zero."""
        style = self.styles[c]
        steps = self.settings.own_steps.get(c, self.settings.steps)
        if steps is None:
            raise PdfSyntaxError("the JPEG 2000 image has no quantization")
        shift = self.settings.shifts.get(c, 0)
        rows: list[list] | None = None
        for resolution in self.resolutions[c]:
            bands = []
            for band in resolution.bands:
                exponent, mantissa = steps.step(band.number)
                step = 1.0
                if not style.reversible:
                    gain = (0, 1, 1, 2)[band.kind]
                    step = math.ldexp(1 + mantissa / 2048, self.image.components[c].bits + gain - exponent - 1)
                bands.append(_coefficients(band, steps.guard + exponent - 1 + shift, shift, style, step))
            if resolution.number == 0:
                rows = bands[0]
            else:
                rows = _join(rows, bands, resolution, style.reversible)
        last = self.resolutions[c][-1]
        return last.x0, last.y0, last.x1, last.y1, rows


def _room(before: int, style: int) -> int:
    """How many passes the segment has that begins after so many (table D.9)."""
    if style & 4:
        return 1
    if style & 1:
        return 10 if before == 0 else 2 if before % 3 == 1 else 1
    return 200


# -- code-blocks (annex D) -------------------------------------------------------------------

# Which neighbors of a coefficient are significant, as bits, and the sign of the first four.
_W, _E, _N, _S, _NW, _NE, _SW, _SE = (1 << _i for _i in range(8))
_SIGNS = 8  # shift
_SIGNIFICANT, _VISITED, _REFINED = 1 << 12, 1 << 13, 1 << 14
_ABOVE_ONLY = ~(_S | _SW | _SE | _S << _SIGNS)  # vertically causal contexts


def _zero_contexts(kind: int) -> bytes:
    """Table D.1, by neighbors."""
    out = bytearray()
    for i in range(256):
        h, v = (i & 1) + (i >> 1 & 1), (i >> 2 & 1) + (i >> 3 & 1)
        d = (i >> 4).bit_count()
        if kind == 3:
            if d >= 3:
                context = 8
            elif d == 2:
                context = 7 if h + v else 6
            elif d == 1:
                context = 3 + min(h + v, 2)
            else:
                context = min(h + v, 2)
        else:
            if kind == 1:
                h, v = v, h
            if h == 2:
                context = 8
            elif h == 1:
                context = 7 if v else 6 if d else 5
            elif v:
                context = 2 + v
            else:
                context = min(d, 2)
        out.append(context)
    return bytes(out)


_ZERO = [_zero_contexts(_kind) for _kind in range(4)]


def _sign_contexts() -> list[tuple[int, int]]:
    """Tables D.2 and D.3, by the bits of W, E, N and S and then their signs."""
    out = []
    for i in range(256):
        w, e, n, s = ((i >> j & 1) * (-1 if i >> j + 4 & 1 else 1) for j in range(4))
        h, v = min(1, max(-1, w + e)), min(1, max(-1, n + s))
        flip = int(h < 0 or h == 0 and v < 0)
        if flip:
            h, v = -h, -v
        out.append((12 + v if h else 9 + v, flip))
    return out


_SIGN = _sign_contexts()
_START = bytes([8] + [0] * 16 + [6, 92])  # table D.7: the states of the contexts


class _RawBits:
    """Bits that are not coded arithmetically (D.6)."""

    def __init__(self, data: bytes) -> None:
        self.data, self.position = data, 0
        self.byte = self.left = 0

    def bit(self) -> int:
        if self.left == 0:
            self.left = 7 if self.byte == 0xFF else 8
            if self.position >= len(self.data) + _MOST_PAST:
                raise PdfSyntaxError("the JPEG 2000 data is cut off")
            self.byte = self.data[self.position] if self.position < len(self.data) else 0xFF
            self.position += 1
        self.left -= 1
        return self.byte >> self.left & 1


def _decode_block(block: _Block, kind: int, planes: int, style: int) -> tuple[list[int], bytearray]:
    """The magnitudes of a block's coefficients, times 2 and with half of the last bit read added, and
    whether each is negative; rows have two more, for the neighbors outside."""
    width, height = block.width, block.height
    stride = width + 2
    flags = [0] * (stride * (height + 2))
    values = [0] * len(flags)
    negative = bytearray(len(flags))
    zero = _ZERO[kind]
    contexts = bytearray(_START)
    causal = bool(style & 8)
    plane = planes - 1
    kind_of_pass = 2
    number = 0

    def become(i: int, coded: bool) -> None:
        """A coefficient becomes significant: read its sign."""
        if coded:
            f = flags[i] & _ABOVE_ONLY if causal and (i // stride - 1) % 4 == 3 else flags[i]
            context, flip = _SIGN[f & 15 | f >> _SIGNS - 4 & 0xF0]
            minus = bit(contexts, context) ^ flip
        else:
            minus = raw.bit()
        negative[i] = minus
        values[i] = 3 << plane
        flags[i] |= _SIGNIFICANT
        flags[i - 1] |= _E | (minus << _SIGNS + 1)
        flags[i + 1] |= _W | (minus << _SIGNS)
        flags[i - stride] |= _S | (minus << _SIGNS + 3)
        flags[i + stride] |= _N | (minus << _SIGNS + 2)
        flags[i - stride - 1] |= _SE
        flags[i - stride + 1] |= _SW
        flags[i + stride - 1] |= _NE
        flags[i + stride + 1] |= _NW

    try:
        for count, data in block.segments:
            coded = not (style & 1 and number >= 10 and kind_of_pass < 2)
            if coded:
                bit = _mq.Decoder(bytes(data)).bit
            else:
                raw = _RawBits(bytes(data))
            for _ in range(count):
                if plane < 0:
                    return values, negative
                for top in range(0, height, 4):
                    start = (top + 1) * stride + 1
                    ends = min(top + 4, height)
                    deep = (ends - top) * stride
                    for first in range(start, start + width):
                        if kind_of_pass == 2 and deep == 4 * stride and not (
                                flags[first] or flags[first + stride] or flags[first + 2 * stride]
                                or (flags[first + 3 * stride] & _ABOVE_ONLY if causal else flags[first + 3 * stride])):
                            if not bit(contexts, 17):
                                continue
                            i = first + stride * (bit(contexts, 18) << 1 | bit(contexts, 18))
                            become(i, True)
                            i += stride
                        else:
                            i = first
                        while i < first + deep:
                            f = flags[i]
                            if causal and i >= first + 3 * stride:
                                f &= _ABOVE_ONLY
                            if kind_of_pass == 0:
                                if f & 0xFF and not f & _SIGNIFICANT:
                                    flags[i] |= _VISITED
                                    if bit(contexts, zero[f & 0xFF]) if coded else raw.bit():
                                        become(i, coded)
                            elif kind_of_pass == 1:
                                if f & (_SIGNIFICANT | _VISITED) == _SIGNIFICANT:
                                    one = (bit(contexts, 16 if f & _REFINED else 15 if f & 0xFF else 14) if coded
                                           else raw.bit())
                                    values[i] += 1 << plane if one else -(1 << plane)
                                    flags[i] |= _REFINED
                            elif not f & (_SIGNIFICANT | _VISITED) and bit(contexts, zero[f & 0xFF]):
                                become(i, True)
                            i += stride
                number += 1
                kind_of_pass += 1
                if kind_of_pass == 3:
                    if style & 32:  # a mark, to find errors by
                        for _i in range(4):
                            bit(contexts, 18)
                    kind_of_pass = 0
                    plane -= 1
                    flags = [f & ~_VISITED for f in flags]
                if style & 2:
                    contexts[:] = _START
    except PdfSyntaxError:
        pass  # the data ended early: what there is counts
    return values, negative


def _coefficients(band: _Band, planes: int, shift: int, style: _Style, step: float) -> list[list] | None:
    """The coefficients of a band; None if all are zero."""
    if not any(block.passes for block in band.blocks):
        return None
    width = band.x1 - band.x0
    rows: list[list] = [[0 if style.reversible else 0.0] * width for _ in range(band.y1 - band.y0)]
    for block in band.blocks:
        count = planes - block.planes
        if count > _MAX_PLANES:
            raise PdfUnsupportedError("JPEG 2000 images with so many bits are not supported")
        if count <= 0:
            continue
        values, negative = _decode_block(block, band.kind, count, style.style)
        stride = block.width + 2
        for y in range(block.height):
            at = (y + 1) * stride + 1
            line = values[at:at + block.width]
            if not any(line):
                continue
            if shift:  # H.1: what is of interest has been moved above the rest
                line = [v >> shift if v >> 1 + shift else v for v in line]
            signs = negative[at:at + block.width]
            if style.reversible:
                line = [-(v >> 1) if s else v >> 1 for v, s in zip(line, signs)]
            else:
                line = [-(v * step) if s else v * step for v, s in zip(line, signs)]  # type: ignore[misc]
            rows[block.y + y][block.x:block.x + block.width] = line
    return rows


# -- wavelets (annex F) ----------------------------------------------------------------------

_LIFTS = (0.443506852043971, 0.882911075530934, -0.052980118572961, -1.586134342059924)
_SCALE = 1.230174104914001


def _join(low: list[list] | None, bands: list[list[list] | None], r: _Resolution, reversible: bool) -> list[list] | None:
    """The next resolution of the last one and the three bands that add detail to it."""
    if low is None and not any(bands):
        return None
    width, height = r.x1 - r.x0, r.y1 - r.y0
    if width <= 0 or height <= 0:
        return None
    zero = 0 if reversible else 0.0
    even_w, even_h = (r.x1 + 1 >> 1) - (r.x0 + 1 >> 1), (r.y1 + 1 >> 1) - (r.y0 + 1 >> 1)

    def full(rows: list[list] | None, w: int, h: int) -> list[list]:
        return rows if rows is not None else [[zero] * w for _ in range(h)]

    hl, lh, hh = bands
    # across: turned, so that the lines are columns
    upper = _lift(_turn(full(low, even_w, even_h), even_w), _turn(full(hl, width - even_w, even_h), width - even_w),
                  r.x0 & 1, reversible)
    lower = _lift(_turn(full(lh, even_w, height - even_h), even_w),
                  _turn(full(hh, width - even_w, height - even_h), width - even_w), r.x0 & 1, reversible)
    return _lift(_turn(upper, even_h), _turn(lower, height - even_h), r.y0 & 1, reversible)


def _turn(rows: list[list], count: int) -> list[list]:
    """Columns as rows; ``count`` is how many, in case there are no rows."""
    return [list(column) for column in zip(*rows)] if rows else [[] for _ in range(count)]


def _lift(low: list[list], high: list[list], odd: int, reversible: bool) -> list[list]:
    """The lines whose even ones are from ``low`` and the others from ``high``; ``odd``: the first is odd."""
    count = len(low) + len(high)
    if count == 1:  # F.3.6
        if not odd:
            return low
        return [[v >> 1 for v in high[0]] if reversible else [v * 0.5 for v in high[0]]]
    lines: list[list] = [[]] * count
    lines[odd::2], lines[1 - odd::2] = low, high

    def around(i: int) -> tuple[list, list]:
        return lines[i - 1] if i else lines[1], lines[i + 1] if i + 1 < count else lines[count - 2]

    if reversible:
        for i in range(odd, count, 2):
            a, b = around(i)
            lines[i] = [v - (p + q + 2 >> 2) for v, p, q in zip(lines[i], a, b)]
        for i in range(1 - odd, count, 2):
            a, b = around(i)
            lines[i] = [v + (p + q >> 1) for v, p, q in zip(lines[i], a, b)]
        return lines
    unscale = 1 / _SCALE
    for i in range(count):
        k = unscale if (i ^ odd) & 1 else _SCALE
        lines[i] = [v * k for v in lines[i]]
    for number, k in enumerate(_LIFTS):
        for i in range(odd if number % 2 == 0 else 1 - odd, count, 2):
            a, b = around(i)
            lines[i] = [v - k * (p + q) for v, p, q in zip(lines[i], a, b)]
    return lines


# -- the image -------------------------------------------------------------------------------

class _Image:
    """The codestream (annex A)."""

    def __init__(self, data: bytes) -> None:
        self.data = data
        self.steps = 0
        if data[:4] != b"\xff\x4f\xff\x51":
            raise PdfSyntaxError("not a JPEG 2000 image")
        size = _number(data, 4, 2)
        header = data[6:4 + size]
        (self.x1, self.y1, self.x0, self.y0, self.tile_w, self.tile_h, self.tile_x, self.tile_y) = (
            _number(header, 2 + 4 * i, 4) for i in range(8))
        count = _number(header, 34, 2)
        if not (self.x0 < self.x1 and self.y0 < self.y1 and self.tile_w and self.tile_h and count
                and self.tile_x <= self.x0 < self.tile_x + self.tile_w
                and self.tile_y <= self.y0 < self.tile_y + self.tile_h):
            raise PdfSyntaxError("the JPEG 2000 image has a bad size")
        self.components = []
        for i in range(count):
            bits, dx, dy = (_number(header, 36 + 3 * i + j, 1) for j in range(3))
            if dx == 0 or dy == 0:
                raise PdfSyntaxError("the JPEG 2000 image has a bad size")
            self.components.append(_Component((bits & 127) + 1, dx, dy))
        first = self.components[0]
        self.even = all((c.dx, c.dy) == (first.dx, first.dy) for c in self.components)
        if self.even:
            self.width = _up(self.x1, first.dx) - _up(self.x0, first.dx)
            self.height = _up(self.y1, first.dy) - _up(self.y0, first.dy)
        else:
            self.width, self.height = self.x1 - self.x0, self.y1 - self.y0
        if self.width <= 0 or self.height <= 0:
            raise PdfSyntaxError("the JPEG 2000 image has a bad size")
        self.start = 4 + size

    def spend(self, steps: int) -> None:
        """Count work, so that a small file cannot ask for hours of it."""
        self.steps += steps
        if self.steps > _FREE_STEPS + _STEPS_A_BYTE * len(self.data):
            raise PdfSyntaxError("the JPEG 2000 image has too many parts")

    def check(self) -> None:
        if max(c.bits for c in self.components) > 16:
            raise PdfUnsupportedError("JPEG 2000 images with more than 16 bits a sample are not supported")
        samples = self.width * self.height * len(self.components)
        if samples > _MAX_SAMPLES or samples > _FREE_SAMPLES + _SAMPLES_A_BYTE * len(self.data):
            raise PdfSyntaxError("the JPEG 2000 image has too little data for its size")

    def tiles(self) -> dict[int, _Tile]:
        """The data and settings of each tile."""
        data = self.data
        count = len(self.components)
        across, down = _up(self.x1 - self.tile_x, self.tile_w), _up(self.y1 - self.tile_y, self.tile_h)
        main = _Settings()
        tiles: dict[int, _Tile] = {}
        packed: dict[int, bytes] = {}  # packet headers in the main header, for the tile-parts in turn
        apart: list[bytes] | None = None
        at = self.start
        while at + 4 <= len(data):
            marker, size = _number(data, at, 2), _number(data, at + 2, 2)
            if marker == 0xFFD9:
                break
            body = data[at + 4:at + 2 + size]
            if marker >> 8 != 0xFF or size < 2:
                break  # damaged: what there is counts
            if marker != 0xFF90:
                if marker == 0xFF60 and body:  # PPM
                    packed[body[0]] = body[1:]
                else:
                    main.read(marker & 0xFF, body, count)
                at += 2 + size
                continue
            if len(body) < 8:
                break
            if apart is None:
                apart = _split(packed) if packed else []
            index, length = _number(body, 0, 2), _number(body, 2, 4)
            if index >= across * down:
                raise PdfSyntaxError("the JPEG 2000 image has a tile outside of it")
            end = min(at + length, len(data)) if length else len(data)
            at += 2 + size
            tile = tiles.get(index)
            if tile is None:
                tile = tiles[index] = _Tile(main.copy())
                tile.settings.changes = []
            if packed:
                tile.headers = (tile.headers or bytearray()) + (apart.pop(0) if apart else b"")
            own: dict[int, bytes] = {}
            while at + 2 <= end and data[at:at + 2] != b"\xff\x93":  # SOD
                size = _number(data, at + 2, 2)
                body = data[at + 4:at + 2 + size]
                if data[at] != 0xFF or size < 2:
                    raise PdfSyntaxError("the JPEG 2000 image has a damaged tile")
                if data[at + 1] == 0x61 and body:  # PPT
                    own[body[0]] = body[1:]
                else:
                    tile.settings.read(data[at + 1], body, count)
                at += 2 + size
            if own:
                tile.headers = (tile.headers or bytearray()) + b"".join(own[i] for i in sorted(own))
            tile.data += data[at + 2:end]
            at = max(end, at)
        for tile in tiles.values():
            tile.settings.changes = tile.settings.changes or main.changes
        return tiles

    def decode(self) -> list[list[list[int]]]:
        """The samples of each component, as rows; from 0 up, also those that are signed."""
        self.check()
        lefts = [_up(self.x0, c.dx) for c in self.components]
        tops = [_up(self.y0, c.dy) for c in self.components]
        planes = [[[0] * (_up(self.x1, c.dx) - left) for _ in range(_up(self.y1, c.dy) - top)]
                  for c, left, top in zip(self.components, lefts, tops)]
        across = _up(self.x1 - self.tile_x, self.tile_w)
        for index, tile in sorted(self.tiles().items()):
            column, row = index % across, index // across
            box = (max(self.tile_x + column * self.tile_w, self.x0), max(self.tile_y + row * self.tile_h, self.y0),
                   min(self.tile_x + (column + 1) * self.tile_w, self.x1),
                   min(self.tile_y + (row + 1) * self.tile_h, self.y1))
            decoder = _TileDecoder(self, tile, box)
            try:
                decoder.packets()
            except PdfSyntaxError:
                pass  # damaged: what came before counts
            found = [decoder.samples(c) for c in range(len(self.components))]
            parts = [part[4] for part in found]
            if tile.settings.mix and len(parts) >= 3 and any(part is not None for part in parts[:3]):
                parts[:3] = _unmix(found[:3], decoder.styles[0].reversible)
            for c, component in enumerate(self.components):
                x0, y0, x1, y1, _ = found[c]
                half, most = 1 << component.bits - 1, (1 << component.bits) - 1
                rows = parts[c]
                for y in range(y1 - y0):
                    if rows is None:
                        line = [half] * (x1 - x0)
                    elif decoder.styles[c].reversible:
                        line = [min(max(v + half, 0), most) for v in rows[y]]
                    else:
                        line = [min(max(math.floor(v + 0.5) + half, 0), most) for v in rows[y]]
                    planes[c][y0 - tops[c] + y][x0 - lefts[c]:x1 - lefts[c]] = line
        if not self.even:
            for c, component in enumerate(self.components):
                rows = planes[c]
                xs = [min(max(x // component.dx - lefts[c], 0), len(rows[0]) - 1) if rows and rows[0] else 0
                      for x in range(self.x0, self.x1)]
                if not rows or not rows[0]:
                    raise PdfSyntaxError("the JPEG 2000 image has a component without samples")
                spread = [[row[x] for x in xs] for row in rows]
                planes[c] = [spread[min(max(y // component.dy - tops[c], 0), len(rows) - 1)]
                             for y in range(self.y0, self.y1)]
        return planes


def _split(packed: dict[int, bytes]) -> list[bytes]:
    """The packet headers for each tile-part (A.7.4)."""
    data = b"".join(packed[i] for i in sorted(packed))
    out, at = [], 0
    while at + 4 <= len(data):
        size = _number(data, at, 4)
        out.append(data[at + 4:at + 4 + size])
        at += 4 + size
    return out


def _unmix(found: list[tuple[int, int, int, int, list[list] | None]], reversible: bool) -> list[list[list]]:
    """Red, green and blue from a luma and two differences (annex G)."""
    if len({part[:4] for part in found}) > 1:
        raise PdfSyntaxError("the JPEG 2000 image mixes components of other sizes")
    x0, y0, x1, y1, _ = found[0]
    zero = 0 if reversible else 0.0
    first, second, third = (rows if rows is not None else [[zero] * (x1 - x0)] * (y1 - y0) for *_, rows in found)
    red, green, blue = [], [], []
    for a, b, c in zip(first, second, third):
        if reversible:
            g = [y - (u + v >> 2) for y, u, v in zip(a, b, c)]
            red.append([v + w for v, w in zip(c, g)])
            blue.append([u + w for u, w in zip(b, g)])
        else:
            g = [y - 0.344136 * u - 0.714136 * v for y, u, v in zip(a, b, c)]
            red.append([y + 1.402 * v for y, v in zip(a, c)])
            blue.append([y + 1.772 * u for y, u in zip(a, b)])
        green.append(g)
    return [red, green, blue]


# -- JP2 files (annex I) ---------------------------------------------------------------------

class _File:
    """A codestream, and what the boxes around it say about its colors."""

    def __init__(self, data: bytes) -> None:
        self.palette: tuple[list[int], list[list[int]]] | None = None  # bits of the columns, and entries
        self.map: list[tuple[int, int, int]] = []
        self.channels: list[tuple[int, int, int]] = []
        self.ycc = False
        stream = None
        if data[:2] == b"\xff\x4f":
            stream = data
        else:
            for kind, body in _boxes(data):
                if kind == b"jp2c" and stream is None:
                    stream = body
                elif kind == b"jp2h":
                    self.header(body)
        if stream is None:
            raise PdfSyntaxError("not a JPEG 2000 image")
        self.image = _Image(stream)
        bits = [c.bits for c in self.image.components]
        if self.palette is not None:
            columns = self.palette[0]
            self.map = self.map or [(0, 1, i) for i in range(len(columns))]
            if any(c >= len(bits) or kind == 1 and p >= len(columns) for c, kind, p in self.map):
                raise PdfSyntaxError("the JPEG 2000 image has a bad palette")
            bits = [columns[p] if kind == 1 else bits[c] for c, kind, p in self.map]
        # the channels of colors, in order; those of opacity are left out
        colors = sorted((place, i) for i, kind, place in self.channels if kind == 0 and i < len(bits))
        self.colors = [i for _, i in colors] or list(range(len(bits)))
        self.bits = [bits[i] for i in self.colors]
        self.depth = 8 if max(self.bits) <= 8 else 16

    def header(self, data: bytes) -> None:
        colored = False
        for kind, body in _boxes(data):
            if kind == b"colr" and not colored and len(body) >= 3:
                if body[0] == 1:
                    self.ycc = _number(body, 3, 4) == 18
                colored = body[0] in (1, 2)
            elif kind == b"pclr" and self.palette is None:
                entries, columns = _number(body, 0, 2), _number(body, 2, 1)
                bits = [(b & 127) + 1 for b in body[3:3 + columns]]
                if not 0 < entries <= 1024 or not bits or max(bits) > 16:
                    raise PdfSyntaxError("the JPEG 2000 image has a bad palette")
                at = 3 + columns
                table = []
                for _ in range(entries):
                    row = []
                    for b in bits:
                        size = (b + 7) // 8
                        row.append(min(_number(body, at, size), (1 << b) - 1))
                        at += size
                    table.append(row)
                self.palette = bits, table
            elif kind == b"cmap":
                self.map = [(_number(body, i, 2), body[i + 2], body[i + 3]) for i in range(0, len(body) - 3, 4)]
            elif kind == b"cdef":
                self.channels = [(_number(body, i, 2), _number(body, i + 2, 2), _number(body, i + 4, 2))
                                 for i in range(2, len(body) - 5, 6)]


def _boxes(data: bytes) -> list[tuple[bytes, bytes]]:
    out = []
    at = 0
    while at + 8 <= len(data):
        size, start = _number(data, at, 4), at + 8
        if size == 1 and at + 16 <= len(data):
            size, start = _number(data, at + 8, 8), at + 16
        end = len(data) if size == 0 else at + size
        if end < start:
            break
        out.append((data[at + 4:at + 8], data[start:end]))
        at = end
    return out


def size(data: bytes) -> tuple[int, int, int, int, bool]:
    """The width and height, the number of color components, the bits of each once decoded, and
    whether they are as in the file, not scaled."""
    file = _File(data)
    return (file.image.width, file.image.height, len(file.colors), file.depth,
            all(bits == file.depth for bits in file.bits))


def decode(data: bytes, max_size: int) -> bytes:
    """The samples of the colors, 8 bits each, or 16 if any has more than 8; the components of a pixel
    together. Samples of other depths are scaled to these."""
    file = _File(data)
    image = file.image
    if image.width * image.height * len(file.colors) * (file.depth // 8) > max_size:
        raise PdfSyntaxError(f"the decoded data is larger than {max_size} bytes")
    planes = image.decode()
    if file.palette is not None:
        table = file.palette[1]
        columns = [[row[i] for row in table] for i in range(len(file.palette[0]))]
        last = len(table) - 1
        planes = [[[columns[p][min(v, last)] for v in row] for row in planes[c]] if kind == 1 else planes[c]
                  for c, kind, p in file.map]
    most = (1 << file.depth) - 1
    out = []
    for i, bits in zip(file.colors, file.bits):
        rows = planes[i]
        if bits != file.depth:
            top = (1 << bits) - 1
            scaled = [(v * most + top // 2) // top for v in range(top + 1)]
            rows = [[scaled[v] for v in row] for row in rows]
        out.append(rows)
    if file.ycc and len(out) == 3:
        out = _from_ycc(out, most)
    count = len(out)
    lines = []
    for y in range(image.height):
        line = [0] * (image.width * count)
        for i, rows in enumerate(out):
            line[i::count] = rows[y]
        lines.append(bytes(line) if most == 255 else b"".join([v.to_bytes(2, "big") for v in line]))
    return b"".join(lines)


def _from_ycc(planes: list[list[list[int]]], most: int) -> list[list[list[int]]]:
    """sYCC as sRGB."""
    half = (most + 1) // 2

    def clip(v: float) -> int:
        return min(max(math.floor(v + 0.5), 0), most)

    red, green, blue = [], [], []
    for a, b, c in zip(*planes):
        red.append([clip(y + 1.402 * (v - half)) for y, v in zip(a, c)])
        green.append([clip(y - 0.344136 * (u - half) - 0.714136 * (v - half)) for y, u, v in zip(a, b, c)])
        blue.append([clip(y + 1.772 * (u - half)) for y, u in zip(a, b)])
    return [red, green, blue]
