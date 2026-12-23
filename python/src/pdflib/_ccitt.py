"""CCITTFaxDecode (ISO 32000-1:2008, 7.4.6): ITU-T T.4 (Group 3) and T.6
(Group 4) facsimile coding.

- K < 0: pure two-dimensional coding (Group 4);
- K = 0: one-dimensional coding (Group 3, Modified Huffman);
- K > 0: mixed, each line tagged one- or two-dimensional (Group 3 2-D).

The decoded image has one bit per pixel, rows padded to a byte, black as 1
bits with BlackIs1 and as 0 bits without. Decoding stops after Rows lines, at
the end-of-block code (EOFB, or six EOLs) when EndOfBlock is true, or at the
end of the data. A damaged line ends the image there (the lines before it are
kept); uncompressed mode is not supported. Missing lines, up to Rows, are
filled with white.
"""

from __future__ import annotations

from .errors import PdfSyntaxError

# Run-length codes (ITU-T T.4, tables 2 and 3): (bits, run length).
_WHITE = """
00110101 0 000111 1 0111 2 1000 3 1011 4 1100 5 1110 6 1111 7 10011 8 10100 9 00111 10 01000 11 001000 12 000011 13
110100 14 110101 15 101010 16 101011 17 0100111 18 0001100 19 0001000 20 0010111 21 0000011 22 0000100 23 0101000 24
0101011 25 0010011 26 0100100 27 0011000 28 00000010 29 00000011 30 00011010 31 00011011 32 00010010 33 00010011 34
00010100 35 00010101 36 00010110 37 00010111 38 00101000 39 00101001 40 00101010 41 00101011 42 00101100 43
00101101 44 00000100 45 00000101 46 00001010 47 00001011 48 01010010 49 01010011 50 01010100 51 01010101 52
00100100 53 00100101 54 01011000 55 01011001 56 01011010 57 01011011 58 01001010 59 01001011 60 00110010 61
00110011 62 00110100 63
11011 64 10010 128 010111 192 0110111 256 00110110 320 00110111 384 01100100 448 01100101 512 01101000 576
01100111 640 011001100 704 011001101 768 011010010 832 011010011 896 011010100 960 011010101 1024 011010110 1088
011010111 1152 011011000 1216 011011001 1280 011011010 1344 011011011 1408 010011000 1472 010011001 1536
010011010 1600 011000 1664 010011011 1728
"""
_BLACK = """
0000110111 0 010 1 11 2 10 3 011 4 0011 5 0010 6 00011 7 000101 8 000100 9 0000100 10 0000101 11 0000111 12
00000100 13 00000111 14 000011000 15 0000010111 16 0000011000 17 0000001000 18 00001100111 19 00001101000 20
00001101100 21 00000110111 22 00000101000 23 00000010111 24 00000011000 25 000011001010 26 000011001011 27
000011001100 28 000011001101 29 000001101000 30 000001101001 31 000001101010 32 000001101011 33 000011010010 34
000011010011 35 000011010100 36 000011010101 37 000011010110 38 000011010111 39 000001101100 40 000001101101 41
000011011010 42 000011011011 43 000001010100 44 000001010101 45 000001010110 46 000001010111 47 000001100100 48
000001100101 49 000001010010 50 000001010011 51 000000100100 52 000000110111 53 000000111000 54 000000100111 55
000000101000 56 000001011000 57 000001011001 58 000000101011 59 000000101100 60 000001011010 61 000001100110 62
000001100111 63
0000001111 64 000011001000 128 000011001001 192 000001011011 256 000000110011 320 000000110100 384
000000110101 448 0000001101100 512 0000001101101 576 0000001001010 640 0000001001011 704 0000001001100 768
0000001001101 832 0000001110010 896 0000001110011 960 0000001110100 1024 0000001110101 1088 0000001110110 1152
0000001110111 1216 0000001010010 1280 0000001010011 1344 0000001010100 1408 0000001010101 1472 0000001011010 1536
0000001011011 1600 0000001100100 1664 0000001100101 1728
"""
# Make-up codes for long runs, the same for both colors (T.4, table 3a).
_EXTENDED = """
00000001000 1792 00000001100 1856 00000001101 1920 000000010010 1984 000000010011 2048 000000010100 2112
000000010101 2176 000000010110 2240 000000010111 2304 000000011100 2368 000000011101 2432 000000011110 2496
000000011111 2560
"""


def _table(text: str) -> dict[tuple[int, int], int]:
    words = (text + _EXTENDED).split()
    return {(len(bits), int(bits, 2)): int(run) for bits, run in zip(words[::2], words[1::2])}


_RUNS = (_table(_WHITE), _table(_BLACK))  # index 0: white, 1: black

# Two-dimensional mode codes (T.4, table 4): (bits, mode); vertical modes as -3..3.
_PASS, _HORIZONTAL = "P", "H"
_MODES: dict[tuple[int, int], str | int] = {
    (1, 0b1): 0, (3, 0b011): 1, (3, 0b010): -1, (3, 0b001): _HORIZONTAL, (4, 0b0001): _PASS,
    (6, 0b000011): 2, (6, 0b000010): -2, (7, 0b0000011): 3, (7, 0b0000010): -3,
}


class _End(Exception):
    """The data ended, or a line is damaged: the image ends here."""


class _Bits:
    __slots__ = ("data", "pos", "size")

    def __init__(self, data: bytes) -> None:
        self.data, self.pos, self.size = data, 0, len(data) * 8

    def bit(self) -> int:
        if self.pos >= self.size:
            raise _End
        b = (self.data[self.pos >> 3] >> (7 - (self.pos & 7))) & 1
        self.pos += 1
        return b

    def align(self) -> None:
        self.pos = (self.pos + 7) & ~7

    def eol(self) -> bool:
        """Read an EOL (eleven or more 0 bits, then a 1: fill bits are allowed
        before it) if one is next; leave the position as it was if not."""
        p, zeros = self.pos, 0
        while p < self.size and not (self.data[p >> 3] >> (7 - (p & 7))) & 1:
            zeros += 1
            p += 1
        if zeros >= 11 and p < self.size:
            self.pos = p + 1
            return True
        return False


