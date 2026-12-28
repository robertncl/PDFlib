"""Shapes, colors and graphics state for drawing on pages (ISO 32000-1:2008,
8.4 "Graphics State", 8.5 "Path Construction and Painting" and 8.6.4
"Device Colour Spaces"; 11.3.5 "Blend Mode", 11.3.7 "Constant Opacity" and
11.6.5 "Specifying Soft Masks"; 8.7 "Patterns").

A :class:`Shape` is a path made of lines, Bézier curves, rectangles and
ellipses: :meth:`Page.draw_shape` strokes or fills it, and :meth:`Page.clip`
limits later drawing to it. Colors are gray (one number), RGB (three) or CMYK
(four), each component from 0 to 1, or made by a :class:`~pdflib.SpotColor`,
:class:`~pdflib.LabColors` or :class:`~pdflib.IccProfile`. Ellipses are drawn as four Bézier curves,
with control points at 4(√2 − 1)/3 of each radius from the ends, which is off
by less than 0.03% of the radius.

:meth:`Page.opacity`, :meth:`Page.blend`, :meth:`Page.soft_mask`,
:meth:`Page.transform`, :meth:`Page.rotated` and :meth:`Page.clip` return a
:class:`GraphicsScope`: what is drawn on the page until it is closed is
transparent, blended, faded, moved or clipped. Use it in a ``with`` statement.
"""

from __future__ import annotations

import math
from typing import TYPE_CHECKING, Sequence, Union

from .colors import SpaceColor, Spaces, UsedSpaces, device_space
from .content import ContentBuilder
from .objects import PdfDictionary, PdfName, PdfObject, PdfStream

if TYPE_CHECKING:
    from .document import Page

__all__ = ["Shape", "GraphicsScope", "Paint", "Pattern", "TilingPattern", "Gradient", "LinearGradient",
           "RadialGradient"]

#: A color: gray as a number or a 1-tuple, RGB as a 3-tuple, CMYK as a 4-tuple, components from 0 to 1; or
#: a color made by a :class:`SpotColor`, :class:`LabColors` or :class:`IccProfile`.
Paint = Union[float, Sequence[float], SpaceColor]

# Control points of a quarter ellipse as Bézier curves: this fraction of the radius from each end.
_KAPPA = 4 * (math.sqrt(2) - 1) / 3

_CAPS = {"butt": 0, "round": 1, "square": 2}
_JOINS = {"miter": 0, "round": 1, "bevel": 2}

#: The blend modes (Tables 136 and 137) by the name :meth:`Page.blend` takes, with their PDF names.
BLEND_MODES = {
    "normal": "Normal", "multiply": "Multiply", "screen": "Screen", "overlay": "Overlay",
    "darken": "Darken", "lighten": "Lighten", "color-dodge": "ColorDodge", "color-burn": "ColorBurn",
    "hard-light": "HardLight", "soft-light": "SoftLight", "difference": "Difference",
    "exclusion": "Exclusion", "hue": "Hue", "saturation": "Saturation", "color": "Color",
    "luminosity": "Luminosity",
}

#: A matrix [a b c d e f] (8.3.4).
Matrix = tuple[float, float, float, float, float, float]


def check_paint(color: Paint) -> "tuple[float, ...] | SpaceColor":
    """A color's components, checked: one (gray), three (RGB) or four (CMYK) numbers from 0 to 1.
    A color of another space, which was checked when it was made, stays what it is."""
    if isinstance(color, SpaceColor):
        return color
    if isinstance(color, (int, float)):
        color = (color,)
    values = tuple(float(c) for c in color)
    if len(values) not in (1, 3, 4) or not all(0 <= c <= 1 for c in values):
        raise ValueError(f"a color is one (gray), three (RGB) or four (CMYK) numbers from 0 to 1, got {color!r}")
    return values


