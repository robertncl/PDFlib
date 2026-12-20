"""GIF and BMP images. The decoded pixels of each test file are the same in
every language: see PIXELS_SHA256 and pixel_digest()."""

import hashlib
import struct
from pathlib import Path

import pytest

from pdflib import Document, Image, ImageFormatError, PdfArray, PdfReader, decode_filters

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


def load(name):
    return Image.open(TESTDATA / name)


def decoded(stream):
    d = stream.dictionary
    return decode_filters(stream.data, d.get("Filter"), d.get("DecodeParms"))


def pixel_digest(image) -> str:
    """SHA-256 of the width and height (4 bytes each, big-endian), then "I" and
    the palette for indexed color or "R" for RGB, the decoded samples, then "A"
    and the decoded soft mask if there is one, then "M" and the color key if there is one."""
    d = image.xobject.dictionary
    h = hashlib.sha256(struct.pack(">II", image.width, image.height))
    space = d["ColorSpace"]
    h.update(b"I" + space[3].value if isinstance(space, PdfArray) else b"R")
    h.update(decoded(image.xobject))
    if image.smask is not None:
        h.update(b"A" + decoded(image.smask))
    if "Mask" in d:
        h.update(b"M" + bytes(v.value for v in d["Mask"]))
    return h.hexdigest()


# The same in the Java and .NET suites.
PIXELS_SHA256 = {
    "bgra-v4.bmp": "cc8b05437574b412ee2ecf68c7ccce9106897a6ef173653ff66acc6c76213405",
    "bgrx32.bmp": "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49",
    "interlaced.gif": "270f28d8d1a4b444bd0c3f63aa30fe486bd37ae29706a9647ebb22c3c416cb0a",
    "mono1.bmp": "4950b67a24a6955b4723265fd109a3c8d7956c608b067de90bcbd80a9e8bd2a4",
    "os2-core.bmp": "acdf94d9ad03002b8d4108e9b91cb63bd9b1895ded18673ef13aae1baa4f276a",
    "pal.gif": "2423e9d82262d63ce5d67208e5e66d63c21859c3daf00dbcf9277a7230773a2a",
    "pal4.bmp": "0992a56c83d694fc7e7d00456f1876c04c93627f50fd64faf4e00b161d2daa4a",
    "pal8.bmp": "727f74e885e6e9ee7eb23574b89672d82c771f414552efa29ee2b5ee381205d2",
    "rgb24.bmp": "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49",
    "rgb565.bmp": "bf9817d818a88a5bf2e5edc8a3270b464f309759858d3b9df9b3f692afb2e563",
    "rle4.bmp": "b4969ce91565fbce46f7c161ccb1ad06ed8ece8f81fda09d6b723483a1e3e896",
    "rle8.bmp": "778a389c0b4c64c2f052cd7e82798a40ae64c3255b2315ff384d896c55a3b6ca",
    "topdown24.bmp": "251388b8e86524fdc6c5bad44831b4b25013459d4190820c5ef2ea4ab2249539",
    "transparent.gif": "77ba107504c593699e6b963f7e0e651c83a4f6b73a47eae6b0ae741447a15ebc",
}


@pytest.mark.parametrize("name", sorted(PIXELS_SHA256))
def test_pixels_are_the_same_in_every_language(name):
    assert pixel_digest(load(name)) == PIXELS_SHA256[name]


def rgb_at(image, x, y):
    """The color of pixel (x, y), from the top left."""
    data = decoded(image.xobject)
    space = image.xobject.dictionary["ColorSpace"]
    if isinstance(space, PdfArray):
        i = data[y * image.width + x]
        return tuple(space[3].value[3 * i : 3 * i + 3])
    return tuple(data[3 * (y * image.width + x) : 3 * (y * image.width + x) + 3])


