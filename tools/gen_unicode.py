"""Generates the Unicode character tables for Python, Java and .NET.

Python, Java and .NET each come with their own version of the Unicode Character
Database, so drawing right-to-left text from those would differ between them.
This script writes the few properties that shaping needs, from one version:

- the bidirectional class, mirrored characters and paired brackets (UAX #9);
- the joining type of cursive letters, such as Arabic;
- the canonical combining class, and the characters that a letter and a
  combining mark compose;
- the script, as its OpenType script tag;
- for the scripts written in syllables (Devanagari, Khmer, ...), what a character
  is in one, its place, and the parts of vowel signs that go on several sides.

Sources: files of the Unicode Character Database 16.0.0, which are not in this
repository (THIRD_PARTY_NOTICES.md has their license). Download into a folder,
from https://www.unicode.org/Public/16.0.0/ucd/: extracted/DerivedBidiClass.txt,
extracted/DerivedJoiningType.txt, extracted/DerivedCombiningClass.txt,
BidiMirroring.txt, BidiBrackets.txt, Scripts.txt, UnicodeData.txt,
CompositionExclusions.txt, IndicSyllabicCategory.txt and
IndicPositionalCategory.txt; and fontTools for the
OpenType script tags. Run from the repository root:

    python3 tools/gen_unicode.py FOLDER

A table is a string of hexadecimal numbers, three for each run of characters
with the same value: how many characters to skip, how many more than one the
run has, and the value (an index into the list of names, or the class itself).
"""

import re
import sys
from pathlib import Path

from fontTools.unicodedata import OTTags, Scripts

ROOT = Path(__file__).resolve().parents[1]
VERSION = "16.0.0"

BIDI = ("L R AL EN ES ET AN CS NSM BN B S WS ON LRE LRO RLE RLO PDF LRI RLI FSI PDI").split()
BIDI_LONG = {"Left_To_Right": "L", "Right_To_Left": "R", "Arabic_Letter": "AL", "European_Terminator": "ET",
             "Boundary_Neutral": "BN"}
JOINING = "U R L D C T".split()
SYLLABIC = ["Other", "Consonant", "Vowel_Independent", "Vowel_Dependent", "Nukta", "Virama", "Bindu",
            "Cantillation_Mark", "Consonant_Medial", "Consonant_Preceding_Repha", "Consonant_Placeholder", "Joiner",
            "Non_Joiner", "Invisible_Stacker", "Asat", "Register_Shifter", "Vowel", "Tone_Mark", "Avagraha",
            "Pure_Killer"]
# Those that work the same in the scripts it is for.
SYLLABIC_AS = {"Consonant_Dead": "Consonant", "Consonant_Head_Letter": "Consonant", "Consonant_With_Stacker": "Consonant",
               "Consonant_Final": "Consonant_Medial", "Consonant_Subjoined": "Consonant_Medial", "Number": "Consonant_Placeholder",
               "Visarga": "Bindu", "Syllable_Modifier": "Bindu", "Gemination_Mark": "Bindu",
               "Consonant_Killer": "Pure_Killer"}
POSITIONAL = ["NA", "Left", "Top", "Right", "Bottom"]
SYLLABIC_SCRIPTS = ("Devanagari Bengali Gurmukhi Gujarati Oriya Tamil Telugu Kannada Malayalam Sinhala Khmer Myanmar Thai "
                    "Lao").split()


def records(folder, name):
    text = (folder / name).read_text(encoding="utf-8")
    assert VERSION in text.split("\n")[0], f"{name} is not of Unicode {VERSION}"
    for line in text.split("\n"):
        missing = line.startswith("# @missing:")
        line = line[len("# @missing:"):] if missing else line.split("#")[0]
        fields = [f.strip() for f in line.split(";")]
        if len(fields) > 1:
            first, _, last = fields[0].partition("..")
            yield missing, int(first, 16), int(last or first, 16), fields[1:]


def values(folder, name, convert, default):
    """The value of every code point."""
    out = [default] * 0x110000
    rows = list(records(folder, name))
    for missing, first, last, fields in [r for r in rows if r[0]] + [r for r in rows if not r[0]]:
        out[first:last + 1] = [convert(fields[0], missing)] * (last + 1 - first)
    return out


