"""Digital signatures (ISO 32000-1, 12.8; PAdES, ETSI EN 319 142-1).

A signature covers every byte of the file except its own value: the
signature dictionary's ``ByteRange`` lists the two parts that are signed,
around the ``Contents`` hexadecimal string that holds the signature, a CMS
SignedData message (RFC 5652). pdflib writes ``ETSI.CAdES.detached``
signatures (PAdES baseline B-B): RSA PKCS #1 v1.5 (RFC 8017), ECDSA on
P-256, P-384 or P-521 with deterministic nonces (RFC 6979), ML-DSA (RFC 9882)
or SLH-DSA (RFC 9814), over signed attributes holding the content type, the
message digest and the signing certificate (RFC 5035). The signing time is
the dictionary's ``M`` entry.

Reading checks that the signed bytes are unchanged and that the signature
was made with the key of the certificate it names. Whether that
certificate deserves trust is for :mod:`pdflib.trust`.
"""

from __future__ import annotations

import enum
import hashlib
import math
import secrets
from dataclasses import dataclass, field, replace
from datetime import datetime, timedelta, timezone
from functools import cached_property
from itertools import islice
from typing import TYPE_CHECKING, Callable, Iterable, Sequence

from . import _asn1 as asn1
from . import _ec, _pq
from ._asn1 import Asn1Error, Node
from .objects import (
    NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfString, name_text, utf16,
)

if TYPE_CHECKING:
    from .reader import PdfReader

# Object identifiers.
_DATA = "1.2.840.113549.1.7.1"
_SIGNED_DATA = "1.2.840.113549.1.7.2"
_CONTENT_TYPE = "1.2.840.113549.1.9.3"
_MESSAGE_DIGEST = "1.2.840.113549.1.9.4"
_SIGNING_CERTIFICATE = "1.2.840.113549.1.9.16.2.12"
_SIGNING_CERTIFICATE_V2 = "1.2.840.113549.1.9.16.2.47"
_SIGNATURE_TIME_STAMP = "1.2.840.113549.1.9.16.2.14"  # id-aa-signatureTimeStampToken (RFC 3161, A)
_REVOCATION_INFO = "1.2.840.113583.1.1.8"  # what Adobe's programs keep with a signature (12.8.3.3.2)
_TST_INFO = "1.2.840.113549.1.9.16.1.4"  # id-ct-TSTInfo
_RSA = "1.2.840.113549.1.1.1"
_RSASSA_PSS = "1.2.840.113549.1.1.10"
_MGF1 = "1.2.840.113549.1.1.8"
_SUBJECT_KEY_ID = "2.5.29.14"
_AUTHORITY_INFO_ACCESS = "1.3.6.1.5.5.7.1.1"
_CRL_DISTRIBUTION_POINTS = "2.5.29.31"
_OCSP_METHOD = "1.3.6.1.5.5.7.48.1"
_CA_ISSUERS_METHOD = "1.3.6.1.5.5.7.48.2"
_DIGESTS = {  # name -> (hashlib name, OID, OID of RSA with that digest)
    "SHA-1": ("sha1", "1.3.14.3.2.26", "1.2.840.113549.1.1.5"),
    "SHA-256": ("sha256", "2.16.840.1.101.3.4.2.1", "1.2.840.113549.1.1.11"),
    "SHA-384": ("sha384", "2.16.840.1.101.3.4.2.2", "1.2.840.113549.1.1.12"),
    "SHA-512": ("sha512", "2.16.840.1.101.3.4.2.3", "1.2.840.113549.1.1.13"),
    "SHA3-256": ("sha3_256", "2.16.840.1.101.3.4.2.8", "2.16.840.1.101.3.4.3.14"),
    "SHA3-384": ("sha3_384", "2.16.840.1.101.3.4.2.9", "2.16.840.1.101.3.4.3.15"),
    "SHA3-512": ("sha3_512", "2.16.840.1.101.3.4.2.10", "2.16.840.1.101.3.4.3.16"),
    "SHAKE128": ("shake_128", "2.16.840.1.101.3.4.2.11", ""),  # these two with any length, here that of RFC 8702
    "SHAKE256": ("shake_256", "2.16.840.1.101.3.4.2.12", ""),
}
_SHAKE_SIZES = {"SHAKE128": 32, "SHAKE256": 64}
_SIGNING_DIGESTS = ("SHA-256", "SHA-384", "SHA-512")
_NAMES = {"2.5.4.3": "CN", "2.5.4.6": "C", "2.5.4.7": "L", "2.5.4.8": "ST", "2.5.4.10": "O", "2.5.4.11": "OU",
          "2.5.4.5": "SERIALNUMBER", "1.2.840.113549.1.9.1": "E"}
_MAX_RSA_BITS = 16384
_MAX_RANGES = 100  # numbers read from a ByteRange, which has 4
_MAX_REFERENCES = 100  # transforms read of a signature, which has one or two
_MAX_LOCKED = 100_000  # names read of a lock
# Checking all the signatures of a document may take about this many microseconds in Python. A signature with
# a 2048-bit RSA key costs 300 and one on P-256 3,500, and each 10 MB of signed bytes 5,000.
_MAX_CHECK_WORK = 10_000_000


def _digest_name(name: str) -> str:
    key = name.upper().replace("_", "-")
    if not key.startswith("SHA-"):
        key = key.replace("SHA", "SHA-", 1)
    if key not in _SIGNING_DIGESTS:
        raise ValueError(f"the digest is SHA-256, SHA-384 or SHA-512, not {name!r}")
    return key


def _digest_by_oid(identifier: str) -> str | None:
    for name, (_, digest_oid, _) in _DIGESTS.items():
        if digest_oid == identifier:
            return name
    return None


def _hash(name: str, *parts: "bytes | memoryview") -> bytes:
    h = hashlib.new(_DIGESTS[name][0])
    for part in parts:
        h.update(part)
    return h.digest(_SHAKE_SIZES[name]) if name in _SHAKE_SIZES else h.digest()  # type: ignore[call-arg]


# -- certificates ----------------------------------------------------------------


def _text(node: Node) -> str:
    """The text of a directory string (X.520)."""
    if node.tag == 0x1E:
        return utf16(node.content)
    codec = {0x0C: "utf-8", 0x13: "latin-1", 0x14: "latin-1", 0x16: "latin-1", 0x1A: "latin-1",
             0x1C: "utf-32-be"}.get(node.tag)
    if codec is None:
        return "#" + node.raw.hex()
    return node.content.decode(codec, "replace")


def _escape(value: str) -> str:
    """A name's attribute value, escaped as RFC 4514 asks."""
    out = "".join("\\" + c if c in ',+"\\<>;' else c for c in value)
    if out.startswith(("#", " ")):
        out = "\\" + out
    if out.endswith(" ") and len(out) > 1:
        out = out[:-1] + "\\ "
    return out


def _name(node: Node) -> tuple[str, str]:
    """A distinguished name as text (RFC 4514: last part first), and its common name."""
    parts = []
    common = ""
    for rdn in node.children():
        values = []
        for attribute in rdn.children():
            kind = attribute.child(0, asn1.OID).to_oid()
            value = _text(attribute.child(1))
            if kind == "2.5.4.3" and not common:
                common = value
            values.append(f"{_NAMES.get(kind, kind)}={_escape(value)}")
        parts.append("+".join(values))
    return ", ".join(reversed(parts)), common


