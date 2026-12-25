"""Stream filters (decoding), implemented from ISO 32000-1:2008 section 7.4.

Supported: FlateDecode and LZWDecode (both with PNG and TIFF predictors),
ASCIIHexDecode, ASCII85Decode, RunLengthDecode, CCITTFaxDecode, DCTDecode,
JBIG2Decode and JPXDecode; Crypt passes data through, because the reader
decrypts streams before decoding them.
:func:`flate_encode` compresses data for writing.
"""

from __future__ import annotations

import zlib
from collections.abc import Sequence

from . import _ccitt, _jbig2, _jpeg, _jpx
from .errors import PdfSyntaxError, PdfUnsupportedError
from .objects import PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfNull, PdfObject, PdfStream

__all__ = ["decode", "apply_predictor", "flate_encode", "SUPPORTED_FILTERS", "MAX_DECODED_SIZE"]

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

SUPPORTED_FILTERS = ("FlateDecode", "LZWDecode", "ASCIIHexDecode", "ASCII85Decode", "RunLengthDecode",
                     "CCITTFaxDecode", "DCTDecode", "JBIG2Decode", "JPXDecode")

_WHITESPACE = b"\x00\t\n\x0c\r "

#: The most bytes one filter may produce (256 MiB). A few kilobytes of Flate
#: data can expand to gigabytes, so decoding stops here instead of exhausting
#: memory on a hostile file. Pass ``max_size`` to :func:`decode` to change it.
MAX_DECODED_SIZE = 256 * 1024 * 1024
#: The most filters a stream may have. Files use one or two; many streams can share an array of thousands.
MAX_FILTERS = 32


def decode(
    data: bytes,
    filters: PdfObject | None,
    parms: PdfObject | None = None,
    max_size: int = MAX_DECODED_SIZE,
) -> bytes:
    """Apply a stream's filters, in order, to ``data``.

    ``filters`` is the stream's ``Filter`` entry (a name or an array of names)
    and ``parms`` its ``DecodeParms`` entry (a dictionary, or an array with one
    dictionary or null per filter). Both must already be resolved, and so must
    the ``JBIG2Globals`` stream of JBIG2Decode's.

    Raises :class:`PdfSyntaxError` if any filter would produce more than
    ``max_size`` bytes.
    """
    if isinstance(filters, PdfArray) and len(filters) > MAX_FILTERS:
        raise PdfSyntaxError(f"a stream has more than {MAX_FILTERS} filters")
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
        return value[:MAX_FILTERS]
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
    if name == "LZWDecode":
        return apply_predictor(_lzw(data, _int_parm(parms, "EarlyChange", 1), max_size), parms)
    if name == "CCITTFaxDecode":  # 7.4.6, Table 11
        return _ccitt.decode(data, k=_int_parm(parms, "K", 0), end_of_line=_bool_parm(parms, "EndOfLine", False),
                             byte_align=_bool_parm(parms, "EncodedByteAlign", False),
                             columns=_int_parm(parms, "Columns", 1728), rows=_int_parm(parms, "Rows", 0),
                             end_of_block=_bool_parm(parms, "EndOfBlock", True),
                             black_is_1=_bool_parm(parms, "BlackIs1", False), max_size=max_size)
    if name == "DCTDecode":  # 7.4.8, Table 13
        transform = parms.get("ColorTransform") if parms is not None else None
        return _jpeg.decode(data, transform.value if isinstance(transform, PdfInteger) else None, max_size)
    if name == "JBIG2Decode":  # 7.4.7, Table 12
        shared = parms.get("JBIG2Globals") if parms is not None else None
        return _jbig2.decode(data, decode(shared.data, shared.dictionary.get("Filter"),
                                          shared.dictionary.get("DecodeParms"), max_size)
                             if isinstance(shared, PdfStream) else b"", max_size)
    if name == "JPXDecode":  # 7.4.9
        return _jpx.decode(data, max_size)
    raise PdfUnsupportedError(f"the {name} filter is not supported yet")


def _too_large(max_size: int) -> PdfSyntaxError:
    return PdfSyntaxError(f"decoded stream data exceeds {max_size} bytes")


def _check_size(data: bytes, max_size: int) -> bytes:
    if len(data) > max_size:
        raise _too_large(max_size)
    return data


def _flate(data: bytes, max_size: int) -> bytes:
    # One byte more than allowed tells an oversized stream apart.
    return _check_size(inflate(data, max_size + 1), max_size)


def inflate(data: bytes, limit: int) -> bytes:
    """At most ``limit`` (over 0) bytes of zlib data (RFC 1950); what comes after them is ignored.

    Damaged files need what can be read: of data that is cut off, all there is; of data with a
    mistake in it, such as a wrong checksum at the end, what the bytes before the one with the
    mistake give. PdfSyntaxError if that is nothing."""
    try:
        return zlib.decompressobj().decompress(data, limit)
    except zlib.error as e:
        error = e
    # zlib does not say how far it got, so it gets small pieces, and then single bytes of the one that fails.
    out = bytearray()
    inflater = zlib.decompressobj()
    position, size = 0, 4096
    while position < len(data) and len(out) < limit:
        before = inflater.copy() if size > 1 else inflater
        try:
            out += inflater.decompress(data[position:position + size])
            position += size
        except zlib.error:
            if size == 1:
                break
            inflater, size = before, 1
    if not out:
        raise PdfSyntaxError(f"corrupt FlateDecode data: {error}") from None
    return bytes(out[:limit])


def flate_encode(data: bytes) -> bytes:
    """Compress data for a FlateDecode stream (zlib format, RFC 1950)."""
    return zlib.compress(data, 6)


def _lzw(data: bytes, early_change: int, max_size: int) -> bytes:
    """LZWDecode (7.4.4.2): codes of 9 to 12 bits, most significant bit first;
    256 clears the table and 257 ends the data. With ``EarlyChange`` 1 (the
    default) codes grow a bit one entry before the table needs it.

    Each new table entry is one byte longer than an entry already written out,
    so the work is bounded by the output, which ``max_size`` caps.
    """
    early = 0 if early_change == 0 else 1
    table: list[bytes] = [bytes((i,)) for i in range(256)] + [b"", b""]
    out = bytearray()
    width = 9
    previous: bytes | None = None
    buffer = bits = 0
    for byte in data:
        buffer = (buffer << 8) | byte
        bits += 8
        while bits >= width:
            bits -= width
            code = buffer >> bits
            buffer &= (1 << bits) - 1
            if code == 256:
                del table[258:]
                width = 9
                previous = None
                continue
            if code == 257:
                return bytes(out)
            if code < len(table) and code != 256 and code != 257:
                entry = table[code]
                if previous is not None:
                    table.append(previous + entry[:1])
            elif code == len(table) and previous is not None:
                entry = previous + previous[:1]
                table.append(entry)
            else:
                raise PdfSyntaxError(f"corrupt LZWDecode data: code {code} is not in the table")
            out += entry
            if len(out) > max_size:
                raise _too_large(max_size)
            previous = entry
            if len(table) >= 4096:
                del table[4096:]  # full: no entries are added until the next clear
            elif len(table) + early >= 1 << width and width < 12:
                width += 1
    return bytes(out)  # data that ends without code 257, as damaged files do


def _int_parm(parms: PdfDictionary | None, key: str, default: int) -> int:
    value = parms.get(key) if parms is not None else None
    return value.value if isinstance(value, PdfInteger) else default


def _bool_parm(parms: PdfDictionary | None, key: str, default: bool) -> bool:
    value = parms.get(key) if parms is not None else None
    return value.value if isinstance(value, PdfBoolean) else default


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
