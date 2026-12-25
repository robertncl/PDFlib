"""Encryption for certificates: the public-key security handler (ISO 32000-2,
7.6.5), Adobe.PubSec with SubFilter adbe.pkcs7.s5.

A document encrypted for certificates opens with the private key of any one of
them, not with a password. The file key is the SHA-256 of a random seed and of
the "recipients": CMS EnvelopedData objects (RFC 5652, 6), each of which
carries the seed and the permissions of its recipients. Its contents are
encrypted with AES-256-CBC; reading also takes AES-128 and AES-192.

The envelope's key is encrypted for each recipient by what its certificate has:
an RSA key takes it with RSAES-PKCS1-v1_5 or RSAES-OAEP (RFC 8017); an EC key
agrees on a key to wrap it with (ECDH with a one-time key, RFC 5753, and AES
key wrap, RFC 3394).
"""

from __future__ import annotations

from collections.abc import Iterable, Sequence

from . import _asn1 as asn1
from . import _ec
from . import security
from ._aes import cbc_decrypt, cbc_encrypt
from ._asn1 import Asn1Error
from .signatures import (
    _DIGESTS, _MGF1, CertificateInfo, _certificates, _digest_by_oid, _hash, _mgf1, _private_key, _RsaKey,
    _rsa_supported, _xor,
)

_DATA = "1.2.840.113549.1.7.1"
_ENVELOPED_DATA = "1.2.840.113549.1.7.3"
_RSA = "1.2.840.113549.1.1.1"
_RSAES_OAEP = "1.2.840.113549.1.1.7"
_P_SPECIFIED = "1.2.840.113549.1.1.9"
_AES_WRAP = {"2.16.840.1.101.3.4.1.5": 16, "2.16.840.1.101.3.4.1.25": 24, "2.16.840.1.101.3.4.1.45": 32}
_AES_256_WRAP = "2.16.840.1.101.3.4.1.45"
#: The key agreement of each digest (RFC 5753, 7.1.4), and the one with cofactor, the same on these curves.
_ECDH = {"1.3.133.16.840.63.0.2": "SHA-1", "1.3.132.1.11.1": "SHA-256", "1.3.132.1.11.2": "SHA-384",
         "1.3.132.1.11.3": "SHA-512", "1.3.133.16.840.63.0.3": "SHA-1", "1.3.132.1.14.1": "SHA-256",
         "1.3.132.1.14.2": "SHA-384", "1.3.132.1.14.3": "SHA-512"}
#: What is written for each curve.
_ECDH_FOR = {"P-256": ("1.3.132.1.11.1", "SHA-256"), "P-384": ("1.3.132.1.11.2", "SHA-384"),
             "P-521": ("1.3.132.1.11.3", "SHA-512")}
_AES_CBC = {"2.16.840.1.101.3.4.1.2": 16, "2.16.840.1.101.3.4.1.22": 24, "2.16.840.1.101.3.4.1.42": 32}
_AES_256_CBC = "2.16.840.1.101.3.4.1.42"
#: How often a document can have the private key used: once is enough, but any file can name a certificate.
_MAX_TRIES = 64
_MAX_CONTENT = 4096  # bytes in an envelope, which holds 24 and padding