@dataclass(frozen=True)
class CertificateInfo:
    """An X.509 certificate (RFC 5280), as far as signatures need it."""

    der: bytes = field(repr=False)
    #: The subject's distinguished name, as RFC 4514 writes it: ``CN=Ann Example, O=Example``.
    subject: str
    #: The issuer's distinguished name, the same way.
    issuer: str
    #: The subject's common name (CN), or "" if it has none.
    common_name: str
    serial_number: int
    #: The time from which it is in force, and that until which it is; None if it does not say so readably.
    not_before: datetime | None = field(compare=False)
    not_after: datetime | None = field(compare=False)
    #: Where to ask whether the certificate is revoked (OCSP, RFC 6960), from its
    #: authority information access extension (RFC 5280, 4.2.2.1).
    ocsp_urls: tuple[str, ...] = field(repr=False, compare=False)
    #: Where its issuer's certificate revocation lists are (RFC 5280, 4.2.1.13).
    crl_urls: tuple[str, ...] = field(repr=False, compare=False)
    #: Where its issuer's certificate is (RFC 5280, 4.2.2.1).
    ca_issuers_urls: tuple[str, ...] = field(repr=False, compare=False)
    _issuer_raw: bytes = field(repr=False, compare=False)
    _subject_raw: bytes = field(repr=False, compare=False)
    _key_bits: bytes = field(repr=False, compare=False)  # the public key, as its BIT STRING holds it
    _serial_raw: bytes = field(repr=False, compare=False)
    _rsa: tuple[int, int] | None = field(repr=False, compare=False)  # modulus, exponent
    _ec: tuple[_ec.Curve, int, int] | None = field(repr=False, compare=False)  # curve, x, y
    _pq: tuple[_pq.Parameters, bytes] | None = field(repr=False, compare=False)  # an ML-DSA or SLH-DSA key
    _key_id: bytes | None = field(repr=False, compare=False)
    _pss_only: bool = field(repr=False, compare=False)  # an RSA key for RSA-PSS only (RFC 4055, 1.2)
    # The digests and shortest salt it names: ("", "", 0) if none, None if they are not supported.
    _pss: tuple[str, str, int] | None = field(repr=False, compare=False)

    @classmethod
    def from_der(cls, der: bytes) -> "CertificateInfo":
        try:
            cert = asn1.parse(der)
            der = cert.raw
            tbs = cert.child(0, asn1.SEQUENCE)
            fields = tbs.children()
            i = 1 if fields and fields[0].tag == 0xA0 else 0  # [0] version, absent in version 1
            serial = tbs.child(i, asn1.INTEGER)
            issuer = tbs.child(i + 2, asn1.SEQUENCE)
            validity = tbs.child(i + 3, asn1.SEQUENCE).children()
            subject = tbs.child(i + 4, asn1.SEQUENCE)
            spki = tbs.child(i + 5, asn1.SEQUENCE)
            rsa = ec = pq = pss = None
            key_algorithm = spki.child(0, asn1.SEQUENCE).child(0, asn1.OID).to_oid()
            if key_algorithm in (_RSA, _RSASSA_PSS):
                if key_algorithm == _RSASSA_PSS:  # a key for RSA-PSS only (RFC 4055, 1.2 and 3.1)
                    given = spki.child(0, asn1.SEQUENCE).children()
                    pss = _pss_parameters(given[1]) if len(given) > 1 else ("", "", 0)
                bits = spki.child(1, asn1.BIT_STRING).content
                if bits[:1] != b"\x00":
                    raise Asn1Error("bad public key")
                key = asn1.parse(bits[1:])
                rsa = (key.child(0, asn1.INTEGER).to_int(), key.child(1, asn1.INTEGER).to_int())
            elif key_algorithm == _ec.EC_PUBLIC_KEY:
                try:
                    ec = _ec.public_key(spki)
                except ValueError:
                    pass  # another curve, or a bad point: the certificate is still readable
            else:
                pq = _pq.public_key(spki)
            key_id = None
            ocsp: list[str] = []
            crls: list[str] = []
            issuers: list[str] = []
            for extra in fields[i + 6:]:
                if extra.tag != 0xA3:  # [3] extensions
                    continue
                for extension in extra.child(0, asn1.SEQUENCE).children():
                    kind = extension.child(0, asn1.OID).to_oid()
                    if kind == _SUBJECT_KEY_ID:
                        key_id = asn1.parse(extension.children()[-1].to_octets()).to_octets()
                    elif kind == _AUTHORITY_INFO_ACCESS:
                        for access in asn1.parse(extension.children()[-1].to_octets()).children():
                            method = access.child(0, asn1.OID).to_oid()
                            target = ocsp if method == _OCSP_METHOD else issuers if method == _CA_ISSUERS_METHOD else []
                            target.extend(_uris(access.child(1)))
                    elif kind == _CRL_DISTRIBUTION_POINTS:
                        crls.extend(_uris(asn1.parse(extension.children()[-1].to_octets())))
            subject_text, common = _name(subject)
            issuer_text, _ = _name(issuer)
            key_bits = spki.child(1, asn1.BIT_STRING).content[1:]
            return cls(der=der, subject=subject_text, issuer=issuer_text, common_name=common,
                       serial_number=serial.to_int(), not_before=certificate_time(validity[0]),
                       not_after=certificate_time(validity[1]), ocsp_urls=tuple(ocsp), crl_urls=tuple(crls),
                       ca_issuers_urls=tuple(issuers), _issuer_raw=issuer.raw, _subject_raw=subject.raw,
                       _key_bits=key_bits, _serial_raw=serial.raw, _rsa=rsa, _ec=ec, _pq=pq, _key_id=key_id,
                       _pss_only=key_algorithm == _RSASSA_PSS, _pss=pss)
        except (Asn1Error, IndexError) as e:
            raise ValueError(f"not an X.509 certificate: {e}") from None

    def _allows_pss(self, parameters: tuple[str, str, int]) -> bool:
        """Whether the key may be used for RSA-PSS with ``parameters``: a key for
        RSA-PSS only may name its digests and the shortest salt (RFC 4055, 3.3)."""
        if not self._pss_only or self._pss == ("", "", 0):
            return True
        return (self._pss is not None and self._pss[:2] == parameters[:2] and parameters[2] >= self._pss[2])

    def is_issued_by(self, issuer: "CertificateInfo") -> bool:
        """Whether ``issuer``'s subject is this certificate's issuer (by name only:
        the signature on this certificate is not checked)."""
        return issuer._subject_raw == self._issuer_raw

    def ocsp_request(self, issuer: "CertificateInfo", digest: str = "SHA-1") -> bytes:
        """An OCSP request (RFC 6960, 4.1.1) asking whether this certificate is
        revoked, for its ``issuer``'s responder at one of :attr:`ocsp_urls`. It
        has no nonce, so it is the same each time. ``digest`` identifies the
        certificate (CertID); SHA-1 is what every responder knows."""
        key = digest.upper().replace("_", "-")
        if not key.startswith("SHA-"):
            key = key.replace("SHA", "SHA-", 1)
        if key not in ("SHA-1", *_SIGNING_DIGESTS):
            raise ValueError(f"the digest is SHA-1, SHA-256, SHA-384 or SHA-512, not {digest!r}")
        if not self.is_issued_by(issuer):
            raise ValueError(f"{issuer.subject!r} did not issue this certificate (its issuer is {self.issuer!r})")
        cert_id = asn1.sequence(asn1.sequence(asn1.oid(_DIGESTS[key][1]), asn1.null()),
                                asn1.octets(_hash(key, self._issuer_raw)),
                                asn1.octets(_hash(key, issuer._key_bits)),
                                self._serial_raw)
        return asn1.sequence(asn1.sequence(asn1.sequence(asn1.sequence(cert_id))))


def certificate_time(node: Node) -> datetime | None:
    """A time as certificates have it (RFC 5280, 4.1.2.5): a UTCTime, whose years are from 1950 to 2049, or a
    GeneralizedTime."""
    if node.tag == 0x17:
        century = b"19" if node.content[:1] >= b"5" else b"20"
        node = asn1.parse(asn1.tlv(0x18, century + node.content))
    try:
        return _generalized_time(node)
    except Asn1Error:
        return None


def _uris(node: Node) -> list[str]:
    """The URIs (GeneralName uniformResourceIdentifier, [6]) anywhere in ``node``."""
    if node.tag == 0x86:
        return [node.content.decode("latin-1")]
    if node.tag & 0x20:
        return [uri for child in node.children() for uri in _uris(child)]
    return []


def _certificates(source: bytes | str | Sequence[bytes]) -> list[CertificateInfo]:
    if isinstance(source, (bytes, bytearray, str)):
        items = [source]
    else:
        items = list(source)
    out = []
    for item in items:
        blocks = asn1.pem_blocks(item) if isinstance(item, str) or b"-----BEGIN" in item else [("", bytes(item))]
        for label, der in blocks:
            if label in ("", "CERTIFICATE", "X509 CERTIFICATE"):
                out.append(CertificateInfo.from_der(der))
    if not out:
        raise ValueError("no certificate given")
    return out


# -- RSA ---------------------------------------------------------------------------


def _digest_info(digest: str, value: bytes, with_null: bool = True) -> bytes:
    algorithm = asn1.oid(_DIGESTS[digest][1]) + (asn1.null() if with_null else b"")
    return asn1.sequence(asn1.tlv(asn1.SEQUENCE, algorithm), asn1.octets(value))


def _pkcs1(digest_info: bytes, size: int) -> bytes:
    """EMSA-PKCS1-v1_5 (RFC 8017, 9.2): the encoded message to sign."""
    if size < len(digest_info) + 11:
        raise ValueError("the RSA key is too short for this digest")
    return b"\x00\x01" + b"\xff" * (size - len(digest_info) - 3) + b"\x00" + digest_info


