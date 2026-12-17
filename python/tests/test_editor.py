import hashlib
import io
import os
import time

import pytest

from pdflib import NULL, Document, Editor, PdfName, PdfReference, PdfReader, PdfStream, PdfSyntaxError, PdfWriter

TESTDATA = os.path.join(os.path.dirname(__file__), "..", "..", "testdata")


def read_testdata(name):
    with open(os.path.join(TESTDATA, name), "rb") as f:
        return f.read()


def edited(name):
    """Built the same way in the Java and .NET suites; see EDITED_SHA256."""
    editor = Editor(PdfReader(read_testdata(name)))
    page = editor.page(0)
    page.draw_text("DRAFT", 150, 400, font="Helvetica-Bold", size=60, color=(1, 0, 0))
    page.under.draw_rect(36, 36, 100, 50, fill=(0.9, 0.9, 0.9), stroke=None)
    page.rotate(90)
    page.add_link(36, 36, 100, 50, "https://example.com/edited")
    if editor.page_count > 1:
        page.add_page_link(150, 400, 200, 60, editor.page(1), top=700)
    editor.info.title = "Edited"
    return editor


# The same edits must produce these exact bytes in every language.
EDITED_SHA256 = {
    ("classic.pdf", False): "cc119bc06008a922a5001551fa5c9f10784b49904be05d54d7d60c6cebade683",
    ("classic.pdf", True): "9835a8416b228bf60964cc01879970968b5ca6f5346e8e13ab981199dea97a5c",
    ("xref-stream.pdf", True): "154c0352883b1fa1d137cac232bc5e5fe343415b88dc328cbe3aabad3e5fd238",
}


@pytest.mark.parametrize("name,incremental", list(EDITED_SHA256))
def test_edits_are_identical_across_languages(name, incremental):
    data = edited(name).to_bytes(incremental=incremental)
    assert hashlib.sha256(data).hexdigest() == EDITED_SHA256[(name, incremental)]


@pytest.mark.parametrize("incremental", [False, True])
def test_edits(incremental):
    original = read_testdata("classic.pdf")
    before = PdfReader(original)
    data = edited("classic.pdf").to_bytes(incremental=incremental)
    if incremental:
        assert data.startswith(original)  # earlier versions (and signatures) stay intact
    reader = PdfReader(data)
    assert not reader.repaired
    assert len(reader.pages) == 2
    page = reader.pages[0]
    assert page["Rotate"].value == 90
    assert reader.info["Title"].to_text() == "Edited"
    # The old text is still there, and the new text is on top.
    old_text = before.extract_text(0)
    assert reader.extract_text(0).startswith(old_text) and "DRAFT" in reader.extract_text(0)
    chunk = [c for c in reader.extract_chunks(0) if c.text == "DRAFT"][0]
    assert (chunk.x, chunk.y, chunk.size) == (150, 400, 60)
    annots = [reader.resolve(a) for a in page["Annots"]]
    assert annots[0]["A"]["URI"].value == b"https://example.com/edited"
    assert annots[1]["Dest"][0] == reader.page_references[1]
    # The second page is as it was (written anew, 4.0 reads back as 4: the same number, 7.3.3).
    assert list(reader.pages[1]) == list(before.pages[1])
    assert [v.value for v in reader.pages[1]["MediaBox"]] == [v.value for v in before.pages[1]["MediaBox"]]
    assert reader.extract_text(1) == before.extract_text(1)


def test_incremental_xref_stream():
    original = read_testdata("xref-stream.pdf")
    data = edited("xref-stream.pdf").to_bytes(incremental=True)
    assert data.startswith(original)
    reader = PdfReader(data)
    assert not reader.repaired and reader._xref_is_stream
    assert reader.pages[0]["Rotate"].value == 90
    assert "DRAFT" in reader.extract_text(0)


def test_agrees_with_pypdf():
    """pypdf, written separately, reads the edited files strictly."""
    pypdf = pytest.importorskip("pypdf")
    for name, incremental in EDITED_SHA256:
        reader = pypdf.PdfReader(io.BytesIO(edited(name).to_bytes(incremental=incremental)), strict=True)
        assert reader.pages[0].rotation == 90
        assert "DRAFT" in reader.pages[0].extract_text()
        assert reader.metadata.title == "Edited"


def test_whole_drops_unused_objects():
    # incremental.pdf has objects that its update replaced.
    before = PdfReader(read_testdata("incremental.pdf"))
    editor = Editor(before)
    data = editor.to_bytes()
    reader = PdfReader(data)
    assert set(reader.object_numbers) < set(before.object_numbers) or len(data) < len(before.data)
    assert reader.extract_text(0) == before.extract_text(0)


def test_inherited_and_shared_resources():
    # text.pdf: page 2 has no Resources of its own; its fonts come from the page tree.
    before = PdfReader(read_testdata("text.pdf"))
    editor = Editor(before)
    editor.page(1).draw_text("Stamped", 72, 100)
    reader = PdfReader(editor.to_bytes())
    assert reader.extract_text(1) == "Second page\nStamped"
    assert reader.extract_text(0) == before.extract_text(0)
    assert "Resources" not in before.pages[1] and "Resources" in reader.pages[1]
    # The page tree keeps its resources (the file is numbered anew, so compare what they hold).
    fonts = reader.resolve(reader.resolve(reader.catalog["Pages"])["Resources"])["Font"]
    old_fonts = before.resolve(before.resolve(before.catalog["Pages"])["Resources"])["Font"]
    assert fonts.keys() == old_fonts.keys()
    for name in fonts:
        assert reader.resolve(fonts[name]) == before.resolve(old_fonts[name])


