import hashlib
import io
import time
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, PdfName, PdfReader, PdfStream, PdfWriter

DATA = Path(__file__).resolve().parents[2] / "testdata"


def sample():
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    p = doc.add_page()
    p.draw_text("Some text to mark up", 72, 700, size=14)
    p.add_note(400, 700, "A note", author="Ann", open=True)
    p.add_highlight(72, 696, 140, 16)
    p.add_underline(72, 676, 140, 16)
    p.add_strikeout(72, 656, 140, 16, contents="gone")
    p.add_squiggly(72, 636, 140, 16)
    p.add_square(72, 500, 100, 60, fill=(0.9, 0.9, 1), opacity=0.5)
    p.add_circle(200, 500, 100, 60, color=None, fill=(0, 1, 0))
    p.add_line(72, 450, 300, 420, color=(0, 0, 1), line_width=2)
    p.add_ink([[(72, 380), (100, 400), (130, 370)], [(140, 380)]])
    p.add_free_text(72, 250, 200, 80, "Free text that wraps across a few lines of the box.", border=(0, 0, 0),
                    align="center")
    p.add_stamp(350, 250, 150, 50, "APPROVED")
    p.add_link(72, 100, 100, 20, "https://example.com")
    return doc


SAMPLE_SHA256 = "393e13083cf712830682b1c6ced8e0b8e4bffa31d2c9d62f2cc4c4880cf2fd90"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_read_back():
    reader = PdfReader(sample().to_bytes())
    found = [(a.subtype, a.rect, a.contents, a.author, a.color, a.uri) for a in reader.annotations(0)]
    assert found == [
        ("Link", (72.0, 100.0, 172.0, 120.0), None, None, None, "https://example.com"),
        ("Text", (400.0, 700.0, 420.0, 718.0), "A note", "Ann", (1.0, 0.9, 0.2), None),
        ("Highlight", (72.0, 696.0, 212.0, 712.0), None, None, (1.0, 1.0, 0.0), None),
        ("Underline", (72.0, 676.0, 212.0, 692.0), None, None, (1.0, 0.0, 0.0), None),
        ("StrikeOut", (72.0, 656.0, 212.0, 672.0), "gone", None, (1.0, 0.0, 0.0), None),
        ("Squiggly", (72.0, 636.0, 212.0, 652.0), None, None, (1.0, 0.0, 0.0), None),
        ("Square", (72.0, 500.0, 172.0, 560.0), None, None, (1.0, 0.0, 0.0), None),
        ("Circle", (200.0, 500.0, 300.0, 560.0), None, None, None, None),
        ("Line", (70.0, 418.0, 302.0, 452.0), None, None, (0.0, 0.0, 1.0), None),
        ("Ink", (70.0, 368.0, 142.0, 402.0), None, None, (1.0, 0.0, 0.0), None),
        ("FreeText", (72.0, 250.0, 272.0, 330.0), "Free text that wraps across a few lines of the box.", None,
         None, None),
        ("Stamp", (350.0, 250.0, 500.0, 300.0), "APPROVED", None, (0.8, 0.0, 0.0), None),
    ]
    note, highlight = reader.annotations(0)[1:3]
    assert note.dictionary["Name"] == PdfName("Note") and note.dictionary["Open"].value is True
    assert [v.value for v in highlight.dictionary["QuadPoints"]] == [72, 712, 212, 712, 72, 696, 212, 696]
    # Every annotation prints and has an appearance; annotations are not page text.
    for annotation in reader.annotations(0)[1:]:
        assert annotation.dictionary["F"].value == 4
        assert isinstance(reader.resolve(annotation.dictionary["AP"]["N"]), PdfStream)
    assert reader.extract_text(0) == "Some text to mark up"


