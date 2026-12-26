import random
import tracemalloc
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


def test_flate_with_a_preset_dictionary_is_an_error():
    # The header's FDICT bit asks for a dictionary, which PDF does not define.
    with pytest.raises(PdfSyntaxError):
        run(bytes.fromhex("783f3350305000"), "FlateDecode")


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
    with pytest.raises(PdfUnsupportedError):
        run(b"", "NoSuchDecode")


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


@pytest.mark.parametrize("columns, colors", [(1, 1), (5, 1), (9, 3), (40, 1), (333, 4)])
def test_png_predictors_on_rows_of_any_length(columns, colors):
    rng = random.Random(columns)
    size = columns * colors
    data, expected, before = b"", b"", [0] * size
    for kind in [rng.randrange(5) for _ in range(40)] + [2] * 40 + [1] * 5 + [0] * 5:
        filtered, row = rng.randbytes(size), []
        for i, value in enumerate(filtered):  # as PNG (9.2) says it
            a, c = (row[i - colors], before[i - colors]) if i >= colors else (0, 0)
            b = before[i]
            nearest = min((abs(b - c), 0, a), (abs(a - c), 1, b), (abs(a + b - 2 * c), 2, c))[2]
            row.append((value + (0, a, b, (a + b) // 2, nearest)[kind]) % 256)
        data += bytes([kind]) + filtered
        expected += bytes(row)
        before = row
    assert apply_predictor(data, parms(Predictor=15, Colors=colors, Columns=columns)) == expected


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


def test_flate_output_is_capped():
    bomb = zlib.compress(bytes(1 << 20), 9)  # about 1 KB that inflates to 1 MiB
    assert len(decode_filters(bomb, PdfName("FlateDecode"), None, max_size=1 << 20)) == 1 << 20
    with pytest.raises(PdfSyntaxError, match="exceeds"):
        decode_filters(bomb, PdfName("FlateDecode"), None, max_size=(1 << 20) - 1)


def test_every_filter_in_a_chain_is_capped():
    inner = zlib.compress(bytes(4096))
    chained = zlib.compress(inner)
    names = PdfArray([PdfName("FlateDecode"), PdfName("FlateDecode")])
    assert decode_filters(chained, names, None, max_size=4096) == bytes(4096)
    with pytest.raises(PdfSyntaxError):
        decode_filters(chained, names, None, max_size=4095)


def test_ascii85_stops_as_soon_as_it_is_too_large():
    # 'z' turns 1 byte into 4: 4 MiB of output from 1 MiB of input, checked as it goes.
    data = b"z" * (1 << 20)
    tracemalloc.start()
    try:
        with pytest.raises(PdfSyntaxError):
            decode_filters(data, PdfName("ASCII85Decode"), None, max_size=1000)
        peak = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()
    assert peak < 64 * 1024


def test_run_length_and_ascii85_output_is_capped():
    with pytest.raises(PdfSyntaxError):
        decode_filters(b"\x81\x00" * 100, PdfName("RunLengthDecode"), None, max_size=1000)  # 12800 bytes
    with pytest.raises(PdfSyntaxError):
        decode_filters(b"z" * 300 + b"~>", PdfName("ASCII85Decode"), None, max_size=1000)  # 1200 bytes


def test_png_predictor_with_huge_columns_allocates_nothing():
    # A 1 GiB row for 2 bytes of data: there is no complete row, so nothing comes out.
    parms = PdfDictionary({"Predictor": 12, "Colors": 32, "BitsPerComponent": 16, "Columns": 1 << 24})
    assert apply_predictor(b"\x00\x00", parms) == b""
    parms["Predictor"], parms["BitsPerComponent"] = 2, 8
    assert apply_predictor(b"\x00\x00", parms) == b""
