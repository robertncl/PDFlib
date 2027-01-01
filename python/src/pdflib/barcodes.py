"""Barcodes: what they share, Code 128 (ISO/IEC 15417) and QR Code (ISO/IEC 18004).

A barcode is computed once, as modules: the bars and spaces of a Code 128
symbol, or the dark and light squares of a QR Code. :meth:`Barcode.shape`
turns them into a :class:`~pdflib.graphics.Shape` of rectangles at any size,
and :meth:`Page.draw_barcode` fills it. Quiet zones (11 modules beside
EAN and UPC, 10 beside other linear barcodes, 4 around a QR Code, 1 around Data
Matrix, 2 around PDF417, and 1/8 inch beside postal barcodes) are not drawn: leave them
clear.
"""

from __future__ import annotations

import re

from .graphics import Shape


class Barcode:
    """A barcode's modules, to draw at any size."""

    text: str  # what the barcode says, as text: the alternate description when it is tagged

    @property
    def columns(self) -> int:
        """The symbol's width in modules."""
        raise NotImplementedError

    @property
    def rows(self) -> int:
        """The symbol's height in modules (1 for a linear barcode)."""
        raise NotImplementedError

    def _runs(self) -> list[tuple[int, int, int]]:
        """The dark modules as runs: (row from the top, first column, length)."""
        raise NotImplementedError

    def _blocks(self) -> list[tuple[int, int, int, int]]:
        """The rectangles to draw: (row from the top, first column, length, height)."""
        return [(row, column, length, 1) for row, column, length in self._runs()]

    def _default_height(self, width: float) -> float:
        """The height of a symbol ``width`` points wide, if none is given."""
        return width

    def shape(self, x: float, y: float, width: float, height: float) -> Shape:
        """The dark modules as rectangles, the symbol's lower-left corner at
        (x, y), ``width`` by ``height`` points."""
        for value, name in ((width, "width"), (height, "height")):
            if not isinstance(value, (int, float)) or not value > 0 or value == float("inf"):
                raise ValueError(f"{name} must be a positive finite number")
        shape = Shape()
        module_width = width / self.columns
        module_height = height / self.rows
        for row, column, length, rows in self._blocks():
            shape.rect(x + column * module_width, y + (self.rows - rows - row) * module_height,
                       length * module_width, rows * module_height)
        return shape


def module_runs(modules: list[list[bool]]) -> list[tuple[int, int, int]]:
    """The dark modules of a matrix as runs."""
    runs = []
    for row, line in enumerate(modules):
        column = 0
        while column < len(line):
            if line[column]:
                start = column
                while column < len(line) and line[column]:
                    column += 1
                runs.append((row, start, column - start))
            else:
                column += 1
    return runs


NORMAL, GUARD, ADDON = 0, 1, 2  # how far a bar reaches when there is text: guards go down into it


class LinearBarcode(Barcode):
    """A barcode of one row: bars and spaces of different widths."""

    def __init__(self) -> None:
        self.widths: list[int] = []  # bars and spaces, alternately, from a bar, in modules
        self._reach: list[int] = []  # NORMAL, GUARD or ADDON for each of them
        self._columns = 0
        # The text to write: what, the column of its center, the columns it has room in, and whether
        # it goes above the bars.
        self._pieces: list[tuple[str, float, int, bool]] = []

    def _add(self, widths: str, reach: int = NORMAL) -> None:
        for w in map(int, widths):
            self.widths.append(w)
            self._reach.append(reach)
            self._columns += w

    def _add_elements(self, pattern: str, wide: int) -> None:
        """Add narrow (0) and wide (1) elements."""
        self._add("".join(str(wide) if c == "1" else "1" for c in pattern))

    def _caption(self) -> None:
        """The whole text in the middle; what cannot be written is a space."""
        written = "".join(c if 32 <= ord(c) < 127 else " " for c in self.text)
        self._pieces.append((written, self.columns / 2, self.columns, False))

    @property
    def columns(self) -> int:
        return self._columns

    @property
    def rows(self) -> int:
        return 1

    def _runs(self) -> list[tuple[int, int, int]]:
        return [(0, column, w) for column, w, _ in self._bars()]

    def _bars(self) -> list[tuple[int, int, int]]:
        """Each bar: its first column, its width and its reach."""
        bars = []
        column = 0
        for i, w in enumerate(self.widths):
            if i % 2 == 0:
                bars.append((column, w, self._reach[i]))
            column += w
        return bars

    def _default_height(self, width: float) -> float:
        return max(0.15 * width, 18)

    def _default_size(self, width: float) -> float:
        """The font size of the text, if none is given and there is room for it."""
        return 10

    def _shape_above_text(self, x: float, y: float, width: float, height: float, room: float) -> Shape:
        """The bars with ``room`` points left for the text: below them, and above those of an add-on."""
        module = width / self.columns
        shape = Shape()
        for column, w, reach in self._bars():
            bottom, top = y + room, y + height
            if reach != NORMAL:
                bottom -= min(5 * module, room)
            if reach == ADDON:
                top -= room
            shape.rect(x + column * module, bottom, w * module, top - bottom)
        return shape


