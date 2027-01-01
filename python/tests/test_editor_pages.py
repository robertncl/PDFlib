"""Pages moved, deleted and added in an existing document."""

import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import (Certification, Document, Editor, PdfPermissionError, PdfReader, PdfReference, PdfSyntaxError,
                    Permission, Signer, merge)
from pdflib.objects import NULL, PdfName
from test_shared_objects import pdf, refs
from test_signatures import CERTS, KEY, TIME, contract

DATA = Path(__file__).resolve().parents[2] / "testdata"
PAGES = (DATA / "page-tree.pdf").read_bytes()

# Built the same way in the Java and .NET suites: the edits of `edited`, whole and incremental.
SHA256 = {
    ("delete", False): "6f6029ae0b6f24bcf70539809a08417dacdec24708c539332c79e03d0aff4ee9",
    ("delete", True): "95ef3451d602d7caa121d80f513de3a21a3b798c3489d4d4effab70a88f35a6e",
    ("move", False): "cd602fef51bf66d4cf5620c4c102334039c7d92b791df8e86c0d5dc0d8bed6fd",
    ("move", True): "c1f39ba445f6bec79bea6d4b126ee18172f81c56ee7d1d92f785fa9685d3808f",
    ("select", False): "fcc85fb293020dc63647d762f5d516b37c6899f9e3b78af36b8ef75957771298",
    ("select", True): "83d287300f8aa1765c0b7ce02e95c53c15f82e97bbaf04a4ebb29f581b11305b",
    ("insert", False): "a226fe1bf4d75ffe687ecc0f18e8d98d8a3f2c406a5e10e7d925084ba8851b3e",
    ("insert", True): "8d96896dbefc680584a2bdca68b73cec25420c7570e7ca9025ed11a2e1e9ba61",
    ("tagged", False): "08c32a4a3951243887be90624963a2349abeba64720d19482483294fd3be9a36",
    ("tagged", True): "b94f3190ec369aeebc7ddd01b9b51fd26c162846825f210aa551534282a7acf4",
}


def edited(name: str, incremental: bool = False) -> bytes:
    editor = Editor(PdfReader(PAGES))
    if name == "delete":
        editor.delete_page(1)
    elif name == "move":
        editor.move_page(0, 5)
        editor.move_page(3, 1)
    elif name == "select":
        editor.select_pages([5, 2, 0])
        editor.page(1).draw_text("drawn", 20, 100)
    elif name == "insert":
        first = editor.insert_page(0)
        first.draw_text("cover", 72, 700)
        first.add_page_link(72, 690, 40, 20, editor.page(3))
        first.add_text_field("new", 72, 600, 100, 20, "typed")
        editor.insert_page(7, 100.5, 50).rotate(90)
    elif name == "tagged":
        editor.tagged = True
        editor.delete_page(2)
        editor.insert_page(1, 200, 100).draw_text("new second", 20, 50)
        editor.move_page(4, 0)
    return editor.to_bytes(incremental)


@pytest.mark.parametrize("incremental", [False, True])
@pytest.mark.parametrize("name", ["delete", "move", "select", "insert", "tagged"])
def test_same_in_every_language(name, incremental):
    assert hashlib.sha256(edited(name, incremental)).hexdigest() == SHA256[name, incremental]


@pytest.mark.parametrize("incremental", [False, True])
@pytest.mark.parametrize("name", ["delete", "move", "select", "insert", "tagged"])
def test_pypdf_reads_the_same_pages(name, incremental):
    data = edited(name, incremental)
    reader = PdfReader(data)
    other = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert [page.extract_text().strip() for page in other.pages] == texts(reader)
    assert [page.rotation % 360 for page in other.pages] == [rotation for _, _, rotation in boxes(reader)]
    assert other.page_labels == reader.page_labels()


def texts(reader):
    return [reader.extract_text(i) for i in range(len(reader.pages))]


def outline(items):
    return [(item.title, item.page, item.top, item.open, outline(item.children)) for item in items]


def fields(reader):
    return {f.name: [w.page for w in f.widgets] for f in reader.fields()}


