import io
from pathlib import Path

import pytest

from pdflib import (
    NULL,
    PdfArray,
    PdfInteger,
    PdfName,
    PdfReader,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
    PdfSyntaxError,
    PdfWriter,
)

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


def open_fixture(name):
    return PdfReader(TESTDATA / name)


def check_classic(reader):
    """Facts about classic.pdf; the Java and .NET suites check the same ones."""
    assert reader.version == "1.4"
    assert reader.catalog["Type"] == PdfName("Catalog")
    pages = reader.pages
    assert len(pages) == 2
    assert reader.resolve(pages[0]["Contents"]).data == b"BT /F1 12 Tf (Hi) Tj ET"
    assert pages[1]["MediaBox"] == PdfArray([0, PdfReal(-0.5), PdfReal(4.0), PdfReal(300.25)])
    assert pages[1]["Rotate"] == PdfInteger(90)

    info = reader.info
    assert info["Title"] == PdfString(b"Strings (nested (parens)) \\ A0x\x053 splitline")
    assert info["Subject"] == PdfString(b"Hello ")
    assert info["Keywords"] == PdfString(b"a\nb")
    assert info["Custom"] == PdfName("A Bé")
    assert info["Flags"] == PdfArray([True, False, None, PdfReference(1), -17, 3.25])
    assert reader.object_numbers == [1, 2, 3, 4, 5, 6, 7]


def test_classic():
    reader = open_fixture("classic.pdf")
    check_classic(reader)
    assert not reader.repaired
    assert not reader.is_encrypted


def test_broken_xref_is_rebuilt():
    reader = open_fixture("broken-xref.pdf")
    check_classic(reader)
    assert reader.repaired


def test_missing_xref_is_rebuilt():
    reader = open_fixture("no-xref.pdf")
    assert reader.repaired
    assert len(reader.pages) == 2
    assert reader.info is None  # no trailer, so no Info
    assert reader.catalog["Type"] == PdfName("Catalog")


def test_incremental_update():
    reader = open_fixture("incremental.pdf")
    assert not reader.repaired
    assert len(reader.pages) == 1
    assert reader.info["Title"] == PdfString(b"Updated")
    assert reader.get(6) is NULL  # deleted by the update
    assert reader.get(8)["Added"].value is True
    assert reader.resolve(reader.pages[0]["Contents"]).data == b"BT /F1 12 Tf (Hi) Tj ET"
    assert reader.object_numbers == [1, 2, 3, 4, 5, 7, 8]


def test_xref_stream_and_object_stream():
    reader = open_fixture("xref-stream.pdf")
    assert not reader.repaired
    assert reader.version == "1.5"
    pages = reader.pages
    assert len(pages) == 1
    assert pages[0]["MediaBox"] == PdfArray([0, 0, 595, 842])
    contents = reader.resolve(pages[0]["Contents"])
    assert reader.decode_stream(contents) == b"0 0 m 595 842 l S"
    assert reader.info["Title"] == PdfString(b"XRef stream")
    assert reader.object_numbers == [1, 2, 3, 4, 5, 6, 7]


def test_missing_object_is_null():
    reader = open_fixture("classic.pdf")
    assert reader.get(999) is NULL
    assert reader.resolve(PdfReference(999)) is NULL


def test_sources():
    data = (TESTDATA / "classic.pdf").read_bytes()
    assert len(PdfReader(data).pages) == 2
    assert len(PdfReader(io.BytesIO(data)).pages) == 2
    assert len(PdfReader(str(TESTDATA / "classic.pdf")).pages) == 2
    assert len(PdfReader.open(TESTDATA / "classic.pdf").pages) == 2


def test_not_a_pdf():
    with pytest.raises(PdfSyntaxError):
        PdfReader(b"hello world")


def test_page_tree_cycle_is_ignored():
    writer = PdfWriter()
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page, pages], "Count": 1})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    assert len(PdfReader(writer.to_bytes(root)).pages) == 1


