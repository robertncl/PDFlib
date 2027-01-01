"""The barcodes of the United States Postal Service with bars of two heights:
POSTNET, for ZIP Codes, and PLANET, for tracking mail.

Both are written from USPS's description of them (Domestic Mail Manual, 708.4).
USPS sorts mail by the Intelligent Mail barcode today."""

from __future__ import annotations

from .barcodes import Barcode
from .linear_barcodes import _digits

# Which of a digit's five bars are tall in POSTNET; in PLANET these are the short ones.
_TALL = ("11000", "00011", "00101", "00110", "01001", "01010", "01100", "10001", "10010", "10100")
# 22 bars an inch, 0.020 inch wide and 0.125 or 0.050 inch tall.
_BAR = 4
_PITCH = 9
_ROWS = 5
_SHORT = 2
_NOMINAL_HEIGHT = 24.75  # in modules of the width, of which 198 are an inch


class PostalBarcode(Barcode):
    """What POSTNET and PLANET share: tall and short bars, all as wide, that stand on one line."""

    def __init__(self, data: str, name: str, lengths: tuple[int, ...], tall: str) -> None:
        _digits(data, name)
        if len(data) in lengths:
            check = _check_digit(data)
            data += check
        elif len(data) - 1 in lengths:
            check = _check_digit(data[:-1])
            if data[-1] != check:
                raise ValueError(f"the check digit of {data} should be {check}")
        else:
            counts = f"{', '.join(map(str, lengths[:-1]))} or {lengths[-1]}"
            raise ValueError(f"{name} needs {counts} digits, or one more with the check digit")
        self.text = data
        #: For each bar whether it is a tall one.
        self.tall = [True] + [bar == tall for digit in data for bar in _TALL[int(digit)]] + [True]

    @property
    def columns(self) -> int:
        return (len(self.tall) - 1) * _PITCH + _BAR

    @property
    def rows(self) -> int:
        return _ROWS

    def _runs(self) -> list[tuple[int, int, int]]:
        return [(row, i * _PITCH, _BAR) for row in range(_ROWS) for i, tall in enumerate(self.tall)
                if tall or row >= _ROWS - _SHORT]

    def _blocks(self) -> list[tuple[int, int, int, int]]:
        return [(0 if tall else _ROWS - _SHORT, i * _PITCH, _BAR, _ROWS if tall else _SHORT)
                for i, tall in enumerate(self.tall)]

    def _default_height(self, width: float) -> float:
        return _NOMINAL_HEIGHT * width / self.columns


def _check_digit(digits: str) -> str:
    """What makes the sum of all digits a multiple of 10."""
    return str(-sum(map(int, digits)) % 10)


class POSTNET(PostalBarcode):
    """A POSTNET barcode of a ZIP Code (5 digits), ZIP+4 (9) or delivery point
    (11), to which the check digit is added, or checked if it is given."""

    def __init__(self, data: str) -> None:
        super().__init__(data, "POSTNET", (5, 9, 11), "1")


class PLANET(PostalBarcode):
    """A PLANET barcode of 11 or 13 digits, to which the check digit is added,
    or checked if it is given."""

    def __init__(self, data: str) -> None:
        super().__init__(data, "PLANET", (11, 13), "0")
