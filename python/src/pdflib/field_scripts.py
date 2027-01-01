"""Scripts of form fields: how a field shows a number, what may be typed in it, and values worked out from other fields.

Implemented from ISO 32000-1:2008, sections 12.6.3 "Trigger Events" (Table 196, the events of a form field) and
12.7.2 "Interactive Form Dictionary" (CO, the order of the calculations).

The library writes scripts and never runs them: a viewer does, when a person fills in the form. The ready-made ones
call functions with names that start with ``AF``. They are not part of the standard, but viewers that run scripts
have them: Acrobat Reader, Firefox, Chrome and Edge among others. Other viewers leave the fields as they are::

    price = FieldScripts.number(2, currency="$")
    page.add_text_field("price", 72, 700, 90, 20, scripts=price)
    page.add_text_field("postage", 72, 670, 90, 20, scripts=price)
    page.add_text_field("total", 72, 640, 90, 20, read_only=True,
                        scripts=price.plus(FieldScripts.calculation("sum", ["price", "postage"])))
"""

from __future__ import annotations

import math
from collections.abc import Sequence
from dataclasses import dataclass

from .content import _num
from .objects import PdfDictionary, PdfName, PdfString

__all__ = ["FieldScripts"]

_STYLES = ("1,234.56", "1234.56", "1.234,56", "1234,56", "1'234.56")
_FUNCTIONS = {"sum": "SUM", "product": "PRD", "average": "AVG", "minimum": "MIN", "maximum": "MAX"}


@dataclass(frozen=True)
class FieldScripts:
    """The scripts of a text field or combo box, each None or the code of one: ``keystroke`` runs when something is
    typed or chosen, ``validate`` when the value has changed, ``calculate`` when that of any field has, and ``format``
    before the value is shown. Make them from code, or with the functions here; :meth:`plus` joins two."""

    keystroke: str | None = None
    format: str | None = None
    validate: str | None = None
    calculate: str | None = None

    def __post_init__(self) -> None:
        codes = [self.keystroke, self.format, self.validate, self.calculate]
        if any(code is not None and (not isinstance(code, str) or not code) for code in codes):
            raise ValueError("a script needs code")
        if all(code is None for code in codes):
            raise ValueError("give at least one script")

    @staticmethod
    def number(decimals: int = 2, style: str = "1,234.56", currency: str = "",
               currency_after: bool = False) -> "FieldScripts":
        """Take numbers only, and show them with ``decimals`` decimals and ``currency``. ``style`` shows what is
        between the digits: ``"1,234.56"``, ``"1234.56"``, ``"1.234,56"``, ``"1234,56"`` or ``"1'234.56"``."""
        arguments = f"({_decimals(decimals)}, {_style(style)}, 0, 0, {_quoted(currency)}, " \
                    f"{'false' if currency_after else 'true'});"
        return FieldScripts("AFNumber_Keystroke" + arguments, "AFNumber_Format" + arguments)

    @staticmethod
    def percent(decimals: int = 2, style: str = "1,234.56") -> "FieldScripts":
        """Take numbers only, and show them as a percentage: 0.25 as 25%. The rest is as for :meth:`number`."""
        arguments = f"({_decimals(decimals)}, {_style(style)});"
        return FieldScripts("AFPercent_Keystroke" + arguments, "AFPercent_Format" + arguments)

    @staticmethod
    def date(pattern: str = "yyyy-mm-dd") -> "FieldScripts":
        """Take dates only, and show them as ``pattern`` says: ``yyyy``, ``mm`` and ``dd`` are the year, month and
        day, ``mmm`` the month's short name, ``HH`` and ``MM`` the hour and minute."""
        if not isinstance(pattern, str) or not pattern:
            raise ValueError("a date needs a pattern")
        return FieldScripts(f"AFDate_KeystrokeEx({_quoted(pattern)});", f"AFDate_FormatEx({_quoted(pattern)});")

    @staticmethod
    def range(minimum: float | None = None, maximum: float | None = None) -> "FieldScripts":
        """Take numbers from ``minimum`` to ``maximum`` only; None sets no limit."""
        if minimum is None and maximum is None:
            raise ValueError("a range needs a minimum or a maximum")
        if minimum is not None and maximum is not None and minimum > maximum:
            raise ValueError("the minimum is more than the maximum")
        return FieldScripts(validate=f"AFRange_Validate({_limit(minimum)}, {_limit(maximum)});")

    @staticmethod
    def calculation(function: str, fields: Sequence[str]) -> "FieldScripts":
        """Work out the value from other fields, by their full names: their ``"sum"``, ``"product"``, ``"average"``,
        ``"minimum"`` or ``"maximum"``. Fields are calculated in the order that they are added to the document, so
        add one after those that it needs. The library does not calculate: give the field its first value."""
        if function not in _FUNCTIONS:
            raise ValueError(f"a calculation is one of {', '.join(_FUNCTIONS)}, got {function!r}")
        if isinstance(fields, str):
            raise TypeError("give a list of names")
        names = list(fields)
        if not names or any(not isinstance(name, str) or not name for name in names):
            raise ValueError("a calculation needs the names of fields")
        return FieldScripts(
            calculate=f'AFSimple_Calculate("{_FUNCTIONS[function]}", [{", ".join(map(_quoted, names))}]);')

    def plus(self, other: "FieldScripts") -> "FieldScripts":
        """These scripts and ``other``'s, which are for other events."""
        pairs = [(self.keystroke, other.keystroke), (self.format, other.format), (self.validate, other.validate),
                 (self.calculate, other.calculate)]
        if any(a is not None and b is not None for a, b in pairs):
            raise ValueError("both have a script for the same event")
        return FieldScripts(*(a if b is None else b for a, b in pairs))

    def _dictionary(self) -> PdfDictionary:
        """The additional actions (AA) of the field."""
        events = (("K", self.keystroke), ("F", self.format), ("V", self.validate), ("C", self.calculate))
        return PdfDictionary({key: {"S": PdfName("JavaScript"), "JS": PdfString.text(code)}
                              for key, code in events if code is not None})


def _decimals(decimals: int) -> int:
    if isinstance(decimals, bool) or not isinstance(decimals, int) or not 0 <= decimals <= 10:
        raise ValueError("a number has from 0 to 10 decimals")
    return decimals


def _style(style: str) -> int:
    if style not in _STYLES:
        raise ValueError(f"the style of a number is one of {' '.join(_STYLES)}, got {style!r}")
    return _STYLES.index(style)


def _limit(value: float | None) -> str:
    """Whether there is a limit, and the limit."""
    if value is None:
        return "false, 0"
    text = _num(value).decode("ascii") if math.isfinite(value) else ""
    if not text or float(text) != value:
        raise ValueError("a limit is a number with few decimals")
    return f"true, {text}"


def _quoted(text: str) -> str:
    """``text`` as a string in a script, in ASCII."""
    out = []
    units = str(text).encode("utf-16-be", "surrogatepass")
    for unit in (high << 8 | low for high, low in zip(units[::2], units[1::2])):
        if unit in (0x22, 0x5C):
            out.append("\\" + chr(unit))
        else:
            out.append(chr(unit) if 0x20 <= unit < 0x7F else f"\\u{unit:04x}")
    return '"' + "".join(out) + '"'
