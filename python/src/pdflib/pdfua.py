"""PDF/UA-1 (ISO 14289-1): documents that people who use screen readers and
other assistive technology can read.

A PDF/UA file is tagged throughout: all content is in the structure tree or an
artifact, figures have alternate text, headings go down one level at a time,
and links, annotations and fields are described. The file names its language
and title and says what it is in its XMP metadata, and every font is embedded.
:class:`~pdflib.Document` writes these parts when its ``pdfua`` attribute is
set, and refuses what it can see does not conform. Whether the tags fit the
content, and the alternate text is any good, only a person can tell.
"""

from __future__ import annotations

from typing import TYPE_CHECKING

from .security import Permission
from .structure import preorder

if TYPE_CHECKING:
    from .document import Document

#: What some structure types must be in (ISO 32000-1, 14.8.4.3).
PARENTS = {
    "TR": ("Table", "THead", "TBody", "TFoot"), "TH": ("TR",), "TD": ("TR",), "THead": ("Table",),
    "TBody": ("Table",), "TFoot": ("Table",), "LI": ("L",), "LBody": ("LI",), "TOCI": ("TOC",),
}


def check(doc: "Document") -> None:
    """Raise ValueError if the document is not, as far as can be seen, PDF/UA-1."""
    from .annotations import _Text
    from .fonts import StandardFont
    from .writer import _version

    if _version(doc.version) > (1, 7):
        raise ValueError(f"PDF/UA-1 is based on PDF 1.7; the document is version {doc.version}")
    if not doc.tagged:
        raise ValueError("PDF/UA needs a tagged document")
    if not (doc.info.title or "").strip():
        raise ValueError("PDF/UA needs a title in the document information")
    if not doc.language:
        raise ValueError('PDF/UA needs the document\'s language, such as "en-US"')
    standard = sorted(key for key in doc._fonts if isinstance(key, str))
    if standard:
        raise ValueError(f"PDF/UA needs every font embedded; use a TrueTypeFont instead of {', '.join(standard)}")
    granted = [doc._encryption[2]] if doc._encryption is not None else []
    granted += [permissions for _, permissions, _ in doc._recipients]
    if any(not permissions & Permission.EXTRACT_FOR_ACCESSIBILITY for permissions in granted):
        raise ValueError("PDF/UA needs the permission to extract for accessibility")
    if any(layer.printable is not None for layer in doc._layers):
        raise ValueError("PDF/UA does not allow a layer's printing to differ from its showing (no AS entry)")
    for number, page in enumerate(doc.pages, 1):
        if any(isinstance(a, _Text) and isinstance(a.font, StandardFont) for a in page.annotations):
            raise ValueError("free text and stamp annotations need an embedded font for PDF/UA: a TrueTypeFont")
        if any(isinstance(f.font, StandardFont) for f in page.fields):
            raise ValueError("form fields need an embedded font for PDF/UA: a TrueTypeFont")
        for f in page.fields:
            if not (f.tooltip or "").strip():
                raise ValueError(f"PDF/UA needs a tooltip, a description, for each form field; {f.name!r} has none")
        if any(not (a.contents or "").strip() for a in page.annotations):
            raise ValueError(f"PDF/UA needs contents, a description, for each annotation; one on page {number} has none")
        if any((link[1] is None or link[1]._address is None) and not (link[4] or "").strip() for link in page.links):
            raise ValueError(f"PDF/UA needs contents, a description, for each link; one on page {number} has none")
    level = 0  # of the last heading
    plain = False  # whether there is an H
    for element in preorder(doc._structure):
        tag = element.role
        if tag in ("Figure", "Formula") and not (element.alt or "").strip():
            raise ValueError(f"PDF/UA needs alternate text for each {tag}: "
                             "draw it in page.mark with alt, or as an Artifact if it is decoration")
        if tag in PARENTS and (element.parent is None or element.parent.role not in PARENTS[tag]):
            raise ValueError(f"a {tag} element must be in a {' or '.join(PARENTS[tag])}")
        if tag == "H":
            plain = True
        elif len(tag) == 2 and tag[0] == "H" and tag[1].isdigit():
            if int(tag[1]) > level + 1:
                raise ValueError(f"headings must not skip a level: {tag} comes "
                                 + (f"after H{level}" if level else "first"))
            level = int(tag[1])
        if plain and level:
            raise ValueError("headings are either all H or all H1 to H6")
