import hashlib
import io
import re
import shutil
import subprocess
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pypdf
import pytest

from pdflib import (
    Document, Editor, PdfName, PdfPermissionError, PdfReader, PdfString, PdfWriter, Permission, Signer, signatures,
)

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"
SIGNING = TESTDATA / "signing"
KEY = (SIGNING / "signer-key.pem").read_text()
CERTS = (SIGNING / "signer.pem").read_text() + (SIGNING / "ca.pem").read_text()
TIME = datetime(2026, 12, 14, 12, 0, 0, tzinfo=timezone.utc)

# The same document signed the same way in the Java and .NET suites.
SIGNED_SHA256 = "3d1df98e1efaac5eea9996d285cb88bf0e801d34fe15d60e8a04e2d5fea9486c"


def contract() -> bytes:
    doc = Document()
    page = doc.add_page()
    page.draw_text("Contract", 72, 720)
    page.add_text_field("name", 72, 650, 200, 20, "Ann")
    return doc.to_bytes()


def signed_contract(**kwargs) -> bytes:
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), rect=(72, 560, 220, 60), reason="I agree", location="Hanoi", time=TIME,
                **kwargs)
    return editor.to_bytes(incremental=True)


def signed_parts(data: bytes) -> tuple[bytes, bytes]:
    """The signed bytes and the CMS message of the last signature in ``data``."""
    match = list(re.finditer(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data))[-1]
    a, b, c = (int(g) for g in match.groups())
    return data[:a] + data[b:b + c], bytes.fromhex(data[a + 1:b - 1].decode())


def test_identical_across_languages():
    data = signed_contract()
    assert hashlib.sha256(data).hexdigest() == SIGNED_SHA256


def test_sign_and_verify():
    original = contract()
    data = signed_contract()
    assert data.startswith(original)
    [sig] = PdfReader(data).signatures()
    assert sig.valid and sig.intact and sig.covers_document and sig.problem is None
    assert (sig.name, sig.signer, sig.reason, sig.location, sig.contact_info) == (
        "Signature1", "Ann Example", "I agree", "Hanoi", None)
    assert sig.signing_time == TIME
    assert sig.sub_filter == "ETSI.CAdES.detached"
    assert sig.signed_length == len(data)
    assert sorted(c.common_name for c in sig.certificates) == ["Ann Example", "PDFlib Test CA"]
    assert sig.signer_certificate.common_name == "Ann Example"
    assert sig.signer_certificate.subject == "O=PDFlib tests, CN=Ann Example"
    assert sig.signer_certificate.issuer == "O=PDFlib tests, CN=PDFlib Test CA"
    assert sig.signer_certificate.serial_number == 0x1234
    fields = {f.name: f for f in PdfReader(data).fields()}
    assert fields["Signature1"].kind == "signature" and fields["Signature1"].widgets[0].rect == (72, 560, 292, 620)
    assert fields["name"].value == "Ann"
    acro = PdfReader(data).resolve(PdfReader(data).catalog["AcroForm"])
    assert acro["SigFlags"].value == 3
    pdf = pypdf.PdfReader(io.BytesIO(data), strict=True)
    assert pdf.get_fields()["Signature1"]["/FT"] == "/Sig"


@pytest.mark.skipif(shutil.which("openssl") is None, reason="needs the openssl command")
def test_openssl_verifies(tmp_path):
    """OpenSSL, an independent implementation, checks the CMS message and the chain."""
    for digest in ("SHA-256", "SHA-384", "SHA-512"):
        editor = Editor(PdfReader(contract()))
        editor.sign(Signer(KEY, CERTS, digest=digest), time=TIME)
        content, cms = signed_parts(editor.to_bytes())
        (tmp_path / "content").write_bytes(content)
        (tmp_path / "cms").write_bytes(cms)
        subprocess.run(["openssl", "cms", "-verify", "-inform", "DER", "-in", tmp_path / "cms", "-content",
                        tmp_path / "content", "-binary", "-CAfile", SIGNING / "ca.pem", "-purpose", "any",
                        "-out", tmp_path / "out"], check=True, capture_output=True)


