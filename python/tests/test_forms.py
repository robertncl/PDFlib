import hashlib
import io
import time

import pypdf
import pytest

from pdflib import Document, Editor, FieldWidget, PdfDictionary, PdfName, PdfReader, PdfString, \
    PdfWriter


def sample():
    """Built the same way in the Java and .NET suites; see FORM_SHA256."""
    doc = Document()
    p = doc.add_page()
    p.draw_text("Name:", 72, 705)
    p.add_text_field("name", 140, 700, 200, 20, "Ann Example")
    p.add_text_field("notes", 140, 600, 200, 80, "Several lines of notes that wrap inside the box.", multiline=True,
                     size=10, background=(0.95, 0.95, 1))
    p.add_text_field("pin", 140, 560, 80, 20, "1234", password=True, max_length=4, align="center")
    p.add_checkbox("agree", 140, 530, checked=True)
    p.add_checkbox("news", 160, 530, required=True)
    p.add_radio_group("size", [("S", 140, 500), ("M", 160, 500), ("L", 180, 500)], selected="M")
    p.add_combo_box("country", 140, 460, 120, 20, ["France", "Germany", "Japan"], "Japan", editable=True)
    p.add_list_box("color", 140, 380, 120, 60, ["Red", "Green", "Blue"], "Green", size=0, read_only=True)
    q = doc.add_page()
    q.add_text_field("auto", 72, 700, 100, 30, "Fits the box", size=0, font="Times-Bold", color=(0, 0, 0.5),
                     border=None)
    return doc


def fill(data):
    """The same fill in every language; see FILLED_SHA256."""
    editor = Editor(PdfReader(data))
    editor.set_field("name", "Bob Filled")
    editor.set_field("agree", False)
    editor.set_field("news", True)
    editor.set_field("size", "L")
    editor.set_field("country", "Elsewhere")
    editor.set_field("color", "Blue")
    editor.set_field("auto", "A longer value, so smaller")
    return editor.to_bytes(incremental=True)


def flatten(data):
    editor = Editor(PdfReader(data))
    editor.set_field("name", "Carol Flat")
    editor.flatten_fields()
    return editor.to_bytes()


FORM_SHA256 = "3c7354d7426db9781c2e422019dd95fe3c884bb55e00f0903fa2a850fca38bca"
FILLED_SHA256 = "670680a83967bd3215a380a5938a8535fbbc9cd734acb17b2ec03dacbc7d6cb3"
FLAT_SHA256 = "fb7d938d1cb9f32025f96413b640acbfa3abb5d906825c6e6c2f22d28a689362"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def test_identical_across_languages():
    data = sample().to_bytes()
    assert sha(data) == FORM_SHA256
    filled = fill(data)
    assert sha(filled) == FILLED_SHA256
    assert sha(flatten(filled)) == FLAT_SHA256


def test_read_back():
    fields = PdfReader(sample().to_bytes()).fields()
    found = [(f.name, f.kind, f.value, f.options, f.read_only, f.required) for f in fields]
    assert found == [
        ("name", "text", "Ann Example", (), False, False),
        ("notes", "text", "Several lines of notes that wrap inside the box.", (), False, False),
        ("pin", "text", "1234", (), False, False),
        ("agree", "checkbox", "Yes", ("Yes",), False, False),
        ("news", "checkbox", "Off", ("Yes",), False, True),
        ("size", "radio", "M", ("S", "M", "L"), False, False),
        ("country", "combo", "Japan", ("France", "Germany", "Japan"), False, False),
        ("color", "list", "Green", ("Red", "Green", "Blue"), True, False),
        ("auto", "text", "Fits the box", (), False, False),
    ]
    assert fields[0].widgets == (FieldWidget(0, (140.0, 700.0, 340.0, 720.0)),)
    assert [w.page for w in fields[5].widgets] == [0, 0, 0]
    assert fields[8].widgets[0].page == 1
    assert fields[1].flags == 1 << 12 and fields[2].flags == 1 << 13
    assert fields[2].dictionary["MaxLen"].value == 4