def gs1_check_digit(digits: str) -> str:
    """The check digit of all GS1 numbers: weights 3 and 1 from the right, modulo 10."""
    total = 0
    for i, c in enumerate(reversed(digits)):
        total += int(c) * (3 if i % 2 == 0 else 1)
    return str(-total % 10)


# -- Code 128 ------------------------------------------------------------------

# The widths of the bars and spaces of each symbol value, alternately, starting with a bar
# (ISO/IEC 15417, table 1): values 0-102, then Start A, Start B, Start C, and Stop.
_PATTERNS = (
    "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312", "132212", "221213",
    "221312", "231212", "112232", "122132", "122231", "113222", "123122", "123221", "223211", "221132",
    "221231", "213212", "223112", "312131", "311222", "321122", "321221", "312212", "322112", "322211",
    "212123", "212321", "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
    "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121", "313121", "211331",
    "231131", "213113", "213311", "213131", "311123", "311321", "331121", "312113", "312311", "332111",
    "314111", "221411", "431111", "111224", "111422", "121124", "121421", "141122", "141221", "112214",
    "112412", "122114", "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
    "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112", "421211", "212141",
    "214121", "412121", "111143", "111341", "131141", "114113", "114311", "411113", "411311", "113141",
    "114131", "311141", "411131", "211412", "211214", "211232", "2331112",
)
_START = {"A": 103, "B": 104, "C": 105}
_STOP = 106
_SHIFT = 98
_FNC1 = 102  # in all three code sets
_FNC1_CODE = 128  # stands for it among the character codes
_SWITCH = {("A", "B"): 100, ("A", "C"): 99, ("B", "A"): 101, ("B", "C"): 99, ("C", "A"): 101, ("C", "B"): 100}


def _value(code_set: str, ch: int) -> int | None:
    """The value of the character ``ch`` in code set A or B, or None if the set lacks it."""
    if code_set == "A":
        if 32 <= ch <= 95:
            return ch - 32
        return ch + 64 if ch < 32 else None
    return ch - 32 if 32 <= ch <= 127 else None


class Code128(LinearBarcode):
    """A Code 128 barcode of ``data``: ASCII characters (0 to 127).

    The code sets are chosen to make the symbol as short as possible: runs of
    digits go in pairs in code set C, and a lone character of the other set is
    shifted rather than switched to."""

    def __init__(self, data: str) -> None:
        super().__init__()
        if not isinstance(data, str):
            raise TypeError("Code 128 data is a string")
        if not data:
            raise ValueError("Code 128 needs at least one character")
        if len(data) > 10000:
            raise ValueError("Code 128 data is limited to 10,000 characters")
        codes = [ord(c) for c in data]
        if any(c > 127 for c in codes):
            raise ValueError("Code 128 encodes ASCII characters only")
        self._encode(data, codes)

    def _encode(self, text: str, codes: list[int]) -> None:
        self.text = text
        self.values = _encode128(codes)
        for value in self.values:
            self._add(_PATTERNS[value])
        self._caption()

    @classmethod
    def gs1(cls, data: str) -> "Code128":
        """A GS1-128 barcode, as on cartons and pallets. ``data`` is written as
        people read it, with the application identifiers in parentheses:
        ``"(01)09501101530003(17)271231(10)AB-123"``."""
        barcode = cls.__new__(cls)
        LinearBarcode.__init__(barcode)
        codes = [_FNC1_CODE]
        for element, last in gs1_elements(data):
            codes += map(ord, element)
            if not last:
                codes.append(_FNC1_CODE)
        if len(codes) - codes.count(_FNC1_CODE) > 48:
            raise ValueError("a GS1-128 barcode holds at most 48 characters")
        barcode._encode(data, codes)
        return barcode


