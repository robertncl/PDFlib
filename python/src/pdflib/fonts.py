"""The standard 14 fonts (ISO 32000-1:2008, 9.6.2.2), which every PDF viewer
provides, so they need no embedding.

The 12 Latin fonts use WinAnsiEncoding, which covers ASCII and most of
Latin-1 plus a few typographic characters (curly quotes, dashes, the euro
sign). Symbol and ZapfDingbats use their own built-in encodings: text for
them is taken as raw codes, one character (U+0000 to U+00FF) per code.
"""

from __future__ import annotations

from ._standard14 import FONTS as _FONTS
from ._standard14 import WIN_ANSI as _WIN_ANSI
from ._shaping import TextLine
from .objects import PdfDictionary, PdfName

__all__ = ["StandardFont", "STANDARD_FONTS", "standard_font"]

STANDARD_FONTS = tuple(_FONTS)


class StandardFont:
    """One of the standard 14 fonts. Get one with :func:`standard_font`.

    Metrics are in thousandths of the font size, as in the AFM files.
    """

    __slots__ = ("name", "symbolic", "ascent", "descent", "cap_height", "bbox", "_widths")

    #: Bytes per character code.
    code_size = 1

    def __init__(self, name: str) -> None:
        if name not in _FONTS:
            raise ValueError(f"{name!r} is not one of the standard 14 fonts: {', '.join(STANDARD_FONTS)}")
        symbolic, ascent, descent, cap_height, bbox, widths = _FONTS[name]
        self.name = name
        self.symbolic = symbolic
        self.ascent = ascent
        self.descent = descent
        self.cap_height = cap_height
        self.bbox = bbox
        self._widths = widths

    def encode(self, text: str) -> bytes:
        """Return the character codes for ``text``.

        Raises ValueError for a character the font's encoding does not have.
        """
        out = bytearray()
        for char in text:
            cp = ord(char)
            if self.symbolic:
                code = cp if cp < 256 and self._widths[cp] else None
            else:
                code = _WIN_ANSI.get(cp)
            if code is None:
                raise ValueError(f"{self.name} cannot show {char!r} (U+{cp:04X})")
            out.append(code)
        return bytes(out)

    def can_encode(self, text: str) -> bool:
        try:
            self.encode(text)
            return True
        except ValueError:
            return False

    def code_width(self, codes: bytes) -> int:
        """Total advance width of character codes, in thousandths of the font size."""
        return sum(self._widths[c] for c in codes)

    def width(self, text: str, size: float) -> float:
        """Advance width of ``text`` at ``size`` points, in points."""
        return self.code_width(self.encode(text)) * size / 1000

    def line(self, text: str) -> TextLine:
        """``text`` as a line to draw."""
        return TextLine.simple(self, self.encode(text))

    def kern_between(self, left: bytes, right: bytes) -> int:
        """Kerning between two runs of codes: none for the standard fonts."""
        return 0

    def kerned(self, codes: bytes) -> list[bytes | int]:
        """``codes`` as TJ operands: the standard fonts are not kerned."""
        return [codes]

    def to_dictionary(self) -> PdfDictionary:
        """The font dictionary to put in a PDF file."""
        d = PdfDictionary({"Type": PdfName("Font"), "Subtype": PdfName("Type1"), "BaseFont": PdfName(self.name)})
        if not self.symbolic:
            d["Encoding"] = PdfName("WinAnsiEncoding")
        return d

    def __repr__(self) -> str:
        return f"standard_font({self.name!r})"


_CACHE: dict[str, StandardFont] = {}


def standard_font(name: str) -> StandardFont:
    """Return the standard font called ``name``, such as ``"Helvetica-Bold"``."""
    font = _CACHE.get(name)
    if font is None:
        font = _CACHE[name] = StandardFont(name)
    return font
