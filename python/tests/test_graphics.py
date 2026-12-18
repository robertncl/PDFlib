import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, PdfName, PdfReader, Shape, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# The sample below, drawn the same way in the Java and .NET suites.
GRAPHICS_SHA256 = "560115a3f5417a2e14500af0f39658f3ff394954e84b2abd09ccf2ad3fc883b4"


def sample() -> bytes:
    doc = Document()
    page = doc.add_page(400, 300)
    page.draw_line(10, 10, 390, 10, 2, (1, 0, 0), dash=[6, 3], dash_phase=1, cap="round")
    page.draw_rect(20, 20, 100, 60, stroke=(0, 0, 1), fill=0.9, line_width=1.5, radius=8, join="round")
    page.draw_circle(200, 150, 40, stroke=None, fill=(0, 0.5, 1, 0))
    page.draw_ellipse(260, 100, 120, 60, stroke=0.2, line_width=3, dash=[1, 2])
    page.draw_polygon([(20, 200), (80, 280), (140, 200)], fill=(0, 1, 0), join="bevel")
    page.draw_polyline([(160, 200), (200, 280), (240, 200), (280, 280)], (0.5, 0, 0.5), 4, cap="square", join="miter")
    star = Shape().move_to(320, 210).line_to(350, 290).line_to(380, 210).line_to(310, 260).line_to(390, 260).close()
    page.draw_shape(star, stroke=None, fill=(1, 0.8, 0), even_odd=True)
    with page.opacity(0.4):
        with page.rotated(30, 200, 150):
            page.draw_text("Graphics", 150, 150, size=24, color=(0.1, 0.2, 0.3, 0.4))
    with page.clip(Shape().rect(20, 100, 60, 60).circle(50, 130, 20), even_odd=True):
        page.draw_rect(0, 90, 120, 80, stroke=None, fill=(1, 0, 1))
    with page.transform(1, 0, 0.3, 1, 0, 0), page.rotated(90, 325, 45):
        page.draw_rect(300, 20, 50, 50)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == GRAPHICS_SHA256


def test_sample_content():
    reader = PdfReader(sample())
    text = reader.decode_stream(reader.resolve(reader.pages[0]["Contents"])).decode("latin-1")
    assert "[6 3] 1 d\n1 J\n1 0 0 RG\n10 10 m\n390 10 l\nS" in text
    assert "0 0.5 1 0 k\n240 150 m\n240 172.09139 222.09139 190 200 190 c" in text  # CMYK, a circle as curves
    assert "0.9 g\n" in text and "0.2 G\n" in text  # gray
    assert "1 j\n" in text and "2 j\n" in text and "0 j\n" in text and "2 J\n" in text
    assert "\nf*\n" in text  # even-odd fill of the star
    assert "\nW*\nn\n" in text  # even-odd clip
    assert "/GS1 gs\n" in text
    assert "0.866025 0.5 -0.5 0.866025 101.794919 -79.903811 cm" in text  # 30 degrees about (200, 150)
    assert "0 1 -1 0 370 -280 cm" in text  # 90 degrees, exactly
    assert text.count("q\n") == text.count("Q\n")


def test_opacity_resources():
    reader = PdfReader(sample())
    states = reader.resolve(reader.pages[0]["Resources"]["ExtGState"])
    assert list(states.keys()) == ["GS1"]
    assert states["GS1"]["Type"] == PdfName("ExtGState")
    assert states["GS1"]["CA"].value == states["GS1"]["ca"].value == pytest.approx(0.4)
    # The same opacity twice is one resource.
    doc = Document()
    page = doc.add_page()
    with page.opacity(0.5):
        page.draw_rect(0, 0, 1, 1)
    with page.opacity(0.5):
        page.draw_rect(0, 0, 1, 1)
    with page.opacity(1):
        page.draw_rect(0, 0, 1, 1)
    assert page.ext_gstates == {"GS1": 0.5, "GS2": 1.0}


