"""Generates the tables for text in Chinese, Japanese and Korean fonts.

A PDF file may name a CMap that readers have to know (ISO 32000-1:2008, 9.7.5.2,
Table 118) and a character collection, without any word on what the characters
are. Text extraction then needs two tables: which character (CID) each code of a
CMap stands for, and the text of each character of a collection. This script
writes both into one compressed file, cjk.bin, which is the same in the Python,
Java and .NET packages, from Adobe's files. They are unmodified in
third_party/adobe-cmaps/cmaps.tar.xz.

cjk.bin is the length of its directory in four bytes, the directory, and the
tables, all but the length compressed with zlib. The directory is lines of words,
for a collection:

    text NAME PLACE LENGTH

and for a CMap (or the three with the encoding forms of Unicode, under the name
of the one for UTF-32: they have the same characters):

    cmap NAME COLLECTION SPACES UNDEFINED BASE PLACE LENGTH

where SPACES are its code space ranges, UNDEFINED is the CID for codes below 32
and BASE is another CMap, of which the table has just the differences ("-" is
none). PLACE counts from the end of the directory. A table is unsigned 32-bit
numbers, of which the lowest bytes come first, then the next higher ones, and so
on, as they compress better so. For the ranges of a CMap they are, one after the
other for all ranges:

- how many codes there are between the range and the one before it,
- how many codes the range has after its first,
- the CID of its first code, less the one that would follow the range before it,
  as an even number if that is not negative (2n), else an odd one (-2n - 1), and
  1 more than that; 0 for codes that have no CID, unlike in the base.

For a collection they are the number of its CIDs and, for each, its character
less the one that would follow the one before, written like a CID above; 0 if it
has no text. Numbers from 0x110000 up are not characters, but count the texts of
more than one, which come last, each with a 0 after it.

It also writes testdata/cjk-tables.txt, with which the tests of each language
check that they read the tables as Adobe's files have them.

Run from the repository root:  python3 tools/gen_cjk.py
"""

import hashlib
import os
import re
import struct
import tarfile
import unicodedata
import zlib

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOURCE = os.path.join(ROOT, "third_party", "adobe-cmaps", "cmaps.tar.xz")
FILES = ("python/src/pdflib/cjk.bin", "java/src/main/resources/io/github/robertncl/pdflib/cjk.bin",
         "dotnet/src/PdfLib/cjk.bin")
CHECKS = "testdata/cjk-tables.txt"

# The collections, with the CMap that has the most characters of Unicode for each.
COLLECTIONS = {"Japan1": "UniJIS-UTF32-H", "GB1": "UniGB-UTF32-H", "CNS1": "UniCNS-UTF32-H",
               "Korea1": "UniKS-UTF32-H", "KR": "UniAKR-UTF32-H"}

# CMaps that are much like another one. The -V ones are based on their -H ones.
SIMILAR = {
    "UniJIS-UCS2-H": "UniJIS-UTF32-H", "UniJIS2004-UTF32-H": "UniJIS-UTF32-H", "UniJISX0213-UTF32-H": "UniJIS-UTF32-H",
    "UniJISX02132004-UTF32-H": "UniJIS2004-UTF32-H", "UniJIS-UCS2-HW-H": "UniJIS-UCS2-H",
    "UniJISPro-UCS2-V": "UniJIS-UCS2-V", "UniJISPro-UCS2-HW-V": "UniJIS-UCS2-HW-V",
    "UniGB-UCS2-H": "UniGB-UTF32-H", "UniCNS-UCS2-H": "UniCNS-UTF32-H", "UniKS-UCS2-H": "UniKS-UTF32-H",
    "90ms-RKSJ-H": "RKSJ-H", "90msp-RKSJ-H": "90ms-RKSJ-H", "90pv-RKSJ-H": "90msp-RKSJ-H", "83pv-RKSJ-H": "90pv-RKSJ-H",
    "78-RKSJ-H": "RKSJ-H", "78ms-RKSJ-H": "78-RKSJ-H", "Ext-RKSJ-H": "78ms-RKSJ-H", "Add-RKSJ-H": "Ext-RKSJ-H",
    "78-EUC-H": "EUC-H", "78-H": "H", "Ext-H": "78-H", "NWP-H": "Ext-H", "Add-H": "NWP-H",
    "GBK-EUC-H": "GBK2K-H", "GBKp-EUC-H": "GBK-EUC-H", "GBpc-EUC-H": "GB-EUC-H", "GBTpc-EUC-H": "GBT-EUC-H",
    "ETen-B5-H": "B5-H", "ETenms-B5-H": "ETen-B5-H", "B5pc-H": "B5-H", "HKscs-B5-H": "ETHK-B5-H",
    "HKgccs-B5-H": "ETHK-B5-H", "HKdla-B5-H": "ETHK-B5-H", "HKdlb-B5-H": "HKdla-B5-H", "HKm471-B5-H": "HKdla-B5-H",
    "HKm314-B5-H": "HKm471-B5-H", "KSCms-UHC-H": "KSC-EUC-H", "KSCms-UHC-HW-H": "KSCms-UHC-H",
    "KSCpc-EUC-H": "KSCms-UHC-H",
}

