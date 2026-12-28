"""SVG images drawn as PDF vector graphics (Scalable Vector Graphics 1.1, with
some of SVG 2).

:class:`Svg` reads an SVG document; :meth:`Page.draw_svg` draws it on a page,
new or edited, as paths, text and images that stay sharp at any size::

    logo = Svg.open("logo.svg")
    page.draw_svg(logo, 72, 700, width=144)     # height from its aspect ratio

What is drawn: the shapes (``rect``, ``circle``, ``ellipse``, ``line``,
``polyline``, ``polygon`` and ``path``, arcs included); groups, nested
``svg`` elements, ``symbol`` and ``use``; ``transform``; ``viewBox`` and
``preserveAspectRatio``; fill and stroke as colors (every CSS form, named
colors included), linear and radial gradients and ``currentColor``;
``fill-rule``, stroke width, caps, joins and dashes; ``opacity``,
``fill-opacity`` and ``stroke-opacity``; ``clip-path`` made of shapes;
``display`` and ``visibility``; ``text`` and ``tspan`` in the standard fonts
(``serif`` families as Times, ``monospace`` as Courier, others as Helvetica)
with ``text-anchor``; and ``image`` with a ``data:`` URI. Styles come from
presentation attributes, ``style`` attributes and ``<style>`` sheets with type,
class and id selectors.

Not drawn: filters, masks, patterns, markers, ``textPath`` and images that are
not ``data:`` URIs (nothing is read from files or the network). Text runs use
their first ``x`` and ``y`` only. ``opacity`` on a group applies to each thing
in it rather than to the group as a whole. Gradients spread as ``pad`` and
ignore ``stop-opacity``; gradient strokes under a skewed or unevenly scaled
gradient are approximate. Text that a standard font cannot show is drawn with
``?`` in its place.

Untrusted input: the XML parser reads no DTD and expands no entities but the
five predefined ones and character references; nesting is limited to
:data:`MAX_DEPTH`, chains of ``use`` to :data:`MAX_USE_DEPTH`, and the work of
drawing (each element, each character of its attributes and text, and each
style rule it may match, as many times as ``use`` draws it) to
:data:`MAX_WORK`, checked when the SVG is read, before anything is drawn. A ``use`` of itself or of an element it is in
draws nothing.
"""

from __future__ import annotations

import base64
import binascii
import math
import os
from typing import TYPE_CHECKING

from .fonts import standard_font
from .graphics import Gradient, LinearGradient, Matrix, RadialGradient, Shape, multiply
from .images import Image

if TYPE_CHECKING:
    from .document import Page

__all__ = ["Svg"]

#: The deepest element nesting read, and drawn (``use`` included).
MAX_DEPTH = 128
#: The longest chain of ``use`` elements followed.
MAX_USE_DEPTH = 32
#: The most work one drawing may take: elements, characters of attributes and text, and style rules tried.
MAX_WORK = 50_000_000

_IDENTITY: Matrix = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
_KAPPA = 4 * (math.sqrt(2) - 1) / 3
_WS = " \t\n\r"
_HEX = "0123456789abcdefABCDEF"

# The CSS named colors (CSS Color Module Level 4, 6.1).
_NAMED_TEXT = (
    "aliceblue:f0f8ff antiquewhite:faebd7 aqua:00ffff aquamarine:7fffd4 azure:f0ffff beige:f5f5dc "
    "bisque:ffe4c4 black:000000 blanchedalmond:ffebcd blue:0000ff blueviolet:8a2be2 brown:a52a2a "
    "burlywood:deb887 cadetblue:5f9ea0 chartreuse:7fff00 chocolate:d2691e coral:ff7f50 "
    "cornflowerblue:6495ed cornsilk:fff8dc crimson:dc143c cyan:00ffff darkblue:00008b darkcyan:008b8b "
    "darkgoldenrod:b8860b darkgray:a9a9a9 darkgreen:006400 darkgrey:a9a9a9 darkkhaki:bdb76b "
    "darkmagenta:8b008b darkolivegreen:556b2f darkorange:ff8c00 darkorchid:9932cc darkred:8b0000 "
    "darksalmon:e9967a darkseagreen:8fbc8f darkslateblue:483d8b darkslategray:2f4f4f "
    "darkslategrey:2f4f4f darkturquoise:00ced1 darkviolet:9400d3 deeppink:ff1493 deepskyblue:00bfff "
    "dimgray:696969 dimgrey:696969 dodgerblue:1e90ff firebrick:b22222 floralwhite:fffaf0 "
    "forestgreen:228b22 fuchsia:ff00ff gainsboro:dcdcdc ghostwhite:f8f8ff gold:ffd700 goldenrod:daa520 "
    "gray:808080 green:008000 greenyellow:adff2f grey:808080 honeydew:f0fff0 hotpink:ff69b4 "
    "indianred:cd5c5c indigo:4b0082 ivory:fffff0 khaki:f0e68c lavender:e6e6fa lavenderblush:fff0f5 "
    "lawngreen:7cfc00 lemonchiffon:fffacd lightblue:add8e6 lightcoral:f08080 lightcyan:e0ffff "
    "lightgoldenrodyellow:fafad2 lightgray:d3d3d3 lightgreen:90ee90 lightgrey:d3d3d3 lightpink:ffb6c1 "
    "lightsalmon:ffa07a lightseagreen:20b2aa lightskyblue:87cefa lightslategray:778899 "
    "lightslategrey:778899 lightsteelblue:b0c4de lightyellow:ffffe0 lime:00ff00 limegreen:32cd32 "
    "linen:faf0e6 magenta:ff00ff maroon:800000 mediumaquamarine:66cdaa mediumblue:0000cd "
    "mediumorchid:ba55d3 mediumpurple:9370db mediumseagreen:3cb371 mediumslateblue:7b68ee "
    "mediumspringgreen:00fa9a mediumturquoise:48d1cc mediumvioletred:c71585 midnightblue:191970 "
    "mintcream:f5fffa mistyrose:ffe4e1 moccasin:ffe4b5 navajowhite:ffdead navy:000080 oldlace:fdf5e6 "
    "olive:808000 olivedrab:6b8e23 orange:ffa500 orangered:ff4500 orchid:da70d6 palegoldenrod:eee8aa "
    "palegreen:98fb98 paleturquoise:afeeee palevioletred:db7093 papayawhip:ffefd5 peachpuff:ffdab9 "
    "peru:cd853f pink:ffc0cb plum:dda0dd powderblue:b0e0e6 purple:800080 rebeccapurple:663399 "
    "red:ff0000 rosybrown:bc8f8f royalblue:4169e1 saddlebrown:8b4513 salmon:fa8072 sandybrown:f4a460 "
    "seagreen:2e8b57 seashell:fff5ee sienna:a0522d silver:c0c0c0 skyblue:87ceeb slateblue:6a5acd "
    "slategray:708090 slategrey:708090 snow:fffafa springgreen:00ff7f steelblue:4682b4 tan:d2b48c "
    "teal:008080 thistle:d8bfd8 tomato:ff6347 turquoise:40e0d0 violet:ee82ee wheat:f5deb3 "
    "white:ffffff whitesmoke:f5f5f5 yellow:ffff00 yellowgreen:9acd32")
_NAMED = {entry[:entry.index(":")]: entry[entry.index(":") + 1:] for entry in _NAMED_TEXT.split(" ")}

# The style properties read, and those inherited (SVG 1.1, Appendix N).
_PROPERTIES = {
    "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-linecap",
    "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "opacity", "display", "visibility", "color",
    "font-family", "font-size", "font-weight", "font-style", "text-anchor", "clip-path", "clip-rule",
    "stop-color", "stop-opacity",
}
_INHERITED = {
    "fill", "fill-opacity", "fill-rule", "stroke", "stroke-opacity", "stroke-linecap", "stroke-linejoin",
    "visibility", "color", "font-family", "font-weight", "font-style", "text-anchor", "clip-rule",
}
_FONT_SIZES = {"xx-small": 9.0, "x-small": 10.0, "small": 13.0, "medium": 16.0, "large": 18.0,
               "x-large": 24.0, "xx-large": 32.0}
_UNITS = {"": 1.0, "px": 1.0, "pt": 4 / 3, "pc": 16.0, "mm": 96 / 25.4, "cm": 96 / 2.54, "in": 96.0}
_PATH_ARGS = {"M": 2, "L": 2, "H": 1, "V": 1, "C": 6, "S": 4, "Q": 4, "T": 2, "A": 7}
_SHAPES = ("rect", "circle", "ellipse", "line", "polyline", "polygon", "path")
# What is drawn where it is; everything else (defs, symbol, gradients, clipPath, style...) only where it is used.
_DRAWN = {"g", "a", "switch", "svg", "use", "text", "image", *_SHAPES}


def _lower(text: str) -> str:
    """ASCII lowercase, the same in every language."""
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in text)


def _error(message: str) -> ValueError:
    return ValueError(f"the SVG is not well-formed: {message}")


# -- XML ---------------------------------------------------------------------------


class _Node:
    __slots__ = ("_classes", "attrs", "children", "kids", "name", "parent")

    def __init__(self, name: str, attrs: dict[str, str]) -> None:
        self.name = name
        self.attrs = attrs
        self.children: list[_Node | str] = []  # elements and text, in order
        self.kids: list[_Node] = []  # the elements alone
        self.parent: _Node | None = None
        self._classes: dict[str, None] | None = None

    def classes(self) -> dict[str, None]:
        """The names in its class attribute, each once."""
        if self._classes is None:
            self._classes = dict.fromkeys(c for c in self.attrs.get("class", "").split(" ") if c)
        return self._classes

    def elements(self) -> list[_Node]:
        return self.kids

    def text(self) -> str:
        return "".join(c for c in self.children if isinstance(c, str))


