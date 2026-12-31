"""Form fields kept with the pages that are merged, split or picked."""

import hashlib
import io
import time
from pathlib import Path

import pypdf
import pytest

from pdflib import Assembler, Document, Editor, PdfReader, Signer, merge, split
from pdflib.objects import PdfDictionary
from test_shared_objects import pdf, refs, stream
from test_signatures import CERTS, KEY, TIME, contract

DATA = Path(__file__).resolve().parents[2] / "testdata"
FIELDS = (DATA / "form-fields.pdf").read_bytes()

# The same documents in the Java and .NET suites.
SHA256 = {
    "merged": "bf2938e52264d109caa2d4e60a38955eb76c171cb97418d37f0c8ddbc8bb3697",
    "picked": "543a7263855c3d30627566de39f14eb3b3700675366731dfd456707a70a34e16",
    "shown": "07dfb4a3195d65253580d249a4aab242cf16fb20dbbc01c9c553b7c47c458857",
    "split": "79728d208663fac25d53d8d84463bedae91fe6705f394ca7872cfdfc2fabafa2",
}


def built(name: str) -> bytes:
    first, second = PdfReader(FIELDS), PdfReader(FIELDS)
    out = Assembler()
    if name == "merged":
        return merge([first, second])
    if name == "picked":
        out.add_pages(first, [2, 0])
        out.add_pages(second, [0, 1])
    elif name == "shown":
        out.add_pages(first, [0], forms=False)
        out.add_pages(first, [1])
        out.add_pages(second, forms=False)
    elif name == "split":
        return b"".join(split(first))
    return out.to_bytes()


@pytest.mark.parametrize("name", ["merged", "picked", "shown", "split"])
def test_same_in_every_language(name):
    assert hashlib.sha256(built(name)).hexdigest() == SHA256[name]


def fields(data):
    return {f.name: (f.value, [w.page for w in f.widgets]) for f in PdfReader(data).fields()}


def form(reader):
    return reader.resolve(reader.catalog["AcroForm"])


def test_merged():
    data = built("merged")
    one = {"name": ("Ann", [0]), "choice": ("1", [0, 1, 2]), "group.first": ("1", [0]), "group.inner.second": (None, [1]),
           "group.inner.third": ("3", [2]), "unsigned": (None, [1])}
    # The second document's fields have new names. The signed one is no field any more, and no page has "nowhere".
    two = {f"{name.split('.')[0]}_2" + "".join(f".{part}" for part in name.split(".")[1:]): (value, [p + 3 for p in pages])
           for name, (value, pages) in one.items()}
    assert fields(data) == {**one, **two}
    reader = PdfReader(data)
    d = form(reader)
    assert list(d) == ["Fields", "DR", "CO", "NeedAppearances", "SigFlags"] and d["SigFlags"].value == 1
    # They share the standard font, and each has its own of the embedded ones. Nothing uses the font Unused.
    assert list(d["DR"]["Font"]) == ["Helv", "My Font", "My Font_2"]
    by_name = {f.name: f.dictionary for f in reader.fields()}
    # What a field had from the form dictionary itself is written in it.
    assert by_name["name_2"]["DA"].value == b"0 g /Helv 0 Tf" and by_name["name_2"]["Q"].value == 1
    group = reader.resolve(by_name["group_2.first"]["Parent"])
    assert group["DA"].value == b"/My#20Font_2 9 Tf 1 0 0 rg" and group["Q"].value == 2
    order = [reader.resolve(ref)["T"].to_text() for ref in d["CO"]]
    assert order == ["third", "name", "first", "third", "name_2", "first"]
    assert b"PPKLite" not in data and b"XFA" not in data


def test_other_readers_see_the_fields():
    found = pypdf.PdfReader(io.BytesIO(built("merged")), strict=True).get_fields()
    assert {"name", "name_2", "choice", "choice_2", "group.first", "group_2.first", "group_2.inner.third"} <= set(found)
    assert found["name_2"]["/V"] == "Ann" and found["group_2.inner.third"]["/V"] == "3"


