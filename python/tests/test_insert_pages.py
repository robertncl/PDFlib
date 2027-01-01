"""Pages of other documents, and copies of its own, put into an existing document."""

import hashlib
import io
import time
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, PdfReader, PdfSyntaxError, Signer
from pdflib.objects import NULL, PdfArray, PdfInteger
from pdflib.text import page_content
from test_assembler import sharing
from test_assembler_tags import shown
from test_editor_pages import outline, texts
from test_shared_objects import pdf, stream
from test_signatures import CERTS, KEY, TIME

DATA = Path(__file__).resolve().parents[2] / "testdata"
PAGES = (DATA / "page-tree.pdf").read_bytes()
FIELDS = (DATA / "form-fields.pdf").read_bytes()
REPORT = (DATA / "tags" / "report.pdf").read_bytes()
LETTER = (DATA / "tags" / "letter.pdf").read_bytes()

# Built the same way in the Java and .NET suites: the edits of `edited`, whole and incremental.
SHA256 = {
    ("fields", False): "b9e059c4ef99d94d6777359e12e77a0c65410b3ff3a77b11afb5d40f2a635500",
    ("fields", True): "0f80a09d404bce38dc7960869bc3fffd9bd7ac340b9c64c2c246c569dd407abb",
    ("flat", False): "577bf5023b4001c7b84d1f101278f8b7448f76514d2fc4c5533ab86929e01912",
    ("flat", True): "d075a13b9f566b49b45fb95611d53f2e5298eb1239e731d7cca553007a5683d2",
    ("tagged", False): "cc5f3c9d9296250577f5a443fc8f856e069afeb28ed5fd86dad1f410172d798a",
    ("tagged", True): "f80c87b92d95ba224d276e4fcfa257e9fd5b5c24f232598ffa0236dbe078cb9c",
    ("own", False): "9062d0af5db8a462ba5b0544b077c3fd5200723bffda139114e2dd584510c8aa",
    ("own", True): "1637be30a81f74a6a506c8fa86764f4509c3d7d8f8aa1bab8e5728dfc6839df3",
    ("many", False): "c29a64ad36e8616567440eba865ea875117b6f7e758cbff191100078e95d72b4",
    ("many", True): "3213cbe9fc12638ded71ee7a9c6190fa37a8d2cb908c04c412ac2abc775939df",
}


def edited(name: str, incremental: bool = False) -> bytes:
    editor = Editor(PdfReader({"fields": FIELDS, "flat": FIELDS, "tagged": REPORT}.get(name, PAGES)))
    if name == "fields":
        editor.insert_pages(1, PdfReader(FIELDS), [2, 0])
        page = editor.page(1)
        page.draw_text("on top", 20, 20)
        page.under.draw_rect(0, 0, 50, 50, fill=(1, 1, 0))
        page.add_text_field("name_2", 20, 40, 100, 20, "new")
        editor.page(0).add_page_link(10, 10, 20, 20, page)
        editor.page(2).rotate(90)
    elif name == "flat":
        editor.insert_pages(3, PdfReader(FIELDS), [0])
        editor.flatten_fields()
    elif name == "tagged":
        editor.tagged = True
        editor.insert_pages(1, PdfReader(LETTER))
        with editor.page(1).mark("Note"):
            editor.page(1).draw_text("seen", 20, 20)
        editor.page(0).draw_text("first", 20, 20)
    elif name == "own":
        editor.insert_pages(6, editor.reader, [4, 0])
        editor.delete_page(0)
    elif name == "many":
        editor.insert_pages(6, PdfReader(FIELDS), [1, 1])
        editor.insert_pages(0, PdfReader(REPORT))
        editor.insert_pages(5, PdfReader(PAGES), [0, 3])
        editor.move_page(0, 8)
        editor.delete_page(1)
    return editor.to_bytes(incremental)


NAMES = ["fields", "flat", "tagged", "own", "many"]


