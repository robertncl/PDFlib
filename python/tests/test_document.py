import hashlib
import io

import pytest

from pdflib import ContentBuilder, Document, PageSize, PdfName, PdfReader, standard_font
from pdflib.document import wrap_text

TEXT = ("The quick brown fox jumps over the lazy dog. " * 3
        + "Supercalifragilisticexpialidocious-extraordinarily-long-word")


def sample_document():
    """Built the same way in the Java and .NET suites; see SAMPLE_SHA256."""
    doc = Document()
    doc.info.title = "Sample"
    doc.info.author = "pdflib tests"
    p1 = doc.add_page(*PageSize.A4)
    p1.draw_text("Hello, world", 72, 770, font="Helvetica-Bold", size=24, color=(0.2, 0.4, 0.6))
    p1.draw_text_box(TEXT, 72, 740, width=200, font="Times-Roman", size=11)
    p1.draw_text_box("Centered line\nand another", 72, 600, width=200, font="Courier", size=10, align="center")
    p1.draw_text_box("Right", 72, 560, width=200, align="right")
    p1.draw_line(72, 500, 272, 500, width=0.5, color=(1, 0, 0))
    p1.draw_rect(72, 400, 200, 80, fill=(0.9, 0.9, 0.9), line_width=2)
    p2 = doc.add_page(*PageSize.LETTER)
    p2.draw_text("Café – “quotes” €5", 72, 700)
    p2.draw_text("abc", 72, 650, font="Symbol", size=14)
    return doc


# The same document must produce these exact bytes in every language.
SAMPLE_SHA256 = "495c96c16f896b1676767f3f622d0f4f0878d890812bffd2762924c6918df92b"


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(sample_document().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_sample_structure():
    reader = PdfReader(sample_document().to_bytes())
    assert not reader.repaired
    pages = reader.pages
    assert len(pages) == 2
    assert [v.value for v in pages[0]["MediaBox"]] == [0, 0, 595.28, 841.89]
    assert [v.value for v in pages[1]["MediaBox"]] == [0, 0, 612, 792]
    fonts = pages[0]["Resources"]["Font"]
    assert list(fonts) == ["F1", "F2", "F3", "F4"]
    names = [reader.resolve(fonts[k])["BaseFont"].value for k in fonts]
    assert names == ["Helvetica-Bold", "Times-Roman", "Courier", "Helvetica"]
    # The second page reuses Helvetica's font object and adds Symbol.
    fonts2 = pages[1]["Resources"]["Font"]
    assert list(fonts2) == ["F4", "F5"]
    assert fonts2["F4"] == fonts["F4"]
    assert reader.info["Title"].value == b"Sample"


def test_text_extraction_with_pypdf():
    """pypdf, an independent reader, finds the text we drew."""
    pypdf = pytest.importorskip("pypdf")
    reader = pypdf.PdfReader(io.BytesIO(sample_document().to_bytes()), strict=True)
    first = reader.pages[0].extract_text()
    assert "Hello, world" in first
    assert "quick brown fox" in first
    assert "Centered line" in first and "Right" in first
    second = reader.pages[1].extract_text()
    assert "Café – “quotes” €5" in second


def test_wrap_text():
    f = standard_font("Courier")  # 600 units per character: 6 points at size 10
    assert wrap_text(f, "aaa bbb ccc", 10, 42) == [b"aaa bbb", b"ccc"]
    assert wrap_text(f, "aaa bbb ccc", 10, 41.9) == [b"aaa", b"bbb", b"ccc"]
    assert wrap_text(f, "one\n\ntwo", 10, 100) == [b"one", b"", b"two"]
    assert wrap_text(f, "abcdefghij", 10, 24) == [b"abcd", b"efgh", b"ij"]
    assert wrap_text(f, "ab", 10, 1) == [b"a", b"b"]
    assert wrap_text(f, "", 10, 100) == [b""]


def test_wrap_text_breaks_a_long_word_in_linear_time():
    import time

    f = standard_font("Courier")  # every character is 600 units wide
    started = time.monotonic()
    lines = wrap_text(f, "x" * 300000, 10, 60)  # ten characters a line
    assert time.monotonic() - started < 10
    assert len(lines) == 30000 and all(line == b"x" * 10 for line in lines)


def test_text_box_returns_bottom():
    doc = Document()
    page = doc.add_page()
    bottom = page.draw_text_box("one\ntwo\nthree", 0, 100, width=500, font="Helvetica", size=10, leading=12)
    # First baseline at 100 - 7.18; three lines 12 apart; descent 2.07 below the last.
    assert bottom == pytest.approx(100 - 7.18 - 24 - 2.07)


def test_errors():
    doc = Document()
    with pytest.raises(ValueError):
        doc.to_bytes()  # no pages
    page = doc.add_page()
    with pytest.raises(ValueError):
        page.draw_text("日本", 0, 0)
    with pytest.raises(ValueError):
        page.draw_text("x", 0, 0, color=(2, 0, 0))
    with pytest.raises(ValueError):
        page.draw_text_box("x", 0, 0, 100, align="justify")
    for size in (0, -1, float("nan"), float("inf")):
        with pytest.raises(ValueError, match="font size"):
            page.draw_text("x", 0, 0, size=size)
        with pytest.raises(ValueError, match="font size"):
            page.draw_text_box("x", 0, 0, 100, size=size)
    with pytest.raises(ValueError):
        doc.add_page(0, 100)
    with pytest.raises(ValueError):
        Document("9.9")


def test_content_builder():
    c = ContentBuilder()
    c.save_state().transform(1, 0, 0, 1, 10.5, -3).set_line_width(0.25)
    c.set_fill_rgb(1, 0.5, 0).set_stroke_gray(0.333333333)
    c.move_to(0, 0).line_to(10, 10).curve_to(1, 2, 3, 4, 5, 6).close_path().stroke()
    c.rectangle(0, 0, 10, 10).fill().fill_and_stroke()
    c.begin_text().set_font("F1", 12).set_leading(14).move_text(72, 700).show_text(b"a(b)").next_line().end_text()
    c.draw_xobject("Im1").restore_state()
    assert c.data == (
        b"q\n1 0 0 1 10.5 -3 cm\n0.25 w\n1 0.5 0 rg\n0.333333 G\n0 0 m\n10 10 l\n1 2 3 4 5 6 c\nh\nS\n"
        b"0 0 10 10 re\nf\nB\nBT\n/F1 12 Tf\n14 TL\n72 700 Td\n(a\\(b\\)) Tj\nT*\nET\n/Im1 Do\nQ\n"
    )


def test_page_size_constants():
    assert PageSize.LETTER == (612.0, 792.0)
    assert PageSize.A4 == (595.28, 841.89)


def test_font_dictionary_shape():
    reader = PdfReader(sample_document().to_bytes())
    font = reader.resolve(reader.pages[0]["Resources"]["Font"]["F2"])
    assert font["Type"] == PdfName("Font")
    assert font["Subtype"] == PdfName("Type1")
    assert font["Encoding"] == PdfName("WinAnsiEncoding")
