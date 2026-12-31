"""Builds the PDF and PNG files in this directory, byte by byte.

The JPEG files are not made here, because Python's standard library cannot
encode JPEG: make_jpegs.java wrote them with Java's built-in ImageIO.

The files are shared by the Python, Java and .NET test suites. They are
written by hand here (standard library only, without pdflib) so that the
reader is tested against input it did not produce itself. Run it with
``python3 testdata/generate.py``; the output is deterministic.
"""

import os
import struct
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


def lost_catalog() -> bytes:
    """The page's content is not where the file says it is, and a repair takes the last object 1, which is no catalog."""
    objects = [(1, b"<</Type/Catalog/Pages 2 0 R>>"), (2, b"<</Type/Pages/Kids[3 0 R]/Count 1>>"),
               (3, b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 99 99]/Contents 4 0 R>>"),
               (1, b"<</Length 14>>\nstream\n0 0 9 9 re f  \nendstream")]
    out = b"%PDF-1.7\n"
    table = b"xref\n0 5\n0000000000 65535 f \n"
    for number, body in objects:
        table += b"%010d 00000 n \n" % len(out)
        out += b"%d 0 obj\n%s\nendobj\n" % (number, body)
    return out + table + b"trailer\n<</Size 5/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % len(out)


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


def xref_stream_bomb(claimed=50_000_000):
    """A sound file whose older cross-reference stream, about a hundred bytes of
    Flate data compressed twice, claims 50 million free objects. Readers must not
    build a table that large: a file cannot hold more objects than it has bytes."""
    b = Builder(b"%PDF-1.5\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>")
    packed = zlib.compress(zlib.compress(bytes(claimed), 9), 9)
    b.obj(4, b"<< /Type /XRef /Size %d /W [1 0 0] /Index [5 %d] /Filter [/FlateDecode /FlateDecode]"
             b" /Length %d >>\nstream\n" % (claimed + 5, claimed, len(packed)) + packed + b"\nendstream")
    xref_offset = len(b.out)
    rows = b"".join(bytes([1]) + b.offsets[n].to_bytes(4, "big") for n in (1, 2, 3))
    b.obj(5, b"<< /Type /XRef /Size 4 /W [1 4 0] /Index [1 3] /Root 1 0 R /Prev %d /Length %d >>"
             b"\nstream\n" % (b.offsets[4], len(rows)) + rows + b"\nendstream")
    assert b.offsets[5] == xref_offset
    b.out += b"startxref\n%d\n%%%%EOF\n" % xref_offset
    return b.out


def object_stream_cache(padding=30_000_000):
    """Objects 10 to 13 are the strings (s1) to (s4), in three object streams that
    each decode to 30 MB (the object, then spaces), so that keeping every decoded
    stream would take 90 MB; object 13 is in the first stream again. Object 14 is
    in a stream that claims a billion objects. Readers keep decoded streams up to
    a budget, and still read every object."""
    b = Builder(b"%PDF-1.5\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>")
    streams = {4: [(10, b"(s1)"), (13, b"(s4)")], 5: [(11, b"(s2)")], 6: [(12, b"(s3)")]}
    rows = {n: bytes([1]) + b.offsets[n].to_bytes(4, "big") + bytes(2) for n in (1, 2, 3)}
    for number, objects in streams.items():
        header, body = bytearray(), bytearray()
        for index, (obj, text) in enumerate(objects):
            header += b"%d %d " % (obj, len(body))
            body += text + b" "
            rows[obj] = bytes([2]) + number.to_bytes(4, "big") + index.to_bytes(2, "big")
        body += b" " * (padding - len(body))
        packed = zlib.compress(zlib.compress(bytes(header) + bytes(body), 9), 9)
        b.obj(number, b"<< /Type /ObjStm /N %d /First %d /Filter [/FlateDecode /FlateDecode] /Length %d >>"
                      b"\nstream\n" % (len(objects), len(header), len(packed)) + packed + b"\nendstream")
        rows[number] = bytes([1]) + b.offsets[number].to_bytes(4, "big") + bytes(2)
    packed = zlib.compress(b"14 0 (s5) ")
    b.obj(7, b"<< /Type /ObjStm /N 1000000000 /First 5 /Filter /FlateDecode /Length %d >>"
             b"\nstream\n" % len(packed) + packed + b"\nendstream")
    rows[7] = bytes([1]) + b.offsets[7].to_bytes(4, "big") + bytes(2)
    rows[14] = bytes([2]) + (7).to_bytes(4, "big") + bytes(2)
    xref_offset = len(b.out)
    rows[8] = bytes([1]) + xref_offset.to_bytes(4, "big") + bytes(2)
    data = b"".join(rows.get(n, bytes(7)) for n in range(15))
    b.obj(8, b"<< /Type /XRef /Size 15 /W [1 4 2] /Root 1 0 R /Length %d >>\nstream\n" % len(data)
             + data + b"\nendstream")
    assert b.offsets[8] == xref_offset
    b.out += b"startxref\n%d\n%%%%EOF\n" % xref_offset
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


ADAM7 = ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2))


