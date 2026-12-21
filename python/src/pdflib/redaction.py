"""Redaction: removing what lies in areas of a page, not just covering it.

For each page with areas to redact, the page's content is rewritten:

* Glyphs that touch an area are taken out of the text, and the text after
  them keeps its place (a ``TJ`` adjustment stands in for each glyph taken out).
  A glyph's box runs from 0.2 em below its baseline to 0.8 em above it, across
  its advance width.
* Images under an area have the pixels under it set to zero when they can be
  decoded (8-bit gray, RGB or CMYK, by any filter pdflib decodes); others,
  such as JPEG images, are removed whole. Inline images under an area are
  removed whole.
* Subpaths under an area are removed, except that filled rectangles of a page
  that is not rotated or skewed keep the parts outside the areas.
* Forms (XObjects) that reach into an area are rewritten the same way, as new
  copies; the originals are left for other pages that use them.

Then the areas are painted over (black by default). The editor removes the
annotations under the areas and the page's thumbnail, and refuses form fields
under them and incremental saves, which would keep the old content in the file.
"""

from __future__ import annotations

import math
from typing import TYPE_CHECKING, Callable

from .content import _num
from .errors import PdfSyntaxError
from .filters import flate_encode
from .objects import (
    PdfArray,
    PdfBoolean,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReference,
    PdfStream,
    PdfString,
)
from .text import (
    MAX_OPERATIONS,
    Matrix,
    _IDENTITY,
    _Extractor,
    _matrix,
    _multiply,
    _number,
    _numbers,
    _TextState,
    content_operations,
)

if TYPE_CHECKING:
    from .reader import PdfReader

Area = tuple[float, float, float, float]  # x0, y0, x1, y1 in default user space
_MAX_FORM_DEPTH = 16
_MAX_STATE_DEPTH = 256
_GLYPH_BOTTOM, _GLYPH_TOP = -0.2, 0.8
_PAINT = {"S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n"}


def _apply(m: Matrix, x: float, y: float) -> tuple[float, float]:
    a, b, c, d, e, f = m
    return x * a + y * c + e, x * b + y * d + f


def _box(m: Matrix, x0: float, y0: float, x1: float, y1: float) -> Area:
    """The bounding box of a rectangle mapped by ``m``."""
    points = [_apply(m, x, y) for x, y in ((x0, y0), (x1, y0), (x0, y1), (x1, y1))]
    xs = [p[0] for p in points]
    ys = [p[1] for p in points]
    return min(xs), min(ys), max(xs), max(ys)


def _hits(box: Area, areas: list[Area]) -> bool:
    return any(box[0] <= a[2] and a[0] <= box[2] and box[1] <= a[3] and a[1] <= box[3] for a in areas)


def _invert(m: Matrix) -> Matrix | None:
    a, b, c, d, e, f = m
    det = a * d - b * c
    if abs(det) < 1e-12:
        return None
    return d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det


def _subtract(rect: Area, areas: list[Area]) -> list[Area]:
    """What is left of ``rect`` outside ``areas``, as rectangles."""
    pieces = [rect]
    for a in areas:
        out = []
        for x0, y0, x1, y1 in pieces:
            if not (x0 < a[2] and a[0] < x1 and y0 < a[3] and a[1] < y1):
                out.append((x0, y0, x1, y1))
                continue
            if y0 < a[1]:
                out.append((x0, y0, x1, a[1]))
            if a[3] < y1:
                out.append((x0, a[3], x1, y1))
            low, high = max(y0, a[1]), min(y1, a[3])
            if x0 < a[0]:
                out.append((x0, low, a[0], high))
            if a[2] < x1:
                out.append((a[2], low, x1, high))
        pieces = out
    return pieces


def _hex(data: bytes) -> bytes:
    return b"<" + data.hex().upper().encode() + b">"


class _Subpath:
    __slots__ = ("raw", "points", "rect", "ctm")

    def __init__(self, ctm: Matrix) -> None:
        self.raw: list[bytes] = []
        self.points: list[tuple[float, float]] = []  # on the page
        self.rect: tuple[float, float, float, float] | None = None  # x, y, w, h of a lone "re"
        self.ctm = ctm


