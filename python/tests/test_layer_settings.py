"""The settings of the layers that copied pages use, kept by merge, split and insert_pages."""

import hashlib
import time
from pathlib import Path

import pytest

from pdflib import Assembler, Document, Editor, PdfReader, merge, split
from test_shared_objects import pdf, refs, stream

DATA = Path(__file__).resolve().parents[2] / "testdata"
DRAWING = (DATA / "layers" / "drawing.pdf").read_bytes()
NOTES = (DATA / "layers" / "notes.pdf").read_bytes()

# As in the Java and .NET suites.
SHA256 = {
    "merge": "ce59a103fde7d261a437c6a1c593e977fb9ca502860bd5ea420ab9f15d29a166",
    "split": "7e3ae5fb0bbcc061f8b4830d6b7ae814595e9ed42f9c36a6e586aeba1b16ef1b",
    "insert": "8c276bb99b7717952dca46552e779cb02d55e759d59023608877de6065dab03e",
    "update": "5023d491c209821283fdf5690efab3da37f9da67d475fd7d1135255353fdab24",
}


def built(name: str) -> bytes:
    drawing, notes = PdfReader(DRAWING), PdfReader(NOTES)
    if name == "merge":
        return merge([drawing, notes])
    if name == "split":
        return b"".join(split(drawing, 1))
    if name == "insert":
        editor = Editor(drawing)
        editor.insert_pages(1, notes)
        return editor.to_bytes()
    editor = Editor(notes)
    editor.insert_pages(1, drawing, [1, 0])
    editor.insert_pages(0, notes, [1])
    editor.set_layer_visible(0, True)
    with editor.page(0).layer(editor.add_layer("New", visible=False)):
        editor.page(0).draw_text("new", 20, 20)
    return editor.to_bytes(True)


def layers(data: bytes) -> list[str]:
    """Each layer's name, after a - if it is hidden, with a ! if it is locked, under the name of the one above it."""
    listed = PdfReader(data).layers()
    return ["-" * (not x.visible) + (f"{listed[x.parent].name}/" if x.parent is not None else "") + x.name + "!" * x.locked
            for x in listed]


def configuration(data: bytes) -> str:
    reader = PdfReader(data)
    return reader.resolve(reader.resolve(reader.catalog["OCProperties"])["D"]).to_bytes().decode("latin-1")


@pytest.mark.parametrize("name", SHA256)
def test_same_in_every_language(name):
    assert hashlib.sha256(built(name)).hexdigest() == SHA256[name]


def test_merge():
    data = built("merge")
    assert layers(data) == [  # not "Unused"; the drawing's configuration does not count "Construction"
        "Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes", "English", "-French", "Draft", "Construction",
        "-Remarks", "Base", "-Sketch"]
    assert configuration(data) == (
        "<< /Name (Layers) /Order [7 0 R [8 0 R 9 0 R] 24 0 R [11 0 R] [25 0 R 12 0 R 13 0 R] 17 0 R 16 0 R 19 0 R 20 0 R "
        "21 0 R] /OFF [8 0 R 9 0 R 13 0 R 19 0 R 21 0 R] /Locked [9 0 R] /RBGroups [[12 0 R 13 0 R]] /AS ["
        "<< /Event /View /OCGs [17 0 R] /Category [/Zoom] >> << /Event /View /OCGs [17 0 R] /Category [/View] >> "
        "<< /Event /Print /OCGs [8 0 R 17 0 R] /Category [/Print] >>] >>")
    reader = PdfReader(data)
    listed = reader.resolve(reader.catalog["OCProperties"])["OCGs"]
    assert [group.to_bytes() for group in map(reader.resolve, listed) if "Intent" in group] == [
        b"<< /Type /OCG /Name (Construction) /Intent /Design >>", b"<< /Type /OCG /Name (Sketch) /Intent [/Design /View] >>"]
    assert [x.printable for x in reader.layers()][:8] == [None, True, None, None, None, None, None, False]


