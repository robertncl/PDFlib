"""Writes report.pdf and letter.pdf, for the tests that merge and split tagged documents. Both call something by the
same names: types that stand for others, attribute classes, and IDs that the cells of a table name as their headers.
Run ``python3 make_tagged.py`` to write them again; the bytes stay the same."""

import os

HERE = os.path.dirname(os.path.abspath(__file__))


class File:
    """Objects by name: ``{name}`` in an object's text stands for a reference to it."""

    def __init__(self):
        self.objects = {}

    def add(self, name, text, data=None):
        if data is not None:
            text = f"<<{text}/Length {len(data)}>>\nstream\n{data}\nendstream"
        self.objects[name] = text

    def to_bytes(self):
        numbers = {name: number for number, name in enumerate(self.objects, 1)}
        out = bytearray(b"%PDF-1.7\n")
        offsets = []
        for name, text in self.objects.items():
            offsets.append(len(out))
            for other, number in numbers.items():
                text = text.replace("{%s}" % other, f" {number} 0 R ")
            out += f"{numbers[name]} 0 obj\n{text}\nendobj\n".encode("latin-1")
        start = len(out)
        out += b"xref\n0 %d\n0000000000 65535 f\r\n" % (len(offsets) + 1)
        for offset in offsets:
            out += b"%010d 00000 n\r\n" % offset
        out += b"trailer\n<</Size %d/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % (len(offsets) + 1, start)
        return bytes(out)

    def page(self, name, words, key, more="", resources=""):
        """A page with a line of text for each word, all marked with numbers from 0; None leaves a number out."""
        lines = [f"/Span<</MCID {i}>>BDC BT /F 12 Tf 50 {250 - 20 * i} Td ({word}) Tj ET EMC"
                 for i, word in enumerate(words) if word is not None]
        self.add(name + "c", "", "\n".join(lines) + ("\n/X Do" if resources else ""))
        self.add(name, "<</Type/Page/Parent {pages}/MediaBox[0 0 300 300]/Contents {%sc}/StructParents %d"
                       "/Resources<</Font<</F {font}>>%s>>%s>>" % (name, key, resources, more))

    def element(self, name, type, parent, kids, more=""):
        self.add(name, "<</Type/StructElem/S/%s/P {%s}/K %s%s>>" % (type, parent, kids, more))


