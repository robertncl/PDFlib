"""Writes testdata/post-quantum.txt: tests of ML-DSA, SLH-DSA, SHA-3 and SHAKE. Needs pdflib (python/src),
the cryptography package (48 or later, with OpenSSL 3.5 or later), and a folder with these files of NIST's ACVP
server (https://github.com/usnistgov/ACVP-Server, gen-val/json-files/<name>/internalProjection.json), each saved as
<name>.json: ML-DSA-keyGen-FIPS204, ML-DSA-sigGen-FIPS204, ML-DSA-sigVer-FIPS204 and SLH-DSA-sigGen-FIPS205.
Run from this directory: python3 make_post_quantum.py folder

ML-DSA, RSA and ECDSA signatures here are made by the cryptography package. It has no SLH-DSA: those of
certificates are made by pdflib, which NIST's examples check. The keys are for tests only: they are public, so
trust nothing they sign. Each run makes new ones. The results of the cases (the lines with "=") are written here
by hand.
"""

import base64
import hashlib
import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "python" / "src"))

from cryptography.hazmat.primitives import hashes, serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec, mldsa, padding, rsa  # noqa: E402

from pdflib import Document, Editor, PdfReader, Signer  # noqa: E402
from pdflib import _asn1 as asn1  # noqa: E402
from pdflib import _mldsa, _pq, _slhdsa  # noqa: E402

HERE = Path(__file__).resolve().parent
NIST = Path(sys.argv[1])
ITEMS: dict[str, bytes] = {}
LINES: list[str] = []
SIZES = {"ML-DSA-44": mldsa.MLDSA44PrivateKey, "ML-DSA-65": mldsa.MLDSA65PrivateKey,
         "ML-DSA-87": mldsa.MLDSA87PrivateKey}
SETS = {p.name: p for p in (*_mldsa.SETS, *_slhdsa.SETS)}
numbers = iter(range(0x2001, 0x3000))


class MlDsa:
    def __init__(self, name):
        self.p = SETS[name]
        self.seed = os.urandom(32)
        self.key = SIZES[name].from_seed_bytes(self.seed)
        self.public = self.key.public_key().public_bytes_raw()
        self.expanded = _mldsa.generate(self.p, self.seed)[1]
        self.algorithm = asn1.sequence(asn1.oid(self.p.oid))
        self.spki = asn1.sequence(self.algorithm, asn1.tlv(asn1.BIT_STRING, b"\0" + self.public))

    def sign(self, data):
        return self.key.sign(data)

    def pkcs8(self, kind):
        seed, whole = asn1.tlv(0x80, self.seed), asn1.octets(self.expanded)
        inner = {"seed": seed, "expanded": whole, "both": asn1.sequence(asn1.octets(self.seed), whole)}[kind]
        return asn1.sequence(asn1.integer(0), self.algorithm, asn1.octets(inner))


class SlhDsa:
    def __init__(self, name, private):
        self.p = SETS[name]
        self.private = private
        self.algorithm = asn1.sequence(asn1.oid(self.p.oid))
        self.spki = asn1.sequence(self.algorithm, asn1.tlv(asn1.BIT_STRING, b"\0" + private[2 * self.p.n:]))

    def sign(self, data):
        return _slhdsa.sign(self.p, self.private, data, None)

    def pkcs8(self):
        return asn1.sequence(asn1.integer(0), self.algorithm, asn1.octets(self.private))


class Classic:
    """An RSA or EC key that signs with SHA-3."""

    def __init__(self, key, digest, oid):
        self.key, self.digest = key, digest
        self.algorithm = asn1.sequence(asn1.oid(oid), *([asn1.null()] if isinstance(key, rsa.RSAPrivateKey) else []))
        self.spki = key.public_key().public_bytes(serialization.Encoding.DER,
                                                  serialization.PublicFormat.SubjectPublicKeyInfo)

    def sign(self, data):
        if isinstance(self.key, rsa.RSAPrivateKey):
            return self.key.sign(data, padding.PKCS1v15(), self.digest)
        return self.key.sign(data, ec.ECDSA(self.digest))


def name(common):
    return asn1.sequence(*(asn1.set_of(asn1.sequence(asn1.oid(kind), asn1.tlv(0x0C, text.encode())))
                           for kind, text in (("2.5.4.3", common), ("2.5.4.10", "PDFlib tests"))))


def time(year, month=1, day=1):
    return asn1.tlv(0x18, b"%04d%02d%02d000000Z" % (year, month, day))


