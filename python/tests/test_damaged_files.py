"""Damaged data is read as far as it goes, and as far in Python as in Java and .NET; and what a
file only claims to hold does not cost as if it did."""

import hashlib
import re
import struct
import zlib
from pathlib import Path

import pytest
from test_page_images import png_parts
from test_shared_objects import pdf, stream

from pdflib import Editor, Image, PdfReader, PdfSyntaxError, filters
from pdflib.images import ImageFormatError
from pdflib.objects import PdfName

DATA = Path(__file__).resolve().parents[2] / "testdata"
IMAGE = "/Type/XObject/Subtype/Image"


def inflate(data):
    return filters.decode(data, PdfName("FlateDecode"))


def stored(*blocks):
    """zlib data of blocks that are not compressed, which is the same for every zlib."""
    out = b"\x78\x01"
    for i, block in enumerate(blocks):
        out += struct.pack("<BHH", i == len(blocks) - 1, len(block), len(block) ^ 0xFFFF) + block
    return out + struct.pack(">I", zlib.adler32(b"".join(blocks)))


def changed(data, at, bits=1):
    return data[:at] + bytes([data[at] ^ bits]) + data[at + 1:]


def test_flate_data_is_read_up_to_the_damage():
    first, second = bytes(i % 251 for i in range(10_000)), b"more"
    data = stored(first, second)
    assert inflate(data) == inflate(data + b"\r\n") == first + second
    assert inflate(changed(data, len(data) - 1)) == first + second  # a wrong checksum
    assert inflate(data[:-3]) == first + second
    assert inflate(data[:-6]) == first + b"mo"
    assert inflate(changed(data, len(data) - 10)) == first  # a wrong length of the second block
    # The same with compressed text, in which a changed bit shows at once.
    data = bytes.fromhex("78da55cf310e80300805d0dd5330ea06b4c5f61e3d820e1ae3fd471370f8ac2f1f3e3031cd83d6e77a4fe28de6bd"
                         "0892382952752a48c3a9a641736b68dadc0cad446e4f0db1afa359d40eb41ed709a762fedfc87f68643fb8e83aa7")
    text = b"".join(b"%d 0 Td (line %d) Tj\n" % (i, i * i) for i in range(12))
    assert inflate(data) == text
    assert inflate(changed(data, 69, 0x40)) == text[:150]


def test_flate_data_that_is_damaged_from_the_start():
    for data in (changed(stored(b"abc"), 0), changed(stored(b"abc"), 4), b"\x78\x9c\xff\xff", b"no zlib data"):
        with pytest.raises(PdfSyntaxError, match="corrupt FlateDecode data"):
            inflate(data)
    assert inflate(b"") == inflate(b"\x78") == b""


