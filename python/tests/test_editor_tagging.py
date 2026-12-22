import hashlib
from pathlib import Path

import pytest

from pdflib import Document, Editor, PdfReader, Table, TrueTypeFont
from pdflib.objects import PdfArray, PdfDictionary

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
WHOLE_SHA256 = "16bb08844bbd97f3fd254350892b07cc96a2d683124c38ad069549722c9cd1c4"
INCREMENTAL_SHA256 = "df267bf89a73bd8cd212aaa67b85ef8c4dccd874f630ff2ddcb3d780c692d496"


def tagged_document() -> bytes:
    doc = Document()
    doc.tagged = True
    doc.add_role("Chapter", "Sect")
    for i in range(3):
        page = doc.add_page()
        with doc.group("Chapter"):
            with page.mark("H1"):
                page.draw_text(f"Page {i + 1}", 72, 720, size=20)
            page.draw_text("body", 72, 690)
    return doc.to_bytes()


def edited(incremental: bool = False) -> bytes:
    editor = Editor(PdfReader(tagged_document()))
    editor.tagged = True
    editor.add_role("Stamp", "Note")
    page = editor.page(1)
    with editor.group("Chapter"):
        with page.mark("Stamp"):
            page.draw_text("added two", 72, 600)
        with page.under.mark("Figure", "background"):
            page.under.draw_rect(0, 0, 100, 100, stroke=None, fill=(0.9, 0.9, 1))
        with page.mark("Link"):
            page.draw_text("link", 72, 580)
            page.add_link(72, 577, 30, 12, "https://example.com", "Example")
    editor.page(0).draw_text("first page", 72, 600)
    page.under.add_note(300, 300, "a note")
    last = editor.page(2)
    last.add_text_field("name", 72, 500, 200, 20, "v", tooltip="Name")
    table = Table([1, 1])
    table.add_header_row(["a", "b"])
    table.add_row(["1", "2"])
    last.draw_table(table, 72, 400, 200)
    return editor.to_bytes(incremental)


def test_same_in_every_language():
    assert hashlib.sha256(edited()).hexdigest() == WHOLE_SHA256
    assert hashlib.sha256(edited(True)).hexdigest() == INCREMENTAL_SHA256


@pytest.mark.parametrize("incremental", [False, True])
def test_reads_in_page_order(incremental):
    reader = PdfReader(edited(incremental))
    (top,) = reader.structure()
    assert [e.type for e in top.children] == \
        ["Chapter", "P", "Chapter", "Chapter", "Annot", "Chapter", "Form", "Table"]
    assert reader.structure_text(top).split("\n") == \
        ["Page 1", "body", "first page", "Page 2", "body", "added two", "link", "Page 3", "body", "a\tb", "1\t2"]
    stamp, figure, link = top.children[3].children
    assert (stamp.role, figure.alt, len(link.kids)) == ("Note", "background", 2)
    # Each key of the parent tree is one of a page, a drawing or an annotation.
    root = reader.resolve(reader.catalog["StructTreeRoot"])
    nums = reader.resolve(root["ParentTree"])["Nums"]
    keys = [k.value for k in nums[::2]]
    assert keys == list(range(len(keys))) and root["ParentTreeNextKey"].value == len(keys)
    assert reader.pages[1]["Tabs"].value == "S"


def test_refusals():
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    with pytest.raises(ValueError, match="no structure tree"):
        editor.tagged = True
    with pytest.raises(ValueError, match="not tagged"):
        editor.page(0).mark("P")
    editor = Editor(PdfReader(tagged_document()))
    editor.page(0).draw_text("x", 1, 1)
    with pytest.raises(ValueError, match="before changing"):
        editor.tagged = True
    editor = Editor(PdfReader(tagged_document()))
    editor.tagged = True
    with pytest.raises(ValueError, match="role"):
        editor.add_role("Chapter", "Part")  # the document says it is a Sect
    group = editor.group("Sect")
    with pytest.raises(ValueError, match="group is still open"):
        editor.to_bytes()
    group.close()
    mark = editor.page(0).under.mark("P")
    with pytest.raises(ValueError, match="marked content is still open"):
        editor.to_bytes()
    mark.close()


def test_untagged_editing_is_as_before():
    editor = Editor(PdfReader(tagged_document()))
    editor.page(0).draw_text("x", 1, 1)
    reader = PdfReader(editor.to_bytes())
    assert len(reader.structure()[0].children) == 3


def test_other_trees():
    """A tree root with several elements, that is no object of its own, whose parent tree has kids."""
    reader = PdfReader((DATA / "structure.pdf").read_bytes())
    root = PdfDictionary(reader.resolve(reader.catalog["StructTreeRoot"]))
    document = reader.resolve(root["K"])
    root["K"] = document["K"]
    root["ParentTree"] = PdfDictionary({"Kids": PdfArray([])})
    reader.catalog["StructTreeRoot"] = root
    editor = Editor(reader)
    editor.tagged = True
    editor.page(0).draw_text("more", 72, 100)
    out = PdfReader(editor.to_bytes())
    assert [e.type for e in out.structure()] == ["Chapter", "P", "Table", "Loop1"]
    parents = out.resolve(out.resolve(out.catalog["StructTreeRoot"])["ParentTree"])
    leaf = out.resolve(parents["Kids"][0])
    assert [v.value for v in leaf["Limits"]] == [0, 0]


def test_embedded_font_in_a_field_added_under():
    font = TrueTypeFont.open(DATA / "font.ttf")
    editor = Editor(PdfReader(tagged_document()))
    editor.page(0).under.add_text_field("f", 72, 500, 200, 20, "Hello", font=font)
    editor.page(0).under.add_free_text(72, 400, 200, 40, "world", font=font)
    assert PdfReader(editor.to_bytes()).fields()[0].value == "Hello"


def test_signature_field():
    from test_signatures import CERTS, KEY, Signer
    editor = Editor(PdfReader(tagged_document()))
    editor.tagged = True
    editor.sign(Signer(KEY, CERTS), page=1, rect=(72, 100, 200, 50))
    reader = PdfReader(editor.to_bytes(incremental=True))
    form = reader.structure()[0].children[2]
    assert (form.role, form.kids[0].page, form.kids[0].dictionary["FT"].value) == ("Form", 1, "Sig")
    assert form.kids[0].dictionary["StructParent"].value == 3
    assert reader.signatures()[0].valid
