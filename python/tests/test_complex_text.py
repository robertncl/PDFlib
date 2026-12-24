import hashlib
import io
import random
import struct
import time
import unicodedata
from pathlib import Path

import pypdf
import pytest
from fontTools.ttLib import TTFont

from pdflib import Document, Editor, PdfReader, Table, TrueTypeFont, _unicode
from pdflib.document import wrap_text

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
COMPLEX_SHA256 = "69f93766d90c47277bd0845b05e618cbb445380c9795d213ff023cd10a46e356"

TEXT = "لَا ملّم (12) بلا رم"


def font() -> TrueTypeFont:
    return TrueTypeFont.open(DATA / "font-complex.ttf")


def sample() -> bytes:
    doc = Document()
    page = doc.add_page()
    f = font()
    page.draw_text(TEXT, 72, 760, font=f, size=20)
    page.draw_text("ae1 a\u0301 אבּ", 72, 730, font=f, size=20)
    page.draw_text_box(TEXT + " " + "بلمهرلاملمهلملململمه" + "\nae\n" + TEXT, 72, 710, width=110, font=f, size=16,
                       align="right")
    table = Table([1, 2], font=f, size=12, align="center")
    table.add_row(["لم", "بلا رم لم مهر لام لا بلم"])
    page.draw_table(table, 300, 700, 120)
    page.add_free_text(300, 500, 100, 60, "ملم لا بلا رم لا", font=f, size=14, align="right")
    page.add_stamp(300, 400, 100, 40, "لا", font=f)
    page.add_text_field("box", 72, 300, 90, 80, "رم لا بلا\nملم لا بلم مهر", font=f, size=14, multiline=True, align="right")
    page.add_text_field("line", 72, 250, 90, 20, "لا رم", font=f, size=0)
    page.add_combo_box("choice", 72, 200, 90, 20, ["لا", "بلا"], "بلا", font=f)
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == COMPLEX_SHA256


def described(line) -> str:
    out = []
    for rise, said, parts in line._parts:
        name = "[" + " ".join(f"{ord(c):04X}" for c in said[1:]) + "]" if said else ""
        out.append(f"{rise}{name}:" + ",".join(p.hex() if isinstance(p, bytes) else str(p) for p in parts))
    return f"{line.width} " + " ".join(out)


def test_shaping_vectors():
    f = font()
    for row in (DATA / "complex-text.txt").read_text().splitlines():
        chars, expected = row.split("\t")
        text = "".join(chr(int(c, 16)) for c in chars.split(" "))
        assert described(f.line(text)) == expected, chars
        assert f.encode(text) == f.line(text).codes


def test_bidi_vectors():
    count = 0
    for row in (DATA / "bidi.txt").read_text().splitlines():
        if row.startswith("#"):
            continue
        chars, direction, base, levels, order = row.split(";")
        chars = [int(c, 16) for c in chars.split()]
        found, found_base = _unicode.levels(chars, -1 if direction == "2" else int(direction))
        assert found_base == int(base)
        found = _unicode.line_levels(chars, found, found_base)
        expected = levels.split()
        assert all(e == "x" or int(e) == g for e, g in zip(expected, found)), row
        seen = [i for start, end, level in _unicode.visual_runs(found)
                for i in (range(end - 1, start - 1, -1) if level & 1 else range(start, end))]
        assert [i for i in seen if expected[i] != "x"] == [int(i) for i in order.split()], row
        count += 1
    assert count == 652


