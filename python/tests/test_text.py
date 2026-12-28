import io
from pathlib import Path

import pytest

from pdflib import Document, PdfName, PdfReader, PdfStream, PdfSyntaxError, PdfWriter
from pdflib import _fonts as fonts_module
from pdflib import text as text_module
from pdflib._cmap import CMap, code_key
from pdflib._glyph_names import glyph_text
from pdflib.objects import PdfDictionary, PdfInteger, PdfString
from pdflib.text import TextChunk, extract_chunks, parse_content
from test_shared_objects import pdf, stream

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"

# The Java and .NET suites check the same text.
TEXT_PDF_PAGE_1 = "\n".join([
    "Line one: Łﬁ€a",
    "Kerned words",
    "’quoted‘",
    "ЖfiABC",
    "Left column Right column",
    "First",
    "Second",
    "Third",
    "Fourth",
    "In a form",
    "After image",
    "E = mc2",
    "wide spaces",
    "Rotated",
])


def test_text_pdf():
    reader = PdfReader(TESTDATA / "text.pdf")
    assert reader.extract_text(0) == TEXT_PDF_PAGE_1
    assert reader.extract_text(1) == "Second page"


def test_chunks_have_positions():
    reader = PdfReader(TESTDATA / "text.pdf")
    chunks = reader.extract_chunks(0)
    first = chunks[0]
    assert first.text == "Line one: Łﬁ€a"
    assert (first.x, first.y, first.size) == (72.0, 720.0, 12.0)
    # Text rise (4 Ts, set earlier) is part of the text state and outlasts ET; the
    # text is turned 90 degrees, so the rise moves it left.
    rotated = chunks[-1]
    assert rotated.text == "Rotated" and rotated.x == 496.0 and rotated.end_x == 496.0 and rotated.end_y > 300.0


def test_page_index_is_checked():
    reader = PdfReader(TESTDATA / "text.pdf")
    with pytest.raises(IndexError):
        reader.extract_text(2)


def test_round_trip_through_document():
    doc = Document()
    page = doc.add_page()
    page.draw_text("Hello, world", 72, 770, font="Helvetica-Bold", size=24)
    page.draw_text_box("The quick brown fox jumps over the lazy dog. Café – “quotes” €5.",
                       72, 700, width=200, font="Times-Roman", size=11)
    doc.add_page().draw_text("Page two", 72, 700, font="Courier")
    reader = PdfReader(doc.to_bytes())
    assert reader.extract_text(0) == ("Hello, world\nThe quick brown fox jumps over the lazy\n"
                                      "dog. Café – “quotes” €5.")
    assert reader.extract_text(1) == "Page two"


def test_agrees_with_pypdf():
    """pypdf, written separately, finds the same words."""
    pypdf = pytest.importorskip("pypdf")
    doc = Document()
    doc.add_page().draw_text_box("Pack my box with five dozen liquor jugs, then sail away.", 72, 700,
                                 width=150, size=12)
    data = doc.to_bytes()
    ours = PdfReader(data).extract_text(0).split()
    theirs = pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text().split()
    assert ours == theirs


def test_encrypted_file():
    reader = PdfReader(TESTDATA / "aes-256.pdf", password="user")
    assert "Secret text" in reader.extract_text(0)


def test_parse_content():
    ops = list(parse_content(b"q 1 0 0 1 72 500 cm /F1 12 Tf [(a) -20 (b)] TJ BI /W 1 /H 1 ID \x00\xff EI Q"))
    assert [op for op, _ in ops] == ["q", "cm", "Tf", "TJ", "BI", "Q"]
    assert ops[1][1] == [PdfInteger(1), PdfInteger(0), PdfInteger(0), PdfInteger(1), PdfInteger(72), PdfInteger(500)]
    assert ops[4][1][0]["W"] == PdfInteger(1)
    # Parsing stops at malformed data and keeps what came before.
    assert [op for op, _ in parse_content(b"BT (unterminated")] == ["BT"]
    assert [op for op, _ in parse_content(b"q Q ) ] } (x) Tj")] == ["q", "Q", "Tj"]


def test_cmap():
    cmap = CMap.parse(
        b"2 begincodespacerange <00> <80> <8140> <FFFF> endcodespacerange\n"
        b"1 beginbfrange <8141> <8143> [<0041> <0042>] endbfrange\n"
        b"1 beginbfrange <20> <22> <0061> endbfrange\n"
        b"1 beginbfrange <0002> <0001> <0041> endbfrange\n"  # ends before it starts: ignored
        b"1 begincidrange <8140> <817F> 633 endcidrange\n")
    data = b"\x20\x81\x41\x21"
    assert cmap.spaces.size(data, 0) == 1 and cmap.spaces.size(data, 1) == 2
    assert cmap.text(2, 0x8141) == "A" and cmap.text(2, 0x8142) == "B"
    assert cmap.text(2, 0x8143) is None  # the array is shorter than the range
    assert [cmap.text(1, c) for c in (0x20, 0x21, 0x22)] == ["a", "b", "c"]
    assert cmap.text(2, 1) is cmap.text(2, 2) is None
    assert cmap.cid(code_key(2, 0x8141)) == 634


