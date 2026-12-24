import hashlib
import time
from pathlib import Path

import pytest

from pdflib import Document, PdfReader, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# testdata/flex.html laid out the same way in the Java and .NET suites.
FLEX_SHA256 = "f629763ccbd225bd68c13990cb2d05ee547affface51a65b89eb52587005548d"
FLEX_TAGGED_SHA256 = "71ddebb08852e29bd25f68272b806618dc086640e0b733518d36e461d353c967"


def render(html: str, tagged: bool = False) -> PdfReader:
    """200 by 200 points of room, in Courier: letters are 6 points wide, lines 12 high."""
    doc = Document()
    doc.tagged = tagged
    doc.add_html(html, base_dir=str(DATA), width=300, height=300, margin=50, size=10, font="Courier")
    return PdfReader(doc.to_bytes())


def places(style: str, *items: str, page: int = 0) -> dict:
    """Where the text of each item starts: x, and y from the top of the first line. Items are "style|text"."""
    html = "".join('<div style="%s">%s</div>' % tuple(item.split("|")) for item in items)
    chunks = render(f'<div style="display: flex; {style}">{html}</div>').extract_chunks(page)
    return {c.text.strip(): (round(c.x), round(242.1 - c.y)) for c in chunks if c.text.strip()}


def xs(style: str, *items: str) -> list[int]:
    """Where items start in a row of 200 points, in their order."""
    at = places(style, *items)
    return [at[item.split("|")[1]][0] - 50 for item in items]


