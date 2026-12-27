"""Makes cjk-cmaps.pdf: one page per predefined CJK CMap (ISO 32000-1 Table 118
and others of Adobe's), each shown with a Type0 font that names the CMap and has
no ToUnicode map, so a reader has to know the CMap. The strings are encoded with
Python's codecs, which know nothing of the tables that this library has.

Run from the repository root: python testdata/make_cjk.py
"""

import sys

sys.path.insert(0, "python/src")

from pdflib import ContentBuilder, PdfWriter  # noqa: E402
from pdflib.objects import PdfName, PdfStream, PdfString  # noqa: E402

# (CMap, registry ordering, text, codec); a None codec means the 7-bit form of EUC, and bytes are the codes.
LINES = [
    ("90ms-RKSJ-H", "Japan1", "日本語テキストabc", "cp932"),
    ("EUC-H", "Japan1", "日本語", "euc_jp"),
    ("H", "Japan1", "日本", None),
    ("UniJIS-UCS2-H", "Japan1", "日本", "utf-16-be"),
    ("UniJIS-UTF8-H", "Japan1", "日本😀", "utf-8"),
    ("UniJIS-UTF32-H", "Japan1", "日本", "utf-32-be"),
    ("GBK-EUC-H", "GB1", "中文文本", "gbk"),
    ("GBK2K-H", "GB1", "中文㐂", "gb18030"),
    ("UniGB-UTF16-H", "GB1", "中文😀", "utf-16-be"),
    ("B5pc-H", "CNS1", "繁體中文", "big5"),
    ("KSCms-UHC-H", "Korea1", "한국어", "cp949"),
    ("KSC-EUC-H", "Korea1", "한국", "cp949"),
    ("90msp-RKSJ-V", "Japan1", "「縦書き」→ｶﾅ", "cp932"),
    ("ETen-B5-V", "CNS1", "（直排）", "big5"),
    ("HKscs-B5-H", "CNS1", "香港嘅字㗎", "big5hkscs"),
    ("CNS-EUC-H", "CNS1", "中文", b"\xc4\xe3\x8e\xa1\xc5\xc6"),
    ("KSC-Johab-H", "Korea1", "한국어똠방각하", "johab"),
]


def main() -> None:
    w = PdfWriter("1.7")
    pages = w.reserve()
    kids = []
    for i, (cmap, ordering, text, codec) in enumerate(LINES, start=1):
        # One page per CMap, so a reader that lacks one can still read the others.
        # A descriptor without a font program: readers substitute a font (9.8).
        descriptor = w.add({"Type": PdfName("FontDescriptor"), "FontName": PdfName("Test"), "Flags": 4,
                            "FontBBox": [0, -120, 1000, 880], "ItalicAngle": 0, "Ascent": 880, "Descent": -120,
                            "CapHeight": 700, "StemV": 80})
        descendant = w.add({"Type": PdfName("Font"), "Subtype": PdfName("CIDFontType0"),
                            "BaseFont": PdfName("Test"), "CIDSystemInfo": {"Registry": PdfString(b"Adobe"),
                            "Ordering": PdfString(ordering.encode()), "Supplement": 0},
                            "FontDescriptor": descriptor, "DW": 1000})
        font = w.add({"Type": PdfName("Font"), "Subtype": PdfName("Type0"), "BaseFont": PdfName("Test"),
                      "Encoding": PdfName(cmap), "DescendantFonts": [descendant]})
        data = codec if isinstance(codec, bytes) else text.encode(codec or "euc_jp")
        if codec is None:
            data = bytes(b & 0x7F for b in data)
        c = ContentBuilder()
        c.begin_text().set_font("F1", 12).move_text(72, 760).show_text(data).end_text()
        content = w.add(PdfStream(c.data))
        kids.append(w.add({"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 595, 842],
                           "Resources": {"Font": {"F1": font}}, "Contents": content}))
    w.set(pages, {"Type": PdfName("Pages"), "Kids": kids, "Count": len(kids)})
    root = w.add({"Type": PdfName("Catalog"), "Pages": pages})
    with open("testdata/cjk-cmaps.pdf", "wb") as f:
        f.write(w.to_bytes(root))


if __name__ == "__main__":
    main()