def boxes(reader):
    editor = Editor(reader)
    return [(*editor.page(i).box[2:], editor.page(i).rotation) for i in range(editor.page_count)]


def types(element):
    return element.type, [types(e) for e in element.children]


@pytest.mark.parametrize("incremental", [False, True])
def test_delete(incremental):
    data = edited("delete", incremental)
    reader = PdfReader(data)
    assert texts(reader) == ["Page 1", "Page 3", "Page 4", "Page 5", "Page 6"]
    assert reader.page_labels() == ["i", "A-7", "A-8", "A-9", "B"]
    # "both" is on page 3 too; of the group, only "b" is.
    assert fields(reader) == {"both": [1], "group.b": [1]}
    form = reader.resolve(reader.catalog["AcroForm"])
    assert len(form["CO"]) == 1
    # "Two" opened page 2, and now opens what is below it.
    assert outline(reader.outline()) == [
        ("One", 0, None, True, [("Two", 1, 80.0, False, [("Two B", 1, 80.0, False, [])])]), ("Four", None, None, False, [])]
    outlines = reader.resolve(reader.catalog["Outlines"])
    assert outlines["Count"].value == 3
    first = reader.resolve(outlines["First"])
    assert first["Count"].value == 1 and first["First"] == first["Last"]
    two = reader.resolve(first["First"])
    assert two["Count"].value == -1 and "Next" not in two and "Prev" not in reader.resolve(two["First"])
    names = reader.resolve(reader.resolve(reader.catalog["Names"])["Dests"])
    assert [n.to_text() for n in names["Names"][::2]] == ["n0", "n2", "n3"]
    assert list(reader.resolve(reader.catalog["Dests"])) == ["Old2"]
    assert "OpenAction" not in reader.catalog and reader.catalog["PageMode"].value == "UseOutlines"
    # The links on the first page: the first led to the deleted one.
    links = [reader.resolve(reader.resolve(a)["Dest"]) for a in reader.resolve(reader.pages[0]["Annots"])]
    assert reader.resolve(links[0][0]) is NULL and links[1][0] == reader.page_references[1]
    (top,) = reader.structure()
    assert types(top) == ("Document", [("Sect", [("P", [])]), ("Sect", [("P", [])]), ("P", [])])
    assert reader.structure_text(top) == "Page 1\nPage 3\nPage 4"
    root = reader.resolve(reader.catalog["StructTreeRoot"])
    assert [k.value for k in reader.resolve(root["ParentTree"])["Nums"][::2]] == [0, 2]
    assert [k.to_text() for k in reader.resolve(root["IDTree"])["Names"][::2]] == ["p1"]
    if incremental:
        assert data.startswith(PAGES)
    else:
        for gone in (b"Page 2", b"a note on page two", b"(own)", b"only here", b"(first)"):
            assert gone in PAGES and gone not in data


def test_pages_keep_what_they_inherited():
    before = [(210, 310, 90), (210, 310, 0), (210, 310, 90), (200, 300, 90), (200, 300, 270), (400, 400, 270)]
    assert boxes(PdfReader(PAGES)) == before
    reader = PdfReader(edited("move"))
    assert texts(reader) == ["Page 2", "Page 5", "Page 3", "Page 4", "Page 6", "Page 1"]
    assert boxes(reader) == [before[i] for i in (1, 4, 2, 3, 5, 0)]
    assert reader.page_labels() == ["ii", "A-9", "A-7", "A-8", "B", "i"]
    root = reader.resolve(reader.catalog["Pages"])
    assert [k.number for k in root["Kids"]] == [r.number for r in reader.page_references] and root["Count"].value == 6
    # The resources of a node are still one object that its pages share.
    assert reader.pages[0]["Resources"] == reader.pages[2]["Resources"] == reader.pages[5]["Resources"]
    assert isinstance(reader.pages[0]["Resources"], PdfReference)


