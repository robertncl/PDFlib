"""Getting the images of a page out (ISO 32000-1:2008, 8.9).

:meth:`PdfReader.images` lists the image XObjects in a page's resources, and
in the resources of the forms it uses, each as a file:

- DCTDecode images as the JPEG data they hold (``jpg``), and JPXDecode images
  as JPEG 2000 (``jp2``), unchanged; with ``decode``, both as PNG like the
  others, if their size and components are those the PDF gives;
- other images decoded (CCITT fax and JBIG2 included) and written as PNG (``png``):
  gray, RGB, indexed and CMYK (converted to RGB) color spaces, 1 to 16 bits a
  component, with their Decode arrays applied (an image whose Decode array
  does more than invert is written with 8 bits a component); stencil masks are
  black where they paint;
- anything else (Lab, Separation, DeviceN, damaged JBIG2) as its data with the
  filters before the image codec undone (``raw``).

A color table (an Indexed color space's lookup stream) shared by many images
is decoded once per call.

Not read: inline images, soft masks (SMask) and color key masking; colors are
not color-managed (an ICC profile is read only for its number of components).
"""

from __future__ import annotations

import math
import struct
import sys
import zlib
from array import array
from collections.abc import Sequence
from dataclasses import dataclass
from functools import cache
from itertools import islice
from typing import TYPE_CHECKING

from . import _jbig2, _jpeg, _jpx, filters
from .errors import PdfError, PdfSyntaxError
from .objects import PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfNull, PdfObject, PdfReal, PdfReference, \
    PdfStream, PdfString, encode_name, name_text

if TYPE_CHECKING:
    from .reader import PdfReader

__all__ = ["PageImage"]

_CODECS = {"DCTDecode": "jpg", "JPXDecode": "jp2", "JBIG2Decode": "raw"}
_MAX_DEPTH = 16
#: The most bytes that the images of one page may decode to, all together.
MAX_PAGE_BYTES = 4 * filters.MAX_DECODED_SIZE
_MAX_NAME_BYTES = 64 * 1024 * 1024  # of all the images' names: many images can be in a form with a long one
_MAX_COLUMNS, _MAX_ROWS = 1 << 24, 1 << 22  # of an image to write as PNG: rows of a few bytes are slow
_BLOCK = 1 << 16


@dataclass(frozen=True)
class PageImage:
    """An image on a page."""

    #: The image's resource name; for an image in a form, the form's name first: ``Fm1/Im1``.
    name: str
    width: int
    height: int
    bits_per_component: int
    #: The color space's family: ``DeviceRGB``, ``Indexed``, ``ICCBased``..., or ``ImageMask``.
    color_space: str
    #: The image's last filter, such as ``DCTDecode`` or ``CCITTFaxDecode``, or None.
    filter: str | None
    #: ``png``, ``jpg``, ``jp2`` or ``raw``: what ``data`` is.
    format: str
    data: bytes


def page_images(reader: "PdfReader", resources: PdfObject | None, decode: bool = False) -> list[PageImage]:
    out: list[PageImage] = []
    _walk(reader, resources, "", 0, set(), 0, out, _Lookups(), decode)
    return out


class _Lookups:
    """Decoded color tables, and how much the images of the page have come to."""

    def __init__(self) -> None:
        self.tables: dict[int, tuple[PdfStream, bytes]] = {}  # by id of their stream (kept, so the id stays its own)
        # The XObject dictionaries looked at, by id: forms can share one, with each other or the page.
        self.listed: dict[int, PdfDictionary] = {}
        self.decoded = 0
        self.names = 0

    def decode(self, reader: "PdfReader", stream: PdfStream, bits: int = 8) -> bytes:
        """The data of a stream; ``bits`` is what a sample has if the last filter decodes a sample at a time."""
        data = reader.decode_stream(stream)
        self.decoded += len(data) * 8 // bits
        return data

    def check(self) -> None:
        if self.decoded > MAX_PAGE_BYTES:
            raise PdfSyntaxError(f"the images of a page decode to more than {MAX_PAGE_BYTES} bytes")

    def room(self, size: int) -> bool:
        """Counts samples that are written out anew; False if they are too many."""
        if size > filters.MAX_DECODED_SIZE:
            return False
        self.decoded += size
        return True

    def table(self, reader: "PdfReader", stream: PdfStream) -> bytes:
        if id(stream) not in self.tables:
            self.tables[id(stream)] = (stream, self.decode(reader, stream))
        return self.tables[id(stream)][1]


