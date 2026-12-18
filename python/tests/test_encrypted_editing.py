import hashlib
import io
from pathlib import Path

import pypdf
import pytest

from pdflib import Document, Editor, PdfPermissionError, PdfReader, Permission, security

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"

# Files from PDFBox and pypdf, each with user password "user" (or none) and owner password "owner".
FIXTURES = [("rc4-40-r2.pdf", "user"), ("rc4-40.pdf", "user"), ("rc4-128.pdf", "user"), ("aes-128.pdf", "user"),
            ("aes-256.pdf", "user"), ("aes-256-r5.pdf", "user"), ("aes-256-no-user-password.pdf", "")]


def deterministic_random():
    """Repeatable "random" bytes: SHA-256 of a counter, as in test_security and the Java and .NET suites."""
    counter = 0

    def take(n):
        nonlocal counter
        out = b""
        while len(out) < n:
            out += hashlib.sha256(b"pdflib test random " + counter.to_bytes(4, "big")).digest()
            counter += 1
        return out[:n]

    return take


@pytest.mark.parametrize("name,password", FIXTURES)
@pytest.mark.parametrize("incremental", [True, False])
def test_edit_encrypted_fixtures(name, password, incremental):
    data = (TESTDATA / name).read_bytes()
    original = PdfReader(data, password)
    editor = Editor(original)
    editor.page(0).draw_text("Edited text", 72, 100)
    editor.page(0).add_note(300, 100, "A secret note")
    editor.info.title = "Edited title"
    out = editor.to_bytes(incremental=incremental)
    if incremental:
        assert out.startswith(data)
    # Still encrypted with the same keys: both passwords open it, and nothing new is in the clear.
    assert b"Edited text" not in out and b"secret note" not in out and b"Edited title" not in out
    for pw in (password, "owner"):
        reader = PdfReader(out, pw)
        assert reader.is_encrypted
        assert "Edited text" in reader.extract_text(0)
        assert reader.extract_text(0).startswith(original.extract_text(0)[:10])
        assert reader.annotations(0)[-1].contents == "A secret note"
        assert reader.info["Title"].to_text() == "Edited title"
    pdf = pypdf.PdfReader(io.BytesIO(out), strict=True)
    pdf.decrypt(password)
    assert "Edited text" in pdf.pages[0].extract_text()
    assert pdf.metadata.title == "Edited title"


def secret_form(permissions=Permission.PRINT | Permission.FILL_FORMS, object_streams=False):
    doc = Document(object_streams=object_streams)
    page = doc.add_page()
    page.draw_text("Secret form", 72, 720)
    page.add_text_field("name", 72, 650, 200, 20, "Ann")
    page.add_checkbox("ok", 72, 620)
    doc.encrypt("user", "owner", permissions)
    return doc.to_bytes()


def test_identical_across_languages(monkeypatch):
    """Built and edited the same way in the Java and .NET suites; see ENCRYPTED_EDIT_SHA256."""
    monkeypatch.setattr(security, "random_bytes", deterministic_random())
    data = secret_form()
    owner = Editor(PdfReader(data, "owner"))
    owner.page(0).draw_text("Approved", 300, 720, color=(0, 0.5, 0))
    owner.page(0).add_note(400, 700, "Checked")
    data = owner.to_bytes(incremental=True)
    user = Editor(PdfReader(data, "user"))
    user.set_field("name", "Bob")
    user.set_field("ok", True)
    data = user.to_bytes(incremental=True)
    assert hashlib.sha256(data).hexdigest() == ENCRYPTED_EDIT_SHA256
    reader = PdfReader(data, "user")
    assert [(f.name, f.value) for f in reader.fields()] == [("name", "Bob"), ("ok", "Yes")]
    assert "Approved" in reader.extract_text(0)


ENCRYPTED_EDIT_SHA256 = "68c4c4d851fd634a6963476d38deb6eaf45a802ac2e667a1183f630b644cd304"


def test_permissions():
    data = secret_form(Permission.PRINT | Permission.FILL_FORMS)
    user = PdfReader(data, "user")
    for change, what in [(lambda e: e.page(0).draw_text("x", 0, 0), "change its content"),
                         (lambda e: e.page(0).rotate(90), "change its content"),
                         (lambda e: setattr(e.info, "title", "x"), "change its content"),
                         (lambda e: e.flatten_fields(), "change its content"),
                         (lambda e: e.add_layer("Notes"), "change its content"),
                         (lambda e: e.page(0).add_note(0, 0, "x"), "add annotations"),
                         (lambda e: e.page(0).add_link(0, 0, 10, 10, "https://example.com"), "add annotations"),
                         (lambda e: e.page(0).add_text_field("new", 0, 0, 10, 10), "add form fields")]:
        editor = Editor(user)
        change(editor)
        with pytest.raises(PdfPermissionError, match=what):
            editor.to_bytes()
    # Filling in is allowed by "fill forms"; the owner may do anything.
    editor = Editor(user)
    editor.set_field("name", "Bob")
    assert PdfReader(editor.to_bytes(incremental=True), "owner").fields()[0].value == "Bob"
    editor = Editor(PdfReader(data, "owner"))
    editor.page(0).draw_text("x", 0, 0)
    editor.flatten_fields()
    assert PdfReader(editor.to_bytes(), "user").fields() == []
    # Without "fill forms" or "annotate", filling in is refused.
    editor = Editor(PdfReader(secret_form(Permission.PRINT), "user"))
    editor.set_field("ok", True)
    with pytest.raises(PdfPermissionError, match="fill in its form"):
        editor.to_bytes()
    # "Annotate" allows notes and filling in, not drawing.
    annotate = PdfReader(secret_form(Permission.ANNOTATE), "user")
    editor = Editor(annotate)
    editor.page(0).add_note(0, 0, "fine")
    editor.set_field("ok", True)
    editor.to_bytes()


def test_fill_and_flatten_encrypted_form():
    data = secret_form(Permission.ALL)
    editor = Editor(PdfReader(data, "user"))
    editor.set_field("name", "Zoë")
    editor.set_field("ok", True)
    editor.flatten_fields()
    out = editor.to_bytes()
    reader = PdfReader(out, "user")
    assert reader.fields() == [] and reader.annotations(0) == []
    assert "Zoë" in reader.extract_text(0)
    pdf = pypdf.PdfReader(io.BytesIO(out), strict=True)
    pdf.decrypt("user")
    assert "Zoë" in pdf.pages[0].extract_text()


def test_encrypted_file_with_object_streams():
    """The update of a file whose cross-reference table is a stream is a stream too,
    and stays unencrypted, as is the rule (7.6.1)."""
    data = secret_form(Permission.ALL, object_streams=True)
    editor = Editor(PdfReader(data, "user"))
    editor.page(0).draw_text("More", 72, 600)
    editor.set_field("name", "Bob")
    out = editor.to_bytes(incremental=True)
    assert out.startswith(data) and out.count(b"/Type /XRef") == 2
    reader = PdfReader(out, "owner")
    assert "More" in reader.extract_text(0) and reader.fields()[0].value == "Bob"
    pdf = pypdf.PdfReader(io.BytesIO(out), strict=True)
    pdf.decrypt("owner")
    assert "More" in pdf.pages[0].extract_text()
    assert pdf.get_fields()["name"]["/V"] == "Bob"
