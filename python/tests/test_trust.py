import base64
from datetime import datetime, timezone
from functools import lru_cache
from pathlib import Path

import pytest

from pdflib import CertificateInfo, Document, Editor, PdfReader, Revocation, Signer, TrustInfo

TESTDATA = Path(__file__).resolve().parents[2] / "testdata"


@lru_cache(maxsize=None)
def read_cases(file: str = "trust.txt") -> tuple[dict[str, bytes], list[tuple[str, dict[str, list[str]], str]]]:
    items, cases = {}, []
    for line in (TESTDATA / file).read_text(encoding="utf-8").splitlines():
        if line.startswith("item "):
            _, name, value = line.split(" ")
            items[name] = base64.b64decode(value)
        elif line.startswith("case "):
            name, *parts = line[5:].split(" | ")
            cases.append((name, {p.split(" ")[0]: p.split(" ")[1:] for p in parts}, ""))
        elif line.startswith("= "):
            cases[-1] = (*cases[-1][:2], line[2:])
    return items, cases


def signed(key: bytes, certificates: list[bytes]) -> bytes:
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.sign(Signer(key, certificates))
    return editor.to_bytes(incremental=True)


def check(parts: dict[str, list[str]], items: dict[str, bytes]) -> TrustInfo:
    def given(part: str) -> list[bytes]:
        return [items[name] for name in parts.get(part, [])]

    reader = PdfReader(given("file")[0] if "file" in parts else signed(items[parts.get("key", ["key"])[0]], given("sign")))
    signature = reader.signatures()[int(parts.get("signature", ["0"])[0])]
    time = datetime.fromisoformat(parts["time"][0]).replace(tzinfo=timezone.utc)
    return reader.check_trust(signature, given("trust"), certificates=given("with"), ocsp_responses=given("ocsp"),
                              crls=given("crls"), time=time, allow_sha1="sha1" in parts)


def describe(t: TrustInfo) -> str:
    return " | ".join(["trusted" if t.trusted else "not trusted", t.problem or "-", f"{t.time:%Y-%m-%d}",
                       "proven" if t.proven else "-", t.timestamp_problem or "-",
                       ", ".join(c.common_name for c in t.chain) or "-", t.revocation.value,
                       ", ".join(c.common_name for c in t.unchecked) or "-"])


@pytest.mark.parametrize("name,parts,expected", read_cases()[1], ids=[c[0] for c in read_cases()[1]])
def test_shared_cases(name, parts, expected):
    assert describe(check(parts, read_cases()[0])) == expected


def signed_by_signer() -> tuple[PdfReader, dict[str, bytes]]:
    items = read_cases()[0]
    return PdfReader(signed(items["key"], [items["signer"], items["ca"]])), items


def test_times_of_a_certificate():
    cert = CertificateInfo.from_der(read_cases()[0]["root"])
    assert cert.not_before == datetime(2020, 1, 1, tzinfo=timezone.utc)
    assert cert.not_after == datetime(2060, 1, 1, tzinfo=timezone.utc)  # a GeneralizedTime


def test_ways_to_give_certificates_and_times():
    reader, items = signed_by_signer()
    [signature] = reader.signatures()
    pem = "-----BEGIN CERTIFICATE-----\n" + base64.encodebytes(items["root"]).decode() + "-----END CERTIFICATE-----\n"
    for anchors in (pem, pem.encode(), items["root"], [items["other-root"], items["root"]]):
        assert reader.check_trust(signature, anchors, time=datetime(2025, 6, 2)).trusted
    later = reader.check_trust(signature, pem)  # as of now
    assert not later.trusted and later.time.utcoffset() == timezone.utc.utcoffset(None)
    with pytest.raises(ValueError, match="no certificate given"):
        reader.check_trust(signature, [])


def test_damaged_lists_and_answers_prove_nothing():
    reader, items = signed_by_signer()
    [signature] = reader.signatures()
    time = datetime(2025, 6, 2, tzinfo=timezone.utc)
    for kind, name in (("crls", "crl"), ("crls", "crl-revoked"), ("ocsp_responses", "ocsp"),
                       ("ocsp_responses", "ocsp-delegate")):
        data = items[name]
        for i in range(35, len(data), 7):  # what is before is not signed
            damaged = data[:i] + bytes([data[i] ^ 1]) + data[i + 1:]
            trust = reader.check_trust(signature, items["ca"], time=time, **{kind: [damaged]})
            assert trust.trusted and trust.revocation is Revocation.UNKNOWN, (name, i)
            reader.check_trust(signature, items["ca"], time=time, **{kind: [data[:i]]})


def test_too_many_issuers():
    reader, items = signed_by_signer()
    [signature] = PdfReader(signed(items["key"], [items["signer"]])).signatures()
    imposters = [CertificateInfo.from_der(items["imposter"][:-2] + i.to_bytes(2, "big")) for i in range(1100)]
    trust = reader.check_trust(signature, items["root"], certificates=imposters, time=datetime(2025, 6, 2))
    assert trust.problem == "the certificates take too long to check" and trust.revocation is Revocation.UNKNOWN
