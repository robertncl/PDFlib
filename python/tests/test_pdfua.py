import hashlib
import io
import xml.etree.ElementTree as ET
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Image, Permission, Table, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites: PDF/UA-1 alone, and with PDF/A-2u.
PDFUA_SHA256 = "e533c1019da73f5c1161df8141e205ec8ffbe4154c19a355f73b6a916595ebc0"
PDFUA_PDFA_SHA256 = "9cdc977c99f94bf3dbd089b999627910c495905e1f334d64e3e84e975dfa2d90"

HTML = ('<h1>Hello</h1><h2>Hello world</h2><p>Hello <a href="https://example.com/r">world</a> '
        '<a href="#x">Hello</a><img src="gray.jpg" alt=""><img src="gray.jpg" alt="Hello"></p>'
        '<table><tr><th>Hello</th></tr><tr><td>world</td></tr></table><p id="x">Hello</p>')


def sample(level: str | None = None) -> bytes:
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document()
    doc.pdfua = True
    doc.pdfa = level
    doc.language = "en"
    doc.info.title = "Hello & world"
    page = doc.add_page()
    with page.mark("H1"):
        page.draw_text("Hello, world!", 72, 760, font=font, size=24)
    page.draw_text_box("Hello world", 72, 720, 300, font=font)
    with page.mark("Figure", alt="A photo"):
        page.draw_image(Image.open(DATA / "rgb.jpg"), 300, 600, width=100)
    page.add_link(72, 560, 100, 20, "https://example.com")
    page.add_page_link(72, 530, 100, 20, page, contents="The first page")
    page.add_note(72, 500, "Hello")
    for y in (480, 460):
        with page.mark("Note"):
            page.draw_text("Hello", 72, y, font=font)
    table = Table([1, 1], font=font, header_font=font)
    table.add_header_row(["Hello", "world"])
    table.add_row(["Hello", "world"])
    page.draw_table(table, 72, 440, 300)
    doc.add_html(HTML, font="T", fonts={"T": font}, base_dir=str(DATA))
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == PDFUA_SHA256
    assert hashlib.sha256(sample("2u")).hexdigest() == PDFUA_PDFA_SHA256


@pytest.mark.parametrize("level", [None, "2u"])
def test_what_is_written(level):
    pdf = pypdf.PdfReader(io.BytesIO(sample(level)), strict=True)
    root = pdf.trailer["/Root"]
    assert root["/MarkInfo"]["/Marked"] is not None and root["/Lang"] == "en"
    assert bool(root["/ViewerPreferences"]["/DisplayDocTitle"])
    assert ("/OutputIntents" in root) == (level is not None)
    rdf = "{http://www.w3.org/1999/02/22-rdf-syntax-ns#}"
    xmp = ET.fromstring(root["/Metadata"].get_data())
    described = xmp.findall(f".//{rdf}Description")
    assert [d.findtext("{http://www.aiim.org/pdfua/ns/id/}part") for d in described][0] == "1"
    assert described[0].findtext("{http://www.aiim.org/pdfa/ns/id/}part") == ("2" if level else None)
    assert len(described) == (2 if level else 1)  # PDF/A asks for the schema to be described
    if level:
        assert xmp.findtext(".//{http://www.aiim.org/pdfa/ns/schema#}prefix") == "pdfuaid"
    names = root["/StructTreeRoot"]["/IDTree"]["/Names"]
    assert [bytes(n.original_bytes) for n in names[::2]] == [b"note-00000001", b"note-00000002"]
    assert all(e.get_object()["/S"] == "/Note" and e.get_object()["/ID"] == n for n, e in zip(names[::2], names[1::2]))
    for page in pdf.pages:
        assert page["/Tabs"] == "/S"
        for annotation in page["/Annots"]:
            assert annotation["/Contents"] and "/StructParent" in annotation
    first = [a.get_object()["/Contents"] for a in pdf.pages[0]["/Annots"]]
    assert first == ["https://example.com", "The first page", "Hello"]
    # the image with alt="" is an artifact, the other a figure
    content = pdf.pages[1].get_contents().get_data()
    assert content.count(b"/Figure <<") == 1


def ready() -> tuple[Document, TrueTypeFont]:
    doc = Document()
    doc.pdfua = True
    doc.language = "en"
    doc.info.title = "Hello"
    return doc, TrueTypeFont.open(DATA / "font.ttf")


def refused(change, match: str) -> None:
    doc, font = ready()
    page = doc.add_page()
    change(doc, page, font)
    with pytest.raises(ValueError, match=match):
        doc.to_bytes()


def mark(page, tag, font):
    with page.mark(tag):
        page.draw_text("Hello", 72, 700, font=font)


def test_what_is_refused():
    refused(lambda d, p, f: setattr(d.info, "title", " "), "title")
    refused(lambda d, p, f: setattr(d, "language", None), "language")
    refused(lambda d, p, f: p.draw_text("Hello", 72, 700), "TrueTypeFont instead of Helvetica")
    refused(lambda d, p, f: p.draw_image(Image.open(DATA / "rgb.jpg"), 1, 1), "alternate text for each Figure")
    refused(lambda d, p, f: p.add_page_link(1, 1, 9, 9, p), "each link; one on page 1")
    refused(lambda d, p, f: p.add_highlight(1, 1, 9, 9), "each annotation; one on page 1")
    refused(lambda d, p, f: p.add_text_field("a", 1, 1, 99, 20), "form fields")
    refused(lambda d, p, f: p.add_free_text(1, 1, 99, 20, "a"), "free text")
    refused(lambda d, p, f: d.encrypt("u", "o", Permission.PRINT), "accessibility")
    refused(lambda d, p, f: d.add_layer("L", printable=False), "printing")
    refused(lambda d, p, f: mark(p, "H2", f), "H2 comes first")
    refused(lambda d, p, f: (mark(p, "H1", f), mark(p, "H3", f)), "H3 comes after H1")
    refused(lambda d, p, f: (mark(p, "H1", f), mark(p, "H", f)), "all H or all")
    refused(lambda d, p, f: mark(p, "TD", f), "a TD element must be in a TR")
    doc = Document(version="2.0")
    doc.pdfua = True
    doc.add_page()
    with pytest.raises(ValueError, match="PDF 1.7"):
        doc.to_bytes()
    doc = Document()
    doc.add_page()
    with pytest.raises(ValueError, match="before adding pages"):
        doc.pdfua = True


def test_what_is_allowed():
    doc, font = ready()
    page = doc.add_page()
    for tag in ("H1", "H2", "H3", "H2", "H1"):
        mark(page, tag, font)
    with page.mark("Artifact"):
        page.draw_image(Image.open(DATA / "rgb.jpg"), 1, 1)
    doc.encrypt("u", "o", Permission.EXTRACT_FOR_ACCESSIBILITY)
    assert doc.to_bytes()
    # a document that is not PDF/UA is not checked, nor changed
    plain = Document()
    plain.tagged = True
    plain.add_page().draw_text("Hello", 72, 700)
    assert b"DisplayDocTitle" not in plain.to_bytes()
