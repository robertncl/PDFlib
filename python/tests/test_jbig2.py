import hashlib
import importlib.util
from pathlib import Path

import pytest

from pdflib import Editor, Image, PdfReader, _jbig2
from pdflib.errors import PdfSyntaxError, PdfUnsupportedError
from pdflib.filters import decode
from pdflib.objects import PdfDictionary, PdfName, PdfReference, PdfStream

DATA = Path(__file__).resolve().parents[2] / "testdata" / "jbig2"
NAMES = sorted(path.stem for path in DATA.glob("*.jb2"))
WIDTH, HEIGHT, ROW = 53, 37, 7

# All the images, the same in the Java and .NET suites.
IMAGES_SHA256 = "4e4196b17d46039e2413c80d4cc783ad95d0a76c162f961c17e11efe606d8000"


def parts(name: str) -> tuple[bytes, bytes]:
    shared = DATA / f"{name}.globals"
    return (DATA / f"{name}.jb2").read_bytes(), shared.read_bytes() if shared.exists() else b""


def raw(name: str) -> bytes:
    """The image as PDFium decodes it."""
    return (DATA / f"{name}.raw").read_bytes()


def decoded(data: bytes, shared: bytes, max_size: int) -> bytes:
    return _jbig2.decode(data, _jbig2.Shared(shared, max_size), max_size)


@pytest.mark.parametrize("name", NAMES)
def test_like_pdfium(name):
    data, shared = parts(name)
    parms = PdfDictionary({"JBIG2Globals": PdfStream(shared)}) if shared else None
    assert decode(data, PdfName("JBIG2Decode"), parms) == raw(name)
    assert _jbig2.size(data) == (WIDTH, HEIGHT)


def test_identical_across_languages():
    assert len(NAMES) == 25
    images = b"".join(decoded(*parts(name), 1 << 20) for name in NAMES)
    assert hashlib.sha256(images).hexdigest() == IMAGES_SHA256


@pytest.mark.parametrize("name", NAMES)
def test_damaged_bytes(name):
    data, shared = parts(name)
    for i in range(0, len(shared + data), 3):
        whole = bytearray(shared + data)
        whole[i] ^= 0x5A
        try:
            decoded(bytes(whole[len(shared):]), bytes(whole[:len(shared)]), 1 << 16)
        except (PdfSyntaxError, PdfUnsupportedError):
            pass
    for end in range(0, len(data), 7):
        try:
            decoded(data[:end], shared, 1 << 16)
        except (PdfSyntaxError, PdfUnsupportedError):
            pass


def test_refused():
    data, _ = parts("generic-0")
    with pytest.raises(PdfSyntaxError, match="larger than 100 bytes"):
        decoded(data, b"", 100)
    with pytest.raises(PdfSyntaxError, match="the JBIG2 image is too large"):  # a page of 65,535 x 65,535
        decoded(data[:11] + b"\0\0\xff\xff\0\0\xff\xff" + data[19:], b"", 1 << 30)
    # regions of 16,000 x 16,000 in a few bytes: without the limits, minutes of work
    large = b"\0\0\x3e\x80\0\0\x3e\x80"
    with pytest.raises(PdfSyntaxError, match="data is cut off"):
        decoded(data[:41] + large + data[49:], b"", 1 << 20)
    halftone, patterns = parts("halftone-mmr")
    with pytest.raises(PdfSyntaxError, match="the JBIG2 image is too large"):
        decoded(halftone[:59] + large + halftone[67:], patterns, 1 << 20)
    with pytest.raises(PdfSyntaxError, match="has no page"):
        decoded(b"", b"", 100)
    text, _ = parts("text-0")
    with pytest.raises(PdfSyntaxError, match="a symbol that does not exist"):  # its globals are missing
        decoded(text, b"", 1 << 20)