def set_paint(c: ContentBuilder, color: "tuple[float, ...] | SpaceColor", stroke: bool, spaces: UsedSpaces) -> bool:
    """Set the stroking or nonstroking color in its color space (8.6.8), which ``spaces`` gives a name if
    it is not a device's. Returns whether it is, or stands for, a color of DeviceCMYK."""
    if isinstance(color, SpaceColor):
        name = spaces.name(color.space)
        (c.set_stroke_color if stroke else c.set_fill_color)(name, *color.components)
        return color.space.cmyk
    if len(color) == 1:
        (c.set_stroke_gray if stroke else c.set_fill_gray)(color[0])
    elif len(color) == 3:
        (c.set_stroke_rgb if stroke else c.set_fill_rgb)(*color)
    else:
        (c.set_stroke_cmyk if stroke else c.set_fill_cmyk)(*color)
    return len(color) == 4


def _finite(*values: float) -> None:
    if not all(math.isfinite(v) for v in values):
        raise ValueError("coordinates must be finite numbers")


class Shape:
    """A path to draw or to clip with: subpaths of lines and Bézier curves.

    Each method returns the shape, so calls can be chained::

        arrow = Shape().move_to(0, 0).line_to(40, 0).line_to(40, 10).close()
    """

    def __init__(self) -> None:
        self._ops: list[tuple[bytes, tuple[float, ...]]] = []
        self._open = False  # whether a subpath has a current point

    @property
    def empty(self) -> bool:
        return not self._ops

    def _add(self, operator: bytes, *operands: float) -> "Shape":
        _finite(*operands)
        self._ops.append((operator, tuple(float(v) for v in operands)))
        return self

    def move_to(self, x: float, y: float) -> "Shape":
        """Start a new subpath at (x, y)."""
        self._open = True
        return self._add(b"m", x, y)

    def line_to(self, x: float, y: float) -> "Shape":
        """A straight line from the current point to (x, y)."""
        self._need_point()
        return self._add(b"l", x, y)

    def curve_to(self, x1: float, y1: float, x2: float, y2: float, x3: float, y3: float) -> "Shape":
        """A cubic Bézier curve to (x3, y3), with control points (x1, y1) and (x2, y2)."""
        self._need_point()
        return self._add(b"c", x1, y1, x2, y2, x3, y3)

    def close(self) -> "Shape":
        """Close the current subpath with a line back to its start."""
        self._need_point()
        self._open = False
        return self._add(b"h")

    def _need_point(self) -> None:
        if not self._open:
            raise ValueError("start the subpath with move_to first")

    def rect(self, x: float, y: float, width: float, height: float, radius: float = 0) -> "Shape":
        """A rectangle with its lower-left corner at (x, y), as a closed subpath;
        with ``radius``, its corners are rounded (at most half the shorter side)."""
        _finite(x, y, width, height, radius)
        if radius < 0:
            raise ValueError("a corner radius cannot be negative")
        r = min(radius, abs(width) / 2, abs(height) / 2)
        if r == 0:
            self._open = False
            return self._add(b"re", x, y, width, height)
        x1, y1 = min(x, x + width), min(y, y + height)
        x2, y2 = max(x, x + width), max(y, y + height)
        k = r * _KAPPA
        self.move_to(x1 + r, y1)
        self.line_to(x2 - r, y1).curve_to(x2 - r + k, y1, x2, y1 + r - k, x2, y1 + r)
        self.line_to(x2, y2 - r).curve_to(x2, y2 - r + k, x2 - r + k, y2, x2 - r, y2)
        self.line_to(x1 + r, y2).curve_to(x1 + r - k, y2, x1, y2 - r + k, x1, y2 - r)
        self.line_to(x1, y1 + r).curve_to(x1, y1 + r - k, x1 + r - k, y1, x1 + r, y1)
        return self.close()

    def ellipse(self, x: float, y: float, width: float, height: float) -> "Shape":
        """The ellipse that fits the rectangle with its lower-left corner at (x, y), as a closed subpath."""
        _finite(x, y, width, height)
        rx, ry = width / 2, height / 2
        cx, cy = x + rx, y + ry
        kx, ky = rx * _KAPPA, ry * _KAPPA
        self.move_to(cx + rx, cy)
        self.curve_to(cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry)
        self.curve_to(cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy)
        self.curve_to(cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry)
        self.curve_to(cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy)
        return self.close()

    def circle(self, x: float, y: float, radius: float) -> "Shape":
        """A circle centered at (x, y), as a closed subpath."""
        if radius < 0:
            raise ValueError("a radius cannot be negative")
        return self.ellipse(x - radius, y - radius, 2 * radius, 2 * radius)

    def polygon(self, points: Sequence[tuple[float, float]], close: bool = True) -> "Shape":
        """Straight lines through ``points``, (x, y) pairs; closed unless ``close`` is False."""
        points = list(points)
        if len(points) < 2:
            raise ValueError("a polygon or polyline needs at least two points")
        self.move_to(*points[0])
        for point in points[1:]:
            self.line_to(*point)
        return self.close() if close else self

    def write(self, c: ContentBuilder) -> None:
        """Append the path construction operators to ``c``."""
        for operator, operands in self._ops:
            c._op(operator, *operands)