@pytest.mark.skipif(shutil.which("openssl") is None, reason="needs the openssl command")
def test_verify_a_signature_made_by_openssl(tmp_path, monkeypatch):
    """A CMS message from OpenSSL (with a signing time and other attributes) verifies too."""
    monkeypatch.setattr(Signer, "_contents_size", lambda self, timestamp=None: 8000)
    monkeypatch.setattr(Signer, "_cms", lambda self, digest, signature=None, timestamp=None: bytes(8000))
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), time=TIME)
    data = bytearray(editor.to_bytes())
    content, _ = signed_parts(bytes(data))
    (tmp_path / "content").write_bytes(content)
    subprocess.run(["openssl", "cms", "-sign", "-binary", "-outform", "DER", "-in", tmp_path / "content",
                    "-signer", SIGNING / "signer.pem", "-inkey", SIGNING / "signer-key.pem",
                    "-certfile", SIGNING / "ca.pem", "-md", "sha256", "-out", tmp_path / "cms"], check=True)
    cms = (tmp_path / "cms").read_bytes().hex().upper().encode()
    start = data.index(b"/Contents <") + len(b"/Contents <")
    data[start:start + len(cms)] = cms
    [sig] = PdfReader(bytes(data)).signatures()
    assert sig.valid, sig.problem
    assert sig.signer == "Ann Example"
    data[200] ^= 1  # a change inside the signed bytes
    [sig] = PdfReader(bytes(data)).signatures()
    assert not sig.intact and not sig.valid and "changed" in sig.problem


def test_changes_after_signing():
    data = signed_contract()
    # A byte changed inside the signed range.
    index = data.index(b"Contract")
    tampered = data[:index] + b"C0ntract" + data[index + 8:]
    [sig] = PdfReader(tampered).signatures()
    assert not sig.intact and not sig.valid and sig.problem == "the document was changed after it was signed"
    # An incremental update after signing: still valid, for the earlier version.
    editor = Editor(PdfReader(data))
    editor.page(0).draw_text("Added later", 72, 500)
    updated = editor.to_bytes(incremental=True)
    [sig] = PdfReader(updated).signatures()
    assert sig.valid and not sig.covers_document and sig.signed_length == len(data)
    # A signature value replaced by another one of the same size.
    _, cms = signed_parts(data)
    forged = data.replace(cms.hex().upper().encode(), (cms[:-1] + bytes([cms[-1] ^ 1])).hex().upper().encode())
    [sig] = PdfReader(forged).signatures()
    assert sig.intact and not sig.valid and sig.problem == "the signature does not match the signer's certificate"


def test_byte_range_must_leave_out_only_the_contents():
    data = signed_contract()
    match = re.search(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data)
    a, b, c = (int(g) for g in match.groups())
    for ranges in ([0, a - 10, b, c], [0, a, b, c + 50], [5, a - 5, b, c]):
        text = b"[%d %d %d %d" % tuple(ranges)
        bad = data[:match.start() + 11] + text.ljust(match.end() - match.start() - 12) + b"]" + data[match.end():]
        [sig] = PdfReader(bad).signatures()
        assert not sig.valid and sig.problem


def test_two_signatures():
    first = signed_contract()
    editor = Editor(PdfReader(first))
    editor.sign(Signer(KEY, CERTS), "Approval", page=0, rect=(320, 560, 220, 60), reason="Approved",
                time=TIME + timedelta(hours=1))
    second = editor.to_bytes(incremental=True)
    sigs = PdfReader(second).signatures()
    assert [(s.name, s.valid, s.covers_document) for s in sigs] == [
        ("Signature1", True, False), ("Approval", True, True)]
    editor = Editor(PdfReader(second))
    with pytest.raises(ValueError, match="already signed"):
        editor.sign(Signer(KEY, CERTS), "Approval")
    with pytest.raises(ValueError, match="not a signature field"):
        editor.sign(Signer(KEY, CERTS), "name")
    editor.sign(Signer(KEY, CERTS))
    third = editor.to_bytes(incremental=True)
    assert [s.name for s in PdfReader(third).signatures()] == ["Signature1", "Approval", "Signature2"]


