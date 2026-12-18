"""Code 128 and QR Code barcodes."""

import hashlib

import pytest

from pdflib import Code128, Document, QRCode, Shape, TilingPattern
from pdflib.barcodes import _PATTERNS, _bch, _codewords, _segment
from test_structure import tree

# Built the same way in the Java and .NET suites.
BARCODES_SHA256 = "a16c7068bd5566c8b881caf02cdf4a03473bd689e159f8ec5377b766008285f3"

# SHA-256 of each symbol's modules: a row of "0" and "1" per line, from the top, with "\n" after
# each. The same in the Java and .NET suites.
MODULES_SHA256 = {
    ("01234567", "M"): "1fd7121c43b3846a901e80806d6421d39482c61b0daf77fbbdd59d6bf87f4c50",
    ("HELLO WORLD", "Q"): "6530a3ae2fa5f14b04605284a0ef706a55c104911c38ea9bc234b39c93b2e55f",
    ("https://example.com/a?b=1", "L"): "6d54d5beb6fb387cec3494731a55c60d1c709cb40c251ad86eeff4922d40e0af",
    ("Grüße", "H"): "9ddab7564965588043afa4703d41acfc0c2aa106e1077cd80346852508f09803",
    ("日本語のテキスト", "M"): "a5a23db64e70690691101d2c1592e648b1718b507c1b917e446f7da8943ee997",
    ("x" * 300, "M"): "3efd2aaeab519e378ead906863b11e2d7ccf83e38979eaf960adfb579131e3bf",
}


def modules_digest(code: QRCode) -> str:
    text = "".join("".join("1" if m else "0" for m in row) + "\n" for row in code.modules)
    return hashlib.sha256(text.encode()).hexdigest()


def sample() -> bytes:
    doc = Document()
    doc.tagged = True
    page = doc.add_page(300, 300)
    page.draw_barcode(Code128("PDFlib-128"), 20, 230, 200)
    page.draw_barcode(Code128("0123456789"), 20, 180, 120, height=30, color=(0, 0, 0.6))
    page.draw_barcode(QRCode("https://example.com/a?b=1", "L"), 20, 20, 100)
    page.draw_barcode(QRCode("日本語のテキスト", "H"), 150, 20, 100, alt="A QR Code in Japanese")
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == BARCODES_SHA256


def test_code128_patterns():
    assert len(_PATTERNS) == 107 and len(set(_PATTERNS)) == 107
    for value, pattern in enumerate(_PATTERNS):
        widths = [int(w) for w in pattern]
        assert sum(widths) == (13 if value == 106 else 11)
        assert sum(widths[0::2]) % 2 == 0  # an even number of bar modules


@pytest.mark.parametrize("data, values", [
    ("A", [104, 33, 34, 106]),  # Start B, A, check (104 + 33) % 103
    ("1234567890", [105, 12, 34, 56, 78, 90, 85, 106]),  # code set C throughout
    ("12345", [105, 12, 34, 100, 21, 54, 106]),  # C for the pairs, then Code B for the last digit
    ("ABC1234", [104, 33, 34, 35, 99, 12, 34, 43, 106]),
    ("a\x01b", [104, 65, 98, 65, 66, 0, 106]),  # a control character shifted into code set A
    ("X1234Y56789", [104, 56, 17, 18, 19, 20, 57, 21, 99, 67, 89, 5, 106]),
])
def test_code128_values(data, values):
    code = Code128(data)
    assert code.values == values
    assert code.columns == 11 * (len(values) - 1) + 13 and code.rows == 1


def test_code128_checks():
    with pytest.raises(ValueError, match="ASCII"):
        Code128("é")
    with pytest.raises(ValueError, match="at least one"):
        Code128("")
    with pytest.raises(TypeError):
        Code128(b"bytes")  # type: ignore[arg-type]
    with pytest.raises(ValueError, match="10,000"):
        Code128("1" * 10001)


def test_qr_codewords_of_the_standard_example():
    # ISO/IEC 18004, annex I: "01234567" at version 1-M.
    words = _codewords(_segment(b"01234567", "numeric", False, 1), 16, "M", 1)
    assert bytes(words).hex(" ").upper() == (
        "10 20 0C 56 61 80 EC 11 EC 11 EC 11 EC 11 EC 11 A5 24 D4 C1 ED 36 C7 87 2C 55")


