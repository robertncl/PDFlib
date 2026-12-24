import hashlib
import io
import random
import struct
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pypdf
import pytest
from fontTools.ttLib import TTFont

from pdflib import Document, PdfReader, TrueTypeFont, _unicode
from pdflib._shaping import Paragraph
from pdflib._syllables import syllables
from pdflib.document import wrap_text

DATA = Path(__file__).resolve().parents[2] / "testdata"

# Built the same way in the Java and .NET suites.
SYLLABLES_SHA256 = "1c42bb9f02e06a808f3a68db45e32f0c37237714ec22bdea2ebb633f2f5e982d"

LINES = [
    "क्षि र्कं त्न क़ त्र",  # Devanagari
    "র্ক ক্ব ক্য কে কো",  # Bengali
    "ರ್ಕ ಕ್ತ ಕಿ",  # Kannada
    "ക്ര ക്യ കൊ ല്ക",  # Malayalam
    "క్త కై ర్‍క",  # Telugu
    "ක්‍ර ර්‍ක කො",  # Sinhala
    "ស្ត្រ ម្ម កើ កោ",  # Khmer
    "င်္က ကြ ကေ က္တ",  # Myanmar
    "น้ำ เก่ำ",  # Thai
]


def font() -> TrueTypeFont:
    return TrueTypeFont.open(DATA / "font-syllables.ttf")


def sample() -> bytes:
    doc = Document()
    page = doc.add_page()
    f = font()
    for i, text in enumerate(LINES):
        page.draw_text(text, 72, 760 - 30 * i, font=f, size=20)
    page.draw_text_box(" ".join(LINES), 72, 460, width=130, font=f, size=16)
    page.draw_text_box("क्षिर्कंत्नक़त्रक्षिर्कंत्न", 300, 460, width=60, font=f, size=16)
    return doc.to_bytes()


def names(text: str) -> list[str]:
    order = TTFont(DATA / "font-syllables.ttf")
    f = font()
    codes = f.encode(text)
    glyphs = struct.unpack(f">{len(codes) // 2}H", codes)
    characters = {order.getGlyphID(n): f"{c:X}" for c, n in order.getBestCmap().items()}
    return [characters.get(g, "*") for g in glyphs]


def test_identical_across_languages():
    assert hashlib.sha256(sample()).hexdigest() == SYLLABLES_SHA256


def test_vectors():
    f = font()
    count = 0
    for row in (DATA / "syllables.txt").read_text().splitlines():
        chars, expected = row.split("\t")
        text = "".join(chr(int(c, 16)) for c in chars.split(" "))
        out = []
        line = f.line(text)
        for rise, said, parts in line._parts:
            name = "[" + " ".join(f"{ord(c):04X}" for c in said[1:]) + "]" if said else ""
            out.append(f"{rise}{name}:" + ",".join(p.hex() if isinstance(p, bytes) else str(p) for p in parts))
        assert f"{line.width} " + " ".join(out) == expected, chars
        count += 1
    assert count == 405


def test_order_and_forms():
    assert names("\u0915\u093f") == ["*", "915"]  # the sign for i goes before its letter, in a form for that place
    assert names("\u0930\u094d\u0915") == ["915", "*"]  # ra above goes after it
    assert names("\u0915\u094d\u0937") == ["*"]  # a ligature
    assert names("\u0915\u094d\u200c\u0937") == ["915", "94D", "937"]  # but not over a non-joiner
    assert names("\u0915\u094d\u200d\u0937") == ["*", "937"]  # and a joiner asks for the half form
    assert names("\u09b0\u09cb") == ["*", "9B0", "9BE"]  # a sign on both sides, at the start of a word
    assert names("\u1780\u17d2\u179a") == ["*", "1780"]  # Khmer ro under a letter goes before it
    assert names("\u1000\u103c\u1031") == ["1031", "*", "1000"]
    assert names("\u0e01\u0e48\u0e33") == ["E01", "E4D", "E48", "E32"]  # the ring goes under the tone
    assert names("\u093f") == ["*", "25CC"]  # a sign alone is on a circle


