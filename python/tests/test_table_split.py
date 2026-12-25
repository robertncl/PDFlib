"""Table rows split between pages."""

import hashlib
import time
from pathlib import Path

import pytest

from pdflib import Cell, Document, PdfReader, Table, TrueTypeFont
from pdflib.tables import MAX_TABLE_WORK, _Work
from test_structure import tree

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SPLIT_SHA256 = "08e84b691bf69b0384e00d66a306a24e0207b159f9ed427fc9c174c66a44a408"


def lines(prefix: str, count: int) -> str:
    return "\n".join(f"{prefix} {i}" for i in range(count))


def tall_table() -> Table:
    t = Table([1, 2], size=12, padding=5)
    t.add_header_row(["Part", "Text"])
    t.add_row(["first", "one line"])
    t.add_row([Cell("tall", valign="bottom", background=(1, 1, 0.8)), lines("line", 40)])
    t.add_row(["after", "the row after"])
    return t


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    # A row taller than a page is split over three pages, from the first; the others are whole.
    doc.add_table(tall_table(), 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    # With split_rows, every row that reaches the end of a page is split there.
    t = Table(3, size=10)
    t.add_header_row(["A", "B", "C"])
    for i in range(6):
        t.add_row([lines(f"a{i}", 3 + i), lines(f"b{i}", 1), Cell(lines(f"c{i}", 5), align="right")])
    doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300), split_rows=True)
    return doc.to_bytes()


def page_texts(data: bytes) -> list[str]:
    reader = PdfReader(data)
    return [reader.extract_text(i) for i in range(len(reader.pages))]


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SPLIT_SHA256


def test_a_row_taller_than_a_page_is_split():
    doc = Document()
    result = doc.add_table(tall_table(), 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    texts = page_texts(doc.to_bytes())
    assert len(texts) == 3 and result.page is doc.pages[2] and result.next_row == 3
    # Each line once, in order; the header row on every page.
    words = [t.split() for t in texts]
    found = [int(w[i + 1]) for w in words for i in range(len(w) - 1) if w[i] == "line" and w[i + 1].isdigit()]
    assert found == list(range(40))
    assert all(t.splitlines()[0].split() == ["Part", "Text"] for t in texts)
    # The tall row would not fit on a new page either, so it starts at once, below the first row.
    assert texts[0].split()[:8] == ["Part", "Text", "first", "one", "line", "tall", "line", "0"]
    assert "after" in texts[2]


def test_rows_that_fit_on_a_new_page_move_whole():
    t = Table(1, size=10)
    for i in range(12):
        t.add_row([lines(f"r{i}", 4)])
    doc = Document()
    doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    texts = page_texts(doc.to_bytes())
    for i in range(12):
        holding = [n for n, text in enumerate(texts) if f"r{i} " in text]
        assert len(holding) == 1, i  # all four lines of each row on one page


def test_split_rows_fill_the_pages():
    t = Table(1, size=10)
    for i in range(12):
        t.add_row([lines(f"r{i}", 4)])
    doc = Document()
    result = doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300), split_rows=True)
    texts = page_texts(doc.to_bytes())
    split = [i for i in range(12) if sum(f"r{i} " in text for text in texts) == 2]
    assert split  # some rows are on two pages
    found = [w for text in texts for w in text.splitlines()]
    assert found == [f"r{i} {j}" for i in range(12) for j in range(4)]
    assert result.next_row == 12 and not result.split


def test_draw_table_goes_on_from_a_result():
    t = Table([1, 1], size=10, padding=2)
    t.add_row([lines("x", 10), lines("y", 3)])
    t.add_row(["next", "row"])
    doc = Document()
    first = doc.add_page(200, 200)
    # Lines are 9.25 points tall (Helvetica's ascent to descent at 10 points) and 12 apart, with
    # 4 of padding: 10 lines need 121.25 points; 60 take 4 lines.
    result = first.draw_table(t, 10, 100, 180, bottom=40)
    assert result.next_row == 0 and not result.split and result.bottom == 100  # nothing drawn
    result = first.draw_table(t, 10, 100, 180, bottom=40, split=True)
    assert result.next_row == 0 and result.split and result.bottom == 100 - (9.25 + 3 * 12 + 4)
    second = doc.add_page(200, 200)
    result = second.draw_table(t, 10, 190, 180, bottom=10, start=result)
    assert result.next_row == 2 and not result.split
    texts = page_texts(doc.to_bytes())
    assert texts[0].split() == ["x", "0", "y", "0", "x", "1", "y", "1", "x", "2", "y", "2", "x", "3"]
    assert texts[1].split()[:2] == ["x", "4"] and texts[1].split()[-2:] == ["next", "row"]
    # A row number alone starts the row again from its first line.
    third = doc.add_page(200, 200)
    third.draw_table(t, 10, 190, 180, bottom=10, start=0)
    assert page_texts(doc.to_bytes())[2].split()[:2] == ["x", "0"]