def test_pypdf_reads_them():
    data = sample().to_bytes()
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    values = {name: f.get("/V") for name, f in pdf.get_fields().items()}
    assert values == {"name": "Ann Example", "notes": "Several lines of notes that wrap inside the box.",
                      "pin": "1234", "agree": "/Yes", "news": "/Off", "size": "/M", "country": "Japan",
                      "color": "Green", "auto": "Fits the box"}
    form = pdf.trailer["/Root"]["/AcroForm"]
    assert sorted(form["/DR"]["/Font"]) == ["/Helv", "/TiBo"]
    filled = pypdf.PdfReader(io.BytesIO(fill(data)), strict=True)
    values = {name: f.get("/V") for name, f in filled.get_fields().items()}
    assert values["name"] == "Bob Filled" and values["agree"] == "/Off" and values["news"] == "/Yes"
    assert values["size"] == "/L" and values["country"] == "Elsewhere" and values["color"] == "Blue"


def test_fill():
    data = sample().to_bytes()
    filled = fill(data)
    assert filled.startswith(data)
    reader = PdfReader(filled)
    values = {f.name: f.value for f in reader.fields()}
    assert values["name"] == "Bob Filled" and values["agree"] == "Off" and values["news"] == "Yes"
    assert values["size"] == "L" and values["country"] == "Elsewhere" and values["color"] == "Blue"
    by_name = {f.name: f for f in reader.fields()}
    # The radio buttons show the new choice; the list box marks it.
    states = [reader.resolve(k)["AS"] for k in by_name["size"].dictionary["Kids"]]
    assert states == [PdfName("Off"), PdfName("Off"), PdfName("L")]
    assert [v.value for v in by_name["color"].dictionary["I"]] == [2]
    # The new appearance shows the new text.
    appearance = reader.resolve(by_name["name"].dictionary["AP"]["N"])
    assert b"(Bob Filled) Tj" in appearance.data and b"/Tx BMC" in appearance.data
    assert reader.extract_text(0).startswith("Name:")


def several():
    """List boxes that take several options, built and filled the same way in every language."""
    doc = Document()
    page = doc.add_page()
    colors = ["Red", "Green", "Blue", "Black"]
    page.add_list_box("colors", 72, 700, 100, 70, colors, ["Black", "Green"], multiple=True)
    page.add_list_box("one", 72, 600, 100, 70, colors, ["Blue"], multiple=True)
    page.add_list_box("none", 72, 500, 100, 70, colors, multiple=True, size=10)
    page.add_list_box("single", 72, 400, 100, 70, colors, "Red")
    data = doc.to_bytes()
    editor = Editor(PdfReader(data))
    editor.set_field("colors", ["Blue", "Red", "Blue"])
    editor.set_field("one", [])
    editor.set_field("none", ("Green",))
    editor.set_field("single", ["Black"])
    return data, editor.to_bytes(incremental=True)


SEVERAL_SHA256 = (
    "e87b454d7575edfae288251814b653565c8eb6f6684f9bdeacb52d523af6da06",
    "a31973ed732ff6b07fe8dbb3c6311b7d61a2adf5979deeaae30278aad4875ed3")


def test_several_options():
    data, filled = several()
    assert (sha(data), sha(filled)) == SEVERAL_SHA256
    first = {f.name: f for f in PdfReader(data).fields()}
    assert {n: f.values for n, f in first.items()} == {
        "colors": ("Green", "Black"), "one": ("Blue",), "none": (), "single": ("Red",)}
    assert [f.flags for f in first.values()] == [1 << 21, 1 << 21, 1 << 21, 0]
    assert [v.value for v in first["colors"].dictionary["I"]] == [1, 3] and "I" not in first["none"].dictionary
    reader = PdfReader(filled)
    fields = {f.name: f for f in reader.fields()}
    assert {n: f.values for n, f in fields.items()} == {
        "colors": ("Red", "Blue"), "one": (), "none": ("Green",), "single": ("Black",)}
    assert [v.value for v in fields["colors"].dictionary["I"]] == [0, 2] and "I" not in fields["one"].dictionary
    # Each chosen option has its band.
    looks = [reader.resolve(f.dictionary["AP"]["N"]).data.count(b"0.6 0.75 0.86 rg") for f in fields.values()]
    assert looks == [2, 0, 1, 1]
    values = {name: f.get("/V") for name, f in pypdf.PdfReader(io.BytesIO(filled)).get_fields().items()}
    assert values == {"colors": ["Red", "Blue"], "one": [], "none": "Green", "single": "Black"}

    editor = Editor(PdfReader(data))
    for name, value in (("single", ["Red", "Blue"]), ("colors", ["Red", "Pink"]), ("colors", ["Red", 1])):
        with pytest.raises(ValueError):
            editor.set_field(name, value)
    page = Document().add_page()
    with pytest.raises(ValueError, match="multiple"):
        page.add_list_box("a", 0, 0, 10, 10, ["x", "y"], ["x", "y"])
    with pytest.raises(ValueError):
        page.add_list_box("a", 0, 0, 10, 10, ["x", "y"], ["z"], multiple=True)
    with pytest.raises(ValueError):
        Editor(PdfReader(sample().to_bytes())).set_field("name", ["a"])


