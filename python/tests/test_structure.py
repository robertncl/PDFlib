import hashlib
import io
import re

import pypdf
import pytest
from pypdf.generic import DictionaryObject, IndirectObject

from pdflib import Cell, Document, Editor, PdfReader, Table

# Built the same way in the Java and .NET suites.
TAGGED_SHA256 = "57083965e6ec845c283f9b73cb7b13177d7b091950e98ccd4a572d5a5376a194"


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    doc.language = "en-US"
    doc.info.title = "Tagged sample"
    page = doc.add_page()
    with page.mark("H1"):
        page.draw_text("Quarterly report", 72, 780, font="Helvetica-Bold", size=20)
    page.draw_line(72, 770, 523, 770)
    page.draw_text_box("Sales grew in every region. This paragraph wraps onto a second line.", 72, 760, 300)
    with doc.group("L"):
        for i, item in enumerate(["First point", "Second point"]):
            with doc.group("LI"):
                with page.mark("Lbl"):
                    page.draw_text(f"{i + 1}.", 72, 700 - 16 * i)
                with page.mark("LBody"):
                    page.draw_text(item, 90, 700 - 16 * i)
    with page.mark("Figure", alt="A red square"):
        page.draw_rect(450, 650, 60, 60, stroke=None, fill=(1, 0, 0))
    with page.mark("Artifact"):
        page.draw_text("Page 1", 290, 30, size=8)
    page.add_link(72, 620, 100, 14, "https://example.com")
    table = Table([2, 1])
    table.add_header_row(["Item", "Amount"])
    for i in range(40):
        table.add_row([f"Row {i + 1}", Cell(str(i), align="right")])
    table.add_row([Cell("Total", colspan=1), ""])
    table.add_row([Cell("Spanning both columns", colspan=2)])
    doc.add_table(table, 72, 600, 300, page=page, next_top=780)
    return doc.to_bytes()


def tree(data: bytes):
    """The structure tree as (type, attributes, alt, kids), kids being elements or (page index, MCID)."""
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    pages = {p.indirect_reference.idnum: i for i, p in enumerate(pdf.pages)}

    def walk(ref):
        e = ref.get_object()
        k = e.get("/K")
        kids = list(k) if isinstance(k, list) else ([k] if k is not None else [])
        page = pages[e.raw_get("/Pg").idnum] if "/Pg" in e else None
        out = []
        for kid in kids:
            obj = kid.get_object() if isinstance(kid, IndirectObject) else kid
            if isinstance(obj, DictionaryObject) and "/S" in obj:
                assert obj.raw_get("/P").idnum == ref.idnum  # each kid points back to its parent
                out.append(walk(kid))
            elif isinstance(obj, DictionaryObject) and obj.get("/Type") == "/OBJR":
                out.append(("OBJR", pages[obj.raw_get("/Pg").idnum], obj["/Obj"]))
            elif isinstance(obj, DictionaryObject):
                out.append((pages[obj.raw_get("/Pg").idnum], int(obj["/MCID"])))
            else:
                out.append((page, int(obj)))
        attrs = {str(a): str(v) for a, v in e["/A"].items()} if "/A" in e else None
        return str(e["/S"])[1:], attrs, str(e["/Alt"]) if "/Alt" in e else None, out

    return pdf, walk(pdf.trailer["/Root"]["/StructTreeRoot"].raw_get("/K"))


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == TAGGED_SHA256


def test_catalog_and_pages():
    pdf, _ = tree(sample())
    root = pdf.trailer["/Root"]
    assert root["/Lang"] == "en-US" and bool(root["/MarkInfo"]["/Marked"])
    assert [p.get("/StructParents") for p in pdf.pages] == [0, 1]
    assert pdf.pages[0]["/Tabs"] == "/S" and "/Tabs" not in pdf.pages[1]  # only the page with a link


def test_structure_tree():
    _, (tag, _, _, kids) = tree(sample())
    assert tag == "Document"
    assert [k[0] for k in kids] == ["H1", "P", "L", "Figure", "Link", "Table"]
    h1, p, lst, figure, link, table = kids
    assert h1[3] == [(0, 0)] and p[3] == [(0, 1)]
    assert [[e[0] for e in li[3]] for li in lst[3]] == [["Lbl", "LBody"], ["Lbl", "LBody"]]
    assert figure[2] == "A red square"
    assert link[3][0][:2] == ("OBJR", 0) and link[3][0][2]["/A"]["/URI"] == "https://example.com"
    rows = table[3]
    assert len(rows) == 1 + 42  # the header once, though it is drawn on both pages
    assert [c[0] for c in rows[0][3]] == ["TH", "TH"]
    assert rows[0][3][0][1] == {"/O": "/Table", "/Scope": "/Column"}
    assert rows[-2][3][1][3] == []  # an empty cell is an element with no content
    assert rows[-1][3][0][1] == {"/O": "/Table", "/ColSpan": "2"}
    pages = {mc[0] for row in rows[1:] for cell in row[3] for mc in cell[3]}
    assert pages == {0, 1}  # one Table element on both pages


