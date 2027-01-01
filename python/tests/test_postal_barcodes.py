"""POSTNET, PLANET and MSI barcodes on a page."""

import hashlib
from pathlib import Path

import pytest

from pdflib import MSI, PLANET, POSTNET, Document, PdfReader
from test_structure import tree

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SAMPLE_SHA256 = "3629daf2461ec4b93c5bc8fb7b2a33e45d7c1e28892764710c6a0d38702a1192"


@pytest.mark.parametrize("line", [
    line for line in (DATA / "postal-barcodes.txt").read_text("utf-8").split("\n") if line and line[0] != "#"])
def test_shared_cases(line):
    kind, data, expected = line.split("\t")
    make = {"POSTNET": POSTNET, "PLANET": PLANET}[kind]
    if expected.startswith("! "):
        with pytest.raises(ValueError) as error:
            make(data)
        assert str(error.value) == expected[2:]
    else:
        code = make(data)
        assert "".join("01"[tall] for tall in code.tall) == expected
        assert code.columns == 9 * len(expected) - 5 and code.rows == 5


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    page = doc.add_page(300, 200)
    page.draw_barcode(POSTNET("555551237"), 20, 150, 170)
    page.draw_barcode(POSTNET("12345"), 20, 120, 100, 12, (0, 0, 0.6), "A ZIP Code")
    page.draw_barcode(PLANET("01234567890"), 20, 90, 200)
    page.draw_barcode(MSI("1234567", check_digits=1), 20, 40, 120, font="Helvetica")
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SAMPLE_SHA256


def test_tagged():
    _, (_, _, _, kids) = tree(sample())
    assert [alt for _, _, alt, _ in kids] == ["5555512372", "A ZIP Code", "012345678905", "12345674"]
    assert PdfReader(sample()).extract_text(0) == "12345674"


def test_bars_stand_on_one_line():
    doc = Document()
    doc.compress = False
    code = POSTNET("12345")
    width = code.columns * 72 / 198  # 22 bars an inch
    doc.add_page().draw_barcode(code, 100, 200, width)
    bars = [tuple(map(float, line.split()[:4])) for line in doc.to_bytes().decode("latin-1").split("\n")
            if line.endswith(" re")]
    assert len(bars) == len(code.tall)
    for i, ((x, y, w, h), tall) in enumerate(zip(bars, code.tall)):
        assert (x, y) == (pytest.approx(100 + i * 72 / 22, abs=0.01), 200)
        # 0.020 inch wide, and 0.125 or 0.050 inch tall
        assert (w, h) == (pytest.approx(0.0202 * 72, abs=0.01), pytest.approx(9 if tall else 3.6, abs=0.01))


def test_checks():
    page = Document().add_page()
    with pytest.raises(ValueError, match="only linear"):
        page.draw_barcode(POSTNET("12345"), 0, 0, 50, font="Helvetica")
    for kind in (POSTNET, PLANET):
        with pytest.raises(TypeError):
            kind(12345)
        with pytest.raises(ValueError, match="10,000"):
            kind("1" * 10001)