def test_tables_agree_with_python():
    """Where Python's Unicode version has a character, it has the same properties.

    Unicode corrects a few classes now and then (U+1734 since Python 3.10's version 13), so
    those are compared with the versions near ours only. Compositions never change.
    """
    near = unicodedata.unidata_version.split(".")[0] in ("15", "16")
    names = "L R AL EN ES ET AN CS NSM BN B S WS ON LRE LRO RLE RLO PDF LRI RLI FSI PDI".split()
    for c in range(0x3000 if near else 0):
        char = chr(c)
        if unicodedata.category(char) == "Cn":
            continue
        assert names[_unicode.bidi_class(c)] == unicodedata.bidirectional(char), hex(c)
        assert _unicode.combining_class(c) == unicodedata.combining(char), hex(c)
    for (letter, mark), whole in _unicode._composed.items():
        if unicodedata.category(chr(whole)) != "Cn":
            assert unicodedata.normalize("NFC", chr(letter) + chr(mark)) == chr(whole)


def test_joining_and_order():
    f = font()
    names = TTFont(DATA / "font-complex.ttf")
    cmap = names.getBestCmap()
    glyph = {c: names.getGlyphID(n) for c, n in cmap.items()}
    codes = lambda text: list(struct.unpack(f">{len(f.encode(text)) // 2}H", f.encode(text)))  # noqa: E731
    # Not joined, a letter is as the character map has it; the line starts with the end of the text.
    assert codes("ا ر") == [glyph[ord("ر")], glyph[0x20], glyph[ord("ا")]]
    assert codes("ل\u200cا") == [glyph[ord("ا")], glyph[ord("ل")]]  # a non-joiner keeps letters apart
    assert codes("لا") != codes("ل\u200cا") and len(codes("لا")) == 1  # one ligature
    # Numbers go left to right, and brackets are mirrored.
    assert codes("ا (12)") == [glyph[c] for c in map(ord, "(12)")] + [glyph[0x20], glyph[ord("ا")]]
    # A letter and mark are the character that is both, if the font has it.
    assert codes("a\u0301") == [glyph[0xE1]]


def test_simple_text_is_as_before():
    f = font()
    assert f.line("ae 12.").glyphs == []
    assert not _unicode.is_complex("Ünïcödé — “text” 漢字 ไทย"[:20])
    doc = Document()
    doc.add_page().draw_text("ae", 72, 700, font=f)
    assert b"ActualText" not in doc.to_bytes()


def test_wrapping():
    f = font()
    text = "لا بلم رم ملم لام مهر"
    for width in (20, 30, 45, 60, 200):
        lines = wrap_text(f, text, 20, width)
        assert all(f.width(text, 20) >= 0 for _ in lines)
        for line in lines:
            assert len(line) <= 2 * 3 or f.code_width(line) * 20 / 1000 <= width + 3
    assert len(wrap_text(f, text, 20, 1000)) == 1
    assert wrap_text(f, text, 20, 1000) == [f.encode(text)]
    # Lines are made in reading order: the first line has the first words.
    assert wrap_text(f, "لا رم", 20, f.width("رم", 20) + 1) == [f.encode("لا"), f.encode("رم")]
    # A word that is cut keeps its joined forms: the pieces are those of the whole word.
    word = "ململململ"
    pieces = wrap_text(f, word, 20, 30)
    assert len(pieces) > 1 and b"".join(reversed(pieces)) == f.encode(word)
    # Marks stay with their letter.
    assert len(wrap_text(f, "رَََ", 20, 1)) == 1


def test_wrapping_takes_linear_work():
    f = font()
    start = time.perf_counter()
    wrap_text(f, "لا بلم رم ملم " * 1500, 10, 1e9)  # one line of 21,000 characters
    wrap_text(f, "لم" * 3000, 10, 40)
    assert time.perf_counter() - start < 30


def test_text_extracts_in_reading_order():
    data = sample()
    text = PdfReader(data).extract_text(0).split("\n")
    assert unicodedata.normalize("NFD", text[0]) == unicodedata.normalize("NFD", TEXT)
    assert text[1] == "ae1 a\u0301 אבּ"
    assert "لَا" in PdfReader(data).extract_text(0)  # the mark is on the first part of the ligature
    f = font()
    rng = random.Random(4)
    for _ in range(40):
        words = ["".join(rng.choice("ابلمهر") + rng.choice(["", "", "", "\u064e"]) for _ in range(rng.randint(1, 5)))
                 for _ in range(rng.randint(1, 5))]
        line = " ".join(words)
        doc = Document()
        doc.add_page().draw_text(line, 72, 700, font=f, size=rng.choice([8, 20]))
        assert PdfReader(doc.to_bytes()).extract_text(0) == line
    assert "12" in pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text()


