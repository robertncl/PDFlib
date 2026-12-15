import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import Cell, Document, Editor, PdfReader, Table, TrueTypeFont

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
TABLE_SHA256 = "0eb52af1c33a42f6167e48cde41d84e9d299eb5247f29ce9a08c46f13fd30549"


def invoice() -> Table:
    t = Table([1, 3, 1, 1.5], size=9, header_background=(0.85, 0.9, 1))
    t.add_header_row(["#", "Description", "Qty", "Price"])
    for i in range(40):
        t.add_row([str(i + 1),
                   "A longer description that has to wrap onto a second line" if i % 4 == 0 else f"Item {i + 1}",
                   Cell(str(i % 5 + 1), align="center"),
                   Cell(f"{(i * 7) % 100}.50", align="right")],
                  background=(0.96, 0.96, 0.96) if i % 2 else None)
    t.add_row([Cell("Total", colspan=3, align="right", font="Helvetica-Bold", background=(1, 1, 0.8)),
               Cell("1234.00", align="right", valign="bottom", color=(0.6, 0, 0))])
    return t


def sample() -> bytes:
    doc = Document()
    page = doc.add_page()
    page.draw_text("Invoice", 50, 800, font="Helvetica-Bold", size=16)
    result = doc.add_table(invoice(), 50, 780, 495, bottom=60, page=page, next_top=800)
    result.page.draw_text("Thank you", 50, result.bottom - 20)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == TABLE_SHA256


def test_flows_across_pages_with_headers():
    data = sample()
    reader = PdfReader(data)
    assert len(reader.pages) == 2
    first, second = reader.extract_text(0), reader.extract_text(1)
    assert first.startswith("Invoice\n# Description Qty Price\n1 A longer description")
    assert second.startswith("# Description Qty Price\n")  # the header again
    assert "Total 1234.00" in second and second.rstrip().endswith("Thank you")
    for n in range(1, 41):
        assert (f"\n{n} " in first) != (f"\n{n} " in second)  # every row once, on one page
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert "Total" in pdf.pages[1].extract_text()


def test_draw_table_stops_and_resumes():
    t = invoice()
    doc = Document()
    page = doc.add_page()
    result = page.draw_table(t, 50, 300, 400, bottom=100)
    assert result.page is page and 0 < result.next_row < t.body_rows and 100 <= result.bottom < 300
    again = doc.add_page().draw_table(t, 50, 800, 400, start=result.next_row)
    assert again.next_row == t.body_rows
    # No room even for the header: nothing drawn.
    empty = doc.add_page()
    assert empty.draw_table(t, 50, 110, 400, bottom=100).next_row == 0
    assert empty.content.data == b""


def test_row_heights_and_layout():
    t = Table(2, size=10, padding=5, leading=14, border_width=0, header_background=None)
    t.add_row(["one line", "first\nsecond\nthird"])
    page = Document().add_page()
    result = page.draw_table(t, 0, 500, 200)
    # Three lines: ascent - descent of Helvetica (718 + 207) at 10 points, two more leadings, and padding.
    assert result.bottom == pytest.approx(500 - (9.25 + 2 * 14 + 10))
    data = page.content.data
    assert b" re" not in data.split(b"BT")[0]  # no background and no border
    assert data.count(b"BT") == 2


def test_editor_pages_and_truetype_cells():
    font = TrueTypeFont.open(DATA / "font.ttf")
    t = Table([1, 1], font=font, header_font=font)
    t.add_header_row(["Hello", "Привет"])
    t.add_row(["中文", Cell("😀", align="center")])
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).draw_table(t, 72, 700, 300)
    text = PdfReader(editor.to_bytes(incremental=True)).extract_text(0)
    assert "Hello Привет" in text and "中文" in text


def test_checks():
    with pytest.raises(ValueError, match="at least one column"):
        Table(0)
    with pytest.raises(ValueError, match="column width"):
        Table([1, -1])
    t = Table(3)
    with pytest.raises(ValueError, match="span 2 columns"):
        t.add_row(["a", "b"])
    with pytest.raises(ValueError, match="span 4 columns"):
        t.add_row(["a", Cell("b", colspan=3)])
    t.add_row(["a", "b", "c"])
    with pytest.raises(ValueError, match="header rows come before"):
        t.add_header_row(["x", "y", "z"])
    with pytest.raises(ValueError, match="colspan"):
        Cell("x", colspan=0)
    with pytest.raises(ValueError, match="align"):
        Cell("x", align="justify")
    with pytest.raises(ValueError, match="valign"):
        Table(1, valign="center")
    page = Document().add_page()
    narrow = Table(3, padding=10)
    narrow.add_row(["a", "b", "c"])
    with pytest.raises(ValueError, match="too narrow"):
        page.draw_table(narrow, 0, 500, 30)
    with pytest.raises(ValueError, match="start"):
        page.draw_table(t, 0, 500, 300, start=5)
    tall = Table(1, size=40)
    tall.add_row(["\n".join(["line"] * 30)])
    with pytest.raises(ValueError, match="does not fit on a page"):
        Document().add_table(tall, 50, 800, 400)
    with pytest.raises(ValueError, match="cannot show"):
        bad = Table(1)
        bad.add_row(["中文"])
        page.draw_table(bad, 0, 500, 100)
