"""Data Matrix barcodes (ISO/IEC 16022), with the error correction ECC 200."""

from __future__ import annotations

from .barcodes import Barcode, gs1_elements, module_runs

# Rows and columns of each symbol, rows and columns of one data region, data codewords, error
# correction codewords in each block, and blocks (ISO/IEC 16022, table 7).
_SQUARE = (
    (10, 10, 8, 8, 3, 5, 1), (12, 12, 10, 10, 5, 7, 1), (14, 14, 12, 12, 8, 10, 1), (16, 16, 14, 14, 12, 12, 1),
    (18, 18, 16, 16, 18, 14, 1), (20, 20, 18, 18, 22, 18, 1), (22, 22, 20, 20, 30, 20, 1),
    (24, 24, 22, 22, 36, 24, 1), (26, 26, 24, 24, 44, 28, 1), (32, 32, 14, 14, 62, 36, 1),
    (36, 36, 16, 16, 86, 42, 1), (40, 40, 18, 18, 114, 48, 1), (44, 44, 20, 20, 144, 56, 1),
    (48, 48, 22, 22, 174, 68, 1), (52, 52, 24, 24, 204, 42, 2), (64, 64, 14, 14, 280, 56, 2),
    (72, 72, 16, 16, 368, 36, 4), (80, 80, 18, 18, 456, 48, 4), (88, 88, 20, 20, 576, 56, 4),
    (96, 96, 22, 22, 696, 68, 4), (104, 104, 24, 24, 816, 56, 6), (120, 120, 18, 18, 1050, 68, 6),
    (132, 132, 20, 20, 1304, 62, 8), (144, 144, 22, 22, 1558, 62, 10),
)
_RECTANGULAR = (
    (8, 18, 6, 16, 5, 7, 1), (8, 32, 6, 14, 10, 11, 1), (12, 26, 10, 24, 16, 14, 1), (12, 36, 10, 16, 22, 18, 1),
    (16, 36, 14, 16, 32, 24, 1), (16, 48, 14, 22, 49, 28, 1),
)

_FNC1 = 256  # stands for the function character among the character codes
_ASCII, _C40, _TEXT, _X12, _EDIFACT, _BYTES = range(6)  # the encodation schemes, in the order ties are broken in
_TRIPLES = (_C40, _TEXT, _X12)  # those with three values in two codewords
_LATCH = {_C40: 230, _TEXT: 239, _X12: 238, _EDIFACT: 240, _BYTES: 231}
_UNLATCH = 254
_PAD = 129
_INF = 1 << 30


class DataMatrix(Barcode):
    """A Data Matrix symbol of ``data``: text or bytes.

    The smallest symbol that holds the data is used: a square one, or with
    ``rectangular`` one that is wider than tall (up to 49 codewords). Text
    outside ISO 8859-1 is encoded as UTF-8, and the symbol says so."""

    def __init__(self, data: str | bytes, *, rectangular: bool = False) -> None:
        prefix: list[int] = []
        if isinstance(data, str):
            self.text = data
            try:
                codes = list(data.encode("latin-1"))
            except UnicodeEncodeError:
                codes = list(data.encode("utf-8"))
                prefix = [241, 27]  # an extended channel interpretation: 26 is UTF-8
        elif isinstance(data, (bytes, bytearray)):
            self.text = data.decode("latin-1")
            codes = list(data)
        else:
            raise TypeError("Data Matrix data is text or bytes")
        if not codes:
            raise ValueError("a Data Matrix symbol needs at least one character")
        self._encode(prefix, codes, rectangular)

    @classmethod
    def gs1(cls, data: str, *, rectangular: bool = False) -> "DataMatrix":
        """A GS1 DataMatrix symbol. ``data`` is written as people read it, with
        the application identifiers in parentheses:
        ``"(01)09501101530003(17)271231(10)AB-123"``."""
        barcode = cls.__new__(cls)
        codes: list[int] = []
        for element, last in gs1_elements(data):
            codes += map(ord, element)
            if not last:
                codes.append(_FNC1)
        barcode.text = data
        barcode._encode([232], codes, rectangular)
        return barcode

    def _encode(self, prefix: list[int], codes: list[int], rectangular: bool) -> None:
        if len(codes) <= 3200:  # digits, two in a codeword, are the most that fit
            words = _shortest(codes, prefix)
            for size in _RECTANGULAR if rectangular else _SQUARE:
                fitted = words.fitted(size[4])
                if fitted is not None:
                    self.modules = _symbol(_with_correction(fitted, size), size)
                    return
        raise ValueError("too much data for a " + ("rectangular " if rectangular else "") + "Data Matrix symbol")

    @property
    def columns(self) -> int:
        return len(self.modules[0])

    @property
    def rows(self) -> int:
        return len(self.modules)

    def _default_height(self, width: float) -> float:
        return width * self.rows / self.columns

    def _runs(self) -> list[tuple[int, int, int]]:
        return module_runs(self.modules)


