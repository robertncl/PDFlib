"""Flattening fields that have no appearance in the file: a viewer draws those from their values (12.7.3.3)."""

import hashlib

import pytest

from pdflib import Editor, PdfReader
from test_shared_objects import pdf, refs, stream

MK = "/MK<</BC[0 0 1]/BG[.9 1 .9]>>"
FIELDS = [  # each with /Rect, and what a viewer shows
    ("/FT/Tx/T(plain)/V(Plain value)/DA(/Helv 10 Tf 1 0 0 rg)", "Plain value"),
    ("/FT/Tx/T(right)/V(Right)/Q 2/DA(/Cour 0 Tf 0 g)" + MK, "Right"),
    ("/FT/Tx/T(lines)/V(one\\r\\ntwo\\rthree\\nfour)/Ff 4096/DA(/Helv 3 Tf 0 g)", "one two three four"),
    ("/FT/Tx/T(line)/V(tab\\tand\\r\\nend)", "tab and end"),
    ("/FT/Tx/T(secret)/V(abc)/Ff 8192", "***"),
    ("/FT/Tx/T(empty)", ""),
    ("/FT/Tx/T(framed)" + MK, ""),
    ("/FT/Tx/T(turned)/V(Turned)/MK<</R 90/BC[0]>>", "Turned"),
    ("/FT/Ch/T(combo)/Ff 131072/Opt[[(a)(First)][(b)(Second)]]/V(b)", "Second"),
    ("/FT/Ch/T(typed)/Ff 393216/Opt[(x)]/V(Typed)", "Typed"),
    ("/FT/Ch/T(same)/Ff 131072/Opt[[(a)(One)][(a)(Two)][(a)(Three)]]/V(a)/I[2]", "Three"),
    ("/FT/Ch/T(wrong)/Ff 131072/Opt[[(a)(Uno)][(b)(Due)]]/V(a)/I[1]", "Uno"),
    ("/FT/Ch/T(list)/Ff 2097152/Opt[(L0)(L1)(L2)(L3)(L4)(L5)]/V[(L1)(L3)]/TI 1/DA(/Helv 6 Tf 0 g)", "L1 L2 L3"),
    ("/FT/Btn/T(check)/AS/Yes", ""),
    ("/FT/Btn/T(unchecked)/AS/Off/V/Yes" + MK, ""),
    ("/FT/Btn/T(radio)/Ff 32768/V/r", ""),
    ("/FT/Btn/T(push)/Ff 65536/MK<</CA(Press)/BG[.8]>>", "Press"),
    ("/FT/Btn/T(icon)/Ff 65536/MK<</CA(Icon)/TP 1>>", ""),
    ("/FT/Sig/T(sig)", ""),
    ("/FT/Tx/T(hidden)/V(Hidden)/F 2", ""),
    ("/FT/Tx/T(state)/V(No state)/AP<</N<</On 90 0 R>>>>", ""),  # it has appearances, but none for its state
    ("/Parent 80 0 R/T(kid)", "Inherited"),
]