def pack_samples(samples, depth):
    """Pack sample values into bytes: big-endian for 16 bits, most significant bits first below 8."""
    if depth == 16:
        return b"".join(v.to_bytes(2, "big") for v in samples)
    if depth == 8:
        return bytes(samples)
    out = bytearray((len(samples) * depth + 7) // 8)
    for i, v in enumerate(samples):
        bit = i * depth
        out[bit // 8] |= v << (8 - depth - bit % 8)
    return bytes(out)


def png_pair(width, height, depth, color_type, seed, extra=b""):
    """The same pseudo-random pixels as a plain PNG and as an interlaced (Adam7) PNG.
    Each pass of the interlaced one is filtered on its own, its row i with type i % 5."""
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[color_type]
    state = seed
    samples = []
    for _ in range(height):
        row = []
        for _ in range(width * channels):
            state = (state * 1103515245 + 12345) & 0x7FFFFFFF
            row.append((state >> 8) % (1 << depth) if color_type != 3 else (state >> 8) % 3)
        samples.append(row)
    plain = png(width, height, depth, color_type, [pack_samples(r, depth) for r in samples], extra)
    bpp = max(1, channels * depth // 8)
    raw = bytearray()
    for x0, y0, dx, dy in ADAM7:
        rows = [pack_samples([samples[y][x * channels + c] for x in range(x0, width, dx) for c in range(channels)],
                             depth) for y in range(y0, height, dy)]
        rows = [r for r in rows if r]
        previous = bytes(len(rows[0])) if rows else b""
        for i, row in enumerate(rows):
            raw += png_filter(i % 5, row, previous, bpp)
            previous = row
    ihdr = width.to_bytes(4, "big") + height.to_bytes(4, "big") + bytes([depth, color_type, 0, 0, 1])
    interlaced = (b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", ihdr) + extra
                  + png_chunk(b"IDAT", zlib.compress(bytes(raw))) + png_chunk(b"IEND", b""))
    return plain, interlaced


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
        "interlaced-bad.png": png(3, 5, 8, 2, rgb_rows, interlace=1),
        **interlaced_files(),
    }


def interlaced_files():
    """Interlaced PNGs and plain ones with the same pixels: readers must give the same samples.
    Sizes not multiples of 8 leave some passes short or empty."""
    files = {}
    palette = bytes([255, 0, 0, 0, 255, 0, 0, 0, 255])
    for name, args in (("rgb", (13, 11, 8, 2, 1)), ("gray2", (13, 9, 2, 0, 2)),
                       ("rgba16", (9, 10, 16, 6, 3)), ("gray-alpha", (3, 5, 8, 4, 4)),
                       ("palette", (10, 7, 4, 3, 5, png_chunk(b"PLTE", palette) + png_chunk(b"tRNS", bytes([0, 128])))),
                       ("tiny", (1, 1, 8, 2, 6))):
        plain, interlaced = png_pair(*args)
        files[f"adam7-{name}.png"] = interlaced
        files[f"adam7-{name}-plain.png"] = plain
    return files


def text_pdf():
    """Text in many forms, for text extraction: encodings with Differences,
    a ToUnicode CMap, a Type0 font, kerning, forms, an inline image, rotated
    text, text rise, and a page whose content is split over two Flate streams."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /MediaBox [0 0 612 792]"
             b" /Resources << /Font << /F1 10 0 R >> >> >>")
    page1 = (
        b"BT /F1 12 Tf 72 720 Td (Line one: \\200\\201\\202\\203) Tj ET\n"
        b"BT /F1 12 Tf 72 700 Td [(Kern)-20(ed)-1000(words)] TJ ET\n"
        b"BT /F2 12 Tf 72 680 Td (\\047quoted\\140) Tj ET\n"
        b"BT /F3 12 Tf 72 660 Td <000100020010001100120005> Tj ET\n"
        b"BT /F1 10 Tf 300 640 Td (Right column) Tj ET\n"
        b"BT /F1 10 Tf 72 640 Td (Left column) Tj ET\n"
        b"BT /F1 10 Tf 14 TL 72 600 Td (First) Tj T* (Second) Tj (Third) ' 2 0 (Fourth) \" ET\n"
        b"q 1 0 0 1 72 500 cm /Fm1 Do Q\n"
        b"q 10 0 0 10 72 480 cm BI /W 1 /H 1 /CS /G /BPC 8 ID \x00 EI Q\n"
        b"BT /F1 10 Tf 90 480 Td (After image) Tj ET\n"
        b"BT /F1 10 Tf 72 460 Td (E = mc) Tj 4 Ts (2) Tj ET\n"
        b"BT /F1 10 Tf 20 Tw 72 440 Td (wide spaces) Tj ET\n"
        b"BT /F1 10 Tf 0 1 -1 0 500 300 Tm (Rotated) Tj ET\n"
    )
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 5 0 R /Resources << /Font << /F1 10 0 R"
             b" /F2 11 0 R /F3 12 0 R >> /XObject << /Fm1 15 0 R >> >> >>")
    b.obj(4, b"<< /Type /Page /Parent 2 0 R /Contents [6 0 R 7 0 R] >>")
    b.obj(5, b"<< /Length %d >>\nstream\n" % len(page1) + page1 + b"\nendstream")
    for number, part in ((6, b"BT /F1 12 Tf 72 720 Td"), (7, b"(Second page) Tj ET")):
        data = zlib.compress(part, 9)
        b.obj(number, b"<< /Length %d /Filter /FlateDecode >>\nstream\n" % len(data) + data + b"\nendstream")
    b.obj(10, b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding << /BaseEncoding"
              b" /WinAnsiEncoding /Differences [128 /Lslash /fi /uni20AC /a.sc] >> >>")
    b.obj(11, b"<< /Type /Font /Subtype /Type1 /BaseFont /ABCDEF+Custom /FirstChar 32 /Widths ["
              + b" ".join(b"500" for _ in range(96)) + b"] >>")
    b.obj(12, b"<< /Type /Font /Subtype /Type0 /BaseFont /Custom-Identity /Encoding /Identity-H"
              b" /DescendantFonts [13 0 R] /ToUnicode 14 0 R >>")
    b.obj(13, b"<< /Type /Font /Subtype /CIDFontType2 /BaseFont /Custom-Identity"
              b" /CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >>"
              b" /W [1 [500 600] 16 18 400] /DW 1000 >>")
    cmap = (b"/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
            b"/CMapName /Custom-UCS def\n/CMapType 2 def\n"
            b"1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n"
            b"2 beginbfchar\n<0001> <0416>\n<0002> <00660069>\nendbfchar\n"
            b"1 beginbfrange\n<0010> <0012> <0041>\nendbfrange\n"
            b"endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend")
    b.obj(14, b"<< /Length %d >>\nstream\n" % len(cmap) + cmap + b"\nendstream")
    form = b"BT /F1 10 Tf 0 0 Td (In a form) Tj ET"
    b.obj(15, b"<< /Type /XObject /Subtype /Form /BBox [0 0 200 20] /Resources << /Font << /F1 10 0 R >> >>"
              b" /Length %d >>\nstream\n" % len(form) + form + b"\nendstream")
    numbers = [1, 2, 3, 4, 5, 6, 7, "f", "f", 10, 11, 12, 13, 14, 15]
    b.xref_table([(0, ["f"]), (1, numbers)], b"<< /Size 16 /Root 1 0 R >>")
    return b.out


def structure_pdf():
    """A tagged document made by hand, for reading the structure tree: a role map
    with a chain, marked content in a form and through a Properties resource,
    actual text, a paragraph over two pages, a table, a loop and stray kids."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    font = b"/Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >>"

    def stream(number, data, entries=b""):
        b.obj(number, b"<< /Length %d%s >>\nstream\n" % (len(data), entries) + data + b"\nendstream")

    def text(x, y, string):
        return b"BT /F1 12 Tf %d %d Td (%s) Tj ET\n" % (x, y, string)

    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R /StructTreeRoot 10 0 R /MarkInfo << /Marked true >> /Lang (en) >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /MediaBox [0 0 612 792] >>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 5 0 R /StructParents 0 /Annots [8 0 R] /Resources << " + font
          + b" /XObject << /Fm1 7 0 R >> /Properties << /MC1 << /MCID 1 >> >> >> >>")
    b.obj(4, b"<< /Type /Page /Parent 2 0 R /Contents 6 0 R /StructParents 1 /Resources << " + font + b" >> >>")
    stream(5, b"/Artifact BMC\n" + text(72, 770, b"Page header") + b"EMC\n"
           + b"/H1 << /MCID 0 >> BDC\n" + text(72, 740, b"Chapter one") + b"EMC\n"
           # drawn out of order: the tree has these the other way round
           + b"/P << /MCID 2 >> BDC\n" + text(72, 690, b"second line of it, a") + b"EMC\n"
           + b"/P /MC1 BDC\n" + text(72, 710, b"The first line and the") + b"EMC\n"
           + b"/Span << /MCID 3 >> BDC\n" + text(182, 690, b"fi") + b"/Inner BMC\n" + text(191, 690, b"sh")
           + b"EMC\nEMC\n" + b"/P << /MCID 4 >> BDC\n" + text(210, 690, b"and more that") + b"EMC\n"
           + b"/Fm1 Do\nEMC\n/Figure << /MCID 5 >> BDC 0 0 9 9 re f EMC\n")
    stream(6, b"/P << /MCID 0 >> BDC\n" + text(72, 740, b"goes on overleaf.") + b"EMC\n"
           + b"".join(b"/TD << /MCID %d >> BDC\n" % (i + 1) + text(72 + 100 * (i % 2), 700 - 20 * (i // 2), cell) + b"EMC\n"
                      for i, cell in enumerate((b"Item", b"Price", b"Fish", b"12")))
           + b"/Formula << /MCID 5 >> BDC\n" + text(72, 640, b"E=mc2") + b"EMC\n")
    stream(7, b"/P << /MCID 0 >> BDC\n" + text(72, 600, b"In a form") + b"EMC\n" + text(72, 580, b"unmarked"),
           b" /Type /XObject /Subtype /Form /BBox [0 0 612 792] /Resources << " + font + b" >>")
    b.obj(8, b"<< /Type /Annot /Subtype /Link /Rect [0 0 9 9] /StructParent 2 >>")
    b.obj(10, b"<< /Type /StructTreeRoot /K 11 0 R /RoleMap << /Chapter /Section /Section /Sect /Loop1 /Loop2"
              b" /Loop2 /Loop1 /Fish /Span >> >>")
    b.obj(11, b"<< /Type /StructElem /S /Document /P 10 0 R /K [12 0 R 20 0 R 30 0 R] >>")
    b.obj(12, b"<< /Type /StructElem /S /Chapter /P 11 0 R /Pg 3 0 R /T (One) /ID (c1) /Lang (fr) /K [13 0 R 14 0 R"
              b" 16 0 R 17 0 R 12 0 R 13 0 R null (stray)] >>")
    b.obj(13, b"<< /Type /StructElem /S /H1 /P 12 0 R /K 0 >>")
    b.obj(14, b"<< /S /P /P 12 0 R /Lang (de) /K [1 2 15 0 R 4 << /Type /MCR /Pg 4 0 R /MCID 0 >> 1"
              b" << /Type /OBJR /Pg 3 0 R /Obj 8 0 R >>] >>")
    b.obj(15, b"<< /S /Fish /P 14 0 R /ActualText (fish) /K 3 >>")
    b.obj(16, b"<< /S /P /P 12 0 R /K << /Type /MCR /Stm 7 0 R /MCID 0 >> >>")
    b.obj(17, b"<< /S /Figure /P 12 0 R /Alt (A square) /K 5 /A [<< /O /Layout /BBox [0 0 9 9] >> 0] >>")
    b.obj(20, b"<< /S /Table /P 11 0 R /Pg 4 0 R /K [21 0 R 22 0 R] >>")
    b.obj(21, b"<< /S /TR /P 20 0 R /K [<< /S /TH /K 1 /A << /O /Table /Scope /Column >> >> << /S /TH /K 2 >>] >>")
    b.obj(22, b"<< /S /TR /P 20 0 R /K [<< /S /TD /K 3 >> << /S /TD /K 4 >>] >>")
    b.obj(30, b"<< /S /Loop1 /P 11 0 R /K [<< /S /Formula /Pg 4 0 R /ActualText (E = mc\\262) /K 5 >>"
              b" << /S /Unknown /K 99 >>] >>")
    b.xref_table([(0, ["f"]), (1, [1, 2, 3, 4, 5, 6, 7, 8, "f", 10, 11, 12, 13, 14, 15, 16, 17, "f", "f", 20, 21, 22]
                               + ["f"] * 7 + [30])], b"<< /Size 31 /Root 1 0 R >>")
    return b.out


def page_tree_pdf():
    """Six pages in a tree with nodes between, for moving and deleting pages: page labels, named destinations
    in a tree and in the old dictionary, bookmarks, fields on one page and on two, and a structure tree."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R /PageLabels 20 0 R /Names << /Dests 23 0 R /EmbeddedFiles << /Names [] >> >>"
             b" /Dests << /Old1 [5 0 R /Fit] /Old2 << /D [6 0 R /FitH 90] >> >> /Outlines 30 0 R /PageMode /UseOutlines"
             b" /OpenAction << /S /GoTo /D (n1) >> /AcroForm 40 0 R /StructTreeRoot 50 0 R /MarkInfo << /Marked true >> >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R 7 0 R 8 0 R] /Count 6 /Rotate 90 /CropBox [10 10 190 290] /MediaBox [0 0 200 300] >>")
    b.obj(3, b"<< /Type /Pages /Parent 2 0 R /Kids [4 0 R 5 0 R 6 0 R] /Count 3 /MediaBox [0 0 210 310]"
             b" /Resources << /Font << /F1 11 0 R >> >> >>")
    b.obj(4, b"<< /Type /Page /Parent 3 0 R /Contents 12 0 R /StructParents 0 /Annots 18 0 R >>")
    b.obj(5, b"<< /Type /Page /Parent 3 0 R /Contents 13 0 R /StructParents 1 /Annots [42 0 R 43 0 R 45 0 R 47 0 R] /Rotate 0 >>")
    b.obj(6, b"<< /Type /Page /Parent 3 0 R /Contents 14 0 R /StructParents 2 /Annots [44 0 R 46 0 R] >>")
    b.obj(7, b"<< /Type /Page /Parent 2 0 R /Contents 15 0 R /Resources << /Font << /F1 11 0 R >> >> >>")
    b.obj(8, b"<< /Type /Pages /Parent 2 0 R /Kids [9 0 R 10 0 R] /Count 2 /Rotate 270 /Resources << /Font << /F1 11 0 R >> >> >>")
    b.obj(9, b"<< /Type /Page /Parent 8 0 R /Contents 16 0 R >>")
    b.obj(10, b"<< /Type /Page /Parent 8 0 R /Contents 17 0 R /MediaBox [0 0 400 400] /CropBox [0 0 400 400] >>")
    b.obj(11, b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    for i in range(6):
        data = b"/P << /MCID 0 >> BDC\nBT /F1 12 Tf 20 200 Td (Page %d) Tj ET\nEMC\n" % (i + 1)
        b.obj(12 + i, b"<< /Length %d >>\nstream\n" % len(data) + data + b"\nendstream")
    b.obj(18, b"[<< /Type /Annot /Subtype /Link /Rect [0 0 9 9] /Dest [5 0 R /Fit] >>"
              b" << /Type /Annot /Subtype /Link /Rect [9 0 18 9] /Dest [6 0 R /Fit] >>]")
    # The labels i, ii, A-7, A-8, A-9 and B.
    b.obj(20, b"<< /Kids [21 0 R 22 0 R] >>")
    b.obj(21, b"<< /Limits [0 2] /Nums [0 << /S /r >> 2 << /S /D /P (A-) /St 7 >>] >>")
    b.obj(22, b"<< /Limits [5 5] /Nums [5 << /P (B) >>] >>")
    b.obj(23, b"<< /Kids [24 0 R 25 0 R] >>")
    b.obj(24, b"<< /Limits [(n0) (n1)] /Names [(n0) [4 0 R /Fit] (n1) [5 0 R /XYZ null 150 null]] >>")
    b.obj(25, b"<< /Limits [(n2) (n3)] /Names [(n2) << /D [6 0 R /Fit] >> (n3) [7 0 R /Fit]] >>")
    # One (Two (Two A, Two B), Three), Four.
    b.obj(30, b"<< /Type /Outlines /First 31 0 R /Last 36 0 R /Count 3 >>")
    b.obj(31, b"<< /Title (One) /Parent 30 0 R /Next 36 0 R /First 32 0 R /Last 35 0 R /Count 1 /Dest (n0) >>")
    b.obj(32, b"<< /Title (Two) /Parent 31 0 R /Next 35 0 R /First 33 0 R /Last 34 0 R /Count -2 /A << /S /GoTo /D (n1) >> >>")
    b.obj(33, b"<< /Title (Two A) /Parent 32 0 R /Next 34 0 R /Dest [5 0 R /XYZ 0 90 0] >>")
    b.obj(34, b"<< /Title (Two B) /Parent 32 0 R /Prev 33 0 R /Dest [6 0 R /XYZ 0 80 0] >>")
    b.obj(35, b"<< /Title (Three) /Parent 31 0 R /Prev 32 0 R /Dest /Old1 >>")
    b.obj(36, b"<< /Title (Four) /Parent 30 0 R /Prev 31 0 R /A << /S /URI /URI (https://example.com/) >> >>")
    # "both" is on pages 2 and 3; "group" has "a" on page 2 and "b" on page 3; "own" is on page 2.
    b.obj(40, b"<< /Fields [41 0 R 48 0 R 45 0 R] /CO [45 0 R 46 0 R] /DA (/F1 0 Tf) /DR << /Font << /F1 11 0 R >> >> >>")
    b.obj(41, b"<< /T (both) /FT /Tx /V (shared) /Kids [43 0 R 44 0 R] >>")
    widget = b"/Type /Annot /Subtype /Widget /Rect [20 50 90 70]"
    b.obj(42, b"<< " + widget + b" /T (a) /FT /Tx /V (first) /Parent 48 0 R /P 5 0 R /StructParent 3 >>")
    b.obj(43, b"<< " + widget + b" /Parent 41 0 R /P 5 0 R >>")
    b.obj(44, b"<< " + widget + b" /Parent 41 0 R /P 6 0 R >>")
    b.obj(45, b"<< " + widget + b" /T (own) /FT /Tx /V (only here) >>")
    b.obj(46, b"<< " + widget + b" /T (b) /FT /Tx /V (second) /Parent 48 0 R /P 6 0 R >>")
    b.obj(47, b"<< /Type /Annot /Subtype /Text /Rect [90 90 99 99] /Contents (a note on page two) >>")
    b.obj(48, b"<< /T (group) /Kids [42 0 R 46 0 R] >>")
    # A document with a part for page 1, one for pages 2 and 3, and one for page 4.
    b.obj(50, b"<< /Type /StructTreeRoot /K 51 0 R /ParentTree << /Nums [0 [53 0 R] 1 [55 0 R] 2 [55 0 R] 3 57 0 R] >>"
              b" /ParentTreeNextKey 4 /IDTree << /Names [(p1) 53 0 R (p2) 56 0 R] >> >>")
    b.obj(51, b"<< /Type /StructElem /S /Document /P 50 0 R /K [52 0 R 54 0 R 58 0 R] >>")
    b.obj(52, b"<< /Type /StructElem /S /Sect /P 51 0 R /K 53 0 R >>")
    b.obj(53, b"<< /Type /StructElem /S /P /P 52 0 R /Pg 4 0 R /ID (p1) /K 0 >>")
    b.obj(54, b"<< /Type /StructElem /S /Sect /P 51 0 R /K [55 0 R 56 0 R << /S /Div /Pg 5 0 R /K [57 0 R] >>] >>")
    b.obj(55, b"<< /Type /StructElem /S /P /P 54 0 R /Pg 5 0 R /K [0 << /Type /MCR /Pg 6 0 R /MCID 0 >>] >>")
    b.obj(56, b"<< /Type /StructElem /S /Span /P 54 0 R /Pg 5 0 R /ID (p2) /K 1 >>")
    b.obj(57, b"<< /Type /StructElem /S /Form /P 54 0 R /K << /Type /OBJR /Obj 42 0 R >> >>")
    b.obj(58, b"<< /Type /StructElem /S /P /P 51 0 R /Pg 7 0 R /K 0 >>")
    entries = [n if n in b.offsets else "f" for n in range(1, 59)]
    b.xref_table([(0, ["f"]), (1, entries)], b"<< /Size 59 /Root 1 0 R >>")
    return b.out


def tagged_redaction_pdf():
    """For redaction: a page whose secrets lie in 0 500 612 800 and are said again
    in every place that can repeat page content. Each says SECRET; the rest says KEEP."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    font = b"/Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >>"

    files = b" /AF [<< /Type /Filespec /F (SECRET.txt) /EF << /F 14 0 R >> /AFRelationship /Source >>]"

    def stream(number, entries, data):
        b.obj(number, b"<< %s /Length %d >>\nstream\n" % (entries, len(data)) + data + b"\nendstream")

    def text(y, string):
        return b"BT /F1 12 Tf 72 %d Td (%s) Tj ET\n" % (y, string)

    image = b"/Type /XObject /Subtype /Image /Width 8 /Height 4 /ColorSpace /DeviceGray /BitsPerComponent 8"
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R /StructTreeRoot 20 0 R /MarkInfo << /Marked true >> >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 612 792] >>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R /StructParents 0 /Annots [10 0 R 11 0 R 12 0 R]"
             b" /PieceInfo << /App << /LastModified (D:2026) /Private (SECRET piece) >> >> /Metadata 13 0 R" + files + b" /Resources << " + font
          + b" /XObject << /Fm1 5 0 R /Im1 6 0 R >> /Properties << /MC0 9 0 R /MC1 << /MCID 3 /ActualText (KEEP list) >>"
            b" >> >> >>")
    stream(4, b"", b"/P << /MCID 0 >> BDC\n" + text(700, b"SECRET text") + b"EMC\n"
           + b"/Span << /MCID 1 /ActualText (SECRET actual) /Lang (en) >> BDC\n" + text(680, b"SECRET")
           + b"/Inner << /E (KEEP inner) >> BDC EMC EMC\n"
           + b"/Span /MC0 BDC\n" + text(660, b"SECRET") + b"EMC\n"
           + b"/Span /MC1 BDC\n" + text(400, b"KEEP this") + b"EMC\n"
           + b"/Fig << /Alt (SECRET outside a form) >> BDC /Fm1 Do EMC\n"
           + b"/Figure << /MCID 4 /Alt (SECRET figure) >> BDC q 80 0 0 200 72 400 cm /Im1 Do Q EMC\n"
           + b"/P << /MCID 5 /Alt (KEEP last) >> BDC\n" + text(380, b"KEEP last") + b"EMC\n")
    stream(5, b"/Type /XObject /Subtype /Form /BBox [0 0 612 792] /PieceInfo << /App (SECRET form) >>" + files
           + b" /Ref << /F (SECRET.pdf) /Page 0 >> /Resources << " + font + b" >>", b"/P << /MCID 0 >> BDC\n" + text(600, b"SECRET in a form") + b"EMC\n"
           + b"/P << /MCID 1 >> BDC\n" + text(360, b"KEEP in a form") + b"EMC\n")
    stream(6, image + files + b" /Mask 7 0 R /Alternates [<< /Image 8 0 R >>]", b"SECRETS!" * 2 + b"KEEP....KEEP....")
    stream(7, b"/Type /XObject /Subtype /Image /ImageMask true /Width 64 /Height 2 /BitsPerComponent 1" + files,
           b"SECRETS!" + b"KEEP....")
    stream(8, image, b"SECRETS!" * 4)
    b.obj(9, b"<< /MCID 2 /E (SECRET expansion) >>")
    b.obj(10, b"<< /Type /Annot /Subtype /Text /Rect [300 700 320 720] /Contents (SECRET note) /StructParent 1 >>")
    b.obj(11, b"<< /Type /Annot /Subtype /Text /Rect [300 300 320 320] /Contents (KEEP reply) /IRT 10 0 R >>")
    b.obj(12, b"<< /Type /Annot /Subtype /Popup /Rect [400 300 500 400] /Parent 10 0 R /Contents (SECRET pop-up) >>")
    stream(13, b"/Type /Metadata /Subtype /XML", b"<x:xmpmeta xmlns:x='adobe:ns:meta/'>SECRET metadata</x:xmpmeta>")
    stream(14, b"/Type /EmbeddedFile", b"SECRET attachment")
    b.obj(20, b"<< /Type /StructTreeRoot /K [21 0 R] /ParentTree 30 0 R >>")
    b.obj(21, b"<< /S /Sect /P 20 0 R /T (SECRET section) /Lang (en) /K [22 0 R 23 0 R 26 0 R 27 0 R] >>")
    b.obj(22, b"<< /S /P /P 21 0 R /Pg 3 0 R /ActualText (SECRET words) /K [0 << /S /Span /E (SECRET direct) /K 1 >>"
              b" << /S /Span /Alt (SECRET list) /K 2 >> << /S /Span /ActualText (KEEP span) /K 3 >>] >>")
    b.obj(23, b"<< /S /Table /P 21 0 R /A [<< /O /Table /Summary (SECRET summary) /ColSpan 1 >> << /O /UserProperties"
              b" /P [<< /N (Pay) /V (SECRET property) >>] >>] /K [24 0 R 25 0 R] >>")
    b.obj(24, b"<< /S /P /P 23 0 R /Pg 3 0 R /Alt (SECRET form words) /K << /Type /MCR /Stm 5 0 R /MCID 0 >> >>")
    b.obj(25, b"<< /S /P /P 23 0 R /Pg 3 0 R /Alt (KEEP form words) /K << /Type /MCR /Stm 5 0 R /MCID 1 >> >>")
    b.obj(26, b"<< /S /Annot /P 21 0 R /Alt (SECRET annotation) /K [<< /Type /OBJR /Pg 3 0 R /Obj 10 0 R >>] >>")
    b.obj(27, b"<< /S /P /P 21 0 R /Pg 3 0 R /Alt (KEEP paragraph) /K [5] >>")
    b.obj(28, b"<< /S /Figure /P 21 0 R /Pg 3 0 R /Alt (SECRET and lost) /K [4] >>")
    b.obj(30, b"<< /Nums [0 [22 0 R 22 0 R 22 0 R 22 0 R 28 0 R 27 0 R] 1 26 0 R] >>")
    b.xref_table([(0, ["f"]), (1, list(range(1, 15)) + ["f"] * 5 + list(range(20, 29)) + ["f", 30])],
                 b"<< /Size 31 /Root 1 0 R >>")
    return b.out


def form_fields_pdf():
    """Three pages with form fields of every kind of arrangement, for copying the pages to other documents."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R /AcroForm 6 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 /MediaBox [0 0 200 200] >>")
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Annots [10 0 R 12 0 R 21 0 R 30 0 R] >>")
    b.obj(4, b"<< /Type /Page /Parent 2 0 R /Annots [13 0 R 22 0 R 24 0 R 31 0 R 40 0 R] >>")
    b.obj(5, b"<< /Type /Page /Parent 2 0 R /Annots [14 0 R 25 0 R << /Subtype /Widget /Rect [0 0 9 9] /Parent 20 0 R >>] >>")
    # The form dictionary itself gives fields their appearance and alignment. No field uses the font Unused.
    b.obj(6, b"<< /Fields [10 0 R 11 0 R 20 0 R 30 0 R 31 0 R 26 0 R] /CO [25 0 R 10 0 R 99 0 R 21 0 R] /Q 1 /NeedAppearances true"
             b" /DA (0 g /Helv 0 Tf) /SigFlags 3 /XFA (no) /DR << /Font << /Helv 7 0 R /My#20Font 8 0 R /Unused 7 0 R >> >> >>")
    b.obj(7, b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding << /Differences [65 /B 66 /A] >> >>")
    b.obj(8, b"<< /Type /Font /Subtype /TrueType /BaseFont /Mine /FirstChar 65 /LastChar 65 /Widths [500] /FontDescriptor 9 0 R >>")
    b.obj(9, b"<< /Type /FontDescriptor /FontName /Mine /Flags 32 >>")

    def widget(number, page, rest):
        b.obj(number, b"<< /Type /Annot /Subtype /Widget /Rect [%d 20 %d 40] /P %d 0 R " % (10 + number, 20 + number, page)
              + rest + b" >>")

    # A field that is its own widget, and one with a widget on each page.
    widget(10, 3, b"/T (name) /FT /Tx /V (Ann)")
    b.obj(11, b"<< /T (choice) /FT /Btn /Ff 32768 /V /1 /Opt [(red) (green) (blue)] /Kids [12 0 R 13 0 R 14 0 R] >>")
    for i in range(3):
        widget(12 + i, 3 + i, b"/Parent 11 0 R /AS /%s /AP << /N << /%d 41 0 R /Off 41 0 R >> >>" % (b"1" if i == 1 else b"Off", i))
    # Fields in a field: group.first, group.inner.second and group.inner.third.
    b.obj(20, b"<< /T (group) /FT /Tx /Q 2 /DA (/My#20Font 9 Tf 1 0 0 rg) /Kids [21 0 R 23 0 R] >>")
    widget(21, 3, b"/T (first) /Parent 20 0 R /V (1) /A << /S /Hide /T [10 0 R 25 0 R] >>")
    widget(22, 4, b"/Parent 23 0 R /T (second) /DA (/Helv 8 Tf)")
    b.obj(23, b"<< /T (inner) /Parent 20 0 R /Kids [22 0 R 25 0 R] >>")
    b.obj(24, b"<< /Type /Annot /Subtype /Link /Rect [0 0 9 9] /Dest [5 0 R /Fit] >>")
    widget(25, 5, b"/T (third) /Parent 23 0 R /V (3)")
    b.obj(26, b"<< /T (nowhere) /FT /Tx /V (no page has it) >>")
    # A signature that is made, and one that is not. The last is no field: it is in no list.
    widget(30, 3, b"/T (signed) /FT /Sig /V 32 0 R /F 132")
    widget(31, 4, b"/T (unsigned) /FT /Sig /F 132")
    b.obj(32, b"<< /Type /Sig /Filter /Adobe.PPKLite /Contents <00> /ByteRange [0 0 0 0] /Name (Signer) >>")
    widget(40, 4, b"/FT /Tx /Parent 11 0 R")
    b.obj(41, b"<< /Type /XObject /Subtype /Form /BBox [0 0 10 20] /Length 0 >>\nstream\n\nendstream")
    b.xref_table([(0, ["f"]), (1, [n if n in b.offsets else "f" for n in range(1, 42)])], b"<< /Size 42 /Root 1 0 R >>")
    return b.out


def lzw_encode(data, early_change=1):
    """LZW (ISO 32000-1 7.4.4.2), for test files: a clear code first, codes
    growing from 9 to 12 bits, a clear code whenever the table fills, and the
    end-of-data code last."""
    out = bytearray()
    buffer = bits = 0

    def emit(code, width):
        nonlocal buffer, bits
        buffer = (buffer << width) | code
        bits += width
        while bits >= 8:
            bits -= 8
            out.append((buffer >> bits) & 0xFF)
        buffer &= (1 << bits) - 1

    def reset():
        return {bytes((i,)): i for i in range(256)}, 258, 9

    table, next_code, width = reset()
    emit(256, width)
    current = b""
    for byte in data:
        candidate = current + bytes((byte,))
        if candidate in table:
            current = candidate
            continue
        emit(table[current], width)
        table[candidate] = next_code
        next_code += 1
        # The reader's table is one entry behind; it widens codes when its
        # size plus EarlyChange reaches the next power of two.
        if next_code == 4096:
            emit(256, width)
            table, next_code, width = reset()
        elif next_code - 1 + early_change >= 1 << width:
            width += 1
        current = bytes((byte,))
    if current:
        emit(table[current], width)
        next_code += 1
        if next_code < 4096 and next_code - 1 + early_change >= 1 << width:
            width += 1
    emit(257, width)
    if bits:
        out.append((buffer << (8 - bits)) & 0xFF)
    return bytes(out)


def lzw_lines(first, count, word):
    return b"".join(b"BT /F1 9 Tf 72 %d Td (%s line %d of %d) Tj ET\n" % (780 - 11 * i, word, first + i, count)
                    for i in range(count))


def lzw_pdf():
    """Three pages with LZWDecode content: EarlyChange 1 (the default) with
    codes up to 11 bits; EarlyChange 0 with a PNG predictor; and enough
    content to fill the code table, so the encoder clears it."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 /MediaBox [0 0 612 792]"
             b" /Resources << /Font << /F1 9 0 R >> >> >>")
    for number, content in ((3, 6), (4, 7), (5, 8)):
        b.obj(number, b"<< /Type /Page /Parent 2 0 R /Contents %d 0 R >>" % content)
    page1 = lzw_lines(1, 40, b"First")
    data = lzw_encode(page1)
    b.obj(6, b"<< /Length %d /Filter /LZWDecode >>\nstream\n" % len(data) + data + b"\nendstream")
    page2 = lzw_lines(1, 30, b"Second")
    page2 += b" " * (-len(page2) % 16)  # whole rows of 16 bytes
    rows = b"".join(b"\x00" + page2[i:i + 16] for i in range(0, len(page2), 16))  # PNG filter None
    data = lzw_encode(rows, early_change=0)
    b.obj(7, b"<< /Length %d /Filter /LZWDecode /DecodeParms << /EarlyChange 0 /Predictor 10 /Columns 16 >> >>"
             b"\nstream\n" % len(data) + data + b"\nendstream")
    page3 = lzw_lines(1, 70, b"Third")
    page3 += b"".join(b"%% %d %s\n" % (i, bytes(((i * 7 + j * 13) % 26 + 97) for j in range(40)))
                      for i in range(400))  # comments: varied bytes that fill the table
    data = lzw_encode(page3)
    b.obj(8, b"<< /Length %d /Filter [/LZWDecode] >>\nstream\n" % len(data) + data + b"\nendstream")
    b.obj(9, b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    b.xref_table([(0, ["f"]), (1, list(range(1, 10)))], b"<< /Size 10 /Root 1 0 R >>")
    return b.out


# -- TrueType test fonts, built table by table from the OpenType specification.
# They are made here, not taken from a real font, so no font license applies.

FONT_TEXT = "Hello, world! Привет 中文 😀 ÄZ"


def ttf_checksum(data):
    data += b"\0" * (-len(data) % 4)
    return sum(struct.unpack(">%dI" % (len(data) // 4), data)) & 0xFFFFFFFF


def ttf_box(width, height):
    """A simple glyph: one rectangular contour of four on-curve points."""
    points = [(50, 0), (width - 50, 0), (width - 50, height), (50, height)]
    out = struct.pack(">hhhhh", 1, 50, 0, width - 50, height)
    out += struct.pack(">H", 3) + struct.pack(">H", 0)  # end point of the contour; no instructions
    out += bytes([0x01] * 4)  # on-curve, two-byte coordinates
    previous = 0
    for x, _ in points:
        out += struct.pack(">h", x - previous)
        previous = x
    previous = 0
    for _, y in points:
        out += struct.pack(">h", y - previous)
        previous = y
    return out


def ttf_composite(components, more_flags=0):
    """A composite glyph: (glyph index, dx, dy) components."""
    out = struct.pack(">hhhhh", -1, 0, 0, 1000, 1400)
    for i, (glyph, dx, dy) in enumerate(components):
        flags = 0x0001 | 0x0002 | (0x0020 if i + 1 < len(components) else 0) | more_flags
        out += struct.pack(">HHhh", flags, glyph, dx, dy)
    return out


def ttf_cmap(mapping, with_format_12=True):
    bmp = sorted((c, g) for c, g in mapping.items() if c <= 0xFFFF)
    # Format 4: one segment per character, plus the final 0xFFFF segment.
    segments = [(c, c, (g - c) & 0xFFFF) for c, g in bmp] + [(0xFFFF, 0xFFFF, 1)]
    count = len(segments)
    search = 2 ** (count.bit_length() - 1)
    body = struct.pack(">HHHH", count * 2, search * 2, search.bit_length() - 1, count * 2 - search * 2)
    body += b"".join(struct.pack(">H", end) for _, end, _ in segments) + b"\0\0"
    body += b"".join(struct.pack(">H", start) for start, _, _ in segments)
    body += b"".join(struct.pack(">H", delta) for _, _, delta in segments)
    body += b"\0\0" * count  # idRangeOffset: none
    format4 = struct.pack(">HHH", 4, 6 + len(body), 0) + body
    tables = [(3, 1, format4)]
    if with_format_12:
        groups = sorted(mapping.items())
        format12 = struct.pack(">HHIII", 12, 0, 16 + 12 * len(groups), 0, len(groups))
        format12 += b"".join(struct.pack(">III", c, c, g) for c, g in groups)
        tables.append((3, 10, format12))
    out = struct.pack(">HH", 0, len(tables))
    offset = 4 + 8 * len(tables)
    data = b""
    for platform, encoding, table in tables:
        out += struct.pack(">HHI", platform, encoding, offset + len(data))
        data += table
    return out + data


def ttf_font(fs_type=0, with_format_12=True, cyclic=False):
    """A TrueType font with a glyph for each character of FONT_TEXT, an
    \u00c4 made of two components, and glyphs no character maps to."""
    units = 2048
    chars = sorted(set(FONT_TEXT) - {"\u00c4"})
    glyphs = [ttf_box(1000, 1400)]  # .notdef
    widths = [1000]
    mapping = {}
    for i, char in enumerate(chars):
        mapping[ord(char)] = len(glyphs)
        if char == " ":
            glyphs.append(b"")
            widths.append(569)
        else:
            width = 900 + 37 * i  # widths that do not divide evenly into thousandths
            glyphs.append(ttf_box(width, 1400))
            widths.append(width)
    dieresis = len(glyphs)  # reached only through \u00c4
    glyphs.append(ttf_box(400, 200))
    widths.append(400)
    a_umlaut = len(glyphs)
    mapping[0xC4] = a_umlaut
    if cyclic:  # \u00c4 includes itself and a glyph that includes it: hostile
        glyphs.append(ttf_composite([(a_umlaut, 0, 0), (a_umlaut + 1, 0, 0)]))
        glyphs.append(ttf_composite([(a_umlaut, 0, 0)]))
        widths += [1200, 1200]
    else:
        glyphs.append(ttf_composite([(mapping[ord("H")], 0, 0), (dieresis, 300, 1500)]))
        widths.append(1200)
    glyphs.append(ttf_box(700, 700))  # unused, unmapped
    widths.append(700)
    count = len(glyphs)

    glyf = b""
    loca = []
    for glyph in glyphs:
        loca.append(len(glyf))
        glyf += glyph + b"\0" * (-len(glyph) % 4)
    loca.append(len(glyf))
    tables = {
        b"head": struct.pack(">IIIIHHqqhhhhHHhhh", 0x00010000, 0x00010000, 0, 0x5F0F3CF5, 0x000B, units,
                             0, 0, 0, -400, 2000, 1800, 0, 8, 2, 1, 0),
        b"hhea": struct.pack(">IhhhHhhhhhhhhhhhH", 0x00010000, 1800, -400, 100, max(widths), 0, -400, 2000,
                             1800, 1, 0, 0, 0, 0, 0, 0, count),
        b"maxp": struct.pack(">IHHHHHHHHHHHHHH", 0x00010000, count, 4, 1, 8, 2, 2, 0, 0, 0, 0, 0, 0, 2, 1),
        b"OS/2": struct.pack(">HhHHH", 4, 1000, 400, 5, fs_type) + bytes(58)
                 + struct.pack(">hhhHH", 1700, -400, 100, 1800, 400) + bytes(8)
                 + struct.pack(">hhHHH", 1000, 1400, 0, 32, 0),
        b"hmtx": b"".join(struct.pack(">Hh", w, 50) for w in widths),
        b"loca": b"".join(struct.pack(">I", offset) for offset in loca),
        b"glyf": glyf,
        b"cmap": ttf_cmap(mapping, with_format_12),
        b"post": struct.pack(">IihhIIIII", 0x00030000, 0, -100, 50, 0, 0, 0, 0, 0),
        b"GSUB": b"\0" * 16,  # a table subsetting drops
    }
    name = "PdfLib Test (Regular)".encode("utf-16-be")
    ps_name = "PdfLibTest-Regular".encode("utf-16-be")
    records = [(1, name), (6, ps_name)]
    name_table = struct.pack(">HHH", 0, len(records), 6 + 12 * len(records))
    strings = b""
    for name_id, value in records:
        name_table += struct.pack(">HHHHHH", 3, 1, 0x409, name_id, len(value), len(strings))
        strings += value
    tables[b"name"] = name_table + strings
    tags = sorted(tables)
    search = 2 ** (len(tags).bit_length() - 1)
    out = struct.pack(">IHHHH", 0x00010000, len(tags), search * 16, search.bit_length() - 1, len(tags) * 16 - search * 16)
    offset = 12 + 16 * len(tags)
    body = b""
    for tag in tags:
        data = tables[tag]
        out += struct.pack(">4sIII", tag, ttf_checksum(data), offset + len(body), len(data))
        body += data + b"\0" * (-len(data) % 4)
    font = bytearray(out + body)
    head = offset + sum(len(tables[t]) + (-len(tables[t]) % 4) for t in tags[: tags.index(b"head")])
    struct.pack_into(">I", font, head + 8, (0xB1B0AFBA - ttf_checksum(bytes(font))) & 0xFFFFFFFF)
    return bytes(font)


def sfnt(tables, version):
    """A font file of the tables, in tag order, with checksums and checkSumAdjustment."""
    tags = sorted(tables)
    search = 2 ** (len(tags).bit_length() - 1)
    out = struct.pack(">IHHHH", version, len(tags), search * 16, search.bit_length() - 1, len(tags) * 16 - search * 16)
    offset = 12 + 16 * len(tags)
    body = b""
    for tag in tags:
        data = tables[tag]
        out += struct.pack(">4sIII", tag, ttf_checksum(data), offset + len(body), len(data))
        body += data + b"\0" * (-len(data) % 4)
    font = bytearray(out + body)
    head = offset + sum(len(tables[t]) + (-len(tables[t]) % 4) for t in tags[: tags.index(b"head")])
    struct.pack_into(">I", font, head + 8, (0xB1B0AFBA - ttf_checksum(bytes(font))) & 0xFFFFFFFF)
    return bytes(font)


def cff_number(v):
    """A Type 2 charstring number (Adobe Technical Note 5177, 3.2)."""
    if -107 <= v <= 107:
        return bytes([v + 139])
    if 108 <= v <= 1131:
        v -= 108
        return bytes([(v >> 8) + 247, v & 0xFF])
    if -1131 <= v <= -108:
        v = -v - 108
        return bytes([(v >> 8) + 251, v & 0xFF])
    return b"\x1c" + struct.pack(">h", v)


def cff_index(items):
    """A CFF INDEX (Adobe Technical Note 5176, 5) with 4-byte offsets."""
    if not items:
        return b"\0\0"
    offsets = [1]
    for item in items:
        offsets.append(offsets[-1] + len(item))
    return struct.pack(">HB", len(items), 4) + b"".join(struct.pack(">I", o) for o in offsets) + b"".join(items)


def cff_table(widths):
    """A CFF font: a box glyph of each width (an empty glyph for a width of 569, the space)."""
    charstrings = []
    for w in widths:
        cs = cff_number(w)
        if w != 569:
            cs += cff_number(50) + cff_number(0) + b"\x15"  # rmoveto
            cs += cff_number(w - 100) + cff_number(1400) + cff_number(-(w - 100)) + b"\x06"  # hlineto
        charstrings.append(cs + b"\x0e")  # endchar
    private = cff_number(0) + b"\x14"  # defaultWidthX 0, so each charstring starts with its width

    # Charset format 0: glyph i is named by standard string i (space, exclam, ...), which is enough here.
    charset = b"\0" + b"".join(struct.pack(">H", sid) for sid in range(1, len(widths)))

    def top(charset_offset, charstrings_offset, private_offset):
        number = lambda v: b"\x1d" + struct.pack(">i", v)  # noqa: E731 - a fixed-size number
        return (number(charset_offset) + b"\x0f" + number(charstrings_offset) + b"\x11" + number(len(private))
                + number(private_offset) + b"\x12")

    header = bytes([1, 0, 4, 4])
    name = cff_index([b"PdfLibTestCFF-Regular"])
    strings = cff_index([])
    subrs = cff_index([])
    top_size = len(cff_index([top(0, 0, 0)]))
    charstrings_offset = len(header) + len(name) + top_size + len(strings) + len(subrs)
    charstrings_index = cff_index(charstrings)
    charset_offset = charstrings_offset + len(charstrings_index)
    private_offset = charset_offset + len(charset)
    return (header + name + cff_index([top(charset_offset, charstrings_offset, private_offset)]) + strings + subrs
            + charstrings_index + charset + private)


def cid_cff_table(widths):
    """A CID-keyed CFF font of the same boxes, drawn by subroutines. The CID of glyph g is 2 g + 10.
    Glyphs with an even number use Font DICT 0, whose local subroutine 0 draws a box 1400 high. The
    others use Font DICT 1: hints, a mask, and global subroutine 1, which calls local subroutine 1.
    Subroutine 0 of the global ones and of Font DICT 1 is never called."""
    n = cff_number
    call, call_global, ret = n(-107) + b"\x0a", n(1 - 107) + b"\x1d", b"\x0b"
    nominal = 600
    charstrings = []
    for g, w in enumerate(widths):
        cs = n(w - nominal)
        if w == 569:
            pass
        elif g % 2 == 0:
            cs += n(50) + n(0) + b"\x15" + n(w - 100) + call  # rmoveto, then the subroutine
        else:
            cs += n(0) + n(20) + b"\x12" + n(50) + n(20) + b"\x13\xc0"  # hstemhm, (vstem) hintmask
            cs += n(50) + n(0) + b"\x15" + n(w - 100) + call_global
        charstrings.append(cs + b"\x0e")
    box = n(1400) + b"\x06"  # hlineto: across, up; closing the path draws the third side
    unused = n(1) + n(2) + b"\x05" + ret
    global_subrs = cff_index([unused, n(1 - 107) + b"\x0a" + ret])
    locals_of = [cff_index([box + ret]), cff_index([unused, box + ret])]
    private = n(0) + b"\x14" + n(nominal) + b"\x15"  # defaultWidthX, nominalWidthX

    number = lambda v: b"\x1d" + struct.pack(">i", v)  # noqa: E731 - a fixed-size number
    count = len(widths)
    charset = b"\0" + b"".join(struct.pack(">H", 2 * g + 10) for g in range(1, count))
    select = b"\0" + bytes(g % 2 for g in range(count))
    charstrings = cff_index(charstrings)
    privates = [private + number(len(private) + 6) + b"\x13" + subrs for subrs in locals_of]

    def parts(charset_at, select_at, charstrings_at, fonts_at, privates_at):
        top = (number(391) + number(392) + number(0) + b"\x0c\x1e" + number(2 * count + 10) + b"\x0c\x22"
               + number(charset_at) + b"\x0f" + number(select_at) + b"\x0c\x25"
               + number(charstrings_at) + b"\x11" + number(fonts_at) + b"\x0c\x24")
        front = (bytes([1, 0, 4, 4]) + cff_index([b"PdfLibTestCID-Regular"]) + cff_index([top])
                 + cff_index([b"Adobe", b"Identity"]) + global_subrs)
        fonts = cff_index([number(len(private) + 6) + number(at) + b"\x12"
                           for at in (privates_at, privates_at + len(privates[0]))])
        return [front, charset, select, charstrings, fonts, *privates]

    sizes = [len(part) for part in parts(0, 0, 0, 0, 0)]
    return b"".join(parts(*(sum(sizes[:i]) for i in range(1, 6))))


def cff_font(cid_keyed=False, fs_type=0):
    """An OpenType font with CFF outlines: a box glyph for each character of FONT_TEXT."""
    units = 1000
    chars = sorted(set(FONT_TEXT))
    widths = [500]  # .notdef
    mapping = {}
    for i, char in enumerate(chars):
        mapping[ord(char)] = len(widths)
        widths.append(569 if char == " " else 600 + 23 * i)
    count = len(widths)
    tables = {
        b"head": struct.pack(">IIIIHHqqhhhhHHhhh", 0x00010000, 0x00010000, 0, 0x5F0F3CF5, 0x0003, units,
                             0, 0, 0, -200, 1500, 1400, 0, 8, 2, 0, 0),
        b"hhea": struct.pack(">IhhhHhhhhhhhhhhhH", 0x00010000, 800, -200, 0, max(widths), 0, -200, 1500,
                             1400, 1, 0, 0, 0, 0, 0, 0, count),
        b"maxp": struct.pack(">IH", 0x00005000, count),
        b"OS/2": struct.pack(">HhHHH", 4, 600, 400, 5, fs_type) + bytes(58)
                 + struct.pack(">hhhHH", 800, -200, 0, 1400, 200) + bytes(8)
                 + struct.pack(">hhHHH", 500, 700, 0, 32, 0),
        b"hmtx": b"".join(struct.pack(">Hh", w, 50) for w in widths),
        b"cmap": ttf_cmap(mapping),
        b"post": struct.pack(">IihhIIIII", 0x00030000, 0, -100, 50, 0, 0, 0, 0, 0),
        b"CFF ": cid_cff_table(widths) if cid_keyed else cff_table(widths),
    }
    ps_name = f"PdfLibTest{'CID' if cid_keyed else 'CFF'}-Regular".encode("utf-16-be")
    tables[b"name"] = struct.pack(">HHH", 0, 1, 18) + struct.pack(">HHHHHH", 3, 1, 0x409, 6, len(ps_name), 0) + ps_name
    return sfnt(tables, 0x4F54544F)


def collection(fonts):
    """A font collection (OpenType, TTC header version 1.0) of whole fonts, one after another."""
    header = 12 + 4 * len(fonts)
    out = bytearray(struct.pack(">4sII", b"ttcf", 0x00010000, len(fonts)))
    body = bytearray()
    starts = []
    for font in fonts:
        start = header + len(body)
        starts.append(start)
        font = bytearray(font)
        count = struct.unpack_from(">H", font, 4)[0]
        for i in range(count):  # table offsets count from the start of the collection
            entry = 12 + 16 * i + 8
            struct.pack_into(">I", font, entry, struct.unpack_from(">I", font, entry)[0] + start)
        body += font + b"\0" * (-len(font) % 4)
    out += b"".join(struct.pack(">I", s) for s in starts)
    return bytes(out + body)


# -- OpenType layout tables (GSUB, GPOS) and a legacy kern table, for shaping tests.

def u16s(*values):
    return b"".join(struct.pack(">H", v & 0xFFFF) for v in values)


def with_offsets(head, children):
    """``head`` followed by a 16-bit offset to each child (from the start of
    ``head``), then the children."""
    offset = len(head) + 2 * len(children)
    out, body = bytearray(head), bytearray()
    for child in children:
        out += u16s(offset + len(body))
        body += child
    return bytes(out + body)


def coverage1(glyphs):
    return u16s(1, len(glyphs), *glyphs)


def coverage2(ranges):  # (start, end, start coverage index)
    return u16s(2, len(ranges)) + b"".join(u16s(*r) for r in ranges)


def classdef1(start, classes):
    return u16s(1, start, len(classes), *classes)


def classdef2(ranges):  # (start, end, class)
    return u16s(2, len(ranges)) + b"".join(u16s(*r) for r in ranges)


def lookup(kind, subtables, flag=0):
    return with_offsets(u16s(kind, flag, len(subtables)), subtables)


def extension(kind, subtable):
    return u16s(1, kind) + struct.pack(">I", 8) + subtable


def layout_table(scripts, features, lookups):
    """scripts: (tag, [feature index]) with a default LangSys each; features:
    (tag, [lookup index])."""
    script_records, script_tables = bytearray(), bytearray()
    for tag, indexes in scripts:
        lang_sys = u16s(0, 0xFFFF, len(indexes), *indexes)
        script = u16s(4, 0) + lang_sys  # the default LangSys right after the Script table
        script_records += tag + u16s(2 + 6 * len(scripts) + len(script_tables))
        script_tables += script
    script_list = u16s(len(scripts)) + bytes(script_records) + bytes(script_tables)
    feature_records, feature_tables = bytearray(), bytearray()
    for tag, indexes in features:
        feature_records += tag + u16s(2 + 6 * len(features) + len(feature_tables))
        feature_tables += u16s(0, len(indexes), *indexes)
    feature_list = u16s(len(features)) + bytes(feature_records) + bytes(feature_tables)
    lookup_list = with_offsets(u16s(len(lookups)), lookups)
    return u16s(1, 0, 10, 10 + len(script_list), 10 + len(script_list) + len(feature_list)) + script_list \
        + feature_list + lookup_list


SHAPING_GLYPHS = [  # name, character, advance (1000 units per em)
    (".notdef", None, 500), ("space", " ", 250), ("period", ".", 250), ("A", "A", 600), ("T", "T", 560),
    ("V", "V", 600), ("W", "W", 800), ("a", "a", 500), ("e", "e", 480), ("f", "f", 300), ("i", "i", 260),
    ("l", "l", 260), ("o", "o", 520), ("y", "y", 500), ("f_i", None, 540), ("f_l", None, 540),
    ("f_f_i", None, 820), ("e.alt", None, 470),
]


def basic_tables(widths, mapping, empty):
    """The tables of a TrueType font of boxes, but for its name and layout; the glyphs ``empty`` have no outline."""
    glyf, loca = b"", []
    for i, w in enumerate(widths):
        loca.append(len(glyf))
        if i not in empty:
            box = ttf_box(w, 700)
            glyf += box + b"\0" * (-len(box) % 4)
    loca.append(len(glyf))
    count = len(widths)
    return {
        b"head": struct.pack(">IIIIHHqqhhhhHHhhh", 0x00010000, 0x00010000, 0, 0x5F0F3CF5, 0x0003, 1000,
                             0, 0, 0, -200, 900, 800, 0, 8, 2, 1, 0),
        b"hhea": struct.pack(">IhhhHhhhhhhhhhhhH", 0x00010000, 800, -200, 0, max(widths), 0, -200, 900,
                             800, 1, 0, 0, 0, 0, 0, 0, count),
        b"maxp": struct.pack(">IHHHHHHHHHHHHHH", 0x00010000, count, 4, 1, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0),
        b"OS/2": struct.pack(">HhHHH", 4, 500, 400, 5, 0) + bytes(58)
                 + struct.pack(">hhhHH", 800, -200, 0, 900, 200) + bytes(8)
                 + struct.pack(">hhHHH", 500, 700, 0, 32, 0),
        b"hmtx": b"".join(struct.pack(">Hh", w, 50) for w in widths),
        b"loca": b"".join(struct.pack(">I", offset) for offset in loca),
        b"glyf": glyf,
        b"cmap": ttf_cmap(mapping),
        b"post": struct.pack(">IihhIIIII", 0x00030000, 0, -100, 50, 0, 0, 0, 0, 0),
    }


def shaping_font(layout):
    """A TrueType font for shaping: with ``layout``, a GSUB (the ligatures fi, fl
    and ffi; e as e.alt) and a GPOS that kerns; without, a legacy kern table."""
    g = {name: i for i, (name, _, _) in enumerate(SHAPING_GLYPHS)}
    widths = [w for _, _, w in SHAPING_GLYPHS]
    mapping = {ord(c): i for i, (_, c, _) in enumerate(SHAPING_GLYPHS) if c}
    tables = basic_tables(widths, mapping, {g["space"]})
    if layout:
        # Ligatures, longest first: f f i, then f i and f l.
        ligature = lambda glyph, *components: u16s(glyph, len(components) + 1, *components)  # noqa: E731
        ligature_set = with_offsets(u16s(3), [ligature(g["f_f_i"], g["f"], g["i"]),
                                              ligature(g["f_i"], g["i"]), ligature(g["f_l"], g["l"])])
        ligatures = u16s(1, 8, 1, 8 + len(coverage1([g["f"]]))) + coverage1([g["f"]]) + ligature_set
        single = u16s(2, 8, 1, g["e.alt"]) + coverage2([(g["e"], g["e"], 0)])  # format 2: e -> e.alt
        unused = u16s(1, 6, (g["o"] - g["a"]) & 0xFFFF) + coverage1([g["a"]])  # format 1: a -> o, in salt
        tables[b"GSUB"] = layout_table(
            [(b"DFLT", [0]), (b"latn", [0, 1])],
            [(b"liga", [0, 1]), (b"salt", [2])],
            [lookup(4, [ligatures]), lookup(7, [extension(1, single)]), lookup(1, [unused])])

        # Kerning: format 1 pairs for A and T, then format 2 classes (through an extension).
        pairs = {g["A"]: [(g["V"], -160), (g["W"], -120), (g["y"], -100)], g["T"]: [(g["a"], -140)]}
        pair_sets = [u16s(len(records), *[v for r in records for v in r]) for _, records in sorted(pairs.items())]
        cover = coverage1(sorted(pairs))
        head_size = 10 + 2 * len(pair_sets)
        offsets, body = [], bytearray()
        for pair_set in pair_sets:
            offsets.append(head_size + len(cover) + len(body))
            body += pair_set
        format1 = u16s(1, head_size, 0x0004, 0, len(pair_sets), *offsets) + cover + bytes(body)
        cover2 = coverage2([(g["T"], g["W"], 0)])  # T, V, W
        class1 = classdef1(g["T"], [1, 2, 2])
        class2 = classdef2([(g["A"], g["A"], 2), (g["e"], g["e"], 1), (g["o"], g["o"], 1),
                            (g["e.alt"], g["e.alt"], 1)])
        matrix = [[0, 0, 0], [0, -180, -60], [0, -100, -150]]  # rows: class 1; columns: class 2
        records = b"".join(u16s(0, v) for row in matrix for v in row)  # XPlacement 0, then XAdvance
        head_size = 16
        format2 = u16s(2, head_size + len(records), 0x0005, 0, head_size + len(records) + len(cover2),
                       head_size + len(records) + len(cover2) + len(class1), 3, 3) + records + cover2 + class1 + class2
        tables[b"GPOS"] = layout_table(
            [(b"DFLT", [0, 1])],
            [(b"kern", [0, 1]), (b"cpsp", [2])],
            [lookup(2, [format1]), lookup(9, [extension(2, format2)]),
             lookup(1, [u16s(1, 8, 0x0004, 500) + coverage1([g["A"]])])])  # cpsp: not applied
        name = "PdfLibShaping-Regular"
    else:
        pairs = sorted([(g["A"], g["V"], -100), (g["V"], g["A"], -100), (g["T"], g["o"], -90)])
        kern = u16s(0, 14 + 6 * len(pairs), 0x0001, len(pairs), 0, 0, 0) + b"".join(u16s(*p) for p in pairs)
        cross = u16s(0, 6 + 8 + 6, 0x0005, 1, 0, 0, 0) + u16s(g["A"], g["V"], 400)  # cross-stream: not applied
        tables[b"kern"] = u16s(0, 2) + kern + cross
        name = "PdfLibKern-Regular"
    ps_name = name.encode("utf-16-be")
    tables[b"name"] = u16s(0, 1, 18) + u16s(3, 1, 0x409, 6, len(ps_name), 0) + ps_name
    return sfnt(tables, 0x00010000)


# -- A font for complex text: every GSUB and GPOS lookup type, with lookup flags and a GDEF table.

COMPLEX_GLYPHS = [  # name, character, advance
    (".notdef", None, 500), ("space", 0x20, 250), ("parenleft", 0x28, 300), ("parenright", 0x29, 310),
    ("period", 0x2E, 240), ("one", 0x31, 510), ("two", 0x32, 520), ("a", 0x61, 480), ("e", 0x65, 470),
    ("aacute", 0xE1, 480), ("alef", 0x627, 250), ("beh", 0x628, 800), ("lam", 0x644, 560), ("meem", 0x645, 600),
    ("heh", 0x647, 570), ("tatweel", 0x640, 200), ("reh", 0x631, 400), ("hebrewalef", 0x5D0, 610),
    ("hebrewbet", 0x5D1, 580), ("dagesh", 0x5BC, 90), ("qamats", 0x5B8, 0), ("fatha", 0x64E, 0),
    ("kasra", 0x650, 0), ("shadda", 0x651, 120), ("acutecomb", 0x301, 0), ("dotbelowcomb", 0x323, 0),
    # Forms and parts, which no character maps to
    ("beh.init", None, 350), ("beh.medi", None, 360), ("beh.fina", None, 790), ("lam.init", None, 300),
    ("lam.medi", None, 310), ("lam.fina", None, 550), ("meem.init", None, 420), ("meem.medi", None, 430),
    ("meem.fina", None, 590), ("heh.init", None, 440), ("heh.medi", None, 450), ("heh.fina", None, 480),
    ("alef.fina", None, 260), ("reh.fina", None, 410), ("lam_alef", None, 540), ("lam_alef.fina", None, 530),
    ("dotbelow", None, 0), ("shadda_fatha", None, 0), ("a.alt", None, 490), ("e.alt", None, 475),
    ("meem.wide", None, 700), ("reh.end", None, 405), ("one.alt", None, 515),
]


def substitution_makers(g):
    """Functions that make substitution subtables from the names of glyphs, numbered by ``g``."""
    def subtable(kind, coverage, *values, tail=b""):
        """kind, offset to the coverage (put last), values, tail"""
        head = u16s(kind, 4 + 2 * len(values) + len(tail), *values) + tail
        return head + coverage

    def single(pairs):  # format 2
        pairs = sorted((g[a], g[b]) for a, b in pairs)
        return subtable(2, coverage1([a for a, _ in pairs]), len(pairs), *[b for _, b in pairs])

    def sequences(items):  # multiple and alternate substitution
        items = sorted((g[a], [g[b] for b in bs]) for a, bs in items)
        body, offsets = b"", []
        for _, bs in items:
            offsets.append(6 + 2 * len(items) + len(body))
            body += u16s(len(bs), *bs)
        return subtable(1, coverage1([a for a, _ in items]), len(items), *offsets, tail=body)

    def ligatures(items):
        first = {}
        for new, *parts in items:
            first.setdefault(g[parts[0]], []).append(u16s(g[new], len(parts), *[g[p] for p in parts[1:]]))
        body, offsets = b"", []
        for glyph in sorted(first):
            offsets.append(6 + 2 * len(first) + len(body))
            body += with_offsets(u16s(len(first[glyph])), first[glyph])
        return subtable(1, coverage1(sorted(first)), len(first), *offsets, tail=body)

    return subtable, single, sequences, ligatures


def complex_font():
    g = {name: i for i, (name, _, _) in enumerate(COMPLEX_GLYPHS)}
    widths = [w for _, _, w in COMPLEX_GLYPHS]
    marks = ["dagesh", "qamats", "fatha", "kasra", "shadda", "acutecomb", "dotbelowcomb", "dotbelow", "shadda_fatha"]
    ids = lambda names: sorted(g[n] for n in names.split())  # noqa: E731

    subtable, single, sequences, ligatures = substitution_makers(g)

    def chain3(before, inside, after, actions):  # coverages by name
        lists = [[coverage1(ids(c)) for c in part] for part in (before, inside, after)]
        size = 2 + sum(2 + 2 * len(part) for part in lists) + 2 + 4 * len(actions)
        head, body = u16s(3), b""
        for part in lists:
            head += u16s(len(part))
            for cover in part:
                head += u16s(size + len(body))
                body += cover
        return head + u16s(len(actions)) + b"".join(u16s(*a) for a in actions) + body

    def rule_sets(form, coverage, sets, classes=()):
        """A context (one class table) or chained context (three) of format 1 or 2; sets are lists of rules."""
        head_size = 4 + 2 * len(classes) + 2 + 2 * len(sets)
        body, class_offsets, set_offsets = b"", [], []
        for table in classes:
            class_offsets.append(head_size + len(body))
            body += table
        for rules in sets:
            set_offsets.append(head_size + len(body) if rules else 0)
            if rules:
                body += with_offsets(u16s(len(rules)), rules)
        return u16s(form, head_size + len(body), *class_offsets, len(sets), *set_offsets) + body + coverage

    def reverse(coverage, after, new):
        ahead = coverage1(ids(after))
        head_size = 10 + 2 + 2 * len(new)
        return u16s(1, head_size, 0, 1, head_size + len(coverage), len(new), *new) + coverage + ahead

    forms = [("beh", "init medi fina"), ("lam", "init medi fina"), ("meem", "init medi fina"),
             ("heh", "init medi fina"), ("alef", "fina"), ("reh", "fina")]
    form = lambda tag: single([(n, f"{n}.{tag}") for n, tags in forms if tag in tags.split()])  # noqa: E731
    gsub = layout_table(
        [(b"DFLT", [0, 9]), (b"arab", [0, 1, 2, 3, 4, 5, 6]), (b"latn", [7, 8])],
        [(b"ccmp", [0]), (b"init", [1]), (b"medi", [2]), (b"fina", [3]), (b"rlig", [4, 5]), (b"calt", [6, 8, 9]),
         (b"salt", [11]), (b"ccmp", [12]), (b"calt", [13]), (b"calt", [14])],
        [
            lookup(6, [chain3([], ["beh"], [], [(0, 7)])]),  # beh in two parts, through a chained context
            lookup(1, [form("init")]), lookup(1, [form("medi")]), lookup(7, [extension(1, form("fina"))]),
            lookup(4, [ligatures([("lam_alef", "lam.init", "alef.fina"), ("lam_alef.fina", "lam.medi", "alef.fina")])],
                   0x0008),  # over marks
            lookup(4, [ligatures([("shadda_fatha", "shadda", "fatha")])]),
            # A context of glyphs (format 1): meem.init before heh.medi is wide
            lookup(5, [rule_sets(1, coverage1(ids("meem.init")), [[u16s(2, 1, g["heh.medi"], 0, 10)]])], 0x0008),
            lookup(2, [sequences([("beh", ["beh", "dotbelow"])])]),
            # A chained context of classes (format 2): the last reh.fina after a meem or lam
            lookup(6, [rule_sets(2, coverage1(ids("reh.fina")), [[], [u16s(1, 1, 1, 0, 1, 0, 11)]],
                                 [classdef2([(g["lam.init"], g["meem.medi"], 1)]), classdef1(g["reh.fina"], [1]),
                                  classdef1(0, [0])])], 0x0008),
            lookup(8, [reverse(coverage1(ids("alef")), "alef.fina reh", [g["alef.fina"]])]),
            lookup(1, [single([("meem.init", "meem.wide")])]),
            lookup(3, [sequences([("reh.fina", ["reh.end", "reh.fina"])])]),
            lookup(1, [single([("a", "a.alt")])]),
            # A chained context of glyphs (format 1): e between a and one or two
            lookup(6, [rule_sets(1, coverage1(ids("e")), [[u16s(1, g["a.alt"], 1, 1, g["one"], 1, 0, 15),
                                                          u16s(1, g["a.alt"], 1, 1, g["two"], 1, 0, 15)]])], 0x0008),
            # A context of coverages (format 3), which replaces one glyph by none
            lookup(5, [u16s(3, 2, 1, 14, 20, 1, 16) + coverage1(ids("period")) + coverage1(ids("period"))]),
            lookup(1, [single([("e", "e.alt")])]),
            lookup(2, [sequences([("period", [])])]),
        ])

    anchor = lambda x, y: u16s(1, x, y)  # noqa: E731

    def mark_array(items):  # (glyph, class, x, y)
        items = sorted((g[n], c, x, y) for n, c, x, y in items)
        size = 2 + 4 * len(items)
        return coverage1([i[0] for i in items]), u16s(len(items)) + b"".join(
            u16s(c, size + 6 * k) for k, (_, c, _, _) in enumerate(items)) + b"".join(
            anchor(x, y) for _, _, x, y in items)

    def anchors(rows):  # a matrix of anchors, some None
        size = 2 + 2 * sum(len(row) for row in rows)
        head, body = u16s(len(rows)), b""
        for row in rows:
            for place in row:
                head += u16s(size + len(body) if place else 0)
                body += anchor(*place) if place else b""
        return head + body

    def attach(mark_items, bases, classes, ligature=False):
        """bases: name -> its row of anchors, or for a ligature a row for each component"""
        cover, array = mark_array(mark_items)
        names = sorted(bases, key=lambda n: g[n])
        base_cover = coverage1([g[n] for n in names])
        if ligature:
            base = with_offsets(u16s(len(names)), [anchors(bases[n]) for n in names])
        else:
            base = anchors([bases[n] for n in names])
        parts, offsets, at = [cover, base_cover, array, base], [], 12
        for part in parts:
            offsets.append(at)
            at += len(part)
        return u16s(1, offsets[0], offsets[1], classes, offsets[2], offsets[3]) + b"".join(parts)

    letters = [n for n in g if n.split(".")[0] in ("alef", "beh", "lam", "meem", "heh", "reh", "tatweel")]
    arabic_marks = [("fatha", 0, 40, 500), ("shadda", 0, 60, 510), ("shadda_fatha", 0, 70, 505), ("kasra", 1, 45, -60),
                    ("dotbelow", 1, 30, -50)]
    to_base = attach(arabic_marks, {n: [(widths[g[n]] // 2, 600 + g[n]), (widths[g[n]] // 2 - 7, -g[n])]
                                    for n in letters}, 2)
    to_ligature = attach(arabic_marks, {"lam_alef": [[(400, 700), (390, -20)], [(130, 720), None]],
                                        "lam_alef.fina": [[(405, 705), (395, -25)], [(135, 725), (125, -30)]]}, 2, True)
    to_mark = attach([("fatha", 0, 40, 500), ("kasra", 1, 45, -60)],
                     {"shadda": [(65, 740), None], "dotbelow": [None, (33, -150)]}, 2)
    others = attach([("dagesh", 0, 45, 300), ("qamats", 1, 80, -10), ("acutecomb", 2, 100, 520),
                     ("dotbelowcomb", 1, 90, -15)],
                    {"hebrewalef": [None, (300, 0), None], "hebrewbet": [(280, 310), (290, 0), None],
                     "e": [None, (230, 0), (240, 530)], "e.alt": [None, (235, 0), (245, 535)],
                     "a.alt": [None, (236, 0), (246, 536)]}, 3)
    stacked = attach([("acutecomb", 0, 100, 520)], {"acutecomb": [(110, 760)]}, 1)

    cursive_rows = [("meem.wide", None, (0, 40)), ("heh.medi", (450, 0), (0, 30)), ("heh.fina", (480, 0), None),
                    ("reh.end", (405, 0), None)]
    cursive_rows.sort(key=lambda row: g[row[0]])
    size, body, records = 6 + 4 * len(cursive_rows), b"", b""
    for _, entry, leave in cursive_rows:
        for place in (entry, leave):
            records += u16s(size + len(body) if place else 0)
            body += anchor(*place) if place else b""
    cursive = u16s(1, size + len(body), len(cursive_rows)) + records + body \
        + coverage1([g[row[0]] for row in cursive_rows])

    # Pairs, format 1, with a value for both glyphs: reh then beh.init or meem (right to left: moved and narrower)
    pair_set = u16s(2, g["meem"], -30, -30, 5, g["beh.init"], -55, -55, 0)
    pairs = u16s(1, 12 + len(pair_set), 0x0005, 0x0004, 1, 12) + pair_set + coverage1(ids("reh"))
    latin_pairs = u16s(1, 12 + 6, 0x0004, 0, 1, 12) + u16s(1, g["e"], -45) + coverage1(ids("e"))
    gpos = layout_table(
        [(b"DFLT", [5]), (b"arab", [0, 1, 2, 3, 4]), (b"hebr", [5]), (b"latn", [5, 6, 7])],
        [(b"curs", [0]), (b"mark", [1, 2]), (b"mkmk", [3]), (b"kern", [4]), (b"dist", [5, 7]), (b"mark", [8]),
         (b"mkmk", [9]), (b"kern", [10])],
        [
            lookup(3, [cursive], 0x0009),  # right to left, over marks
            lookup(4, [to_base]), lookup(5, [to_ligature]), lookup(6, [to_mark], 0x0100),  # marks of class 1 only
            lookup(2, [pairs], 0x0008),
            lookup(8, [chain3(["meem.fina meem"], ["space"], [], [(0, 6)])], 0x0008),  # a narrower space after meem
            lookup(1, [u16s(1, 8, 0x0004, -70) + coverage1(ids("space"))]),
            lookup(1, [u16s(2, 12, 0x0002, 2, -25, -35) + coverage1(ids("heh reh"))]),  # lowers two letters
            lookup(4, [others]), lookup(6, [stacked]), lookup(9, [extension(2, latin_pairs)]),
        ])
    glyph_classes = classdef2([(g[n], g[n], 3 if n in marks else 2 if "_" in n else 1)
                               for n in sorted(g, key=g.get) if n != ".notdef"])
    attachment = classdef2(sorted((g[n], g[n], 1) for n in ("fatha", "kasra", "shadda", "dotbelow")))
    gdef = u16s(1, 0, 12, 0, 0, 12 + len(glyph_classes)) + glyph_classes + attachment
    font = basic_tables(widths, {c: i for i, (_, c, _) in enumerate(COMPLEX_GLYPHS) if c}, {g["space"]})
    font.update({b"GSUB": gsub, b"GPOS": gpos, b"GDEF": gdef})
    ps_name = "PdfLibComplex-Regular".encode("utf-16-be")
    font[b"name"] = u16s(0, 1, 18) + u16s(3, 1, 0x409, 6, len(ps_name), 0) + ps_name
    return sfnt(font, 0x00010000)


# -- A font for the scripts written in syllables: a few letters of each, with the forms its features make.
# Letters are named by the last two digits of their code after their script: d30 is Devanagari ra.

SYLLABLE_CHARACTERS = {
    "d": (0x900, "02 15 24 28 30 37 3C 3F 3E 40 41 47 4B 4D"), "b": (0x980, "15 2C 2F 30 3F 47 3E 41 4D 57 01"),
    "k": (0xC80, "15 24 30 3F 41 46 56 4D"), "m": (0xD00, "15 2F 30 32 35 3E 40 46 47 4D 02"),
    "t": (0xC00, "15 24 30 3F 41 46 56 4D"), "s": (0xD80, "1A 3B 49 4A 4F 52 59 02"),
    "h": (0x1700, "80 8F 98 9A 9F B6 B7 BB BE C1 C4 C9 C6 D2"),
    "y": (0x1000, "00 04 10 2D 2F 31 32 2C 36 37 38 39 3A 3B 3C 3D 3E"), "i": (0xE00, "01 19 32 34 40 48 49 4D"),
}
SYLLABLE_MARKS = ("d02 d3C d41 d47 d4D b01 b41 b4D k3F k56 k4D m4D t3F t46 t56 t4D s4A s52 hB7 hBB hC9 hC6 hD2 y2D y2F y32 "
                  "y36 y37 y39 y3A y3D y3E i34 i48 i49 i4D d.reph d.rakar b.reph b.baphala t.ta s.reph h.ta h.mo y.kinzi y.ta "
                  "d.anusvarareph").split()
SYLLABLE_FORMS = (  # script tags, then feature, ligature and its parts; "=" for a single substitution
    ("dev2", "nukt d.kanukta d15 d3C;akhn d.kssa d15 d4D d37;rphf d.reph d30 d4D;rkrf d.kra d15 d4D d30;blwf d.rakar d4D d30;"
             "half d.kahalf d15 d4D;half d.tahalf d24 d4D;half d.kssahalf d.kssa d4D;cjct d.tna d.tahalf d28;"
             "pres d.iwide = d3F;abvs d.anusvarareph d.reph d02"),
    ("deva", "nukt d.kanukta d15 d3C;akhn d.kssa d15 d4D d37;rphf d.reph d30 d4D;blwf d.rakar d30 d4D;half d.kahalf d15 d4D;"
             "half d.tahalf d24 d4D"),
    ("bng2", "rphf b.reph b30 b4D;blwf b.baphala b4D b2C;pstf b.yaphala b4D b2F;init b.einit = b47"),
    ("knda", "rphf k.reph k30 k4D;blwf k.ta k24 k4D;blwf k.ra k30 k4D"),  # the older tag only
    ("mlm2", "pref m.ra m4D m30;pstf m.ya m4D m2F;pstf m.va m4D m35;half m.chillu m32 m4D;akhn m.kka m15 m4D m15"),
    ("tel2", "rphf t.reph t30 t4D zwj;blwf t.ta t4D t24;blwf t.ra t4D t30;psts t.kai t15 t46 t56"),
    ("sinh", "rphf s.reph s3B s4A zwj;vatu s.rakar s4A zwj s3B;akhn s.kassa s1A s4A zwj s1A"),
    ("khmr", "pref h.ro hD2 h9A;blwf h.ta hD2 h8F;blwf h.mo hD2 h98;pstf h.sa hD2 h9F;abvs h.shifter hC9 hB7"),
    ("mym2", "rphf y.kinzi y04 y3A y39;blwf y.ta y39 y10;pres y.rawide = y3C;psts y.dotlow = y37"),
)


def syllables_font():
    glyphs = [(".notdef", None, 500), ("space", 0x20, 250), ("zwnj", 0x200C, 0), ("zwj", 0x200D, 0), ("circle", 0x25CC, 610)]
    for name, (block, codes) in SYLLABLE_CHARACTERS.items():
        for n, code in enumerate(codes.split()):
            mark = name + code in SYLLABLE_MARKS
            glyphs.append((name + code, block + int(code, 16), (0 if name in "dbhyi" else 150 + n) if mark else 400 + 10 * n))
    rules = [(tag, [r.split() for r in text.split(";")]) for tag, text in SYLLABLE_FORMS]
    for _, parts in rules:
        for _, new, *_ in parts:
            if new not in [name for name, _, _ in glyphs]:
                glyphs.append((new, None, 0 if new in SYLLABLE_MARKS else 300 + 5 * len(glyphs)))
    g = {name: i for i, (name, _, _) in enumerate(glyphs)}
    _, single, _, ligatures = substitution_makers(g)
    scripts, features, lookups = [], [], []
    for tag, parts in sorted(rules):
        first = len(features)
        for feature in dict.fromkeys(p[0] for p in parts):
            mine = [p[1:] for p in parts if p[0] == feature]
            if mine[0][1] == "=":
                made = lookup(1, [single([(old, new) for new, _, old in mine])])
            else:
                made = lookup(4, [ligatures(mine)])
            features.append((feature.encode(), [len(lookups)]))
            lookups.append(made)
        scripts.append((tag.encode(), list(range(first, len(features)))))
    # Marks over and under the letters: on the middle of each, and the reph at its right.
    marks = [n for n in SYLLABLE_MARKS if n[0] in "dby"]
    letters = [n for n, _, w in glyphs if n[0] in "dby" and n not in SYLLABLE_MARKS]
    low = {"d3C", "d41", "d4D", "b41", "b4D", "y2F", "y37", "y39", "y3D", "y3E", "d.rakar", "b.baphala", "y.ta"}
    anchor = lambda x, y: u16s(1, x, y)  # noqa: E731
    marks.sort(key=g.get)
    letters.sort(key=g.get)
    mark_array = u16s(len(marks))
    for k, n in enumerate(marks):
        mark_array += u16s(1 if n in low else 0, 2 + 4 * len(marks) + 6 * k)
    mark_array += b"".join(anchor(10, 0 if n in low else 700) for n in marks)
    base_array = u16s(len(letters), *[2 + 4 * len(letters) + 6 * k for k in range(2 * len(letters))])
    base_array += b"".join(anchor(glyphs[g[n]][2] // 2, y) for n in letters for y in (720, -20))
    cover_marks, cover_letters = coverage1([g[n] for n in marks]), coverage1([g[n] for n in letters])
    offsets = [12, 12 + len(cover_marks)]
    offsets += [offsets[1] + len(cover_letters), offsets[1] + len(cover_letters) + len(mark_array)]
    attach = u16s(1, offsets[0], offsets[1], 2, offsets[2], offsets[3]) + cover_marks + cover_letters + mark_array + base_array
    tags = sorted(tag.encode() for tag, _ in rules)
    gpos = layout_table([(tag, [0]) for tag in tags], [(b"abvm", [0])], [lookup(4, [attach])])
    glyph_classes = classdef2([(i, i, 3 if n in SYLLABLE_MARKS else 1) for n, i in g.items() if i])
    font = basic_tables([w for _, _, w in glyphs], {c: i for i, (_, c, _) in enumerate(glyphs) if c},
                        {g["space"], g["zwj"], g["zwnj"]})
    font.update({b"GSUB": layout_table(scripts, features, lookups), b"GPOS": gpos,
                 b"GDEF": u16s(1, 0, 12, 0, 0, 0) + glyph_classes})
    ps_name = "PdfLibSyllables-Regular".encode("utf-16-be")
    font[b"name"] = u16s(0, 1, 18) + u16s(3, 1, 0x409, 6, len(ps_name), 0) + ps_name
    return sfnt(font, 0x00010000)


# -- CCITT fax coding (ITU-T T.4 and T.6), to make CCITTFaxDecode test images.

CCITT_WHITE = """
00110101 0 000111 1 0111 2 1000 3 1011 4 1100 5 1110 6 1111 7 10011 8 10100 9 00111 10 01000 11 001000 12 000011 13
110100 14 110101 15 101010 16 101011 17 0100111 18 0001100 19 0001000 20 0010111 21 0000011 22 0000100 23 0101000 24
0101011 25 0010011 26 0100100 27 0011000 28 00000010 29 00000011 30 00011010 31 00011011 32 00010010 33 00010011 34
00010100 35 00010101 36 00010110 37 00010111 38 00101000 39 00101001 40 00101010 41 00101011 42 00101100 43
00101101 44 00000100 45 00000101 46 00001010 47 00001011 48 01010010 49 01010011 50 01010100 51 01010101 52
00100100 53 00100101 54 01011000 55 01011001 56 01011010 57 01011011 58 01001010 59 01001011 60 00110010 61
00110011 62 00110100 63 11011 64 10010 128 010111 192 0110111 256 00110110 320 00110111 384 01100100 448
01100101 512 01101000 576 01100111 640 011001100 704 011001101 768 011010010 832 011010011 896 011010100 960
011010101 1024 011010110 1088 011010111 1152 011011000 1216 011011001 1280 011011010 1344 011011011 1408
010011000 1472 010011001 1536 010011010 1600 011000 1664 010011011 1728
"""
CCITT_BLACK = """
0000110111 0 010 1 11 2 10 3 011 4 0011 5 0010 6 00011 7 000101 8 000100 9 0000100 10 0000101 11 0000111 12
00000100 13 00000111 14 000011000 15 0000010111 16 0000011000 17 0000001000 18 00001100111 19 00001101000 20
00001101100 21 00000110111 22 00000101000 23 00000010111 24 00000011000 25 000011001010 26 000011001011 27
000011001100 28 000011001101 29 000001101000 30 000001101001 31 000001101010 32 000001101011 33 000011010010 34
000011010011 35 000011010100 36 000011010101 37 000011010110 38 000011010111 39 000001101100 40 000001101101 41
000011011010 42 000011011011 43 000001010100 44 000001010101 45 000001010110 46 000001010111 47 000001100100 48
000001100101 49 000001010010 50 000001010011 51 000000100100 52 000000110111 53 000000111000 54 000000100111 55
000000101000 56 000001011000 57 000001011001 58 000000101011 59 000000101100 60 000001011010 61 000001100110 62
000001100111 63 0000001111 64 000011001000 128 000011001001 192 000001011011 256 000000110011 320
000000110100 384 000000110101 448 0000001101100 512 0000001101101 576 0000001001010 640 0000001001011 704
0000001001100 768 0000001001101 832 0000001110010 896 0000001110011 960 0000001110100 1024 0000001110101 1088
0000001110110 1152 0000001110111 1216 0000001010010 1280 0000001010011 1344 0000001010100 1408
0000001010101 1472 0000001011010 1536 0000001011011 1600 0000001100100 1664 0000001100101 1728
"""
CCITT_EXTENDED = """
00000001000 1792 00000001100 1856 00000001101 1920 000000010010 1984 000000010011 2048 000000010100 2112
000000010101 2176 000000010110 2240 000000010111 2304 000000011100 2368 000000011101 2432 000000011110 2496
000000011111 2560
"""
CCITT_EOL = "000000000001"


def ccitt_codes(text):
    words = (text + CCITT_EXTENDED).split()
    return {int(run): bits for bits, run in zip(words[::2], words[1::2])}


CCITT_RUNS = (ccitt_codes(CCITT_WHITE), ccitt_codes(CCITT_BLACK))


def ccitt_run(run, color):
    """The codes for one run: make-up codes (2560 as often as needed), then a terminating code."""
    codes = CCITT_RUNS[color]
    out = ""
    while run > 2560:
        out += codes[2560]
        run -= 2560
    if run >= 64:
        out += codes[run // 64 * 64]
        run %= 64
    return out + codes[run]


def ccitt_changes(row):
    """A row of pixels (1 black) as its changing elements: where the color changes, from white."""
    changes, color = [], 0
    for x, pixel in enumerate(row):
        if pixel != color:
            changes.append(x)
            color = pixel
    return changes


def ccitt_1d(row):
    changes = ccitt_changes(row) + [len(row)]
    out, start = "", 0
    for i, change in enumerate(changes):
        out += ccitt_run(change - start, i % 2)
        start = change
        if change == len(row):
            break
    return out


def ccitt_2d(row, reference):
    """T.4 4.2.1.3.4 / T.6: code a line against the line above (changing elements)."""
    columns = len(row)
    cur = ccitt_changes(row) + [columns, columns]
    ref = reference + [columns, columns]
    out, a0, color = "", -1, 0
    while a0 < columns:
        a1 = next(c for c in cur if c > a0)
        a2 = next((c for c in cur if c > a1), columns)
        b = next(i for i, c in enumerate(ref) if c > a0 and i % 2 == color)
        b1, b2 = ref[b], ref[b + 1] if b + 1 < len(ref) else columns
        if b2 < a1:
            out += "0001"  # pass
            a0 = b2
        elif abs(a1 - b1) <= 3:
            out += {0: "1", 1: "011", -1: "010", 2: "000011", -2: "000010", 3: "0000011", -3: "0000010"}[a1 - b1]
            a0, color = a1, color ^ 1
        else:
            out += "001" + ccitt_run(a1 - max(a0, 0), color) + ccitt_run(a2 - a1, color ^ 1)
            a0 = a2
    return out


def ccitt_encode(rows, k, end_of_line=False, byte_align=False, end_of_block=True):
    """Encode rows of pixels as CCITTFaxDecode expects with these parameters."""
    bits = ""
    reference = []
    for y, row in enumerate(rows):
        two_d = k < 0 or (k > 0 and y % k != 0)
        if k >= 0 and end_of_line:
            if byte_align:  # fill so that the EOL ends on a byte boundary
                bits += "0" * (-(len(bits) + 12) % 8)
            bits += CCITT_EOL
        elif byte_align:
            bits += "0" * (-len(bits) % 8)
        if k > 0:
            bits += "0" if two_d else "1"
        bits += ccitt_2d(row, reference) if two_d else ccitt_1d(row)
        reference = ccitt_changes(row)
    if end_of_block:
        if k < 0:
            bits += CCITT_EOL * 2  # EOFB
        else:
            bits += (CCITT_EOL + ("1" if k > 0 else "")) * 6  # RTC
    bits += "0" * (-len(bits) % 8)
    return int(bits, 2).to_bytes(len(bits) // 8, "big") if bits else b""


def fax_rows(width, height, seed):
    """Rows of pixels (1 black) with runs of every length up to past 2560, rows
    like the one above (vertical modes) and rows unlike it (pass and horizontal)."""
    state = seed
    def rand(n):  # a small LCG: the same rows on every platform  # noqa: E306
        nonlocal state
        state = (state * 1103515245 + 12345) & 0x7FFFFFFF
        return state % n
    rows = []
    for y in range(height):
        if y % 4 == 1 and rows:  # the row above, its edges moved by up to 3
            above = ccitt_changes(rows[-1])
            moved = sorted({min(width, max(0, c + rand(7) - 3)) for c in above})
            changes = [c for c in moved if c < width]
        else:
            changes, x = [], 0
            lengths = [y * 2 + i for i in range(3)] if y < 32 else []
            while x < width:
                if lengths:
                    run = lengths.pop()
                elif y % 4 == 3:
                    run = 1 + rand(3000)
                else:
                    run = 1 + rand(200 if y % 2 else 1800)
                x += run
                if x < width:
                    changes.append(x)
        row, color, start = [], 0, 0
        for change in changes + [width]:
            row += [color] * (change - start)
            start, color = change, color ^ 1
        rows.append(row)
    return rows


def all_codes_runs(width=5300):
    """Rows of runs (white, black, white) that use every terminating and make-up
    code of both colors: run i is 64 * (i % 41) + i."""
    rows = []
    for i in range(64):
        white = 64 * (i % 41) + i
        black = 64 * ((i + 20) % 41) + (63 - i)
        rows.append([white, black, width - white - black])
    return rows


def ccitt_runs_1d(rows):
    """One-dimensional coding of rows given as runs (zero-length runs included)."""
    bits = "".join(ccitt_run(run, i % 2) for runs in rows for i, run in enumerate(runs))
    bits += "0" * (-len(bits) % 8)
    return int(bits, 2).to_bytes(len(bits) // 8, "big")


def runs_to_rows(rows):
    out = []
    for runs in rows:
        row = []
        for i, run in enumerate(runs):
            row += [i % 2] * run
        out.append(row)
    return out


def pack_bits(rows, black_is_1=False):
    """Rows of pixels (1 black) as 1-bit image data, rows padded to a byte."""
    out = bytearray()
    for row in rows:
        bits = "".join(str(p if black_is_1 else 1 - p) for p in row)
        bits += "0" * (-len(bits) % 8)
        out += int(bits, 2).to_bytes(len(bits) // 8, "big")
    return bytes(out)


# The CCITT images of images.pdf: name, width, height, seed, DecodeParms, encoder options.
CCITT_IMAGES = [
    ("Im1", 2700, 24, 1, "/K -1 /Columns 2700 /Rows 24", dict(k=-1)),
    ("Im2", 300, 20, 2, "/K 0 /Columns 300 /Rows 20 /EncodedByteAlign true /BlackIs1 true",
     dict(k=0, byte_align=True)),
    ("Im3", 300, 20, 3, "/K 4 /Columns 300 /EndOfLine true", dict(k=4, end_of_line=True)),
    ("Im4", 1000, 30, 4, "/K -1 /Columns 1000 /Rows 30 /EncodedByteAlign true /EndOfBlock false",
     dict(k=-1, byte_align=True, end_of_block=False)),
    ("Im5", 500, 12, 5, "/Columns 500", dict(k=0)),
]


def images_pdf():
    """A page with one image of each kind the image extraction reads."""
    b = Builder(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
    objects = []

    def image(name, entries, data):
        objects.append((name, b"<< /Type /XObject /Subtype /Image " + entries + b" /Length %d >>\nstream\n" % len(data)
                        + data + b"\nendstream"))

    for name, width, height, seed, parms, options in CCITT_IMAGES:
        rows = fax_rows(width, height, seed)
        black_is_1 = b"/BlackIs1 true" in parms.encode()
        image(name, b"/Width %d /Height %d /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode"
              b" /DecodeParms << %s >>" % (width, height, parms.encode())
              + (b" /Decode [1 0]" if black_is_1 else b""), ccitt_encode(rows, **options))
    image("Im17", b"/Width 5300 /Height 64 /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode"
          b" /DecodeParms << /K 0 /Columns 5300 /Rows 64 >>", ccitt_runs_1d(all_codes_runs()))
    with open(os.path.join(HERE, "rgb.jpg"), "rb") as f:
        jpeg = f.read()
    image("Im6", b"/Width 16 /Height 8 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpeg)
    rgb = bytes([255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255,
                 10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120,
                 0, 0, 0, 128, 128, 128, 200, 100, 50, 1, 2, 3])
    image("Im7", b"/Width 4 /Height 3 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode",
          zlib.compress(rgb))
    image("Im8", b"/Width 10 /Height 2 /ColorSpace /DeviceGray /BitsPerComponent 1 /Decode [1 0]",
          bytes([0b10110000, 0b01000000, 0b01001111, 0b11000000]))
    image("Im9", b"/Width 5 /Height 2 /ColorSpace [/Indexed /DeviceRGB 3 <FF0000 00FF00 0000FF 808080>]"
          b" /BitsPerComponent 4", bytes([0x01, 0x23, 0x00, 0x32, 0x10, 0x30]))
    image("Im10", b"/Width 2 /Height 2 /ColorSpace /DeviceCMYK /BitsPerComponent 8",
          bytes([0, 0, 0, 0, 255, 0, 0, 0, 0, 0, 0, 255, 0, 128, 255, 64]))
    image("Im11", b"/Width 2 /Height 1 /ColorSpace /DeviceRGB /BitsPerComponent 16",
          bytes([0xFF, 0xFF, 0x80, 0x00, 0x00, 0x01, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC]))
    image("Im12", b"/Width 9 /Height 2 /ImageMask true", bytes([0b10101010, 0b10000000, 0b11110000, 0b01111111]))
    image("Im13", b"/Width 3 /Height 1 /ColorSpace /DeviceGray /BitsPerComponent 8", bytes([0, 128, 255]))
    image("Im14", b"/Width 8 /Height 8 /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /JBIG2Decode",
          b"\x00\x00\x00\x00 not real JBIG2 segments")
    objects.append(("ICC", b"<< /N 3 /Alternate /DeviceRGB /Length 0 >>\nstream\n\nendstream"))
    image("Im15", b"/Width 1 /Height 2 /ColorSpace [/ICCBased ICCREF] /BitsPerComponent 8", bytes([1, 2, 3, 4, 5, 6]))
    image("Im16", b"/Width 4 /Height 1 /ColorSpace /DeviceGray /BitsPerComponent 2 /Decode [0.25 0.75]",
          bytes([0b00011011]))
    form_content = b"q 10 0 0 10 0 0 cm /Im13 Do Q"
    objects.append(("Fm1", b"<< /Type /XObject /Subtype /Form /BBox [0 0 10 10] /Resources << /XObject"
                     b" << /Im13 IM13REF >> >> /Length %d >>\nstream\n" % len(form_content) + form_content
                     + b"\nendstream"))

    numbers = {name: 5 + i for i, (name, _) in enumerate(objects)}
    names = [name for name, _ in objects if name.startswith(("Im", "Fm")) and name != "Im13"]
    content = b"".join(b"q 20 0 0 20 %d %d cm /%s Do Q\n" % (20 + 30 * (i % 6), 700 - 40 * (i // 6), n.encode())
                       for i, n in enumerate(names))
    b.obj(1, b"<< /Type /Catalog /Pages 2 0 R >>")
    b.obj(2, b"<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 612 792] >>")
    resources = b" ".join(b"/%s %d 0 R" % (n.encode(), numbers[n]) for n in names)
    b.obj(3, b"<< /Type /Page /Parent 2 0 R /Contents 4 0 R /Resources << /XObject << %s >> >> >>" % resources)
    b.obj(4, b"<< /Length %d >>\nstream\n" % len(content) + content + b"\nendstream")
    for name, body in objects:
        body = body.replace(b"ICCREF", b"%d 0 R" % numbers["ICC"]).replace(b"IM13REF", b"%d 0 R" % numbers["Im13"])
        b.obj(numbers[name], body)
    size = 5 + len(objects)
    b.xref_table([(0, ["f"]), (1, list(range(1, size)))], b"<< /Size %d /Root 1 0 R >>" % size)
    return b.out


def sample_html():
    """An HTML document for the HTML layout tests: every feature, in a few pages."""
    import base64
    with open(os.path.join(HERE, "rgb.jpg"), "rb") as f:
        jpeg = base64.b64encode(f.read()).decode("ascii")
    rows = "".join(f"<tr><td>Row {i}</td><td align=right>{i * i}</td><td>{'x' * (i % 7)}</td></tr>\n"
                   for i in range(1, 61))
    html = f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>  The   HTML sample </title>
<style>
/* a comment */
@media print {{ p {{ color: red }} }}
@import url(ignored.css);
body {{ font-family: Georgia, serif; font-size: 11pt }}
h1, h2 {{ color: #036 }}
h2 {{ page-break-before: always; border-bottom: 1px solid }}
.note {{ background-color: #ffc; color: rgb(120, 0, 0); margin: 6pt 20pt; padding: 4pt }}
p.small, .tiny {{ font-size: 8pt; line-height: 1.5 }}
#closing {{ text-align: right; font-style: italic }}
ul li {{ color: green }}
.hidden {{ display: none }}
.mono {{ font-family: "Courier New", monospace; white-space: pre }}
td.total {{ font-weight: bold; background: #eee }}
.test-font {{ font-family: 'PdfLib Test'; font-size: 14pt }}
</style>
</head>
<body>
<h1 id="top">HTML &amp; CSS sample</h1>
<p>Text in <b>bold</b>, <i>italic</i>, <b><i>both</i></b>, <u>underlined</u>, <s>struck</s>, <mark>marked</mark>,
<code>code()</code>, <small>small</small> and <big>big</big>; H<sub>2</sub>O and E&nbsp;=&nbsp;mc<sup>2</sup>.
Links: <a href="https://example.com/a path?q=ü">outside</a>, <a href="#closing">to the end</a> and
<a href="#nowhere">to nothing</a>.
<span style="color: blue; background-color: #def">A span with color</span> and <font color="purple" size="5">a font tag</font>.
<p class="note">A note: a paragraph with a background and margins, long enough to wrap over more than one line,
so that the background is painted behind every line of it and behind its padding.</p>
<p class=small>Small print, one and a half lines apart, with a word too long for any line:
Pneumonoultramicroscopicsilicovolcanoconiosis-pneumonoultramicroscopicsilicovolcanoconiosis-pneumonoultramicroscopicsilicovolcanoconiosis-pneumonoultramicroscopicsilicovolcanoconiosis.
<p style="text-align: center">Centered text.<br>On two lines.</p>
<p align="right">Right-aligned by attribute.</p>
<div class="hidden">This text is not shown.</div>
<p hidden>Nor this.</p>
<ul>
  <li>First item
  <li>Second item, with a list in it:
    <ul><li>Nested one<li>Nested two<ul><li>Third level</ul></ul>
  <li style="list-style-type: square">Square
</ul>
<ol start=7><li>Seven<li>Eight<li value=20>Twenty<li>Twenty-one</ol>
<ol type=a><li>Alpha<li>Beta</ol>
<ol style="list-style-type: upper-roman"><li>One<li>Two<li>Three<li>Four</ol>
<dl><dt>Term</dt><dd>Its definition, indented.</dd></dl>
<blockquote>A quotation, indented on both sides. <blockquote>And a quotation in it.</blockquote></blockquote>
<pre>
preformatted   text
	with a tab, &lt;tags&gt; and   spaces
</pre>
<p class="mono">  pre by CSS  </p>
<p class="test-font">Hello, world! Привет 中文 😀 ÄZ and ? unknown</p>
<p>Images: <img src="data:image/jpeg;base64,{jpeg}" alt="RGB test image" width="32"> inline,
<img src="gray.jpg" alt="Gray test image" style="height: 24pt"> from a file,
<img src="missing.png" alt="[missing image]"> missing, <img src="../generate.py" alt="[outside]"> outside the folder,
and <img src="data:image/png;base64,not-base64!" alt="[bad data]"> bad data.</p>
<center>Centered by the center element.</center>
<hr>
<h3>Third level</h3><h4>Fourth</h4><h5>Fifth</h5><h6>Sixth</h6>
<p>Entities: &lt; &gt; &quot; &apos; &copy; &eacute;&egrave;&ccedil; &euro; &#169; &#xA9; &unknown; &amp &#0; &mdash;&hellip;
Whitespace     collapses
across lines.</p>
<h2 id="tables">Tables</h2>
<table border="1" cellpadding="4">
<caption>A table caption</caption>
<thead><tr><th>Name</th><th>Square</th><th>Marks</th></tr></thead>
<tbody>
{rows}<tr><td class="total" colspan="2">Total, spanning two columns</td><td>&mdash;</td></tr>
</tbody>
</table>
<table style="width: 50%"><tr><th>Plain<th>Header<tr><td>No border<td>Half width</table>
<p style="page-break-after: always">Before a forced page break.</p>
<h2>Last chapter</h2>
<p id="closing">The end. Back to <a href="#top">the top</a> or <a href="#tables">the tables</a>.</p>
</body>
</html>
"""
    return html.encode("utf-8")


def main():
    files = {
        "sample.html": sample_html(),
        "classic.pdf": classic()[0].out,
        "incremental.pdf": incremental(),
        "xref-stream.pdf": xref_stream(),
        "broken-xref.pdf": classic(shift=13)[0].out,
        "no-xref.pdf": no_xref(),
        "lost-catalog.pdf": lost_catalog(),
        "length-chain.pdf": length_chain(),
        "xref-stream-bomb.pdf": xref_stream_bomb(),
        "object-stream-cache.pdf": object_stream_cache(),
        "text.pdf": text_pdf(),
        "structure.pdf": structure_pdf(),
        "page-tree.pdf": page_tree_pdf(),
        "redaction/tagged.pdf": tagged_redaction_pdf(),
        "lzw.pdf": lzw_pdf(),
        "form-fields.pdf": form_fields_pdf(),
        "font.ttf": ttf_font(),
        "font-bmp.ttf": ttf_font(with_format_12=False),
        "font-restricted.ttf": ttf_font(fs_type=0x0002),
        "font-no-subset.ttf": ttf_font(fs_type=0x0100),
        "font-cyclic.ttf": ttf_font(cyclic=True),
        "font.otf": cff_font(),
        "font-cid.otf": cff_font(cid_keyed=True),
        "font-cid-no-subset.otf": cff_font(cid_keyed=True, fs_type=0x0100),
        "fonts.ttc": collection([ttf_font(), cff_font()]),
        "font-shaping.ttf": shaping_font(layout=True),
        "font-kern.ttf": shaping_font(layout=False),
        "font-complex.ttf": complex_font(),
        "font-syllables.ttf": syllables_font(),
        "images.pdf": images_pdf(),
        "lzw-zeros.bin": lzw_encode(bytes(2_000_000)),  # 2 MB from a few KB: for size limits
        **png_files(),
    }
    for name, data in files.items():
        with open(os.path.join(HERE, name), "wb") as f:
            f.write(data)
        print(f"{name}: {len(data)} bytes")


if __name__ == "__main__":
    main()
