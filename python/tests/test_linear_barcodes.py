"""EAN, UPC, Code 39, Interleaved 2 of 5, Codabar and GS1-128 barcodes, and barcodes with their text."""

import hashlib
from pathlib import Path

import pytest

from pdflib import (EAN8, EAN13, ITF, MSI, UPCA, UPCE, Codabar, Code39, Code128, Document, LinearGradient, PdfReader,
                    QRCode)
from test_structure import tree

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SAMPLE_SHA256 = "c462171459b16a7d79d53723824b8e1f81313aa06ceb052e376ebda8a5bcd255"

RETAIL = {"EAN13": EAN13, "EAN8": EAN8, "UPCA": UPCA, "UPCE": UPCE}


def make(kind, data, options):
    """The barcode of a line of testdata/linear-barcodes.txt."""
    data = data.encode("ascii").decode("unicode_escape")
    if kind in RETAIL:
        return RETAIL[kind](data, None if options == "-" else options)
    given = options.split(",")
    wide = next((int(o) for o in given if o.isdigit()), 3)
    if kind == "Code39":
        return Code39(data, full_ascii="ascii" in given, check_character="check" in given, wide=wide)
    if kind == "ITF":
        return ITF(data, check_digit="check" in given, wide=wide)
    if kind == "Codabar":
        if options == "-":
            return Codabar(data)
        return Codabar(data, start=given[0], stop=given[1], wide=wide)
    if kind == "MSI":
        return MSI(data, check_digits=0 if options == "-" else int(options))
    assert kind == "GS1"
    return Code128.gs1(data)


@pytest.mark.parametrize("line", [
    line for line in (DATA / "linear-barcodes.txt").read_text("utf-8").split("\n") if line and line[0] != "#"])
def test_shared_cases(line):
    kind, data, options, expected = line.split("\t")
    if expected.startswith("! "):
        with pytest.raises(ValueError) as error:
            make(kind, data, options)
        assert str(error.value) == expected[2:]
    else:
        code = make(kind, data, options)
        assert "".join(map(str, code.widths)) == expected
        assert code.columns == sum(code.widths) and code.rows == 1


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    page = doc.add_page(400, 400)
    page.draw_barcode(EAN13("978030640615", "51299"), 30, 280, 150, font="Helvetica")
    page.draw_barcode(EAN8("9638507"), 220, 280, 80, font="Helvetica", color=(0, 0, 0.6))
    page.draw_barcode(UPCA("03600029145"), 30, 170, 110, 80, font="Courier-Bold", font_size=9)
    page.draw_barcode(UPCE("123456"), 200, 170, 60, font="Times-Roman", alt="A UPC-E barcode")
    page.draw_barcode(Code39("PDFLIB-39"), 30, 120, 130, font="Helvetica")
    page.draw_barcode(ITF("1540014128876", check_digit=True), 200, 120, 130, font="Helvetica")
    page.draw_barcode(Codabar("40156", start="A", stop="B"), 30, 70, 100, font="Helvetica",
                      color=LinearGradient(30, 0, 130, 0, [(0, (0, 0, 0)), (1, (0.5, 0, 0))]))
    page.draw_barcode(Code128.gs1("(01)09501101530003(17)271231(10)AB-123"), 160, 60, 220, font="Helvetica")
    page.draw_barcode(Code128("too much text to write it in ten points"), 30, 20, 130, font="Helvetica")
    page.draw_barcode(EAN13("4006381333931"), 220, 5, 70, 50)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SAMPLE_SHA256


def test_the_text_is_written():
    text = PdfReader(sample()).extract_text(0)
    for piece in ("9 780306 406157", "51299", "9638 5074", "0 36000 29145 2", "0 123456 5", "PDFLIB-39",
                  "15400141288763", "40156", "(01)09501101530003(17)271231(10)AB-123",
                  "too much text to write it in ten points"):
        assert piece in text
    assert "4006381333931" not in text


def test_what_a_barcode_says():
    assert EAN13("978030640615", "51299").text == "9780306406157 51299"
    assert EAN13("978030640615", "51299").digits == "9780306406157"
    assert EAN13("978030640615", "51299").addon == "51299"
    assert UPCE("042100005264").text == "04252614"
    assert ITF("1540014128876", check_digit=True).text == "15400141288763"
    assert Codabar("40156").text == "40156"
    assert MSI("1234567", check_digits=2).text == "123456741"
    assert Code128.gs1("(10)AB12(21)345").text == "(10)AB12(21)345"


def test_function_characters():
    # The first says that it is GS1-128; the other ends a value whose length is not fixed.
    assert Code128.gs1("(10)AB12(21)345").values == [105, 102, 10, 100, 33, 34, 17, 18, 102, 18, 99, 13, 45, 0, 106]
    assert Code128.gs1("(17)271231(20)01").values == [105, 102, 17, 27, 12, 31, 20, 1, 34, 106]


def test_height():
    def bars(code, **options):
        doc = Document()
        doc.compress = False
        doc.add_page().draw_barcode(code, 100, 200, 95, **options)
        found = []
        for line in doc.to_bytes().decode("latin-1").split("\n"):
            if line.endswith(" re"):
                x, y, w, h = map(float, line.split()[:4])
                found.append((round(y - 200, 3), round(y + h - 200, 3)))
        return sorted(set(found))

    code = EAN13("4006381333931")
    assert bars(code) == [(0, 70)]
    assert bars(code, height=40) == [(0, 40)]
    # With text of 10 points, 11 points are left for it; the guards go down by 5 modules.
    assert bars(code, font="Helvetica", font_size=10) == [(6, 81), (11, 81)]
    assert bars(code, height=40, font="Helvetica", font_size=10) == [(6, 40), (11, 40)]
    assert bars(ITF("1234"), font="Helvetica") == [(11, 29)]
    both = bars(EAN13("4006381333931", "12"), height=50, font="Helvetica", font_size=10)
    assert [top for _, top in both] == [39, 50, 50]


def test_checks():
    page = Document().add_page()
    with pytest.raises(ValueError, match="only linear"):
        page.draw_barcode(QRCode("x"), 0, 0, 50, font="Helvetica")
    with pytest.raises(ValueError, match="no room for the bars"):
        page.draw_barcode(EAN13("4006381333931"), 0, 0, 95, 20, font="Helvetica", font_size=10)
    with pytest.raises(ValueError, match="height"):
        page.draw_barcode(EAN13("4006381333931"), 0, 0, 95, 0, font="Helvetica")
    with pytest.raises(ValueError, match="width"):
        page.draw_barcode(EAN13("4006381333931"), 0, 0, float("nan"), font="Helvetica")
    with pytest.raises(ValueError, match="font size"):
        page.draw_barcode(EAN13("4006381333931"), 0, 0, 95, font="Helvetica", font_size=0)
    for kind in (EAN13, Code39, ITF, Codabar, MSI):
        with pytest.raises(TypeError):
            kind(5)
        with pytest.raises(ValueError, match="10,000"):
            kind("1" * 10001)
    with pytest.raises(TypeError):
        Code128.gs1(5)
    with pytest.raises(ValueError, match="10,000"):
        Code128.gs1("(10)" + "1" * 10000)
    with pytest.raises(ValueError, match="add-on"):
        EAN13("4006381333931", 12)  # type: ignore[arg-type]


def test_tagged():
    _, (_, _, _, kids) = tree(sample())
    assert [kind for kind, _, _, _ in kids] == ["Figure"] * 10
    assert [alt for _, _, alt, _ in kids][:4] == ["9780306406157 51299", "96385074", "036000291452", "A UPC-E barcode"]
