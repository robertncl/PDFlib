"""Writes hidden.pdf, for the redaction tests: each page has a secret under the area (50, 50) to (100, 100) that the
page's content does not draw itself: a pattern, a soft mask, a gradient, a clip or an annotation does. What is called
KEEP lies elsewhere. Run ``python3 make_hidden.py`` to write it again; the bytes stay the same."""

import os
import struct

HERE = os.path.dirname(os.path.abspath(__file__))
FONT = "/Font<</F 3 0 R>>"


def stream(entries, data):
    data = data.encode("latin-1") if isinstance(data, str) else data
    return b"<<%s/Length %d>>\nstream\n%s\nendstream" % (entries.encode("latin-1"), len(data), data)


class File:
    def __init__(self):
        self.objects = {3: b"<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>"}
        self.pages = []

    def add(self, body):
        number = max(self.objects) + 1
        self.objects[number] = body.encode("latin-1") if isinstance(body, str) else body
        return f"{number} 0 R"

    def page(self, content, resources, entries=""):
        contents = self.add(stream("", content))
        self.pages.append(self.add(f"<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Contents {contents}"
                                   f"/Resources<<{FONT}{resources}>>{entries}>>"))

    def form(self, content, resources="", entries="/BBox[0 0 200 200]"):
        return self.add(stream(f"/Type/XObject/Subtype/Form{entries}/Resources<<{FONT}{resources}>>", content))

    def pattern(self, content, box="0 0 200 200", step=(200, 200), entries="/PaintType 1", resources=""):
        return self.add(stream(f"/Type/Pattern/PatternType 1/TilingType 1/BBox[{box}]/XStep {step[0]}/YStep {step[1]}"
                               f"{entries}/Resources<<{FONT}{resources}>>", content))

    def to_bytes(self):
        self.objects[1] = b"<</Type/Catalog/Pages 2 0 R>>"
        self.objects[2] = f"<</Type/Pages/Kids[{' '.join(self.pages)}]/Count {len(self.pages)}>>".encode()
        out = bytearray(b"%PDF-1.7\n")
        offsets = []
        for number in sorted(self.objects):
            offsets.append(len(out))
            out += b"%d 0 obj\n%s\nendobj\n" % (number, self.objects[number])
        start = len(out)
        out += b"xref\n0 %d\n0000000000 65535 f\r\n" % (len(offsets) + 1)
        for offset in offsets:
            out += b"%010d 00000 n\r\n" % offset
        out += b"trailer\n<</Size %d/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % (len(offsets) + 1, start)
        return bytes(out)


def words(number, secret="55 70", keep="20 150", size=8, color="0 g"):
    """A secret under the area, and what is kept."""
    return (f"BT {color} /F {size} Tf {secret} Td (SECRET{number:02}) Tj ET\n"
            f"BT {color} /F {size} Tf {keep} Td (KEEP{number:02}) Tj ET\n")