# Characters that Adobe's text tables give to glyphs that are others in text: the half-width space and bar of
# Japanese fonts, their bar for the code of "|", and accents that stand alone but are combining ones in the tables.
PLAIN = {"\u2002": " ", "\uffe8": "|", "\u00a6": "|", "\u0303": "~", "\u0301": "\u00b4", "\u0302": "\u02c6",
         "\u0305": "\u203e", "\u0306": "\u02d8", "\u0307": "\u02d9", "\u0308": "\u00a8", "\u030a": "\u02da",
         "\u030b": "\u02dd", "\u030c": "\u02c7", "\u0328": "\u02db"}

# Characters of the Hong Kong Supplementary Character Set (HKSCS-2004) without a text, or with a private one, by code.
HONG_KONG = {0x8862: "\u00ca\u0304", 0x8864: "\u00ca\u030c", 0x88A3: "\u00ea\u0304", 0x88A5: "\u00ea\u030c",
             0x8BC0: "\u4e28", 0x90C4: "\u96b6", 0xF9FA: "\u256d", 0xF9FB: "\u256e", 0xF9FC: "\u2570", 0xF9FD: "\u256f",
             0xFBF4: "\u5e7a", 0xFBFD: "\u5ef4", 0xFCD3: "\u65e0", 0xFEC1: "\u7676"}


# The codes whose CIDs cjk-tables.txt has a checksum of.
CHECKED = """90ms-RKSJ-H 00 FF  90ms-RKSJ-H 8140 FCFC  90msp-RKSJ-V 8140 FCFC  83pv-RKSJ-H 8140 FCFC  78-EUC-V 8EA0 FEFE
NWP-V 2121 7E7E  Add-H 2121 7E7E  GBKp-EUC-V 8140 FEFE  GBTpc-EUC-H 00 FF  GBK2K-V 81398130 8139FE39
CNS-EUC-V 8EA1A1A1 8EA2FEFE  HKm314-B5-V A140 FEFE  HKscs-B5-H 8740 FEFE  ETenms-B5-V A140 FEFE  CNS2-V 2121 7E7E
KSC-Johab-H 8441 F9FE  KSCpc-EUC-V A141 FDFE  KSCms-UHC-HW-H 00 FF  UniJIS-UTF16-H 0000 FFFF
UniJISX02132004-UTF32-V 00000000 0000FFFF  UniJISX02132004-UTF32-V 00020000 0002FFFF  UniJISPro-UCS2-HW-V 0000 FFFF
UniCNS-UTF8-V E4B880 E5BFBF  UniCNS-UTF16-H D840DC00 D843DFFF  UniGB-UTF8-H 00 FF  UniGB-UTF8-H F0A08080 F0A0BFBF
UniAKR-UTF16-H 0000 FFFF  UniKS-UCS2-V 0000 FFFF""".split()


