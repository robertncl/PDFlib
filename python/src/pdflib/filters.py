"""Stream filters (decoding), implemented from ISO 32000-1:2008 section 7.4.

Supported: FlateDecode (with PNG and TIFF predictors), ASCIIHexDecode,
ASCII85Decode and RunLengthDecode; Crypt passes data through, because the
reader decrypts streams before decoding them. Image codecs (DCTDecode,
JPXDecode, CCITTFaxDecode, JBIG2Decode) and LZWDecode raise
:class:`PdfUnsupportedError`.
"""

from __future__ import annotations

import zlib
from collections.abc import Sequence

from .errors import PdfSyntaxError, PdfUnsupportedError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfNull, PdfObject

__all__ = ["decode", "apply_predictor", "SUPPORTED_FILTERS", "MAX_DECODED_SIZE"]

# Full names and the abbreviations allowed in inline images (8.9.7).
_ALIASES = {
    "Fl": "FlateDecode",
    "AHx": "ASCIIHexDecode",
    "A85": "ASCII85Decode",
    "RL": "RunLengthDecode",
    "LZW": "LZWDecode",
    "DCT": "DCTDecode",
    "CCF": "CCITTFaxDecode",
}

SUPPORTED_FILTERS = ("FlateDecode", "ASCIIHexDecode", "ASCII85Decode", "RunLengthDecode")

_WHITESPACE = b"\x00\t\n\x0c\r "

#: The most bytes one filter may produce (256 MiB). A few kilobytes of Flate
#: data can expand to gigabytes, so decoding stops here instead of exhausting
#: memory on a hostile file. Pass ``max_size`` to :func:`decode` to change it.
MAX_DECODED_SIZE = 256 * 1024 * 1024


def decode(
    data: bytes,
    filters: PdfObject | None,
    parms: PdfObject | None = None,
    max_size: int = MAX_DECODED_SIZE,
) -> bytes:
    """Apply a stream's filters, in order, to ``data``.

    ``filters`` is the stream's ``Filter`` entry (a name or an array of names)
    and ``parms`` its ``DecodeParms`` entry (a dictionary, or an array with one
    dictionary or null per filter). Both must already be resolved.

    Raises :class:`PdfSyntaxError` if any filter would produce more than
    ``max_size`` bytes.
    """
    names = _as_list(filters)
    parm_list = _as_list(parms)
    for i, name in enumerate(names):
        if not isinstance(name, PdfName):
            raise PdfSyntaxError(f"filter is not a name: {name!r}")
        parm = parm_list[i] if i < len(parm_list) else None
        data = _decode_one(data, name.value, parm if isinstance(parm, PdfDictionary) else None, max_size)
    return data


def _as_list(value: PdfObject | None) -> Sequence[PdfObject]:
    if value is None or isinstance(value, PdfNull):
        return ()
    if isinstance(value, PdfArray):
        return list(value)
    return (value,)


def _decode_one(data: bytes, name: str, parms: PdfDictionary | None, max_size: int) -> bytes:
    name = _ALIASES.get(name, name)
    if name == "FlateDecode":
        return apply_predictor(_flate(data, max_size), parms)
    if name == "ASCIIHexDecode":
        return _ascii_hex(data)
    if name == "ASCII85Decode":
        return _ascii85(data, max_size)
    if name == "Crypt":  # decryption has already happened in the reader (7.4.10)
        return data
    if name == "RunLengthDecode":
        return _run_length(data, max_size)
    raise PdfUnsupportedError(f"the {name} filter is not supported yet")


def _too_large(max_size: int) -> PdfSyntaxError:
    return PdfSyntaxError(f"decoded stream data exceeds {max_size} bytes")


def _check_size(data: bytes, max_size: int) -> bytes:
    if len(data) > max_size:
        raise _too_large(max_size)
    return data


def _flate(data: bytes, max_size: int) -> bytes:
    try:
        # A decompressor object returns what it could decode from truncated
        # data instead of failing, which many damaged files need. Asking for
        # one byte more than allowed tells an oversized stream apart.
        out = zlib.decompressobj().decompress(data, max_size + 1)
    except zlib.error as e:
        raise PdfSyntaxError(f"corrupt FlateDecode data: {e}") from None
    return _check_size(out, max_size)


def _int_parm(parms: PdfDictionary | None, key: str, default: int) -> int:
    value = parms.get(key) if parms is not None else None
    return value.value if isinstance(value, PdfInteger) else default


