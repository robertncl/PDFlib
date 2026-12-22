import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, PdfReader, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
FORM_SHA256 = "529fa576912c8adf77d9ba5f4242487be4f5eb23113fb23867740fe6909314c4"
FILLED_SHA256 = "1633ea501a41d7844b8dd25e46b12d876f5d06da49bd76f637db2057c30d6401"


def sample() -> bytes:
    """A form that is both PDF/A-2a and PDF/UA-1."""
    font = TrueTypeFont.open(DATA / "font.ttf")
    kerned = TrueTypeFont.open(DATA / "font-kern.ttf")
    doc = Document()
    doc.pdfua = True
    doc.pdfa = "2A"
    doc.language = "en"
    doc.info.title = "Form"
    page = doc.add_page()
    page.add_text_field("name", 72, 700, 200, 20, "Привет 中文", font=font, tooltip="Your name")
    page.add_text_field("notes", 72, 640, 60, 50, "Hello world\nHello", font=font, size=10, multiline=True,
                        align="right", tooltip="Notes")
    page.add_text_field("fixed", 72, 600, 200, 20, "AVAV", font=kerned, size=0, read_only=True, tooltip="Fixed")
    page.add_text_field("secret", 72, 570, 200, 20, font=font, password=True, tooltip="Secret")
    page.add_combo_box("greeting", 72, 540, 100, 18, ["Hello", "Привет"], "Привет", font=font, editable=True,
                       tooltip="Greeting")
    page.add_list_box("word", 72, 480, 100, 40, ["Hello", "world"], "world", font=font, tooltip="Word")
    page.add_checkbox("agree", 72, 450, checked=True, tooltip="I agree")
    page.add_radio_group("size", [("S", 72, 420), ("L", 100, 420)], "L", tooltip="Size")
    page.add_free_text(300, 700, 100, 40, "Hello world\n中文", font, 12, align="center")
    page.add_stamp(300, 640, 100, 30, "Hello", font=font)
    return doc.to_bytes()


def fill(data: bytes) -> bytes:
    editor = Editor(PdfReader(data))
    font = TrueTypeFont.open(DATA / "font.ttf")
    editor.set_field("name", "Hello 中", font)
    editor.set_field("notes", "中文 中文\n!", font)
    editor.set_field("word", "Hello", font)
    editor.set_field("agree", False)
    return editor.to_bytes()


def fonts_of(pdf, ref_dict):
    return {name: f.get_object() for name, f in ref_dict["/Font"].items()}


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == FORM_SHA256
    assert hashlib.sha256(fill(sample())).hexdigest() == FILLED_SHA256


def test_fonts_are_embedded():
    pdf = pypdf.PdfReader(io.BytesIO(sample()), strict=True)
    form = pdf.trailer["/Root"]["/AcroForm"]
    fonts = fonts_of(pdf, form["/DR"])
    assert list(fonts) == ["/Emb", "/Emb2"]
    assert all(f["/Subtype"] == "/Type0" for f in fonts.values())
    fields = {f.get_object()["/T"]: f.get_object() for f in form["/Fields"]}
    assert fields["name"]["/DA"].startswith("/Emb 12 Tf") and fields["fixed"]["/DA"].startswith("/Emb2 0 Tf")
    assert fields["size"]["/TU"] == "Size" and fields["agree"]["/TU"] == "I agree"
    # what a person may type is there too, but not in a font only a read-only field uses
    mapped = fonts["/Emb"]["/ToUnicode"].get_data()
    assert b"<00C4>" in mapped and b"<4E2D>" in mapped  # Ä, and the value's own characters
    # every font of every appearance is embedded
    for annotation in pdf.pages[0]["/Annots"]:
        normal = annotation["/AP"]["/N"]
        for f in fonts_of(pdf, normal.get("/Resources", {"/Font": {}})).values():
            assert f["/Subtype"] == "/Type0"
    assert b"TJ" in fields["fixed"]["/AP"]["/N"].get_data()  # kerned


def test_fill_with_an_embedded_font():
    filled = fill(sample())
    reader = PdfReader(filled)
    values = {f.name: f.value for f in reader.fields()}
    assert values["name"] == "Hello 中" and values["word"] == "Hello" and values["agree"] == "Off"
    pdf = pypdf.PdfReader(io.BytesIO(filled), strict=True)
    form = pdf.trailer["/Root"]["/AcroForm"]
    assert list(form["/DR"]["/Font"]) == ["/Emb", "/Emb2", "/Emb3"]
    fields = {f.get_object()["/T"]: f.get_object() for f in form["/Fields"]}
    assert fields["name"]["/DA"] == "/Emb3 12 Tf 0 0 0 rg"
    assert fields["greeting"]["/DA"].startswith("/Emb ")
    # a form made with a standard font takes characters it lacks once it has a font for them
    doc = Document()
    doc.add_page().add_text_field("a", 72, 700, 100, 20, "x")
    editor = Editor(PdfReader(doc.to_bytes()))
    with pytest.raises(ValueError):
        editor.set_field("a", "中文")
    editor.set_field("a", "中文", TrueTypeFont.open(DATA / "font.ttf"))
    editor.flatten_fields()
    assert "中文" in PdfReader(editor.to_bytes()).extract_text(0)


def test_what_is_refused():
    font = TrueTypeFont.open(DATA / "font.ttf")
    page = Document().add_page()
    with pytest.raises(ValueError):
        page.add_text_field("a", 1, 1, 99, 20, "Q", font=font)  # no glyph
    with pytest.raises(ValueError):
        page.add_free_text(1, 1, 99, 20, "Q", font)
    editor = Editor(PdfReader(sample()))
    with pytest.raises(ValueError, match="takes no font"):
        editor.set_field("agree", True, font)
    with pytest.raises(TypeError):
        editor.set_field("name", "Hello", "Helvetica")
    doc = Document()
    doc.pdfua = True
    doc.language = "en"
    doc.info.title = "Form"
    doc.add_page().add_text_field("a", 1, 1, 99, 20, font=font)
    with pytest.raises(ValueError, match="tooltip"):
        doc.to_bytes()