def test_parts_are_aligned_to_the_top():
    doc = Document()
    doc.add_table(tall_table(), 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    # "tall" (valign bottom) sits at the top of its part, beside "line 0".
    reader = PdfReader(doc.to_bytes())
    text = reader.extract_text(0).splitlines()
    assert any(line.split() == ["tall", "line", "0"] for line in text)


def test_split_rows_are_one_element_in_the_structure():
    _, (_, _, _, kids) = tree(sample())
    tall, filled = kids
    assert tall[0] == "Table" and filled[0] == "Table"
    rows = tall[3]
    assert len(rows) == 1 + 3  # the header once, and the split row once
    cells = rows[2][3]
    assert [c[0] for c in cells] == ["TD", "TD"]
    assert {mc[0] for mc in cells[1][3]} == {0, 1, 2}  # the text cell's lines on three pages
    assert {mc[0] for mc in cells[0][3]} == {0}
    assert len(filled[3]) == 1 + 6


def test_still_too_tall():
    t = Table(1, size=40)
    t.add_header_row(["\n".join(["header"] * 6)])
    t.add_row(["body"])
    with pytest.raises(ValueError, match="not even one line"):
        doc = Document()
        doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))


def test_a_tall_first_row_leaves_no_empty_page():
    t = Table(1, size=10)
    t.add_row([lines("x", 40)])
    doc = Document()
    result = doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    texts = page_texts(doc.to_bytes())
    assert len(texts) == 2 and texts[0].split()[:2] == ["x", "0"] and result.page is doc.pages[1]


def test_html_rows_taller_than_a_page():
    words = " ".join(f"w{i}" for i in range(600))
    doc = Document()
    doc.add_html(f"<table><tr><td>{words}</td></tr></table>", width=300, height=300)
    texts = page_texts(doc.to_bytes())
    assert len(texts) > 1
    assert " ".join(t for text in texts for t in text.split()) == words


def test_a_cell_goes_on_in_another_document():
    # Every document has the characters of what it shows, wherever a cell began.
    font = TrueTypeFont.open(DATA / "font.ttf")
    t = Table([1, 1], font=font, size=20)
    t.add_row([Cell("Hello\nworld", rowspan=3), "ПриветHello\nПривет,\nHello\nworld"])
    t.add_row(["world"])
    t.add_row(["Hello\nПривет"])
    first, second = Document(), Document()
    a = first.add_page(300, 100).draw_table(t, 10, 90, 280, 10, split=True)
    b = second.add_page(300, 100).draw_table(t, 10, 90, 280, 10, start=a, split=True)
    c = second.add_page(300, 100).draw_table(t, 10, 90, 280, 10, start=b, split=True)
    first.add_page(300, 200).draw_table(t, 10, 190, 280, 10, start=c, split=True)
    first.add_page(300, 200).draw_table(t, 10, 190, 280, 10, start=b, split=True)
    third = Document()
    third.add_page(300, 200).draw_table(t, 10, 190, 280, 10, start=a, split=True)
    assert (a.next_row, a.split, b.next_row, b.split, c.next_row, c.split) == (0, True, 1, False, 2, True)
    assert [text.split() for text in page_texts(first.to_bytes())] == [
        ["Hello", "ПриветHell", "world", "o", "Привет,"], ["Привет"], ["world", "Hello", "Привет"]]
    assert [text.split() for text in page_texts(second.to_bytes())] == [["Hello", "world"], ["world", "Hello"]]
    assert [text.split() for text in page_texts(third.to_bytes())] == [["Hello", "world", "world", "Hello", "Привет"]]


def test_work_beyond_the_cells():
    # What a table draws again is counted, the same way in the Java and .NET suites.
    t = Table(3, size=10)
    t.add_header_row(["Part", Cell("two words", colspan=2)])
    t.add_row([Cell("tall", rowspan=40), lines("line", 90), ""])
    for i in range(39):
        t.add_row([f"row {i}", ""])
    t._work = work = _Work()
    doc = Document()
    doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    assert (len(doc.pages), work.steps) == (8, 4230)
    work.steps = MAX_TABLE_WORK - 4229
    with pytest.raises(ValueError, match="steps beyond their cells"):
        doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))
    t._work = None  # no limit for tables made in code
    doc.add_table(t, 20, 280, 260, bottom=20, page=doc.add_page(300, 300))


def test_long_cells_are_quick():
    font = TrueTypeFont.open(DATA / "font.ttf")
    t = Table(1, font=font, size=10)
    t.add_row(["Hello world " * 80000])
    doc = Document()
    begun = time.perf_counter()
    doc.add_table(t, 50, 800, 495, bottom=50, split_rows=True)
    assert len(doc.pages) > 100 and time.perf_counter() - begun < 15