def _walk(reader: "PdfReader", resources: PdfObject | None, prefix: str, prefix_bytes: int, seen: set[int], depth: int,
          out: list[PageImage], lookups: _Lookups, decode: bool) -> None:
    resources = reader.resolve(resources)
    if not isinstance(resources, PdfDictionary) or depth > _MAX_DEPTH:
        return
    xobjects = reader.resolve(resources.get("XObject"))
    if not isinstance(xobjects, PdfDictionary) or id(xobjects) in lookups.listed:
        return
    lookups.listed[id(xobjects)] = xobjects
    for name, value in xobjects.items():
        if isinstance(value, PdfReference):
            if value.number in seen:
                continue  # a form that contains itself, or an image used twice
            seen.add(value.number)
        stream = reader.resolve(value)
        if not isinstance(stream, PdfStream):
            continue
        subtype = stream.dictionary.get("Subtype")
        if subtype != PdfName("Image") and subtype != PdfName("Form"):
            continue
        size = prefix_bytes + len(encode_name(name))
        lookups.names += size
        if lookups.names > _MAX_NAME_BYTES:
            return
        if subtype == PdfName("Image"):
            out.append(_image(reader, prefix + name_text(name), stream, lookups, decode))
            lookups.check()
        else:
            _walk(reader, stream.dictionary.get("Resources"), f"{prefix}{name_text(name)}/", size, seen, depth + 1, out, lookups,
                  decode)


def _int(reader: "PdfReader", d: PdfDictionary, key: str, default: int) -> int:
    value = reader.resolve(d.get(key))
    if not isinstance(value, PdfInteger):
        return default
    return value.value if -(2**31) <= value.value < 2**31 else -1  # as in Java and .NET, whose sizes are 32 bits


def _names(reader: "PdfReader", d: PdfDictionary) -> list[str]:
    """The full names of the filters; none if there are too many to decode."""
    entry = reader.resolve(d.get("Filter"))
    if isinstance(entry, PdfArray) and len(entry) > filters.MAX_FILTERS:
        return []
    names = [f.value for f in (entry if isinstance(entry, PdfArray) else [entry]) if isinstance(f, PdfName)]
    return [filters._ALIASES.get(n, n) for n in names]


def _before_codec(reader: "PdfReader", stream: PdfStream, names: list[str]) -> bytes:
    """The data with all filters but the last undone."""
    parms = reader.resolve(stream.dictionary.get("DecodeParms"))
    return filters.decode(stream.data, PdfArray([PdfName(n) for n in names[:-1]]),
                          PdfArray(list(parms)[:len(names) - 1]) if isinstance(parms, PdfArray) else None)


#: The color space of a JPEG 2000 image whose own the PDF does not give, by components.
SPACES = {1: "DeviceGray", 3: "DeviceRGB", 4: "DeviceCMYK"}


def jpx_size(reader: "PdfReader", stream: PdfStream) -> tuple[int, int, int, int] | None:
    """The width, height, components and bits of a JPEG 2000 image, decoded; None if the stream is no such
    image, or a damaged one, or one of indexes that decoding would scale."""
    names = _names(reader, stream.dictionary)
    if not names or names[-1] != "JPXDecode":
        return None
    try:
        width, height, components, bits, exact = _jpx.size(_before_codec(reader, stream, names))
    except PdfError:
        return None
    if not exact and _family(reader, stream.dictionary.get("ColorSpace")) in ("Indexed", "I"):
        return None
    return width, height, components, bits


