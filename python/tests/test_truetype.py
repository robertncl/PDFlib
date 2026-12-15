import hashlib
import io
import random
import struct
import time
from pathlib import Path

import pytest
import pypdf
from fontTools.ttLib import TTFont  # MIT; used only to check this library's output

from pdflib import Document, Editor, FontFormatError, PdfReader, TrueTypeFont
from pdflib.document import wrap_text

DATA = Path(__file__).resolve().parents[2] / "testdata"
TEXT = "Hello, world! Привет 中文 😀 ÄZ"  # every character the test font has, see generate.py


def font(name="font.ttf"):
    return TrueTypeFont.open(DATA / name)


def sample():
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    f = font()
    doc = Document()
    page = doc.add_page()
    page.draw_text(TEXT, 72, 700, font=f, size=20)
    page.draw_text("Helvetica too", 72, 650)
    page.draw_text_box("Hello world Hello world ПриветПриветПривет", 72, 600, 120, font=f, size=12)
    return doc


SAMPLE_SHA256 = "bf7a51c20cc5e5eedb3f51569ba4fd2563d7c38c64675bc6442e819eb7376274"


def embedded(data, resource="F1"):
    """The Type 0 font, its CIDFont and its font program, through pypdf."""
    page = pypdf.PdfReader(io.BytesIO(data), strict=True).pages[0]
    type0 = page["/Resources"]["/Font"]["/" + resource]
    cid_font = type0["/DescendantFonts"][0].get_object()
    program = cid_font["/FontDescriptor"]["/FontFile2"].get_data()
    return type0, cid_font, program


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_metrics_agree_with_fonttools():
    f = font()
    tt = TTFont(DATA / "font.ttf")
    assert f.name == "PdfLibTest-Regular"
    assert f.units_per_em == tt["head"].unitsPerEm == 2048
    assert f.num_glyphs == tt["maxp"].numGlyphs
    assert (f.ascent, f.descent) == (879, -195)  # 1800 and -400 of 2048, rounded
    cmap = tt.getBestCmap()
    order = tt.getGlyphOrder()
    for char in set(TEXT):
        glyph = f.glyph(ord(char))
        assert order[glyph] == cmap[ord(char)]
        assert f.width(char, 1000) == (tt["hmtx"][order[glyph]][0] * 1000 + 1024) // 2048
    assert f.glyph(ord("q")) == 0
    assert not f.can_encode("q") and f.can_encode(TEXT)
    with pytest.raises(ValueError, match="U\\+0071"):
        f.encode("Hq")


def test_bmp_only_cmap():
    f = font("font-bmp.ttf")  # format 4 only: no characters past U+FFFF
    assert f.glyph(ord("Ж")) == 0 and f.glyph(ord("П")) == font().glyph(ord("П"))
    assert not f.can_encode("😀")
    assert f.encode("Привет") == font().encode("Привет")


def test_document():
    data = sample().to_bytes()
    reader = PdfReader(data)
    assert reader.extract_text(0) == f"{TEXT}\nHelvetica too\nHello world Hello\nworld\nПриветПриветПр\nивет"
    # pypdf, written separately, finds the same text through the ToUnicode CMap.
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert pdf.pages[0].extract_text().startswith(TEXT)
    type0, cid_font, program = embedded(data)
    assert type0["/Subtype"] == "/Type0" and type0["/Encoding"] == "/Identity-H"
    assert cid_font["/Subtype"] == "/CIDFontType2" and cid_font["/CIDToGIDMap"] == "/Identity"
    tag, name = type0["/BaseFont"][1:].split("+")
    assert len(tag) == 6 and tag.isupper() and name == "PdfLibTest-Regular"
    descriptor = cid_font["/FontDescriptor"]
    assert descriptor["/FontName"] == type0["/BaseFont"]
    assert descriptor["/FontFile2"]["/Length1"] == len(program)


def test_subset():
    _, cid_font, program = embedded(sample().to_bytes())
    original = TTFont(DATA / "font.ttf")
    subset = TTFont(io.BytesIO(program), checkChecksums=2)  # raises on a wrong checksum
    order = subset.getGlyphOrder()
    assert len(order) == len(original.getGlyphOrder())  # glyph numbers are kept
    outlines = {name for name in order if subset["glyf"][name].numberOfContours != 0}
    cmap = original.getBestCmap()
    drawn = {cmap[ord(c)] for c in TEXT + "Helvetica too" if ord(c) in cmap and c != " "}
    # .notdef, the glyphs drawn and the dieresis Ä is built from; not the unused glyph.
    assert outlines == {".notdef", *drawn, "glyph00021"} - {"space"}
    assert "GSUB" in original and "GSUB" not in subset
    assert len(program) < len((DATA / "font.ttf").read_bytes())
    # Widths: only the glyphs drawn, in thousandths.
    widths = {}
    w = list(cid_font["/W"])
    for first, values in zip(w[::2], w[1::2]):
        for i, value in enumerate(values):
            widths[first + i] = value
    f = font()
    used = set(TEXT) | set("Hello world Hello world ПриветПриветПривет")
    assert widths == {f.glyph(ord(c)): f.width(c, 1000) for c in used}


