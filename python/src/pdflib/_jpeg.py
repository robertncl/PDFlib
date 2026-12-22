"""Decoding of JPEG images (ITU-T T.81), for the DCTDecode filter (7.4.8).

Baseline, extended sequential and progressive images with Huffman coding and 8
bits a sample. The arithmetic is all in integers, so every language gives the
same pixels. Damage inside the image data ends the decoding at the next restart
marker, or for the scan; what was not decoded is gray.
"""

from __future__ import annotations

from array import array

from .errors import PdfSyntaxError, PdfUnsupportedError

__all__: list[str] = []

# The place in a block of each coefficient in zigzag order (T.81, figure 5).
_ZIGZAG = (0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21,
           28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61,
           54, 47, 55, 62, 63)
_MAX_SCANS = 100
_MAX_REFINEMENTS = 30  # of each block
_PIXELS_PER_BYTE = 1024  # twice what a byte of data can hold: a bit for each 64 of them
_PADDING = bytes(600)  # more than the data of a block


class _Component:
    def __init__(self, number: int, h: int, v: int, table: int) -> None:
        self.number, self.h, self.v, self.table = number, h, v, table
        self.quantization: list[int] | None = None
        self.width = self.height = 0  # samples
        self.across = self.down = 0  # blocks that hold samples
        self.stride = self.rows = 0  # blocks, with those that fill the last MCUs
        self.plane = bytearray()
        self.coefficients = array("h")  # of a progressive image
        self.dc = 0  # the last DC coefficient
        self.refinements = 0  # scans that refine it
        self.dc_table: list[int] = []
        self.ac_table: list[int] = []


