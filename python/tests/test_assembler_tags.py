"""The structure tree kept with the pages that are merged, split or picked."""

import hashlib
import re
import time
from pathlib import Path

import pytest

from pdflib import Assembler, PdfReader, merge, split
from pdflib.objects import NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfReference, PdfStream, PdfString
from pdflib.structure_reader import StructureContent, StructureElement
from test_shared_objects import pdf, refs

DATA = Path(__file__).resolve().parents[2] / "testdata" / "tags"
REPORT = (DATA / "report.pdf").read_bytes()
LETTER = (DATA / "letter.pdf").read_bytes()

# The same documents in the Java and .NET suites.
SHA256 = {
    "merged": "c9f186f4fa4e3e4c6a9257ee9defdfbb70df0d6d40a1dae14f56b4de911b053f",
    "picked": "286f54a2bdd4a834fc04c415e7d585fddd65abdb073b621a9ed72312becd1fad",
    "plain": "6648cc6857861e137a33ec7b351224b603f161db93c6aad365cc329da9300880",
    "split": "212b7af4fc80356d1234fae0f9201092ff282face9d169899fbc427aa2b5ef88",
}

CUT = "e1853be8b7e090ed6ceb9595e73c65859e291aaa83cf5f0cce8761b2422ee8e1"  # the parts of cut_document()


def built(name: str) -> bytes:
    report, letter = PdfReader(REPORT), PdfReader(LETTER)
    out = Assembler()
    if name == "merged":
        return merge([report, letter])
    if name == "picked":
        out.add_pages(report, [2, 0])
        out.add_pages(letter, [0])
        out.add_pages(report, [1, 0, 0])
        out.add_pages(letter, [1], tags=False)
    elif name == "plain":
        out.add_pages(report, tags=False)
    elif name == "split":
        return b"".join(split(report))
    return out.to_bytes()


@pytest.mark.parametrize("name", ["merged", "picked", "plain", "split"])
def test_same_in_every_language(name):
    assert hashlib.sha256(built(name)).hexdigest() == SHA256[name]


def shown(element: StructureElement) -> str:
    """An element as its type, =role, #ID and what is in it: a page and an MCID, or @ for an object."""
    kids = [shown(kid) if isinstance(kid, StructureElement) else f"{kid.page}.{kid.mcid}{'x' if kid.form else ''}"
            if isinstance(kid, StructureContent) else f"{kid.page}@" for kid in element.kids]
    return (element.type + (f"={element.role}" if element.role != element.type else "")
            + (f"#{element.id}" if element.id else "") + f"[{' '.join(kids)}]")


def tree(data: bytes) -> str:
    reader = PdfReader(data)
    if data != REPORT:  # whose elements leave out what those above them say
        check(reader)
    return " ".join(shown(element) for element in reader.structure())


def check(reader: PdfReader) -> None:
    """Every content's element is the one that the parent tree has for it, and everything there is reachable."""
    r = reader.resolve
    root = r(reader.catalog["StructTreeRoot"])
    nums = r(root["ParentTree"])["Nums"]
    parents = {nums[i].value: nums[i + 1] for i in range(0, len(nums), 2)}
    assert list(parents) == sorted(parents) and root["ParentTreeNextKey"].value > max(parents)
    found = {key: [NULL] * len(entry) if isinstance(entry, PdfArray) else NULL for key, entry in parents.items()}
    stack = [(kid, reader.catalog["StructTreeRoot"]) for kid in (root["K"] if isinstance(root["K"], PdfArray) else [root["K"]])]
    while stack:
        ref, above = stack.pop()
        element = r(ref)
        assert element["P"] == above
        kids = element.get("K")
        for kid in kids if isinstance(kids, PdfArray) else [kids] if kids is not None else []:
            if isinstance(kid, PdfReference):
                stack.append((kid, ref))
            elif isinstance(kid, PdfInteger):
                found[r(element["Pg"])["StructParents"].value][kid.value] = ref
            elif "Obj" in kid:
                found[r(kid["Obj"])["StructParent"].value] = ref
            else:
                holder = r(kid["Stm"]).dictionary if "Stm" in kid else r(kid["Pg"])
                found[holder["StructParents"].value][kid["MCID"].value] = ref
    assert found == {key: list(entry) if isinstance(entry, PdfArray) else entry for key, entry in parents.items()}


