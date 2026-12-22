"""Encryption for certificates: the public-key security handler (ISO 32000-2,
7.6.5), Adobe.PubSec with SubFilter adbe.pkcs7.s5.

A document encrypted for certificates opens with the private key of any one of
them, not with a password. The file key is the SHA-256 of a random seed and of
the "recipients": CMS EnvelopedData objects (RFC 5652, 6), each of which
carries the seed and the permissions of its recipients, encrypted for each of
them with RSA (RSAES-PKCS1-v1_5, RFC 8017). The envelopes' contents are
encrypted with AES-256-CBC; reading also takes AES-128 and AES-192.
"""

from __future__ import annotations

from collections.abc import Sequence

from . import _asn1 as asn1
from . import security
from ._aes import cbc_decrypt, cbc_encrypt
from ._asn1 import Asn1Error
from .signatures import CertificateInfo, _certificates, _private_key, _RsaKey

_DATA = "1.2.840.113549.1.7.1"
_ENVELOPED_DATA = "1.2.840.113549.1.7.3"
_RSA = "1.2.840.113549.1.1.1"
_AES_CBC = {"2.16.840.1.101.3.4.1.2": 16, "2.16.840.1.101.3.4.1.22": 24, "2.16.840.1.101.3.4.1.42": 32}
_AES_256_CBC = "2.16.840.1.101.3.4.1.42"


class CertificateKey:
    """A private key and its certificate, to open documents encrypted for that
    certificate: ``PdfReader(data, CertificateKey(key, certificate))``.

    ``key`` is an RSA private key (PKCS #1 or unencrypted PKCS #8), PEM text or
    DER bytes; ``certificate`` is its certificate, PEM text, DER bytes or a
    :class:`CertificateInfo`.
    """

    def __init__(self, key: bytes | str, certificate: bytes | str | CertificateInfo) -> None:
        self.certificate = certificate if isinstance(certificate, CertificateInfo) else _certificates(certificate)[0]
        self._key = _RsaKey(_private_key(key))
        if self.certificate._rsa != (self._key.n, self._key.e):
            raise ValueError("the private key does not belong to the certificate")

    def __repr__(self) -> str:
        return f"CertificateKey({self.certificate.subject!r})"

    def _is_for(self, rid: asn1.Node) -> bool:
        """Whether a RecipientIdentifier names this key's certificate."""
        cert = self.certificate
        if rid.tag == asn1.SEQUENCE:  # issuerAndSerialNumber
            return rid.child(0).raw == cert._issuer_raw and rid.child(1).raw == cert._serial_raw
        return rid.tag == 0x80 and cert._key_id is not None and rid.content == cert._key_id  # [0] subjectKeyIdentifier

    def open_envelope(self, der: bytes) -> bytes | None:
        """The contents of a CMS EnvelopedData, if it was made for this key; None if not."""
        try:
            info = asn1.parse(der)
            if info.child(0, asn1.OID).to_oid() != _ENVELOPED_DATA:
                return None
            enveloped = info.child(1, 0xA0).child(0, asn1.SEQUENCE)
            parts = enveloped.children()
            i = 2 if parts[1].tag == 0xA0 else 1  # [0] originatorInfo
            encrypted = None
            for recipient in parts[i].children():
                if recipient.tag != asn1.SEQUENCE:  # not a KeyTransRecipientInfo
                    continue
                if not self._is_for(recipient.child(1)):
                    continue
                if recipient.child(2, asn1.SEQUENCE).child(0, asn1.OID).to_oid() != _RSA:
                    continue
                encrypted = recipient.child(3).to_octets()
                break
            if encrypted is None:
                return None
            content = parts[i + 1]
            algorithm = content.child(1, asn1.SEQUENCE)
            size = _AES_CBC.get(algorithm.child(0, asn1.OID).to_oid())
            iv = algorithm.child(1).to_octets()
            body = content.child(2)
            data = body.content if body.tag == 0x80 else b"".join(k.to_octets() for k in body.children())
        except (Asn1Error, IndexError):
            return None
        key = self._key.decrypt(encrypted)
        if size is None or key is None or len(key) != size or len(iv) != 16 or not data or len(data) % 16:
            return None
        plain = cbc_decrypt(key, iv, data)
        pad = plain[-1]
        if not 1 <= pad <= 16 or plain[-pad:] != bytes([pad]) * pad:
            return None
        return plain[:-pad]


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


def envelope(certificates: Sequence[CertificateInfo], content: bytes) -> bytes:
    """A CMS EnvelopedData (RFC 5652, 6) of ``content`` for ``certificates``, AES-256-CBC."""
    key = security.random_bytes(32)
    iv = security.random_bytes(16)
    recipients = [asn1.sequence(asn1.integer(0), asn1.sequence(cert._issuer_raw, cert._serial_raw),
                                asn1.sequence(asn1.oid(_RSA), asn1.null()), asn1.octets(_rsa_encrypt(cert, key)))
                  for cert in certificates]
    pad = 16 - len(content) % 16
    encrypted = cbc_encrypt(key, iv, content + bytes([pad]) * pad)
    enveloped = asn1.sequence(
        asn1.integer(0),
        asn1.set_of(*recipients),
        asn1.sequence(asn1.oid(_DATA), asn1.sequence(asn1.oid(_AES_256_CBC), asn1.octets(iv)),
                      asn1.tlv(0x80, encrypted)))
    return asn1.sequence(asn1.oid(_ENVELOPED_DATA), asn1.tlv(0xA0, enveloped))


def recipient_certificates(source: bytes | str | CertificateInfo | Sequence[bytes | str | CertificateInfo]
                           ) -> list[CertificateInfo]:
    """Certificates to encrypt for, each with an RSA key."""
    items = [source] if isinstance(source, (bytes, bytearray, str, CertificateInfo)) else list(source)
    out: list[CertificateInfo] = []
    for item in items:
        out.extend([item] if isinstance(item, CertificateInfo) else _certificates(item))
    if not out:
        raise ValueError("no certificate given")
    for cert in out:
        if cert._rsa is None or cert._pss_only:
            raise ValueError(f"only certificates with RSA keys can be recipients, not {cert.subject!r}")
    return out