def _decode_bytes(data: bytes) -> str:
    try:
        if data.startswith(b"\xef\xbb\xbf"):
            return data[3:].decode("utf-8")
        if data.startswith(b"\xfe\xff"):
            return data[2:].decode("utf-16-be")
        if data.startswith(b"\xff\xfe"):
            return data[2:].decode("utf-16-le")
        if data.startswith(b"<?xml"):
            end = data.find(b"?>")
            declaration = _lower(data[:max(end, 0)].decode("latin-1"))
            for quote in ('"', "'"):
                at = declaration.find("encoding=" + quote)
                if at >= 0:
                    close = declaration.find(quote, at + 10)
                    name = declaration[at + 10:close if close >= 0 else len(declaration)]
                    if name in ("iso-8859-1", "latin1", "latin-1", "us-ascii", "ascii"):
                        return data.decode("latin-1")
                    if name not in ("utf-8", "utf8"):
                        raise ValueError(f"the SVG's encoding {name!r} is not supported: use UTF-8")
        return data.decode("utf-8")
    except UnicodeDecodeError:
        raise ValueError("the SVG is not valid UTF-8 or UTF-16") from None


_PREDEFINED = {"lt": "<", "gt": ">", "amp": "&", "quot": '"', "apos": "'"}


def _entities(text: str) -> str:
    """Replace the predefined entities and character references (XML 1.0, 4.1
    and 4.6); anything else is left as it is."""
    if "&" not in text:
        return text
    out = []
    pos = 0
    while True:
        at = text.find("&", pos)
        if at < 0:
            out.append(text[pos:])
            return "".join(out)
        out.append(text[pos:at])
        end = text.find(";", at, at + 13)
        name = text[at + 1:end] if end > 0 else ""
        value = _PREDEFINED.get(name)
        if value is None and len(name) > 1 and name[0] == "#":
            hexadecimal = name[1] in "xX"
            digits = name[2:] if hexadecimal else name[1:]
            if digits and all(c in (_HEX if hexadecimal else "0123456789") for c in digits):
                code = int(digits, 16 if hexadecimal else 10)
                if 0 < code <= 0x10FFFF and not 0xD800 <= code <= 0xDFFF:
                    value = chr(code)
        if value is None:
            out.append("&")
            pos = at + 1
        else:
            out.append(value)
            pos = end + 1


def _parse_xml(text: str) -> _Node:
    """The document element, read by a small XML parser: no DTD is read and no
    entities but the predefined ones are expanded."""
    stack: list[_Node] = []
    root: _Node | None = None
    pos, n = 0, len(text)
    while pos < n:
        lt = text.find("<", pos)
        if lt < 0:
            lt = n
        if lt > pos:
            if stack:
                stack[-1].children.append(_entities(text[pos:lt]))
            pos = lt
            continue
        if text.startswith("<?", pos):
            end = text.find("?>", pos)
            if end < 0:
                raise _error("an unclosed processing instruction")
            pos = end + 2
        elif text.startswith("<!--", pos):
            end = text.find("-->", pos + 4)
            if end < 0:
                raise _error("an unclosed comment")
            pos = end + 3
        elif text.startswith("<![CDATA[", pos):
            end = text.find("]]>", pos)
            if end < 0:
                raise _error("an unclosed CDATA section")
            if stack:
                stack[-1].children.append(text[pos + 9:end])
            pos = end + 3
        elif text.startswith("<!", pos):  # a DOCTYPE: its internal subset is skipped, not read
            end = text.find(">", pos)
            bracket = text.find("[", pos, max(end, pos))
            if bracket >= 0:
                close = text.find("]", bracket)
                end = text.find(">", close) if close >= 0 else -1
            if end < 0:
                raise _error("an unclosed declaration")
            pos = end + 1
        elif text.startswith("</", pos):
            end = text.find(">", pos)
            if end < 0:
                raise _error("an unclosed end tag")
            name = text[pos + 2:end].strip(_WS)
            if not stack or stack[-1].name != name[name.rfind(":") + 1:]:
                raise _error(f"</{name}> does not close the open element")
            stack.pop()
            pos = end + 1
        else:
            if root is not None and not stack:
                raise _error("more than one document element")
            node, empty, pos = _start_tag(text, pos + 1)
            if stack:
                stack[-1].children.append(node)
                stack[-1].kids.append(node)
                node.parent = stack[-1]
            else:
                root = node
            if not empty:
                if len(stack) >= MAX_DEPTH:
                    raise ValueError(f"the SVG nests elements more than {MAX_DEPTH} deep")
                stack.append(node)
    if root is None:
        raise _error("no document element")
    if stack:
        raise _error("the document ends inside an element")
    if root.name != "svg":
        raise ValueError(f"the document element is <{root.name}>, not <svg>")
    return root


def _start_tag(text: str, pos: int) -> tuple[_Node, bool, int]:
    """A start tag's element, whether it is empty (``/>``), and where it ends."""
    n = len(text)
    start = pos
    while pos < n and text[pos] not in _WS and text[pos] not in "/>":
        pos += 1
    name = text[start:pos]
    if not name:
        raise _error("a tag without a name")
    attrs: dict[str, str] = {}
    while True:
        while pos < n and text[pos] in _WS:
            pos += 1
        if pos >= n:
            raise _error(f"an unclosed <{name}> tag")
        if text[pos] == ">":
            return _Node(name[name.rfind(":") + 1:], attrs), False, pos + 1
        if text.startswith("/>", pos):
            return _Node(name[name.rfind(":") + 1:], attrs), True, pos + 2
        start = pos
        while pos < n and text[pos] not in _WS and text[pos] not in "=/>":
            pos += 1
        key = text[start:pos]
        while pos < n and text[pos] in _WS:
            pos += 1
        if not key or pos >= n or text[pos] != "=":
            raise _error(f"an attribute without a value in <{name}>")
        pos += 1
        while pos < n and text[pos] in _WS:
            pos += 1
        if pos >= n or text[pos] not in "\"'":
            raise _error(f"an unquoted attribute in <{name}>")
        end = text.find(text[pos], pos + 1)
        if end < 0:
            raise _error(f"an unclosed attribute in <{name}>")
        value = _entities(text[pos + 1:end].replace("\t", " ").replace("\n", " ").replace("\r", " "))
        pos = end + 1
        colon = key.find(":")
        if colon < 0:
            attrs.setdefault(key, value)
        elif key[colon + 1:] == "href" and "href" not in attrs:  # xlink:href
            attrs["href"] = value


# -- numbers, lengths and colors -------------------------------------------------------


def _scan_number(s: str, pos: int) -> tuple[float, int] | None:
    """A number at ``pos`` (SVG 1.1, 8.3.1) and where it ends; None if there is none."""
    n = len(s)
    i = pos
    if i < n and s[i] in "+-":
        i += 1
    start = i
    while i < n and "0" <= s[i] <= "9":
        i += 1
    digits = i - start
    if i < n and s[i] == ".":
        j = i + 1
        while j < n and "0" <= s[j] <= "9":
            j += 1
        if digits == 0 and j == i + 1:
            return None
        i = j
    elif digits == 0:
        return None
    if i < n and s[i] in "eE":
        j = i + 1
        if j < n and s[j] in "+-":
            j += 1
        k = j
        while k < n and "0" <= s[k] <= "9":
            k += 1
        if k > j:
            i = k
    value = float(s[pos:i])
    if not math.isfinite(value):
        return None
    return value, i


def _skip(s: str, pos: int) -> int:
    """Skip white space and at most one comma."""
    n = len(s)
    while pos < n and s[pos] in _WS:
        pos += 1
    if pos < n and s[pos] == ",":
        pos += 1
        while pos < n and s[pos] in _WS:
            pos += 1
    return pos


def _numbers(s: str) -> list[float] | None:
    """A list of numbers separated by white space or commas; None if malformed."""
    out = []
    pos = _skip(s, 0)
    while pos < len(s):
        scanned = _scan_number(s, pos)
        if scanned is None:
            return None
        out.append(scanned[0])
        pos = _skip(s, scanned[1])
    return out


def _length_unit(value: str) -> tuple[float, str] | None:
    """A length as its number and unit (lowercase), or None."""
    v = value.strip(_WS)
    scanned = _scan_number(v, 0)
    if scanned is None:
        return None
    unit = _lower(v[scanned[1]:])
    if unit not in _UNITS and unit not in ("em", "ex", "%"):
        return None
    return scanned[0], unit


def _opacity(value: str | None) -> float:
    if value is None:
        return 1.0
    v = value.strip(_WS)
    scanned = _scan_number(v, 0)
    if scanned is None or scanned[1] != len(v) and v[scanned[1]:] != "%":
        return 1.0
    number = scanned[0] / 100 if v.endswith("%") else scanned[0]
    return min(1.0, max(0.0, number))


def _hue(h: float, m1: float, m2: float) -> float:
    h = h - math.floor(h)
    if h * 6 < 1:
        return m1 + (m2 - m1) * h * 6
    if h * 2 < 1:
        return m2
    if h * 3 < 2:
        return m1 + (m2 - m1) * (2 / 3 - h) * 6
    return m1


def _color(value: str) -> tuple[float, float, float, float] | None:
    """A CSS color as RGB and alpha, each from 0 to 1, or None if it is not one."""
    v = _lower(value.strip(_WS))
    if v == "transparent":
        return (0.0, 0.0, 0.0, 0.0)
    if v in _NAMED:
        v = "#" + _NAMED[v]
    if v.startswith("#"):
        h = v[1:]
        if not h or not all(c in _HEX for c in h):
            return None
        if len(h) in (3, 4):
            parts = [int(c, 16) * 17 for c in h]
        elif len(h) in (6, 8):
            parts = [int(h[i:i + 2], 16) for i in range(0, len(h), 2)]
        else:
            return None
        alpha = parts[3] / 255 if len(parts) == 4 else 1.0
        return (parts[0] / 255, parts[1] / 255, parts[2] / 255, alpha)
    for function in ("rgba(", "rgb(", "hsla(", "hsl("):
        if v.startswith(function) and v.endswith(")"):
            inner = v[len(function):-1].replace(",", " ").replace("/", " ")
            parts = [p for p in inner.split(" ") if p]
            if len(parts) not in (3, 4):
                return None
            values = []
            for i, part in enumerate(parts):
                percent = part.endswith("%")
                text = part[:-1] if percent else part
                if function.startswith("hsl") and i == 0 and text.endswith("deg"):
                    text = text[:-3]
                scanned = _scan_number(text, 0)
                if scanned is None or scanned[1] != len(text):
                    return None
                values.append((scanned[0], percent))
            alpha = 1.0
            if len(values) == 4:
                number, percent = values[3]
                alpha = min(1.0, max(0.0, number / 100 if percent else number))
            if function.startswith("rgb"):
                rgb = [min(255.0, max(0.0, n * 255 / 100 if p else n)) / 255 for n, p in values[:3]]
                return (rgb[0], rgb[1], rgb[2], alpha)
            hue = values[0][0] / 360
            s = min(1.0, max(0.0, values[1][0] / 100))
            lightness = min(1.0, max(0.0, values[2][0] / 100))
            m2 = lightness * (s + 1) if lightness <= 0.5 else lightness + s - lightness * s
            m1 = lightness * 2 - m2
            return (_hue(hue + 1 / 3, m1, m2), _hue(hue, m1, m2), _hue(hue - 1 / 3, m1, m2), alpha)
    return None


