from pathlib import Path

import pytest

from pdflib import PdfReader
from pdflib import _cjk

DATA = Path(__file__).resolve().parents[2] / "testdata"

# The pages of cjk-cmaps.pdf (see make_cjk.py); the Java and .NET suites expect the same.
EXPECTED = ["日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本", "中文𠀀", "中文😀", "繁體中文",
            "한국어", "한국"]


def test_predefined_cmaps_without_to_unicode():
    reader = PdfReader((DATA / "cjk-cmaps.pdf").read_bytes())
    assert [reader.extract_text(i) for i in range(len(reader.pages))] == EXPECTED


@pytest.mark.parametrize("name, kind", [
    ("90ms-RKSJ-H", "sjis"), ("90msp-RKSJ-V", "sjis"), ("EUC-V", "eucjp"), ("H", "jis"), ("V", "jis"),
    ("UniJIS-UCS2-HW-H", "utf16"), ("UniGB-UTF16-V", "utf16"), ("UniKS-UTF8-H", "utf8"),
    ("UniCNS-UTF32-H", "utf32"), ("GBK-EUC-H", "gbk"), ("GBpc-EUC-H", "gbk"), ("GBK2K-V", "gb18030"),
    ("GB-H", "gb"), ("B5pc-H", "big5"), ("ETen-B5-V", "big5"), ("HKscs-B5-H", "big5hkscs"),
    ("KSCms-UHC-H", "uhc"), ("KSC-EUC-V", "uhc"), ("KSC-H", "ksc"),
    ("Identity-H", None), ("CNS-EUC-H", None), ("Unknown", None),
])
def test_kinds(name, kind):
    assert _cjk.kind(name) == kind


def test_code_lengths_and_bad_codes():
    assert _cjk.code_length("sjis", b"\x82\xa0a", 0) == 2 and _cjk.code_length("sjis", b"a", 0) == 1
    assert _cjk.code_length("eucjp", b"\x8f\xa1\xa1", 0) == 3
    assert _cjk.code_length("gb18030", b"\x95\x32\x82\x36", 0) == 4
    assert _cjk.code_length("utf16", b"\xd8\x3d\xde\x00", 0) == 4
    assert _cjk.decode("sjis", b"\x81") == "�"  # half a code
    assert _cjk.decode("utf16", b"\xd8\x3d") == "�"  # a lone surrogate


def test_pypdf_agrees_where_it_reads_the_cmap():
    import warnings

    import pypdf

    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        lines = [page.extract_text() for page in pypdf.PdfReader(DATA / "cjk-cmaps.pdf").pages]
    # pypdf decodes Shift-JIS, UCS-2 and GBK CMaps; it guesses at the others.
    for i in (0, 3, 6):
        assert lines[i] == EXPECTED[i]
