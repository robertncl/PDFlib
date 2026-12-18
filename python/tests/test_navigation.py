import hashlib
import io
from pathlib import Path
from datetime import datetime, timedelta, timezone

import pypdf
import pytest

from pdflib import (
    Attachment,
    Document,
    Editor,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfReader,
    PdfReference,
    PdfStream,
    PdfString,
    PdfWriter,
    TrueTypeFont,
    ViewerPreferences,
)
from pdflib.navigation import format_label

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


def sample() -> Document:
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    for i in range(8):
        doc.add_page(200, 200).draw_text(f"Page {i + 1}", 20, 100)
    doc.pages[0].rotation = 90
    doc.pages[1].crop_box = (10, 10, 180, 180)
    doc.pages[1].bleed_box = (5, 5, 190, 190)
    doc.pages[1].trim_box = (20, 20, 160, 160)
    doc.pages[1].art_box = (30, 30, 140, 140.5)
    doc.add_page_label(0, "roman")
    doc.add_page_label(3, "decimal", prefix="A-")
    doc.add_page_label(5, None, prefix="Cover")
    doc.add_page_label(6, "LETTERS", start=26)
    doc.page_layout = "TwoColumnLeft"
    doc.page_mode = "UseAttachments"
    doc.viewer_preferences = ViewerPreferences(hide_toolbar=True, display_doc_title=True, direction="R2L",
                                               print_scaling="None", duplex="DuplexFlipLongEdge")
    doc.attach_file("totals.csv", b"item,total\nA,1\n", mime_type="text/csv", description="Totals",
                    relationship="Data", modified=datetime(2026, 12, 17, 9, 30, tzinfo=timezone.utc))
    doc.attach_file("Árvíztűrő.txt", b"notes")
    return doc


SAMPLE_SHA256 = "2e1dae760ed35963cf34bfcbf914d19cf0110636629479b7673b3dd42df93b9e"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_read_back():
    reader = PdfReader(sample().to_bytes())
    assert reader.page_labels() == ["i", "ii", "iii", "A-1", "A-2", "Cover", "Z", "AA"]
    assert reader.attachments() == [
        Attachment("totals.csv", b"item,total\nA,1\n", "text/csv", "Totals", "Data"),
        Attachment("Árvíztűrő.txt", b"notes", "application/octet-stream", None, None),
    ]
    catalog = reader.catalog
    assert catalog["PageLayout"] == PdfName("TwoColumnLeft") and catalog["PageMode"] == PdfName("UseAttachments")
    assert reader.resolve(catalog["ViewerPreferences"]) == PdfDictionary({
        "HideToolbar": True, "DisplayDocTitle": True, "Direction": PdfName("R2L"),
        "PrintScaling": PdfName("None"), "Duplex": PdfName("DuplexFlipLongEdge")})
    page = reader.pages[1]
    assert page["CropBox"] == PdfArray([10, 10, 190, 190])
    assert page["ArtBox"] == PdfArray([30, 30, 170, 170.5])
    assert reader.pages[0]["Rotate"].value == 90 and "Rotate" not in page


def test_pypdf_agrees():
    reader = pypdf.PdfReader(io.BytesIO(sample().to_bytes()), strict=True)
    assert reader.page_labels == ["i", "ii", "iii", "A-1", "A-2", "Cover", "Z", "AA"]
    assert reader.attachments == {"totals.csv": [b"item,total\nA,1\n"], "Árvíztűrő.txt": [b"notes"]}
    assert reader.page_layout == "/TwoColumnLeft" and reader.page_mode == "/UseAttachments"
    assert reader.pages[0].rotation == 90
    assert [float(v) for v in reader.pages[1].trimbox] == [20, 20, 180, 180]


@pytest.mark.parametrize("style, number, label", [
    ("roman", 4, "iv"), ("roman", 1994, "mcmxciv"), ("ROMAN", 9, "IX"), ("roman", 5000, "5000"),
    ("letters", 1, "a"), ("letters", 26, "z"), ("letters", 27, "aa"), ("LETTERS", 53, "AAA"),
    ("letters", 2601, "2601"), ("decimal", 7, "7"), (None, 3, ""),
])
def test_label_formats(style, number, label):
    assert format_label(style, "", number) == label


def test_no_labels_means_page_numbers():
    doc = Document()
    doc.add_page()
    doc.add_page()
    assert PdfReader(doc.to_bytes()).page_labels() == ["1", "2"]
    doc.add_page_label(1, "roman", start=3)
    assert PdfReader(doc.to_bytes()).page_labels() == ["1", "iii"]


def test_bad_values():
    doc = Document()
    page = doc.add_page()
    with pytest.raises(ValueError):
        page.rotation = 45
    with pytest.raises(ValueError):
        page.crop_box = (0, 0, 0, 10)
    with pytest.raises(ValueError):
        page.trim_box = (0, 0, float("nan"), 10)
    page.crop_box = (0, 0, 10, 10)
    page.crop_box = None
    assert page.crop_box is None
    with pytest.raises(ValueError):
        doc.add_page_label(0, "greek")
    with pytest.raises(ValueError):
        doc.add_page_label(0, start=0)
    with pytest.raises(ValueError):
        doc.add_page_label(-1)
    with pytest.raises(ValueError):
        ViewerPreferences(direction="up").to_dictionary()
    doc.attach_file("a", b"")
    with pytest.raises(ValueError):
        doc.attach_file("a", b"x")
    with pytest.raises(ValueError):
        doc.attach_file("b", b"", mime_type="text")
    with pytest.raises(ValueError):
        doc.attach_file("b", b"", relationship="Friend")
    doc.add_page_label(3)
    with pytest.raises(ValueError):
        doc.to_bytes()  # the label starts past the last page
    doc = Document()
    doc.add_page()
    doc.page_layout = "Spread"
    with pytest.raises(ValueError):
        doc.to_bytes()