# Sine, cosine and arc tangent from + - * / and square roots alone, which every language
# rounds the same way, so that arcs and rotations are the same bytes everywhere
# (library trigonometry may differ in its last bit). Taylor series, after reduction.
_PIO2_HI = 1.5707963267948966  # pi/2 as a double, and what it leaves out
_PIO2_LO = 6.123233995736766e-17
_SIN = (-0.16666666666666666, 0.008333333333333333, -0.0001984126984126984, 2.7557319223985893e-06,
        -2.505210838544172e-08, 1.6059043836821613e-10, -7.647163731819816e-13, 2.8114572543455206e-15,
        -8.22063524662433e-18)  # (-1)^n / (2n+1)!
_COS = (-0.5, 0.041666666666666664, -0.001388888888888889, 2.48015873015873e-05, -2.755731922398589e-07,
        2.08767569878681e-09, -1.1470745597729725e-11, 4.779477332387385e-14,
        -1.5619206968586225e-16)  # (-1)^n / (2n)!
_ATAN = tuple((-1) ** n / (2 * n + 1) for n in range(1, 13))
_TAN_PI_8 = 0.41421356237309503


def _sin_cos(x: float) -> tuple[float, float]:
    """sin and cos of a finite angle in radians."""
    k = math.floor(x / _PIO2_HI + 0.5)
    r = (x - k * _PIO2_HI) - k * _PIO2_LO
    z = r * r
    ps = _SIN[8]
    pc = _COS[8]
    for i in range(7, -1, -1):
        ps = ps * z + _SIN[i]
        pc = pc * z + _COS[i]
    sin = r + r * z * ps
    cos = 1.0 + z * pc
    quadrant = k % 4
    if quadrant == 0:
        return sin, cos
    if quadrant == 1:
        return cos, -sin
    if quadrant == 2:
        return -sin, -cos
    return -cos, sin


def _atan(t: float) -> float:
    """atan of t, from 0 to 1."""
    base = 0.0
    if t > _TAN_PI_8:
        base = math.pi / 4
        t = (t - 1) / (t + 1)
    u = t / (1 + math.sqrt(1 + t * t))  # half the angle
    z = u * u
    p = _ATAN[11]
    for i in range(10, -1, -1):
        p = p * z + _ATAN[i]
    return base + 2 * (u + u * z * p)


def _atan2(y: float, x: float) -> float:
    if x == 0 and y == 0:
        return 0.0
    ax, ay = abs(x), abs(y)
    a = _atan(ay / ax) if ay <= ax else math.pi / 2 - _atan(ax / ay)
    if x < 0:
        a = math.pi - a
    return -a if y < 0 else a