def test_glyph_names():
    assert glyph_text("Aacute") == "Á"
    assert glyph_text("a.sc") == "a"
    assert glyph_text("uni00410042") == "AB"
    assert glyph_text("u1F600") == "\U0001F600"
    assert glyph_text("uniD800") is None
    assert glyph_text("nonsense") is None
    assert glyph_text("f_nonsense_i") == "fi" and glyph_text("_a__b_") == "ab"
    # Each glyph shown can ask again, so names have limits: 127 characters, and four parts that are not known.
    assert glyph_text("uni" + "0041" * 31) == "A" * 31 and glyph_text("uni" + "0041" * 32) is None
    assert glyph_text("a" + "_a" * 63) == "a" * 64 and glyph_text("a" + "_a" * 63 + ".") is None
    assert glyph_text("a" + "_?" * 4) == "a" and glyph_text("a" + "_?" * 5) is None
    assert glyph_text("a_uniD800_uD800_u41_?") == "a" and glyph_text("a_uniD800_uD800_u41_?_uni") is None


def _form_bomb(fan_out: int, depth: int) -> bytes:
    """Forms that each draw the next one fan_out times: fan_out ** depth draws in all."""
    writer = PdfWriter()
    previous = writer.add(PdfStream(b"BT ET", {"Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                                               "BBox": [0, 0, 1, 1]}))
    for _ in range(depth):
        previous = writer.add(PdfStream(b"/X Do " * fan_out, {
            "Type": PdfName("XObject"), "Subtype": PdfName("Form"), "BBox": [0, 0, 1, 1],
            "Resources": {"XObject": {"X": previous}}}))
    pages = writer.reserve()
    content = writer.add(PdfStream(b"/X Do"))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 1, 1],
                       "Contents": content, "Resources": {"XObject": {"X": previous}}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    return writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages}))


def test_forms_drawing_each_other_are_capped(monkeypatch):
    monkeypatch.setattr(text_module, "MAX_OPERATIONS", 10_000)
    reader = PdfReader(_form_bomb(10, 3))  # about 1,100 operators: fine
    assert reader.extract_text(0) == ""
    reader = PdfReader(_form_bomb(10, 8))  # 10**8 operators
    with pytest.raises(PdfSyntaxError, match="operators"):
        reader.extract_text(0)


def test_form_that_draws_itself_is_skipped():
    writer = PdfWriter()
    form = writer.reserve()
    writer.set(form, PdfStream(b"/Me Do", {"Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                                           "BBox": [0, 0, 1, 1], "Resources": {"XObject": {"Me": form}}}))
    pages = writer.reserve()
    content = writer.add(PdfStream(b"/Me Do"))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 1, 1],
                       "Contents": content, "Resources": {"XObject": {"Me": form}}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    reader = PdfReader(writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages})))
    assert reader.extract_text(0) == ""


def test_type3_font_matrix_scales_widths():
    writer = PdfWriter()
    font = writer.add({"Type": PdfName("Font"), "Subtype": PdfName("Type3"), "FontMatrix": [0.01, 0, 0, 0.01, 0, 0],
                       "FirstChar": 65, "Widths": [100, 100], "CharProcs": {}, "FontBBox": [0, 0, 100, 100],
                       "Encoding": {"Type": PdfName("Encoding"), "Differences": [65, PdfName("A"), PdfName("B")]}})
    pages = writer.reserve()
    content = writer.add(PdfStream(b"BT /T3 10 Tf 0 0 Td (AB) Tj ET"))
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 100, 100],
                       "Contents": content, "Resources": {"Font": {"T3": font}}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    reader = PdfReader(writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages})))
    chunk = reader.extract_chunks(0)[0]
    assert chunk.text == "AB"
    assert chunk.end_x == pytest.approx(20.0)  # two glyphs, each 100 * 0.01 * 10 points wide


def test_a_font_that_a_graphics_state_sets():
    reader = PdfReader((Path(__file__).parent.parent.parent / "testdata" / "redaction" / "hidden.pdf").read_bytes())
    chunks = extract_chunks(reader, reader.pages[6])
    assert [(c.text, c.x, c.y) for c in chunks if c.text != "SECRET11"] == [("SECRET10", 55, 80), ("KEEP10", 20, 150)]