def test_letters_in_parts_say_what_they_are():
    f = font()
    doc = Document()
    doc.add_page().draw_text("بر", 72, 700, font=f)
    data = doc.to_bytes()
    assert b"/Span <</ActualText (\xfe\xff\x06\\()>> BDC" in data
    assert PdfReader(data).extract_text(0) == "بر"


def test_actual_text_of_other_files():
    content = (b"BT /F1 12 Tf 72 700 Td /Span <</ActualText (whole)>> BDC (pa) Tj (rts) Tj EMC ( after) Tj ET "
               b"BT /F1 12 Tf 72 680 Td /P /M0 BDC /Span <</ActualText (inner)>> BDC (x) Tj EMC (y) Tj EMC (z) Tj ET")
    doc = Document()
    page = doc.add_page()
    page.draw_text("x", 0, 0)
    page.content.raw(content)
    assert PdfReader(doc.to_bytes()).extract_text(0).split("\n")[:2] == ["whole after", "inneryz"]


def test_right_to_left_lines_of_other_files():
    for text in ("السعر 1,250 ريال (خصم 10%) في 2026", "שלום לכולם, world!", "The word שלום is here", "abc 12", "10% في"):
        assert _unicode.to_logical(_unicode.to_visual(text)) == text
    assert _unicode.to_visual("אב 12") == "12 בא"


def test_redaction_removes_the_words():
    doc = Document()
    doc.add_page().draw_text("بر لا", 72, 700, font=font(), size=20)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.page(0).redact(60, 690, 200, 40)
    data = editor.to_bytes()
    assert PdfReader(data).extract_text(0) == ""
    assert b"ActualText" not in data


def test_characters_the_font_does_not_have():
    f = font()
    assert f.can_encode("لا\u200f\u200d") and not f.can_encode("لاش")
    with pytest.raises(ValueError, match="U\\+0634"):
        f.encode("لاش")
    with pytest.raises(ValueError, match="U\\+0634"):
        Document().add_page().draw_text("لاش", 72, 700, font=f)


def test_switches():
    f = font()
    joined = f.encode("لا")
    f.ligatures = False
    assert f.encode("لا") == joined  # a required ligature
    wide = f.line("رم").width
    f.kerning = False
    assert f.line("رم").width != wide


def test_fields_filled_in():
    doc = Document()
    doc.add_page().add_text_field("box", 72, 300, 90, 80, "", multiline=True)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.set_field("box", "رم لا بلا ملم لا بلم مهر", font=font())
    data = editor.to_bytes()
    assert PdfReader(data).fields()[0].value == "رم لا بلا ملم لا بلم مهر"
    # Every glyph shown is embedded: the subset has an outline for each.
    form = pypdf.PdfReader(io.BytesIO(data)).pages[0]["/Annots"][0].get_object()["/AP"]["/N"]
    resource = next(iter(form["/Resources"]["/Font"].values())).get_object()
    program = TTFont(io.BytesIO(resource["/DescendantFonts"][0].get_object()["/FontDescriptor"]["/FontFile2"].get_data()))
    shown = {struct.unpack(">H", c)[0] for line in wrap_text(font(), "رم لا بلا ملم لا بلم مهر", 12, 84)
             for c in (line[i:i + 2] for i in range(0, len(line), 2))}
    order = program.getGlyphOrder()
    assert all(program["glyf"][order[g]].numberOfContours for g in shown if g != 1)


