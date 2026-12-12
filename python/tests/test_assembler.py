import hashlib
import sys
from io import BytesIO
from pathlib import Path

import pypdf
import pytest

from pdflib import (
    NULL,
    Assembler,
    Document,
    DocumentInfo,
    Image,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfReader,
    PdfReference,
    PdfStream,
    PdfString,
    PdfWriter,
    merge,
    split,
)

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


def lettered(count):
    """A document whose pages say "Page A", "Page B", ... and share one font and one image."""
    doc = Document()
    image = Image.open(TESTDATA / "rgb.png")
    for i in range(count):
        page = doc.add_page(300, 200)
        page.draw_text(f"Page {chr(65 + i)}", 20, 150)
        page.draw_image(image, 20, 20, width=30)
    return PdfReader(doc.to_bytes())


def texts(data):
    reader = pypdf.PdfReader(BytesIO(data), strict=True)
    return [page.extract_text().strip() for page in reader.pages]


def classic():
    return PdfReader.open(TESTDATA / "classic.pdf")


def test_merge():
    data = merge([lettered(2), lettered(3)])
    assert texts(data) == ["Page A", "Page B", "Page A", "Page B", "Page C"]
    reader = PdfReader(data)
    assert not reader.repaired
    # One font and one image per source document, shared by its pages.
    kinds = [reader.get(n) for n in reader.object_numbers]
    images = [o for o in kinds if isinstance(o, PdfStream) and o.dictionary.get("Subtype") == PdfName("Image")]
    fonts = [o for o in kinds if isinstance(o, PdfDictionary) and o.get("Type") == PdfName("Font")]
    assert (len(images), len(fonts)) == (2, 2)


def test_split():
    parts = split(lettered(3))
    assert [texts(p) for p in parts] == [["Page A"], ["Page B"], ["Page C"]]
    assert [texts(p) for p in split(lettered(5), 2)] == [["Page A", "Page B"], ["Page C", "Page D"], ["Page E"]]
    with pytest.raises(ValueError):
        split(lettered(1), 0)


def test_one_page_does_not_pull_in_the_others():
    out = Assembler()
    out.add_pages(lettered(3), [1])
    reader = PdfReader(out.to_bytes())
    # Pages root, page, content, font, image, catalog.
    assert len(reader.object_numbers) == 6
    assert texts(out.to_bytes()) == ["Page B"]


def test_select_reorder_and_repeat():
    out = Assembler()
    source = lettered(3)
    out.add_pages(source, [2, 0, 0])
    assert out.page_count == 3
    assert texts(out.to_bytes()) == ["Page C", "Page A", "Page A"]
    with pytest.raises(IndexError):
        out.add_pages(source, [3])
    with pytest.raises(IndexError):
        out.add_pages(source, [-1])
    with pytest.raises(ValueError):
        Assembler().to_bytes()


def test_inherited_attributes_are_copied():
    out = Assembler()
    out.add_pages(classic())
    pages = PdfReader(out.to_bytes()).pages
    assert pages[0]["MediaBox"] == PdfArray([0, 0, 612, 792])  # from the source page tree
    assert pages[1]["Rotate"].value == 90
    assert pages[1]["MediaBox"][3].value == 300.25  # the page's own
    assert all(isinstance(p["Parent"], PdfReference) for p in pages)


def hand_made(objects, root_number):
    writer = PdfWriter()
    refs = [writer.reserve() for _ in objects]
    for ref, obj in zip(refs, objects):
        writer.set(ref, obj)
    return PdfReader(writer.to_bytes(refs[root_number - 1]))


def r(n):
    return PdfReference(n)


def test_links_between_pages():
    # 1 catalog, 2 pages, 3-5 pages, 6 link to page 5, 7 link to page 4.
    source = hand_made([
        {"Type": PdfName("Catalog"), "Pages": r(2)},
        {"Type": PdfName("Pages"), "Kids": [r(3), r(4), r(5)], "Count": 3, "MediaBox": [0, 0, 100, 100]},
        {"Type": PdfName("Page"), "Parent": r(2), "Annots": [r(6)]},
        {"Type": PdfName("Page"), "Parent": r(2), "Annots": [r(7)]},
        {"Type": PdfName("Page"), "Parent": r(2)},
        {"Type": PdfName("Annot"), "Subtype": PdfName("Link"), "Rect": [0, 0, 1, 1], "P": r(3),
         "Dest": [r(5), PdfName("Fit")]},
        {"Type": PdfName("Annot"), "Subtype": PdfName("Link"), "Rect": [0, 0, 1, 1], "P": r(4),
         "Dest": [r(4), PdfName("Fit")]},
    ], 1)
    out = Assembler()
    out.add_pages(source, [0, 2, 1])
    reader = PdfReader(out.to_bytes())
    refs = reader.page_references
    link0 = reader.resolve(reader.pages[0]["Annots"][0])
    assert link0["Dest"][0] == refs[1]  # source page 3 is now the second page
    assert link0["P"] == refs[0]
    # Only pages 1 and 2: the link to the left-out page becomes null.
    out = Assembler()
    out.add_pages(source, [0, 1])
    reader = PdfReader(out.to_bytes())
    assert reader.resolve(reader.pages[0]["Annots"][0])["Dest"][0] is NULL
    link1 = reader.resolve(reader.pages[1]["Annots"][0])
    assert link1["Dest"][0] == reader.page_references[1]


