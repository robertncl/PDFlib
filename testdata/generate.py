"""Builds the PDF files in this directory, byte by byte.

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


def main():
    files = {
        "classic.pdf": classic()[0].out,
        "incremental.pdf": incremental(),
        "xref-stream.pdf": xref_stream(),
        "broken-xref.pdf": classic(shift=13)[0].out,
        "no-xref.pdf": no_xref(),
    }
    for name, data in files.items():
        with open(os.path.join(HERE, name), "wb") as f:
            f.write(data)
        print(f"{name}: {len(data)} bytes")


if __name__ == "__main__":
    main()
