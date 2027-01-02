"""Signatures that quantum computers are not expected to break, as certificates, keys and CMS
have them: ML-DSA (RFC 9881 and 9882) and SLH-DSA (RFC 9909 and 9814), without a context and
without hashing the message first."""

from __future__ import annotations

import secrets
from typing import Union

from . import _mldsa, _slhdsa
from . import _asn1 as asn1
from ._asn1 import Asn1Error

Parameters = Union[_mldsa.Parameters, _slhdsa.Parameters]
#: The parameter sets, by the identifier that both keys and signatures have.
SETS: dict[str, Parameters] = {p.oid: p for p in (*_mldsa.SETS, *_slhdsa.SETS)}
#: How many bits of strength a message digest has against collisions.
_STRENGTHS = {"SHA-256": 128, "SHA-384": 192, "SHA-512": 256, "SHAKE128": 128, "SHAKE256": 256}


def public_key(spki: asn1.Node) -> tuple[Parameters, bytes] | None:
    """The key of a SubjectPublicKeyInfo, or None if it is of another kind, or damaged."""
    algorithm = spki.child(0, asn1.SEQUENCE)
    p = SETS.get(algorithm.child(0, asn1.OID).to_oid())
    bits = spki.child(1, asn1.BIT_STRING).content
    if p is None or len(algorithm.children()) != 1 or len(bits) != p.public_size + 1 or bits[0]:
        return None
    return p, bits[1:]


def default_digest(p: Parameters) -> str:
    """The digest of the signed attributes' content that the standards name for the key (RFC 9882, 3.3, and
    RFC 9814, 4)."""
    if isinstance(p, _mldsa.Parameters):
        return "SHA-512"
    if p.shake:
        return "SHAKE128" if p.n == 16 else "SHAKE256"
    return "SHA-256" if p.n == 16 else "SHA-512"


def check_digest(p: Parameters, digest: str) -> None:
    needed = p.strength if isinstance(p, _mldsa.Parameters) else 8 * p.n
    if _STRENGTHS[digest] < needed:
        raise ValueError(f"{digest} is too weak for a key of {p.name}")


def work(p: Parameters) -> int:
    """About how many microseconds a check takes in Python."""
    if isinstance(p, _mldsa.Parameters):
        return 2500 + 100 * p.k * p.l
    return 8 * p.d * p.chains + p.k * p.a


def verify(key: tuple[Parameters, bytes], message: bytes, signature: bytes) -> bool:
    p, public = key
    if isinstance(p, _mldsa.Parameters):
        return _mldsa.verify(p, public, message, signature)
    return _slhdsa.verify(p, public, message, signature)


class PrivateKey:
    """A private key in PKCS #8. That of ML-DSA is a seed, the key made of it, or both (RFC 9881, 6)."""

    def __init__(self, der: bytes) -> None:
        try:
            node = asn1.parse(der)
            p = SETS.get(node.child(1, asn1.SEQUENCE).child(0, asn1.OID).to_oid())
            if p is None:
                raise ValueError("not an ML-DSA or SLH-DSA key")
            data = node.child(2).to_octets()
            if isinstance(p, _mldsa.Parameters):
                seed = expanded = None
                inner = asn1.parse(data)
                if inner.tag == 0x80:
                    seed = inner.content
                elif inner.tag == asn1.SEQUENCE:
                    seed, expanded = inner.child(0).to_octets(), inner.child(1).to_octets()
                else:
                    expanded = inner.to_octets()
                if (seed is not None and len(seed) != 32
                        or expanded is not None and len(expanded) != p.private_size):
                    raise ValueError("the private key has a wrong size")
                if seed is not None:
                    self.public, data = _mldsa.generate(p, seed)
                    if expanded is not None and expanded != data:
                        raise ValueError("the private key is not the one that its seed makes")
                else:
                    assert expanded is not None
                    data = expanded
                    self.public = _mldsa.public_key(p, data)
            else:
                if len(data) != p.private_size:
                    raise ValueError("the private key has a wrong size")
                self.public = data[2 * p.n:]
        except (Asn1Error, IndexError):
            raise ValueError("not an unencrypted PKCS #8 private key") from None
        self.parameters = p
        self._data = data

    def sign(self, message: bytes) -> bytes:
        p = self.parameters
        # Random, so that faults while signing tell less (FIPS 204, 3.4; FIPS 205, 9.2).
        if isinstance(p, _mldsa.Parameters):
            signature = _mldsa.sign(p, self._data, message, secrets.token_bytes(32))
        else:
            signature = _slhdsa.sign(p, self._data, message, secrets.token_bytes(p.n))
        if not verify((p, self.public), message, signature):
            raise ValueError("a signature failed a self-check")
        return signature
