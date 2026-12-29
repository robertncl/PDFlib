"""FDF and XFDF: files as other programs write them, and the data of forms written, read and filled in again."""

import hashlib
import time
from pathlib import Path

import pytest
from test_forms import sample

from pdflib import Document, Editor, FormData, PdfReader, PdfSyntaxError, PdfUnsupportedError, TrueTypeFont

DATA = Path(__file__).parents[2] / "testdata"
SAMPLES = DATA / "form-data"

#: The same bytes in the Java and .NET suites: the data as FDF, as XFDF, and the form filled in with it.
FDF_SHA256 = "567246c4c86758ca7f02e8827be01c518aae64eac78466d01a77ad09ff669508"
XFDF_SHA256 = "47e13b621a13731ea9733513b1c818cb89459e520b410619e144e583ea0c4453"
FILLED_SHA256 = "4d5ac9cecffe9cf82d7412b90b656703cf08c37d0d192ee32b6986b53980ea3b"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def listing():
    """What the samples hold, as values.txt has it."""
    out = []
    for name in ("tree.fdf", "flat.fdf", "tree.xfdf", "utf16.xfdf"):
        data = FormData.open(SAMPLES / name)
        out.append(f"{name}: {data.file}")
        for field, values in data.values.items():
            line = field + ("/" if field in data.states else "") + " =" + "".join(f" [{v}]" for v in values)
            out.append(line.replace("\r", "\\r").replace("\n", "\\n"))
    return "\n".join(out) + "\n"


def made():
    """Data with everything that needs care; built the same way in every language."""
    data = FormData(file="påske.pdf")
    data.values["name"] = "Zoë <&> \"q\"\r\n\t]]>"
    data.values["a.b"] = ("1",)
    data.values["a"] = ("2",)
    data.values["a.c.d"] = ("x", "y")
    data.values["empty"] = ()
    data.values["none"] = ("",)
    data.values["..odd"] = ("z",)
    data.values[".".join(["deep"] * 70)] = ("\U0001F600",)
    data.values["agree"] = ("Yes",)
    data.states.add("agree")
    return data


def test_samples():
    assert listing() == (SAMPLES / "values.txt").read_text("utf-8")


def test_identical_across_languages():
    data = made()
    fdf, xfdf = data.to_fdf(), data.to_xfdf()
    assert (sha(fdf), sha(xfdf)) == (FDF_SHA256, XFDF_SHA256)
    expected = {name: (v,) if isinstance(v, str) else v for name, v in data.values.items()}
    back = FormData.read(fdf)
    assert back.values == expected and back.states == {"agree"} and back.file == data.file
    back = FormData.read(xfdf)
    assert back.values == expected and back.states == set() and back.file == data.file


def test_from_one_form_into_another():
    data = PdfReader(sample().to_bytes()).form_data()
    assert data.values["name"] == ("Ann Example",) and data.values["agree"] == ("Yes",)
    assert data.states == {"agree", "news", "size"} and data.file is None
    data.values["name"] = "Bob"
    data.values["notes"] = "one\rtwo\r\nthree"  # as other programs write line breaks
    data.values["news"] = "Yes"
    data.values["size"] = "L"
    data.values["country"] = ""  # none of the options
    data.values["color"] = ()  # says nothing
    data.values["pin"] = "12345"  # too long
    data.values["other"] = "x"  # not there
    results = []
    for file in (data.to_fdf(), data.to_xfdf()):
        editor = Editor(PdfReader(sample().to_bytes()))
        assert editor.set_fields(FormData.read(file)) == ["pin", "other"]
        results.append(editor.to_bytes())
    assert results[0] == results[1]
    assert sha(results[0]) == FILLED_SHA256
    fields = {f.name: f.value for f in PdfReader(results[0]).fields()}
    assert fields == {"name": "Bob", "notes": "one\rtwo\r\nthree", "pin": "1234", "agree": "Yes", "news": "Yes", "size": "L",
                      "country": "", "color": "Green", "auto": "Fits the box"}


def form(fields, more=()):
    objects = [f"<</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[{fields}]>>>>", "<</Type/Pages/Kids[3 0 R]/Count 1>>",
               "<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 100]>>", *more]
    body = "".join(f"{i} 0 obj {o} endobj\n" for i, o in enumerate(objects, 1))
    return PdfReader(f"%PDF-1.7\n{body}trailer <</Root 1 0 R>>".encode("latin-1"))


