import hashlib
from pathlib import Path

import pytest

from pdflib import Editor, Image, PdfReader, _jbig2
from pdflib.errors import PdfSyntaxError, PdfUnsupportedError
from pdflib.filters import decode
from pdflib.objects import PdfDictionary, PdfName, PdfStream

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


@pytest.mark.parametrize("name", NAMES)
def test_like_pdfium(name):
    data, shared = parts(name)
    parms = PdfDictionary({"JBIG2Globals": PdfStream(shared)}) if shared else None
    assert decode(data, PdfName("JBIG2Decode"), parms) == raw(name)
    assert _jbig2.size(data) == (WIDTH, HEIGHT)


def test_identical_across_languages():
    assert len(NAMES) == 25
    images = b"".join(_jbig2.decode(*parts(name), 1 << 20) for name in NAMES)
    assert hashlib.sha256(images).hexdigest() == IMAGES_SHA256


@pytest.mark.parametrize("name", NAMES)
def test_damaged_bytes(name):
    data, shared = parts(name)
    for i in range(0, len(shared + data), 3):
        whole = bytearray(shared + data)
        whole[i] ^= 0x5A
        try:
            _jbig2.decode(bytes(whole[len(shared):]), bytes(whole[:len(shared)]), 1 << 16)
        except (PdfSyntaxError, PdfUnsupportedError):
            pass
    for end in range(0, len(data), 7):
        try:
            _jbig2.decode(data[:end], shared, 1 << 16)
        except (PdfSyntaxError, PdfUnsupportedError):
            pass


def test_refused():
    data, _ = parts("generic-0")
    with pytest.raises(PdfSyntaxError, match="larger than 100 bytes"):
        _jbig2.decode(data, b"", 100)
    with pytest.raises(PdfSyntaxError, match="the JBIG2 image is too large"):  # a page of 65,535 x 65,535
        _jbig2.decode(data[:11] + b"\0\0\xff\xff\0\0\xff\xff" + data[19:], b"", 1 << 30)
    # regions of 16,000 x 16,000 in a few bytes: without the limits, minutes of work
    large = b"\0\0\x3e\x80\0\0\x3e\x80"
    with pytest.raises(PdfSyntaxError, match="data is cut off"):
        _jbig2.decode(data[:41] + large + data[49:], b"", 1 << 20)
    halftone, patterns = parts("halftone-mmr")
    with pytest.raises(PdfSyntaxError, match="the JBIG2 image is too large"):
        _jbig2.decode(halftone[:59] + large + halftone[67:], patterns, 1 << 20)
    with pytest.raises(PdfSyntaxError, match="has no page"):
        _jbig2.decode(b"", b"", 100)
    text, _ = parts("text-0")
    with pytest.raises(PdfSyntaxError, match="a symbol that does not exist"):  # its globals are missing
        _jbig2.decode(text, b"", 1 << 20)


# -- in PDF files ------------------------------------------------------------------

def test_images_come_back_as_png():
    reader = PdfReader((DATA / "sample.pdf").read_bytes())
    images = {image.name: image for image in reader.images(0)}
    assert {name: image.format for name, image in images.items()} == {"G": "png", "T": "png", "M": "png", "W": "raw"}
    for name, source in (("G", "generic-0"), ("T", "text-1"), ("M", "mmr")):
        assert images[name].filter == "JBIG2Decode"
        assert reader.decode_stream(Image.from_bytes(images[name].data).xobject) == raw(source)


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
