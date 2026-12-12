import io
import re

import pytest

from pdflib import PdfName, PdfReference, PdfStream, PdfString, PdfWriter


def one_page_document():
    writer = PdfWriter()
    pages = writer.reserve()
    content = writer.add(PdfStream(b"0 0 m 100 100 l S"))
    page = writer.add(
        {
            "Type": PdfName("Page"),
            "Parent": pages,
            "MediaBox": [0, 0, 612, 792],
            "Contents": content,
        }
    )
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    info = writer.add({"Title": PdfString.text("Test"), "Producer": PdfString.text("pdflib")})
    return writer, root, info


def test_file_structure():
    writer, root, info = one_page_document()
    data = writer.to_bytes(root, info)

    assert data.startswith(b"%PDF-1.7\n%")
    assert data.endswith(b"%%EOF\n")

    startxref = int(re.search(rb"startxref\n(\d+)\n%%EOF\n$", data).group(1))
    assert data[startxref:].startswith(b"xref\n0 6\n0000000000 65535 f\r\n")

    # Every in-use entry is 20 bytes and points at "<n> 0 obj".
    table = data[startxref + len(b"xref\n0 6\n") :]
    for number in range(1, 6):
        entry = table[number * 20 : (number + 1) * 20]
        assert len(entry) == 20 and entry.endswith(b" 00000 n\r\n")
        offset = int(entry[:10])
        assert data[offset:].startswith(b"%d 0 obj\n" % number)

    assert b"trailer\n<< /Size 6 /Root 4 0 R /Info 5 0 R >>" in data
    assert b"<< /Length 17 >>\nstream\n0 0 m 100 100 l S\nendstream" in data


def test_version_header():
    writer = PdfWriter("2.0")
    root = writer.add({"Type": PdfName("Catalog")})
    assert writer.to_bytes(root).startswith(b"%PDF-2.0\n")
    with pytest.raises(ValueError):
        PdfWriter("3.0")


def test_unset_reservation_is_an_error():
    writer = PdfWriter()
    writer.reserve()
    root = writer.add({"Type": PdfName("Catalog")})
    with pytest.raises(ValueError, match="never set"):
        writer.to_bytes(root)


def test_foreign_reference_is_an_error():
    writer = PdfWriter()
    with pytest.raises(ValueError):
        writer.to_bytes(PdfReference(1))
    with pytest.raises(ValueError):
        writer.set(PdfReference(9), 1)


def test_write_to_stream():
    writer, root, info = one_page_document()
    buffer = io.BytesIO()
    writer.write(buffer, root, info)
    assert buffer.getvalue() == writer.to_bytes(root, info)


def test_independent_reader_accepts_output():
    """Cross-check the output with pypdf, a separately written PDF reader."""
    pypdf = pytest.importorskip("pypdf")
    writer, root, info = one_page_document()
    reader = pypdf.PdfReader(io.BytesIO(writer.to_bytes(root, info)), strict=True)
    assert len(reader.pages) == 1
    assert [float(v) for v in reader.pages[0].mediabox] == [0, 0, 612, 792]
    assert reader.metadata.title == "Test"
    assert reader.pages[0].get_contents().get_data() == b"0 0 m 100 100 l S"