def test_only_the_widgets_of_the_pages():
    data = built("picked")
    assert fields(data) == {
        "name": ("Ann", [1]), "choice": ("Off", [1, 0]), "group.first": ("1", [1]), "group.inner.third": ("3", [0]),
        "name_2": ("Ann", [2]), "choice_2": ("1", [2, 3]), "group_2.first": ("1", [2]), "group_2.inner.second": (None, [3]),
        "unsigned": (None, [3])}
    reader = PdfReader(data)
    first, second = (reader.resolve(ref) for ref in form(reader)["Fields"][1:5:3])
    # The options and the states, called by their place, are those of the buttons that are left.
    assert [o.to_text() for o in first["Opt"]] == ["red", "blue"] and [o.to_text() for o in second["Opt"]] == ["red", "green"]
    states = [list(reader.resolve(reader.resolve(kid)["AP"]["N"])) for kid in first["Kids"]]
    assert states == [["0", "Off"], ["1", "Off"]]


def test_pages_without_their_fields():
    data = built("shown")
    assert fields(data) == {"choice": ("0", [1]), "group.inner.second": (None, [1]), "unsigned": (None, [1])}
    reader = PdfReader(data)
    for page, count in ((0, 4), (1, 5), (2, 4), (3, 5), (4, 3)):
        annots = [reader.resolve(a) for a in reader.pages[page]["Annots"]]
        assert len(annots) == count and all(isinstance(a, PdfDictionary) for a in annots)
    out = Assembler()
    out.add_pages(PdfReader(FIELDS), forms=False)
    assert "AcroForm" not in PdfReader(out.to_bytes()).catalog


def test_split():
    parts = [fields(part) for part in split(PdfReader(FIELDS))]
    assert parts == [
        {"name": ("Ann", [0]), "choice": ("Off", [0]), "group.first": ("1", [0])},
        {"choice": ("0", [0]), "group.inner.second": (None, [0]), "unsigned": (None, [0])},
        {"choice": ("Off", [0]), "group.inner.third": ("3", [0])}]


def test_filling_the_result():
    editor = Editor(PdfReader(built("merged")))
    editor.set_field("name", "Bea")
    editor.set_field("name_2", "Cem")
    editor.set_field("choice_2", "2")
    found = fields(editor.to_bytes())
    assert (found["name"][0], found["name_2"][0], found["choice"][0], found["choice_2"][0]) == ("Bea", "Cem", "1", "2")


def test_a_signature_is_left_behind():
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), rect=(72, 560, 220, 60), time=TIME)
    signed = PdfReader(editor.to_bytes())
    reader = PdfReader(merge([signed]))
    assert reader.signatures() == [] and [f.name for f in reader.fields()] == [f.name for f in signed.fields()][:-1]
    # The page shows it as before.
    look = [reader.resolve(a) for a in reader.pages[0]["Annots"]][-1]
    assert reader.resolve(reader.resolve(look["AP"])["N"]).data and "V" not in look and "T" not in look


def test_new_names():
    def named(*names):
        doc = Document()
        page = doc.add_page()
        for i, name in enumerate(names):
            page.add_text_field(name, 72, 700 - 30 * i, 100, 20, name)
        return PdfReader(doc.to_bytes())

    data = merge([named("a", "a_2"), named("a", "b"), named("a", "a_4", "b_2"), named("b")])
    assert {name: value for name, (value, _) in fields(data).items()} == {
        "a": "a", "a_2": "a_2", "a_3": "a", "b": "b", "a_5": "a", "a_4": "a_4", "b_2": "b_2", "b_3": "b"}


def test_damaged_forms():
    # Fields that lead back to themselves, share their kids, or are pages.
    data = pdf({5: "<</T(a)/FT/Tx/Kids[6 0 R 5 0 R]>>", 6: "<</Subtype/Widget/Rect[0 0 9 9]/Parent 6 0 R/Kids[5 0 R 6 0 R]>>",
                7: "<</T(b)/FT/Tx/Kids[6 0 R]>>"},
               "/AcroForm<</Fields[5 0 R 7 0 R 10 0 R 99 0 R 3 5 0 R]/DA 7/DR[]/CO[5 0 R 5 0 R]>>", page="/Annots[6 0 R 6 0 R]")
    reader = PdfReader(merge([PdfReader(data)]))
    assert [(f.name, [w.page for w in f.widgets]) for f in reader.fields()] == [("a", [0])]
    assert len(form(reader)["CO"]) == 1

    # The pages of a document that share their fields.
    data = pdf({5: f"[{refs(100, 150)}]", **{100 + i: f"<</Subtype/Widget/Rect[0 0 9 9]/FT/Tx/T(f{i})>>" for i in range(50)}},
               "/AcroForm<</Fields 5 0 R>>", pages=3, page="/Annots 5 0 R")
    assert all(len(PdfReader(part).fields()) == 50 for part in split(PdfReader(data)))