class Redactor:
    """Rewrites content streams without what lies in ``areas``."""

    def __init__(self, reader: "PdfReader", areas: list[Area], add: Callable[[PdfObject], PdfReference]) -> None:
        self.reader = reader
        self.areas = areas
        self.add = add
        self.extractor = _Extractor(reader)  # fonts, decoded streams and the limits on work
        self._forms: list[int] = []
        # Copies made, by stream and matrix: an image or form drawn again the same way is copied
        # once (None: drawn no more).
        self._copies: dict[tuple[int, tuple[float, ...]], PdfReference | None] = {}
        self.removed_glyphs = 0
        self.removed_images = 0
        self.changed_images = 0
        self.removed_paths = 0

    # -- content -------------------------------------------------------------------

    def run(self, data: bytes, resources: PdfDictionary | None, ctm: Matrix) -> tuple[bytes, PdfDictionary | None]:
        """``data`` without what lies in the areas, and the resources it needs: None if
        they are ``resources`` unchanged, else a new dictionary."""
        r = self.reader.resolve
        out = bytearray()
        new_xobjects: dict[str, PdfObject] = {}
        kept_names: set[str] = set()  # XObjects still drawn as they are
        dropped_names: set[str] = set()  # XObjects drawn no more, or replaced by copies
        stack: list[tuple[Matrix, _TextState, float]] = []
        ts = _TextState()
        tm = tlm = _IDENTITY
        line_width = 1.0
        path: list[_Subpath] = []
        clip = b""
        self.extractor.count_bytes(len(data))
        for op, args, start, end in content_operations(data):
            self.extractor.operations += 1
            if self.extractor.operations > MAX_OPERATIONS:
                raise PdfSyntaxError(f"page content runs more than {MAX_OPERATIONS} operators")
            raw = data[start:end]
            if op in ("m", "l", "c", "v", "y", "h", "re"):
                if op == "m" or op == "re" or not path:
                    path.append(_Subpath(ctm))
                sub = path[-1]
                sub.raw.append(raw)
                nums = [_number(a) for a in args]
                coords = [v for v in nums if v is not None]
                if op == "re" and len(coords) >= 4:
                    x, y, w, h = coords[-4:]
                    sub.points += [_apply(ctm, px, py) for px, py in ((x, y), (x + w, y), (x, y + h), (x + w, y + h))]
                    sub.rect = (x, y, w, h)
                    path.append(_Subpath(ctm))  # a rectangle closes its subpath (8.5.2.1)
                else:
                    sub.points += [_apply(ctm, coords[i], coords[i + 1]) for i in range(0, len(coords) - 1, 2)]
                continue
            if op in ("W", "W*"):
                clip = raw
                continue
            if op in _PAINT:
                out += self._paint(op, raw, path, clip, line_width)
                path, clip = [], b""
                continue
            if path:  # a path not painted: drop it, as viewers do
                path, clip = [], b""
            if op == "q":
                if len(stack) < _MAX_STATE_DEPTH:
                    stack.append((ctm, ts.copy(), line_width))
            elif op == "Q":
                if stack:
                    ctm, ts, line_width = stack.pop()
            elif op == "cm":
                m = _matrix(args)
                if m is not None:
                    ctm = _multiply(m, ctm)
            elif op == "w":
                value = _number(args[-1]) if args else None
                if value is not None:
                    line_width = value
            elif op == "BT":
                tm = tlm = _IDENTITY
            elif op == "Tf":
                if len(args) >= 2 and isinstance(args[-2], PdfName):
                    ts.font = self.extractor._font(resources, args[-2].value)
                    size = _number(args[-1])
                    ts.size = size if size is not None else 0.0
            elif op in ("Tc", "Tw", "Tz", "TL", "Ts"):
                value = _number(args[-1]) if args else None
                if value is not None:
                    if op == "Tc":
                        ts.char_spacing = value
                    elif op == "Tw":
                        ts.word_spacing = value
                    elif op == "Tz":
                        ts.scale = value / 100
                    elif op == "TL":
                        ts.leading = value
                    else:
                        ts.rise = value
            elif op in ("Td", "TD"):
                nums = _numbers(args, 2)
                if nums is not None:
                    if op == "TD":
                        ts.leading = -nums[1]
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, nums[0], nums[1]), tlm)
            elif op == "Tm":
                m = _matrix(args)
                if m is not None:
                    tlm = tm = m
            elif op == "T*":
                tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
            elif op in ("Tj", "'", '"', "TJ"):
                prefix = b""
                if op == "'":
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                    prefix = b"T*\n"
                elif op == '"':
                    nums = _numbers(args[:2], 2) if len(args) >= 3 else None
                    if nums is not None:
                        ts.word_spacing, ts.char_spacing = nums
                        prefix = _num(nums[0]) + b" Tw " + _num(nums[1]) + b" Tc "
                    tlm = tm = _multiply((1.0, 0.0, 0.0, 1.0, 0.0, -ts.leading), tlm)
                    prefix += b"T*\n"
                if not args:
                    continue
                items = args[-1] if op == "TJ" else PdfArray([args[-1]])
                if not isinstance(items, PdfArray):
                    continue
                tm, replacement = self._show(items, ts, tm, ctm)
                if replacement is None:
                    out += raw + b"\n"
                else:
                    out += prefix + replacement + b"\n"
                continue
            elif op == "Do":
                if args and isinstance(args[-1], PdfName):
                    name = args[-1].value
                    kept = self._xobject(resources, name, ctm, new_xobjects)
                    if kept == name:
                        kept_names.add(name)
                    else:
                        dropped_names.add(name)
                    if kept is not None:
                        out += PdfName(kept).to_bytes() + b" Do\n"
                continue
            elif op == "BI":
                image_box = _box(ctm, 0, 0, 1, 1)
                if _hits(image_box, self.areas):
                    self.removed_images += 1
                    continue
            out += raw + b"\n"
        dropped_names -= kept_names
        if not new_xobjects and not dropped_names:
            return bytes(out), None
        # What is drawn no more leaves the resources, so that it leaves the file too
        # (unless something else still uses it).
        changed = PdfDictionary(resources) if resources is not None else PdfDictionary()
        xobjects = r(changed.get("XObject"))
        xobjects = PdfDictionary(xobjects) if isinstance(xobjects, PdfDictionary) else PdfDictionary()
        for name in dropped_names:
            xobjects.pop(name, None)
        for name, obj in new_xobjects.items():
            xobjects[name] = obj
        changed["XObject"] = xobjects
        return bytes(out), changed

    # -- paths ---------------------------------------------------------------------

    def _paint(self, op: str, raw: bytes, path: list[_Subpath], clip: bytes, line_width: float) -> bytes:
        subpaths = [s for s in path if s.raw]
        whole = b"\n".join(raw for s in subpaths for raw in s.raw)
        if op == "n":
            return whole + b"\n" + (clip + b" " if clip else b"") + raw + b"\n"
        stroke = op in ("S", "s", "B", "B*", "b", "b*")
        fill_only = op in ("f", "F", "f*")
        kept: list[bytes] = []
        changed = False
        for sub in subpaths:
            if not sub.points:
                kept.extend(sub.raw)
                continue
            xs = [p[0] for p in sub.points]
            ys = [p[1] for p in sub.points]
            margin = 0.0
            if stroke:
                a, b, c, d, _, _ = sub.ctm
                margin = line_width / 2 * max(math.hypot(a, b), math.hypot(c, d), 1e-9)
            box = (min(xs) - margin, min(ys) - margin, max(xs) + margin, max(ys) + margin)
            if not _hits(box, self.areas):
                kept.extend(sub.raw)
                continue
            changed = True
            self.removed_paths += 1
            a, b, c, d, e, f = sub.ctm
            if fill_only and sub.rect is not None and abs(b) < 1e-9 and abs(c) < 1e-9 and a and d:
                pieces = _subtract((min(xs), min(ys), max(xs), max(ys)), self.areas)
                for x0, y0, x1, y1 in pieces:  # back to the path's own space
                    ux0, ux1 = sorted(((x0 - e) / a, (x1 - e) / a))
                    uy0, uy1 = sorted(((y0 - f) / d, (y1 - f) / d))
                    kept.append(b" ".join(_num(v) for v in (ux0, uy0, ux1 - ux0, uy1 - uy0)) + b" re")
        if not changed:
            return whole + b"\n" + (clip + b" " if clip else b"") + raw + b"\n"
        out = b""
        if kept:
            out += b"\n".join(kept) + b"\n" + raw + b"\n"
        if clip:  # the clip takes effect after painting (8.5.4), so it can follow on its own
            out += whole + b"\n" + clip + b" n\n"
        return out

    # -- text ----------------------------------------------------------------------

    def _show(self, items: PdfArray, ts: _TextState, tm: Matrix, ctm: Matrix) -> tuple[Matrix, bytes | None]:
        """Shows ``items`` as TJ does: the text matrix after it, and the replacement
        TJ operation if glyphs were taken out (None if not)."""
        font = ts.font
        size, scale = ts.size, ts.scale
        size_matrix = (size * scale, 0.0, 0.0, size, 0.0, ts.rise)
        parts: list[bytes | float] = []
        changed = False
        for item in items:
            if not isinstance(item, PdfString):
                adjust = _number(item)
                if adjust is not None:
                    tm = _multiply((1.0, 0.0, 0.0, 1.0, -adjust / 1000 * size * scale, 0.0), tm)
                    parts.append(adjust)
                continue
            data = item.value
            if font is None:  # no widths: the run is taken out if its start is near an area
                width = 0.5 * len(data)
                box = _box(_multiply(_multiply(size_matrix, tm), ctm), 0, _GLYPH_BOTTOM, width, _GLYPH_TOP)
                if _hits(box, self.areas):
                    changed = True
                    self.removed_glyphs += len(data)
                    continue
                parts.append(data)
                continue
            pos = 0
            run = bytearray()
            for length, code in font.split(data):
                _, width, space = font.glyph(length, code)
                tx = (width * size + ts.char_spacing + (ts.word_spacing if space else 0.0)) * scale
                box = _box(_multiply(_multiply(size_matrix, tm), ctm), 0, _GLYPH_BOTTOM, max(width, 0.0), _GLYPH_TOP)
                if _hits(box, self.areas):
                    changed = True
                    self.removed_glyphs += 1
                    if run:
                        parts.append(bytes(run))
                        run = bytearray()
                    parts.append(-tx * 1000 / (size * scale) if size * scale else 0.0)
                else:
                    run += data[pos:pos + length]
                tm = _multiply((1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                pos += length
            if run:
                parts.append(bytes(run))
        if not changed:
            return tm, None
        merged: list[bytes | float] = []
        for part in parts:
            if merged and isinstance(part, float) and isinstance(merged[-1], float):
                merged[-1] += part
            elif merged and isinstance(part, bytes) and isinstance(merged[-1], bytes):
                merged[-1] += part
            else:
                merged.append(part if isinstance(part, bytes) else float(part))
        body = b" ".join(_hex(p) if isinstance(p, bytes) else _num(p) for p in merged)
        return tm, b"[" + body + b"] TJ"

    # -- XObjects ------------------------------------------------------------------

    def _xobject(self, resources: PdfDictionary | None, name: str, ctm: Matrix,
                 new: dict[str, PdfObject]) -> str | None:
        """The name to draw in place of ``name``: itself, a redacted copy, or None to draw nothing."""
        r = self.reader.resolve
        xobjects = r(resources.get("XObject")) if resources is not None else None
        ref = xobjects.get(name) if isinstance(xobjects, PdfDictionary) else None
        stream = r(ref)
        if not isinstance(stream, PdfStream):
            return name
        subtype = stream.dictionary.get("Subtype")
        if subtype == PdfName("Image"):
            if not _hits(_box(ctm, 0, 0, 1, 1), self.areas):
                return name
            key = self._copy_key(stream, ctm)
            if key is None or key not in self._copies:
                blanked = self._blank_image(stream, ctm)
                copy = self.add(blanked) if blanked is not None else None
                if blanked is None:
                    self.removed_images += 1
                else:
                    self.changed_images += 1
                if key is not None:
                    self._copies[key] = copy
            else:
                copy = self._copies[key]
            return self._new_name(xobjects, name, new, copy) if copy is not None else None
        if subtype != PdfName("Form"):
            return name
        matrix_array = r(stream.dictionary.get("Matrix"))
        matrix = (_matrix([r(x) for x in matrix_array]) if isinstance(matrix_array, PdfArray) else None) or _IDENTITY
        form_ctm = _multiply(matrix, ctm)
        bbox = r(stream.dictionary.get("BBox"))
        nums = [_number(r(v)) for v in bbox] if isinstance(bbox, PdfArray) else []
        if len(nums) == 4 and all(v is not None for v in nums):
            x0, y0, x1, y1 = nums  # type: ignore[misc]
            if not _hits(_box(form_ctm, min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1)), self.areas):
                return name
        key = ref.number if isinstance(ref, PdfReference) else -1
        if key in self._forms or len(self._forms) >= _MAX_FORM_DEPTH:
            self.removed_images += 1
            return None  # a form that draws itself, or nested too deep: drawn no more
        own = r(stream.dictionary.get("Resources"))
        copy_key = self._copy_key(stream, form_ctm) if isinstance(own, PdfDictionary) else None
        if copy_key is not None and copy_key in self._copies:
            copy = self._copies[copy_key]
            return self._new_name(xobjects, name, new, copy) if copy is not None else None
        drawn = self._form(stream, key, own, resources, form_ctm)
        if copy_key is not None:
            self._copies[copy_key] = drawn
        return self._new_name(xobjects, name, new, drawn) if drawn is not None else None

    def _form(self, stream: PdfStream, key: int, own: PdfObject, resources: PdfDictionary | None,
              form_ctm: Matrix) -> PdfReference | None:
        """A redacted copy of a form; None if it cannot be read."""
        data = self.extractor.decoded(stream)
        if data is None:
            self.removed_images += 1
            return None
        self._forms.append(key)
        try:
            content, changed = self.run(data, own if isinstance(own, PdfDictionary) else resources, form_ctm)
        finally:
            self._forms.pop()
        d = PdfDictionary(stream.dictionary)
        for entry in ("Filter", "DecodeParms", "Length"):
            d.pop(entry, None)
        if changed is not None:
            d["Resources"] = changed
        d["Filter"] = PdfName("FlateDecode")
        return self.add(PdfStream(flate_encode(content), d))

    @staticmethod
    def _copy_key(stream: PdfStream, ctm: Matrix) -> tuple[int, tuple[float, ...]] | None:
        if not all(math.isfinite(v) for v in ctm):
            return None
        return id(stream), tuple(v + 0.0 for v in ctm)  # + 0.0: -0.0 and 0.0 are the same

    @staticmethod
    def _new_name(xobjects: PdfObject, name: str, new: dict[str, PdfObject], ref: PdfReference) -> str:
        for existing, value in new.items():
            if value is ref:
                return existing
        taken = set(xobjects.keys()) if isinstance(xobjects, PdfDictionary) else set()
        number = 1
        while f"{name}R{number}" in taken or f"{name}R{number}" in new:
            number += 1
        new[f"{name}R{number}"] = ref
        return f"{name}R{number}"

    def _blank_image(self, stream: PdfStream, ctm: Matrix) -> PdfStream | None:
        """A copy of an image with the pixels under the areas set to zero; None if the
        image cannot be decoded and changed that way."""
        r = self.reader.resolve
        d = stream.dictionary
        width, height, bits = r(d.get("Width")), r(d.get("Height")), r(d.get("BitsPerComponent"))
        if not (isinstance(width, PdfInteger) and isinstance(height, PdfInteger) and isinstance(bits, PdfInteger)):
            return None
        if bits.value != 8 or r(d.get("ImageMask")) == PdfBoolean(True):
            return None
        n = _components(self.reader, d.get("ColorSpace"))
        inverse = _invert(ctm)
        w, h = width.value, height.value
        if n is None or inverse is None or w <= 0 or h <= 0:
            return None
        samples = self.extractor.decoded(stream)
        if samples is None or len(samples) < w * h * n:
            return None
        self.extractor.count_bytes(w * h * n)  # copies count against the limit on work
        pixels = bytearray(samples[: w * h * n])
        smask = r(d.get("SMask"))
        mask_pixels = None
        if isinstance(smask, PdfStream):
            mw, mh = r(smask.dictionary.get("Width")), r(smask.dictionary.get("Height"))
            mbits = r(smask.dictionary.get("BitsPerComponent"))
            mask_data = self.extractor.decoded(smask)
            if (isinstance(mw, PdfInteger) and isinstance(mh, PdfInteger) and isinstance(mbits, PdfInteger)
                    and mbits.value == 8 and mask_data is not None and len(mask_data) >= mw.value * mh.value
                    and mw.value > 0 and mh.value > 0):
                mask_pixels = (bytearray(mask_data[: mw.value * mh.value]), mw.value, mh.value)
        for area in self.areas:
            u0, v0, u1, v1 = _box(inverse, *area)  # the area in the image's unit square
            for buffer, bw, bh, step in ([(pixels, w, h, n)] +
                                         ([(mask_pixels[0], mask_pixels[1], mask_pixels[2], 1)] if mask_pixels else [])):
                c0 = max(0, math.floor(u0 * bw))
                c1 = min(bw, math.ceil(u1 * bw))
                r0 = max(0, math.floor((1 - v1) * bh))
                r1 = min(bh, math.ceil((1 - v0) * bh))
                if c0 >= c1 or r0 >= r1:
                    continue
                blank = bytes((c1 - c0) * step)
                for row in range(r0, r1):
                    at = (row * bw + c0) * step
                    buffer[at:at + len(blank)] = blank
        copy = PdfDictionary(d)
        for entry in ("Filter", "DecodeParms", "Length", "SMask"):
            copy.pop(entry, None)
        copy["Filter"] = PdfName("FlateDecode")
        if mask_pixels is not None:
            assert isinstance(smask, PdfStream)
            mask_dict = PdfDictionary(smask.dictionary)
            for entry in ("Filter", "DecodeParms", "Length"):
                mask_dict.pop(entry, None)
            mask_dict["Filter"] = PdfName("FlateDecode")
            copy["SMask"] = self.add(PdfStream(flate_encode(bytes(mask_pixels[0])), mask_dict))
        return PdfStream(flate_encode(bytes(pixels)), copy)


def _components(reader: "PdfReader", value: PdfObject | None) -> int | None:
    """The components per pixel of a color space whose samples can simply be zeroed."""
    space = reader.resolve(value)
    if isinstance(space, PdfName):
        return {"DeviceGray": 1, "DeviceRGB": 3, "DeviceCMYK": 4, "G": 1, "RGB": 3, "CMYK": 4}.get(space.value)
    if isinstance(space, PdfArray) and space:
        kind = reader.resolve(space[0])
        if kind == PdfName("ICCBased") and len(space) > 1:
            profile = reader.resolve(space[1])
            if isinstance(profile, PdfStream):
                count = reader.resolve(profile.dictionary.get("N"))
                if isinstance(count, PdfInteger) and count.value in (1, 3, 4):
                    return count.value
        if kind in (PdfName("Indexed"), PdfName("Separation")):
            return 1
        if kind in (PdfName("CalGray"),):
            return 1
        if kind in (PdfName("CalRGB"), PdfName("Lab")):
            return 3
    return None


def redact_page(reader: "PdfReader", data: bytes, resources: PdfDictionary | None, areas: list[Area],
                add: Callable[[PdfObject], PdfReference]) -> tuple[bytes, PdfDictionary | None]:
    """A page's content without what lies in ``areas``; see :class:`Redactor`."""
    return Redactor(reader, areas, add).run(data, resources, _IDENTITY)