class GraphicsScope:
    """Drawing on a page with a changed graphics state (opacity, transformation
    or clipping) until :meth:`close`, which restores the state before it. Use
    it in a ``with`` statement. Scopes on one page close in the reverse order
    they were opened."""

    def __init__(self, page: "Page", matrix: Matrix | None = None) -> None:
        self._page = page
        self._open = True
        self.matrix = matrix  # the transformation it applies, if any
        page._scopes.append(self)

    def close(self) -> None:
        if not self._open:
            return
        if self._page._scopes[-1] is not self:
            raise ValueError("close the graphics scopes opened after this one first")
        self._open = False
        self._page._scopes.pop()
        self._page.content.restore_state()

    def __enter__(self) -> "GraphicsScope":
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


class Pattern:
    """What a shape can be stroked or filled with in place of a color (8.7): a
    :class:`TilingPattern` or a gradient. Its coordinates are those in force
    where it is used, like the shape's."""

    __slots__ = ()

    @property
    def cmyk(self) -> bool:
        raise NotImplementedError

    def to_pattern(self, matrix: Matrix, spaces: Spaces) -> PdfObject:
        """The pattern object, mapped to the page by ``matrix``."""
        raise NotImplementedError


_IDENTITY: Matrix = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


class TilingPattern(Pattern):
    """A cell ``width`` by ``height`` points, repeated every ``x_step`` points
    across and ``y_step`` up (the cell's size by default), in rows and columns
    from the origin (a colored tiling pattern, 8.7.3.3). Draw the cell with
    :meth:`fill` and :meth:`stroke`, in its own coordinates from (0, 0)::

        checks = TilingPattern(20, 20).fill(Shape().rect(0, 0, 10, 10).rect(10, 10, 10, 10), (0.8, 0.8, 0.8))
        page.draw_rect(72, 600, 200, 100, stroke=None, fill=checks)
    """

    __slots__ = ("width", "height", "x_step", "y_step", "content", "_cmyk", "_spaces")

    def __init__(self, width: float, height: float, x_step: float | None = None, y_step: float | None = None) -> None:
        self.width, self.height = float(width), float(height)
        self.x_step = self.width if x_step is None else float(x_step)
        self.y_step = self.height if y_step is None else float(y_step)
        values = (self.width, self.height, self.x_step, self.y_step)
        if not all(math.isfinite(v) and v > 0 for v in values):
            raise ValueError("a tiling pattern's size and steps are finite numbers above 0")
        self.content = ContentBuilder()
        self._cmyk = False
        self._spaces = UsedSpaces()

    @property
    def cmyk(self) -> bool:
        return self._cmyk

    def _paint(self, color: Paint, stroke: bool) -> None:
        self._cmyk |= set_paint(self.content, check_paint(color), stroke, self._spaces)

    def fill(self, shape: "Shape", color: Paint, even_odd: bool = False) -> "TilingPattern":
        """Fill ``shape`` in the cell with ``color``."""
        if not isinstance(shape, Shape) or shape.empty:
            raise ValueError("fill needs a Shape with at least one subpath")
        c = self.content
        c.save_state()
        self._paint(color, stroke=False)
        shape.write(c)
        c.fill_even_odd() if even_odd else c.fill()
        c.restore_state()
        return self

    def stroke(self, shape: "Shape", color: Paint, line_width: float = 1, *, dash: Sequence[float] | None = None,
               dash_phase: float = 0, cap: str | None = None, join: str | None = None) -> "TilingPattern":
        """Stroke ``shape`` in the cell with ``color``; the style is as for :meth:`Page.draw_shape`."""
        if not isinstance(shape, Shape) or shape.empty:
            raise ValueError("stroke needs a Shape with at least one subpath")
        c = self.content
        c.save_state()
        stroke_style(c, line_width, dash, dash_phase, cap, join)
        self._paint(color, stroke=True)
        shape.write(c)
        c.stroke()
        c.restore_state()
        return self

    def to_pattern(self, matrix: Matrix, spaces: Spaces) -> PdfObject:
        """The pattern stream (Table 75), added to the document."""
        if not self.content.data:
            raise ValueError("a tiling pattern needs something drawn in its cell")
        d = PdfDictionary({"Type": PdfName("Pattern"), "PatternType": 1, "PaintType": 1, "TilingType": 1,
                           "BBox": [0, 0, self.width, self.height], "XStep": self.x_step, "YStep": self.y_step,
                           "Resources": PdfDictionary()})
        if self._spaces.names:
            d["Resources"] = PdfDictionary({"ColorSpace": spaces.resources(self._spaces.names)})
        if matrix != _IDENTITY:
            d["Matrix"] = list(matrix)
        return spaces.add(PdfStream(self.content.data, d))