def damaged(tag: str, seed: int) -> bytes:
    data = bytearray((DATA / "font-complex.ttf").read_bytes())
    entry = TTFont(DATA / "font-complex.ttf").reader.tables[tag]
    rng = random.Random(seed)
    for _ in range(rng.randint(1, 8)):
        data[entry.offset + rng.randrange(entry.length)] = rng.choice([0, 1, 255, rng.randrange(256)])
    return bytes(data)


def test_damaged_tables_draw_all_the_same():
    for tag in ("GSUB", "GPOS", "GDEF"):
        for seed in range(120):
            f = TrueTypeFont(damaged(tag, seed))
            doc = Document()
            doc.add_page().draw_text_box(TEXT + " a\u0301e1", 72, 700, width=60, font=f)
            PdfReader(doc.to_bytes()).extract_text(0)


def test_layout_tables_that_repeat_themselves():
    """Every script record leads to one script, whose features all have the same many lookups."""
    count = 8000
    script_list = struct.pack(">H", count) + b"".join(struct.pack(">4sH", b"%04d" % (i % 10000), 2 + 6 * count)
                                                      for i in range(count))
    script_list += struct.pack(">HH", 4, 0) + struct.pack(">HHH", 0, 0xFFFF, 1000) \
        + b"".join(struct.pack(">H", i) for i in range(1000))
    features = struct.pack(">H", 1000) + struct.pack(">4sH", b"liga", 2 + 6000) * 1000
    features += struct.pack(">HH", 0, 2000) + bytes(4000)
    script_at = 10 + len(features)
    table = struct.pack(">HHHHH", 1, 0, script_at, 10, 10 + len(features) - 4) + features + script_list
    font_file = TTFont(DATA / "font-shaping.ttf")
    tables = {tag: font_file.reader[tag] for tag in font_file.reader.keys()}
    tables["GSUB"] = table
    from pdflib.truetype import _assemble
    f = TrueTypeFont(_assemble({tag.encode(): data for tag, data in tables.items()}, 0x00010000))
    start = time.perf_counter()
    f.encode("fi")
    assert time.perf_counter() - start < 5


def words(*values: int) -> bytes:
    return struct.pack(f">{len(values)}H", *values)


def substitutions(lookups: int, lookup: bytes) -> bytes:
    """A GSUB table whose ``ccmp`` feature has the same lookup many times."""
    table = words(1, 0, 10, 30, 42 + 2 * lookups) + words(1) + b"DFLT" + words(8, 4, 0, 0, 0xFFFF, 1, 0)
    table += words(1) + b"ccmp" + words(8, 0, lookups, *range(lookups))
    return table + words(lookups, *[2 + 2 * lookups] * lookups) + lookup


# Each asks for much more work than a run of text may take, from few bytes.
@pytest.mark.parametrize("table", [
    # subtables that all replace a glyph with the same 65535 glyphs
    substitutions(1, words(2, 0, 30000, *[60006] * 30000) + words(1, 1030, 512, *[1040] * 512)
                  + words(2, 1, 0, 0xFFFF, 0) + words(0xFFFF) + bytes(131070)),
    # subtables that cover none of the glyphs
    substitutions(15, words(1, 0, 30000, *[60006] * 30000) + words(1, 6, 0) + words(1, 1, 0xFFFF)),
    # reverse chaining that covers none of the glyphs
    substitutions(30000, words(8, 0, 1, 8) + words(1, 6, 0) + words(1, 1, 0xFFFF)),
], ids=["sequences", "subtables", "reverse"])
def test_work_is_limited(table):
    from pdflib.truetype import _assemble
    font_file = TTFont(DATA / "font-complex.ttf")
    tables = {tag.encode(): font_file.reader[tag] for tag in font_file.reader.keys()}
    tables[b"GSUB"] = table
    f = TrueTypeFont(_assemble(tables, 0x00010000))
    start = time.perf_counter()
    Document().add_page().draw_text("لا بلم مهر", 72, 700, font=f)
    assert time.perf_counter() - start < 5
    assert f._tables_for_shaping()[1].damaged
