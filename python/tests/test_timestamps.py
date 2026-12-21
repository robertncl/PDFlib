"""RFC 3161 time stamps: on signatures (PAdES B-T) and on documents (ETSI.RFC3161)."""

import hashlib
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

import pytest

from pdflib import Editor, PdfReader, Signer, TimestampAuthority
from pdflib import _asn1 as asn1
from test_signatures import CERTS, KEY, SIGNING, TIME, contract

sys.path.insert(0, str(SIGNING))
from make_timestamps import openssl_tsa  # noqa: E402

# The contract signed with a time stamp, then time stamped as a document, by
# replaying the recorded answers: the same bytes in the Java and .NET suites.
STAMPED_SHA256 = "ebf07f977200e0d96094897617bf13ad3d6228ab18716341f291a7b4e34ee335"
HAS_OPENSSL = shutil.which("openssl") is not None


def recorded(name: str):
    """A time stamp authority that answers with the answer recorded by make_timestamps.py."""
    return lambda request: (SIGNING / name).read_bytes()


def stamped() -> tuple[bytes, bytes]:
    editor = Editor(PdfReader(contract()))
    editor.sign(Signer(KEY, CERTS), rect=(72, 560, 220, 60), reason="I agree", time=TIME,
                timestamp=TimestampAuthority(recorded("tsa-signature.tsr")))
    signed = editor.to_bytes(incremental=True)
    editor = Editor(PdfReader(signed))
    editor.timestamp(TimestampAuthority(recorded("tsa-document.tsr"), "SHA-384"))
    return signed, editor.to_bytes(incremental=True)


def test_identical_across_languages():
    assert hashlib.sha256(stamped()[1]).hexdigest() == STAMPED_SHA256


def test_read_time_stamps():
    signed, data = stamped()
    assert data.startswith(signed)
    signature, document = PdfReader(data).signatures()
    assert signature.valid and not signature.covers_document and signature.signing_time == TIME
    stamp = signature.timestamp
    assert stamp.valid and stamp.intact and stamp.problem is None
    assert stamp.authority == "PDFlib Test TSA" and stamp.policy == "1.2.3.4.1" and stamp.digest == "SHA-256"
    assert stamp.time.tzinfo == timezone.utc and stamp.time > TIME
    assert document.name == "Timestamp1" and document.sub_filter == "ETSI.RFC3161"
    assert document.valid and document.intact and document.covers_document and document.problem is None
    assert document.signer == "PDFlib Test TSA" and document.timestamp.digest == "SHA-384"
    assert document.signing_time == document.timestamp.time
    assert document.signer_certificate.common_name == "PDFlib Test TSA"
    raw = PdfReader(data)
    widget = [f for f in raw.fields() if f.name == "Timestamp1"][0]
    assert widget.kind == "signature"
    # The dictionary is a DocTimeStamp, with no signing time or name of its own.
    assert b"/Type /DocTimeStamp" in data and data.count(b"/M (") == 1


def test_changes_are_found():
    _, data = stamped()
    changed = bytearray(data)
    changed[data.index(b"Contract")] ^= 0x20
    signature, document = PdfReader(bytes(changed)).signatures()
    assert not signature.valid and not document.valid and not document.intact
    assert document.problem == "the time stamp is for other data"
    # A changed token: its signature no longer matches.
    token = (SIGNING / "tsa-document.tsr").read_bytes()
    tst = asn1.parse(token).child(1).raw
    hexed = tst.hex().upper().encode()
    at = data.index(hexed) + len(hexed) - 20
    broken = data[:at] + (b"0" if data[at:at + 1] != b"0" else b"1") + data[at + 1:]
    _, document = PdfReader(broken).signatures()
    assert document.intact and not document.valid and "not valid" in document.problem


def test_request():
    request = asn1.parse(TimestampAuthority(lambda r: b"", "SHA-512", policy="1.2.3.4.5").request(b"data"))
    version, imprint, policy, cert_req = request.children()
    assert version.to_int() == 1 and policy.to_oid() == "1.2.3.4.5" and cert_req.raw == b"\x01\x01\xff"
    assert imprint.child(0).child(0).to_oid() == "2.16.840.1.101.3.4.2.3"
    assert imprint.child(1).content == hashlib.sha512(b"data").digest()
    # No nonce: the same data gives the same request.
    plain = TimestampAuthority(lambda r: b"")
    assert plain.request(b"x") == plain.request(b"x") and len(asn1.parse(plain.request(b"x")).children()) == 3


