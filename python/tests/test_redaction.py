"""Redaction: what lies in an area is taken out of the file, not just covered."""

import hashlib
import io
import re
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, Image, PdfReader
from pdflib.errors import PdfError
from pdflib.objects import PdfArray, PdfStream
from pdflib.text import extract_chunks, page_content
from test_shared_objects import pdf, stream

SAMPLE = Path(__file__).parent.parent.parent / "testdata" / "redaction" / "sample.pdf"
AREAS = [(205, 716, 75, 12), (113, 697, 31.5, 10), (200, 590, 180, 105)]

# The same bytes in the Java and .NET suites.
REDACTED_SHA256 = "48e8b5fc66e358ef88b1d5fd68ce308abbf83da85ed3ba86082de3c30d645417"
LISTED_SHA256 = "6247d5d730496476f5e22019459a2e6b333b29c5b59fbaf8455cdccccee1530b"
HIDDEN_SHA256 = "68058197f2addcac954c417b06e66f7edbdfb38b1517a06877c5a33931abd09b"


def redacted() -> bytes:
    editor = Editor(PdfReader(SAMPLE.read_bytes()))
    for area in AREAS:
        editor.page(0).redact(*area)
    return editor.to_bytes()


def all_bytes(data: bytes) -> bytes:
    """The file with every stream decoded, to look for what should be gone."""
    reader = PdfReader(data)
    out = bytearray(data)
    for obj in _objects(reader):
        if isinstance(obj, PdfStream):
            try:
                out += reader.decode_stream(obj)
            except PdfError:
                pass  # a stream that cannot be decoded holds nothing readable
    return bytes(out)


def _objects(reader):
    seen = set()
    stack = [reader.trailer]
    while stack:
        obj = stack.pop()
        if hasattr(obj, "number") and hasattr(obj, "generation"):
            if obj.number in seen:
                continue
            seen.add(obj.number)
            stack.append(reader.resolve(obj))
        elif isinstance(obj, PdfStream):
            yield obj
            stack.extend(obj.dictionary.values())
        elif isinstance(obj, dict) or hasattr(obj, "values") and not isinstance(obj, PdfStream):
            stack.extend(obj.values())
        elif isinstance(obj, (list, PdfArray)):
            stack.extend(obj)


def test_identical_across_languages():
    assert hashlib.sha256(redacted()).hexdigest() == REDACTED_SHA256


def test_what_the_content_does_not_draw_itself():
    """Patterns, soft masks, gradients, clips and annotations that hold a secret: see make_hidden.py."""
    original = SAMPLE.with_name("hidden.pdf").read_bytes()
    editor = Editor(PdfReader(original))
    for index in range(editor.page_count):
        editor.page(index).redact(50, 50, 50, 50)
    data = editor.to_bytes()
    assert hashlib.sha256(data).hexdigest() == HIDDEN_SHA256
    before, after = all_bytes(original), all_bytes(data)
    for secret in (b"SECRET", b"SEC\0\0\0RET", b"60.125", b"90.125"):  # words, a mesh, and corners of clips
        assert secret in before and secret not in after
    assert sorted(set(re.findall(rb"KEEP\d\d", after))) == sorted(set(re.findall(rb"KEEP\d\d", before)))
    reader = PdfReader(data)

    def names(page, kind):
        return set(reader.resolve(reader.resolve(reader.pages[page]["Resources"])[kind]))

    # Page 4 also paints with its first pattern before and after what is under the area.
    assert names(3, "Pattern") == {"P0R1", "P1R1", "P2R1"}
    assert names(4, "Pattern") == {"P0", "P1R1", "P2R1"}  # a small cell that shows whole elsewhere
    assert names(5, "ExtGState") == {"G0R1", "G1"}
    assert names(7, "Shading") == {"Axial", "Steps"}
    assert len(reader.pages[9]["Annots"]) == 1


def test_originals_that_are_only_named_leave_the_file():
    """The resources of other pages, forms and fonts name what a page drew: see make_listed.py."""
    original = SAMPLE.with_name("listed.pdf").read_bytes()
    editor = Editor(PdfReader(original))
    for index in [*range(0, 30, 2), 29]:
        editor.page(index).redact(0, 0, 200, 200)
    data = editor.to_bytes()
    assert hashlib.sha256(data).hexdigest() == LISTED_SHA256
    words = [sorted(set(re.findall(rb"(?:SECRET|KEEP)\d\d", all_bytes(d)))) for d in (original, data)]
    assert len(words[0]) == 16 and words[1] == [word for word in words[0] if word.startswith(b"KEEP")]


