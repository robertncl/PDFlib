import hashlib
import io
from pathlib import Path

import pytest

from pdflib import Document, PdfReader, StructureContent, StructureElement, TrueTypeFont
from pdflib import structure_reader
from test_shared_objects import pdf, stream

DATA = Path(__file__).resolve().parents[2] / "testdata"

# A tagged document with types of its own; built the same way in the Java and .NET suites.
ROLES_SHA256 = "5865df8566184bb44fe04d430185cd162579a2e81d635c9cfbfadbf5ac6449f2"


def describe(reader: PdfReader) -> str:
    """The tree and its text, line by line; testdata/structure.txt holds what every language gives."""
    lines: list[str] = []

    def walk(kid, indent: str) -> None:
        if isinstance(kid, StructureElement):
            fields = [kid.type, kid.role, kid.title, kid.alt, kid.actual_text, kid.language, kid.id]
            lines.append(indent + "|".join("-" if f is None else f for f in fields) + f"|{len(kid.attributes)}")
            for inner in kid.kids:
                walk(inner, indent + " ")
        elif isinstance(kid, StructureContent):
            lines.append(f"{indent}#{'-' if kid.page is None else kid.page} {kid.form} {kid.mcid}")
        else:
            lines.append(f"{indent}@{'-' if kid.page is None else kid.page} {kid.dictionary['Subtype'].value}")

    for top in reader.structure():
        walk(top, "")
        lines += ["--", *reader.structure_text(top).split("\n")]
    return "\n".join(lines) + "\n"


def test_same_in_every_language():
    reader = PdfReader((DATA / "structure.pdf").read_bytes())
    assert describe(reader) == (DATA / "structure.txt").read_text("utf-8")


def test_text_of_one_element():
    reader = PdfReader((DATA / "structure.pdf").read_bytes())
    chapter, table, _ = reader.structure()[0].children
    assert (chapter.type, chapter.role) == ("Chapter", "Sect")
    paragraph = chapter.children[1]
    # in the tree's order, over two lines and two pages, with the ligature's actual text
    assert reader.structure_text(paragraph) == \
        "The first line and the second line of it, a fish and more that goes on overleaf."
    assert reader.structure_text(table) == "Item\tPrice\nFish\t12"
    assert reader.structure_text(chapter.children[3]) == ""  # a figure without text
    assert table.children[0].children[0].attributes[0]["Scope"].value == "Column"


def with_roles() -> bytes:
    font = TrueTypeFont.open(DATA / "font.ttf")
    doc = Document()
    doc.pdfua = True
    doc.language = "en"
    doc.info.title = "Roles"
    doc.add_role("Chapter", "Sect")
    doc.add_role("Heading", "H1")
    doc.add_role("Aside", "Note")
    page = doc.add_page()
    with doc.group("Chapter"):
        with page.mark("Heading"):
            page.draw_text("Hello", 72, 700, font=font)
        with page.mark("Aside"):
            page.draw_text("world", 72, 680, font=font)
    return doc.to_bytes()


def test_role_map():
    data = with_roles()
    assert hashlib.sha256(data).hexdigest() == ROLES_SHA256
    chapter = PdfReader(data).structure()[0].children[0]
    assert [(e.type, e.role) for e in (chapter, *chapter.children)] == \
        [("Chapter", "Sect"), ("Heading", "H1"), ("Aside", "Note")]
    assert chapter.children[1].id == "note-00000001"
    doc = Document()
    doc.tagged = True
    page = doc.add_page()
    with pytest.raises(ValueError, match="add_role"):
        page.mark("Chapter")
    for name, role in (("P", "H1"), ("", "P"), ("Artifact", "P"), ("Mine", "Yours")):
        with pytest.raises(ValueError):
            doc.add_role(name, role)
    doc.add_role("Chapter", "Sect")
    doc.add_role("Chapter", "Sect")
    with pytest.raises(ValueError, match="already"):
        doc.add_role("Chapter", "Part")
    # PDF/UA's rules look at the role
    doc = Document()
    doc.pdfua = True
    doc.language = "en"
    doc.info.title = "Roles"
    doc.add_role("Sub", "H2")
    page = doc.add_page()
    with page.mark("Sub"):
        page.draw_text("Hello", 72, 700, font=TrueTypeFont.open(DATA / "font.ttf"))
    with pytest.raises(ValueError, match="H2 comes first"):
        doc.to_bytes()


def test_role_map_holds_for_standard_types_too():
    types = "Caption P Span X A".split()
    reader = PdfReader(pdf({
        6: "<</K[20 0 R 21 0 R 22 0 R 23 0 R 24 0 R]/RoleMap<</Caption/P/P/P/X/Title/Title/H1/A/B/B/A>>>>",
        **{number: f"<</S/{name}/Pg 10 0 R/K 0>>" for number, name in enumerate(types, 20)}}, catalog="/StructTreeRoot 6 0 R"))
    assert [e.role for e in reader.structure()] == ["P", "P", "Span", "H1", "A"]


def test_untagged_and_deep(monkeypatch):
    doc = Document()
    doc.add_page()
    assert PdfReader(doc.to_bytes()).structure() == []
    doc = Document()
    doc.tagged = True
    page = doc.add_page()
    groups = [doc.group("Sect") for _ in range(500)]
    page.draw_text("deep", 72, 700)
    for group in reversed(groups):
        group.close()
    reader = PdfReader(doc.to_bytes())
    element, depth = reader.structure()[0], 1
    while element.children:
        element, depth = element.children[0], depth + 1
    assert depth == structure_reader.MAX_DEPTH
    monkeypatch.setattr(structure_reader, "MAX_NODES", 50)
    element, depth = reader.structure()[0], 1
    while element.children:
        element, depth = element.children[0], depth + 1
    assert depth < 50


def test_spaces_between_pieces():
    # The widths of the glyphs of a Type 3 font say how much room is a space, as its matrix may be any; and in the
    # other font code 32 has a width that no space has.
    content = "/P <</MCID 0>> BDC BT /F0 .125 Tf (AB) Tj 13 0 Td (C) Tj 9 0 Td (D) Tj 10 -20 Td " \
              "/F1 10 Tf (AB) Tj 11 0 Td (C) Tj 7 0 Td (D) Tj ET EMC"
    reader = PdfReader(pdf({
        5: stream("", content), 6: "<</Type/StructTreeRoot/K 7 0 R/ParentTree<</Nums[0[7 0 R]]>>>>",
        7: "<</Type/StructElem/S/P/P 6 0 R/Pg 10 0 R/K 0>>",
        20: "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[48 48 48 48]>>",
        21: "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[2000]/FontDescriptor<</MissingWidth 500>>>>"},
        catalog="/StructTreeRoot 6 0 R/MarkInfo<</Marked true>>",
        page="/StructParents 0/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R>>>>"))
    assert reader.structure_text(reader.structure()[0]) == "ABC D ABC D"


def test_layer_marks_do_not_hide_content():
    doc = Document()
    doc.tagged = True
    layer = doc.add_layer("L")
    page = doc.add_page()
    with page.layer(layer):
        page.draw_text("in a layer", 72, 700)
    reader = PdfReader(io.BytesIO(doc.to_bytes()).getvalue())
    assert reader.structure_text(reader.structure()[0]) == "in a layer"
