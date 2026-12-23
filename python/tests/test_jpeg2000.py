import hashlib
from pathlib import Path

import pytest

from pdflib import Editor, Image, PdfReader, _jpx
from pdflib.errors import PdfError, PdfSyntaxError, PdfUnsupportedError
from pdflib.filters import decode
from pdflib.objects import PdfName

DATA = Path(__file__).resolve().parents[2] / "testdata" / "jpeg2000"
NAMES = sorted(path.stem for path in DATA.glob("*.jp2"))
LOSSY = {"bypass-lossy", "lossy", "lossy-gray", "tiles"}  # OpenJPEG has floating-point numbers of 32 bits

# All the samples, the same in the Java and .NET suites.
SAMPLES_SHA256 = "7e0ec721ba5d71e17981a8e22538b518f736fdc0fba3bb2c6f4d33d51320865a"


def file(name: str) -> bytes:
    return (DATA / f"{name}.jp2").read_bytes()


def raw(name: str) -> bytes:
    """The samples as OpenJPEG decodes them."""
    return (DATA / f"{name}.raw").read_bytes()


@pytest.mark.parametrize("name", NAMES)
def test_like_openjpeg(name):
    samples, reference = decode(file(name), PdfName("JPXDecode")), raw(name)
    assert len(samples) == len(reference)
    assert max(abs(a - b) for a, b in zip(samples, reference)) <= (name in LOSSY)


def test_identical_across_languages():
    assert len(NAMES) == 35
    samples = b"".join(_jpx.decode(file(name), 1 << 20) for name in NAMES)
    assert hashlib.sha256(samples).hexdigest() == SAMPLES_SHA256


def test_size():
    assert _jpx.size(file("rgba")) == (61, 47, 3, 8, True)
    assert _jpx.size(file("palette")) == (61, 47, 3, 8, True)
    assert _jpx.size(file("deep")) == (61, 47, 1, 16, True)
    data = file("rgb-unmixed")
    assert _jpx.size(data[:42] + b"\x03" + data[43:]) == (61, 47, 3, 8, False)  # 4 bits, so scaled


@pytest.mark.parametrize("name", NAMES)
def test_damaged_bytes(name):
    data = file(name)
    for i in [*range(NAMES.index(name) % 29, min(len(data), 260), 29), *range(260, len(data), 1301)]:
        for damaged in (data[:i] + bytes([data[i] ^ 0x5A]) + data[i + 1:], data[:i]):
            try:
                _jpx.decode(damaged, 1 << 20)
            except PdfError:
                pass


def test_cut_off():
    """What comes before the end of the data counts."""
    data, whole = file("order-lrcp"), raw("order-lrcp")
    cut = _jpx.decode(data[:-1200], 1 << 20)
    assert len(cut) == len(whole)
    assert sum(abs(a - b) for a, b in zip(cut, whole)) / len(whole) < 12


def test_refused():
    data = file("rgb-unmixed")
    with pytest.raises(PdfSyntaxError, match="larger than 100 bytes"):
        _jpx.decode(data, 100)
    large = b"\0\0\x3a\x98"
    with pytest.raises(PdfSyntaxError, match="too little data for its size"):  # 15,000 pixels square
        _jpx.decode(data[:8] + large * 2 + data[16:24] + large * 2 + data[32:], 1 << 30)
    with pytest.raises(PdfUnsupportedError, match="more than 16 bits"):
        _jpx.decode(data[:42] + b"\x17" + data[43:], 1 << 20)
    with pytest.raises(PdfSyntaxError, match="not a JPEG 2000 image"):
        _jpx.decode(b"", 1 << 20)


# -- in PDF files ------------------------------------------------------------------

def test_images_decoded():
    reader = PdfReader((DATA / "sample.pdf").read_bytes())
    assert [image.format for image in reader.images(0)] == ["jp2"] * 4
    images = {image.name: image for image in reader.images(0, decode=True)}
    assert {name: image.format for name, image in images.items()} == {"C": "png", "G": "png", "D": "png", "W": "jp2"}
    for name, source in (("C", "rgb"), ("G", "layers-cut"), ("D", "deep")):
        assert images[name].filter == "JPXDecode"
        assert reader.decode_stream(Image.from_bytes(images[name].data).xobject) == raw(source)


def test_redaction_blanks_pixels():
    editor = Editor(PdfReader((DATA / "sample.pdf").read_bytes()))
    for i in range(4):
        editor.page(0).redact(30.5, 30.5 + 100 * i, 19, 9)  # pixels 10 to 20 across and 32 to 37 down
    out = editor.to_bytes()
    assert b"JPXDecode" not in out  # nothing of the images that were there is left
    reader = PdfReader(out)
    images = {image.name: image for image in reader.images(0)}
    assert set(images) == {"CR1", "GR1"}  # of 16 bits, or with its pixels not where the PDF says: gone
    for name, source, n in (("CR1", "rgb", 3), ("GR1", "layers-cut", 1)):
        expected = bytearray(raw(source))
        for y in range(32, 37):
            expected[(61 * y + 10) * n:(61 * y + 20) * n] = bytes(10 * n)
        found = reader.decode_stream(Image.from_bytes(images[name].data).xobject)
        assert found == bytes(expected) != raw(source)
