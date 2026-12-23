import hashlib
import struct
import sys
import zlib
from pathlib import Path

import pytest

from pdflib import Document, PdfReader
from pdflib import _ccitt
from pdflib.errors import PdfSyntaxError

DATA = Path(__file__).resolve().parents[2] / "testdata"
sys.path.insert(0, str(DATA))
import generate  # noqa: E402  the generator's own pixel patterns and CCITT encoder

# The digest of every image's description and decoded pixels (see digest()); the
# Java and .NET suites expect the same. PNG files are compared by their pixels,
# because each platform's zlib compresses differently.
IMAGES_SHA256 = "673787cc68afd2a9091cbfb9fa37776c6bcdbd629bcaafb01a7135caf30cb607"


def png_parts(data: bytes) -> tuple[bytes, bytes, bytes]:
    """A PNG's IHDR and PLTE data and its inflated IDAT data."""
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    pos, header, palette, idat = 8, b"", b"", b""
    while pos < len(data):
        (length,) = struct.unpack_from(">I", data, pos)
        kind, body = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + length]
        assert struct.unpack_from(">I", data, pos + 8 + length)[0] == zlib.crc32(kind + body)
        if kind == b"IHDR":
            header = body
        elif kind == b"PLTE":
            palette = body
        elif kind == b"IDAT":
            idat += body
        pos += 12 + length
    return header, palette, zlib.decompress(idat)


def pixels(data: bytes) -> list[bytes]:
    """A PNG's rows (all filter type 0)."""
    header, _, raw = png_parts(data)
    width, height, bits, color_type = struct.unpack(">IIBB", header[:10])
    channels = {0: 1, 2: 3, 3: 1}[color_type]
    row = (width * channels * bits + 7) // 8
    assert len(raw) == height * (row + 1)
    assert all(raw[y * (row + 1)] == 0 for y in range(height))
    return [raw[y * (row + 1) + 1:(y + 1) * (row + 1)] for y in range(height)]


def digest(images) -> str:
    h = hashlib.sha256()
    for im in images:
        h.update(f"{im.name}|{im.width}|{im.height}|{im.bits_per_component}|{im.color_space}|{im.filter or ''}|"
                 f"{im.format}\n".encode())
        h.update(b"".join(png_parts(im.data)) if im.format == "png" else im.data)
    return h.hexdigest()


def images():
    return {im.name: im for im in PdfReader.open(DATA / "images.pdf").images(0)}


def test_identical_across_languages():
    assert digest(PdfReader.open(DATA / "images.pdf").images(0)) == IMAGES_SHA256


def test_lists_images_and_forms():
    names = [im.name for im in PdfReader.open(DATA / "images.pdf").images(0)]
    assert names == ["Im1", "Im2", "Im3", "Im4", "Im5", "Im17", "Im6", "Im7", "Im8", "Im9", "Im10", "Im11", "Im12",
                     "Im14", "Im15", "Im16", "Fm1/Im13"]


@pytest.mark.parametrize("name,width,height,seed,parms,options", generate.CCITT_IMAGES)
def test_ccitt_images(name, width, height, seed, parms, options):
    im = images()[name]
    assert (im.format, im.filter, im.width, im.height) == ("png", "CCITTFaxDecode", width, height)
    # Black is 0 in the PNG, whatever BlackIs1 says: the images with BlackIs1 have Decode [1 0].
    expected = generate.pack_bits(generate.fax_rows(width, height, seed))
    assert b"".join(pixels(im.data)) == expected


def test_every_run_length_code():
    im = images()["Im17"]
    assert b"".join(pixels(im.data)) == generate.pack_bits(generate.runs_to_rows(generate.all_codes_runs()))


def test_jpeg_and_raw_pass_through():
    found = images()
    assert found["Im6"].format == "jpg" and found["Im6"].data == (DATA / "rgb.jpg").read_bytes()
    assert found["Im14"].format == "raw" and found["Im14"].filter == "JBIG2Decode"
    assert found["Im14"].data.endswith(b"not real JBIG2 segments")


