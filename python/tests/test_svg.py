"""SVG drawn as PDF vector graphics: the shared samples, and hostile input."""

import hashlib
import time
from pathlib import Path

import pytest

from pdflib import Document, Editor, PdfReader, Svg
from pdflib.svg import MAX_WORK, _color, _path_data, _transform

SAMPLES = Path(__file__).parents[2] / "testdata" / "svg"
NAMES = ["basics", "paths", "viewports", "paint", "images", "text"]

#: The same bytes in the Java and .NET suites.
SAMPLES_SHA256 = "67142fd217cee8cdf845a1b5e36f02ad7463dc2812789285c6bbab41dc8138aa"


def samples_document() -> bytes:
    doc = Document()
    for name in NAMES:
        svg = Svg.open(SAMPLES / f"{name}.svg")
        page = doc.add_page(svg.width + 72, svg.height + 72)
        page.draw_svg(svg, 36, 36)
    page = doc.add_page()
    page.draw_svg(Svg.open(SAMPLES / "basics.svg"), 72, 400, width=300)
    page.draw_svg(Svg.open(SAMPLES / "viewports.svg"), 72, 100, width=200, height=200)
    return doc.to_bytes()


def test_samples_are_identical_across_languages():
    assert hashlib.sha256(samples_document()).hexdigest() == SAMPLES_SHA256


def test_size_and_text():
    svg = Svg.open(SAMPLES / "basics.svg")
    assert (svg.width, svg.height) == (150.0, 90.0)  # 200 × 120 CSS pixels
    assert (Svg('<svg viewBox="0 0 40 20"/>').width, Svg('<svg viewBox="0 0 40 20"/>').height) == (30.0, 15.0)
    assert Svg('<svg width="2in" viewBox="0 0 40 20"/>').height == 72.0
    assert (Svg("<svg/>").width, Svg("<svg/>").height) == (225.0, 112.5)  # 300 × 150
    reader = PdfReader(samples_document())
    text = reader.extract_text(0)
    assert "Hello" in text and "SVG" in text and "&lol;" in text  # the DTD's entity is not expanded
    assert "middle, serif" in reader.extract_text(5)


def test_draws_on_edited_pages():
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).draw_svg(Svg.open(SAMPLES / "paint.svg"), 100, 100, height=144)
    out = PdfReader(editor.to_bytes())
    assert out.pages[0]["Resources"] is not None


def test_bad_documents():
    for text, message in [
        ("<svg><g></svg>", "not well-formed"),
        ("<svg", "not well-formed"),
        ("<html/>", "not <svg>"),
        ("", "no document element"),
        ("<svg/><svg/>", "more than one document element"),
        ("<svg a=1/>", "unquoted"),
        ("<svg width='0'/>", None),
    ]:
        if message is None:
            Svg(text)  # a zero width is ignored, as if it were not given
            continue
        with pytest.raises(ValueError, match=message):
            Svg(text)
    with pytest.raises(ValueError, match="UTF-8"):
        Svg(b"<svg>\xff</svg>")
    with pytest.raises(ValueError, match="encoding"):
        Svg(b'<?xml version="1.0" encoding="Shift_JIS"?><svg/>')
    assert Svg(b'<?xml version="1.0" encoding="ISO-8859-1"?><svg width="10" height="10"/>').width == 7.5
    with pytest.raises(ValueError, match="deep"):
        Svg("<svg>" + "<g>" * 200 + "</g>" * 200 + "</svg>")
    with pytest.raises(ValueError, match="positive"):
        Document().add_page().draw_svg(Svg("<svg/>"), 0, 0, width=-1)
    with pytest.raises(TypeError):
        Document().add_page().draw_svg("<svg/>", 0, 0)


