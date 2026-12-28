"""Files that would make redaction slow, or fill the memory: one big thing used in many places. And content that is
too far out for numbers, which counts as under the areas."""

import re
import struct
import zlib

import pytest

from pdflib import Editor, PdfName, PdfReader, PdfSyntaxError
from test_shared_objects import pdf, refs, stream

FORM = "/Type/XObject/Subtype/Form/BBox[0 0 200 200]"
IMAGE = "/Type/XObject/Subtype/Image/BitsPerComponent 8/ColorSpace/DeviceGray"
SECRET = "11 11 2 2 re f"  # it lies in the area
FAR = "1" + "0" * 200  # twice this is too much for a number


def flate(entries, data):
    return stream(entries + "/Filter/FlateDecode", zlib.compress(data, 9).decode("latin-1"))


def redacted(file):
    """The file with the square from (10, 10) to (20, 20) redacted on every page, and nothing painted over it."""
    editor = Editor(PdfReader(file))
    for index in range(editor.page_count):
        editor.page(index).redact(10, 10, 10, 10, fill=None)
    return PdfReader(editor.to_bytes())


def content(reader, page=0):
    return reader.decode_stream(reader.resolve(reader.pages[page]["Contents"])).decode("latin-1")


def xobjects(reader, page=0):
    return reader.resolve(reader.resolve(reader.pages[page]["Resources"]).get("XObject"))


def test_contents_that_list_a_stream_many_times():
    blanks = flate("", b" " * (1 << 20))
    assert content(redacted(pdf({5000: blanks, 5001: stream("", SECRET + " 1 w")},
                                page=f"/Contents[{'5000 0 R ' * 200}5001 0 R]"))) == "1 w\n"
    with pytest.raises(PdfSyntaxError, match="page content runs more than"):
        redacted(pdf({5000: blanks}, page=f"/Contents[{'5000 0 R ' * 300}]"))


def test_an_image_drawn_in_many_places():
    count = 3000
    draws = "".join(f"q 100 0 0 100 0.{i:04} 0 cm /Im Do Q\n" for i in range(count))
    reader = redacted(pdf({5000: stream("", draws + "q 100 0 0 100 0.0005 0 cm /Im Do Q q 1 0 0 1 90 0 cm /Im Do Q"),
                           5001: stream(IMAGE + "/Width 2/Height 2", "abcd")},
                          page="/Contents 5000 0 R/Resources<</XObject<</Im 5001 0 R/ImR2 5001 0 R>>>>"))
    names = ["ImR1", *(f"ImR{i + 3}" for i in range(count - 1))]  # ImR2 was taken
    assert re.findall(r"/(\w+) Do", content(reader)) == [*names, names[5], "Im"]
    assert set(xobjects(reader)) == {"Im", "ImR2", *names}
    assert len({xobjects(reader)[name].number for name in names}) == count


def test_an_image_that_cannot_be_blanked_is_looked_at_once():
    entries = "/Type/XObject/Subtype/Image/Width 2/Height 2/BitsPerComponent 8/ColorSpace/DeviceGray"
    data = zlib.compress(bytes(50_000_000), 9).decode("latin-1")
    draws = "".join(f"q 100 0 0 100 0.{i:03} 0 cm /Im Do Q\n" for i in range(200))
    for filters in ("/FlateDecode/DCTDecode", "/FlateDecode/FlateDecode"):
        reader = redacted(pdf({5000: stream("", draws), 5001: stream(f"{entries}/Filter[{filters}]", data)},
                              page="/Contents 5000 0 R/Resources<</XObject<</Im 5001 0 R>>>>"))
        assert "Do" not in content(reader) and not xobjects(reader)


def test_images_that_decode_to_too_much():
    # An empty JBIG2 page of 8192 by 16384 pixels: 16 MiB, but as much work as 128 MiB.
    page = struct.pack(">IBBBI", 0, 48, 0, 1, 19) + struct.pack(">IIIIBH", 8192, 16384, 0, 0, 0, 0)
    entries = "/Type/XObject/Subtype/Image/Width 8192/Height 16384/BitsPerComponent 1/ColorSpace/DeviceGray"
    objects = {5001 + i: stream(entries + "/Filter/JBIG2Decode", page.decode("latin-1")) for i in range(9)}
    resources = "/Resources<</XObject<<" + "".join(f"/Im{i} {5001 + i} 0 R" for i in range(9)) + ">>>>"
    draw = "q 100 0 0 100 0 0 cm /Im{} Do Q "
    objects[5000] = stream("", draw.format(0) + draw.format(1))
    assert len(xobjects(redacted(pdf(objects, page="/Contents 5000 0 R" + resources)))) == 9
    objects[5000] = stream("", "".join(draw.format(i) for i in range(9)))
    with pytest.raises(PdfSyntaxError, match="the images of a page decode to more than 1073741824 bytes"):
        redacted(pdf(objects, page="/Contents 5000 0 R" + resources))


