"""Colors beyond gray, RGB and CMYK (ISO 32000-1:2008, 8.6): spot inks
(Separation spaces, 8.6.6.4), Lab (8.6.5.4) and ICC profiles (8.6.5.5).

Each class here is a color space that makes colors, which go wherever a color
to draw with does: text, shapes, lines, gradients and the cells of tiling
patterns::

    red = SpotColor("PANTONE 185 C", (0, 0.91, 0.76, 0))
    page.draw_text("Sale", 72, 700, color=red.tint())
    page.draw_rect(72, 600, 200, 50, stroke=None, fill=red.tint(0.3))

Make one object for each ink, white point or profile and use it throughout a
document: it is written once, however many pages use it.
"""

from __future__ import annotations

import math
from pathlib import Path
from typing import TYPE_CHECKING, Callable, Union

from .objects import PdfArray, PdfDictionary, PdfName, PdfObject, PdfReference, PdfStream

if TYPE_CHECKING:
    from .graphics import Paint

__all__ = ["ColorSpace", "SpaceColor", "SpotColor", "LabColors", "IccProfile"]


class ColorSpace:
    """A color space that is not a device's own: a :class:`SpotColor`,
    :class:`LabColors` or an :class:`IccProfile`."""

    __slots__ = ()

    #: Whether its colors end up as CMYK of an unknown device, which PDF/A with an sRGB intent forbids.
    cmyk = False

    def _white(self) -> list[float]:
        """The components of paper without ink."""
        raise NotImplementedError

    def _object(self, spaces: "Spaces") -> PdfObject:
        raise NotImplementedError


class SpaceColor:
    """A color of a :class:`ColorSpace`, to draw with."""

    __slots__ = ("space", "components")

    def __init__(self, space: ColorSpace, components: "tuple[float, ...]") -> None:
        self.space = space
        self.components = components

    def __repr__(self) -> str:
        return f"SpaceColor({self.space!r}, {self.components!r})"


class SpotColor(ColorSpace):
    """An ink of its own on the press, such as a PANTONE color, varnish or white.

    ``name`` is the ink's, as the printer knows it. ``look`` is the color that
    stands for the full ink on screens and on printers without it: gray, RGB,
    CMYK, or a color made by :class:`LabColors` or an :class:`IccProfile`.
    The name ``All`` paints with every ink, for registration marks."""

    __slots__ = ("name", "look")

    def __init__(self, name: str, look: "Paint") -> None:
        from .graphics import check_paint

        if not isinstance(name, str) or not name or "\0" in name:
            raise ValueError("a spot color needs the name of its ink")
        if name == "None":
            raise ValueError("the ink None never shows; give the spot color another name")
        self.name = name
        self.look: Union[tuple[float, ...], SpaceColor] = check_paint(look)
        if isinstance(self.look, SpaceColor) and isinstance(self.look.space, SpotColor):
            raise ValueError("a spot color cannot look like another spot color; give a gray, RGB, CMYK, Lab or ICC color")

    def __repr__(self) -> str:
        return f"SpotColor({self.name!r}, {self.look!r})"

    def tint(self, amount: float = 1) -> SpaceColor:
        """The ink at ``amount``, from 0 (none) to 1 (full)."""
        if not 0 <= amount <= 1:
            raise ValueError(f"a tint is a number from 0 to 1, got {amount!r}")
        return SpaceColor(self, (float(amount),))

    @property
    def cmyk(self) -> bool:  # type: ignore[override]
        return len(self.look) == 4 if isinstance(self.look, tuple) else self.look.space.cmyk

    def _white(self) -> list[float]:
        return [0.0]

    def _object(self, spaces: "Spaces") -> PdfObject:
        if isinstance(self.look, SpaceColor):
            space: PdfObject = spaces.ref(self.look.space)
            white, full = self.look.space._white(), self.look.components
        else:
            space = PdfName(device_space(len(self.look)))
            white, full = device_white(len(self.look)), self.look
        tint = PdfDictionary({"FunctionType": 2, "Domain": [0, 1], "C0": white, "C1": list(full), "N": 1})
        return PdfArray([PdfName("Separation"), PdfName(self.name), space, tint])


class LabColors(ColorSpace):
    """Colors as the eye sees them, on any device (CIE 1976 L*a*b*). ``white`` is
    the XYZ of the white point; the default, D50, is the one that print and ICC
    profiles use."""

    __slots__ = ("white",)

    def __init__(self, white: tuple[float, float, float] = (0.9642, 1, 0.8249)) -> None:
        self.white = tuple(float(v) for v in white)
        if len(self.white) != 3 or not (0 < self.white[0] < math.inf and self.white[1] == 1 and 0 < self.white[2] < math.inf):
            raise ValueError("a white point is three numbers above 0, X, Y and Z, and its Y is 1")

    def __repr__(self) -> str:
        return f"LabColors({self.white!r})"

    def color(self, lightness: float, a: float, b: float) -> SpaceColor:
        """The color of ``lightness`` from 0 (black) to 100 (white), from green (-128) to red (127) by
        ``a``, and from blue (-128) to yellow (127) by ``b``."""
        if not (0 <= lightness <= 100 and -128 <= a <= 127 and -128 <= b <= 127):
            raise ValueError(f"a Lab color is a lightness from 0 to 100 and a and b from -128 to 127, got {(lightness, a, b)!r}")
        return SpaceColor(self, (float(lightness), float(a), float(b)))

    def _white(self) -> list[float]:
        return [100.0, 0.0, 0.0]

    def _object(self, spaces: "Spaces") -> PdfObject:
        return PdfArray([PdfName("Lab"), PdfDictionary({"WhitePoint": list(self.white), "Range": [-128, 127, -128, 127]})])


