import hashlib
import tracemalloc
import zlib
from pathlib import Path

import pytest

from pdflib import (
    Document,
    Image,
    ImageFormatError,
    PdfArray,
    PdfName,
    PdfReader,
    PdfString,
    PdfUnsupportedError,
    decode_filters,
)

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


def load(name):
    return Image.open(TESTDATA / name)


def decoded(stream):
    d = stream.dictionary
    return decode_filters(stream.data, d.get("Filter"), d.get("DecodeParms"))


def test_jpeg_is_embedded_unchanged():
    image = load("rgb.jpg")
    assert (image.width, image.height) == (16, 8)
    d = image.xobject.dictionary
    assert d["ColorSpace"] == PdfName("DeviceRGB")
    assert d["Filter"] == PdfName("DCTDecode")
    assert d["BitsPerComponent"].value == 8
    assert image.xobject.data == (TESTDATA / "rgb.jpg").read_bytes()
    assert image.smask is None
    assert load("gray.jpg").xobject.dictionary["ColorSpace"] == PdfName("DeviceGray")


def jpeg_header(components, adobe=False, precision=8):
    out = b"\xff\xd8"
    if adobe:
        body = b"Adobe" + bytes(7)
        out += b"\xff\xee" + (len(body) + 2).to_bytes(2, "big") + body
    sof = bytes([precision, 0, 2, 0, 3, components]) + bytes(3 * components)
    return out + b"\xff\xc0" + (len(sof) + 2).to_bytes(2, "big") + sof + b"\xff\xda"


def test_cmyk_jpeg():
    image = Image.from_bytes(jpeg_header(4, adobe=True))
    assert image.xobject.dictionary["ColorSpace"] == PdfName("DeviceCMYK")
    assert [v.value for v in image.xobject.dictionary["Decode"]] == [1, 0, 1, 0, 1, 0, 1, 0]
    assert "Decode" not in Image.from_bytes(jpeg_header(4)).xobject.dictionary


def test_bad_images():
    with pytest.raises(ImageFormatError):
        Image.from_bytes(b"GIF89a")
    with pytest.raises(ImageFormatError):
        Image.from_bytes(b"\xff\xd8\xff\xda")  # no frame header
    with pytest.raises(PdfUnsupportedError):
        Image.from_bytes(jpeg_header(3, precision=12))
    with pytest.raises(ImageFormatError):
        load("interlaced-bad.png")  # flagged as interlaced, but the data is not
    with pytest.raises(ImageFormatError):
        Image.from_bytes((TESTDATA / "rgb.png").read_bytes()[:40])


@pytest.mark.parametrize("name", ["rgb", "gray2", "rgba16", "gray-alpha", "palette", "tiny"])
def test_interlaced_png_gives_the_same_pixels(name):
    # Each adam7-*.png has the pixels of adam7-*-plain.png, in seven passes.
    interlaced, plain = load(f"adam7-{name}.png"), load(f"adam7-{name}-plain.png")
    assert (interlaced.width, interlaced.height) == (plain.width, plain.height)
    for key in ("ColorSpace", "BitsPerComponent", "Mask"):
        assert interlaced.xobject.dictionary.get(key) == plain.xobject.dictionary.get(key)
    assert "DecodeParms" not in interlaced.xobject.dictionary  # rows put together, then compressed
    assert decoded(interlaced.xobject) == decoded(plain.xobject)
    assert (interlaced.smask is None) == (plain.smask is None)
    if plain.smask is not None:
        assert decoded(interlaced.smask) == decoded(plain.smask)


