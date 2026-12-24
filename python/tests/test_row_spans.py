"""Cells that span rows, and justified text."""

import hashlib
import random
import re

import pytest

from pdflib import Cell, Document, PdfReader, Table

#: Built the same way in the Java and .NET suites.
ROW_SPANS_SHA256 = "cbec9aeb17ff6f07f90ba380d3e06960e6da25e6d8d1b7b1e0f40942dd8a4d6f"
WORDS = "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen"

HTML = """<style>p { text-align: justify } td, th { background: #eef }</style>
<p>A <b>justified</b> paragraph: its lines, <u>but for the last one</u>, are as wide as the page, with
<a href="https://example.com/a">a link that goes on</a> over the lines<br>and a line break, which ends a line that is not
stretched, as the last one is not.</p>
<table border="1" style="width: 90%">
<tr><th rowspan="2">Year</th><th colspan="2">Sales</th></tr>
<tr><th>North</th><th>South</th></tr>
<tr><td rowspan="0">2025</td><td>10</td><td rowspan="2">20<br>21<br>22</td></tr>
<tr><td>11</td></tr>
<tr><td colspan="3">12</td><td>13</td></tr>
</table>
<p dir="rtl" style="margin-left: 100pt">one two three four five six seven eight nine ten, eleven twelve thirteen fourteen</p>
<table border="1" dir="rtl"><tr><td rowspan="3">a</td><td>b</td></tr><tr></tr><tr><td>c</td></tr></table>"""


def sample() -> bytes:
    doc = Document()
    table = Table([1, 2, 1, 1], padding=3)
    table.add_header_row([Cell("Group", rowspan=2, valign="middle"), "Name", Cell("Numbers", colspan=2)])
    table.add_header_row(["(long)", "first", "second"])
    for i in range(3):
        table.add_row([Cell(f"Group {i}: {WORDS}", rowspan=3, background=(0.9, 1, 0.9)), WORDS, "1", Cell("2", rowspan=2)])
        table.add_row([Cell("both", colspan=2, valign="bottom")], background=(1, 1, 0.8))
        table.add_row([WORDS + " " + WORDS, Cell("last", colspan=2, rowspan=9, valign="middle")] if i == 2
                      else [WORDS, "3", "4"])
    page = doc.add_page(420, 300)
    doc.add_table(table, 30, 280, 360, bottom=20, page=page)
    doc.add_table(table, 30, 150, 360, bottom=20, page=doc.add_page(420, 160))
    doc.add_table(table, 30, 230, 360, bottom=20, page=doc.add_page(420, 300), split_rows=True)
    doc.add_html(HTML, width=300, height=320, margin=30, size=11)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == ROW_SPANS_SHA256


def random_table(rng: random.Random) -> tuple[Table, list[str]]:
    """A table of random cells, each with words of its own."""
    columns = rng.randint(1, 5)
    table = Table(columns, size=6, padding=rng.choice([0, 1, 3]), rtl=rng.random() < 0.3,
                  valign=rng.choice(["top", "middle", "bottom"]))
    words = []
    for add, count in ((table.add_header_row, rng.choice([0, 0, 1, 2])), (table.add_row, rng.randint(1, 14))):
        covers = [0] * columns
        for number in range(count):
            cells = []
            column = 0
            while column < columns:
                if covers[column] > number:
                    column += 1
                    continue
                span = 1
                while column + span < columns and covers[column + span] <= number and rng.random() < 0.3:
                    span += 1
                rowspan = rng.randint(2, 6) if rng.random() < 0.3 else 1
                covers[column:column + span] = [number + rowspan] * span
                own = [f"{'w' if add == table.add_row else 'h'}{len(words) + k}." for k in range(rng.choice([0, 1, 2, 5, 30]))]
                words += own
                cells.append(Cell(" ".join(own), colspan=span, rowspan=rowspan))
                column += span
            add(cells)
    return table, words


