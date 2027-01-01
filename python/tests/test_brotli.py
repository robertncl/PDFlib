"""The BrotliDecode filter (RFC 7932)."""

import hashlib
from pathlib import Path

import pytest

from pdflib import (PdfDictionary, PdfInteger, PdfName, PdfReader, PdfReference, PdfStream, PdfSyntaxError,
                    PdfUnsupportedError, PdfWriter, decode_filters)

DATA = Path(__file__).resolve().parents[2] / "testdata"
BROTLI = PdfName("BrotliDecode")
CONTENT = bytes.fromhex("8b16804254202f4631203132205466203130203230205464202842726f746c6920696e206120706167652920546a20455403")  # of a page
ROWS = bytes.fromhex("1b1d00f8a50204829d286001")  # six rows with PNG's Up filter


@pytest.mark.parametrize("line", [
    line for line in (DATA / "brotli.txt").read_text("utf-8").split("\n") if line and line[0] != "#"])
def test_shared_cases(line):
    data, expected = line.split("\t")
    if expected.startswith("! "):
        with pytest.raises(PdfSyntaxError) as error:
            decode_filters(bytes.fromhex(data), BROTLI)
        assert str(error.value) == expected[2:]
    else:
        out = decode_filters(bytes.fromhex(data), BROTLI)
        assert f"{len(out)} {hashlib.sha256(out).hexdigest()}" == expected


def test_in_a_file():
    writer = PdfWriter()
    pages = writer.reserve()
    font = writer.add({"Type": PdfName("Font"), "Subtype": PdfName("Type1"), "BaseFont": PdfName("Helvetica")})
    content = writer.add(PdfStream(CONTENT, PdfDictionary({"Filter": BROTLI})))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 200, 50], "Contents": content,
                       "Resources": {"Font": {"F1": font}}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    data = writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages}))
    assert b"/BrotliDecode" in data
    assert PdfReader(data).extract_text(0) == "Brotli in a page"


def test_predictor():
    parms = PdfDictionary({"Predictor": PdfInteger(12), "Columns": PdfInteger(4)})
    assert decode_filters(ROWS, BROTLI, parms) == b"".join(bytes([i]) * 4 for i in range(1, 7))


def test_limits():
    with pytest.raises(PdfSyntaxError, match="exceeds 29 bytes"):
        decode_filters(ROWS, BROTLI, max_size=29)
    assert len(decode_filters(ROWS, BROTLI, max_size=30)) == 30
    with pytest.raises(PdfUnsupportedError, match="dictionary of their own"):
        decode_filters(ROWS, BROTLI, PdfDictionary({"D": PdfReference(5, 0)}))


def test_cut_off():
    whole = decode_filters(CONTENT, BROTLI)
    parts = [decode_filters(CONTENT[:n], BROTLI) for n in range(len(CONTENT))]
    assert all(whole.startswith(part) for part in parts)
    assert parts == sorted(parts, key=len) and len(parts[-2]) > 40
