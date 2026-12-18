"""Makes the GIF and BMP test images: python3 make_bitmaps.py <directory>.

Pillow (an independent implementation, as Java's ImageIO is for the JPEGs) writes the
24-bit, 8-bit, 1-bit and 32-bit BMPs and the GIFs; the other BMPs are built byte by byte
here, to cover what Pillow does not write: 4 bits, RLE8, RLE4, 16-bit channel masks, a
V4 header with alpha, rows stored top-down and the OS/2 1.x header.
"""
import io
import struct
import sys

from PIL import Image as P

OUT = sys.argv[1]
W, H = 13, 7  # odd sizes exercise row padding


def picture():
    im = P.new("RGB", (W, H))
    for y in range(H):
        for x in range(W):
            im.putpixel((x, y), ((x * 19) % 256, (y * 37) % 256, ((x + y) * 23) % 256))
    return im


files = {}
rgb = picture()
b = io.BytesIO(); rgb.save(b, "BMP"); files["rgb24.bmp"] = b.getvalue()
pal = rgb.quantize(16)
b = io.BytesIO(); pal.save(b, "BMP"); files["pal8.bmp"] = b.getvalue()  # Pillow writes 8 bits for P
b = io.BytesIO(); rgb.convert("1").save(b, "BMP"); files["mono1.bmp"] = b.getvalue()
rgba = rgb.convert("RGBA")
for y in range(H):
    for x in range(W):
        r, g, bb, _ = rgba.getpixel((x, y))
        rgba.putpixel((x, y), (r, g, bb, (x * 255) // (W - 1)))
b = io.BytesIO(); rgba.save(b, "BMP"); files["bgrx32.bmp"] = b.getvalue()
b = io.BytesIO(); pal.save(b, "GIF"); files["pal.gif"] = b.getvalue()
b = io.BytesIO(); pal.save(b, "GIF", transparency=3); files["transparent.gif"] = b.getvalue()
big = picture().resize((40, 37)).quantize(64)
b = io.BytesIO(); big.save(b, "GIF", interlace=True); files["interlaced.gif"] = b.getvalue()

# Hand-made BMPs: 4-bit, RLE8, RLE4, 16-bit 565 bitfields, top-down 24-bit, OS/2 core header.
def bmp(header, palette, pixels):
    offset = 14 + len(header) + len(palette)
    return b"BM" + struct.pack("<IHHI", offset + len(pixels), 0, 0, offset) + header + palette + pixels

def info(w, h, bits, compression=0, used=0, size=0, extra=b""):
    return struct.pack("<IiiHHIIiiII", 40 + len(extra), w, h, 1, bits, compression, size, 2835, 2835, used, 0) + extra

pal16 = b"".join(struct.pack("<BBBx", (i * 16) % 256, (i * 40) % 256, 255 - i * 15) for i in range(16))
idx = [[(x + 2 * y) % 16 for x in range(W)] for y in range(H)]  # rows top to bottom
rows4 = b""
for y in reversed(range(H)):
    row = bytearray((W + 1) // 2)
    for x in range(W):
        row[x // 2] |= idx[y][x] << (4 if x % 2 == 0 else 0)
    row += bytes((-len(row)) % 4)
    rows4 += row
files["pal4.bmp"] = bmp(info(W, H, 4, used=16), pal16, rows4)
# RLE8: per row (bottom up) a run, an absolute run, a delta, end of line; then end of bitmap.
pal256 = b"".join(struct.pack("<BBBx", i, 255 - i, (i * 7) % 256) for i in range(256))
rle8 = b""
for y in range(H):
    rle8 += bytes([4, 10 + y]) + bytes([0, 5]) + bytes([20, 21, 22, 23, 24]) + b"\x00" + bytes([0, 2, 2, 0])
    rle8 += bytes([2, 99]) + bytes([0, 0])
rle8 += bytes([0, 1])
files["rle8.bmp"] = bmp(info(W, H, 8, 1, 256, len(rle8)), pal256, rle8)
rle4 = b""
for y in range(H):
    rle4 += bytes([5, 0x12 + y]) + bytes([0, 3, 0x9A, 0xB0]) + bytes([3, 0x77]) + bytes([0, 0])
rle4 += bytes([0, 1])
files["rle4.bmp"] = bmp(info(W, H, 4, 2, 16, len(rle4)), pal16, rle4)
masks = struct.pack("<III", 0xF800, 0x07E0, 0x001F)
rows16 = b""
for y in reversed(range(H)):
    row = b"".join(struct.pack("<H", ((x * 2) << 11) | ((y * 9) << 5) | (x + y)) for x in range(W))
    rows16 += row + bytes((-len(row)) % 4)
files["rgb565.bmp"] = bmp(info(W, H, 16, 3, extra=b""), masks, rows16)
# BGRA via a V4 header with alpha mask (BITFIELDS).
v4 = struct.pack("<IiiHHIIiiII", 108, W, H, 1, 32, 3, 0, 2835, 2835, 0, 0) + struct.pack("<IIII", 0xFF0000, 0xFF00, 0xFF, 0xFF000000) + b"BGRs" + bytes(36) + bytes(12)
rows32 = b""
for y in reversed(range(H)):
    for x in range(W):
        rows32 += bytes([x * 10, y * 30, 200, 255 if x < 6 else 80])
files["bgra-v4.bmp"] = bmp(v4, b"", rows32)
# Top-down: negative height.
rows24 = b""
for y in range(H):
    row = b"".join(bytes([x * 9, y * 20, 100]) for x in range(W))
    rows24 += row + bytes((-len(row)) % 4)
files["topdown24.bmp"] = bmp(info(W, -H, 24), b"", rows24)
core = struct.pack("<IHHHH", 12, W, H, 1, 8)
palcore = b"".join(struct.pack("<BBB", i, i // 2, 255 - i) for i in range(256))
rows8 = b""
for y in reversed(range(H)):
    row = bytes((x * 7 + y * 3) % 256 for x in range(W))
    rows8 += row + bytes((-len(row)) % 4)
files["os2-core.bmp"] = bmp(core, palcore, rows8)

for name, data in files.items():
    with open(f"{OUT}/{name}", "wb") as f:
        f.write(data)
