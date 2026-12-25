import base64
import hashlib
import io
from pathlib import Path

import pypdf
import pytest
from pypdf.generic import IndirectObject

from pdflib import Document, PdfReader, TrueTypeFont
from pdflib.html import _color, _decode, _length, _parse, _Rule, _stylesheet

DATA = Path(__file__).resolve().parents[2] / "testdata"

# testdata/sample.html laid out the same way in the Java and .NET suites.
HTML_SHA256 = "eac13f20b0f3de3d68906e83c3e22c90a9bcb7388d0c817649bd56143070eb55"
HTML_TAGGED_SHA256 = "c4d27e1ca7f5393c284f50655e20b88ed781a34c74d1b7c7a1413d9073246f61"


def sample(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    html = (DATA / "sample.html").read_text(encoding="utf-8")
    doc.add_html(html, base_dir=str(DATA), fonts={"PdfLib Test": TrueTypeFont.open(DATA / "font.ttf")})
    return doc.to_bytes()


def render(html: str, **options) -> bytes:
    doc = Document()
    doc.add_html(html, **options)
    return doc.to_bytes()


def text(data: bytes) -> list[str]:
    reader = PdfReader(data)
    return [reader.extract_text(i) for i in range(len(reader.pages))]


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == HTML_SHA256
    assert hashlib.sha256(sample(tagged=True)).hexdigest() == HTML_TAGGED_SHA256


def test_sample_pages_and_text():
    pages = text(sample())
    assert len(pages) == 5
    first = pages[0]
    assert first.startswith("HTML & CSS sample\nText in bold, italic, both")
    assert "H2O and E = mc2" in first
    assert "not shown" not in first and "Nor this" not in first
    for line in ["• First item", "– Nested one", "7. Seven", "20. Twenty", "21. Twenty-one", "b. Beta",
                 "IV. Four", "        with a tab, <tags> and   spaces", "  pre by CSS  ",
                 "[missing image] missing, [outside] outside the folder, and [bad data]"]:
        assert line in first, line
    assert "Entities: < > \" ' © éèç € © © &unknown; &amp ? —… Whitespace collapses across lines." in pages[1]
    assert pages[2].startswith("Tables\nA table caption\nName Square Marks\nRow 1 1 x")
    assert pages[3].startswith("Name Square Marks\n")  # the header row again
    assert "Total, spanning two columns —" in pages[3]
    assert pages[4] == "Last chapter\nThe end. Back to the top or the tables."


def test_sample_with_pypdf():
    pdf = pypdf.PdfReader(io.BytesIO(sample()))
    assert pdf.metadata.title == "The HTML sample"
    links = []
    for number, page in enumerate(pdf.pages):
        for annot in page.get("/Annots", []):
            a = annot.get_object()
            if "/A" in a:
                links.append((number, a["/A"]["/URI"]))
            else:
                target = a["/Dest"][0]
                links.append((number, [p.indirect_reference for p in pdf.pages].index(target)))
    # "#nowhere" has no anchor, so it is no link; the URI is percent-encoded
    assert links == [(0, "https://example.com/a%20path?q=%C3%BC"), (0, 4), (4, 0), (4, 2)]
    def titles(items):
        return [titles(i) if isinstance(i, list) else i.title for i in items]

    assert titles(pdf.outline) == ["HTML & CSS sample", ["Third level", ["Fourth", ["Fifth", ["Sixth"]]], "Tables",
                                                         "Last chapter"]]
    images = [len(page["/Resources"].get("/XObject", {})) for page in pdf.pages]
    assert images == [2, 0, 0, 0, 0]
    found = PdfReader(sample()).images(0)
    assert [(i.width, i.height, i.format) for i in found] == [(16, 8, "jpg"), (8, 8, "jpg")]
    assert found[1].data == (DATA / "gray.jpg").read_bytes()


def test_tagged_structure():
    pdf = pypdf.PdfReader(io.BytesIO(sample(tagged=True)))

    def walk(ref):
        e = ref.get_object()
        kids = e.get("/K", [])
        kids = list(kids) if isinstance(kids, list) else [kids]
        out = [walk(k) for k in kids if isinstance(k, IndirectObject) and "/S" in k.get_object()]
        return str(e["/S"])[1:], out

    root = walk(pdf.trailer["/Root"]["/StructTreeRoot"].raw_get("/K"))
    tags = [k[0] for k in root[1]]
    assert tags[:4] == ["H1", "P", "P", "P"]
    lists = [k for k in root[1] if k[0] == "L"]
    assert [kid[0] for kid in lists[0][1]] == ["LI", "LI", "LI"]
    assert [kid[0] for kid in lists[0][1][0][1]] == ["Lbl", "LBody"]
    assert "BlockQuote" in tags and "Table" in tags and "H2" in tags and "H6" in tags

    def find(node, tag):
        if node[0] == tag:
            yield node
        for kid in node[1]:
            yield from find(kid, tag)

    figures = list(find(root, "Figure"))
    assert len(figures) == 2


def test_parser_closes_elements():
    p = _parse("<p>one<p>two<ul><li>a<li>b</ul><table><tr><td>1<td>2<tr><td>3</table>")
    body = p.root.kids
    assert [n.tag for n in body] == ["p", "p", "ul", "table"]
    assert [li.kids for li in body[2].kids] == [["a"], ["b"]]
    rows = body[3].kids
    assert [[c.kids for c in r.kids] for r in rows] == [[["1"], ["2"]], [["3"]]]


def test_parser_raw_text_and_comments():
    p = _parse("<style>p > b { x }</style><script>if (a < b) { </p> }</script><!-- <p>no --><title> A  B </title>"
               "<pre>\nkept\n</pre><x y='1' z=2 w>t</x></br>")
    assert p.styles == ["p > b { x }"]
    assert p.title == "A B"
    tags = [n.tag if not isinstance(n, str) else n for n in p.root.kids]
    assert tags == ["style", "script", "title", "pre", "x", "br"]
    assert p.root.kids[3].kids == ["kept\n"]
    assert p.root.kids[4].attrs == {"y": "1", "z": "2", "w": ""}


def test_entities():
    assert _decode("&amp;&lt;&#65;&#x42;&eacute;&nbsp;&bogus;&amp&#0;&#xD800;") == "&<ABé &bogus;&amp��"


def test_css():
    rules: list[_Rule] = []
    _stylesheet("/* c */ p, .a, #b, td.c.d, div p { color: red ! important; x } @media x { p { y: 1 } } "
                "@import 'x'; ul { margin: 1pt }", rules)
    assert [(r.tag, r.ids, r.classes) for r in rules] == [("p", [], []), (None, [], ["a"]), (None, ["b"], []),
                                                           ("td", [], ["c", "d"]), ("ul", [], [])]
    assert rules[0].declarations == [("color", "red")]
    assert rules[3].specificity > rules[1].specificity > rules[0].specificity


def test_colors_and_lengths():
    assert _color("#f00") == (1.0, 0.0, 0.0)
    assert _color("#00ff00") == (0.0, 1.0, 0.0)
    assert _color("rgb(0, 0, 255)") == (0.0, 0.0, 1.0)
    assert _color("rgb(100%, 50%, 0%)") == (1.0, 0.5, 0.0)
    assert _color("Navy") == (0.0, 0.0, 128 / 255)
    assert _color("nonsense") is None and _color("#12") is None
    assert _length("16px", 12, 12) == 12.0
    assert _length("2em", 10, 12) == 20.0
    assert _length("1in", 10, 12) == 72.0
    assert _length("1rem", 10, 12) == 12.0
    assert _length("auto", 10, 12) is None


def test_page_breaks_and_margins():
    data = render("<p>one</p><p style='page-break-before: always'>two</p><div style='break-after: page'>three</div>",
                  margin=(10, 20, 30, 40), width=300, height=200)
    reader = PdfReader(data)
    assert [reader.extract_text(i) for i in range(len(reader.pages))] == ["one", "two\nthree"]
    chunks = reader.extract_chunks(0)
    assert chunks[0].x == 40.0
    assert [v.value for v in reader.pages[0]["MediaBox"]] == [0, 0, 300, 200]


def test_long_documents_flow_over_pages():
    pages = text(render("".join(f"<p>Paragraph {i}</p>" for i in range(100))))
    assert len(pages) > 2
    assert "\n".join(pages).split("\n") == [f"Paragraph {i}" for i in range(100)]


def test_fonts_by_family():
    font = TrueTypeFont.open(DATA / "font.ttf")
    data = render("<p style=\"font-family: 'My Font', serif\">Hello</p><p style='font-family: monospace'>x</p>"
                  "<p><b>b</b></p>", fonts={"My Font": font}, font="Times")
    pdf = pypdf.PdfReader(io.BytesIO(data))
    fonts = [str(f.get_object()["/BaseFont"]) for f in pdf.pages[0]["/Resources"]["/Font"].values()]
    assert len(fonts) == 3 and fonts[0].endswith("+PdfLibTest-Regular") and fonts[1:] == ["/Courier", "/Times-Bold"]


def test_images_stay_in_base_dir(tmp_path):
    (tmp_path / "inside").mkdir()
    (tmp_path / "inside" / "a.jpg").write_bytes((DATA / "gray.jpg").read_bytes())
    (tmp_path / "secret.jpg").write_bytes((DATA / "gray.jpg").read_bytes())
    html = "<img src='a.jpg' alt='A'><img src='../secret.jpg' alt='S'><img src='%61.jpg' alt='P'>"
    data = render(html, base_dir=str(tmp_path / "inside"))
    assert len(PdfReader(data).images(0)) == 1  # a.jpg (stored once, drawn twice)
    assert PdfReader(data).extract_text(0) == "S"
    assert text(render(html)) == ["ASP"]  # no base directory: no files


def test_links_cannot_lead_out_of_base_dir(tmp_path):
    inside = tmp_path / "inside"
    inside.mkdir()
    (inside / "a.jpg").write_bytes((DATA / "gray.jpg").read_bytes())
    (tmp_path / "secret.jpg").write_bytes((DATA / "gray.jpg").read_bytes())
    try:
        (inside / "up").symlink_to(tmp_path, target_is_directory=True)
        (inside / "s.jpg").symlink_to(tmp_path / "secret.jpg")
        (inside / "ok.jpg").symlink_to(inside / "a.jpg")
    except OSError:
        pytest.skip("symbolic links cannot be made here")
    html = "<img src='up/secret.jpg' alt='L'><img src='s.jpg' alt='F'><img src='ok.jpg' alt='K'>"
    data = render(html, base_dir=str(inside))
    assert len(PdfReader(data).images(0)) == 1
    assert text(data) == ["LF"]


def test_bad_image_sources_show_their_alt_text(tmp_path):
    # A null byte in a path, and an image of a kind that cannot be embedded (a 12-bit JPEG).
    jpeg12 = base64.b64encode(bytes.fromhex("ffd8ffc0000b0c0002000301000000ffda")).decode()
    html = f"<img src='%00' alt='N'><img src='a%00b.jpg' alt='M'><img src='data:image/jpeg;base64,{jpeg12}' alt='J'>"
    assert text(render(html, base_dir=str(tmp_path))) == ["NMJ"]


def test_bad_arguments():
    with pytest.raises(ValueError):
        render("<p>x", margin=(1, 2, 3))
    with pytest.raises(ValueError):
        render("<p>x", margin=500)
    with pytest.raises(ValueError):
        render("<p>x", size=0)
    with pytest.raises(ValueError):
        render("<p>x", fonts={"x": []})
    with pytest.raises(TypeError):
        render(b"<p>x")  # type: ignore[arg-type]


def test_hostile_input_is_bounded():
    deep = "<div>" * 5000 + "deep" + "</div>" * 5000
    assert text(render(deep)) == ["deep"]
    assert text(render("<b>" * 3000 + "bold")) == ["bold"]
    # an unfinished tag at the end is dropped, as browsers do
    assert [t.replace("\n", "") for t in text(render("<p>&#99999999999;<" + "<" * 100 + "a"))] == ["?" + "<" * 100]
    # thousands of rules and elements: each element is tried only against the rules that may apply to it
    sheet = "".join(f".c{i}, #i{i} {{ font-weight: bold }}" for i in range(20000))
    page = "<style>" + "@x;" * 300000 + sheet + "</style>" + "".join(f"<p class=c{i}>x" for i in range(2000))
    assert text(render(page))[0].startswith("x\nx\n")
    # rules that all apply to every element are refused before anything is drawn
    document = Document()
    with pytest.raises(ValueError, match="steps to apply"):
        document.add_html("<style>" + "p{color:red}" * 10000 + "</style>" + "<p>x" * 5000)
    assert not document.pages
    # a weight with more digits than Python's int() takes
    assert text(render('<p style="font-weight: ' + "0" * 5000 + '700">heavy</p>')) == ["heavy"]


def test_tables_with_far_more_columns_than_cells_are_refused():
    for page in (
            "<table border=1><tr><td colspan=1000>a" + "<tr><td>b" * 2000 + "</table>",  # empty cells
            "<table><tr>" + "<td colspan=1000>" * 10000 + "</table>",  # columns
            "<table><tr>" + "<td colspan=1000 rowspan=60000>" * 100 + "<tr>" * 1000 + "</table>",  # rows of many columns
            # tables that are only measured, to place others next to them
            "<div style='float:left'><table><tr><td colspan=1000>a" + "<tr><td>b" * 1200 + "</table></div>"):
        with pytest.raises(ValueError, match="steps beyond their cells"):
            render(page)
    # the usual ways to write a cell that spans every column
    usual = render("<table border=1><tr><td colspan=100>title" + "<tr><td>a<td>b<td>c" * 300 + "</table>")
    assert text(usual)[0].startswith("title\nabc\nabc\n")
