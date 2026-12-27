"""Small pages and their text: the cases of testdata/page-text.txt, which the Java and .NET suites read too."""

import re
from pathlib import Path

import pytest

from pdflib import PdfReader
from test_shared_objects import pdf, stream

DATA = Path(__file__).resolve().parents[2] / "testdata"
FONTS = "".join(f"/F{i} {20 + i} 0 R" for i in range(10))


def cases():
    name, objects = "", {}
    for line in (DATA / "page-text.txt").read_text("utf-8").splitlines():
        key, _, rest = line.partition(" ")
        if key == "=":
            name, objects = rest, {}
        elif key == ">":
            text = re.sub(r"\\u([0-9A-F]{4})", lambda match: chr(int(match[1], 16)), rest.replace("\\n", "\n"))
            yield pytest.param(objects, text, id=name)
        elif key.isdigit():
            entries, is_stream, data = rest.partition("stream ")
            objects[int(key)] = stream(entries.strip("<> "), data) if is_stream else rest


@pytest.mark.parametrize("objects, text", list(cases()))
def test_page_text(objects, text):
    assert PdfReader(pdf(objects, page=f"/Contents 5 0 R/Resources<</Font<<{FONTS}>>>>")).extract_text(0) == text
