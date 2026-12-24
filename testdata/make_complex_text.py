"""Writes complex-text.txt and bidi.txt, test vectors for right-to-left and complex text.

complex-text.txt: lines of text drawn with font-complex.ttf, and the glyphs with
their places that Python draws: a check that the three languages agree. When
they were made, glyphs and places were compared with HarfBuzz's (uharfbuzz
0.57): they agree, but that HarfBuzz leaves a mark at its height when a later
lookup lowers the letter it is on.

bidi.txt: every 150th case of BidiCharacterTest.txt of the Unicode Character
Database 16.0.0 (THIRD_PARTY_NOTICES.md has its license), and those with the
most nesting. The whole file was run too when the code was written.

Run from the repository root, with python/src on PYTHONPATH:

    python3 testdata/make_complex_text.py FOLDER_WITH_BidiCharacterTest.txt
"""

import random
import sys
from pathlib import Path

from pdflib import TrueTypeFont

HERE = Path(__file__).resolve().parent
LETTERS = {"arab": ("ابلمهـر", "\u064e\u0650\u0651"), "hebr": ("אב", "\u05bc\u05b8"),
           "latn": ("ae12.", "\u0301\u0323"), "both": ("ابلم אב ae12 ().", "\u064e\u0651\u0301")}


def describe(font, text):
    """Runs of codes: rise, replacement text in brackets, then codes and adjustments."""
    line = font.line(text)
    out = []
    for rise, said, parts in line._parts:
        name = "[" + " ".join(f"{ord(c):04X}" for c in said[1:]) + "]" if said else ""
        out.append(f"{rise}{name}:" + ",".join(p.hex() if isinstance(p, bytes) else str(p) for p in parts))
    return f"{line.width} " + " ".join(out)


def main():
    font = TrueTypeFont.open(HERE / "font-complex.ttf")
    r = random.Random(20)
    texts = ["لا", "لَا", "لاَ", "بلا", "(ae) لم (12)", "لم 12.1 بر", "a\u0301", "á", "aa\u0301\u0323", "ae1 \u0301", "a..e\u0301",
             "ل\u200cا", "ل\u200dم", "\u200fae", "ه\u200d", "لَّا", "رب", "رم", "م ر", "\u202eae1\u202c", "a\u2067م1\u2069e"]
    while len(texts) < 260:
        letters, marks = LETTERS[r.choice(sorted(LETTERS))]
        text = ""
        for _ in range(r.randint(1, 14)):
            text += r.choice(letters + " ")
            while text[-1] != " " and r.random() < 0.3:
                text += r.choice(marks)
        texts.append(text)
    lines = [" ".join(f"{ord(c):04X}" for c in text) + "\t" + describe(font, text) for text in texts]
    (HERE / "complex-text.txt").write_text("\n".join(lines) + "\n", encoding="ascii", newline="\n")

    cases = [line for line in (Path(sys.argv[1]) / "BidiCharacterTest.txt").read_text(encoding="utf-8").split("\n")
             if line and line[0] != "#"]
    chosen = cases[::150] + sorted(cases, key=lambda c: (-len(set(c.split(";")[3].split())), c))[:40]
    head = ["# From BidiCharacterTest-16.0.0.txt, (c) 2024 Unicode, Inc.; see THIRD_PARTY_NOTICES.md.",
            "# Characters; direction (2: from the text); paragraph level; levels; visual order"]
    (HERE / "bidi.txt").write_text("\n".join([*head, *chosen]) + "\n", encoding="ascii", newline="\n")
    print(len(texts), "texts,", len(chosen), "bidi cases")


if __name__ == "__main__":
    main()
