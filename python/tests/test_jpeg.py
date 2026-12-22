import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, Image, PdfReader, _jpeg
from pdflib.errors import PdfSyntaxError, PdfUnsupportedError
from pdflib.filters import decode
from pdflib.objects import PdfDictionary, PdfInteger, PdfName, PdfStream

DATA = Path(__file__).resolve().parents[2] / "testdata"
NAMES = ["cmyk", "gray", "gray-progressive", "rgb", "ycc-420-progressive", "ycc-420-restarts", "ycc-422", "ycc-444",
         "ycck"]

# All the samples, the same in the Java and .NET suites.
SAMPLES_SHA256 = "7bb0cf77c1f6cd81131e1b17abd46dd37f0a7b64ed0f2e4838f3333747e009ed"


def jpeg(name: str) -> bytes:
    return (DATA / "jpeg" / f"{name}.jpg").read_bytes()


def samples(name: str, parms: PdfDictionary | None = None) -> bytes:
    return decode(jpeg(name), PdfName("DCTDecode"), parms)


def all_samples() -> bytes:
    return b"".join(samples(name) for name in NAMES)


def test_identical_across_languages():
    assert hashlib.sha256(all_samples()).hexdigest() == SAMPLES_SHA256


@pytest.mark.parametrize("name", NAMES)
def test_like_libjpeg(name):
    decoded, reference = samples(name), (DATA / "jpeg" / f"{name}.raw").read_bytes()
    assert len(decoded) == len(reference)
    assert max(abs(a - b) for a, b in zip(decoded, reference)) <= 3


def test_color_transform():
    off, on = (PdfDictionary({"ColorTransform": PdfInteger(v)}) for v in (0, 1))
    assert samples("ycc-444", off) != samples("ycc-444", on) == samples("ycc-444")
    assert samples("rgb", on) == samples("rgb")  # its Adobe marker says RGB, which comes first
    gray = samples("ycc-444", off)[::3]  # the luma
    pixels = zip(gray, *(samples("ycc-444")[i::3] for i in range(3)))
    assert max(abs(y - (299 * r + 587 * g + 114 * b) / 1000) for y, *rgb in pixels
               if all(0 < v < 255 for v in rgb) for r, g, b in [rgb]) < 3  # those that are not clipped


def test_damage():
    data = jpeg("ycc-420-restarts")
    whole = samples("ycc-420-restarts")
    cut = _jpeg.decode(data[:-200], None, 1 << 20)
    assert len(cut) == len(whole) and cut[:45 * 3 * 8] == whole[:45 * 3 * 8]  # what comes before the cut
    assert cut[-3:] == bytes([128] * 3)  # what is lost is gray
    at = data.index(b"\xff\xd1") + 4
    hurt = _jpeg.decode(data[:at] + b"\xff\xfe\x00\x02" + data[at:], None, 1 << 20)
    assert len(hurt) == len(whole)


@pytest.mark.parametrize("name", NAMES)
def test_damaged_bytes(name):
    data = jpeg(name)
    for i in range(2, len(data), 5 if len(data) < 1500 else 11):
        try:
            _jpeg.decode(data[:i] + bytes([data[i] ^ 0x5A]) + data[i + 1:], None, 1 << 20)
        except (PdfSyntaxError, PdfUnsupportedError):
            pass


def test_refused():
    data = jpeg("gray")
    frame = data.index(b"\xff\xc0")
    with pytest.raises(PdfSyntaxError, match="larger than 100 bytes"):
        _jpeg.decode(data, None, 100)
    with pytest.raises(PdfSyntaxError, match="too little data for its size"):  # 15,000 pixels square
        _jpeg.decode(data[:frame + 5] + b"\x3a\x98\x3a\x98" + data[frame + 9:], None, 1 << 28)
    with pytest.raises(PdfUnsupportedError, match="arithmetic"):
        _jpeg.decode(data[:frame + 1] + b"\xc9" + data[frame + 2:], None, 1 << 28)
    with pytest.raises(PdfUnsupportedError, match="12-bit"):
        _jpeg.decode(data[:frame + 4] + b"\x0c" + data[frame + 5:], None, 1 << 28)
    scan = data[data.index(b"\xff\xda"):-2]
    with pytest.raises(PdfSyntaxError, match="too many scans"):
        _jpeg.decode(data[:-2] + scan * 100, None, 1 << 28)


# -- in PDF files ------------------------------------------------------------------

def page(*names: str, change=None) -> bytes:
    doc = Document()
    drawn = doc.add_page(300, 300)
    for i, name in enumerate(names):
        image = Image.from_bytes(jpeg(name))
        if change:
            change(image)
        drawn.draw_image(image, 10, 10 + 100 * i, 90, 70)  # 2 points a pixel
    return doc.to_bytes()


def test_images_decoded():
    data = page("ycc-444", "gray", "ycck")
    assert [image.format for image in PdfReader(data).images(0)] == ["jpg"] * 3
    images = PdfReader(data).images(0, decode=True)
    assert [image.format for image in images] == ["png"] * 3
    for image, name in zip(images[:2], ("ycc-444", "gray")):
        assert image.filter == "DCTDecode"
        # embed the PNG again: the samples are those of the JPEG image
        again = Image.from_bytes(image.data).xobject
        reader = PdfReader(page("gray"))
        assert reader.decode_stream(PdfStream(again.data, PdfDictionary({
            k: v for k, v in again.dictionary.items()}))) == samples(name)


def wrong_size(image: Image) -> None:
    """The same number of samples, but in rows of another length."""
    image.xobject.dictionary["Width"], image.xobject.dictionary["Height"] = PdfInteger(35), PdfInteger(45)


def test_images_of_another_size_are_left():
    assert PdfReader(page("ycc-444", change=wrong_size)).images(0, decode=True)[0].format == "jpg"


def redacted(data: bytes) -> bytes:
    editor = Editor(PdfReader(data))
    editor.page(0).redact(30, 30, 20, 10)  # pixels 10 to 20 across and 20 to 25 down
    return editor.to_bytes()


def test_redaction_blanks_pixels():
    out = redacted(page("ycc-420-progressive"))
    assert b"\xff\xd8\xff" not in out  # the JPEG image has left the file
    images = pypdf.PdfReader(io.BytesIO(out)).pages[0]["/Resources"]["/XObject"]
    assert len({images.raw_get(name).idnum for name in images}) == 1  # the old name stands for the copy too
    image = next(iter(images.values())).get_object()
    assert image["/Filter"] == "/FlateDecode" and (image["/Width"], image["/Height"]) == (45, 35)
    expected = bytearray(samples("ycc-420-progressive"))
    for y in range(20, 25):
        expected[(45 * y + 10) * 3:(45 * y + 20) * 3] = bytes(30)
    assert image.get_data() == bytes(expected)


def test_redaction_removes_images_of_another_size():
    """Their pixels are not where the PDF says, so blanking could miss what is to go."""
    out = redacted(page("ycc-444", change=wrong_size))
    assert b"\xff\xd8\xff" not in out and PdfReader(out).images(0) == []
