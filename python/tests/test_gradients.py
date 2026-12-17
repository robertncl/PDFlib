import hashlib
import io

import pypdf
import pytest

from pdflib import Document, Editor, LinearGradient, PdfName, PdfReader, RadialGradient, Shape

RAINBOW = [(0, (1, 0, 0)), (0.5, (0, 1, 0)), (1, (0, 0, 1))]


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    page = doc.add_page(200, 200)
    rainbow = LinearGradient(0, 0, 200, 0, RAINBOW)
    page.fill_gradient(Shape().rect(0, 100, 200, 100), rainbow)
    page.fill_gradient(Shape().circle(100, 50, 40), RadialGradient(100, 50, 0, 100, 50, 40, [(0, 1), (1, 0)],
                                                                    extend=False))
    page.fill_gradient(Shape().rect(10, 10, 30, 30), LinearGradient(10, 10, 40, 40, [(0.25, (0, 0, 0, 1)),
                                                                                     (0.75, (1, 0, 0, 0))]))
    with page.rotated(30, 150, 150):
        page.fill_gradient(Shape().rect(130, 130, 40, 40).rect(140, 140, 20, 20), rainbow, even_odd=True)
    return doc


SAMPLE_SHA256 = "19015311ba6e94e2331fc5ecd20ce686753499add272b68816d3aeb43d4d5512"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_shadings():
    reader = PdfReader(sample().to_bytes())
    shadings = reader.resolve(reader.pages[0]["Resources"])["Shading"]
    assert list(shadings) == ["Sh1", "Sh2", "Sh3"]  # the rainbow is used twice, under one name
    axial, radial, cmyk = (shadings[name] for name in ("Sh1", "Sh2", "Sh3"))
    assert axial["ShadingType"].value == 2 and axial["ColorSpace"] == PdfName("DeviceRGB")
    function = axial["Function"]
    assert function["FunctionType"].value == 3 and [b.value for b in function["Bounds"]] == [0.5]
    assert [[v.value for v in f["C0"]] for f in function["Functions"]] == [[1, 0, 0], [0, 1, 0]]
    assert radial["ShadingType"].value == 3 and [v.value for v in radial["Coords"]] == [100, 50, 0, 100, 50, 40]
    assert [v.value for v in radial["Extend"]] == [False, False] and radial["Function"]["FunctionType"].value == 2
    # Stops that do not reach the ends are padded with their colors.
    assert cmyk["ColorSpace"] == PdfName("DeviceCMYK")
    assert [b.value for b in cmyk["Function"]["Bounds"]] == [0.25, 0.75]
    content = reader.decode_stream(reader.resolve(reader.pages[0]["Contents"]))
    assert content.count(b" sh\n") == 4 and b"W*\nn\n/Sh1 sh" in content


def test_pypdf_reads_it():
    reader = pypdf.PdfReader(io.BytesIO(sample().to_bytes()), strict=True)
    assert set(reader.pages[0]["/Resources"]["/Shading"]) == {"/Sh1", "/Sh2", "/Sh3"}


def test_bad_gradients():
    with pytest.raises(ValueError):
        LinearGradient(0, 0, 1, 1, [(0, 1)])  # one stop
    with pytest.raises(ValueError):
        LinearGradient(0, 0, 1, 1, [(0, 1), (0, 0)])  # offsets not increasing
    with pytest.raises(ValueError):
        LinearGradient(0, 0, 1, 1, [(0, 1), (1.5, 0)])
    with pytest.raises(ValueError):
        LinearGradient(0, 0, 1, 1, [(0, 1), (1, (1, 0, 0))])  # gray and RGB
    with pytest.raises(ValueError):
        LinearGradient(5, 5, 5, 5, RAINBOW)
    with pytest.raises(ValueError):
        LinearGradient(0, 0, float("inf"), 0, RAINBOW)
    with pytest.raises(ValueError):
        RadialGradient(0, 0, 0, 0, 0, 0, RAINBOW)
    with pytest.raises(ValueError):
        RadialGradient(0, 0, -1, 0, 0, 5, RAINBOW)
    page = Document().add_page()
    with pytest.raises(ValueError):
        page.fill_gradient(Shape(), LinearGradient(0, 0, 1, 1, RAINBOW))
    with pytest.raises(TypeError):
        page.fill_gradient(Shape().rect(0, 0, 1, 1), (1, 0, 0))


def test_editor_and_pdfa():
    doc = Document()
    doc.add_page(100, 100)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).fill_gradient(Shape().rect(0, 0, 100, 100), LinearGradient(0, 0, 100, 0, RAINBOW))
    reader = PdfReader(editor.to_bytes())
    forms = reader.resolve(reader.pages[0]["Resources"])["XObject"]
    form = reader.resolve(forms["Over1"])
    assert list(reader.resolve(form.dictionary["Resources"])["Shading"]) == ["Sh1"]
    # A CMYK gradient is a CMYK color, which PDF/A with an sRGB output intent forbids.
    doc = Document()
    doc.pdfa = "2B"
    doc.add_page().fill_gradient(Shape().rect(0, 0, 10, 10), LinearGradient(0, 0, 10, 0, [(0, (0, 0, 0, 1)),
                                                                                         (1, (0, 0, 0, 0))]))
    with pytest.raises(ValueError):
        doc.to_bytes()
