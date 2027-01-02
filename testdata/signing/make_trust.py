"""Writes testdata/trust.txt: certificates, revocation lists, OCSP responses and signed documents for
the tests of trust in certificates, and the cases that use them. Needs pdflib (python/src) and the
cryptography package. Run from this directory: python3 make_trust.py

They are for tests only: the private key that the file has is public, so trust nothing it signs.
Each run makes new keys. The results (the lines with "=") are not written: see test_trust.py.
"""

import base64
import hashlib
import sys
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "python" / "src"))

from cryptography import x509  # noqa: E402
from cryptography.hazmat.primitives import hashes, serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa  # noqa: E402
from cryptography.x509 import ocsp  # noqa: E402
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID, ObjectIdentifier  # noqa: E402

from pdflib import Document, Editor, PdfReader, Signer, TimestampAuthority  # noqa: E402
from pdflib import _asn1 as asn1  # noqa: E402

HERE = Path(__file__).resolve().parent
ITEMS: dict[str, bytes] = {}
SHA256 = hashes.SHA256()
serials = iter(range(0x1001, 0x2000))


def at(year, month=1, day=1):
    return datetime(year, month, day, tzinfo=timezone.utc)


def name(common):
    return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common),
                      x509.NameAttribute(NameOID.ORGANIZATION_NAME, "PDFlib tests")])


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


KEY = new_key()  # of every signer


class Authority:
    def __init__(self, common, key=None):
        self.common, self.key = common, key or new_key()


def usage(*names):
    every = ("digital_signature", "content_commitment", "key_encipherment", "data_encipherment", "key_agreement",
             "key_cert_sign", "crl_sign", "encipher_only", "decipher_only")
    return x509.KeyUsage(**{n: n in names for n in every})


CA_USAGE = usage("key_cert_sign", "crl_sign")
SIGNER_USAGE = usage("digital_signature", "content_commitment")


def certificate(item, common, key, issuer, first, last, ca=None, path=None, use=None, purposes=(), extra=(),
                urls=False, pss=False):
    """Adds a certificate. ``ca`` None: it does not say."""
    b = (x509.CertificateBuilder().subject_name(name(common)).issuer_name(name(issuer.common))
         .public_key(key.public_key()).serial_number(next(serials)).not_valid_before(first).not_valid_after(last))
    if ca is not None:
        b = b.add_extension(x509.BasicConstraints(ca, path), True)
    if use is not None:
        b = b.add_extension(use, True)
    if purposes:
        b = b.add_extension(x509.ExtendedKeyUsage(purposes), True)
    if urls:
        b = b.add_extension(x509.CRLDistributionPoints([x509.DistributionPoint(
            [x509.UniformResourceIdentifier("http://crl.pdflib.test/ca.crl")], None, None, None)]), False)
    for extension, critical in extra:
        b = b.add_extension(extension, critical)
    made = b.sign(issuer.key, SHA256, rsa_padding=padding.PSS(padding.MGF1(SHA256), 32)) if pss \
        else b.sign(issuer.key, SHA256)
    ITEMS[item] = made.public_bytes(serialization.Encoding.DER)
    return made


def with_sha1(item, der, key):
    """Adds the certificate signed again, with ECDSA and SHA-1."""
    fields = asn1.parse(der).child(0).children()
    algorithm = asn1.sequence(asn1.oid("1.2.840.10045.4.1"))
    signed = asn1.sequence(*(algorithm if i == 2 else f.raw for i, f in enumerate(fields)))
    signature = key.sign(signed, ec.ECDSA(hashes.SHA1()))
    ITEMS[item] = asn1.sequence(signed, algorithm, asn1.tlv(asn1.BIT_STRING, b"\0" + signature))


def crl(item, issuer, since, until, revoked=(), extra=()):
    b = x509.CertificateRevocationListBuilder().issuer_name(name(issuer.common)).last_update(since).next_update(until)
    b = b.add_extension(x509.CRLNumber(1), False)
    for cert, when in revoked:
        b = b.add_revoked_certificate(x509.RevokedCertificateBuilder().serial_number(cert.serial_number)
                                      .revocation_date(when).build())
    for extension in extra:
        b = b.add_extension(extension, True)
    ITEMS[item] = b.sign(issuer.key, SHA256).public_bytes(serialization.Encoding.DER)


