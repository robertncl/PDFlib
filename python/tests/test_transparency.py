import hashlib
import io

import pypdf
import pytest

from pdflib import Document, Editor, LinearGradient, PdfReader, RadialGradient, Shape
from pdflib.graphics import area_in


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    page = doc.add_page(300, 300)
    page.draw_shape(Shape().rect(20, 150, 160, 120), stroke=None, fill=(1, 0, 0))
    with page.blend("multiply"):
        page.draw_shape(Shape().circle(180, 210, 60), stroke=None, fill=(0, 0, 1))
    with page.blend("multiply"):  # the same resource again
        page.draw_shape(Shape().rect(250, 250, 20, 20), stroke=None, fill=(0, 1, 0))
    fade = LinearGradient(20, 0, 280, 0, [(0, 1), (1, 0)])
    with page.soft_mask(fade):
        page.draw_shape(Shape().rect(20, 20, 260, 100), stroke=None, fill=(0, 0.6, 0))
    with page.rotated(30, 150, 150), page.opacity(0.8), page.blend("screen"):
        glow = RadialGradient(150, 150, 0, 150, 150, 60, [(0, 1), (0.7, 0.5), (1, 0)])
        with page.soft_mask(glow):
            page.draw_text("Glow", 120, 145, size=24)
    second = doc.add_page(200, 100)
    second.draw_shape(Shape().rect(0, 0, 200, 100), stroke=None, fill=(1, 1, 0))
    with second.blend("difference"), second.soft_mask(fade):
        second.draw_shape(Shape().rect(0, 0, 200, 100), stroke=None, fill=1)
    return doc


SAMPLE_SHA256 = "d06b1e27ceb97951b3d44de3d842a87a77243094fa5d91a0812019f04462d4ac"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_resources():
    reader = PdfReader(sample().to_bytes())
    page = reader.pages[0]
    states = reader.resolve(reader.resolve(page["Resources"])["ExtGState"])
    assert list(states.keys()) == ["GS1", "BM1", "BM2", "SM1", "SM2"]
    assert states["BM1"]["BM"].value == "Multiply" and states["BM2"]["BM"].value == "Screen"
    mask = states["SM1"]["SMask"]
    assert mask["S"].value == "Luminosity"
    group = reader.resolve(mask["G"])
    assert group.dictionary["Group"]["CS"].value == "DeviceGray"
    assert [float(v.value) for v in group.dictionary["BBox"]] == [0, 0, 300, 300]
    assert group.dictionary["Resources"]["Shading"]["Sh1"]["ShadingType"].value == 2
    assert reader.decode_stream(group) == b"/Sh1 sh\n"
    # The second mask is set inside a rotation: its box covers the page in the rotated coordinates.
    rotated = [float(v.value) for v in reader.resolve(states["SM2"]["SMask"]["G"]).dictionary["BBox"]]
    assert rotated[0] < 0 and rotated[2] > 300 and rotated[1] < 0 and rotated[3] > 300
    content = reader.decode_stream(reader.resolve(page["Contents"]))
    assert content.count(b"/BM1 gs") == 2 and b"/SM2 gs" in content
    second = reader.resolve(reader.resolve(reader.pages[1]["Resources"])["ExtGState"])
    assert list(second.keys()) == ["BM1", "SM1"]
    assert "Glow" in reader.extract_text(0)
    assert len(pypdf.PdfReader(io.BytesIO(sample().to_bytes())).pages) == 2


def test_area_in():
    # A rotation by 90 degrees about the origin: the page's (0, 0)-(300, 200) is (0, -300)-(200, 0).
    assert area_in((0.0, 1.0, -1.0, 0.0, 0.0, 0.0), (0, 0, 300, 200)) == (0, -300, 200, 0)
    assert area_in((2.0, 0.0, 0.0, 2.0, 10.0, 20.0), (0, 0, 100, 100)) == (-5, -10, 45, 40)


def test_checks():
    page = Document().add_page()
    with pytest.raises(ValueError, match="unknown blend mode"):
        page.blend("Multiply")
    with pytest.raises(ValueError, match="gray"):
        page.soft_mask(LinearGradient(0, 0, 1, 0, [(0, (1, 0, 0)), (1, (0, 0, 1))]))
    with pytest.raises(TypeError):
        page.soft_mask(0.5)
    scope = page.blend("screen")
    inner = page.soft_mask(LinearGradient(0, 0, 1, 0, [(0, 0), (1, 1)]))
    with pytest.raises(ValueError, match="close the graphics scopes"):
        scope.close()
    inner.close()
    scope.close()
    assert page.content.data.count(b"q") == page.content.data.count(b"Q") == 2


def test_pdfa_allows_transparency():
    doc = Document()
    doc.pdfa = "2b"
    page = doc.add_page()
    with page.blend("multiply"), page.soft_mask(LinearGradient(0, 0, 100, 0, [(0, 0), (1, 1)])):
        page.draw_shape(Shape().rect(0, 0, 100, 100), stroke=None, fill=(1, 0, 0))
    PdfReader(doc.to_bytes())


def test_editor_pages():
    doc = Document()
    doc.add_page(200, 200)
    for incremental in (False, True):
        editor = Editor(PdfReader(doc.to_bytes()))
        page = editor.page(0)
        fade = LinearGradient(0, 0, 200, 0, [(0, 0), (1, 1)])
        with page.soft_mask(fade), page.blend("darken"):
            page.draw_shape(Shape().rect(0, 0, 200, 200), stroke=None, fill=(0, 0, 1))
        with page.under.soft_mask(fade):
            page.under.draw_text("Under", 10, 10)
        reader = PdfReader(editor.to_bytes(incremental=incremental))
        xobjects = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["XObject"])
        forms = [reader.resolve(ref) for ref in xobjects.values()]
        masks = [reader.resolve(form.dictionary["Resources"]["ExtGState"]["SM1"]["SMask"]["G"])
                 for form in forms if "ExtGState" in form.dictionary["Resources"]]
        assert len(masks) == 2
        assert [float(v.value) for v in masks[0].dictionary["BBox"]] == [0, 0, 200, 200]
        assert reader.extract_text(0) == "Under"