class CMapFile:
    """What a CMap file says, by code."""

    def __init__(self, source):
        source = re.sub(r"%[^\n]*", "", source)
        use = re.search(r"/(\S+)\s+usecmap", source)
        self.use = use[1] if use else None
        self.spaces = [pair for body in self._blocks(source, "codespacerange")
                       for pair in re.findall(r"<(\w+)>\s*<(\w+)>", body)]
        self.cids = {}
        self.undefined = None  # the CID of the codes from 0 to 31, the only ones that Adobe's CMaps have one for
        self.text = {}
        for body in self._blocks(source, "notdefrange"):
            ((low, high, cid),) = re.findall(r"<(\w+)>\s*<(\w+)>\s*(\d+)", body)
            assert (int(low, 16), int(high, 16)) == (0, 31)
            self.undefined = int(cid)
        for body in self._blocks(source, "cidrange"):
            for low, high, cid in re.findall(r"<(\w+)>\s*<(\w+)>\s*(\d+)", body):
                for i, code in enumerate(range(int(low, 16), int(high, 16) + 1)):
                    self.cids[code] = int(cid) + i
        for body in self._blocks(source, "cidchar"):
            for code, cid in re.findall(r"<(\w+)>\s*(\d+)", body):
                self.cids[int(code, 16)] = int(cid)
        for body in self._blocks(source, "bfrange"):
            for low, high, to in re.findall(r"<(\w+)>\s*<(\w+)>\s*<(\w+)>", body):
                first, last = _utf16(to)[:-1], ord(_utf16(to)[-1])
                for i, code in enumerate(range(int(low, 16), int(high, 16) + 1)):
                    self.text[code] = first + chr(last + i)
        for body in self._blocks(source, "bfchar"):
            for code, to in re.findall(r"<(\w+)>\s*<(\w+)>", body):
                self.text[int(code, 16)] = _utf16(to)

    def include(self, cmaps):
        """Take in the entries of the CMap that this one uses."""
        if self.use:
            used = cmaps[self.use][1]
            used.include(cmaps)
            self.cids = {**used.cids, **self.cids}
            self.spaces = self.spaces or used.spaces
            self.undefined = used.undefined if self.undefined is None else self.undefined
            self.use = None

    @staticmethod
    def _blocks(source, kind):
        return re.findall(f"begin{kind}(.*?)end{kind}", source, re.S)


def _utf16(digits):
    return bytes.fromhex(digits).decode("utf-16-be")


def read_files():
    """The CMaps by name, with their collections, and the text of each collection by CID."""
    cmaps, tables = {}, {}
    with tarfile.open(SOURCE) as archive:
        for member in archive:
            path = member.name.split("/")
            if member.isfile() and "." not in path[-1]:
                file = CMapFile(archive.extractfile(member).read().decode("ascii"))
                if path[0] == "cmap-resources":  # then Adobe-Japan1-7, for example, and CMap
                    cmaps[path[-1]] = (path[1].split("-")[1], file)
                else:
                    tables[path[-1]] = file.text
    for _, file in cmaps.values():
        file.include(cmaps)
    cmaps["UniAKR-UTF32-H"][1].undefined = 1  # as in UniAKR-UTF8-H and UniAKR-UTF16-H; the file just lacks it
    return cmaps, {name: texts(name, tables[f"Adobe-{name}-UCS2"], cmaps) for name in COLLECTIONS}


def texts(collection, table, cmaps):
    """The text of each CID of a collection, by Adobe's table with these changes: no variation selectors, which only
    say how a character looks; where the table has nothing that is of use, the character of the Unicode CMap; the
    plain characters above; and those of horizontal text for the forms that vertical text has of them, which the
    tables of most collections have already."""
    found = {cid: re.sub("[\ufe00-\ufe0f\U000e0100-\U000e01ef]", "", text) for cid, text in table.items()}
    characters = {}
    for code, cid in sorted(cmaps[COLLECTIONS[collection]][1].cids.items(), reverse=True):
        if not _private(chr(code)):
            characters[cid] = chr(code)
    for cid in found.keys() | characters.keys():
        text = found.get(cid, "")
        if text < " " or text == "\ufffd" or _private(text):
            text = characters.get(cid, "")
        text = PLAIN.get(text, text) if collection != "KR" else text  # this one has more spaces, for text
        form = unicodedata.decomposition(text).split(" ") if len(text) == 1 else []
        if len(form) == 2 and form[0] == "<vertical>":  # not the two that are of two letters
            text = chr(int(form[1], 16))
            text = chr(ord(text) + 0xFEE0) if "!" <= text <= "~" else text  # the full-width one
        found[cid] = text
    if collection == "CNS1":
        for code, text in HONG_KONG.items():
            found[cmaps["ETHK-B5-H"][1].cids[code]] = text
    return found


def _private(text):
    return any("\ue000" <= ch <= "\uf8ff" or ch >= "\U000f0000" for ch in text)


def ranges(cids):
    """The ranges of consecutive codes with consecutive CIDs: the first and last code, and the first CID or None."""
    found = []
    for code in sorted(cids):
        cid = cids[code]
        if found:
            first, last, start = found[-1]
            if last + 1 == code and cid == (None if start is None else start + code - first):
                found[-1] = (first, code, start)
                continue
        found.append((code, code, cid))
    return found


def _signed(number):
    return 1 + (2 * number if number >= 0 else -2 * number - 1)


