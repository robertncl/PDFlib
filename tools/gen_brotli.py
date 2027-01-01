"""Generates the data that every decoder of Brotli (RFC 7932) has to know.

It writes brotli.bin, which is the same in the Python, Java and .NET packages and
compressed with zlib. Decompressed, it is

- the static dictionary (RFC 7932, appendix A): 122,784 bytes, unmodified in
  third_party/brotli/dictionary.bin,
- the 121 transformations of its words (appendix B), each the text before the
  word and a zero, a number for what happens to the word, and the text after it
  and a zero: 648 bytes,
- the tables Lut0, Lut1 and Lut2 for the contexts of literals (section 7.1): 256
  bytes each.

The RFC has a CRC-32 for each of them, which this script checks.

Run from the repository root: python tools/gen_brotli.py
"""

import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TARGETS = ("python/src/pdflib/brotli.bin", "java/src/main/resources/io/github/robertncl/pdflib/brotli.bin",
           "dotnet/src/PdfLib/brotli.bin")

KINDS = ["Identity", "FermentFirst", "FermentAll", *(f"OmitFirst{k}" for k in range(1, 10)),
         *(f"OmitLast{k}" for k in range(1, 10))]

TRANSFORMS = [
    ("", "Identity", ""),
    ("", "Identity", " "),
    (" ", "Identity", " "),
    ("", "OmitFirst1", ""),
    ("", "FermentFirst", " "),
    ("", "Identity", " the "),
    (" ", "Identity", ""),
    ("s ", "Identity", " "),
    ("", "Identity", " of "),
    ("", "FermentFirst", ""),
    ("", "Identity", " and "),
    ("", "OmitFirst2", ""),
    ("", "OmitLast1", ""),
    (", ", "Identity", " "),
    ("", "Identity", ", "),
    (" ", "FermentFirst", " "),
    ("", "Identity", " in "),
    ("", "Identity", " to "),
    ("e ", "Identity", " "),
    ("", "Identity", "\""),
    ("", "Identity", "."),
    ("", "Identity", "\">"),
    ("", "Identity", "\n"),
    ("", "OmitLast3", ""),
    ("", "Identity", "]"),
    ("", "Identity", " for "),
    ("", "OmitFirst3", ""),
    ("", "OmitLast2", ""),
    ("", "Identity", " a "),
    ("", "Identity", " that "),
    (" ", "FermentFirst", ""),
    ("", "Identity", ". "),
    (".", "Identity", ""),
    (" ", "Identity", ", "),
    ("", "OmitFirst4", ""),
    ("", "Identity", " with "),
    ("", "Identity", "'"),
    ("", "Identity", " from "),
    ("", "Identity", " by "),
    ("", "OmitFirst5", ""),
    ("", "OmitFirst6", ""),
    (" the ", "Identity", ""),
    ("", "OmitLast4", ""),
    ("", "Identity", ". The "),
    ("", "FermentAll", ""),
    ("", "Identity", " on "),
    ("", "Identity", " as "),
    ("", "Identity", " is "),
    ("", "OmitLast7", ""),
    ("", "OmitLast1", "ing "),
    ("", "Identity", "\n\t"),
    ("", "Identity", ":"),
    (" ", "Identity", ". "),
    ("", "Identity", "ed "),
    ("", "OmitFirst9", ""),
    ("", "OmitFirst7", ""),
    ("", "OmitLast6", ""),
    ("", "Identity", "("),
    ("", "FermentFirst", ", "),
    ("", "OmitLast8", ""),
    ("", "Identity", " at "),
    ("", "Identity", "ly "),
    (" the ", "Identity", " of "),
    ("", "OmitLast5", ""),
    ("", "OmitLast9", ""),
    (" ", "FermentFirst", ", "),
    ("", "FermentFirst", "\""),
    (".", "Identity", "("),
    ("", "FermentAll", " "),
    ("", "FermentFirst", "\">"),
    ("", "Identity", "=\""),
    (" ", "Identity", "."),
    (".com/", "Identity", ""),
    (" the ", "Identity", " of the "),
    ("", "FermentFirst", "'"),
    ("", "Identity", ". This "),
    ("", "Identity", ","),
    (".", "Identity", " "),
    ("", "FermentFirst", "("),
    ("", "FermentFirst", "."),
    ("", "Identity", " not "),
    (" ", "Identity", "=\""),
    ("", "Identity", "er "),
    (" ", "FermentAll", " "),
    ("", "Identity", "al "),
    (" ", "FermentAll", ""),
    ("", "Identity", "='"),
    ("", "FermentAll", "\""),
    ("", "FermentFirst", ". "),
    (" ", "Identity", "("),
    ("", "Identity", "ful "),
    (" ", "FermentFirst", ". "),
    ("", "Identity", "ive "),
    ("", "Identity", "less "),
    ("", "FermentAll", "'"),
    ("", "Identity", "est "),
    (" ", "FermentFirst", "."),
    ("", "FermentAll", "\">"),
    (" ", "Identity", "='"),
    ("", "FermentFirst", ","),
    ("", "Identity", "ize "),
    ("", "FermentAll", "."),
    ("\xc2\xa0", "Identity", ""),
    (" ", "Identity", ","),
    ("", "FermentFirst", "=\""),
    ("", "FermentAll", "=\""),
    ("", "Identity", "ous "),
    ("", "FermentAll", ", "),
    ("", "FermentFirst", "='"),
    (" ", "FermentFirst", ","),
    (" ", "FermentAll", "=\""),
    (" ", "FermentAll", ", "),
    ("", "FermentAll", ","),
    ("", "FermentAll", "("),
    ("", "FermentAll", ". "),
    (" ", "FermentAll", "."),
    ("", "FermentAll", "='"),
    (" ", "FermentAll", ". "),
    (" ", "FermentFirst", "=\""),
    (" ", "FermentAll", "='"),
    (" ", "FermentFirst", "='"),
]


