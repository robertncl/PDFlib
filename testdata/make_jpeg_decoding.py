"""Writes the files in jpeg/: small JPEG images of each kind, and what libjpeg-turbo decodes
them to (``.raw``: the samples, 8 bits each, the components of a pixel together), which pdflib
must give within 3 levels. Needs Pillow; run from this directory: python make_jpeg_decoding.py
"""
import io
import pathlib

from PIL import Image, ImageDraw

OUT = pathlib.Path("jpeg")


def picture(mode):
    image = Image.new("RGB", (45, 35))
    image.putdata([(x * 5, y * 7, (x * y) % 256) for y in range(35) for x in range(45)])
    ImageDraw.Draw(image).ellipse([8, 6, 30, 28], fill=(250, 40, 90))
    return image.convert(mode)


def write(name, mode, change=None, **options):
    data = io.BytesIO()
    picture(mode).save(data, "JPEG", quality=85, **options)
    data = data.getvalue()
    if change:
        data = change(data)
    image = Image.open(io.BytesIO(data))
    raw = image.tobytes()
    if mode == "CMYK":  # Pillow inverts what Adobe's marker says is inverted
        raw = bytes(255 - v for v in raw)
    (OUT / f"{name}.jpg").write_bytes(data)
    (OUT / f"{name}.raw").write_bytes(raw)


def ycck(data):
    at = data.index(b"Adobe") + 11
    return data[:at] + b"\x02" + data[at + 1:]


OUT.mkdir(exist_ok=True)
write("gray", "L")
write("gray-progressive", "L", progressive=True)
write("ycc-444", "RGB", subsampling=0)
write("ycc-422", "RGB", subsampling=1)
write("ycc-420-restarts", "RGB", subsampling=2, restart_marker_blocks=2)
write("ycc-420-progressive", "RGB", subsampling=2, progressive=True)
write("rgb", "RGB", subsampling=0, keep_rgb=True)
write("cmyk", "CMYK")
write("ycck", "CMYK", ycck, progressive=True)
