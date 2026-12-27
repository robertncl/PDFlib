import hashlib
from pathlib import Path

import pytest

from pdflib import PdfReader, _cjk
from pdflib._cmap import IDENTITY, code_key, predefined

DATA = Path(__file__).resolve().parents[2] / "testdata"

# The pages of cjk-cmaps.pdf (see make_cjk.py); the Java and .NET suites expect the same.
EXPECTED = ["日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本", "中文㐂", "中文😀", "繁體中文",
            "한국어", "한국", "「縦書き」→ｶﾅ", "（直排）", "香港嘅字㗎", "中文", "한국어똠방각하"]


def test_predefined_cmaps_without_to_unicode():
    reader = PdfReader((DATA / "cjk-cmaps.pdf").read_bytes())
    assert [reader.extract_text(i) for i in range(len(reader.pages))] == EXPECTED


@pytest.mark.parametrize("line", [line for line in (DATA / "cjk-tables.txt").read_text().splitlines() if line[0] != "#"])
def test_the_tables_are_those_of_adobes_files(line):
    # The checksums are of what tools/gen_cjk.py found in the files, before it packed that into cjk.bin.
    kind, name, *codes, expected = line.split(" ")
    if kind == "cmap":
        size, cmap = len(codes[0]) // 2, predefined(name)
        found = [(code, cmap.cid(code_key(size, code))) for code in range(int(codes[0], 16), int(codes[1], 16) + 1)]
        data = "".join([f"{code} {cid}\n" for code, cid in found if cid is not None])
    else:
        collection = _cjk.collection(name)
        data = "".join(collection.text(cid) + "\n" for cid in range(int(codes[0])))
        assert collection.text(int(codes[0])) == collection.text(-1) == ""
    assert hashlib.sha256(data.encode("utf-8")).hexdigest() == expected


def test_names():
    assert predefined("Identity-H") is predefined("Identity-V") is IDENTITY
    for name in ("Unknown", "Japan1", "UniJIS", "UniJIS-UTF64-H", "Identity", ""):
        assert predefined(name) is None
    for name in ("Identity", "H", "UCS", ""):
        assert _cjk.collection(name) is None
    assert predefined("H") is predefined("H") and predefined("UniKS-UTF8-H") is not predefined("UniKS-UTF16-H")


def test_pypdf_agrees_where_it_reads_the_cmap():
    import warnings

    import pypdf

    with warnings.catch_warnings():
        warnings.simplefilter("ignore")
        lines = [page.extract_text() for page in pypdf.PdfReader(DATA / "cjk-cmaps.pdf").pages]
    # pypdf decodes Shift-JIS, UCS-2 and GBK CMaps; it guesses at the others.
    for i in (0, 3, 6):
        assert lines[i] == EXPECTED[i]
