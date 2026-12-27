"""Data Matrix barcodes."""

import hashlib
import re
import time
from pathlib import Path

import pytest

from pdflib import DataMatrix, Document
from pdflib.data_matrix import _SQUARE, _shortest, _with_correction
from test_structure import tree

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SAMPLE_SHA256 = "e118bb13fa5c79f9a9c423ecd85c93f2c9a06446c30647b584e2eb1ac7453558"


def make(kind: str, data: str) -> DataMatrix:
    """The symbol of a line of testdata/data-matrix.txt."""
    data = re.sub(r"\{(\d+)\*(.*?)\}", lambda m: m[2] * int(m[1]), data).encode("ascii").decode("unicode_escape")
    rectangular = kind.startswith("rect")
    if kind.endswith("gs1"):
        return DataMatrix.gs1(data, rectangular=rectangular)
    return DataMatrix(data.encode("latin-1") if kind == "bytes" else data, rectangular=rectangular)


@pytest.mark.parametrize("line", [
    line for line in (DATA / "data-matrix.txt").read_text("utf-8").split("\n") if line and line[0] != "#"])
def test_shared_cases(line):
    kind, data, expected = line.split("\t")
    if expected.startswith("! "):
        with pytest.raises(ValueError) as error:
            make(kind, data)
        assert str(error.value) == expected[2:]
        return
    rows, columns, digest = expected.split(" ")
    code = make(kind, data)
    assert (code.rows, code.columns) == (int(rows), int(columns))
    text = "".join("".join("1" if m else "0" for m in row) + "\n" for row in code.modules)
    assert hashlib.sha256(text.encode()).hexdigest() == digest


def test_codewords_of_the_standard_example():
    # ISO/IEC 16022, annex O: "123456" in a symbol of 10 by 10.
    words = _shortest(list(b"123456"), []).fitted(3)
    assert _with_correction(words, _SQUARE[0]) == [142, 164, 186, 114, 25, 5, 88, 102]


@pytest.mark.parametrize("data, count, words", [
    (b"AIMAIM", 5, [230, 91, 11, 91, 11]),  # C40, full: no unlatch
    (b"AIMAIM", 8, [230, 91, 11, 91, 11, 254, 129, 56]),  # the unlatch, and padding
    (b"aimaim", 5, [239, 91, 11, 91, 11]),  # Text
    (b":;,.-()=", 7, [240, 235, 187, 46, 182, 138, 125]),  # EDIFACT, full
    (b":;,.-()=", 8, [240, 235, 187, 46, 182, 138, 125, 129]),  # two codewords or fewer are ASCII without an unlatch
    (b":;,.-()=", 12, [240, 235, 187, 46, 182, 138, 125, 124, 129, 101, 251, 147]),
    (b"\xe9" * 4, 8, [231, 48, 170, 64, 213, 107, 129, 56]),  # bytes
])
def test_codewords(data, count, words):
    assert _shortest(list(data), []).fitted(count) == words


def test_finder_pattern():
    for code in (DataMatrix("A"), DataMatrix("1" * 200), DataMatrix("1234567", rectangular=True)):
        m = code.modules
        assert all(row[0] for row in m) and all(m[-1])  # solid at the left and the bottom
        assert [row[-1] for row in m] == [r % 2 == 1 for r in range(code.rows)]
        assert m[0] == [c % 2 == 0 for c in range(code.columns)]


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    page = doc.add_page(300, 300)
    page.draw_barcode(DataMatrix("https://example.com/a?b=1"), 20, 200, 80)
    page.draw_barcode(DataMatrix("日本語のテキスト"), 120, 200, 80, color=(0, 0, 0.6), alt="A Data Matrix in Japanese")
    page.draw_barcode(DataMatrix.gs1("(01)09501101530003(17)271231(10)AB-123", rectangular=True), 20, 100, 144)
    page.draw_barcode(DataMatrix(bytes(range(256))), 180, 20, 100)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SAMPLE_SHA256


def test_tagged():
    _, (_, _, _, kids) = tree(sample())
    assert [alt for _, _, alt, _ in kids][:3] == [
        "https://example.com/a?b=1", "A Data Matrix in Japanese", "(01)09501101530003(17)271231(10)AB-123"]


def test_checks():
    with pytest.raises(TypeError):
        DataMatrix(5)  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="only linear"):
        Document().add_page().draw_barcode(DataMatrix("x"), 0, 0, 50, font="Helvetica")


def test_much_data_is_quick():
    start = time.perf_counter()
    for data in (bytes(i * 7 % 256 for i in range(1500)), "1" * 3116, "a1B;" * 390, "x" * 1_000_000):
        try:
            DataMatrix(data)
        except ValueError as error:
            assert "too much" in str(error)
    assert time.perf_counter() - start < 5
