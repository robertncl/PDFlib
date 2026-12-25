"""Images for pages: JPEG, PNG, GIF and BMP (ISO 32000-1:2008, 8.9 "Images"
and 11.6.5.3 "Soft-Mask Images").

JPEG data is embedded unchanged with the DCTDecode filter. PNG data without
an alpha channel is embedded unchanged too, as FlateDecode with the PNG
predictor, which is the same compression PNG uses. PNGs with an alpha channel
or a transparent palette are decoded so that the alpha can go in a separate
soft mask; both parts are then compressed again. So are interlaced PNGs
(PNG specification, 8.2 "Interlace methods"), whose seven passes of Adam7
are put back together into rows, because PDF images have no interlacing.

GIF (GIF89a specification) and BMP (Windows bitmap) images are decoded and
compressed again: palette images as indexed color, others as RGB. A GIF's
first frame is taken, at its own size; its transparent color becomes a color
key mask. A BMP's alpha channel, if it has one that is not all opaque, becomes
a soft mask. Both are bounded by their declared size, like PNGs, and never
read past the end of the data.
"""

from __future__ import annotations

import os
import zlib

from .errors import PdfSyntaxError, PdfUnsupportedError
from .filters import MAX_DECODED_SIZE, apply_predictor, inflate
from .objects import PdfArray, PdfDictionary, PdfName, PdfStream, PdfString

__all__ = ["Image", "ImageFormatError"]


_MAX_ROWS = 1 << 22  # of a PNG to decode: rows of a few bytes are slow


class ImageFormatError(ValueError):
    """The bytes are not a JPEG, PNG, GIF or BMP image this library can read."""


class Image:
    """An image to draw on pages. Load one with :meth:`from_bytes` or :meth:`open`.

    ``width`` and ``height`` are in pixels.
    """

    def __init__(self, width: int, height: int, xobject: PdfStream, smask: PdfStream | None = None) -> None:
        self.width = width
        self.height = height
        self.xobject = xobject
        self.smask = smask

    @classmethod
    def open(cls, path: str | os.PathLike[str]) -> "Image":
        with open(path, "rb") as f:
            return cls.from_bytes(f.read())

    @classmethod
    def from_bytes(cls, data: bytes) -> "Image":
        if data.startswith(b"\xff\xd8"):
            return _jpeg(data)
        if data.startswith(b"\x89PNG\r\n\x1a\n"):
            return _png(data)
        if data.startswith((b"GIF87a", b"GIF89a")):
            return _gif(data)
        if data.startswith(b"BM"):
            return _bmp(data)
        raise ImageFormatError("not a JPEG, PNG, GIF or BMP image")

    def __repr__(self) -> str:
        return f"Image({self.width}x{self.height})"


def _image_dict(width: int, height: int, color_space, bits: int) -> PdfDictionary:
    return PdfDictionary({
        "Type": PdfName("XObject"),
        "Subtype": PdfName("Image"),
        "Width": width,
        "Height": height,
        "ColorSpace": color_space,
        "BitsPerComponent": bits,
    })


# -- JPEG ------------------------------------------------------------------

# Start-of-frame markers (ITU T.81, Table B.1), excluding DHT, JPG and DAC.
_SOF_MARKERS = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}