def apply_predictor(data: bytes, parms: PdfDictionary | None) -> bytes:
    """Undo a FlateDecode/LZWDecode predictor (7.4.4.4, Table 8)."""
    predictor = _int_parm(parms, "Predictor", 1)
    if predictor == 1:
        return data
    colors = _int_parm(parms, "Colors", 1)
    bits = _int_parm(parms, "BitsPerComponent", 8)
    columns = _int_parm(parms, "Columns", 1)
    if not 1 <= colors <= 32 or bits not in (1, 2, 4, 8, 16) or not 1 <= columns <= 1 << 24:
        raise PdfSyntaxError("invalid predictor parameters")
    row_length = (colors * bits * columns + 7) // 8
    bpp = max(1, (colors * bits + 7) // 8)  # bytes per complete pixel

    if predictor == 2:
        return _tiff_predictor(data, row_length, colors, bits)
    if 10 <= predictor <= 15:
        return _png_predictor(data, row_length, bpp)
    raise PdfSyntaxError(f"unknown predictor {predictor}")


def _tiff_predictor(data: bytes, row_length: int, colors: int, bits: int) -> bytes:
    if bits != 8:
        raise PdfUnsupportedError(f"TIFF predictor with {bits} bits per component is not supported yet")
    out = bytearray(data[: len(data) - len(data) % row_length])
    for row in range(0, len(out), row_length):
        for i in range(row + colors, row + row_length):
            out[i] = (out[i] + out[i - colors]) & 0xFF
    return bytes(out)


def _png_predictor(data: bytes, row_length: int, bpp: int) -> bytes:
    """Each row starts with a byte naming its PNG filter type (0-4)."""
    stride = row_length + 1
    if len(data) < stride:  # not one complete row; Columns may be huge, so allocate nothing
        return b""
    out = bytearray()
    previous = bytearray(row_length)
    for start in range(0, len(data) - stride + 1, stride):
        kind = data[start]
        row = bytearray(data[start + 1 : start + stride])
        if kind == 0:
            pass
        elif kind == 1:  # Sub
            for i in range(bpp, row_length):
                row[i] = (row[i] + row[i - bpp]) & 0xFF
        elif kind == 2:  # Up
            for i in range(row_length):
                row[i] = (row[i] + previous[i]) & 0xFF
        elif kind == 3:  # Average
            for i in range(row_length):
                left = row[i - bpp] if i >= bpp else 0
                row[i] = (row[i] + ((left + previous[i]) >> 1)) & 0xFF
        elif kind == 4:  # Paeth
            for i in range(row_length):
                a = row[i - bpp] if i >= bpp else 0
                b = previous[i]
                c = previous[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                predicted = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                row[i] = (row[i] + predicted) & 0xFF
        else:
            raise PdfSyntaxError(f"unknown PNG filter type {kind}")
        out += row
        previous = row
    return bytes(out)


def _ascii_hex(data: bytes) -> bytes:
    digits = bytearray()
    for c in data:
        if c == 0x3E:  # '>' ends the data
            break
        if c in _WHITESPACE:
            continue
        if not (0x30 <= c <= 0x39 or 0x41 <= c <= 0x46 or 0x61 <= c <= 0x66):
            raise PdfSyntaxError(f"invalid character {chr(c)!r} in ASCIIHexDecode data")
        digits.append(c)
    if len(digits) % 2:
        digits.append(0x30)
    return bytes.fromhex(digits.decode("ascii"))


def _ascii85(data: bytes, max_size: int) -> bytes:
    out = bytearray()
    group: list[int] = []
    start = 2 if data.lstrip(_WHITESPACE).startswith(b"<~") else 0
    if start:
        data = data.lstrip(_WHITESPACE)
    for c in data[start:]:
        if c in _WHITESPACE:
            continue
        if c == 0x7E:  # '~' starts the '~>' end marker
            break
        if c == 0x7A:  # 'z' stands for four zero bytes
            if group:
                raise PdfSyntaxError("'z' inside an ASCII85 group")
            out += b"\x00\x00\x00\x00"
            if len(out) > max_size:  # checked as it goes: 'z' turns 1 byte into 4
                raise _too_large(max_size)
            continue
        if not 0x21 <= c <= 0x75:
            raise PdfSyntaxError(f"invalid character {chr(c)!r} in ASCII85Decode data")
        group.append(c - 0x21)
        if len(group) == 5:
            out += _a85_group(group, 4)
            group = []
            if len(out) > max_size:
                raise _too_large(max_size)
    if group:
        if len(group) == 1:
            raise PdfSyntaxError("ASCII85 data ends with a single character")
        count = len(group) - 1
        out += _a85_group(group + [84] * (5 - len(group)), count)
    return _check_size(bytes(out), max_size)


def _a85_group(group: list[int], count: int) -> bytes:
    value = 0
    for digit in group:
        value = value * 85 + digit
    if value > 0xFFFFFFFF:
        raise PdfSyntaxError("ASCII85 group out of range")
    return value.to_bytes(4, "big")[:count]


def _run_length(data: bytes, max_size: int) -> bytes:
    out = bytearray()
    i, n = 0, len(data)
    while i < n:
        length = data[i]
        i += 1
        if length == 128:  # end of data
            break
        if length < 128:
            out += data[i : i + length + 1]
            i += length + 1
        else:
            if i >= n:
                break
            out += bytes([data[i]]) * (257 - length)
            i += 1
        if len(out) > max_size:
            raise _too_large(max_size)
    return bytes(out)