# The length of application identifier and value together where it is fixed, by the first two digits
# (GS1 General Specifications, "Element strings with predefined length"). The others end with FNC1.
_GS1_LENGTHS = {"00": 20, "01": 16, "02": 16, "03": 16, "04": 18, "20": 4, "41": 16,
                **{str(i): 8 for i in range(11, 20)}, **{str(i): 10 for i in range(31, 37)}}
_GS1_CHARACTERS = frozenset("!\"%&'()*+,-./0123456789:;<=>?ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz")


def gs1_elements(data: str) -> list[tuple[str, bool]]:
    """The element strings of GS1 data, without the parentheses, each with
    whether nothing need separate it from the next."""
    if not isinstance(data, str):
        raise TypeError("GS1 data is a string")
    if len(data) > 10000:
        raise ValueError("GS1 data is limited to 10,000 characters")
    found = re.split(r"\(([0-9]{2,4})\)", data)
    if found[0] or len(found) < 3:
        raise ValueError('GS1 data starts with an application identifier in parentheses, such as "(01)"')
    elements = []
    for i in range(1, len(found), 2):
        identifier, value = found[i], found[i + 1]
        if not value:
            raise ValueError(f"the application identifier ({identifier}) has no value")
        if any(c not in _GS1_CHARACTERS for c in value):
            raise ValueError(f"the value of ({identifier}) has a character that GS1 does not allow")
        element = identifier + value
        length = _GS1_LENGTHS.get(identifier[:2])
        if length is not None:
            if len(element) != length or any(c not in "0123456789" for c in value):
                raise ValueError(f"the value of ({identifier}) needs {length - len(identifier)} digits")
            if identifier in ("00", "01", "02") and value[-1] != gs1_check_digit(value[:-1]):
                raise ValueError(f"the check digit of ({identifier}) should be {gs1_check_digit(value[:-1])}")
        elements.append((element, length is not None or i + 2 == len(found)))
    return elements


def _encode128(codes: list[int]) -> list[int]:
    """The symbol values: start, data, check and stop, with the fewest symbols."""
    n = len(codes)
    sets = ("C", "B", "A")  # the order ties are broken in
    digit = [48 <= c <= 57 for c in codes]
    # For codes[i:] with code set s current: direct[i][s] is the fewest symbols when the first
    # one encodes data (how[i][s] says how), and cost[i][s] the fewest when it may switch sets
    # first (to switch[i][s], or None). Switching twice in a row is never shorter.
    inf = 1 << 30
    direct = [dict.fromkeys(sets, 0 if i == n else inf) for i in range(n + 1)]
    cost = [dict.fromkeys(sets, 0 if i == n else inf) for i in range(n + 1)]
    how: list[dict[str, str]] = [{} for _ in range(n)]
    switch: list[dict[str, str | None]] = [{} for _ in range(n)]
    for i in range(n - 1, -1, -1):
        for s in sets:
            best, kind = inf, ""
            if codes[i] == _FNC1_CODE:
                best, kind = 1 + cost[i + 1][s], "fnc1"
            elif s == "C":
                if i + 1 < n and digit[i] and digit[i + 1]:
                    best, kind = 1 + cost[i + 2]["C"], "pair"
            elif _value(s, codes[i]) is not None:
                best, kind = 1 + cost[i + 1][s], "char"
            else:
                best, kind = 2 + cost[i + 1][s], "shift"
            direct[i][s], how[i][s] = best, kind
        for s in sets:
            best, target = direct[i][s], None
            for t in sets:
                if t != s and 1 + direct[i][t] < best:
                    best, target = 1 + direct[i][t], t
            cost[i][s], switch[i][s] = best, target
    current = sets[0]
    for s in sets[1:]:  # the start symbol picks the code set
        if direct[0][s] < direct[0][current]:
            current = s
    values = [_START[current]]
    i = 0
    while i < n:
        if i > 0 and switch[i][current] is not None:
            target = switch[i][current]
            assert target is not None
            values.append(_SWITCH[(current, target)])
            current = target
        kind = how[i][current]
        if kind == "pair":
            values.append((codes[i] - 48) * 10 + codes[i + 1] - 48)
            i += 2
        elif kind == "fnc1":
            values.append(_FNC1)
            i += 1
        elif kind == "char":
            values.append(_value(current, codes[i]))  # type: ignore[arg-type]
            i += 1
        else:  # shift: one character of the other of A and B
            values.append(_SHIFT)
            values.append(_value("B" if current == "A" else "A", codes[i]))  # type: ignore[arg-type]
            i += 1
    check = values[0]
    for position, value in enumerate(values[1:], 1):
        check += position * value
    values.append(check % 103)
    values.append(_STOP)
    return values