def test_pdfa_attachments():
    font = TrueTypeFont.open(TESTDATA / "font.ttf")

    def make(level, modified):
        doc = Document()
        doc.pdfa = level
        doc.add_page().draw_text("Hello", 10, 10, font=font)
        doc.attach_file("data.xml", b"<a/>", mime_type="text/xml", modified=modified)
        return doc

    with pytest.raises(ValueError):
        make("2B", datetime(2026, 1, 1, tzinfo=timezone.utc)).to_bytes()  # PDF/A-2 allows only PDF/A files
    with pytest.raises(ValueError):
        make("3B", None).to_bytes()
    when = datetime(2026, 1, 1, 12, tzinfo=timezone(timedelta(hours=1)))
    reader = PdfReader(make("3B", when).to_bytes())
    af = reader.resolve(reader.catalog["AF"])
    spec = reader.resolve(af[0])
    assert spec["AFRelationship"] == PdfName("Unspecified")
    stream = reader.resolve(reader.resolve(spec["EF"])["F"])
    params = reader.resolve(stream.dictionary["Params"])
    assert params["ModDate"] == PdfString(b"D:20260101120000+01'00'") and params["Size"].value == 4


def _with_catalog(entries):
    writer = PdfWriter()
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 10, 10]})
    second = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 10, 10]})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page, second], "Count": 2})
    catalog = {"Type": PdfName("Catalog"), "Pages": pages}
    catalog.update(entries(writer))
    return PdfReader(writer.to_bytes(writer.add(catalog)))


def test_hostile_trees():
    def labels(writer):
        # A loop in the number tree, keys out of range and out of order, and a huge first number.
        node = writer.reserve()
        writer.set(node, {"Kids": [node, node], "Nums": [1, {"S": PdfName("a"), "St": 2_000_000_000},
                                                         -1, {"S": PdfName("R")}, 99, {"S": PdfName("R")},
                                                         0, {"P": PdfString(b"x")}]})
        return {"PageLabels": node}

    assert _with_catalog(labels).page_labels() == ["x", "2000000000"]

    def files(writer):
        node = writer.reserve()
        good = writer.add(PdfStream(b"data", {"Type": PdfName("EmbeddedFile")}))
        writer.set(node, {"Kids": [node], "Names": [
            PdfString(b"a"), {"EF": {"F": good}, "F": PdfString(b"a.bin")},
            PdfString(b"b"), {"EF": {"F": PdfReference(999)}},  # no such stream
            PdfString(b"c"), PdfInteger(5),  # not a file specification
            PdfString(b"d")]})  # no value
        return {"Names": {"EmbeddedFiles": node}}

    assert _with_catalog(files).attachments() == [Attachment("a.bin", b"data")]



def test_editor_sets_boxes_and_rotation():
    doc = Document()
    doc.add_page(200, 200)
    editor = Editor(PdfReader(doc.to_bytes()))
    page = editor.page(0)
    page.crop_box = (10, 20, 100, 50)
    page.rotation = 270
    for incremental in (False, True):
        reader = PdfReader(editor.to_bytes(incremental))
        assert reader.pages[0]["CropBox"] == PdfArray([10, 20, 110, 70])
        assert reader.pages[0]["Rotate"].value == 270


def test_shared_values_are_not_multiplied():
    # One long prefix for every page, and one large stream shared by many file
    # specifications: neither may cost memory once per page or per name.
    def labels(writer):
        return {"PageLabels": {"Nums": [0, {"S": PdfName("D"), "P": PdfString(b"p" * 100_000)}]}}

    assert _with_catalog(labels).page_labels() == ["p" * 256 + "1", "p" * 256 + "2"]

    def files(writer):
        data = writer.add(PdfStream(b"x" * 1000, {"Type": PdfName("EmbeddedFile")}))
        name = writer.add(PdfString(b"shared name"))
        spec = writer.add({"Type": PdfName("Filespec"), "F": name, "EF": {"F": data}})
        names = []
        for i in range(50):
            names += [PdfString(b"f%02d" % i), spec]
        return {"Names": {"EmbeddedFiles": {"Names": names}}}

    found = _with_catalog(files).attachments()
    assert len(found) == 50 and found[0].data == b"x" * 1000
    assert all(a.data is found[0].data and a.name is found[0].name for a in found)


def test_long_prefix_is_cut_by_code_points():
    # 255 letters, then a character outside the BMP: the cut keeps it whole.
    text = "p" * 255 + "\U0001F600" + "q" * 10

    def labels(writer):
        return {"PageLabels": {"Nums": [0, {"P": PdfString.text(text)}]}}

    assert _with_catalog(labels).page_labels()[0] == "p" * 255 + "\U0001F600"