def test_converted_pixels():
    found = images()
    assert pixels(found["Im7"].data)[1] == bytes([10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120])
    assert pixels(found["Im8"].data) == [bytes([0b01001111, 0b10000000]), bytes([0b10110000, 0])]  # Decode [1 0]
    header, palette, _ = png_parts(found["Im9"].data)
    assert header[9] == 3 and palette[:12] == bytes.fromhex("FF000000FF000000FF808080")
    assert pixels(found["Im9"].data) == [bytes([0x01, 0x23, 0x00]), bytes([0x32, 0x10, 0x30])]
    assert pixels(found["Im10"].data) == [bytes([255, 255, 255, 0, 255, 255]), bytes([0, 0, 0, 191, 95, 0])]  # CMYK
    assert pixels(found["Im11"].data) == [bytes.fromhex("FFFF80000001123456789ABC")]  # 16 bits
    assert pixels(found["Im12"].data) == [bytes([0b10101010, 0b10000000]), bytes([0b11110000, 0b01111111])]  # mask (its padding bits as they were)
    assert pixels(found["Im15"].data) == [bytes([1, 2, 3]), bytes([4, 5, 6])]  # ICCBased, N 3
    assert pixels(found["Im16"].data) == [bytes([64, 106, 149, 191])]  # Decode [0.25 0.75], now 8 bits
    assert pixels(found["Fm1/Im13"].data) == [bytes([0, 128, 255])]


def test_written_images_come_back():
    from pdflib import Image
    doc = Document()
    page = doc.add_page()
    page.draw_image(Image.open(DATA / "gray.jpg"), 72, 600, 100, 50)
    page.draw_image(Image.open(DATA / "rgb.png"), 72, 400, 100, 50)
    jpeg, png = PdfReader(doc.to_bytes()).images(0)
    assert jpeg.format == "jpg" and jpeg.data == (DATA / "gray.jpg").read_bytes()
    assert png.format == "png" and png.color_space == "DeviceRGB"
    assert pixels(png.data)[0] == bytes([255, 0, 0, 0, 255, 0, 0, 0, 255])  # testdata/rgb.png's first row


def test_byte_aligned_eols_either_way():
    # With EndOfLine and EncodedByteAlign, files pad either so that each EOL ends
    # on a byte boundary (as TIFF does) or so that it starts on one: both decode.
    rows = generate.fax_rows(300, 8, 6)
    ends = generate.ccitt_encode(rows, k=0, end_of_line=True, byte_align=True)
    bits = ""
    for row in rows:
        bits += "0" * (-len(bits) % 8) + generate.CCITT_EOL + generate.ccitt_1d(row)
    bits += "0" * (-len(bits) % 8)
    starts = int(bits, 2).to_bytes(len(bits) // 8, "big")
    for data in (ends, starts):
        assert _ccitt.decode(data, k=0, end_of_line=True, byte_align=True, columns=300) == generate.pack_bits(rows)


def test_ccitt_decoder_edges():
    rows = generate.fax_rows(64, 6, 9)
    data = generate.ccitt_encode(rows, k=-1)
    full = _ccitt.decode(data, k=-1, columns=64)
    assert full == generate.pack_bits(rows)
    # Damaged data: the lines before the damage are kept; Rows pads with white.
    cut = _ccitt.decode(data[: len(data) // 2], k=-1, columns=64, rows=6)
    assert len(cut) == 6 * 8 and cut[-8:] == b"\xff" * 8
    assert _ccitt.decode(b"", k=-1, columns=64) == b""
    with pytest.raises(PdfSyntaxError):
        _ccitt.decode(b"\x80" * 100, k=-1, columns=1 << 20, max_size=1000)  # each 1 bit is a white line
    with pytest.raises(PdfSyntaxError):
        _ccitt.decode(b"", columns=0)


def test_shared_color_table_is_decoded_once(monkeypatch):
    from pdflib import PdfName, PdfStream, PdfWriter

    writer = PdfWriter()
    table = writer.add(PdfStream(b"\x00\x00\x00\xff\xff\xff"))
    space = [PdfName("Indexed"), PdfName("DeviceRGB"), 1, table]
    xobjects = {f"Im{i}": writer.add(PdfStream(b"\x80", {
        "Type": PdfName("XObject"), "Subtype": PdfName("Image"), "Width": 1, "Height": 1,
        "BitsPerComponent": 1, "ColorSpace": space})) for i in range(20)}
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 1, 1],
                       "Resources": {"XObject": xobjects}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    reader = PdfReader(writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages})))
    calls = []
    decode = reader.decode_stream
    monkeypatch.setattr(reader, "decode_stream", lambda stream: calls.append(stream) or decode(stream))
    found = reader.images(0)
    assert len(found) == 20 and all(im.format == "png" for im in found)
    assert pixels(found[0].data) == [b"\x80"]
    assert len(calls) == 21  # each image's samples, and the table once


def test_ccitt_with_as_many_columns_as_there_can_be():
    from pdflib import _ccitt
    with pytest.raises(PdfSyntaxError, match="exceeds"):
        _ccitt.decode(b"\x00", columns=2**31 - 1, rows=2)
