"""Encryption for certificates: the public-key security handler (ISO 32000-2, 7.6.5)."""

import hashlib
import shutil
import subprocess

import pytest
from test_security import deterministic_random
from test_signatures import SIGNING

from pdflib import CertificateKey, Document, Editor, PdfPasswordError, PdfReader, PdfWriter, Permission, security
from pdflib import recipients as _recipients
from pdflib.objects import PdfArray, PdfDictionary, PdfName, PdfString

EVE = (SIGNING / "recipient-a.pem").read_text()
FAY = (SIGNING / "recipient-b.pem").read_text()


def key(name: str) -> CertificateKey:
    return CertificateKey((SIGNING / f"recipient-{name}-key.pem").read_text(),
                          (SIGNING / f"recipient-{name}.pem").read_text())


# The same bytes in the Java and .NET suites.
FOR_CERTIFICATES_SHA256 = "b733bbc7ae165ff1cb87245e76f62986fb32732878893dbdadba006c0215361e"


def for_certificates() -> bytes:
    doc = Document()
    doc.add_page().draw_text("Secret for Eve and Fay", 72, 700)
    doc.info.title = "Private papers"
    doc.encrypt_for(EVE, Permission.PRINT | Permission.FILL_FORMS)
    doc.encrypt_for(FAY)
    return doc.to_bytes()


def test_identical_across_languages(monkeypatch):
    monkeypatch.setattr(security, "random_bytes", deterministic_random())
    assert hashlib.sha256(for_certificates()).hexdigest() == FOR_CERTIFICATES_SHA256


def test_each_recipient_opens_it_with_its_permissions():
    data = for_certificates()
    assert b"Secret" not in data and b"Private" not in data
    eve = PdfReader(data, key("a"))
    assert eve.is_encrypted and eve.extract_text(0).strip() == "Secret for Eve and Fay"
    assert eve.info["Title"].to_text() == "Private papers"
    assert eve.permissions == Permission.PRINT | Permission.FILL_FORMS
    assert PdfReader(data, key("b")).permissions == Permission.ALL
    encrypt = eve.resolve(eve.trailer["Encrypt"])
    assert encrypt["Filter"] == PdfName("Adobe.PubSec") and encrypt["SubFilter"] == PdfName("adbe.pkcs7.s5")
    assert len(encrypt["CF"]["DefaultCryptFilter"]["Recipients"]) == 2  # one envelope per set of permissions
    with pytest.raises(PdfPasswordError, match="open it with a CertificateKey"):
        PdfReader(data)
    other = CertificateKey((SIGNING / "signer-key.pem").read_text(), (SIGNING / "signer.pem").read_text())
    with pytest.raises(PdfPasswordError, match="not encrypted for this certificate"):
        PdfReader(data, other)
    password = Document()
    password.add_page()
    password.encrypt("user")
    with pytest.raises(PdfPasswordError, match="with a password"):
        PdfReader(password.to_bytes(), key("a"))


def test_one_envelope_for_several_certificates():
    doc = Document()
    doc.add_page().draw_text("Both", 72, 700)
    doc.encrypt_for([EVE, FAY], Permission.PRINT)
    data = doc.to_bytes()
    for name in "ab":
        reader = PdfReader(data, key(name))
        assert reader.extract_text(0).strip() == "Both" and reader.permissions == Permission.PRINT
    encrypt = PdfReader(data, key("a")).resolve(PdfReader(data, key("a")).trailer["Encrypt"])
    assert len(encrypt["CF"]["DefaultCryptFilter"]["Recipients"]) == 1


def test_editing_keeps_the_encryption():
    data = for_certificates()
    editor = Editor(PdfReader(data, key("b")))
    editor.page(0).draw_text("Added", 72, 650)
    for incremental in (True, False):
        out = editor.to_bytes(incremental=incremental)
        assert b"Added" not in out
        reader = PdfReader(out, key("a"))
        assert "Added" in reader.extract_text(0) and reader.permissions == Permission.PRINT | Permission.FILL_FORMS
    # Eve may not change the content.
    editor = Editor(PdfReader(data, key("a")))
    editor.page(0).draw_text("x", 0, 0)
    with pytest.raises(Exception, match="change its content"):
        editor.to_bytes()


def test_writer_and_bad_recipients():
    writer = PdfWriter("1.6")
    with pytest.raises(ValueError, match="1.7"):
        writer.encrypt_for(EVE)
    doc = Document()
    with pytest.raises(ValueError, match="only certificates with RSA keys, or EC keys"):
        doc.encrypt_for((SIGNING / "pss-signer.pem").read_text())
    with pytest.raises(ValueError, match="does not belong"):
        CertificateKey((SIGNING / "signer-key.pem").read_text(), EVE)
    # Password encryption and certificates replace each other.
    doc = Document()
    doc.add_page()
    doc.encrypt("pw")
    doc.encrypt_for(EVE)
    assert PdfReader(doc.to_bytes(), key("a")).permissions == Permission.ALL
    doc.encrypt("pw")
    assert PdfReader(doc.to_bytes(), "pw").is_encrypted


