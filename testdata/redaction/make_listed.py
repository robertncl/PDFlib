"""Writes listed.pdf, for the redaction tests: pairs of pages. The first page of each draws a picture, and something of
the second has its name in its resources. If the first pages are redacted whole, the picture leaves the file if it is
called SECRET, as nothing else draws it, and stays if it is called KEEP. The last two pages each draw one, and name the
other's: both are redacted. Run ``python3 make_listed.py`` to write it again; the bytes stay the same."""

import os

from make_hidden import File, stream

HERE = os.path.dirname(os.path.abspath(__file__))
DRAW = "q 100 0 0 100 0 0 cm /Im Do Q"
FORM = "/Type/XObject/Subtype/Form/BBox[0 0 200 200]"
CELL = "/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 200 200]/XStep 200/YStep 200"
GLYPHS = "/Type/Font/Subtype/Type3/FontBBox[0 0 1 1]/FontMatrix[1 0 0 1 0 0]/FirstChar 65/LastChar 65/Widths[1]"


class Pairs(File):
    def __init__(self):
        super().__init__()
        self.count = 0

    def image(self, word):
        self.count += 1
        data = f"{word}{self.count:02}".ljust(16)
        return self.add(stream("/Type/XObject/Subtype/Image/Width 4/Height 4/BitsPerComponent 8"
                               "/ColorSpace/DeviceGray", data))

    def one(self, content, resources, parent="2 0 R"):
        contents = content if content.endswith(" R") else self.add(stream("", content))
        entries = f"/Resources {resources}" if resources else ""
        self.pages.append(self.add(f"<</Type/Page/Parent {parent}/MediaBox[0 0 200 200]/Contents {contents}{entries}>>"))

    def pair(self, word, second, form="", entries="", glyph=None, first=DRAW):
        """Two pages with the same resources: the picture, and a form or a font that ``second`` may use. An ``R`` in
        ``entries`` stands for the same resources."""
        shared = max(self.objects) + 1
        self.objects[shared] = b""
        image = self.image(word)
        entries = entries.replace("R", f"/Resources {shared} 0 R")
        more = ""
        if form:
            more += f"/Fm {self.add(stream(FORM + entries, form))}"
        fonts = ""
        if glyph:
            fonts = (f"/Font<</T <<{GLYPHS}{entries}/Encoding<</Differences[65/A]>>"
                     f"/CharProcs<</A {self.add(stream('', '1 0 d0 ' + glyph))}>>>>>>")
            fonts = f"/Font<</T {self.add(fonts[9:-2])}>>"
        self.objects[shared] = f"<</XObject<</Im {image}{more}>>{fonts}>>".encode()
        self.one(first, f"{shared} 0 R")
        self.one(second, f"{shared} 0 R")


def listed_pdf():
    f = Pairs()
    f.pair("SECRET", "0 0 1 1 re f")
    f.pair("KEEP", "q 5 0 0 5 0 0 cm /Im Do Q")
    f.pair("KEEP", "q 5 0 0 5 0 0 cm /#49m Do Q")  # the same name
    f.pair("SECRET", "/Im2 Do /Imx gs")  # other names
    f.pair("KEEP", "/Fm Do", form=DRAW)  # a form without resources uses the page's
    f.pair("KEEP", "/Fm Do", form=DRAW, entries="R")
    f.pair("SECRET", "/Fm Do", form="1 w", entries="R")
    f.pair("KEEP", "BT /T 9 Tf (A) Tj ET", glyph=DRAW)
    f.pair("SECRET", "BT /T 9 Tf (A) Tj ET", glyph="0 0 1 1 re f", entries="R")
    f.pair("KEEP", f.add(stream("/Filter/FlateDecode", "no such data")))  # it cannot be read
    # 11: a soft mask; the second page has it in another state, and by another name.
    mask = f.add(stream(FORM + f"/Resources<</XObject<</Im {f.image('SECRET')}>>>>", DRAW))
    f.one("/G gs 0 0 9 9 re f", f"<</ExtGState<</G<</SMask<</S/Luminosity/G {mask}>>>>>>>>")
    f.one("0 0 9 9 re f", f"<</ExtGState<</H {f.add('<</SMask %s>>' % f.add('<</S/Luminosity/G %s>>' % mask))}>>>>")
    # 12 and 13: patterns; the second page draws one of them, whose cell uses the resources of the page.
    cell = f.add(stream(CELL + f"/Resources<</XObject<</Im {f.image('SECRET')}>>>>", DRAW))
    f.one("/Pattern cs /P scn 0 0 90 90 re f", f"<</Pattern<</P {cell}>>>>")
    f.one("0 0 9 9 re f", f"<</Pattern<</P {cell}>>>>")
    shared = f"<</XObject<</Im {f.image('KEEP')}>>/Pattern<</P {f.add(stream(CELL, DRAW))}>>>>"
    f.one(DRAW, shared)
    f.one("/Pattern cs /P scn 0 0 90 90 re f", shared)
    # 14: a node of the page tree has the resources. The second page has none of its own.
    node = f.add("")
    f.one(DRAW, "", node)
    f.one("0 0 9 9 re f", "", node)
    kids = " ".join(f.pages[-2:])
    f.pages[-2:] = [node]
    f.objects[int(node.split()[0])] = (f"<</Type/Pages/Parent 2 0 R/Count 2/Kids[{kids}]"
                                       f"/Resources<</XObject<</Im {f.image('SECRET')}>>>>>>").encode()
    # 15 and 16
    shared = f.add(f"<</XObject<</Im {f.image('SECRET')}/Jm {f.image('SECRET')}>>>>")
    f.one(DRAW, shared)
    f.one(DRAW.replace("Im", "Jm"), shared)
    f.objects[1] = b""
    data = f.to_bytes()
    return data.replace(b"/Count %d>>" % len(f.pages), b"/Count %d>>" % (len(f.pages) + 1))


if __name__ == "__main__":
    data = listed_pdf()
    with open(os.path.join(HERE, "listed.pdf"), "wb") as out:
        out.write(data)
    print(f"listed.pdf: {len(data)} bytes")