class IccProfile(ColorSpace):
    """Colors of the device or the standard space that an ICC profile describes:
    ``data`` is the profile, as in an ``.icc`` or ``.icm`` file. It is embedded in
    the document. Profiles for gray, RGB and CMYK are supported, up to version 4."""

    __slots__ = ("data", "components")

    _SPACES = {b"GRAY": 1, b"RGB ": 3, b"CMYK": 4}
    _CLASSES = (b"scnr", b"mntr", b"prtr", b"spac")  # what 8.6.5.5 allows: input, display, output, color space

    def __init__(self, data: bytes) -> None:
        # The header (ICC.1:2010, 7.2): the size of the profile, its version, class, color space and signature.
        if len(data) < 128 or data[36:40] != b"acsp":
            raise ValueError("not an ICC profile")
        size = int.from_bytes(data[:4], "big")
        if not 128 <= size <= len(data):
            raise ValueError(f"the ICC profile is cut short: it has {len(data)} of {size} bytes")
        if data[8] > 4:
            raise ValueError(f"PDF supports ICC profiles up to version 4, not {data[8]}")
        if data[12:16] not in self._CLASSES:
            raise ValueError("the ICC profile is not for a device or a color space")
        if data[16:20] not in self._SPACES:
            raise ValueError("the ICC profile is not for gray, RGB or CMYK")
        self.data = bytes(data[:size])
        #: How many numbers a color has: 1 for gray, 3 for RGB and 4 for CMYK.
        self.components: int = self._SPACES[self.data[16:20]]

    @classmethod
    def open(cls, path: "str | Path") -> "IccProfile":
        """The profile in a file."""
        return cls(Path(path).read_bytes())

    def color(self, *components: float) -> SpaceColor:
        """The color with these components, each from 0 to 1."""
        if len(components) != self.components or not all(0 <= c <= 1 for c in components):
            raise ValueError(f"a color of this ICC profile is {self.components} numbers from 0 to 1, got {components!r}")
        return SpaceColor(self, tuple(float(c) for c in components))

    def _white(self) -> list[float]:
        return device_white(self.components)

    def _object(self, spaces: "Spaces") -> PdfObject:
        return PdfArray([PdfName("ICCBased"), spaces.add(PdfStream(self.data, PdfDictionary({"N": self.components})))])


def device_space(components: int) -> str:
    return {1: "DeviceGray", 3: "DeviceRGB", 4: "DeviceCMYK"}[components]


def device_white(components: int) -> list[float]:
    return [0.0] * 4 if components == 4 else [1.0] * components


class Spaces:
    """The color spaces of one document that is being written, each written once."""

    def __init__(self, add: Callable[[PdfObject], PdfReference], pdfa: bool = False) -> None:
        self.add = add
        self._pdfa = pdfa
        self._refs: dict[int, PdfReference] = {}  # by the space's id: the pages keep it alive
        self._inks: dict[str, SpotColor] = {}

    def ref(self, space: ColorSpace) -> PdfReference:
        ref = self._refs.get(id(space))
        if ref is None:
            if self._pdfa and isinstance(space, SpotColor):
                self._check_ink(space)
            ref = self._refs[id(space)] = self.add(space._object(self))
        return ref

    def _check_ink(self, ink: SpotColor) -> None:
        """One ink looks the same everywhere in a PDF/A file (ISO 19005-2, 6.2.4.4)."""
        def look(spot: SpotColor) -> object:
            return spot.look if isinstance(spot.look, tuple) else (id(spot.look.space), spot.look.components)

        if look(self._inks.setdefault(ink.name, ink)) != look(ink):
            raise ValueError(f"PDF/A needs one look for the spot color {ink.name!r}; use one SpotColor for it")

    def resources(self, used: dict[str, ColorSpace]) -> PdfDictionary:
        """The ColorSpace resources."""
        return PdfDictionary({name: self.ref(space) for name, space in used.items()})


class UsedSpaces:
    """The color spaces that a page or a pattern's cell uses, by resource name in order of first use."""

    def __init__(self) -> None:
        self.names: dict[str, ColorSpace] = {}
        self._by_id: dict[int, str] = {}

    def name(self, space: ColorSpace) -> str:
        name = self._by_id.get(id(space))
        if name is None:
            name = self._by_id[id(space)] = f"CS{len(self.names) + 1}"
            self.names[name] = space
        return name