def _run(bits: _Bits, color: int) -> int:
    """One run of ``color``: make-up codes, then a terminating code."""
    table = _RUNS[color]
    total = 0
    while True:
        code = length = 0
        while True:
            code = code << 1 | bits.bit()
            length += 1
            run = table.get((length, code))
            if run is not None:
                break
            if length >= 13:
                raise _End
        total += run
        if run < 64:
            return total


def _line_1d(bits: _Bits, columns: int) -> list[int]:
    """A one-dimensional (Modified Huffman) line: its changing elements."""
    changes: list[int] = []
    position, color = 0, 0
    while position < columns:
        position += _run(bits, color)
        if position > columns:
            raise _End
        changes.append(position)
        color ^= 1
    return changes


def _line_2d(bits: _Bits, columns: int, reference: list[int]) -> list[int]:
    """A two-dimensional line coded against the ``reference`` line's changing
    elements (T.4 4.2.1.3, T.6 2.2)."""
    ref = reference + [columns, columns]
    changes: list[int] = []
    a0, color = -1, 0
    j = 0  # the first change on the reference line right of a0; a0 only grows, so j does too
    while a0 < columns:
        while ref[j] <= a0:
            j += 1
        # b1: the first change right of a0 to the other color (even changes are to black).
        b = j if (j & 1) == color else j + 1
        b1 = ref[b] if b < len(ref) else columns
        b2 = ref[b + 1] if b + 1 < len(ref) else columns
        code = length = 0
        while True:
            code = code << 1 | bits.bit()
            length += 1
            mode = _MODES.get((length, code))
            if mode is not None:
                break
            if length >= 7:
                raise _End  # an extension (uncompressed mode), an EOL, or damage
        if mode == _PASS:
            a0 = b2
        elif mode == _HORIZONTAL:
            a1 = max(a0, 0) + _run(bits, color)
            a2 = a1 + _run(bits, color ^ 1)
            if a2 > columns:
                raise _End
            changes += [a1, a2]
            a0 = a2
        else:
            a1 = b1 + mode  # type: ignore[operator]
            if a1 <= a0 or a1 < 0 or a1 > columns:
                raise _End
            changes.append(a1)
            a0, color = a1, color ^ 1
    return [c for c in changes if c < columns]


def _row(changes: list[int], columns: int, black_is_1: bool) -> bytes:
    """The row's pixels, one bit each, padded to a byte."""
    value, color, start = 0, 0, 0
    for change in [*changes, columns]:
        if color:
            value |= ((1 << (change - start)) - 1) << (columns - change)
        start, color = change, color ^ 1
    if not black_is_1:
        value ^= (1 << columns) - 1
    padding = -columns % 8
    return (value << padding).to_bytes((columns + padding) // 8, "big")


def decode(data: bytes, k: int = 0, end_of_line: bool = False, byte_align: bool = False, columns: int = 1728,
           rows: int = 0, end_of_block: bool = True, black_is_1: bool = False, max_size: int = 1 << 28) -> bytes:
    if not 0 < columns <= max_size * 8 or rows < 0:
        raise PdfSyntaxError("CCITTFaxDecode needs positive Columns and Rows of at least 0")
    row_size = (columns + 7) // 8
    if rows * row_size > max_size:
        raise PdfSyntaxError(f"decoded stream data exceeds {max_size} bytes")
    bits = _Bits(data)
    out = bytearray()
    reference: list[int] = []
    decoded = 0
    try:
        while not rows or decoded < rows:
            if byte_align and (k < 0 or not end_of_line):
                bits.align()
            if k < 0:
                two_d = True
                if end_of_block and bits.eol():
                    break  # EOFB
            else:
                if bits.eol() and end_of_block and k == 0 and bits.eol():
                    break  # RTC: EOLs one after another
                two_d = k > 0 and not bits.bit()  # the tag bit: 1 for a one-dimensional line
                if k > 0 and end_of_block and bits.eol():
                    break  # RTC
            if bits.pos >= bits.size:
                break
            changes = _line_2d(bits, columns, reference) if two_d else _line_1d(bits, columns)
            out += _row(changes, columns, black_is_1)
            if len(out) > max_size:
                raise PdfSyntaxError(f"decoded stream data exceeds {max_size} bytes")
            reference = changes
            decoded += 1
    except _End:
        pass
    if rows and decoded < rows:  # missing lines are white
        out += _row([], columns, black_is_1) * (rows - decoded)
    return bytes(out)


def decode_mmr(data: bytes, columns: int, rows: int) -> tuple[bytes, int]:
    """The bitmap of so many rows that JBIG2 codes as in Group 4 (T.88, 6.2.6), black as 1
    bits, and the number of bytes read, an end-of-block code included if there is one."""
    bits = _Bits(data)
    out = bytearray()
    reference: list[int] = []
    decoded = 0
    try:
        while decoded < rows:
            reference = _line_2d(bits, columns, reference)
            out += _row(reference, columns, True)
            decoded += 1
    except _End:
        pass
    out += bytes((columns + 7) // 8 * (rows - decoded))
    at = bits.pos
    ahead = int.from_bytes(data[at >> 3:(at >> 3) + 4].ljust(4, b"\0"), "big")
    if ahead >> 8 - (at & 7) & 0xFFFFFF == 0x001001:
        at += 24
    return bytes(out), min((at + 7) // 8, len(data))