def runs(table, default):
    numbers, at, c = [], 0, 0
    while c < len(table):
        end = c
        while end < len(table) and table[end] == table[c]:
            end += 1
        if table[c] != default:
            numbers += [c - at, end - c - 1, table[c]]
            at = end
        c = end
    return " ".join(f"{n:x}" for n in numbers)


def script_tag(name):
    if name in ("Common", "Unknown"):
        return "zyyy"
    if name == "Inherited":
        return "zinh"
    code = {v: k for k, v in Scripts.NAMES.items()}[name]
    return OTTags.SCRIPT_EXCEPTIONS.get(code, code[0].lower() + code[1:])


def build(folder):
    bidi = values(folder, "DerivedBidiClass.txt",
                  lambda v, missing: BIDI.index(BIDI_LONG[v] if missing else v), 0)
    joining = values(folder, "DerivedJoiningType.txt", lambda v, missing: 0 if missing else JOINING.index(v), 0)
    combining = values(folder, "DerivedCombiningClass.txt", lambda v, missing: 0 if missing else int(v), 0)
    names = ["zyyy", "zinh"]

    def script(name, _):
        tag = script_tag(name)
        if tag not in names:
            names.append(tag)
        return names.index(tag)

    scripts = values(folder, "Scripts.txt", script, 0)
    used = [False] * 0x110000
    for missing, first, last, fields in records(folder, "Scripts.txt"):
        if not missing and fields[0] in SYLLABIC_SCRIPTS:
            used[first:last + 1] = [True] * (last + 1 - first)
    for c in [0x00A0, 0x00D7, 0x200C, 0x200D, 0x25CC, *range(0x0951, 0x0953), *range(0x1CD0, 0x1CFB)]:
        used[c] = True

    def syllabic(name, _):
        name = SYLLABIC_AS.get(name, name)
        return SYLLABIC.index(name) if name in SYLLABIC else 0

    syllabics = [v if u else 0 for v, u in zip(values(folder, "IndicSyllabicCategory.txt", syllabic, 0), used)]
    syllabics[0x25CC] = SYLLABIC.index("Consonant_Placeholder")
    # A sign on several sides goes where its last part does, after its other parts are split off.
    places = [v if u else 0 for v, u in
              zip(values(folder, "IndicPositionalCategory.txt",
                         lambda v, _: 1 if v == "Visual_Order_Left" else next(
                             (POSITIONAL.index(n) for n in ("Right", "Bottom", "Top", "Left") if n in v.split("_And_")), 0),
                         0), used)]
    mirrors = {first: int(fields[0], 16) for missing, first, _, fields in records(folder, "BidiMirroring.txt")
               if not missing}
    brackets = {}
    for missing, first, _, fields in records(folder, "BidiBrackets.txt"):
        if not missing and fields[1] == "o":
            brackets[first] = int(fields[0], 16)
    # Every bracket is mirrored by its partner, so a list of the opening ones is enough.
    assert all(mirrors[a] == b and mirrors[b] == a for a, b in brackets.items())
    assert all(mirrors[b] == a for a, b in mirrors.items())
    excluded = {first for _, first, _ in ((0, int(line.split("#")[0], 16), 0) for line in
                (folder / "CompositionExclusions.txt").read_text(encoding="utf-8").split("\n") if line[:1].isalnum())}
    compositions, splits = [], []
    for line in (folder / "UnicodeData.txt").read_text(encoding="utf-8").split("\n"):
        fields = line.split(";")
        if len(fields) > 5 and fields[5] and fields[5][0] != "<":
            c, parts = int(fields[0], 16), [int(p, 16) for p in fields[5].split()]
            if len(parts) == 2 and c not in excluded and combining[parts[1]] and not combining[parts[0]]:
                compositions.append((*parts, c))
            if len(parts) == 2 and used[c] and (c in excluded or fields[2] in ("Mc", "Mn")):
                splits.append((c, *parts))
    pairs = [(a, b) for a, b in sorted(mirrors.items()) if a < b]
    return [
        ("BIDI", "Bidirectional classes: indexes into BIDI_CLASSES; the others are L.", runs(bidi, 0)),
        ("JOINING", "Joining types: 1 right, 2 left, 3 dual, 4 causing, 5 transparent; the others are not joining.",
         runs(joining, 0)),
        ("COMBINING", "Canonical combining classes other than 0.", runs(combining, 0)),
        ("SCRIPTS", "Scripts: indexes into SCRIPT_TAGS; the others are common.", runs(scripts, 0)),
        ("MIRRORS", "Pairs of characters that mirror each other.", " ".join(f"{a:x} {b:x}" for a, b in pairs)),
        ("OPENING", "Opening brackets; the closing ones mirror them.", " ".join(f"{a:x}" for a in sorted(brackets))),
        ("COMPOSITIONS", "Letters, marks and the characters they compose, three numbers each.",
         " ".join(f"{a:x} {b:x} {c:x}" for a, b, c in sorted(compositions))),
        ("SCRIPT_TAGS", "OpenType script tags.", ",".join(names)),
        ("SYLLABIC", "What characters are in a syllable; see Syllables.", runs(syllabics, 0)),
        ("PLACES", "Places of vowel signs and medials: 1 left, 2 top, 3 right, 4 bottom.", runs(places, 0)),
        ("SPLITS", "Vowel signs in two parts, and letters with a nukta, with their parts, three numbers each.",
         " ".join(f"{c:x} {a:x} {b:x}" for c, a, b in sorted(splits))),
        ("BIDI_CLASSES", "Names of the bidirectional classes.", ",".join(BIDI)),
    ]