def test_text_is_removed_and_the_rest_keeps_its_place():
    original = PdfReader(SAMPLE.read_bytes())
    before = {c.text: (c.x, c.y) for c in extract_chunks(original, original.pages[0])}
    reader = PdfReader(redacted())
    chunks = extract_chunks(reader, reader.pages[0])
    texts = [c.text for c in chunks]
    assert texts == ["Name: John Smith, SSN", "Kerned", "words", "Next line via quote: hid", "Spaced words with",
                     "Form text: "]
    words = next(c for c in chunks if c.text == "words")
    assert (words.x, words.y) == pytest.approx(before["words"])  # where it was
    everything = all_bytes(redacted())
    for secret in (b"123-45", b"6789", b"hidden", b"Secret note", b"inside", b"\xff\xd8"):
        assert secret not in everything
        assert secret.hex().upper().encode() not in everything
    # Page 1 and its copy of the form no longer hold "secret"; page 2 still draws the original form.
    page = reader.pages[0]
    xobjects = reader.resolve(reader.resolve(page["Resources"])["XObject"])
    drawn = b"".join(reader.decode_stream(reader.resolve(c)) for c in reader.resolve(page["Contents"]))
    drawn += reader.decode_stream(reader.resolve(xobjects["Fm1R1"]))
    for secret in (b"secret", b"4711"):
        assert secret not in drawn and secret.hex().upper().encode() not in drawn
    # Page 2 draws the original form, untouched.
    assert "secret code 4711" in reader.extract_text(1)


def test_images_paths_and_annotations():
    reader = PdfReader(redacted())
    page = reader.pages[0]
    xobjects = reader.resolve(reader.resolve(page["Resources"])["XObject"])
    blanked = reader.resolve(xobjects["Im1R1"])
    pixels = reader.decode_stream(blanked)
    sample = PdfReader(SAMPLE.read_bytes())
    original = sample.decode_stream(sample.resolve(sample.resolve(sample.resolve(sample.pages[0]["Resources"])["XObject"])["Im1"]))
    assert set(xobjects) == {"Im1R1", "Fm1R1", "Over1"}  # what is drawn no more left the resources
    # The image covers 260..320 x 560..620; the area starts at y 590: the top half of it is zeroed.
    top, bottom = pixels[: 16 * 32 * 3], pixels[16 * 32 * 3:]
    assert set(top) == {0} and bottom == original[16 * 32 * 3:]
    content = reader.decode_stream(reader.resolve(reader.resolve(page["Contents"])[1]))
    assert b"/Jp1 Do" not in content and b"BI" not in content and b"/Im1 Do" not in content
    assert b"60 600 m" not in content and b" c\n" not in content and b"60 520 m" in content
    assert b"50 500 400 90 re" in content  # the background, around the areas
    annots = [reader.resolve(a)["Subtype"].value for a in reader.resolve(page["Annots"])]
    assert annots == ["Link"]
    assert "Thumb" not in page
    pypdf.PdfReader(io.BytesIO(redacted()), strict=True).pages[0].extract_text()


def test_refusals():
    editor = Editor(PdfReader(SAMPLE.read_bytes()))
    editor.page(0).redact(*AREAS[0])
    with pytest.raises(ValueError, match="saved whole"):
        editor.to_bytes(incremental=True)
    editor.flatten_fields()
    with pytest.raises(ValueError, match="flattened and redacted"):
        editor.to_bytes()
    with pytest.raises(ValueError, match="finite"):
        Editor(PdfReader(SAMPLE.read_bytes())).page(0).redact(0, 0, float("nan"), 1)
    doc = Document()
    page = doc.add_page()
    page.add_text_field("name", 72, 700, 200, 20, value="Secret value")
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).redact(100, 690, 50, 40)
    with pytest.raises(ValueError, match="form field"):
        editor.to_bytes()


def test_no_fill_and_nothing_under_the_area():
    editor = Editor(PdfReader(SAMPLE.read_bytes()))
    editor.page(1).redact(400, 100, 50, 50, fill=None)
    out = PdfReader(editor.to_bytes())
    assert "secret code 4711" in out.extract_text(1)
    content = out.decode_stream(out.resolve(out.pages[1]["Contents"])) if not isinstance(
        out.resolve(out.pages[1]["Contents"]), PdfArray) else b""
    assert b"/Fm1 Do" in content