def test_every_cell_is_drawn_once_and_apart():
    rng = random.Random(3)
    for _ in range(150):
        table, words = random_table(rng)
        doc = Document()
        top = rng.choice([190, 90])
        try:
            doc.add_table(table, 10, top, 200, bottom=10, page=doc.add_page(220, 200), next_top=190,
                          split_rows=rng.random() < 0.4)
        except ValueError:
            assert table.header_rows  # which take the whole page
            continue
        found = []
        drawn = sum(1 for page in doc.pages if page.content.data)  # not the first, if there is no room for the header
        for page in doc.pages:
            text = page.content.data.decode("latin-1").split("\n")
            boxes = [tuple(map(float, line.split()[:4])) for line in text if line.endswith(" re")]
            for i, (x, y, w, h) in enumerate(boxes):
                assert y >= 10 - 1e-6 and h >= 0
                for x2, y2, w2, h2 in boxes[:i]:
                    apart = x + w <= x2 + 0.01 or x2 + w2 <= x + 0.01 or y + h <= y2 + 0.01 or y2 + h2 <= y + 0.01
                    assert apart or table.header_rows and (x, y, w, h) == (x2, y2, w2, h2)  # a header's background
            # The boxes leave no holes: together they are as large as the table.
            if boxes and not table.header_rows:
                height = max(y + h for _, y, _, h in boxes) - min(y for _, y, _, _ in boxes)
                assert sum(w * h for _, _, w, h in boxes) == pytest.approx(200 * height, abs=3)
        reader = PdfReader(doc.to_bytes())
        for number in range(len(doc.pages)):
            found += re.findall(r"[wh][0-9]+\.", reader.extract_text(number))
        assert not drawn < len(doc.pages) - 1
        assert sorted(found) == sorted(w for w in words for _ in range(1 if w[0] == "w" else drawn))


def test_the_last_row_makes_up_the_height():
    table = Table(2, size=10, padding=5, leading=12)
    table.add_row([Cell("a\nb\nc\nd", rowspan=2), "1"])
    table.add_row(["2"])
    doc = Document()
    result = doc.add_page().draw_table(table, 0, 500, 200)
    one = 9.25 + 10  # a line of Helvetica and the padding
    assert 500 - result.bottom == pytest.approx(one + 36)
    boxes = [line.split()[1:4:2] for line in doc.pages[0].content.data.decode().split("\n") if line.endswith(" re")]
    assert [float(h) for _, h in boxes] == pytest.approx([one + 36, one, 36], abs=0.01)


def test_joined_rows_stay_together():
    table = Table(2, size=10)
    for _ in range(4):
        table.add_row([Cell("a", rowspan=2), "1"])
        table.add_row(["2"])
    doc = Document()
    page = doc.add_page()
    result = page.draw_table(table, 0, 100, 200, bottom=40)  # room for three rows
    assert result.next_row == 2 and not result.split
    assert page.draw_table(table, 0, 100, 200, bottom=80).next_row == 0  # not for two
    # Where they are split, it is between rows; the cell goes on.
    table = Table(2, size=10)
    table.add_row([Cell("\n".join(WORDS.split()[:4]), rowspan=4), "1"])
    for i in range(3):
        table.add_row([str(i + 2)])
    page = doc.add_page()
    result = page.draw_table(table, 0, 100, 200, bottom=50, split=True)
    assert result.next_row == 2 and not result.split
    rest = doc.add_page()
    assert rest.draw_table(table, 0, 100, 200, bottom=50, start=result).next_row == 4
    reader = PdfReader(doc.to_bytes())
    assert set(reader.extract_text(1).split()) == {"one", "two", "1", "2"}
    assert set(reader.extract_text(2).split()) == {"three", "four", "3", "4"}
    # From a row number, the cells that reach into the row are drawn from their beginning.
    page = doc.add_page()
    page.draw_table(table, 0, 100, 200, start=2)
    assert {"one", "four", "3"} <= set(PdfReader(doc.to_bytes()).extract_text(3).split())


def test_a_result_of_another_table():
    table = Table(2)
    table.add_row([Cell(" ".join([WORDS] * 5), rowspan=2), "1"])
    table.add_row(["2"])
    other = Table(1)
    other.add_row(["x"])
    other.add_row(["y"])
    doc = Document()
    result = doc.add_page().draw_table(table, 0, 100, 100, bottom=20, split=True)
    assert doc.add_page().draw_table(other, 0, 100, 100, start=result).next_row == 2


def test_rows_that_do_not_fit_together():
    table = Table(3)
    with pytest.raises(ValueError, match="span 2 columns; the table has 3"):
        table.add_row(["a", "b"])
    table.add_row(["a", Cell("b", rowspan=2), "c"])
    with pytest.raises(ValueError, match="2 of them not covered"):
        table.add_row(["a", "b", "c"])
    with pytest.raises(ValueError, match="runs into"):
        table.add_row([Cell("a", colspan=2)])
    table.add_row(["a", "c"])
    table.add_row(["a", "b", "c"])  # the cell above has ended
    assert table.body_rows == 3
    with pytest.raises(ValueError, match="rowspan"):
        Cell("x", rowspan=0)
    header = Table(2)
    header.add_header_row([Cell("a", rowspan=5), "b"])
    header.add_row(["1", "2"])  # a header's cell ends with the header