class Gradient(Pattern):
    """A smooth blend of colors (a shading, 8.7.4.5): see :class:`LinearGradient`
    and :class:`RadialGradient`, and :meth:`Page.fill_gradient`. A gradient is
    also a :class:`Pattern`, to stroke or fill shapes with.

    ``stops`` are (offset, color) pairs: offsets from 0 to 1 in increasing
    order, and colors all gray, all RGB, all CMYK, or all made by one
    :class:`SpotColor`, :class:`LabColors` or :class:`IccProfile`. Before the first stop the
    first color holds, after the last the last color. With ``extend`` (the
    default) the colors at the ends carry on beyond them; otherwise nothing is
    painted there."""

    def __init__(self, stops: Sequence[tuple[float, Paint]], extend: bool) -> None:
        stops = list(stops)
        if len(stops) < 2:
            raise ValueError("a gradient needs at least two stops")
        offsets = [float(offset) for offset, _ in stops]
        paints = [check_paint(color) for _, color in stops]
        colors = [p.components if isinstance(p, SpaceColor) else p for p in paints]
        spaces = [p.space if isinstance(p, SpaceColor) else None for p in paints]
        if not all(math.isfinite(o) and 0 <= o <= 1 for o in offsets) or any(
                b <= a for a, b in zip(offsets, offsets[1:])):
            raise ValueError("gradient stops have offsets from 0 to 1, in increasing order")
        if len({len(c) for c in colors}) != 1 or any(space is not spaces[0] for space in spaces):
            raise ValueError("a gradient's colors must all be gray, all RGB, all CMYK or of one color space")
        if offsets[0] > 0:
            offsets.insert(0, 0.0)
            colors.insert(0, colors[0])
        if offsets[-1] < 1:
            offsets.append(1.0)
            colors.append(colors[-1])
        self.offsets = offsets
        self.colors = colors
        self.space = spaces[0]  # None for a device's
        self.extend = bool(extend)

    def _coords(self) -> list[float]:
        raise NotImplementedError

    @property
    def cmyk(self) -> bool:
        return self.space.cmyk if self.space is not None else len(self.colors[0]) == 4

    @property
    def gray(self) -> bool:
        return self.space is None and len(self.colors[0]) == 1

    def to_pattern(self, matrix: Matrix, spaces: Spaces) -> PdfObject:
        """The shading pattern dictionary (Table 76)."""
        d = PdfDictionary({"Type": PdfName("Pattern"), "PatternType": 2, "Shading": self.to_dictionary(spaces)})
        if matrix != _IDENTITY:
            d["Matrix"] = list(matrix)
        return d

    def to_dictionary(self, spaces: Spaces) -> PdfDictionary:
        """The shading dictionary (Table 78, 80, 81), its colors blended by
        exponential interpolation (Type 2 functions), joined by a stitching
        function (Type 3) when there are more than two stops (7.10)."""
        segments = [PdfDictionary({"FunctionType": 2, "Domain": [0, 1], "C0": list(a), "C1": list(b), "N": 1})
                    for a, b in zip(self.colors, self.colors[1:])]
        if len(segments) == 1:
            function = segments[0]
        else:
            function = PdfDictionary({"FunctionType": 3, "Domain": [0, 1], "Functions": segments,
                                      "Bounds": self.offsets[1:-1], "Encode": [0, 1] * len(segments)})
        space = PdfName(device_space(len(self.colors[0]))) if self.space is None else spaces.ref(self.space)
        return PdfDictionary({"ShadingType": 2 if isinstance(self, LinearGradient) else 3,
                              "ColorSpace": space, "Coords": self._coords(), "Function": function,
                              "Extend": [self.extend, self.extend]})


