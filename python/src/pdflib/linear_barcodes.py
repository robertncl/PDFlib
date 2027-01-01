"""Linear barcodes: EAN and UPC (ISO/IEC 15420), Code 39 (ISO/IEC 16388),
Interleaved 2 of 5 (ISO/IEC 16390), Codabar (EN 798) and MSI.

Each is a row of bars and spaces whose widths are whole numbers of modules.
:meth:`Page.draw_barcode` draws them, with their text below if it is given a
font."""

from __future__ import annotations

from .barcodes import ADDON, GUARD, NORMAL, LinearBarcode, gs1_check_digit

_MAX_LENGTH = 10000


def _digits(data: str, name: str) -> str:
    if not isinstance(data, str):
        raise TypeError(f"{name} data is a string of digits")
    if not data or any(c not in "0123456789" for c in data):
        raise ValueError(f"{name} encodes digits only")
    if len(data) > _MAX_LENGTH:
        raise ValueError(f"{name} data is limited to 10,000 characters")
    return data


# -- EAN and UPC ---------------------------------------------------------------

# The widths of space, bar, space, bar of each digit in number set A (ISO/IEC 15420, table 1).
# Set B is the same backwards, and set C the same with bars and spaces exchanged.
_SET_A = ("3211", "2221", "2122", "1411", "1132", "1231", "1114", "1312", "1213", "3112")
# Which of the six left digits are in set B, by the digit that is not drawn as bars.
_EAN13_SETS = ("AAAAAA", "AABABB", "AABBAB", "AABBBA", "ABAABB", "ABBAAB", "ABBBAA", "ABABAB", "ABABBA", "ABBABA")
# The same for UPC-E with number system 0, by the check digit; with number system 1, A and B change places.
_UPCE_SETS = ("BBBAAA", "BBABAA", "BBAABA", "BBAAAB", "BABBAA", "BAABBA", "BAAABB", "BABABA", "BABAAB", "BAABAB")
_ADDON2_SETS = ("AA", "AB", "BA", "BB")
_ADDON5_SETS = ("BBAAA", "BABAA", "BAABA", "BAAAB", "ABBAA", "AABBA", "AAABB", "ABABA", "ABAAB", "AABAB")
_ADDON_GAP = 9  # modules between a symbol and its add-on: 7 to 12 are allowed


def _complete(data: str, length: int, name: str) -> str:
    """``data`` with its check digit, which is added or checked."""
    _digits(data, name)
    if len(data) not in (length - 1, length):
        raise ValueError(f"{name} needs {length - 1} digits, or {length} with the check digit")
    check = gs1_check_digit(data[:length - 1])
    if len(data) == length and data[-1] != check:
        raise ValueError(f"the check digit of {data} should be {check}")
    return data[:length - 1] + check


class RetailBarcode(LinearBarcode):
    """What the EAN and UPC symbols share."""

    def __init__(self, digits: str, addon: str | None) -> None:
        super().__init__()
        self.text = digits if addon is None else f"{digits} {addon}"
        self.digits = digits
        self.addon = addon

    def _digit(self, digit: str, number_set: str, reach: int = NORMAL) -> None:
        widths = _SET_A[int(digit)]
        self._add(widths[::-1] if number_set == "B" else widths, reach)

    def _finish(self) -> None:
        """The add-on symbol of two or five digits, if there is one."""
        addon = self.addon
        if addon is None:
            return
        if not isinstance(addon, str) or len(addon) not in (2, 5) or any(c not in "0123456789" for c in addon):
            raise ValueError("an add-on is a string of 2 or 5 digits")
        self._add(str(_ADDON_GAP), ADDON)
        start = self.columns
        self._add("112", ADDON)
        if len(addon) == 2:
            sets = _ADDON2_SETS[int(addon) % 4]
        else:
            odd = int(addon[0]) + int(addon[2]) + int(addon[4])
            sets = _ADDON5_SETS[(3 * odd + 9 * (int(addon[1]) + int(addon[3]))) % 10]
        for i, digit in enumerate(addon):
            if i:
                self._add("11", ADDON)
            self._digit(digit, sets[i], ADDON)
        self._pieces.append((addon, (start + self.columns) / 2, self.columns - start, True))

    def _default_height(self, width: float) -> float:
        return 70 * width / self.columns

    def _default_size(self, width: float) -> float:
        return 11 * width / self.columns


