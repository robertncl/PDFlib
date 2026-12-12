"""Builds the PDF and PNG files in this directory, byte by byte.

The JPEG files are not made here, because Python's standard library cannot
encode JPEG: make_jpegs.java wrote them with Java's built-in ImageIO.

The files are shared by the Python, Java and .NET test suites. They are
written by hand here (standard library only, without pdflib) so that the
reader is tested against input it did not produce itself. Run it with
``python3 testdata/generate.py``; the output is deterministic.
"""

import os
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))


class Builder:
    def __init__(self, header=b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n"):
        self.out = bytearray(header)
        self.offsets = {}

    def obj(self, number, body, prefix=b""):
        self.out += prefix
        self.offsets[number] = len(self.out)
        self.out += b"%d 0 obj\n" % number + body + b"\nendobj\n"

    def xref_table(self, subsections, trailer, shift=0):
        """subsections: list of (start, [entry...]); an entry is a number or 'f'."""
        start_offset = len(self.out)
        self.out += b"xref\n"
        for start, entries in subsections:
            self.out += b"%d %d\n" % (start, len(entries))
            for entry in entries:
                if entry == "f":
                    self.out += b"0000000000 65535 f\r\n"
                else:
                    self.out += b"%010d 00000 n\r\n" % (self.offsets[entry] + shift)
        self.out += b"trailer\n" + trailer + b"\nstartxref\n%d\n%%%%EOF\n" % start_offset
        return start_offset


def classic(shift=0):
    b = Builder()
    b.obj(1, b"% the catalog\n<< /Type /Catalog\n   /Pages 2 0 R >>")
    b.obj(2, b"<</Type/Pages/Kids[3 0 R 6 0 R]/Count 2/MediaBox[0 0 612 792]>>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>")
    content = b"BT /F1 12 Tf (Hi) Tj ET"
    b.obj(4, b"<< /Length 5 0 R >>\nstream\r\n" + content + b"\r\nendstream")
    b.obj(5, b"%d" % len(content))
    b.obj(6, b"<< /Type /Page /Parent 2 0 R /MediaBox [+0 -.5 4. 300.25] /Rotate 90 >>",
          prefix=b"% a comment between objects\n")
    b.obj(7, b"<< /Title (Strings \\(nested (parens)\\) \\\\ \\101\\60x\\0053 split\\\nline)\n"
             b"   /Subject <48 65 6C\n6C 6F 2>\n"
             b"   /Keywords (a\r\nb)\n"
             b"   /Custom /A#20B#C3#A9\n"
             b"   /Flags [true false null 1 0 R -17 3.25] >>")
    trailer = b"<< /Size 8 /Root 1 0 R /Info 7 0 R >>"
    start = b.xref_table([(0, ["f"]), (1, [1, 2, 3, 4, 5, 6, 7])], trailer, shift)
    return b, start


def incremental():
    b, previous = classic()
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 612 792] >>")
    b.obj(7, b"<< /Title (Updated) >>")
    b.obj(8, b"<< /Added true >>")
    trailer = b"<< /Size 9 /Root 1 0 R /Info 7 0 R /Prev %d >>" % previous
    b.xref_table([(2, [2]), (6, ["f", 7, 8])], trailer)
    return b.out


def png_up(rows):
    """Encode equal-length rows with the PNG Up predictor (filter type 2)."""
    out = bytearray()
    previous = bytes(len(rows[0]))
    for row in rows:
        out.append(2)
        out += bytes((r - p) & 0xFF for r, p in zip(row, previous))
        previous = row
    return bytes(out)


def xref_stream():
    b = Builder(b"%PDF-1.5\n%\xe2\xe3\xcf\xd3\n")
    objects = [
        (2, b"<< /Type /Catalog /Pages 3 0 R >>"),
        (3, b"<< /Type /Pages /Kids [4 0 R] /Count 1 >>"),
        (4, b"<< /Type /Page /Parent 3 0 R /MediaBox [0 0 595 842] /Contents 5 0 R >>"),
    ]
    header, body = bytearray(), bytearray()
    for number, text in objects:
        header += b"%d %d " % (number, len(body))
        body += text + b" "
    packed = zlib.compress(bytes(header) + bytes(body))
    b.obj(1, b"<< /Type /ObjStm /N 3 /First %d /Filter /FlateDecode /Length %d >>\nstream\n"
             % (len(header), len(packed)) + packed + b"\nendstream")
    content = zlib.compress(b"0 0 m 595 842 l S")
    b.obj(5, b"<< /Filter /FlateDecode /Length %d >>\nstream\n" % len(content) + content + b"\nendstream")
    b.obj(6, b"<< /Title (XRef stream) >>")

    xref_offset = len(b.out)
    rows = [
        bytes([0]) + (0).to_bytes(4, "big") + (65535).to_bytes(2, "big"),
        bytes([1]) + b.offsets[1].to_bytes(4, "big") + bytes(2),
        bytes([2]) + (1).to_bytes(4, "big") + (0).to_bytes(2, "big"),
        bytes([2]) + (1).to_bytes(4, "big") + (1).to_bytes(2, "big"),
        bytes([2]) + (1).to_bytes(4, "big") + (2).to_bytes(2, "big"),
        bytes([1]) + b.offsets[5].to_bytes(4, "big") + bytes(2),
        bytes([1]) + b.offsets[6].to_bytes(4, "big") + bytes(2),
        bytes([1]) + xref_offset.to_bytes(4, "big") + bytes(2),
    ]
    packed = zlib.compress(png_up(rows))
    b.obj(7, b"<< /Type /XRef /Size 8 /W [1 4 2] /Root 2 0 R /Info 6 0 R"
             b" /Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 7 >>"
             b" /Length %d >>\nstream\n" % len(packed) + packed + b"\nendstream")
    assert b.offsets[7] == xref_offset
    b.out += b"startxref\n%d\n%%%%EOF\n" % xref_offset
    return b.out


