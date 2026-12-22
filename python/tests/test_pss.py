import hashlib
import shutil
import subprocess

import pytest

from pdflib import Editor, PdfReader, PdfWriter, Signer
from pdflib.signatures import CertificateInfo
from test_signatures import CERTS, KEY, SIGNING, TIME, contract, signed_parts

PSS_KEY = (SIGNING / "pss-signer-key.pem").read_text()
PSS_CERT = (SIGNING / "pss-signer.pem").read_text()

# The same document with the signature value of testdata/signing/pss-signature.bin, in every language.
PSS_SHA256 = "3cd2e9c6739c65b3bd34875cb44dd8ddaa842383c5282243a278faed442b90fe"


def signed(signer: Signer) -> bytes:
    editor = Editor(PdfReader(contract()))
    editor.sign(signer, time=TIME)
    return editor.to_bytes()


def fixed() -> bytes:
    value = (SIGNING / "pss-signature.bin").read_bytes()
    return signed(Signer.external(CERTS, lambda data: value, pss=True))


def test_same_in_every_language():
    data = fixed()
    assert hashlib.sha256(data).hexdigest() == PSS_SHA256
    [sig] = PdfReader(data).signatures()
    assert sig.valid, sig.problem


@pytest.mark.parametrize("digest", ["SHA-256", "SHA-384", "SHA-512"])
def test_sign_and_verify(digest, tmp_path):
    signer = Signer(KEY, CERTS, digest, pss=True)
    assert signer.pss and not Signer(KEY, CERTS).pss
    data = signed(signer)
    assert data != signed(signer)  # the salt is random
    [sig] = PdfReader(data).signatures()
    assert sig.valid, sig.problem
    if shutil.which("openssl"):
        content, cms = signed_parts(data)
        (tmp_path / "content").write_bytes(content)
        (tmp_path / "cms").write_bytes(cms)
        subprocess.run(["openssl", "cms", "-verify", "-inform", "DER", "-in", tmp_path / "cms", "-content",
                        tmp_path / "content", "-binary", "-CAfile", SIGNING / "ca.pem", "-purpose", "any",
                        "-out", tmp_path / "out"], check=True, capture_output=True)


@pytest.mark.parametrize("name, signer", [("openssl-pss-signed.pdf", "Ann Example"),
                                          ("openssl-pss-only-signed.pdf", "Dan Example")])
def test_signed_by_openssl(name, signer):
    data = bytearray((SIGNING / name).read_bytes())
    [sig] = PdfReader(bytes(data)).signatures()
    assert sig.valid and sig.signer == signer, sig.problem
    _, cms = signed_parts(bytes(data))
    # The signature value is the last 256 bytes of the message, before the padding.
    end = data.index(b"/Contents <") + 11 + 2 * (len(cms.rstrip(b"\0")))
    data[end - 200] = ord("1") if data[end - 200] != ord("1") else ord("2")
    [sig] = PdfReader(bytes(data)).signatures()
    assert not sig.valid


def test_a_key_for_pss_only():
    signer = Signer(PSS_KEY, PSS_CERT)
    assert signer.pss
    [sig] = PdfReader(signed(signer)).signatures()
    assert sig.valid and sig.signer == "Dan Example", sig.problem
    with pytest.raises(ValueError, match="does not let its key sign with SHA-384"):
        Signer(PSS_KEY, PSS_CERT, "SHA-384")
    with pytest.raises(ValueError, match="only certificates with RSA keys"):
        PdfWriter().encrypt_for([CertificateInfo.from_der(signer.certificate.der)])


def test_refusals():
    ec = (SIGNING / "ec-signer-key.pem").read_text(), (SIGNING / "ec-signer.pem").read_text()
    with pytest.raises(ValueError, match="RSA-PSS needs an RSA key"):
        Signer(*ec, pss=True)
