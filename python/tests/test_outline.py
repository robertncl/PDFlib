import hashlib
import io
import math
import time

import pytest

from pdflib import Document, OutlineItem, PdfName, PdfReader, PdfReference, PdfString, PdfWriter, PdfArray


def linked_document():
    """Built the same way in the Java and .NET suites; see LINKED_SHA256."""
    doc = Document()
    p1, p2, p3 = doc.add_page(), doc.add_page(), doc.add_page()
    p1.draw_text("Visit the site", 72, 700)
    p1.add_link(72, 696, 80, 16, "https://example.com/a?b=c&d=(e)")
    p1.add_page_link(72, 650, 100, 14, p3, top=792)
    p3.add_page_link(72, 72, 50, 20.5, p1)
    chapter = doc.add_bookmark("Chapter 1", p1)
    chapter.add("Section 1.1", p1, top=500)
    section = chapter.add("Section 1.2", p2, top=700.25, open=False)
    section.add("Detail", p3)
    doc.add_bookmark("Chapter 2", p3)
    doc.add_bookmark("Ünïcode ✓", p2)
    return doc


# The same document must produce these exact bytes in every language.
LINKED_SHA256 = "bd4da2a843cba3b520f7047488ede4a23511308fdddf78651b9d0b44ee6fe021"


def test_linked_is_identical_across_languages():
    assert hashlib.sha256(linked_document().to_bytes()).hexdigest() == LINKED_SHA256


def test_outline_round_trip():
    reader = PdfReader(linked_document().to_bytes())
    assert not reader.repaired
    assert reader.outline() == [
        OutlineItem("Chapter 1", 0, None, True, [
            OutlineItem("Section 1.1", 0, 500.0, False),
            OutlineItem("Section 1.2", 1, 700.25, False, [OutlineItem("Detail", 2, None, False)]),
        ]),
        OutlineItem("Chapter 2", 2, None, False),
        OutlineItem("Ünïcode ✓", 1, None, False),
    ]
    catalog = reader.catalog
    assert catalog["PageMode"] == PdfName("UseOutlines")
    outlines = reader.resolve(catalog["Outlines"])
    assert outlines["Count"].value == 5  # three top-level items, two under the open chapter
    first = reader.resolve(outlines["First"])
    assert first["Count"].value == 2
    second = reader.resolve(reader.resolve(first["Last"]))
    assert second["Count"].value == -1  # closed, one item inside


def test_links():
    reader = PdfReader(linked_document().to_bytes())
    pages = reader.pages
    refs = reader.page_references
    annots = [reader.resolve(a) for a in pages[0]["Annots"]]
    assert [a["Subtype"] for a in annots] == [PdfName("Link"), PdfName("Link")]
    assert [v.value for v in annots[0]["Rect"]] == [72, 696, 152, 712]
    assert annots[0]["A"]["URI"].value == b"https://example.com/a?b=c&d=(e)"
    assert list(annots[1]["Dest"]) == [refs[2], PdfName("XYZ"), annots[1]["Dest"][2], annots[1]["Dest"][3],
                                       annots[1]["Dest"][4]]
    assert annots[1]["Dest"][3].value == 792
    back = reader.resolve(pages[2]["Annots"][0])
    assert [v.value for v in back["Rect"]] == [72, 72, 122, 92.5]
    assert list(back["Dest"]) == [refs[0], PdfName("Fit")]
    assert "Annots" not in pages[1]


def test_agrees_with_pypdf():
    """pypdf, written separately, reads the same bookmarks and links."""
    pypdf = pytest.importorskip("pypdf")
    reader = pypdf.PdfReader(io.BytesIO(linked_document().to_bytes()), strict=True)
    outline = reader.outline

    def walk(items):
        result = []
        for item in items:
            if isinstance(item, list):
                result.append(walk(item))
            else:
                result.append((item.title, reader.get_destination_page_number(item)))
        return result

    assert walk(outline) == [("Chapter 1", 0), [("Section 1.1", 0), ("Section 1.2", 1), [("Detail", 2)]],
                             ("Chapter 2", 2), ("Ünïcode ✓", 1)]
    uris = [a.get_object()["/A"]["/URI"] for a in reader.pages[0]["/Annots"] if "/A" in a.get_object()]
    assert uris == ["https://example.com/a?b=c&d=(e)"]


def test_checks():
    doc, other = Document(), Document()
    page, foreign = doc.add_page(), other.add_page()
    with pytest.raises(ValueError, match="ASCII"):
        page.add_link(0, 0, 10, 10, "https://example.com/é")
    with pytest.raises(ValueError, match="ASCII"):
        page.add_link(0, 0, 10, 10, "")
    with pytest.raises(ValueError, match="width"):
        page.add_link(0, 0, 0, 10, "https://example.com")
    with pytest.raises(ValueError, match="width"):
        page.add_link(math.nan, 0, 10, 10, "https://example.com")
    with pytest.raises(ValueError, match="another document"):
        page.add_page_link(0, 0, 10, 10, foreign)
    with pytest.raises(ValueError, match="another document"):
        doc.add_bookmark("x", foreign)
    with pytest.raises(ValueError, match="top"):
        doc.add_bookmark("x", page, top=math.inf)
    assert doc.bookmarks == []  # nothing was added by the calls that failed