def empty_signature_field() -> bytes:
    w = PdfWriter()
    pages = w.reserve()
    page = w.reserve()
    field = w.add({"FT": PdfName("Sig"), "T": PdfString(b"Sign here"), "Type": PdfName("Annot"),
                   "Subtype": PdfName("Widget"), "Rect": [100, 100, 300, 150], "P": page, "F": 4})
    w.set(page, {"Type": PdfName("Page"), "Parent": pages, "MediaBox": [0, 0, 400, 400], "Annots": [field]})
    w.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
    root = w.add({"Type": PdfName("Catalog"), "Pages": pages, "AcroForm": {"Fields": [field]}})
    return w.to_bytes(root)


def test_sign_an_empty_field():
    editor = Editor(PdfReader(empty_signature_field()))
    with pytest.raises(ValueError, match="keeps its place"):
        editor.sign(Signer(KEY, CERTS), "Sign here", rect=(0, 0, 10, 10))
    editor.sign(Signer(KEY, CERTS), "Sign here", reason="Seen", time=TIME)
    data = editor.to_bytes(incremental=True)
    reader = PdfReader(data)
    [sig] = reader.signatures()
    assert sig.valid and sig.name == "Sign here" and sig.reason == "Seen"
    [field] = reader.fields()
    assert field.widgets[0].rect == (100, 100, 300, 150)
    widget = field.dictionary
    bbox = reader.resolve(reader.resolve(widget["AP"])["N"]).dictionary["BBox"]
    assert [v.value for v in bbox] == [0, 0, 200, 50]
    assert reader.resolve(reader.catalog["AcroForm"])["SigFlags"].value == 3


def test_sign_encrypted_document():
    doc = Document()
    doc.add_page().draw_text("Secret contract", 72, 720)
    doc.encrypt("user", "owner", Permission.ALL)
    data = doc.to_bytes()
    editor = Editor(PdfReader(data, "user"))
    editor.sign(Signer(KEY, CERTS), rect=(72, 560, 220, 60), reason="Agreed", time=TIME)
    signed = editor.to_bytes(incremental=True)
    assert b"Agreed" not in signed  # the reason is encrypted; the signature value is not (7.6.1)
    [sig] = PdfReader(signed, "owner").signatures()
    assert sig.valid and sig.reason == "Agreed"
    # pypdf reads the pages; it cannot read the signature dictionary, as it tries
    # to decrypt the signature value, which writers leave in the clear (ISO 32000-2, 7.6.2).
    pdf = pypdf.PdfReader(io.BytesIO(signed), strict=True)
    pdf.decrypt("user")
    assert "Secret contract" in pdf.pages[0].extract_text()
    # Without the right to add fields, a user cannot add a signature field.
    doc = Document()
    doc.add_page()
    doc.encrypt("user", "owner", Permission.PRINT | Permission.FILL_FORMS)
    editor = Editor(PdfReader(doc.to_bytes(), "user"))
    editor.sign(Signer(KEY, CERTS))
    with pytest.raises(PdfPermissionError, match="add a signature field"):
        editor.to_bytes()