def answer(item, cert, issuer, status, since, until, by, key, revoked=None, certificates=()):
    b = ocsp.OCSPResponseBuilder().add_response(cert, issuer, hashes.SHA1(), status, since, until, revoked, None)
    b = b.responder_id(ocsp.OCSPResponderEncoding.NAME, by)
    if certificates:
        b = b.certificates(certificates)
    # cryptography writes the present as producedAt: that must be in the time of the responder's certificate.
    ITEMS[item] = b.sign(key, SHA256).public_bytes(serialization.Encoding.DER)


root, other = Authority("Root"), Authority("Other Root")
certificate("root", "Root", root.key, root, at(2020), at(2060), True, use=CA_USAGE)
certificate("root-again", "Root", root.key, root, at(2030), at(2070), True, use=CA_USAGE)
certificate("other-root", "Other Root", other.key, other, at(2020), at(2060), True, use=CA_USAGE)
plain = Authority("Plain Root")
certificate("plain-root", "Plain Root", plain.key, plain, at(2020), at(2022))  # as old ones: says nothing, expired
ca = Authority("CA")
ca_cert = certificate("ca", "CA", ca.key, root, at(2020), at(2050), True, 0, CA_USAGE)
imposter = Authority("CA")
certificate("imposter", "CA", imposter.key, root, at(2020), at(2050), True, 0, CA_USAGE)
certificate("ca-by-other", "CA", ca.key, other, at(2020), at(2050), True, 0, CA_USAGE)
rsa_ca = Authority("RSA CA", rsa.generate_private_key(65537, 2048))
certificate("rsa-ca", "RSA CA", rsa_ca.key, root, at(2020), at(2050), True, use=CA_USAGE)
old = Authority("Old CA")
certificate("old-ca", "Old CA", old.key, root, at(2020), at(2025), True, use=CA_USAGE)
crl_only = Authority("CRL CA")
certificate("crl-only-ca", "CRL CA", crl_only.key, root, at(2020), at(2050), True, use=usage("crl_sign"))
no_crl = Authority("No CRL CA")
certificate("no-crl-ca", "No CRL CA", no_crl.key, root, at(2020), at(2050), True, use=usage("key_cert_sign"))
below = Authority("Sub CA")
certificate("sub-ca", "Sub CA", below.key, ca, at(2020), at(2050), True, use=CA_USAGE)
limited = Authority("Limited CA")
certificate("limited-ca", "Limited CA", limited.key, root, at(2020), at(2050), True, use=CA_USAGE, extra=[
    (x509.NameConstraints([x509.DirectoryName(name("x"))], None), True)])
a, b = Authority("Loop A"), Authority("Loop B")
certificate("loop-a", "Loop A", a.key, b, at(2020), at(2050), True, use=CA_USAGE)
certificate("loop-b", "Loop B", b.key, a, at(2020), at(2050), True, use=CA_USAGE)

signer = certificate("signer", "Ann Example", KEY, ca, at(2024), at(2026), False, use=SIGNER_USAGE, urls=True)
with_sha1("sha1-signer", ITEMS["signer"], ca.key)
certificate("forged", "Ann Example", KEY, Authority("CA"), at(2024), at(2026), False, use=SIGNER_USAGE)
certificate("bare", "Ann Example", KEY, ca, at(2024), at(2026))  # no extensions
certificate("encipherer", "Ann Example", KEY, ca, at(2024), at(2026), False, use=usage("key_encipherment"))
certificate("odd", "Ann Example", KEY, ca, at(2024), at(2026), False, use=SIGNER_USAGE, extra=[
    (x509.UnrecognizedExtension(ObjectIdentifier("1.2.3.4.5"), b"\x05\x00"), True)])
certificate("odd-not-critical", "Ann Example", KEY, ca, at(2024), at(2026), False, use=SIGNER_USAGE, extra=[
    (x509.UnrecognizedExtension(ObjectIdentifier("1.2.3.4.5"), b"\x05\x00"), False)])