class EAN13(RetailBarcode):
    """An EAN-13 barcode, as on products in shops, of 12 digits or of 13 with
    the check digit. ``addon`` is the two or five digits of an add-on symbol,
    as on magazines and books."""

    def __init__(self, data: str, addon: str | None = None) -> None:
        super().__init__(_complete(data, 13, "EAN-13"), addon)
        digits = self.digits
        self._add("111", GUARD)
        for digit, number_set in zip(digits[1:7], _EAN13_SETS[int(digits[0])]):
            self._digit(digit, number_set)
        self._add("11111", GUARD)
        for digit in digits[7:]:
            self._digit(digit, "C")
        self._add("111", GUARD)
        self._pieces += [(digits[0], -6, 7, False), (digits[1:7], 24, 42, False), (digits[7:], 71, 42, False)]
        self._finish()


class EAN8(RetailBarcode):
    """An EAN-8 barcode of 7 digits, or of 8 with the check digit."""

    def __init__(self, data: str, addon: str | None = None) -> None:
        super().__init__(_complete(data, 8, "EAN-8"), addon)
        digits = self.digits
        self._add("111", GUARD)
        for digit in digits[:4]:
            self._digit(digit, "A")
        self._add("11111", GUARD)
        for digit in digits[4:]:
            self._digit(digit, "C")
        self._add("111", GUARD)
        self._pieces += [(digits[:4], 17, 28, False), (digits[4:], 50, 28, False)]
        self._finish()

    def _default_height(self, width: float) -> float:
        return 55 * width / self.columns


class UPCA(RetailBarcode):
    """A UPC-A barcode, as on products in North America, of 11 digits or of 12
    with the check digit."""

    def __init__(self, data: str, addon: str | None = None) -> None:
        super().__init__(_complete(data, 12, "UPC-A"), addon)
        digits = self.digits
        self._add("111", GUARD)
        for i, digit in enumerate(digits[:6]):
            self._digit(digit, "A", GUARD if i == 0 else NORMAL)
        self._add("11111", GUARD)
        for i, digit in enumerate(digits[6:]):
            self._digit(digit, "C", GUARD if i == 5 else NORMAL)
        self._add("111", GUARD)
        self._pieces += [(digits[0], -5, 7, False), (digits[1:6], 27.5, 35, False), (digits[6:11], 67.5, 35, False),
                         (digits[11], 100, 7, False)]
        self._finish()


class UPCE(RetailBarcode):
    """A UPC-E barcode, the short form of a UPC-A number with enough zeros.

    ``data`` is the 6 digits of the short form (number system 0), 7 with the
    number system before them, 8 with the check digit as well, or a UPC-A
    number of 11 or 12 digits that has a short form."""

    def __init__(self, data: str, addon: str | None = None) -> None:
        _digits(data, "UPC-E")
        if len(data) in (11, 12):
            number = _complete(data, 12, "UPC-A")
            short = _shortened(number[:11])
            if short is None:
                raise ValueError(f"the UPC-A number {number} has no UPC-E form")
        elif len(data) in (6, 7, 8):
            short = "0" + data if len(data) == 6 else data[:7]
            if short[0] not in "01":
                raise ValueError("UPC-E has the number systems 0 and 1 only")
            number = _expanded(short)
            number += gs1_check_digit(number)
            if len(data) == 8 and data[7] != number[11]:
                raise ValueError(f"the check digit of {data} should be {number[11]}")
        else:
            raise ValueError("UPC-E needs 6, 7 or 8 digits, or a UPC-A number")
        super().__init__(short + number[11], addon)
        self._add("111", GUARD)
        for digit, number_set in zip(short[1:], _UPCE_SETS[int(number[11])]):
            self._digit(digit, number_set if short[0] == "0" else "AB"[number_set == "A"])
        self._add("111111", GUARD)
        self._pieces += [(short[0], -5, 7, False), (short[1:], 24, 42, False), (number[11], 56, 7, False)]
        self._finish()