class _RsaKey:
    """An RSA private key (RFC 8017, A.1.2)."""

    def __init__(self, der: bytes) -> None:
        try:
            node = asn1.parse(der)
            if node.child(1).tag == asn1.SEQUENCE:  # PKCS #8 PrivateKeyInfo (RFC 5208)
                if node.child(1).child(0, asn1.OID).to_oid() not in (_RSA, _RSASSA_PSS):
                    raise ValueError("the private key does not belong to the first certificate (not an RSA key)")
                node = asn1.parse(node.child(2).to_octets())
            n, e, d, p, q, dp, dq, qi = (node.child(i, asn1.INTEGER).to_int() for i in range(1, 9))
        except (Asn1Error, IndexError):
            raise ValueError("not an RSA private key (PKCS #1 or unencrypted PKCS #8)") from None
        if n.bit_length() > _MAX_RSA_BITS or p * q != n:
            raise ValueError("the RSA private key is not consistent")
        self.n, self.e, self.d, self.p, self.q, self.dp, self.dq, self.qi = n, e, d, p, q, dp, dq, qi
        self.size = (n.bit_length() + 7) // 8

    def _private(self, m: int) -> int:
        """m^d mod n, checked: a faulty computation must not leak the key."""
        # Blinding (r^e m)^d = r m^d hides the private exponent from timing.
        while True:
            r = secrets.randbelow(self.n - 2) + 2
            if math.gcd(r, self.n) == 1:
                break
        blinded = m * pow(r, self.e, self.n) % self.n
        s1 = pow(blinded, self.dp, self.p)
        s2 = pow(blinded, self.dq, self.q)
        s = (s2 + (self.qi * (s1 - s2) % self.p) * self.q) * pow(r, -1, self.n) % self.n
        if pow(s, self.e, self.n) != m:
            raise ValueError("an RSA computation failed a self-check")
        return s

    def sign(self, digest: str, message: bytes) -> bytes:
        m = int.from_bytes(_pkcs1(_digest_info(digest, _hash(digest, message)), self.size), "big")
        return self._private(m).to_bytes(self.size, "big")

    def sign_pss(self, digest: str, message: bytes) -> bytes:
        """RSASSA-PSS (RFC 8017, 8.1.1), with a random salt as long as the digest."""
        value = _hash(digest, message)
        em = _pss_encode(digest, value, secrets.token_bytes(len(value)), self.n.bit_length() - 1)
        return self._private(int.from_bytes(em, "big")).to_bytes(self.size, "big")

    def decrypt_raw(self, data: bytes) -> bytes | None:
        """The encoded message in ``data``; None if it is not of this key's size."""
        c = int.from_bytes(data, "big")
        if len(data) != self.size or c >= self.n:
            return None
        return self._private(c).to_bytes(self.size, "big")

    def decrypt(self, data: bytes) -> bytes | None:
        """RSAES-PKCS1-v1_5 decryption (RFC 8017, 7.2.2); None if ``data`` was not
        encrypted for this key."""
        em = self.decrypt_raw(data)
        if em is None:
            return None
        separator = em.find(b"\0", 2)
        if em[:2] != b"\0\2" or separator < 10:  # at least 8 bytes of padding
            return None
        return em[separator + 1:]


def _mgf1(digest: str, seed: bytes, length: int) -> bytes:
    """The mask generation function MGF1 (RFC 8017, B.2.1)."""
    out = b""
    counter = 0
    while len(out) < length:
        out += _hash(digest, seed + counter.to_bytes(4, "big"))
        counter += 1
    return out[:length]


def _xor(a: bytes, b: bytes) -> bytes:
    return bytes(x ^ y for x, y in zip(a, b))


def _pss_encode(digest: str, value: bytes, salt: bytes, bits: int) -> bytes:
    """EMSA-PSS (RFC 8017, 9.1.1) of a message whose digest is ``value``, in ``bits`` bits."""
    size = (bits + 7) // 8
    if size < len(value) + len(salt) + 2:
        raise ValueError("the RSA key is too short for this digest")
    h = _hash(digest, bytes(8) + value + salt)
    db = bytes(size - len(salt) - len(h) - 2) + b"\x01" + salt
    masked = bytearray(_xor(db, _mgf1(digest, h, len(db))))
    masked[0] &= 0xFF >> (8 * size - bits)
    return bytes(masked) + h + b"\xbc"


def _pss_algorithm(digest: str) -> bytes:
    """The AlgorithmIdentifier of RSASSA-PSS as this module signs (RFC 4055, 3.1)."""
    hashed = asn1.sequence(asn1.oid(_DIGESTS[digest][1]), asn1.null())
    return asn1.sequence(asn1.oid(_RSASSA_PSS), asn1.sequence(
        asn1.tlv(0xA0, hashed), asn1.tlv(0xA1, asn1.sequence(asn1.oid(_MGF1), hashed)),
        asn1.tlv(0xA2, asn1.integer(len(_hash(digest, b""))))))