class CertificateKey:
    """A private key and its certificate, to open documents encrypted for that
    certificate: ``PdfReader(data, CertificateKey(key, certificate))``.

    ``key`` is an RSA private key (PKCS #1 or unencrypted PKCS #8) or an EC one
    on P-256, P-384 or P-521 (SEC 1 or unencrypted PKCS #8), PEM text or DER
    bytes; ``certificate`` is its certificate, PEM text, DER bytes or a
    :class:`CertificateInfo`.
    """

    def __init__(self, key: bytes | str, certificate: bytes | str | CertificateInfo) -> None:
        self.certificate = certificate if isinstance(certificate, CertificateInfo) else _certificates(certificate)[0]
        der = _private_key(key)
        self._key: _RsaKey | _ec.EcKey
        if self.certificate._ec is not None:
            try:
                self._key = _ec.EcKey(der)
            except ValueError as e:
                raise ValueError(f"the private key does not belong to the certificate ({e})") from None
            belongs = self._key.curve is self.certificate._ec[0] and self._key.public() == self.certificate._ec[1:]
        else:
            self._key = _RsaKey(der)
            belongs = self.certificate._rsa == (self._key.n, self._key.e)
        if not belongs:
            raise ValueError("the private key does not belong to the certificate")

    def __repr__(self) -> str:
        return f"CertificateKey({self.certificate.subject!r})"

    def _is_for(self, rid: asn1.Node) -> bool:
        """Whether a RecipientIdentifier names this key's certificate."""
        cert = self.certificate
        if rid.tag == asn1.SEQUENCE:  # issuerAndSerialNumber
            return rid.child(0).raw == cert._issuer_raw and rid.child(1).raw == cert._serial_raw
        if rid.tag == 0xA0:  # [0] RecipientKeyIdentifier, for key agreement
            return cert._key_id is not None and rid.child(0).to_octets() == cert._key_id
        return rid.tag == 0x80 and cert._key_id is not None and rid.content == cert._key_id  # [0] subjectKeyIdentifier

    def _encrypted_key(self, recipient: asn1.Node) -> bytes | None:
        """The envelope's key as a RecipientInfo has it for this key; None if it is for others."""
        if isinstance(self._key, _RsaKey):
            if recipient.tag != asn1.SEQUENCE or not self._is_for(recipient.child(1)):  # KeyTransRecipientInfo
                return None
            return recipient.child(3).to_octets()
        if recipient.tag != 0xA1:  # [1] KeyAgreeRecipientInfo
            return None
        keys = recipient.children()[-1]
        return next((k.child(1).to_octets() for k in keys.children() if self._is_for(k.child(0))), None)

    def _content_key(self, recipient: asn1.Node, encrypted: bytes) -> bytes | None:
        """The envelope's key, decrypted; None if it was made in a way that is not supported."""
        if isinstance(self._key, _RsaKey):
            algorithm = recipient.child(2, asn1.SEQUENCE)
            kind = algorithm.child(0, asn1.OID).to_oid()
            if kind == _RSA:
                return self._key.decrypt(encrypted)
            return _oaep_decrypt(self._key, algorithm, encrypted) if kind == _RSAES_OAEP else None
        parts = recipient.children()
        shared_info = parts[2].child(0).to_octets() if parts[2].tag == 0xA1 else None  # [1] the user keying material
        algorithm = parts[-2]
        digest = _ECDH.get(algorithm.child(0, asn1.OID).to_oid())
        wrap = algorithm.child(1, asn1.SEQUENCE)
        size = _AES_WRAP.get(wrap.child(0, asn1.OID).to_oid())
        originator = parts[1].child(0)
        if digest is None or size is None or originator.tag != 0xA1:  # [1] OriginatorPublicKey
            return None
        bits = originator.child(1, asn1.BIT_STRING).content
        try:
            point = _ec.decode_point(self._key.curve, bits[1:])
        except ValueError:
            return None
        shared = _ec.shared_secret(self._key.curve, self._key.d, point)
        return _unwrap(_agreed_key(digest, shared, wrap.raw, shared_info, size), encrypted)

    def open_envelopes(self, envelopes: Iterable[bytes]) -> bytes | None:
        """The contents of the first of these CMS EnvelopedData that was made for this key, and holds a
        seed and permissions; None if there is none."""
        tries = [_MAX_TRIES]
        for der in envelopes:
            content = self.open_envelope(der, tries)
            if content is not None and len(content) >= 24:
                return content
        return None

    def open_envelope(self, der: bytes, tries: list[int] | None = None) -> bytes | None:
        """The contents of a CMS EnvelopedData, if it was made for this key; None if not. ``tries``
        holds how often the private key may still be used."""
        tries = tries if tries is not None else [_MAX_TRIES]
        try:
            info = asn1.parse(der)
            if info.child(0, asn1.OID).to_oid() != _ENVELOPED_DATA:
                return None
            enveloped = info.child(1, 0xA0).child(0, asn1.SEQUENCE)
            parts = enveloped.children()
            i = 2 if parts[1].tag == 0xA0 else 1  # [0] originatorInfo
            key = None
            for recipient in parts[i].children():
                encrypted = self._encrypted_key(recipient)
                if encrypted is None:
                    continue
                if not tries[0]:
                    return None
                tries[0] -= 1
                key = self._content_key(recipient, encrypted)
                if key is not None:
                    break
            if key is None:
                return None
            content = parts[i + 1]
            algorithm = content.child(1, asn1.SEQUENCE)
            size = _AES_CBC.get(algorithm.child(0, asn1.OID).to_oid())
            iv = algorithm.child(1).to_octets()
            body = content.child(2)
            data = body.content if body.tag == 0x80 else b"".join(k.to_octets() for k in body.children())
        except (Asn1Error, IndexError):
            return None
        if size is None or len(key) != size or len(iv) != 16 or not 0 < len(data) <= _MAX_CONTENT or len(data) % 16:
            return None
        plain = cbc_decrypt(key, iv, data)
        pad = plain[-1]
        if not 1 <= pad <= 16 or plain[-pad:] != bytes([pad]) * pad:
            return None
        return plain[:-pad]