def test_a_soft_mask_that_images_share():
    entries = "/Type/XObject/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray/SMask 5009 0 R"
    file = pdf({5000: stream("", "".join(f"q 100 0 0 100 0 0 cm /Im{i} Do Q " for i in range(6))),
                **{5001 + i: stream(entries, "x") for i in range(6)},
                5009: flate(IMAGE + "/Width 5000/Height 10000", bytes(50_000_000))},
               page="/Contents 5000 0 R/Resources<</XObject<<" + "".join(f"/Im{i} {5001 + i} 0 R" for i in range(6)) + ">>>>")
    with pytest.raises(PdfSyntaxError, match="page content runs more than"):
        redacted(file)


def test_text_in_many_strings():
    count = 200_000
    reader = redacted(pdf({5000: stream("", f"BT /F 1 Tf 9 12 Td [1 2{'(a)' * count}3 4] TJ ET")},
                          page="/Contents 5000 0 R/Resources<</Font<</F<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>>>"))
    # The first letter ends before the area; the numbers before and after the strings are added up.
    adjust, left = re.fullmatch(r"BT\n/F 1 Tf\n9 12 Td\n\[3 <61> -(\d+) <([61]+)> 7] TJ\nET\n", content(reader)).groups()
    removed = count - 1 - len(left) // 2
    assert left == "61" * (count - 1 - removed) and removed == 19 and int(adjust) == 556 * removed


def test_long_strings_are_work():
    # Every four bytes count as an operator, also without a font.
    assert content(redacted(pdf({5000: stream("", f"BT 99 99 Td ({'a' * 1000}) Tj ET")}, page="/Contents 5000 0 R"))) == \
        f"BT\n99 99 Td\n({'a' * 1000}) Tj\nET\n"
    with pytest.raises(PdfSyntaxError, match="more than 2000000 operators"):
        redacted(pdf({5000: stream("", f"BT 99 99 Td ({'a' * 8_000_000}) Tj ET")}, page="/Contents 5000 0 R"))


def test_property_lists_that_are_one_dictionary():
    count = 4000
    marked = "".join(f"/Span/P{i} BDC {SECRET} EMC\n" for i in range(count))
    objects = {5000: stream("", marked), 5001: "<</ActualText(secret)" + "".join(f"/K{i} 0" for i in range(count)) + ">>"}
    names = "".join(f"/P{i} 5001 0 R" for i in range(count))
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000 entries"):
        redacted(pdf(objects, page=f"/Contents 5000 0 R/Resources<</Properties<<{names}>>>>"))
    objects[5000] = stream("", marked[:marked.index("/Span/P9 ")])
    reader = redacted(pdf(objects, page=f"/Contents 5000 0 R/Resources<</Properties<<{names}>>>>"))
    lists = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["Properties"])
    assert len(lists) == count
    assert "ActualText" not in reader.resolve(lists["P8R1"]) and "ActualText" in reader.resolve(lists["P9"])


@pytest.mark.parametrize("junk", ["[" + "0 " * 20_000 + "]", "(" + "0" * 2_000_000 + ")", "/" + "N" * 2_000_000])
def test_a_form_with_a_big_dictionary(junk):
    draws = "".join(f"q 1 0 0 1 0.{i:03} 0 cm /Fm Do Q\n" for i in range(1000))
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000 entries"):
        redacted(pdf({5000: stream("", draws), 5001: stream(f"{FORM}/Resources<<>>/Junk{junk}", SECRET)},
                     page="/Contents 5000 0 R/Resources<</XObject<</Fm 5001 0 R>>>>"))


def tagged(root, objects, pages=1):
    """A file whose first page has a secret in marked content 0, and something else in 1."""
    contents = f"/P<</MCID 0>>BDC {SECRET} EMC /P<</MCID 1>>BDC 90 90 2 2 re f EMC"
    return pdf({4000: f"<</Type/StructTreeRoot{root}>>", 5000: stream("", contents),
                10: "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Contents 5000 0 R>>", **objects},
               catalog="/StructTreeRoot 4000 0 R/MarkInfo<</Marked true>>", pages=pages)