class _Frame:
    def __init__(self, data: bytes, position: int, end: int, progressive: bool) -> None:
        if end - position < 6:
            raise PdfSyntaxError("the JPEG frame header is too short")
        if data[position] != 8:
            raise PdfUnsupportedError(f"{data[position]}-bit JPEG images are not supported")
        self.progressive = progressive
        self.height = data[position + 1] << 8 | data[position + 2]
        self.width = data[position + 3] << 8 | data[position + 4]
        count = data[position + 5]
        if self.width == 0 or self.height == 0:
            raise PdfUnsupportedError("a JPEG image without its size in the frame header is not supported")
        if not 1 <= count <= 4 or end - position < 6 + 3 * count:
            raise PdfSyntaxError("the JPEG frame header is damaged")
        self.components = []
        for i in range(position + 6, position + 6 + 3 * count, 3):
            h, v = data[i + 1] >> 4, data[i + 1] & 15
            if not 1 <= h <= 4 or not 1 <= v <= 4 or data[i + 2] > 3:
                raise PdfSyntaxError("the JPEG frame header is damaged")
            self.components.append(_Component(data[i], h, v, data[i + 2]))
        self.h = max(c.h for c in self.components)
        self.v = max(c.v for c in self.components)
        self.across = -(-self.width // (8 * self.h))  # MCUs
        self.down = -(-self.height // (8 * self.v))
        for c in self.components:
            c.width, c.height = -(-self.width * c.h // self.h), -(-self.height * c.v // self.v)
            c.across, c.down = -(-c.width // 8), -(-c.height // 8)
            c.stride, c.rows = self.across * c.h, self.down * c.v

    def allocate(self) -> None:
        for c in self.components:
            c.plane = bytearray(b"\x80") * (64 * c.stride * c.rows)
            if self.progressive:
                c.coefficients = array("h", bytes(128 * c.stride * c.rows))


def _segments(data: bytes):
    """The marker segments: (marker, start, end), the start and end of what follows its length."""
    if data[:2] != b"\xff\xd8":
        raise PdfSyntaxError("not a JPEG image")
    position = 2
    while True:
        position = data.find(b"\xff", position)
        if position < 0 or position + 1 >= len(data):
            return
        marker = data[position + 1]
        if marker == 0xFF:  # fill
            position += 1
            continue
        position += 2
        if marker == 0xD9:  # end of image
            return
        if marker == 0 or marker == 1 or 0xD0 <= marker <= 0xD8:
            continue  # stuffing after damage or an image's data, or a marker without a length
        if position + 2 > len(data):
            return
        end = position + (data[position] << 8 | data[position + 1])
        if end < position + 2 or end > len(data):
            raise PdfSyntaxError("a JPEG segment is cut off")
        yield marker, position + 2, end
        position = end


def _frame(data: bytes, marker: int, start: int, end: int) -> _Frame | None:
    """The frame if the marker starts one."""
    if not 0xC0 <= marker <= 0xCF or marker in (0xC4, 0xC8, 0xCC):
        return None
    if marker > 0xC2:
        raise PdfUnsupportedError("lossless, hierarchical and arithmetic-coded JPEG images are not supported")
    return _Frame(data, start, end, marker == 0xC2)


def size(data: bytes) -> tuple[int, int, int]:
    """The width, height and number of components."""
    for marker, start, end in _segments(data):
        frame = _frame(data, marker, start, end)
        if frame is not None:
            return frame.width, frame.height, len(frame.components)
    raise PdfSyntaxError("the JPEG image has no frame header")


def decode(data: bytes, color_transform: int | None, max_size: int) -> bytes:
    """The samples: 8 bits each, the components of a pixel together. ``color_transform``
    is the ColorTransform of the filter's parameters, None if not given."""
    quantization: dict[int, list[int]] = {}
    huffman: dict[int, tuple[int, int]] = {}  # where each table is: built when used
    built: dict[tuple[int, int], list[int]] = {}
    adobe: int | None = None
    jfif = False
    frame: _Frame | None = None
    interval = scans = 0
    for marker, start, end in _segments(data):
        if marker == 0xDB:
            while start < end:
                wide = data[start] >> 4
                last = start + (129 if wide else 65)
                if last > end:
                    raise PdfSyntaxError("a JPEG quantization table is cut off")
                quantization[data[start] & 15] = (
                    [data[i] << 8 | data[i + 1] for i in range(start + 1, last, 2)] if wide
                    else list(data[start + 1:last]))
                start = last
        elif marker == 0xC4:
            while start < end:
                last = start + 17 + sum(data[start + 1:start + 17])
                if last > end:
                    raise PdfSyntaxError("a JPEG Huffman table is cut off")
                huffman[data[start]] = (start + 1, last)
                start = last
        elif marker == 0xDD:
            if end - start >= 2:
                interval = data[start] << 8 | data[start + 1]
        elif marker == 0xEE:
            if end - start >= 12 and data[start:start + 5] == b"Adobe":
                adobe = data[start + 11]
        elif marker == 0xE0:
            jfif = jfif or data[start:start + 5] == b"JFIF\0"
        elif marker == 0xDA:
            if frame is None:
                raise PdfSyntaxError("the JPEG image has no frame header")
            scans += 1
            if scans > _MAX_SCANS:
                raise PdfSyntaxError("the JPEG image has too many scans")
            _scan(frame, data, start, end, quantization, huffman, built, interval)
        else:
            found = _frame(data, marker, start, end)
            if found is not None:
                if frame is not None:
                    raise PdfSyntaxError("the JPEG image has two frames")
                frame = found
                if frame.width * frame.height * len(frame.components) > max_size:
                    raise PdfSyntaxError(f"the decoded data is larger than {max_size} bytes")
                if frame.width * frame.height > _PIXELS_PER_BYTE * len(data) + (1 << 20):
                    raise PdfSyntaxError("the JPEG image has too little data for its size")
                frame.allocate()
    if frame is None or scans == 0:
        raise PdfSyntaxError("the JPEG image has no data")
    if frame.progressive:
        for c in frame.components:
            _reconstruct(c)
    return _pixels(frame, adobe, jfif, color_transform)


def _huffman(data: bytes, start: int, end: int) -> list[int]:
    """For each 16 bits, the length and value of the code they start with: length << 8 | value, or 0."""
    out: list[int] = []
    value = start + 16
    for length in range(1, 17):
        for _ in range(data[start + length - 1]):
            out += [length << 8 | data[value]] * (1 << 16 - length)
            value += 1
        if len(out) > 65536:
            raise PdfSyntaxError("a JPEG Huffman table has too many codes")
    return out + [0] * (65536 - len(out))


def _scan(frame: _Frame, data: bytes, start: int, end: int, quantization: dict[int, list[int]],
          huffman: dict[int, tuple[int, int]], built: dict[tuple[int, int], list[int]], interval: int) -> None:
    count = data[start] if start < end else 0
    if not 1 <= count <= 4 or end - start < 4 + 2 * count:
        raise PdfSyntaxError("a JPEG scan header is damaged")
    first, last, approximation = data[start + 1 + 2 * count:start + 4 + 2 * count]
    high, low = approximation >> 4, approximation & 15
    if not frame.progressive:
        first, last, high, low = 0, 63, 0, 0
    elif first > last or last > 63 or low > 13 or first == 0 and last != 0 or first > 0 and count > 1:
        raise PdfSyntaxError("a JPEG scan header is damaged")
    components = []
    for i in range(start + 1, start + 1 + 2 * count, 2):
        c = next((c for c in frame.components if c.number == data[i]), None)
        if c is None or c in components:
            raise PdfSyntaxError("a JPEG scan has an unknown component")
        if c.quantization is None:
            c.quantization = quantization.get(c.table)
            if c.quantization is None:
                raise PdfSyntaxError("a JPEG quantization table is missing")
        for ac, key in enumerate((data[i + 1] >> 4, 16 | data[i + 1] & 15)):
            if first > 0 and not ac or last == 0 and ac or first == 0 and high > 0:
                continue  # not used by this scan
            place = huffman.get(key)
            if place is None:
                raise PdfSyntaxError("a JPEG Huffman table is missing")
            if place not in built:
                built[place] = _huffman(data, *place)
            if ac:
                c.ac_table = built[place]
            else:
                c.dc_table = built[place]
        components.append(c)

    # The blocks of an MCU: component, and where it is from the MCU's first block.
    if count == 1:  # not interleaved: an MCU is a block, and there are none just to fill MCUs
        across, down = components[0].across, components[0].down
        layout = [(components[0], 1, 1, 0, 0)]
    else:
        across, down = frame.across, frame.down
        layout = [(c, c.h, c.v, x, y) for c in components for y in range(c.v) for x in range(c.h)]
    total = across * down
    refined = first > 0 and high > 0
    if refined:
        components[0].refinements += 1
        if components[0].refinements > _MAX_REFINEMENTS:
            raise PdfSyntaxError("the JPEG image has too many scans")
    mcu = 0
    for segment in _intervals(data, end):
        stop = min(total, mcu + interval) if interval else total
        if refined:
            _refine(components[0], segment, mcu, stop, first, last, low)
        elif first > 0:
            _progress(components[0], segment, mcu, stop, first, last, low)
        elif frame.progressive:
            _dc(layout, segment, mcu, stop, across, high, low)
        else:
            _sequential(layout, segment, mcu, stop, across)
        mcu = stop
        if mcu >= total:
            break


def _intervals(data: bytes, position: int):
    """The data between restart markers, up to another marker, without stuffing."""
    start = position
    while True:
        at = data.find(b"\xff", position)
        if at < 0 or at + 1 >= len(data):
            yield data[start:].replace(b"\xff\0", b"\xff")
            return
        after = data[at + 1]
        if after == 0:
            position = at + 2
        elif after == 0xFF:
            position = at + 1
        else:
            yield data[start:at].replace(b"\xff\0", b"\xff")
            if not 0xD0 <= after <= 0xD7:
                return
            start = position = at + 2


# In the functions below, ``bits`` holds the next ``left`` bits of the data (and older ones above
# them), which are kept at 32 or more: enough for a code and the number after it. Past the end there
# are zeros. A block that ends past the end, or a code that does not exist, ends the interval.

def _sequential(layout, segment: bytes, mcu: int, stop: int, across: int) -> None:
    from_bytes = int.from_bytes
    total = 8 * len(segment)
    segment += _PADDING
    bits = left = position = 0
    zigzag = _ZIGZAG
    for c, *_ in layout:
        c.dc = 0
    while mcu < stop:
        row, column = divmod(mcu, across)
        mcu += 1
        for c, h, v, x, y in layout:
            quantization = c.quantization
            block = [0] * 64
            if left < 32:
                bits = (bits & 0xFFFFFFFF) << 48 | from_bytes(segment[position:position + 6], "big")
                left += 48
                position += 6
            code = c.dc_table[bits >> left - 16 & 0xFFFF]
            size = code & 255
            if code == 0 or size > 15:
                return
            left -= (code >> 8) + size
            if size:
                value = bits >> left & (1 << size) - 1
                if not value >> size - 1:
                    value -= (1 << size) - 1
                c.dc = (c.dc + value + 32768 & 65535) - 32768
            block[0] = c.dc * quantization[0]
            table = c.ac_table
            k = 1
            while k < 64:
                if left < 32:
                    bits = (bits & 0xFFFFFFFF) << 48 | from_bytes(segment[position:position + 6], "big")
                    left += 48
                    position += 6
                code = table[bits >> left - 16 & 0xFFFF]
                if code == 0:
                    return
                size = code & 15
                left -= (code >> 8) + size
                if size:
                    k += code >> 4 & 15
                    if k > 63:
                        return
                    value = bits >> left & (1 << size) - 1
                    if not value >> size - 1:
                        value -= (1 << size) - 1
                    block[zigzag[k]] = value * quantization[k]
                    k += 1
                elif code & 0xF0 == 0xF0:
                    k += 16
                else:
                    break
            if 8 * position - left > total:
                return
            _inverse(block, c.plane, ((row * v + y) * 64 * c.stride) + (column * h + x) * 8, 8 * c.stride)


def _dc(layout, segment: bytes, mcu: int, stop: int, across: int, high: int, low: int) -> None:
    total = 8 * len(segment)
    segment += _PADDING
    bits = left = position = 0
    for c, *_ in layout:
        c.dc = 0
    while mcu < stop:
        row, column = divmod(mcu, across)
        mcu += 1
        for c, h, v, x, y in layout:
            if left < 32:
                bits = (bits & 0xFFFFFFFF) << 48 | int.from_bytes(segment[position:position + 6], "big")
                left += 48
                position += 6
            at = ((row * v + y) * c.stride + column * h + x) * 64
            if high:  # one more bit
                left -= 1
                if 8 * position - left > total:
                    return
                if bits >> left & 1:
                    c.coefficients[at] |= 1 << low
                continue
            code = c.dc_table[bits >> left - 16 & 0xFFFF]
            size = code & 255
            if code == 0 or size > 15:
                return
            left -= (code >> 8) + size
            if 8 * position - left > total:
                return
            if size:
                value = bits >> left & (1 << size) - 1
                if not value >> size - 1:
                    value -= (1 << size) - 1
                c.dc = (c.dc + value + 32768 & 65535) - 32768
            c.coefficients[at] = ((c.dc << low) + 32768 & 65535) - 32768


def _progress(c: _Component, segment: bytes, block: int, stop: int, first: int, last: int, low: int) -> None:
    """The first scan of some AC coefficients (T.81, G.1.2.2)."""
    total = 8 * len(segment)
    segment += _PADDING
    bits = left = position = 0
    coefficients, table, zigzag = c.coefficients, c.ac_table, _ZIGZAG
    while block < stop:
        at = (block // c.across * c.stride + block % c.across) * 64
        k = first
        run = 1  # blocks done after this
        while k <= last:
            if left < 32:
                bits = (bits & 0xFFFFFFFF) << 48 | int.from_bytes(segment[position:position + 6], "big")
                left += 48
                position += 6
            code = table[bits >> left - 16 & 0xFFFF]
            if code == 0:
                return
            left -= code >> 8
            size, zeros = code & 15, code >> 4 & 15
            left -= size
            if size:
                k += zeros
                if k > last:
                    return
                value = bits >> left & (1 << size) - 1
                if not value >> size - 1:
                    value -= (1 << size) - 1
                coefficients[at + zigzag[k]] = ((value << low) + 32768 & 65535) - 32768
                k += 1
            elif zeros == 15:
                k += 16
            else:  # the end of this block, and of so many more
                left -= zeros
                run = (1 << zeros) + (bits >> left & (1 << zeros) - 1)
                break
        if 8 * position - left > total:
            return
        block += run


def _refine(c: _Component, segment: bytes, block: int, stop: int, first: int, last: int, low: int) -> None:
    """One more bit of some AC coefficients (T.81, G.1.2.3)."""
    total = 8 * len(segment)
    segment += _PADDING
    bits = left = position = 0
    coefficients, table, zigzag = c.coefficients, c.ac_table, _ZIGZAG
    one = 1 << low
    run = 0  # blocks, with this one, that have no new coefficients
    while block < stop:
        at = (block // c.across * c.stride + block % c.across) * 64
        block += 1
        k = first
        while k <= last:
            zeros, value = 64, 0  # how many zeros to pass, and what to put in the next
            if run == 0:
                if left < 32:
                    bits = (bits & 0xFFFFFFFF) << 48 | int.from_bytes(segment[position:position + 6], "big")
                    left += 48
                    position += 6
                code = table[bits >> left - 16 & 0xFFFF]
                if code == 0:
                    return
                left -= code >> 8
                zeros = code >> 4 & 15
                if code & 15:
                    left -= 1
                    value = one if bits >> left & 1 else -one
                elif zeros < 15:
                    left -= zeros
                    run = (1 << zeros) + (bits >> left & (1 << zeros) - 1)
                    zeros = 64
            while k <= last:
                i = at + zigzag[k]
                old = coefficients[i]
                if old:
                    if left < 32:
                        bits = (bits & 0xFFFFFFFF) << 48 | int.from_bytes(segment[position:position + 6], "big")
                        left += 48
                        position += 6
                    left -= 1
                    if bits >> left & 1 and not abs(old) & one:
                        coefficients[i] = ((old + one if old > 0 else old - one) + 32768 & 65535) - 32768
                elif zeros == 0:
                    if value:
                        coefficients[i] = value
                    k += 1
                    break
                else:
                    zeros -= 1
                k += 1
        if run:
            run -= 1
        if 8 * position - left > total:
            return


def _reconstruct(c: _Component) -> None:
    if c.quantization is None:  # no scan has it
        return
    factors = [0] * 64
    for k, place in enumerate(_ZIGZAG):
        factors[place] = c.quantization[k]
    for row in range(c.down):
        for column in range(c.across):
            at = (row * c.stride + column) * 64
            block = [a * b for a, b in zip(c.coefficients[at:at + 64], factors)]
            _inverse(block, c.plane, row * 64 * c.stride + column * 8, 8 * c.stride)


def _inverse(block: list[int], plane: bytearray, at: int, stride: int) -> None:
    """The inverse DCT (T.81, A.3.3): columns, then rows, each as sums and differences of
    the even and odd coefficients. The factors are sqrt(2) cos(k pi / 16) in 13 bits; there
    are 2 more bits between the two passes."""
    if not any(block[1:]):
        value = (block[0] + 4 >> 3) + 128
        line = bytes([0 if value < 0 else 255 if value > 255 else value]) * 8
        for i in range(at, at + 8 * stride, stride):
            plane[i:i + 8] = line
        return
    work = [0] * 64
    for i in range(8):
        x0, x1, x2, x3, x4, x5, x6, x7 = block[i::8]
        if not (x1 or x2 or x3 or x4 or x5 or x6 or x7):
            if x0:
                work[i::8] = [x0 << 2] * 8
            continue
        a, b = (x0 + x4 << 13) + 1024, (x0 - x4 << 13) + 1024
        c, d = 10703 * x2 + 4433 * x6, 4433 * x2 - 10703 * x6
        e0, e1, e2, e3 = a + c, b + d, b - d, a - c
        o0 = 11363 * x1 + 9633 * x3 + 6436 * x5 + 2260 * x7
        o1 = 9633 * x1 - 2260 * x3 - 11363 * x5 - 6436 * x7
        o2 = 6436 * x1 - 11363 * x3 + 2260 * x5 + 9633 * x7
        o3 = 2260 * x1 - 6436 * x3 + 9633 * x5 - 11363 * x7
        work[i::8] = (e0 + o0 >> 11, e1 + o1 >> 11, e2 + o2 >> 11, e3 + o3 >> 11,
                      e3 - o3 >> 11, e2 - o2 >> 11, e1 - o1 >> 11, e0 - o0 >> 11)
    for i in range(0, 64, 8):
        x0, x1, x2, x3, x4, x5, x6, x7 = work[i:i + 8]
        # rounding, and 128 to add to each sample
        a, b = (x0 + x4 << 13) + 33685504, (x0 - x4 << 13) + 33685504
        c, d = 10703 * x2 + 4433 * x6, 4433 * x2 - 10703 * x6
        e0, e1, e2, e3 = a + c, b + d, b - d, a - c
        o0 = 11363 * x1 + 9633 * x3 + 6436 * x5 + 2260 * x7
        o1 = 9633 * x1 - 2260 * x3 - 11363 * x5 - 6436 * x7
        o2 = 6436 * x1 - 11363 * x3 + 2260 * x5 + 9633 * x7
        o3 = 2260 * x1 - 6436 * x3 + 9633 * x5 - 11363 * x7
        values = (e0 + o0 >> 18, e1 + o1 >> 18, e2 + o2 >> 18, e3 + o3 >> 18,
                  e3 - o3 >> 18, e2 - o2 >> 18, e1 - o1 >> 18, e0 - o0 >> 18)
        try:
            plane[at:at + 8] = bytes(values)
        except ValueError:
            plane[at:at + 8] = bytes([0 if s < 0 else 255 if s > 255 else s for s in values])
        at += stride


# -- from components to pixels -------------------------------------------------------

def _line(c: _Component, y: int) -> bytes:
    at = min(max(y, 0), c.height - 1) * 8 * c.stride
    return c.plane[at:at + c.width]


def _row(c: _Component, frame: _Frame, y: int) -> bytes:
    """A row of the image from the component's samples. Those at half the resolution are
    interpolated, 3 parts of the nearer sample and 1 of the next; others are repeated."""
    twice, high = frame.h == 2 * c.h, frame.v == 2 * c.v
    if high:
        near = _line(c, y >> 1)
        next_ = _line(c, (y >> 1) + (1 if y & 1 else -1))
        if not twice:
            if frame.h == c.h:
                bias = 1 + (y & 1)
                return bytes([3 * a + b + bias >> 2 for a, b in zip(near, next_)])[:frame.width]
        else:
            sums = [3 * a + b for a, b in zip(near, next_)]
            out = bytearray(2 * len(sums))
            out[0::2] = bytes([3 * a + b + 8 >> 4 for a, b in zip(sums, sums[:1] + sums)])
            out[1::2] = bytes([3 * a + b + 7 >> 4 for a, b in zip(sums, sums[1:] + sums[-1:])])
            return bytes(out[:frame.width])
    line = _line(c, y * c.v // frame.v)
    if frame.h == c.h:
        return line[:frame.width]
    if twice and frame.v == c.v:
        out = bytearray(2 * len(line))
        out[0::2] = bytes([3 * a + b + 1 >> 2 for a, b in zip(line, line[:1] + line)])
        out[1::2] = bytes([3 * a + b + 2 >> 2 for a, b in zip(line, line[1:] + line[-1:])])
        return bytes(out[:frame.width])
    return bytes([line[x * c.h // frame.h] for x in range(frame.width)])


def _pixels(frame: _Frame, adobe: int | None, jfif: bool, color_transform: int | None) -> bytes:
    count = len(frame.components)
    if count == 3:  # YCbCr, unless the Adobe marker, the parameters or the components' names say RGB
        if adobe is not None:
            transform = adobe != 0
        elif color_transform is not None:
            transform = color_transform != 0
        else:
            transform = jfif or [c.number for c in frame.components] != [82, 71, 66]
    else:  # YCCK, if they say so
        transform = count == 4 and (adobe == 2 if adobe is not None else color_transform == 1)
    if count == 1:
        return b"".join([_row(frame.components[0], frame, y) for y in range(frame.height)])
    red = [91881 * (i - 128) + 32768 >> 16 for i in range(256)]
    blue = [116130 * (i - 128) + 32768 >> 16 for i in range(256)]
    green_b = [-22554 * (i - 128) + 32768 for i in range(256)]
    green_r = [-46802 * (i - 128) for i in range(256)]
    clamp = bytes(256) + bytes(range(256)) + b"\xff" * 256
    if count == 4:  # what comes out is the complement
        clamp = bytes(255 - v for v in clamp)
    out = bytearray(frame.width * count * frame.height)
    at = 0
    for y in range(frame.height):
        rows = [_row(c, frame, y) for c in frame.components]
        if transform:
            luma, cb, cr = rows[:3]
            rows[0] = bytes([clamp[256 + a + red[b]] for a, b in zip(luma, cr)])
            rows[1] = bytes([clamp[256 + a + (green_b[b] + green_r[d] >> 16)] for a, b, d in zip(luma, cb, cr)])
            rows[2] = bytes([clamp[256 + a + blue[b]] for a, b in zip(luma, cb)])
        end = at + frame.width * count
        for i, row in enumerate(rows):
            out[at + i:end:count] = row
        at = end
    return bytes(out)