ann = Authority("Ann Example", KEY)
certificate("by-signer", "Bob Example", KEY, ann, at(2024), at(2026), False, use=SIGNER_USAGE)
certificate("self-signed", "Ann Example", KEY, ann, at(2024), at(2026), False, use=SIGNER_USAGE)
for item, issuer in [("rsa", rsa_ca), ("old", old), ("crl-only", crl_only), ("no-crl", no_crl), ("sub", below),
                     ("limited", limited), ("loop", a), ("plain", plain), ("by-root", root)]:
    made = certificate(f"{item}-signer", "Ann Example", KEY, issuer, at(2024), at(2026), False, use=SIGNER_USAGE)
    if item == "no-crl":
        no_crl_signer = made
certificate("pss-signer", "Ann Example", KEY, rsa_ca, at(2024), at(2026), False, use=SIGNER_USAGE, pss=True)

crl("root-crl", root, at(2025), at(2030))
crl("crl", ca, at(2025), at(2025, 7))
crl("crl-old", ca, at(2024, 2), at(2024, 3))
crl("crl-revoked", ca, at(2025, 9), at(2025, 10), [(signer, at(2025, 5, 20))])
for item in ("ca", "crl-revoked"):  # the end is the signature's
    ITEMS[f"{item}-copy"] = ITEMS[item][:-1] + bytes([ITEMS[item][-1] ^ 1])
crl("crl-after-expiry", ca, at(2026, 2), at(2026, 3))
crl("crl-forged", imposter, at(2025), at(2025, 7), [(signer, at(2025, 1, 2))])
crl("crl-delta", ca, at(2025), at(2025, 7), extra=[x509.DeltaCRLIndicator(1)])
crl("crl-no-crl", no_crl, at(2025), at(2025, 7))


def scope(url=None, users=False, authorities=False, reasons=None):
    return x509.IssuingDistributionPoint([x509.UniformResourceIdentifier(url)] if url else None, None, users,
                                         authorities, reasons, False, False)


crl("crl-users", ca, at(2025), at(2025, 7), extra=[scope(users=True)])
crl("crl-authorities", ca, at(2025), at(2025, 7), extra=[scope(authorities=True)])
crl("crl-same-place", ca, at(2025), at(2025, 7), extra=[scope("http://crl.pdflib.test/ca.crl")])
crl("crl-other-place", ca, at(2025), at(2025, 7), extra=[scope("http://crl.pdflib.test/other.crl")])
crl("crl-reasons", ca, at(2025), at(2025, 7), extra=[scope(reasons=frozenset([x509.ReasonFlags.key_compromise]))])
crl("crl-other-place-revoked", ca, at(2025), at(2025, 7), [(signer, at(2025, 1, 2))],
    [scope("http://crl.pdflib.test/other.crl")])

GOOD, REVOKED, UNKNOWN = ocsp.OCSPCertStatus.GOOD, ocsp.OCSPCertStatus.REVOKED, ocsp.OCSPCertStatus.UNKNOWN
week = at(2025, 6, 1), at(2025, 6, 8)
answer("ocsp", signer, ca_cert, GOOD, *week, ca_cert, ca.key)
answer("ocsp-revoked", signer, ca_cert, REVOKED, *week, ca_cert, ca.key, at(2025, 5, 20))
answer("ocsp-unknown", signer, ca_cert, UNKNOWN, *week, ca_cert, ca.key)
ITEMS["ocsp-forged"] = ITEMS["ocsp"][:-1] + bytes([ITEMS["ocsp"][-1] ^ 1])  # the end is the signature's
responder = new_key()
for item, issuer, purposes in [("ocsp-delegate", ca, [ExtendedKeyUsageOID.OCSP_SIGNING]), ("ocsp-no-purpose", ca, []),
                               ("ocsp-other-issuer", root, [ExtendedKeyUsageOID.OCSP_SIGNING])]:
    cert = certificate(f"{item}-certificate", "Responder", responder, issuer, at(2024), at(2050), False,
                       use=usage("digital_signature"), purposes=purposes)
    answer(item, signer, ca_cert, GOOD, *week, cert, responder, certificates=[cert])

tsa_key = new_key()
STAMPING = [ExtendedKeyUsageOID.TIME_STAMPING]
for item, issuer, first, last, purposes in [
        ("tsa", root, at(2024), at(2030), STAMPING), ("later-tsa", root, at(2027), at(2040), STAMPING),
        ("other-tsa", other, at(2024), at(2030), STAMPING), ("no-tsa", root, at(2024), at(2030), [])]:
    made = certificate(item, "TSA", tsa_key, issuer, first, last, False, use=usage("digital_signature"),
                       purposes=purposes)
    if item == "tsa":
        tsa_cert = made
