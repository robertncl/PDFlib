"""PDF417 barcodes."""

import hashlib
import re
import time
from pathlib import Path

import pytest

from pdflib import PDF417, Document
from pdflib.pdf417 import _BARS, _correction, _in_base_900, _shortest, _widths
from test_structure import tree

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SAMPLE_SHA256 = "ae3e0b02f9a7fbc672363c9dc351434addd47af3120300f0c545c7c704f495da"


def make(kind: str, data: str) -> PDF417:
    """The symbol of a line of testdata/pdf417.txt."""
    data = re.sub(r"\{(\d+)\*(.*?)\}", lambda m: m[2] * int(m[1]), data).encode("ascii").decode("unicode_escape")
    if kind == "bytes":
        return PDF417(data.encode("latin-1"))
    if kind == "text":
        return PDF417(data)
    name, value = kind.split("=")
    return PDF417(data, **{name: int(value)})


@pytest.mark.parametrize("line", [
    line for line in (DATA / "pdf417.txt").read_text("utf-8").split("\n") if line and line[0] != "#"])
def test_shared_cases(line):
    kind, data, expected = line.split("\t")
    if expected.startswith("! "):
        with pytest.raises(ValueError) as error:
            make(kind, data)
        assert str(error.value) == expected[2:]
        return
    code = make(kind, data)
    modules = [["0"] * code.columns for _ in range(code.rows)]
    for row, column, length in code._runs():
        modules[row][column:column + length] = "1" * length
    digest = hashlib.sha256("".join("".join(row) + "\n" for row in modules).encode()).hexdigest()
    assert f"{code.rows} {code.columns} {code.level} {digest}" == expected


@pytest.mark.parametrize("data, words", [
    (b"PDF417", [453, 178, 121, 239]),  # the example of ISO/IEC 15438
    (b"A", [29]),
    (b"ab", [27 * 30, 1 * 30 + 29]),  # small letters
    (b"aBc", [27 * 30, 27 * 30 + 1, 2 * 30 + 29]),  # a capital among them
    (b"\xe9", [913, 233]),  # one byte
    (b"\xe9" * 6, [924, 391, 899, 481, 514, 273]),  # six bytes in five codewords
    (b"\xe9" * 7, [901, 391, 899, 481, 514, 273, 233]),
])
def test_codewords(data, words):
    assert _shortest(data) == words


def test_digits():
    # The example of the standard: a 1 goes before the digits 000213298174000.
    assert _in_base_900(1000213298174000, 6) == [1, 624, 434, 632, 282, 200]
    words = _shortest(b"7" * 44)
    assert words == [902, *_in_base_900(int("1" + "7" * 44), 15)]
    assert _shortest(b"7" * 88) == words + words[1:]


def test_error_correction():
    words = [5, 453, 178, 121, 239]
    assert _correction(words, 4) == [452, 327, 657, 619]  # the example of the standard
    for count in (2, 64, 512):  # the powers of three are roots
        full = words + _correction(words, count)
        for power in range(1, count + 1):
            value = 0
            for word in full:
                value = (value * pow(3, power, 929) + word) % 929
            assert value == 0


def test_bars():
    assert [len(bars) for bars in _BARS] == [3 * 929] * 3
    for cluster in range(3):
        patterns = [_widths(cluster, word) for word in range(929)]
        assert len(set(patterns)) == 929
        for pattern in patterns:
            w = [int(c) for c in pattern]
            assert len(w) == 8 and sum(w) == 17 and max(w) <= 6
            assert (w[0] - w[2] + w[4] - w[6]) % 9 == 3 * cluster


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    page = doc.add_page(400, 300)
    page.draw_barcode(PDF417("https://example.com/a?b=1"), 20, 200, 160)
    page.draw_barcode(PDF417("日本語のテキスト", level=4), 200, 200, 160, color=(0, 0, 0.6), alt="A PDF417 in Japanese")
    page.draw_barcode(PDF417("1234567890" * 5, columns=8), 20, 120, 200, 60)
    page.draw_barcode(PDF417(bytes(range(256))), 20, 20, 160)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SAMPLE_SHA256


def test_tagged():
    _, (_, _, _, kids) = tree(sample())
    assert [alt for _, _, alt, _ in kids][:3] == ["https://example.com/a?b=1", "A PDF417 in Japanese", "1234567890" * 5]


def test_checks():
    for wrong in (5, None):
        with pytest.raises(TypeError):
            PDF417(wrong)  # type: ignore[arg-type]
    for wrong in ("2", 2.0, True):
        with pytest.raises(ValueError, match="level is 0 to 8"):
            PDF417("A", level=wrong)  # type: ignore[arg-type]
        with pytest.raises(ValueError, match="1 to 30 columns"):
            PDF417("A", columns=wrong)  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="only linear"):
        Document().add_page().draw_barcode(PDF417("x"), 0, 0, 50, font="Helvetica")


def test_much_data_is_quick():
    start = time.perf_counter()
    for data in (bytes(i * 7 % 256 for i in range(1100)), "1" * 2710, "a1B;" * 400, "x" * 1_000_000):
        try:
            PDF417(data)
        except ValueError as error:
            assert "too much" in str(error)
    assert time.perf_counter() - start < 5
