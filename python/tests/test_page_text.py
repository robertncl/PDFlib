"""Small pages and their text: the cases of testdata/page-text.txt and program-text.txt, which the Java and .NET suites
read too."""

import re
from pathlib import Path

import pytest

from pdflib import PdfReader
from pdflib import text as text_module
from test_shared_objects import pdf, stream

DATA = Path(__file__).resolve().parents[2] / "testdata"
FONTS = "".join(f"/F{i} {20 + i} 0 R" for i in range(10))


def cases(file):
    name, objects = "", {}
    for line in (DATA / file).read_text("utf-8").split("\n"):
        key, _, rest = line.partition(" ")
        if key == "=":
            name, objects = rest, {}
        elif key == ">":
            text = re.sub(r"\\u([0-9A-F]{4})", lambda match: chr(int(match[1], 16)), rest.replace("\\n", "\n"))
            found = [objects, text, 0]
            yield pytest.param(found, id=name)
        elif key == "!":
            found[2] = int(rest)
        elif key.isdigit():
            entries, is_stream, data = rest.partition("stream ")
            objects[int(key)] = stream(entries.strip("<> "), data) if is_stream else rest


@pytest.mark.parametrize("case", [*cases("page-text.txt"), *cases("program-text.txt")])
def test_page_text(case):
    objects, text, work = case
    reader = PdfReader(pdf(objects, page=f"/Contents 5 0 R/Resources<</Font<<{FONTS}>>>>"))
    assert reader.extract_text(0) == text
    assert text_module._extract(reader, reader.pages[0]).program_work == work  # by the programs of the fonts