crl("crl-tsa-revoked", root, at(2026), at(2027), [(tsa_cert, at(2025, 12))])


def signed_data(content_type, content, cert, key, attributes):
    """A CMS SignedData message with ECDSA and SHA-256 (RFC 5652, 5)."""
    fields = asn1.parse(cert).child(0).children()
    sha256 = asn1.sequence(asn1.oid("2.16.840.1.101.3.4.2.1"))
    signature = key.sign(asn1.set_of(*attributes), ec.ECDSA(SHA256))
    info = asn1.sequence(asn1.integer(1), asn1.sequence(fields[3].raw, fields[1].raw), sha256,
                         asn1.tlv(0xA0, asn1.sorted_content(attributes)),
                         asn1.sequence(asn1.oid("1.2.840.10045.4.3.2")), asn1.octets(signature))
    inside = (asn1.oid(content_type), *([asn1.tlv(0xA0, asn1.octets(content))] if content is not None else []))
    return asn1.sequence(asn1.oid("1.2.840.113549.1.7.2"), asn1.tlv(0xA0, asn1.sequence(
        asn1.integer(3), asn1.set_of(sha256), asn1.sequence(*inside), asn1.tlv(0xA0, cert), asn1.set_of(info))))


def attribute(oid, value):
    return asn1.sequence(asn1.oid(oid), asn1.set_of(value))


def authority(item, when):
    """Time stamps (RFC 3161) of ``when`` by the certificate ``item``."""
    def send(request):
        query = asn1.parse(request).children()
        nonce = next((part.raw for part in query if part.tag == asn1.INTEGER and part.raw != query[0].raw), b"")
        time = asn1.tlv(0x18, when.strftime("%Y%m%d%H%M%SZ").encode())
        info = asn1.sequence(asn1.integer(1), asn1.oid("1.2.3.4.1"), query[1].raw, asn1.integer(1), time, nonce)
        identity = asn1.sequence(asn1.sequence(asn1.sequence(asn1.octets(hashlib.sha256(ITEMS[item]).digest()))))
        token = signed_data("1.2.840.113549.1.9.16.1.4", info, ITEMS[item], tsa_key, [
            attribute("1.2.840.113549.1.9.3", asn1.oid("1.2.840.113549.1.9.16.1.4")),
            attribute("1.2.840.113549.1.9.4", asn1.octets(hashlib.sha256(info).digest())),
            attribute("1.2.840.113549.1.9.16.2.47", identity)])
        return asn1.sequence(asn1.sequence(asn1.integer(0)), token)
    return TimestampAuthority(send)


def signed(stamps=None, certificates=("signer", "ca")):
    doc = Document()
    doc.add_page().draw_text("Contract", 72, 720)
    editor = Editor(PdfReader(doc.to_bytes()))
    editor.sign(Signer(KEY_PEM, [ITEMS[c] for c in certificates]), time=at(2025, 6), timestamp=stamps)
    return editor.to_bytes(incremental=True)


def revised(data, change):
    editor = Editor(PdfReader(data))
    change(editor)
    return editor.to_bytes(incremental=True)


def with_revocation(data, lists, responses):
    """The signature's message again, with Adobe's attribute for revocation lists and OCSP responses."""
    start = data.index(b"/Contents <") + len(b"/Contents <")
    end = data.index(b">", start)
    message = asn1.parse(bytes.fromhex(data[start:end].decode()))
    info = message.child(1).child(0).children()[-1].child(0)
    attributes = [part.raw for part in info.child(3).children()]
    attributes.append(attribute("1.2.840.113583.1.1.8", asn1.sequence(
        asn1.tlv(0xA0, asn1.sequence(*lists)), asn1.tlv(0xA1, asn1.sequence(*responses)))))
    made = signed_data("1.2.840.113549.1.7.1", None, ITEMS["signer"], KEY, attributes).hex().encode()
    assert len(made) <= end - start
    return data[:start] + made.ljust(end - start, b"0") + data[end:]


KEY_PEM = KEY.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                            serialization.NoEncryption())
ITEMS["key"] = KEY.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8,
                                 serialization.NoEncryption())