# -- Encodation (5.2) ----------------------------------------------------------

def _values(scheme: int, code: int) -> tuple[int, ...] | None:
    """The values of a character in C40, Text or X12 (tables 3 to 5), or None if X12 lacks it."""
    if scheme == _X12:
        if code in (13, 42, 62):
            return ({13: 0, 42: 1, 62: 2}[code],)
        if code == 32:
            return (3,)
        if 48 <= code <= 57:
            return (code - 44,)
        return (code - 51,) if 65 <= code <= 90 else None
    if code == _FNC1:
        return (1, 27)
    if code > 127:
        return (1, 30) + _values(scheme, code - 128)  # type: ignore[operator]
    if code == 32:
        return (3,)
    if 48 <= code <= 57:
        return (code - 44,)
    letters = 65 if scheme == _C40 else 97
    if letters <= code < letters + 26:
        return (code - letters + 14,)
    if code < 32:
        return (0, code)
    if code <= 47:
        return (1, code - 33)
    if code <= 64:
        return (1, code - 43)
    if 91 <= code <= 95:
        return (1, code - 69)
    return (2, code - 96 if code >= 96 else code - 64)


def _shortest(codes: list[int], prefix: list[int]) -> "_Words":
    """``prefix`` and the codewords of ``codes``, as few as the schemes allow."""
    n = len(codes)
    # Backwards, for codes[i:]: ascii_cost[i] is the fewest codewords from the ASCII scheme, and choice[i]
    # the scheme to go on in; triples[s][i][p] the fewest in scheme s when p values wait for a triple,
    # and quads[i][p] the same for EDIFACT, which has four characters in three codewords.
    ascii_cost = [0] * (n + 1)
    choice = [_ASCII] * (n + 1)
    until = [n] * (n + 1)  # where a run of bytes that starts here ends
    values = {s: [_values(s, c) for c in codes] for s in _TRIPLES}
    triples = {s: [[_INF] * 3 for _ in range(n)] + [[0, _INF, _INF if s == _X12 else 2]] for s in _TRIPLES}
    leave = {s: [False] * (n + 1) for s in _TRIPLES}  # whether to unlatch here
    quads = [[_INF] * 4 for _ in range(n)] + [[0, 2, 3, 3]]
    leave_quads = [[False] * 4 for _ in range(n + 1)]
    stop = n  # the next function character: a run of bytes cannot hold it
    far = (_INF, n)  # the least of ascii_cost[j] + j for i + 250 <= j <= stop, and that j
    for i in range(n - 1, -1, -1):
        if codes[i] == _FNC1:
            stop, far = i, (_INF, i)
            best = 1 + ascii_cost[i + 1]
        elif _is_pair(codes, i):
            best = 1 + ascii_cost[i + 2]
        else:
            best = (1 if codes[i] < 128 else 2) + ascii_cost[i + 1]
        kind = _ASCII
        for s in _TRIPLES:
            v = values[s][i]
            if v is not None:
                here, following = triples[s][i], triples[s][i + 1]
                for p in range(3):
                    here[p] = min(_INF, (p + len(v)) // 3 * 2 + following[(p + len(v)) % 3])
                if 1 + here[0] < best:
                    best, kind = 1 + here[0], s
        if 32 <= codes[i] <= 94:
            following = quads[i + 1]
            quads[i] = [following[1], following[2], following[3], 3 + following[0]]
            if 1 + quads[i][0] < best:
                best, kind = 1 + quads[i][0], _EDIFACT
        if i + 250 <= stop and ascii_cost[i + 250] + i + 250 <= far[0]:
            far = (ascii_cost[i + 250] + i + 250, i + 250)
        total, end = far[0] + 3 - i, far[1]
        for j in range(i + 1, min(stop, i + 249) + 1):
            if 2 + j - i + ascii_cost[j] < total:
                total, end = 2 + j - i + ascii_cost[j], j
        if total < best:
            best, kind, until[i] = total, _BYTES, end
        ascii_cost[i], choice[i] = best, kind
        for s in _TRIPLES:
            if 1 + best < triples[s][i][0]:
                triples[s][i][0], leave[s][i] = 1 + best, True
        for p, unlatch in enumerate((1, 2, 3, 3)):
            if unlatch + best < quads[i][p]:
                quads[i][p], leave_quads[i][p] = unlatch + best, True
    out = _Words(list(prefix))
    words = out.words
    i = 0
    while i < n:
        scheme = choice[i]
        if scheme == _ASCII:
            i += _ascii(codes, i, words)
            continue
        words.append(_LATCH[scheme])
        if scheme == _BYTES:
            end = until[i]
            run = codes[i:end]
            for value in ([len(run)] if len(run) < 250 else [len(run) // 250 + 249, len(run) % 250]) + run:
                words.append((value + 149 * (len(words) + 1) % 255 + 1) % 256)
            i = end
            continue
        waiting: list[int] = []
        if scheme == _EDIFACT:
            while i < n and not leave_quads[i][len(waiting)]:
                waiting.append(codes[i] & 63)
                i += 1
                if len(waiting) == 4:
                    words += _quad(waiting)
                    waiting.clear()
                if not waiting:
                    out.mark(codes, i, 2)
            if waiting or i < n:
                words += _quad(waiting + [31] + [0] * (3 - len(waiting)))[:min(3, len(waiting) + 1)]
            else:
                out.unlatch = 31 << 2
            continue
        while i < n and (waiting or not leave[scheme][i]):
            waiting += values[scheme][i]  # type: ignore[arg-type]
            i += 1
            while len(waiting) >= 3:
                words += _triple(waiting)
                del waiting[:3]
            if not waiting:
                out.mark(codes, i, 1)
        if waiting:
            words += _triple(waiting + [0])
        if i < n:
            words.append(_UNLATCH)
        else:
            out.unlatch = _UNLATCH
    return out


class _Words:
    """The codewords of some data, before padding."""

    def __init__(self, words: list[int]) -> None:
        self.words = words
        self.unlatch: int | None = None  # what must come before padding
        # Where the last scheme had no value waiting, and the codewords there and after it if the rest
        # is ASCII. If no more than ``_room`` codewords of the symbol are left there, a reader goes
        # back to ASCII by itself.
        self._at = 0
        self._rest: list[int] | None = None
        self._room = 0

    def mark(self, codes: list[int], i: int, room: int) -> None:
        self._rest = None
        if len(codes) - i <= 4:
            self._at, self._room, self._rest = len(self.words), room, []
            while i < len(codes):
                i += _ascii(codes, i, self._rest)

    def fitted(self, count: int) -> list[int] | None:
        """The ``count`` codewords of a symbol, with padding (5.2.3), or None if they do not fit."""
        words = list(self.words)
        if self._rest is not None and self._at + len(self._rest) <= count <= self._at + self._room \
                and (self._rest or self._room == 2):
            words[self._at:] = self._rest
        elif len(words) > count:
            return None
        elif self.unlatch is not None and len(words) < count:
            words.append(self.unlatch)
        if len(words) < count:
            words.append(_PAD)
        while len(words) < count:
            value = _PAD + 149 * (len(words) + 1) % 253 + 1
            words.append(value if value <= 254 else value - 254)
        return words


def _ascii(codes: list[int], i: int, words: list[int]) -> int:
    """Add the next character, or two digits, in the ASCII scheme. Returns how many it was."""
    if codes[i] == _FNC1:
        words.append(232)
    elif _is_pair(codes, i):
        words.append((codes[i] - 48) * 10 + codes[i + 1] - 48 + 130)
        return 2
    elif codes[i] < 128:
        words.append(codes[i] + 1)
    else:
        words += [235, codes[i] - 127]
    return 1


def _is_pair(codes: list[int], i: int) -> bool:
    return i + 1 < len(codes) and 48 <= codes[i] <= 57 and 48 <= codes[i + 1] <= 57


def _triple(values: list[int]) -> tuple[int, int]:
    return divmod(1600 * values[0] + 40 * values[1] + values[2] + 1, 256)


def _quad(values: list[int]) -> list[int]:
    bits = values[0] << 18 | values[1] << 12 | values[2] << 6 | values[3]
    return [bits >> 16, bits >> 8 & 255, bits & 255]


# -- Error correction (5.7) ----------------------------------------------------

_EXP = [1] * 510  # powers of 2 in GF(256) with the polynomial x^8 + x^5 + x^3 + x^2 + 1
for _i in range(1, 510):
    _EXP[_i] = _EXP[_i - 1] * 2 ^ (0x12D if _EXP[_i - 1] & 128 else 0)
_LOG = [0] * 256
for _i in range(255):
    _LOG[_EXP[_i]] = _i


def _with_correction(words: list[int], size: tuple[int, ...]) -> list[int]:
    """``words`` and their error correction codewords. The codewords of the
    blocks take turns."""
    degree, blocks = size[5], size[6]
    generator = [1]
    for i in range(1, degree + 1):  # times (x + 2^i); the highest power first
        generator = [a ^ (_EXP[_LOG[b] + i] if b else 0) for a, b in zip(generator + [0], [0] + generator)]
    out = words + [0] * (degree * blocks)
    for block in range(blocks):
        rest = [0] * degree
        for word in words[block::blocks]:
            factor = word ^ rest[0]
            rest = rest[1:] + [0]
            if factor:
                for k in range(degree):
                    rest[k] ^= _EXP[_LOG[generator[k + 1]] + _LOG[factor]]
        first = len(words) + (block - len(words)) % blocks
        out[first::blocks] = rest
    return out


# -- Placement (annex F) -------------------------------------------------------

# The modules of a codeword from its highest bit, as rows and columns from the lowest bit's module.
_SHAPE = ((-2, -2), (-2, -1), (-1, -2), (-1, -1), (-1, 0), (0, -2), (0, -1), (0, 0))
# The four shapes in the corners, from the edges: a negative number counts from the end.
_CORNERS = (
    ((-1, 0), (-1, 1), (-1, 2), (0, -2), (0, -1), (1, -1), (2, -1), (3, -1)),
    ((-3, 0), (-2, 0), (-1, 0), (0, -4), (0, -3), (0, -2), (0, -1), (1, -1)),
    ((-3, 0), (-2, 0), (-1, 0), (0, -2), (0, -1), (1, -1), (2, -1), (3, -1)),
    ((-1, 0), (-1, -1), (0, -3), (0, -2), (0, -1), (1, -3), (1, -2), (1, -1)),
)


def _placed(words: list[int], rows: int, columns: int) -> list[list[bool]]:
    """The codewords in the data modules of a symbol."""
    grid: list[list[bool | None]] = [[None] * columns for _ in range(rows)]
    source = iter(words)

    def put(modules: "list[tuple[int, int]]") -> None:
        word = next(source)
        for bit, (row, column) in enumerate(modules):
            grid[row][column] = word >> (7 - bit) & 1 == 1

    def corner(shape: int) -> None:
        put([(row % rows, column % columns) for row, column in _CORNERS[shape]])

    def place(row: int, column: int) -> None:
        if not (0 <= row < rows and 0 <= column < columns) or grid[row][column] is not None:
            return
        modules = []
        for down, right in _SHAPE:
            r, c = row + down, column + right
            if r < 0:  # what leaves at one edge comes back at the other, shifted
                r += rows
                c += 4 - (rows + 4) % 8
            if c < 0:
                c += columns
                r += 4 - (columns + 4) % 8
            modules.append((r, c))
        put(modules)

    row, column = 4, 0
    while row < rows or column < columns:
        if column == 0 and row == rows:
            corner(0)
        elif column == 0 and row == rows - 2 and columns % 4:
            corner(1)
        if column == 0 and row == rows - 2 and columns % 8 == 4:
            corner(2)
        elif column == 2 and row == rows + 4 and columns % 8 == 0:
            corner(3)
        while row >= 0 and column < columns:  # up and to the right
            place(row, column)
            row, column = row - 2, column + 2
        row, column = row + 1, column + 3
        while row < rows and column >= 0:  # down and to the left
            place(row, column)
            row, column = row + 2, column - 2
        row, column = row + 3, column + 1
    if grid[rows - 1][columns - 1] is None:  # a corner that no codeword reaches
        grid[rows - 1][columns - 1] = grid[rows - 2][columns - 2] = True
    return [[bool(module) for module in line] for line in grid]


def _symbol(words: list[int], size: tuple[int, ...]) -> list[list[bool]]:
    """The modules: the data, in regions with a finder pattern round each."""
    rows, columns, height, width = size[:4]
    data = _placed(words, rows // (height + 2) * height, columns // (width + 2) * width)
    modules = []
    for row in range(rows):
        across, r = divmod(row, height + 2)
        line = []
        for column in range(columns):
            along, c = divmod(column, width + 2)
            if c == 0 or r == height + 1:
                line.append(True)
            elif r == 0:
                line.append(c % 2 == 0)
            elif c == width + 1:
                line.append(r % 2 == 1)
            else:
                line.append(data[across * height + r - 1][along * width + c - 1])
        modules.append(line)
    return modules
