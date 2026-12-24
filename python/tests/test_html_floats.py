import hashlib
import time
from pathlib import Path

import pytest

from pdflib import Document, PdfReader, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# testdata/floats.html laid out the same way in the Java and .NET suites.
FLOATS_SHA256 = "281707ea72834b588ec4f2a726b7ec437ec86eb428627dccd420c192397c4762"
FLOATS_TAGGED_SHA256 = "9b3f779225fcdc880dd6b0d0646b4783acb63c796b9a122ce16e9d033edcddd2"
IMAGE = '<img src="gray.jpg" width="80" height="80" alt="" style="float: left">'  # 60 by 60 points


def render(html: str, **options) -> PdfReader:
    doc = Document()
    doc.tagged = options.pop("tagged", False)
    options = {"width": 300, "height": 300, "margin": 50, "size": 10, "font": "Courier", **options}
    doc.add_html(html, base_dir=str(DATA), **options)
    return PdfReader(doc.to_bytes())


def places(html: str, page: int = 0, **options) -> dict:
    """Where each piece of text starts: x, and y from the top of the page. Letters are 6 points wide, lines 12 high."""
    return {c.text.strip(): (round(c.x, 1), round(300 - c.y, 1))
            for c in render(html, **options).extract_chunks(page) if c.text.strip()}


def sample(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    doc.add_html((DATA / "floats.html").read_text(encoding="utf-8"), base_dir=str(DATA), width=420, height=595,
                 margin=36, size=11, fonts={"Complex": TrueTypeFont.open(DATA / "font-complex.ttf")})
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == FLOATS_SHA256
    assert hashlib.sha256(sample(tagged=True)).hexdigest() == FLOATS_TAGGED_SHA256


def test_text_flows_around():
    words = " ".join(["abcdefghi"] * 13)
    chunks = render(f"<div>{IMAGE}{words}</div>").extract_chunks(0)
    # Two words of nine letters fit beside the image, on the five lines it is next to; then three do.
    assert [(round(c.x), len(c.text.split())) for c in chunks] == [(110, 2)] * 5 + [(50, 3)]


def test_sides_and_clear():
    at = places('<div><span style="float: left">L</span><span style="float: right">R</span>text'
                '<br clear="all">below</div>')
    assert [at[k][0] for k in ("L", "R", "text", "below")] == [50, 244, 56, 50]
    assert at["L"][1] == at["R"][1] == at["text"][1] == round(at["below"][1] - 12, 1)
    at = places(f'<div>{IMAGE}</div><p style="clear: left">after</p>')
    first = places("<div>after</div>")["after"][1]
    assert at["after"] == (50, first + 60)
    at = places(f'<div>{IMAGE}</div><div style="clear: both"></div><p>after</p>')
    assert at["after"] == (50, first + 60 + 10)  # and the paragraph's margin
    at = places(f'<div style="overflow: hidden">{IMAGE}</div><div>after</div>')
    assert at["after"] == (50, first + 60)
    at = places(f'<div dir="rtl"><span style="float: inline-start">S</span></div>')
    assert at["S"][0] == 244


def test_columns():
    at = places('<div style="float: left; width: 50%">one</div><div style="float: left; width: 50%">two</div>'
                '<div style="float: left; width: 50%">three</div>')
    assert (at["one"][0], at["two"][0], at["three"][0]) == (50, 150, 50)
    assert at["one"][1] == at["two"][1] == round(at["three"][1] - 12, 1)
    at = places('<div style="float: left; width: 50%; padding: 10pt">one</div>'
                '<div style="float: left; width: 50%; padding: 10pt; box-sizing: border-box">two</div>')
    assert at["two"][0] == 60  # the padding is added to the width of the first: they do not fit


def test_blocks_beside_floats():
    text = " ".join(["word"] * 60)
    chunks = render(f'{IMAGE}<div style="overflow: hidden">{text}</div>').extract_chunks(0)
    assert {round(c.x) for c in chunks} == {110}  # a column of its own
    at = places(f"{IMAGE}<table><tr><td>cell</td></tr></table>")
    assert at["cell"][0] == 113
    at = places(f'{IMAGE}<table width="250"><tr><td>cell</td></tr></table>')
    assert at["cell"][0] == 53  # below: it is too wide


def test_pages():
    # A float that does not fit starts a page, and the line it is in goes with it.
    html = "<div>" + "line<br>" * 12 + f"here {IMAGE} and on</div>"
    reader = render(html)
    assert len(reader.pages) == 2 and "here" not in reader.extract_text(0)
    assert {round(c.x) for c in reader.extract_chunks(1)} == {110}
    # One that is higher than a page is a block, on as many pages as it needs.
    reader = render('<div style="float: right; width: 50%">' + "line<br>" * 40 + "end</div><p>after</p>")
    assert len(reader.pages) == 3
    assert {round(c.x) for c in reader.extract_chunks(0)} == {150}
    assert reader.extract_text(2).split()[-2:] == ["end", "after"]


def test_drawn_over_backgrounds():
    doc = Document()
    page = doc.add_html('<div style="background: #00f"><div style="float: left; background: #f00">x</div>'
                        "<p>a</p><p>b</p></div>", width=300, height=300, margin=50)
    data = page.content.data
    assert data[:data.index(b"1 0 0 rg")].count(b"0 0 1 rg") == 2  # the strips beside it


def test_tagged():
    reader = render(f'<p>one <a href="https://example.org/"><span style="float: right">two</span></a> three</p>',
                    tagged=True)
    root = reader.structure()[0]
    kids = list(root.children)
    assert sorted(reader.structure_text(k).split() for k in kids) == [["one", "three"], ["two"]]
    assert len(reader.resolve(reader.pages[0]["Annots"])) == 1


def test_narrow_tables():
    # They used to be refused: "a column is too narrow for the padding".
    assert "x" in render('<table width="4"><tr><td>x</td></tr></table>').extract_text(0)


@pytest.mark.parametrize("html", [
    '<div style="float: left">' * 190 + "x " * 1000,
    '<div style="float: left; width: 90%">' * 190 + "x " * 5000,
    IMAGE * 2000,
    IMAGE + "\u0628" * 20000,
    "<p>" + 'word <span style="float: right">f</span> ' * 2000,
])
def test_large_input(html):
    start = time.monotonic()
    render(html)
    assert time.monotonic() - start < 20