OUTDATED = [  # each with an appearance, and what a viewer shows if the form has NeedAppearances
    ("/FT/Tx/T(changed)/V(New)/AP<</N 90 0 R>>", "New"),
    ("/FT/Tx/T(same)/V(O\\tld)/DA(/Helv 9 Tf 0 g)/AP<</N 90 0 R>>", "Old"),
    ("/FT/Tx/T(letter)/V<FEFF0418>/AP<</N 91 0 R>>", "И"),
    ("/FT/Tx/T(cleared)/V()/AP<</N 90 0 R>>", ""),
    ("/FT/Tx/T(secret)/V(abc)/Ff 8192/AP<</N 92 0 R>>", "***"),
    ("/FT/Tx/T(empty)/V(Value)/AP<</N 93 0 R>>", "Value"),
    ("/FT/Tx/T(broken)/V(Broken)/AP<</N 94 0 R>>", "Broken"),
    ("/FT/Tx/T(states)/V(States)/AS/On/AP<</N<</On 90 0 R>>>>", "States"),
    ("/FT/Ch/T(combo)/Ff 131072/Opt[[(a)(Old)][(b)(Two)]]/V(a)/AP<</N 90 0 R>>", "Old"),
    ("/FT/Ch/T(other)/Ff 131072/Opt[[(a)(Old)][(b)(Two)]]/V(b)/AP<</N 90 0 R>>", "Two"),
    ("/FT/Ch/T(list)/Opt[(Old)]/V(Old)/AP<</N 90 0 R>>", "Old"),
    ("/FT/Btn/T(check)/AS/On/V/Off/AP<</N<</On 90 0 R>>>>", "Old"),
    ("/FT/Btn/T(push)/Ff 65536/MK<</CA(Press)>>/AP<</N 90 0 R>>", "Old"),
    ("/FT/Sig/T(sig)/AP<</N 90 0 R>>", "Old"),
    ("/Parent 80 0 R/T(kid)/AP<</N 90 0 R>>", "Inherited"),
]
LOOK = "/Subtype/Form/BBox[0 0 90 15]/Resources<</Font<</F 81 0 R/U 82 0 R>>>>"
LOOKS = {
    82: "<</Type/Font/Subtype/Type1/BaseFont/Own/ToUnicode 83 0 R>>", 83: stream("", "1 beginbfchar <01><0418> endbfchar"),
    90: stream(LOOK, "BT /F 8 Tf 2 4 Td (Old) Tj ET"), 91: stream(LOOK, "BT /U 8 Tf 2 4 Td <01> Tj ET"),
    92: stream(LOOK, "BT /F 8 Tf 2 4 Td (***) Tj ET"), 93: stream(LOOK), 94: stream(LOOK + "/Filter/None", "x"), 95: "true",
}


def form(fields=FIELDS, extra=None, entries=""):
    widgets = {20 + i: f"<</Type/Annot/Subtype/Widget/Rect[{10 + 95 * (i % 2)} {10 + i // 2 * 17} {100 + 95 * (i % 2)} "
                       f"{25 + i // 2 * 17}]{f[0]}>>" for i, f in enumerate(fields)}
    return PdfReader(pdf({
        **widgets, 80: f"<</T(above)/FT/Tx/V(Inherited)/Kids[{19 + len(fields)} 0 R]>>",
        81: "<</Type/Font/Subtype/Type1/BaseFont/Courier>>", 90: stream("/Subtype/Form/BBox[0 0 1 1]"), **(extra or {})},
        f"/AcroForm<</Fields[{refs(20, 19 + len(fields))} 80 0 R]/DA(/Helv 8 Tf 0 g)/DR<</Font<</Cour 81 0 R>>>>{entries}>>",
        page=f"/Annots[{refs(20, 20 + len(fields))}]"))


def flattened(reader):
    editor = Editor(reader)
    editor.flatten_fields()
    return editor.to_bytes()


def test_values_are_drawn():
    data = flattened(form())
    reader = PdfReader(data)
    assert not reader.fields() and not reader.annotations(0)
    assert sorted(reader.extract_text(0).split()) == sorted(" ".join(shown for _, shown in FIELDS).split())
    assert b"/BaseFont /Courier" in data
    assert hashlib.sha256(data).hexdigest() == "a6cb2d62a826d3c4c8f073a8bcd2f86cebebfe93d1acb8c301f5ba78b1887afd"


def test_widgets_that_are_not_seen():
    looks = "/AP<</N 90 0 R>>"
    reader = form([(f"/FT/Tx/T(f{flags})/V(v{flags})/F {flags}", "") for flags in (4, 2, 32, 36, 256)]
                  + [("/FT/Tx/F 36" + looks, ""), ("/FT/Tx/F 4" + looks, "")])
    data = flattened(reader)
    assert sorted(PdfReader(data).extract_text(0).split()) == ["v256", "v4"]
    assert data.count(b" Do Q") == 3


def test_of_inserted_pages():
    editor = Editor(PdfReader(pdf({})))
    editor.insert_pages(1, form())
    editor.flatten_fields()
    data = editor.to_bytes()
    assert PdfReader(data).extract_text(1) == PdfReader(flattened(form())).extract_text(0)
    assert hashlib.sha256(data).hexdigest() == "1db44c6c371b3d307315de8a7c2e87584be48882c184f74e7d373b3d29623259"


def test_values_that_are_streams():
    """A long text can be a stream (7.9.3)."""
    fields = [("/FT/Tx/T(x)/V 91 0 R", ""), ("/FT/Ch/Ff 131072/T(c)/Opt[[(a)(One)][(b)(Two)]]/V 92 0 R", ""), ("/FT/Tx/Parent 80 0 R", "")]
    data = flattened(form(fields, {91: stream("", "Streamed"), 92: stream("", "b")}))
    assert PdfReader(data).extract_text(0).split() == ["Inherited", "Streamed", "Two"]
    assert hashlib.sha256(data).hexdigest() == "fe61fcc2ef0c1262eaa8459477c85e8b97ffd7878dc7938bf09d837b225cee2e"