def test_rich_text_is_not_left_behind():
    writer = PdfWriter()
    field = writer.add(PdfDictionary({"FT": PdfName("Tx"), "T": PdfString(b"a"), "V": PdfString(b"old"),
                                      "RV": PdfString(b"<p>old</p>"), "Rect": [0, 0, 100, 20],
                                      "Subtype": PdfName("Widget")}))
    page = PdfDictionary({"Type": PdfName("Page"), "MediaBox": [0, 0, 200, 200], "Annots": [field]})
    pages = writer.add(PdfDictionary({"Type": PdfName("Pages"), "Kids": [writer.add(page)], "Count": 1}))
    root = writer.add(PdfDictionary({"Type": PdfName("Catalog"), "Pages": pages, "AcroForm": {"Fields": [field]}}))
    editor = Editor(PdfReader(writer.to_bytes(root)))
    editor.set_field("a", "new")
    found = PdfReader(editor.to_bytes()).fields()[0]
    assert found.value == "new" and "RV" not in found.dictionary


def many(widgets, options, fields=1):
    """List boxes that share their widgets' parent and options, as a small file can."""
    objects = ["<</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[%s]>>>>" % " ".join(f"{6 + i} 0 R" for i in range(fields)),
               "<</Type/Pages/Kids[3 0 R]/Count 1>>", "<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 100]>>",
               "[%s]" % "".join(f"({i})" for i in range(options)),
               "[%s]" % " ".join(f"{6 + fields + i} 0 R" for i in range(widgets))]
    objects += [f"<</FT/Ch/T(f{i})/Kids 5 0 R/Opt 4 0 R>>" for i in range(fields)]
    objects += ["<</Subtype/Widget/Rect[0 0 50 50]>>"] * widgets
    body = "".join(f"{i} 0 obj {o} endobj\n" for i, o in enumerate(objects, 1))
    return f"%PDF-1.4\n{body}trailer <</Root 1 0 R>>\n%%EOF".encode()


def test_filling_is_bounded():
    start = time.perf_counter()
    editor = Editor(PdfReader(many(2000, 2000)))
    with pytest.raises(ValueError, match="too much text"):
        editor.set_field("f0", "7")
    editor = Editor(PdfReader(many(1000, 1).replace(b"/FT/Ch", b"/FT/Tx/Ff 16777216/MaxLen 1000")))  # cells count too
    with pytest.raises(ValueError, match="too much text"):
        editor.set_field("f0", "")
    # Options are read once for all the fields that share them, also for a value that is not one.
    editor = Editor(PdfReader(many(1, 50_000, 5000)))
    for i in range(5000):
        with pytest.raises(ValueError, match="not one of the options"):
            editor.set_field(f"f{i}", "x")
    editor = Editor(PdfReader(many(1, 1).replace(b"/FT/Ch", b"/FT/Tx/MaxLen 0")))  # 0 is no limit
    editor.set_field("f0", "a" * 3_000_000)  # setting a field again counts once
    editor.set_field("f0", "b" * 3_000_000)
    assert time.perf_counter() - start < 20
    # A button's states are not all listed.
    looks = " ".join(f"/s{i} 1 0 R" for i in range(100))
    data = many(1, 1).replace(b"/FT/Ch", b"/FT/Btn").replace(b"/Rect", f"/AP<</N<<{looks}>>>>/Rect".encode())
    editor = Editor(PdfReader(data))
    with pytest.raises(ValueError, match=r"s18, s19, \.\.\., Off$"):
        editor.set_field("f0", "s100")
    editor.set_field("f0", "s99")


def test_flatten():
    flat = flatten(fill(sample().to_bytes()))
    reader = PdfReader(flat)
    assert reader.fields() == []
    assert "AcroForm" not in reader.catalog
    assert reader.annotations(0) == [] and reader.annotations(1) == []
    text = reader.extract_text(0)
    assert "Carol Flat" in text and "Elsewhere" in text and "****" in text
    assert "A longer value, so smaller" in reader.extract_text(1)
    pdf = pypdf.PdfReader(io.BytesIO(flat), strict=True)
    assert pdf.get_fields() is None
    assert "Carol Flat" in pdf.pages[0].extract_text()