def test_one_font_in_two_documents():
    f = font()
    first, second = Document(), Document()
    first.add_page().draw_text("中文", 72, 700, font=f)
    second.add_page().draw_text("Hello", 72, 700, font=f)
    _, _, program = embedded(second.to_bytes())
    glyf = TTFont(io.BytesIO(program))["glyf"]
    assert glyf["uni4E2D"].numberOfContours == 0  # drawn only in the other document
    assert glyf["H"].numberOfContours == 1


def test_licenses():
    with pytest.raises(FontFormatError, match="does not allow embedding"):
        font("font-restricted.ttf")
    # A font that may not be subset is embedded whole, without a subset tag.
    doc = Document()
    doc.add_page().draw_text("Hello", 72, 700, font=font("font-no-subset.ttf"))
    type0, _, program = embedded(doc.to_bytes())
    assert type0["/BaseFont"] == "/PdfLibTest-Regular"
    assert program == font("font-no-subset.ttf")._program(set(range(24)))
    glyf = TTFont(io.BytesIO(program))["glyf"]
    assert glyf["uni4E2D"].numberOfContours == 1


def test_cyclic_composite():
    doc = Document()
    doc.add_page().draw_text("ÄH", 72, 700, font=font("font-cyclic.ttf"))
    _, _, program = embedded(doc.to_bytes())
    assert len(TTFont(io.BytesIO(program)).getGlyphOrder()) == 25


def test_refused_formats():
    original = (DATA / "font.ttf").read_bytes()
    with pytest.raises(FontFormatError, match="no 'CFF ' table"):
        TrueTypeFont(b"OTTO" + original[4:])  # CFF outlines claimed, but none there
    with pytest.raises(FontFormatError, match="there is no font 0"):
        TrueTypeFont(b"ttcf" + original[4:])  # a collection header with a nonsense font count
    with pytest.raises(FontFormatError, match="only font is font 0"):
        TrueTypeFont(original, 1)
    with pytest.raises(FontFormatError, match="not a TrueType or OpenType font"):
        TrueTypeFont(b"%PDF-1.7 not a font")
    with pytest.raises(FontFormatError):
        TrueTypeFont(b"")


def test_damaged_fonts_raise_cleanly():
    original = (DATA / "font.ttf").read_bytes()
    rng = random.Random(7)  # the same damage every run
    for _ in range(600):
        data = bytearray(original)
        if rng.random() < 0.3:
            data = data[: rng.randrange(len(data))]
        else:
            for _ in range(rng.randrange(1, 8)):
                data[rng.randrange(len(data))] = rng.randrange(256)
        try:
            f = TrueTypeFont(bytes(data))
            doc = Document()
            text = "".join(c for c in TEXT if f.can_encode(c))
            doc.add_page().draw_text(text, 72, 700, font=f)
            doc.to_bytes()
        except FontFormatError:
            pass


def test_wrapping_breaks_between_glyphs():
    f = font()
    lines = wrap_text(f, "ПриветПриветПривет", 12, 120)
    assert all(len(line) % 2 == 0 for line in lines)
    assert b"".join(lines) == f.encode("ПриветПриветПривет")
    assert all(f.code_width(line) * 12 / 1000 <= 120 for line in lines)


def test_type_checks():
    with pytest.raises(TypeError, match="TrueTypeFont"):
        Document().add_page().draw_text("x", 0, 0, font=42)


def test_editor():
    reader = PdfReader(sample().to_bytes())
    editor = Editor(reader)
    editor.page(0).draw_text("中文 Hello", 72, 100, font=font(), size=10)
    edited = PdfReader(editor.to_bytes(incremental=True))
    assert edited.extract_text(0).endswith("中文 Hello")


def test_long_text_is_quick():
    f = font()
    text = (TEXT + " ") * 2000
    doc = Document()
    start = time.perf_counter()
    doc.add_page().draw_text_box(text, 36, 800, 500, font=f, size=8)
    data = doc.to_bytes()
    assert time.perf_counter() - start < 5
    assert PdfReader(data).extract_text(0).startswith(TEXT)
