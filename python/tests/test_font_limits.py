"""Fonts, CMaps and content that are small in the file and big in memory, or cheap to write and slow to look up:
what is read of them, how the work for a page is counted, and that all of it is quick."""

import random

import pytest
from fontTools.cffLib import cffStandardStrings
from fontTools.ttLib.standardGlyphOrder import standardGlyphOrder

from pdflib import PdfReader, PdfString, PdfSyntaxError
from pdflib import text as text_module
from pdflib._cmap import MAX_WORK, CMap, CodeSpaces, Ranges, code_key
from pdflib._content import MAX_OPERANDS, operations
from pdflib._encodings import CFF_NAMES, MAC_NAMES
from test_shared_objects import pdf, refs, stream


def page(content, objects, fonts=1, pages=1):
    """A file whose pages have ``content``, and as F0, F1... the objects from 20 on as fonts."""
    names = " ".join(f"/F{i} {20 + i} 0 R" for i in range(fonts))
    return PdfReader(pdf({5: stream("", content), **objects}, pages=pages,
                         page=f"/Contents 5 0 R/Resources<</Font<<{names}>>>>"))


def composite(entries, widths="[]"):
    return f"<</Type/Font/Subtype/Type0{entries}/DescendantFonts[<</W {widths}/DW 500>>]>>"


def test_ranges_find_the_first_that_holds_a_number():
    rnd = random.Random(7)
    for count in [0, 1, 2, 3, 10, 60] * 30:
        ranges = [(first, first + rnd.choice([0, 1, 5, 90])) for first in (rnd.randrange(100) for _ in range(count))]
        found = Ranges(ranges)
        for number in range(-2, 200):
            holds = [i for i, (first, last) in enumerate(ranges) if first <= number <= last]
            assert found.find(number) == (holds[0] if holds else -1)


def test_codes_of_different_sizes():
    rnd = random.Random(8)
    for _ in range(200):
        spaces, ranges = CodeSpaces(), []
        for _ in range(rnd.randrange(1, 80)):
            size = rnd.randrange(1, 5)
            low, high = (bytes(rnd.randrange(8) for _ in range(size)) for _ in range(2))
            ranges.append((low, high))
            spaces.add(low, high)
        for _ in range(50):
            data = bytes(rnd.randrange(9) for _ in range(rnd.randrange(1, 6)))
            # The size of each range, and how many of the bytes are in it before one that is not.
            having = [(len(low), next((i for i, (a, b, c) in enumerate(zip(low, data, high)) if not a <= b <= c),
                                      min(len(low), len(data)))) for low, high in ranges]
            whole = [size for size, count in having if count == size]
            most = max(count for _, count in having)
            assert spaces.size(data, 0) == min(whole or [size for size, count in having if count == most])


def test_the_last_text_and_the_first_cid_of_a_code_count():
    cmap = CMap.parse(b"3 beginbfchar <01> <0061> <02> <0062> <02> <0063> endbfchar "
                      b"2 beginbfrange <02> <05> <0041> <04> <06> [<0078> /y] endbfrange "
                      b"1 beginbfchar <05> <007A> endbfchar "
                      b"2 begincidrange <01> <04> 10 <03> <06> 20 endcidrange "
                      b"2 begincidchar <04> 30 <04> 31 endcidchar")
    assert [cmap.text(1, code) for code in range(8)] == [None, "a", "A", "B", "x", "z", None, None]
    assert [cmap.cid(code_key(1, code)) for code in range(8)] == [None, 10, 11, 12, 31, 22, 23, None]
    assert cmap.cid(code_key(2, 1)) is None  # a code of two bytes is another one


def test_a_text_has_at_most_512_bytes():
    cmap = CMap.parse(b"3 beginbfchar <01> <%s> <02> <%s> <03> /uni%s endbfchar"
                      % (b"0041" * 256, b"0041" * 257, b"0041" * 257))
    assert [cmap.text(1, code) for code in (1, 2, 3)] == ["A" * 256, None, None]


def test_a_cmap_has_at_most_262144_operations():
    block = b"100 beginbfchar " + b"".join(b"<%02X> <0041> " % i for i in range(100)) + b"endbfchar "
    cmap = CMap.parse(b"1 beginbfchar <FE> <0061> endbfchar " + block * 2700 + b"1 beginbfchar <FF> <0061> endbfchar ")
    assert cmap.text(1, 0xFE) == "a"
    assert cmap.text(1, 0xFF) is None
    assert MAX_WORK - 102 < cmap.work <= MAX_WORK  # each block is 102


