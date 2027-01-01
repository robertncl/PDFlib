"""Files where many objects name one big array, dictionary or name. Reading it again for each of them would take
seconds and gigabytes for a file of a few hundred kilobytes, so all of these must be quick."""

import hashlib
import struct

import pytest

from pdflib import Editor, PdfArray, PdfDictionary, PdfName, PdfReader, PdfReference, PdfSyntaxError, decode_filters, merge


def pdf(objects, catalog="", pages=1, page="", tree="", compressed=None):
    """A file with a catalog (object 1), a page tree node (2), its pages (from 10) and ``objects``, by number.

    ``compressed`` are the objects in object streams: the number of the stream, and the index in it.
    """
    parts = {1: f"<</Type/Catalog/Pages 2 0 R{catalog}>>",
             2: f"<</Type/Pages/Kids[{refs(10, 10 + pages)}]/Count {pages}{tree}>>",
             **{10 + i: f"<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]{page}>>" for i in range(pages)}, **objects}
    out = bytearray(b"%PDF-1.7\n")
    offsets = {}
    for number in sorted(parts):
        offsets[number] = len(out)
        out += f"{number} 0 obj\n{parts[number]}\nendobj\n".encode("latin-1")
    start = len(out)
    if compressed:
        size = max(*parts, *compressed) + 2
        entries = {**{n: (1, at, 0) for n, at in offsets.items()}, **{n: (2, *at) for n, at in compressed.items()}, size - 1: (1, start, 0)}
        table = b"".join(struct.pack(">BIH", *entries.get(n, (0, 0, 0))) for n in range(size)).decode("latin-1")
        table = stream(f"/Type/XRef/W[1 4 2]/Size {size}/Root 1 0 R", table)
        return bytes(out) + f"{size - 1} 0 obj\n{table}\nendobj\nstartxref\n{start}\n%%EOF\n".encode("latin-1")
    size = max(parts) + 1
    out += f"xref\n0 {size}\n0000000000 65535 f\r\n".encode()
    for number in range(1, size):
        out += b"%010d 00000 n\r\n" % offsets[number] if number in offsets else b"0000000000 65535 f\r\n"
    return bytes(out) + f"trailer\n<</Size {size}/Root 1 0 R>>\nstartxref\n{start}\n%%EOF\n".encode()


def refs(first, end):
    return " ".join(f"{i} 0 R" for i in range(first, end))


def stream(entries, data=""):
    return f"<<{entries}/Length {len(data)}>>stream\n{data}\nendstream"


WIDGET = "<</Type/Annot/Subtype/Widget/Rect[0 0 9 9]>>"


def test_fields_with_the_same_kids():
    fields = PdfReader(pdf({5000: "[" + "5001 0 R " * 50_000 + "]", 5001: WIDGET, **{
        6000 + i: f"<</FT/Tx/T(k{i})/Kids 5000 0 R>>" for i in range(1000)}},
        f"/AcroForm<</Fields[{refs(6000, 7000)}]>>")).fields()
    assert len(fields) == 10  # half a million kids
    assert [len(f.widgets) for f in fields] == [50_000] * 10


def test_fields_with_the_same_options_values_and_states():
    reader = PdfReader(pdf({
        5000: "[" + "(a)" * 20_000 + "]", 5001: "<<" + "".join(f"/s{i} 0" for i in range(20_000)) + "/Off 0>>",
        5002: "[" + "1 " * 100_000 + "]",
        **{6000 + i: f"<</FT/Ch/T(c{i})/Opt 5000 0 R/V 5000 0 R/Rect 5002 0 R>>" for i in range(1000)},
        **{7000 + i: f"<</FT/Btn/T(b{i})/AP<</N 5001 0 R>>>>" for i in range(1000)},
        8000: f"<</FT/Btn/Ff 32768/T(r)/Kids[{'<</AP<</N 5001 0 R>>>>' * 1000}]>>"},
        f"/AcroForm<</Fields[{refs(6000, 8001)}]>>"))
    fields = reader.fields()
    assert len(fields) == 2001
    assert fields[999].options == fields[999].values == ("a",) * 20_000
    assert fields[999].widgets[0].rect is None
    assert fields[1999].options == fields[2000].options == tuple(f"s{i}" for i in range(20_000))
    assert len(fields[2000].widgets) == 1000


def test_kids_of_a_field_with_a_long_name():
    fields = PdfReader(pdf({
        5000: f"<</FT/Tx/T({'a' * 1_000_000})/Kids[{refs(6000, 6100)}]>>",
        **{6000 + i: "<</T(b)/Rect[0 0 9 9]>>" for i in range(100)}}, "/AcroForm<</Fields[5000 0 R]>>")).fields()
    assert len(fields) == 66  # 64 MiB of names
    assert fields[65].name == "a" * 1_000_000 + ".b"