def test_how_large_type_and_its_spaces_are():
    # The matrix of a Type 3 font may be any, so the widths of its glyphs say how large they look. In the third font
    # code 32 is another glyph, so its width is not that of a space.
    fonts = {20: "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[32 64 0 (x) 48]>>",
             21: "<</Type/Font/Subtype/Type3/FontMatrix[.0078125 0 0 .0078125 0 0]/FirstChar 32/Widths[48 96]>>",
             22: "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[875]/Encoding<</Differences[32/Lslash]>>>>",
             23: "<</Type/Font/Subtype/Type3/FontMatrix[-.0009765625 0 0 1 0 0]/FirstChar 65/Widths[64]>>"}
    content = "BT /F0 .125 Tf (AB) Tj 0 -20 Td /F1 10 Tf (!) Tj 0 -20 Td /F2 10 Tf ( ) Tj 0 -20 Td /F3 160 Tf (A) Tj ET"
    reader = PdfReader(pdf({5: stream("", content), **fonts},
                           page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R/F2 22 0 R/F3 23 0 R>>>>"))
    assert reader.extract_chunks(0) == [
        TextChunk("AB", 0, 0, 12, 0, 12, 3), TextChunk("!", 0, -20, 7.5, -20, 10, 3.75),
        TextChunk("\u0141", 0, -40, 8.75, -40, 10, 2.5), TextChunk("A", 0, -60, -10, -60, 20, 5)]


def test_glyphs_that_nothing_says_what_they_are():
    # Between pieces of text they leave a gap. A string without any other glyphs is one piece without text.
    font = "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 1/Widths[250 100]/FontDescriptor<</MissingWidth 500>>>>"
    content = "BT /F0 10 Tf (\\001AB\\001\\001C\\001) Tj 0 -20 Td (\\001\\001) Tj 0 -20 Td (A\\002B) Tj 0 -20 Td (\\002A\\001) Tj ET"
    reader = PdfReader(pdf({5: stream("", content), 20: font}, page="/Contents 5 0 R/Resources<</Font<</F0 20 0 R>>>>"))
    assert reader.extract_chunks(0) == [
        TextChunk("AB", 2.5, 0, 12.5, 0, 10, 5), TextChunk("C", 17.5, 0, 22.5, 0, 10, 5), TextChunk("", 0, -20, 5, -20, 10, 5),
        TextChunk("AB", 0, -40, 11, -40, 10, 5), TextChunk("A", 0, -60, 6, -60, 10, 5)]


def _page_with(writer: PdfWriter, contents, resources=None) -> PdfReader:
    pages = writer.reserve()
    page = writer.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 1, 1],
                       "Contents": contents, "Resources": resources or {}})
    writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    return PdfReader(writer.to_bytes(writer.add({"Type": PdfName("Catalog"), "Pages": pages})))


def test_content_bytes_are_capped(monkeypatch):
    # A form of nothing but white space has no operators to count; drawing it
    # again and again, or listing one content stream many times, must still end.
    monkeypatch.setattr(text_module, "MAX_CONTENT_BYTES", 100_000)
    writer = PdfWriter()
    form = writer.add(PdfStream(b" " * 10_000, {"Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                                                "BBox": [0, 0, 1, 1]}))
    few = _page_with(writer, writer.add(PdfStream(b"/X Do " * 5)), {"XObject": {"X": form}})
    assert few.extract_text(0) == ""
    many = _page_with(writer, writer.add(PdfStream(b"/X Do " * 50)), {"XObject": {"X": form}})
    with pytest.raises(PdfSyntaxError, match="bytes"):
        many.extract_text(0)

    writer = PdfWriter()
    spaces = writer.add(PdfStream(b" " * 10_000))
    assert _page_with(writer, [spaces] * 5).extract_text(0) == ""
    writer = PdfWriter()
    spaces = writer.add(PdfStream(b" " * 10_000))
    with pytest.raises(PdfSyntaxError, match="bytes"):
        _page_with(writer, [spaces] * 50).extract_text(0)


def test_shared_streams_are_decoded_once(monkeypatch):
    # Fonts that share a ToUnicode CMap, and a form drawn many times.
    cmap = (b"begincmap 1 begincodespacerange <00> <FF> endcodespacerange "
            b"1 beginbfchar <41> <0042> endbfchar endcmap")
    writer = PdfWriter()
    to_unicode = writer.add(PdfStream(cmap))
    fonts = {f"F{i}": {"Type": PdfName("Font"), "Subtype": PdfName("Type1"), "BaseFont": PdfName("Helvetica"),
                       "ToUnicode": to_unicode} for i in range(20)}
    form = writer.add(PdfStream(b"BT /F0 1 Tf (A) Tj ET", {"Type": PdfName("XObject"), "Subtype": PdfName("Form"),
                                                          "BBox": [0, 0, 1, 1]}))
    content = b"".join(b"BT /F%d 1 Tf %d 0 Td (A) Tj ET " % (i, 10 * i) for i in range(20)) + b"/X Do " * 20
    reader = _page_with(writer, writer.add(PdfStream(content)), {"Font": fonts, "XObject": {"X": form}})
    calls = []
    decode = reader.decode_stream
    monkeypatch.setattr(reader, "decode_stream", lambda stream: calls.append(stream) or decode(stream))
    assert reader.extract_text(0).replace(" ", "").startswith("B" * 20)
    assert len(calls) == 3  # the page, the CMap and the form


def test_glyph_memory_is_bounded(monkeypatch):
    # The fonts of a page remember the first _MAX_GLYPHS codes shown; the rest are worked out each time.
    reader = PdfReader(TESTDATA / "text.pdf")
    expected = reader.extract_chunks(0)
    monkeypatch.setattr(fonts_module, "_MAX_GLYPHS", 3)
    assert PdfReader(TESTDATA / "text.pdf").extract_chunks(0) == expected