def test_no_outline():
    doc = Document()
    doc.add_page()
    reader = PdfReader(doc.to_bytes())
    assert reader.outline() == []
    assert "Outlines" not in reader.catalog and "PageMode" not in reader.catalog


def test_many_bookmarks_are_quick():
    doc = Document()
    page = doc.add_page()
    parent = doc.add_bookmark("Root", page)
    for i in range(20_000):
        parent.add(f"Item {i}", page)
    start = time.perf_counter()
    data = doc.to_bytes()
    items = PdfReader(data).outline()
    assert time.perf_counter() - start < 5
    assert len(items[0].children) == 20_000
    assert items[0].children[-1].title == "Item 19999"


def _with_outline(build):
    """A one-page file whose outline items ``build(writer, page_ref, outlines_ref)`` makes."""
    writer = PdfWriter()
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100]})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    outlines = writer.reserve()
    catalog_extra = build(writer, page, outlines)
    catalog = {"Type": PdfName("Catalog"), "Pages": pages, "Outlines": outlines}
    catalog.update(catalog_extra or {})
    return PdfReader(writer.to_bytes(writer.add(catalog)))


def test_loops_in_the_outline_end():
    def build(writer, page, outlines):
        a, b = writer.reserve(), writer.reserve()
        # a's Next is b, b's Next is a again; b's First is a: both are loops.
        writer.set(a, {"Title": PdfString(b"A"), "Next": b, "Dest": [page, PdfName("Fit")]})
        writer.set(b, {"Title": PdfString(b"B"), "Next": a, "First": a, "Count": 1})
        writer.set(outlines, {"First": a})

    assert _with_outline(build).outline() == [OutlineItem("A", 0), OutlineItem("B", None, open=True)]


def test_deep_outline_is_cut():
    def build(writer, page, outlines):
        refs = [writer.reserve() for _ in range(200)]
        for i, ref in enumerate(refs):
            item = {"Title": PdfString(str(i).encode())}
            if i + 1 < len(refs):
                item["First"] = refs[i + 1]
            writer.set(ref, item)
        writer.set(outlines, {"First": refs[0]})

    items = _with_outline(build).outline()
    depth = 0
    while items:
        depth += 1
        items = items[0].children
    assert depth == 64


def test_named_destinations_and_actions():
    def build(writer, page, outlines):
        x, y, z = writer.reserve(), writer.reserve(), writer.reserve()
        writer.set(x, {"Title": PdfString(b"By name"), "Dest": PdfName("old"), "Next": y})
        writer.set(y, {"Title": PdfString(b"\xfe\xff\x00N\x00e\x00w"), "Dest": PdfString(b"new"), "Next": z})
        writer.set(z, {"Title": PdfString(b"Action \x80"), "A": {"S": PdfName("GoTo"),
                                                                 "D": [page, PdfName("FitH"), 42]}})
        writer.set(outlines, {"First": x})
        leaf = writer.reserve()
        root = writer.add({"Kids": [leaf, leaf]})  # the same kid twice: read once
        writer.set(leaf, {"Names": [PdfString(b"new"), {"D": [page, PdfName("XYZ"), 0, 9, 0]}], "Kids": [root]})
        return {"Dests": {"old": [page, PdfName("XYZ"), None, 7, None]}, "Names": {"Dests": root}}

    assert _with_outline(build).outline() == [
        OutlineItem("By name", 0, 7.0), OutlineItem("New", 0, 9.0), OutlineItem("Action •", 0, 42.0)]


def test_text_strings():
    assert PdfString(b"\x18\x80\x8d\xa0\xe9\x7f").to_text() == "˘•“€é�"
    assert PdfString(b"\xfe\xff\x00A\xd8\x3d\xde\x00").to_text() == "A😀"
    assert PdfString(b"\xef\xbb\xbfcaf\xc3\xa9").to_text() == "café"
    assert PdfString.text("Ünïcode ✓").to_text() == "Ünïcode ✓"


def test_shared_title_is_read_once():
    # Many items with one long title: each must not get its own copy.
    def build(writer, page, outlines):
        title = writer.add(PdfString(b"t" * 10_000))
        items = [writer.reserve() for _ in range(100)]
        for i, item in enumerate(items):
            entry = {"Title": title, "Parent": outlines}
            if i + 1 < len(items):
                entry["Next"] = items[i + 1]
            writer.set(item, entry)
        writer.set(outlines, {"First": items[0], "Last": items[-1], "Count": len(items)})

    found = _with_outline(build).outline()
    assert len(found) == 100 and found[0].title == "t" * 10_000
    assert all(item.title is found[0].title for item in found)
