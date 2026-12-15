import hashlib
import io
import os
import time

import pypdf
import pytest

from pdflib import Document, PdfDictionary, PdfName, PdfReader, PdfStream, PdfWriter, merge, split
from test_document import sample_document

TESTDATA = os.path.join(os.path.dirname(__file__), "..", "..", "testdata")

# The sample document with object streams, uncompressed: the same in every language.
COMPACT_SHA256 = "a1ce64bedb35c9a28a250f42615fe5a42ac4d44d3fdda1c387f7b2f6c6681a29"


def compact_sample(compress=False):
    doc = sample_document()
    doc.object_streams = True
    doc.compress = compress
    return doc


def test_sample_is_identical_across_languages():
    assert hashlib.sha256(compact_sample().to_bytes()).hexdigest() == COMPACT_SHA256


def test_structure():
    data = compact_sample().to_bytes()
    assert b"\nxref\n" not in data and b"trailer" not in data
    reader = PdfReader(data)
    assert not reader.repaired and reader._xref_is_stream
    assert reader.extract_text(0) == PdfReader(sample_document().to_bytes()).extract_text(0)
    assert reader.info["Title"].to_text() == "Sample"
    # Every object but the streams is in an object stream; streams stay outside.
    kinds = {number: entry[0] for number, entry in reader._entries.items()}
    for number, kind in kinds.items():
        obj = reader.get(number)
        is_stream = isinstance(obj, PdfStream)
        assert kind == ("n" if is_stream else "c"), number
    object_streams = [reader.get(n) for n, k in kinds.items() if k == "n"
                      and reader.get(n).dictionary.get("Type") == PdfName("ObjStm")]
    assert len(object_streams) == 1


@pytest.mark.parametrize("compress", [False, True])
def test_pypdf_reads_it(compress):
    data = compact_sample(compress).to_bytes()
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert len(pdf.pages) == 2 and pdf.metadata.title == "Sample"
    assert pdf.pages[0].extract_text().startswith("Hello, world")


def test_smaller():
    plain = sample_document()
    plain.compress = True
    compact = compact_sample(compress=True)
    assert len(compact.to_bytes()) < len(plain.to_bytes()) * 0.8


@pytest.mark.parametrize("compress", [False, True])
def test_encrypted(compress):
    doc = compact_sample(compress)
    doc.encrypt("user", "owner")
    data = doc.to_bytes()
    reader = PdfReader(data, "user")
    assert reader.info["Title"].to_text() == "Sample"
    assert reader.extract_text(0).startswith("Hello, world")
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    pdf.decrypt("user")
    assert pdf.metadata.title == "Sample"
    # Strings in object streams are encrypted with the stream, not one by one (7.6.2).
    assert b"Sample" not in data
    # The catalog stays outside object streams, for readers that load it before decrypting.
    assert reader._entries[reader.trailer["Root"].number][0] == "n"


def test_many_objects():
    doc = Document(object_streams=True)
    for i in range(2000):
        doc.add_page().draw_text(f"Page {i + 1}", 72, 700)
    start = time.perf_counter()
    data = doc.to_bytes()
    assert time.perf_counter() - start < 5
    reader = PdfReader(data)
    assert len(reader.pages) == 2000 and reader.extract_text(1999) == "Page 2000"
    streams = {entry[1] for entry in reader._entries.values() if entry[0] == "c"}
    assert len(streams) == 21  # 2,003 objects that are not streams, 100 a stream
    assert len(pypdf.PdfReader(io.BytesIO(data), strict=True).pages) == 2000


def test_needs_pdf_1_5():
    with pytest.raises(ValueError, match="1.5"):
        PdfWriter("1.4", object_streams=True)
    with pytest.raises(ValueError, match="1.5"):
        Document("1.4", object_streams=True)
    PdfWriter("1.5", object_streams=True)


def test_writer_with_only_streams():
    writer = PdfWriter(object_streams=True)
    pages = writer.reserve()
    content = writer.add(PdfStream(b"BT ET"))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100], "Contents": content})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    reader = PdfReader(writer.to_bytes(root))
    assert isinstance(reader.pages[0], PdfDictionary) and not reader.repaired


def test_merge_and_split():
    sample = PdfReader(sample_document().to_bytes())
    merged = PdfReader(merge([sample, sample], object_streams=True, compress=True))
    assert len(merged.pages) == 4 and merged._xref_is_stream
    parts = split(sample, object_streams=True)
    assert [len(PdfReader(p).pages) for p in parts] == [1, 1]
    assert all(b"/ObjStm" in p for p in parts)
