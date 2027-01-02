"""What changed in a document after it was signed, and locks on its fields."""

import hashlib
import random
from dataclasses import replace
from datetime import timedelta
from pathlib import Path

import pytest

from pdflib import (
    Certification, Document, Editor, FieldLock, PdfError, PdfPermissionError, PdfReader, PdfSyntaxError,
    PdfUnsupportedError, Permission, Signer,
)
from test_signatures import CERTS, KEY, TIME, empty_signature_field

DATA = Path(__file__).resolve().parents[2] / "testdata"

# The same document in the Java and .NET suites: with a lock, filled in, and signed again.
LOCKED_SHA256 = "b7f13bafb4ab47b6597727e1ded2cc491aa132fb1b5a295f16113b4d1ae6eaac"


def form(tagged: bool = False) -> bytes:
    doc = Document()
    doc.tagged = tagged
    doc.info.title = "A form"
    page = doc.add_page()
    page.draw_text("Contract", 72, 720)
    page.add_text_field("name", 72, 650, 200, 20, "Ann")
    page.add_text_field("city", 72, 620, 200, 20, "Hanoi")
    page.add_checkbox("agreed", 72, 590)
    page.add_link(72, 720, 50, 12, "https://example.com")
    doc.add_page().draw_text("Second page", 72, 720)
    return doc.to_bytes()


def signed(data: bytes | None = None, level: Certification | None = None, lock: FieldLock | None = None,
           field: str | None = None, rect=(72, 400, 220, 60)) -> bytes:
    editor = Editor(PdfReader(form() if data is None else data))
    editor.sign(Signer(KEY, CERTS), field, rect=rect, time=TIME, certify=level, lock=lock)
    return editor.to_bytes(incremental=True)


def update(data: bytes, change, free: bool = False, tagged: bool = False) -> bytes:
    """The document with an update; ``free`` from what its signatures allow."""
    editor = Editor(PdfReader(data))
    if tagged:
        editor.tagged = True
    change(editor)
    if free:
        editor._check_certification = lambda: None
    return editor.to_bytes(incremental=True)


def changes(data: bytes, index: int = 0):
    reader = PdfReader(data)
    return [(c.kind.value, c.action, c.name, c.page, c.allowed)
            for c in reader.changes_since(reader.signatures()[index])]


def sign_again(editor: Editor) -> None:
    editor.sign(Signer(KEY, CERTS), "Approval", time=TIME + timedelta(hours=1), rect=(320, 400, 200, 50))


def append(data: bytes, edits: list[str], tagged: bool = False) -> bytes:
    """The document with an update, as testdata/signature-changes.txt describes it."""
    bodies: dict[int, bytes] = {}
    catalog = 25 if tagged else 16
    root = f"/Root {catalog} 0 R /Info {catalog + 1} 0 R"
    for edit in edits:
        kind, *parts = edit.split(" | ")
        if kind == "trailer":
            root = parts[0]
            continue
        number = int(kind.split(" ")[1])
        if kind.startswith("new "):
            bodies[number] = parts[0].encode("latin-1")
            continue
        body = bodies.get(number)
        if body is None:
            start = data.rindex(b"\n%d 0 obj\n" % number)
            body = data[start:data.index(b"\nendobj", start)].split(b"\n", 2)[2]
        assert parts[0].encode("latin-1") in body, edit
        other = "" if parts[1] == "-" else parts[1]
        bodies[number] = body.replace(parts[0].encode("latin-1"), other.encode("latin-1"), 1)
    out = bytearray(data)
    xref = b"xref\n"
    for number, body in bodies.items():
        xref += b"%d 1\n%010d 00000 n\r\n" % (number, len(out))
        out += b"%d 0 obj\n%s\nendobj\n" % (number, body)
    previous = int(data[data.rindex(b"startxref") + 9:data.rindex(b"%%EOF")])
    start = len(out)
    return bytes(out + xref + b"trailer\n<< /Size 5000 /Prev %d %s >>\nstartxref\n%d\n%%%%EOF\n"
                 % (previous, root.encode("latin-1"), start))


def read_cases() -> list[tuple[str, str, list[str], list[str]]]:
    """The cases of the file: name, options, edits and what is expected."""
    cases: list[tuple[str, str, list[str], list[str]]] = []
    for line in (DATA / "signature-changes.txt").read_text("ascii").split("\n"):
        if line.startswith("case "):
            name, _, options = line[5:].partition(" | ")
            cases.append((name, options, [], []))
        elif line.startswith("= "):
            cases[-1][3].append(line)
        elif line and not line.startswith("#"):
            cases[-1][2].append(line)
    return cases