def test_parent_tree_matches_content():
    data = sample()
    pdf, root = tree(data)

    def leaves(element):
        for kid in element[3]:
            if kid[0] == "OBJR":
                continue
            if isinstance(kid[0], str):
                yield from leaves(kid)
            else:
                yield kid, element

    owners = {mc: e for mc, e in leaves(root)}
    nums = pdf.trailer["/Root"]["/StructTreeRoot"]["/ParentTree"]["/Nums"]
    for index, page in enumerate(pdf.pages):
        content = page.get_contents().get_data().decode("latin-1")
        mcids = [int(m) for m in re.findall(r"<</MCID (\d+)>> BDC", content)]
        assert mcids == list(range(len(mcids)))  # numbered in order on each page
        assert set(mcids) == {m for (p, m) in owners if p == index}
        assert content.count("BDC") + content.count("BMC") == content.count("EMC")
        assert nums[2 * index] == index and len(nums[2 * index + 1]) == len(mcids)
        for mcid, ref in enumerate(nums[2 * index + 1]):
            assert str(ref.get_object()["/S"])[1:] == owners[(index, mcid)][0]


def test_artifacts_and_text():
    data = sample()
    first = PdfReader(data).extract_text(0)
    assert first.startswith("Quarterly report\nSales grew")
    content = pypdf.PdfReader(io.BytesIO(data)).pages[1].get_contents().get_data()
    header = content.index(b"(Item) Tj")
    assert content.rindex(b"/Artifact BMC", 0, header) > content.rfind(b"EMC", 0, header)  # repeated header
    assert b"Page 1" in pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text().encode()


# Every kind of annotation in a tagged document, built the same way in the Java and .NET suites.
ANNOTATED_SHA256 = "17abffd50f01a79a7eb8b67346ec517a6f3075754becd564368fef9f46d54e05"


def annotated() -> bytes:
    doc = Document()
    doc.tagged = True
    page, last = doc.add_page(), doc.add_page()
    with page.mark("Link"):
        page.draw_text("our site", 72, 780)
        page.add_link(72, 777, 44, 14, "https://example.com/a", "Our web site")
    with doc.group("Link"):  # one link on two lines
        page.draw_text("a link on", 72, 760)
        page.add_page_link(72, 757, 60, 14, last, 700, "The last page")
        page.draw_text("two lines", 72, 746)
        page.add_page_link(72, 743, 60, 14, last, 700, "The last page")
    with page.mark("P"):
        page.draw_text("noted", 72, 720)
        page.add_note(110, 716, "A note", "Me")
    page.add_highlight(72, 717, 30, 12, contents="Look here")
    with page.mark("Artifact"):
        page.draw_text("Page 1", 290, 30, size=8)
        page.add_square(280, 25, 60, 16)
    with doc.group("Form", alt="Your name"):
        page.add_text_field("name", 72, 680, 200, 18, "Ann")
    page.add_checkbox("agree", 72, 650, checked=True)
    page.add_radio_group("size", [("S", 72, 630), ("L", 100, 630)], "L")
    page.add_combo_box("color", 72, 600, 100, 18, ["red", "blue"], "red")
    last.add_link(10, 10, 20, 20, "https://example.com/b")
    doc.add_html('<h1 id="top">Links</h1><p>Read <a href="https://example.com/r">our <b>long report</b> about '
                 + "very " * 30 + 'many lines</a>, or <a href="#top">go up</a><a href="#gone">!</a>.</p>', width=300, height=400)
    return doc.to_bytes()