ITEMS["stamped.pdf"] = signed(authority("tsa", at(2025, 6)))
ITEMS["stamped-by-other.pdf"] = signed(authority("other-tsa", at(2025, 6)))
ITEMS["stamped-by-no-tsa.pdf"] = signed(authority("no-tsa", at(2025, 6)))
only_signer = signed(authority("tsa", at(2025, 6)), ["signer"])
data = revised(only_signer, lambda e: e.add_validation_data([ITEMS["ca"]], [ITEMS["ocsp"]], [ITEMS["root-crl"]]))
ITEMS["store.pdf"] = data
ITEMS["archived.pdf"] = revised(data, lambda e: e.timestamp(authority("later-tsa", at(2029))))
ITEMS["attribute.pdf"] = with_revocation(signed(None, ["signer", "ca", "ca-by-other", "rsa-ca"]),
                                         [ITEMS["root-crl"], ITEMS["crl"]], [ITEMS["ocsp"]])
damaged = bytearray(ITEMS["stamped.pdf"])
damaged[damaged.index(b"Contract") if b"Contract" in damaged else 20] ^= 1
ITEMS["damaged.pdf"] = bytes(damaged)
assert all(PdfReader(ITEMS[f]).signatures() for f in ITEMS if f.endswith(".pdf"))

