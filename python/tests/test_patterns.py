import hashlib
import io

import pypdf
import pytest

from pdflib import Document, Editor, LinearGradient, PdfReader, RadialGradient, Shape, TilingPattern


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    page = doc.add_page(300, 300)
    checks = TilingPattern(20, 20).fill(Shape().rect(0, 0, 10, 10).rect(10, 10, 10, 10), (0, 0, 0.8))
    page.draw_rect(20, 160, 120, 120, stroke=None, fill=checks)
    stripes = TilingPattern(10, 4, 12, 4).stroke(Shape().polygon([(0, 2), (10, 2)], close=False), 0.3, 2)
    page.draw_shape(Shape().circle(220, 220, 60), stroke=(1, 0, 0), fill=stripes, line_width=3)
    rainbow = LinearGradient(20, 0, 280, 0, [(0, (1, 0, 0)), (0.5, (0, 1, 0)), (1, (0, 0, 1))])
    page.draw_rect(20, 20, 260, 40, stroke=rainbow, fill=None, line_width=8)
    page.draw_line(20, 100, 280, 100, 6, rainbow)
    with page.rotated(30, 150, 120):
        page.draw_rect(120, 110, 60, 20, stroke=None, fill=checks)  # the same pattern, turned
        page.draw_shape(Shape().circle(150, 120, 8), stroke=None,
                        fill=RadialGradient(150, 120, 0, 150, 120, 8, [(0, (0, 0, 0, 0)), (1, (0, 0, 0, 1))]))
    second = doc.add_page(100, 100)
    second.draw_rect(0, 0, 100, 100, stroke=None, fill=checks)
    for _ in range(2):  # the same matrix twice is one resource, its zeros however they were reached
        with second.rotated(90, 50, 50), second.rotated(-90, 50, 50), second.rotated(90, 50, 50):
            second.draw_rect(10, 10, 20, 20, stroke=None, fill=checks)
    return doc


SAMPLE_SHA256 = "646460ab8766edf66fb5de85b75b4325bb88eef7dd8f28ae61811ec92e8e8d08"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_resources():
    reader = PdfReader(sample().to_bytes())
    page = reader.pages[0]
    patterns = reader.resolve(reader.resolve(page["Resources"])["Pattern"])
    assert list(patterns.keys()) == ["P1", "P2", "P3", "P4", "P5"]
    tile = reader.resolve(patterns["P1"])
    assert tile.dictionary["PatternType"].value == 1 and tile.dictionary["PaintType"].value == 1
    assert [v.value for v in tile.dictionary["BBox"]] == [0, 0, 20, 20]
    assert "Matrix" not in tile.dictionary
    assert reader.decode_stream(tile) == b"q\n0 0 0.8 rg\n0 0 10 10 re\n10 10 10 10 re\nf\nQ\n"
    stripes = reader.resolve(patterns["P2"])
    assert stripes.dictionary["XStep"].value == 12
    shading = patterns["P3"]  # the rainbow: one resource for the rectangle and the line
    assert shading["PatternType"].value == 2 and shading["Shading"]["ShadingType"].value == 2
    turned = reader.resolve(patterns["P4"])  # the checks again, inside the rotation
    assert [round(v.value, 6) for v in turned.dictionary["Matrix"]] == [0.866025, 0.5, -0.5, 0.866025, 80.096189,
                                                                        -58.923048]
    content = reader.decode_stream(reader.resolve(page["Contents"]))
    assert content.count(b"/Pattern cs\n/P1 scn") == 1 and content.count(b"/Pattern CS\n/P3 SCN") == 2
    second = reader.resolve(reader.resolve(reader.pages[1]["Resources"])["Pattern"])
    assert list(second.keys()) == ["P1", "P2"]  # the checks, and the checks inside the rotations
    assert len(pypdf.PdfReader(io.BytesIO(sample().to_bytes())).pages) == 2


def test_checks():
    with pytest.raises(ValueError, match="above 0"):
        TilingPattern(0, 10)
    with pytest.raises(ValueError, match="above 0"):
        TilingPattern(10, 10, x_step=float("inf"))
    with pytest.raises(ValueError, match="subpath"):
        TilingPattern(10, 10).fill(Shape(), 0)
    with pytest.raises(ValueError):
        TilingPattern(10, 10).fill(Shape().rect(0, 0, 1, 1), (2, 0, 0))
    doc = Document()
    doc.add_page().draw_rect(0, 0, 10, 10, stroke=None, fill=TilingPattern(10, 10))
    with pytest.raises(ValueError, match="something drawn"):
        doc.to_bytes()


def test_pdfa_and_cmyk():
    doc = Document()
    doc.pdfa = "2b"
    cmyk = TilingPattern(10, 10).fill(Shape().rect(0, 0, 5, 5), (0, 0, 0, 1))
    doc.add_page().draw_rect(0, 0, 100, 100, stroke=None, fill=cmyk)
    with pytest.raises(ValueError, match="CMYK"):
        doc.to_bytes()
    doc = Document()
    doc.pdfa = "2b"
    doc.add_page().draw_rect(0, 0, 100, 100, stroke=None, fill=TilingPattern(10, 10).fill(Shape().rect(0, 0, 5, 5), 0))
    PdfReader(doc.to_bytes())


def test_editor_pages():
    doc = Document()
    doc.add_page(200, 200)
    checks = TilingPattern(20, 20).fill(Shape().rect(0, 0, 10, 10), (1, 0, 0))
    for incremental in (False, True):
        editor = Editor(PdfReader(doc.to_bytes()))
        page = editor.page(0)
        page.draw_rect(0, 0, 100, 100, stroke=None, fill=checks)
        page.under.draw_rect(100, 100, 100, 100, stroke=LinearGradient(100, 0, 200, 0, [(0, 0), (1, 1)]))
        reader = PdfReader(editor.to_bytes(incremental=incremental))
        xobjects = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["XObject"])
        kinds = sorted(_kind(reader, reader.resolve(ref)) for ref in xobjects.values())
        assert kinds == [1, 2]


def _kind(reader, form):
    """The type of the first pattern a form uses: 1 tiling (a stream), 2 shading (a dictionary)."""
    pattern = reader.resolve(form.dictionary["Resources"]["Pattern"]["P1"])
    dictionary = pattern.dictionary if hasattr(pattern, "dictionary") else pattern
    return dictionary["PatternType"].value