def test_interlaced_png_of_wide_rows():
    width, height, rows = 70_001, 3, []
    pixels = [[(x * 7 + y * x // 5) % 11 % 4 for x in range(width)] for y in range(height)]
    for x0, y0, dx, dy in ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2)):
        for row in pixels[y0::dy]:
            rows.append(b"\0" + packed(row[x0::dx]))
    header = width.to_bytes(4, "big") + height.to_bytes(4, "big") + bytes([2, 0, 0, 0, 1])
    image = Image.from_bytes(b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", header)
                             + png_chunk(b"IDAT", zlib.compress(b"".join(rows))) + png_chunk(b"IEND", b""))
    assert decoded(image.xobject) == b"".join(packed(row) for row in pixels)


def packed(row):
    """Samples of 2 bits, 4 a byte."""
    row = row + [0] * (-len(row) % 4)
    return bytes(a << 6 | b << 4 | c << 2 | d for a, b, c, d in zip(row[0::4], row[1::4], row[2::4], row[3::4]))


def test_png_alpha_inflation_is_bounded_by_its_size():
    # 2x2 RGBA whose image data inflates to 8 MiB; only the 18 bytes the size
    # needs are inflated and the rest is ignored, as libpng does.
    data = (TESTDATA / "alpha-bomb.png").read_bytes()
    tracemalloc.start()
    try:
        image = Image.from_bytes(data)
        peak = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()
    assert peak < 1 << 20
    assert decoded(image.xobject) == bytes(12)
    assert decoded(image.smask) == bytes(4)


@pytest.mark.parametrize("width, height, depth, kind", [
    (100_000, 100_000, 8, 6),
    (1, 5_000_000, 8, 6),  # not much data, but too many rows
    (20_000, 20_000, 1, 3),  # 50 MB, but its alpha has a byte a pixel
])
def test_png_too_large_to_split_alpha(width, height, depth, kind):
    header = width.to_bytes(4, "big") + height.to_bytes(4, "big") + bytes([depth, kind, 0, 0, 0])
    data = (b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", header) + png_chunk(b"PLTE", bytes(6))
            + png_chunk(b"tRNS", bytes(1)) + png_chunk(b"IDAT", zlib.compress(b"\x00")) + png_chunk(b"IEND", b""))
    with pytest.raises(ImageFormatError, match="too large"):
        Image.from_bytes(data)


def test_png_sizes_past_the_format_limit_are_refused():
    # PNG allows at most 2^31 - 1 pixels a side, as do the Java and .NET readers.
    header = (44).to_bytes(4, "big") + (0xC0000014).to_bytes(4, "big") + bytes([8, 2, 0, 0, 0])
    data = (b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", header) + png_chunk(b"IDAT", zlib.compress(b"\x00"))
            + png_chunk(b"IEND", b""))
    with pytest.raises(ImageFormatError, match="unsupported PNG header"):
        Image.from_bytes(data)


def png_chunk(kind, data):
    return len(data).to_bytes(4, "big") + kind + data + zlib.crc32(kind + data).to_bytes(4, "big")


def test_png_rgb_keeps_its_compressed_data():
    image = load("rgb.png")
    assert (image.width, image.height) == (3, 5)
    d = image.xobject.dictionary
    assert d["ColorSpace"] == PdfName("DeviceRGB")
    assert d["DecodeParms"]["Predictor"].value == 15
    assert image.smask is None
    assert decoded(image.xobject) == bytes([
        255, 0, 0, 0, 255, 0, 0, 0, 255,
        10, 20, 30, 40, 50, 60, 70, 80, 90,
        200, 100, 50, 25, 12, 6, 3, 1, 0,
        0, 0, 0, 128, 128, 128, 255, 255, 255,
        1, 2, 3, 4, 5, 6, 7, 8, 9,
    ])


def test_png_gray_alpha_is_split():
    image = load("gray-alpha.png")
    assert image.xobject.dictionary["ColorSpace"] == PdfName("DeviceGray")
    assert decoded(image.xobject) == bytes([0, 128, 255, 64])
    assert decoded(image.smask) == bytes([255, 0, 128, 32])
    assert image.smask.dictionary["ColorSpace"] == PdfName("DeviceGray")


def test_png_rgba16_is_split():
    image = load("rgba16.png")
    assert image.xobject.dictionary["BitsPerComponent"].value == 16
    assert decoded(image.xobject) == bytes([0xFF, 0xFF, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC])
    assert decoded(image.smask) == bytes([0x80, 0x00, 0xFF, 0xFF])
    assert image.smask.dictionary["BitsPerComponent"].value == 16


def test_png_palette_with_transparency():
    image = load("palette.png")
    d = image.xobject.dictionary
    assert d["ColorSpace"] == PdfArray([PdfName("Indexed"), PdfName("DeviceRGB"), 3,
                                        PdfString(bytes([255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255]))])
    assert d["BitsPerComponent"].value == 2
    assert decoded(image.xobject) == bytes([0b00011011, 0b11100100])
    assert decoded(image.smask) == bytes([0, 128, 255, 255, 255, 255, 128, 0])


def test_png_gray_color_key():
    image = load("gray-trns.png")
    assert image.smask is None
    assert [v.value for v in image.xobject.dictionary["Mask"]] == [100, 100]
    assert decoded(image.xobject) == bytes([0, 100, 200, 100])


def image_document():
    """Built the same way in the Java and .NET suites; see IMAGE_SAMPLE_SHA256."""
    doc = Document()
    jpeg = load("rgb.jpg")
    png = load("rgb.png")
    p1 = doc.add_page(612, 792)
    p1.draw_image(jpeg, 72, 600)
    p1.draw_image(png, 72, 400, width=150)
    p2 = doc.add_page(612, 792)
    p2.draw_image(jpeg, 100, 100, width=320, height=160)
    p2.draw_text("Images", 72, 700)
    return doc


# Only images embedded unchanged (JPEG, PNG without alpha) give the same
# bytes in every language: alpha images are compressed by each platform's zlib.
IMAGE_SAMPLE_SHA256 = "0270d737521fb08b04c49205ddc14f0a10a3a417eb0bf9236f05475be395ca73"


def test_image_document_is_identical_across_languages():
    assert hashlib.sha256(image_document().to_bytes()).hexdigest() == IMAGE_SAMPLE_SHA256


def test_draw_image():
    reader = PdfReader(image_document().to_bytes())
    pages = reader.pages
    x1 = pages[0]["Resources"]["XObject"]
    assert list(x1) == ["Im1", "Im2"]
    x2 = pages[1]["Resources"]["XObject"]
    assert list(x2) == ["Im1"] and x2["Im1"] == x1["Im1"]  # stored once
    assert reader.resolve(x1["Im1"]).dictionary["Subtype"] == PdfName("Image")
    content = reader.decode_stream(reader.resolve(pages[0]["Contents"]))
    # Default size: one point per pixel. Width only: height keeps the aspect ratio (150 * 5 / 3).
    assert content == b"q\n16 0 0 8 72 600 cm\n/Im1 Do\nQ\nq\n150 0 0 250 72 400 cm\n/Im2 Do\nQ\n"


def test_draw_image_height_only_and_errors():
    doc = Document()
    page = doc.add_page()
    page.draw_image(load("rgb.jpg"), 0, 0, height=4)
    assert page.content.data == b"q\n8 0 0 4 0 0 cm\n/Im1 Do\nQ\n"
    with pytest.raises(ValueError):
        page.draw_image(load("rgb.jpg"), 0, 0, width=-1)


def test_soft_mask_is_linked():
    doc = Document()
    doc.add_page().draw_image(load("gray-alpha.png"), 0, 0)
    reader = PdfReader(doc.to_bytes())
    xobject = reader.resolve(reader.pages[0]["Resources"]["XObject"]["Im1"])
    smask = reader.resolve(xobject.dictionary["SMask"])
    assert reader.decode_stream(smask) == bytes([255, 0, 128, 32])
    assert reader.decode_stream(xobject) == bytes([0, 128, 255, 64])
    # The image object loaded from the file is not changed by drawing it.
    assert "SMask" not in load("gray-alpha.png").xobject.dictionary
