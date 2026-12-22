import hashlib

import pytest

from pdflib import Certification, Editor, PdfName, PdfPermissionError, PdfReader, Signer
from pdflib.objects import NULL, PdfInteger
from pdflib.signatures import read_certification
from test_signatures import CERTS, KEY, TIME, contract, signed_contract

# The same document in the Java and .NET suites: certified, filled in, and signed again.
CERTIFIED_SHA256 = "36e6ab7a7a1706cd5ede6c4b2991c64ac568d3753098ba685d30c6a40b344b8d"
SECOND_SHA256 = "fff5615c3cfc1d14055a1edcd181b8a76749dd50b74ea9d1e2abe0dc81ef9865"


def certified(level: Certification = Certification.FORM_FILLING) -> bytes:
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), rect=(72, 560, 220, 60), time=TIME, certify=level)
    return editor.to_bytes()


def second() -> bytes:
    editor = Editor(PdfReader(certified()))
    editor.set_field("name", "Bao")
    editor.sign(Signer(KEY, CERTS), time=TIME)
    return editor.to_bytes(incremental=True)


def test_same_in_every_language():
    assert hashlib.sha256(certified()).hexdigest() == CERTIFIED_SHA256
    assert hashlib.sha256(second()).hexdigest() == SECOND_SHA256


def test_certify_then_sign():
    first, approval = PdfReader(second()).signatures()
    assert first.valid and not first.covers_document and first.certification is Certification.FORM_FILLING
    assert approval.valid and approval.covers_document and approval.certification is None
    assert PdfReader(signed_contract()).signatures()[0].certification is None


CHANGES = [
    ("change its content", None, lambda e: e.page(0).draw_text("x", 72, 72)),
    ("change its content", None, lambda e: e.page(0).rotate(90)),
    ("change its content", None, lambda e: setattr(e.info, "title", "x")),
    ("change its content", None, lambda e: e.flatten_fields()),
    ("add form fields", None, lambda e: e.page(0).add_text_field("more", 72, 72, 50, 20)),
    ("add annotations", Certification.ANNOTATIONS, lambda e: e.page(0).add_note(72, 72, "x")),
    ("add annotations", Certification.ANNOTATIONS, lambda e: e.page(0).add_link(72, 72, 9, 9, "https://example.com")),
    ("fill in its form", Certification.FORM_FILLING, lambda e: e.set_field("name", "x")),
    ("sign it", Certification.FORM_FILLING, lambda e: e.sign(Signer(KEY, CERTS), time=TIME)),
]


@pytest.mark.parametrize("level", list(Certification))
def test_updates_keep_to_the_certification(level):
    data = certified(level)
    assert PdfReader(data).signatures()[0].certification is level
    for what, needs, change in CHANGES:
        editor = Editor(PdfReader(data))
        change(editor)
        if needs is not None and level >= needs:
            assert PdfReader(editor.to_bytes(incremental=True)).signatures()[0].valid
        else:
            with pytest.raises(PdfPermissionError, match=what):
                editor.to_bytes(incremental=True)
            editor.to_bytes()  # written anew, it is another document
    editor = Editor(PdfReader(data))
    editor.add_validation_data(Signer(KEY, CERTS).certificates)
    editor.to_bytes(incremental=True)


def test_must_be_the_first_signature():
    editor = Editor(PdfReader(signed_contract()))
    with pytest.raises(ValueError, match="first signature"):
        editor.sign(Signer(KEY, CERTS), certify=Certification.NO_CHANGES)
    with pytest.raises(ValueError):
        editor.sign(Signer(KEY, CERTS), certify=4)


@pytest.mark.parametrize("p, level", [(NULL, 2), (PdfInteger(3), 3), (PdfInteger(0), 1), (PdfInteger(9), 1),
                                      (PdfName("x"), 1)])
def test_odd_values(p, level):
    reader = PdfReader(certified())
    signature = reader.resolve(reader.resolve(reader.catalog["Perms"])["DocMDP"])
    signature["Reference"][0]["TransformParams"]["P"] = p
    assert read_certification(reader)[0] == level


def test_a_swapped_certificate_is_noticed():
    """The certificates in a signature are not signed, but the signed attributes name the signer's."""
    data = signed_contract()
    name = b"Ann Example".hex().upper().encode()
    assert data.count(name) == 1
    [sig] = PdfReader(data.replace(name, b"Bob Example".hex().upper().encode())).signatures()
    assert sig.intact and not sig.valid
    assert sig.problem == "the signature names another certificate as its signer's"