def transforms() -> bytes:
    data = b""
    for prefix, kind, suffix in TRANSFORMS:
        data += prefix.encode("latin-1") + b"\0" + bytes([KINDS.index(kind)]) + suffix.encode("latin-1") + b"\0"
    return data


def context_tables() -> list[bytes]:
    """What the byte before a literal (Lut0) and the one before that (Lut1) say in text, and both in numbers (Lut2)."""
    first = bytearray(256)
    for c in range(128):
        ch = chr(c)
        if ch in "\t\n\r":
            kind = 1
        elif c < 32 or c == 127:
            kind = 0
        elif ch == " ":
            kind = 2
        elif ch in "\"'":
            kind = 4
        elif ch == "%":
            kind = 5
        elif ch in "(<[{":
            kind = 6
        elif ch in ")>]}":
            kind = 7
        elif ch in ",:;":
            kind = 8
        elif ch == ".":
            kind = 9
        elif ch == "=":
            kind = 10
        elif ch.isdigit():
            kind = 11
        elif ch in "AEIOU":
            kind = 12
        elif ch.isupper():
            kind = 13
        elif ch in "aeiou":
            kind = 14
        elif ch.islower():
            kind = 15
        else:
            kind = 3
        first[c] = 4 * kind
    for c in range(128, 256):
        first[c] = c % 2 + (2 if c >= 192 else 0)
    second = bytearray(256)
    for c in range(33, 127):
        ch = chr(c)
        second[c] = 3 if ch.islower() else 2 if ch.isdigit() or ch.isupper() else 1
    second[224:] = bytes([2]) * 32
    size = bytes(0 if c == 0 else 1 if c < 16 else 2 if c < 64 else 3 if c < 128 else 4 if c < 192 else
                 5 if c < 240 else 6 if c < 255 else 7 for c in range(256))
    return [bytes(first), bytes(second), size]


def main() -> None:
    words = (ROOT / "third_party/brotli/dictionary.bin").read_bytes()
    parts = [words, transforms(), *context_tables()]
    for part, length, check in zip(parts, (122784, 648, 256, 256, 256),
                                   (0x5136CB04, 0x3D965F81, 0x8E91EFB7, 0xD01A32F4, 0x0DD7A0D6)):
        if len(part) != length or zlib.crc32(part) != check:
            raise SystemExit(f"wrong data: {len(part)} bytes with the CRC-32 {zlib.crc32(part):08x}")
    data = zlib.compress(b"".join(parts), 9)
    for target in TARGETS:
        (ROOT / target).write_bytes(data)
        print(f"{target}: {len(data)} bytes")


if __name__ == "__main__":
    main()