def test_long_length_chain_does_not_overflow_the_stack():
    # Each stream's /Length refers to the next stream, 2000 deep.
    reader = open_fixture("length-chain.pdf")
    content = reader.resolve(reader.pages[0]["Contents"])
    assert isinstance(content, PdfStream)
    assert content.data == b"q Q"
    for number in reader.object_numbers:
        reader.get(number)


def test_xref_stream_cannot_claim_more_objects_than_the_file_holds():
    # A cross-reference stream of about a hundred bytes claims 50 million objects.
    reader = open_fixture("xref-stream-bomb.pdf")
    assert reader.repaired
    assert len(reader.pages) == 1
    assert len(reader.object_numbers) < 10


def test_decoded_object_streams_are_kept_within_a_budget():
    # Three object streams decode to 30 MB each; object 13 is in the first one again.
    reader = open_fixture("object-stream-cache.pdf")
    assert not reader.repaired
    for number, text in ((10, b"s1"), (11, b"s2"), (12, b"s3"), (13, b"s4")):
        assert reader.get(number) == PdfString(text)
        assert reader._object_stream_bytes <= 64 * 1024 * 1024
    with pytest.raises(PdfSyntaxError, match="more objects than the file"):
        reader.get(14)  # its stream claims a billion objects


def test_round_trip_through_writer():
    writer = PdfWriter("1.6")
    pages = writer.reserve()
    content = writer.add(PdfStream(b"0 0 m 10 10 l S", {"Custom": PdfString.text("Ünïcödé")}))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 612.5, 792], "Contents": content})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
    info = writer.add({"Title": PdfString(b"a(b)c\\d\n", hex=False), "Odd": PdfName("lime Green")})

    reader = PdfReader(writer.to_bytes(root, info))
    assert not reader.repaired
    assert reader.version == "1.6"
    assert reader.get(page) == writer.get(page)
    assert reader.get(content) == writer.get(content)
    assert reader.info == writer.get(info)
    # Writing what was read gives the same bytes again.
    copy = PdfWriter("1.6")
    for number in reader.object_numbers:
        copy.add(reader.get(number))
    assert copy.to_bytes(root, info) == writer.to_bytes(root, info)


def test_reads_pypdf_output():
    """Read a file produced by pypdf, a separately written library."""
    pypdf = pytest.importorskip("pypdf")
    out = io.BytesIO()
    w = pypdf.PdfWriter()
    w.add_blank_page(width=300, height=400)
    w.add_blank_page(width=500, height=600)
    w.add_metadata({"/Title": "From pypdf"})
    w.write(out)
    reader = PdfReader(out.getvalue())
    assert not reader.repaired
    assert [[v.value for v in p["MediaBox"]] for p in reader.pages] == [[0, 0, 300, 400], [0, 0, 500, 600]]
    assert reader.info["Title"] == PdfString(b"From pypdf")


def _classic_xref(objects: list[bytes]) -> bytes:
    out = bytearray(b"%PDF-1.7\n")
    offsets = []
    for number, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % number + body + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f\r\n" % (len(objects) + 1)
    for offset in offsets:
        out += b"%010d 00000 n\r\n" % offset
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, xref)
    return bytes(out)


def test_damaged_object_does_not_spill_into_the_next():
    # Object 2 is an unterminated string; object 3 follows it and must still read.
    data = _classic_xref([b"<< /Type /Catalog /Pages 4 0 R >>", b"(unterminated", b"(three)",
                          b"<< /Type /Pages /Kids [] /Count 0 >>"])
    reader = PdfReader(data)
    assert reader.get(3) == PdfString(b"three")
    with pytest.raises(PdfSyntaxError):
        reader.get(2)


def test_repairing_many_overlapping_objects_takes_linear_time():
    # Each object opens a string that never closes, so without bounds every
    # object would be read to the end of the file: quadratic, minutes here.
    import time

    data = b"%PDF-1.7\n" + b"".join(b"%d 0 obj (\n" % (i + 1) for i in range(20000))
    started = time.monotonic()
    with pytest.raises(PdfSyntaxError):
        PdfReader(data)
    assert time.monotonic() - started < 10