def test_bad_answers():
    def sign_with(send, **kwargs):
        editor = Editor(PdfReader(contract()))
        editor.sign(Signer(KEY, CERTS), time=TIME, timestamp=TimestampAuthority(send, **kwargs))
        return editor.to_bytes()

    refused = asn1.sequence(asn1.sequence(asn1.integer(2), asn1.sequence(asn1.tlv(0x0C, b"bad request"))))
    with pytest.raises(ValueError, match=r"refused the request \(status 2: bad request\)"):
        sign_with(lambda r: refused)
    with pytest.raises(ValueError, match="cannot be read"):
        sign_with(lambda r: b"nonsense")
    with pytest.raises(ValueError, match="cannot be used: the time stamp is for other data"):
        sign_with(recorded("tsa-document.tsr"))
    with pytest.raises(ValueError, match="size"):
        TimestampAuthority(lambda r: b"", size=10)
    with pytest.raises(ValueError, match="SHA-256"):
        TimestampAuthority(lambda r: b"", "MD5")
    with pytest.raises(TypeError):
        Editor(PdfReader(contract())).timestamp(lambda r: b"")
    editor = Editor(PdfReader(contract()))
    editor.timestamp(TimestampAuthority(recorded("tsa-document.tsr")))
    with pytest.raises(ValueError, match="once an edit"):
        editor.sign(Signer(KEY, CERTS))


@pytest.mark.skipif(not HAS_OPENSSL, reason="needs the openssl command")
def test_too_little_room():
    editor = Editor(PdfReader(contract()))
    editor.timestamp(TimestampAuthority(openssl_tsa, size=300))
    with pytest.raises(ValueError, match="does not fit"):
        editor.to_bytes()


@pytest.mark.skipif(not HAS_OPENSSL, reason="needs the openssl command")
def test_with_openssl(tmp_path):
    """OpenSSL is the authority; then OpenSSL checks the tokens in the file."""
    ec_key = (SIGNING / "ec-signer-key.pem").read_text()
    ec_certs = (SIGNING / "ec-signer.pem").read_text() + (SIGNING / "ec-ca.pem").read_text()
    for key, certs in ((KEY, CERTS), (ec_key, ec_certs)):
        editor = Editor(PdfReader(contract()))
        editor.sign(Signer(key, certs), timestamp=TimestampAuthority(openssl_tsa, policy="1.2.3.4.5"))
        signed = editor.to_bytes(incremental=True)
        editor = Editor(PdfReader(signed))
        editor.timestamp(TimestampAuthority(openssl_tsa))
        data = editor.to_bytes(incremental=True)
        signature, document = PdfReader(data).signatures()
        assert signature.valid and signature.timestamp.valid and signature.timestamp.policy == "1.2.3.4.5"
        assert document.valid and document.covers_document
        now = datetime.now(timezone.utc)
        assert abs((document.timestamp.time - now).total_seconds()) < 120

        # The document time stamp: its token is for the bytes of its byte range.
        match = list(re.finditer(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data))[-1]
        a, b, c = (int(g) for g in match.groups())
        (tmp_path / "content").write_bytes(data[:a] + data[b:b + c])
        (tmp_path / "token").write_bytes(asn1.parse(bytes.fromhex(data[a + 1:b - 1].decode())).raw)
        subprocess.run(["openssl", "ts", "-verify", "-data", tmp_path / "content", "-in", tmp_path / "token",
                        "-token_in", "-CAfile", SIGNING / "tsa.pem"], check=True, capture_output=True)
        # The signature's: its token is for the signature value.
        match = re.search(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data)
        a, b, _ = (int(g) for g in match.groups())
        cms = asn1.parse(bytes.fromhex(data[a + 1:b - 1].decode()))
        info = cms.child(1).child(0).children()[-1].child(0)
        (tmp_path / "signature").write_bytes(info.children()[5].content)
        token = info.children()[6].child(0).child(1).child(0).raw
        (tmp_path / "token").write_bytes(token)
        subprocess.run(["openssl", "ts", "-verify", "-data", tmp_path / "signature", "-in", tmp_path / "token",
                        "-token_in", "-CAfile", SIGNING / "tsa.pem"], check=True, capture_output=True)