def test_moved_pages_take_everything_with_them():
    reader = PdfReader(edited("move"))
    assert fields(reader) == {"both": [0, 2], "group.a": [0], "group.b": [2], "own": [0]}
    assert outline(reader.outline())[0] == (
        "One", 5, None, True, [("Two", 0, 150.0, False, [("Two A", 0, 90.0, False, []), ("Two B", 2, 80.0, False, [])]),
                               ("Three", 0, None, False, [])])
    # The parts of the structure tree follow the pages they begin on.
    assert [reader.structure_text(e) for e in reader.structure()[0].children] == ["Page 2 Page 3", "Page 4", "Page 1"]


def test_select():
    reader = PdfReader(edited("select"))
    assert texts(reader) == ["Page 6", "Page 3\ndrawn", "Page 1"]
    assert reader.page_labels() == ["B", "A-7", "i"]
    assert [reader.structure_text(e) for e in reader.structure()[0].children] == ["Page 3", "Page 1"]


def test_insert():
    reader = PdfReader(edited("insert"))
    assert texts(reader) == ["cover", *(f"Page {i}" for i in range(1, 7)), ""]
    assert reader.page_labels() == ["", "i", "ii", "A-7", "A-8", "A-9", "B", ""]
    assert boxes(reader)[0] == (595.28, 841.89, 0) and boxes(reader)[7] == (100.5, 50, 90)
    # The page tree's Rotate and CropBox are not for the new pages.
    assert reader.pages[0]["CropBox"] == reader.pages[0]["MediaBox"]
    link, _ = reader.annotations(0)
    assert link.subtype == "Link" and fields(reader)["new"] == [0]
    dest = reader.resolve(reader.resolve(reader.resolve(reader.pages[0]["Annots"])[0])["Dest"])
    assert dest[0] == reader.page_references[3]


def test_tagged():
    reader = PdfReader(edited("tagged"))
    assert texts(reader) == ["Page 5", "Page 1", "new second", "Page 2", "Page 4", "Page 6"]
    (top,) = reader.structure()
    assert reader.structure_text(top) == "Page 1\nnew second\nPage 2\nPage 4"


def test_index_is_the_current_place():
    editor = Editor(PdfReader(PAGES))
    third = editor.page(2)
    new = editor.insert_page(0)
    assert (editor.page_count, third.index, new.index) == (7, 3, 0)
    assert editor.page(3) is third and editor.page(0) is new
    editor.move_page(3, 6)
    assert (third.index, editor.page(6)) == (6, third)
    editor.delete_page(6)
    with pytest.raises(ValueError, match="the page was deleted"):
        third.index
    editor.delete_page(0)
    assert texts(PdfReader(editor.to_bytes())) == ["Page 1", "Page 2", "Page 4", "Page 5", "Page 6"]


def test_put_back_changes_nothing():
    editor = Editor(PdfReader(PAGES))
    editor.move_page(1, 4)
    editor.insert_page(2)
    editor.delete_page(2)
    editor.move_page(4, 1)
    assert editor.to_bytes() == Editor(PdfReader(PAGES)).to_bytes()


def test_drawing_on_a_deleted_page_is_dropped():
    editor = Editor(PdfReader(PAGES))
    editor.page(1).draw_text("never seen", 20, 20)
    editor.page(1).redact(0, 0, 5, 5)
    editor.delete_page(1)
    assert editor.to_bytes(incremental=True).startswith(PAGES) and b"never seen" not in editor.to_bytes()


def test_wrong_arguments():
    editor = Editor(PdfReader(PAGES))
    for wrong in (lambda: editor.delete_page(6), lambda: editor.delete_page(-1), lambda: editor.move_page(0, 6),
                  lambda: editor.move_page(6, 0), lambda: editor.insert_page(7), lambda: editor.page(6),
                  lambda: editor.select_pages([0, 6])):
        with pytest.raises(IndexError):
            wrong()
    with pytest.raises(ValueError, match="only once"):
        editor.select_pages([1, 1])
    for width, height in ((0, 10), (10, -1), (float("nan"), 10), (10, float("inf"))):
        with pytest.raises(ValueError):
            editor.insert_page(0, width, height)
    editor.select_pages([])
    with pytest.raises(ValueError, match="at least one page"):
        editor.to_bytes()
    editor.insert_page(0)
    assert len(PdfReader(editor.to_bytes()).pages) == 1