ALL = ("Document[Heading=H1[0.0] Body=P[0.1 2.0] Unknown=Other[] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[1.0]] "
       "TR[TD[1.1] TD[]]] Note#n1[1.2] Figure[1.0x Caption[1.1x]] Link[0@] Body=P[2.2 Form[2@]]]")


def test_merged():
    assert tree(REPORT) == ALL
    assert tree(built("merged")) == (
        ALL + " Heading_3=H2[3.0] Table[Caption_2=P[3.3] TR[TH#h1_2[3.1] TD[3.2]]] Unknown_2=P[4.0]")
    reader = PdfReader(built("merged"))
    r = reader.resolve
    root = r(reader.catalog["StructTreeRoot"])
    assert root["RoleMap"].to_bytes() == (b"<< /Heading /H1 /Body /P /Unknown /Other /Heading_3 /H2 "
                                          b"/Caption_2 /P /Unknown_2 /P >>")
    assert {name: r(value).to_bytes() for name, value in root["ClassMap"].items()} == {
        "intro": b"<< /O /Layout /SpaceBefore 12 >>", "plain": b"<< /O /Layout /SpaceAfter 6 >>",
        "intro_2": b"<< /O /Layout /SpaceBefore 24 >>"}
    names = r(root["IDTree"])["Names"]
    assert [name.value for name in list(names)[::2]] == [b"h1", b"h1_2", b"h2", b"n1"]
    assert r(names[3])["ID"].value == b"h1_2"
    assert [r(space)["NS"].value for space in root["Namespaces"]] == [b"http://example.com/ns"]
    assert reader.catalog["MarkInfo"].to_bytes() == b"<< /Marked true /UserProperties true >>"

    top = reader.structure()
    assert "Lang" not in reader.catalog and [element.language for element in top] == ["en", "de", "de", "de-AT"]
    assert reader.structure_text(top[0]).startswith("Report\nText that goes on on the last page\nYear")
    first, second = (r(names[i]) for i in (1, 3))  # the headers with one ID, in two tables
    cells = [r(kid) for row in (r(first["P"]), r(second["P"])) for kid in r(row["P"])["K"]]
    assert r(r(r(cells[1]["K"][0])["A"])["Headers"])[0].value == b"h1"
    changed = r(r(second["P"])["K"][1])
    assert [r(r(item)["Headers"]).to_bytes() for item in r(changed["A"])] == [b"[(h1_2) (h9)]"]


def test_classes_and_references():
    reader = PdfReader(built("merged"))
    r = reader.resolve
    document = r(r(reader.catalog["StructTreeRoot"])["K"][0])
    kids = [r(kid) for kid in document["K"]]
    assert kids[1]["C"].to_bytes() == b"[/plain 0 /intro 1 /other]"
    assert [r(ref)["S"].value for ref in kids[6]["Ref"]] == ["Note", "Body"]
    assert r(r(r(reader.catalog["StructTreeRoot"])["K"][1])["C"]).to_bytes() == b"[/intro_2 /plain]"


def test_split():
    parts = split(PdfReader(REPORT))
    assert [tree(part) for part in parts] == [
        "Document[Heading=H1[0.0] Body=P[0.1] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4]]] Link[0@]]",
        "Document[Table[TR[TD[0.0]] TR[TD[0.1] TD[]]] Note#n1[0.2] Figure[0.0x Caption[0.1x]]]",
        "Document[Body=P[0.0] Unknown=Other[] Body=P[0.2 Form[0@]]]"]
    first = PdfReader(parts[0])
    assert first.catalog["Lang"].value == b"en" and first.catalog["MarkInfo"]["Marked"].value is True
    link = first.resolve(first.resolve(first.resolve(first.catalog["StructTreeRoot"])["K"])["K"][3])
    assert link["Ref"].to_bytes() == b"[null null]"  # to elements of other pages
    assert b"Unknown" not in parts[0] and b"/unused" not in parts[0] and b"/Heading" not in parts[1]
    # A file without anything that was left out gives itself.
    again = merge([PdfReader(merge([PdfReader(REPORT)]))])
    assert tree(again) == ALL and again == merge([PdfReader(again)])


