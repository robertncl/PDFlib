"""The text that glyph names stand for: those of the standard encodings (ISO
32000-1:2008, Annex D), and names such as ``uni0041`` and ``u1F600``."""

from __future__ import annotations

import re

from ._encodings import NAMES

# UTF-16 units and code points in upper case digits, but for surrogates.
_UNITS = re.compile(r"uni((?:[0-9A-CEF][0-9A-F]{3}|D[0-7][0-9A-F]{2}){1,256})")
_POINT = re.compile(r"u([0-9A-F]{4,6})")


def glyph_text(name: str) -> str | None:
    """The text for a glyph name, or None if the name does not say."""
    cp = NAMES.get(name)
    if cp is None:
        base = name.partition(".")[0]  # 'a.sc' is a variant of 'a'
        cp = NAMES.get(base)
        if cp is None:
            units = _UNITS.fullmatch(base)
            if units is not None:
                return bytes.fromhex(units[1]).decode("utf-16-be")
            point = _POINT.fullmatch(base)
            if point is None:
                return None
            cp = int(point[1], 16)
            if cp > 0x10FFFF or 0xD800 <= cp <= 0xDFFF:
                return None
    return chr(cp)