def test_pages_are_found_once():
    reader = open_fixture("classic.pdf")
    first = reader.pages
    assert reader.pages == first and reader.pages is not first  # a fresh list each time
    first.clear()
    assert len(reader.pages) == 2


def test_pages_stay_the_same_when_a_later_read_repairs_the_file():
    # The cross-reference table points object 2 (the page tree, two pages) at its first
    # definition and object 5 (a content stream) at the wrong place. Reading object 5 rebuilds
    # the table, where the later definition of object 2, with one page, wins. Page numbers given
    # out before that must still work.
    parts = [b"%PDF-1.7\n"]
    offsets = {}

    def obj(number, body):
        offsets.setdefault(number, sum(map(len, parts)))
        parts.append(b"%d 0 obj\n%s\nendobj\n" % (number, body))

    obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>")
    obj(3, b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R >>")
    obj(4, b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>")
    obj(5, b"<< /Length 0 >>\nstream\n\nendstream")
    obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
    offsets[5] = offsets[1]
    xref = sum(map(len, parts))
    parts.append(b"xref\n0 6\n0000000000 65535 f\r\n")
    parts += [b"%010d 00000 n\r\n" % offsets[n] for n in range(1, 6)]
    parts.append(b"trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % xref)
    reader = PdfReader(b"".join(parts))
    assert len(reader.pages) == 2 and not reader.repaired
    assert reader.extract_text(0) == ""
    assert reader.repaired
    assert len(reader.pages) == 2
    assert reader.extract_text(1) == ""


def test_per_page_calls_on_many_pages_are_quick():
    # Each call used to copy the whole page list, so a loop over the pages took quadratic time: one
    # file took many times as long as the same pages in 20 files. How fast the machine is does not matter.
    import time

    from pdflib import Assembler, Editor, PdfWriter

    def build(count):
        writer = PdfWriter()
        pages = writer.reserve()
        kids = [writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 10, 10]})
                for _ in range(count)]
        writer.set(pages, {"Type": PdfName("Pages"), "Kids": kids, "Count": len(kids)})
        return writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages}))

    def seconds(data, count):
        """How long the reader, the editor and the assembler take."""
        reader = PdfReader(data)
        assert len(reader.pages) == count
        times = [time.perf_counter()]
        for i in range(count):
            assert reader.annotations(i) == [] and reader.images(i) == []
        assert reader.fields() == []
        times.append(time.perf_counter())
        editor = Editor(PdfReader(data))
        for i in range(count):
            editor.page(i)
        times.append(time.perf_counter())
        out = Assembler()
        for i in range(count):
            out.add_pages(reader, [i])
        times.append(time.perf_counter())
        return [end - start for start, end in zip(times, times[1:])]

    short = build(1000)
    parts = [0.0, 0.0, 0.0]
    for _ in range(20):
        parts = [total + part for total, part in zip(parts, seconds(short, 1000))]
    for whole, part in zip(seconds(build(20_000), 20_000), parts):
        assert whole < 3 * part + 0.4


def test_an_empty_page_tree_root_and_huge_image_sizes_read_as_in_java_and_net():
    def pdf(pages: str, extra: str = "") -> bytes:
        return (f"%PDF-1.7\n1 0 obj\n<</Type/Catalog/Pages {pages}>>\nendobj\n{extra}trailer\n<</Root 1 0 R>>\n").encode()

    # an empty dictionary has no Type, so it counts as a page, like any dictionary that is not a page tree node
    assert len(PdfReader(pdf("<<>>")).pages) == 1
    assert len(PdfReader(pdf("null")).pages) == 0
    page = ("2 0 obj\n<</Type/Page/Resources<</XObject<</I 3 0 R>>>>>>\nendobj\n"
            "3 0 obj\n<</Subtype/Image/Width 2147483648/Height 1/Length 1>>\nstream\nx\nendstream\nendobj\n")
    image = PdfReader(pdf("2 0 R", page)).images(0)[0]
    assert (image.width, image.height, image.format) == (-1, 1, "raw")
