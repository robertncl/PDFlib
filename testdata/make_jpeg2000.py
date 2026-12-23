"""Writes the files in jpeg2000/: small JPEG 2000 images, one or more for each part of the standard
(ITU-T T.800), and what OpenJPEG decodes them to (``.raw``: the samples, the components of a pixel
together), which pdflib must give exactly for the reversible ones and nearly for others. Needs Pillow
with OpenJPEG, and glymur set up to use an OpenJPEG library for what Pillow has no options for; run from
this directory: PYTHONPATH=../python/src python make_jpeg2000.py
"""
import io
import pathlib
import tempfile

import glymur
import numpy
from PIL import Image, ImageDraw

from make_jbig2 import assemble
from pdflib import _jpx

OUT = pathlib.Path("jpeg2000")


def picture(mode, size=(61, 47)):
    image = Image.new("RGB", size)
    image.putdata([(x * 4, y * 5, (x * y) % 256) for y in range(size[1]) for x in range(size[0])])
    ImageDraw.Draw(image).ellipse([8, 6, 40, 38], fill=(250, 40, 90))
    if mode == "I;16":
        image = image.convert("L")
        deep = Image.new("I;16", size)
        deep.putdata([v * 257 ^ i % 7 for i, v in enumerate(image.tobytes())])
        return deep
    if mode in ("RGBA", "LA"):
        image = image.convert(mode)
        image.putalpha(Image.linear_gradient("L").resize(size))
        return image
    return image.convert(mode)


def write(name, mode, change=None, size=(61, 47), **options):
    data = io.BytesIO()
    options.setdefault("num_resolutions", 4)
    picture(mode, size).save(data, "JPEG2000", **options)
    data = data.getvalue()
    if change:
        data = change(data)
    image = Image.open(io.BytesIO(data))
    image.load()
    if mode in ("RGBA", "LA"):  # pdflib gives the colors only
        image = image.convert(mode[:-1])
    raw = image.tobytes()
    if mode == "I;16":
        raw = b"".join(raw[i + 1:i + 2] + raw[i:i + 1] for i in range(0, len(raw), 2))
    (OUT / f"{name}.jp2").write_bytes(data)
    (OUT / f"{name}.raw").write_bytes(raw)


OUT.mkdir(exist_ok=True)
write("gray", "L", mct=0)
write("rgb", "RGB", mct=1)
write("rgb-unmixed", "RGB", mct=0, no_jp2=True)
write("rgba", "RGBA")
write("gray-alpha", "LA")
write("deep", "I;16")
write("lossy", "RGB", irreversible=True, quality_mode="rates", quality_layers=[6], mct=1)
write("lossy-gray", "L", irreversible=True)
write("layers", "RGB", quality_mode="rates", quality_layers=[40, 20, 10, 1], mct=1)
write("layers-cut", "L", quality_mode="rates", quality_layers=[20, 8])
for order in ("LRCP", "RLCP", "RPCL", "PCRL", "CPRL"):
    write(f"order-{order.lower()}", "RGB", progression=order, precinct_size=(16, 32), codeblock_size=(8, 8),
          quality_mode="rates", quality_layers=[12, 1], mct=1)
write("tiles", "RGB", tile_size=(23, 17), num_resolutions=3, irreversible=True)
write("tiles-offset", "L", tile_size=(32, 24), tile_offset=(3, 5), offset=(9, 7), num_resolutions=3)
write("tiny", "L", size=(3, 5), num_resolutions=1)


# -- with options that Pillow does not have

def encode(mode, set_up=None, size=(61, 47), **options):
    """A codestream; ``set_up`` changes OpenJPEG's parameters."""
    library = glymur.lib.openjp2
    original = library.setup_encoder

    def changed(codec, parameters, image):
        if set_up:
            set_up(parameters)
        original(codec, parameters, image)

    library.setup_encoder = changed
    try:
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder) / "image.j2k"
            glymur.Jp2k(path, data=numpy.asarray(picture(mode, size)), **{"numres": 3, "cbsize": (16, 16), **options})
            return path.read_bytes()
    finally:
        library.setup_encoder = original