def signed(tbs, by, signer=None):
    return asn1.sequence(tbs, by.algorithm, asn1.tlv(asn1.BIT_STRING, b"\0" + (signer or by).sign(tbs)))


def certificate(item, common, key, issuer, by, authority=False, signer=None, spki=None):
    """Adds a certificate. Those of authorities are for 2020 to 2060, the others for 2024 to 2026. In certificates
    before 2050 the year has two digits (RFC 5280, 4.1.2.5), but every reader takes four."""
    bits = bytes((1, 0x06)) if authority else bytes((6, 0xC0))
    extensions = [asn1.sequence(asn1.oid("2.5.29.15"), asn1.tlv(1, b"\xff"), asn1.octets(asn1.tlv(3, bits)))]
    if authority:
        extensions.append(asn1.sequence(asn1.oid("2.5.29.19"), asn1.tlv(1, b"\xff"),
                                        asn1.octets(asn1.sequence(asn1.tlv(1, b"\xff")))))
    first, last = (2020, 2060) if authority else (2024, 2026)
    tbs = asn1.sequence(asn1.tlv(0xA0, asn1.integer(2)), asn1.integer(next(numbers)), by.algorithm, name(issuer),
                        asn1.sequence(time(first), time(last)), name(common), spki or key.spki,
                        asn1.tlv(0xA3, asn1.sequence(*extensions)))
    ITEMS[item] = signed(tbs, by, signer)


def serial(item):
    return asn1.parse(ITEMS[item]).child(0).child(1).raw


def revocation_list(item, issuer, by, *revoked):
    entries = [asn1.sequence(asn1.sequence(serial(r), time(2025, 5, 20))) for r in revoked]
    ITEMS[item] = signed(asn1.sequence(asn1.integer(1), by.algorithm, name(issuer), time(2025, 6), time(2025, 7),
                                       *entries), by)


def ocsp(item, cert, issuer, issuer_item, by):
    key_bits = asn1.parse(ITEMS[issuer_item]).child(0).child(6).child(1).content[1:]
    identifier = asn1.sequence(asn1.sequence(asn1.oid("1.3.14.3.2.26"), asn1.null()),
                               asn1.octets(hashlib.sha1(name(issuer)).digest()),
                               asn1.octets(hashlib.sha1(key_bits).digest()), serial(cert))
    answer = asn1.sequence(identifier, asn1.tlv(0x80, b""), time(2025, 6), asn1.tlv(0xA0, time(2025, 7)))
    basic = signed(asn1.sequence(asn1.tlv(0xA1, name(issuer)), time(2025, 6), asn1.sequence(answer)), by)
    ITEMS[item] = asn1.sequence(asn1.tlv(0x0A, b"\0"), asn1.tlv(0xA0, asn1.sequence(
        asn1.oid("1.3.6.1.5.5.7.48.1.1"), asn1.octets(basic))))


DIGESTS = {"sha1": "1.3.14.3.2.26", "sha256": "2.16.840.1.101.3.4.2.1", "sha512": "2.16.840.1.101.3.4.2.3",
           "sha3_256": "2.16.840.1.101.3.4.2.8", "sha3_384": "2.16.840.1.101.3.4.2.9",
           "sha3_512": "2.16.840.1.101.3.4.2.10", "shake_128": "2.16.840.1.101.3.4.2.11",
           "shake_256": "2.16.840.1.101.3.4.2.12"}


