import hashlib
import io
import struct
import time
from pathlib import Path

import pypdf
import pytest
from fontTools.cffLib import CFFFontSet
from fontTools.pens.recordingPen import RecordingPen
from fontTools.ttLib import TTFont

from pdflib import Document, PdfReader, TrueTypeFont
from pdflib.truetype import FontFormatError

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
OPENTYPE_SHA256 = "9341f035afddfe206265eb064878f1909128d2c96729dab5a0bf875e93728c60"


def sample() -> bytes:
    otf = TrueTypeFont.open(DATA / "font.otf")
    ttf_in_collection = TrueTypeFont.open(DATA / "fonts.ttc", 0)
    otf_in_collection = TrueTypeFont.open(DATA / "fonts.ttc", 1)
    doc = Document()
    page = doc.add_page()
    page.draw_text("Hello, world! Привет", 72, 760, font=otf, size=24)
    page.draw_text("Hello, world! 中文", 72, 720, font=ttf_in_collection, size=24)
    page.draw_text("Hello 😀 ÄZ", 72, 680, font=otf_in_collection, size=24)
    return doc.to_bytes()


def fonts(data: bytes) -> dict:
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    out = {}
    for font in pdf.pages[0]["/Resources"]["/Font"].values():
        font = font.get_object()
        out[str(font["/BaseFont"])] = font["/DescendantFonts"][0].get_object()
    return out


def cff_font(data: bytes):
    out = CFFFontSet()
    out.decompile(io.BytesIO(data), None, isCFF2=False)
    return out[0]


def check_outlines(data: bytes, name: str, text: str | None) -> None:
    """That ``data`` is a CID-keyed CFF font of just the glyphs of ``text``, or of all, with the
    outlines and widths they have in the font ``name``, as fontTools reads both."""
    original = TTFont(DATA / name)
    order, cmap = original.getGlyphOrder(), original.getBestCmap()
    kept = sorted({0, *(order.index(cmap[ord(c)]) for c in text)}) if text is not None else range(len(order))
    top = cff_font(data)
    assert top.ROS == ("Adobe", "Identity", 0) and top.CIDCount == kept[-1] + 1
    assert top.charset == [".notdef"] + [f"cid{glyph:05d}" for glyph in kept[1:]]
    for glyph, cid in zip(kept, top.charset):
        shapes = []
        for font, key in ((original["CFF "].cff[0], order[glyph]), (top, cid)):
            pen = RecordingPen()
            outline = font.CharStrings[key]
            outline.draw(pen)
            shapes.append((pen.value, outline.width))
        assert shapes[0] == shapes[1]


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == OPENTYPE_SHA256


def test_reads_otf_and_collections():
    otf = TrueTypeFont.open(DATA / "font.otf")
    assert otf.cff and otf.name == "PdfLibTestCFF-Regular" and otf.units_per_em == 1000
    first, second = TrueTypeFont.open(DATA / "fonts.ttc"), TrueTypeFont.open(DATA / "fonts.ttc", 1)
    assert not first.cff and first.name == "PdfLibTest-Regular"
    assert second.cff and second.name == otf.name and second.width("Hello", 10) == otf.width("Hello", 10)
    with pytest.raises(FontFormatError, match="has 2 fonts; there is no font 2"):
        TrueTypeFont.open(DATA / "fonts.ttc", 2)


def test_cff_fonts_embed_as_subsets():
    data = sample()
    embedded = fonts(data)
    assert len(embedded) == 3 and all(name[7] == "+" for name in embedded)
    cff = next(d for name, d in embedded.items() if name.endswith("+PdfLibTestCFF-Regular"))
    assert cff["/Subtype"] == "/CIDFontType0" and "/CIDToGIDMap" not in cff
    descriptor = cff["/FontDescriptor"]
    program = descriptor["/FontFile3"]
    assert program["/Subtype"] == "/CIDFontType0C" and "/FontFile2" not in descriptor
    check_outlines(program.get_data(), "font.otf", "Hello, world! Привет")
    [truetype] = [d for name, d in embedded.items() if name.endswith("+PdfLibTest-Regular")]
    assert truetype["/Subtype"] == "/CIDFontType2" and truetype["/CIDToGIDMap"] == "/Identity"
    subset = TTFont(io.BytesIO(truetype["/FontDescriptor"]["/FontFile2"].get_data()))
    assert subset["maxp"].numGlyphs == TTFont(DATA / "font.ttf")["maxp"].numGlyphs  # a font of its own
    # The same font, from the .otf file and from the collection, embeds the same program.
    assert TrueTypeFont.open(DATA / "font.otf").subset("Hello") == TrueTypeFont.open(DATA / "fonts.ttc", 1).subset("Hello")


def test_text_and_widths():
    data = sample()
    assert PdfReader(data).extract_text(0) == "Hello, world! Привет\nHello, world! 中文\nHello 😀 ÄZ"
    assert "Привет" in pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text()
    cff = next(d for name, d in fonts(data).items() if name.endswith("+PdfLibTestCFF-Regular"))
    otf = TTFont(DATA / "font.otf")
    widths = dict(zip(*[iter(cff["/W"])] * 2))
    for first, run in widths.items():
        for i, w in enumerate(run):
            assert w == otf["hmtx"][otf.getGlyphOrder()[first + i]][0]  # 1000 units per em: as they are


# -- CID-keyed fonts, whose glyphs have CIDs that are not their numbers --------------

