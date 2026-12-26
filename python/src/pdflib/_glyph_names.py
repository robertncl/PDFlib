"""The text that glyph names stand for, by the rules of the Adobe Glyph List
Specification: the names in the list, those of ligatures (``f_i``) and variants
(``a.sc``) made of them, and names such as ``uni0041`` and ``u1F600``."""

from __future__ import annotations

import re
from functools import lru_cache

# Longer names say nothing: room for "uni" and 256 UTF-16 units.
_MAX_NAME = 3 + 4 * 256
_UNITS = re.compile(r"(?:[0-9A-CEFa-cef][0-9A-Fa-f]{3}|[Dd][0-7][0-9A-Fa-f]{2})+")  # of characters, not surrogates
_POINT = re.compile(r"u([0-9A-F]{4,6})")


@lru_cache(maxsize=None)
def _tables() -> tuple[dict[str, str], dict[str, str]]:
    """The UTF-16 units, in hexadecimal digits, of the names in the list, and of those of ZapfDingbats."""
    from ._glyph_list import DINGBATS, NAMES

    tables = []
    for lines in NAMES, DINGBATS:
        words = " ".join(lines).split(" ")
        tables.append(dict(zip(words[::2], words[1::2])))
    return tables[0], tables[1]


def glyph_text(name: str, dingbats: bool = False) -> str | None:
    """The text for a glyph name, or None if the name does not say.
    ``dingbats`` is whether the font is ZapfDingbats, which has names of its own."""
    if len(name) > _MAX_NAME or not name.isascii() and len(name.encode("utf-16-le", "surrogatepass")) > 2 * _MAX_NAME:
        return None
    names, own = _tables()
    text = ""
    for part in name.partition(".")[0].split("_"):  # 'a.sc' is a variant of 'a', and 'f_i' two letters in one glyph
        units = own.get(part) if dingbats else None
        if units is None:
            units = names.get(part)
        if units is None and part.startswith("uni"):
            units = part[3:]
        if units is not None:
            if _UNITS.fullmatch(units):
                text += bytes.fromhex(units).decode("utf-16-be")
            continue
        point = _POINT.fullmatch(part)
        if point is not None:
            cp = int(point[1], 16)
            if cp <= 0x10FFFF and not 0xD800 <= cp <= 0xDFFF:
                text += chr(cp)
    return text or None