def test_text_is_extracted_in_its_own_order():
    f = font()
    doc = Document()
    for text in LINES:
        doc.add_page().draw_text(text, 72, 700, font=f, size=20)
    data = doc.to_bytes()
    reader = PdfReader(data)
    without = str.maketrans("", "", "\u200c\u200d")
    for i, text in enumerate(LINES):
        assert reader.extract_text(i).translate(without) == text.translate(without)
    assert len(pypdf.PdfReader(io.BytesIO(data)).pages) == len(LINES)


def test_lines_break_between_syllables():
    f = font()
    text = "क्षिर्कंत्नक़त्रक्षिर्कंत्न"
    starts = {start for start, _, _ in syllables([ord(c) for c in text], "deva")}
    paragraph = Paragraph(f, text)
    assert {i for i in range(1, len(text)) if paragraph.can_break(i)} == starts - {0}
    assert len(wrap_text(f, text, 20, 1)) == len(starts)
    # Thai vowel signs stay with the letters they are written before and after.
    paragraph = Paragraph(f, "\u0e01\u0e32\u0e01\u0e48\u0e33\u0e01")
    assert [paragraph.can_break(i) for i in range(1, 6)] == [False, True, False, False, True]


def test_syllables():
    def cut(text: str, script: str) -> list[str]:
        return [text[a:b] + ("" if whole else "!") for a, b, whole in syllables([ord(c) for c in text], script)]

    assert cut("\u0915\u094d\u0937\u093f\u0924", "deva") == ["\u0915\u094d\u0937\u093f", "\u0924"]
    assert cut("\u0915\u094d\u200c\u0937", "deva") == ["\u0915\u094d\u200c", "\u0937"]
    assert cut("\u093f\u0915", "deva") == ["\u093f!", "\u0915"]
    assert cut("\u1780\u17d2\u179a\u17be\u1780", "khmr") == ["\u1780\u17d2\u179a\u17be", "\u1780"]
    assert cut("\u1021\u1004\u103a\u1039\u1002", "mymr") == ["\u1021", "\u1004\u103a\u1039\u1002"]
    assert all(b == c for script in ("deva", "khmr", "mymr") for t in ("\u094d\u200d\u200c", "\u17d2", "\u1039\u200d")
               for (_, b, _), (c, _, _) in zip(syllables([ord(x) for x in t], script), syllables([ord(x) for x in t], script)[1:]))


def test_is_complex():
    assert _unicode.is_complex("\u0915") and _unicode.is_complex("\u0e01") and _unicode.is_complex("\u1780")
    assert not _unicode.is_complex("ae \u00a0\u00d7\u25cc\u200d")


@pytest.mark.parametrize("tag", ["GSUB", "GPOS", "GDEF"])
def test_damaged_tables(tag):
    data = bytearray((DATA / "font-syllables.ttf").read_bytes())
    entry = TTFont(DATA / "font-syllables.ttf").reader.tables[tag]
    text = " ".join(LINES)
    r = random.Random(7)
    started = time.perf_counter()
    for _ in range(60):
        broken = bytearray(data)
        for _ in range(r.choice((1, 4, 30))):
            broken[entry.offset + r.randrange(entry.length)] = r.choice((0, 1, 255, r.randrange(256)))
        doc = Document()
        doc.add_page().draw_text(text, 72, 700, font=TrueTypeFont(bytes(broken)))
        assert doc.to_bytes()
    assert time.perf_counter() - started < 60


def test_long_text_is_quick():
    f = font()
    started = time.perf_counter()
    f.line("\u0915\u094d" * 4000)  # one syllable
    f.line("\u0930\u094d\u0915\u093f" * 3000)
    f.line("\u093f" * 6000)
    f.line("\u1000" + "\u1031\u102f\u1032" * 3000)
    f.line("\u0e48" * 5000 + "\u0e33" * 3000)
    assert time.perf_counter() - started < 20

def test_threads_can_share_a_font():
    f = font()
    text = " ".join(LINES)
    expected = f.line(text).codes
    with ThreadPoolExecutor(8) as pool:
        assert all(codes == expected for codes in pool.map(lambda _: f.line(text).codes, range(200)))