@pytest.mark.parametrize("name, method, size", [("pyhanko-rc4-40.pdf", "V2", 5),
                                                ("pyhanko-rc4-or-aes128.pdf", "AESV2", 16),
                                                ("pyhanko-aes256.pdf", "AESV3", 32)])
def test_documents_from_pyhanko(name, method, size):
    reader = PdfReader((SIGNING / name).read_bytes(), key("a"))
    assert reader.extract_text(0).strip() == "Made by pyHanko"
    assert reader.permissions == Permission.PRINT | Permission.FILL_FORMS
    assert reader._security.stream_method == method and len(reader._security.key) == size
    with pytest.raises(PdfPasswordError):
        PdfReader((SIGNING / name).read_bytes(), key("b"))


def test_recipients_in_the_encryption_dictionary(monkeypatch):
    """SubFilter adbe.pkcs7.s4: RC4, and the recipients in the encryption dictionary."""
    monkeypatch.setattr(security, "random_bytes", deterministic_random())
    doc = Document()
    doc.add_page().draw_text("Old style", 72, 700)
    doc.encrypt_for(EVE)
    data = doc.to_bytes()
    seed = bytes(range(20))
    envelope = _recipients.envelope(_recipients.recipient_certificates(EVE), seed + (0xFFFFF0C4).to_bytes(4, "big"))
    file_key = hashlib.sha1(seed + envelope).digest()[:16]
    handler = security.SecurityHandler(file_key, 3, "V2", "V2", {}, int(Permission.ALL), True)
    plain = PdfReader(data, key("a"))
    writer = PdfWriter("1.7")
    writer._security = handler
    handler.dictionary = PdfDictionary({"Filter": PdfName("Adobe.PubSec"), "SubFilter": PdfName("adbe.pkcs7.s4"),
                                        "V": 2, "Length": 128, "Recipients": PdfArray([PdfString(envelope)])})
    handler.file_id = b"0123456789abcdef"
    page_ref = writer.reserve()
    content = writer.add(plain.resolve(plain.pages[0]["Contents"]))
    pages = writer.add(PdfDictionary({"Type": PdfName("Pages"), "Kids": PdfArray([page_ref]), "Count": 1}))
    writer.set(page_ref, PdfDictionary({"Type": PdfName("Page"), "Parent": pages, "Contents": content,
                                        "MediaBox": plain.pages[0]["MediaBox"],
                                        "Resources": plain.resolve(plain.pages[0]["Resources"])}))
    root = writer.add(PdfDictionary({"Type": PdfName("Catalog"), "Pages": pages}))
    data = writer.to_bytes(root)
    # The same file is read by the Java and .NET suites.
    assert data == (SIGNING / "pdflib-s4.pdf").read_bytes()
    old = PdfReader(data, key("a"))
    assert old.extract_text(0).strip() == "Old style"
    assert old.permissions == Permission.PRINT and old._security.stream_method == "V2"


@pytest.mark.skipif(shutil.which("openssl") is None, reason="needs openssl")
def test_envelopes_with_openssl(tmp_path):
    # OpenSSL opens pdflib's envelope: the seed and the permissions.
    data = for_certificates()
    eve = PdfReader(data, key("a"))
    encrypt = eve.resolve(eve.trailer["Encrypt"])
    envelopes = [s.value for s in encrypt["CF"]["DefaultCryptFilter"]["Recipients"]]
    (tmp_path / "env.der").write_bytes(envelopes[0])
    out = subprocess.run(["openssl", "cms", "-decrypt", "-inform", "DER", "-in", tmp_path / "env.der",
                          "-recip", SIGNING / "recipient-a.pem", "-inkey", SIGNING / "recipient-a-key.pem"],
                         capture_output=True, check=True).stdout
    assert len(out) == 24 and out[20:] == (0xFFFFF0C0 | Permission.PRINT | Permission.FILL_FORMS).to_bytes(4, "big")
    assert hashlib.sha256(out[:20] + b"".join(envelopes)).digest() == eve._security.key
    # pdflib opens OpenSSL's envelopes, AES-128 and AES-256, for one or two recipients.
    (tmp_path / "content").write_bytes(b"twenty-four bytes here!!")
    for cipher in ("-aes128", "-aes256"):
        subprocess.run(["openssl", "cms", "-encrypt", "-binary", cipher, "-outform", "DER", "-in", tmp_path / "content",
                        "-out", tmp_path / "made.der", SIGNING / "recipient-b.pem", SIGNING / "recipient-a.pem"],
                       check=True)
        made = (tmp_path / "made.der").read_bytes()
        assert key("a").open_envelope(made) == key("b").open_envelope(made) == b"twenty-four bytes here!!"
    assert CertificateKey((SIGNING / "signer-key.pem").read_text(),
                          (SIGNING / "signer.pem").read_text()).open_envelope(made) is None