def test_use_cannot_run_away():
    # Ten levels of ten uses each would draw 10^10 rectangles.
    parts = ['<svg xmlns:x="http://www.w3.org/1999/xlink"><defs><rect id="l0" width="1" height="1"/>']
    for level in range(1, 11):
        uses = "".join(f'<use x:href="#l{level - 1}"/>' for _ in range(10))
        parts.append(f'<g id="l{level}">{uses}</g>')
    parts.append('</defs><use href="#l10"/></svg>')
    with pytest.raises(ValueError, match=str(MAX_WORK)):
        Svg("".join(parts))
    # Many rules that each match many elements.
    rules = ".a{fill:red}" * 20000
    with pytest.raises(ValueError, match=str(MAX_WORK)):
        Svg("<svg><style>" + rules + "</style>" + '<rect class="a" width="1" height="1"/>' * 20000 + "</svg>")
    # A use of itself or of a group it is in draws nothing; one of another, in turn, stops at a depth.
    looping = ('<svg><g id="a"><rect width="5" height="5"/><use href="#a"/></g><use id="u" href="#u"/>'
               '<g id="b"><use href="#c"/></g><g id="c"><use href="#b"/><rect width="1" height="1"/></g></svg>')
    page = Document().add_page()
    page.draw_svg(Svg(looping), 0, 0)
    assert page.content.data.count(b" re") + page.content.data.count(b" m") < 200


def test_long_texts_are_quick():
    start = time.perf_counter()
    Svg('<svg a="' + "&" * 1_500_000 + '"/>')  # nothing is a reference, and none ends
    Svg("<svg>" + "<!x>" * 500_000 + "</svg>")
    # An element with many classes, tried against many rules; and one rule that wants many of many elements.
    names = " ".join(f"a{i}" for i in range(40_000))
    Svg(f'<svg><style>{".a0.z{fill:red}" * 2000}</style><g class="{names}"/></svg>')
    with pytest.raises(ValueError, match=str(MAX_WORK)):
        Svg("<svg><style>" + ".a" * 200_000 + "{fill:red}</style>" + "<g class='a'/>" * 1000 + "</svg>")
    assert time.perf_counter() - start < 10
    # References are still found where they end: at most 11 characters after the ampersand.
    text = Svg('<svg a="&#x000041;&lt;&#0000000065;&#00000000065;&;&x<>"/>')._root.attrs["a"]
    assert text == "A<A&#00000000065;&;&x<>"


def test_paths_and_values():
    before_arc = "M10 10 20 20h5v5zl1 1 m0 0 c1 1 2 2 3 3s4 4 5 5q1 1 2 2t3 3"
    path = _path_data(before_arc + "a5 5 0 0 1 10 0 L x")  # stops at the error
    assert path[0] == ("M", 10, 10) and path[1] == ("L", 20, 20) and ("Z",) in path
    start = _path_data(before_arc)[-1][-2:]
    assert path[-1][-2:] == (start[0] + 10, start[1]) and len(path) == len(_path_data(before_arc)) + 2
    assert _path_data("L 1 1") == []  # a path starts with a moveto
    assert _path_data("M0 0 A10 10 0 1100 20") == _path_data("M0 0 A10 10 0 1 1 0 20")  # packed flags
    assert _color("rebeccapurple") == (0x66 / 255, 0x33 / 255, 0x99 / 255, 1.0)
    assert _color("#abc") == _color("#aabbcc") and _color("#0f08")[3] == 0x88 / 255
    assert _color("rgb(100%, 0%, 50%)") == (1.0, 0.0, 0.5, 1.0)
    assert _color("hsl(120, 100%, 50%)") == (0.0, 1.0, 0.0, 1.0)
    assert _color("bogus") is None and _color("#12") is None
    assert _transform("translate(10) scale(2)") == (2.0, 0.0, 0.0, 2.0, 10.0, 0.0)
    assert _transform("rotate(90)") == (0.0, 1.0, -1.0, 0.0, 0.0, 0.0)
    assert _transform("skewX(90)") is None and _transform("scale(") is None
    # Arcs too large or too small to work out are lines.
    assert _path_data("M0 0 A1e-300 1e-300 0 0 1 10 0")[1][0] == "L"
    assert _path_data("M-1e308 0 A1 1 0 0 1 1e308 0")[1][0] == "L"