def test_pixels():
    # The test pictures: pixel (x, y) is (19x, 37y, 23(x + y)), each mod 256.
    for name in ("rgb24.bmp", "bgrx32.bmp"):
        image = load(name)
        assert (image.width, image.height) == (13, 7) and image.smask is None
        assert rgb_at(image, 0, 0) == (0, 0, 0) and rgb_at(image, 12, 6) == (228, 222, 158)
    # Hand-made: rows top to bottom whatever the order in the file.
    assert rgb_at(load("topdown24.bmp"), 2, 3) == (100, 60, 18)
    assert rgb_at(load("os2-core.bmp"), 2, 3) == (232, 11, 23)  # index 14 + 9, blue i, green i // 2, red 255 - i
    assert rgb_at(load("pal4.bmp"), 3, 2) == (150, 24, 112)  # index 7: (255 - 15i, 40i, 16i), each mod 256
    image = load("rle8.bmp")  # each row: a run of 4, an absolute run of 5, a gap of 2, a run of 2
    row = [rgb_at(image, x, 0)[2] for x in range(13)]  # blue is the index
    assert row == [16, 16, 16, 16, 20, 21, 22, 23, 24, 0, 0, 99, 99]
    image = load("rle4.bmp")  # a run of 5 alternating two indexes, 3 absolute, a run of 3
    top = [rgb_at(image, x, 0) for x in range(11)]
    indexes = [1, 8, 1, 8, 1, 9, 10, 11, 7, 7, 7]  # the top row is the last in the file: run 0x18
    assert top == [(255 - i * 15, (i * 40) % 256, (i * 16) % 256) for i in indexes]
    assert rgb_at(load("rgb565.bmp"), 3, 1) == (49, 36, 33)  # (6, 9, 4) of (31, 63, 31), rounded


def test_alpha_and_transparency():
    image = load("bgra-v4.bmp")
    alpha = decoded(image.smask)
    assert alpha[:13] == bytes([255] * 6 + [80] * 7)
    assert rgb_at(image, 1, 0) == (200, 0, 10)  # blue 10x, green 30y, red 200
    image = load("transparent.gif")
    assert [v.value for v in image.xobject.dictionary["Mask"]] == [3, 3] and image.smask is None
    assert "Mask" not in load("pal.gif").xobject.dictionary
    gif = load("interlaced.gif")
    assert (gif.width, gif.height) == (40, 37)


def gif(width, height, lzw, *, min_size=2, table=b"\x00\x00\x00\xff\xff\xff\xff\x00\x00\x00\xff\x00", flags=0x81):
    header = b"GIF89a" + struct.pack("<HHBBB", width, height, flags, 0, 0) + table
    descriptor = b"\x2c" + struct.pack("<HHHHB", 0, 0, width, height, 0)
    blocks = b"".join(bytes([len(lzw[i : i + 255])]) + lzw[i : i + 255] for i in range(0, len(lzw), 255))
    return header + descriptor + bytes([min_size]) + blocks + b"\x00\x3b"


def pack_codes(codes, sizes):
    bits = nbits = 0
    out = bytearray()
    for code, size in zip(codes, sizes):
        bits |= code << nbits
        nbits += size
        while nbits >= 8:
            out.append(bits & 255)
            bits >>= 8
            nbits -= 8
    if nbits:
        out.append(bits)
    return bytes(out)


def test_gif_lzw():
    # Clear, 1, 1 (adds 6 = 1 1), 6 (adds 7 = 1 1; the table is full at 3 bits, so codes are 4),
    # 8 = the code being made (1 1 1: "KwKwK"), end.
    lzw = pack_codes([4, 1, 1, 6, 8, 5], [3, 3, 3, 3, 4, 4])
    image = Image.from_bytes(gif(7, 1, lzw))
    assert decoded(image.xobject) == bytes([1] * 7)
    # The data running out early leaves the rest 0; codes past the pixels are ignored.
    image = Image.from_bytes(gif(4, 2, pack_codes([4, 2, 2], [3, 3, 3])))
    assert decoded(image.xobject) == bytes([2, 2, 0, 0, 0, 0, 0, 0])
    with pytest.raises(ImageFormatError, match="corrupt"):
        Image.from_bytes(gif(4, 1, pack_codes([4, 7], [3, 3])))  # a code not in the table yet


