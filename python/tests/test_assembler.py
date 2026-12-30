import hashlib
import sys
import time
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
from test_shared_objects import pdf, refs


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
    out.add_pages(source, forms=False)
    reader = PdfReader(out.to_bytes())
    widget = reader.resolve(reader.pages[0]["Annots"][0])
    assert widget["Subtype"] == PdfName("Widget")
    assert "Parent" not in widget
    assert not any(isinstance(reader.get(n), PdfDictionary) and "FT" in reader.get(n) for n in reader.object_numbers)
    # With the form, only the field that is on the page comes along.
    assert [f.name for f in PdfReader(merge([source])).fields()] == ["name"]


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


# -- bookmarks ---------------------------------------------------------------


def bookmarked():
    """Three pages with bookmarks: built the same way in the Java and .NET suites."""
    doc = Document()
    pages = [doc.add_page() for _ in range(3)]
    for i, page in enumerate(pages):
        page.draw_text(f"Page {i + 1}", 72, 700)
    one = doc.add_bookmark("Chapter 1", pages[0])
    one.add("Section 1.1", pages[1], top=500)
    two = doc.add_bookmark("Chapter 2", pages[2], open=False)
    two.add("Section 2.1", pages[2], top=300)
    doc.add_bookmark("Árvíztűrő", pages[1])
    return PdfReader(doc.to_bytes())


def outline_sample():
    """Built the same way in the Java and .NET suites; see OUTLINE_SAMPLE_SHA256."""
    source = bookmarked()
    out = Assembler()
    out.add_pages(source)               # every page: all bookmarks, pages 0-2
    out.add_pages(source, [2, 1])       # Chapter 1 (page left out) opens 1.1's page, 4; Chapter 2 -> 3
    out.add_pages(source, [0], bookmarks=False)
    return out.to_bytes()


OUTLINE_SAMPLE_SHA256 = "e0c932ac3b3ed31d0ab17104e610d915bd1a0c8a3d9924176020a66192dfaa88"


def flat(items, depth=0):
    for item in items:
        yield depth, item.title, item.page, item.top, item.open
        yield from flat(item.children, depth + 1)


def test_bookmarks_are_kept():
    reader = PdfReader(outline_sample())
    assert len(reader.pages) == 6
    # Items without children read as closed: only a parent has a Count to say otherwise.
    assert list(flat(reader.outline())) == [
        (0, "Chapter 1", 0, None, True), (1, "Section 1.1", 1, 500.0, False),
        (0, "Chapter 2", 2, None, False), (1, "Section 2.1", 2, 300.0, False),
        (0, "Árvíztűrő", 1, None, False),
        (0, "Chapter 1", 4, None, True), (1, "Section 1.1", 4, 500.0, False),
        (0, "Chapter 2", 3, None, False), (1, "Section 2.1", 3, 300.0, False),
        (0, "Árvíztűrő", 4, None, False),
    ]
    assert reader.catalog["PageMode"] == PdfName("UseOutlines")


def test_outline_sample_is_identical_across_languages():
    assert hashlib.sha256(outline_sample()).hexdigest() == OUTLINE_SAMPLE_SHA256


def test_bookmarks_agree_with_pypdf():
    pdf = pypdf.PdfReader(BytesIO(outline_sample()), strict=True)
    titles = [item.title for item in pdf.outline if not isinstance(item, list)]
    assert titles == ["Chapter 1", "Chapter 2", "Árvíztűrő"] * 2
    second = [item for item in pdf.outline if not isinstance(item, list)][4]
    assert pdf.get_destination_page_number(second) == 3


def test_split_keeps_bookmarks():
    parts = [PdfReader(p) for p in split(bookmarked())]
    assert [list(flat(p.outline())) for p in parts] == [
        [(0, "Chapter 1", 0, None, False)],
        [(0, "Chapter 1", 0, None, True), (1, "Section 1.1", 0, 500.0, False), (0, "Árvíztűrő", 0, None, False)],
        [(0, "Chapter 2", 0, None, False), (1, "Section 2.1", 0, 300.0, False)],
    ]


def tangled(pages, seed):
    """A document whose bookmarks, nested at random, open pages in no order, some none at all."""
    import random

    rng = random.Random(seed)
    doc = Document()
    kept = [doc.add_page(200, 200) for _ in range(pages)]
    items = []
    for i in range(pages * 3):
        parent = rng.choice(items) if items and rng.random() < 0.7 else doc
        page = rng.choice(kept)
        top = rng.choice([None, 150.0])
        items.append(parent.add(f"B{i}", page, top, rng.random() < 0.5) if parent is not doc
                     else doc.add_bookmark(f"B{i}", page, top, rng.random() < 0.5))
    return PdfReader(doc.to_bytes())