def document(item, cert, digest, key, attributes=True, algorithm=None, damage=None):
    """Adds a signed file. The signature is put together here."""
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    size = 9000
    filler = Signer.external([ITEMS["ml-dsa-87"]], lambda data: bytes(4627))
    assert len(filler._cms(b"", b"")) < size
    editor.sign(filler, time=datetime(2025, 6, 1, tzinfo=timezone.utc))
    data = editor.to_bytes(incremental=True)
    start = data.index(b"/Contents <") + 10
    end = data.index(b">", start) + 1
    content = data[:start] + data[end:]
    length = {"shake_128": (32,), "shake_256": (64,)}.get(digest, ())
    value = hashlib.new(digest, content).digest(*length)
    signed_part = asn1.set_of(
        asn1.sequence(asn1.oid("1.2.840.113549.1.9.3"), asn1.set_of(asn1.oid("1.2.840.113549.1.7.1"))),
        asn1.sequence(asn1.oid("1.2.840.113549.1.9.4"), asn1.set_of(asn1.octets(value))))
    signature = key.sign(signed_part if attributes else content)
    if damage is not None:
        signature = signature[:damage] + bytes((signature[damage] ^ 1,)) + signature[damage + 1:]
    fields = asn1.parse(ITEMS[cert]).child(0).children()
    info = asn1.sequence(asn1.integer(1), asn1.sequence(fields[3].raw, fields[1].raw),
                         asn1.sequence(asn1.oid(DIGESTS[digest])),
                         asn1.tlv(0xA0, asn1.parse(signed_part).content) if attributes else b"",
                         algorithm or key.algorithm, asn1.octets(signature))
    cms = asn1.sequence(asn1.oid("1.2.840.113549.1.7.2"), asn1.tlv(0xA0, asn1.sequence(
        asn1.integer(1), asn1.set_of(asn1.sequence(asn1.oid(DIGESTS[digest]))),
        asn1.sequence(asn1.oid("1.2.840.113549.1.7.1")), asn1.tlv(0xA0, ITEMS[cert]), asn1.set_of(info))))
    ITEMS[item] = data[:start + 1] + cms.hex().encode().ljust(end - start - 2, b"0") + data[end - 1:]


def case(title, parts, expected):
    LINES.append(f"case {title} | {parts} | trust root | time 2025-06-02")
    LINES.append("= " + expected)


def tests(file):
    for group in json.loads((NIST / f"{file}.json").read_text())["testGroups"]:
        if not group.get("externalMu") and group.get("preHash") != "preHash":
            for test in group["tests"]:
                yield group, test


def formatted(group, test):
    """What the functions that the standards call internal get: see FIPS 204, 5.2, and FIPS 205, 10.2."""
    message = bytes.fromhex(test["message"])
    if group["signatureInterface"] == "internal":
        return message
    context = bytes.fromhex(test["context"])
    return bytes((0, len(context))) + context + message


# NIST's examples: the one with the shortest message of each kind.
for digest in ("sha3_256", "sha3_384", "sha3_512", "shake_128", "shake_256"):
    size = {"shake_128": (32,), "shake_256": (64,)}.get(digest, ())
    label = digest.upper().replace("SHA3_", "SHA3-").replace("SHAKE_", "SHAKE")
    for count in (0, 71, 72, 103, 104, 135, 136, 167, 168, 500):  # around the sizes of their blocks
        message = bytes(7 * i & 255 for i in range(count))
        LINES.append(f"digest {label} {message.hex() or '-'} {hashlib.new(digest, message).digest(*size).hex()}")
for parameters in SIZES:
    found = next(t for g, t in tests("ML-DSA-keyGen-FIPS204") if g["parameterSet"] == parameters)
    LINES.append(f"key {parameters} {found['seed'].lower()} "
                 f"{hashlib.sha256(bytes.fromhex(found['pk'])).hexdigest()} "
                 f"{hashlib.sha256(bytes.fromhex(found['sk'])).hexdigest()}")
PRIVATE = {}
for file in ("ML-DSA-sigGen-FIPS204", "SLH-DSA-sigGen-FIPS205"):
    for parameters in [n for n in SETS if n[:3] == file[:3]]:
        group, found = min(((g, t) for g, t in tests(file) if g["parameterSet"] == parameters and g["deterministic"]),
                           key=lambda pair: len(formatted(*pair)))
        PRIVATE[parameters] = bytes.fromhex(found["sk"])
        LINES.append(f"sign {parameters} {found['sk'].lower()} {formatted(group, found).hex()} "
                     f"{hashlib.sha256(bytes.fromhex(found['signature'])).hexdigest()}")
reasons = {}
for group, test in tests("ML-DSA-sigVer-FIPS204"):
    if group["parameterSet"] == "ML-DSA-44":
        old = reasons.get(test["reason"])
        if old is None or len(formatted(group, test)) < len(formatted(*old)):
            reasons[test["reason"]] = group, test
for reason, (group, test) in sorted(reasons.items()):
    LINES.append(f"verify ML-DSA-44 {test['pk'].lower()} {formatted(group, test).hex()} {test['signature'].lower()} "
                 f"{'good' if test['testPassed'] else 'bad'} {reason}")