def save(name, data, raw=None):
    if raw is None:
        image = Image.open(io.BytesIO(data))
        raw = image.tobytes()
    (OUT / f"{name}.jp2").write_bytes(data)
    (OUT / f"{name}.raw").write_bytes(raw)


def segment(marker, data):
    return bytes([0xFF, marker]) + (len(data) + 2).to_bytes(2, "big") + data


STYLES = {"bypass": 1, "reset": 2, "terminated": 4, "causal": 8, "predictable": 20, "marked": 32, "all-styles": 63,
          "bypass-terminated": 5}
for name, style in STYLES.items():
    save(name, encode("L", modesw=style, cratios=[3, 1]))
save("bypass-lossy", encode("RGB", modesw=1, irreversible=True))
save("sop-eph", encode("RGB", sop=True, eph=True, cratios=[8, 1]))


def region(parameters):
    parameters.roi_compno, parameters.roi_shift = 0, 11


save("region", encode("L", region))


def progressions(parameters):
    """First the two lowest resolutions, then the rest in another order."""
    parameters.numpocs = 2
    for i, (first, last, order) in enumerate(((0, 2, 0), (0, 3, 4))):
        change = parameters.poc[i]
        change.tile, change.resno0, change.resno1, change.compno0, change.compno1 = 1, first, last, 0, 3
        change.layno1, change.prg1 = 2, order


save("order-changed", encode("RGB", progressions, cratios=[8, 1]))


def apart(data, marker):
    """The codestream with its packet headers in PPM or PPT markers. It has one tile-part."""
    spans = []
    finish, packet = _jpx._HeaderBits.finish, _jpx._TileDecoder.packet

    def finished(self):
        end = finish(self)
        spans[-1][1] = end + 2 * (self.data[end:end + 2] == b"\xff\x92")
        return end

    def read(self, *arguments):
        spans.append([self.position, 0, 0])
        packet(self, *arguments)
        spans[-1][2] = self.position

    _jpx._HeaderBits.finish, _jpx._TileDecoder.packet = finished, read
    try:
        _jpx.decode(data, 1 << 20)
    finally:
        _jpx._HeaderBits.finish, _jpx._TileDecoder.packet = finish, packet
    start, body = data.index(b"\xff\x90"), data.index(b"\xff\x93") + 2
    packets = data[body:-2]
    headers = b"".join(packets[a:b] for a, b, _ in spans)
    bodies = b"".join(packets[b:c] for _, b, c in spans)
    if marker == 0x60:
        headers = len(headers).to_bytes(4, "big") + headers
    middle = len(headers) // 2
    held = segment(marker, b"\0" + headers[:middle]) + segment(marker, b"\1" + headers[middle:])
    inside = held if marker == 0x61 else b""
    size = 12 + len(inside) + 2 + len(bodies)
    return (data[:start] + (held if marker == 0x60 else b"") + data[start:start + 6] + size.to_bytes(4, "big")
            + data[start + 10:start + 12] + inside + b"\xff\x93" + bodies + b"\xff\xd9")


plain = encode("RGB", cratios=[8, 1], eph=True)
for name, marker in (("headers-main", 0x60), ("headers-tile", 0x61)):
    save(name, apart(plain, marker))


# -- subsampled components, and what JP2 files say about colors

def box(kind, data):
    return (len(data) + 8).to_bytes(4, "big") + kind + data


def file(stream, width, height, components, *boxes):
    header = box(b"ihdr", height.to_bytes(4, "big") + width.to_bytes(4, "big") + bytes([0, components, 7, 7, 0, 0]))
    return (box(b"jP  ", b"\r\n\x87\n") + box(b"ftyp", b"jp2 \0\0\0\0jp2 ")
            + box(b"jp2h", header + b"".join(boxes)) + box(b"jp2c", stream))


