"""PDF/A (ISO 19005-2 and -3), levels B and U: documents made to be kept.

A PDF/A file is self-contained: every font is embedded, colours are tied to an
ICC profile through an output intent, and the document describes itself in
XMP metadata. Encryption is not allowed, and every annotation has an
appearance. :class:`~pdflib.Document` writes these parts when its ``pdfa``
attribute is set, and refuses what it cannot make conformant.

Level B ("basic") is about faithful appearance. Level U adds that every
character maps to Unicode; the TrueType fonts this library embeds always
carry a ToUnicode map, so a document that meets level B here meets U too.
"""

from __future__ import annotations

import math
import struct
from typing import TYPE_CHECKING

from .objects import PdfDictionary, PdfName, PdfStream, PdfString

if TYPE_CHECKING:
    from .document import Document, DocumentInfo

#: The levels this library writes: part 2 or 3, level B or U.
LEVELS = ("2A", "2B", "2U", "3A", "3B", "3U")

#: The output condition the profile describes, as the ICC registry names it.
OUTPUT_CONDITION = "sRGB IEC61966-2.1"


_ACTIONS = ("GoTo", "GoToR", "URI", "SubmitForm", "Named")  # allowed (ISO 19005-2, 6.5.1), and the first four commands


def check_level(level: str) -> str:
    normalized = level.upper() if isinstance(level, str) else ""
    if normalized not in LEVELS:
        raise ValueError(f"PDF/A level must be one of {', '.join(LEVELS)}, got {level!r}")
    return normalized


def _s15(value: float) -> bytes:
    """An ICC s15Fixed16Number."""
    return struct.pack(">i", math.floor(value * 65536 + 0.5))


def _pad(data: bytes) -> bytes:
    return data + b"\0" * (-len(data) % 4)


def srgb_profile() -> bytes:
    """An ICC version 2 display profile for sRGB (IEC 61966-2-1), built from the
    standard's primaries and transfer function, adapted to D50 as ICC.1 asks."""

    def xyz(x: float, y: float, z: float) -> bytes:
        return b"XYZ \0\0\0\0" + _s15(x) + _s15(y) + _s15(z)

    def text(value: str) -> bytes:
        return b"text\0\0\0\0" + value.encode("ascii") + b"\0"

    def desc(value: str) -> bytes:
        ascii = value.encode("ascii") + b"\0"
        # The ASCII description, then empty Unicode and ScriptCode descriptions (ICC.1:2001 6.5.17).
        return b"desc\0\0\0\0" + struct.pack(">I", len(ascii)) + ascii + struct.pack(">IIHB", 0, 0, 0, 0) + b"\0" * 67

    n = 1024
    values = []
    for i in range(n):
        v = i / (n - 1)
        linear = v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4
        values.append(math.floor(linear * 65535 + 0.5))
    curve = b"curv\0\0\0\0" + struct.pack(">I", n) + struct.pack(f">{n}H", *values)
    tags = [
        (b"desc", desc(OUTPUT_CONDITION)),
        (b"cprt", text("No copyright, use freely")),
        (b"wtpt", xyz(0.9642, 1.0, 0.8249)),
        (b"rXYZ", xyz(0.4360747, 0.2225045, 0.0139322)),
        (b"gXYZ", xyz(0.3850649, 0.7168786, 0.0971045)),
        (b"bXYZ", xyz(0.1430804, 0.0606169, 0.7141733)),
        (b"rTRC", curve),
        (b"gTRC", curve),
        (b"bTRC", curve),
    ]
    table = bytearray(struct.pack(">I", len(tags)))
    data = bytearray()
    offset = 128 + 4 + 12 * len(tags)
    placed: dict[bytes, int] = {}  # the curves share one copy
    for signature, body in tags:
        if body not in placed:
            placed[body] = offset + len(data)
            data += _pad(body)
        table += signature + struct.pack(">II", placed[body], len(body))
    size = 128 + len(table) + len(data)
    header = (struct.pack(">I", size) + b"\0\0\0\0" + struct.pack(">I", 0x02100000) + b"mntrRGB XYZ "
              + struct.pack(">6H", 2026, 1, 1, 0, 0, 0) + b"acsp" + b"\0" * 24 + struct.pack(">I", 0)
              + _s15(0.9642) + _s15(1.0) + _s15(0.8249) + b"\0" * 48)
    assert len(header) == 128
    return bytes(header + table + data)