def test_png_data_with_a_wrong_checksum():
    def image(data):
        png, at = bytearray(), 8
        source = (DATA / "adam7-rgb.png").read_bytes()
        png += source[:8]
        while at < len(source):
            size, kind = struct.unpack_from(">I4s", source, at)
            body = source[at + 8:at + 8 + size] if kind != b"IDAT" else data(source[at + 8:at + 8 + size])
            png += struct.pack(">I4s", len(body), kind) + body + struct.pack(">I", zlib.crc32(kind + body))
            at += 12 + size
        return Image.from_bytes(bytes(png))

    def samples(image):
        return inflate(image.xobject.data)

    whole = samples(image(lambda data: data))
    assert samples(image(lambda data: changed(data, len(data) - 1))) == whole  # all pixels are there
    for change in (lambda data: data[:len(data) // 2], lambda data: data[:2] + b"\xff" + data[3:]):
        with pytest.raises(ImageFormatError):
            image(change)


# The digest of the images of every kind below, decoded (see picture()); the Java and .NET suites expect the same.
CONVERSIONS_SHA256 = "733dd38a15f7831eb2174873796c1f375ccbc604954a0b4b29d78d4e0a74fa4a"


def picture(space, width, height, bits, decode="", data=None):
    components = {"/DeviceRGB": 3, "/DeviceCMYK": 4}.get(space, 1)
    if data is None:
        size = (width * components * bits + 7) // 8 * height
        data = "".join(chr((i * i + 41 * i) % 251) for i in range(size))
    return stream(f"{IMAGE}/Width {width}/Height {height}/BitsPerComponent {bits}/ColorSpace{space}{decode}", data)


def images(*pictures):
    names = "".join(f"/Im{i} {5001 + i} 0 R" for i in range(len(pictures)))
    return PdfReader(pdf(dict(enumerate(pictures, 5001)), page=f"/Resources<</XObject<<{names}>>>>")).images(0)


def test_images_of_every_kind_as_png():
    colors = "".join(f"{(37 * i + 11) % 256:02X}" for i in range(200))
    pictures = []
    for bits in (1, 2, 4, 8, 16):
        for space, n in ("/DeviceGray", 1), ("/DeviceRGB", 3), ("/DeviceCMYK", 4), (f"[/Indexed/DeviceCMYK 40<{colors}>]", 1):
            for low, high in (0, 0), (1, 0), (0.25, 0.75), (1, -0.5):
                pictures.append(picture(space, 13, 3, bits, f"/Decode[{f'{low} {high} ' * n}]" if (low, high) != (0, 0) else ""))
    found = images(*pictures)
    assert [im.format for im in found] == ["png"] * 76 + ["raw"] * 4  # no 16-bit indexes
    digest = hashlib.sha256()
    for im in found:
        digest.update(b"".join(png_parts(im.data)) if im.format == "png" else im.data)
    assert digest.hexdigest() == CONVERSIONS_SHA256


def test_a_color_table_with_too_high_an_end():
    (header, palette, rows), = [png_parts(im.data) for im in images(
        picture(f"[/Indexed/DeviceGray {2**63 - 1}<102030>]", 4, 1, 2, data="\x1b"))]
    assert (palette, rows) == (bytes.fromhex("101010202020303030000000"), b"\0\x1b")


def test_images_that_claim_to_be_huge():
    found = images(
        picture("/DeviceGray", 9, 100_000_000, 1, data="abcd"),  # rows of 2 bytes
        picture("/DeviceRGB", 30_000, 3000, 1, data="abcd"),  # 32 MiB, but 258 MiB with 8 bits
        picture("/DeviceGray", 100_000, 3000, 1, "/Decode[0 0.5]", data="abcd"),  # so is this
        picture("/DeviceGray", 2**31 - 1, 2**31 - 1, 16, data="abcd"),
    )
    assert [(im.format, im.data) for im in found] == [("raw", b"abcd")] * 4


def test_saving_a_file_with_a_damaged_header():
    data = pdf({}).replace(b"%PDF-1.7", b"%PDF-\xb1\xff7")
    editor = Editor(PdfReader(data))
    editor.page(0).draw_line(0, 0, 9, 9)
    assert editor.to_bytes().startswith(b"%PDF-1.7\n%")
    assert editor.to_bytes(incremental=True).startswith(data)


def test_damaged_jpeg_2000_data():
    # A changed byte makes the register of the arithmetic decoder overflow.
    data = bytearray((DATA / "jpeg2000" / "bypass-lossy.jp2").read_bytes())
    data[4735] = 255
    assert hashlib.sha256(filters.decode(bytes(data), PdfName("JPXDecode"))).hexdigest() == \
        "a569d350d853114d7b570881bc01f8d3e609d5ffd9a68ae1751e5358586887b4"


def cases():
    """Those of testdata/damaged-files.txt, which says how they are written."""
    case = None
    for line in (DATA / "damaged-files.txt").read_text("utf-8").split("\n"):
        key, _, rest = line.partition(" ")
        if key == "=":
            case = ["", [], []]
            yield pytest.param(case, id=rest)
        elif case and key == "|":
            case[0] += re.sub(r"\\u([0-9A-F]{4})", lambda match: chr(int(match[1], 16)), rest) + "\n"
        elif case and key == "?":
            number, _, value = rest.partition(" ")
            case[1].append((int(number), value))
        elif case and key == ">":
            case[2].append(rest)


@pytest.mark.parametrize("case", [*cases()])
def test_damaged_files(case):
    data, objects, pages = case
    reader = PdfReader(data.encode("latin-1"))
    assert [reader.extract_text(i) for i in range(len(reader.pages))] == pages
    for number, value in objects:
        out = bytearray()
        reader.get(number).write_to(out)
        assert (number, out.decode("latin-1")) == (number, value)
    assert reader.repaired
    saved = PdfReader(Editor(reader).to_bytes())
    assert [saved.extract_text(i) for i in range(len(saved.pages))] == pages
    assert not (saved.repaired and pages)


def test_a_file_without_a_header():
    assert PdfReader(b"1 0 obj<</Type/Catalog/Pages<<>>>>endobj").version == "1.7"
    for data in (b"", b"no PDF", b"1 0 object", b" " * 1025 + b"%PDF-1.7"):
        with pytest.raises(PdfSyntaxError, match="not a PDF file"):
            PdfReader(data)