def test_flatten_keeps_other_annotations_and_drops_hidden_widgets():
    doc = Document()
    page = doc.add_page()
    page.add_link(10, 10, 50, 20, "https://example.com")
    page.add_text_field("a", 100, 100, 100, 20, "shown")
    page.add_text_field("b", 100, 200, 100, 20, "hidden")
    page.add_note(300, 300, "note")
    data = doc.to_bytes()
    # Hide field b's widget (annotation flag 2), as a file could have it.
    reader = PdfReader(data)
    b = next(f for f in reader.fields() if f.name == "b")
    ref = next(r for r in reader.pages[0]["Annots"] if reader.resolve(r) is b.dictionary)
    hidden = PdfDictionary(b.dictionary)
    hidden["F"] = 6
    writer_data = _replace_object(data, ref.number, hidden)
    editor = Editor(PdfReader(writer_data))
    editor.flatten_fields()
    out = PdfReader(editor.to_bytes())
    assert [a.subtype for a in out.annotations(0)] == ["Link", "Text"]
    text = out.extract_text(0)
    assert "shown" in text and "hidden" not in text


def _replace_object(data, number, obj):
    """An incremental update of ``data`` that replaces object ``number``."""
    reader = PdfReader(data)
    out = bytearray(data)
    offset = len(out)
    out += b"%d 0 obj\n" % number
    obj.write_to(out)
    out += b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 1\n0000000000 65535 f\r\n%d 1\n%010d 00000 n\r\n" % (number, offset)
    trailer = PdfDictionary(reader.trailer)
    trailer["Prev"] = reader._startxref
    out += b"trailer\n"
    trailer.write_to(out)
    out += b"\nstartxref\n%d\n%%%%EOF\n" % xref
    return bytes(out)


def hand_made_form(acro_indirect=True):
    """A form as another program might write it: a field hierarchy, values and
    the default appearance inherited, a widget turned 90 degrees, and a font that
    is not one of the standard 14."""
    w = PdfWriter()
    pages = w.reserve()
    page = w.reserve()
    arial = w.add({"Type": PdfName("Font"), "Subtype": PdfName("TrueType"), "BaseFont": PdfName("Arial")})
    helv = w.add({"Type": PdfName("Font"), "Subtype": PdfName("Type1"), "BaseFont": PdfName("ABCDEF+Courier")})
    parent = w.reserve()
    city = w.add({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "Parent": parent,
                  "T": PdfString.text("city"), "Rect": [100, 100, 120, 300], "P": page,
                  "MK": {"R": 90, "BC": [1, 0, 0]}, "BS": {"W": 2}})
    zip_code = w.add({"Type": PdfName("Annot"), "Subtype": PdfName("Widget"), "Parent": parent,
                      "T": PdfString.text("zip"), "Rect": [200, 100, 300, 120], "P": page,
                      "DA": PdfString(b"/Arial 9 Tf 1 0 0 rg"), "V": PdfString(b"12345")})
    w.set(parent, {"FT": PdfName("Tx"), "T": PdfString.text("address"), "Kids": [city, zip_code]})
    w.set(page, {"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 400, 400],
                 "Annots": [city, zip_code]})
    w.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    acro = {"Fields": [parent], "DA": PdfString(b"/Cour 0 Tf 0 g"), "Q": 1,
            "DR": {"Font": {"Cour": helv, "Arial": arial}}}
    catalog = {"Type": PdfName("Catalog"), "Pages": pages, "AcroForm": w.add(acro) if acro_indirect else acro}
    return w.to_bytes(w.add(catalog))