def _xml(value: str) -> str:
    for ch in value:
        if ord(ch) < 0x20 and ch not in "\t\n\r":
            raise ValueError("document information for PDF/A and PDF/UA cannot hold control characters")
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


#: Describes the PDF/UA identification, as PDF/A asks of properties it does not know (ISO 19005-2 6.6.2.3).
_UA_SCHEMA = [
    '<rdf:Description rdf:about="" xmlns:pdfaExtension="http://www.aiim.org/pdfa/ns/extension/"'
    ' xmlns:pdfaSchema="http://www.aiim.org/pdfa/ns/schema#"'
    ' xmlns:pdfaProperty="http://www.aiim.org/pdfa/ns/property#">',
    '<pdfaExtension:schemas><rdf:Bag><rdf:li rdf:parseType="Resource">',
    "<pdfaSchema:schema>PDF/UA identification</pdfaSchema:schema>",
    "<pdfaSchema:namespaceURI>http://www.aiim.org/pdfua/ns/id/</pdfaSchema:namespaceURI>",
    "<pdfaSchema:prefix>pdfuaid</pdfaSchema:prefix>",
    '<pdfaSchema:property><rdf:Seq><rdf:li rdf:parseType="Resource">',
    "<pdfaProperty:name>part</pdfaProperty:name><pdfaProperty:valueType>Integer</pdfaProperty:valueType>",
    "<pdfaProperty:category>internal</pdfaProperty:category>",
    "<pdfaProperty:description>The part of ISO 14289 the document conforms to</pdfaProperty:description>",
    "</rdf:li></rdf:Seq></pdfaSchema:property>",
    "</rdf:li></rdf:Bag></pdfaExtension:schemas>",
    "</rdf:Description>",
]


def xmp(info: "DocumentInfo", level: str | None, ua: bool = False) -> bytes:
    """The XMP metadata packet: the PDF/A identification if there is a ``level``,
    the PDF/UA one with ``ua``, and the document information, which must match
    the Info dictionary (ISO 19005-2 6.6.3)."""
    lines = [
        '<?xpacket begin="﻿" id="W5M0MpCehiHzreSzNTczkc9d"?>',
        '<x:xmpmeta xmlns:x="adobe:ns:meta/">',
        '<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">',
        '<rdf:Description rdf:about=""' + (' xmlns:pdfaid="http://www.aiim.org/pdfa/ns/id/"' if level else "")
        + ' xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:pdf="http://ns.adobe.com/pdf/1.3/"'
        ' xmlns:xmp="http://ns.adobe.com/xap/1.0/"'
        + (' xmlns:pdfuaid="http://www.aiim.org/pdfua/ns/id/">' if ua else ">"),
    ]
    if level:
        lines += [f"<pdfaid:part>{level[0]}</pdfaid:part>", f"<pdfaid:conformance>{level[1]}</pdfaid:conformance>"]
    if ua:
        lines.append("<pdfuaid:part>1</pdfuaid:part>")
    if info.title:
        lines.append(f'<dc:title><rdf:Alt><rdf:li xml:lang="x-default">{_xml(info.title)}</rdf:li></rdf:Alt></dc:title>')
    if info.author:
        lines.append(f"<dc:creator><rdf:Seq><rdf:li>{_xml(info.author)}</rdf:li></rdf:Seq></dc:creator>")
    if info.subject:
        lines.append('<dc:description><rdf:Alt><rdf:li xml:lang="x-default">'
                     f"{_xml(info.subject)}</rdf:li></rdf:Alt></dc:description>")
    if info.keywords:
        lines.append(f"<pdf:Keywords>{_xml(info.keywords)}</pdf:Keywords>")
    if info.producer:
        lines.append(f"<pdf:Producer>{_xml(info.producer)}</pdf:Producer>")
    if info.creator:
        lines.append(f"<xmp:CreatorTool>{_xml(info.creator)}</xmp:CreatorTool>")
    lines.append("</rdf:Description>")
    if level and ua:
        lines += _UA_SCHEMA
    lines += ["</rdf:RDF>", "</x:xmpmeta>", '<?xpacket end="w"?>']
    return ("\n".join(lines) + "\n").encode("utf-8")


