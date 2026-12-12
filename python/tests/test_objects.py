import math

import pytest

from pdflib import (
    FALSE,
    NULL,
    TRUE,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
    format_real,
    to_pdf,
)


def b(obj):
    return obj.to_bytes()


def test_null_and_booleans():
    assert b(NULL) == b"null"
    assert b(TRUE) == b"true"
    assert b(FALSE) == b"false"


def test_integers():
    assert b(PdfInteger(0)) == b"0"
    assert b(PdfInteger(-17)) == b"-17"
    assert b(PdfInteger(2**40)) == b"1099511627776"
    with pytest.raises(TypeError):
        PdfInteger(True)


@pytest.mark.parametrize(
    "value, expected",
    [
        (0.0, "0"),
        (-0.0, "0"),
        (1.0, "1"),
        (0.1, "0.1"),
        (-2.5, "-2.5"),
        (3.14159265, "3.141593"),
        (123456.5, "123456.5"),
        (1e10, "10000000000"),
        (1e-7, "0"),
        (-1e-7, "0"),
        (0.0000016, "0.000002"),
        (0.123456789, "0.123457"),
        (0.0078125, "0.007812"),
        (0.0234375, "0.023438"),
    ],
)
def test_real_formatting(value, expected):
    # These vectors are shared with the Java and .NET test suites.
    assert format_real(value) == expected
    assert b(PdfReal(value)) == expected.encode()


@pytest.mark.parametrize("value", [math.inf, -math.inf, math.nan])
def test_real_rejects_non_finite(value):
    with pytest.raises(ValueError):
        PdfReal(value)


def test_literal_string_escapes():
    assert b(PdfString(b"Hello")) == b"(Hello)"
    assert b(PdfString(b"a(b)c\\d")) == b"(a\\(b\\)c\\\\d)"
    assert b(PdfString(b"line1\nline2\r\t\b\f")) == b"(line1\\nline2\\r\\t\\b\\f)"
    assert b(PdfString(b"\x00\xff")) == b"(\x00\xff)"


def test_hex_string():
    assert b(PdfString(b"\x00\xab\xff", hex=True)) == b"<00ABFF>"
    assert b(PdfString(b"", hex=True)) == b"<>"
    assert PdfString(b"x", hex=True) == PdfString(b"x")


def test_text_string():
    assert PdfString.text("Plain").value == b"Plain"
    assert PdfString.text("Café").value == b"\xfe\xff\x00C\x00a\x00f\x00\xe9"


def test_names():
    assert b(PdfName("Type")) == b"/Type"
    assert b(PdfName("")) == b"/"
    # Examples from ISO 32000-1 Table 4.
    assert b(PdfName("A;Name_With-Various***Characters?")) == b"/A;Name_With-Various***Characters?"
    assert b(PdfName("lime Green")) == b"/lime#20Green"
    assert b(PdfName("paired()parentheses")) == b"/paired#28#29parentheses"
    assert b(PdfName("The_Key_of_F#_Minor")) == b"/The_Key_of_F#23_Minor"
    assert b(PdfName("Café")) == b"/Caf#C3#A9"
    with pytest.raises(ValueError):
        PdfName("a\x00b")


def test_reference():
    assert b(PdfReference(12)) == b"12 0 R"
    assert b(PdfReference(3, 2)) == b"3 2 R"
    with pytest.raises(ValueError):
        PdfReference(0)


def test_array():
    arr = PdfArray([1, 2.5, PdfName("X"), b"s", None, True, [3]])
    assert b(arr) == b"[1 2.5 /X (s) null true [3]]"
    assert b(PdfArray()) == b"[]"
    arr.append(PdfReference(4))
    assert arr[-1] == PdfReference(4)
    assert len(arr) == 8


def test_dictionary():
    d = PdfDictionary({"Type": PdfName("Page"), PdfName("Count"): 3})
    assert b(d) == b"<< /Type /Page /Count 3 >>"
    assert b(PdfDictionary()) == b"<< >>"
    assert d["Count"] == PdfInteger(3)
    assert PdfName("Type") in d and "Type" in d and "Missing" not in d


def test_dictionary_null_removes_entry():
    d = PdfDictionary({"A": 1, "B": 2})
    d["A"] = None
    d["B"] = NULL
    assert len(d) == 0


def test_nested_structures():
    d = PdfDictionary({"Kids": [PdfReference(3), PdfReference(4)], "Inner": {"Key": PdfName("V")}})
    assert b(d) == b"<< /Kids [3 0 R 4 0 R] /Inner << /Key /V >> >>"


def test_to_pdf_refuses_ambiguous_str():
    with pytest.raises(TypeError):
        to_pdf("Catalog")
    with pytest.raises(TypeError):
        to_pdf(object())


def test_stream_must_be_indirect():
    stream = PdfStream(b"abc")
    with pytest.raises(ValueError):
        stream.to_bytes()
    with pytest.raises(ValueError):
        PdfArray([stream]).to_bytes()


def test_stream_body_sets_length():
    stream = PdfStream(b"BT ET", {"Filter": PdfName("None")})
    out = bytearray()
    stream.write_indirect(out)
    assert bytes(out) == b"<< /Filter /None /Length 5 >>\nstream\nBT ET\nendstream"
