"""Push buttons, comb fields, and the scripts and calculations of fields."""

import hashlib
from pathlib import Path

import pytest

from pdflib import Action, Assembler, Document, Editor, FieldScripts, PdfReader, TrueTypeFont
from pdflib.forms import _cells

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
FORM_SHA256 = "534928774f1a037344f6be19c5c6ee325e63d751077032b1dd060bf49276800c"
FILLED_SHA256 = "5423898ae7b867c30af1dc472824e04a4a8df68f1ed755c6e61662ffb59cb76a"
DRAWN_SHA256 = "9f7a5787e3e4b52a5e8d4a6d6adb54f59b027e815260afd31546fed05318426c"


def sample() -> bytes:
    font = TrueTypeFont.open(DATA / "font-complex.ttf")
    doc = Document()
    doc.compress = False
    first, page = doc.add_page(), doc.add_page()
    money = FieldScripts.number(2, currency="$")
    page.add_text_field("price", 72, 700, 90, 20, "10", align="right", scripts=money)
    page.add_combo_box("postage", 72, 670, 90, 20, ["2.5", "5"], "2.5", editable=True,
                       scripts=money.plus(FieldScripts.range(0, 100)))
    first.add_text_field("total", 72, 640, 90, 20, "12.5", read_only=True,
                         scripts=money.plus(FieldScripts.calculation("sum", ["price", "postage"])))
    page.add_text_field("double", 72, 640, 90, 20, scripts=FieldScripts(calculate="event.value = 2;"))
    page.add_text_field("code", 72, 600, 200, 24, "AB12WiM", max_length=10, comb=True, border=(0, 0, 0.5))
    page.add_text_field("small", 72, 570, 70, 24, "iM2", max_length=10, comb=True, size=0, align="right",
                        background=(1, 1, 0.75))
    page.add_text_field("middle", 72, 540, 200, 14, "AB1", max_length=10, comb=True, size=0, align="center",
                        border=None)
    page.add_text_field("marks", 72, 510, 200, 24, "a\u0301e1", font=font, max_length=5, comb=True)
    page.add_text_field("hebrew", 72, 480, 200, 24, "\u05d0\u05b8(\u05d1)12", font=font, max_length=8, comb=True,
                        align="right")
    page.add_text_field("empty", 72, 450, 200, 24, max_length=1, comb=True)
    grey = (0.875, 0.875, 0.875)
    page.add_push_button("send", 72, 400, 90, 24, "Send", Action.submit_form("https://example.com/form", "xfdf"),
                         background=grey, tooltip="Send the form")
    page.add_push_button("clear", 180, 400, 90, 24, "Clear", Action.reset_form(["price"]), size=0, color=(1, 0, 0))
    page.add_push_button("first", 290, 400, 60, 24, "(1)", Action.go_to(first, 500), font=font, border=None)
    page.add_push_button("bare", 360, 400, 60, 24, "")
    return doc.to_bytes()


def fill(data: bytes) -> bytes:
    editor = Editor(PdfReader(data))
    editor.set_field("code", "0123456789")
    editor.set_field("small", "")
    editor.set_field("hebrew", "\u05d1\u05d0", TrueTypeFont.open(DATA / "font-complex.ttf"))
    page = editor.page(0)
    page.add_text_field("last", 72, 600, 90, 20, scripts=FieldScripts.calculation("maximum", ["total", "double"]))
    page.add_push_button("go", 72, 570, 90, 20, "Go", Action.go_to(editor.page(1)))
    return editor.to_bytes()


def draw(data: bytes) -> bytes:
    """What flattening draws for fields without appearances: here, for those in a standard font."""
    editor = Editor(PdfReader(data.replace(b"/AP ", b"/XP ")))
    editor.set_field("marks", "1")
    editor.set_field("hebrew", "1")
    editor.flatten_fields()
    return editor.to_bytes()


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def test_identical_across_languages():
    data = sample()
    assert sha(data) == FORM_SHA256
    assert sha(fill(data)) == FILLED_SHA256
    assert sha(draw(data)) == DRAWN_SHA256


def test_read_back():
    reader = PdfReader(fill(sample()))
    fields = {f.name: f for f in reader.fields()}
    assert fields["send"].kind == "button" and fields["send"].value is None
    assert fields["code"].value == "0123456789" and fields["code"].flags == 1 << 24
    order = reader.resolve(reader.resolve(reader.catalog["AcroForm"])["CO"])
    # As they were made, whatever page they are on; those of an edit after those of the file.
    assert [reader.resolve(reader.resolve(ref)["T"]).value for ref in order] == [b"total", b"double", b"last"]
    found = [(a.name, a.trigger, a.kind, a.value or a.target) for a in reader.actions() if a.name in
             ("total", "send", "clear", "first", "go")]
    assert ("total", "calculate", "JavaScript", 'AFSimple_Calculate("SUM", ["price", "postage"]);') in found
    assert ("send", "click", "SubmitForm", "https://example.com/form") in found
    assert ("go", "click", "GoTo", 1) in found


def test_scripts():
    made = [
        FieldScripts.number(),
        FieldScripts.number(0, "1234,56", " \u20ac", True),
        FieldScripts.percent(1, "1'234.56"),
        FieldScripts.date('dd "mmm" yyyy\\'),
        FieldScripts.range(-1.5, 100),
        FieldScripts.range(maximum=0.000001),
        FieldScripts.range(1_000_000),
        FieldScripts.calculation("sum", ["a.b", "\U0001f600\x7f"]),
        FieldScripts.calculation("product", ["x"]),
        FieldScripts.calculation("average", ["x"]),
        FieldScripts.calculation("minimum", ["x"]),
        FieldScripts.calculation("maximum", ["x", "y"]),
    ]
    codes = [code for s in made for code in (s.keystroke, s.format, s.validate, s.calculate) if code is not None]
    lines = (DATA / "field-scripts.txt").read_text("utf-8").splitlines()
    assert codes == [line for line in lines if not line.startswith("#")]