# Certificates.
root, ca, slh_ca = MlDsa("ML-DSA-87"), MlDsa("ML-DSA-65"), SlhDsa("SLH-DSA-SHA2-128s", PRIVATE["SLH-DSA-SHA2-128s"])
certificate("root", "Root", root, "Root", root, True)
certificate("ca", "CA", ca, "Root", root, True)
certificate("slh-ca", "Hash CA", slh_ca, "Root", root, True)
SIGNERS = {"ML-DSA-44": "ca", "ML-DSA-65": "slh-ca", "ML-DSA-87": "ca"}
keys = {n: MlDsa(n) for n in SIGNERS}
for parameters, issuer in SIGNERS.items():
    by, common = (ca, "CA") if issuer == "ca" else (slh_ca, "Hash CA")
    certificate(parameters.lower(), "Ann Example", keys[parameters], common, by)
for kind in ("seed", "expanded", "both"):
    ITEMS[f"ml-dsa-44-{kind}"] = keys["ML-DSA-44"].pkcs8(kind)
ITEMS["ml-dsa-65-key"], ITEMS["ml-dsa-87-key"] = keys["ML-DSA-65"].pkcs8("seed"), keys["ML-DSA-87"].pkcs8("seed")
damaged = MlDsa("ML-DSA-44")
damaged.seed, damaged.expanded = keys["ML-DSA-44"].seed, keys["ML-DSA-44"].expanded
damaged.expanded = damaged.expanded[:200] + bytes((damaged.expanded[200] ^ 1,)) + damaged.expanded[201:]
ITEMS["ml-dsa-44-inconsistent"], ITEMS["ml-dsa-44-not-the-seeds"] = damaged.pkcs8("expanded"), damaged.pkcs8("both")
for parameters in ("SLH-DSA-SHA2-128f", "SLH-DSA-SHAKE-128f"):
    key = SlhDsa(parameters, PRIVATE[parameters])
    certificate(parameters.lower(), "Ann Example", key, "CA", ca)
    ITEMS[parameters.lower() + "-key"] = key.pkcs8()
certificate("forged", "Ann Example", keys["ML-DSA-44"], "CA", ca, signer=MlDsa("ML-DSA-65"))
certificate("other-set", "Ann Example", keys["ML-DSA-44"], "CA", MlDsa("ML-DSA-44"))
with_parameters = asn1.sequence(asn1.oid(SETS["ML-DSA-44"].oid), asn1.null())
certificate("odd-key", "Ann Example", None, "CA", ca, spki=asn1.sequence(
    with_parameters, asn1.tlv(asn1.BIT_STRING, b"\0" + keys["ML-DSA-44"].public)))
RSA = Classic(rsa.generate_private_key(65537, 2048), hashes.SHA3_256(), "2.16.840.1.101.3.4.3.14")
EC = Classic(ec.generate_private_key(ec.SECP256R1()), hashes.SHA3_384(), "2.16.840.1.101.3.4.3.11")
certificate("rsa", "Ann Example", RSA, "CA", ca)
certificate("ec", "Ann Example", EC, "CA", ca)
revocation_list("crl", "CA", ca)
revocation_list("crl-revoked", "CA", ca, "ml-dsa-44")
revocation_list("crl-slh", "Hash CA", slh_ca)
revocation_list("root-crl", "Root", root)
ocsp("ocsp", "ml-dsa-44", "CA", "ca", ca)

ann = "| 2025-06-02 | - | - | Ann Example, CA, Root | unknown | Ann Example, CA"
fine = "trusted | - " + ann
for kind in ("seed", "expanded", "both"):
    case(f"ML-DSA-44, key as {kind}", f"sign ml-dsa-44 ca | key ml-dsa-44-{kind}", fine)
case("ML-DSA-87", "sign ml-dsa-87 ca | key ml-dsa-87-key", fine)
hashed = "trusted | - | 2025-06-02 | - | - | Ann Example, Hash CA, Root | "
case("ML-DSA-65, by SLH-DSA", "sign ml-dsa-65 slh-ca | key ml-dsa-65-key", hashed + "unknown | Ann Example, Hash CA")
case("the same with lists", "sign ml-dsa-65 slh-ca | key ml-dsa-65-key | crls crl-slh root-crl", hashed + "good | -")
case("SLH-DSA-SHA2-128f", "sign slh-dsa-sha2-128f ca | key slh-dsa-sha2-128f-key", fine)
case("SLH-DSA-SHAKE-128f", "sign slh-dsa-shake-128f ca | key slh-dsa-shake-128f-key", fine)
case("good by a list and an answer", "sign ml-dsa-44 ca | key ml-dsa-44-seed | ocsp ocsp | crls root-crl",
     "trusted | - | 2025-06-02 | - | - | Ann Example, CA, Root | good | -")