def test_an_operator_has_at_most_1048576_operands():
    assert [size for *_, size in operations(b"0 " * MAX_OPERANDS + b"n n")] == [MAX_OPERANDS, 0]
    assert list(operations(b"[" + b"0 " * MAX_OPERANDS + b"] n")) == []
    assert list(operations(b"<</A[" + b"/B " * MAX_OPERANDS + b"]>> n")) == []


def test_operands_are_counted():
    found = operations(b"q 1 2 3 [4 5] /A <</B [6 [7]] /C 8>> [[[]]] x BI /W 1 /D [0 1] /H 1 ID x EI")
    assert [(op, size) for op, _, _, _, size in found] == [("q", 0), ("x", 7 + 2 + 5 + 2), ("BI", 3 + 2)]


@pytest.mark.parametrize("content, size", [
    (b") > ] { } x", 5),
    (b"(a\\n\\(b\\)(c)\r\r\nd\\\r\ne) x", 1 + 8),
    (b"/A#20B#C /D x", 2 + 2),
    (b"[(a\\n)/B#20(b\\))[(\\t)]]) (\\\\) x", 1 + 4 + 1 + 4 + 1 + 1 + 1),
    (b"<</A#20 (b\\n)/C(())>> x", 1 + 2 + 1 + 1 + 2),
    (b"[1 y ) 2 --5 >>] <</A[y]>> x", 1 + 7 + 1 + 1 + 1),  # what an array leaves out
    (b"%a\n1 %b\n %c\r\n%)>]\n2 x", 2),  # but comments do not count
])
def test_what_is_read_piece_by_piece_is_counted(content, size):
    assert [(op, found) for op, _, _, _, found in operations(content)] == [("x", size)]