def test_damaged_envelopes_are_refused():
    made = _recipients.envelope(_recipients.recipient_certificates(EVE), b"x" * 24)
    k = key("a")
    assert k.open_envelope(made) == b"x" * 24
    opened = 0
    for i in range(len(made)):  # never an exception; the content only when the damage misses what matters
        damaged = bytearray(made)
        damaged[i] ^= 0x55
        opened += k.open_envelope(bytes(damaged)) == b"x" * 24
    assert opened < len(made) // 2
    assert k.open_envelope(b"") is None and k.open_envelope(b"\x30\x00") is None


# -- elliptic curves and OAEP --------------------------------------------------

def signer_key(name: str) -> CertificateKey:
    return CertificateKey((SIGNING / f"{name}-key.pem").read_text(), (SIGNING / f"{name}.pem").read_text())


# The same bytes in the Java and .NET suites.
FOR_CURVES_SHA256 = "43e1d09523f1180001417ffe4270bcff6998a992928c825186099a38a04e8498"


def for_curves() -> bytes:
    doc = Document()
    doc.add_page().draw_text("Secret for four", 72, 700)
    doc.encrypt_for([EVE, (SIGNING / "ec-signer.pem").read_text()], Permission.PRINT, oaep=True)
    doc.encrypt_for([(SIGNING / "recipient-c.pem").read_text(), (SIGNING / "ec521-signer.pem").read_text()])
    return doc.to_bytes()


def pinned_curves() -> bytes:
    original, security.random_bytes = security.random_bytes, deterministic_random()
    try:
        return for_curves()
    finally:
        security.random_bytes = original


def test_curves_identical_across_languages():
    assert hashlib.sha256(pinned_curves()).hexdigest() == FOR_CURVES_SHA256


def test_curves_and_oaep(tmp_path):
    data = for_curves()
    for name, permissions in (("recipient-a", Permission.PRINT), ("ec-signer", Permission.PRINT),
                              ("recipient-c", Permission.ALL), ("ec521-signer", Permission.ALL)):
        reader = PdfReader(data, signer_key(name))
        assert reader.extract_text(0).strip() == "Secret for four" and reader.permissions == permissions
        if shutil.which("openssl"):  # it opens the envelopes too
            encrypt = reader.resolve(reader.trailer["Encrypt"])
            envelopes = [s.value for s in encrypt["CF"]["DefaultCryptFilter"]["Recipients"]]
            (tmp_path / "env.der").write_bytes(envelopes[permissions == Permission.ALL])
            out = subprocess.run(["openssl", "cms", "-decrypt", "-inform", "DER", "-in", tmp_path / "env.der",
                                  "-recip", SIGNING / f"{name}.pem", "-inkey", SIGNING / f"{name}-key.pem"],
                                 capture_output=True, check=True).stdout
            assert hashlib.sha256(out[:20] + b"".join(envelopes)).digest() == reader._security.key
    with pytest.raises(PdfPasswordError, match="not encrypted for this certificate"):
        PdfReader(data, key("b"))
    with pytest.raises(ValueError, match="does not belong"):
        CertificateKey((SIGNING / "ec-signer-key.pem").read_text(), (SIGNING / "recipient-c.pem").read_text())
    with pytest.raises(ValueError, match="does not belong"):
        CertificateKey((SIGNING / "recipient-a-key.pem").read_text(), (SIGNING / "recipient-c.pem").read_text())


ENVELOPES = [("ecdh", "recipient-c"), ("cofactor", "ec521-signer"), ("oaep", "recipient-a"), ("label", "recipient-a")]


@pytest.mark.parametrize("name, recipient", ENVELOPES)
def test_envelopes_from_openssl(name, recipient):
    made = (SIGNING / f"envelope-{name}.der").read_bytes()
    k = signer_key(recipient)
    assert k.open_envelope(made) == b"twenty-four bytes here!!"
    assert key("b").open_envelope(made) is None and signer_key("ec-signer").open_envelope(made) is None
    for i in range(0, len(made), 7):  # never an exception
        damaged = bytearray(made)
        damaged[i] ^= 0x55
        k.open_envelope(bytes(damaged))


def test_aes_key_wrap():
    """RFC 3394, 4.1 and 4.6."""
    kek = bytes(range(32))
    data = bytes.fromhex("00112233445566778899AABBCCDDEEFF")
    wrapped = bytes.fromhex("1FA68B0A8112B447AEF34BD8FB5A7B829D3E862371D2CFE5")
    assert _recipients._wrap(kek[:16], data) == wrapped and _recipients._unwrap(kek[:16], wrapped) == data
    assert _recipients._unwrap(kek[16:], wrapped) is None
    data += bytes(range(16))
    wrapped = bytes.fromhex("28C9F404C4B810F4CBCCB35CFB87F8263F5786E2D80ED326CBC7F0E71A99F43BFB988B9B7A02DD21")
    assert _recipients._wrap(kek, data) == wrapped and _recipients._unwrap(kek, wrapped) == data
