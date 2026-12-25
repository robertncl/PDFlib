"""Files choose the keys, the certificates and the number of the signatures they are checked with, so all of it has a
limit. The Java and .NET tests build the same files and expect the same results."""

import time
from datetime import datetime, timezone
from pathlib import Path

import pytest

from pdflib import CertificateKey, PdfDictionary, PdfName, PdfReader, PdfString
from pdflib import _asn1 as asn1
from pdflib import recipients

SIGNING = Path(__file__).resolve().parents[2] / "testdata" / "signing"
SHA256 = asn1.sequence(asn1.oid("2.16.840.1.101.3.4.2.1"), asn1.null())
RSA = asn1.sequence(asn1.oid("1.2.840.113549.1.1.1"), asn1.null())
NOT_CHECKED = "not checked: the signatures of this document take too long to check"
CHANGED = "the document was changed after it was signed"


def signed_file(contents: bytes, fields: int = 1, extra: bytes = b"") -> bytes:
    """Signature fields that share their Contents. Each signs one byte less of the file than the one before."""
    hexed = contents.hex().encode()
    out = bytearray(b"%PDF-1.7\n9 0 obj\n<" + hexed + b">\nendobj\n")
    first, second = 17, 17 + len(hexed) + 2
    out += (b"1 0 obj\n<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields ["
            + b" ".join(b"%d 0 R" % (10 + i) for i in range(fields)) + b"] >> >>\nendobj\n"
            b"2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n"
            b"3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>\nendobj\n")
    lengths = []
    for i in range(fields):
        out += b"%d 0 obj\n<< /FT /Sig /T (S%d) /V << /SubFilter /adbe.pkcs7.detached /ByteRange [0 %d %d " % (
            10 + i, i, first, second)
        lengths.append(len(out))
        out += b"0000000000] /Contents 9 0 R " + extra + b">> >>\nendobj\n"
    out += b"trailer\n<< /Root 1 0 R /Size %d >>\nstartxref\n0\n%%%%EOF\n" % (10 + fields)
    for i, at in enumerate(lengths):
        out[at:at + 10] = b"%010d" % (len(out) - second - i)
    return bytes(out)