def sized(reader: "PdfReader", stream: PdfStream, width: int, height: int, components: int, bits: int) -> bool:
    """Whether an image's samples, decoded, are so many: False for an image whose own data
    (JPEG, JPEG 2000, JBIG2, fax) has another size, number of components or of bits than the PDF says."""
    names = _names(reader, stream.dictionary)
    last = names[-1] if names else None
    try:
        if last == "DCTDecode":
            return bits == 8 and _jpeg.size(_before_codec(reader, stream, names)) == (width, height, components)
        if last == "JBIG2Decode":
            return bits == components == 1 and _jbig2.size(_before_codec(reader, stream, names)) == (width, height)
    except PdfError:
        return False
    if last == "JPXDecode":
        return jpx_size(reader, stream) == (width, height, components, bits)
    if last == "CCITTFaxDecode":
        parms = reader.resolve(stream.dictionary.get("DecodeParms"))
        if isinstance(parms, PdfArray):
            parms = reader.resolve(parms[len(names) - 1]) if len(parms) >= len(names) else None
        if not isinstance(parms, PdfDictionary):
            parms = PdfDictionary()
        # entries that are references are not read when decoding
        return (bits == components == 1 and filters._int_parm(parms, "Columns", 1728) == width
                and not any(isinstance(v, PdfReference) for v in parms.values()))
    return True


def _image(reader: "PdfReader", name: str, stream: PdfStream, lookups: _Lookups, decode: bool) -> PageImage:
    d = stream.dictionary
    width, height = _int(reader, d, "Width", 0), _int(reader, d, "Height", 0)
    mask = reader.resolve(d.get("ImageMask")) == PdfBoolean(True)
    bits = 1 if mask else _int(reader, d, "BitsPerComponent", 8)
    names = _names(reader, d)
    last = names[-1] if names else None
    space = "ImageMask" if mask else _family(reader, d.get("ColorSpace"))

    def image(fmt: str, data: bytes) -> PageImage:
        return PageImage(name, width, height, bits, space, last, fmt, data)

    try:
        if last in _CODECS:
            if last == "JBIG2Decode" or decode and not mask:
                try:
                    sample = 1 if last == "JBIG2Decode" else 8
                    jpx = jpx_size(reader, stream)
                    if jpx is not None:
                        sample = jpx[3]
                        if reader.resolve(d.get("ColorSpace")) == PdfNull() and jpx[2] in SPACES:
                            d = PdfDictionary(d)
                            d["ColorSpace"] = PdfName(SPACES[jpx[2]])
                    found = _components(reader, d.get("ColorSpace"))
                    if sized(reader, stream, width, height, found[1] if found is not None else 1, sample):
                        png = _png(reader, d, width, height, sample, mask, lookups.decode(reader, stream, sample), lookups)
                        if png is not None:
                            return image("png", png)
                except PdfError:
                    pass  # as it is
            return image(_CODECS[last], _before_codec(reader, stream, names))
        samples = lookups.decode(reader, stream)
        png = _png(reader, d, width, height, bits, mask, samples, lookups)
    except PdfError:
        return image("raw", stream.data)
    return image("png", png) if png is not None else image("raw", samples)


def _family(reader: "PdfReader", value: PdfObject | None) -> str:
    value = reader.resolve(value)
    if isinstance(value, PdfArray) and value:
        value = reader.resolve(value[0])
    return value.value if isinstance(value, PdfName) else ""


def _components(reader: "PdfReader", value: PdfObject | None, depth: int = 0) -> tuple[str, int] | None:
    """A color space as ("gray" | "rgb" | "cmyk", components), or None if not
    one this converts. Indexed is handled by the caller."""
    value = reader.resolve(value)
    family = _family(reader, value)
    if family in ("DeviceGray", "CalGray", "G"):
        return "gray", 1
    if family in ("DeviceRGB", "CalRGB", "RGB"):
        return "rgb", 3
    if family in ("DeviceCMYK", "CMYK"):
        return "cmyk", 4
    if family == "ICCBased" and isinstance(value, PdfArray) and len(value) > 1:
        profile = reader.resolve(value[1])
        n = _int(reader, profile.dictionary, "N", 0) if isinstance(profile, PdfStream) else 0
        return {1: ("gray", 1), 3: ("rgb", 3), 4: ("cmyk", 4)}.get(n)
    return None