def test_a_field_name_of_dots():
    editor = Editor(PdfReader(pdf({5000: f"<</FT/Tx/T({'a.' * 50_000}b)/Rect[0 0 9 9]>>"},
                                  "/AcroForm<</Fields[5000 0 R]>>")))
    for name in ("a", "a"):
        with pytest.raises(ValueError, match="already has a field named 'a'"):
            editor.page(0).add_text_field(name, 9, 9, 50, 12)
    editor.page(0).add_text_field("ab", 9, 9, 50, 12)
    with pytest.raises(ValueError, match="already has a field named 'ab'"):
        editor.page(0).add_text_field("ab", 9, 9, 50, 12)
    assert [f.name for f in PdfReader(editor.to_bytes()).fields()][1:] == ["ab"]


def test_pages_with_the_same_annotations():
    data = pdf({5000: "[" + "5001 0 R " * 10_000 + "5002 0 R]", 5001: "<</Type/Annot/Subtype/Link/Rect[0 0 9 9]>>",
                5002: WIDGET.replace("/Rect", "/FT/Tx/T(a)/Rect")},
               "/AcroForm<</Fields[5002 0 R]>>", 2000, "/Annots 5000 0 R")
    reader = PdfReader(data)
    assert reader.fields()[0].widgets[0].page == 0
    editor = Editor(reader)
    editor.page(1999).draw_text("a", 9, 9)
    editor.page(1998).rotate(90)
    assert len(PdfReader(editor.to_bytes()).annotations(1999)) == 10_001
    editor.flatten_fields()
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000 entries"):
        editor.to_bytes()  # each page would get a copy of its own
    editor = Editor(reader)
    for index in range(1000):
        editor.page(index).draw_text("a", 9, 9)
    with pytest.raises(PdfSyntaxError, match="copies more than 10000000"):
        editor.to_bytes()


def test_tree_nodes_with_the_same_kids():
    reader = PdfReader(pdf({
        3: f"<</Type/Pages/Kids[{refs(6000, 8000)}]>>", **{6000 + i: "<</Type/Pages/Kids 5000 0 R>>" for i in range(2000)},
        5000: "[" + "10 0 R " * 20_000 + "]",
        5001: "[" + "5002 0 R " * 20_000 + "]", 5002: "<</Names 5003 0 R>>", 5003: "[(d)[10 0 R/Fit]]",
        5004: f"<</Kids[{refs(8000, 10_000)}]>>", **{8000 + i: "<</Kids 5001 0 R/Names 5003 0 R>>" for i in range(2000)},
        5005: "<</First 5006 0 R>>", 5006: "<</Title(t)/Dest(d)>>",
    }, "/Pages 3 0 R/Outlines 5005 0 R/Names<</Dests 5004 0 R/EmbeddedFiles 5004 0 R>>/PageLabels 5004 0 R"))
    assert len(reader.pages) == 20_000  # not 2,000 times as many
    assert [item.page for item in reader.outline()] == [0]
    assert reader.attachments() == []
    assert reader.page_labels()[:2] == ["1", "2"]


def test_images_with_the_same_decode_array_and_filters():
    image = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray"
    images = PdfReader(pdf({
        5000: "[1 0 " + "0 1 " * 50_000 + "]", 5001: "[" + "/AHx" * 50_000 + "]",
        **{6000 + i: stream(image + "/Decode 5000 0 R", "\x02") for i in range(500)},
        **{6500 + i: stream(image + "/Filter 5001 0 R", "02>") for i in range(500)}},
        page="/Resources<</XObject<<" + "".join(f"/I{i} {6000 + i} 0 R" for i in range(1000)) + ">>>>")).images(0)
    assert [i.format for i in images] == ["png"] * 500 + ["raw"] * 500
    assert len({i.data for i in images}) == 2
    assert images[999].data == b"02>" and images[999].filter is None


def test_images_in_a_form_with_a_long_name():
    image = stream("/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray", "a")
    images = PdfReader(pdf({
        5000: stream("/Subtype/Form/Resources<</XObject<<" + "".join(f"/I{i} {6000 + i} 0 R" for i in range(100))
                     + ">>>>"), **{6000 + i: image for i in range(100)}},
        page=f"/Resources<</XObject<</{'a' * 1_000_000} 5000 0 R>>>>")).images(0)
    assert len(images) == 66  # 64 MiB of names
    assert images[65].name == "a" * 1_000_000 + "/I65"


def test_images_of_forms_that_share_the_resources_of_the_page():
    image = stream("/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray", "a")
    images = PdfReader(pdf({
        5000: "<</XObject<<" + "".join(f"/F{i} {6000 + i} 0 R" for i in range(3000)) + "/I 5001 0 R>>>>", 5001: image,
        **{6000 + i: stream("/Subtype/Form/Resources 5000 0 R") for i in range(3000)}},
        page="/Resources 5000 0 R")).images(0)
    assert [i.name for i in images] == ["I"]


