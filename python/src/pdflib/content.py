"""Builds page content streams (ISO 32000-1:2008, section 8 "Graphics" and
section 9.4 "Text Objects"), one operator per method.

Coordinates are in points (1/72 inch), with the origin at the bottom left of
the page. Numbers are written with :func:`pdflib.objects.format_real`, so the
same calls give the same bytes in every language.
"""

from __future__ import annotations

from .objects import PdfName, PdfString, format_real

__all__ = ["ContentBuilder"]


def _num(value: float) -> bytes:
    return format_real(float(value)).encode("ascii")


class ContentBuilder:
    """Accumulates content stream operators. ``data`` holds the result."""

    def __init__(self) -> None:
        self._out = bytearray()

    @property
    def data(self) -> bytes:
        return bytes(self._out)

    @property
    def _size(self) -> int:
        return len(self._out)

    def _insert(self, at: int, data: bytes) -> None:
        """Put whole operators before those from byte ``at`` on."""
        self._out[at:at] = data

    def _op(self, operator: bytes, *operands: float) -> "ContentBuilder":
        for operand in operands:
            self._out += _num(operand) + b" "
        self._out += operator + b"\n"
        return self

    def raw(self, text: bytes) -> "ContentBuilder":
        """Append bytes as they are. The caller is responsible for their syntax."""
        self._out += text
        if not text.endswith(b"\n"):
            self._out += b"\n"
        return self

    # Graphics state (8.4)
    def save_state(self) -> "ContentBuilder":
        return self._op(b"q")

    def restore_state(self) -> "ContentBuilder":
        return self._op(b"Q")

    def transform(self, a: float, b: float, c: float, d: float, e: float, f: float) -> "ContentBuilder":
        return self._op(b"cm", a, b, c, d, e, f)

    def set_line_width(self, width: float) -> "ContentBuilder":
        return self._op(b"w", width)

    def set_line_cap(self, cap: int) -> "ContentBuilder":
        """0 butt, 1 round, 2 projecting square (Table 54)."""
        return self._op(b"J", cap)

    def set_line_join(self, join: int) -> "ContentBuilder":
        """0 miter, 1 round, 2 bevel (Table 55)."""
        return self._op(b"j", join)

    def set_dash(self, lengths: "list[float]", phase: float = 0) -> "ContentBuilder":
        """Dashes and gaps, in turn, ``lengths`` long, starting ``phase`` into the pattern (8.4.3.6)."""
        self._out += b"[" + b" ".join(_num(v) for v in lengths) + b"] "
        return self._op(b"d", phase)

    def set_graphics_state(self, resource_name: str) -> "ContentBuilder":
        """Apply an ExtGState resource (8.4.5)."""
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"gs")

    # Colour (8.6.8): components from 0 to 1
    def set_fill_rgb(self, r: float, g: float, b: float) -> "ContentBuilder":
        return self._op(b"rg", r, g, b)

    def set_stroke_rgb(self, r: float, g: float, b: float) -> "ContentBuilder":
        return self._op(b"RG", r, g, b)

    def set_fill_gray(self, gray: float) -> "ContentBuilder":
        return self._op(b"g", gray)

    def set_stroke_gray(self, gray: float) -> "ContentBuilder":
        return self._op(b"G", gray)

    def set_fill_cmyk(self, c: float, m: float, y: float, k: float) -> "ContentBuilder":
        return self._op(b"k", c, m, y, k)

    def set_stroke_cmyk(self, c: float, m: float, y: float, k: float) -> "ContentBuilder":
        return self._op(b"K", c, m, y, k)

    def set_fill_color(self, resource_name: str, *components: float) -> "ContentBuilder":
        """Fill with a color of a ColorSpace resource (8.6.8): ``/name cs c1 … cn scn``."""
        self._out += PdfName(resource_name).to_bytes() + b" "
        self._op(b"cs")
        return self._op(b"scn", *components)

    def set_stroke_color(self, resource_name: str, *components: float) -> "ContentBuilder":
        """Stroke with a color of a ColorSpace resource (8.6.8): ``/name CS c1 … cn SCN``."""
        self._out += PdfName(resource_name).to_bytes() + b" "
        self._op(b"CS")
        return self._op(b"SCN", *components)

    def set_fill_pattern(self, resource_name: str) -> "ContentBuilder":
        """Fill with a Pattern resource (8.7.3.2): ``/Pattern cs /name scn``."""
        self._out += b"/Pattern "
        self._op(b"cs")
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"scn")

    def set_stroke_pattern(self, resource_name: str) -> "ContentBuilder":
        """Stroke with a Pattern resource (8.7.3.2): ``/Pattern CS /name SCN``."""
        self._out += b"/Pattern "
        self._op(b"CS")
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"SCN")

    # Path construction and painting (8.5)
    def move_to(self, x: float, y: float) -> "ContentBuilder":
        return self._op(b"m", x, y)

    def line_to(self, x: float, y: float) -> "ContentBuilder":
        return self._op(b"l", x, y)

    def curve_to(self, x1: float, y1: float, x2: float, y2: float, x3: float, y3: float) -> "ContentBuilder":
        return self._op(b"c", x1, y1, x2, y2, x3, y3)

    def close_path(self) -> "ContentBuilder":
        return self._op(b"h")

    def rectangle(self, x: float, y: float, width: float, height: float) -> "ContentBuilder":
        return self._op(b"re", x, y, width, height)

    def stroke(self) -> "ContentBuilder":
        return self._op(b"S")

    def fill(self) -> "ContentBuilder":
        return self._op(b"f")

    def fill_and_stroke(self) -> "ContentBuilder":
        return self._op(b"B")

    def fill_even_odd(self) -> "ContentBuilder":
        return self._op(b"f*")

    def fill_and_stroke_even_odd(self) -> "ContentBuilder":
        return self._op(b"B*")

    def end_path(self) -> "ContentBuilder":
        """End the path without painting it (after a clip)."""
        return self._op(b"n")

    def clip(self, even_odd: bool = False) -> "ContentBuilder":
        """Intersect the clipping path with the current path (8.5.4); it takes effect after painting."""
        return self._op(b"W*" if even_odd else b"W")

    # Text (9.4)
    def begin_text(self) -> "ContentBuilder":
        return self._op(b"BT")

    def end_text(self) -> "ContentBuilder":
        return self._op(b"ET")

    def set_font(self, resource_name: str, size: float) -> "ContentBuilder":
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"Tf", size)

    def set_leading(self, leading: float) -> "ContentBuilder":
        return self._op(b"TL", leading)

    def set_text_matrix(self, a: float, b: float, c: float, d: float, e: float, f: float) -> "ContentBuilder":
        return self._op(b"Tm", a, b, c, d, e, f)

    def move_text(self, tx: float, ty: float) -> "ContentBuilder":
        return self._op(b"Td", tx, ty)

    def next_line(self) -> "ContentBuilder":
        return self._op(b"T*")

    def set_text_rise(self, rise: float) -> "ContentBuilder":
        """Raise the text that follows above the baseline (9.3.7)."""
        self._out += _num(rise) + b" "
        return self._op(b"Ts")

    def show_text(self, codes: bytes) -> "ContentBuilder":
        """Show already-encoded character codes (see :meth:`StandardFont.encode`)."""
        self._out += PdfString(codes).to_bytes() + b" "
        return self._op(b"Tj")

    def show_kerned(self, parts: "list[bytes | int]") -> "ContentBuilder":
        """Show runs of codes with position adjustments between them, in
        thousandths of the font size (TJ, 9.4.3); one run alone is shown with Tj."""
        if len(parts) == 1:
            return self.show_text(parts[0])  # type: ignore[arg-type]
        self._out += b"[" + b" ".join(PdfString(p).to_bytes() if isinstance(p, bytes) else _num(p)
                                      for p in parts) + b"] "
        return self._op(b"TJ")

    # Marked content (14.6)
    def begin_marked_content(self, tag: str, mcid: int | None = None, *,
                             properties: str | None = None) -> "ContentBuilder":
        """Begin a marked-content sequence: ``/tag BMC``; with ``mcid`` (a
        marked-content identifier, for the structure tree) ``/tag <</MCID n>> BDC``;
        or with ``properties``, the name of a Properties resource (such as a
        layer's, 8.11.3.2), ``/tag /properties BDC``."""
        self._out += PdfName(tag).to_bytes() + b" "
        if properties is not None:
            if mcid is not None:
                raise ValueError("give an MCID or a Properties resource, not both")
            self._out += PdfName(properties).to_bytes() + b" "
            return self._op(b"BDC")
        if mcid is None:
            return self._op(b"BMC")
        if not isinstance(mcid, int) or mcid < 0:
            raise ValueError("an MCID is a non-negative whole number")
        self._out += b"<</MCID %d>> " % mcid
        return self._op(b"BDC")

    def begin_actual_text(self, text: str) -> "ContentBuilder":
        """Begin a marked-content sequence that stands for ``text``, whatever its
        glyphs map to (ActualText, 14.9.4): ``/Span <</ActualText (...)>> BDC``."""
        self._out += b"/Span <</ActualText " + PdfString.text(text).to_bytes() + b">> "
        return self._op(b"BDC")

    def end_marked_content(self) -> "ContentBuilder":
        return self._op(b"EMC")

    # External objects (8.8)
    def paint_shading(self, resource_name: str) -> "ContentBuilder":
        """Paint a Shading resource across the clipping region (8.7.4.2)."""
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"sh")

    def draw_xobject(self, resource_name: str) -> "ContentBuilder":
        self._out += PdfName(resource_name).to_bytes() + b" "
        return self._op(b"Do")