@pytest.mark.parametrize("options, look", [
    ("[(" + "x" * 100_000 + ")(b)]", "<</N<</0 7 0 R/Off 7 0 R>>>>"),
    ("[(a)(b)]", "<</N<</0 7 0 R/Off 7 0 R>>/D[" + "1 " * 50_000 + "]>>"),
    ("[(a)(b)]", "<</N<</0 7 0 R/Off[" + "1 " * 50_000 + "]>>>>"),
    ("[(a)(b)]", "<</N<</0 7 0 R/" + "x" * 100_000 + " 7 0 R>>>>")])
def test_buttons_that_lose_widgets_do_not_copy_what_they_share(options, look):
    # 200 buttons of two widgets, one on the page, with the same options and looks.
    objects = {5: options, 6: look, 7: "<</Subtype/Form/BBox[0 0 1 1]/Length 0>>\nstream\n\nendstream"}
    for n in range(1000, 1600, 3):
        objects[n] = f"<</T(b{n})/FT/Btn/Ff 32768/Opt 5 0 R/Kids[{n + 1} 0 R {n + 2} 0 R]>>"
        objects[n + 1] = f"<</Subtype/Widget/Rect[0 0 9 9]/AS/0/AP 6 0 R/Parent {n} 0 R>>"
        objects[n + 2] = f"<</Subtype/Widget/Rect[0 0 9 9]/Parent {n} 0 R>>"
    data = pdf(objects, f"/AcroForm<</Fields[{' '.join(f'{n} 0 R' for n in range(1000, 1600, 3))}]>>",
               page=f"/Annots[{' '.join(f'{n} 0 R' for n in range(1001, 1600, 3))}]")
    out = merge([PdfReader(data)])
    assert len(out) < 2 * len(data) and len(PdfReader(out).fields()) == 200


def test_splitting_a_large_form_is_quick():
    widgets = {1000 + i: f"<</Subtype/Widget/Rect[0 0 9 9]/FT/Tx/T(f{i})/V(x)>>" for i in range(20_000)}
    pages = {10 + p: f"<</Type/Page/Parent 2 0 R/Annots[{' '.join(f'{1000 + i} 0 R' for i in range(p, 20_000, 500))}]>>"
             for p in range(500)}
    reader = PdfReader(pdf({**widgets, **pages}, f"/AcroForm<</Fields[{refs(1000, 21_000)}]>>", pages=500))
    start = time.perf_counter()
    parts = split(reader)
    assert time.perf_counter() - start < 10
    assert len(parts) == 500 and len(PdfReader(parts[7]).fields()) == 40


def test_the_picture_of_a_signature():
    """Some viewers do not draw a widget that has no field, so it becomes a stamp if it has an appearance."""
    sig = "/V<</Type/Sig/Filter/Adobe.PPKLite/Contents<00>/ByteRange[0 0 0 0]>>"
    widget = "<</Type/Annot/Subtype/Widget/Rect[9 9 99 30]/F 132/DA(/Helv 0 Tf)/MK<</BG[1]>>"
    source = PdfReader(pdf({
        20: f"{widget}/FT/Sig/T(a){sig}/AP<</N 30 0 R>>>>", 21: f"{widget}/FT/Sig/T(b){sig}>>",
        22: f"<</FT/Sig/T(c){sig}/Kids[23 0 R]>>", 23: f"{widget}/Parent 22 0 R/AP<</N 30 0 R>>>>",
        24: f"{widget}/FT/Sig/T(d)/AP<</N 30 0 R>>>>", 30: stream("/Subtype/Form/BBox[0 0 9 9]", "0 0 9 9 re f")},
        "/AcroForm<</Fields[20 0 R 21 0 R 22 0 R 24 0 R]>>", page="/Annots[20 0 R 21 0 R 23 0 R 24 0 R]"))
    editor = Editor(PdfReader(pdf({})))
    editor.insert_pages(0, source)
    for data in (merge([source]), split(source, 1)[0], editor.to_bytes()):
        reader = PdfReader(data)
        assert [a.subtype for a in reader.annotations(0)] == ["Stamp", "Widget", "Stamp", "Widget"]
        first = reader.resolve(reader.resolve(reader.pages[0]["Annots"])[0])
        assert sorted(first) == ["AP", "F", "Rect", "Subtype", "Type"]
        assert [f.name for f in reader.fields()] == ["d"] and not reader.signatures()
    assert hashlib.sha256(merge([source])).hexdigest() == "da7ee5b198346fcbb0b22e88d5b1ee628142f088dd481b4115e1535dd5db2bc5"