def test_pypdf_reads_the_sample():
    reader = pypdf.PdfReader(io.BytesIO(sample()))
    assert "Graphics" in reader.pages[0].extract_text()
    assert "/GS1" in reader.pages[0]["/Resources"]["/ExtGState"]


def test_shapes():
    assert Shape().rect(0, 0, 10, 10).empty is False
    # A radius larger than half a side is reduced to it; a rounded rectangle is lines and curves.
    rounded = Shape().rect(0, 0, 10, 4, radius=100)
    assert [op for op, _ in rounded._ops] == [b"m", b"l", b"c", b"l", b"c", b"l", b"c", b"l", b"c", b"h"]
    assert rounded._ops[1][1] == (8.0, 0.0)
    with pytest.raises(ValueError):
        Shape().line_to(1, 1)  # no current point
    with pytest.raises(ValueError):
        Shape().rect(0, 0, 1, 1).line_to(2, 2)  # re leaves no open subpath
    with pytest.raises(ValueError):
        Shape().move_to(float("nan"), 0)
    with pytest.raises(ValueError):
        Shape().polygon([(0, 0)])
    with pytest.raises(ValueError):
        Shape().circle(0, 0, -1)


def test_bad_arguments():
    page = Document().add_page()
    for color in [(1, 0), (0, 0, 2), -0.1, (0, 0, 0, 0, 0)]:
        with pytest.raises(ValueError):
            page.draw_circle(10, 10, 5, fill=color)
    with pytest.raises(ValueError):
        page.draw_line(0, 0, 1, 1, dash=[0, 0])
    with pytest.raises(ValueError):
        page.draw_line(0, 0, 1, 1, dash=[-1])
    with pytest.raises(ValueError):
        page.draw_line(0, 0, 1, 1, cap="flat")
    with pytest.raises(ValueError):
        page.draw_rect(0, 0, 1, 1, join="sharp")
    with pytest.raises(ValueError):
        page.draw_shape(Shape())
    with pytest.raises(ValueError):
        page.opacity(1.5)
    with pytest.raises(ValueError):
        page.transform(1, 2, 2, 4, 0, 0)  # not invertible
    with pytest.raises(ValueError):
        page.rotated(float("inf"))
    with pytest.raises(ValueError):
        page.clip(Shape())


def test_scopes_close_in_order():
    doc = Document()
    page = doc.add_page()
    outer = page.opacity(0.5)
    inner = page.rotated(10)
    with pytest.raises(ValueError):
        outer.close()
    inner.close()
    inner.close()  # closing twice does nothing
    with pytest.raises(ValueError, match="still open on a page"):
        doc.to_bytes()
    outer.close()
    doc.to_bytes()


def test_pdfa_does_not_allow_cmyk():
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document()
    doc.pdfa = "2B"
    page = doc.add_page()
    page.draw_text("Hello", 10, 10, font=font, color=(0.5,))  # gray is fine
    with page.opacity(0.5):
        page.draw_circle(50, 50, 10, fill=(1, 0, 0))
    doc.to_bytes()
    page.draw_rect(0, 0, 10, 10, stroke=(0, 0, 0, 1))
    with pytest.raises(ValueError, match="CMYK"):
        doc.to_bytes()


def test_editor_draws_with_opacity():
    doc = Document()
    doc.add_page().draw_text("Hello", 72, 720)
    editor = Editor(PdfReader(doc.to_bytes()))
    page = editor.page(0)
    with page.opacity(0.25), page.rotated(45, 300, 400):
        page.draw_text("DRAFT", 200, 400, size=80, color=(1, 0, 0))
    page.under.draw_circle(100, 100, 50, stroke=None, fill=0.9)
    reader = PdfReader(editor.to_bytes())
    xobjects = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["XObject"])
    over = reader.resolve(xobjects["Over1"])
    states = reader.resolve(over.dictionary["Resources"])["ExtGState"]
    assert states["GS1"]["ca"].value == pytest.approx(0.25)
    assert "DRAFT" in reader.extract_text(0)