class LinearGradient(Gradient):
    """Colors that change along the line from (x0, y0) to (x1, y1) and stay the
    same across it (an axial shading, 8.7.4.5.3)."""

    def __init__(self, x0: float, y0: float, x1: float, y1: float, stops: Sequence[tuple[float, Paint]],
                 extend: bool = True) -> None:
        self.points = tuple(float(v) for v in (x0, y0, x1, y1))
        _finite(*self.points)
        if self.points[:2] == self.points[2:]:
            raise ValueError("a linear gradient needs two different points")
        super().__init__(stops, extend)

    def _coords(self) -> list[float]:
        return list(self.points)


class RadialGradient(Gradient):
    """Colors that change from the circle at (x0, y0) with radius r0 to the circle
    at (x1, y1) with radius r1 (a radial shading, 8.7.4.5.4). With the same
    center and r0 = 0, color spreads out evenly from the center."""

    def __init__(self, x0: float, y0: float, r0: float, x1: float, y1: float, r1: float,
                 stops: Sequence[tuple[float, Paint]], extend: bool = True) -> None:
        self.circles = tuple(float(v) for v in (x0, y0, r0, x1, y1, r1))
        _finite(*self.circles)
        if r0 < 0 or r1 < 0 or (r0 == 0 and r1 == 0):
            raise ValueError("a radial gradient's radii are at least 0, and not both 0")
        super().__init__(stops, extend)

    def _coords(self) -> list[float]:
        return list(self.circles)


def patterns(used: dict[str, tuple[Pattern, Matrix]], spaces: Spaces) -> PdfDictionary:
    """The Pattern resources: tiling patterns added to the document, shading patterns direct."""
    return PdfDictionary({name: pattern.to_pattern(matrix, spaces) for name, (pattern, matrix) in used.items()})


def shadings(gradients: dict[str, Gradient], spaces: Spaces) -> PdfDictionary:
    """The Shading resources for gradients."""
    return PdfDictionary({name: gradient.to_dictionary(spaces) for name, gradient in gradients.items()})


