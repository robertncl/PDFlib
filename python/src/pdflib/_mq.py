"""The adaptive binary arithmetic decoder of JBIG2 and JPEG 2000 (ITU-T T.88, annex E,
and T.800, annex C).

A context is a byte: the number of a row of the table of probabilities, times 2, plus
the more probable symbol.
"""

from __future__ import annotations

from .errors import PdfSyntaxError

__all__: list[str] = []

# T.88, table E.1: the probability, the next row after a more and a less probable symbol, and
# whether the latter also switches which symbol is the more probable.
_ROWS = """
5601 1 1 1  3401 2 6 0  1801 3 9 0  0AC1 4 12 0  0521 5 29 0  0221 38 33 0  5601 7 6 1  5401 8 14 0  4801 9 14 0
3801 10 14 0  3001 11 17 0  2401 12 18 0  1C01 13 20 0  1601 29 21 0  5601 15 14 1  5401 16 14 0  5101 17 15 0
4801 18 16 0  3801 19 17 0  3401 20 18 0  3001 21 19 0  2801 22 19 0  2401 23 20 0  2201 24 21 0  1C01 25 22 0
1801 26 23 0  1601 27 24 0  1401 28 25 0  1201 29 26 0  1101 30 27 0  0AC1 31 28 0  09C1 32 29 0  08A1 33 30 0
0521 34 31 0  0441 35 32 0  02A1 36 33 0  0221 37 34 0  0141 38 35 0  0111 39 36 0  0085 40 37 0  0049 41 38 0
0025 42 39 0  0015 43 40 0  0009 44 41 0  0005 45 42 0  0001 45 43 0  5601 46 46 0
""".split()

#: By context: the probability, and the context after a more and a less probable symbol.
QE: list[int] = []
MORE: list[int] = []
LESS: list[int] = []
for _i in range(0, len(_ROWS), 4):
    for _symbol in (0, 1):
        QE.append(int(_ROWS[_i], 16))
        MORE.append(2 * int(_ROWS[_i + 1]) + _symbol)
        LESS.append(2 * int(_ROWS[_i + 2]) + (_symbol ^ int(_ROWS[_i + 3])))


#: The most bytes to go on for past the end of the data.
_MOST_PAST = 64


class Decoder:
    """Past the end of the data there are 1 bits, as the standards say. An encoder leaves out only a few
    bytes, though, so much more means damage: a few bytes must not cost the work of a large image.

    The register ``c`` has 32 bits, as in the standards. Damaged data can carry out of them."""

    __slots__ = ("data", "position", "a", "c", "left", "past")

    def __init__(self, data: bytes) -> None:
        self.data = data + b"\xff\xff"
        self.position = 0
        self.c = self.data[0] << 16
        self.left = self.past = 0
        self.fill()
        self.c <<= 7
        self.left -= 7
        self.a = 0x8000

    def fill(self) -> None:
        after = self.data[self.position + 1]
        if self.data[self.position] != 0xFF:
            self.position += 1
            self.c += after << 8
            self.left = 8
        elif after > 0x8F:  # a marker: the end
            self.past += 1
            if self.past > _MOST_PAST:
                raise PdfSyntaxError("the arithmetic-coded data is cut off")
            self.c += 0xFF00
            self.left = 8
        else:
            self.position += 1
            self.c += after << 9
            self.left = 7

    def bit(self, contexts: bytearray, i: int) -> int:
        context = contexts[i]
        q = QE[context]
        self.a -= q
        if self.c >> 16 < q:
            if self.a < q:
                symbol = context & 1
                contexts[i] = MORE[context]
            else:
                symbol = context & 1 ^ 1
                contexts[i] = LESS[context]
            self.a = q
        else:
            self.c -= q << 16
            if self.a & 0x8000:
                return context & 1
            if self.a < q:
                symbol = context & 1 ^ 1
                contexts[i] = LESS[context]
            else:
                symbol = context & 1
                contexts[i] = MORE[context]
        while True:
            if self.left == 0:
                self.fill()
            self.a <<= 1
            self.c <<= 1
            self.left -= 1
            if self.a & 0x8000:
                self.c &= 0xFFFFFFFF
                return symbol
