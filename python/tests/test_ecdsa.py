"""ECDSA signatures (P-256, P-384, P-521) with deterministic nonces (RFC 6979)."""

import hashlib
import shutil
import subprocess
from pathlib import Path

import pytest

from pdflib import Editor, PdfReader, Signer, signatures
from pdflib import _asn1 as asn1
from pdflib import _ec
from test_signatures import TIME, contract, signed_parts

SIGNING = Path(__file__).resolve().parents[2] / "testdata" / "signing"
EC_KEY = (SIGNING / "ec-signer-key.pem").read_text()
EC_CERTS = (SIGNING / "ec-signer.pem").read_text() + (SIGNING / "ec-ca.pem").read_text()
EC521_KEY = (SIGNING / "ec521-signer-key.pem").read_text()
EC521_CERTS = (SIGNING / "ec521-signer.pem").read_text() + (SIGNING / "ec-ca.pem").read_text()

# The same document signed the same way in the Java and .NET suites.
EC_SIGNED_SHA256 = "4236b63a1aeb87d1fa8f079ea5c2d2a25179fbad532f936acddc6b9fa9e3c085"


def ec_signed(key: str = EC_KEY, certs: str = EC_CERTS, **kwargs) -> bytes:
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(key, certs, **kwargs), rect=(72, 560, 220, 60), reason="I agree", time=TIME)
    return editor.to_bytes(incremental=True)


def test_identical_across_languages():
    assert hashlib.sha256(ec_signed()).hexdigest() == EC_SIGNED_SHA256


def test_rfc6979_vector():
    """RFC 6979, A.2.5: P-256, SHA-256, the message "sample"."""
    key = _ec.EcKey.__new__(_ec.EcKey)
    key.curve = _ec.CURVES["1.2.840.10045.3.1.7"]
    key.d = 0xC9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721
    node = asn1.parse(key.sign("SHA-256", b"sample"))
    assert node.child(0).to_int() == 0xEFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716
    assert node.child(1).to_int() == 0xF7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8
    assert key.public()[0] == 0x60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6


@pytest.mark.parametrize("key, certs, digest, name", [
    (EC_KEY, EC_CERTS, "SHA-256", "Bao Example"),
    (EC_KEY, EC_CERTS, "SHA-512", "Bao Example"),
    (EC521_KEY, EC521_CERTS, "SHA-384", "Chi Example"),
])
def test_sign_and_verify(key, certs, digest, name):
    data = ec_signed(key, certs, digest=digest)
    [sig] = PdfReader(data).signatures()
    assert sig.valid and sig.intact and sig.covers_document and sig.problem is None
    assert sig.signer == name and sig.reason == "I agree"
    # The Contents are padded with zeros when the signature is shorter than the longest it can be.
    _, cms = signed_parts(data)
    der = asn1.parse(cms).raw
    assert cms.startswith(der) and not cms[len(der):].strip(b"\x00")
    # A change in the signed bytes, or in the signature, is found.
    changed = bytearray(data)
    changed[data.index(b"Contract")] ^= 0x20
    [sig] = PdfReader(bytes(changed)).signatures()
    assert not sig.intact and not sig.valid
    signature = asn1.parse(cms).child(1).child(0).children()[-1].children()[0].children()[-1].content
    hexed = signature.hex().upper().encode()
    flipped = hexed[:-2] + (b"00" if hexed[-2:] != b"00" else b"01")
    [sig] = PdfReader(data.replace(hexed, flipped)).signatures()
    assert sig.intact and not sig.valid and "does not match" in sig.problem