def _pss_parameters(node: Node) -> tuple[str, str, int] | None:
    """RSASSA-PSS-params (RFC 4055, 3.1): the digest, that of MGF1 and the salt's
    length; None for others than this module can check."""
    digest: str | None = "SHA-1"
    mask: str | None = "SHA-1"
    salt, trailer = 20, 1
    try:
        if node.tag != asn1.SEQUENCE:
            return None
        for part in node.children():
            if part.tag == 0xA0:
                digest = _digest_by_oid(part.child(0, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
            elif part.tag == 0xA1:
                function = part.child(0, asn1.SEQUENCE)
                if function.child(0, asn1.OID).to_oid() != _MGF1:
                    return None
                mask = _digest_by_oid(function.child(1, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
            elif part.tag == 0xA2:
                salt = part.child(0, asn1.INTEGER).to_int()
            elif part.tag == 0xA3:
                trailer = part.child(0, asn1.INTEGER).to_int()
            else:
                return None
    except (Asn1Error, IndexError):
        return None
    if digest is None or mask is None or not 0 <= salt <= _MAX_RSA_BITS or trailer != 1:
        return None
    return digest, mask, salt


def _rsa_supported(key: tuple[int, int]) -> bool:
    """Whether an RSA key has a size this module works with. Files choose the keys they are
    checked with, and an exponent as long as a large modulus takes half a minute. In
    practice it is 65537."""
    n, e = key
    return (n > 0 and n.bit_length() <= _MAX_RSA_BITS
            and e >= 3 and e.bit_length() <= (256 if n.bit_length() <= 3072 else 64))


def _pss_verify(key: tuple[int, int], parameters: tuple[str, str, int], message: bytes, signature: bytes) -> bool:
    """RSASSA-PSS (RFC 8017, 8.1.2 and 9.1.2)."""
    digest, mask, salt_length = parameters
    n, e = key
    bits = n.bit_length() - 1
    size = (bits + 7) // 8
    value = _hash(digest, message)
    if (not _rsa_supported(key) or len(signature) != (n.bit_length() + 7) // 8
            or size < len(value) + salt_length + 2):
        return False
    s = int.from_bytes(signature, "big")
    if s >= n:
        return False
    m = pow(s, e, n)
    if m.bit_length() > bits:
        return False
    em = m.to_bytes(size, "big")
    split = size - len(value) - 1
    h = em[split:-1]
    db = bytearray(_xor(em[:split], _mgf1(mask, h, split)))
    db[0] &= 0xFF >> (8 * size - bits)
    zeros = split - salt_length - 1
    return (em[-1] == 0xBC and not any(db[:zeros]) and db[zeros] == 1
            and _hash(digest, bytes(8) + value + bytes(db[zeros + 1:])) == h)


def _rsa_verify(key: tuple[int, int], digest: str, message: bytes, signature: bytes) -> bool:
    n, e = key
    size = (n.bit_length() + 7) // 8
    if not _rsa_supported(key) or len(signature) != size:
        return False
    s = int.from_bytes(signature, "big")
    if s >= n:
        return False
    em = pow(s, e, n).to_bytes(size, "big")
    value = _hash(digest, message)
    try:
        return any(em == _pkcs1(_digest_info(digest, value, with_null), size) for with_null in (True, False))
    except ValueError:
        return False


def _private_key(source: bytes | str) -> bytes:
    if isinstance(source, str) or b"-----BEGIN" in source:
        for label, der in asn1.pem_blocks(source):
            if label in ("PRIVATE KEY", "RSA PRIVATE KEY", "EC PRIVATE KEY"):
                return der
            if label == "ENCRYPTED PRIVATE KEY":
                raise ValueError("the private key is encrypted: decrypt it first, for example with "
                                 "'openssl pkey -in key.pem -out plain.pem'")
        raise ValueError("no private key in the PEM text")
    return bytes(source)


# -- signing -------------------------------------------------------------------------


class Signer:
    """What makes a signature: the signer's certificate (first), the
    certificates of its issuers, and either the private key of the signer's
    certificate or a function that signs with it.

    ``key`` and ``certificates`` are PEM text or DER bytes; PEM text may hold
    several certificates. The key is an RSA key (PKCS #1 or unencrypted
    PKCS #8), an EC key on P-256, P-384 or P-521 (SEC 1 or unencrypted
    PKCS #8), or an ML-DSA or SLH-DSA key (unencrypted PKCS #8), and must
    belong to the first certificate. ``digest`` is ``"SHA-256"``,
    ``"SHA-384"`` or ``"SHA-512"``, and by default SHA-256, or what the
    standards name for an ML-DSA or SLH-DSA key, which can also have
    ``"SHAKE128"`` or ``"SHAKE256"``. ECDSA signatures use the deterministic
    nonces of RFC 6979, so signing the same bytes twice gives the same file.

    ML-DSA (FIPS 204) and SLH-DSA (FIPS 205) signatures are random too, and
    large: from 2,420 to 4,627 bytes, and from 7,856 to 49,856.

    An RSA key signs with PKCS #1 v1.5, or with RSA-PSS (RFC 8017, 8.1) if
    ``pss`` is true or the certificate says its key is for that only. RSA-PSS
    takes a random salt, so each signature is different.
    """

    def __init__(self, key: bytes | str, certificates: bytes | str | Sequence[bytes],
                 digest: str | None = None, *, pss: bool = False) -> None:
        self._setup(certificates, digest, pss)
        der = _private_key(key)
        cert = self.certificate
        if cert._rsa is not None:
            rsa = _RsaKey(der)
            if cert._rsa[0] != rsa.n:
                raise ValueError("the private key does not belong to the first certificate")
            self._sign: Callable[[bytes], bytes] = (
                lambda data: (rsa.sign_pss if self.pss else rsa.sign)(self.digest, data))
        elif cert._pq is not None:
            try:
                pq = _pq.PrivateKey(der)
            except ValueError as e:
                raise ValueError(f"the private key does not belong to the first certificate ({e})") from None
            if (pq.parameters, pq.public) != cert._pq:
                raise ValueError("the private key does not belong to the first certificate")
            self._sign = pq.sign
        else:
            assert cert._ec is not None
            try:
                ec = _ec.EcKey(der)
            except ValueError as e:
                raise ValueError(f"the private key does not belong to the first certificate ({e})") from None
            if ec.curve is not cert._ec[0] or ec.public() != cert._ec[1:]:
                raise ValueError("the private key does not belong to the first certificate")
            self._sign = lambda data: ec.sign(self.digest, data)

    @classmethod
    def external(cls, certificates: bytes | str | Sequence[bytes], sign: Callable[[bytes], bytes],
                 digest: str | None = None, *, pss: bool = False) -> "Signer":
        """A signer whose key is elsewhere, such as in a hardware token: ``sign``
        gets the bytes to sign and returns their signature with ``digest`` (it
        hashes them itself): RSA PKCS #1 v1.5 for an RSA certificate, or with
        ``pss`` RSA-PSS with MGF1 of the same digest and a salt as long as the
        digest; for an EC certificate ECDSA, either DER or r and s side by side (as PKCS #11 gives it);
        for an ML-DSA or SLH-DSA certificate a signature of the bytes themselves ("pure", without a context)."""
        signer = cls.__new__(cls)
        signer._setup(certificates, digest, pss)
        ec = signer.certificate._ec
        signer._sign = sign if ec is None else (lambda data: _ec.normalize_signature(ec[0], sign(data)))
        return signer

    def _setup(self, certificates: bytes | str | Sequence[bytes], digest: str | None, pss: bool) -> None:
        self.certificates = tuple(_certificates(certificates))
        self.certificate = self.certificates[0]
        pq = self.certificate._pq
        if digest is None:
            self.digest = _pq.default_digest(pq[0]) if pq is not None else "SHA-256"
        else:
            shake = digest.upper().replace("-", "").replace("_", "")
            self.digest = shake if pq is not None and shake in _SHAKE_SIZES else _digest_name(digest)
        if self.certificate._rsa is not None:
            self._size = (self.certificate._rsa[0].bit_length() + 7) // 8
        elif self.certificate._ec is not None:
            self._size = _ec.max_signature_size(self.certificate._ec[0])  # DER: the longest it can be
        elif pq is not None:
            _pq.check_digest(pq[0], self.digest)
            self._size = pq[0].signature_size
        else:
            raise ValueError("the certificate's key is not RSA, EC on P-256, P-384 or P-521, ML-DSA or SLH-DSA")
        if pss and self.certificate._rsa is None:
            raise ValueError("RSA-PSS needs an RSA key")
        #: Whether signatures are RSA-PSS.
        self.pss = pss or self.certificate._pss_only
        if self.pss:
            length = len(_hash(self.digest, b""))
            if not self.certificate._allows_pss((self.digest, self.digest, length)):
                raise ValueError(f"the certificate does not let its key sign with {self.digest}")
            if (self.certificate._rsa[0].bit_length() + 6) // 8 < 2 * length + 2:
                raise ValueError("the RSA key is too short for this digest")

    def _attributes(self, digest_value: bytes) -> bytes:
        """The signed attributes, as the SET that is signed (RFC 5652, 5.4)."""
        cert = self.certificate
        algorithm = b"" if self.digest == "SHA-256" else asn1.sequence(asn1.oid(_DIGESTS[self.digest][1]))
        issuer_serial = asn1.sequence(asn1.sequence(asn1.tlv(0xA4, cert._issuer_raw)), cert._serial_raw)
        ess_cert_id = asn1.sequence(algorithm, asn1.octets(_hash(self.digest, cert.der)), issuer_serial)
        return asn1.set_of(
            asn1.sequence(asn1.oid(_CONTENT_TYPE), asn1.set_of(asn1.oid(_DATA))),
            asn1.sequence(asn1.oid(_MESSAGE_DIGEST), asn1.set_of(asn1.octets(digest_value))),
            asn1.sequence(asn1.oid(_SIGNING_CERTIFICATE_V2),
                          asn1.set_of(asn1.sequence(asn1.sequence(ess_cert_id)))))

    def _cms(self, digest_value: bytes, signature: bytes | None = None,
             timestamp: "TimestampAuthority | None" = None) -> bytes:
        """The CMS SignedData of a detached signature; without ``signature``, signs
        the attributes (with one, only builds the message, to learn its size).
        With ``timestamp``, the authority stamps the signature value, and the
        token becomes an unsigned attribute (RFC 3161, appendix A)."""
        attributes = self._attributes(digest_value)
        cert = self.certificate
        if signature is None:
            signature = self._sign(attributes)
            if cert._ec is None and len(signature) != self._size:
                raise ValueError(f"the signature is {len(signature)} bytes, not the {self._size} of the key")
            if len(signature) > self._size:
                raise ValueError(f"the signature is {len(signature)} bytes, more than the {self._size} allowed")
        if self.pss:
            signature_algorithm = _pss_algorithm(self.digest)
        elif cert._rsa is not None:
            signature_algorithm = asn1.sequence(asn1.oid(_RSA), asn1.null())
        elif cert._pq is not None:
            signature_algorithm = asn1.sequence(asn1.oid(cert._pq[0].oid))
        else:
            signature_algorithm = asn1.sequence(asn1.oid(_ec.ECDSA_WITH[self.digest]))
        unsigned = b""
        if timestamp is not None:
            token = timestamp.stamp(signature)
            unsigned = asn1.tlv(0xA1, asn1.sequence(asn1.oid(_SIGNATURE_TIME_STAMP), asn1.set_of(token)))
        digest_algorithm = asn1.sequence(asn1.oid(_DIGESTS[self.digest][1]))
        signer_info = asn1.sequence(
            asn1.integer(1),
            asn1.sequence(cert._issuer_raw, cert._serial_raw),
            digest_algorithm,
            asn1.tlv(0xA0, asn1.parse(attributes).content),  # [0] IMPLICIT: the SET's content
            signature_algorithm,
            asn1.octets(signature),
            unsigned)
        signed_data = asn1.sequence(
            asn1.integer(1),
            asn1.set_of(digest_algorithm),
            asn1.sequence(asn1.oid(_DATA)),
            asn1.tlv(0xA0, asn1.sorted_content({c.der for c in self.certificates})),
            asn1.set_of(signer_info))
        return asn1.sequence(asn1.oid(_SIGNED_DATA), asn1.tlv(0xA0, signed_data))

    def _contents_size(self, timestamp: "TimestampAuthority | None" = None) -> int:
        """The largest size of the CMS message: it does not depend on the bytes
        signed (an ECDSA signature may be a few bytes shorter, and is padded).
        A time stamp adds its token and the attribute around it."""
        size = len(self._cms(bytes(len(_hash(self.digest, b""))), bytes(self._size)))
        return size + (timestamp.size + 64 if timestamp is not None else 0)


def pdf_date(time: datetime) -> str:
    """A date as PDF writes it (7.9.4): ``D:YYYYMMDDHHmmSS+HH'mm'``."""
    if time.tzinfo is None:
        time = time.replace(tzinfo=timezone.utc)
    offset = time.utcoffset() or timedelta(0)
    minutes = int(offset.total_seconds()) // 60
    sign = "-" if minutes < 0 else "+"
    minutes = abs(minutes)
    return f"D:{time:%Y%m%d%H%M%S}{sign}{minutes // 60:02d}'{minutes % 60:02d}'"


def parse_pdf_date(text: str) -> datetime | None:
    """A PDF date (7.9.4) as a datetime; None if it cannot be read. Missing
    parts take their defaults, and a missing time zone means UTC."""
    text = text[:32]  # a date has 23 characters at most, and what files give as one can have millions
    if text.startswith("D:"):
        text = text[2:]
    digits = ""
    for c in text:
        if not "0" <= c <= "9" or len(digits) == 14:
            break
        digits += c
    if len(digits) < 4 or len(digits) % 2:
        return None
    parts = [int(digits[0:4])] + [int(digits[i:i + 2]) for i in range(4, len(digits), 2)]
    year, month, day, hour, minute, second = parts + [1, 1, 0, 0, 0][len(parts) - 1:]
    rest = text[len(digits):]
    zone = timezone.utc
    if rest[:1] in ("+", "-"):
        numbers = [c for c in rest[1:] if "0" <= c <= "9"]
        if len(numbers) >= 2:
            zone_hours = int("".join(numbers[0:2]))
            zone_minutes = int("".join(numbers[2:4])) if len(numbers) >= 4 else 0
            if zone_minutes > 59 or zone_hours * 60 + zone_minutes > 14 * 60:
                return None  # no time zone is further from UTC than 14 hours
            delta = timedelta(hours=zone_hours, minutes=zone_minutes)
            zone = timezone(-delta if rest[0] == "-" else delta)
    try:
        return datetime(year, month, day, hour, minute, second, tzinfo=zone)
    except ValueError:
        return None


# -- reading and verifying -----------------------------------------------------------


class Certification(enum.IntEnum):
    """What a certification signature lets others change in the document
    (the DocMDP transform, 12.8.2.2, Table 254)."""

    #: Nothing; validation data and document time stamps can still be added.
    NO_CHANGES = 1
    #: Forms can be filled in, and the document signed.
    FORM_FILLING = 2
    #: That, and annotations added, changed and deleted.
    ANNOTATIONS = 3


@dataclass(frozen=True)
class FieldLock:
    """The form fields that a signature locks: those whose values must stay as they were signed
    (the FieldMDP transform, 12.8.2.4, and signature field locks, 12.7.4.5). Make one with
    :meth:`all`, :meth:`only` or :meth:`all_but`. A name stands for the fields below it too:
    ``address`` for ``address.city``."""

    #: ``"All"``, ``"Include"`` (only those of ``fields``) or ``"Exclude"`` (all but those).
    action: str
    fields: tuple[str, ...] = ()

    @staticmethod
    def all() -> "FieldLock":
        """Locks every field."""
        return FieldLock("All")

    @staticmethod
    def only(fields: Iterable[str]) -> "FieldLock":
        """Locks the fields with these full names."""
        return FieldLock("Include", _field_names(fields))

    @staticmethod
    def all_but(fields: Iterable[str]) -> "FieldLock":
        """Locks every field but those with these full names."""
        return FieldLock("Exclude", _field_names(fields))

    def covers(self, name: str) -> bool:
        """Whether the field with the full name ``name`` is locked."""
        if self.action == "All":
            return True
        named = name in self._names
        at = name.find(".")
        while not named and at >= 0:
            named = name[:at] in self._names
            at = name.find(".", at + 1)
        return named == (self.action == "Include")

    @cached_property
    def _names(self) -> frozenset[str]:
        return frozenset(self.fields)

    def _dictionary(self, kind: str) -> PdfDictionary:
        d = PdfDictionary({"Type": PdfName(kind), "Action": PdfName(self.action)})
        if self.action != "All":
            d["Fields"] = PdfArray([PdfString.text(name) for name in self.fields])
        return d


def _field_names(fields: Iterable[str]) -> tuple[str, ...]:
    if isinstance(fields, str):
        raise TypeError("give a list of names")
    names = tuple(fields)
    if not names or any(not isinstance(name, str) or not name for name in names):
        raise ValueError("a lock needs the names of fields")
    return names


def read_lock(reader: "PdfReader", d: PdfObject) -> FieldLock | None:
    """The lock that a dictionary with an Action and Fields describes, if it does.
    An action that means nothing is taken as the strictest."""
    if not isinstance(d, PdfDictionary):
        return None
    action = reader.resolve(d.get("Action"))
    if not isinstance(action, PdfName) or action.value not in ("Include", "Exclude"):
        return FieldLock("All")
    fields = reader.resolve(d.get("Fields"))
    names = []
    for item in islice(fields, _MAX_LOCKED) if isinstance(fields, PdfArray) else ():
        name = reader.resolve(item)
        if isinstance(name, PdfString):
            names.append(name.to_text())
    if isinstance(fields, PdfArray) and len(fields) > _MAX_LOCKED and action.value == "Include":
        return FieldLock("All")  # more than are read
    return FieldLock(action.value, tuple(names))


def _transform(reader: "PdfReader", signature: PdfDictionary, method: str) -> PdfObject | None:
    """The parameters of a transform of a signature (12.8.1, Table 253), or None if it does not have it."""
    references = reader.resolve(signature.get("Reference"))
    for item in islice(references, _MAX_REFERENCES) if isinstance(references, PdfArray) else ():
        reference = reader.resolve(item)
        if isinstance(reference, PdfDictionary) and reader.resolve(reference.get("TransformMethod")) == PdfName(method):
            return reader.resolve(reference.get("TransformParams"))
    return None


def _optional_revocation(reader: "PdfReader", signature: SignatureInfo) -> tuple[list[bytes], list[bytes]]:
    """The OCSP responses and revocation lists that a signature itself has, in a signed attribute (12.8.3.3.2)."""
    from .forms import _field_nodes

    found: tuple[list[bytes], list[bytes]] = [], []
    for node in _field_nodes(reader):
        value = node.inherited.get("V")
        if node.name != signature.name or not isinstance(value, PdfDictionary):
            continue
        contents = reader.resolve(value.get("Contents"))
        try:
            attributes = _SignedData(contents.value).attributes if isinstance(contents, PdfString) else None
            for attribute in attributes.children() if attributes is not None else ():
                if attribute.child(0, asn1.OID).to_oid() == _REVOCATION_INFO:
                    for part in attribute.child(1, asn1.SET).child(0, asn1.SEQUENCE).children():
                        if part.tag in (0xA0, 0xA1):
                            items = [item.raw for item in part.child(0, asn1.SEQUENCE).children()]
                            found[1 if part.tag == 0xA0 else 0].extend(items)
        except (Asn1Error, IndexError):
            pass
        break
    return found


def signature_lock(reader: "PdfReader", signature: PdfDictionary) -> FieldLock | None:
    """The fields that a signature locks (the FieldMDP transform, 12.8.2.4)."""
    parameters = _transform(reader, signature, "FieldMDP")
    return None if parameters is None else read_lock(reader, parameters) or FieldLock("All")


@dataclass(frozen=True)
class SignatureInfo:
    """A signature of a document, and what checking it found.

    ``valid`` means the signed bytes are unchanged (``intact``) and the
    signature was made with the key of ``signer_certificate``; it says nothing
    about whether that certificate deserves trust. ``covers_document`` is
    False when the file was changed after signing, by an incremental update:
    the signature then covers an earlier version, ``signed_length`` bytes long.
    """

    name: str
    signer: str
    signing_time: datetime | None
    reason: str | None
    location: str | None
    contact_info: str | None
    sub_filter: str
    byte_range: tuple[int, ...]
    signed_length: int
    covers_document: bool
    intact: bool
    valid: bool
    problem: str | None
    certificates: tuple[CertificateInfo, ...] = field(repr=False)
    signer_certificate: CertificateInfo | None = field(repr=False)
    #: The time stamp of the signature (PAdES B-T), or, for a document time stamp
    #: (``sub_filter`` ``ETSI.RFC3161``), the time stamp itself; None if there is none.
    timestamp: "TimestampInfo | None" = None
    #: What the signature lets others change, if it is the document's certification signature.
    certification: Certification | None = None
    #: What hashed the signed bytes: ``"SHA-256"``, ``"SHA-1"`` (not safe any more)...; None if it is not
    #: supported or the signature cannot be read.
    digest: str | None = None
    #: The fields that the signature locks; None if it locks none.
    lock: FieldLock | None = None


@dataclass(frozen=True)
class TimestampInfo:
    """An RFC 3161 time stamp token, and what checking it found.

    ``intact`` means the token is for the data it stamps (its message imprint
    matches); ``valid`` that it is intact and signed with the key of
    ``certificate``, the time stamp authority's. As for signatures, whether
    that authority deserves trust is for :meth:`~pdflib.PdfReader.check_trust`.
    """

    time: datetime | None
    #: The common name of the authority's certificate (or its subject), "" if unknown.
    authority: str
    policy: str
    serial_number: int
    digest: str | None
    intact: bool
    valid: bool
    problem: str | None
    certificates: tuple[CertificateInfo, ...] = field(repr=False)
    certificate: CertificateInfo | None = field(repr=False)


def _generalized_time(node: Node) -> datetime:
    """A GeneralizedTime in UTC, as RFC 3161 writes it: YYYYMMDDHHMMSS[.f...]Z."""
    import re

    match = re.fullmatch(rb"(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?:[.,](\d{1,9}))?Z", node.content)
    if node.tag != 0x18 or match is None:
        raise Asn1Error("bad time")
    parts = [int(g) for g in match.groups()[:6]]
    micro = int((match.group(7) or b"0").ljust(6, b"0")[:6])
    try:
        return datetime(*parts, micro, tzinfo=timezone.utc)
    except ValueError:
        raise Asn1Error("bad time") from None


class _Token:
    """A time stamp token (a CMS SignedData of a TSTInfo, RFC 3161, 2.4.2), read."""

    def __init__(self, token: bytes) -> None:
        self.info = TimestampInfo(None, "", "", 0, None, False, False, None, (), None)  # but for the check
        self._hashed = b""
        self._signed_data: _SignedData | None = None
        try:
            sd = _SignedData(token)
            if sd.content_type != _TST_INFO or sd.content is None:
                raise Asn1Error("not a time stamp token")
            info = asn1.parse(sd.content)
            policy = info.child(1, asn1.OID).to_oid()
            imprint = info.child(2, asn1.SEQUENCE)
            digest = _digest_by_oid(imprint.child(0, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
            self._hashed = imprint.child(1, asn1.OCTET_STRING).content
            serial = info.child(3, asn1.INTEGER).to_int()
            time = _generalized_time(info.child(4))
        except Asn1Error as e:
            self.info = replace(self.info, problem=f"the time stamp token cannot be read: {e}")
            return
        cert = sd.cert
        self.info = replace(self.info, time=time, policy=policy, serial_number=serial, digest=digest,
                            certificates=sd.certificates, certificate=cert,
                            authority=(cert.common_name or cert.subject) if cert else "")
        self._signed_data = sd

    def check(self, *data: "bytes | memoryview") -> TimestampInfo:
        """What the token is worth as a time stamp of ``data``, given in parts."""
        info, sd = self.info, self._signed_data
        if sd is None:
            return info
        if info.digest is None:
            return replace(info, problem="the time stamp's digest algorithm is not supported")
        if _hash(info.digest, *data) != self._hashed:
            return replace(info, problem="the time stamp is for other data")
        assert sd.content is not None
        _, valid, problem = sd.verify(sd.content)
        if not valid:
            return replace(info, intact=True, problem=f"the time stamp token is not valid: {problem}")
        return replace(info, intact=True, valid=True)


class TimestampAuthority:
    """A time stamp authority (RFC 3161), reached by ``send``: a function that
    takes a time stamp request (DER, ``application/timestamp-query``), sends it
    to the authority (usually an HTTP POST) and returns its answer (DER,
    ``application/timestamp-reply``). This library never opens a connection
    itself.

    ``digest`` hashes what is stamped. ``size`` is the room, in bytes, kept in
    the file for the token: tokens that carry a long certificate chain may need
    more. ``policy``, a dotted object identifier, asks for that policy.
    Requests carry no nonce, so they are the same for the same data: the
    answer is matched to its request by the hash, and checked (its status, its
    hash and its signature) before it is used.
    """

    def __init__(self, send: Callable[[bytes], bytes], digest: str = "SHA-256", *, size: int = 8192,
                 policy: str | None = None) -> None:
        if not callable(send):
            raise TypeError("send must be a function")
        if size < 256:
            raise ValueError("size is the room for the token, in bytes: at least 256")
        self.send = send
        self.digest = _digest_name(digest)
        self.size = size
        self.policy = policy
        if policy is not None:
            asn1.oid(policy)  # checks it

    def request(self, data: bytes) -> bytes:
        """The time stamp request (TimeStampReq, RFC 3161, 2.4.1) for ``data``."""
        imprint = asn1.sequence(asn1.sequence(asn1.oid(_DIGESTS[self.digest][1])),
                                asn1.octets(_hash(self.digest, data)))
        policy = asn1.oid(self.policy) if self.policy is not None else b""
        return asn1.sequence(asn1.integer(1), imprint, policy, b"\x01\x01\xff")  # certReq TRUE

    def stamp(self, data: bytes) -> bytes:
        """The time stamp token (a CMS ContentInfo) of ``data``, from the authority."""
        answer = self.send(self.request(data))
        try:
            response = asn1.parse(bytes(answer))
            status = response.child(0, asn1.SEQUENCE)
            code = status.child(0, asn1.INTEGER).to_int()
            if code not in (0, 1):  # granted, granted with modifications
                texts = []
                if len(status.children()) > 1 and status.child(1).tag == asn1.SEQUENCE:
                    texts = [_text(t) for t in status.child(1).children()]
                raise ValueError(f"the time stamp authority refused the request (status {code}"
                                 + (f": {'; '.join(texts)}" if texts else "") + ")")
            token = response.child(1, asn1.SEQUENCE).raw
        except (Asn1Error, IndexError):
            raise ValueError("the time stamp authority's answer cannot be read") from None
        checked = _Token(token).check(data)
        if not checked.valid:
            raise ValueError(f"the time stamp authority's answer cannot be used: {checked.problem}")
        return token


def _optional_text(d: PdfDictionary, key: str, reader: "PdfReader") -> str | None:
    value = reader.resolve(d.get(key))
    return value.to_text() if isinstance(value, PdfString) else None


def read_signatures(reader: "PdfReader") -> list[SignatureInfo]:
    from .forms import _field_nodes

    checker = _Checker(reader)
    out = []
    for node in _field_nodes(reader):
        if node.inherited.get("FT") != PdfName("Sig"):
            continue
        value = node.inherited.get("V")
        if not isinstance(value, PdfDictionary):
            continue  # an empty signature field
        out.append(checker.check(node.name, value))
    return out


def read_certification(reader: "PdfReader") -> tuple[Certification, PdfDictionary] | None:
    """The document's certification signature, the one its catalog's Perms name
    (12.8.4), and what it lets others change. A value that means nothing is
    taken as the strictest."""
    perms = reader.resolve(reader.catalog.get("Perms"))
    signature = reader.resolve(perms.get("DocMDP")) if isinstance(perms, PdfDictionary) else None
    if not isinstance(signature, PdfDictionary):
        return None
    parameters = _transform(reader, signature, "DocMDP")
    if parameters is None:
        return None
    p = reader.resolve(parameters.get("P")) if isinstance(parameters, PdfDictionary) else NULL
    if p is NULL:
        return Certification.FORM_FILLING, signature  # the default
    if isinstance(p, PdfInteger) and p.value in (2, 3):
        return Certification(p.value), signature
    return Certification.NO_CHANGES, signature


def read_locks(reader: "PdfReader") -> list[FieldLock]:
    """The locks of the document's signatures."""
    from .forms import _field_nodes

    checker = _Checker(reader)
    signed = [node.inherited.get("V") for node in _field_nodes(reader) if node.inherited.get("FT") == PdfName("Sig")]
    locks = {id(d): checker.lock(d) for d in signed if isinstance(d, PdfDictionary)}
    return [lock for lock in locks.values() if lock is not None]


class _Message:
    """The Contents of a signature, read once however many signatures have them."""

    def __init__(self, source: PdfString, certification: Certification | None) -> None:
        self.source = source  # kept, so that no other object gets its id
        self.contents = source.value
        self.certification = certification  # if they are the certification signature's
        self.token: _Token | None = None  # if they were read as one
        self.signed_data: _SignedData | None = None  # if they were read, and could be
        self.problem: str | None = None  # if they could not

    def read(self) -> None:
        if self.signed_data is None and self.problem is None:
            try:
                self.signed_data = _SignedData(self.contents)
            except Asn1Error as e:
                self.problem = f"the signature cannot be read: {e}"


@dataclass(frozen=True)
class _Outcome:
    """What checking a signature found."""

    problem: str | None
    intact: bool = False
    valid: bool = False
    signed_length: int = 0
    covers: bool = False
    signer: str = ""
    certificates: tuple[CertificateInfo, ...] = ()
    cert: CertificateInfo | None = None
    timestamp: TimestampInfo | None = None
    time: datetime | None = None  # a document time stamp's
    digest: str | None = None


def _key_work(cert: CertificateInfo | None) -> int:
    """About how many microseconds a check with the key of ``cert`` takes in Python."""
    if cert is None:
        return 0
    if cert._ec is not None:
        return cert._ec[0].n.bit_length() ** 3 // 5000
    if cert._rsa is not None and _rsa_supported(cert._rsa):
        return cert._rsa[0].bit_length() ** 2 * cert._rsa[1].bit_length() // 400_000
    return _pq.work(cert._pq[0]) if cert._pq is not None else 0


class _Checker:
    """Checks the signatures of a document. Many fields can have one signature, or many
    signatures one Contents: each is checked once, and the work they take together has a limit."""

    def __init__(self, reader: "PdfReader") -> None:
        self._reader = reader
        self._data = reader.data
        self._length = len(self._data.rstrip(b"\r\n\t \x00\x0c"))  # without the blanks at the end
        certified = read_certification(reader)
        value = reader.resolve(certified[1].get("Contents")) if certified is not None else None
        self._certified = (certified[0], value.value) if certified and isinstance(value, PdfString) else None
        self._messages: dict[int, _Message] = {}  # by the id of their Contents
        self._outcomes: dict[tuple[_Message | None, tuple[int, ...], str], _Outcome] = {}
        self._locks: dict[int, tuple[PdfDictionary, FieldLock | None]] = {}  # by the id of the signature
        self._work = 0

    def _message(self, contents: PdfObject) -> _Message | None:
        if not isinstance(contents, PdfString):
            return None
        message = self._messages.get(id(contents))
        if message is None:
            certified = self._certified is not None and self._certified[1] == contents.value
            message = _Message(contents, self._certified[0] if self._certified and certified else None)
            self._messages[id(contents)] = message
        return message

    def lock(self, d: PdfDictionary) -> FieldLock | None:
        """The fields that the signature ``d`` locks."""
        found = self._locks.get(id(d))
        if found is None:
            found = self._locks[id(d)] = d, signature_lock(self._reader, d)
        return found[1]

    def check(self, name: str, d: PdfDictionary) -> SignatureInfo:
        reader = self._reader
        sub_filter = reader.resolve(d.get("SubFilter"))
        sub = name_text(sub_filter.value) if isinstance(sub_filter, PdfName) else ""
        time_text = _optional_text(d, "M", reader)
        byte_range = reader.resolve(d.get("ByteRange"))
        numbers = [reader.resolve(v) for v in byte_range[:_MAX_RANGES]] if isinstance(byte_range, PdfArray) else []
        ranges = tuple(v.value for v in numbers if isinstance(v, PdfInteger))
        message = self._message(reader.resolve(d.get("Contents")))
        if len(ranges) != 4 or len(numbers) != 4 or ranges[0] != 0 or min(ranges) < 0:
            found = _Outcome("the byte range is not two parts that start at the beginning of the file")
        else:
            known = self._outcomes.get((message, ranges, sub))
            if known is not None:
                found = known
            elif self._work > _MAX_CHECK_WORK:
                found = _Outcome("not checked: the signatures of this document take too long to check")
            else:
                found = self._outcomes[message, ranges, sub] = self._outcome(message, ranges, sub)
        return SignatureInfo(name=name, signer=found.signer,
                             signing_time=found.time or (parse_pdf_date(time_text) if time_text else None),
                             reason=_optional_text(d, "Reason", reader), location=_optional_text(d, "Location", reader),
                             contact_info=_optional_text(d, "ContactInfo", reader), sub_filter=sub, byte_range=ranges,
                             signed_length=found.signed_length, covers_document=found.covers, intact=found.intact,
                             valid=found.valid, problem=found.problem, certificates=found.certificates,
                             signer_certificate=found.cert, timestamp=found.timestamp,
                             certification=message.certification if message else None, digest=found.digest,
                             lock=self.lock(d))

    def _outcome(self, message: _Message | None, ranges: tuple[int, ...], sub: str) -> _Outcome:
        _, first, second, length = ranges
        end = second + length
        if not first < second <= end <= len(self._data):
            return _Outcome("the byte range is outside the file")
        self._work += 100 + (second - first) // 200 + (first + length) // 2000
        if message is None or second - first != 2 * len(message.contents) + 2 or not self._holds(message, first, second):
            return _Outcome("the bytes left out of the byte range are not the signature's Contents")
        found = _Outcome(None, signed_length=end, covers=end >= self._length)
        view = memoryview(self._data)
        signed = view[:first], view[second:end]
        if sub == "ETSI.RFC3161":  # a document time stamp (ISO 32000-2, 12.8.5)
            if message.token is None:
                message.token = _Token(message.contents)
            stamp = message.token.check(*signed)
            self._work += _key_work(stamp.certificate)
            return replace(found, problem=stamp.problem, intact=stamp.intact, valid=stamp.valid, signer=stamp.authority,
                           certificates=stamp.certificates, cert=stamp.certificate, timestamp=stamp, time=stamp.time,
                           digest=stamp.digest)
        if sub not in ("adbe.pkcs7.detached", "ETSI.CAdES.detached"):
            return replace(found, problem=f"signatures of the kind {sub or '(none)'} are not supported")
        message.read()
        sd = message.signed_data
        if sd is None:
            return replace(found, problem=message.problem)
        self._work += _key_work(sd.cert)
        if sd.timestamp_token is not None and sd.timestamp is None:
            sd.timestamp = _Token(sd.timestamp_token).check(sd.signature)
            self._work += _key_work(sd.timestamp.certificate)
        intact, valid, problem = sd.verify(*signed)
        return replace(found, problem=problem, intact=intact, valid=valid, signer=sd.cert.common_name if sd.cert else "",
                       certificates=sd.certificates, cert=sd.cert, timestamp=sd.timestamp, digest=sd.digest)

    def _holds(self, message: _Message, first: int, second: int) -> bool:
        """Whether the message is what the file has from ``first`` to ``second``, as a string of hexadecimal digits."""
        hole = self._data[first:second]
        digits = hole[1:-1]
        return (hole[:1] == b"<" and hole[-1:] == b">" and not digits.translate(None, b"0123456789abcdefABCDEF")
                and bytes.fromhex(digits.decode("ascii")) == message.contents)


class _SignedData:
    """A CMS SignedData message (RFC 5652, 5) and its first signer, read."""

    def __init__(self, der: bytes) -> None:
        cms = asn1.parse(der)
        if cms.tag != asn1.SEQUENCE or cms.child(0, asn1.OID).to_oid() != _SIGNED_DATA:
            raise Asn1Error("not CMS signed data")
        signed_data = cms.child(1, 0xA0).child(0, asn1.SEQUENCE)
        parts = signed_data.children()
        content_info = signed_data.child(2)
        self.content_type = content_info.child(0, asn1.OID).to_oid()
        self.content: bytes | None = None  # the encapsulated content, if there is one
        if len(content_info.children()) > 1:
            self.content = content_info.child(1, 0xA0).child(0, asn1.OCTET_STRING).content
        certificates = []
        for part in parts[3:]:
            if part.tag == 0xA0:  # [0] certificates
                for item in part.children():
                    if item.tag == asn1.SEQUENCE:
                        try:
                            certificates.append(CertificateInfo.from_der(item.raw))
                        except ValueError:
                            pass  # another kind of certificate, or a damaged one
        self.certificates = tuple(certificates)
        infos = parts[-1]
        if infos.tag != asn1.SET or not infos.children():
            raise Asn1Error("no signer")
        info = infos.child(0, asn1.SEQUENCE)
        sid = info.child(1)
        if info.child(2).tag != asn1.SEQUENCE:
            raise Asn1Error("bad digest algorithm")
        issuer = serial = key_id = None
        if sid.tag == asn1.SEQUENCE:  # issuerAndSerialNumber
            issuer, serial = sid.child(0).raw, sid.child(1, asn1.INTEGER).to_int()
        elif sid.tag == 0x80:  # [0] subjectKeyIdentifier
            key_id = sid.content
        self.cert = next((c for c in certificates if (c._issuer_raw == issuer and c.serial_number == serial
                                                      if issuer is not None else
                                                      key_id is not None and c._key_id == key_id)), None)
        self.digest = _digest_by_oid(info.child(2).child(0, asn1.OID).to_oid())
        i = 3
        self.attributes = None
        if info.child(i).tag == 0xA0:
            self.attributes = info.child(i)
            i += 1
        self.algorithm = info.child(i).child(0, asn1.OID).to_oid()
        if self.algorithm in _pq.SETS and self.attributes is None:
            self.digest = None  # the message itself is signed, and this says nothing (RFC 9882, 3.3)
        given = info.child(i).children()
        self.pss = _pss_parameters(given[1]) if self.algorithm == _RSASSA_PSS and len(given) > 1 else None
        self.signature = info.child(i + 1).to_octets()
        self.timestamp_token: bytes | None = None
        self.timestamp: TimestampInfo | None = None  # once it is checked
        for extra in info.children()[i + 2:]:
            if extra.tag == 0xA1:  # [1] unsigned attributes
                for attribute in extra.children():
                    if attribute.child(0, asn1.OID).to_oid() == _SIGNATURE_TIME_STAMP:
                        self.timestamp_token = attribute.child(1, asn1.SET).child(0).raw

    def _names_certificate(self, cert: CertificateInfo) -> bool:
        """False if the signed attributes name another signing certificate than
        ``cert`` (RFC 5035, 5.4). They are signed, and the certificates are not."""
        hashes: dict[str, bytes] = {}
        try:
            for attribute in self.attributes.children() if self.attributes is not None else ():
                kind = attribute.child(0, asn1.OID).to_oid()
                if kind not in (_SIGNING_CERTIFICATE, _SIGNING_CERTIFICATE_V2):
                    continue
                named = attribute.child(1, asn1.SET).child(0).child(0).child(0)  # the first ESSCertID
                digest: str | None = "SHA-1" if kind == _SIGNING_CERTIFICATE else "SHA-256"
                at = 0
                if named.child(0).tag == asn1.SEQUENCE:
                    digest = _digest_by_oid(named.child(0).child(0, asn1.OID).to_oid())
                    at = 1
                if digest is not None:
                    if digest not in hashes:
                        hashes[digest] = _hash(digest, cert.der)
                    if named.child(at).to_octets() != hashes[digest]:
                        return False
        except Asn1Error:
            pass  # not readable: it names none
        return True

    def verify(self, *content: "bytes | memoryview") -> tuple[bool, bool, str | None]:
        """Whether ``content``, given in parts, is what was signed (intact), whether the signature
        matches the signer's certificate (valid), and the problem if not valid."""
        cert, digest, algorithm, attributes = self.cert, self.digest, self.algorithm, self.attributes
        pq = _pq.SETS.get(algorithm)
        if digest is None and (pq is None or attributes is not None):
            return False, False, "the digest algorithm is not supported"
        ecdsa_digest = next((name for name, oid in _ec.ECDSA_WITH.items() if oid == algorithm), None)
        if algorithm == _ec.EC_PUBLIC_KEY:
            ecdsa_digest = digest
        if algorithm == _RSASSA_PSS:
            if self.pss is None or self.pss[0] != digest:  # the same digest (RFC 4056, 3)
                return False, False, "the RSA-PSS parameters are not supported"
        elif pq is None and ecdsa_digest is None and algorithm != _RSA and algorithm != _DIGESTS[digest][2]:
            return False, False, f"the signature algorithm {algorithm} is not supported"
        intact: bool | None
        if attributes is not None:
            actual = _hash(digest, *content)
            found = None
            try:
                for attribute in attributes.children():
                    if attribute.child(0, asn1.OID).to_oid() == _MESSAGE_DIGEST:
                        found = attribute.child(1, asn1.SET).child(0).to_octets()
            except (Asn1Error, IndexError):
                pass
            intact = found == actual
            message = b"\x31" + attributes.raw[1:]  # the attributes are signed as a SET (RFC 5652, 5.4)
        else:
            intact = None  # only the signature itself can tell
            message = b"".join(content)
        if cert is None:
            return bool(intact), False, "the signer's certificate is not in the signature"
        if not self._names_certificate(cert):
            return bool(intact), False, "the signature names another certificate as its signer's"
        if ecdsa_digest is not None:
            if cert._ec is None:
                return bool(intact), False, "the signer's key is not an EC key on P-256, P-384 or P-521"
            curve, x, y = cert._ec
            verified = _ec.verify(curve, (x, y), ecdsa_digest, message, self.signature)
        elif pq is not None:
            if cert._pq is None or cert._pq[0] is not pq:
                return bool(intact), False, f"the signer's key is not an {pq.name} key"
            verified = _pq.verify(cert._pq, message, self.signature)
        elif cert._rsa is None:
            return bool(intact), False, "the signer's key is not an RSA key"
        elif not _rsa_supported(cert._rsa):
            return bool(intact), False, "the size of the signer's RSA key is not supported"
        elif self.pss is not None:
            verified = cert._allows_pss(self.pss) and _pss_verify(cert._rsa, self.pss, message, self.signature)
        elif cert._pss_only:
            verified = False
        else:
            verified = _rsa_verify(cert._rsa, digest, message, self.signature)
        if intact is None:
            intact = verified
        if not intact:
            return False, False, "the document was changed after it was signed"
        if not verified:
            return True, False, "the signature does not match the signer's certificate"
        return True, True, None


# -- writing ---------------------------------------------------------------------------


_PLACEHOLDER = 9_999_999_999  # wide enough for any offset in a file pdflib can write


def signature_dictionary(signer: Signer, time: datetime, reason: str | None, location: str | None,
                         contact_info: str | None, timestamp: "TimestampAuthority | None" = None,
                         certify: Certification | None = None, lock: FieldLock | None = None,
                         catalog: PdfReference | None = None) -> PdfDictionary:
    """The signature dictionary (12.8.1, Table 252), with room for the byte range
    and the signature, which are filled in when the file is written."""
    d = PdfDictionary({
        "Type": PdfName("Sig"), "Filter": PdfName("Adobe.PPKLite"), "SubFilter": PdfName("ETSI.CAdES.detached"),
        "ByteRange": PdfArray([PdfInteger(0), *[PdfInteger(_PLACEHOLDER)] * 3]),
        "Contents": PdfString(bytes(signer._contents_size(timestamp)), hex=True),
        "M": PdfString(pdf_date(time).encode("ascii")),
    })
    if signer.certificate.common_name:
        d["Name"] = PdfString.text(signer.certificate.common_name)
    for key, value in (("Reason", reason), ("Location", location), ("ContactInfo", contact_info)):
        if value is not None:
            d[key] = PdfString.text(value)
    references = []
    if certify is not None:  # the DocMDP transform (12.8.2.2)
        references.append(PdfDictionary({
            "Type": PdfName("SigRef"), "TransformMethod": PdfName("DocMDP"),
            "TransformParams": PdfDictionary({"Type": PdfName("TransformParams"), "P": PdfInteger(int(certify)),
                                              "V": PdfName("1.2")})}))
    if lock is not None and catalog is not None:  # the FieldMDP transform (12.8.2.4), of the whole document
        parameters = lock._dictionary("TransformParams")
        parameters["V"] = PdfName("1.2")
        references.append(PdfDictionary({
            "Type": PdfName("SigRef"), "TransformMethod": PdfName("FieldMDP"), "TransformParams": parameters,
            "Data": catalog}))
    if references:
        d["Reference"] = PdfArray(references)
    return d


def timestamp_dictionary(timestamp: "TimestampAuthority") -> PdfDictionary:
    """The dictionary of a document time stamp (ISO 32000-2, 12.8.5), with room
    for the byte range and the token, which are filled in when the file is written."""
    return PdfDictionary({
        "Type": PdfName("DocTimeStamp"), "Filter": PdfName("Adobe.PPKLite"), "SubFilter": PdfName("ETSI.RFC3161"),
        "ByteRange": PdfArray([PdfInteger(0), *[PdfInteger(_PLACEHOLDER)] * 3]),
        "Contents": PdfString(bytes(timestamp.size), hex=True),
    })


def _byte_range(out: bytearray, offset: int) -> tuple[int, int, bytes]:
    """Fills in the byte range of the signature dictionary written at ``offset``:
    the start and end of the Contents string, and the bytes outside it."""
    marker = out.index(b"/ByteRange [", offset) + len(b"/ByteRange ")
    close = out.index(b"]", marker) + 1
    hole_start = out.index(b"/Contents <", offset) + len(b"/Contents ")
    hole_end = out.index(b">", hole_start) + 1
    ranges = b"[0 %d %d %d" % (hole_start, hole_end, len(out) - hole_end)
    out[marker:close] = ranges + b" " * (close - marker - len(ranges) - 1) + b"]"
    return hole_start, hole_end, bytes(out[:hole_start]) + bytes(out[hole_end:])


def _fill(out: bytearray, hole_start: int, hole_end: int, der: bytes, what: str) -> None:
    value = der.hex().upper().encode("ascii")
    room = hole_end - hole_start - 2
    if len(value) > room:
        raise ValueError(f"the {what} ({len(der)} bytes) does not fit the room left for it ({room // 2} bytes)")
    out[hole_start + 1:hole_end - 1] = value + b"0" * (room - len(value))  # zeros pad a shorter one


def finish(out: bytearray, offset: int, signer: Signer, timestamp: "TimestampAuthority | None" = None) -> None:
    """Fills in the byte range and the signature of the signature dictionary
    written at ``offset``: everything else in ``out`` is final."""
    hole_start, hole_end, signed = _byte_range(out, offset)
    _fill(out, hole_start, hole_end, signer._cms(_hash(signer.digest, signed), timestamp=timestamp),
          "signature" if timestamp is None else "signature and its time stamp")


def finish_timestamp(out: bytearray, offset: int, timestamp: "TimestampAuthority") -> None:
    """Fills in the byte range and the token of the document time stamp written at ``offset``."""
    hole_start, hole_end, signed = _byte_range(out, offset)
    _fill(out, hole_start, hole_end, timestamp.stamp(signed), "time stamp token")


def _shown(font, text: str) -> bytes:
    """``text`` in a standard font's encoding, with ``?`` for what it cannot show."""
    out = bytearray()
    for char in text:
        try:
            out += font.encode(char)
        except ValueError:
            out += b"?"
    return bytes(out)


def appearance_lines(signer: Signer, time: datetime, reason: str | None, location: str | None) -> list[str]:
    """What a visible signature shows: who signed, when, and why and where if given."""
    date = pdf_date(time)  # D:YYYYMMDDHHmmSS+HH'mm'
    lines = [f"Digitally signed by {signer.certificate.common_name or signer.certificate.subject}",
             f"Date: {date[2:6]}-{date[6:8]}-{date[8:10]} {date[10:12]}:{date[12:14]}:{date[14:16]} "
             f"{date[16:19]}:{date[20:22]}"]
    if reason:
        lines.append(f"Reason: {reason}")
    if location:
        lines.append(f"Location: {location}")
    return lines


def appearance(lines: Sequence[str], width: float, height: float) -> bytes:
    """The lines in Helvetica (resource name Helv), as large as fits, at most 12 points."""
    from .content import ContentBuilder
    from .fonts import standard_font

    font = standard_font("Helvetica")
    codes = [_shown(font, line) for line in lines]
    widest = max(font.code_width(c) for c in codes) / 1000
    size = min(12.0, (height - 4) / (len(codes) * 1.2))
    if widest > 0:
        size = min(size, (width - 4) / widest)
    size = max(size, 1.0)
    c = ContentBuilder()
    c.begin_text().set_font("Helv", size).raw(b"0 g")
    baseline = height - 2 - font.ascent * size / 1000
    for line in codes:
        c.set_text_matrix(1, 0, 0, 1, 2, baseline)
        c.show_text(line)
        baseline -= size * 1.2
    c.end_text()
    return c.data