def test_what_a_deleted_page_was_needed_for():
    editor = Editor(PdfReader(PAGES))
    target = editor.page(2)
    editor.page(0).add_page_link(0, 0, 10, 10, target)
    editor.delete_page(2)
    with pytest.raises(ValueError, match="the page was deleted"):
        editor.to_bytes()

    editor = Editor(PdfReader(PAGES))
    editor.tagged = True
    editor.page(2).draw_text("tagged", 10, 10)
    with pytest.raises(ValueError, match="tagged content"):
        editor.delete_page(2)
    with pytest.raises(ValueError, match="tagged content"):
        editor.select_pages([0])


def test_signing():
    # The signature is on the page it was asked for, wherever that goes.
    editor = Editor(PdfReader(contract()))
    editor.insert_page(0).draw_text("cover", 72, 700)
    editor.sign(Signer(KEY, CERTS), page=1, rect=(72, 560, 220, 60), time=TIME)
    editor.move_page(1, 0)
    with pytest.raises(ValueError, match="new signature field"):
        editor.delete_page(0)
    reader = PdfReader(editor.to_bytes(incremental=True))
    (signature,) = reader.signatures()
    assert signature.valid and signature.covers_document and fields(reader)["Signature1"] == [0]

    # An empty field to sign may be on a page deleted afterwards.
    unsigned = pdf({5: "<</Type/Annot/Subtype/Widget/Rect[0 0 9 9]/FT/Sig/T(here)>>", 11: "<</Type/Page/Parent 2 0 R"
                    "/MediaBox[0 0 200 200]/Annots[5 0 R]>>"}, "/AcroForm<</Fields[5 0 R]>>", pages=1)
    unsigned = unsigned.replace(b"/Kids[10 0 R]/Count 1", b"/Kids[10 0 R 11 0 R]/Count 2")
    editor = Editor(PdfReader(unsigned))
    editor.sign(Signer(KEY, CERTS), "here", time=TIME)
    editor.delete_page(1)
    with pytest.raises(ValueError, match="page that was deleted"):
        editor.to_bytes()


def test_certified_document():
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), time=TIME, certify=Certification.ANNOTATIONS)
    editor = Editor(PdfReader(editor.to_bytes()))
    editor.insert_page(0)
    with pytest.raises(PdfPermissionError, match="move, delete or add pages"):
        editor.to_bytes(incremental=True)
    assert len(PdfReader(editor.to_bytes()).pages) == 2  # saved whole, it loses the signature


@pytest.mark.parametrize("permission, allowed", [
    (Permission.MODIFY, True), (Permission.ASSEMBLE, True), (Permission.PRINT | Permission.ANNOTATE, False)])
def test_permissions(permission, allowed):
    doc = Document()
    for _ in range(3):
        doc.add_page()
    doc.encrypt("user", "owner", permissions=permission)
    data = doc.to_bytes()
    for password, may in (("user", allowed), ("owner", True)):
        editor = Editor(PdfReader(data, password=password))
        editor.move_page(0, 2)
        editor.delete_page(1)
        if may:
            assert len(PdfReader(editor.to_bytes(), password="user").pages) == 2
        else:
            with pytest.raises(PdfPermissionError, match="move, delete or add pages"):
                editor.to_bytes()


def test_flatten_and_arrange():
    editor = Editor(PdfReader(PAGES))
    editor.flatten_fields()
    editor.delete_page(1)
    editor.insert_page(0)
    reader = PdfReader(editor.to_bytes())
    assert "AcroForm" not in reader.catalog and len(reader.pages) == 6
    assert [a.subtype for i in range(6) for a in reader.annotations(i)] == ["Link", "Link"]


def test_damaged_page_tree():
    # The catalog leads to a page itself, or the tree is no object of its own.
    for catalog in ("/Type/Catalog/Pages 10 0 R", "/Type/Catalog/Pages<</Type/Pages/Kids[10 0 R]/Count 1>>"):
        editor = Editor(PdfReader(pdf({1: f"<<{catalog}>>"})))
        editor.insert_page(1, 100, 100)
        for incremental in (False, True):
            reader = PdfReader(editor.to_bytes(incremental))
            assert [p["Type"].value for p in reader.pages] == ["Page", "Page"]
            assert reader.resolve(reader.catalog["Pages"])["Type"].value == "Pages"