def _expanded(short: str) -> str:
    """The 11 digits of the UPC-A number that a UPC-E number stands for."""
    system, d = short[0], short[1:]
    if d[5] in "012":
        return system + d[:2] + d[5] + "0000" + d[2:5]
    if d[5] == "3":
        return system + d[:3] + "00000" + d[3:5]
    if d[5] == "4":
        return system + d[:4] + "00000" + d[4]
    return system + d[:5] + "0000" + d[5]


def _shortened(number: str) -> str | None:
    """The UPC-E number of 7 digits that stands for a UPC-A number, or None."""
    if number[0] not in "01":
        return None
    n = number[1:]
    for d in (n[:2] + n[7:] + n[2], n[:3] + n[8:] + "3", n[:4] + n[9:] + "4", n[:5] + n[9]):
        if _expanded(number[0] + d) == number:
            return number[0] + d
    return None


# -- Code 39 -------------------------------------------------------------------

_CODE39 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-. $/+%"
# The nine elements of each character, bar first: 1 is wide (ISO/IEC 16388, table 1).
_CODE39_PATTERNS = (
    "000110100", "100100001", "001100001", "101100000", "000110001", "100110000", "001110000", "000100101",
    "100100100", "001100100", "100001001", "001001001", "101001000", "000011001", "100011000", "001011000",
    "000001101", "100001100", "001001100", "000011100", "100000011", "001000011", "101000010", "000010011",
    "100010010", "001010010", "000000111", "100000110", "001000110", "000010110", "110000001", "011000001",
    "111000000", "010010001", "110010000", "011010000", "010000101", "110000100", "011000100", "010101000",
    "010100010", "010001010", "000101010",
)
_CODE39_STAR = "010010100"  # the start and stop character


def _check_wide(wide: int) -> int:
    if wide not in (2, 3) or isinstance(wide, bool):
        raise ValueError("wide must be 2 or 3 modules")
    return int(wide)


def _full_ascii(ch: str) -> str:
    """The one or two characters that stand for an ASCII character in full ASCII Code 39
    (ISO/IEC 16388, annex A)."""
    c = ord(ch)
    if ch in _CODE39 and ch not in "$%/+":
        return ch
    if 97 <= c <= 122:
        return "+" + chr(c - 32)
    if 1 <= c <= 26:
        return "$" + chr(c + 64)
    if 33 <= c <= 47:
        return "/" + chr(c + 32)
    if c == 58:
        return "/Z"
    if c == 0:
        return "%U"
    if c == 64:
        return "%V"
    if c == 96:
        return "%W"
    if c <= 31:
        return "%" + chr(c - 27 + 65)
    if c <= 63:
        return "%" + chr(c - 59 + 70)
    if c <= 95:
        return "%" + chr(c - 91 + 75)
    return "%" + chr(c - 123 + 80)


class Code39(LinearBarcode):
    """A Code 39 barcode of ``data``: digits, capital letters, spaces and
    ``- . $ / + %``.

    With ``full_ascii``, any ASCII character is allowed: the others are encoded
    as two characters, and the reader must be set to expect that.
    ``check_character`` adds a check character (modulo 43). ``wide`` is the
    width of the wide elements in modules, 2 or 3."""

    def __init__(self, data: str, *, full_ascii: bool = False, check_character: bool = False, wide: int = 3) -> None:
        super().__init__()
        if not isinstance(data, str):
            raise TypeError("Code 39 data is a string")
        if not data:
            raise ValueError("Code 39 needs at least one character")
        if len(data) > _MAX_LENGTH:
            raise ValueError("Code 39 data is limited to 10,000 characters")
        wide = _check_wide(wide)
        if full_ascii:
            if any(ord(c) > 127 for c in data):
                raise ValueError("full ASCII Code 39 encodes ASCII characters only")
            encoded = "".join(map(_full_ascii, data))
        else:
            if any(c not in _CODE39 for c in data):
                raise ValueError("Code 39 encodes digits, capital letters, spaces and - . $ / + % only")
            encoded = data
        values = [_CODE39.index(c) for c in encoded]
        if check_character:
            values.append(sum(values) % 43)
        self.text = data
        for pattern in [_CODE39_STAR] + [_CODE39_PATTERNS[v] for v in values]:
            self._add_elements(pattern, wide)
            self._add("1")
        self._add_elements(_CODE39_STAR, wide)
        self._caption()


