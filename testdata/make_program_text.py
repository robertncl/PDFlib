"""Makes program-text.txt: small pages whose fonts have no ToUnicode map and no
encoding, so that their text is only in the font programs, and that text. The
programs are built here byte by byte from their specifications (Adobe Technical
Note 5176 for CFF, and the OpenType specification), without using this library.
The format is that of page-text.txt, and all three test suites read it. Only the
work that the programs count as is the library's own number: it has to be the
same in the three languages.

Run from the repository root: python testdata/make_program_text.py
"""

import zlib
from pathlib import Path

HEAD = """\
# Made by make_program_text.py. Small pages whose text is only in the programs of their fonts, and that text, the same in
# Python, Java and .NET. The format is that of page-text.txt, and "! number" is the work that the programs count as.
"""

MAC_A, MAC_EACUTE, MAC_FI = 36, 101, 192  # A, É and fi: numbers in the standard Macintosh order of glyphs


def u16(*values: int) -> bytes:
    return b"".join((v & 0xFFFF).to_bytes(2, "big") for v in values)


def u32(*values: int) -> bytes:
    return b"".join(v.to_bytes(4, "big") for v in values)


# -- CFF ---------------------------------------------------------------------------------

def index(items, size=1) -> bytes:
    """The items, and before them where they are, in at least ``size`` bytes each."""
    offsets = [1]
    for item in items:
        offsets.append(offsets[-1] + len(item))
    if not items:
        return u16(0)
    size = max(size, (offsets[-1].bit_length() + 7) // 8)
    return u16(len(items)) + bytes([size]) + b"".join(o.to_bytes(size, "big") for o in offsets) + b"".join(items)


def cff(glyphs, charset, encoding, strings=(), cids=False) -> bytes:
    """A font of empty glyphs. The charset and the encoding are bytes, or the number of a predefined one."""
    chars = index([b"\x0e"] * glyphs, 2)
    head = b"\1\0\4\1" + index([b"X"])

    def top(*offsets) -> bytes:
        registry = b"".join(b"\x1d" + u32(v) for v in (391, 392, 0)) + b"\x0c\x1e" if cids else b""
        italic = b"\x8b\x1e\xe2\x1c\x3f\x0c\x02"  # 0 and -.21E3 as ItalicAngle: a number in two forms
        return registry + italic + b"".join(b"\x1d" + u32(o) + bytes([op]) for o, op in zip(offsets, (15, 16, 17)))

    at = len(head + index([top(0, 0, 0)]) + index(strings) + index([]))
    offsets, data = [], b""
    for part in charset, encoding, chars:
        offsets.append(part if isinstance(part, int) else at + len(data))
        data += b"" if isinstance(part, int) else part
    return head + index([top(*offsets)]) + index(strings) + index([]) + data


# -- TrueType and OpenType ---------------------------------------------------------------

def sfnt(tables, kind=b"\0\1\0\0", at=0) -> bytes:
    head, data = kind + u16(len(tables), 0, 0, 0), b""
    for tag, table in tables.items():
        head += tag.encode() + u32(0, at + 12 + 16 * len(tables) + len(data), len(table))
        data += table + bytes(-len(table) % 4)
    return head + data


def cmap(**subtables) -> bytes:
    """Subtables by platform and encoding, as in p3e1."""
    head, data = u16(0, len(subtables)), b""
    for key, subtable in subtables.items():
        head += u16(int(key[1]), int(key[3:])) + u32(4 + 8 * len(subtables) + len(data))
        data += subtable
    return head + data


def format0(codes) -> bytes:
    return u16(0, 262, 0) + bytes(codes.get(code, 0) for code in range(256))


def format4(*segments) -> bytes:
    """(first code, last code, glyph of the first) or (first code, glyphs)."""
    segments = [*segments, (0xFFFF, 0xFFFF, 0)]
    count, glyphs, offsets, deltas = len(segments), b"", [], []
    for i, segment in enumerate(segments):
        listed = segment[1] if len(segment) == 2 else ()
        offsets.append(2 * (count - i) + len(glyphs) if listed else 0)
        deltas.append(0 if listed else segment[2] - segment[0])
        glyphs += u16(*listed)
    lasts = [s[0] + len(s[1]) - 1 if len(s) == 2 else s[1] for s in segments]
    body = u16(2 * count, 0, 0, 0, *lasts, 0, *(s[0] for s in segments), *deltas, *offsets) + glyphs
    return u16(4, 6 + len(body), 0) + body


def format6(first, glyphs) -> bytes:
    return u16(6, 10 + 2 * len(glyphs), 0, first, len(glyphs), *glyphs)


def format12(*groups) -> bytes:
    """(first code, last code, glyph of the first)."""
    return u16(12, 0) + u32(16 + 12 * len(groups), 0, len(groups)) + b"".join(u32(*group) for group in groups)


def post(*names) -> bytes:
    """The names of the glyphs, or their numbers in the Macintosh order."""
    own = [name for name in names if isinstance(name, bytes)]
    numbers = [258 + own.index(name) if isinstance(name, bytes) else name for name in names]
    return u32(0x20000) + bytes(28) + u16(len(names), *numbers) + b"".join(bytes([len(n)]) + n for n in own)


# -- the cases ---------------------------------------------------------------------------

def data(program: bytes) -> str:
    return "<</Filter/ASCIIHexDecode>> stream " + program.hex().upper() + ">"


def packed(program: bytes) -> str:
    return "<</Filter[/ASCIIHexDecode/FlateDecode]>> stream " + zlib.compress(program, 9).hex().upper() + ">"


def simple(program: int, kind="TrueType", entries="") -> str:
    return f"<</Type/Font/Subtype/{kind}/BaseFont/X/FontDescriptor<</FontFile2 {program} 0 R>>{entries}>>"


def composite(program: int, kind="CIDFontType2", entries="") -> str:
    return (f"<</Type/Font/Subtype/Type0/Encoding/Identity-H/DescendantFonts[<</Subtype/{kind}{entries}"
            f"/FontDescriptor<</FontFile2 {program} 0 R>>>>]>>")


def shown(*strings) -> str:
    """Each string in the next font, and on a line of its own."""
    return "stream BT 20 TL " + " T* ".join(f"/F{i} 9 Tf {string} Tj" for i, string in enumerate(strings)) + " ET"


DAMAGED = "<</Filter/FlateDecode>> stream no"  # a program that cannot be decoded, and counts as 2^20

# What each is about, the objects, the text, and the work.
CASES = [
    ("Type 1: its own encoding, for what the PDF does not say", {
        20: simple(30, "Type1"),
        21: simple(30, "Type1", "/Encoding<</Differences[1/B]>>"),
        22: simple(30, "Type1", "/Encoding/WinAnsiEncoding"),
        23: simple(30, "Type1", "/Encoding/Nonsense"),
        30: "stream %!PS-AdobeFont-1.0: X 7 dict begin /EncodingScheme 5 def /Encoding 256 array 0 1 255 "
            "{1 index exch /.notdef put} for dup 1 /alpha put dup 8#102/f_i put dup 16#43 /uni0416 put "
            "dup 68 /g7 put dup 69 /.notdef put dup 256 /x put dup 70 exch /x put readonly def dup 71 /x put",
        5: shown("<01 42 43 44 45 46 47>", "<01 42>", "<01 42>", "<01 42>"),
    }, "αfiЖDEFG\nBfi\nB\nαfi", 144),
    ("Type 1: StandardEncoding, a list of names, and none of these", {
        20: simple(30, "Type1"), 21: simple(31, "Type1"), 22: simple(32, "Type1"), 23: simple(33, "Type1"),
        30: "stream /Encoding StandardEncoding def",
        31: "stream /Encoding[/A/alpha /.notdef 5 /beta]def",
        32: "stream /Encoding ISOLatin1Encoding def dup 39 /A put",
        33: "stream /Encoding 256 array dup 36#9 /A put dup 37#9 /B put dup 1#0 /C put dup -9 /D put dup 9#9 /E put "
            "dup 9.0 /F put dup 123456789 /G put dup #9 /H put",
        5: shown("<27 60 AE>", "<00 01 02 03 04>", "<27>", "<09>"),
    }, "’‘ﬁ\nAαβ\n’\nA", 329),
    ("CFF: names of glyphs, from the font and from the standard strings, and codes for them", {
        20: simple(30, "Type1"), 21: simple(30, "Type1", "/Encoding<</Differences[1/Z]>>"),
        # Glyphs: A, aacute, own names; codes 1 to 4, and 9 and 10 for glyphs by their names.
        30: data(cff(5, b"\0" + u16(34, 200, 391, 392), b"\x80\4\1\2\3\4\2\x09" + u16(391) + b"\x0a" + u16(1),
                     [b"f_f_i", b"g5"])),
        5: shown("<01 02 03 04 09 0A 41>", "<01 02>"),
    }, "Aáffiffi A\nZá", 75),
    ("CFF: codes and names in ranges", {
        20: simple(30, "Type1"), 21: simple(31, "Type1"),
        30: data(cff(9, b"\1" + u16(34) + b"\3" + u16(66) + b"\x09", b"\1\2\x10\2\x20\7")),
        31: data(cff(300, b"\2" + u16(1) + u16(500), b"\1\1\1\xff")),
        5: shown("<10 11 12 13 20 21 22 23 24 25>", "<01 22 5F 95 E5>"),
    }, "ABCDabcd%\n A~ß!", 770),
    ("CFF: predefined encodings and charsets, which count only if the font can have all their glyphs", {
        20: simple(30, "Type1"), 21: simple(31, "Type1"), 22: simple(32, "Type1"), 23: simple(33, "Type1"),
        30: data(cff(3, 0, 0)), 31: data(cff(3, 0, b"\0\2\x41\x42")),
        32: data(cff(229, 0, b"\0\2\x41\x42")), 33: data(cff(229, 1, b"\0\2\x41\x42")),
        5: shown("<27 41>", "<41 42>", "<41 42>", "<41 42>"),
    }, "’A\nAB\n !\nAB", 563),
    ("TrueType: codes from F000 on, of glyphs with a character, a name, or neither", {
        20: simple(30), 21: simple(30, "TrueType", "/Encoding<</Differences[65/Z]>>"),
        22: simple(30, "TrueType", "/Encoding/MacRomanEncoding"), 23: simple(31),
        # Code: glyph F041: 1, F042: 2, F043: 3, F044: 4, 0041: 9, 0045: 5; glyph: character 1: 0416, 2: E000, 5: 05D0.
        30: data(sfnt({"cmap": cmap(p3e0=format4((0x41, 0x41, 9), (0x45, 0x45, 5), (0xF041, 0xF044, 1)),
                                    p1e0=format0({0x41: 5, 0x46: 5}),
                                    p3e1=format4((0x416, 0x416, 1), (0x5D0, 0x5D0, 5), (0xE000, 0xE000, 2))),
                       "post": post(0, b"nonsense", b"alpha", MAC_EACUTE, b"g4")})),
        # Codes from F100 on, and from F300 on, which do not count.
        31: data(sfnt({"cmap": cmap(p3e0=format4((0xF141, 0xF141, 1), (0xF342, 0xF342, 1)), p3e1=format4((97, 97, 1)))})),
        5: shown("<41 42 43 44 45 46>", "<41 42>", "<41 8E>", "<41 42>"),
    }, "ЖαÉDאF\nZα\nAé\naB", 181),
    ("TrueType: codes of the Macintosh, and characters by them if there are no others", {
        20: simple(30), 21: simple(31), 22: simple(32),
        30: data(sfnt({"cmap": cmap(p1e0=format0({0x41: 1, 0x8E: 2, 0xCA: 3, 0x05: 4, 0x20: 3}))})),
        31: data(sfnt({"cmap": cmap(p1e0=format6(0x8D, (1, 2, 3)), p0e3=format4((0x3B1, 0x3B3, 1)))}, b"true")),
        32: data(sfnt({"cmap": cmap(p1e0=format0({0x41: 1})), "post": post(0, 0)})),
        5: shown("<41 8E CA 05>", "<8D 8E 8F 90>", "<41>"),
    }, "Aé \nαβγ\nA", 1252),
    ("TrueType: codes that its program does not have are of WinAnsiEncoding, or of StandardEncoding if it is nonsymbolic", {
        20: simple(30), 21: "<</Type/Font/Subtype/TrueType/BaseFont/X/FontDescriptor<</Flags 32>>>>",
        22: "<</Type/Font/Subtype/TrueType/BaseFont/X/Encoding<</Differences[1/A]>>/FontDescriptor<</Flags 4>>>>",
        23: "<</Type/Font/Subtype/Type1/BaseFont/X/FontDescriptor<</Flags 4>>>>",
        30: data(sfnt({"cmap": cmap(p3e1=format4((65, 65, 1)))})),
        5: shown("<27 60 E9>", "<27 60 E9>", "<27 60 E9 01>", "<27 60 E9>"),
    }, "'`é\n’‘Ø\n'`éA\n’‘Ø", 69),
    ("composite: the characters of glyphs, in segments with a difference and with a list", {
        20: composite(30), 21: composite(31), 22: composite(32), 23: composite(33),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x41, 0x43, 1), (0x3B1, (9, 0, 8)), (0x4E00, 0x4E01, 0x1FFFF)))})),
        31: data(sfnt({"cmap": cmap(p3e10=format12((0x61, 0x62, 5), (0x1F600, 0x1F601, 1)), p3e1=format4((0x62, 0x62, 1)))})),
        32: data(sfnt({"cmap": cmap(p0e1=format6(0x5D0, (3, 0, 1)))})),
        33: data(sfnt({"cmap": cmap(p3e4=format4((0x41, 0x41, 1)), p0e4=format12((0x42, 0x42, 1)))})),
        5: shown("<0001 0002 0003 0008 0009 000A FFFF 0000>", "<0001 0002 0005>", "<0003 0001>", "<0001>"),
    }, "ABCγα 一\n😀😁a\nגא\nB", 16671),
    ("composite: the first character of a glyph, but no control code, and no radical if there is another one", {
        20: composite(30),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x09, 0x09, 1), (0x20, 0x20, 2), (0x7F, 0x7F, 1), (0xA0, 0xA0, 2),
                                                 (0xB5, 0xB5, 3), (0x3BC, 0x3BC, 3), (0x2F00, (4, 5, 4, 6)),
                                                 (0x4E00, 0x4E00, 4), (0xD800, 0xD800, 7), (0xE000, 0xE000, 6),
                                                 (0xFFFD, 0xFFFE, 8)))})),
        5: shown("<0001 0002 0003 0004 0005 0006 0007 0008 0009>"),
    }, " µ一⼁⼃ \uFFFD", 97),
    ("composite: names of glyphs, characters for private use as they are, and those of the Macintosh", {
        20: composite(30), 21: composite(31), 22: composite(32), 23: composite(33),
        30: data(sfnt({"cmap": cmap(p3e0=format4((0xF041, 0xF043, 1)), p1e0=format0({0x41: 5})),
                       "post": post(0, MAC_A, b"uni05D0", b"g3", MAC_FI, b".notdef")})),
        31: data(sfnt({"cmap": cmap(p1e0=format0({0x41: 1, 0x8E: 2}))})),
        32: data(sfnt({"post": post(0, b"alpha")})),
        33: data(sfnt({"post": u32(0x30000) + bytes(28), "cmap": cmap(p3e1=format4())})),
        5: shown("<0001 0002 0003 0004 0005 0006>", "<0001 0002>", "<0001 0002>", "<0001>"),
    }, "Aא\uF043ﬁ\nAé\nα", 819),
    ("composite: glyphs by a map of the PDF, whose numbers count if it can be read", {
        20: composite(30, entries="/CIDToGIDMap 31 0 R"), 21: composite(30, entries="/CIDToGIDMap/Identity"),
        22: composite(30, entries="/CIDToGIDMap 32 0 R"), 23: composite(30, "CIDFontType0", "/CIDToGIDMap 31 0 R"),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x41, 0x45, 1)))})),
        31: data(u16(1, 3, 0, 5) + b"\0"), 32: DAMAGED,
        5: shown("<0000 0001 0002 0003 0004 0005>", "<0001 0002>", "<0001>", "<0001>"),
    }, "AC E\nAB\nA", 1048650),
    ("composite: the names of a CFF font, and the CIDs of one that has them", {
        20: composite(30, "CIDFontType0"), 21: composite(31, "CIDFontType0"), 22: composite(32, "CIDFontType0"),
        23: composite(32), 24: composite(33, "CIDFontType0"),
        30: data(cff(3, b"\0" + u16(34, 391), 0, [b"gamma"])),
        31: data(cff(3, b"\0" + u16(34, 391), 0, [b"Adobe", b"Identity"], cids=True)),
        # Glyph 1 is CID 7, glyph 2 is CID 9, and their characters are A and B.
        32: data(sfnt({"CFF ": cff(3, b"\1" + u16(7) + b"\0" + u16(9) + b"\0", 0, [b"Adobe", b"Identity"], cids=True),
                       "cmap": cmap(p3e1=format4((0x41, 0x42, 1)))}, b"OTTO")),
        33: data(sfnt({"CFF ": cff(3, 0, 0, [b"Adobe", b"Identity"], cids=True),
                       "cmap": cmap(p3e1=format4((0x41, 0x42, 1)))}, b"OTTO")),
        5: shown("<0001 0002 0003>", "<0001 0022>", "<0007 0009 0001>", "<0001 0002 0007>", "<0001 0002>"),
    }, "Aγ\nAB\nAB\nAB", 8478),
    ("composite: the program counts before the character collection, and that for what the program does not say", {
        20: composite(30, entries="/CIDSystemInfo<</Ordering(Japan1)>>"),
        21: composite(31, entries="/CIDSystemInfo<</Ordering(Japan1)>>"),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x3B1, 0x3B1, 34)))})), 31: DAMAGED,
        5: shown("<0022 0023>", "<0022>"),
    }, "αB\nA", 1048653),
    ("a collection of TrueType fonts: the first one", {
        20: composite(30),
        30: data(b"ttcf" + u32(0x10000, 2, 20, 0) + sfnt({"cmap": cmap(p3e1=format4((0x41, 0x42, 1)))}, at=20)),
        5: shown("<0001 0002>"),
    }, "AB", 70),
    ("programs that end too early, and segments that are not in order: what is there before counts", {
        20: composite(30), 21: composite(31), 22: composite(32), 23: composite(33), 24: simple(34, "Type1"),
        30: data(sfnt({"cmap": cmap(p3e1=format6(0x41, (1, 2, 3))[:-2])})),
        31: data(sfnt({"cmap": cmap(p3e10=format12((0x41, 0x43, 1), (0x42, 0x44, 7), (0x20, 0x21, 5))[:-4])})),
        32: data(sfnt({"cmap": cmap(p3e10=format12((0x41, 0x43, 1), (0x42, 0x44, 7), (0x20, 0x21, 5), (0x50, 0x52, 0xFFFE)))})),
        33: data(sfnt({"cmap": cmap(p3e1=format4((0x41, (1, 2))))[:-2], "post": post(0, 0, 0, b"alpha", b"beta")[:-2]})),
        34: data(cff(3, b"\0" + u16(34, 35), b"\0\4\1\2\3\4")),
        5: shown("<0001 0002 0003>", "<0001 0003 0009>", "<0001 0003 0009 0005 FFFE FFFF>", "<0001 0002 0003 0004>", "<01 02 03>"),
    }, "AB\nACD\nACD PQ\nA α\nAB", 16748),
    ("limits: 131,072 codes and segments of a cmap table", {
        20: composite(30), 21: composite(31),
        # The first groups count as 131,003, so of the last one its start and 68 codes are left.
        30: data(sfnt({"cmap": cmap(p3e10=format12((0x100, 0xFEE7, 1), (0x10000, 0x1FDE7, 1), (0x20000, 0x203E7, 1),
                                                   (0x30000, 0x30063, 65001)))})),
        31: data(sfnt({"cmap": cmap(p3e10=format12((0x20, 0x10FFFF, 0)))})),
        5: shown("<0001 FDE8 FDE9 FE2C FE2D>", "<0001 0021 5000 FFFD FFFF>"),
    }, "Āﻧ\U00030000\U00030043\n!A倠\U0001001D\U0001001F", 229389),
    ("limits: 256 tables, 256 cmap subtables, 65,536 bytes of an encoding, and 127 of a name", {
        20: composite(30), 21: composite(31), 22: composite(32), 23: composite(33), 24: simple(34, "Type1"),
        25: simple(35, "Type1"), 26: simple(36, "Type1"),
        30: packed(sfnt({**{f"{i:04}": b"" for i in range(255)}, "cmap": cmap(p3e1=format4((0x41, 0x41, 1)))})),
        31: packed(sfnt({**{f"{i:04}": b"" for i in range(256)}, "cmap": cmap(p3e1=format4((0x42, 0x42, 1)))})),
        32: packed(sfnt({"cmap": cmap(**{f"p9e{i}": b"" for i in range(255)}, p3e1=format4((0x43, 0x43, 1)))})),
        33: packed(sfnt({"cmap": cmap(**{f"p9e{i}": b"" for i in range(256)}, p3e1=format4((0x44, 0x44, 1)))})),
        34: packed(b"/Encoding 256 array" + b" " * (65536 - 24) + b"dup 1 /E put dup 1 /F put"),
        35: data(f"/Encoding[/{'x' * 126} /{'x' * 127} /x.{'x' * 125} /x.{'x' * 126}]".encode()),
        36: data(cff(3, b"\0" + u16(391, 392), b"\0\2\1\2", [b"G." + b"x" * 125, b"H." + b"x" * 126])),
        5: shown("<0001>", "<0001>", "<0001>", "<0001>", "<01>", "<00 01 02 03>", "<01 02>"),
    }, "A\nC\nE\nx\nG", 2969),
    ("limits: work for the programs of a page, which is not reached", {
        **{20 + i: composite(31 + i) for i in range(7)}, 27: composite(30),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x41, 0x41, 1)))})), **{31 + i: DAMAGED for i in range(7)},
        5: shown(*["<0001>"] * 8),
    }, "A", 7 * 2**20 + 69),
    ("limits: work for the programs of a page, which is reached before the last one", {
        **{20 + i: composite(31 + i) for i in range(8)}, 28: composite(30, entries="/CIDSystemInfo<</Ordering(Japan1)>>"),
        30: data(sfnt({"cmap": cmap(p3e1=format4((0x3B1, 0x3B1, 34)))})), **{31 + i: DAMAGED for i in range(8)},
        5: shown(*["<0001>"] * 8, "<0022>"),
    }, "A", 8 * 2**20),
]


def main() -> None:
    lines = [HEAD]
    for title, objects, text, work in CASES:
        lines.append(f"= {title}\n")
        lines += [f"{number} {entry}\n" for number, entry in objects.items()]
        escaped = "".join(c if c.isprintable() else "\\n" if c == "\n" else f"\\u{ord(c):04X}" for c in text)
        lines += [f"> {escaped}\n", f"! {work}\n\n"]
    lines[-1] = lines[-1].rstrip("\n") + "\n"
    Path(__file__).with_name("program-text.txt").write_text("".join(lines), "utf-8", newline="\n")


if __name__ == "__main__":
    main()