@pytest.mark.parametrize("incremental", [False, True])
@pytest.mark.parametrize("name", NAMES)
def test_same_in_every_language(name, incremental):
    data = edited(name, incremental)
    assert hashlib.sha256(data).hexdigest() == SHA256[name, incremental]
    other = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert [page.extract_text().split() for page in other.pages] == [text.split() for text in texts(PdfReader(data))]


@pytest.mark.parametrize("name", NAMES)
def test_an_update_says_the_same(name):
    one, two = PdfReader(edited(name)), PdfReader(edited(name, True))
    assert texts(one) == texts(two) and outline(one.outline()) == outline(two.outline())
    assert [(f.name, f.value, [w.page for w in f.widgets]) for f in one.fields()] == [
        (f.name, f.value, [w.page for w in f.widgets]) for f in two.fields()]
    assert [shown(e) for e in one.structure()] == [shown(e) for e in two.structure()]


def fields(reader):
    return {f.name: (f.value, [w.page for w in f.widgets]) for f in reader.fields()}


def test_fields_get_names_that_are_free():
    reader = PdfReader(edited("fields"))
    assert fields(reader) == {
        "name": ("Ann", [0]), "choice": ("1", [0, 3, 4]), "group.first": ("1", [0]), "group.inner.second": (None, [3]),
        "group.inner.third": ("3", [4]), "signed": (None, [0]), "unsigned": (None, [3]), "nowhere": ("no page has it", [None]),
        "name_3": ("Ann", [2]), "choice_2": ("Off", [2, 1]), "group_2.first": ("1", [2]), "group_2.inner.third": ("3", [1]),
        "name_2": ("new", [1])}
    form = reader.resolve(reader.catalog["AcroForm"])
    assert {"Helv", "My Font", "Unused", "My Font_2"} < set(reader.resolve(form["DR"])["Font"].keys())
    assert form["SigFlags"].value == 3
    editor = Editor(reader)  # and now they can be filled in
    editor.set_field("name_3", "Bea")
    assert fields(PdfReader(editor.to_bytes()))["name_3"] == ("Bea", [2])


def test_fields_of_inserted_pages_are_flattened_too():
    reader = PdfReader(edited("flat"))
    assert "AcroForm" not in reader.catalog and reader.fields() == []
    drawn = [page_content(reader, reader.pages[i]) for i in (0, 3)]
    assert drawn[0] == drawn[1] and b"/Fl1 Do" in drawn[0]
    assert not any(a.subtype == "Widget" for i in range(4) for a in reader.annotations(i))


def test_tags_are_put_where_the_pages_are():
    reader = PdfReader(edited("tagged"))
    check_tree(reader)
    assert " ".join(shown(e) for e in reader.structure()) == (
        "Document[Heading=H1[0.0] Body=P[0.1 4.0] Unknown=Other[] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[3.0]] "
        "TR[TD[3.1] TD[]]] Note#n1[3.2] Figure[3.0x Caption[3.1x]] Link[0@] P[0.0x] Heading_3=H2[1.0] "
        "Table[Caption_2=P[1.3] TR[TH#h1_2[1.1] TD[1.2]]] Note[1.0x] Unknown_2=P[2.0] Body=P[4.2 Form[4@]]]")
    root = reader.resolve(reader.catalog["StructTreeRoot"])
    assert [key.value for key, _ in pairs(reader, root["IDTree"], "Names")] == [b"h1", b"h1_2", b"h2", b"n1"]
    assert set(root["ClassMap"].keys()) == {"intro", "plain", "unused", "intro_2"}
    languages = [e.language for e in reader.structure()[0].children]
    assert languages[8:12] == ["de", "de", "en", "de-AT"]  # what comes from the letter says so