@pytest.mark.parametrize("size", [1, 2, 3, 7])
def test_split_bookmarks_match_adding_the_pages(size):
    # split() works out every part's bookmarks in one walk; they must be the ones that
    # adding the part's pages gives.
    for seed in range(5):
        source = tangled(10, seed)
        parts = split(source, size)
        assert len(parts) == -(-10 // size)
        for i, part in enumerate(parts):
            out = Assembler()
            out.add_pages(source, range(i * size, min(i * size + size, 10)))
            assert part == out.to_bytes()


def test_split_with_many_bookmarks_is_quick():
    doc = Document()
    for i in range(3000):
        doc.add_bookmark(str(i), doc.add_page(100, 100))
    source = PdfReader(doc.to_bytes())
    start = time.perf_counter()
    parts = split(source)
    assert time.perf_counter() - start < 10
    assert [item.title for item in PdfReader(parts[-1]).outline()] == ["2999"]


def test_no_bookmarks():
    out = Assembler()
    out.add_pages(bookmarked(), bookmarks=False)
    reader = PdfReader(out.to_bytes())
    assert reader.outline() == [] and "Outlines" not in reader.catalog


def test_deep_outline_is_quick():
    doc = Document()
    page = doc.add_page()
    item = doc.add_bookmark("0", page)
    for i in range(1, 5000):
        item = item.add(str(i), page)
    source = PdfReader(doc.to_bytes())
    start = time.perf_counter()
    reader = PdfReader(merge([source, source]))
    assert time.perf_counter() - start < 5
    assert len(list(flat(reader.outline()))) == 128  # the reader stops at depth 64 (MAX_DEPTH)


def test_links_by_name():
    source = PdfReader(pdf({7: "<</Names[(b)[11 0 R/XYZ null 5(x)](c)<</D[12 0 R/Fit]>>]>>",
                            10: "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Annots[<</Subtype/Link/Dest(b)>><</Subtype/Link/A<</S/GoTo/D(c)>>>><</Subtype/Link/Dest/old>><</Subtype/Link/Dest(none)>>]>>"},
                           "/Names<</Dests 7 0 R>>/Dests<</old[10 0 R/FitR 1 2 3 4 5 6]>>", pages=3))
    out = Assembler()
    out.add_pages(source, [1, 0])  # without the third page
    reader = PdfReader(out.to_bytes())
    links = [reader.resolve(link) for link in reader.resolve(reader.pages[1]["Annots"])]
    first, second = reader.page_references
    dests = [reader.resolve(link.get("Dest") or link["A"]["D"]) for link in links]
    assert dests[0].to_bytes() == b"[%d 0 R /XYZ null 5 null]" % first.number
    assert dests[1].to_bytes() == b"[null /Fit]"
    assert dests[2].to_bytes() == b"[%d 0 R /FitR 1 2 3 4]" % second.number
    assert dests[3].to_bytes() == b"(none)"  # there is no such name


def test_splitting_with_many_names_is_quick():
    names = "".join(f"(n{i:05})[{10 + i % 1500} 0 R/Fit]" for i in range(30_000))
    source = PdfReader(pdf({7: f"<</Names[{names}]>>"}, "/Names<</Dests 7 0 R>>", pages=1500,
                           page="/Annots[<</Subtype/Link/Dest(n00001)>>]"))
    start = time.perf_counter()
    assert len(split(source)) == 1500
    assert time.perf_counter() - start < 10


#: What `merge` makes of `sharing(3)`: the same in the Java and .NET suites.
SHARING_SHA256 = "88035d0a0a0588ad7b52df3b56ae626903b5a7fd2fd80e19043b9b45803487c9"


def sharing(count):
    """Pages, bookmarks and links that share long values, each one in the file only once."""
    ones, name = " 1" * count, "n" * 60 * count
    items = {5000 + i: f"<</Title 7 0 R/Parent 6 0 R/Dest[{10 + i % 3} 0 R/Fit]"
             + (f"/Next {5001 + i} 0 R" if i + 1 < count else "") + ">>" for i in range(count)}
    return pdf({3: f"<</Type/Page/Parent 2 0 R/Annots[{'<</Subtype/Link/Dest(b)/Rect[0 0 1 1]>>' * count}]>>",
                6: f"<</First 5000 0 R/Last {4999 + count} 0 R/Count {count}>>", 7: f"({name})",
                8: f"<</Names[(b)[10 0 R/{name}{ones}]]>>",
                2: f"<</Type/Pages/Kids[{'3 0 R ' + refs(10, 10 + count)}]/Count {count + 1}/MediaBox[0 0 9 9{ones}]"
                   f"/CropBox[0 0 [{ones}] 9]/Rotate({name})/Resources<</Font<</F 1>>>>>>",
                **{10 + i: "<</Type/Page/Parent 2 0 R>>" for i in range(count)}, **items},
               "/Outlines 6 0 R/Names<</Dests 8 0 R>>", pages=0)


def test_long_values_are_shared_and_quick():
    assert hashlib.sha256(merge([PdfReader(sharing(3))])).hexdigest() == SHARING_SHA256
    data = sharing(3000)
    start = time.perf_counter()
    reader = PdfReader(data)
    for out in (merge([reader]), b"".join(split(reader, 1000))):
        assert len(out) < 5 * len(data)
    items = PdfReader(merge([reader])).outline()
    assert len(items) == 3000 and items[2999].title == "n" * 180_000
    assert time.perf_counter() - start < 10