def test_text_of_damaged_operators_and_missing_fonts():
    # Viewers leave out the operator in the array, and show another font for the one that the page lacks.
    for content, area, left in (("[(AAA) Tj (BBB)] TJ", (42, 85, 60, 15), "AAA"),
                                ("[(AAA) Tj (BBB)] TJ", (10, 85, 25, 15), "BBB"),
                                ("(D) Tj /F9 10 Tf 20 0 Td (AAABBB) Tj", (45, 85, 2, 15), "D")):
        editor = Editor(PdfReader(pdf({5: stream("", f"BT /F0 10 Tf 20 90 Td {content} ET"),
                                       20: "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>"},
                                      page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>")))
        editor.page(0).redact(*area)
        assert PdfReader(editor.to_bytes()).extract_text(0) == left


def test_text_of_a_cjk_font_lies_where_the_widths_of_its_cids_say():
    content = "BT /F0 10 Tf 20 90 Td (AB 12345 CD) Tj ET"  # each letter is 5 wide, and not 10, as the default is
    editor = Editor(PdfReader(pdf({5: stream("", content),
                                   20: "<</Type/Font/Subtype/Type0/Encoding/90ms-RKSJ-H/DescendantFonts[<</W[231 632 500]>>]>>"},
                                  page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>")))
    editor.page(0).redact(35.5, 85, 24, 15)
    assert PdfReader(editor.to_bytes()).extract_text(0) == "AB  CD"


VERTICAL = "<004100420043004400450046> Tj"  # the letters are 10 high, each under the one before it


@pytest.mark.parametrize("font, content, area, left, written", [
    ("", VERTICAL, (44, 60.5, 4, 19), "A DEF", "[<0041> 2000 <004400450046>] TJ"),
    ("", VERTICAL, (56, 0, 20, 100), "ABCDEF", VERTICAL),  # where they would be in a horizontal line
    ("/W[66[0]]", VERTICAL, (54.5, 70.5, 3, 9), "A CDEF", "[<0041> 1000 <0043004400450046>] TJ"),
    ("/W2[66 67 -500 800 900]", VERTICAL, (41, 70.5, 3, 9), "A DEF", "[<0041> 1000 <004400450046>] TJ"),
    ("/W2[66[-500 800 900 -500 800 900]]", VERTICAL, (53, 70.5, 3, 9), "ABCDEF", VERTICAL),
    ("/DW2[880 500]", VERTICAL, (40, 109, 20, 2), "ABC", "[<004100420043> -1500] TJ"),  # from bottom to top
    ("/DW2[880 0]", VERTICAL, (40, 78, 20, 2), "", "[0] TJ"),
    ("/DW 500", "50 Tz -5 Tc " + VERTICAL, (48.6, 46, 2, 13), "AB DEF", "[<00410042> 1500 <004400450046>] TJ"),
    ("", "[<0041> 500 <00420043> -500 <0044>] TJ", (40, 66, 20, 2), "A CD", "[<0041> 1500 <0043> -500 <0044>] TJ"),
])
def test_vertical_text(font, content, area, left, written):
    editor = Editor(PdfReader(pdf({5: stream("", f"BT /F0 10 Tf 50 90 Td {content} ET"),
                                   20: "<</Type/Font/Subtype/Type0/Encoding/Identity-V/ToUnicode/Identity-H"
                                       f"/DescendantFonts[<<{font}>>]>>"},
                                  page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>")))
    editor.page(0).redact(*area)
    reader = PdfReader(editor.to_bytes())
    assert reader.extract_text(0) == left
    assert written in page_content(reader, reader.pages[0]).decode().split("\n")


def test_no_font_program_is_read():
    # Where the text lies is in the PDF, and what it says does not matter.
    reader = PdfReader(pdf({5: stream("", "BT /F0 10 Tf 20 90 Td <0101> Tj <0202> Tj ET"), 21: stream("", "/Encoding[/x/A/B]"),
                            20: "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 1/Widths[500 700]"
                                "/FontDescriptor<</FontFile 21 0 R>>>>"},
                           page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>"))
    editor = Editor(reader)
    editor.page(0).redact(31, 85, 10, 15)
    data = editor.to_bytes()
    assert not reader._programs._kept
    assert reader.extract_text(0) == "AABB" and reader._programs._kept
    assert PdfReader(data).extract_text(0) == "AA"


def test_hostile_content():
    # A form that draws itself, and deep nesting: drawn no more where they reach an area.
    doc = Document()
    doc.add_page()
    data = doc.to_bytes()
    reader = PdfReader(data)
    from pdflib.redaction import Redactor
    from pdflib.objects import PdfDictionary, PdfName, PdfReference

    added = []

    def add(obj):
        added.append(obj)
        return PdfReference(10000 + len(added))

    looping = PdfStream(b"/Me Do", PdfDictionary({"Subtype": PdfName("Form"), "BBox": [0, 0, 100, 100]}))
    resources = PdfDictionary({"XObject": PdfDictionary({"Me": looping})})
    looping.dictionary["Resources"] = resources
    redactor = Redactor(reader, [(0, 0, 50, 50)], add, lambda copied: None)
    _, changed = redactor.run(b"/Me Do", resources, (1, 0, 0, 1, 0, 0))
    assert changed is not None and len(added) <= 20
    # Garbage content: no exception.
    for junk in (b"BT ) Tj ET", b"1 2 3 re f [ (a) TJ", b"BI /W 1 ID \x00", b"q " * 1000 + b"Q" * 5):
        Redactor(reader, [(0, 0, 50, 50)], add, lambda copied: None).run(junk, PdfDictionary(), (1, 0, 0, 1, 0, 0))


def test_an_image_drawn_again_is_copied_once():
    doc = Document()
    page = doc.add_page()
    image = Image.open(Path(__file__).parents[2] / "testdata" / "adam7-rgb.png")
    for _ in range(500):
        page.draw_image(image, 100, 100, 50, 50)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).redact(90, 90, 30, 30)
    out = editor.to_bytes()
    reader = PdfReader(out)
    xobjects = reader.resolve(reader.resolve(reader.pages[0]["Resources"])["XObject"])
    assert len([n for n in xobjects if n != "Over1"]) == 1
    assert len(out) < 4 * len(doc.to_bytes()) + 10000


# A tagged page whose secrets are said again in the structure tree, property lists and elsewhere:
# the same bytes in the Java and .NET suites.
TAGGED_SHA256 = "d352fcf4d7c42deebc3b20a2f15359f916db64760cb02af0da0baec71c061971"


def tagged() -> bytes:
    editor = Editor(PdfReader(SAMPLE.with_name("tagged.pdf").read_bytes()))
    editor.page(0).redact(0, 500, 612, 300)
    return editor.to_bytes()


def test_what_repeats_the_content_goes_too():
    data = tagged()
    assert hashlib.sha256(data).hexdigest() == TAGGED_SHA256
    everything = all_bytes(data)
    assert b"SECRET" in all_bytes(SAMPLE.with_name("tagged.pdf").read_bytes())
    assert b"SECRET" not in everything
    for kept in (b"span", b"form words", b"paragraph", b"reply", b"this", b"last", b"in a form", b"list", b"inner"):
        assert b"KEEP " + kept in everything
    reader = PdfReader(data)
    section = reader.structure()[0]
    assert [e.role for e in section.children] == ["P", "Table", "Annot", "P"]
    assert reader.structure_text(section) == "KEEP span\nKEEP in a form\nKEEP last"
    (attributes,) = section.children[1].attributes  # the summary and the user properties are gone
    assert set(attributes) == {"O", "ColSpan"}
    assert section.children[2].kids == ()  # the note's object reference


def test_tagged_by_this_library():
    doc = Document()
    doc.tagged = True
    page = doc.add_page()
    with page.mark("Figure", alt="SECRET figure"):
        page.draw_rect(100, 100, 50, 50, fill=(1, 0, 0))
    with page.mark("Figure", alt="another figure"):
        page.draw_rect(100, 300, 50, 50, fill=(1, 0, 0))
    page.add_link(100, 100, 20, 20, "https://example.com/SECRET", "SECRET link")
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).redact(90, 90, 100, 100)
    data = editor.to_bytes()
    assert b"SECRET" not in all_bytes(data)
    assert [e.alt for e in PdfReader(data).structure()[0].children] == [None, "another figure", None]