def _png(reader: "PdfReader", d: PdfDictionary, width: int, height: int, bits: int, mask: bool,
         samples: bytes, lookups: _Lookups) -> bytes | None:
    if width <= 0 or height <= 0 or bits not in (1, 2, 4, 8, 16):
        return None
    space = reader.resolve(d.get("ColorSpace"))
    palette: bytes | None = None
    if mask:
        kind, n = "gray", 1
    elif _family(reader, space) in ("Indexed", "I") and isinstance(space, PdfArray) and len(space) == 4:
        base = _components(reader, space[1])
        hival = reader.resolve(space[2])
        lookup = reader.resolve(space[3])
        if base is None or not isinstance(hival, PdfInteger) or bits > 8:
            return None
        if isinstance(lookup, PdfStream):
            table = lookups.table(reader, lookup)
        else:
            table = lookup.value if isinstance(lookup, PdfString) else b""
        count = min(max(hival.value, 0) + 1, 1 << bits)
        table = (table + bytes(count * base[1]))[:count * base[1]]
        palette = _rgb(base[0], table, count, 8) + bytes(3 * ((1 << bits) - count))  # entries past hival: black
        kind, n = "indexed", 1
    else:
        found = _components(reader, space)
        if found is None:
            return None
        kind, n = found
    row = (width * n * bits + 7) // 8
    if row * height > filters.MAX_DECODED_SIZE or width > _MAX_COLUMNS or height > _MAX_ROWS:
        return None
    lookups.decoded += 64 * height + max(0, row * height - len(samples))
    samples = samples.ljust(row * height, b"\0")[:row * height]  # short data: zeros

    maximum = (1 << bits) - 1
    decode = reader.resolve(d.get("Decode"))
    ranges = [reader.resolve(v) for v in islice(decode, 2 * n)] if isinstance(decode, PdfArray) else []
    if len(ranges) == 2 * n and all(isinstance(v, (PdfInteger, PdfReal)) for v in ranges):
        values = [float(v.value) for v in ranges]  # type: ignore[union-attr]
        if kind == "indexed":  # Decode maps to an index (8.9.5.2)
            if values != [0.0, float(maximum)]:
                low, high = values
                samples = _map(samples, width, 1, bits, bits, [
                    [min(maximum, max(0, math.floor(low + v * (high - low) / maximum + 0.5))) for v in range(maximum + 1)]])
        elif values == [1.0, 0.0] * n:  # inverted: exact at the same depth
            samples = _map(samples, width, n, bits, bits, [[maximum - v for v in range(maximum + 1)]] * n)
        elif values != [0.0, 1.0] * n:  # anything else: written with 8 bits a component (16 stays 16)
            out_bits = 16 if bits == 16 else 8
            if bits < 8 and not lookups.room(width * n * height):
                return None
            top = (1 << out_bits) - 1
            tables = [[min(top, max(0, math.floor((values[2 * c] + v * (values[2 * c + 1] - values[2 * c]) / maximum)
                                                  * top + 0.5))) for v in range(maximum + 1)] for c in range(n)]
            samples = _map(samples, width, n, bits, out_bits, tables)
            bits = out_bits
            row = (width * n * bits + 7) // 8
    # A stencil mask paints where its sample is 0 (with the default Decode [0 1]):
    # as gray, painted is black, 0, so its samples are already the gray values.

    if kind == "gray":
        return _write_png(width, height, bits, 0, None, samples, row)
    if kind == "indexed":
        return _write_png(width, height, bits, 3, palette, samples, row)
    if kind == "rgb" and bits >= 8:
        return _write_png(width, height, bits, 2, None, samples, row)
    # RGB of 1, 2 or 4 bits, and CMYK: 8-bit RGB.
    if not lookups.room(width * 3 * height):
        return None
    return _write_png(width, height, 8, 2, None, _rgb(kind, samples, width, bits), width * 3)