def segment(number: int, kind: int, data: bytes, refers: bytes = b"") -> bytes:
    """A segment with the long form of the count of others it refers to."""
    count = (7 << 29 | len(refers)).to_bytes(4, "big") + bytes((len(refers) + 8) // 8)
    return number.to_bytes(4, "big") + bytes([kind]) + count + refers + b"\1" + len(data).to_bytes(4, "big") + data


def test_small_data_cannot_ask_for_much_memory():
    # a Huffman table for all numbers, each with a line of its own, in 2 bits
    table = segment(0, 53, b"\0\x80\0\0\0\x7f\xff\xff\xff" + bytes(5000))
    with pytest.raises(PdfSyntaxError, match="has a bad Huffman table"):
        decoded(b"", table, 1 << 20)
    with pytest.raises(PdfSyntaxError, match="has too many segments"):
        decoded(bytes(11) * (1 << 17), b"", 1 << 20)
    _, symbols = parts("text-0")  # 5 of them, listed 1,048,580 times by a text region
    with pytest.raises(PdfSyntaxError, match="has too many symbols"):
        decoded(segment(9, 6, bytes(23), b"\1" * 209716), symbols, 1 << 20)


@pytest.mark.parametrize("template", range(4))
def test_large_areas(template):
    spec = importlib.util.spec_from_file_location("make_jbig2", DATA.parent / "make_jbig2.py")
    make = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(make)
    image = [[int(y > 30) for _ in range(300)] for y in range(60)]
    for x, y, width, height, value in ((100, 10, 60, 10, 1), (40, 38, 200, 3, 0), (150, 5, 1, 50, 1), (299, 0, 1, 60, 1)):
        for row in image[y:y + height]:
            row[x:x + width] = [value] * width
    data = make.page(300, 60) + make.segment(1, 38, make.generic_data(image, template))
    assert decoded(data, b"", 1 << 20) == make.pack([[1 - v for v in row] + [0] * 4 for row in image])


# -- in PDF files ------------------------------------------------------------------

def test_images_come_back_as_png():
    reader = PdfReader((DATA / "sample.pdf").read_bytes())
    images = {image.name: image for image in reader.images(0)}
    assert {name: image.format for name, image in images.items()} == {"G": "png", "T": "png", "M": "png", "W": "raw"}
    for name, source in (("G", "generic-0"), ("T", "text-1"), ("M", "mmr")):
        assert images[name].filter == "JBIG2Decode"
        assert reader.decode_stream(Image.from_bytes(images[name].data).xobject) == raw(source)


def test_shared_segments_are_decoded_once():
    reader = PdfReader((DATA / "sample.pdf").read_bytes())
    entry = PdfReference(9)  # the JBIG2Globals of the image T
    found = reader._shared_segments(entry)
    assert found is not None and reader._shared_segments(entry) is found
    stream = reader.resolve(entry)
    stream.data = stream.data + b""  # the same bytes object
    assert reader._shared_segments(entry) is found
    stream.data = b""
    assert reader._shared_segments(entry) is not found
    assert reader._shared_segments(None) is None


def test_redaction_blanks_pixels():
    editor = Editor(PdfReader((DATA / "sample.pdf").read_bytes()))
    for i in range(4):
        editor.page(0).redact(30.5, 30.5 + 100 * i, 19, 9)  # pixels 10 to 20 across and 22 to 27 down
    out = editor.to_bytes()
    assert b"JBIG2Decode" not in out  # nothing of the images that were there is left
    reader = PdfReader(out)
    images = {image.name: image for image in reader.images(0)}
    assert set(images) == {"GR1", "TR1", "MR1"}  # W's pixels are not where the PDF says, so it is gone
    for name, source in (("GR1", "generic-0"), ("TR1", "text-1"), ("MR1", "mmr")):
        expected = bytearray(raw(source))
        for y in range(22, 27):
            for x in range(10, 20):
                expected[y * ROW + x // 8] &= ~(0x80 >> x % 8)
        found = reader.decode_stream(Image.from_bytes(images[name].data).xobject)
        assert found == bytes(expected) != raw(source)