CID_SHA256 = "c3ec191276ff4b363e0ec9c6b4f2782073ace8ec319c5bf8b04f93c017259953"  # built the same way in the Java and .NET suites


def cid_sample() -> bytes:
    doc = Document()
    page = doc.add_page()
    page.draw_text("Hello, world!", 72, 760, font=TrueTypeFont.open(DATA / "font-cid.otf"), size=24)
    page.draw_text("Hello, world!", 72, 720, font=TrueTypeFont.open(DATA / "font-cid-no-subset.otf"), size=24)
    return doc.to_bytes()


def test_cid_fonts_identical_across_languages():
    assert hashlib.sha256(cid_sample()).hexdigest() == CID_SHA256


def test_cid_fonts():
    embedded = fonts(cid_sample())
    [subset] = [d["/FontDescriptor"]["/FontFile3"] for name, d in embedded.items() if "+" in name]
    assert subset["/Subtype"] == "/CIDFontType0C"
    check_outlines(subset.get_data(), "font-cid.otf", "Hello, world!")
    whole = embedded["/PdfLibTestCID-Regular"]["/FontDescriptor"]["/FontFile3"]
    assert whole["/Subtype"] == "/OpenType"
    table = TTFont(io.BytesIO(whole.get_data())).reader["CFF "]
    check_outlines(table, "font-cid.otf", None)  # all the glyphs, with their numbers as CIDs


def test_subroutines():
    top = cff_font(TrueTypeFont.open(DATA / "font-cid.otf").subset("Hello, world!"))
    unused = b"\x0b"  # just a return
    assert [s.bytecode == unused for s in top.GlobalSubrs] == [True, False]
    assert [[s.bytecode == unused for s in fd.Private.Subrs] for fd in top.FDArray] == [[False], [True, False]]
    # The space (glyph 1) calls nothing, and .notdef calls the only subroutine of Font DICT 0.
    top = cff_font(TrueTypeFont.open(DATA / "font-cid.otf").subset(" "))
    assert len(top.GlobalSubrs) == 0 and not hasattr(top.FDArray[1].Private, "Subrs")


def with_first_glyph(charstring: bytes, subrs: list[bytes] = ()) -> bytes:
    """font.otf, its CFF font having these global subroutines and .notdef this program."""
    def index(items) -> bytes:
        offsets = [1]
        for item in items:
            offsets.append(offsets[-1] + len(item))
        return struct.pack(">HB", len(items), 4) + struct.pack(f">{len(offsets)}I", *offsets) + b"".join(items)

    data = (DATA / "font.otf").read_bytes()
    count = TTFont(DATA / "font.otf")["maxp"].numGlyphs
    front = b"\x01\x00\x04\x04" + index([b"Test"])
    globals_ = index(subrs) if subrs else b"\0\0"
    at = len(front) + len(index([b"\x1d\0\0\0\0\x11"])) + 2 + len(globals_)
    cff = (front + index([b"\x1d" + struct.pack(">i", at) + b"\x11"]) + b"\0\0" + globals_
           + index([charstring] + [b"\x0e"] * (count - 1)))
    tables = struct.unpack_from(">H", data, 4)[0]
    entry = next(12 + 16 * i for i in range(tables) if data[12 + 16 * i:16 + 16 * i] == b"CFF ")
    return data[:entry + 8] + struct.pack(">II", len(data), len(cff)) + data[entry + 16:] + cff


@pytest.mark.parametrize("charstring, subset", [
    (b"\x0e", True),
    (b"\x8b\x8b\x8b\x8b\x0c\x23\x0e", True),  # a flex
    (b"\x8b\x8b\x0c\x0a\x0e", False),  # add
    (b"\x8b\x8b\xcc\xcd\x0e", False),  # endchar, with a letter and an accent
    (b"\x8b\x0a\x0e", False),  # a subroutine that is not there
    (b"\x0a\x0e", False), (b"\x1c\x00", False), (b"\x02", False),
])
def test_unusual_glyphs_embed_the_font_whole(charstring, subset):
    program = TrueTypeFont(with_first_glyph(charstring)).subset("Hello")
    assert (program[:4] == b"OTTO") != subset


def test_multiplying_subroutines_end():
    """Ten levels of subroutines, each calling the next 100 times."""
    subrs = [bytes([i + 1 + 139 - 107, 29]) * 100 + b"\x0b" for i in range(9)] + [b"\x0b"]
    font = TrueTypeFont(with_first_glyph(b"\x20\x1d\x0e", subrs))
    start = time.perf_counter()
    assert font.subset("Hello")[:4] == b"OTTO"
    assert time.perf_counter() - start < 20
    recursive = TrueTypeFont(with_first_glyph(b"\x20\x1d\x0e", [b"\x20\x1d\x0b"]))
    assert recursive.subset("Hello")[:4] == b"OTTO"


def test_damaged_cff_tables():
    data = (DATA / "font-cid.otf").read_bytes()
    entry = next(i for i in range(12, 200, 16) if data[i:i + 4] == b"CFF ")
    offset, length = struct.unpack_from(">II", data, entry + 8)
    refused = 0
    for i in range(offset, offset + length):
        for value in (0, 255):
            try:
                TrueTypeFont(data[:i] + bytes([value]) + data[i + 1:]).subset("Hello")
            except FontFormatError:
                refused += 1
    assert refused > 100