def _agreed_key(digest: str, shared: bytes, wrap: bytes, material: bytes | None, size: int) -> bytes:
    """The key-wrapping key (RFC 5753, 7.2): the X9.63 KDF of the shared secret
    and of how it is used. ``wrap`` is the key wrap's AlgorithmIdentifier."""
    info = asn1.sequence(wrap, asn1.tlv(0xA0, asn1.octets(material)) if material is not None else b"",
                         asn1.tlv(0xA2, asn1.octets((size * 8).to_bytes(4, "big"))))
    out = b""
    counter = 1
    while len(out) < size:
        out += _hash(digest, shared + counter.to_bytes(4, "big") + info)
        counter += 1
    return out[:size]


def _wrap(key: bytes, data: bytes) -> bytes:
    """AES key wrap (RFC 3394, 2.2.1)."""
    a = b"\xa6" * 8
    r = [data[i:i + 8] for i in range(0, len(data), 8)]
    for t in range(6 * len(r)):
        block = cbc_encrypt(key, bytes(16), a + r[t % len(r)])
        a = (int.from_bytes(block[:8], "big") ^ (t + 1)).to_bytes(8, "big")
        r[t % len(r)] = block[8:]
    return a + b"".join(r)


def _unwrap(key: bytes, data: bytes) -> bytes | None:
    """The inverse (2.2.2); None if ``data`` was not wrapped with ``key``."""
    if len(data) not in (24, 32, 40):  # an AES key and 8 bytes
        return None
    a = data[:8]
    r = [data[i:i + 8] for i in range(8, len(data), 8)]
    for t in reversed(range(6 * len(r))):
        block = cbc_decrypt(key, bytes(16), (int.from_bytes(a, "big") ^ (t + 1)).to_bytes(8, "big") + r[t % len(r)])
        a = block[:8]
        r[t % len(r)] = block[8:]
    return b"".join(r) if a == b"\xa6" * 8 else None