def test_pypdf_reads_them():
    pdf = pypdf.PdfReader(io.BytesIO(sample().to_bytes()), strict=True)
    annots = [a.get_object() for a in pdf.pages[0]["/Annots"]]
    assert [a["/Subtype"] for a in annots] == ["/Link", "/Text", "/Highlight", "/Underline", "/StrikeOut",
                                               "/Squiggly", "/Square", "/Circle", "/Line", "/Ink", "/FreeText",
                                               "/Stamp"]
    assert annots[10]["/DA"] == "/F1 12 Tf 0 0 0 rg" and annots[10]["/Q"] == 1
    assert annots[9]["/InkList"] == [[72, 380, 100, 400, 130, 370], [140, 380]]
    # The stamp's appearance shows its text, in the font it names.
    appearance = annots[11]["/AP"]["/N"]
    assert appearance["/Resources"]["/Font"]["/F1"]["/BaseFont"] == "/Helvetica-Bold"
    assert b"(APPROVED) Tj" in appearance.get_data()


def test_appearance_details():
    reader = PdfReader(sample().to_bytes())
    annotations = reader.annotations(0)
    square = reader.resolve(annotations[6].dictionary["AP"]["N"])
    gs = square.dictionary["Resources"]["ExtGState"]["GS1"]
    assert gs["CA"].value == 0.5 and gs["ca"].value == 0.5
    highlight = reader.resolve(annotations[2].dictionary["AP"]["N"])
    assert highlight.dictionary["Resources"]["ExtGState"]["GS1"]["BM"] == PdfName("Multiply")
    circle = reader.resolve(annotations[7].dictionary["AP"]["N"])
    assert circle.data.count(b" c\n") == 4 and circle.data.rstrip().endswith(b"f")


def test_editor():
    source = Document()
    page = source.add_page()
    page.draw_text("Old", 72, 700)
    page.add_link(72, 100, 100, 20, "https://example.com/old")
    original = source.to_bytes()
    editor = Editor(PdfReader(original))
    editor.page(0).add_highlight(72, 696, 30, 16, contents="check")
    editor.page(0).under.add_note(300, 700, "Under forwards to the page")
    data = editor.to_bytes(incremental=True)
    assert data.startswith(original)
    annotations = PdfReader(data).annotations(0)
    assert [a.subtype for a in annotations] == ["Link", "Highlight", "Text"]
    assert annotations[0].uri == "https://example.com/old" and annotations[1].contents == "check"


def test_checks():
    page = Document().add_page()
    with pytest.raises(ValueError, match="icon"):
        page.add_note(0, 0, "x", icon="Smiley")
    with pytest.raises(ValueError, match="positive"):
        page.add_highlight(0, 0, 0, 10)
    with pytest.raises(ValueError, match="color"):
        page.add_underline(0, 0, 10, 10, color=(2, 0, 0))
    with pytest.raises(ValueError, match="opacity"):
        page.add_square(0, 0, 10, 10, opacity=1.5)
    with pytest.raises(ValueError, match="needs a color"):
        page.add_square(0, 0, 10, 10, color=None)
    with pytest.raises(ValueError, match="stroke"):
        page.add_ink([])
    with pytest.raises(ValueError, match="finite"):
        page.add_line(0, 0, float("nan"), 1)
    with pytest.raises(ValueError, match="cannot show"):
        page.add_free_text(0, 0, 100, 100, "中文")
    with pytest.raises(ValueError, match="too small"):
        page.add_stamp(0, 0, 5, 20, "APPROVED")
    assert page.annotations == []


def test_reading_damaged_annotations():
    writer = PdfWriter()
    pages = writer.reserve()
    good = writer.add({"Type": PdfName("Annot"), "Subtype": PdfName("Text"), "Rect": [10, 20, 0, 5]})
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100],
                       "Annots": [good, 42, {"Subtype": 7, "Rect": [1, 2, 3], "C": [1, 2], "Contents": 5},
                                  {"A": {"S": PdfName("URI"), "URI": 9}}]})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    reader = PdfReader(writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages})))
    found = [(a.subtype, a.rect, a.contents, a.color, a.uri) for a in reader.annotations(0)]
    assert found == [("Text", (0.0, 5.0, 10.0, 20.0), None, None, None),
                     ("", None, None, None, None), ("", None, None, None, None)]


def test_many_annotations_are_quick():
    doc = Document()
    page = doc.add_page()
    start = time.perf_counter()
    for i in range(5000):
        page.add_highlight(10 + i % 50, 10 + i % 700, 20, 10)
    reader = PdfReader(doc.to_bytes())
    assert len(reader.annotations(0)) == 5000
    assert time.perf_counter() - start < 10