def test_wrong_scripts():
    for make in (
        lambda: FieldScripts(),
        lambda: FieldScripts(format=""),
        lambda: FieldScripts.number(-1),
        lambda: FieldScripts.number(11),
        lambda: FieldScripts.number(2, "1 234"),
        lambda: FieldScripts.date(""),
        lambda: FieldScripts.range(),
        lambda: FieldScripts.range(2, 1),
        lambda: FieldScripts.range(0.0000001),
        lambda: FieldScripts.range(float("nan")),
        lambda: FieldScripts.range(0, float("inf")),
        lambda: FieldScripts.calculation("median", ["x"]),
        lambda: FieldScripts.calculation("sum", []),
        lambda: FieldScripts.calculation("sum", [""]),
        lambda: FieldScripts.number().plus(FieldScripts.percent()),
    ):
        with pytest.raises(ValueError):
            make()
    page = Document().add_page()
    with pytest.raises(TypeError):
        page.add_text_field("a", 0, 0, 10, 10, scripts="event.value = 1;")
    with pytest.raises(TypeError):
        FieldScripts.calculation("sum", "price")


def test_wrong_combs_and_buttons():
    page = Document().add_page()
    for options in ({}, {"max_length": 1001}, {"max_length": 5, "multiline": True}, {"max_length": 5, "password": True}):
        with pytest.raises(ValueError, match="comb field"):
            page.add_text_field("a", 0, 0, 100, 20, comb=True, **options)
    with pytest.raises(ValueError, match="longer"):
        page.add_text_field("a", 0, 0, 100, 20, "123", max_length=2, comb=True)
    with pytest.raises(ValueError):
        page.add_push_button("a", 0, 0, 100, 20, "\u4e2d")
    with pytest.raises(ValueError, match="another document"):
        page.add_push_button("a", 0, 0, 100, 20, "x", Action.go_to(Document().add_page()))
    page.add_push_button("a", 0, 0, 100, 20, "x")
    editor = Editor(PdfReader(page.document.to_bytes()))
    with pytest.raises(ValueError, match="cannot be filled in"):
        editor.set_field("a", "y")


def test_the_length_of_a_value_is_in_characters():
    doc = Document()
    font = TrueTypeFont.open(DATA / "font.ttf")
    page = doc.add_page()
    page.add_text_field("a", 0, 0, 100, 20, "\U0001f600" * 2, font=font, max_length=2, comb=True)
    with pytest.raises(ValueError, match="longer"):
        page.add_text_field("b", 0, 0, 100, 20, "\U0001f600" * 3, font=font, max_length=2, comb=True)


def test_cells():
    assert _cells("a\u0301e1") == ["a\u0301", "e", "1"]
    # From right to left, with the brackets turned, but for the number.
    assert _cells("\u05d0\u05b8(\u05d1)12") == ["1", "2", "(", "\u05d1", ")", "\u05d0\u05b8"]


@pytest.mark.parametrize("change", [
    (b"/MaxLen 10", b"/MaxLen 2147483647"), (b"/MaxLen 10", b"/MaxLen 0"), (b"/MaxLen 10", b"/MaxLen -5"),
    (b"/MaxLen 10", b"/MaxLen [1]"), (b"/Ff 16777216", b"/Ff 16781312"), (b"/Ff 16777216", b"/Ff 16785408")])
def test_combs_of_files_that_are_none(change):
    """Without a length, with too much of it, in several lines or for a password: the text is as in any field."""
    doc = Document()
    doc.compress = False
    doc.add_page().add_text_field("a", 72, 700, 200, 20, "AB", max_length=10, comb=True)
    data = doc.to_bytes()
    assert change[0] in data
    editor = Editor(PdfReader(data.replace(*change)))  # the table of the file is wrong now, and is made anew
    editor.set_field("a", "ABC")
    reader = PdfReader(editor.to_bytes())
    drawn = reader.resolve(reader.resolve(reader.fields()[0].dictionary["AP"])["N"]).data
    assert (b"(ABC) Tj" in drawn or b"(***) Tj" in drawn) and b" l\n" not in drawn


def test_a_text_longer_than_the_comb_is_cut():
    doc = Document()
    doc.compress = False
    doc.add_page().add_text_field("a", 72, 700, 200, 20, "ABCDE", max_length=5, comb=True)
    data = doc.to_bytes().replace(b"/MaxLen 5", b"/MaxLen 3").replace(b"/AP ", b"/XP ")
    editor = Editor(PdfReader(data))
    editor.flatten_fields()
    assert "".join(PdfReader(editor.to_bytes()).extract_text(0).split()) == "ABC"


def test_pdfa():
    for add in (lambda p, f: p.add_push_button("a", 0, 0, 100, 20, "H", Action.uri("https://example.com"), font=f),
                lambda p, f: p.add_text_field("a", 0, 0, 100, 20, font=f, scripts=FieldScripts.number())):
        doc = Document()
        doc.pdfa = "2B"
        doc.info.title = "x"
        add(doc.add_page(), TrueTypeFont.open(DATA / "font.ttf"))
        with pytest.raises(ValueError, match="push buttons and scripts"):
            doc.to_bytes()


def test_merged():
    assembler = Assembler()
    assembler.add_pages(PdfReader(sample()))
    reader = PdfReader(assembler.to_bytes())
    form = reader.resolve(reader.catalog["AcroForm"])
    assert len(reader.resolve(form["CO"])) == 2
    assert [a.value for a in reader.actions() if a.trigger == "calculate"][1] == "event.value = 2;"
