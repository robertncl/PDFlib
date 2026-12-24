"""Writes syllables.txt, test vectors for the scripts written in syllables.

Lines of text drawn with font-syllables.ttf, and the glyphs with their places
that Python draws: a check that the three languages agree. The code itself was
compared with HarfBuzz (uharfbuzz 0.57) on Noto fonts of fourteen scripts.

Run from the repository root, with python/src on PYTHONPATH:

    python3 testdata/make_syllables.py
"""

import random
from pathlib import Path

from generate import SYLLABLE_CHARACTERS
from make_complex_text import describe

from pdflib import TrueTypeFont, _unicode

HERE = Path(__file__).resolve().parent
JOINERS = "\u200c\u200d"


def main():
    font = TrueTypeFont.open(HERE / "font-syllables.ttf")
    r = random.Random(33)
    texts = []
    for name, (block, codes) in SYLLABLE_CHARACTERS.items():
        letters = [block + int(c, 16) for c in codes.split()]
        first = [c for c in letters if _unicode.syllabic(c) == 1]
        virama = [c for c in letters if _unicode.syllabic(c) in (5, 13)]
        signs = [c for c in letters if c not in first and c not in virama]
        for n in range(45):
            text = ""
            for _ in range(r.randint(1, 3)):
                if n % 3 == 0:  # anything, in any order
                    text += "".join(chr(r.choice(letters)) for _ in range(r.randint(1, 5)))
                    continue
                text += chr(r.choice(first))
                while virama and r.random() < 0.55:
                    text += chr(virama[0]) + (r.choice(JOINERS) if r.random() < 0.3 else "") + chr(r.choice(first))
                text += "".join(chr(c) for c in r.sample(signs, r.choice((0, 1, 1, 2))))
                if r.random() < 0.2:
                    text += " "
            texts.append(text.strip())
    lines = [" ".join(f"{ord(c):04X}" for c in text) + "\t" + describe(font, text) for text in texts]
    (HERE / "syllables.txt").write_text("\n".join(lines) + "\n", encoding="ascii", newline="\n")
    print(len(texts), "texts")


if __name__ == "__main__":
    main()