def test_copies_of_the_documents_own_pages():
    data = edited("own")
    reader = PdfReader(data)
    assert texts(reader) == ["Page 2", "Page 3", "Page 4", "Page 5", "Page 6", "Page 5", "Page 1"]
    assert reader.page_labels() == ["ii", "A-7", "A-8", "A-9", "B", "", ""]
    assert outline(reader.outline())[-1] == ("One", 6, None, False, [])
    # The copies use the images of the document, and links on them open its pages.
    image = stream("/Type/XObject/Subtype/Image/Width 100/Height 100/BitsPerComponent 8/ColorSpace/DeviceGray", "x" * 10_000)
    source = pdf({5: image, 10: "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Resources<</XObject<</I 5 0 R>>>>/Annots[6 0 R 7 0 R]>>",
                  6: "<</Subtype/Link/Rect[0 0 1 1]/Dest[11 0 R/Fit]>>", 7: "<</Subtype/Link/Rect[0 0 1 1]/Dest[10 0 R/Fit]>>"}, pages=2)
    editor = Editor(PdfReader(source))
    for _ in range(5):
        editor.insert_pages(2, editor.reader, [0])
    out = editor.to_bytes()
    assert len(out) < len(source) + 4000
    reader = PdfReader(out)
    places = {ref: i for i, ref in enumerate(reader.page_references)}
    assert [[places[reader.resolve(link)["Dest"][0]] for link in reader.resolve(reader.pages[i]["Annots"])]
            for i in (0, 2, 6)] == [[1, 0], [1, 2], [1, 2]]  # of several copies, they open the first


def test_several_insertions():
    reader = PdfReader(edited("many"))
    assert [text.split("\n")[0] for text in texts(reader)] == [
        "100", "Page 1", "Page 2", "Page 1", "Page 4", "Page 3", "Page 4", "Report", "Page 5", "Page 6", "", ""]
    assert [(item.title, item.page) for item in reader.outline()] == [("One", 1), ("Four", None), ("One", 3)]
    marks = [shown(e) for e in reader.structure()[0].children]
    assert [mark.split("[")[0] for mark in marks] == ["Document", "Sect", "Sect", "Document", "P"]  # by their pages


def test_without_what_comes_along():
    editor = Editor(PdfReader(REPORT))
    editor.insert_pages(0, PdfReader(PAGES), bookmarks=False, forms=False, tags=False)
    reader = PdfReader(editor.to_bytes())
    assert len(reader.pages) == 9 and reader.outline() == [] and list(fields(reader)) == ["name"]
    assert len([e for e in reader.structure()[0].children]) == len(PdfReader(REPORT).structure()[0].children)
    assert [a.subtype for a in reader.annotations(0)] == [a.subtype for a in PdfReader(PAGES).annotations(0)]


def test_into_a_plain_document():
    """A document without a form, an outline or tags gets the first two; its tree's boxes are not for the new pages."""
    plain = pdf({}, pages=2, tree="/CropBox[0 0 5 5]/Rotate 90/Resources<</Font<</F 1>>>>")
    editor = Editor(PdfReader(plain))
    bare = PdfReader(pdf({10: "<</Type/Page/Parent 2 0 R/MediaBox[0 0 50 60]>>"}))
    editor.insert_pages(1, bare)
    editor.insert_pages(3, PdfReader(PAGES))
    editor.page(1).draw_text("on the bare page", 1, 1)
    assert (editor.page(1).width, editor.page(1).height, editor.page(1).rotation) == (50, 60, 0)
    reader = PdfReader(editor.to_bytes())
    page = reader.pages[1]
    assert page["CropBox"].to_bytes() == b"[0 0 50 60]" and page["Rotate"].value == 0
    assert "Font" in page["Resources"]["XObject"].to_bytes().decode() or "F" not in page["Resources"].get("Font", {})
    assert "StructTreeRoot" not in reader.catalog
    assert [(item.title, item.page) for item in reader.outline()] == [("One", 3), ("Four", None)][:1]
    assert len(reader.fields()) == 4