def _jpeg(data: bytes) -> Image:
    pos = 2
    adobe = False
    n = len(data)
    while pos + 4 <= n:
        if data[pos] != 0xFF:
            raise ImageFormatError(f"bad JPEG marker at byte {pos}")
        marker = data[pos + 1]
        if marker == 0xFF:  # fill byte
            pos += 1
            continue
        if marker == 0x01 or 0xD0 <= marker <= 0xD7:  # markers without a length
            pos += 2
            continue
        length = int.from_bytes(data[pos + 2 : pos + 4], "big")
        if length < 2 or pos + 2 + length > n:
            raise ImageFormatError("truncated JPEG segment")
        segment = data[pos + 4 : pos + 2 + length]
        if marker == 0xEE and segment.startswith(b"Adobe"):
            adobe = True
        if marker in _SOF_MARKERS:
            if len(segment) < 6:
                raise ImageFormatError("truncated JPEG frame header")
            precision = segment[0]
            height = int.from_bytes(segment[1:3], "big")
            width = int.from_bytes(segment[3:5], "big")
            components = segment[5]
            if precision != 8:
                raise PdfUnsupportedError(f"{precision}-bit JPEG is not supported")
            if width == 0 or height == 0:
                raise PdfUnsupportedError("JPEG without its size in the frame header is not supported")
            spaces = {1: "DeviceGray", 3: "DeviceRGB", 4: "DeviceCMYK"}
            if components not in spaces:
                raise ImageFormatError(f"JPEG with {components} components")
            d = _image_dict(width, height, PdfName(spaces[components]), 8)
            d["Filter"] = PdfName("DCTDecode")
            if components == 4 and adobe:
                # Adobe applications write CMYK JPEGs inverted.
                d["Decode"] = [1, 0, 1, 0, 1, 0, 1, 0]
            return Image(width, height, PdfStream(data, d))
        if marker == 0xDA:  # start of scan before any frame header
            break
        pos += 2 + length
    raise ImageFormatError("JPEG has no frame header")


# -- PNG -------------------------------------------------------------------

_CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}