def test_a_field_filled_in_the_same_edit():
    editor = Editor(form())
    editor.set_field("plain", "New value")
    editor.flatten_fields()
    text = PdfReader(editor.to_bytes()).extract_text(0)
    assert "New value" in text and "Plain" not in text


def test_a_value_the_standard_fonts_cannot_show():
    reader = form([("/FT/Tx/T(x)/V(y)", ""), ("/Parent 80 0 R/T(kid)/V<FEFF0418>", "")])
    with pytest.raises(ValueError, match="field 'above.kid' has no appearance in the file and cannot be drawn: Helvetica"):
        flattened(reader)
    editor = Editor(reader)
    editor.set_field("above.kid", "I")
    editor.flatten_fields()
    assert PdfReader(editor.to_bytes()).extract_text(0).split() == ["y", "I"]


@pytest.mark.parametrize("field", ["/FT/Tx/V 91 0 R", "/FT/Ch/V 92 0 R", "/FT/Ch/I 92 0 R"])
def test_what_many_fields_share_is_drawn_so_often(field):
    reader = form([(field, "")] * 50, {91: f"({'a' * 200_000})", 92: f"[{'(abc)' * 150_000}]"})
    with pytest.raises(ValueError, match="too much text"):
        flattened(reader)


def test_outdated_appearances():
    """With NeedAppearances, viewers draw texts and choices from their values, whatever appearance they have."""
    for entries in ("", "/NeedAppearances false"):
        text = PdfReader(flattened(form(OUTDATED, LOOKS, entries))).extract_text(0)
        assert text.split().count("Old") == 11 and "New" not in text
    data = flattened(form(OUTDATED, LOOKS, "/NeedAppearances 95 0 R"))
    assert sorted(PdfReader(data).extract_text(0).split()) == sorted(" ".join(shown for _, shown in OUTDATED).split())
    assert hashlib.sha256(data).hexdigest() == "03bfe5051ecfbd4a4b81ce1615d4dea140e571e4283c47d51335a49b810c8a0e"
    editor = Editor(PdfReader(pdf({})))
    editor.insert_pages(1, form(OUTDATED, LOOKS, "/NeedAppearances true"))
    editor.flatten_fields()
    inserted = editor.to_bytes()
    assert PdfReader(inserted).extract_text(1) == PdfReader(data).extract_text(0)
    assert hashlib.sha256(inserted).hexdigest() == "f8ef47b5fbde8c5bd9d0c41f13d113a5900e9d2e1a8c1e14c1777b6b18bf1e0a"


def test_an_outdated_appearance_that_cannot_be_drawn():
    reader = form([("/FT/Tx/T(x)/V<FEFF0418>/AP<</N 90 0 R>>", ""), ("/FT/Tx/Parent 80 0 R", "")], LOOKS, "/NeedAppearances true")
    with pytest.raises(ValueError, match=r"field 'x' has to be drawn anew \(NeedAppearances\) and cannot be drawn: Helvetica"):
        flattened(reader)
    editor = Editor(reader)
    editor.set_field("x", "Old and new")
    editor.flatten_fields()
    assert sorted(PdfReader(editor.to_bytes()).extract_text(0).split()) == ["Inherited", "Old", "and", "new"]


def test_appearances_that_share_much_text():
    """The text of all appearances is read within the limits of one page; the rest is drawn anew."""
    reader = form([("/FT/Tx/V(Old)/AP<</N %d 0 R>>" % (100 + i), "Old") for i in range(50)], {
        **LOOKS, **{100 + i: stream("/Subtype/Form/BBox[0 0 90 15]/Resources<</XObject<</X 90 0 R/Y 96 0 R>>>>", "/Y Do /X Do")
                    for i in range(50)}, 96: stream("/Subtype/Form/BBox[0 0 1 1]", "n " * 300_000)}, "/NeedAppearances true")
    data = flattened(reader)
    assert PdfReader(data).resolve(PdfReader(data).pages[0]["Contents"]) is not None
    assert data.count(b"/Tx BMC") == 44