def test_an_operator_has_at_most_1048576_pieces():
    for content in (b")" * (MAX_OPERANDS + 1) + b" n", b"(" + b"\\n" * MAX_OPERANDS + b") n", b"/" + b"#41" * MAX_OPERANDS + b" n",
                    b"(" * (MAX_OPERANDS // 2 + 2) + b")" * (MAX_OPERANDS // 2 + 2) + b" n"):
        assert list(operations(content)) == []
    assert [size for *_, size in operations(b"(" + b"\\n" * (MAX_OPERANDS - 1) + b") n n")] == [MAX_OPERANDS, 0]


def test_many_comments():
    content = b"%\n" * 3000 + b"1 " + b"%\n" * 3000 + b"[2 " + b"% x\r\n" * 3000 + b"3] n" + b" %" * 3000 + b"\nn"
    found = [(content[start:end], size) for _, _, start, end, size in operations(content)]
    assert [(where[:2], where[-2:], size) for where, size in found] == [(b"1 ", b" n", 4), (b"n", b"n", 0)]


def test_the_end_of_an_inline_image():
    for data in (b" EI", b"  EI", b" xEI EIx EI", b"\nEIEI EI/\nEI"):
        content = b"BI/W 1 ID" + data + b" n"
        assert [(op, end) for op, _, _, end, _ in operations(content)] == [("BI", 9 + len(data)), ("n", 11 + len(data))]
    assert [(op, end) for op, _, _, end, _ in operations(b"BI ID EIx xEI")] == [("BI", 13)]  # to the end of the content


CMAP = "2 beginbfchar <0001> <0066> <0002> <00660069006C> endbfchar 1 beginbfrange <0003> <0009> <0041> endbfrange"
FONTS = {
    20: "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding<</Differences 30 0 R>>>>",
    21: "<</Type/Font/Subtype/Type1/BaseFont/Times-Roman/Encoding<</Differences 30 0 R>>>>",
    22: composite("/Encoding/Identity-H/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"),
    23: composite("/Encoding/Identity-V/ToUnicode 31 0 R", "32 0 R/W2 34 0 R"),
    30: "[" + "65/A/B/C/D/E/F/G " * 3 + "]",
    31: stream("", CMAP),
    32: "[" + "1[500 600] 3 9 700 " * 4 + "]",
    24: composite("/Encoding 33 0 R", "32 0 R"),
    33: stream("/UseCMap 31 0 R", "1 begincidchar <0001> 5 endcidchar"),
    34: "[" + "1[-500 440 880] 3 9 -700 440 880 " * 4 + "]",
    25: composite("/Encoding/Identity-V", "32 0 R/W2 34 0 R"),
    26: "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 32 0 R>>",
    27: "<</Type/Font/Subtype/Type3/FirstChar 65/Widths 35 0 R>>",
    28: "<</Type/Font/Subtype/Type1/FirstChar 65/Widths 35 0 R>>",
    35: "[" + "500 " * 1000 + "]",
}


def test_the_work_for_a_page():
    # The same in Python, Java and .NET. Each case: the content, and what it counts as, with 1 for its operator.
    work = {
        "q": 1,
        "1 2 3 4 5 6 7 cm": 1,
        "1 2 3 4 5 6 7 8 cm": 1 + 1,
        "/P <</A [1 2 3 4 5 6 7 8 9 10 11 12 13 14]>> BDC": 1 + 2,
        "(12345678) Tj": 1,  # no font
        "/F0 9 Tf": 1 + 100 + 24 // 8,
        "/F0 9 Tf /F0 9 Tf": 1 + 100 + 24 // 8 + 1,
        "/F0 9 Tf /F1 9 Tf": 1 + 100 + 24 // 8 + 1 + 100,
        "/F2 9 Tf": 1 + 100 + (1 + 1 + 4 // 2 + 1 + 1 + 3 // 2) + 20 // 8,
        "/F2 9 Tf /F3 9 Tf": 1 + 100 + 7 + 20 // 8 + 1 + 100 + 28 // 8,  # only vertical text needs W2
        "/F3 9 Tf /F5 9 Tf": 1 + 100 + 7 + 20 // 8 + 28 // 8 + 1 + 100,
        "/F0 9 Tf (1234567) Tj": 104 + 1 + 1,
        "/F0 9 Tf (12345678) Tj": 104 + 1 + 2,
        "/F0 9 Tf [(1234) 5 (12345678) (1)] TJ": 104 + 1 + 5 // 8 + 1 + 1 + 1 + 2 + 1,
        "/F2 9 Tf <0001000200020001> Tj": 110 + 1 + 2 + 6 // 4,  # two texts of three characters
        "/F2 9 Tf /F4 9 Tf": 110 + 1 + 100 + (1 + 1 + 2 // 2) + 7,  # a CMap and the one that it is based on
        "/F6 9 Tf /F7 9 Tf": 1 + 100 + 20 // 8 + 1 + 100 + 256 // 8,  # the widths of codes say how large type is
        "/F8 9 Tf": 1 + 100,
        "/F8 9 Tf (AB\\201\\201CD\\201E) Tj": 101 + 1 + 8 // 4 + 2,  # each piece before glyphs without a text is work
        "BI /W 1 /H 1 /D [0 1 2 3 4] ID x EI": 1 + 1,
    }
    assert {content: text_module._extract(r := page(content, FONTS, 9), r.pages[0]).operations for content in work} == work


def test_too_much_work_for_a_page():
    shown = "/F0 9 Tf (" + "x" * 8_000_000 + ") Tj"
    many = {20 + i: "<</Type/Font/Subtype/Type3>>" for i in range(20_000)}
    for reader in (page(shown, FONTS), page(" ".join(f"/F{i} 9 Tf" for i in range(20_000)), many, 20_000)):
        with pytest.raises(PdfSyntaxError, match="more than 2000000 operators"):
            reader.extract_text(0)


def test_texts_of_single_codes_are_work():
    # A font of a few hundred bytes gives a text of 256 characters to a code of one byte.
    cmap = stream("", "1 begincodespacerange <00> <FF> endcodespacerange 1 beginbfchar <41> <" + "0042" * 256 + "> endbfchar")
    fonts = {20: "<</Type/Font/Subtype/Type3/ToUnicode 21 0 R>>", 21: cmap}
    assert page("BT /F0 9 Tf (" + "A" * 1_000 + ") Tj ET", fonts).extract_text(0) == "B" * 256_000
    with pytest.raises(PdfSyntaxError, match="more than 2000000 operators"):
        page("BT /F0 9 Tf (" + "A" * 100_000 + ") Tj ET", fonts).extract_text(0)


def test_widths_of_cids():
    widths = "[1[100 200] 2[300 400] 2 9 500 5 6 600 7 8 (x) 10[/x 700 99 0 R] 10 12 800 20 10 900 -5[1 2]]"
    reader = page("".join(f"BT /F0 1000 Tf <{cid:04X}> Tj ET " for cid in range(16)),
                  {20: composite("/Encoding/Identity-H/ToUnicode 21 0 R", widths),
                   21: stream("", "1 beginbfrange <0000> <000F> <0041> endbfrange")})
    assert [round(chunk.end_x) for chunk in reader.extract_chunks(0)] == [
        500, 100, 200, 400, 500, 500, 500, 500, 500, 500, 800, 700, 800, 500, 500, 500]


def test_heights_of_cids():
    heights = "[1[-100 1 2 -200 1 2] 2[-300 1 2 -400 1 2 -450 1] 2 9 -500 1 2 5 6 -600 1 2 7 8 -650 1 (x)" \
              " 10[/x 1 2 -700 1 2 -750 1 99 0 R] 10 12 -800 1 2 20 10 -900 1 2 -5[1 1 2 2 1 2] 13[-950 1] 14 14 -970 1]"
    for encoding, default in (("Identity-V", "/DW2[880 -990]"), ("Unknown-V", "/DW2[880 -990]"), ("Identity-V", "/DW2[880]"),
                              ("Identity-V", "/DW2[(x) -990]"), ("Identity-V", "/DW2 -990"), ("Identity-V", "")):
        reader = page("".join(f"BT /F0 1000 Tf <{cid:04X}> Tj ET " for cid in range(16)),
                      {20: composite(f"/Encoding/{encoding}/ToUnicode/Identity-H", f"[]{default}/W2 {heights}")})
        other = -990 if default == "/DW2[880 -990]" else -1000
        found = [other, -100, -200, -400, -500, -500, -500, -500, -500, -500, -800, -700, -800, other, other, other]
        ends = [round(chunk.end_y) for chunk in reader.extract_chunks(0)]
        assert ends == (found if encoding == "Identity-V" else [other] * 16)  # else the CIDs are not known


def test_widths_of_simple_fonts():
    font = "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar %d/Widths[100 (x) 99 0 R 400 500]/FontDescriptor<</MissingWidth 50>>>>"
    for first, widths in ((65, [100, 50, 50, 400]), (64, [50, 50, 400, 500]), (61, [500, 50, 50, 50]), (60, [50] * 4),
                          (68, [50, 50, 50, 100]), (69, [50] * 4), (-(1 << 63), [50] * 4), ((1 << 63) - 1, [50] * 4)):
        chunks = page("".join(f"BT /F0 1000 Tf ({c}) Tj ET " for c in "ABCD"), {20: font % first}).extract_chunks(0)
        assert [round(chunk.end_x) for chunk in chunks] == widths


def test_fonts_that_share_big_arrays_and_cmaps():
    count, cids = 2_000, "[" + " ".join(f"{i} {i + 50_000} {i % 1000}" for i in range(20_000)) + "]"
    fonts = {20 + i: composite("/Encoding 5000 0 R/ToUnicode 5000 0 R", "5001 0 R") for i in range(0, count, 2)}
    fonts.update({21 + i: "<</Type/Font/Subtype/Type3/FirstChar 0/Widths 5001 0 R/Encoding<</Differences 5002 0 R>>>>"
                  for i in range(0, count, 2)})
    fonts[5000] = stream("", "2 begincodespacerange <00> <7F> <8000> <FFFF> endcodespacerange " + "".join(
        f"100 beginbfrange {'<8000> <80FF> <0041>' * 100} endbfrange " for _ in range(100)))
    fonts[5001], fonts[5002] = cids, "[" + "65/A/B " * 20_000 + "]"
    content = "BT 9 TL " + " ".join(f"/F{i} 9 Tf T* {('<8002>', '(A)')[i % 2]} Tj" for i in range(count)) + " ET"
    assert page(content, fonts, count, 3).extract_text(2) == "\n".join(["C", "A"] * (count // 2))


def test_cmaps_that_are_based_on_a_big_one():
    # Each counts with what it is based on, whether that is read again or not.
    big = stream("", f"100 begincidrange {'<0000> <FFFF> 1 ' * 100}endcidrange " * 400)
    fonts = {20 + i: composite(f"/Encoding {500 + i} 0 R") for i in range(100)}
    fonts.update({500 + i: stream("/UseCMap 499 0 R", "1 begincidchar <0001> 5 endcidchar") for i in range(100)})
    for count, damaged in ((30, False), (100, True)):
        base = big if not damaged else stream("/Filter/FlateDecode", "x" * 5_000_000)
        content = "BT " + " ".join(f"/F{i} 9 Tf <0001> Tj" for i in range(count)) + " ET"
        reader = page(content, {**fonts, 499: base}, count)
        assert reader.extract_text(0) == ""
    with pytest.raises(PdfSyntaxError, match="more than 2000000 operators"):
        content = "BT " + " ".join(f"/F{i} 9 Tf <0001> Tj" for i in range(100)) + " ET"
        page(content, {**fonts, 499: big}, 100).extract_text(0)


def test_code_spaces_and_a_long_string():
    cmap = stream("", "".join(f"100 begincodespacerange {'<00000000> <FFFFFF00>' * 100} endcodespacerange " for _ in range(50))
                  + "1 begincodespacerange <000000> <FFFFFF> endcodespacerange")
    reader = page("BT /F0 9 Tf <" + "00000001" * 100_000 + "> Tj ET", {20: composite("/Encoding 21 0 R"), 21: cmap})
    assert reader.extract_text(0) == ""


def test_text_shown_many_times_nearby():
    # The width of the letter is 556, and what is at most 100 from one that counts is the same made to look bold.
    content = "BT /F0 1000 Tf " + "".join(f"1 0 0 1 {x} 90 Tm (a) Tj " for x in range(50_000)) + "ET"
    reader = page(content, {20: "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>"})
    assert reader.extract_text(0) == "a" * 496 and len(reader.extract_chunks(0)) == 50_000


def test_cmaps_are_kept_from_page_to_page():
    reader = page("", FONTS, 4, 2)
    to_unicode = reader.resolve(reader.get(22).get("ToUnicode"))
    cmap, size = reader._cmaps.get(to_unicode)
    assert cmap.text(2, 4) == "B" and size == len(CMAP)
    assert reader._cmaps.get(to_unicode)[0] is cmap
    to_unicode.data = to_unicode.data.replace(b"<0041>", b"<0051>")
    assert reader._cmaps.get(to_unicode)[0].text(2, 4) == "R"  # as its data is new


PROGRAMS = {
    20: "<</Type/Font/Subtype/Type1/BaseFont/X/FontDescriptor<</FontFile 21 0 R>>>>",
    21: stream("", "/Encoding 256 array dup 1 /A put dup 2 /alpha put def"),
}


def test_names_that_font_programs_give_by_number():
    assert list(CFF_NAMES) == cffStandardStrings and list(MAC_NAMES) == standardGlyphOrder


def test_font_programs_are_kept_from_page_to_page():
    reader = page("BT /F0 9 Tf <0102> Tj ET", PROGRAMS, 1, 3)
    assert reader.extract_text(0) == "Aα"
    file = reader.resolve(reader.get(21))
    program, work = reader._programs.get(file)
    assert (program.encoded(1, False), program.encoded(3, False)) == ("A", "")
    assert work == 53 // 32 + 11 + 1200 // 16  # bytes, words, and the memory for two names
    assert reader.extract_text(1) == "Aα" and reader._programs.get(file)[0] is program
    file.data = file.data.replace(b"/A", b"/B")
    assert reader._programs.get(file)[0].encoded(1, False) == "B"  # as its data is new
    assert reader.extract_text(2) == "Bα"


def test_fonts_that_share_a_big_program():
    # Its cmap table gives glyphs to all characters from U+0020 on, of which the first 65,535 have a number.
    program = ("000100000001000000000000 636D6170000000000000001C00000028"
               "00000001 0003000A0000000C 000C0000 0000001C 00000000 00000001 000000200010FFFF00000000 >")
    descendant = "<</Subtype/CIDFontType2/FontDescriptor<</FontFile2 1000 0 R>>>>"
    fonts = {20 + i: f"<</Type/Font/Subtype/Type0/Encoding/Identity-H/DescendantFonts[{descendant}]>>" for i in range(500)}
    content = "BT 9 TL " + " ".join(f"/F{i} 9 Tf <{i + 0x3000:04X}> Tj T*" for i in range(500)) + " ET"
    reader = page(content, {**fonts, 1000: stream("/Filter/ASCIIHexDecode", program)}, 500)
    assert reader.extract_text(0) == "\n".join(chr(i + 0x3020) for i in range(500))
    # Once 65,537 codes, 2 for its 68 bytes, and 16,446 for 4 bytes of each of 65,536 glyphs and 1,000 more.
    assert text_module._extract(reader, reader.pages[0]).program_work == 65_537 + 2 + 16_446


def test_damaged_text_strings():
    # The same in Python, Java and .NET: U+FFFD for each half of a surrogate pair on its own, and for an odd byte.
    for data, text in (("FEFF0041D8000042", "A\ufffdB"), ("FEFFD800D8000042", "\ufffd\ufffdB"), ("FEFFDC00D800DC00", "\ufffd\U00010000"),
                       ("FEFF0041D8", "A\ufffd"), ("FEFF0041D800D8", "A\ufffd\ufffd"), ("FEFFD800", "\ufffd"), ("FEFF", ""),
                       ("EFBBBF41EDA08042", "A\ufffd\ufffd\ufffdB"), ("EFBBBFEDA0", "\ufffd\ufffd"), ("EFBBBFE18041", "\ufffdA")):
        assert PdfString(bytes.fromhex(data)).to_text() == text
