"""Images for pages: JPEG and PNG (ISO 32000-1:2008, 8.9 "Images" and 11.6.5.3
"Soft-Mask Images").

JPEG data is embedded unchanged with the DCTDecode filter. PNG data without
an alpha channel is embedded unchanged too, as FlateDecode with the PNG
predictor, which is the same compression PNG uses. PNGs with an alpha channel
or a transparent palette are decoded so that the alpha can go in a separate
soft mask; both parts are then compressed again. So are interlaced PNGs
(PNG specification, 8.2 "Interlace methods"), whose seven passes of Adam7
are put back together into rows, because PDF images have no interlacing.
"""

from __future__ import annotations

import os
import zlib

from .errors import PdfSyntaxError, PdfUnsupportedError
from .filters import MAX_DECODED_SIZE, apply_predictor
from .objects import PdfArray, PdfDictionary, PdfName, PdfStream, PdfString

__all__ = ["Image", "ImageFormatError"]


class ImageFormatError(ValueError):
    """The bytes are not a JPEG or PNG image this library can read."""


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
        raise ImageFormatError("not a JPEG or PNG image")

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
    if color_type not in _CHANNELS or compression != 0 or filter_method != 0 or width == 0 or height == 0:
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
    if max(expected, row_length * height) > MAX_DECODED_SIZE:
        raise ImageFormatError(f"PNG image is too large to decode ({width}x{height})")
    try:
        # Data past what the size needs is ignored, as libpng does, and never inflated.
        raw = zlib.decompressobj().decompress(bytes(idat), expected)
    except zlib.error as e:
        raise ImageFormatError(f"corrupt PNG image data: {e}") from None
    try:
        pixels = _unfilter(raw, passes, row_length, height, channels, depth)
    except PdfSyntaxError as e:  # an unknown filter type
        raise ImageFormatError(f"corrupt PNG image data: {e}") from None

    if not has_alpha:
        d = _image_dict(width, height, color_space, depth)
        d["Filter"] = PdfName("FlateDecode")
        if mask is not None:
            d["Mask"] = mask
        return Image(width, height, PdfStream(zlib.compress(pixels), d))

    if color_type == 3:
        assert transparency is not None
        alpha = bytearray()
        for y in range(height):
            row = pixels[y * row_length : (y + 1) * row_length]
            for x in range(width):
                bit = x * depth
                index = (row[bit // 8] >> (8 - depth - bit % 8)) & ((1 << depth) - 1)
                alpha.append(transparency[index] if index < len(transparency) else 255)
        color = pixels[: row_length * height]
        color_bits, alpha_bits = depth, 8
    else:
        sample = depth // 8  # bytes per sample: 1 or 2
        color_bytes = (channels - 1) * sample
        color, alpha = bytearray(), bytearray()
        pixel = channels * sample
        for start in range(0, width * height * pixel, pixel):
            color += pixels[start : start + color_bytes]
            alpha += pixels[start + color_bytes : start + pixel]
        color_bits = alpha_bits = depth

    d = _image_dict(width, height, color_space, color_bits)
    d["Filter"] = PdfName("FlateDecode")
    soft = _image_dict(width, height, PdfName("DeviceGray"), alpha_bits)
    soft["Filter"] = PdfName("FlateDecode")
    return Image(width, height, PdfStream(zlib.compress(bytes(color)), d), PdfStream(zlib.compress(bytes(alpha)), soft))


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


def _unfilter(raw: bytes, passes: list[tuple[int, int, int, int, int, int]], row_length: int, height: int,
              channels: int, depth: int) -> bytes:
    """Undo the row filters of each pass and put its pixels in place: the image's rows, packed."""
    if len(passes) == 1 and passes[0][2] == 1:  # not interlaced: one pass of the whole image
        parms = PdfDictionary({"Predictor": 15, "Colors": channels, "BitsPerComponent": depth,
                               "Columns": passes[0][4]})
        pixels = apply_predictor(raw, parms)
        if len(pixels) < row_length * height:
            raise ImageFormatError("PNG image data is too short")
        return pixels[: row_length * height]
    out = bytearray(row_length * height)
    pos = 0
    bpp = channels * depth // 8  # bytes per pixel, for 8 and 16 bits
    for x0, y0, dx, dy, pw, ph in passes:
        pass_row = (channels * depth * pw + 7) // 8
        size = (pass_row + 1) * ph
        parms = PdfDictionary({"Predictor": 15, "Colors": channels, "BitsPerComponent": depth, "Columns": pw})
        rows = apply_predictor(raw[pos : pos + size], parms)
        pos += size
        if len(rows) < pass_row * ph:
            raise ImageFormatError("PNG image data is too short")
        for j in range(ph):
            source = rows[j * pass_row : (j + 1) * pass_row]
            base = (y0 + j * dy) * row_length
            if depth >= 8:
                step = dx * bpp
                for k in range(bpp):  # each byte of a pixel, for every pixel of the row at once
                    start = base + x0 * bpp + k
                    out[start : start + (pw - 1) * step + 1 : step] = source[k::bpp]
            else:  # one sample a pixel (gray or palette), several pixels a byte
                ones = (1 << depth) - 1
                for i in range(pw):
                    bit = i * depth
                    value = (source[bit >> 3] >> (8 - depth - (bit & 7))) & ones
                    at = (x0 + i * dx) * depth
                    out[base + (at >> 3)] |= value << (8 - depth - (at & 7))
    return bytes(out)