def _unpack(samples: bytes, count: int, row: int, bits: int, values: Sequence[int]) -> bytes:
    """Samples of 1, 2 or 4 bits, ``count`` of them in a row of ``row`` bytes, each as the byte ``values`` has for it."""
    shifts = range(8 - bits, -1, -bits)
    table = [bytes(values[byte >> shift & (1 << bits) - 1] for shift in shifts) for byte in range(256)]
    out = b"".join(b"".join(map(table.__getitem__, samples[i:i + _BLOCK])) for i in range(0, len(samples), _BLOCK))
    whole = row * 8 // bits
    return out if whole == count else b"".join(out[i:i + count] for i in range(0, len(out), whole))


def _map(samples: bytes, width: int, n: int, bits: int, out_bits: int, tables: list[list[int]]) -> bytes:
    """Each sample through its component's table, from ``bits`` to ``out_bits`` a sample."""
    if bits == 16:
        values = array("H", samples)
        if sys.byteorder == "little":
            values.byteswap()
        for c, table in enumerate(tables):
            values[c::n] = array("H", map(table.__getitem__, values[c::n]))
        if sys.byteorder == "little":
            values.byteswap()
        return values.tobytes()
    row = (width * n * bits + 7) // 8
    if bits == out_bits < 8:  # the same table for all components, so whole bytes can go through one
        table, shifts = tables[0], range(0, 8, bits)
        out = bytearray(samples.translate(bytes(
            sum(table[byte >> shift & (1 << bits) - 1] << shift for shift in shifts) for byte in range(256))))
        spare = -width * n * bits % 8  # at the end of each row
        out[row - 1::row] = out[row - 1::row].translate(bytes(byte >> spare << spare for byte in range(256)))
        return bytes(out)
    if bits < 8:
        samples = _unpack(samples, width * n, row, bits, range(1 << bits))
    out = bytearray(samples)
    for c, table in enumerate(tables):
        out[c::n] = samples[c::n].translate(bytes(table).ljust(256, b"\0"))
    return bytes(out)


def _rgb(kind: str, samples: bytes, width: int, bits: int) -> bytes:
    """Rows of colors as 8-bit RGB. CMYK is converted without color management:
    each of R, G and B is (1 - C)(1 - K) and so on."""
    n = {"gray": 1, "rgb": 3, "cmyk": 4}[kind]
    if bits == 16:
        samples = samples[::2]
    elif bits < 8:
        values = [v * 255 // ((1 << bits) - 1) for v in range(1 << bits)]
        samples = _unpack(samples, width * n, (width * n * bits + 7) // 8, bits, values)
    if kind == "rgb":
        return samples
    out = bytearray(len(samples) // n * 3)
    for i in range(3):
        out[i::3] = samples if kind == "gray" else _over_black(samples[i::4], samples[3::4])
    return bytes(out)


def _over_black(ink: bytes, black: bytes) -> bytes:
    """(1 - ink)(1 - black) of 8-bit samples, rounded."""
    table = _products()
    out = []
    for i in range(0, len(ink), _BLOCK):
        some, k = ink[i:i + _BLOCK], black[i:i + _BLOCK]
        if k.count(k[0]) == len(k):  # often: 0
            out.append(some.translate(table[k[0] << 8:(k[0] << 8) + 256]))
            continue
        pairs = bytearray(2 * len(some))
        pairs[sys.byteorder == "big"::2] = some
        pairs[sys.byteorder == "little"::2] = k
        out.append(bytes(map(table.__getitem__, array("H", bytes(pairs)))))
    return b"".join(out)


@cache
def _products() -> bytes:
    return bytes(((255 - ink) * (255 - black) + 127) // 255 for black in range(256) for ink in range(256))


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def _write_png(width: int, height: int, bits: int, color_type: int, palette: bytes | None, samples: bytes,
               row: int) -> bytes:
    """A PNG (ISO/IEC 15948) of rows already in PNG sample order, each with filter type 0."""
    raw = b"".join(b"\0" + samples[y * row:(y + 1) * row] for y in range(height))
    out = b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, bits, color_type, 0, 0, 0))
    if palette is not None:
        out += _chunk(b"PLTE", palette)
    return out + _chunk(b"IDAT", zlib.compress(raw, 6)) + _chunk(b"IEND", b"")