# -- QR Code -------------------------------------------------------------------

_LEVELS = ("L", "M", "Q", "H")
_LEVEL_BITS = {"L": 1, "M": 0, "Q": 3, "H": 2}  # in the format information (ISO/IEC 18004, table C.1)

# Error correction codewords in each block, and the number of blocks, by level and version 1-40
# (ISO/IEC 18004, table 9).
_EC_PER_BLOCK = {
    "L": (7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28,
          28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
    "M": (10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
          26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28),
    "Q": (13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30,
          28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
    "H": (17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28,
          30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
}
_BLOCKS = {
    "L": (1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8,
          8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25),
    "M": (1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
          17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49),
    "Q": (1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20,
          23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68),
    "H": (1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25,
          25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81),
}

# The centers of the alignment patterns, by version (ISO/IEC 18004, annex E).
_ALIGNMENT = (
    (), (6, 18), (6, 22), (6, 26), (6, 30), (6, 34), (6, 22, 38), (6, 24, 42), (6, 26, 46), (6, 28, 50),
    (6, 30, 54), (6, 32, 58), (6, 34, 62), (6, 26, 46, 66), (6, 26, 48, 70), (6, 26, 50, 74),
    (6, 30, 54, 78), (6, 30, 56, 82), (6, 30, 58, 86), (6, 34, 62, 90), (6, 28, 50, 72, 94),
    (6, 26, 50, 74, 98), (6, 30, 54, 78, 102), (6, 28, 54, 80, 106), (6, 32, 58, 84, 110),
    (6, 30, 58, 86, 114), (6, 34, 62, 90, 118), (6, 26, 50, 74, 98, 122), (6, 30, 54, 78, 102, 126),
    (6, 26, 52, 78, 104, 130), (6, 30, 56, 82, 108, 134), (6, 34, 60, 86, 112, 138),
    (6, 30, 58, 86, 114, 142), (6, 34, 62, 90, 118, 146), (6, 30, 54, 78, 102, 126, 150),
    (6, 24, 50, 76, 102, 128, 154), (6, 28, 54, 80, 106, 132, 158), (6, 32, 58, 84, 110, 136, 162),
    (6, 26, 54, 82, 110, 138, 166), (6, 30, 58, 86, 114, 142, 170),
)

_ALPHANUMERIC = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:"


def _total_codewords(version: int) -> int:
    """All codewords of a version: its modules less the function patterns and the format and
    version information, in bytes."""
    size = 17 + 4 * version
    modules = size * size - 3 * 64 - 2 * (size - 16) - 31  # finders with separators, timing, format + dark
    aligns = len(_ALIGNMENT[version - 1])
    if aligns:
        modules -= 25 * (aligns * aligns - 3) - 10 * (aligns - 2)  # alignment patterns not on the timing
    if version >= 7:
        modules -= 36  # version information
    return modules // 8


class _Bits:
    def __init__(self) -> None:
        self.bits: list[int] = []

    def add(self, value: int, count: int) -> None:
        self.bits.extend((value >> i) & 1 for i in range(count - 1, -1, -1))


# GF(256) with the polynomial x^8 + x^4 + x^3 + x^2 + 1, for the Reed-Solomon codes.
_EXP = [0] * 512
_LOG = [0] * 256
_v = 1
for _i in range(255):
    _EXP[_i] = _v
    _LOG[_v] = _i
    _v <<= 1
    if _v & 0x100:
        _v ^= 0x11D
for _i in range(255, 512):
    _EXP[_i] = _EXP[_i - 255]


def _generator(degree: int) -> list[int]:
    """The coefficients of (x - a^0)(x - a^1)...(x - a^(degree-1)), highest first, without the leading 1."""
    g = [1]
    for i in range(degree):
        nxt = [0] * (len(g) + 1)
        for j, c in enumerate(g):
            nxt[j] ^= c
            if c:
                nxt[j + 1] ^= _EXP[_LOG[c] + i]
        g = nxt
    return g[1:]


def _reed_solomon(data: list[int], degree: int) -> list[int]:
    """The ``degree`` error correction codewords of ``data``: the remainder of data * x^degree
    divided by the generator."""
    generator = _generator(degree)
    remainder = [0] * degree
    for byte in data:
        factor = byte ^ remainder[0]
        remainder = remainder[1:] + [0]
        if factor:
            log = _LOG[factor]
            for i, g in enumerate(generator):
                if g:
                    remainder[i] ^= _EXP[log + _LOG[g]]
    return remainder


def _bch(value: int, generator: int, bits: int) -> int:
    """``value`` followed by the BCH remainder of ``value`` shifted by ``bits``."""
    top = generator.bit_length() - 1
    remainder = value << bits
    while remainder.bit_length() > top:
        remainder ^= generator << (remainder.bit_length() - 1 - top)
    return (value << bits) | remainder


class QRCode(Barcode):
    """A QR Code of ``data``: text, or bytes.

    ``level`` is the error correction level: ``"L"`` (about 7% of the symbol
    can be restored), ``"M"`` (15%), ``"Q"`` (25%) or ``"H"`` (30%). The
    smallest version (size) that holds the data is used. Text of digits only
    is encoded in numeric mode, text of digits, capitals and `` $%*+-./:`` in
    alphanumeric mode, and other text in byte mode: as ISO 8859-1 if it can be,
    otherwise as UTF-8 with an ECI designator (26) saying so."""

    def __init__(self, data: str | bytes, level: str = "M") -> None:
        if level not in _LEVELS:
            raise ValueError(f"level must be L, M, Q or H, got {level!r}")
        if isinstance(data, (bytes, bytearray)):
            self.text = bytes(data).decode("latin-1")
            raw, mode, eci = bytes(data), "byte", False
        elif isinstance(data, str):
            self.text = data
            if data and all("0" <= c <= "9" for c in data):
                raw, mode, eci = data.encode("ascii"), "numeric", False
            elif data and all(c in _ALPHANUMERIC for c in data):
                raw, mode, eci = data.encode("ascii"), "alphanumeric", False
            else:
                try:
                    raw, mode, eci = data.encode("latin-1"), "byte", False
                except UnicodeEncodeError:
                    try:
                        raw, mode, eci = data.encode("utf-8"), "byte", True
                    except UnicodeEncodeError:
                        raise ValueError("QR Code text has an unpaired surrogate") from None
        else:
            raise TypeError("QR Code data is text or bytes")
        if len(raw) > 7089:
            raise ValueError("too much data for a QR Code")
        self.level = level
        for version in range(1, 41):
            capacity = _total_codewords(version) - _EC_PER_BLOCK[level][version - 1] * _BLOCKS[level][version - 1]
            bits = _segment(raw, mode, eci, version)
            if len(bits.bits) <= capacity * 8:
                break
        else:
            raise ValueError(f"too much data for a QR Code at level {level}")
        self.version = version
        self.size = 17 + 4 * version
        codewords = _codewords(bits, capacity, level, version)
        self.mask, self.modules = _symbol(codewords, level, version)

    @property
    def columns(self) -> int:
        return self.size

    @property
    def rows(self) -> int:
        return self.size

    def _runs(self) -> list[tuple[int, int, int]]:
        return module_runs(self.modules)


def _segment(raw: bytes, mode: str, eci: bool, version: int) -> _Bits:
    """The data bits: ECI, mode indicator, character count and the data."""
    group = 0 if version <= 9 else 1 if version <= 26 else 2
    bits = _Bits()
    if eci:
        bits.add(0b0111, 4)
        bits.add(26, 8)  # UTF-8
    if mode == "numeric":
        bits.add(0b0001, 4)
        bits.add(len(raw), (10, 12, 14)[group])
        for i in range(0, len(raw), 3):
            chunk = raw[i:i + 3]
            bits.add(int(chunk), (4, 7, 10)[len(chunk) - 1])
    elif mode == "alphanumeric":
        bits.add(0b0010, 4)
        bits.add(len(raw), (9, 11, 13)[group])
        values = [_ALPHANUMERIC.index(chr(c)) for c in raw]
        for i in range(0, len(values) - 1, 2):
            bits.add(values[i] * 45 + values[i + 1], 11)
        if len(values) % 2:
            bits.add(values[-1], 6)
    else:
        bits.add(0b0100, 4)
        bits.add(len(raw), (8, 16, 16)[group])
        for byte in raw:
            bits.add(byte, 8)
    return bits


def _codewords(bits: _Bits, capacity: int, level: str, version: int) -> list[int]:
    """The data codewords, padded, split into blocks with their error correction, interleaved."""
    data = list(bits.bits)
    data.extend([0] * min(4, capacity * 8 - len(data)))  # the terminator
    data.extend([0] * (-len(data) % 8))
    words = [int("".join(map(str, data[i:i + 8])), 2) for i in range(0, len(data), 8)]
    pad = 0xEC
    while len(words) < capacity:
        words.append(pad)
        pad ^= 0xEC ^ 0x11
    blocks = _BLOCKS[level][version - 1]
    ec = _EC_PER_BLOCK[level][version - 1]
    total = _total_codewords(version)
    short = blocks - total % blocks  # blocks with one data codeword fewer than the others
    short_length = total // blocks - ec
    data_blocks: list[list[int]] = []
    at = 0
    for b in range(blocks):
        length = short_length + (0 if b < short else 1)
        data_blocks.append(words[at:at + length])
        at += length
    ec_blocks = [_reed_solomon(block, ec) for block in data_blocks]
    out = []
    for i in range(short_length + 1):
        for block in data_blocks:
            if i < len(block):
                out.append(block[i])
    for i in range(ec):
        for block in ec_blocks:
            out.append(block[i])
    return out


def _symbol(codewords: list[int], level: str, version: int) -> tuple[int, list[list[bool]]]:
    """Places the function patterns and the codewords, and applies the mask with the lowest
    penalty. Returns the mask and the modules, by row from the top (True is dark)."""
    size = 17 + 4 * version
    dark = [[False] * size for _ in range(size)]
    function = [[False] * size for _ in range(size)]

    def put(row: int, column: int, value: bool) -> None:
        dark[row][column] = value
        function[row][column] = True

    # Finder patterns with their separators, in three corners.
    for top, left in ((0, 0), (0, size - 7), (size - 7, 0)):
        for r in range(-1, 8):
            for c in range(-1, 8):
                row, column = top + r, left + c
                if 0 <= row < size and 0 <= column < size:
                    ring = max(abs(r - 3), abs(c - 3))
                    put(row, column, ring != 2 and ring != 4)
    # Timing patterns.
    for i in range(8, size - 8):
        put(6, i, i % 2 == 0)
        put(i, 6, i % 2 == 0)
    # Alignment patterns, except the three that would overlap a finder.
    centers = _ALIGNMENT[version - 1]
    first, last = (centers[0], centers[-1]) if centers else (0, 0)
    for row in centers:
        for column in centers:
            if (row, column) in ((first, first), (first, last), (last, first)):
                continue
            for r in range(-2, 3):
                for c in range(-2, 3):
                    put(row + r, column + c, max(abs(r), abs(c)) != 1)
    # Reserve the format information, with the dark module, and the version information.
    for i in range(9):
        function[8][i] = function[i][8] = True
    for i in range(8):
        function[8][size - 1 - i] = function[size - 1 - i][8] = True
    put(size - 8, 8, True)
    if version >= 7:
        info = _bch(version, 0x1F25, 12)
        for i in range(18):
            bit = (info >> i) & 1 == 1
            a, b = size - 11 + i % 3, i // 3
            put(b, a, bit)  # left of the top-right finder
            put(a, b, bit)  # above the bottom-left finder
    # The codewords, in two-module columns from the bottom right, up and down in turn.
    bits = [(word >> (7 - i)) & 1 == 1 for word in codewords for i in range(8)]
    index = 0
    right = size - 1
    while right >= 1:
        if right == 6:
            right = 5  # the vertical timing pattern
        upward = (right + 1) & 2 == 0
        for step in range(size):
            row = size - 1 - step if upward else step
            for column in (right, right - 1):
                if not function[row][column]:
                    dark[row][column] = index < len(bits) and bits[index]
                    index += 1
        right -= 2

    best: tuple[int, int, list[list[bool]]] | None = None
    for mask in range(8):
        modules = [row[:] for row in dark]
        for row in range(size):
            for column in range(size):
                if not function[row][column] and _masked(mask, row, column):
                    modules[row][column] = not modules[row][column]
        _format(modules, level, mask)
        penalty = _penalty(modules)
        if best is None or penalty < best[0]:
            best = (penalty, mask, modules)
    assert best is not None
    return best[1], best[2]


def _masked(mask: int, i: int, j: int) -> bool:
    """Whether the mask pattern inverts the module in row i, column j (ISO/IEC 18004, table 10)."""
    if mask == 0:
        return (i + j) % 2 == 0
    if mask == 1:
        return i % 2 == 0
    if mask == 2:
        return j % 3 == 0
    if mask == 3:
        return (i + j) % 3 == 0
    if mask == 4:
        return (i // 2 + j // 3) % 2 == 0
    if mask == 5:
        return (i * j) % 2 + (i * j) % 3 == 0
    if mask == 6:
        return ((i * j) % 2 + (i * j) % 3) % 2 == 0
    return ((i + j) % 2 + (i * j) % 3) % 2 == 0


def _format(modules: list[list[bool]], level: str, mask: int) -> None:
    """Writes the format information, both copies."""
    size = len(modules)
    info = _bch(_LEVEL_BITS[level] << 3 | mask, 0x537, 10) ^ 0x5412
    bit = [(info >> i) & 1 == 1 for i in range(15)]
    # Around the top-left finder: bits 0-7 down column 8 (skipping the timing row), 8-14 along row 8.
    for i in range(6):
        modules[i][8] = bit[i]
    modules[7][8] = bit[6]
    modules[8][8] = bit[7]
    modules[8][7] = bit[8]
    for i in range(9, 15):
        modules[8][14 - i] = bit[i]
    # The second copy: bits 0-7 along row 8 from the right, 8-14 up column 8 from the bottom.
    for i in range(8):
        modules[8][size - 1 - i] = bit[i]
    for i in range(8, 15):
        modules[size - 15 + i][8] = bit[i]


def _penalty(modules: list[list[bool]]) -> int:
    """The mask penalty (ISO/IEC 18004, 7.8.3): runs, blocks, finder-like patterns, balance."""
    size = len(modules)
    penalty = 0
    columns = [[modules[r][c] for r in range(size)] for c in range(size)]
    for line in (*modules, *columns):
        run = 1
        for i in range(1, size + 1):
            if i < size and line[i] == line[i - 1]:
                run += 1
            else:
                if run >= 5:
                    penalty += 3 + run - 5
                run = 1
        # 1:1:3:1:1 dark-light-dark-dark-dark-light-dark, with four light modules on a side.
        for i in range(size - 6):
            if line[i] and not line[i + 1] and line[i + 2] and line[i + 3] and line[i + 4] \
                    and not line[i + 5] and line[i + 6]:
                before = not any(line[max(0, i - 4):i])
                after = not any(line[i + 7:i + 11])
                if before or after:
                    penalty += 40
    for r in range(size - 1):
        for c in range(size - 1):
            v = modules[r][c]
            if modules[r][c + 1] == v and modules[r + 1][c] == v and modules[r + 1][c + 1] == v:
                penalty += 3
    dark = sum(sum(row) for row in modules)
    total = size * size
    penalty += 10 * (abs(20 * dark - 10 * total) // total)
    return penalty