def _angle(degrees: float) -> tuple[float, float]:
    """cos and sin of an angle in degrees, exact at multiples of 90."""
    d = math.fmod(degrees, 360)  # exact
    if d < 0:
        d += 360
    if d >= 360:
        d -= 360
    if d % 90 == 0:
        return ((1.0, 0.0), (0.0, 1.0), (-1.0, 0.0), (0.0, -1.0))[int(d) // 90]
    sin, cos = _sin_cos(d * (math.pi / 180))
    return cos, sin


def _transform(value: str) -> Matrix | None:
    """A ``transform`` attribute's matrix (SVG 1.1, 7.6), or None if it is malformed."""
    result = _IDENTITY
    s = value
    pos = _skip(s, 0)
    n = len(s)
    while pos < n:
        start = pos
        while pos < n and ("a" <= s[pos] <= "z" or "A" <= s[pos] <= "Z"):
            pos += 1
        name = s[start:pos]
        while pos < n and s[pos] in _WS:
            pos += 1
        if pos >= n or s[pos] != "(":
            return None
        close = s.find(")", pos)
        if close < 0:
            return None
        args = _numbers(s[pos + 1:close])
        if args is None:
            return None
        pos = _skip(s, close + 1)
        count = len(args)
        if name == "matrix" and count == 6:
            m: Matrix = (args[0], args[1], args[2], args[3], args[4], args[5])
        elif name == "translate" and count in (1, 2):
            m = (1.0, 0.0, 0.0, 1.0, args[0], args[1] if count == 2 else 0.0)
        elif name == "scale" and count in (1, 2):
            m = (args[0], 0.0, 0.0, args[1] if count == 2 else args[0], 0.0, 0.0)
        elif name == "rotate" and count in (1, 3):
            cos, sin = _angle(args[0])
            cx, cy = (args[1], args[2]) if count == 3 else (0.0, 0.0)
            m = (cos, sin, -sin, cos, cx - cos * cx + sin * cy, cy - sin * cx - cos * cy)
        elif name in ("skewX", "skewY") and count == 1:
            cos, sin = _angle(args[0])
            if cos == 0:
                return None
            t = sin / cos
            m = (1.0, 0.0, t, 1.0, 0.0, 0.0) if name == "skewX" else (1.0, t, 0.0, 1.0, 0.0, 0.0)
        else:
            return None
        result = multiply(m, result)
    return result


def _invert(m: Matrix) -> Matrix | None:
    det = m[0] * m[3] - m[1] * m[2]
    if det == 0 or not math.isfinite(det):
        return None
    return (m[3] / det, -m[1] / det, -m[2] / det, m[0] / det,
            (m[2] * m[5] - m[3] * m[4]) / det, (m[1] * m[4] - m[0] * m[5]) / det)


# -- paths -------------------------------------------------------------------------

# A path is a list of segments in absolute coordinates: ("M", x, y), ("L", x, y),
# ("C", x1, y1, x2, y2, x, y) and ("Z",).
Path = list[tuple]


def _arc(path: Path, x1: float, y1: float, rx: float, ry: float, angle: float, large: bool, sweep: bool,
         x2: float, y2: float) -> None:
    """An elliptical arc as Bézier curves (SVG 1.1, F.6.5 and F.6.6)."""
    if x1 == x2 and y1 == y2:
        return
    rx, ry = abs(rx), abs(ry)
    if rx == 0 or ry == 0:
        path.append(("L", x2, y2))
        return
    cos, sin = _angle(angle)
    dx, dy = (x1 - x2) / 2, (y1 - y2) / 2
    x1p = cos * dx + sin * dy
    y1p = -sin * dx + cos * dy
    lam = (x1p / rx) * (x1p / rx) + (y1p / ry) * (y1p / ry)
    if lam > 1:
        root = math.sqrt(lam)
        rx, ry = rx * root, ry * root
    numerator = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    denominator = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    ratio = numerator / denominator if denominator > 0 else 0.0
    coef = math.sqrt(ratio) if ratio > 0 else 0.0  # NaN too gives 0
    if large == sweep:
        coef = -coef
    cxp = coef * rx * y1p / ry
    cyp = -coef * ry * x1p / rx
    cx = cos * cxp - sin * cyp + (x1 + x2) / 2
    cy = sin * cxp + cos * cyp + (y1 + y2) / 2
    ux, uy = (x1p - cxp) / rx, (y1p - cyp) / ry
    vx, vy = (-x1p - cxp) / rx, (-y1p - cyp) / ry
    if not all(math.isfinite(v) for v in (rx, ry, cx, cy, ux, uy, vx, vy)):
        path.append(("L", x2, y2))  # too large or too small to draw as an arc
        return
    theta = _atan2(uy, ux)
    delta = _atan2(ux * vy - uy * vx, ux * vx + uy * vy)
    if not (math.isfinite(theta) and math.isfinite(delta)):
        path.append(("L", x2, y2))
        return
    if not sweep and delta > 0:
        delta -= 2 * math.pi
    elif sweep and delta < 0:
        delta += 2 * math.pi
    count = max(1, math.ceil(abs(delta) / (math.pi / 2) - 1e-9))
    step = delta / count
    sin_q, cos_q = _sin_cos(step / 4)
    t = 4 / 3 * (sin_q / cos_q)

    def point(ex: float, ey: float) -> tuple[float, float]:
        return cx + rx * cos * ex - ry * sin * ey, cy + rx * sin * ex + ry * cos * ey

    a = theta
    for i in range(count):
        b = theta + step * (i + 1)
        sin_a, cos_a = _sin_cos(a)
        sin_b, cos_b = _sin_cos(b)
        p1 = point(cos_a - t * sin_a, sin_a + t * cos_a)
        p2 = point(cos_b + t * sin_b, sin_b - t * cos_b)
        p3 = (x2, y2) if i == count - 1 else point(cos_b, sin_b)
        path.append(("C", p1[0], p1[1], p2[0], p2[1], p3[0], p3[1]))
        a = b


def _path_data(d: str) -> Path:
    """The segments of path data (SVG 1.1, 8.3), up to the first error."""
    path: Path = []
    n = len(d)
    pos = _skip(d, 0)
    command = ""
    x = y = start_x = start_y = 0.0
    last_control: tuple[float, float] | None = None  # for S and T
    last_kind = ""
    while pos < n:
        ch = d[pos]
        if ("a" <= ch <= "z" or "A" <= ch <= "Z"):
            if ch.upper() not in _PATH_ARGS and ch not in "Zz":
                break
            command = ch
            pos = _skip(d, pos + 1)
            if ch in "Zz":
                if path and path[-1][0] != "Z":  # closing again does nothing
                    path.append(("Z",))
                x, y = start_x, start_y
                last_kind = ""
                continue
        elif not command or command in "Zz":
            break
        upper = command.upper()
        if not path and upper != "M":
            break
        args: list[float] = []
        for i in range(_PATH_ARGS[upper]):
            if upper == "A" and i in (3, 4):
                if pos < n and d[pos] in "01":
                    args.append(float(d[pos]))
                    pos = _skip(d, pos + 1)
                    continue
                break
            scanned = _scan_number(d, pos)
            if scanned is None:
                break
            args.append(scanned[0])
            pos = _skip(d, scanned[1])
        if len(args) < _PATH_ARGS[upper]:
            break
        relative = command.islower()
        ox, oy = (x, y) if relative else (0.0, 0.0)
        if path and path[-1][0] == "Z" and upper != "M":
            path.append(("M", x, y))
        kind = upper
        if upper == "M":
            x, y = ox + args[0], oy + args[1]
            start_x, start_y = x, y
            path.append(("M", x, y))
            command = "l" if relative else "L"
        elif upper == "L":
            x, y = ox + args[0], oy + args[1]
            path.append(("L", x, y))
        elif upper == "H":
            x = (x if relative else 0.0) + args[0]
            path.append(("L", x, y))
        elif upper == "V":
            y = (y if relative else 0.0) + args[0]
            path.append(("L", x, y))
        elif upper in ("C", "S"):
            if upper == "C":
                c1 = (ox + args[0], oy + args[1])
                rest = args[2:]
            else:
                c1 = (2 * x - last_control[0], 2 * y - last_control[1]) if last_kind == "C" and \
                    last_control is not None else (x, y)
                rest = args
            c2 = (ox + rest[0], oy + rest[1])
            x, y = ox + rest[2], oy + rest[3]
            path.append(("C", c1[0], c1[1], c2[0], c2[1], x, y))
            last_control = c2
            kind = "C"
        elif upper in ("Q", "T"):
            if upper == "Q":
                q = (ox + args[0], oy + args[1])
                end = (ox + args[2], oy + args[3])
            else:
                q = (2 * x - last_control[0], 2 * y - last_control[1]) if last_kind == "Q" and \
                    last_control is not None else (x, y)
                end = (ox + args[0], oy + args[1])
            path.append(("C", x + 2 / 3 * (q[0] - x), y + 2 / 3 * (q[1] - y),
                         end[0] + 2 / 3 * (q[0] - end[0]), end[1] + 2 / 3 * (q[1] - end[1]), end[0], end[1]))
            x, y = end
            last_control = q
            kind = "Q"
        else:  # A
            ex, ey = ox + args[5], oy + args[6]
            _arc(path, x, y, args[0], args[1], args[2], args[3] != 0, args[4] != 0, ex, ey)
            x, y = ex, ey
        last_kind = kind
    return path


def _ellipse_path(cx: float, cy: float, rx: float, ry: float) -> Path:
    kx, ky = rx * _KAPPA, ry * _KAPPA
    return [("M", cx + rx, cy),
            ("C", cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry),
            ("C", cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy),
            ("C", cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry),
            ("C", cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy), ("Z",)]


def _rect_path(x: float, y: float, w: float, h: float, rx: float, ry: float) -> Path:
    if rx <= 0 or ry <= 0:
        return [("M", x, y), ("L", x + w, y), ("L", x + w, y + h), ("L", x, y + h), ("Z",)]
    kx, ky = rx * _KAPPA, ry * _KAPPA
    return [("M", x + rx, y), ("L", x + w - rx, y),
            ("C", x + w - rx + kx, y, x + w, y + ry - ky, x + w, y + ry), ("L", x + w, y + h - ry),
            ("C", x + w, y + h - ry + ky, x + w - rx + kx, y + h, x + w - rx, y + h), ("L", x + rx, y + h),
            ("C", x + rx - kx, y + h, x, y + h - ry + ky, x, y + h - ry), ("L", x, y + ry),
            ("C", x, y + ry - ky, x + rx - kx, y, x + rx, y), ("Z",)]


def _to_shape(path: Path, m: Matrix | None = None, shape: Shape | None = None) -> Shape:
    """The path as a :class:`Shape`, its points transformed by ``m``."""
    shape = shape if shape is not None else Shape()
    for seg in path:
        kind = seg[0]
        if kind == "Z":
            shape.close()
            continue
        pts = list(seg[1:])
        if m is not None:
            for i in range(0, len(pts), 2):
                px, py = pts[i], pts[i + 1]
                pts[i], pts[i + 1] = m[0] * px + m[2] * py + m[4], m[1] * px + m[3] * py + m[5]
        if kind == "M":
            shape.move_to(pts[0], pts[1])
        elif kind == "L":
            shape.line_to(pts[0], pts[1])
        else:
            shape.curve_to(*pts)
    return shape


def _shape(path: Path, m: Matrix | None = None) -> Shape | None:
    """The path as a :class:`Shape`; None if a point is too far away to write."""
    try:
        return _to_shape(path, m)
    except ValueError:
        return None


def _draws(path: Path) -> bool:
    return any(seg[0] in ("L", "C") for seg in path)


def _bbox(path: Path) -> tuple[float, float, float, float] | None:
    """The tight bounding box (x0, y0, x1, y1) of a path, curves' extremes included."""
    xs: list[float] = []
    ys: list[float] = []
    x = y = 0.0
    for seg in path:
        if seg[0] in ("M", "L"):
            x, y = seg[1], seg[2]
            xs.append(x)
            ys.append(y)
        elif seg[0] == "C":
            for p0, p1, p2, p3, out in ((x, seg[1], seg[3], seg[5], xs), (y, seg[2], seg[4], seg[6], ys)):
                out.append(p3)
                a = -p0 + 3 * p1 - 3 * p2 + p3
                b = 2 * (p0 - 2 * p1 + p2)
                c = p1 - p0
                roots: list[float] = []
                if abs(a) < 1e-12:
                    if b != 0:
                        roots.append(-c / b)
                else:
                    disc = b * b - 4 * a * c
                    if disc >= 0:
                        root = math.sqrt(disc)
                        roots += [(-b + root) / (2 * a), (-b - root) / (2 * a)]
                for t in roots:
                    if 0 < t < 1:
                        u = 1 - t
                        out.append(u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3)
            x, y = seg[5], seg[6]
    if not xs:
        return None
    return min(xs), min(ys), max(xs), max(ys)


# -- styles ------------------------------------------------------------------------


class _Rule:
    __slots__ = ("classes", "declarations", "element", "id", "order", "specificity")

    def __init__(self, element: str | None, id_: str | None, classes: list[str],
                 declarations: list[tuple[str, str]], order: int) -> None:
        self.element = element
        self.id = id_
        self.classes = classes
        self.declarations = declarations
        self.order = order
        self.specificity = (100 if id_ is not None else 0) + 10 * len(classes) + (1 if element else 0)

    def bucket(self) -> str:
        """Where the rule is indexed: by its id, else its first class, else its type."""
        if self.id is not None:
            return "#" + self.id
        if self.classes:
            return "." + self.classes[0]
        return self.element if self.element is not None else "*"

    def matches(self, node: _Node) -> bool:
        if self.element is not None and self.element != node.name:
            return False
        if self.id is not None and node.attrs.get("id") != self.id:
            return False
        if self.classes:
            own = node.classes()
            return all(c in own for c in self.classes)
        return True


def _declarations(text: str) -> list[tuple[str, str]]:
    out = []
    for part in text.split(";"):
        colon = part.find(":")
        if colon < 0:
            continue
        name = _lower(part[:colon].strip(_WS))
        value = part[colon + 1:].strip(_WS)
        if value.endswith("!important"):
            value = value[:-10].strip(_WS)
        if name in _PROPERTIES and value:
            out.append((name, value))
    return out


def _strip_comments(text: str) -> str:
    out = []
    pos = 0
    while True:
        at = text.find("/*", pos)
        if at < 0:
            out.append(text[pos:])
            return "".join(out)
        out.append(text[pos:at])
        end = text.find("*/", at + 2)
        if end < 0:
            return "".join(out)
        pos = end + 2


def _selector(text: str) -> tuple[str | None, str | None, list[str]] | None:
    """A compound selector of a type, an id and classes; None for anything else."""
    s = text.strip(_WS)
    if not s:
        return None
    element = None
    id_ = None
    classes: list[str] = []
    pos = 0
    n = len(s)

    def ident(at: int) -> int:
        while at < n and (s[at].isalnum() or s[at] in "-_") and ord(s[at]) < 128:
            at += 1
        return at

    if s[0] == "*":
        pos = 1
    elif s[0] not in ".#":
        pos = ident(0)
        if pos == 0:
            return None
        element = s[:pos]
    while pos < n:
        if s[pos] not in ".#":
            return None
        end = ident(pos + 1)
        if end == pos + 1:
            return None
        if s[pos] == ".":
            classes.append(s[pos + 1:end])
        else:
            id_ = s[pos + 1:end]
        pos = end
    return element, id_, classes


def _stylesheet(text: str, rules: list[_Rule]) -> None:
    """Add the rules of a style sheet; at-rules and other selectors are skipped."""
    s = _strip_comments(text)
    pos = 0
    n = len(s)
    while pos < n:
        brace = s.find("{", pos)
        if brace < 0:
            return
        prelude = s[pos:brace].strip(_WS)
        depth = 1
        end = brace + 1
        while end < n and depth:
            if s[end] == "{":
                depth += 1
            elif s[end] == "}":
                depth -= 1
            end += 1
        body = s[brace + 1:end - 1]
        pos = end
        semicolon = prelude.rfind(";")  # an at-rule without a block, such as @import, before it
        if semicolon >= 0:
            prelude = prelude[semicolon + 1:].strip(_WS)
        if prelude.startswith("@"):
            continue
        declarations = _declarations(body)
        for part in prelude.split(","):
            selector = _selector(part)
            if selector is not None:
                rules.append(_Rule(selector[0], selector[1], selector[2], declarations, len(rules)))


class _Style:
    """The computed style of an element: keywords and colors as text, lengths as numbers."""

    __slots__ = ("dash", "dash_offset", "font_size", "props", "stroke_width")

    def __init__(self) -> None:
        self.props: dict[str, str] = {}
        self.font_size = 16.0
        self.stroke_width = 1.0
        self.dash: list[float] | None = None
        self.dash_offset = 0.0


# -- the document ------------------------------------------------------------------


class Svg:
    """An SVG document, read once and drawn with :meth:`Page.draw_svg` as often as
    needed. ``width`` and ``height`` are its size in points, from its ``width``
    and ``height`` attributes (or its ``viewBox``), one CSS pixel being 0.75
    point."""

    def __init__(self, data: str | bytes) -> None:
        text = _decode_bytes(data) if isinstance(data, (bytes, bytearray)) else str(data)
        self._root = _parse_xml(text)
        self._ids: dict[str, _Node] = {}
        self._rules: list[_Rule] = []
        stack = [self._root]
        while stack:  # document order, for the first of each id
            node = stack.pop()
            node_id = node.attrs.get("id")
            if node_id is not None and node_id not in self._ids:
                self._ids[node_id] = node
            if node.name == "style" and _lower(node.attrs.get("type", "text/css")) == "text/css":
                _stylesheet(node.text(), self._rules)
            stack.extend(reversed(node.elements()))
        self._rules.sort(key=lambda r: (r.specificity, r.order))
        self._buckets: dict[str, list[_Rule]] = {}
        for rule in self._rules:
            self._buckets.setdefault(rule.bucket(), []).append(rule)
        self._bad_uses: set[int] = set()
        self._check_work()
        self._images: dict[int, Image | None] = {}
        view_box = self._view_box(self._root)
        width = self._root_length(self._root.attrs.get("width"))
        height = self._root_length(self._root.attrs.get("height"))
        if width is None:
            width = view_box[2] if view_box else 300.0
            if height is not None and view_box:
                width = height * view_box[2] / view_box[3]
        if height is None:
            height = width * view_box[3] / view_box[2] if view_box else 150.0
        #: The width in points.
        self.width = width * 0.75
        #: The height in points.
        self.height = height * 0.75
        if not (0 < self.width < math.inf and 0 < self.height < math.inf):
            raise ValueError("the SVG's width and height must be positive and finite")

    @classmethod
    def open(cls, path: str | os.PathLike[str]) -> "Svg":
        """Read an SVG file."""
        with open(path, "rb") as f:
            return cls(f.read())

    @staticmethod
    def _root_length(value: str | None) -> float | None:
        if value is None:
            return None
        parsed = _length_unit(value)
        if parsed is None or parsed[1] in ("%", "em", "ex"):
            return None
        number = parsed[0] * _UNITS[parsed[1]]
        return number if number > 0 else None

    @staticmethod
    def _view_box(node: _Node) -> tuple[float, float, float, float] | None:
        value = node.attrs.get("viewBox")
        numbers = _numbers(value) if value is not None else None
        if numbers is None or len(numbers) != 4 or numbers[2] <= 0 or numbers[3] <= 0:
            return None
        return numbers[0], numbers[1], numbers[2], numbers[3]

    @staticmethod
    def _keys(node: _Node) -> list[str]:
        """The rule buckets that may hold rules matching ``node``."""
        keys = ["*", node.name]
        if "id" in node.attrs:
            keys.append("#" + node.attrs["id"])
        return keys + ["." + name for name in node.classes()]

    def _candidates(self, node: _Node) -> list[_Rule]:
        """The style rules that may match ``node``, in the order they apply."""
        if not self._rules:
            return []
        keys = self._keys(node)
        found: list[_Rule] = []
        for key in keys:
            found += self._buckets.get(key, [])
        if len(keys) > 2 or found:
            found.sort(key=lambda r: (r.specificity, r.order))
        return found

    def _target(self, node: _Node) -> _Node | None:
        href = node.attrs.get("href", "").strip(_WS)
        return self._ids.get(href[1:]) if href.startswith("#") else None

    def _check_work(self) -> None:
        """Find the ``use`` elements of themselves or of an element they are in,
        and check that drawing takes at most :data:`MAX_WORK`. The work of an
        element at a depth of ``use`` is its own, its children's and its
        target's one ``use`` deeper; worked out once for each, without
        recursion."""
        stack: list[_Node] = [self._root]
        while stack:
            node = stack.pop()
            if node.name == "use":
                target = self._target(node)
                ancestor: _Node | None = node
                while ancestor is not None and target is not None:
                    if ancestor is target:
                        self._bad_uses.add(id(node))
                        break
                    ancestor = ancestor.parent
            stack.extend(node.kids)
        work: dict[tuple[int, int], int] = {}
        bucket_work = {key: sum(len(rule.declarations) + len(rule.classes) + 1 for rule in rules)
                       for key, rules in self._buckets.items()}

        def edges(node: _Node, depth: int) -> list[tuple[_Node, int]]:
            out = [(kid, depth) for kid in node.kids]
            if node.name == "use" and id(node) not in self._bad_uses and depth < MAX_USE_DEPTH:
                target = self._target(node)
                if target is not None:
                    out.append((target, depth + 1))
            return out

        pending: list[tuple[_Node, int, list[tuple[_Node, int]], int]] = [
            (self._root, 0, edges(self._root, 0), 0)]
        while pending:
            node, depth, following, index = pending[-1]
            if index < len(following):
                pending[-1] = (node, depth, following, index + 1)
                child, child_depth = following[index]
                if (id(child), child_depth) not in work:
                    pending.append((child, child_depth, edges(child, child_depth), 0))
                continue
            pending.pop()
            total = 1 + sum(len(v) for v in node.attrs.values())
            if bucket_work:
                total += sum(bucket_work.get(key, 0) for key in self._keys(node))
            if node.name in ("text", "tspan"):
                total += len(node.text())
            for child, child_depth in following:
                total += work[(id(child), child_depth)]
            if total > MAX_WORK:  # the document as a whole takes at least as much
                raise ValueError(f"the SVG would take more than {MAX_WORK} steps to draw")
            work[(id(node), depth)] = total

    def draw(self, page: "Page", x: float, y: float, width: float | None = None,
             height: float | None = None) -> None:
        """Draw the document on ``page`` with its lower-left corner at (x, y):
        see :meth:`Page.draw_svg`."""
        if width is None and height is None:
            width, height = self.width, self.height
        elif width is None:
            width = height * self.width / self.height  # type: ignore[operator]
        elif height is None:
            height = width * self.height / self.width
        values = (float(x), float(y), float(width), float(height))  # type: ignore[arg-type]
        if not all(math.isfinite(v) for v in values) or values[2] <= 0 or values[3] <= 0:
            raise ValueError("an SVG is drawn at a finite position with a positive width and height")
        x, y, width, height = values
        _Renderer(self, page).root(x, y, width, height)


class _Context:
    """What drawing an element depends on besides its style: the viewport's size
    (for percentages), the opacity of the groups it is in, and how deep it is."""

    __slots__ = ("alpha", "depth", "height", "uses", "width")

    def __init__(self, width: float, height: float, alpha: float, uses: int, depth: int) -> None:
        self.width = width
        self.height = height
        self.alpha = alpha
        self.uses = uses
        self.depth = depth

    def with_size(self, width: float, height: float) -> "_Context":
        return _Context(width, height, self.alpha, self.uses, self.depth)


class _Renderer:
    def __init__(self, svg: Svg, page: "Page") -> None:
        self.svg = svg
        self.page = page

    # -- style

    def style(self, node: _Node, parent: _Style, ctx: _Context) -> _Style:
        declared: list[tuple[str, str]] = [(k, v.strip(_WS)) for k, v in node.attrs.items() if k in _PROPERTIES]
        for rule in self.svg._candidates(node):
            if rule.matches(node):
                declared += rule.declarations
        if "style" in node.attrs:
            declared += _declarations(node.attrs["style"])
        s = _Style()
        s.props = {k: v for k, v in parent.props.items() if k in _INHERITED}
        s.font_size = parent.font_size
        s.stroke_width = parent.stroke_width
        s.dash = parent.dash
        s.dash_offset = parent.dash_offset
        values: dict[str, str] = {}
        for name, value in declared:
            values[name] = value
        if "font-size" in values:
            v = _lower(values["font-size"])
            if v in _FONT_SIZES:
                s.font_size = _FONT_SIZES[v]
            elif v == "larger":
                s.font_size = min(parent.font_size * 1.2, 1e9)
            elif v == "smaller":
                s.font_size = parent.font_size / 1.2
            elif v != "inherit":
                parsed = _length_unit(v)
                if parsed is not None and parsed[0] >= 0:
                    number, unit = parsed
                    if unit == "%":
                        size = parent.font_size * number / 100
                    elif unit in ("em", "ex"):
                        size = parent.font_size * number * (0.5 if unit == "ex" else 1)
                    else:
                        size = number * _UNITS[unit]
                    if math.isfinite(size):
                        s.font_size = size
        for name, value in values.items():
            if name == "font-size":
                continue
            if _lower(value) == "inherit":
                if name in parent.props:
                    s.props[name] = parent.props[name]
                else:
                    s.props.pop(name, None)
                continue
            if name == "stroke-width":
                width = self.length(value, "", s, ctx)
                if width is not None and width >= 0:
                    s.stroke_width = width
            elif name == "stroke-dashoffset":
                offset = self.length(value, "", s, ctx)
                if offset is not None:
                    s.dash_offset = offset
            elif name == "stroke-dasharray":
                s.dash = self.dashes(value, s, ctx)
            else:
                s.props[name] = value
        return s

    def dashes(self, value: str, s: _Style, ctx: _Context) -> list[float] | None:
        if _lower(value.strip(_WS)) == "none":
            return None
        parts = [p for p in value.replace(",", " ").split(" ") if p]
        lengths = []
        for part in parts:
            length = self.length(part, "", s, ctx)
            if length is None or length < 0:
                return None
            lengths.append(length)
        if not lengths or sum(lengths) <= 0:
            return None
        return lengths * 2 if len(lengths) % 2 else lengths

    def length(self, value: str | None, axis: str, s: _Style, ctx: _Context) -> float | None:
        """A length in user units; ``axis`` ("x", "y" or "") says what a percentage is of."""
        if value is None:
            return None
        parsed = _length_unit(value)
        if parsed is None:
            return None
        number, unit = parsed
        if unit == "%":
            if axis == "x":
                result = number * ctx.width / 100
            elif axis == "y":
                result = number * ctx.height / 100
            else:
                result = number * math.sqrt((ctx.width * ctx.width + ctx.height * ctx.height) / 2) / 100
        elif unit == "em":
            result = number * s.font_size
        elif unit == "ex":
            result = number * s.font_size / 2
        else:
            result = number * _UNITS[unit]
        return result if math.isfinite(result) else None

    def attr(self, node: _Node, name: str, axis: str, s: _Style, ctx: _Context, default: float = 0.0) -> float:
        value = self.length(node.attrs.get(name), axis, s, ctx)
        return default if value is None else value

    # -- drawing

    def root(self, x: float, y: float, width: float, height: float) -> None:
        page = self.page
        root = self.svg._root
        view_box = Svg._view_box(root)
        if view_box is None:
            view_box = (0.0, 0.0, self.svg.width / 0.75, self.svg.height / 0.75)
        ctx = _Context(view_box[2], view_box[3], 1.0, 0, 0)
        style = self.style(root, _Style(), ctx)
        if _lower(style.props.get("display", "")) == "none":
            return
        with page.transform(1, 0, 0, -1, x, y + height), page.clip(Shape().rect(0, 0, width, height)):
            scope = self.viewport(view_box, (0.0, 0.0, width, height), root.attrs.get("preserveAspectRatio", ""))
            if scope is not None:
                with scope:
                    self.children(root, style, ctx)

    def viewport(self, view_box: tuple[float, float, float, float], port: tuple[float, float, float, float],
                 aspect: str):
        """A scope mapping a view box onto a viewport (SVG 1.1, 7.8); None if it
        cannot be (a scale too small or too large)."""
        vx, vy, vw, vh = view_box
        x, y, w, h = port
        parts = [p for p in aspect.strip(_WS).split(" ") if p]
        if parts and parts[0] == "defer":
            parts = parts[1:]
        align = parts[0] if parts else "xMidYMid"
        slice_ = len(parts) > 1 and parts[1] == "slice"
        sx, sy = w / vw, h / vh
        tx, ty = x - vx * sx, y - vy * sy
        if align != "none":
            valid = len(align) == 8 and align[:4] in ("xMin", "xMid", "xMax") and align[4:] in ("YMin", "YMid", "YMax")
            if not valid:
                align = "xMidYMid"
            scale = max(sx, sy) if slice_ else min(sx, sy)
            sx = sy = scale
            free_x, free_y = w - vw * scale, h - vh * scale
            tx = x - vx * scale + {"xMin": 0.0, "xMid": free_x / 2, "xMax": free_x}[align[:4]]
            ty = y - vy * scale + {"YMin": 0.0, "YMid": free_y / 2, "YMax": free_y}[align[4:]]
        if not all(math.isfinite(v) for v in (sx, sy, tx, ty)) or sx * sy == 0:  # the page's own test
            return None
        return self.page.transform(sx, 0, 0, sy, tx, ty)

    def children(self, node: _Node, style: _Style, ctx: _Context) -> None:
        if node.name == "switch":  # the first child drawn; conditions are not tested
            for child in node.elements():
                if child.name in _DRAWN:
                    self.element(child, style, ctx)
                    return
            return
        for child in node.elements():
            self.element(child, style, ctx)

    def element(self, node: _Node, parent: _Style, ctx: _Context) -> None:
        if node.name not in _DRAWN or ctx.depth >= MAX_DEPTH:
            return
        s = self.style(node, parent, ctx)
        if _lower(s.props.get("display", "")) == "none":
            return
        matrix = _IDENTITY
        if "transform" in node.attrs:
            parsed = _transform(node.attrs["transform"])
            if parsed is not None:
                matrix = parsed
        if matrix != _IDENTITY and _invert(matrix) is None:
            return
        alpha = ctx.alpha * _opacity(s.props.get("opacity"))
        if alpha <= 0:
            return
        inner = _Context(ctx.width, ctx.height, alpha, ctx.uses, ctx.depth + 1)
        page = self.page
        scopes = []
        try:
            if matrix != _IDENTITY:
                scopes.append(page.transform(*matrix))
            clip = s.props.get("clip-path")
            if clip is not None and _lower(clip) != "none":
                scope = self.clip(node, clip, s, inner)
                if scope is False:
                    return
                if scope is not None:
                    scopes.append(scope)
            self.draw(node, s, inner)
        finally:
            for scope in reversed(scopes):
                scope.close()

    def draw(self, node: _Node, s: _Style, ctx: _Context) -> None:
        name = node.name
        if name in ("g", "a", "switch"):
            self.children(node, s, ctx)
        elif name == "svg":
            self.nested(node, s, ctx, None)
        elif name == "use":
            self.use(node, s, ctx)
        elif name == "text":
            self.text(node, s, ctx)
        elif name == "image":
            self.image(node, s, ctx)
        else:
            path = self.shape(node, s, ctx)
            if path is not None and _draws(path):
                self.paint(path, s, ctx)

    def nested(self, node: _Node, s: _Style, ctx: _Context, size: tuple[float | None, float | None] | None) -> None:
        """A nested ``svg``, or the ``symbol`` or ``svg`` a ``use`` draws, with its own viewport."""
        x = self.attr(node, "x", "x", s, ctx)
        y = self.attr(node, "y", "y", s, ctx)
        width = self.length(node.attrs.get("width"), "x", s, ctx)
        height = self.length(node.attrs.get("height"), "y", s, ctx)
        if size is not None:
            width = size[0] if size[0] is not None else width
            height = size[1] if size[1] is not None else height
        width = ctx.width if width is None else width
        height = ctx.height if height is None else height
        if width <= 0 or height <= 0:
            return
        if node.name == "symbol":
            x = y = 0.0
        view_box = Svg._view_box(node)
        inner = ctx.with_size(view_box[2] if view_box else width, view_box[3] if view_box else height)
        with self.page.clip(Shape().rect(x, y, width, height)):
            if view_box is None:
                if x != 0 or y != 0:
                    with self.page.transform(1, 0, 0, 1, x, y):
                        self.children(node, s, inner)
                else:
                    self.children(node, s, inner)
            else:
                scope = self.viewport(view_box, (x, y, width, height), node.attrs.get("preserveAspectRatio", ""))
                if scope is not None:
                    with scope:
                        self.children(node, s, inner)

    def use(self, node: _Node, s: _Style, ctx: _Context) -> None:
        target = self.svg._target(node)
        if target is None or id(node) in self.svg._bad_uses or ctx.uses >= MAX_USE_DEPTH:
            return
        inner = _Context(ctx.width, ctx.height, ctx.alpha, ctx.uses + 1, ctx.depth + 1)
        x = self.attr(node, "x", "x", s, ctx)
        y = self.attr(node, "y", "y", s, ctx)
        scope = self.page.transform(1, 0, 0, 1, x, y) if x != 0 or y != 0 else None
        try:
            if target.name in ("symbol", "svg"):
                ts = self.style(target, s, inner)
                if _lower(ts.props.get("display", "")) == "none":
                    return
                size = (self.length(node.attrs.get("width"), "x", s, ctx),
                        self.length(node.attrs.get("height"), "y", s, ctx))
                self.nested(target, ts, inner, size)
            else:
                self.element(target, s, inner)
        finally:
            if scope is not None:
                scope.close()

    def clip(self, node: _Node, value: str, s: _Style, ctx: _Context):
        """A clipping scope for ``clip-path``; None for no clipping, False to draw nothing."""
        v = value.strip(_WS)
        if not (v.startswith("url(") and v.endswith(")")):
            return None
        ref = v[4:-1].strip(_WS).strip("\"'")
        clip_node = self.svg._ids.get(ref[1:]) if ref.startswith("#") else None
        if clip_node is None or clip_node.name != "clipPath":
            return None
        shape = Shape()
        base = _IDENTITY
        if "transform" in clip_node.attrs:
            parsed = _transform(clip_node.attrs["transform"])
            if parsed is not None:
                base = parsed
        if _lower(clip_node.attrs.get("clipPathUnits", "")) == "objectboundingbox":
            box = self.bounds(node, s, ctx)
            if box is None or box[2] <= box[0] or box[3] <= box[1]:
                return False
            base = multiply(base, (box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1]))
        clip_style = self.style(clip_node, s, ctx)
        even_odd = None
        for child in clip_node.elements():
            if child.name == "use":
                target = self.svg._target(child)
                if target is None or target.name not in _SHAPES:
                    continue
                cs = self.style(child, clip_style, ctx)
                ts = self.style(target, cs, ctx)
                m = self.matrix_of(target)
                outer = self.matrix_of(child)
                offset = (1.0, 0.0, 0.0, 1.0, self.attr(child, "x", "x", cs, ctx), self.attr(child, "y", "y", cs, ctx))
                m = multiply(multiply(m, offset), outer) if m is not None and outer is not None else None
                shape_node, ss = target, ts
            elif child.name in _SHAPES:
                ss = self.style(child, clip_style, ctx)
                m = self.matrix_of(child)
                shape_node = child
            else:
                continue
            if m is None or _lower(ss.props.get("display", "")) == "none" or _lower(
                    ss.props.get("visibility", "")) in ("hidden", "collapse"):
                continue
            path = self.shape(shape_node, ss, ctx)
            if path is None or not _draws(path):
                continue
            piece = _shape(path, multiply(m, base))
            if piece is None:
                continue
            if even_odd is None:
                even_odd = _lower(ss.props.get("clip-rule", "")) == "evenodd"
            _to_shape(path, multiply(m, base), shape)
        if shape.empty:
            return False
        return self.page.clip(shape, bool(even_odd))

    def matrix_of(self, node: _Node) -> Matrix | None:
        """An element's own transform; None if it cannot be inverted."""
        m = _IDENTITY
        if "transform" in node.attrs:
            parsed = _transform(node.attrs["transform"])
            if parsed is not None:
                m = parsed
        return m if _invert(m) is not None else None

    def bounds(self, node: _Node, s: _Style, ctx: _Context) -> tuple[float, float, float, float] | None:
        """The bounding box of a shape, for object-bounding-box units; None for other elements."""
        path = self.shape(node, s, ctx) if node.name in _SHAPES else None
        return _bbox(path) if path else None

    def shape(self, node: _Node, s: _Style, ctx: _Context) -> Path | None:
        a = node.attrs
        name = node.name
        if name == "rect":
            w = self.attr(node, "width", "x", s, ctx)
            h = self.attr(node, "height", "y", s, ctx)
            if w <= 0 or h <= 0:
                return None
            rx = self.length(a.get("rx"), "x", s, ctx)
            ry = self.length(a.get("ry"), "y", s, ctx)
            rx = None if rx is not None and rx < 0 else rx
            ry = None if ry is not None and ry < 0 else ry
            if rx is None:
                rx = ry if ry is not None else 0.0
            if ry is None:
                ry = rx
            return _rect_path(self.attr(node, "x", "x", s, ctx), self.attr(node, "y", "y", s, ctx), w, h,
                              min(rx, w / 2), min(ry, h / 2))
        if name == "circle":
            r = self.attr(node, "r", "", s, ctx)
            if r <= 0:
                return None
            return _ellipse_path(self.attr(node, "cx", "x", s, ctx), self.attr(node, "cy", "y", s, ctx), r, r)
        if name == "ellipse":
            rx = self.length(a.get("rx"), "x", s, ctx)
            ry = self.length(a.get("ry"), "y", s, ctx)
            if rx is None:
                rx = ry
            if ry is None:
                ry = rx
            if rx is None or ry is None or rx <= 0 or ry <= 0:
                return None
            return _ellipse_path(self.attr(node, "cx", "x", s, ctx), self.attr(node, "cy", "y", s, ctx), rx, ry)
        if name == "line":
            return [("M", self.attr(node, "x1", "x", s, ctx), self.attr(node, "y1", "y", s, ctx)),
                    ("L", self.attr(node, "x2", "x", s, ctx), self.attr(node, "y2", "y", s, ctx))]
        if name in ("polyline", "polygon"):
            numbers = _points(a.get("points", ""))
            if len(numbers) < 4:
                return None
            path: Path = [("M", numbers[0], numbers[1])]
            for i in range(2, len(numbers) - 1, 2):
                path.append(("L", numbers[i], numbers[i + 1]))
            if name == "polygon":
                path.append(("Z",))
            return path
        if name == "path":
            return _path_data(a.get("d", ""))
        return None

    # -- painting

    def paint_of(self, value: str | None, s: _Style):
        """A paint: None, ("color", rgb, alpha) or ("gradient", node)."""
        if value is None:
            return None
        v = value.strip(_WS)
        if v.startswith("url("):
            close = v.find(")")
            if close < 0:
                return None
            ref = v[4:close].strip(_WS).strip("\"'")
            target = self.svg._ids.get(ref[1:]) if ref.startswith("#") else None
            if target is not None and target.name in ("linearGradient", "radialGradient"):
                return ("gradient", target)
            fallback = v[close + 1:].strip(_WS)
            return self.paint_of(fallback, s) if fallback and not fallback.startswith("url(") else None
        lowered = _lower(v)
        if lowered == "none":
            return None
        if lowered == "currentcolor":
            v = s.props.get("color", "black")
            if _lower(v.strip(_WS)) == "currentcolor":
                v = "black"
        color = _color(v)
        if color is None:
            return None
        return ("color", color[:3], color[3])

    def paint(self, path: Path, s: _Style, ctx: _Context) -> None:
        if _lower(s.props.get("visibility", "")) in ("hidden", "collapse"):
            return
        fill = self.paint_of(s.props.get("fill", "black"), s)
        if fill is not None:
            alpha = ctx.alpha * _opacity(s.props.get("fill-opacity"))
            even_odd = _lower(s.props.get("fill-rule", "")) == "evenodd"
            self.fill_or_stroke(path, fill, alpha, s, ctx, stroke=False, even_odd=even_odd)
        stroke = self.paint_of(s.props.get("stroke"), s)
        if stroke is not None and s.stroke_width > 0:
            alpha = ctx.alpha * _opacity(s.props.get("stroke-opacity"))
            self.fill_or_stroke(path, stroke, alpha, s, ctx, stroke=True, even_odd=False)

    def fill_or_stroke(self, path: Path, paint, alpha: float, s: _Style, ctx: _Context, stroke: bool,
                       even_odd: bool) -> None:
        page = self.page
        matrix = None
        gradient = None
        if paint[0] == "color":
            alpha *= paint[2]
            color = paint[1]
        else:
            made = self.gradient(paint[1], path, ctx)
            if made is None:
                return
            if made[0] == "color":
                color = made[1]
            else:
                gradient, matrix = made[1], made[2]
                color = None
        if alpha <= 0:
            return
        style: dict = {}
        width = s.stroke_width
        if stroke:
            cap = _lower(s.props.get("stroke-linecap", "butt"))
            join = _lower(s.props.get("stroke-linejoin", "miter"))
            style["cap"] = cap if cap in ("butt", "round", "square") else "butt"
            style["join"] = join if join in ("round", "bevel") else "miter"
            if s.dash is not None:
                style["dash"] = s.dash
                style["dash_phase"] = s.dash_offset
        if gradient is not None:
            inverse = _invert(matrix)
            shape = _shape(path, inverse) if inverse is not None else None
            if stroke and shape is not None:
                width = width / math.sqrt(abs(matrix[0] * matrix[3] - matrix[1] * matrix[2]))
                if s.dash is not None:
                    factor = width / s.stroke_width
                    style["dash"] = [d * factor for d in s.dash]
                    style["dash_phase"] = s.dash_offset * factor
            paint_value = gradient
        else:
            shape = _shape(path)
            paint_value = color
        if shape is None or not math.isfinite(width):
            return
        if "dash" in style and not (all(math.isfinite(d) for d in style["dash"]) and sum(style["dash"]) > 0
                                    and math.isfinite(style["dash_phase"])):
            del style["dash"], style["dash_phase"]
        scopes = []
        try:
            if alpha < 1:
                scopes.append(page.opacity(alpha))
            if gradient is not None:
                scopes.append(page.transform(*matrix))
            if stroke:
                page.draw_shape(shape, stroke=paint_value, fill=None, line_width=width, **style)
            else:
                page.draw_shape(shape, stroke=None, fill=paint_value, even_odd=even_odd)
        finally:
            for scope in reversed(scopes):
                scope.close()

    def gradient_chain(self, node: _Node) -> list[_Node]:
        """The gradient and those it takes attributes and stops from (``href``)."""
        chain = [node]
        while len(chain) < 16:
            target = self.svg._target(chain[-1])
            if target is None or target.name not in ("linearGradient", "radialGradient") or any(
                    target is c for c in chain):
                break
            chain.append(target)
        return chain

    def gradient(self, node: _Node, path: Path, ctx: _Context):
        """("gradient", gradient, matrix to user space), ("color", rgb) for a solid
        color, or None to paint nothing."""
        chain = self.gradient_chain(node)

        def attr(name: str) -> str | None:
            for g in chain:
                if name in g.attrs and (g.name == node.name or name in ("gradientUnits", "gradientTransform",
                                                                         "spreadMethod")):
                    return g.attrs[name]
            return None

        stops_node = next((g for g in chain if any(c.name == "stop" for c in g.elements())), None)
        stops: list[tuple[float, tuple[float, float, float]]] = []
        s = _Style()  # gradients inherit from where they are, not from what they paint
        if stops_node is not None:
            gs = self.style(stops_node, s, ctx)
            last = 0.0
            for stop in stops_node.elements():
                if stop.name != "stop":
                    continue
                ss = self.style(stop, gs, ctx)
                offset_text = stop.attrs.get("offset", "0").strip(_WS)
                scanned = _scan_number(offset_text, 0)
                offset = 0.0
                if scanned is not None:
                    offset = scanned[0] / 100 if offset_text[scanned[1]:] == "%" else scanned[0]
                offset = min(1.0, max(last, offset))
                stop_color = ss.props.get("stop-color", "black")
                if _lower(stop_color.strip(_WS)) == "currentcolor":
                    stop_color = ss.props.get("color", "black")
                color = _color(stop_color)
                rgb = color[:3] if color is not None else (0.0, 0.0, 0.0)
                stops.append((offset, rgb))
                last = offset
        if not stops:
            return None
        if len(stops) == 1:
            return ("color", stops[0][1])
        # Stops at the same offset (a hard edge): the later one moves just past the earlier.
        cleaned: list[tuple[float, tuple[float, float, float]]] = []
        for offset, rgb in stops:
            if cleaned and offset <= cleaned[-1][0]:
                offset = cleaned[-1][0] + 1e-5
                if offset > 1:
                    cleaned[-1] = (cleaned[-1][0], rgb)
                    continue
            cleaned.append((offset, rgb))
        if len(cleaned) == 1:
            return ("color", cleaned[0][1])
        bbox_units = _lower(attr("gradientUnits") or "") != "userspaceonuse"
        matrix = _IDENTITY
        transform = attr("gradientTransform")
        if transform is not None:
            parsed = _transform(transform)
            if parsed is not None:
                matrix = parsed
        if bbox_units:
            box = _bbox(path)
            if box is None or box[2] <= box[0] or box[3] <= box[1]:
                return None
            matrix = multiply(matrix, (box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1]))
            unit_ctx = ctx.with_size(1.0, 1.0)
        else:
            unit_ctx = ctx

        def coord(name: str, axis: str, default: str) -> float:
            value = attr(name)
            text = value if value is not None else default
            if bbox_units:
                parsed = _length_unit(text)
                if parsed is not None:
                    return parsed[0] / 100 if parsed[1] == "%" else parsed[0]
                parsed = _length_unit(default)
                return parsed[0] / 100 if parsed and parsed[1] == "%" else 0.0
            length = self.length(text, axis, s, unit_ctx)
            if length is None:
                length = self.length(default, axis, s, unit_ctx)
            return 0.0 if length is None else length

        if node.name == "linearGradient":
            x1, y1 = coord("x1", "x", "0%"), coord("y1", "y", "0%")
            x2, y2 = coord("x2", "x", "100%"), coord("y2", "y", "0%")
            if x1 == x2 and y1 == y2:
                return ("color", cleaned[-1][1])
            made: Gradient = LinearGradient(x1, y1, x2, y2, cleaned)
        else:
            cx, cy, r = coord("cx", "x", "50%"), coord("cy", "y", "50%"), coord("r", "", "50%")
            fx = coord("fx", "x", "50%") if attr("fx") is not None else cx
            fy = coord("fy", "y", "50%") if attr("fy") is not None else cy
            fr = max(0.0, coord("fr", "", "0%"))
            if r <= 0:
                return ("color", cleaned[-1][1])
            made = RadialGradient(fx, fy, min(fr, r), cx, cy, r, cleaned)
        if _invert(matrix) is None:
            return None
        return ("gradient", made, matrix)

    # -- text and images

    def text(self, node: _Node, s: _Style, ctx: _Context) -> None:
        """A ``text`` element and its ``tspan`` children, as runs in the standard fonts."""
        runs: list[list] = []  # [text, style, x, y, dx, dy]

        def first(value: str | None, axis: str, style: _Style) -> float | None:
            if value is None:
                return None
            parts = [p for p in value.replace(",", " ").split(" ") if p]
            return self.length(parts[0], axis, style, ctx) if parts else None

        def collect(element: _Node, style: _Style, depth: int) -> None:
            x = first(element.attrs.get("x"), "x", style)
            y = first(element.attrs.get("y"), "y", style)
            dx = first(element.attrs.get("dx"), "x", style)
            dy = first(element.attrs.get("dy"), "y", style)
            dx = 0.0 if dx is None else dx
            dy = 0.0 if dy is None else dy
            pending = [x, y, dx, dy]
            for child in element.children:
                if isinstance(child, str):
                    text = child.replace("\n", "").replace("\r", "").replace("\t", " ")
                    if text:
                        runs.append([text, style, *pending])
                        pending = [None, None, 0.0, 0.0]
                elif child.name in ("tspan", "a") and depth < 32:
                    cs = self.style(child, style, ctx)
                    if _lower(cs.props.get("display", "")) != "none":
                        before = len(runs)
                        collect(child, cs, depth + 1)
                        if len(runs) > before and pending != [None, None, 0.0, 0.0]:
                            run = runs[before]
                            run[2] = run[2] if run[2] is not None else pending[0]
                            run[3] = run[3] if run[3] is not None else pending[1]
                            run[4] += pending[2]
                            run[5] += pending[3]
                            pending = [None, None, 0.0, 0.0]

        collect(node, s, 0)
        # White space (xml:space default): spaces collapsed, and trimmed at the ends.
        previous_space = True
        for run in runs:
            out = []
            for ch in run[0]:
                if ch == " ":
                    if previous_space:
                        continue
                    previous_space = True
                else:
                    previous_space = False
                out.append(ch)
            run[0] = "".join(out)
        while runs and runs[-1][0].endswith(" "):
            runs[-1][0] = runs[-1][0][:-1]
            if not runs[-1][0]:
                runs.pop()
        # Chunks start at runs with an absolute position; each is anchored on its own.
        cx = cy = 0.0
        chunks: list[list] = []
        for run in runs:
            if run[2] is not None or not chunks:
                chunks.append([])
            chunks[-1].append(run)
        for chunk in chunks:
            placed = []
            for text, style, x, y, dx, dy in chunk:
                if x is not None:
                    cx = x
                if y is not None:
                    cy = y
                cx += dx
                cy += dy
                font = self.font(style)
                shown = _showable(font, text)
                width = font.width(shown, style.font_size) if style.font_size > 0 else 0.0
                placed.append((shown, style, font, cx, cy))
                cx += width
            anchor = _lower(chunk[0][1].props.get("text-anchor", "start"))
            shift = 0.0
            if anchor in ("middle", "end") and placed:
                total = cx - placed[0][3]
                shift = -total / 2 if anchor == "middle" else -total
            for shown, style, font, x, y in placed:
                self.draw_run(shown, style, font, x + shift, y, ctx)

    def font(self, s: _Style):
        families = _lower(s.props.get("font-family", "sans-serif"))
        base = "Helvetica"
        for family in families.split(","):
            name = family.strip(_WS).strip("\"'").strip(_WS)
            if name in ("serif", "times", "times new roman", "times-roman", "georgia", "cambria", "garamond"):
                base = "Times"
                break
            if name in ("monospace", "courier", "courier new", "consolas", "menlo", "monaco", "lucida console"):
                base = "Courier"
                break
            if name in ("sans-serif", "helvetica", "arial", "verdana", "tahoma", "segoe ui", "system-ui",
                        "liberation sans", "dejavu sans"):
                break
        weight = _lower(s.props.get("font-weight", "normal").strip(_WS))
        numeric = 0 < len(weight) <= 4 and all("0" <= c <= "9" for c in weight)
        bold = weight in ("bold", "bolder") or (numeric and int(weight) >= 600)
        italic = _lower(s.props.get("font-style", "normal").strip(_WS)) in ("italic", "oblique")
        if base == "Times":
            name = {(False, False): "Times-Roman", (True, False): "Times-Bold", (False, True): "Times-Italic",
                    (True, True): "Times-BoldItalic"}[(bold, italic)]
        else:
            name = base + {(False, False): "", (True, False): "-Bold", (False, True): "-Oblique",
                           (True, True): "-BoldOblique"}[(bold, italic)]
        return standard_font(name)

    def draw_run(self, text: str, s: _Style, font, x: float, y: float, ctx: _Context) -> None:
        if not text.strip(" ") or not s.font_size > 0 or not (math.isfinite(x) and math.isfinite(y)):
            return
        if _lower(s.props.get("visibility", "")) in ("hidden", "collapse"):
            return
        paint = self.paint_of(s.props.get("fill", "black"), s)
        if paint is None:
            return
        alpha = ctx.alpha * _opacity(s.props.get("fill-opacity"))
        if paint[0] == "color":
            color = paint[1]
            alpha *= paint[2]
        else:  # text is filled with the gradient's first color
            chain = self.gradient_chain(paint[1])
            stop = next((c for g in chain for c in g.elements() if c.name == "stop"), None)
            if stop is None:
                return
            parsed = _color(self.style(stop, _Style(), ctx).props.get("stop-color", "black"))
            color = parsed[:3] if parsed is not None else (0.0, 0.0, 0.0)
        if alpha <= 0:
            return
        page = self.page
        scopes = []
        try:
            if alpha < 1:
                scopes.append(page.opacity(alpha))
            scopes.append(page.transform(1, 0, 0, -1, x, y))
            page.draw_text(text, 0, 0, font.name, s.font_size, color)
        finally:
            for scope in reversed(scopes):
                scope.close()

    def image(self, node: _Node, s: _Style, ctx: _Context) -> None:
        if _lower(s.props.get("visibility", "")) in ("hidden", "collapse"):
            return
        key = id(node)
        if key not in self.svg._images:
            self.svg._images[key] = _data_image(node.attrs.get("href", ""))
        image = self.svg._images[key]
        if image is None:
            return
        x = self.attr(node, "x", "x", s, ctx)
        y = self.attr(node, "y", "y", s, ctx)
        width = self.length(node.attrs.get("width"), "x", s, ctx)
        height = self.length(node.attrs.get("height"), "y", s, ctx)
        if width is None and height is None:
            width, height = float(image.width), float(image.height)
        elif width is None:
            width = height * image.width / image.height  # type: ignore[operator]
        elif height is None:
            height = width * image.height / image.width
        if not (0 < width < math.inf and 0 < height < math.inf):  # type: ignore[operator]
            return
        page = self.page
        scopes = []
        try:
            if ctx.alpha < 1:
                scopes.append(page.opacity(ctx.alpha))
            scopes.append(page.clip(Shape().rect(x, y, width, height)))  # type: ignore[arg-type]
            scope = self.viewport((0.0, 0.0, float(image.width), float(image.height)),
                                  (x, y, width, height), node.attrs.get("preserveAspectRatio", ""))
            if scope is None:
                return
            scopes.append(scope)
            scopes.append(page.transform(1, 0, 0, -1, 0, image.height))
            page.draw_image(image, 0, 0, image.width, image.height)
        finally:
            for scope in reversed(scopes):
                scope.close()