def test_picked():
    data = built("picked")
    assert tree(data) == (
        "Document[Body=P[0.0 1.1] Unknown=Other[] Body=P[0.2 Form[0@]] Heading=H1[1.0] "
        "Table[TR[TH#h1[1.2] TH#h2[1.3]] TR[TD[1.4]]] Link[1@]] "
        "Heading_3=H2[2.0] Table[Caption_2=P[2.3] TR[TH#h1_2[2.1] TD[2.2]]] "
        "Document[Table[TR[TD[3.0] TD[4.4]] TR[TD[3.1] TD[]] TR[TH#h1_3[4.2] TH#h2_2[4.3]]] Note#n1[3.2] "
        "Figure[3.0x Caption[3.1x]] Heading=H1[4.0] Body=P[4.1]] "
        "Document[Heading=H1[5.0] Body=P[5.1] Table[TR[TH#h1_4[5.2] TH#h2_3[5.3]] TR[TD[5.4]]]]")
    reader = PdfReader(data)
    # The last page has no tags: the file does not say that it has them, and each element says its language.
    assert reader.catalog["MarkInfo"].to_bytes() == b"<< /UserProperties true >>" and "Lang" not in reader.catalog
    assert [element.language for element in reader.structure()] == ["en", "de", "de", "en", "en"]
    assert "StructParents" not in reader.pages[6]


def cut_document() -> PdfReader:
    """Two pages, with elements that say what is on both of them, on one, or on none."""
    return PdfReader(pdf({
        3: "<</K 20 0 R>>",
        20: "<</S/Document/K[21 0 R 22 0 R 23 0 R 24 0 R]/T(both T)/Alt(both Alt)/ActualText(both ActualText)/E(both E)"
            "/Phoneme(both Phoneme)/AF[30 0 R]/Lang(en)/A[<</O/Table/Summary(both Summary)/RowSpan 1>>0"
            "<</O/UserProperties/P[<</N(n)/V(both V)>>]>>1 31 0 R]>>",
        21: "<</S/P/K 0/Pg 10 0 R/Alt(one Alt)/A 32 0 R>>", 22: "<</S/Figure/Pg 11 0 R/Alt(two Alt)>>",
        23: "<</S/Figure/Alt(none Alt)>>",
        24: "<</S/Table/K[<</S/TD/K 1/Pg 11 0 R/A 33 0 R>><</S/TD/T(two T)>>]/ActualText(two ActualText)/A 31 0 R>>",
        30: "<</Type/Filespec/F(both F)>>", 31: "<</O/PrintField/Desc(any Desc)/Role/tv>>",
        32: "<</O/UserProperties/P[<</N(n)/V(one V)>>]>>", 33: "<</O/UserProperties/P[<</N(n)/V(two V)>>]>>"},
        catalog="/StructTreeRoot 3 0 R", pages=2))


def said(data: bytes) -> "list[str]":
    return sorted(set(re.findall(r"\(((?:any|both|none|one|two) \w+)\)", data.decode("latin-1"))))