def test_widget_does_not_pull_in_the_form_field_tree():
    # 1 catalog, 2 pages, 3 page, 4 widget, 5 its field, 6 the AcroForm, 7 another field.
    source = hand_made([
        {"Type": PdfName("Catalog"), "Pages": r(2), "AcroForm": r(6)},
        {"Type": PdfName("Pages"), "Kids": [r(3)], "Count": 1, "MediaBox": [0, 0, 100, 100]},
        {"Type": PdfName("Page"), "Parent": r(2), "Annots": [r(4)]},
        {"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "Rect": [0, 0, 1, 1], "P": r(3), "Parent": r(5)},
        {"FT": PdfName("Tx"), "T": PdfString(b"name"), "Kids": [r(4)], "Form": r(6)},
        {"Fields": [r(5), r(7)]},
        {"FT": PdfName("Tx"), "T": PdfString(b"other")},
    ], 1)
    out = Assembler()
    out.add_pages(source)
    reader = PdfReader(out.to_bytes())
    widget = reader.resolve(reader.pages[0]["Annots"][0])
    assert widget["Subtype"] == PdfName("Widget")
    assert "Parent" not in widget
    assert not any(isinstance(reader.get(n), PdfDictionary) and "FT" in reader.get(n) for n in reader.object_numbers)


def test_cycles_and_long_chains():
    # Resources whose form XObject uses the same resources (a cycle), and a
    # chain of 5000 arrays each referring to the next.
    chain_start = 6
    chain = [PdfArray([r(n + 1)]) for n in range(chain_start, chain_start + 4999)] + [PdfArray([PdfInteger(7)])]
    form = PdfStream(b"", {"Type": PdfName("XObject"), "Subtype": PdfName("Form"), "BBox": [0, 0, 1, 1],
                            "Resources": r(4), "Chain": r(chain_start)})
    source = hand_made([
        {"Type": PdfName("Catalog"), "Pages": r(2)},
        {"Type": PdfName("Pages"), "Kids": [r(3)], "Count": 1},
        {"Type": PdfName("Page"), "Parent": r(2), "MediaBox": [0, 0, 10, 10], "Resources": r(4)},
        {"XObject": {"Fm1": r(5)}},
        form,
    ] + chain, 1)
    out = Assembler()
    out.add_pages(source)
    reader = PdfReader(out.to_bytes())
    resources = reader.resolve(reader.pages[0]["Resources"])
    form_copy = reader.resolve(resources["XObject"]["Fm1"])
    assert form_copy.dictionary["Resources"] == reader.pages[0]["Resources"]
    item = form_copy.dictionary["Chain"]
    for _ in range(5000):
        item = reader.resolve(item)[0]
    assert item == PdfInteger(7)


def test_lengths_are_rewritten():
    # classic.pdf's first content stream has an indirect Length.
    out = Assembler()
    out.add_pages(classic(), [0])
    reader = PdfReader(out.to_bytes())
    content = reader.resolve(reader.pages[0]["Contents"])
    assert isinstance(content.dictionary["Length"], PdfInteger)
    assert reader.decode_stream(content) == classic().decode_stream(classic().resolve(classic().pages[0]["Contents"]))


def test_info_and_save(tmp_path):
    out = Assembler()
    out.add_pages(lettered(1))
    out.save(tmp_path / "out.pdf", DocumentInfo(title="Merged"))
    assert PdfReader.open(tmp_path / "out.pdf").info["Title"] == PdfString.text("Merged")


def merge_sample():
    """Built the same way in the Java and .NET suites; see MERGE_SAMPLE_SHA256."""
    out = Assembler()
    out.add_pages(PdfReader.open(TESTDATA / "classic.pdf"))
    out.add_pages(PdfReader.open(TESTDATA / "xref-stream.pdf"))
    out.add_pages(PdfReader.open(TESTDATA / "incremental.pdf"))
    out.add_pages(PdfReader.open(TESTDATA / "classic.pdf"), [1, 0])
    return out.to_bytes(DocumentInfo(title="Merged"))


MERGE_SAMPLE_SHA256 = "61a5cac2f88b16f0413717e8b1337721452c3b9b41f5c1231ab30b53c65efc33"


def test_merge_sample_is_identical_across_languages():
    data = merge_sample()
    assert len(pypdf.PdfReader(BytesIO(data), strict=True).pages) == 6
    assert hashlib.sha256(data).hexdigest() == MERGE_SAMPLE_SHA256