def test_a_dictionary_of_many_entries():
    count = 100_000
    data = pdf({5000: "<<" + "".join(f"/k{i} {i}" for i in range(count)) + "/k5 50/k6 null>>"})
    reader = PdfReader(data)
    found = reader.get(5000)
    assert len(found) == count - 1
    assert found["k5"].value == 50 and "k6" not in found
    assert list(found)[:7] == ["k0", "k1", "k2", "k3", "k4", "k5", "k7"] and list(found)[-1] == f"k{count - 1}"
    for i in range(0, count, 2):
        found.pop(f"k{i}", None)
    found["k4"] = 4
    assert len(found) == count // 2 + 1
    assert list(found)[:3] == ["k1", "k3", "k5"] and list(found)[-2:] == [f"k{count - 1}", "k4"]
    assert found == PdfDictionary({"k4": 4, **{f"k{i}": 50 if i == 5 else i for i in range(1, count, 2)}})


def test_a_stream_has_at_most_32_filters():
    names = PdfArray([PdfName("ASCIIHexDecode")] * 32)
    assert decode_filters(b">", names) == b""
    names.append(PdfName("ASCIIHexDecode"))
    with pytest.raises(PdfSyntaxError, match="more than 32 filters"):
        decode_filters(b">", names)


def test_merged_pages_share_the_resources_they_inherit():
    data = pdf({5000: stream("/Subtype/Form/BBox[0 0 9 9]"), 3: "<</Type/Pages/MediaBox[0 0 50 50]>>"}, pages=3,
               tree="/Parent 3 0 R/Rotate 90/Resources<</XObject<</Fm1 5000 0 R/Fm2 5000 0 R>>>>")
    out = merge([PdfReader(data)])
    pages = PdfReader(out).pages
    assert isinstance(pages[0]["Resources"], PdfReference)
    assert {p["Resources"].number for p in pages} == {pages[0]["Resources"].number}
    assert [p["Rotate"].value for p in pages] == [90] * 3
    assert hashlib.sha256(out).hexdigest() == "d8546d6972c0041a2e5869ad06b174466e5e9337acc98fb7c2a2ab793e959cb5"


def test_a_page_under_many_parents():
    parents = {6000 + i: f"<</Type/Pages/Parent {6001 + i} 0 R>>" for i in range(20_000)}
    parents[6060] = "<</Type/Pages/Rotate 90/Parent 6061 0 R>>"
    parents[6070] = "<</Type/Pages/CropBox[1 1 9 9]/Parent 6071 0 R>>"  # the 72nd: too far
    pages = PdfReader(merge([PdfReader(pdf(parents, pages=200, tree="/Parent 6000 0 R"))])).pages
    assert [sorted(p.keys()) for p in pages] == [["MediaBox", "Parent", "Rotate", "Type"]] * 200


def test_objects_with_the_wrong_index_in_their_stream():
    count = 20_000
    numbers = " ".join(f"{100 + i} {3 * i}" for i in range(count))
    data = numbers + "\n" + "".join(f"{i % 100:02} " for i in range(count))
    out = bytearray(b"%PDF-1.7\n")
    entries = {}
    for number, body in ((1, "<</Type/Catalog/Pages 2 0 R>>"), (2, "<</Type/Pages/Kids[3 0 R]/Count 1>>"),
                         (3, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]>>"),
                         (4, stream(f"/Type/ObjStm/N {count}/First {len(numbers) + 1}", data))):
        entries[number] = (1, len(out), 0)
        out += f"{number} 0 obj\n{body}\nendobj\n".encode()
    entries[5] = (1, len(out), 0)
    entries.update({100 + i: (2, 4, 0) for i in range(count)})  # all of them say they are the first
    table = "".join(chr(kind) + "".join(chr(offset >> shift & 255) for shift in (16, 8, 0)) + chr(index)
                    for kind, offset, index in (entries.get(i, (0, 0, 0)) for i in range(100 + count)))
    body = stream(f"/Type/XRef/W[1 3 1]/Size {100 + count}/Root 1 0 R", table)
    out += f"5 0 obj\n{body}\nendobj\nstartxref\n{entries[5][1]}\n%%EOF\n".encode("latin-1")
    for damaged in (False, True):
        if damaged:
            out = out[:entries[5][1]]  # no cross-reference table at all, so the file is repaired
        reader = PdfReader(bytes(out))
        assert reader.repaired == damaged
        assert [reader.get(100 + i).value for i in range(count)] == [i % 100 for i in range(count)]