def hidden_pdf():
    f = File()
    # 1: a pattern whose cell is as big as the page.
    f.page("/Pattern cs /P scn 0 0 200 200 re f", f"/Pattern<</P {f.pattern(words(1))}>>")
    # 2: one with a matrix, in a form with a matrix.
    pattern = f.pattern(words(2, "80 100", "20 300", 16), "0 0 400 400", (400, 400), "/PaintType 1/Matrix[.5 0 0 .5 5 20]")
    form = f.form("/Pattern cs /P scn 0 0 180 180 re f", f"/Pattern<</P {pattern}>>", "/BBox[0 0 180 180]/Matrix[1 0 0 1 10 0]")
    f.page("/X Do", f"/XObject<</X {form}>>")
    # 3: an uncolored pattern in the cell of another one, set again after a color, and to stroke with.
    inner = f.pattern(words(3, color=""), entries="/PaintType 2")
    outer = f.pattern("/C cs 1 0 0 /Q scn 0 0 200 200 re f 0 g 5 5 9 9 re f /C CS 0 0 1 /Q SCN 60 w 0 75 m 200 75 l S",
                      resources=f"/ColorSpace<</C[/Pattern/DeviceRGB]>>/Pattern<</Q {inner}>>")
    f.page("/Pattern cs /P scn 0 0 200 200 re f", f"/Pattern<</P {outer}>>")
    # 4: patterns in text, in an image mask and in a form that sets no color of its own. The first also paints where
    # its secret does not show, before and after it.
    patterns = "".join(f"/P{i} {f.pattern(words(4 + i))}" for i in range(3))
    mask = f.add(stream("/Type/XObject/Subtype/Image/Width 8/Height 8/ImageMask true/BitsPerComponent 1", bytes(8)))
    form = f.form("30 30 150 130 re 40 40 5 5 re f")
    f.page("/Pattern cs /P0 scn 5 5 5 5 re f BT /F 180 Tf 10 30 Td (H) Tj ET q /P1 scn 180 0 0 180 10 10 cm /M Do Q\n"
           "q /P2 scn /X Do Q BT /F 9 Tf 150 180 Td (i) Tj ET", f"/Pattern<<{patterns}>>/XObject<</M {mask}/X {form}>>")
    # 5: small cells. The first shows whole beside the area, the second does so only outside a clip, and the third is
    # under the area more often than its cells are looked at.
    keep = f.pattern("BT /F 3 Tf 0 1 Td (KEEP07) Tj ET", "0 0 14 5", (14, 5))
    clipped = f.pattern("BT /F 3 Tf 0 1 Td (SECRET07) Tj ET", "0 0 18 14", (18, 14))
    many = f.pattern("BT /F 1 Tf 0 .5 Td (SECRET08) Tj ET", "0 0 6 2", (6, 2))
    f.page("/Pattern cs /P0 scn 0 0 200 200 re f q 50 50 m 100 50 l 75 100 l h W n /P1 scn 0 0 200 200 re f Q\n"
           "/P2 scn 40 90 m 110 90 l 75 120 l h 10 170 5 1.5 re f", f"/Pattern<</P0 {keep}/P1 {clipped}/P2 {many}>>")
    # 6: soft masks: one under the area, and one that is not.
    group = "/BBox[0 0 200 200]/Group<</S/Transparency/CS/DeviceGray>>"
    under = f.form("1 g 0 0 200 200 re f " + words(9), entries=group)
    aside = f.form("1 g 0 0 40 200 re f " + words(9, "5 5", "5 15").replace("SECRET", "KEEP"), entries="/BBox[0 0 40 200]")
    f.page("q /G0 gs 1 0 0 rg 0 0 200 200 re f Q q 1 0 0 1 5 0 cm /G1 gs 0 0 1 rg 0 0 40 40 re f Q",
           f"/ExtGState<</G0<</SMask<</S/Luminosity/G {under}>>>>/G1<</SMask<</S/Luminosity/G {aside}>>>>>>")
    # 7: a font that a graphics state sets, and one that the page sets for a form.
    form = f.form("BT 55 60 Td (SECRET11) Tj ET 9 9 9 9 re f")
    f.page(f"/G gs BT 55 80 Td (SECRET10) Tj ET BT 20 150 Td (KEEP10) Tj ET /F 8 Tf /X Do",
           f"/ExtGState<</G<</Font[3 0 R 8]>>>>/XObject<</X {form}>>")
    # 8: gradients. A mesh and a table can be pictures; the others are clipped.
    ends = "/ColorSpace/DeviceRGB/Function<</FunctionType 2/N 1/Domain[0 1]/C0[1 0 0]/C1[0 0 1]>>/Extend[true true]"
    axial = f"<</ShadingType 2/Coords[0 0 200 0]{ends}>>"
    square = [(0, 20, 20), (0, 180, 20), (0, 20, 180), (1, 180, 180)]
    points = b"".join(struct.pack(">BBB", *point) + b"%-3d" % i for i, point in enumerate(square)) + b"\0\0\0SEC\0\0\0RET\0\0\012-"
    mesh = f.add(stream("/ShadingType 4/ColorSpace/DeviceRGB/BitsPerCoordinate 8/BitsPerComponent 8/BitsPerFlag 8"
                        "/Decode[0 255 0 255 0 1 0 1 0 1]", points))
    table = f.add(stream("/FunctionType 0/Domain[0 1 0 1]/Range[0 1]/Size[2 4]/BitsPerSample 8", "SECRET13"))
    steps = f.add(stream("/FunctionType 4/Domain[0 1 0 1]/Range[0 1]", "{ mul }"))
    place = "/Matrix[60 0 0 60 {} {}]/ColorSpace/DeviceGray"
    f.page("q 0 0 200 90 re W n /Axial sh Q q .5 0 0 .5 0 100 cm 0 0 200 100 re W n /Mesh sh Q\n"
           "q 1 0 0 1 0 0 cm 0 0 200 200 re W n /Mesh sh /Table sh /Steps sh Q /Pattern cs /M scn 20 20 90 90 re f\n"
           "/A scn 40 110 70 9 re f",
           f"/Shading<</Axial {axial}/Mesh {mesh}/Table<</ShadingType 1{place.format(45, 45)}/Function {table}>>"
           f"/Steps<</ShadingType 1{place.format(90, 20)}/Function {steps}>>>>"
           f"/Pattern<</M<</PatternType 2/Shading {mesh}>>/A<</PatternType 2/Shading {axial}>>>>")
    # 9: outlines that a clip is made of.
    f.page("q 60.125 60 m 90 60 l 75 90.125 l h W n 1 0 0 rg 0 0 200 200 re f Q\n"
           "q 60 60.125 20 20 re 120 60 40 40 re W* n 0 0 1 rg 0 0 200 200 re f Q\n"
           "q 20 120 m 80 120.5 l 80 160 l h W 0 1 0 rg f Q", "")
    # 10: annotations that are drawn where their rectangles are not.
    rect = "/Type/Annot/Rect[150 150 160 160]"
    f.page("", "", f"/Annots[<<{rect}/Subtype/Line/L[60 60 90 90]/Contents(SECRET14)>>"
           f"<<{rect}/Subtype/Ink/InkList[[1 1 2 2][20 20 80 80]]/Contents(SECRET15)>>"
           f"<<{rect}/Subtype/Polygon/Vertices[20 45 60 45 30 30]/BS<</W 12>>/Contents(SECRET16)>>"
           f"<<{rect}/Subtype/PolyLine/Vertices[20 45 60 45 30 30]/BS<</W 9>>/Contents(KEEP16)>>]")
    return f.to_bytes()


if __name__ == "__main__":
    data = hidden_pdf()
    with open(os.path.join(HERE, "hidden.pdf"), "wb") as out:
        out.write(data)
    print(f"hidden.pdf: {len(data)} bytes")