def test_the_catalog_is_no_page():
    for tree in ("/Type/Pages/Kids[1 0 R 10 0 R]/Count 2", "/Type/Pages/Kids[1 0 R]/Count 1", "/Kids[[1 0 R]]"):
        editor = Editor(PdfReader(pdf({2: f"<<{tree}>>"})))
        assert len(editor.reader.pages) == 1  # if the tree has none, the one that it does not name
        editor.insert_page(0, 100, 100)
        editor.delete_page(1)
        assert [p["MediaBox"].to_bytes() for p in PdfReader(editor.to_bytes()).pages] == [b"[0 0 100 100]"]


def test_loops():
    # Bookmarks, fields, names and the structure tree that lead back to themselves.
    loops = {
        5: "<</First 6 0 R/Last 6 0 R>>", 6: "<</Title(a)/Next 6 0 R/First 6 0 R/Dest[10 0 R/Fit]>>",
        7: "<</T(f)/Kids[7 0 R 8 0 R]>>", 8: "<</Subtype/Widget/P 10 0 R/Parent 7 0 R/Kids[7 0 R]>>",
        20: "<</Kids[20 0 R 21 0 R]>>", 21: "<</Names[(a)[10 0 R/Fit](b)[11 0 R/Fit]]/Kids[20 0 R]>>",
        22: "<</K[23 0 R 22 0 R]/ParentTree 24 0 R>>", 23: "<</S/P/Pg 10 0 R/K[0 23 0 R 22 0 R]>>",
        24: "<</Kids[24 0 R]/Nums[0 23 0 R]>>"}
    data = pdf(loops, "/Outlines 5 0 R/AcroForm<</Fields[7 0 R]>>/Names<</Dests 20 0 R>>/StructTreeRoot 22 0 R", pages=2)
    editor = Editor(PdfReader(data))
    editor.move_page(0, 1)
    editor.delete_page(1)
    reader = PdfReader(editor.to_bytes())
    assert len(reader.pages) == 1 and reader.outline() == []
    assert len(reader.resolve(reader.resolve(reader.catalog["Names"])["Dests"])["Names"]) == 2


def test_shared_lists():
    # 1,200 fields that each have the same 1,200 kids: too many to go through.
    many = 1200
    data = pdf({5: f"[{refs(2000, 2000 + many)}]", **{2000 + i: "<</Subtype/Widget>>" for i in range(many)},
                **{4000 + i: "<</T(f)/Kids 5 0 R>>" for i in range(many)}},
               f"/AcroForm<</Fields[{refs(4000, 4000 + many)}]>>", pages=2)
    editor = Editor(PdfReader(data))
    editor.delete_page(0)
    with pytest.raises(PdfSyntaxError, match="too many to delete pages"):
        editor.to_bytes()


def test_large_label_numbers():
    data = pdf({}, "/PageLabels<</Nums[0<</S/D/St 2147483647>>]>>", pages=3)
    editor = Editor(PdfReader(data))
    editor.move_page(0, 2)
    # The pages' numbers go on above what an integer may be; those a range starts with do not.
    reader = PdfReader(editor.to_bytes())
    nums = reader.resolve(reader.resolve(reader.catalog["PageLabels"])["Nums"])
    assert [reader.resolve(label)["St"].value for label in nums[1::2]] == [2147483647, 2147483647]


def test_a_catalog_that_a_repair_loses():
    """Object 4, the page's content, is not where the file says, and object 1 is there twice."""
    data = (DATA / "lost-catalog.pdf").read_bytes()
    for edit in (lambda e: None, lambda e: e.insert_page(0), lambda e: e.page(0).draw_line(0, 0, 9, 9)):
        editor = Editor(PdfReader(data))
        edit(editor)
        for _ in range(2):
            with pytest.raises(PdfSyntaxError, match="the document catalog is missing"):
                editor.to_bytes()