def rsa_message(n: int, e: int, signature: int) -> bytes:
    """A CMS message without signed attributes, by a certificate with this RSA key."""
    when = asn1.tlv(0x17, b"200101000000Z")
    key = asn1.sequence(RSA, asn1.tlv(asn1.BIT_STRING, b"\0" + asn1.sequence(asn1.integer(n), asn1.integer(e))))
    name = asn1.sequence()
    cert = asn1.sequence(asn1.sequence(asn1.integer(1), RSA, name, asn1.sequence(when, when), name, key), RSA,
                         asn1.tlv(asn1.BIT_STRING, b"\0"))
    info = asn1.sequence(asn1.integer(1), asn1.sequence(name, asn1.integer(1)), SHA256, RSA,
                         asn1.octets(signature.to_bytes((n.bit_length() + 7) // 8, "big")))
    return asn1.sequence(asn1.oid("1.2.840.113549.1.7.2"), asn1.tlv(0xA0, asn1.sequence(
        asn1.integer(1), asn1.set_of(SHA256), asn1.sequence(asn1.oid("1.2.840.113549.1.7.1")), asn1.tlv(0xA0, cert),
        asn1.set_of(info))))


def problem(contents: bytes) -> str | None:
    [sig] = PdfReader(signed_file(contents)).signatures()
    assert not sig.valid
    return sig.problem


def test_fields_that_share_a_signature():
    reader = PdfReader((SIGNING / "openssl-signed.pdf").read_bytes())
    fields = reader.resolve(reader.resolve(reader.catalog["AcroForm"])["Fields"])
    value = reader.resolve(fields[0])["V"]
    for i in range(3000):
        fields.append(PdfDictionary({"FT": PdfName("Sig"), "T": PdfString(b"Copy%d" % i), "V": value}))
    start = time.perf_counter()
    first, *others = reader.signatures()
    assert time.perf_counter() - start < 5
    assert first.valid and len(others) == 3000 and others[-1].name == "Copy2999"
    assert all(s.valid and s.signer_certificate is first.signer_certificate and s.reason == "Test" for s in others)


def test_the_work_of_all_signatures_has_a_limit():
    # The largest key there is, and a signature that is quick to check in fact.
    found = PdfReader(signed_file(rsa_message(1 << 16383 | 1, 1 << 63 | 1, 1), 300)).signatures()
    assert [s.problem for s in found] == [CHANGED] * 232 + [NOT_CHECKED] * 68
    assert not any(s.valid or s.intact for s in found)
    assert found[231].signer_certificate is not None and found[232].signer_certificate is None
    assert [s.name for s in found[231:233]] == ["S231", "S232"]


@pytest.mark.parametrize("bits, exponent_bits, supported", [
    (1024, 256, True), (1024, 257, False), (3072, 256, True), (3073, 65, False), (3073, 64, True),
    (16384, 64, True), (16385, 17, False), (2048, 1, False)])
def test_rsa_keys_with_large_numbers(bits, exponent_bits, supported):
    n, e = 1 << (bits - 1) | 1, 1 << (exponent_bits - 1) | 1
    assert problem(rsa_message(n, e, 1)) == (CHANGED if supported
                                             else "the size of the signer's RSA key is not supported")


def test_messages_made_to_take_long():
    start = time.perf_counter()
    unreadable = "the signature cannot be read: "
    assert problem(asn1.sequence(asn1.tlv(asn1.OID, b"\x81" * 127 + b"\x01"))) == unreadable + "not CMS signed data"
    assert problem(asn1.sequence(asn1.tlv(asn1.OID, b"\x81" * 300_000 + b"\x01"))) == (
        unreadable + "not an object identifier")
    parts = asn1.sequence(asn1.oid("1.2.840.113549.1.7.2"), asn1.tlv(0xA0, asn1.sequence(
        asn1.integer(1), asn1.set_of(SHA256), asn1.sequence(asn1.oid("1.2.840.113549.1.7.1")),
        asn1.tlv(0xA0, b"\x05\x00" * 100_001))))
    assert problem(parts) == unreadable + "an element has too many parts"
    nested = asn1.octets(bytes(300_000))
    for _ in range(60):
        nested = asn1.sequence(nested)
    assert problem(nested) == unreadable + "expected tag 0x06, found 0x30"
    assert problem(b"\x30\x00") == unreadable + "an element is missing"
    assert time.perf_counter() - start < 5


def test_byte_ranges_and_dates_that_go_on():
    numbers = b"/ByteRange [0 " + b"7 " * 5000 + b"] "
    data = signed_file(b"\x30\x00", extra=b"/M (D:20200102030405+" + b"x" * 5000 + b"0530) ")
    [sig] = PdfReader(data).signatures()
    assert sig.signing_time == datetime(2020, 1, 2, 3, 4, 5, tzinfo=timezone.utc)
    start = data.index(b"/ByteRange")
    [sig] = PdfReader(data[:start] + numbers + data[data.index(b"/Contents"):]).signatures()
    assert sig.byte_range == (0,) + (7,) * 99
    assert sig.problem == "the byte range is not two parts that start at the beginning of the file"


def test_elements_are_read_when_asked_for():
    node = asn1.parse(bytes.fromhex("3080 0402 6162 2480 0401 63 0401 64 0000 3003 0201 05 0000 FFFF"))
    assert node.raw.hex() == "3080040261622480040163040164000030030201050000"
    assert node.content.hex() == "04026162248004016304016400003003020105"
    text, joined, inner = node.children()
    assert (text.to_octets(), joined.to_octets(), joined.raw.hex()) == (b"ab", b"cd", "24800401630401640000")
    assert inner.child(0, asn1.INTEGER).to_int() == 5
    broken = asn1.parse(bytes.fromhex("3005 0500 0409 00"))  # its second part ends outside it
    for _ in range(2):
        with pytest.raises(asn1.Asn1Error, match="the data ends inside an element"):
            broken.children()


def test_a_private_key_is_not_used_without_end():
    key = CertificateKey((SIGNING / "recipient-a-key.pem").read_text(), (SIGNING / "recipient-a.pem").read_text())
    cert = key.certificate
    info = asn1.parse(recipients.envelope([cert], b"x" * 24, False))
    version, real, content = info.child(1).child(0).children()
    useless = asn1.sequence(asn1.integer(0), asn1.sequence(cert._issuer_raw, cert._serial_raw), RSA,
                            asn1.octets(bytes(255) + b"\1"))

    def envelope(before: int) -> bytes:
        enveloped = asn1.sequence(version.raw, asn1.tlv(asn1.SET, useless * before + real.content), content.raw)
        return asn1.sequence(info.child(0).raw, asn1.tlv(0xA0, enveloped))

    assert key.open_envelope(envelope(63)) == b"x" * 24
    assert key.open_envelope(envelope(64)) is None
    assert key.open_envelopes([envelope(40), envelope(3)]) == b"x" * 24
    assert key.open_envelopes([b"\x30\x00", envelope(80), envelope(0)]) is None
    long = recipients.envelope([cert], b"x" * 5000, False)
    assert key.open_envelope(long) is None