def test_items_that_do_not_say_their_page():
    count = 20_000
    elements = {10_000 + i: f"<</S/P/P 4000 0 R/Alt(alt)/K {i % 2}>>" for i in range(count)}
    reader = redacted(tagged(f"/K[{refs(10_000, 10_000 + count)}]", elements, pages=100))
    kids = [reader.resolve(kid) for kid in reader.resolve(reader.resolve(reader.catalog["StructTreeRoot"])["K"])]
    assert ["Alt" in kid for kid in kids] == [False, True] * (count // 2)


def test_attributes_that_elements_share():
    count = 3000
    elements = {10_000 + i: "<</S/P/P 4000 0 R/A 4001 0 R/K 0>>" for i in range(count)}
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000 entries"):
        redacted(tagged(f"/K[{refs(10_000, 10_000 + count)}]", {**elements, 4001: "[" + "<</O/X>>" * count + "]"}))


def test_kids_that_elements_share():
    count = 3000
    elements = {10_000 + i: "<</S/P/P 4000 0 R/K 4001 0 R>>" for i in range(count)}
    big = f"[<</S/Span/K 0/Junk[{'0 ' * 5000}]>>]"
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000 entries"):
        redacted(tagged(f"/K[{refs(10_000, 10_000 + count)}]", {**elements, 4001: big}))


def test_a_parent_tree_that_names_an_array_many_times():
    # Only the parent tree leads to the element, and thousands of times to the array it is in.
    lost = {4001: f"<</Nums[{''.join(f'{i} 4002 0 R ' for i in range(3000))}]>>", 4002: "[" + "4003 0 R " * 10_000 + "]",
            4003: "<</S/P/P 4000 0 R/Pg 10 0 R/Alt(secret)/K 0>>"}
    reader = redacted(tagged("/ParentTree 4001 0 R", lost))
    tree = reader.resolve(reader.resolve(reader.catalog["StructTreeRoot"])["ParentTree"])
    element = reader.resolve(reader.resolve(reader.resolve(tree["Nums"])[1])[0])
    assert element.get("S") == PdfName("P") and "Alt" not in element


def test_what_is_too_far_out_is_removed():
    far = f"{FAR} 0 0 {FAR} 0 0 cm "
    objects = {5001: stream(IMAGE + "/Width 2/Height 2", "abcd"), 5002: stream(FORM + "/Resources<<>>", "5 w 1 2 3 4 re f")}
    page = ("/Contents 5000 0 R/Resources<</XObject<</Im 5001 0 R/Fm 5002 0 R>>"
            "/Font<</F<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>>>")

    def left(operations):
        reader = redacted(pdf({5000: stream("", operations), **objects}, page=page))
        return content(reader).replace(FAR, "far").replace("\n", " ").strip(), reader

    moved = "far 0 0 far 0 0 cm "
    assert left(far + "/Im Do")[0] == moved.strip()  # a scale that the image has no pixels for
    assert left(far * 2 + "/Im Do")[0] == (moved * 2).strip()
    assert left(far * 2 + "1 2 3 4 re f")[0] == (moved * 2).strip()
    assert left(far * 2 + "1 2 m 3 4 l S")[0] == (moved * 2).strip()
    assert left(far * 2 + "BT /F 1 Tf (abc) Tj ET")[0] == moved * 2 + "BT /F 1 Tf [-1612] TJ ET"
    text, reader = left(far * 2 + "/Fm Do")
    assert text == moved * 2 + "/FmR1 Do"
    assert reader.decode_stream(reader.resolve(xobjects(reader)["FmR1"])) == b"5 w\n"
    # A line so wide, and letters so small that what stands in for one would be too much for a number.
    assert left(f"{FAR} w {far}90 90 1 1 re S")[0] == f"far w {moved.strip()}"
    tiny = "0." + "0" * 300 + "1"
    assert left(f"BT /F {tiny} Tf {FAR} Tc 12 12 Td (abc) Tj ET")[0].endswith("12 12 Td [0 <6263>] TJ ET")


CELL = "/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 100 100]/XStep 100/YStep 100/Resources<<>>"


@pytest.mark.parametrize("cell, data, painted, left, copy", [
    (CELL, "13 13 1 1 re f 7 w", "12 12 2 2 re f", "", None),
    (CELL, "13 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", "7 w\n"),
    (CELL, "50 13 1 1 re f 7 w", "12 12 2 2 re 50 50 5 5 re f", "/P scn 50 50 5 5 re f", None),
    (CELL, "13 13 1 1 re f 7 w", "0 0 200 200 re f", "/P scn 0 0 200 10 re 0 20 200 180 re 0 10 10 10 re 20 10 180 10 re f",
     None),  # the cell shows whole beside the area
    (CELL.replace(" 100", " 101"), "13 13 1 1 re f 7 w", "0 0 190 190 re f",
     "/PR1 scn 0 0 190 10 re 0 20 190 170 re 0 10 10 10 re 20 10 170 10 re f", "7 w\n"),
    (CELL.replace(" 100", " 1"), "0 0 1 1 re f 7 w", "12 12 2 2 re 50 50 1.5 1.5 re f", "/PR1 scn 50 50 1.5 1.5 re f", "7 w\n"),
    (CELL.replace(" 100", " .5"), "7 w", "11 11 8 8 re 50 50 .2 .2 re f", "/PR1 scn 50 50 .2 .2 re f", ""),
    (CELL.replace("/XStep 100", "/XStep 0"), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""),
    (CELL.replace("/Resources<<>>", ""), "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""),
    (CELL + "/Filter/FlateDecode", "7 w", "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f", ""),
    (CELL.replace("<<>>", "<</Pattern<</P 5001 0 R>>>>"), "/Pattern cs /P scn 0 0 90 90 re f 7 w",
     "12 12 2 2 re 50 50 5 5 re f", "/PR1 scn 50 50 5 5 re f",
     "/Pattern cs\n/PR1 scn\n0 0 90 10 re\n0 20 90 70 re\n0 10 10 10 re\n20 10 70 10 re\nf\n7 w\n"),
])
def test_tiling_patterns(cell, data, painted, left, copy):
    reader = redacted(pdf({5000: stream("", f"/Pattern cs /P scn {painted}"), 5001: stream(cell, data)},
                          page="/Contents 5000 0 R/Resources<</Pattern<</P 5001 0 R>>>>"))
    assert content(reader).split() == f"/Pattern cs {left}".split()
    patterns = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["Pattern"])
    assert list(patterns) == re.findall(r"/(\w+) scn", left)
    if copy is not None:
        assert reader.decode_stream(reader.resolve(patterns["PR1"])).decode() == copy


def test_a_pattern_set_again_after_each_restore():
    name = "N" * 8000
    for count in (100, 3000):  # its name is written that often
        file = pdf({5000: stream("", f"/{name} scn " + "q 12 12 2 2 re 50 50 1 1 re f Q " * count),
                    5001: stream(CELL, "13 13 1 1 re f")},
                   page=f"/Contents 5000 0 R/Resources<</Pattern<</{name} 5001 0 R>>>>")
        if count == 100:
            assert content(redacted(file)).count(name + "R1 scn") == count
        else:
            with pytest.raises(PdfSyntaxError, match="more than 2000000 operators"):
                redacted(file)


def test_a_form_has_the_first_six_numbers_of_its_matrix():
    reader = redacted(pdf({5000: stream("", "/Fm Do"), 5001: stream(FORM + "/Resources<<>>/Matrix[1 0 0 1 9 9 1 0 0 1 90 90]",
                                                                    "3 3 1 1 re f 1 w")},
                          page="/Contents 5000 0 R/Resources<</XObject<</Fm 5001 0 R>>>>"))
    assert reader.decode_stream(reader.resolve(xobjects(reader)["FmR1"])) == b"1 w\n"


@pytest.mark.parametrize("area", [(10, 10, 10, 10), (0, 0, 1, 1), (12.3, 7.7, 3.4, 11), (0, 0, 200, 200), (17, 3, 1, 90),
                                  (16.001, 0, 7.998, 12), (99, 99, 50, 50)])
def test_blanking_images_of_one_bit(area):
    # 37 by 11 pixels on 37 by 11 units, all white; the pixels an area touches turn black.
    entries = "/Type/XObject/Subtype/Image/Width 37/Height 11/BitsPerComponent 1/ColorSpace/DeviceGray"
    editor = Editor(PdfReader(pdf({5000: stream("", "37 0 0 11 0 0 cm /Im Do"), 5001: stream(entries, "\xff" * 55)},
                                  page="/Contents 5000 0 R/Resources<</XObject<</Im 5001 0 R>>>>")))
    editor.page(0).redact(*area, fill=None)
    reader = PdfReader(editor.to_bytes())
    data = reader.decode_stream(next(reader.resolve(image) for name, image in xobjects(reader).items()))
    x, y, width, height = area
    rows = ["".join("0" if x < column + 1 and column < x + width and y < 11 - row and 10 - row < y + height else "1"
                    for column in range(37)) + "111" for row in range(11)]
    assert [f"{int.from_bytes(data[row * 5:row * 5 + 5], 'big'):040b}" for row in range(11)] == rows