def test_hierarchy_and_inheritance():
    data = hand_made_form()
    reader = PdfReader(data)
    fields = reader.fields()
    assert [(f.name, f.kind, f.value) for f in fields] == [("address.city", "text", None),
                                                           ("address.zip", "text", "12345")]
    editor = Editor(reader)
    editor.set_field("address.city", "Paris")
    editor.set_field("address.zip", "75001")
    out = PdfReader(editor.to_bytes(incremental=True))
    city, zip_code = out.fields()
    assert (city.value, zip_code.value) == ("Paris", "75001")
    ap = out.resolve(city.dictionary["AP"]["N"])
    # Turned 90 degrees: the box is the rectangle's height by its width.
    assert [v.value for v in ap.dictionary["BBox"]] == [0, 0, 200, 20]
    assert [v.value for v in ap.dictionary["Matrix"]] == [0, 1, -1, 0, 0, 0]
    # The inherited "/Cour 0 Tf" names Courier (behind a subset prefix), so Courier
    # draws it, sized to fit; the red border is 2 points wide.
    assert out.resolve(ap.dictionary["Resources"]["Font"]["Cour"])["BaseFont"] == PdfName("Courier")
    assert b"1 0 0 RG" in ap.data and b"2 w" in ap.data
    # Arial is not a standard font: Helvetica stands in, in the field's red.
    zip_ap = out.resolve(zip_code.dictionary["AP"]["N"])
    assert out.resolve(zip_ap.dictionary["Resources"]["Font"]["Arial"])["BaseFont"] == PdfName("Helvetica")
    assert b"/Arial 9 Tf\n1 0 0 rg" in zip_ap.data
    pdf = pypdf.PdfReader(io.BytesIO(editor.to_bytes()), strict=True)
    assert {k: v.get("/V") for k, v in pdf.get_fields().items() if "/V" in v} == {
        "address.city": "Paris", "address.zip": "75001"}


def test_flatten_rotated_widget():
    editor = Editor(PdfReader(hand_made_form()))
    editor.set_field("address.city", "Paris")
    editor.flatten_fields()
    out = PdfReader(editor.to_bytes())
    assert out.fields() == [] and out.annotations(0) == []
    assert "Paris" in out.extract_text(0)
    content = b"".join(out.resolve(c).data for c in out.resolve(out.pages[0]["Contents"]))
    # The 200 x 20 box, turned, lands on the 20 x 200 rectangle at (100, 100).
    assert b"q 1 0 0 1 120 100 cm /Fl1 Do Q" in content


@pytest.mark.parametrize("acro_indirect", [True, False])
def test_add_fields_to_existing_document(acro_indirect):
    data = hand_made_form(acro_indirect)
    editor = Editor(PdfReader(data))
    page = editor.page(0)
    page.add_text_field("email", 100, 350, 200, 20, "a@example.com")
    page.under.add_checkbox("ok", 320, 350)
    with pytest.raises(ValueError, match="already has a field named 'address'"):
        page.add_text_field("address", 0, 0, 10, 10)
    out = PdfReader(editor.to_bytes(incremental=True))
    assert [f.name for f in out.fields()] == ["address.city", "address.zip", "email", "ok"]
    fonts = out.resolve(out.resolve(out.catalog["AcroForm"])["DR"])["Font"]
    assert sorted(fonts) == ["Arial", "Cour", "Helv"]
    pdf = pypdf.PdfReader(io.BytesIO(editor.to_bytes()), strict=True)
    assert set(pdf.get_fields()) == {"address", "address.city", "address.zip", "email", "ok"}


def test_add_fields_to_document_without_form():
    source = Document()
    source.add_page().draw_text("Plain", 72, 700)
    editor = Editor(PdfReader(source.to_bytes()))
    editor.page(0).add_combo_box("pick", 72, 600, 100, 20, ["a", "b"], "b")
    out = PdfReader(editor.to_bytes(incremental=True))
    assert [(f.name, f.value) for f in out.fields()] == [("pick", "b")]


def test_new_fields_cannot_be_flattened_in_the_same_edit():
    editor = Editor(PdfReader(sample().to_bytes()))
    editor.page(0).add_text_field("late", 0, 0, 10, 10)
    editor.flatten_fields()
    with pytest.raises(ValueError, match="cannot be flattened"):
        editor.to_bytes()


def test_fill_checks():
    editor = Editor(PdfReader(sample().to_bytes()))
    with pytest.raises(ValueError, match="no field named"):
        editor.set_field("missing", "x")
    with pytest.raises(ValueError, match="radio group"):
        editor.set_field("size", True)
    with pytest.raises(ValueError, match="no state 'XL'"):
        editor.set_field("size", "XL")
    with pytest.raises(ValueError, match="not one of the options"):
        editor.set_field("color", "Purple")
    with pytest.raises(ValueError, match="at most 4"):
        editor.set_field("pin", "12345")
    with pytest.raises(ValueError, match="cannot show"):
        editor.set_field("name", "中文")
    with pytest.raises(ValueError, match="takes text"):
        editor.set_field("name", True)
    editor.set_field("size", "Off")  # no button on