def chunks(text, width):
    return [text[i:i + width] for i in range(0, len(text), width)]


def main():
    tables = build(Path(sys.argv[1]))
    source = f"Unicode Character Database {VERSION}"
    out = [f'"""Character properties for shaping text, from the {source}.\n\n'
           'Generated by tools/gen_unicode.py; do not edit. The Unicode License is in\nTHIRD_PARTY_NOTICES.md.\n"""\n']
    for name, about, text in tables:
        out.append(f"#: {about}\n{name} = (\n" + "\n".join(f'    "{c}"' for c in chunks(text, 108)) + "\n)\n")
    (ROOT / "python/src/pdflib/_unicode_tables.py").write_text("\n".join(out), encoding="utf-8", newline="\n")

    out = ["package io.github.robertncl.pdflib;\n",
           f"/**\n * Character properties for shaping text, from the {source}.\n"
           " * Generated by tools/gen_unicode.py; do not edit. The Unicode License is in\n"
           " * THIRD_PARTY_NOTICES.md.\n */\nfinal class UnicodeTables {\n    private UnicodeTables() {\n    }"]
    for name, about, text in tables:
        assert len(text) < 65535  # the longest constant a class file can hold
        out.append(f"\n    /** {about} */\n    static final String {name} =\n            "
                   + "\n            + ".join(f'"{c}"' for c in chunks(text, 100)) + ";")
    (ROOT / "java/src/main/java/io/github/robertncl/pdflib/UnicodeTables.java").write_text(
        "\n".join(out) + "\n}\n", encoding="utf-8", newline="\n")

    out = ["namespace PdfLib;\n", f"/// <summary>Character properties for shaping text, from the {source}.\n"
           "/// Generated by tools/gen_unicode.py; do not edit. The Unicode License is in\n"
           "/// THIRD_PARTY_NOTICES.md.</summary>\ninternal static class UnicodeTables\n{"]
    for i, (name, about, text) in enumerate(tables):
        pascal = "".join(w.capitalize() for w in name.split("_"))
        for other, *_ in tables:
            about = re.sub(rf"\b{other}\b", "".join(w.capitalize() for w in other.split("_")), about)
        out.append(("\n" if i else "") + f"    /// <summary>{about}</summary>\n    internal const string {pascal} =\n        "
                   + "\n        + ".join(f'"{c}"' for c in chunks(text, 100)) + ";")
    (ROOT / "dotnet/src/PdfLib/UnicodeTables.cs").write_text("\n".join(out) + "\n}\n", encoding="utf-8", newline="\n")
    print({name: len(text) for name, _, text in tables})


if __name__ == "__main__":
    main()
