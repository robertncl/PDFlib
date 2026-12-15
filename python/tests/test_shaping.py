import hashlib
import io
import random
import re
from pathlib import Path

import pypdf
from fontTools.ttLib import TTFont

from pdflib import Document, PdfReader, TrueTypeFont
from pdflib.document import wrap_text

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SHAPING_SHA256 = "6d4f0a1795edc34401c000da3eb13c01ce4f388ecc09254e807c2db79c6af9c8"

TEXT = "Waffle fifi ffi AVA To Ta Ty. yAWe"

# fontTools names the glyphs no character maps to by number (the post table has no names).
ALIASES = {"glyph00014": "f_i", "glyph00015": "f_l", "glyph00016": "f_f_i", "glyph00017": "e.alt"}


def font(name: str = "font-shaping.ttf") -> TrueTypeFont:
    return TrueTypeFont.open(DATA / name)


def names(f: TrueTypeFont, text: str) -> list[str]:
    order = TTFont(DATA / "font-shaping.ttf").getGlyphOrder()
    return [ALIASES.get(order[g], order[g]) for g in f._glyphs(text)]


def sample() -> bytes:
    doc = Document()
    page = doc.add_page()
    shaped, legacy, plain = font(), font("font-kern.ttf"), font()
    plain.ligatures = plain.kerning = False
    page.draw_text(TEXT, 72, 760, font=shaped, size=20)
    page.draw_text("AVA To fifi", 72, 730, font=legacy, size=20)
    page.draw_text(TEXT, 72, 700, font=plain, size=20)
    page.draw_text_box("To To To AVAVAV Waffle", 72, 680, width=110, font=shaped, size=20, align="right")
    return doc.to_bytes()


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SHAPING_SHA256


def test_ligatures():
    f = font()
    assert names(f, "Waffle") == ["W", "a", "f", "f_l", "e.alt"]  # e is e.alt, through an extension lookup
    assert names(f, "fifi ffi fl") == ["f_i", "f_i", "space", "f_f_i", "space", "f_l"]
    assert names(f, "f i") == ["f", "space", "i"]  # not across spaces
    assert names(f, "a") == ["a"]  # salt is not applied
    f.ligatures = False
    assert names(f, "fi") == ["f", "i"]


def test_ligature_lookups_agree_with_fonttools():
    gsub = TTFont(DATA / "font-shaping.ttf")["GSUB"].table
    lookup = gsub.LookupList.Lookup[0].SubTable[0]
    expected = {(ALIASES[lig.LigGlyph], ("f", *lig.Component)) for lig in lookup.ligatures["f"]}
    assert expected == {("f_f_i", ("f", "f", "i")), ("f_i", ("f", "i")), ("f_l", ("f", "l"))}
    assert gsub.LookupList.Lookup[1].SubTable[0].ExtSubTable.mapping == {"e": "glyph00017"}


def kerning_from_fonttools(left: str, right: str) -> int:
    """The kern feature's pair adjustment, from fontTools' reading of the GPOS."""
    gpos = TTFont(DATA / "font-shaping.ttf")["GPOS"].table
    total = 0
    for index in sorted({i for r in gpos.FeatureList.FeatureRecord if r.FeatureTag == "kern"
                         for i in r.Feature.LookupListIndex}):
        for sub in gpos.LookupList.Lookup[index].SubTable:
            sub = getattr(sub, "ExtSubTable", sub)
            if left not in sub.Coverage.glyphs:
                continue
            if sub.Format == 1:
                pairs = {r.SecondGlyph: r.Value1.XAdvance for r in sub.PairSet[sub.Coverage.glyphs.index(left)].PairValueRecord}
                if right not in pairs:
                    continue
                total += pairs[right]
            else:
                record = sub.Class1Record[sub.ClassDef1.classDefs.get(left, 0)]
                total += getattr(record.Class2Record[sub.ClassDef2.classDefs.get(right, 0)].Value1, "XAdvance", 0)
            break
    return total


def test_kerning_agrees_with_fonttools():
    f = font()
    order = TTFont(DATA / "font-shaping.ttf").getGlyphOrder()
    for left in range(1, len(order)):
        for right in range(1, len(order)):
            assert f._pair(left, right) == kerning_from_fonttools(order[left], order[right]), (order[left], order[right])
    assert f._pair(3, 5) == -160 and f._pair(4, 12) == -180 and f._pair(4, 7) == -140 and f._pair(5, 3) == -150


def test_kern_table():
    f = font("font-kern.ttf")
    table = TTFont(DATA / "font-kern.ttf")["kern"].kernTables[0].kernTable
    order = TTFont(DATA / "font-kern.ttf").getGlyphOrder()
    for left in range(1, len(order)):
        for right in range(1, len(order)):
            assert f._pair(left, right) == table.get((order[left], order[right]), 0)  # the cross-stream one is not used
    assert f.encode("fi") == f.encode("f") + f.encode("i")  # no GSUB: no ligatures


def test_widths_include_kerning():
    f = font()
    assert f.width("To", 10) == (560 + 520 - 180) / 100
    assert f.width("Waffle", 10) == (800 + 500 + 300 + 540 + 470) / 100
    assert f.kerned(f.encode("AVA")) == [f.encode("A"), 160, f.encode("V"), 150, f.encode("A")]
    assert wrap_text(f, "To To", 10, 20.5) == [f.encode("To To")]  # 20.5 points with kerning, 24.1 without
    f.kerning = False
    assert f.width("To", 10) == 10.8
    assert wrap_text(f, "To To", 10, 20.5) == [f.encode("To"), f.encode("To")]


def test_text_extracts_through_ligatures():
    data = sample()
    page = PdfReader(data).extract_text(0).split("\n")
    assert page[0] == TEXT and page[1] == "AVA To fifi" and page[2] == TEXT
    assert "".join(page[3:]).replace(" ", "") == "ToToToAVAVAVWaffle"
    assert TEXT in pypdf.PdfReader(io.BytesIO(data)).pages[0].extract_text()
    content = pypdf.PdfReader(io.BytesIO(data)).pages[0]["/Contents"].get_object().get_data()
    first = re.search(rb"\[(.*?)\] TJ", content).group(1)  # the first line, kerned
    assert b" 160 " in first and b" 150 " in first and b" 180 " in first and b" 140 " in first


def test_damaged_layout_tables_draw_without_shaping():
    original = (DATA / "font-shaping.ttf").read_bytes()
    ttf = TTFont(DATA / "font-shaping.ttf")
    rng = random.Random(11)
    for tag in ("GSUB", "GPOS"):
        offset = ttf.reader.tables[tag].offset
        length = ttf.reader.tables[tag].length
        for _ in range(300):
            data = bytearray(original)
            for _ in range(rng.randint(1, 6)):
                data[offset + rng.randrange(length)] = rng.randrange(256)
            f = TrueTypeFont(bytes(data))
            doc = Document()
            doc.add_page().draw_text_box(TEXT, 72, 700, width=200, font=f)
            doc.to_bytes()