def run_case(options: str, edits: list[str]) -> list[str]:
    tagged, level, lock = False, None, None
    for option in options.split(" "):
        key, _, value = option.partition("=")
        if key == "tagged":
            tagged = True
        elif key == "level":
            level = Certification(int(value))
        elif key == "all":
            lock = FieldLock.all()
        elif key:
            lock = (FieldLock.only if key == "only" else FieldLock.all_but)(value.split(","))
    data = form(tagged)
    before = [edit[7:] for edit in edits if edit.startswith("before ")]
    if before:
        data = append(data, before, tagged)
    data = append(signed(data, level, lock), [edit for edit in edits if not edit.startswith("before ")], tagged)
    reader = PdfReader(data)
    [sig] = [s for s in reader.signatures() if s.name == "Signature1"]
    assert sig.valid and sig.certification == level
    return [f"= {c.kind.value} | {c.action} | {c.name} | {'-' if c.page is None else c.page} | "
            f"{'yes' if c.allowed else 'no'}" for c in reader.changes_since(sig)]


@pytest.mark.parametrize("name, options, edits, expected", read_cases(), ids=lambda value: str(value)[:40])
def test_changes(name, options, edits, expected):
    assert run_case(options, edits) == expected


def locked() -> bytes:
    data = signed(lock=FieldLock.only(["name", "agreed"]), level=Certification.FORM_FILLING)
    data = update(data, lambda e: e.set_field("city", "Hue"))
    return update(data, sign_again)


def test_same_in_every_language():
    assert hashlib.sha256(locked()).hexdigest() == LOCKED_SHA256


def test_lock_and_digest():
    reader = PdfReader(locked())
    first, second = reader.signatures()
    assert first.lock == FieldLock("Include", ("name", "agreed")) and second.lock is None
    assert first.valid and second.valid and first.digest == "SHA-256"
    assert changes(reader.data) == [("field value", "changed", "city", 0, True),
                                    ("signature", "added", "Approval", 0, True)]
    assert changes(reader.data, 1) == []
    [widget] = [f for f in reader.fields() if f.name == "Signature1"]
    lock = reader.resolve(widget.dictionary["Lock"])
    assert lock["Type"].value == "SigFieldLock" and lock["Action"].value == "Include" and len(lock["Fields"]) == 2
    editor = Editor(PdfReader(form()))
    editor.sign(Signer(KEY, CERTS, "SHA-512"), time=TIME)
    assert PdfReader(editor.to_bytes()).signatures()[0].digest == "SHA-512"


def test_what_a_lock_covers():
    only, but, every = FieldLock.only(["a", "b.c"]), FieldLock.all_but(["a", "b.c"]), FieldLock.all()
    for name, covered in (("a", True), ("a.x", True), ("a.x.y", True), ("ab", False), ("b", False), ("b.c", True),
                          ("b.c.d", True), ("b.cd", False), ("", False)):
        assert (only.covers(name), but.covers(name), every.covers(name)) == (covered, not covered, True)
    for wrong in ([], [""], ["a", ""]):
        with pytest.raises(ValueError, match="names of fields"):
            FieldLock.only(wrong)
    with pytest.raises(TypeError):
        FieldLock.all_but("name")


def test_updates_keep_to_a_lock():
    data = signed(lock=FieldLock.all_but(["city"]))
    update(data, lambda e: e.set_field("city", "Hue"))
    update(data, sign_again)  # a new field has no value that was locked
    with pytest.raises(PdfPermissionError, match="locks the field 'name'"):
        update(data, lambda e: e.set_field("name", "Bo"))
    editor = Editor(PdfReader(data))
    editor.set_field("name", "Bo")
    editor.to_bytes()  # whole, without the signatures
    with pytest.raises(TypeError, match="FieldLock"):
        Editor(PdfReader(form())).sign(Signer(KEY, CERTS), lock="name")


def test_an_empty_field_says_what_it_locks():
    data = empty_signature_field()
    data = data.replace(b"/T (Sign here)", b"/T (Sign here) /Lock << /Action /Include /Fields [(other)] >>")
    editor = Editor(PdfReader(data))  # repaired
    with pytest.raises(ValueError, match="says itself which fields it locks"):
        editor.sign(Signer(KEY, CERTS), "Sign here", lock=FieldLock.all())
    editor.sign(Signer(KEY, CERTS), "Sign here", time=TIME)
    [sig] = PdfReader(editor.to_bytes()).signatures()
    assert sig.valid and sig.lock == FieldLock.only(["other"])


