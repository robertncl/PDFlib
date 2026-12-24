import hashlib
from pathlib import Path

from pdflib import Document, PdfReader, Table, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# testdata/rtl.html laid out the same way in the Java and .NET suites.
RTL_SHA256 = "15788828d8038aba35948f65e4bbc26f113ef87e74ec3c3b44f146dd6bfde731"
RTL_TAGGED_SHA256 = "0c0aaa83c273c4644ff50f8397d6d9a93c7fc2ed86d2be2beb047d821069eb3f"


def render(html: str, **options) -> Document:
    doc = Document()
    doc.add_html(html, fonts={"Complex": TrueTypeFont.open(DATA / "font-complex.ttf")}, **options)
    return doc


def sample(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    doc.add_html((DATA / "rtl.html").read_text(encoding="utf-8"), base_dir=str(DATA), width=420, height=595, margin=36,
                 fonts={"Complex": TrueTypeFont.open(DATA / "font-complex.ttf")})
    return doc.to_bytes()


def chunks(html: str, **options):
    """The text drawn on one line, from left to right, with where each piece starts."""
    found = PdfReader(render(html, **options).to_bytes()).extract_chunks(0)
    return sorted((round(c.x, 2), c.text) for c in found if c.text.strip())


def seen(html: str) -> str:
    return "".join(text for _, text in chunks(html)).replace(" ", "")


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == RTL_SHA256
    assert hashlib.sha256(sample(tagged=True)).hexdigest() == RTL_TAGGED_SHA256


def test_order_of_styles():
    # Helvetica: each letter is one place, and the direction comes from the markup alone.
    assert seen('<p dir="rtl">one <b>two</b> 3.</p>') == ".onetwo3"
    assert seen('<p dir="rtl"><bdi>one!</bdi> <bdi>two</bdi></p>') == "twoone!"
    assert seen('<p><bdo dir="rtl">abc</bdo> d</p>') == "cbad"
    assert seen('<p dir="rtl"><span dir="ltr">a.</span><span dir="ltr">b.</span></p>') == "b.a."
    assert seen('<p style="unicode-bidi: bidi-override; direction: rtl">ab<br>cd</p>'.replace("<br>", "")) == "dcba"
    assert seen('<p dir="rtl">(a)</p>') == "(a)"  # brackets are mirrored


def test_alignment_and_boxes():
    left, right = 54, 595.28 - 54
    line = 'style="font-family: Courier; font-size: 10pt"'
    assert chunks(f"<p {line}>abc</p>")[0][0] == left
    assert abs(chunks(f'<p dir="rtl" {line}>abc</p>')[0][0] - (right - 18)) < 0.02
    assert chunks(f'<p dir="rtl" align="left" {line}>abc</p>')[0][0] == left
    assert chunks(f'<div dir="rtl"><p {line[:-1]}; text-align: end">abc</p></div>')[0][0] == left
    item, marker = chunks(f'<ol dir="rtl" {line}><li>abc</ol>')
    assert item[1] == "abc" and abs(item[0] - (right - 30 - 18)) < 0.02  # indented on the right
    assert marker[1] == ".1" and abs(marker[0] - (right - 30 + 5)) < 0.02
    a, b = chunks('<table dir="rtl"><tr><td>first<td>second</table>')
    assert (a[1], b[1]) == ("second", "first")


def test_words_break_and_join_across_styles():
    # A word in two styles keeps its joined forms, so it is as wide as in one.
    def width(html: str) -> float:
        found = PdfReader(render(html, font="Complex").to_bytes()).extract_chunks(0)
        return max(c.end_x for c in found) - min(c.x for c in found)

    assert abs(width("<p dir=rtl>ململ</p>") - width("<p dir=rtl>مل<b>مل</b></p>")) < 0.02
    text = PdfReader(render("<p dir=rtl>" + "ململ" * 40 + "</p>", font="Complex", width=300).to_bytes()).extract_text(0)
    assert text.count("\n") >= 1 and text.replace("\n", "") == "ململ" * 40


def test_characters_the_font_does_not_have():
    assert "?" in seen('<p dir="rtl">ab\u05d0</p>')
    assert seen("<p>a&lrm;b&zwj;c</p>") == "abc"


def test_tables_from_right_to_left():
    doc = Document()
    table = Table([1, 3], rtl=True)
    table.add_row(["one", "two"])
    doc.add_table(table, 100, 700, 200)
    found = {c.text: c.x for c in PdfReader(doc.to_bytes()).extract_chunks(0)}
    assert abs(found["one"] - 254) < 0.02 and abs(found["two"] - 104) < 0.02