@pytest.mark.parametrize("data, message", [
    (b"GIF89a\x01", "truncated"),
    (gif(4, 1, b"", flags=0, table=b""), "no color table"),
    (gif(4, 1, b"\x00", min_size=12), "code size"),
    (gif(0, 1, b"\x00"), "no pixels"),
    (gif(16385, 16384, b"\x00"), "too large"),
    (b"GIF89a" + bytes(7) + b"\x99", "unknown GIF block"),
    (b"GIF89a" + bytes(7) + b"\x3b", "no image"),
    (b"BM" + bytes(12) + struct.pack("<I", 64) + bytes(60), "header size"),
    (b"BM" + bytes(12) + struct.pack("<IiiHHI", 40, 4, 4, 1, 2, 0) + bytes(30), "bit depth"),
    (b"BM" + bytes(12) + struct.pack("<IiiHHI", 40, 4, 4, 1, 24, 4) + bytes(30), "compression"),
    (b"BM" + bytes(12) + struct.pack("<IiiHHI", 40, 4, 4, 1, 8, 2) + bytes(30), "compression"),
    (b"BM" + bytes(12) + struct.pack("<IiiHHI", 40, 0, 4, 1, 24, 0) + bytes(30), "no pixels"),
    (b"BM" + bytes(12) + struct.pack("<IiiHHI", 40, 60000, 60000, 1, 24, 0) + bytes(30), "too large"),
    (b"BM" + bytes(8) + struct.pack("<II", 54, 40) + struct.pack("<iiHHI", 4, 4, 1, 24, 0) + bytes(24) + bytes(10),
     "too short"),
    (b"BM" + bytes(8) + struct.pack("<II", 54, 40) + struct.pack("<iiHHI", 4, 4, 1, 8, 0) + bytes(20), "palette"),
])
def test_bad_images(data, message):
    with pytest.raises(ImageFormatError, match=message):
        Image.from_bytes(data)


def test_truncated_files_never_read_past_the_end():
    for name in PIXELS_SHA256:
        data = (TESTDATA / name).read_bytes()
        for cut in range(0, len(data), 7):
            try:
                Image.from_bytes(data[:cut])
            except ImageFormatError:
                pass


def test_big_image_from_few_bytes_is_refused():
    # 4000 x 4000 pixels from 2 bytes: LZW cannot encode that, so the image is refused
    # rather than filled with 16 MB of zeros (a 35-byte file could otherwise claim 256 MB).
    with pytest.raises(ImageFormatError, match="too short"):
        Image.from_bytes(gif(4000, 4000, pack_codes([4, 5], [3, 3])))
    # Short data is still fine while LZW could have encoded the pixels in it.
    image = Image.from_bytes(gif(120, 120, pack_codes([4, 5], [3, 3])))
    assert decoded(image.xobject) == bytes(120 * 120)


def bmp32(pixels, masks, width):
    """A 32-bit BITFIELDS BMP, top-down, with a 56-byte header holding four channel masks."""
    info = struct.pack("<IiiHHIIiiII", 56, width, -(len(pixels) // 4 // width), 1, 32, 3, len(pixels), 0, 0, 0, 0)
    info += struct.pack("<IIII", *masks)
    return b"BM" + struct.pack("<IHHI", 70 + len(pixels), 0, 0, 70) + info + pixels


@pytest.mark.parametrize("order", ["RGBA", "ABGR", "BGRA", "ARGB", "RGBX"])
def test_byte_channels_in_any_order(order):
    # Each channel a whole byte, in any order: the same pixels as the general path gives.
    colors = [(10, 20, 30, 40), (200, 100, 50, 255), (0, 255, 128, 0)]
    masks = [0xFF << 8 * order.index(c) if c in order else 0 for c in "RGBA"]
    pixels = b"".join(bytes(v[("RGBA".index(c))] if c in "RGBA" else 0 for c in order) for v in colors)
    image = Image.from_bytes(bmp32(pixels, masks, 3))
    assert decoded(image.xobject) == bytes(v for c in colors for v in c[:3])
    if "A" in order:
        assert decoded(image.smask) == bytes(c[3] for c in colors)
    else:
        assert image.smask is None


def test_documents():
    doc = Document()
    page = doc.add_page(300, 300)
    for i, name in enumerate(["pal.gif", "transparent.gif", "rgb24.bmp", "bgra-v4.bmp", "rle4.bmp"]):
        page.draw_image(load(name), 10 + 50 * i, 10, width=40)
    reader = PdfReader(doc.to_bytes())
    xobjects = reader.resolve(reader.pages[0]["Resources"])["XObject"]
    assert len(xobjects) == 5
    assert "SMask" in reader.resolve(xobjects["Im4"]).dictionary