@pytest.mark.parametrize("tagged", [False, True])
@pytest.mark.parametrize("level", [None, *Certification])
def test_what_the_editor_lets_through_is_allowed(level, tagged):
    """An editor keeps to a certification: what it refuses is a change that is not allowed, and the other way round."""
    data = signed(form(tagged), level)
    for change in (lambda e: e.set_field("name", "Bo"), lambda e: e.set_field("agreed", True), sign_again,
                   lambda e: e.page(1).add_note(72, 72, "x"), lambda e: e.page(1).draw_text("x", 72, 72),
                   lambda e: e.page(0).rotate(90), lambda e: e.page(1).add_text_field("new", 72, 72, 100, 20),
                   lambda e: e.delete_page(1), lambda e: e.move_page(1, 0),
                   lambda e: e.add_validation_data(Signer(KEY, CERTS).certificates)):
        found = changes(update(data, change, free=True, tagged=tagged))
        assert found
        try:
            update(data, change, tagged=tagged)
            refused = False
        except PdfPermissionError:
            refused = True
        if level is not None:
            assert refused == (not all(c[4] for c in found))


def test_encrypted():
    doc = Document()
    doc.add_page().add_text_field("name", 72, 650, 200, 20, "Ann")
    doc.encrypt("user", "owner", Permission.ALL)
    editor = Editor(PdfReader(doc.to_bytes(), "user"))
    editor.sign(Signer(KEY, CERTS), time=TIME)
    editor = Editor(PdfReader(editor.to_bytes(incremental=True), "user"))
    editor.set_field("name", "Bo")
    reader = PdfReader(editor.to_bytes(incremental=True), "user")
    assert [(c.name, c.kind.value) for c in reader.changes_since(reader.signatures()[0])] == [("name", "field value")]


def test_what_cannot_be_compared():
    data = signed()
    updated = update(data, lambda e: e.set_field("name", "Bo"))
    reader = PdfReader(updated)
    [sig] = reader.signatures()
    with pytest.raises(PdfSyntaxError, match="does not have the signature"):
        reader.changes_since(replace(sig, name="Another"))
    tampered = PdfReader(updated.replace(b"(Contract)", b"(Kontract)"))
    with pytest.raises(ValueError, match="changed after it was signed"):
        tampered.changes_since(tampered.signatures()[0])
    repaired = PdfReader(updated[:updated.rindex(b"startxref")] + b"startxref\n99999999\n%%EOF\n")
    with pytest.raises(PdfSyntaxError, match="damaged"):
        repaired.changes_since(repaired.signatures()[0])


def test_versions_that_take_too_long_to_compare():
    """Objects that all refer to each other, and an update with as many that do so in another order."""
    count = 250

    def crossed(first: int, power: int) -> list[str]:
        lists = ((first + (n ** power + power * i) % count for i in range(count)) for n in range(count))
        return [f"new {first + n} | [{' '.join(f'{m} 0 R' for m in numbers)}]" for n, numbers in enumerate(lists)]

    data = signed(append(form(), [*crossed(1000, 1), "edit 3 | /Contents | /X 1000 0 R /Contents"]))
    reader = PdfReader(append(data, [*crossed(2000, 2), "edit 3 | /X 1000 0 R | /X 2000 0 R"]))
    [sig] = reader.signatures()
    with pytest.raises(PdfUnsupportedError, match="too long to compare"):
        reader.changes_since(sig)


def test_damaged_updates():
    """Whatever an update does, there is an answer or an error."""
    data = signed(form(True), lock=FieldLock.only(["name"]))
    update_bytes = append(data, ["edit 9 | /V (Ann) | /V (Bob)", "edit 17 | 20 0 R | 20 0 R 61 0 R",
                                 "edit 2 | /Annots [ | /Annots [41 0 R ",
                                 "new 41 | << /Subtype /Text /Rect [0 0 9 9] >>",
                                 "new 61 | << /Type /StructElem /S /P /P 17 0 R >>",
                                 "edit 24 | 1 [23 0 R] | 1 [23 0 R]",
                                 "edit 25 | /Type /Catalog | /Type /Catalog"], True)
    chance = random.Random(3)
    compared = 0
    for _ in range(400):
        damaged = bytearray(update_bytes)
        for _ in range(chance.randrange(1, 4)):
            damaged[chance.randrange(len(data), len(damaged))] = chance.choice(b"0123456789 /<>[]()R")
        try:
            reader = PdfReader(bytes(damaged))
            for sig in reader.signatures():
                reader.changes_since(sig)
                compared += 1
        except PdfError:
            pass
    assert compared > 50