def test_create_checks():
    doc = Document()
    page = doc.add_page()
    page.add_text_field("a", 0, 0, 10, 10)
    with pytest.raises(ValueError, match="already has a field"):
        page.add_checkbox("a", 0, 0)
    with pytest.raises(ValueError, match="'.'"):
        page.add_text_field("a.b", 0, 0, 10, 10)
    with pytest.raises(ValueError, match="needs a name"):
        page.add_text_field("", 0, 0, 10, 10)
    with pytest.raises(ValueError, match="positive"):
        page.add_text_field("w", 0, 0, 0, 10)
    with pytest.raises(ValueError, match="max_length"):
        page.add_text_field("m", 0, 0, 10, 10, "toolong", max_length=3)
    with pytest.raises(ValueError, match="align"):
        page.add_text_field("al", 0, 0, 10, 10, align="justify")
    with pytest.raises(ValueError, match="standard 14"):
        page.add_text_field("f", 0, 0, 10, 10, font="Arial")
    with pytest.raises(ValueError, match="cannot show"):
        page.add_text_field("u", 0, 0, 10, 10, "中文")
    with pytest.raises(ValueError, match="cannot show"):
        page.add_text_field("n", 0, 0, 10, 10, "a\nb")  # only a multiline field takes line breaks
    with pytest.raises(ValueError, match="'Off'"):
        page.add_radio_group("r", [("Off", 0, 0)])
    with pytest.raises(ValueError, match="two radio buttons"):
        page.add_radio_group("r", [("x", 0, 0), ("x", 20, 0)])
    with pytest.raises(ValueError, match="not the value"):
        page.add_radio_group("r", [("x", 0, 0)], selected="y")
    with pytest.raises(ValueError, match="at least one option"):
        page.add_list_box("l", 0, 0, 10, 10, [])
    with pytest.raises(ValueError, match="not one of the options"):
        page.add_combo_box("c", 0, 0, 10, 10, ["a"], "b")
    with pytest.raises(ValueError, match="color"):
        page.add_checkbox("k", 0, 0, color=(2, 0, 0))
    page.add_combo_box("c", 0, 0, 10, 10, ["a"], "b", editable=True)
    assert [f.name for f in page.fields] == ["a", "c"]


def test_damaged_field_trees_are_bounded():
    w = PdfWriter()
    pages = w.reserve()
    page = w.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100]})
    w.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    loop = w.reserve()
    w.set(loop, {"T": PdfString(b"loop"), "Kids": [loop, w.add({"T": PdfString(b"leaf"), "FT": PdfName("Tx")})]})
    deep = w.add({"T": PdfString(b"end"), "FT": PdfName("Tx")})
    for _ in range(200):
        deep = w.add({"T": PdfString(b"d"), "Kids": [deep]})
    acro = {"Fields": [loop, deep, 7, PdfName("x")]}
    data = w.to_bytes(w.add({"Type": PdfName("Catalog"), "Pages": pages, "AcroForm": acro}))
    fields = PdfReader(data).fields()
    assert [f.name for f in fields] == ["loop.leaf"]



def test_an_empty_font_name():
    data = b"\n".join([
        b"%PDF-1.7",
        b"1 0 obj <</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[4 0 R]>>>> endobj",
        b"2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj",
        b"3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 99 99]/Annots[4 0 R]>> endobj",
        b"4 0 obj <</Subtype/Widget/FT/Tx/T(a)/Rect[9 9 90 30]/DA(/ 12 Tf 0 g)>> endobj",
        b"trailer <</Root 1 0 R>>",
    ])
    editor = Editor(PdfReader(data))
    editor.set_field("a", "text")
    filled = editor.to_bytes()
    assert b"/Font << /Helv " in filled and b"/Helv 12 Tf" in filled


def test_many_fields_are_quick():
    doc = Document()
    page = doc.add_page()
    start = time.perf_counter()
    for i in range(2000):
        page.add_text_field(f"f{i}", 10 + i % 50, 10 + i % 700, 50, 12, "x")
    data = doc.to_bytes()
    editor = Editor(PdfReader(data))
    for i in range(0, 2000, 2):
        editor.set_field(f"f{i}", "y")
    editor.flatten_fields()
    out = PdfReader(editor.to_bytes())
    assert out.fields() == []
    assert time.perf_counter() - start < 20
