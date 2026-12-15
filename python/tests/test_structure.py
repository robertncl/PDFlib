import hashlib
import io
import re

import pypdf
import pytest
from pypdf.generic import DictionaryObject, IndirectObject

from pdflib import Cell, Document, PdfReader, Table

# Built the same way in the Java and .NET suites.
TAGGED_SHA256 = "aeb5af5f9fef65027b631e5946c75755ce9e2129670c06c6d9c101f29f2fd289"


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
    assert [k[0] for k in kids] == ["H1", "P", "L", "Figure", "Table"]
    h1, p, lst, figure, table = kids
    assert h1[3] == [(0, 0)] and p[3] == [(0, 1)]
    assert [[e[0] for e in li[3]] for li in lst[3]] == [["Lbl", "LBody"], ["Lbl", "LBody"]]
    assert figure[2] == "A red square"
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
