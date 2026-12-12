import zlib

import pytest

from pdflib import PdfArray, PdfDictionary, PdfName, PdfSyntaxError, PdfUnsupportedError, decode_filters
from pdflib.filters import apply_predictor


def run(data, *names, parms=None):
    filters = PdfName(names[0]) if len(names) == 1 else PdfArray([PdfName(n) for n in names])
    return decode_filters(data, filters, parms)


def test_no_filter():
    assert decode_filters(b"raw", None) == b"raw"


def test_flate():
    assert run(zlib.compress(b"hello hello hello"), "FlateDecode") == b"hello hello hello"
    assert run(zlib.compress(b"abc"), "Fl") == b"abc"
    with pytest.raises(PdfSyntaxError):
        run(b"not zlib data", "FlateDecode")


def test_truncated_flate_gives_what_decoded():
    original = b"0123456789" * 200
    result = run(zlib.compress(original)[:-20], "FlateDecode")
    assert 0 < len(result) < len(original) and original.startswith(result)


def test_ascii_hex():
    assert run(b"48 65 6c6C 6f>", "ASCIIHexDecode") == b"Hello"
    assert run(b"7>", "AHx") == b"\x70"
    assert run(b"", "ASCIIHexDecode") == b""
    with pytest.raises(PdfSyntaxError):
        run(b"4X>", "ASCIIHexDecode")


def test_ascii85():
    assert run(b"9jqo^BlbD-BleB1DJ+*+F(f,q~>", "ASCII85Decode") == b"Man is distinguished"
    assert run(b"z@:E^~>", "A85") == b"\x00\x00\x00\x00abc"
    assert run(b"<~9jqo^~>", "ASCII85Decode") == b"Man "
    assert run(b"9jq o^\n~>", "ASCII85Decode") == b"Man "
    assert run(b"~>", "ASCII85Decode") == b""
    with pytest.raises(PdfSyntaxError):
        run(b"9jqo^v~>", "ASCII85Decode")


def test_run_length():
    # 2 literal bytes, then 'z' repeated 4 times, then end of data.
    assert run(bytes([1]) + b"ab" + bytes([253]) + b"z" + bytes([128]) + b"ignored", "RunLengthDecode") == b"abzzzz"


def test_filter_chain():
    data = zlib.compress(b"chained").hex().encode() + b">"
    assert run(data, "ASCIIHexDecode", "FlateDecode") == b"chained"


def test_unsupported_filters():
    for name in ("LZWDecode", "DCTDecode", "JPXDecode", "CCITTFaxDecode", "JBIG2Decode"):
        with pytest.raises(PdfUnsupportedError):
            run(b"", name)


def test_crypt_filter_passes_data_through():
    # The reader decrypts before decoding, so Crypt has nothing left to do.
    assert run(b"already decrypted", "Crypt") == b"already decrypted"


def parms(**values):
    return PdfDictionary(values)


def test_png_predictors():
    # Two rows of three bytes, one row per PNG filter type (shared vectors).
    rows = {
        0: (bytes([0, 1, 2, 3, 0, 4, 5, 6]), b"\x01\x02\x03\x04\x05\x06"),
        1: (bytes([1, 1, 1, 1, 1, 4, 1, 1]), b"\x01\x02\x03\x04\x05\x06"),
        2: (bytes([2, 1, 2, 3, 2, 3, 3, 3]), b"\x01\x02\x03\x04\x05\x06"),
        3: (bytes([3, 2, 3, 3, 3, 4, 3, 2]), b"\x02\x04\x05\x05\x07\x08"),
        4: (bytes([4, 1, 1, 1, 4, 3, 1, 1]), b"\x01\x02\x03\x04\x05\x06"),
    }
    for data, expected in rows.values():
        assert apply_predictor(data, parms(Predictor=12, Columns=3)) == expected


def test_png_paeth_with_multibyte_pixels():
    # Colors 2: the left neighbor is two bytes back.
    data = bytes([4, 10, 20, 1, 1, 4, 5, 5, 5, 5])
    assert apply_predictor(data, parms(Predictor=15, Colors=2, Columns=2)) == bytes([10, 20, 11, 21, 15, 25, 20, 30])


def test_tiff_predictor():
    data = bytes([10, 20, 1, 1, 5, 5, 2, 2])
    assert apply_predictor(data, parms(Predictor=2, Colors=2, Columns=2)) == bytes([10, 20, 11, 21, 5, 5, 7, 7])


def test_predictor_through_flate():
    raw = bytes([2, 1, 2, 3, 2, 3, 3, 3])
    p = PdfDictionary({"Predictor": 12, "Columns": 3})
    assert decode_filters(zlib.compress(raw), PdfName("FlateDecode"), p) == b"\x01\x02\x03\x04\x05\x06"


def test_bad_png_filter_type():
    with pytest.raises(PdfSyntaxError):
        apply_predictor(bytes([7, 0, 0, 0]), parms(Predictor=12, Columns=3))