def test_elements_that_are_cut_do_not_say_what_is_left_out():
    parts = split(cut_document())
    assert [said(part) for part in parts] == [["one Alt", "one V"], ["any Desc", "two ActualText", "two T", "two V"]]
    assert [tree(part) for part in parts] == ["Document[P[0.0] Figure[] Figure[]]", "Document[Table[TD[0.1] TD[]]]"]
    reader = PdfReader(parts[0])
    document = reader.resolve(reader.resolve(reader.catalog["StructTreeRoot"])["K"])
    assert sorted(document.keys()) == ["A", "K", "Lang", "P", "S"]
    assert [reader.resolve(item).to_bytes() for item in reader.resolve(document["A"])] == [
        b"<< /O /Table /RowSpan 1 >>", b"0", b"<< /O /PrintField /Role /tv >>"]
    assert hashlib.sha256(b"".join(parts)).hexdigest() == CUT
    # With all of the pages nothing is left out, in any order; pages that are added apart are cut.
    every = ["any Desc", "both ActualText", "both Alt", "both E", "both F", "both Phoneme", "both Summary", "both T", "both V",
             "none Alt", "one Alt", "one V", "two ActualText", "two Alt", "two T", "two V"]
    assert said(merge([cut_document()])) == every
    out = Assembler()
    out.add_pages(cut_document(), [1, 0])
    assert said(out.to_bytes()) == every
    out = Assembler()
    reader = cut_document()
    out.add_pages(reader, [0])
    out.add_pages(reader, [1])
    assert said(out.to_bytes()) == sorted(said(parts[0]) + said(parts[1]))


def test_without_tags():
    reader = PdfReader(built("plain"))
    assert "StructTreeRoot" not in reader.catalog and "MarkInfo" not in reader.catalog and "Lang" not in reader.catalog
    for number in reader.object_numbers:
        obj = reader.get(number)
        d = obj.dictionary if isinstance(obj, PdfStream) else obj
        assert not isinstance(d, PdfDictionary) or not {"StructParent", "StructParents"} & set(d.keys())
    assert b"StructElem" not in built("plain")


def test_types_that_stand_for_others():
    def document(types: str, role_map: str) -> PdfReader:
        elements = types.split()
        return PdfReader(pdf({
            4: f"<</K[{refs(20, 20 + len(elements))}]/RoleMap<<{role_map}>>>>",
            **{number: f"<</S/{name}/Pg 10 0 R/K {number}>>" for number, name in enumerate(elements, 20)}},
            catalog="/StructTreeRoot 4 0 R"))

    a, b = document("X Y Caption", "/X/Title/Caption/P"), document("X Title Caption Y", "/X/Title/Title/H1/Y/X")
    c, d = document("Title X", "/Title/H1/X/X"), document("Y X", "/Y/X")
    roles = [f"{e.type}={e.role}" for e in PdfReader(merge([a, b, c, d])).structure()]
    assert roles == ["X=Title", "Y=Y", "Caption_2=P", "X_2=H1", "Title_2=H1", "Caption=Caption", "Y_2=H1",
                     "Title_2=H1", "X_3=X_3", "Y_3=X_3", "X_3=X_3"]