def sample(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    doc.add_html((DATA / "flex.html").read_text(encoding="utf-8"), base_dir=str(DATA), width=420, height=595,
                 margin=36, size=11, fonts={"Complex": TrueTypeFont.open(DATA / "font-complex.ttf")})
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == FLEX_SHA256
    assert hashlib.sha256(sample(tagged=True)).hexdigest() == FLEX_TAGGED_SHA256


def test_justify():
    abc = ("width: 20pt|a", "width: 20pt|b", "width: 20pt|c")  # 140 points are left
    assert xs("", *abc) == [0, 20, 40]
    assert xs("gap: 10pt", *abc) == [0, 30, 60]
    assert xs("justify-content: center", *abc) == [70, 90, 110]
    assert xs("justify-content: flex-end", *abc) == [140, 160, 180]
    assert xs("justify-content: space-between", *abc) == [0, 90, 180]
    assert xs("justify-content: space-around", *abc) == [23, 90, 157]
    assert xs("justify-content: space-evenly", *abc) == [35, 90, 145]
    assert xs("flex-direction: row-reverse", *abc) == [180, 160, 140]
    assert xs("flex-direction: row-reverse; justify-content: start", *abc) == [40, 20, 0]
    assert xs("flex-direction: row-reverse; justify-content: flex-end", *abc) == [40, 20, 0]
    assert xs("direction: rtl", *abc) == [180 + 14, 160 + 14, 140 + 14]
    assert xs("", abc[0], "width: 20pt; margin-left: auto|b", abc[2]) == [0, 160, 180]
    assert xs("", "margin: 0 auto|ab") == [94]
    assert xs("", abc[0], "width: 20pt; order: -1|b", "width: 20pt; order: 1|c") == [20, 0, 40]


def test_grow_and_shrink():
    assert xs("", "flex: 1|a", "flex: 2|b", "flex: 1|c") == [0, 50, 150]
    assert xs("", "flex: 1 1 100pt|a", "flex: 1|b") == [0, 150]
    assert xs("", "flex-basis: 50%|a", "|b") == [0, 100]
    assert xs("", "flex: 0.5|a", "|b") == [0, 97]  # half of what b leaves
    assert xs("", "width: 200pt|a", "width: 200pt; flex-shrink: 3|b", "|c") == [0, 148, 194]
    assert xs("", "flex: none; width: 150pt|a", "width: 150pt|b") == [0, 150]
    assert xs("", "flex: 1; max-width: 30pt|a", "flex: 1|b", "flex: 1|c") == [0, 30, 115]
    assert xs("", "flex: 1; min-width: 100pt|a", "flex: 1|b", "flex: 1|c") == [0, 100, 150]
    assert xs("", "width: 100pt; padding: 0 20pt|a", "|b") == [20, 140]
    assert xs("", "width: 100pt; padding: 0 20pt; box-sizing: border-box|a", "|b") == [20, 100]
    # A word is not broken for others to fit; what does not fit at all goes to the next line.
    assert xs("", "width: 200pt|a", "|abcdefghij") == [0, 140]
    at = places("", "flex: none; width: 150pt|a", "flex: none; width: 100pt|b")
    assert at == {"a": (50, 0), "b": (50, 12)}


def test_wrap_and_align():
    items = ("width: 80pt|a", "width: 80pt|b<br>x", "width: 80pt|c")
    assert places("flex-wrap: wrap; row-gap: 5pt", *items) == {"a": (50, 0), "b": (130, 0), "x": (130, 12), "c": (50, 29)}
    assert places("flex-wrap: wrap-reverse", *items) == {"c": (50, 0), "a": (50, 12), "b": (130, 12), "x": (130, 24)}
    tall = "|t<br>t2<br>t3"
    for style, y in (("flex-start", 0), ("center", 12), ("flex-end", 24), ("stretch", 0)):
        assert places(f"align-items: {style}", tall, "|b")["b"][1] == y
        assert places("align-items: center", tall, f"align-self: {style}|b")["b"][1] == y


def test_columns():
    assert places("flex-direction: column; gap: 6pt", "|a", "|b") == {"a": (50, 0), "b": (50, 18)}
    assert places("flex-direction: column-reverse", "|a", "|b") == {"b": (50, 0), "a": (50, 12)}
    at = places("flex-direction: column; align-items: center", "width: 100pt|a", "align-self: flex-end|bb", "|cc")
    assert [at[k][0] for k in ("a", "bb", "cc")] == [100, 238, 144]


def test_what_is_an_item():
    chunks = render('<div style="display: flex; gap: 10pt">one two <b>three</b> <br> <span>four</span></div>').extract_chunks(0)
    assert [(round(c.x), c.text) for c in chunks] == [(50, "one two"), (102, "three"), (142, "four")]
    reader = render('<h2 style="display: flex">Title</h2><div style="display: flex"><p>a</p><p>b</p></div>', tagged=True)
    assert [(k.type, reader.structure_text(k)) for k in reader.structure()[0].children] \
        == [("H2", "Title"), ("P", "a"), ("P", "b")]


def test_pages():
    # A row that fits on a page is not split.
    reader = render("line<br>" * 12 + '<div style="display: flex; gap: 9pt"><div>a<br>a<br>a<br>a<br>a<br>a</div><div>b</div></div>')
    assert "b" not in reader.extract_text(0) and reader.extract_text(1).split() == ["a", "b", "a", "a", "a", "a", "a"]
    # The items of one that does not go on side by side.
    long = "".join(f"<div>{i}</div>" for i in range(40))
    reader = render(f'<div style="display: flex"><div style="flex: 1">{long}</div><div style="flex: 1">{long}</div></div>end')
    assert len(reader.pages) == 3
    for page, first in enumerate((0, 16, 32)):
        for x in (50, 150):
            found = [c.text for c in reader.extract_chunks(page) if round(c.x) == x and c.text != "end"]
            assert found == [str(i) for i in range(first, min(first + 16, 40))]
    assert reader.extract_text(2).split()[-1] == "end"
    # A table in the second one goes on on the pages of the first.
    rows = "".join(f"<tr><td>r{i}" for i in range(20))
    reader = render(f'<div style="display: flex"><div style="flex: 1">{long}</div><table style="flex: 1">{rows}</table></div>')
    assert len(reader.pages) == 3 and "r19" in reader.extract_text(1)


def test_backgrounds_of_columns():
    doc = Document()
    doc.add_html('<div style="background: #00f"><div style="display: flex"><div style="background: #f00">'
                 + "x<br>" * 40 + "</div><div>" + "y<br>" * 20 + "</div></div></div>", width=300, height=300, margin=50)
    for page in doc.pages:  # the one behind is drawn first
        data = page.content.data
        assert data.rindex(b"0 0 1 rg") < data.index(b"1 0 0 rg")


@pytest.mark.parametrize("html", [
    '<div style="display: flex; flex: 1">' * 190 + "x " * 5000,
    '<div style="display: flex">' + '<div style="flex: 1 1 0; min-width: 0; max-width: 0.001px"></div>' * 5000,
    '<div style="display: flex"><div>a</div><div style="flex: 1">' * 100 + "<p>word word</p>" * 1000,
])
def test_large_input(html):
    start = time.monotonic()
    render(html)
    assert time.monotonic() - start < 20
