"""ML-DSA and SLH-DSA (FIPS 204 and 205), SHA-3 and SHAKE. What is shared is of make_post_quantum.py."""

import hashlib
from datetime import datetime, timezone
from pathlib import Path

import pytest

from pdflib import Certification, Document, Editor, PdfReader, Signer, TimestampAuthority
from pdflib import _asn1 as asn1
from pdflib import _mldsa, _pq, _slhdsa
from pdflib.signatures import CertificateInfo, _hash, _key_work
from test_trust import check, describe, read_cases

FILE = Path(__file__).resolve().parents[2] / "testdata" / "post-quantum.txt"
ITEMS, CASES = read_cases("post-quantum.txt")
SETS = {p.name: p for p in _pq.SETS.values()}
MODULES = {name: _mldsa if name.startswith("ML") else _slhdsa for name in SETS}
TIME = datetime(2025, 6, 1, 12, tzinfo=timezone.utc)


def vectors(kind: str) -> list[list[str]]:
    return [line.split(" ")[1:] for line in FILE.read_text(encoding="utf-8").splitlines()
            if line.startswith(kind + " ")]


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def one_page() -> bytes:
    doc = Document()
    doc.add_page()
    return doc.to_bytes()


def signed(signer: Signer, **options) -> bytes:
    editor = Editor(PdfReader(one_page()))
    editor.sign(signer, time=TIME, **options)
    return editor.to_bytes(incremental=True)


def deterministic(item: str, key: str) -> Signer:
    """A signer without random bytes: the same file each time, and from each library."""
    own = _pq.PrivateKey(ITEMS[key])
    random = bytes(32) if isinstance(own.parameters, _mldsa.Parameters) else None
    return Signer.external(ITEMS[item], lambda data: MODULES[own.parameters.name].sign(
        own.parameters, own._data, data, random))


@pytest.mark.parametrize("name,parts,expected", CASES, ids=[c[0] for c in CASES])
def test_shared_cases(name, parts, expected):
    assert describe(check(parts, ITEMS)) == expected