def test_annotations_are_in_the_structure_tree():
    data = annotated()
    assert hashlib.sha256(data).hexdigest() == ANNOTATED_SHA256
    pdf, (_, _, _, kids) = tree(data)

    def shape(element):
        return [element[0], *("obj" if k[0] == "OBJR" else k[1] if isinstance(k[0], int) else shape(k) for k in element[3])]

    assert [shape(k) for k in kids[:10]] == [
        ["Link", 0, "obj"], ["Link", ["P", 1], "obj", ["P", 2], "obj"], ["P", 3, ["Annot", "obj"]], ["Annot", "obj"],
        ["Annot", "obj"], ["Form", "obj"], ["Form", "obj"], ["Form", "obj"], ["Form", "obj"], ["Form", "obj"]]
    assert kids[5][2] == "Your name"
    assert shape(kids[10]) == ["Link", "obj"]
    # an HTML link holds its own text, on each of its lines, and its annotations are described by it
    paragraph = kids[12]
    assert [k if isinstance(k[0], int) else k[0] for k in paragraph[3]] == [(2, 1), "Link", (2, 8), "Link", "Link", (2, 11)]
    report = paragraph[3][1]
    objects = [k[2] for k in report[3] if k[0] == "OBJR"]
    assert len(objects) == len(report[3]) / 2 == 6  # six lines
    assert objects[0]["/Contents"].startswith("our long report about") and objects[-1]["/Contents"].endswith("many lines")
    assert {o["/A"]["/URI"] for o in objects} == {"https://example.com/r"}

    # each annotation's StructParent finds, through the parent tree, the element that refers to it
    tree_root = pdf.trailer["/Root"]["/StructTreeRoot"]
    nums = tree_root["/ParentTree"]["/Nums"]
    keys = list(nums[::2])
    assert keys == list(range(len(keys))) and tree_root["/ParentTreeNextKey"] == len(keys)
    owners = dict(zip(keys, nums[1::2]))
    count = 0
    for page in pdf.pages:
        for ref in page.get("/Annots", []):
            element = owners[ref["/StructParent"]].get_object()
            held = element["/K"] if isinstance(element["/K"], list) else [element["/K"]]
            assert ref.idnum in [k.raw_get("/Obj").idnum for k in held if isinstance(k, DictionaryObject) and "/Obj" in k]
            count += 1
    assert count == len(keys) - 2  # the pages with marked content have the first keys


def test_deep_groups_are_written_without_recursion():
    doc = Document()
    doc.tagged = True
    page = doc.add_page()
    groups = [doc.group("Sect") for _ in range(5000)]
    page.draw_text("deep", 72, 700)
    for group in reversed(groups):
        group.close()
    assert doc.to_bytes().count(b"/S /Sect") == 5000


def test_link_contents_without_tags():
    doc = Document()
    page = doc.add_page()
    page.add_link(1, 1, 9, 9, "https://example.com", "Site")
    page.add_page_link(1, 20, 9, 9, page, contents="Here")
    data = doc.to_bytes()
    assert b"/Contents (Site)" in data and b"/Contents (Here)" in data and b"StructParent" not in data
    editor = Editor(PdfReader(data))
    editor.page(0).add_link(1, 40, 9, 9, "https://example.com", "Again")
    assert b"/Contents (Again)" in editor.to_bytes()


def test_untagged_documents_are_unchanged():
    doc = Document()
    page = doc.add_page()
    page.draw_text("Hello", 72, 700)
    page.draw_rect(10, 10, 20, 20)
    data = doc.to_bytes()
    assert b"BDC" not in data and b"BMC" not in data and b"StructTreeRoot" not in data and b"/Lang" not in data
    doc.language = "de"
    assert b"/Lang (de)" in doc.to_bytes()


def test_checks():
    doc = Document()
    page = doc.add_page()
    with pytest.raises(ValueError, match="not tagged"):
        page.mark("P")
    with pytest.raises(ValueError, match="not tagged"):
        doc.group("Sect")
    with pytest.raises(ValueError, match="before adding pages"):
        doc.tagged = True
    doc = Document()
    doc.tagged = True
    page = doc.add_page()
    with pytest.raises(ValueError, match="standard structure type"):
        page.mark("Heading")
    with pytest.raises(ValueError, match="standard structure type"):
        doc.group("Artifact")
    mark = page.mark("Span")
    with pytest.raises(ValueError, match="already open"):
        page.mark("Span")
    with pytest.raises(ValueError, match="still open on a page"):
        doc.to_bytes()
    mark.close()
    mark.close()  # closing twice does nothing
    outer = doc.group("Sect")
    doc.group("P")
    with pytest.raises(ValueError, match="opened inside"):
        outer.close()
    with pytest.raises(ValueError, match="group is still open"):
        doc.to_bytes()
    before = page.content.data
    with pytest.raises(ValueError, match="cannot show"):
        page.draw_text("中文", 72, 700)
    assert page.content.data == before  # a failed call leaves nothing behind