def metadata_stream(info: "DocumentInfo", level: str | None, ua: bool = False) -> PdfStream:
    return PdfStream(xmp(info, level, ua), PdfDictionary({"Type": PdfName("Metadata"), "Subtype": PdfName("XML")}))


def output_intent(profile_ref: object) -> dict:
    return {"Type": PdfName("OutputIntent"), "S": PdfName("GTS_PDFA1"),
            "OutputConditionIdentifier": PdfString(OUTPUT_CONDITION.encode("ascii")),
            "RegistryName": PdfString(b"http://www.color.org"),
            "Info": PdfString(OUTPUT_CONDITION.encode("ascii")), "DestOutputProfile": profile_ref}


def profile_stream() -> PdfStream:
    return PdfStream(srgb_profile(), PdfDictionary({"N": 3}))


def check(doc: "Document") -> None:
    """Raise ValueError if the document holds what this library cannot write as PDF/A."""
    from .annotations import _Text
    from .fonts import StandardFont
    from .writer import _version

    level = doc.pdfa
    if _version(doc.version) > (1, 7):
        raise ValueError(f"PDF/A-{level} is based on PDF 1.7; the document is version {doc.version}")
    if level[1] == "A" and not (doc.tagged and doc.language):
        raise ValueError(f"PDF/A-{level} needs a tagged document and its language")
    if doc._encryption is not None or doc._recipients:
        raise ValueError("PDF/A does not allow encryption")
    standard = sorted(key for key in doc._fonts if isinstance(key, str))
    if standard:
        raise ValueError(f"PDF/A needs every font embedded; use a TrueTypeFont instead of {', '.join(standard)}")
    for page in doc.pages:
        if not (3 <= page.width <= 14400 and 3 <= page.height <= 14400):
            raise ValueError("PDF/A pages are from 3 to 14400 points wide and high")
        if any(isinstance(a, _Text) and isinstance(a.font, StandardFont) for a in page.annotations):
            raise ValueError("free text and stamp annotations need an embedded font for PDF/A: a TrueTypeFont")
        if any(isinstance(f.font, StandardFont) for f in page.fields):
            raise ValueError("form fields need an embedded font for PDF/A: a TrueTypeFont")
        if page._cmyk:
            raise ValueError("PDF/A with an sRGB output intent cannot use CMYK colors")
    if doc._scripts:
        raise ValueError("PDF/A does not allow scripts")
    if any(page._on_open or page._on_close for page in doc.pages):
        raise ValueError("PDF/A does not allow actions for opening and closing a page")
    if any(f.action or f.scripts for page in doc.pages for f in page.fields):  # ISO 19005-2, 6.4.1
        raise ValueError("PDF/A does not allow actions of push buttons and scripts of fields")
    linked = [link[1] for page in doc.pages for link in page.links if link[1] is not None]
    for first in [*doc._actions(), *linked]:
        for action in first._all():
            if action.kind not in _ACTIONS or action.command == "Print":
                raise ValueError(f"PDF/A does not allow {action.command or action.kind} actions")
    if doc._files and level.startswith("2"):
        raise ValueError("PDF/A-2 allows only PDF/A files as attachments, which this library cannot check; use PDF/A-3")
    for f in doc._files:
        if f.modified is None:
            raise ValueError(f"PDF/A-3 needs each attachment's modification date; give one for {f.name!r}")
    for _, image in doc._images.values():
        if image.xobject.dictionary.get("ColorSpace") == PdfName("DeviceCMYK"):
            raise ValueError("PDF/A with an sRGB output intent cannot hold CMYK images")