def test_key_forms_and_external_signers():
    sec1 = (SIGNING / "ec-signer-key-sec1.pem").read_text()
    assert ec_signed(sec1) == ec_signed()
    key = _ec.EcKey(signatures._private_key(EC_KEY))
    # A token may give r and s side by side rather than DER.
    def raw(data: bytes) -> bytes:
        node = asn1.parse(key.sign("SHA-256", data))
        return b"".join(node.child(i).to_int().to_bytes(32, "big") for i in range(2))

    editor = Editor(PdfReader(contract()))
    editor.sign(Signer.external(EC_CERTS, raw), rect=(72, 560, 220, 60), reason="I agree", time=TIME)
    assert editor.to_bytes(incremental=True) == ec_signed()
    with pytest.raises(ValueError, match="does not belong"):
        Signer(EC521_KEY, EC_CERTS)
    with pytest.raises(ValueError, match="does not belong"):
        Signer((SIGNING / "signer-key.pem").read_text(), EC_CERTS)
    with pytest.raises(ValueError, match="does not belong"):
        Signer(EC_KEY, (SIGNING / "signer.pem").read_text())
    bad = Editor(PdfReader(contract()))
    bad.sign(Signer.external(EC_CERTS, lambda data: b"short"))
    with pytest.raises(ValueError, match="neither DER"):
        bad.to_bytes()


@pytest.mark.skipif(shutil.which("openssl") is None, reason="needs the openssl command")
@pytest.mark.parametrize("key, certs", [(EC_KEY, EC_CERTS), (EC521_KEY, EC521_CERTS)])
def test_openssl_verifies(tmp_path, key, certs):
    """OpenSSL, an independent implementation, checks the CMS message and the chain."""
    for digest in ("SHA-256", "SHA-384", "SHA-512"):
        content, cms = signed_parts(ec_signed(key, certs, digest=digest))
        (tmp_path / "content").write_bytes(content)
        (tmp_path / "cms").write_bytes(asn1.parse(cms).raw)  # without the padding
        subprocess.run(["openssl", "cms", "-verify", "-inform", "DER", "-in", tmp_path / "cms", "-content",
                        tmp_path / "content", "-binary", "-CAfile", SIGNING / "ec-ca.pem", "-purpose", "any",
                        "-out", tmp_path / "out"], check=True, capture_output=True)


def test_fixture_signed_by_openssl():
    """testdata/signing/openssl-ec-signed.pdf: an ECDSA signature OpenSSL made (make_signed.py ec)."""
    data = (SIGNING / "openssl-ec-signed.pdf").read_bytes()
    [sig] = PdfReader(data).signatures()
    assert sig.valid and sig.signer == "Bao Example", sig.problem
    tampered = bytearray(data)
    tampered[data.index(b"Signed by OpenSSL")] ^= 0x20
    [sig] = PdfReader(bytes(tampered)).signatures()
    assert not sig.valid and not sig.intact


def test_same_as_cryptography():
    """The nonces are RFC 6979's: the signatures equal those of pyca/cryptography's deterministic ECDSA."""
    ec = pytest.importorskip("cryptography.hazmat.primitives.asymmetric.ec")
    from cryptography.hazmat.primitives import hashes, serialization

    for path in ("ec-signer-key.pem", "ec521-signer-key.pem"):
        theirs = serialization.load_pem_private_key((SIGNING / path).read_bytes(), None)
        ours = _ec.EcKey(signatures._private_key((SIGNING / path).read_text()))
        for digest, algorithm in (("SHA-256", hashes.SHA256()), ("SHA-512", hashes.SHA512())):
            try:
                expected = theirs.sign(b"message", ec.ECDSA(algorithm, deterministic_signing=True))
            except TypeError:
                pytest.skip("this cryptography has no deterministic ECDSA")
            assert ours.sign(digest, b"message") == expected


def test_points_and_curves():
    c = _ec.CURVES["1.2.840.10045.3.1.7"]
    key = _ec.EcKey(signatures._private_key(EC_KEY))
    x, y = key.public()
    compressed = bytes([2 + (y & 1)]) + x.to_bytes(32, "big")
    assert _ec.decode_point(c, compressed) == (x, y)
    with pytest.raises(ValueError, match="not on the curve"):
        _ec.decode_point(c, b"\x04" + x.to_bytes(32, "big") + (y ^ 1).to_bytes(32, "big"))
    with pytest.raises(ValueError, match="bad EC point"):
        _ec.decode_point(c, b"\x04" + bytes(10))
    # r and s must be in 1..n-1.
    assert not _ec.verify(c, (x, y), "SHA-256", b"m", _ec.encode_signature(0, 1))
    assert not _ec.verify(c, (x, y), "SHA-256", b"m", _ec.encode_signature(c.n, 1))
    assert not _ec.verify(c, (x, y), "SHA-256", b"m", b"\x30\x00")
