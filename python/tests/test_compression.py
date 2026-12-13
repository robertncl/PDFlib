import hashlib
import io
import os
import time

import pytest

from pdflib import (
    Assembler, Document, PdfDictionary, PdfName, PdfReader, PdfStream, PdfSyntaxError, PdfWriter, decode_filters,
    merge,
)

TESTDATA = os.path.join(os.path.dirname(__file__), "..", "..", "testdata")


def read_testdata(name):
    with open(os.path.join(TESTDATA, name), "rb") as f:
        return f.read()


# -- LZWDecode -------------------------------------------------------------


def test_lzw_example_from_the_standard():
    # ISO 32000-1, 7.4.4.2: the codes 256 45 258 258 65 259 66 257, in 9 bits.
    data = bytes.fromhex("800B6050220C0C8501")
    assert decode_filters(data, PdfName("LZWDecode")) == bytes([45, 45, 45, 45, 45, 65, 45, 45, 45, 66])


def test_lzw_pdf():
    """Page 1: EarlyChange 1, codes up to 11 bits. Page 2: EarlyChange 0 with
    a PNG predictor. Page 3: the table fills and is cleared."""
    reader = PdfReader(read_testdata("lzw.pdf"))
    assert not reader.repaired
    for index, word, count in ((0, "First", 40), (1, "Second", 30), (2, "Third", 70)):
        lines = reader.extract_text(index).split("\n")
        assert lines == [f"{word} line {i} of {count}" for i in range(1, count + 1)]


def test_lzw_agrees_with_pypdf():
    """pypdf's encoder, written separately, makes data we decode."""
    codecs = pytest.importorskip("pypdf._codecs._codecs")
    data = bytes(range(256)) * 50 + b"abcabcabc" * 3000 + os.urandom(20_000)
    encoded = codecs.LzwCodec().encode(data)
    assert decode_filters(encoded, PdfName("LZWDecode")) == data


def test_lzw_size_limit():
    zeros = read_testdata("lzw-zeros.bin")
    assert len(zeros) < 3000
    assert decode_filters(zeros, PdfName("LZWDecode")) == bytes(2_000_000)
    with pytest.raises(PdfSyntaxError, match="exceeds 1000000 bytes"):
        decode_filters(zeros, PdfName("LZWDecode"), max_size=1_000_000)


def test_lzw_is_quick():
    start = time.perf_counter()
    for _ in range(5):
        decode_filters(read_testdata("lzw-zeros.bin"), PdfName("LZWDecode"))
    assert time.perf_counter() - start < 5


def test_lzw_damaged_data():
    # A code that is not in the table yet.
    with pytest.raises(PdfSyntaxError, match="LZWDecode"):
        decode_filters(bytes.fromhex("807FC0"), PdfName("LZWDecode"))  # 256, then 511
    # Data that stops without the end code keeps what was decoded: 32 bits
    # hold the whole codes 256, 45 and 258.
    assert decode_filters(bytes.fromhex("800B6050"), PdfName("LZWDecode")) == bytes([45, 45, 45])


# -- writing compressed streams ---------------------------------------------


def sample(compress):
    doc = Document(compress=compress)
    for i in range(3):
        page = doc.add_page()
        for line in range(40):
            page.draw_text(f"Page {i + 1}, line {line + 1}: the same words again and again", 72, 780 - 18 * line)
    return doc


def test_document_compress():
    plain = PdfReader(sample(False).to_bytes())
    data = sample(True).to_bytes()
    packed = PdfReader(data)
    assert len(data) < len(sample(False).to_bytes()) / 3
    for a, b in zip(plain.pages, packed.pages):
        stream = packed.resolve(b["Contents"])
        assert stream.dictionary["Filter"] == PdfName("FlateDecode")
        assert packed.decode_stream(stream) == plain.decode_stream(plain.resolve(a["Contents"]))
    assert [packed.extract_text(i) for i in range(3)] == [plain.extract_text(i) for i in range(3)]


def test_compressed_document_agrees_with_pypdf():
    pypdf = pytest.importorskip("pypdf")
    reader = pypdf.PdfReader(io.BytesIO(sample(True).to_bytes()), strict=True)
    assert "Page 3, line 40" in reader.pages[2].extract_text()


def test_compress_and_encrypt():
    doc = sample(True)
    doc.encrypt("user", "owner")
    reader = PdfReader(doc.to_bytes(), password="user")
    stream = reader.resolve(reader.pages[0]["Contents"])
    assert stream.dictionary["Filter"] == PdfName("FlateDecode")
    assert reader.extract_text(0).startswith("Page 1, line 1:")


def test_writer_compresses_only_what_it_should():
    writer = PdfWriter(compress=True)
    big = writer.add(PdfStream(b"0 0 m 100 100 l S\n" * 100))
    tiny = writer.add(PdfStream(b"q Q"))  # would grow
    filtered = writer.add(PdfStream(b"\xff\xd8 not really a JPEG " * 50, PdfDictionary({"Filter": PdfName("DCTDecode")})))
    metadata = writer.add(PdfStream(b"<x:xmpmeta> </x:xmpmeta>" * 50, PdfDictionary({
        "Type": PdfName("Metadata"), "Subtype": PdfName("XML")})))
    empty = writer.add(PdfStream(b""))
    pages = writer.add({"Type": PdfName("Pages"), "Kids": [], "Count": 0})
    data = writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages}))
    reader = PdfReader(data)
    assert reader.get(big).dictionary["Filter"] == PdfName("FlateDecode")
    assert reader.decode_stream(reader.get(big)) == b"0 0 m 100 100 l S\n" * 100
    for ref in (tiny, metadata, empty):
        assert "Filter" not in reader.get(ref).dictionary
    assert reader.get(filtered).dictionary["Filter"] == PdfName("DCTDecode")
    # The writer's own objects are left as they were.
    assert "Filter" not in writer.get(big).dictionary
    assert writer.get(big).data == b"0 0 m 100 100 l S\n" * 100


def test_default_is_uncompressed():
    assert PdfWriter().compress is False and Document().compress is False and Assembler().compress is False
    from test_document import SAMPLE_SHA256, sample_document
    assert hashlib.sha256(sample_document().to_bytes()).hexdigest() == SAMPLE_SHA256


def test_merge_compress():
    source = PdfReader(read_testdata("classic.pdf"))
    plain = PdfReader(merge([source]))
    packed = PdfReader(merge([source], compress=True))
    stream = packed.resolve(packed.pages[0]["Contents"])
    assert stream.dictionary.get("Filter") in (None, PdfName("FlateDecode"))
    assert packed.decode_stream(stream) == plain.decode_stream(plain.resolve(plain.pages[0]["Contents"]))