def test_signing_an_inserted_page():
    doc = Document()
    doc.add_page().draw_text("contract", 72, 700)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.insert_pages(1, PdfReader(FIELDS), [0])
    editor.sign(Signer(KEY, CERTS), "name", page=1, rect=(300, 20, 100, 50), time=TIME)
    reader = PdfReader(editor.to_bytes())
    assert reader.signatures()[0].name == "name" and reader.signatures()[0].valid
    assert "name_2" in fields(reader)


def test_long_values_and_many_calls_are_quick():
    data = sharing(2000)
    start = time.perf_counter()
    editor = Editor(PdfReader(data))
    editor.insert_pages(1, editor.reader)
    editor.insert_pages(5, PdfReader(data))
    assert len(editor.to_bytes()) < 8 * len(data)
    editor, reader = Editor(PdfReader(PAGES)), PdfReader(PAGES)
    for _ in range(3000):
        editor.insert_pages(1, reader, [5])
    assert len(PdfReader(editor.to_bytes()).pages) == 3006
    assert time.perf_counter() - start < 10


def test_what_is_refused():
    editor = Editor(PdfReader(PAGES))
    for index, chosen in ((-1, None), (7, None), (0, [6]), (0, [-1]), (0, ["1"])):
        with pytest.raises(IndexError):
            editor.insert_pages(index, PdfReader(PAGES), chosen)
    assert editor.page_count == 6
    empty = PdfReader(pdf({10: "<</Type/Page/Parent 2 0 R/MediaBox[0 0 0 9]>>"}))
    editor.insert_pages(0, empty)
    with pytest.raises(PdfSyntaxError, match="page 0 has an empty media box"):
        editor.page(0)  # it can be there, but not be drawn on
    assert len(PdfReader(editor.to_bytes()).pages) == 7
    editor.page(1).redact(0, 0, 10, 10)
    with pytest.raises(ValueError, match="inserted and redacted"):
        editor.to_bytes()


def check_tree(reader: PdfReader) -> None:
    """Every element is in the one it names, and the parent tree has the element of all content, and no more."""
    r = reader.resolve
    root_ref = reader.catalog["StructTreeRoot"]
    root = r(root_ref)
    nums = [pair for _, pair in sorted((r(key).value, (r(key).value, r(value))) for key, value in pairs(reader, root["ParentTree"], "Nums"))]
    assert root["ParentTreeNextKey"].value > nums[-1][0] and len(dict(nums)) == len(nums)
    parents = dict(nums)
    found = {key: set() for key in parents}
    stack = [(kid, root_ref, None) for kid in items(r(root["K"]), root["K"])]
    while stack:
        ref, above, page = stack.pop()
        element = r(ref)
        assert element["P"] == above
        page = element.get("Pg", page)
        for kid in items(r(element.get("K")), element.get("K")):
            d = r(kid)
            if isinstance(d, PdfInteger):
                holder, mcid = r(page), d.value
            elif "Obj" in d:
                assert parents[r(d["Obj"])["StructParent"].value] is element
                found[r(d["Obj"])["StructParent"].value].add(0)
                continue
            elif "MCID" in d:
                holder, mcid = r(d["Stm"]).dictionary if "Stm" in d else r(d.get("Pg", page)), d["MCID"].value
            else:
                stack.append((kid, ref, page))
                continue
            assert r(parents[holder["StructParents"].value][mcid]) is element
            found[holder["StructParents"].value].add(mcid)
    for key, entry in parents.items():
        assert found[key] == ({i for i, item in enumerate(entry) if r(item) is not NULL} if isinstance(entry, PdfArray) else {0})


def items(value, entry):
    return [] if entry is None else list(value) if isinstance(value, PdfArray) else [entry]


def pairs(reader, entry, key):
    """The entries of a name or number tree."""
    node = reader.resolve(entry)
    out = list(reader.resolve(node.get(key))) if key in node else []
    found = list(zip(out[::2], out[1::2]))
    for kid in reader.resolve(node.get("Kids")) if "Kids" in node else []:
        found += pairs(reader, kid, key)
    return found
