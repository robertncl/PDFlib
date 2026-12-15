import hashlib
import io
from pathlib import Path

import pypdf
import pytest
from fontTools.ttLib import TTFont

from pdflib import Document, PdfReader, TrueTypeFont
from pdflib.truetype import FontFormatError

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
OPENTYPE_SHA256 = "ef975a66af9b89e2113c1e262e798d151975f265add3f10e5de3b0020c0ccabe"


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


def test_cff_fonts_embed_as_opentype():
    data = sample()
    embedded = fonts(data)
    cff = embedded["/PdfLibTestCFF-Regular"]  # embedded whole: no subset tag
    assert cff["/Subtype"] == "/CIDFontType0" and "/CIDToGIDMap" not in cff
    descriptor = cff["/FontDescriptor"]
    program = descriptor["/FontFile3"]
    assert program["/Subtype"] == "/OpenType" and "/FontFile2" not in descriptor
    font = TTFont(io.BytesIO(program.get_data()))  # fontTools reads it as an OpenType CFF font
    assert "CFF " in font and font.getGlyphOrder() == TTFont(DATA / "font.otf").getGlyphOrder()
    [truetype] = [d for name, d in embedded.items() if name.endswith("+PdfLibTest-Regular")]
    assert truetype["/Subtype"] == "/CIDFontType2" and truetype["/CIDToGIDMap"] == "/Identity"
    subset = TTFont(io.BytesIO(truetype["/FontDescriptor"]["/FontFile2"].get_data()))
    assert subset["maxp"].numGlyphs == TTFont(DATA / "font.ttf")["maxp"].numGlyphs  # a font of its own
    # The same font, from the .otf file and from the collection, embeds the same program.
    assert TrueTypeFont.open(DATA / "font.otf")._program(set()) == TrueTypeFont.open(DATA / "fonts.ttc", 1)._program(set())


def test_text_and_widths():
    data = sample()
    assert PdfReader(data).extract_text(0) == "Hello, world! Привет\nHello, world! 中文\nHello 😀 ÄZ"
    assert "Привет" in pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text()
    cff = fonts(data)["/PdfLibTestCFF-Regular"]
    otf = TTFont(DATA / "font.otf")
    widths = dict(zip(*[iter(cff["/W"])] * 2))
    for first, run in widths.items():
        for i, w in enumerate(run):
            assert w == otf["hmtx"][otf.getGlyphOrder()[first + i]][0]  # 1000 units per em: as they are