class SoftMask:
    """A soft mask (11.6.5.2) a page uses: ``gradient``'s gray levels, from 0
    (hidden) to 1 (shown), over ``bbox`` in the coordinates in force when it is set."""

    __slots__ = ("gradient", "bbox")

    def __init__(self, gradient: Gradient, bbox: tuple[float, float, float, float]) -> None:
        self.gradient = gradient
        self.bbox = bbox


def multiply(m: Matrix, n: Matrix) -> Matrix:
    """The matrix m × n: transforming by m, then by n."""
    return (m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
            m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
            m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5])


def area_in(matrix: Matrix, area: tuple[float, float, float, float]) -> tuple[float, float, float, float]:
    """The smallest rectangle, in the coordinates that ``matrix`` maps to the
    page's, that covers ``area`` (x0, y0, x1, y1) of the page."""
    a, b, c, d, e, f = matrix
    det = a * d - b * c
    ia, ib, ic, id_, ie, if_ = d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det
    xs, ys = [], []
    for x, y in ((area[0], area[1]), (area[2], area[1]), (area[0], area[3]), (area[2], area[3])):
        xs.append(ia * x + ic * y + ie)
        ys.append(ib * x + id_ * y + if_)
    return min(xs), min(ys), max(xs), max(ys)


def ext_gstates(states: dict[str, float], blends: dict[str, str] | None = None,
                masks: dict[str, SoftMask] | None = None,
                spaces: Spaces | None = None) -> PdfDictionary:
    """The ExtGState resources: for opacities, stroking (CA) and nonstroking (ca)
    alike; for blend modes, BM; for soft masks, a luminosity SMask whose group,
    a form painting the gradient, is added to the document."""
    resources = PdfDictionary({name: PdfDictionary({"Type": PdfName("ExtGState"), "CA": alpha, "ca": alpha})
                               for name, alpha in states.items()})
    for name, mode in (blends or {}).items():
        resources[name] = PdfDictionary({"Type": PdfName("ExtGState"), "BM": PdfName(mode)})
    for name, mask in (masks or {}).items():
        assert spaces is not None
        group = PdfStream(ContentBuilder().paint_shading("Sh1").data, PdfDictionary({
            "Type": PdfName("XObject"), "Subtype": PdfName("Form"), "BBox": list(mask.bbox),
            "Group": PdfDictionary({"Type": PdfName("Group"), "S": PdfName("Transparency"),
                                    "CS": PdfName("DeviceGray")}),
            "Resources": PdfDictionary({"Shading": PdfDictionary({"Sh1": mask.gradient.to_dictionary(spaces)})})}))
        resources[name] = PdfDictionary({"Type": PdfName("ExtGState"), "SMask": PdfDictionary({
            "Type": PdfName("Mask"), "S": PdfName("Luminosity"), "G": spaces.add(group)})})
    return resources


def stroke_style(c: ContentBuilder, line_width: float, dash: Sequence[float] | None, dash_phase: float,
                 cap: str | None, join: str | None) -> None:
    """Set the line width, dash pattern, line cap and line join (8.4.3)."""
    if not (math.isfinite(line_width) and line_width >= 0):
        raise ValueError("line width must be a finite number, at least 0")
    c.set_line_width(line_width)
    if dash is not None:
        values = [float(v) for v in dash]
        if not all(math.isfinite(v) and v >= 0 for v in values) or (values and sum(values) == 0):
            raise ValueError("a dash pattern is lengths of at least 0, not all 0")
        if not math.isfinite(dash_phase):
            raise ValueError("the dash phase must be a finite number")
        c.set_dash(values, dash_phase)
    if cap is not None:
        if cap not in _CAPS:
            raise ValueError(f"cap is butt, round or square, got {cap!r}")
        c.set_line_cap(_CAPS[cap])
    if join is not None:
        if join not in _JOINS:
            raise ValueError(f"join is miter, round or bevel, got {join!r}")
        c.set_line_join(_JOINS[join])