@pytest.mark.parametrize("file", ["lost-page.pdf", "page-as-catalog.pdf"])
def test_a_page_that_loses_its_object_stays(file):
    """Repairing the first file, which reading page 1 does, its object turns out to be a stream that comes
    later; the trailer of the second names page 1 as the catalog, and there is no page tree."""
    edits = {
        "nothing": (lambda e: None, "First|Second"),
        "insert": (lambda e: e.insert_page(0), "|First|Second"),
        "lost": (lambda e: e.delete_page(0), "Second"),
        "other": (lambda e: e.delete_page(1), "First"),
        "draw": (lambda e: e.page(0).draw_text("Mark", 20, 20), "First Mark|Second"),
        "copy": (lambda e: e.insert_pages(2, e.reader, [0]), "First|Second|First"),
    }
    hashes = {
        ("lost-page.pdf", "nothing"): "248939c619b79ceb227d8d7df2792c841ac2859d5b0031f982282aedba0341b5",
        ("lost-page.pdf", "insert"): "4b590ebfcc3968d42480b1c79fb807501dd7b397070807a7554b1f2eff330796",
        ("lost-page.pdf", "lost"): "d73239566373afb3e9adff63cc1c256496d1b4bbf27a30396cc490d72f32a405",
        ("lost-page.pdf", "other"): "dc19df6fa4a7cc29499eb40bc26a07a607c0f1ac0e7ab36875fa610fee1649cb",
        ("lost-page.pdf", "draw"): "60931a4b7843e081b726c96e2091ba68e5cb3b1018da4ed0f22576a2b4d498ec",
        ("lost-page.pdf", "copy"): "bef71fc5b97e0c1bb745cb4235e9c1de184ffefcbd9d5aecc2975f54bf97f32a",
        ("page-as-catalog.pdf", "nothing"): "96de144b74329e18522334876293e4b0656c334a42c6b61f231d6141c07a435a",
        ("page-as-catalog.pdf", "insert"): "560dec62c6712dcde41cf2a5b274199497f77e614a0662c0a72d2b69fc14ccb8",
        ("page-as-catalog.pdf", "lost"): "3b19e6f6b3f31616f4fd5f5cdb0333a83627b9e1fcba13083c45553b4720a351",
        ("page-as-catalog.pdf", "other"): "2fd2b035678f3e79c31e46592861905fe5fa0aed2786f1e98576598d97498a30",
        ("page-as-catalog.pdf", "draw"): "8991562392d72815eca2d487427bc9a096a3c43b71c5643138a89344d3a1934f",
        ("page-as-catalog.pdf", "copy"): "13d0ef61d5ad27b39f81c1c23d2425ce9b67fa67867b5d86e2c613dd173bb66d",
    }
    for name, (edit, texts) in edits.items():
        for read_before in False, True:
            reader = PdfReader((DATA / file).read_bytes())
            if read_before:
                assert "First" in reader.extract_text(0)
            editor = Editor(reader)
            edit(editor)
            for _ in range(2):
                data = editor.to_bytes()
                out = PdfReader(data)
                assert "|".join(" ".join(out.extract_text(i).split()) for i in range(len(out.pages))) == texts
                assert not out.repaired and out.catalog["Type"] == PdfName("Catalog")
                assert hashlib.sha256(data).hexdigest() == hashes[file, name]
    merged = PdfReader(merge([PdfReader((DATA / file).read_bytes())]))
    assert [merged.extract_text(i).strip() for i in range(2)] == ["First", "Second"]


def test_the_catalog_has_the_highest_object_number():
    """Nothing can be added to such a file, and the catalog is not taken for a new object."""
    data = (b"%PDF-1.7 2147483647 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2/MediaBox[0 0 9 9]>>endobj "
            b"3 0 obj<</Type/Page/Parent 2 0 R>>endobj 4 0 obj<</Type/Page/Parent 2 0 R>>endobj trailer<</Root 2147483647 0 R>>")
    for edit in (lambda e: None, lambda e: e.delete_page(0), lambda e: e.move_page(0, 1)):
        editor = Editor(PdfReader(data))
        edit(editor)
        with pytest.raises(PdfSyntaxError, match="leave no room for new objects"):
            editor.to_bytes()