def cmap_numbers(found):
    gaps, lengths, cids = [], [], []
    code = following = 0
    for first, last, cid in found:
        gaps.append(first - code)
        lengths.append(last - first)
        code = last + 1
        if cid is None:
            cids.append(0)
        else:
            cids.append(_signed(cid - following))
            following = cid + last - first + 1
    return gaps + lengths + cids


def text_numbers(found):
    numbers, sequences = [max(found) + 1], []
    following = count = 0
    for cid in range(max(found) + 1):
        text = found.get(cid, "")
        if not text:
            numbers.append(0)
        elif len(text) == 1:
            numbers.append(_signed(ord(text) - following))
            following = ord(text) + 1
        else:
            numbers.append(_signed(0x110000 + count - following))
            count += 1
            sequences += [*map(ord, text), 0]
    return numbers + sequences


def compressed(numbers):
    data = struct.pack(f"<{len(numbers)}I", *numbers)
    return zlib.compress(b"".join(data[i::4] for i in range(4)), 9)


def tables(cmaps, found):
    """The words of each line of the directory but the last two, and the numbers of its table."""
    for name, text in found.items():
        yield ["text", name], text_numbers(text)
    for name, (collection, file) in cmaps.items():
        base = SIMILAR.get(name) or (name[:-1] + "H" if name.endswith("V") and name[:-1] + "H" in cmaps else None)
        cids = file.cids
        if base:
            others = cmaps[base][1].cids
            cids = {code: cids.get(code) for code in cids.keys() | others.keys() if cids.get(code) != others.get(code)}
        spaces = ",".join("-".join(pair) for pair in file.spaces)
        undefined = "-" if file.undefined is None else str(file.undefined)
        yield ["cmap", name, collection, spaces, undefined, base or "-"], cmap_numbers(ranges(cids))


def pack(cmaps, found):
    lines, data = [], b""
    for words, numbers in tables(cmaps, found):
        table = compressed(numbers)
        lines.append(" ".join([*words, str(len(data)), str(len(table))]) + "\n")
        data += table
    directory = zlib.compress("".join(lines).encode("ascii"), 9)
    return len(directory).to_bytes(4, "big") + directory + data


def unpack(data):
    """The content of a cjk.bin without its compression, which is not the same with each version of zlib."""
    end = 4 + int.from_bytes(data[:4], "big")
    found = []
    for line in zlib.decompress(data[4:end]).decode("ascii").splitlines():
        *words, place, length = line.split(" ")
        found.append((words, zlib.decompress(data[end + int(place) : end + int(place) + int(length)])))
    return found


def checks(cmaps, found):
    """The lines of cjk-tables.txt."""
    yield ("# SHA-256 checksums of the tables in cjk.bin, by tools/gen_cjk.py. Of a CMap: of the lines \"CODE CID\", in decimal\n"
           "# numbers, for the codes between two that have a CID. Of a collection: of the texts of all CIDs, in UTF-8, each\n"
           "# with a new line after it.\n")
    for name, first, last in zip(CHECKED[::3], CHECKED[1::3], CHECKED[2::3]):
        size, form = len(first) // 2, re.search("UTF(8|16|32)|UCS2", name)
        file = cmaps[re.sub("UTF(8|16)", "UTF32", name)][1]
        codec = "utf-16-be" if form and form[0] == "UCS2" else f"utf-{form[1]}{'-be' * (form[1] != '8')}" if form else None
        sha = hashlib.sha256()
        for code in range(int(first, 16), int(last, 16) + 1):
            character = code
            if codec:
                try:
                    character = ord(code.to_bytes(size, "big").decode(codec))
                except UnicodeDecodeError:
                    continue
            cid = file.cids.get(character, file.undefined if character < 32 else None)
            if cid is not None:
                sha.update(b"%d %d\n" % (code, cid))
        yield f"cmap {name} {first} {last} {sha.hexdigest()}\n"
    for name, text in found.items():
        count = max(text) + 1
        data = "".join(text.get(cid, "") + "\n" for cid in range(count)).encode("utf-8")
        yield f"text {name} {count} {hashlib.sha256(data).hexdigest()}\n"


def main():
    tables = read_files()
    data = pack(*tables)
    files = dict.fromkeys(FILES, data)
    files[CHECKS] = "".join(checks(*tables)).encode("utf-8")
    for file, content in files.items():
        path = os.path.join(ROOT, file)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as out:
            out.write(content)
    print(f"{len(data)} bytes")


if __name__ == "__main__":
    main()
