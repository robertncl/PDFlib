"""A high-level API for making documents: pages, text, lines and rectangles.

Example::

    doc = Document()
    doc.info.title = "Hello"
    page = doc.add_page(*PageSize.A4)
    page.draw_text("Hello, world", 72, 770, font="Helvetica-Bold", size=24)
    page.draw_text_box(LOREM, 72, 740, width=450, size=11, align="left")
    doc.save("hello.pdf")
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Sequence

from .content import ContentBuilder
from .fonts import StandardFont, standard_font
from .images import Image
from .security import Permission
from .objects import PdfDictionary, PdfName, PdfReference, PdfStream, PdfString
from .writer import PdfWriter

__all__ = ["Document", "Page", "PageSize", "DocumentInfo", "wrap_text"]

Color = Sequence[float]


class PageSize:
    """Common page sizes as (width, height) in points."""

    A3 = (841.89, 1190.55)
    A4 = (595.28, 841.89)
    A5 = (419.53, 595.28)
    LETTER = (612.0, 792.0)
    LEGAL = (612.0, 1008.0)


@dataclass
class DocumentInfo:
    """The document information dictionary (14.3.3). Empty fields are left out."""

    title: str | None = None
    author: str | None = None
    subject: str | None = None
    keywords: str | None = None
    creator: str | None = None
    producer: str | None = None

    _KEYS = (("Title", "title"), ("Author", "author"), ("Subject", "subject"),
             ("Keywords", "keywords"), ("Creator", "creator"), ("Producer", "producer"))

    def to_dictionary(self) -> PdfDictionary | None:
        d = PdfDictionary()
        for key, attr in self._KEYS:
            value = getattr(self, attr)
            if value:
                d[key] = PdfString.text(value)
        return d if len(d) else None


def _check_color(color: Color) -> tuple[float, float, float]:
    if len(color) != 3 or not all(0 <= c <= 1 for c in color):
        raise ValueError(f"a color is three numbers from 0 to 1, got {color!r}")
    return float(color[0]), float(color[1]), float(color[2])


class Page:
    """A page of a :class:`Document`. Draw on it with the ``draw_`` methods,
    or use :attr:`content` for direct access to the content stream."""

    def __init__(self, document: "Document", width: float, height: float) -> None:
        if width <= 0 or height <= 0:
            raise ValueError("page width and height must be positive")
        self.document = document
        self.width = float(width)
        self.height = float(height)
        self.content = ContentBuilder()
        self.fonts: dict[str, str] = {}  # resource name -> font name, in order of first use
        self.images: dict[str, Image] = {}  # resource name -> image, in order of first use

    def _font_resource(self, font: StandardFont) -> str:
        resource = self.document._font_resource(font)
        self.fonts[resource] = font.name
        return resource

    def draw_text(self, text: str, x: float, y: float, font: str = "Helvetica", size: float = 12,
                  color: Color | None = None) -> float:
        """Draw one line of text with its baseline starting at (x, y).

        Returns the text's width in points.
        """
        _check_size(size)
        f = standard_font(font)
        codes = f.encode(text)
        c = self.content
        c.save_state()
        if color is not None:
            c.set_fill_rgb(*_check_color(color))
        c.begin_text().set_font(self._font_resource(f), size).move_text(x, y).show_text(codes).end_text()
        c.restore_state()
        return f.code_width(codes) * size / 1000

    def draw_text_box(self, text: str, x: float, y: float, width: float, font: str = "Helvetica",
                      size: float = 12, leading: float | None = None, align: str = "left",
                      color: Color | None = None) -> float:
        """Draw text wrapped to ``width`` points.

        ``y`` is the top of the box; the first baseline sits one font ascent
        below it. Lines break at spaces, and at ``\\n``; a word wider than the
        box is broken between characters. ``align`` is ``"left"``,
        ``"center"`` or ``"right"``. ``leading`` (the distance between
        baselines) defaults to 1.2 times the size.

        Returns the y coordinate of the bottom of the last line.
        """
        if align not in ("left", "center", "right"):
            raise ValueError(f"align must be left, center or right, got {align!r}")
        if width <= 0:
            raise ValueError("width must be positive")
        _check_size(size)
        f = standard_font(font)
        if leading is None:
            leading = size * 1.2
        lines = wrap_text(f, text, size, width)
        resource = self._font_resource(f)
        c = self.content
        c.save_state()
        if color is not None:
            c.set_fill_rgb(*_check_color(color))
        c.begin_text().set_font(resource, size)
        baseline = y - f.ascent * size / 1000
        for codes in lines:
            line_width = f.code_width(codes) * size / 1000
            if align == "center":
                offset = (width - line_width) / 2
            elif align == "right":
                offset = width - line_width
            else:
                offset = 0.0
            c.set_text_matrix(1, 0, 0, 1, x + offset, baseline)
            if codes:
                c.show_text(codes)
            baseline -= leading
        c.end_text().restore_state()
        return baseline + leading + f.descent * size / 1000

    def draw_image(self, image: Image, x: float, y: float, width: float | None = None,
                   height: float | None = None) -> None:
        """Draw ``image`` with its lower-left corner at (x, y).

        Without ``width`` and ``height``, each pixel is one point. With only
        one of them, the other follows from the image's aspect ratio. An image
        drawn several times, on any pages, is stored once.
        """
        if width is None and height is None:
            width, height = float(image.width), float(image.height)
        elif width is None:
            width = height * image.width / image.height
        elif height is None:
            height = width * image.height / image.width
        if width <= 0 or height <= 0:
            raise ValueError("image width and height must be positive")
        resource = self.document._image_resource(image)
        self.images[resource] = image
        self.content.save_state().transform(width, 0, 0, height, x, y).draw_xobject(resource).restore_state()

    def draw_line(self, x1: float, y1: float, x2: float, y2: float, width: float = 1,
                  color: Color | None = None) -> None:
        c = self.content
        c.save_state().set_line_width(width)
        if color is not None:
            c.set_stroke_rgb(*_check_color(color))
        c.move_to(x1, y1).line_to(x2, y2).stroke().restore_state()

    def draw_rect(self, x: float, y: float, width: float, height: float, stroke: Color | None = (0, 0, 0),
                  fill: Color | None = None, line_width: float = 1) -> None:
        """Draw a rectangle with its lower-left corner at (x, y). Pass
        ``stroke=None`` for no outline and a ``fill`` color to fill it."""
        if stroke is None and fill is None:
            return
        c = self.content
        c.save_state()
        if stroke is not None:
            c.set_line_width(line_width).set_stroke_rgb(*_check_color(stroke))
        if fill is not None:
            c.set_fill_rgb(*_check_color(fill))
        c.rectangle(x, y, width, height)
        if stroke is not None and fill is not None:
            c.fill_and_stroke()
        elif fill is not None:
            c.fill()
        else:
            c.stroke()
        c.restore_state()


def _check_size(size: float) -> None:
    if not (math.isfinite(size) and size > 0):
        raise ValueError(f"font size must be a positive finite number, got {size!r}")


def wrap_text(font: StandardFont, text: str, size: float, width: float) -> list[bytes]:
    """Break ``text`` into encoded lines no wider than ``width`` points."""
    limit = width * 1000 / size  # in font units, to compare with integer widths
    lines: list[bytes] = []
    space = font.encode(" ")
    space_width = font.code_width(space)
    for paragraph in text.split("\n"):
        line = bytearray()
        line_width = 0
        for word in paragraph.split(" "):
            codes = font.encode(word)
            word_width = font.code_width(codes)
            if line and line_width + space_width + word_width <= limit:
                line += space
                line += codes
                line_width += space_width + word_width
                continue
            if line:
                lines.append(bytes(line))
            # Start a new line with this word, breaking it if it is too wide alone.
            # Widths are integers, so a running total gives the same cuts as
            # measuring each prefix, in linear rather than quadratic time.
            start = 0
            while word_width > limit and len(codes) - start > 1:
                cut = start + 1
                cut_width = font.code_width(codes[start:cut])
                while cut < len(codes):
                    next_width = cut_width + font.code_width(codes[cut : cut + 1])
                    if next_width > limit:
                        break
                    cut_width = next_width
                    cut += 1
                lines.append(codes[start:cut])
                start = cut
                word_width -= cut_width
            line, line_width = bytearray(codes[start:]), word_width
        lines.append(bytes(line))
    return lines


class Document:
    """A new PDF document built from pages. ``save`` or ``to_bytes`` writes it."""

    def __init__(self, version: str = "1.7") -> None:
        PdfWriter(version)  # validates the version
        self.version = version
        self.info = DocumentInfo()
        self.pages: list[Page] = []
        self._fonts: dict[str, str] = {}  # font name -> resource name, in order of first use
        self._images: dict[int, tuple[str, Image]] = {}  # id(image) -> (resource name, image)
        self._encryption: tuple[str, str | None, int] | None = None

    def add_page(self, width: float = PageSize.A4[0], height: float = PageSize.A4[1]) -> Page:
        page = Page(self, width, height)
        self.pages.append(page)
        return page

    def _font_resource(self, font: StandardFont) -> str:
        resource = self._fonts.get(font.name)
        if resource is None:
            resource = self._fonts[font.name] = f"F{len(self._fonts) + 1}"
        return resource

    def _image_resource(self, image: Image) -> str:
        entry = self._images.get(id(image))
        if entry is None:
            entry = self._images[id(image)] = (f"Im{len(self._images) + 1}", image)
        return entry[0]

    def _build(self) -> tuple[PdfWriter, PdfReference, PdfReference | None]:
        """Lay out the objects. The order is fixed so every language writes the same bytes:
        page tree root, fonts, images (each soft mask before its image), then per
        page its content and page dictionary, then catalog and info."""
        writer = PdfWriter(self.version)
        pages_ref = writer.reserve()
        font_refs = {name: writer.add(standard_font(name).to_dictionary()) for name in self._fonts}
        image_refs = {}
        for _, image in self._images.values():
            xobject = image.xobject
            if image.smask is not None:
                xobject = PdfStream(xobject.data, PdfDictionary(xobject.dictionary))
                xobject.dictionary["SMask"] = writer.add(image.smask)
            image_refs[id(image)] = writer.add(xobject)
        kids = []
        for page in self.pages:
            content = writer.add(PdfStream(page.content.data))
            resources = PdfDictionary()
            if page.fonts:
                resources["Font"] = PdfDictionary({r: font_refs[n] for r, n in page.fonts.items()})
            if page.images:
                resources["XObject"] = PdfDictionary({r: image_refs[id(i)] for r, i in page.images.items()})
            kids.append(writer.add({
                "Type": PdfName("Page"),
                "Parent": pages_ref,
                "MediaBox": [0, 0, page.width, page.height],
                "Resources": resources,
                "Contents": content,
            }))
        writer.set(pages_ref, {"Type": PdfName("Pages"), "Kids": kids, "Count": len(kids)})
        root = writer.add({"Type": PdfName("Catalog"), "Pages": pages_ref})
        info_dict = self.info.to_dictionary()
        info = writer.add(info_dict) if info_dict is not None else None
        return writer, root, info

    def encrypt(self, user_password: str = "", owner_password: str | None = None,
                permissions: int = Permission.ALL) -> None:
        """Encrypt the file when it is written, with AES-256; see :meth:`PdfWriter.encrypt`.
        New keys are made each time the file is written."""
        self._encryption = (user_password, owner_password, permissions)

    def to_bytes(self) -> bytes:
        if not self.pages:
            raise ValueError("a document needs at least one page")
        writer, root, info = self._build()
        if self._encryption is not None:
            writer.encrypt(*self._encryption)
        return writer.to_bytes(root, info)

    def save(self, path: str) -> None:
        with open(path, "wb") as f:
            f.write(self.to_bytes())