def test_tagged():
    doc = Document()
    doc.tagged = True
    table = Table(2, size=10)
    table.add_header_row([Cell("h", rowspan=2), "1"])
    table.add_header_row(["2"])
    table.add_row([Cell(" ".join([WORDS] * 4), rowspan=3), "a"])
    table.add_row(["b"])
    table.add_row(["c"])
    doc.add_table(table, 20, 180, 160, bottom=20, page=doc.add_page(200, 200), split_rows=True)
    assert len(doc.pages) > 1
    data = doc.to_bytes()
    reader = PdfReader(data)
    rows = reader.structure()[0].children[0].children
    assert [[cell.type for cell in row.children] for row in rows] == [["TH", "TH"], ["TH"], ["TD", "TD"], ["TD"], ["TD"]]
    assert b"/RowSpan 2" in data and b"/RowSpan 3" in data
    assert "sixteen one two" in " ".join(reader.structure_text(rows[2].children[0]).split())


def test_the_structure_of_random_tables():
    rng = random.Random(5)
    for _ in range(80):
        table, _ = random_table(rng)
        doc = Document()
        doc.tagged = True
        try:
            doc.add_table(table, 10, 190, 200, bottom=10, page=doc.add_page(220, 200), split_rows=rng.random() < 0.6)
        except ValueError:
            continue
        reader = PdfReader(doc.to_bytes())
        rows = reader.structure()[0].children[0].children
        assert len(rows) == table.header_rows + table.body_rows
        for made, row in zip(rows, table._headers + table._body):  # each cell once, with all its text
            assert [reader.structure_text(c).split() for c in made.children] == [c.text.split() for c in row.cells]


def pages_text(html: str, **options) -> list[str]:
    doc = Document()
    doc.add_html(html, **options)
    reader = PdfReader(doc.to_bytes())
    return [reader.extract_text(i) for i in range(len(doc.pages))]


def grid(html: str) -> list[list[tuple[str, int, int]]]:
    """The cells of the table that the HTML makes: text, columns and rows."""
    from pdflib import document

    found = []
    original = document.Document._add_table
    try:
        document.Document._add_table = lambda self, table, *a, **k: (found.append(table), original(self, table, *a, **k))[1]
        Document().add_html(html)
    finally:
        document.Document._add_table = original
    return [[(c.text, c.colspan, c.rowspan) for c in row.cells] for row in found[0]._headers + found[0]._body]


def test_html_tables():
    assert grid("<table><tr><td rowspan=2>a<td>b<tr><td>c<td>d<tr><td>e") == [
        [("a", 1, 2), ("b", 1, 1), ("", 1, 1)], [("c", 1, 1), ("d", 1, 1)], [("e", 1, 1), ("", 1, 1), ("", 1, 1)]]
    # 0 is up to the end of its part of the table, which no cell leaves.
    assert grid("<table><tbody><tr><td rowspan=0>a<td>b<tr><td>c<tbody><tr><td rowspan=9>d<td>e") == [
        [("a", 1, 2), ("b", 1, 1)], [("c", 1, 1)], [("d", 1, 1), ("e", 1, 1)]]
    # A cell over several columns ends where one from above begins.
    assert grid("<table><tr><td>a<td rowspan=2>b<td>c<tr><td colspan=3>d<td>e") == [
        [("a", 1, 1), ("b", 1, 2), ("c", 1, 1)], [("d", 1, 1), ("e", 1, 1)]]
    assert grid("<table><tr><td>x<br>y<tr><td rowspan=-3>z") == [[("x\ny", 1, 1)], [("z", 1, 1)]]


def test_cells_break_lines():
    assert pages_text("<table><tr><td>one<br>two</td></tr></table>") == ["one\ntwo"]


def right_edges(html: str) -> list[float]:
    doc = Document()
    doc.add_html(html, width=200, height=400, margin=20, size=10)
    edges: dict[float, float] = {}
    for chunk in PdfReader(doc.to_bytes()).extract_chunks(0):
        y = round(chunk.y, 2)
        edges[y] = max(edges.get(y, 0), chunk.end_x)
    return [edges[y] for y in sorted(edges, reverse=True)]


def test_justified_lines_are_as_wide_as_the_page():
    text = " ".join([WORDS] * 2)
    edges = right_edges(f'<p style="text-align: justify">{text}<br>x y<br>{text}</p>')
    wide = [abs(e - 180) < 0.01 for e in edges]
    assert wide.count(False) == 3 and not wide[-1]  # the lines that end at a break, and the last one
    assert not any(abs(e - 180) < 0.01 for e in right_edges(f"<p>{text}</p>"))
    # One word on a line has nothing to stretch.
    assert right_edges(f'<p align=justify>{"m" * 19} {"n" * 25} o</p>')[0] < 179
    plain = pages_text(f"<p>{text}</p>", width=200, margin=20)
    assert pages_text(f'<p align="justify">{text}</p>', width=200, margin=20) == plain