def _png(data: bytes) -> Image:
    pos = 8
    header = None
    palette = b""
    transparency = None
    idat = bytearray()
    while pos + 8 <= len(data):
        length = int.from_bytes(data[pos : pos + 4], "big")
        kind = data[pos + 4 : pos + 8]
        body = data[pos + 8 : pos + 8 + length]
        if len(body) != length:
            raise ImageFormatError("truncated PNG chunk")
        if kind == b"IHDR":
            if length != 13:
                raise ImageFormatError("bad PNG header")
            header = body
        elif kind == b"PLTE":
            palette = body
        elif kind == b"tRNS":
            transparency = body
        elif kind == b"IDAT":
            idat += body
        elif kind == b"IEND":
            break
        pos += 12 + length
    if header is None or not idat:
        raise ImageFormatError("PNG lacks a header or image data")

    width = int.from_bytes(header[0:4], "big")
    height = int.from_bytes(header[4:8], "big")
    depth, color_type, compression, filter_method, interlace = header[8:13]
    if (color_type not in _CHANNELS or compression != 0 or filter_method != 0 or width == 0 or height == 0
            or width > 0x7FFFFFFF or height > 0x7FFFFFFF):  # PNG's limit (11.2.2)
        raise ImageFormatError("unsupported PNG header values")
    allowed = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
    if depth not in allowed[color_type]:
        raise ImageFormatError(f"bit depth {depth} is not valid for PNG color type {color_type}")
    if interlace not in (0, 1):
        raise ImageFormatError(f"unknown PNG interlace method {interlace}")
    channels = _CHANNELS[color_type]

    if color_type == 3:
        if not palette or len(palette) % 3:
            raise ImageFormatError("PNG palette is missing or malformed")
        color_space = PdfArray([PdfName("Indexed"), PdfName("DeviceRGB"), len(palette) // 3 - 1,
                                PdfString(palette, hex=True)])
    elif color_type in (0, 4):
        color_space = PdfName("DeviceGray")
    else:
        color_space = PdfName("DeviceRGB")

    has_alpha = color_type in (4, 6) or (color_type == 3 and transparency is not None)
    mask = None
    if transparency is not None and not has_alpha:  # color key masking (8.9.6.4)
        samples = [int.from_bytes(transparency[i : i + 2], "big") for i in range(0, len(transparency) - 1, 2)]
        if len(samples) != (1 if color_type == 0 else 3):
            raise ImageFormatError("malformed PNG transparency chunk")
        mask = PdfArray([v for s in samples for v in (s, s)])
    if not has_alpha and not interlace:
        # Embed the PNG's own compressed data; the PNG predictor undoes its row filters.
        d = _image_dict(width, height, color_space, depth)
        d["Filter"] = PdfName("FlateDecode")
        d["DecodeParms"] = {"Predictor": 15, "Colors": channels, "BitsPerComponent": depth, "Columns": width}
        if mask is not None:
            d["Mask"] = mask
        return Image(width, height, PdfStream(bytes(idat), d))

    # The alpha has to be split out, or the passes put together, so the data is
    # inflated here. Bound the work by what the declared size needs (one filter
    # byte per row) so a small, highly compressed file cannot claim gigabytes.
    row_length = (channels * depth * width + 7) // 8
    passes = _adam7(width, height) if interlace else [(0, 0, 1, 1, width, height)]
    expected = sum(((channels * depth * pw + 7) // 8 + 1) * ph for _, _, _, _, pw, ph in passes)
    alpha_size = width * height if color_type == 3 and has_alpha else 0  # a byte a pixel
    if max(expected, row_length * height, alpha_size) > MAX_DECODED_SIZE or height > _MAX_ROWS:
        raise ImageFormatError(f"PNG image is too large to decode ({width}x{height})")
    try:
        # Data past what the size needs is ignored, as libpng does, and never inflated.
        pixels = _unfilter(inflate(bytes(idat), expected), passes, width, height, channels, depth)
    except PdfSyntaxError as e:
        raise ImageFormatError(f"corrupt PNG image data: {e}") from None

    if not has_alpha:
        d = _image_dict(width, height, color_space, depth)
        d["Filter"] = PdfName("FlateDecode")
        if mask is not None:
            d["Mask"] = mask
        return Image(width, height, PdfStream(zlib.compress(pixels), d))

    if color_type == 3:
        assert transparency is not None
        opacity = transparency[:256].ljust(256, b"\xff")
        if depth < 8:
            alpha = b"".join([_unpack(pixels[y * row_length : (y + 1) * row_length], width, depth).translate(opacity)
                              for y in range(height)])
        else:
            alpha = pixels.translate(opacity)
        color = pixels
        color_bits, alpha_bits = depth, 8
    else:
        sample = depth // 8  # bytes per sample: 1 or 2
        color = _bytes_of(pixels, channels * sample, 0, (channels - 1) * sample)
        alpha = _bytes_of(pixels, channels * sample, (channels - 1) * sample, sample)
        color_bits = alpha_bits = depth

    d = _image_dict(width, height, color_space, color_bits)
    d["Filter"] = PdfName("FlateDecode")
    soft = _image_dict(width, height, PdfName("DeviceGray"), alpha_bits)
    soft["Filter"] = PdfName("FlateDecode")
    return Image(width, height, PdfStream(zlib.compress(color), d), PdfStream(zlib.compress(alpha), soft))


def _bytes_of(pixels: bytes, size: int, first: int, count: int) -> bytes:
    """Some of the ``size`` bytes of each pixel."""
    out = bytearray(len(pixels) // size * count)
    for i in range(count):
        out[i::count] = pixels[first + i :: size]
    return bytes(out)


# The seven passes of Adam7: the first column and row of each, and the steps between them.
_ADAM7 = ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2))


def _adam7(width: int, height: int) -> list[tuple[int, int, int, int, int, int]]:
    """The passes that hold pixels, as (x0, y0, dx, dy, pass width, pass height)."""
    passes = []
    for x0, y0, dx, dy in _ADAM7:
        pw = (width - x0 + dx - 1) // dx if width > x0 else 0
        ph = (height - y0 + dy - 1) // dy if height > y0 else 0
        if pw and ph:
            passes.append((x0, y0, dx, dy, pw, ph))
    return passes


def _unfilter(raw: bytes, passes: list[tuple[int, int, int, int, int, int]], width: int, height: int,
              channels: int, depth: int) -> bytes:
    """Undo the row filters of each pass and put its pixels in place: the image's rows, packed."""
    row_length = (channels * depth * width + 7) // 8
    if len(passes) == 1 and passes[0][2] == 1:  # not interlaced: one pass of the whole image
        parms = PdfDictionary({"Predictor": 15, "Colors": channels, "BitsPerComponent": depth,
                               "Columns": passes[0][4]})
        pixels = apply_predictor(raw, parms)
        if len(pixels) < row_length * height:
            raise ImageFormatError("PNG image data is too short")
        return pixels[: row_length * height]
    pos = 0
    parts = []
    for part in passes:
        _, _, _, _, pw, ph = part
        pass_row = (channels * depth * pw + 7) // 8
        size = (pass_row + 1) * ph
        parms = PdfDictionary({"Predictor": 15, "Colors": channels, "BitsPerComponent": depth, "Columns": pw})
        rows = apply_predictor(raw[pos : pos + size], parms)
        pos += size
        if len(rows) < pass_row * ph:
            raise ImageFormatError("PNG image data is too short")
        parts.append((part, pass_row, rows))
    if depth < 8:
        return b"".join([_deinterlaced(parts, y, width, depth) for y in range(height)])
    out = bytearray(row_length * height)
    bpp = channels * depth // 8  # bytes per pixel
    for (x0, y0, dx, dy, pw, ph), pass_row, rows in parts:
        step = dx * bpp
        for j in range(ph):
            source = rows[j * pass_row : (j + 1) * pass_row]
            base = (y0 + j * dy) * row_length
            for k in range(bpp):  # each byte of a pixel, for every pixel of the row at once
                start = base + x0 * bpp + k
                out[start : start + (pw - 1) * step + 1 : step] = source[k::bpp]
    return bytes(out)


_COLUMNS = 1 << 16  # how many pixels are put together at once, for not much more memory than the image needs


def _deinterlaced(parts: list[tuple[tuple[int, int, int, int, int, int], int, bytes]], y: int, width: int,
                  depth: int) -> bytes:
    """A row of an image with several pixels a byte, from the rows of the passes."""
    out = []
    for first in range(0, width, _COLUMNS):
        line = bytearray(min(_COLUMNS, width - first))
        for (x0, y0, dx, dy, pw, _), pass_row, rows in parts:
            count = min(_COLUMNS // dx, pw - first // dx)
            if y >= y0 and (y - y0) % dy == 0 and count > 0:
                start = (y - y0) // dy * pass_row + first // dx * depth // 8
                line[x0::dx] = _unpack(rows[start : start + (count * depth + 7) // 8], count, depth)
        out.append(_pack(line, depth))
    return b"".join(out)


def _indexed(width: int, height: int, palette: bytes) -> PdfDictionary:
    """An 8-bit indexed image over ``palette`` (RGB triples), compressed."""
    d = _image_dict(width, height, PdfArray([PdfName("Indexed"), PdfName("DeviceRGB"), len(palette) // 3 - 1,
                                             PdfString(palette, hex=True)]), 8)
    d["Filter"] = PdfName("FlateDecode")
    return d


def _check_size(width: int, height: int, bytes_per_pixel: int, kind: str) -> None:
    if width <= 0 or height <= 0:
        raise ImageFormatError(f"{kind} image has no pixels")
    if width * height * bytes_per_pixel > MAX_DECODED_SIZE:
        raise ImageFormatError(f"{kind} image is too large to decode ({width}x{height})")


# -- GIF -------------------------------------------------------------------

# The most pixels one byte of LZW data can give: a code has 3 bits or more, and
# stands for 4096 pixels at most.
_GIF_PIXELS_PER_BYTE = 4096 * 8 // 3


def _sub_blocks(data: bytes, pos: int) -> tuple[bytes, int]:
    """The data sub-blocks from ``pos`` joined, and the position after their terminator."""
    parts = []
    n = len(data)
    while pos < n:
        size = data[pos]
        pos += 1
        if size == 0:
            return b"".join(parts), pos
        if pos + size > n:
            raise ImageFormatError("truncated GIF data")
        parts.append(data[pos : pos + size])
        pos += size
    raise ImageFormatError("truncated GIF data")


def _lzw_gif(data: bytes, min_size: int, count: int) -> bytearray:
    """Decode GIF LZW (codes packed from the least significant bit) to ``count``
    indexes; codes past them are ignored and missing ones are 0."""
    out = bytearray()
    clear = 1 << min_size
    end = clear + 1
    roots = [bytes([i]) for i in range(clear)]
    table: list[bytes] = roots + [b"", b""]
    size = min_size + 1
    previous: bytes | None = None
    bits = 0
    nbits = 0
    for byte in data:
        bits |= byte << nbits
        nbits += 8
        while nbits >= size:
            code = bits & ((1 << size) - 1)
            bits >>= size
            nbits -= size
            if code == clear:
                table = roots + [b"", b""]
                size = min_size + 1
                previous = None
                continue
            if code == end:
                return _fill(out, count)
            if code < len(table) and code != clear and code != end:
                entry = table[code]
                if previous is not None and len(table) < 4096:
                    table.append(previous + entry[:1])
            elif code == len(table) and previous is not None:
                entry = previous + previous[:1]
                if len(table) < 4096:
                    table.append(entry)
            else:
                raise ImageFormatError("corrupt GIF image data")
            out += entry
            if len(out) >= count:
                return _fill(out, count)
            previous = entry
            if len(table) == 1 << size and size < 12:
                size += 1
    return _fill(out, count)


def _fill(out: bytearray, count: int) -> bytearray:
    if len(out) < count:
        out += bytes(count - len(out))
    del out[count:]
    return out


def _gif(data: bytes) -> Image:
    if len(data) < 13:
        raise ImageFormatError("truncated GIF header")
    flags = data[10]
    pos = 13
    palette = b""
    if flags & 0x80:
        size = 3 << ((flags & 7) + 1)
        palette = data[pos : pos + size]
        if len(palette) != size:
            raise ImageFormatError("truncated GIF color table")
        pos += size
    transparent = None
    n = len(data)
    while pos < n:
        kind = data[pos]
        pos += 1
        if kind == 0x3B:  # trailer
            break
        if kind == 0x21:  # extension: label, then sub-blocks
            if pos >= n:
                break
            label = data[pos]
            body, pos = _sub_blocks(data, pos + 1)
            if label == 0xF9 and len(body) >= 4:  # graphic control (23.)
                transparent = body[3] if body[0] & 1 else None
            continue
        if kind != 0x2C:
            raise ImageFormatError(f"unknown GIF block 0x{kind:02x}")
        if pos + 9 > n:
            raise ImageFormatError("truncated GIF image descriptor")
        width = int.from_bytes(data[pos + 4 : pos + 6], "little")
        height = int.from_bytes(data[pos + 6 : pos + 8], "little")
        image_flags = data[pos + 8]
        pos += 9
        if image_flags & 0x80:
            size = 3 << ((image_flags & 7) + 1)
            palette = data[pos : pos + size]
            if len(palette) != size:
                raise ImageFormatError("truncated GIF color table")
            pos += size
        if not palette:
            raise ImageFormatError("GIF image has no color table")
        _check_size(width, height, 1, "GIF")
        if pos >= n:
            raise ImageFormatError("truncated GIF image data")
        min_size = data[pos]
        if not 2 <= min_size <= 8:
            raise ImageFormatError(f"bad GIF LZW code size {min_size}")
        body, pos = _sub_blocks(data, pos + 1)
        # Missing pixels are 0, but not so many that a few bytes could claim the largest image.
        if width * height > len(body) * _GIF_PIXELS_PER_BYTE + 4096:
            raise ImageFormatError(f"GIF image data is too short for a {width}x{height} image")
        indexes = _lzw_gif(body, min_size, width * height)
        if image_flags & 0x40:  # interlaced: rows 0, 8, ...; 4, 12, ...; 2, 6, ...; 1, 3, ...
            rows = [y for start, step in ((0, 8), (4, 8), (2, 4), (1, 2)) for y in range(start, height, step)]
            ordered = bytearray(width * height)
            for i, y in enumerate(rows):
                ordered[y * width : (y + 1) * width] = indexes[i * width : (i + 1) * width]
            indexes = ordered
        d = _indexed(width, height, palette)
        if transparent is not None:
            d["Mask"] = [transparent, transparent]  # color key masking (8.9.6.4)
        return Image(width, height, PdfStream(zlib.compress(bytes(indexes)), d))
    raise ImageFormatError("GIF has no image")


# -- BMP -------------------------------------------------------------------

_BMP_HEADERS = {12, 40, 52, 56, 108, 124}


def _u16(data: bytes, pos: int) -> int:
    return int.from_bytes(data[pos : pos + 2], "little")


def _u32(data: bytes, pos: int) -> int:
    return int.from_bytes(data[pos : pos + 4], "little")


def _bmp(data: bytes) -> Image:
    if len(data) < 26:
        raise ImageFormatError("truncated BMP header")
    offset = _u32(data, 10)
    header = _u32(data, 14)
    if header not in _BMP_HEADERS or len(data) < 14 + header:
        raise ImageFormatError(f"unsupported BMP header size {header}")
    if header == 12:
        width, height = _u16(data, 18), _u16(data, 20)
        bits, compression, used = _u16(data, 24), 0, 0
    else:
        width = int.from_bytes(data[18:22], "little", signed=True)
        height = int.from_bytes(data[22:26], "little", signed=True)
        bits, compression, used = _u16(data, 28), _u32(data, 30), _u32(data, 46)
    top_down = height < 0
    height = abs(height)
    if bits not in (1, 4, 8, 16, 24, 32):
        raise ImageFormatError(f"unsupported BMP bit depth {bits}")
    if compression not in (0, 1, 2, 3, 6) or (compression == 1 and bits != 8) or (compression == 2 and bits != 4) \
            or (compression in (3, 6) and bits not in (16, 32)):
        raise ImageFormatError(f"unsupported BMP compression {compression} at {bits} bits")
    _check_size(width, height, 3, "BMP")

    # Channel masks: in the header from version 2 on, else after it for BITFIELDS.
    masks = None
    if bits in (16, 32):
        if compression in (3, 6):
            at = 54 if header >= 52 else 14 + header
            count = 4 if (header >= 56 or compression == 6) else 3
            if len(data) < at + 4 * count:
                raise ImageFormatError("truncated BMP channel masks")
            masks = [_u32(data, at + 4 * i) for i in range(count)] + [0] * (4 - count)
        elif bits == 16:
            masks = [0x7C00, 0x03E0, 0x001F, 0]
        else:
            masks = [0xFF0000, 0x00FF00, 0x0000FF, 0]

    palette = b""
    if bits <= 8:
        entry = 3 if header == 12 else 4
        at = 14 + header
        count = min(used or 1 << bits, 1 << bits, 256)
        table = data[at : at + entry * count]
        count = len(table) // entry
        if count == 0:
            raise ImageFormatError("BMP palette is missing")
        palette = bytes(b for i in range(count) for b in (table[i * entry + 2], table[i * entry + 1], table[i * entry]))

    if offset > len(data):
        raise ImageFormatError("BMP pixel data is missing")
    pixels = data[offset:]
    if compression in (1, 2):
        indexes = _rle(pixels, width, height, bits)
        rows = [indexes[y * width : (y + 1) * width] for y in range(height)]
    else:
        stride = (width * bits + 31) // 32 * 4
        if len(pixels) < stride * height:
            raise ImageFormatError("BMP pixel data is too short")
        rows = [pixels[y * stride : y * stride + stride] for y in range(height)]
        if bits < 8:
            rows = [_unpack(row, width, bits) for row in rows]
    if not top_down:
        rows.reverse()

    if bits <= 8:
        indexes = b"".join(row[:width] for row in rows)
        return Image(width, height, PdfStream(zlib.compress(indexes), _indexed(width, height, palette)))

    color = bytearray(width * height * 3)
    alpha = bytearray(width * height) if masks and masks[3] else None
    if bits == 24:
        for y, row in enumerate(rows):
            line = row[: width * 3]
            base = y * width * 3
            color[base : base + width * 3 : 3] = line[2::3]
            color[base + 1 : base + width * 3 : 3] = line[1::3]
            color[base + 2 : base + width * 3 : 3] = line[0::3]
    elif bits == 32 and all(m in _BYTE_MASKS for m in masks if m):  # each channel a whole byte, in any order
        assert masks is not None
        at = [_BYTE_MASKS.get(m) for m in masks]
        zeros = bytes(width)
        for y, row in enumerate(rows):
            line = row[: width * 4]
            base = y * width * 3
            for c in range(3):
                color[base + c : base + width * 3 : 3] = zeros if at[c] is None else line[at[c]::4]
            if alpha is not None:
                alpha[y * width : (y + 1) * width] = line[at[3]::4]
    elif bits == 16:  # every value through a table of all 65536
        assert masks is not None
        channels = [_channel(m) for m in masks]
        colors = [bytes(_scaled(v, channels[c]) for c in range(3)) for v in range(65536)]
        alphas = bytes(_scaled(v, channels[3]) for v in range(65536)) if alpha is not None else b""
        for y, row in enumerate(rows):
            values = [row[2 * x] | row[2 * x + 1] << 8 for x in range(width)]
            color[y * width * 3 : (y + 1) * width * 3] = b"".join(colors[v] for v in values)
            if alpha is not None:
                alpha[y * width : (y + 1) * width] = bytes(alphas[v] for v in values)
    else:
        assert masks is not None
        size = bits // 8
        channels = [_channel(m) for m in masks]
        i = 0
        for row in rows:
            for x in range(width):
                value = int.from_bytes(row[x * size : x * size + size], "little")
                for c in range(3):
                    color[3 * i + c] = _scaled(value, channels[c])
                if alpha is not None:
                    alpha[i] = _scaled(value, channels[3])
                i += 1
    d = _image_dict(width, height, PdfName("DeviceRGB"), 8)
    d["Filter"] = PdfName("FlateDecode")
    smask = None
    if alpha is not None and alpha.count(255) != len(alpha):
        soft = _image_dict(width, height, PdfName("DeviceGray"), 8)
        soft["Filter"] = PdfName("FlateDecode")
        smask = PdfStream(zlib.compress(bytes(alpha)), soft)
    return Image(width, height, PdfStream(zlib.compress(bytes(color)), d), smask)


_BYTE_MASKS = {0xFF << 8 * i: i for i in range(4)}  # a channel that is one whole byte -> that byte


def _channel(mask: int) -> tuple[int, int, int]:
    """A channel mask's mask, shift and largest value."""
    if mask == 0:
        return 0, 0, 0
    shift = (mask & -mask).bit_length() - 1
    return mask, shift, mask >> shift


def _scaled(value: int, channel: tuple[int, int, int]) -> int:
    """A channel of ``value``, scaled to 0..255 and rounded (0 if the channel is absent)."""
    mask, shift, top = channel
    if top == 0:
        return 0
    return (((value & mask) >> shift) * 255 + top // 2) // top


_UNPACK = {bits: [bytes((b >> (8 - bits * (k + 1))) & ((1 << bits) - 1) for k in range(8 // bits)) for b in range(256)]
           for bits in (1, 2, 4)}


def _unpack(row: bytes, width: int, bits: int) -> bytes:
    """A row of 1-, 2- or 4-bit indexes as one byte each."""
    table = _UNPACK[bits]
    return b"".join(table[b] for b in row)[:width]


def _pack(row: bytes, bits: int) -> bytes:
    """The reverse: a byte each as 1, 2 or 4 bits, the last byte filled up with zeros."""
    value = int(row.translate(_DIGITS), 1 << bits)
    size = (len(row) * bits + 7) // 8
    return (value << 8 * size - len(row) * bits).to_bytes(size, "big")


_DIGITS = b"0123456789abcdef".ljust(256, b"0")


def _rle(data: bytes, width: int, height: int, bits: int) -> bytearray:
    """Decode RLE8 or RLE4 to one index a byte, rows from the bottom; pixels not
    set are 0, and pixels outside the image are dropped."""
    out = bytearray(width * height)
    x = y = 0
    pos = 0
    n = len(data)
    while pos + 1 < n and y < height:
        count, value = data[pos], data[pos + 1]
        pos += 2
        if count:  # a run: one index (RLE8) or two alternating (RLE4)
            pair = (value >> 4, value & 15) if bits == 4 else (value, value)
            for k in range(count):
                if x < width:
                    out[y * width + x] = pair[k & 1]
                x += 1
        elif value == 0:  # end of line
            x, y = 0, y + 1
        elif value == 1:  # end of bitmap
            break
        elif value == 2:  # delta
            if pos + 1 >= n:
                break
            x += data[pos]
            y += data[pos + 1]
            pos += 2
        else:  # an absolute run of `value` indexes, padded to a 16-bit boundary
            length = value if bits == 8 else (value + 1) // 2
            chunk = data[pos : pos + length]
            pos += length + (length & 1)
            for k in range(value):
                if bits == 8:
                    index = chunk[k] if k < len(chunk) else 0
                else:
                    index = (chunk[k >> 1] >> (0 if k & 1 else 4)) & 15 if (k >> 1) < len(chunk) else 0
                if x < width:
                    out[y * width + x] = index
                x += 1
    return out