def _oaep_decrypt(key: _RsaKey, algorithm: asn1.Node, data: bytes) -> bytes | None:
    """RSAES-OAEP decryption (RFC 8017, 7.1.2) with the parameters of RFC 4055, 4.1;
    None if ``data`` was not encrypted for this key."""
    digest: str | None = "SHA-1"
    mask: str | None = "SHA-1"
    label = b""
    given = algorithm.children()
    for part in given[1].children() if len(given) > 1 else ():
        inner = part.child(0, asn1.SEQUENCE)
        kind = inner.child(0, asn1.OID).to_oid()
        if part.tag == 0xA0:
            digest = _digest_by_oid(kind)
        elif part.tag == 0xA1 and kind == _MGF1:
            mask = _digest_by_oid(inner.child(1, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
        elif part.tag == 0xA2 and kind == _P_SPECIFIED:
            label = inner.child(1).to_octets()
        else:
            return None
    if digest is None or mask is None:
        return None
    em = key.decrypt_raw(data)
    empty = _hash(digest, label)
    size = len(empty)
    if em is None or len(em) < 2 * size + 2:
        return None
    db = _xor(em[1 + size:], _mgf1(mask, _xor(em[1:1 + size], _mgf1(mask, em[1 + size:], size)), len(em) - 1 - size))
    message = db[size:].lstrip(b"\0")
    if em[0] or db[:size] != empty or message[:1] != b"\1":
        return None
    return message[1:]


def _oaep_encrypt(cert: CertificateInfo, message: bytes) -> bytes:
    """RSAES-OAEP encryption (RFC 8017, 7.1.1) with SHA-256 and no label."""
    assert cert._rsa is not None
    n, e = cert._rsa
    size = (n.bit_length() + 7) // 8
    if size < len(message) + 66:
        raise ValueError(f"the RSA key of {cert.subject!r} is too short for OAEP")
    seed = security.random_bytes(32)
    db = _hash("SHA-256", b"") + bytes(size - len(message) - 66) + b"\1" + message
    masked = _xor(db, _mgf1("SHA-256", seed, len(db)))
    em = b"\0" + _xor(seed, _mgf1("SHA-256", masked, 32)) + masked
    return pow(int.from_bytes(em, "big"), e, n).to_bytes(size, "big")


def _recipient(cert: CertificateInfo, key: bytes, oaep: bool) -> bytes:
    """A RecipientInfo (RFC 5652, 6.2) that gives ``key`` to ``cert``."""
    name = asn1.sequence(cert._issuer_raw, cert._serial_raw)
    if cert._ec is None:
        if oaep:
            sha256 = asn1.sequence(asn1.oid(_DIGESTS["SHA-256"][1]), asn1.null())
            algorithm = asn1.sequence(asn1.oid(_RSAES_OAEP), asn1.sequence(
                asn1.tlv(0xA0, sha256), asn1.tlv(0xA1, asn1.sequence(asn1.oid(_MGF1), sha256))))
            encrypted = _oaep_encrypt(cert, key)
        else:
            algorithm = asn1.sequence(asn1.oid(_RSA), asn1.null())
            encrypted = _rsa_encrypt(cert, key)
        return asn1.sequence(asn1.integer(0), name, algorithm, asn1.octets(encrypted))
    curve, x, y = cert._ec
    agreement, digest = _ECDH_FOR[curve.name]
    once = _ec.EcKey.from_random(curve, security.random_bytes(curve.size + 8))
    wrap = asn1.sequence(asn1.oid(_AES_256_WRAP))
    agreed = _agreed_key(digest, _ec.shared_secret(curve, once.d, (x, y)), wrap, None, 32)
    return asn1.tlv(0xA1, b"".join((
        asn1.integer(3),
        asn1.tlv(0xA0, asn1.tlv(0xA1, asn1.sequence(asn1.oid(_ec.EC_PUBLIC_KEY))
                                + asn1.tlv(asn1.BIT_STRING, b"\0" + _ec.encode_point(curve, once.public())))),
        asn1.sequence(asn1.oid(agreement), wrap),
        asn1.sequence(asn1.sequence(name, asn1.octets(_wrap(agreed, key)))))))


def _rsa_encrypt(cert: CertificateInfo, message: bytes) -> bytes:
    """RSAES-PKCS1-v1_5 encryption (RFC 8017, 7.2.1)."""
    assert cert._rsa is not None
    n, e = cert._rsa
    size = (n.bit_length() + 7) // 8
    padding = b""
    while len(padding) < size - 3 - len(message):  # nonzero random bytes
        padding += security.random_bytes(size - 3 - len(message) - len(padding)).replace(b"\0", b"")
    em = b"\0\2" + padding + b"\0" + message
    return pow(int.from_bytes(em, "big"), e, n).to_bytes(size, "big")


def envelope(certificates: Sequence[CertificateInfo], content: bytes, oaep: bool = False) -> bytes:
    """A CMS EnvelopedData (RFC 5652, 6) of ``content`` for ``certificates``, AES-256-CBC.
    With ``oaep``, RSA keys take RSAES-OAEP."""
    key = security.random_bytes(32)
    iv = security.random_bytes(16)
    recipients = [_recipient(cert, key, oaep) for cert in certificates]
    pad = 16 - len(content) % 16
    encrypted = cbc_encrypt(key, iv, content + bytes([pad]) * pad)
    enveloped = asn1.sequence(
        asn1.integer(2 if any(cert._ec is not None for cert in certificates) else 0),  # RFC 5652, 6.1
        asn1.set_of(*recipients),
        asn1.sequence(asn1.oid(_DATA), asn1.sequence(asn1.oid(_AES_256_CBC), asn1.octets(iv)),
                      asn1.tlv(0x80, encrypted)))
    return asn1.sequence(asn1.oid(_ENVELOPED_DATA), asn1.tlv(0xA0, enveloped))


def recipient_certificates(source: bytes | str | CertificateInfo | Sequence[bytes | str | CertificateInfo]
                           ) -> list[CertificateInfo]:
    """Certificates to encrypt for, each with an RSA key for encryption or an EC key."""
    items = [source] if isinstance(source, (bytes, bytearray, str, CertificateInfo)) else list(source)
    out: list[CertificateInfo] = []
    for item in items:
        out.extend([item] if isinstance(item, CertificateInfo) else _certificates(item))
    if not out:
        raise ValueError("no certificate given")
    for cert in out:
        if cert._ec is None and (cert._rsa is None or cert._pss_only or not _rsa_supported(cert._rsa)):
            raise ValueError("only certificates with RSA keys, or EC keys on P-256, P-384 or P-521, can be recipients, "
                             f"not {cert.subject!r}")
    return out