def test_signers():
    pkcs1 = (SIGNING / "signer-key-pkcs1.pem").read_text()
    a = Editor(PdfReader(contract()))
    a.sign(Signer(pkcs1, [(SIGNING / "signer.pem").read_bytes(), (SIGNING / "ca.pem").read_bytes()]), time=TIME)
    b = Editor(PdfReader(contract()))
    b.sign(Signer(KEY, CERTS), time=TIME)
    assert a.to_bytes() == b.to_bytes()
    # A signer whose key is elsewhere gets the bytes to sign.
    key = signatures._RsaKey(signatures._private_key(KEY))
    seen = []

    def sign(data: bytes) -> bytes:
        seen.append(data)
        return key.sign("SHA-256", data)

    c = Editor(PdfReader(contract()))
    c.sign(Signer.external(CERTS, sign), time=TIME)
    assert c.to_bytes() == b.to_bytes() and seen[0][0] == 0x31
    with pytest.raises(ValueError, match="does not belong"):
        Signer((SIGNING / "other-key.pem").read_text(), CERTS)
    with pytest.raises(ValueError, match="encrypted"):
        Signer("-----BEGIN ENCRYPTED PRIVATE KEY-----\nAAAA\n-----END ENCRYPTED PRIVATE KEY-----", CERTS)
    with pytest.raises(ValueError, match="no certificate"):
        Signer(KEY, "")
    with pytest.raises(ValueError, match="SHA-256"):
        Signer(KEY, CERTS, digest="MD5")
    bad = Editor(PdfReader(contract()))
    bad.sign(Signer.external(CERTS, lambda data: b"short"))
    with pytest.raises(ValueError, match="not the 256"):
        bad.to_bytes()


def test_checks():
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS))
    with pytest.raises(ValueError, match="once an edit"):
        editor.sign(Signer(KEY, CERTS))
    editor.flatten_fields()
    with pytest.raises(ValueError, match="flattened and signed"):
        editor.to_bytes()
    editor = Editor(PdfReader(contract()))
    with pytest.raises(ValueError, match="not a signature field"):
        editor.sign(Signer(KEY, CERTS), "name")
    with pytest.raises(ValueError, match="cannot contain"):
        editor.sign(Signer(KEY, CERTS), "a.b")
    with pytest.raises(ValueError, match="positive width"):
        editor.sign(Signer(KEY, CERTS), rect=(0, 0, 0, 10))
    with pytest.raises(IndexError):
        editor.sign(Signer(KEY, CERTS), page=3)


def test_damaged_signatures_are_reported():
    data = signed_contract()
    _, cms = signed_parts(data)
    hexed = cms.hex().upper().encode()
    for broken in (b"31" + hexed[2:], hexed[:40] + b"F" * (len(hexed) - 40)):
        [sig] = PdfReader(data.replace(hexed, broken)).signatures()
        assert not sig.valid and sig.problem
    unsupported = data.replace(b"/SubFilter /ETSI.CAdES.detached", b"/SubFilter /adbe.x509.rsa_sha1 ")
    [sig] = PdfReader(unsupported).signatures()
    assert not sig.valid and "not supported" in sig.problem


def test_pdf_dates():
    assert signatures.pdf_date(datetime(2026, 1, 2, 3, 4, 5, tzinfo=timezone(timedelta(hours=-5, minutes=-30)))) \
        == "D:20260102030405-05'30'"
    assert signatures.parse_pdf_date("D:20260102030405-05'30'") == datetime(
        2026, 1, 2, 3, 4, 5, tzinfo=timezone(timedelta(hours=-5, minutes=-30)))
    assert signatures.parse_pdf_date("D:2026") == datetime(2026, 1, 1, tzinfo=timezone.utc)
    assert signatures.parse_pdf_date("D:20261399") is None
    assert signatures.parse_pdf_date("nonsense") is None
    # zones past 14 hours, year 0, and digits that are not ASCII
    for bad in ("D:20260102030405+15'00'", "D:20260102030405-9900", "D:00000101", "D:202\u0666"):
        assert signatures.parse_pdf_date(bad) is None
    assert signatures.parse_pdf_date("D:2026\u00b2\u00b2") == datetime(2026, 1, 1, tzinfo=timezone.utc)


def test_fixture_signed_by_openssl():
    """testdata/signing/openssl-signed.pdf: a signature OpenSSL made (make_signed.py)."""
    data = (SIGNING / "openssl-signed.pdf").read_bytes()
    [sig] = PdfReader(data).signatures()
    assert sig.valid and sig.covers_document and sig.signer == "Ann Example" and sig.reason == "Test"
    tampered = bytearray(data)
    tampered[data.index(b"Signed by OpenSSL")] ^= 0x20
    [sig] = PdfReader(bytes(tampered)).signatures()
    assert not sig.intact and not sig.valid