def test_bch_codes():
    assert _bch(7, 0x1F25, 12) == 0x07C94  # version information for version 7
    assert _bch(0b00101, 0x537, 10) ^ 0x5412 == 0x40CE  # level M, mask 5


@pytest.mark.parametrize("data, level, version", [
    ("1" * 41, "L", 1), ("1" * 42, "L", 2), ("A" * 25, "L", 1), ("a" * 17, "L", 1), ("a" * 14, "M", 1),
    ("a" * 15, "M", 2), ("1" * 7089, "L", 40), ("A" * 4296, "L", 40), ("a" * 2953, "L", 40),
    ("a" * 1273, "H", 40), ("hello", "H", 1),
])
def test_qr_versions(data, level, version):
    code = QRCode(data, level)
    assert code.version == version and code.size == 17 + 4 * version


def test_qr_too_much_data():
    with pytest.raises(ValueError, match="too much"):
        QRCode("1" * 7090, "L")
    with pytest.raises(ValueError, match="too much"):
        QRCode("a" * 1274, "H")
    with pytest.raises(ValueError, match="level"):
        QRCode("x", "X")
    with pytest.raises(TypeError):
        QRCode(5)  # type: ignore[arg-type]


def test_qr_format_information():
    for data, level in MODULES_SHA256:
        code = QRCode(data, level)
        m, size = code.modules, code.size
        first = [m[i][8] for i in range(6)] + [m[7][8], m[8][8], m[8][7]] + [m[8][14 - i] for i in range(9, 15)]
        second = [m[8][size - 1 - i] for i in range(8)] + [m[size - 15 + i][8] for i in range(8, 15)]
        assert first == second
        value = sum(1 << i for i, bit in enumerate(first) if bit) ^ 0x5412
        assert _bch(value >> 10, 0x537, 10) == value
        assert value >> 10 == {"L": 1, "M": 0, "Q": 3, "H": 2}[level] << 3 | code.mask
        assert m[size - 8][8]  # the dark module


def test_qr_modules_are_the_same_in_every_language():
    assert {key: modules_digest(QRCode(*key)) for key in MODULES_SHA256} == MODULES_SHA256


def test_qr_modes():
    # Numeric, alphanumeric, byte (ISO 8859-1) and UTF-8 with an ECI: the mode indicator first.
    assert _segment(b"123", "numeric", False, 1).bits[:4] == [0, 0, 0, 1]
    assert QRCode("HELLO WORLD").version == 1
    assert _segment("é".encode("latin-1"), "byte", False, 1).bits[:4] == [0, 1, 0, 0]
    assert _segment("日".encode("utf-8"), "byte", True, 1).bits[:12] == [0, 1, 1, 1, 0, 0, 0, 1, 1, 0, 1, 0]
    assert QRCode(b"\x00\xff").text == "\x00\xff"


def test_shapes():
    code = Code128("A")
    shape = code.shape(10, 20, code.columns * 2, 30)
    first = shape._ops[0]
    assert first == (b"re", (10.0, 20.0, 4.0, 30.0))  # Start B begins with a bar two modules wide
    qr = QRCode("x")
    shape = qr.shape(0, 0, qr.size, qr.size)
    assert shape._ops[0] == (b"re", (0.0, 20.0, 7.0, 1.0))  # the top row of the top-left finder
    with pytest.raises(ValueError):
        qr.shape(0, 0, 0, 10)


def test_drawing():
    doc = Document()
    page = doc.add_page()
    page.draw_barcode(Code128("ABC"), 10, 10, 50)  # 18 points tall at least
    page.draw_barcode(Code128("ABC"), 10, 100, 400)  # 15% of the width: 60
    cell = TilingPattern(2, 2).fill(Shape().rect(0, 0, 1, 1), (0, 0, 0))
    page.draw_barcode(QRCode("x"), 10, 200, 42, color=cell)
    content = page.content.data.decode("latin-1")
    assert " 18 re" in content and " 60 re" in content and "/Pattern cs" in content
    assert content.count(" re") == 2 * len(Code128("ABC")._runs()) + len(QRCode("x")._runs())
    with pytest.raises(TypeError):
        page.draw_barcode("ABC", 0, 0, 10)  # type: ignore[arg-type]


def test_tagged_figures():
    _, (_, _, _, kids) = tree(sample())
    assert [k[0] for k in kids] == ["Figure"] * 4
    assert [k[2] for k in kids] == ["PDFlib-128", "0123456789", "https://example.com/a?b=1", "A QR Code in Japanese"]