def report():
    f = File()
    f.add("catalog", "<</Type/Catalog/Pages {pages}/StructTreeRoot {root}/MarkInfo<</Marked true/UserProperties true>>"
                     "/Lang(en)/AcroForm<</Fields[{field}]>>>>")
    f.add("pages", "<</Type/Pages/Kids[{one}{two}{three}]/Count 3>>")
    f.add("font", "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>")
    f.page("one", ["Report", "Text that goes on", "Year", "Sum", "2025"], 0, "/Annots[{link}]")
    f.page("two", ["100", "2026", "A note"], 1, "", "/XObject<</X {form}>>")
    f.page("three", ["on the last page", None, "Name:"], 2, "/Annots[{field}]")
    f.add("link", "<</Type/Annot/Subtype/Link/Rect[50 225 150 245]/Dest[{three}/Fit]/StructParent 4/Contents(Go on)>>")
    f.add("field", "<</Type/Annot/Subtype/Widget/FT/Tx/T(name)/Rect[100 205 200 225]/P {three}/StructParent 5>>")
    f.add("form", "/Type/XObject/Subtype/Form/BBox[0 0 300 300]/Resources<</Font<</F {font}>>>>/StructParents 3",
          "/Figure<</MCID 0>>BDC 50 50 40 40 re f EMC\n/Caption<</MCID 1>>BDC BT /F 9 Tf 50 40 Td (A square) Tj ET EMC")
    f.add("root", "<</Type/StructTreeRoot/K {doc}/ParentTree {parents}/ParentTreeNextKey 6/IDTree {ids}"
                  "/RoleMap<</Heading/Title1/Title1/H1/Body/P/Unknown/Other>>"
                  "/ClassMap<</intro {intro}/plain<</O/Layout/SpaceAfter 6>>/unused<</O/Layout>>>>/Namespaces[{space}]>>")
    f.add("intro", "<</O/Layout/SpaceBefore 12>>")
    f.add("space", "<</Type/Namespace/NS(http://example.com/ns)/RoleMapNS<</Heading/H1>>>>")
    f.add("parents", "<</Nums[0[{title}{text}{year}{sum}{y1}]1[{s1}{y2}{note}]2[{text}null{ask}]3[{figure}{caption}]"
                     "4{ref}5{box}]>>")
    f.add("ids", "<</Names[(h1){year}(h2){sum}(n1){note}]>>")
    f.element("doc", "Document", "root", "[{title}{text}{gap}{table}{note}{figure}{ref}{ask}]")
    f.element("title", "Heading", "doc", "0", "/Pg {one}/T(Title)/C/intro/NS {space}")
    f.element("text", "Body", "doc", "[1<</Type/MCR/Pg {three}/MCID 0>>]", "/Pg {one}/C[/plain 0/intro 1/other]/R 1")
    f.element("gap", "Unknown", "doc", "[]")
    f.element("table", "Table", "doc", "[{r1}{r2}{r3}]", "/A[<</O/Table/Summary(Sums)>> 0]")
    f.element("r1", "TR", "table", "[{year}{sum}]")
    f.element("year", "TH", "r1", "2", "/Pg {one}/ID(h1)/A<</O/Table/Scope/Column>>")
    f.element("sum", "TH", "r1", "3", "/Pg {one}/ID(h2)/A<</O/Table/Scope/Column>>")
    f.element("r2", "TR", "table", "[{y1}{s1}]")
    f.element("y1", "TD", "r2", "4", "/Pg {one}/A{a1}")
    f.element("s1", "TD", "r2", "0", "/Pg {two}/A[{a2} 0<</O/Layout/Width 50>>]")
    f.element("r3", "TR", "table", "[{y2}{s2}]")
    f.element("y2", "TD", "r3", "<</Type/MCR/MCID 1>>", "/Pg {two}/A{a1}")
    f.add("s2", "<</S/TD/P {r3}/A {a2}>>")  # an empty cell
    f.add("a1", "<</O/Table/Headers[(h1)]>>")
    f.add("a2", "<</O/Table/Headers {heads}/RowSpan 1>>")
    f.add("heads", "[(h2)(h1)]")
    f.element("note", "Note", "doc", "2", "/Pg {two}/ID(n1)/Lang(fr)")
    f.element("figure", "Figure", "doc", "[<</Type/MCR/Stm {form}/MCID 0>>{caption}]", "/Pg {two}/Alt(A square)")
    f.element("caption", "Caption", "figure", "<</Type/MCR/Stm {form}/Pg {two}/MCID 1>>")
    f.element("ref", "Link", "doc", "<</Type/OBJR/Obj {link}/Pg {one}>>", "/Ref[{note}{ask}]")
    f.element("ask", "Body", "doc", "[2{box}]", "/Pg {three}")
    f.element("box", "Form", "ask", "<</Type/OBJR/Obj {field}>>", "/Pg {three}/E(Your name)")
    return f.to_bytes()


def letter():
    f = File()
    f.add("catalog", "<</Type/Catalog/Pages {pages}/StructTreeRoot {root}/MarkInfo<</Marked true>>/Lang(de)>>")
    f.add("pages", "<</Type/Pages/Kids[{one}{two}]/Count 2>>")
    f.add("font", "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>")
    f.page("one", ["Brief", "Jahr", "2024", "In Euro"], 0)
    f.page("two", ["Ende"], 1)
    f.add("root", "<</Type/StructTreeRoot/K[{title}{table}{end}]/ParentTree {parents}/ParentTreeNextKey 2/IDTree {ids}"
                  "/RoleMap<</Heading/H2/Body/P/Unknown/P/Heading_2/H3/Caption/P>>"
                  "/ClassMap<</intro<</O/Layout/SpaceBefore 24>>/plain<</O/Layout/SpaceAfter 6>>>>>>")
    f.add("parents", "<</Kids[<</Limits[0 0]/Nums[0[{title}{head}{cell}{words}]]>><</Limits[1 1]/Nums[1[{end}]]>>]>>")
    f.add("ids", "<</Names[(h1){head}]>>")
    f.element("title", "Heading", "root", "0", "/Pg {one}/C[/intro/plain]")
    f.element("table", "Table", "root", "[{words}{row}]")
    f.element("words", "Caption", "table", "3", "/Pg {one}")  # a standard type that stands for another
    f.element("row", "TR", "table", "[{head}{cell}]", "/Pg {one}")
    f.element("head", "TH", "row", "1", "/ID(h1)")  # on the page of the row
    f.element("cell", "TD", "row", "2", "/Pg {one}/A[<</O/Table/Headers[(h1)(h9)]>>]")
    f.element("end", "Unknown", "root", "[0]", "/Pg {two}/C/intro/Lang(de-AT)")
    return f.to_bytes()


if __name__ == "__main__":
    for name, make in (("report.pdf", report), ("letter.pdf", letter)):
        data = make()
        with open(os.path.join(HERE, name), "wb") as out:
            out.write(data)
        print(f"{name}: {len(data)} bytes")