def no_xref():
    """Objects only: no cross-reference table, trailer or startxref."""
    b, start = classic()
    return b.out[:start]


def length_chain(links=2000):
    """Each content stream's /Length refers to the next stream, 2000 deep. Reading
    one naively recurses once per link and overflows the stack; readers must
    stop and fall back to scanning for endstream."""
    b = Builder()
    first = 4
    last = first + links - 1
    b.obj(1, b"<</Type/Catalog/Pages 2 0 R>>")
    b.obj(2, b"<</Type/Pages/Kids[3 0 R]/Count 1/MediaBox[0 0 100 100]>>")
    b.obj(3, b"<</Type/Page/Parent 2 0 R/Contents %d 0 R>>" % first)
    for n in range(first, last):
        b.obj(n, b"<</Length %d 0 R>>\nstream\nq Q\nendstream" % (n + 1))
    b.obj(last, b"3")
    trailer = b"<< /Size %d /Root 1 0 R >>" % (last + 1)
    b.xref_table([(0, ["f"]), (1, list(range(1, last + 1)))], trailer)
    return b.out


def png_chunk(kind, data):
    return len(data).to_bytes(4, "big") + kind + data + zlib.crc32(kind + data).to_bytes(4, "big")


def png_filter(kind, row, previous, bpp):
    """Apply PNG filter type ``kind`` to one row (the encoder side of the predictor)."""
    out = bytearray([kind])
    for i, x in enumerate(row):
        a = row[i - bpp] if i >= bpp else 0
        b = previous[i]
        c = previous[i - bpp] if i >= bpp else 0
        if kind == 0:
            predicted = 0
        elif kind == 1:
            predicted = a
        elif kind == 2:
            predicted = b
        elif kind == 3:
            predicted = (a + b) >> 1
        else:
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            predicted = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
        out.append((x - predicted) & 0xFF)
    return bytes(out)


def png(width, height, depth, color_type, rows, extra=b"", interlace=0):
    """rows: packed sample bytes per row. Row i uses filter type i % 5."""
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[color_type]
    bpp = max(1, channels * depth // 8)
    raw = bytearray()
    previous = bytes(len(rows[0]))
    for i, row in enumerate(rows):
        raw += png_filter(i % 5, row, previous, bpp)
        previous = row
    ihdr = width.to_bytes(4, "big") + height.to_bytes(4, "big") + bytes([depth, color_type, 0, 0, interlace])
    return (b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", ihdr) + extra
            + png_chunk(b"IDAT", zlib.compress(bytes(raw))) + png_chunk(b"IEND", b""))


def png_files():
    """Small PNGs whose pixels the test suites check exactly."""
    rgb_rows = [bytes([255, 0, 0, 0, 255, 0, 0, 0, 255]),
                bytes([10, 20, 30, 40, 50, 60, 70, 80, 90]),
                bytes([200, 100, 50, 25, 12, 6, 3, 1, 0]),
                bytes([0, 0, 0, 128, 128, 128, 255, 255, 255]),
                bytes([1, 2, 3, 4, 5, 6, 7, 8, 9])]
    gray_alpha_rows = [bytes([0, 255, 128, 0]), bytes([255, 128, 64, 32])]
    rgba16_rows = [bytes([0xFF, 0xFF, 0, 0, 0, 0, 0x80, 0x00, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xFF, 0xFF])]
    # 2-bit palette indices: row 0 is 0 1 2 3, row 1 is 3 2 1 0.
    palette_rows = [bytes([0b00011011]), bytes([0b11100100])]
    palette = bytes([255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255])
    gray_rows = [bytes([0, 100]), bytes([200, 100])]
    return {
        "rgb.png": png(3, 5, 8, 2, rgb_rows),
        "gray-alpha.png": png(2, 2, 8, 4, gray_alpha_rows),
        "rgba16.png": png(2, 1, 16, 6, rgba16_rows),
        "palette.png": png(4, 2, 2, 3, palette_rows,
                           png_chunk(b"PLTE", palette) + png_chunk(b"tRNS", bytes([0, 128]))),
        "gray-trns.png": png(2, 2, 8, 0, gray_rows, png_chunk(b"tRNS", bytes([0, 100]))),
        # 2x2 RGBA whose image data inflates to 8 MiB: readers must stop at the
        # 18 bytes the size allows instead of inflating it all, and ignore the rest.
        "alpha-bomb.png": (b"\x89PNG\r\n\x1a\n"
                           + png_chunk(b"IHDR", (2).to_bytes(4, "big") * 2 + bytes([8, 6, 0, 0, 0]))
                           + png_chunk(b"IDAT", zlib.compress(bytes(8 << 20), 9)) + png_chunk(b"IEND", b"")),
        # Flagged as interlaced (the data is not): readers must reject it.
        "interlaced.png": png(3, 5, 8, 2, rgb_rows, interlace=1),
    }


def main():
    files = {
        "classic.pdf": classic()[0].out,
        "incremental.pdf": incremental(),
        "xref-stream.pdf": xref_stream(),
        "broken-xref.pdf": classic(shift=13)[0].out,
        "no-xref.pdf": no_xref(),
        "length-chain.pdf": length_chain(),
        **png_files(),
    }
    for name, data in files.items():
        with open(os.path.join(HERE, name), "wb") as f:
            f.write(data)
        print(f"{name}: {len(data)} bytes")


if __name__ == "__main__":
    main()