case("revoked", "sign ml-dsa-44 ca | key ml-dsa-44-seed | crls crl-revoked root-crl",
     "not trusted | the certificate of 'Ann Example' was revoked on 2025-05-20 | 2025-06-02 | - | - | "
     "Ann Example, CA, Root | revoked | -")
nobody = " | 2025-06-02 | - | - | - | unknown | -"
case("a certificate by another key", "sign forged ca | key ml-dsa-44-seed",
     "not trusted | the certificate of 'Ann Example' has a signature that is not by 'CA'" + nobody)
case("a certificate by a key of another size", "sign other-set ca | key ml-dsa-44-seed",
     "not trusted | the certificate of 'Ann Example' has a signature that is not by 'CA'" + nobody)

P44, P65 = keys["ML-DSA-44"], keys["ML-DSA-65"]
for digest in ("sha3_256", "shake_256"):
    document(f"{digest}.pdf", "ml-dsa-44", digest, P44)
    case(f"ML-DSA-44 with {digest}", f"file {digest}.pdf | with ca", fine)
document("no-attributes.pdf", "ml-dsa-44", "sha1", P44, attributes=False)
case("no attributes, and a digest that says nothing", "file no-attributes.pdf | with ca", fine)
ITEMS["no-attributes-changed.pdf"] = ITEMS["no-attributes.pdf"].replace(b"/MediaBox", b"/MediaBix", 1)
case("no attributes, changed", "file no-attributes-changed.pdf | with ca",
     "not trusted | the document was changed after it was signed" + nobody)
document("rsa.pdf", "rsa", "sha3_256", RSA)
case("RSA with SHA3-256", "file rsa.pdf | with ca", fine)
document("ec.pdf", "ec", "sha3_384", EC)
case("ECDSA with SHA3-384", "file ec.pdf | with ca", fine)
document("damaged.pdf", "ml-dsa-44", "sha512", P44, damage=1000)
case("a damaged signature", "file damaged.pdf | with ca",
     "not trusted | the signature does not match the signer's certificate" + nobody)
document("other-size.pdf", "ml-dsa-44", "sha512", P65)
case("a signature of another size", "file other-size.pdf | with ca",
     "not trusted | the signer's key is not an ML-DSA-65 key" + nobody)
document("odd-key.pdf", "odd-key", "sha512", P44)
case("a key that is not as it must be", "file odd-key.pdf | with ca",
     "not trusted | the signer's key is not an ML-DSA-44 key" + nobody)
document("says-rsa.pdf", "ml-dsa-44", "sha512", P44, algorithm=asn1.sequence(asn1.oid("1.2.840.113549.1.1.1"),
                                                                           asn1.null()))
case("a signature that says it is RSA", "file says-rsa.pdf | with ca",
     "not trusted | the signer's key is not an RSA key" + nobody)

# A document signed without random bytes is the same from each library.
for cert, key in (("ml-dsa-44", "ml-dsa-44-seed"), ("ml-dsa-87", "ml-dsa-87-key"),
                  ("slh-dsa-sha2-128f", "slh-dsa-sha2-128f-key"), ("slh-dsa-shake-128f", "slh-dsa-shake-128f-key")):
    own = _pq.PrivateKey(ITEMS[key])
    module, random = (_mldsa, bytes(32)) if cert.startswith("ml") else (_slhdsa, None)
    doc = Document()
    doc.add_page()
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.sign(Signer.external(ITEMS[cert], lambda data: module.sign(own.parameters, own._data, data, random)),
                time=datetime(2025, 6, 1, 12, tzinfo=timezone.utc))
    data = editor.to_bytes(incremental=True)
    LINES.append(f"document {cert} {key} {len(data)} {hashlib.sha256(data).hexdigest()}")

lines = ["# Made by signing/make_post_quantum.py, which tells what these are. digest: its name, a message, the digest.",
         "# key: the set, a seed, and the SHA-256 of the public and of the private key. sign: the set, a private key,",
         "# a message, and the SHA-256 of its signature without random bytes. verify: the set, a public key, a message,",
         "# a signature, and whether it is good. document: a certificate, its key, and the size and SHA-256 of an",
         "# empty page signed at 2025-06-01 12:00 UTC without random bytes. Items and cases are as in trust.txt;",
         "# \"key\" is the signer's key.", ""]
lines += [f"item {name} {base64.b64encode(data).decode()}" for name, data in ITEMS.items()]
(HERE.parent / "post-quantum.txt").write_text("\n".join(lines + [""] + LINES) + "\n", encoding="utf-8")