CASES = """
case a chain to the root | sign signer ca | trust root | time 2025-06-02
case certificates given by the application | sign signer | trust root | with ca | time 2025-06-02
case an issuer that is not at hand | sign signer | trust root | time 2025-06-02
case an issuer that is trusted itself | sign signer | trust ca | time 2025-06-02
case the signer trusted itself | sign self-signed | trust self-signed | time 2025-06-02
case its own issuer | sign self-signed | trust root | time 2025-06-02
case a root that is not trusted | sign signer ca root | trust other-root | time 2025-06-02
case a renewed root | sign signer ca | trust root-again | time 2025-06-02
case two ways, one to a trusted root | sign signer ca ca-by-other | trust other-root | time 2025-06-02
case two issuers of the same name | sign signer imposter ca | trust root | time 2025-06-02
case only the wrong issuer of the name | sign signer imposter | trust root | time 2025-06-02
case forged | sign forged ca | trust root | time 2025-06-02
case before it is in force | sign signer ca | trust root | time 2023-12-31
case the last second | sign signer ca | trust root | time 2026-01-01
case expired | sign signer ca | trust root | time 2026-01-02
case an expired authority | sign old-signer old-ca | trust root | time 2025-06-02
case an old root that says nothing of itself | sign plain-signer | trust plain-root | time 2025-06-02
case issued by a signer | sign by-signer signer ca | trust root | time 2025-06-02
case an authority not for signing certificates | sign crl-only-signer crl-only-ca | trust root | time 2025-06-02
case a chain that is too long for an authority | sign sub-signer sub-ca ca | trust root | time 2025-06-02
case the same with that authority trusted | sign sub-signer sub-ca ca | trust ca | time 2025-06-02
case names are constrained | sign limited-signer limited-ca | trust root | time 2025-06-02
case a loop | sign loop-signer loop-a loop-b | trust root | time 2025-06-02
case an RSA authority | sign rsa-signer rsa-ca | trust root | time 2025-06-02
case signed with RSA-PSS | sign pss-signer rsa-ca | trust root | time 2025-06-02
case signed with SHA-1 | sign sha1-signer ca | trust root | time 2025-06-02
case SHA-1 allowed | sign sha1-signer ca | trust root | time 2025-06-02 | sha1
case no extensions | sign bare ca | trust root | time 2025-06-02
case not for signing | sign encipherer ca | trust root | time 2025-06-02
case an unknown critical extension | sign odd ca | trust root | time 2025-06-02
case an unknown extension | sign odd-not-critical ca | trust root | time 2025-06-02
case by the root | sign by-root-signer | trust root | crls root-crl | time 2025-06-02
case good by OCSP | sign signer ca | trust root | ocsp ocsp | time 2025-06-02
case all good | sign signer ca | trust root | ocsp ocsp | crls root-crl | time 2025-06-02
case good by a list | sign signer ca | trust root | crls crl root-crl | time 2025-06-02
case an answer that is too old | sign signer ca | trust ca | ocsp ocsp | time 2025-07-01
case an answer from later | sign signer ca | trust ca | ocsp ocsp | time 2025-05-01
case revoked by OCSP | sign signer ca | trust root | ocsp ocsp-revoked | crls root-crl | time 2025-06-02
case revoked later | sign signer ca | trust ca | ocsp ocsp-revoked | time 2025-05-01
case unknown to OCSP | sign signer ca | trust ca | ocsp ocsp-unknown | time 2025-06-02
case a forged answer | sign signer ca imposter | trust ca | ocsp ocsp-forged | time 2025-06-02
case an answer by a delegate | sign signer ca | trust ca | ocsp ocsp-delegate | time 2025-06-02
case a delegate without the purpose | sign signer ca | trust ca | ocsp ocsp-no-purpose | time 2025-06-02
case a delegate of another issuer | sign signer ca | trust ca | ocsp ocsp-other-issuer | time 2025-06-02
case an old list | sign signer ca | trust ca | crls crl-old | time 2025-06-02
case revoked by a list | sign signer ca | trust ca | crls crl-old crl-revoked | time 2025-10-02
case revoked by a list after a badly signed copy | sign signer ca | trust ca | crls crl-revoked-copy crl-revoked | time 2025-10-02
case an authority after a badly signed copy | sign signer ca-copy ca | trust root | time 2025-06-02
case good and revoked | sign signer ca | trust ca | ocsp ocsp | crls crl-revoked | time 2025-06-02
case a list from after the end | sign signer ca | trust ca | crls crl-after-expiry | time 2025-06-02
case a forged list | sign signer ca imposter | trust ca | crls crl-forged | time 2025-06-02
case a list of changes | sign signer ca | trust ca | crls crl-delta | time 2025-06-02
case a list by an issuer not for lists | sign no-crl-signer no-crl-ca | trust root | crls crl-no-crl | time 2025-06-02
case a list of users | sign signer ca | trust ca | crls crl-users | time 2025-06-02
case a list of authorities | sign signer ca | trust ca | crls crl-authorities | time 2025-06-02
case a list of the certificate's place | sign signer ca | trust ca | crls crl-same-place | time 2025-06-02
case a list of another place | sign signer ca | trust ca | crls crl-other-place | time 2025-06-02
case revoked by a list of another place | sign signer ca | trust ca | crls crl-other-place-revoked | time 2025-06-02
case a list of some reasons | sign signer ca | trust ca | crls crl-reasons | time 2025-06-02
case what cannot be read | sign signer ca | trust ca | ocsp crl key | crls ocsp key | time 2025-06-02
case a time stamp | file stamped.pdf | trust root | time 2029-01-01
case a time stamp and revoked later | file stamped.pdf | trust root | crls crl-tsa-revoked | time 2025-11-01
case a time stamp by one that was revoked | file stamped.pdf | trust root | crls crl-tsa-revoked | time 2026-06-01
case a time stamp after its end | file stamped.pdf | trust root | time 2031-01-01
case a time stamp of later than the time | file stamped.pdf | trust root | time 2025-05-01
case a time stamp by another authority | file stamped-by-other.pdf | trust root | time 2029-01-01
case the same, trusted | file stamped-by-other.pdf | trust root other-root | time 2029-01-01
case a time stamp by one that is not for them | file stamped-by-no-tsa.pdf | trust root | time 2029-01-01
case the document's store | file store.pdf | trust root | time 2029-01-01
case archived | file archived.pdf | trust root | time 2035-01-01
case archived, the time stamp itself | file archived.pdf | signature 1 | trust root | time 2035-01-01
case archived, after the end of that | file archived.pdf | trust root | time 2045-01-01
case the signature's own lists | file attribute.pdf | trust root | with ca | time 2025-06-02
case damaged | file damaged.pdf | trust root | time 2025-06-02
"""

out = ["# Made by signing/make_trust.py, which tells what these are. A case is what signs (or a file), what is",
       "# trusted, what else is given, and the time; then the result: trusted, the problem, the time, whether it is",
       "# proven, the time stamp's problem, the chain, the revocation status and what is not known to be good.", ""]
out += [f"item {key} {base64.b64encode(value).decode()}" for key, value in ITEMS.items()]
(HERE.parent / "trust.txt").write_text("\n".join(out) + "\n" + CASES, encoding="utf-8")
