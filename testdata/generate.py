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


def main():
    files = {
        "classic.pdf": classic()[0].out,
        "incremental.pdf": incremental(),
        "xref-stream.pdf": xref_stream(),
        "broken-xref.pdf": classic(shift=13)[0].out,
        "no-xref.pdf": no_xref(),
        "length-chain.pdf": length_chain(),
        "text.pdf": text_pdf(),
        "lzw.pdf": lzw_pdf(),
        "lzw-zeros.bin": lzw_encode(bytes(2_000_000)),  # 2 MB from a few KB: for size limits
        **png_files(),
    }
    for name, data in files.items():
        with open(os.path.join(HERE, name), "wb") as f:
            f.write(data)
        print(f"{name}: {len(data)} bytes")


if __name__ == "__main__":
    main()