def _one_page(content, resources):
    """``resources`` is called with the writer, to add what it needs."""
    writer = PdfWriter()
    resources = resources(writer)
    pages = writer.reserve()
    contents = writer.add(PdfStream(content))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 200, 200],
                       "Contents": contents, "Resources": resources})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    return writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages}))


def test_names_do_not_clash_and_state_does_not_leak():
    def resources(writer):
        form = writer.add(PdfStream(b"", {"Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                                          "BBox": [0, 0, 1, 1]}))
        return {"XObject": {"Over1": form}}

    # The page's content moves the origin and never restores it; it already uses /Over1.
    data = _one_page(b"1 0 0 1 50 50 cm 0 1 0 rg /Over1 Do", resources)
    editor = Editor(PdfReader(data))
    editor.page(0).draw_text("Mark", 10, 20)
    reader = PdfReader(editor.to_bytes())
    xobjects = reader.pages[0]["Resources"]["XObject"]
    assert list(xobjects) == ["Over1", "Over2"]
    chunk = reader.extract_chunks(0)[0]
    assert (chunk.text, chunk.x, chunk.y) == ("Mark", 10, 20)


def test_rotation():
    editor = Editor(PdfReader(read_testdata("classic.pdf")))
    page = editor.page(0)
    assert page.rotation == 0
    page.rotate(-90)
    assert page.rotation == 270
    page.rotate(180)
    assert page.rotation == 90
    with pytest.raises(ValueError, match="90"):
        page.rotate(45)
    assert PdfReader(editor.to_bytes()).pages[0]["Rotate"].value == 90


def test_checks():
    editor = Editor(PdfReader(read_testdata("classic.pdf")))
    other = Editor(PdfReader(read_testdata("classic.pdf")))
    with pytest.raises(IndexError):
        editor.page(2)
    with pytest.raises(ValueError, match="another document"):
        editor.page(0).add_page_link(0, 0, 10, 10, other.page(1))


def test_damaged_file_is_saved_whole():
    editor = Editor(PdfReader(read_testdata("broken-xref.pdf")))
    editor.page(0).rotate(90)
    with pytest.raises(PdfSyntaxError, match="save it whole"):
        editor.to_bytes(incremental=True)
    reader = PdfReader(editor.to_bytes())
    assert not reader.repaired and reader.pages[0]["Rotate"].value == 90


def test_no_changes():
    original = read_testdata("classic.pdf")
    editor = Editor(PdfReader(original))
    data = editor.to_bytes(incremental=True)
    assert data.startswith(original) and PdfReader(data).extract_text(0) == PdfReader(original).extract_text(0)


def test_large_document_is_quick():
    doc = Document()
    for i in range(2000):
        doc.add_page().draw_text(f"Page {i + 1}", 72, 700)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(1999).draw_text("Last", 72, 600)
    start = time.perf_counter()
    whole = editor.to_bytes()
    update = editor.to_bytes(incremental=True)
    assert time.perf_counter() - start < 5
    for data in (whole, update):
        assert PdfReader(data).extract_text(1999) == "Page 2000\nLast"


def test_whole_file_is_numbered_anew():
    # A hostile Size (or sparse numbers) must not inflate the cross-reference table.
    doc = Document()
    doc.add_page()
    data = doc.to_bytes().replace(b"/Size 5", b"/Size 2000000000", 1)
    editor = Editor(PdfReader(data))
    editor.page(0).draw_text("Hi", 10, 10)
    out = editor.to_bytes()
    assert len(out) < 4000
    reader = PdfReader(out)
    assert not reader.repaired and reader.object_numbers == list(range(1, len(reader.object_numbers) + 1))
    assert reader.extract_text(0) == "Hi"
    # An update must stay above Size, and there is no room above this one.
    editor = Editor(PdfReader(doc.to_bytes().replace(b"/Size 5", b"/Size 2147483647", 1)))
    editor.page(0).draw_text("Hi", 10, 10)
    with pytest.raises(PdfSyntaxError):
        editor.to_bytes(incremental=True)
    assert PdfReader(editor.to_bytes()).extract_text(0) == "Hi"


def test_reference_to_a_missing_object_stays_null():
    # The page's resources refer to object 6, which does not exist: a null (7.3.10) that new
    # objects must not take the place of, and whose number saving whole must not trip over.
    data = _one_page(b"", lambda writer: {"Extra": PdfReference(6)})
    assert b"/Extra 6 0 R" in data and b"/Size 5" in data
    for incremental in (False, True):
        editor = Editor(PdfReader(data))
        editor.page(0).draw_text("Hi", 10, 10)
        reader = PdfReader(editor.to_bytes(incremental))
        assert reader.resolve(reader.resolve(reader.pages[0]["Resources"]).get("Extra")) is NULL
