"""Names whose bytes are not UTF-8 (7.3.5). They are kept as they are: content streams name resources by the same bytes."""

import hashlib

import pytest

from pdflib import Editor, PdfDictionary, PdfName, PdfReader, merge
from pdflib.parser import Parser
from test_shared_objects import pdf, stream

NAMES = {  # what a name is in a file, and its value
    b"/Caf#E9": "Caf\udce9",
    b"/#CB#CE#CC#E5": "\udccb\udcce\udccc\udce5",
    b"/#C3#A9#E9": "é\udce9",
    b"/#E2#82A": "\udce2\udc82A",  # cut short
    b"/#E2#82#AC": "€",
    b"/#C0#AF": "\udcc0\udcaf",  # a long form
    b"/#ED#A0#80": "\udced\udca0\udc80",  # half of a surrogate pair
    b"/#ED#9F#BF": "\ud7ff",
    b"/#E0#9F#BF": "\udce0\udc9f\udcbf",
    b"/#F0#90#82#80": "\U00010080",
    b"/#F0#8F#BF#BF": "\udcf0\udc8f\udcbf\udcbf",
    b"/#F4#8F#BF#BF": "\U0010ffff",
    b"/#F4#90#80#80": "\udcf4\udc90\udc80\udc80",
    b"/#F0#90#82": "\udcf0\udc90\udc82",
    b"/#FF#80": "\udcff\udc80",
}

IMAGE = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray"
FILE = pdf({
    20: stream("", "q 9 0 0 9 0 0 cm /\xcb\xce\xcc\xe5 Do Q /\xc3\xa9 Do /#E9 Do"),
    21: stream(IMAGE, "a"), 22: stream(IMAGE, "b"), 23: stream(IMAGE, "c"),
    24: "<</Type/Annot/Subtype/Widget/FT/Btn/T(c)/Rect[9 9 20 20]/AS/Off/P 10 0 R/AP<</N<</\xe9 25 0 R/Off 25 0 R>>>>>>",
    25: stream("/Subtype/Form/BBox[0 0 1 1]"),
}, "/AcroForm<</Fields[24 0 R]>>",
    page="/Contents 20 0 R/Annots[24 0 R]/Resources<</XObject<</\xcb\xce\xcc\xe5 21 0 R/\xc3\xa9 22 0 R/\xe9 23 0 R>>>>")


@pytest.mark.parametrize("raw", NAMES, ids=lambda raw: raw.decode())
def test_bytes_are_kept(raw):
    name = Parser(raw).parse_object()
    assert name == PdfName(NAMES[raw])
    assert name.to_bytes() == raw


def test_two_names_stay_two_keys():
    d = Parser(b"<</#E9 1/#C3#A9 2>>").parse_object()
    assert isinstance(d, PdfDictionary) and len(d) == 2
    assert d.to_bytes() == b"<< /#E9 1 /#C3#A9 2 >>"


def test_resources_after_a_merge_and_an_edit():
    editor = Editor(PdfReader(FILE))
    editor.info.title = "t"
    for data in (merge([PdfReader(FILE)]), editor.to_bytes()):
        for name in (b"/#CB#CE#CC#E5 ", b"/#C3#A9 ", b"/#E9 "):
            assert name in data
        reader = PdfReader(data)
        assert [i.name for i in reader.images(0)] == ["\xcb\xce\xcc\xe5", "é", "é"]  # as Latin-1
        assert [i.data for i in reader.images(0)] == [i.data for i in PdfReader(FILE).images(0)]
    assert hashlib.sha256(merge([PdfReader(FILE)])).hexdigest() == "2e9eeb56cbd95c306b0dceb47cbc50d667cf738a459945b0a78054fcc2805b6c"


def test_the_state_of_a_check_box():
    assert PdfReader(FILE).fields()[0].options == ("é",)
    for value in (True, "é"):
        editor = Editor(PdfReader(FILE))
        editor.set_field("c", value)
        data = editor.to_bytes()
        assert b"/V /#E9" in data and b"/AS /#E9" in data
        assert PdfReader(data).fields()[0].value == "é"
    editor = Editor(PdfReader(FILE))
    with pytest.raises(ValueError, match="it has: é, Off"):
        editor.set_field("c", "è")
    editor.set_field("c", "é")
    assert hashlib.sha256(editor.to_bytes()).hexdigest() == "66401664fe9bd6452aaedd4c22411c4cbb2fcd77eb57946b3a84ea7565d7bec4"


def test_the_font_of_a_field():
    data = pdf({24: "<</Type/Annot/Subtype/Widget/FT/Tx/T(t)/Rect[9 9 99 30]/DA(/#46\xe9 9 Tf 0 g)>>",
                25: "<</Type/Font/Subtype/Type1/BaseFont/Courier>>"},
               "/AcroForm<</Fields[24 0 R]/DR<</Font<</F\xe9 25 0 R>>>>>>", page="/Annots[24 0 R]")
    editor = Editor(PdfReader(data))
    editor.set_field("t", "x")
    out = editor.to_bytes()
    assert b"/BaseFont /Courier" in out and b"/F#E9 9 Tf" in out and b"Helvetica" not in out