def test_what_is_left_out():
    reader = form("<</FT/Tx/T(a)/V 4 0 R>><</FT/Tx/T(b)/V(x)/Ff 4>><</FT/Btn/Ff 65536/T(c)>><</FT/Sig/T(d)>>"
                  "<</FT/Tx/V(nameless)>><</FT/Tx/T(a)/V(again)>><</T(e)/V(x)>>",
                  ["<</Length 4>>stream\nlong\nendstream"])
    assert reader.form_data().values == {"a": ("long",)}  # a value can be a stream


def test_a_check_box_without_appearances():
    reader = form("4 0 R", ["<</FT/Btn/T(a)/Subtype/Widget/Rect[0 0 9 9]>>"])
    data = FormData({"a": "On"})
    editor = Editor(reader)
    assert editor.set_fields(data) == []
    field = PdfReader(editor.to_bytes()).fields()[0]
    assert field.value == "On" and field.dictionary["AS"].value == "On"


def test_a_font_is_for_text():
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document()
    page = doc.add_page()
    page.add_text_field("name", 10, 10, 90, 20)
    page.add_checkbox("agree", 10, 40)
    editor = Editor(PdfReader(doc.to_bytes()))
    assert editor.set_fields(FormData({"name": "Hello", "agree": "Yes"}), font) == []
    assert b"/FontFile2" in editor.to_bytes()


def test_refusals():
    for data in (b"", b"text", b"%PDF-1.4", b"<svg/>", b"<xfdf>", b"%FDF-1.2\n1 0 obj<<>>endobj trailer<</Root 1 0 R>>",
                 b"<xfdf><fields>" + b"<field name='a'>" * 200 + b"</field>" * 200 + b"</fields></xfdf>"):
        with pytest.raises(PdfSyntaxError):
            FormData.read(data)
    flat = (SAMPLES / "flat.fdf").read_bytes().replace(b"/utf_8", b"/Shift_JIS")
    with pytest.raises(PdfUnsupportedError, match="Shift_JIS"):
        FormData.read(flat)
    assert FormData.read(flat.replace("Zoë 日本".encode(), b"Zoe")).values["person.name"] == ("Zoe",)
    for bad in ("\x01", "\ufffe"):
        data = FormData({"a": bad})
        with pytest.raises(ValueError, match="XML has no way"):
            data.to_xfdf()
        assert FormData.read(data.to_fdf()).values == {"a": (bad,)}
    with pytest.raises(ValueError):
        FormData({"": "x"}).to_fdf()


def test_nothing_outside_is_read():
    """No DTD is read: entities stay as they are written."""
    data = FormData.read(b'<!DOCTYPE xfdf [<!ENTITY a "aaaa"><!ENTITY b SYSTEM "file:///etc/passwd">]>'
                         b'<xfdf><fields><field name="x"><value>&a;&b;</value></field></fields></xfdf>')
    assert data.values == {"x": ("&a;&b;",)}


def test_shared_values_are_bounded():
    """Small files can give very many fields the same long value, or very long names."""
    start = time.perf_counter()
    fields = b"".join(b"<</T(a%d)/V 2 0 R>>" % i for i in range(2000))
    file = b"%%FDF-1.2\n1 0 obj<</FDF<</Fields[%s]>>>>endobj 2 0 obj(%s)endobj trailer<</Root 1 0 R>>"
    data = FormData.read(file % (fields, b"x" * 100_000))
    assert len(data.values) == 2000
    for write in (data.to_fdf, data.to_xfdf):
        with pytest.raises(ValueError, match="longer than"):
            write()
    names = b'<field name="%s">' % (b"n" * 5000) * 100
    with pytest.raises(PdfSyntaxError, match="too long names"):
        FormData.read(b"<xfdf><fields>" + names + b'<field name="a"/>' * 1000 + b"</field>" * 100 + b"</fields></xfdf>")
    # Kids that share their kids: each is read once.
    kids = b"".join(b"%d 0 obj<</T(k)/Kids[%d 0 R %d 0 R]>>endobj\n" % (i, i + 1, i + 1) for i in range(2, 50))
    tree = b"%FDF-1.2\n1 0 obj<</FDF<</Fields[2 0 R]>>>>endobj\n" + kids + b"50 0 obj<</T(z)/V(q)>>endobj trailer<</Root 1 0 R>>"
    assert len(FormData.read(tree).values) == 1
    assert time.perf_counter() - start < 10