def _points(value: str) -> list[float]:
    """The numbers of a ``points`` attribute, up to the first error, in pairs."""
    out: list[float] = []
    pos = _skip(value, 0)
    while pos < len(value):
        scanned = _scan_number(value, pos)
        if scanned is None:
            break
        out.append(scanned[0])
        pos = _skip(value, scanned[1])
    if len(out) % 2:
        out.pop()
    return out


def _showable(font, text: str) -> str:
    """The text with characters the font cannot show as ``?``."""
    if font.can_encode(text):
        return text
    return "".join(ch if font.can_encode(ch) else "?" for ch in text)


def _data_image(href: str) -> Image | None:
    """The image of a ``data:`` URI with base64 data; None for anything else."""
    href = href.strip(_WS)
    if not _lower(href[:5]) == "data:":
        return None
    comma = href.find(",")
    if comma < 0 or not _lower(href[5:comma]).endswith(";base64"):
        return None
    text = "".join(c for c in href[comma + 1:] if c not in _WS)
    body = text.rstrip("=")
    if len(text) % 4 or len(text) - len(body) > 2 or not all(
            "A" <= c <= "Z" or "a" <= c <= "z" or "0" <= c <= "9" or c in "+/" for c in body):
        return None
    try:
        return Image.from_bytes(base64.b64decode(text))
    except (binascii.Error, ValueError):
        return None
