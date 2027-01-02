import hashlib
import time
from pathlib import Path

import pytest
from test_html_floats import places, render

from pdflib import Document, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# testdata/boxes.html laid out the same way in the Java and .NET suites.
BOXES_SHA256 = "556a720917d781cfa4d76d3a008876175e486c29211ef368ee42aba65702749d"
BOXES_TAGGED_SHA256 = "27db68867c3ce1ccd97de874eb679b5c4bc0882ba3f8ab4b38f00d7137210586"


def sample(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    doc.add_html((DATA / "boxes.html").read_text(encoding="utf-8"), base_dir=str(DATA), width=420, height=595,
                 margin=36, size=11, fonts={"Complex": TrueTypeFont.open(DATA / "font-complex.ttf")})
    return doc.to_bytes()


def drawn(html: str, tagged: bool = False) -> list[list[str]]:
    """The lines of each page's content."""
    doc = Document()
    doc.tagged = tagged
    doc.add_html(html, width=300, height=300, margin=50, size=10, font="Courier")
    return [page.content.data.decode("latin-1").splitlines() for page in doc.pages]


def below(found: dict, a: str, b: str) -> float:
    return round(found[b][1] - found[a][1], 1)


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == BOXES_SHA256
    assert hashlib.sha256(sample(tagged=True)).hexdigest() == BOXES_TAGGED_SHA256


def test_border_and_padding():
    found = places('<div>a</div><div style="border: 4pt solid; padding: 6pt 8pt">b</div><div>c</div>')
    assert found["b"] == (62, found["a"][1] + 12 + 10)
    assert found["c"] == (50, found["b"][1] + 12 + 10)
    page = drawn('<div style="border: 4pt solid #f00; padding: 6pt 8pt; background: #00f">b</div>')[0]
    # The background and a ring, before the text.
    assert page[:8] == ["q", "0 0 1 rg", "50 218 200 32 re", "f", "1 0 0 rg", "50 218 200 32 re",
                        "54 222 192 24 re", "f*"]


def test_margins_collapse_through_backgrounds_only():
    plain = places('a<div style="background: #eee"><p style="margin: 20pt 0">b</p></div><p style="margin: 5pt 0">c</p>')
    assert [below(plain, "a", k) for k in "bc"] == [32, 64]
    assert "50 206 200 12 re" in drawn('a<div style="background: #eee"><p style="margin: 20pt 0">b</p></div>')[0]
    for style in ("border: 1pt solid", "padding: 1pt"):
        inside = places(f'a<div style="{style}"><p style="margin: 20pt 0">b</p></div><p style="margin: 5pt 0">c</p>')
        assert [below(inside, "a", k) for k in "bc"] == [33, 71]
    hidden = places('a<div style="overflow: hidden"><p style="margin: 20pt 0">b</p></div>'
                    '<p style="margin: 5pt 0">c</p>')
    assert [below(hidden, "a", k) for k in "bc"] == [32, 69]


@pytest.mark.parametrize("style, x", [
    ("width: 100pt; margin: 0 auto", 100), ("width: 100pt; margin-left: auto", 150),
    ("width: 50%; margin-left: auto", 150),
    ("max-width: 100pt; margin: auto", 100), ("width: 10pt; min-width: 100pt; margin: auto", 100),
    ("width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto", 140),
    ("width: 100pt; border: 5pt solid; padding: 5pt; margin-left: auto; box-sizing: border-box", 160),
    ("width: 1000pt; margin: auto", 50), ("width: 100pt; direction: rtl; text-align: left", 50),
])
def test_widths(style, x):
    assert places(f'<div style="{style}">b</div>')["b"][0] == x


def test_right_to_left():
    # What a block is in says at which side it is.
    assert places('<div dir="rtl"><div dir="ltr" style="width: 100pt">b</div></div>')["b"][0] == 150
    assert places('<div dir="rtl" style="border-inline-start: 10pt solid">b</div>')["b"][0] == 234


@pytest.mark.parametrize("style, height", [
    ("height: 40pt", 40), ("min-height: 40pt", 40), ("height: 5pt", 12), ("height: 40pt; padding: 3pt", 46),
    ("height: 40pt; padding: 3pt; box-sizing: border-box", 40), ("height: 20pt; min-height: 30pt", 30),
])
def test_heights(style, height):
    empty = places(f'<div>a</div><div style="{style}"></div><div>c</div>')
    found = places(f'<div>a</div><div style="{style}">b</div><div>c</div>')
    assert below(found, "a", "c") == 12 + height
    assert below(empty, "a", "c") == 12 + (height if height != 12 else 5)


def test_page_breaks():
    lines = "<br>".join(["x"] * 30)
    pages = drawn(f'<div style="border: 4pt solid #f00; background: #00f">{lines}</div><p>after</p>')
    # 16 lines fit on the first page, under the upper border; the sides go on, and the lower border is at the end.
    assert [sum("Tj" in line for line in page) for page in pages] == [16, 15]
    assert pages[0][2] == "50 50 200 200 re"
    assert pages[1][2] == "50 78 200 172 re"
    assert pages[0].count("f") == pages[1].count("f") == 4  # the background and three borders each


def test_kinds_of_borders():
    def one(style):
        return drawn(f'<div style="{style}">x</div>')[0]
    assert one("border: 3pt double #f00").count("f*") == 2
    assert one("border: 3pt dashed #f00").count("S") == 4
    assert one("border: 3pt dashed #f00; border-radius: 9pt").count("S") == 1
    assert one("border: 3pt groove #f00").count("f*") == 1  # drawn as solid
    assert one("border: solid; border-color: #f00 #0f0 #00f #fff").count("f") == 4
    assert sum(line.endswith(" c") for line in one("background: #f00; border-radius: 5pt")) == 4
    for nothing in ("border: 0", "border: none", "border: hidden 3pt", "border-width: 3pt",
                    "border: 3pt solid transparent", "border: 3pt solid nocolor", "border: -3pt solid", "border: 1 2 3 4 5", "border-radius: 3pt"):
        assert not {"f", "f*", "S"} & set(one(nothing))


def test_colors_with_alpha():
    def fill(color):
        return [line for line in drawn(f'<div style="background: {color}">x</div>')[0] if line.endswith(" rg")][:1]
    assert fill("rgba(255, 0, 0, .5)") == fill("rgb(100% 0% 0% / 50%)") == ["1 0.5 0.5 rg"]
    assert fill("rgb(0, 0, 255)") == ["0 0 1 rg"]
    assert "1 0 0 rg" in drawn('<div style="border: 1pt solid rgb(255, 0, 0)">x</div>')[0]
    assert fill("#f000") == fill("#ff000000") == fill("rgba(1, 2, 3, 0)") == fill("transparent")
    assert fill("#f00f") == fill("#ff0000ff") == ["1 0 0 rg"]


def test_rules():
    plain = drawn("<hr>")[0]
    assert drawn('<hr align="left">')[0] == plain  # and not a float
    assert sum("re" in line for line in plain) == 0 and "S" in plain
    assert "50 246 200 4 re" in drawn('<hr style="border: 0; margin: 0; height: 4pt; background: red">')[0]
    assert "100 246 100 4 re" in drawn('<hr width="50%" style="margin: 0 auto; height: 4pt; background: red">')[0]


def test_tagged():
    # Boxes are artifacts, outside the text they are around.
    page = drawn('<div style="border: 4pt solid; background: #eee">b</div>', tagged=True)[0]
    assert page[0] == "/Artifact BMC"
    assert page.index("EMC") < page.index("BT")


@pytest.mark.parametrize("html", [
    '<div style="border: 1px solid; padding: 1px">' * 190 + "x " * 3000,
    '<div style="border: 1px solid; background: #eee; margin: 3px">' * 190 + "<p>x</p>" * 300,
    '<div style="border: 3px dashed; border-radius: 50%"></div>' * 5000,
    '<div style="border: 99999px solid; padding: 99999px; margin: 99999px">x</div>' * 50,
    '<div style="display: flex; border: 1px solid">' * 30 + "x " * 2000,
])
def test_large_input(html):
    started = time.perf_counter()
    render(html)
    assert time.perf_counter() - started < 20


def test_everything_stays_on_the_page():
    for style in ("border: 500pt solid", "padding: 500pt", "margin: 500pt", "width: 1pt; border: 500pt double"):
        x, y = places(f'<div style="{style}">b</div>')["b"]
        assert 50 <= x <= 250 and 50 <= y <= 250
