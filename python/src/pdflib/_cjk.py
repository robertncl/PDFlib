"""Predefined CJK CMaps (ISO 32000-1 9.7.5.2, Table 118) for text extraction.

A composite font may name a predefined CMap as its Encoding instead of
embedding one. The codes in its strings are then text in a known character
encoding: Unicode (UTF-16, UTF-8, UTF-32), Shift-JIS, EUC-JP, GBK, GB 18030,
Big Five or Korean (UHC). Without a ToUnicode map, extraction splits the codes
by that encoding's byte structure and decodes them with the platform's
codec, so no CMap data has to ship with the library. CMaps whose codes are
the 7-bit forms of JIS X 0208, GB 2312 or KS X 1001 (such as ``H``, ``GB-H``
and ``KSC-H``) are read as their EUC forms.

What this does not give is the CID of each code, which the CMap files map:
glyph widths then fall back to the font's default width.
"""

from __future__ import annotations

# encoding kind -> Python codec
_CODECS = {
    "utf16": "utf-16-be", "utf8": "utf-8", "utf32": "utf-32-be", "sjis": "cp932", "eucjp": "euc_jp",
    "gbk": "gbk", "gb18030": "gb18030", "big5": "big5", "big5hkscs": "big5hkscs", "uhc": "cp949",
    "jis": "euc_jp", "gb": "gbk", "ksc": "cp949",
}


def kind(name: str) -> str | None:
    """The encoding of the codes of the predefined CMap ``name``, or None if this
    library does not know it (Identity-H and -V are not text)."""
    if name.endswith(("-H", "-V")):
        base = name[:-2]
    elif name in ("H", "V"):
        base = ""
    else:
        return None
    if base.startswith("Uni"):
        for marker, k in (("UTF16", "utf16"), ("UCS2", "utf16"), ("UTF8", "utf8"), ("UTF32", "utf32")):
            if marker in base:
                return k
        return None
    if "RKSJ" in base:
        return "sjis"
    if base == "EUC":
        return "eucjp"
    if base in ("", "Ext", "Add", "NWP"):
        return "jis"
    if base.startswith("GBK2K"):
        return "gb18030"
    if base.startswith(("GBK", "GBpc-EUC", "GB-EUC")):
        return "gbk"
    if base == "GB":
        return "gb"
    if base.startswith("HKscs"):
        return "big5hkscs"
    if base.startswith(("B5", "ETen", "ETHK")):
        return "big5"
    if base in ("KSC-EUC", "KSCpc-EUC", "KSCms-UHC", "KSCms-UHC-HW"):
        return "uhc"
    if base == "KSC":
        return "ksc"
    return None


def code_length(k: str, data: bytes, pos: int) -> int:
    """The length of the code at ``pos``, by the byte structure of encoding ``k``."""
    b = data[pos]
    if k in ("jis", "gb", "ksc"):
        return 2
    if k == "utf16":
        return 4 if 0xD8 <= b <= 0xDB else 2
    if k == "utf32":
        return 4
    if k == "utf8":
        return 1 if b < 0xC0 else 2 if b < 0xE0 else 3 if b < 0xF0 else 4
    if k == "sjis":
        return 2 if 0x81 <= b <= 0x9F or 0xE0 <= b <= 0xFC else 1
    if k == "eucjp":
        return 3 if b == 0x8F else 2 if b == 0x8E or 0xA1 <= b <= 0xFE else 1
    if k == "gb18030":
        if 0x81 <= b <= 0xFE:
            return 4 if pos + 1 < len(data) and 0x30 <= data[pos + 1] <= 0x39 else 2
        return 1
    return 2 if 0x81 <= b <= 0xFE else 1  # gbk, big5, uhc


def decode(k: str, code: bytes) -> str:
    """The text of one code; U+FFFD if the codec cannot decode it."""
    if k in ("jis", "gb", "ksc"):
        code = bytes(b | 0x80 for b in code)  # the 7-bit form to EUC
    try:
        return code.decode(_CODECS[k])
    except (UnicodeDecodeError, LookupError):
        return "�"