def test_split_keeps_what_each_part_uses():
    parts = [layers(part) for part in split(PdfReader(DRAWING), 1)]
    assert parts == [["Base", "-Base/Walls", "-Base/Grid!"], ["Services", "Services/Pipes", "English", "-French"],
                     ["Base", "Draft", "Construction"]]


def test_one_reader_has_its_layers_once():
    out = Assembler()
    reader = PdfReader(DRAWING)
    out.add_pages(reader, [0, 0])
    out.add_pages(reader, [1])
    assert layers(out.to_bytes()) == ["Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes", "English", "-French"]
    doc = Document()
    doc.add_page()
    assert "OCProperties" not in PdfReader(merge([PdfReader(doc.to_bytes())])).catalog


def test_insert():
    own = ["Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes", "English", "-French", "Draft",
           "-Construction", "-Unused!"]
    assert layers(built("insert")) == own + ["-Remarks", "Base", "-Sketch"]
    data = built("update")
    assert data.startswith(NOTES)
    assert layers(data) == ["Remarks", "Base", "-Sketch", "-New"] + [  # those of the document itself only once
        "Base", "-Base/Walls", "-Base/Grid!", "Services", "Services/Pipes", "English", "-French"]
    reader = PdfReader(data)
    pages = [reader.resolve(page["Resources"])["Properties"] for page in map(PdfReader.resolve, [reader] * 5, reader.pages)]
    assert pages[0]["a"] == pages[4]["a"] and pages[0]["a"].number == 22


def test_a_configuration_for_nothing():
    editor = Editor(PdfReader(pdf({3: "<</Type/OCG/Name(own)>>"}, "/OCProperties<</OCGs[3 0 R]/D<</Intent[]>>>>")))
    editor.insert_pages(1, PdfReader(DRAWING), [0])
    assert layers(editor.to_bytes()) == ["own", "Base", "-Base/Walls", "-Base/Grid!"]


def test_what_cannot_be_read_is_missing():
    group, broken = "<</Type/OCG/Name(x)>>", "<</Name(" + "x" * 200_000
    page = "/Resources<</Properties<</a 3 0 R>>>>"
    data = pdf({3: group, 5: broken}, "/OCProperties<</OCGs[3 0 R" + " 5 0 R" * 20_000 + "]/D<</OFF[3 0 R]/AS 5 0 R>>>>", page=page)
    start = time.perf_counter()
    assert layers(merge([PdfReader(data)])) == ["-x"]
    assert "OCProperties" not in PdfReader(merge([PdfReader(pdf({3: group, 5: broken}, "/OCProperties 5 0 R", page=page))])).catalog
    assert time.perf_counter() - start < 5


def hostile(count: int, name: str) -> bytes:
    """Long arrays and strings that much refers to: written as often as that, they would be very long."""
    groups = refs(5000, 5000 + count)
    return pdf({
        3: f"[{groups}]", 4: f"({name})", 5: "[4 0 R " + "5 0 R 3 0 R " * count + "]",
        6: "<</Event/View/Category[/View/Zoom]/OCGs 3 0 R>>", 7: f"[{'/View' * count}]",
        **{5000 + i: "<</Type/OCG/Name 4 0 R/Intent 7 0 R>>" for i in range(count)},
        9: stream("", ""),
    }, f"/OCProperties<</OCGs 3 0 R/D<</Intent/All/OFF 3 0 R/Locked 3 0 R/RBGroups[{'3 0 R ' * count}]"
       f"/AS[{'6 0 R <</Event/Print/Category 7 0 R/OCGs 3 0 R>>' * count}]"
       f"/Order[{'[4 0 R 3 0 R]5 0 R' * count}]>>>>", pages=count,
       page="/Contents 9 0 R/Resources<</Properties<<" + "".join(f"/p{i} {5000 + i} 0 R" for i in range(4)) + ">>>>")


def test_hostile_settings_are_quick():
    data = hostile(2000, "n" * 120_000)
    start = time.perf_counter()
    assert len(merge([PdfReader(data)])) < 2 * len(data)
    parts = split(PdfReader(hostile(1000, "n")), 1)
    assert max(len(part) for part in parts) < 8000 and layers(parts[-1]) == ["-n!"] * 4
    assert time.perf_counter() - start < 10