def colors(number):
    return box(b"colr", b"\1\0\0" + number.to_bytes(4, "big"))


def subsampled():
    """Three images as the components of one: of each, all packets come one after another in CPRL."""
    parts, planes = [], []
    whole = picture("YCbCr", (60, 46))
    for i, band in enumerate(whole.split()):
        band = band if i == 0 else band.resize((30, 23), Image.BOX)
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder) / "image.j2k"
            glymur.Jp2k(path, data=numpy.asarray(band), numres=3, prog="CPRL", cbsize=(16, 16))
            parts.append(path.read_bytes())
        planes.append(band if i == 0 else band.resize((60, 46), Image.NEAREST))
    first = parts[0]
    sizes = first[:4] + (47).to_bytes(2, "big") + first[6:40] + b"\0\3" + b"\7\1\1" + b"\7\2\2" * 2
    start = first.index(b"\xff\x90")
    packets = b"".join(p[p.index(b"\xff\x93") + 2:-2] for p in parts)
    stream = (sizes + first[45:start] + first[start:start + 6] + (14 + len(packets)).to_bytes(4, "big")
              + first[start + 10:start + 12] + b"\xff\x93" + packets + b"\xff\xd9")
    return stream, planes


stream, planes = subsampled()
save("subsampled", stream, Image.merge("RGB", planes).tobytes())
y, u, v = (numpy.asarray(p).astype(float) for p in planes)
rgb = numpy.stack([y + 1.402 * (v - 128), y - 0.344136 * (u - 128) - 0.714136 * (v - 128), y + 1.772 * (u - 128)], 2)
save("sycc", file(stream, 60, 46, 3, colors(18)), numpy.clip(numpy.floor(rgb + 0.5), 0, 255).astype("u1").tobytes())

indexed = encode("L")
table = [(i, 255 - i, i * 7 % 256) for i in range(200)]  # fewer than there are samples: the last counts for more
palette = box(b"pclr", (200).to_bytes(2, "big") + b"\3\7\7\7" + bytes(v for row in table for v in row))
mapping = box(b"cmap", b"".join(b"\0\0\1" + bytes([i]) for i in range(3)))
order = box(b"cdef", b"\0\3" + b"\0\0\0\0\0\3" + b"\0\1\0\0\0\2" + b"\0\2\0\0\0\1")  # blue first
save("palette", file(indexed, 61, 47, 1, colors(16), palette, mapping, order),
     bytes(table[min(v, 199)][i] for v in picture("L").tobytes() for i in (2, 1, 0)))


def sample():
    """A page with images, 2 points a pixel: C, whose colors only the JP2 file tells; G; D, of 16 bits;
    and W, whose size is not what the PDF says."""
    def stream(entries, data):
        return b"<<%b/Length %d>>stream\n%b\nendstream" % (entries, len(data), data)

    images = ((b"C", "rgb", b"", 61, 47), (b"G", "layers-cut", b"/ColorSpace/DeviceGray/BitsPerComponent 8", 61, 47),
              (b"D", "deep", b"/ColorSpace/DeviceGray", 61, 47), (b"W", "gray", b"/ColorSpace/DeviceGray", 47, 61))
    content = b"".join(b"q 122 0 0 94 10 %d cm /%b Do Q\n" % (10 + 100 * i, image[0]) for i, image in enumerate(images))
    return assemble([
        b"<</Type/Catalog/Pages 2 0 R>>", b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
        b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 420]/Contents 4 0 R/Resources<</XObject<<"
        b"/C 5 0 R/G 6 0 R/D 7 0 R/W 8 0 R>>>>>>", stream(b"", content),
        *(stream(b"/Type/XObject/Subtype/Image/Filter/JPXDecode/Width %d/Height %d%b" % (w, h, entries),
                 (OUT / f"{file}.jp2").read_bytes()) for _, file, entries, w, h in images)])


(OUT / "sample.pdf").write_bytes(sample())