def test_digests():
    found = vectors("digest")
    assert len(found) == 50
    for name, message, expected in found:
        data = b"" if message == "-" else bytes.fromhex(message)
        assert _hash(name, data[:len(data) // 3], data[len(data) // 3:]).hex() == expected, (name, len(data))


def test_keys_of_nist():
    found = vectors("key")
    assert len(found) == 3
    for name, seed, public, private in found:
        made = _mldsa.generate(SETS[name], bytes.fromhex(seed))
        assert (sha256(made[0]), sha256(made[1])) == (public, private)
        assert _mldsa.public_key(SETS[name], made[1]) == made[0]


@pytest.mark.parametrize("name,private,message,expected", vectors("sign"), ids=[v[0] for v in vectors("sign")])
def test_signatures_of_nist(name, private, message, expected):
    p, module, data, key = SETS[name], MODULES[name], bytes.fromhex(message), bytes.fromhex(private)
    signature = module.sign_internal(p, key, data, bytes(32) if module is _mldsa else None)
    assert sha256(signature) == expected
    assert len(signature) == p.signature_size
    public = _mldsa.public_key(p, key) if module is _mldsa else key[2 * p.n:]
    assert module.verify_internal(p, public, data, signature)
    assert not module.verify_internal(p, public, data + b"\0", signature)
    assert not module.verify_internal(p, public, data, signature + b"\0")
    assert not module.verify_internal(p, public[:-1], data, signature)
    for i in range(0, len(signature), len(signature) // 9):
        changed = signature[:i] + bytes([signature[i] ^ 64]) + signature[i + 1:]
        assert not module.verify_internal(p, public, data, changed), i


def test_signatures_that_nist_changed():
    found = vectors("verify")
    assert len(found) == 5
    for name, public, message, signature, result, *reason in found:
        assert _mldsa.verify_internal(SETS[name], *map(bytes.fromhex, (public, message, signature))) \
            == (result == "good"), reason


def test_hints_are_written_in_one_way():
    """Another way to write the same hints would be another signature that is good (FIPS 204, D.3)."""
    p = SETS["ML-DSA-44"]
    public, private = _mldsa.generate(p, bytes(32))
    signature = _mldsa.sign(p, private, b"x", bytes(32))
    hints, ends = signature[-84:-4], signature[-4:]
    assert ends[0] >= 2 and ends[3] < 80
    swapped = bytes((hints[1], hints[0])) + hints[2:]
    twice = bytes((hints[0], hints[0])) + hints[2:]
    unused = hints[:79] + b"\1"
    for changed in (swapped + ends, twice + ends, unused + ends, hints + bytes((ends[1] + 1, *ends[1:])),
                    hints + ends[:3] + b"\x51"):
        assert not _mldsa.verify(p, public, b"x", signature[:-84] + changed)
    assert _mldsa.verify(p, public, b"x", signature)


@pytest.mark.parametrize("item,key,size,expected", vectors("document"), ids=[v[0] for v in vectors("document")])
def test_the_same_document_from_each_library(item, key, size, expected):
    data = signed(deterministic(item, key))
    assert (len(data), sha256(data)) == (int(size), expected)


def test_digest_of_the_signer():
    def digest_of(item, *digest):
        return Signer.external(ITEMS[item], bytes, *digest).digest

    assert digest_of("ml-dsa-44") == digest_of("ml-dsa-87") == "SHA-512"
    assert digest_of("slh-dsa-sha2-128f") == "SHA-256"
    assert digest_of("slh-dsa-shake-128f") == "SHAKE128"
    assert digest_of("rsa") == "SHA-256"
    assert digest_of("ml-dsa-65", "sha384") == "SHA-384"
    assert digest_of("ml-dsa-87", "shake-256") == "SHAKE256"
    assert [_pq.default_digest(p) for n, p in SETS.items() if n.endswith("s")] == [
        "SHA-256", "SHA-512", "SHA-512", "SHAKE128", "SHAKE256", "SHAKE256"]
    for item, digest in (("ml-dsa-65", "SHA-256"), ("ml-dsa-87", "SHA-384"), ("ml-dsa-65", "SHAKE128")):
        with pytest.raises(ValueError, match=f"{digest} is too weak for a key of {item.upper()}"):
            digest_of(item, digest)
    with pytest.raises(ValueError, match="the digest is SHA-256, SHA-384 or SHA-512"):
        digest_of("rsa", "SHAKE256")
    with pytest.raises(ValueError, match="the digest is SHA-256, SHA-384 or SHA-512"):
        digest_of("ml-dsa-44", "SHA3-256")


@pytest.mark.parametrize("digest", ["SHA-256", "SHA-384", "SHAKE128", "SHAKE256"])
def test_other_digests(digest):
    data = signed(Signer(ITEMS["ml-dsa-44-seed"], ITEMS["ml-dsa-44"], digest))
    [info] = PdfReader(data).signatures()
    assert info.valid and info.digest == digest


def test_signatures_are_random():
    signer = Signer(ITEMS["ml-dsa-44-seed"], ITEMS["ml-dsa-44"])
    first, second = signed(signer), signed(signer)
    assert first != second and len(first) == len(second)
    assert PdfReader(first).signatures()[0].valid and PdfReader(second).signatures()[0].valid


def test_changed_documents():
    data = signed(Signer(ITEMS["ml-dsa-65-key"], ITEMS["ml-dsa-65"]), reason="Agreed")
    [info] = PdfReader(data).signatures()
    assert info.valid and info.intact and info.covers_document and info.signer == "Ann Example"
    [info] = PdfReader(data.replace(b"(Agreed)", b"(Denied)")).signatures()
    assert not info.intact and info.problem == "the document was changed after it was signed"


def test_certifying_and_signing_twice():
    first = signed(Signer(ITEMS["slh-dsa-sha2-128f-key"], ITEMS["slh-dsa-sha2-128f"]),
                   certify=Certification.FORM_FILLING)
    editor = Editor(PdfReader(first))
    editor.sign(Signer(ITEMS["ml-dsa-44-seed"], ITEMS["ml-dsa-44"]), time=TIME)
    reader = PdfReader(editor.to_bytes(incremental=True))
    assert [s.valid for s in reader.signatures()] == [True, True]
    assert all(change.allowed for change in reader.changes_since(reader.signatures()[0]))


def test_bad_private_keys():
    cert = ITEMS["ml-dsa-44"]
    for key, message in (
            (ITEMS["ml-dsa-44-inconsistent"], "the private key is not consistent"),
            (ITEMS["ml-dsa-44-not-the-seeds"], "the private key is not the one that its seed makes"),
            (ITEMS["ml-dsa-65-key"], "does not belong to the first certificate$"),
            (ITEMS["slh-dsa-sha2-128f-key"], "does not belong to the first certificate$"),
            (ITEMS["ml-dsa-44-seed"][:-1], "not an unencrypted PKCS #8 private key"),
            (b"", "not an unencrypted PKCS #8 private key")):
        with pytest.raises(ValueError, match=message):
            Signer(key, cert)
    algorithm = asn1.sequence(asn1.oid(SETS["ML-DSA-44"].oid))
    for inner in (asn1.tlv(0x80, bytes(31)), asn1.octets(bytes(2559)),
                  asn1.sequence(asn1.octets(bytes(33)), asn1.octets(bytes(2560)))):
        with pytest.raises(ValueError, match="the private key has a wrong size"):
            Signer(asn1.sequence(asn1.integer(0), algorithm, asn1.octets(inner)), cert)
    slh = asn1.sequence(asn1.oid(SETS["SLH-DSA-SHA2-128f"].oid))
    with pytest.raises(ValueError, match="the private key has a wrong size"):
        Signer(asn1.sequence(asn1.integer(0), slh, asn1.octets(bytes(63))), ITEMS["slh-dsa-sha2-128f"])
    other = asn1.sequence(asn1.oid("1.2.3"))
    with pytest.raises(ValueError, match="not an ML-DSA or SLH-DSA key"):
        Signer(asn1.sequence(asn1.integer(0), other, asn1.octets(b"")), cert)


def test_a_private_key_with_a_wrong_root_signs_nothing():
    """SLH-DSA keys have the root of their tree in them, and making it again takes long: the check of what was
    signed finds it."""
    p = SETS["SLH-DSA-SHA2-128f"]
    private = bytes(63) + b"\1"
    key = _pq.PrivateKey(asn1.sequence(asn1.integer(0), asn1.sequence(asn1.oid(p.oid)), asn1.octets(private)))
    with pytest.raises(ValueError, match="a signature failed a self-check"):
        key.sign(b"x")


def test_what_certificates_cannot_do():
    with pytest.raises(ValueError, match="the certificate's key is not RSA, EC on P-256, P-384 or P-521, ML-DSA"):
        Signer.external(ITEMS["odd-key"], bytes)
    with pytest.raises(ValueError, match="RSA-PSS needs an RSA key"):
        Signer.external(ITEMS["ml-dsa-44"], bytes, pss=True)
    with pytest.raises(ValueError, match="the signature is 2419 bytes, not the 2420 of the key"):
        signed(Signer.external(ITEMS["ml-dsa-44"], lambda data: bytes(2419)))


def test_work_is_counted():
    assert [_key_work(CertificateInfo.from_der(ITEMS[i])) for i in (
        "ml-dsa-44", "ml-dsa-65", "ml-dsa-87", "slh-dsa-sha2-128f")] == [4100, 5500, 8100, 6358]


def test_time_stamps_use_the_usual_digests():
    with pytest.raises(ValueError, match="the digest is SHA-256, SHA-384 or SHA-512"):
        TimestampAuthority(bytes, "SHAKE256")
