"""Pages that the page tree lists more than once, as some files do to show a page again: each time is a page."""

import hashlib
from pathlib import Path

import pytest

from pdflib import Editor, PdfReader, PdfSyntaxError, merge
from test_shared_objects import pdf

# Pages 10, 11, 10, then in a node of its own 10, 12 and 12, which lack contents. The tree has loops too.
SAMPLE = (Path(__file__).parents[2] / "testdata" / "repeated-pages.pdf").read_bytes()
EDITS = {  # each with the text of the pages afterwards
    "draw": (lambda e: (e.page(2).draw_text("Mark", 20, 20), e.page(0).rotate(90)), "First|Second|First Mark|First||"),
    "repeat": (lambda e: e.delete_page(2), "First|Second|First||"),
    "first": (lambda e: e.delete_page(0), "Second|First|First||"),
    "move": (lambda e: e.move_page(3, 0), "First|First|Second|First||"),
    "flatten": (lambda e: e.flatten_fields(), "First Value|Second|First Value|First Value||"),
    "fill": (lambda e: e.set_field("name", "New"), "First|Second|First|First||"),
    "insert": (lambda e: e.insert_pages(0, e.reader, [2, 0]), "First|First|First|Second|First|First||"),
    "link": (lambda e: e.page(1).add_page_link(0, 0, 9, 9, e.page(3)), "First|Second|First|First||"),
}
SHA256 = {
    "draw": ("5a70c1820bd4c0db85a34f3c77cd80dde5768aaaf603fd4cfd30abece3a7fd2a",
        "c2e531f10ab406bfb389eec6a4975e5bfcd2ccfedf48a8bcb6e021a2fd4a5aca"),
    "repeat": ("4f54c79be58b515b5f37b1f15c356e7c8725cedf0d60c68999b410be3f2adad6",
        "e7ec380b91dce2df539b27ed262c6df01bc5005e19fdf39120b98b1735cfb784"),
    "first": ("0fae1bf7f587e314024f8888194bf98b35a413d2a602e59b0564d40a85e27170",
        "327311718b45eede6da9644b6ef99160a92aa2bc5042b0191031ceb12b599f7d"),
    "move": ("193fe93244771d13fc4257a0da9982749bf61c9bec06cbe1723f6e7a641dc0f7",
        "70b493ffa0aad246cbf2466602ba0ebe5d4ba4dbf24b1071f3cfdd9b9478e07b"),
    "flatten": ("07229f58ceabf511f3e5bb73694dec872251ca4809df533bf2f2caa79ec80e76",
        "2f23a89e568cb7158e0257f71d2b512ec69eca734caa5c461601caa62f425bee"),
    "fill": ("2964d4a23dff6714eac414575c8f2290b4f5ec6cf0ff84d0fcb9eb91ac78dd7b",
        "d5e3abd5008110989cce3496e545d0c4e4c2fd35e41e078928f647b5889cd4cd"),
    "insert": ("f4c72882d232596ca4645a2e29ef0ead32b22fdef4df1c95fab1e89be609694a",
        "2448f00c80a007e6831abef148b4d7cefa9fee9f51f38d261102304472e1afd0"),
    "link": ("9920a07273bd88c349b20110f32be0adb3268a101ce72028b15949f9e9ca46cc",
        "7dc48d667f806c26c1a18e583a4244be3aedde831b7456dcbe5ac11490ee37a5"),
}


def texts(data):
    reader = PdfReader(data)
    return "|".join(" ".join(reader.extract_text(i).split()) for i in range(len(reader.pages)))


def edited(name, incremental=False):
    editor = Editor(PdfReader(SAMPLE))
    EDITS[name][0](editor)
    return editor.to_bytes(incremental)


def test_reading():
    reader = PdfReader(SAMPLE)
    assert texts(SAMPLE) == "First|Second|First|First||"
    assert [ref and ref.number for ref in reader.page_references] == [10, 11, None, None, 12, None]
    assert [len(reader.annotations(i)) for i in range(6)] == [2, 0, 2, 2, 0, 0]
    assert [item.page for item in reader.outline()] == [0, 1]
    assert reader.fields()[0].widgets[0].page == 0


@pytest.mark.parametrize("name", EDITS)
def test_what_is_done_to_one_is_not_done_to_the_others(name):
    whole, update = edited(name), edited(name, True)
    assert texts(whole) == texts(update) == EDITS[name][1]
    assert (hashlib.sha256(whole).hexdigest(), hashlib.sha256(update).hexdigest()) == SHA256[name]
    if name != "fill":
        assert None not in PdfReader(whole).page_references


def test_the_rest_of_the_document():
    pages = PdfReader(edited("draw")).pages
    assert [page["Rotate"].value if "Rotate" in page else 0 for page in pages] == [90, 0, 0, 0, 90, 90]  # the last two inherited it
    reader = PdfReader(edited("repeat"))  # the first one keeps its tags and bookmark
    assert ["StructParents" in page for page in reader.pages] == [True, True, False, False, False]
    assert [kid.kids[0].page for kid in reader.structure()[0].children] == [0, 1]
    assert [item.page for item in reader.outline()] == [0, 1]
    assert [item.page for item in PdfReader(edited("first")).outline()] == [0]


def test_redaction():
    editor = Editor(PdfReader(SAMPLE))
    editor.page(2).redact(0, 50, 200, 50)
    assert texts(editor.to_bytes()) == "First|Second||First||"
    for index in 0, 3:
        editor.page(index).redact(0, 50, 200, 50)
    data = editor.to_bytes()
    assert texts(data) == "|Second||||"
    assert b"(First)" not in data and b"(Second)" in data


def test_merging():
    data = merge([PdfReader(SAMPLE)])
    assert texts(data) == "First|Second|First|First||"
    assert hashlib.sha256(data).hexdigest() == "7b37bcd4cfabf219bcf1a4248f86dd33a5834be280c7953286280c993deb74b8"


def test_repeated_pages_have_a_limit():
    page = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/X[" + "0 " * 9_000 + "]>>"
    reader = PdfReader(pdf({2: "<</Type/Pages/Kids[" + "10 0 R " * 2_000 + "]>>", 10: page}))
    with pytest.raises(PdfSyntaxError, match="the pages that the page tree lists again have more than 10000000 entries"):
        reader.pages