def test_damaged_trees_stay_small():
    def document(pages: int, elements: "dict[int, str]", top: str, more: str = "") -> PdfReader:
        return PdfReader(pdf({3: f"<</K[{top}]{more}>>", **elements}, catalog="/StructTreeRoot 3 0 R", pages=pages))

    start = time.perf_counter()
    # Loops, elements that several others have, content that is on no page, and what is no element.
    odd = document(1, {
        20: "<</S/P/K[20 0 R 21 0 R 22 0 R 0 [1 [2]] null (a)]/Pg 10 0 R>>", 21: "<</S/Span/K 20 0 R>>",
        22: "<</S/Span/K[<</Type/MCR/MCID 5/Pg 99 0 R>><</Type/MCR/MCID -1/Pg 10 0 R>><</Type/OBJR/Obj 10 0 R>>7]>>",
        23: "<</K 1/Pg 10 0 R>>", 24: "<</S/Div/K[]>>"}, "20 0 R 20 0 R 21 0 R 23 0 R 24 0 R 3 0 R 0")
    assert tree(merge([odd])) == "P[Span[0.7] 0.0] Div[]"
    # A number that is large needs no list that is as long.
    large = split(document(50, {100 + i: f"<</S/P/K 2147483647/Pg {10 + i} 0 R>>" for i in range(50)}, refs(100, 150)))
    assert len(large) == 50 and max(map(len, large)) < 40_000
    # One list of what many elements have, and one list of attributes with an ID that gets a new name.
    cells = document(1, {
        **{100 + i: "<</S/TD/K 90 0 R/Pg 10 0 R/ID(a)/A 91 0 R/Lang 94 0 R/C 95 0 R>>" for i in range(300)},
        90: f"[{'0 ' * 100}]", 91: f"[{'92 0 R ' * 200}]", 92: f"<</O/Table/Headers 93 0 R/X({'x' * 9000})>>",
        93: f"[{'(a)' * 3000}]", 94: f"({'y' * 50_000})", 95: f"[{'/big ' * 200}]"},
        refs(100, 400), "/ClassMap<</big 94 0 R>>")
    assert len(merge([cells, cells])) < 1_500_000
    # One list of attributes that are left out of many elements.
    tables = document(2, {
        **{100 + i: "<</S/Table/K[0<</Type/MCR/MCID 0/Pg 11 0 R>>]/Pg 10 0 R/A 91 0 R>>" for i in range(300)},
        91: f"[{'92 0 R ' * 200}]", 92: f"<</O/Table/Summary(a)/X({'x' * 9000})>>"}, refs(100, 400))
    assert max(map(len, split(tables))) < 100_000
    deep = document(2, {100 + i: f"<</S/P/K[{101 + i} 0 R]/Pg 11 0 R>>" for i in range(5000)}, "100 0 R")
    assert "StructTreeRoot" not in PdfReader(merge([deep])).catalog  # nothing in it
    assert time.perf_counter() - start < 10


def test_long_names_and_ids_are_not_copied_for_each_element():
    def document(size: int) -> PdfReader:
        return PdfReader(pdf({
            3: f"<</K[{refs(100, 700)}]/ClassMap<</big<</O/Layout/Size {size}>>>>>>",
            **{100 + i: "<</S/TD/K 0/Pg 10 0 R/ID(a)/C 95 0 R>>" for i in range(300)},
            **{400 + i: "<</S/TD/K 0/Pg 10 0 R/C[/big 95 0 R 1]/A<</O/Table/Headers[(a) 94 0 R]>>>>" for i in range(300)},
            94: f"({'y' * 50_000})", 95: f"/{'x' * 50_000}"}, catalog="/StructTreeRoot 3 0 R"))

    data = merge([document(1), document(2)])
    assert len(data) < 600_000
    assert hashlib.sha256(data).hexdigest() == "acbe3f032b1f25651e5dbe762bbde635058d5f85f5cde348b20399af41ce4229"
    reader = PdfReader(data)
    r = reader.resolve
    first, *_, last = r(r(reader.catalog["StructTreeRoot"])["K"])
    assert r(r(first)["C"]) == PdfName("x" * 50_000)
    assert [r(c) for c in r(r(last)["C"])] == [PdfName("big_2"), PdfName("x" * 50_000), PdfInteger(1)]
    headers = r(r(r(last)["A"])["Headers"])
    assert [r(h) for h in headers] == [PdfString(b"a_2"), PdfString(b"y" * 50_000)]


def test_splitting_a_large_tree_is_quick():
    pages = 1500
    reader = PdfReader(pdf({
        3: f"<</K 4 0 R/Namespaces[{'5 0 R ' * 20_000}]>>",
        4: f"<</S/Document/K[{refs(2000, 2000 + 20 * pages)}]>>", 5: "<</NS(a)>>",
        **{2000 + i: f"<</S/P/P 4 0 R/K {i % 20}/Pg {10 + i // 20} 0 R>>" for i in range(20 * pages)}},
        catalog="/StructTreeRoot 3 0 R", pages=pages))
    start = time.perf_counter()
    parts = split(reader)
    assert time.perf_counter() - start < 15
    assert tree(parts[-1]) == "Document[" + " ".join(f"P[0.{i}]" for i in range(20)) + "]"