# -- Interleaved 2 of 5 --------------------------------------------------------

_TWO_OF_FIVE = ("00110", "10001", "01001", "11000", "00101", "10100", "01100", "00011", "10010", "01010")


class ITF(LinearBarcode):
    """An Interleaved 2 of 5 barcode of an even number of digits, as on cartons
    (ITF-14 is one of 14 digits).

    ``check_digit`` adds the check digit of GS1 numbers, so 13 digits make an
    ITF-14 symbol. ``wide`` is the width of the wide elements in modules, 2 or 3."""

    def __init__(self, data: str, *, check_digit: bool = False, wide: int = 3) -> None:
        super().__init__()
        _digits(data, "Interleaved 2 of 5")
        wide = _check_wide(wide)
        if check_digit:
            data += gs1_check_digit(data)
        if len(data) % 2:
            raise ValueError("Interleaved 2 of 5 needs an even number of digits, with the check digit if there is one")
        self.text = data
        self._add("1111")
        for i in range(0, len(data), 2):
            bars, spaces = _TWO_OF_FIVE[int(data[i])], _TWO_OF_FIVE[int(data[i + 1])]
            self._add_elements("".join(b + s for b, s in zip(bars, spaces)), wide)
        self._add_elements("100", wide)
        self._caption()


# -- Codabar -------------------------------------------------------------------

_CODABAR = "0123456789-$:/.+ABCD"
_CODABAR_PATTERNS = (
    "0000011", "0000110", "0001001", "1100000", "0010010", "1000010", "0100001", "0100100", "0110000", "1001000",
    "0001100", "0011000", "1000101", "1010001", "1010100", "0010101", "0011010", "0101001", "0001011", "0001110",
)


class Codabar(LinearBarcode):
    """A Codabar barcode of ``data``: digits and ``- $ : / . +``.

    ``start`` and ``stop`` are the characters around it, each one of A, B, C and
    D. ``wide`` is the width of the wide elements in modules, 2 or 3."""

    def __init__(self, data: str, *, start: str = "A", stop: str = "A", wide: int = 3) -> None:
        super().__init__()
        if not isinstance(data, str):
            raise TypeError("Codabar data is a string")
        if not data:
            raise ValueError("Codabar needs at least one character")
        if len(data) > _MAX_LENGTH:
            raise ValueError("Codabar data is limited to 10,000 characters")
        if any(c not in _CODABAR[:16] for c in data):
            raise ValueError("Codabar encodes digits and - $ : / . + only")
        for end in (start, stop):
            if end not in ("A", "B", "C", "D"):
                raise ValueError("Codabar starts and stops with A, B, C or D")
        wide = _check_wide(wide)
        self.text = data
        for i, c in enumerate(start + data + stop):
            if i:
                self._add("1")
            self._add_elements(_CODABAR_PATTERNS[_CODABAR.index(c)], wide)
        self._caption()


# -- MSI -----------------------------------------------------------------------


class MSI(LinearBarcode):
    """An MSI barcode (Modified Plessey) of digits, as on shelves in shops.

    ``check_digits`` adds no check digit, one (modulo 10) or two (modulo 10
    twice): the reader has to be set to expect them."""

    def __init__(self, data: str, *, check_digits: int = 0) -> None:
        super().__init__()
        _digits(data, "MSI")
        if check_digits not in (0, 1, 2) or isinstance(check_digits, bool):
            raise ValueError("check_digits must be 0, 1 or 2")
        for _ in range(check_digits):
            data += _msi_check_digit(data)
        self.text = data
        # A bit is a narrow bar and a wide space (0), or a wide bar and a narrow space (1).
        self._add("21")
        for digit in data:
            for bit in (8, 4, 2, 1):
                self._add("21" if int(digit) & bit else "12")
        self._add("121")
        self._caption()


def _msi_check_digit(digits: str) -> str:
    """Luhn's check digit: every second digit from the last one on is doubled, and its digits added."""
    total = 0
    for i, c in enumerate(reversed(digits)):
        d = int(c) * (2 if i % 2 == 0 else 1)
        total += d - 9 if d > 9 else d
    return str(-total % 10)
