"""ECDSA over the NIST prime curves P-256, P-384 and P-521 (FIPS 186-4, 6;
SEC 1 v2), with deterministic nonces (RFC 6979), so that the same key and
message always give the same signature, in every language.

Points are kept in Jacobian coordinates (X, Y, Z), the affine point being
(X/Z², Y/Z³); Z = 0 is the point at infinity. All three curves have a = -3
and cofactor 1.

Scalar multiplication is a Montgomery ladder over a fixed number of bits, on
the secret scalar plus a random multiple of the group order: the result is
the same, but the work done does not follow the scalar's bits. Python's
integers are not constant-time, so a signer that must resist timing attacks
on shared hardware should keep its key in a token (``Signer.external``).
"""

from __future__ import annotations

import hashlib
import hmac
import secrets
from dataclasses import dataclass

from . import _asn1 as asn1
from ._asn1 import Asn1Error

EC_PUBLIC_KEY = "1.2.840.10045.2.1"
#: ecdsa-with-SHA256/384/512 (RFC 5758, 3.2) and the same with SHA-3, by digest name.
ECDSA_WITH = {"SHA-1": "1.2.840.10045.4.1", "SHA-256": "1.2.840.10045.4.3.2", "SHA-384": "1.2.840.10045.4.3.3",
              "SHA-512": "1.2.840.10045.4.3.4", "SHA3-256": "2.16.840.1.101.3.4.3.10",
              "SHA3-384": "2.16.840.1.101.3.4.3.11", "SHA3-512": "2.16.840.1.101.3.4.3.12"}


@dataclass(frozen=True)
class Curve:
    name: str
    oid: str
    p: int
    b: int
    gx: int
    gy: int
    n: int

    @property
    def size(self) -> int:
        """Bytes in a coordinate or a scalar."""
        return (self.p.bit_length() + 7) // 8


CURVES = {c.oid: c for c in (
    Curve("P-256", "1.2.840.10045.3.1.7",
          0xffffffff00000001000000000000000000000000ffffffffffffffffffffffff,
          0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b,
          0x6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296,
          0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5,
          0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551),
    Curve("P-384", "1.3.132.0.34",
          0xfffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000ffffffff,
          0xb3312fa7e23ee7e4988e056be3f82d19181d9c6efe8141120314088f5013875ac656398d8a2ed19d2a85c8edd3ec2aef,
          0xaa87ca22be8b05378eb1c71ef320ad746e1d3b628ba79b9859f741e082542a385502f25dbf55296c3a545e3872760ab7,
          0x3617de4a96262c6f5d9e98bf9292dc29f8f41dbd289a147ce9da3113b5f0b8c00a60b1ce1d7e819d7a431d7c90ea0e5f,
          0xffffffffffffffffffffffffffffffffffffffffffffffffc7634d81f4372ddf581a0db248b0a77aecec196accc52973),
    Curve("P-521", "1.3.132.0.35",
          (1 << 521) - 1,
          int(
              "51953eb9618e1c9a1f929a21a0b68540eea2da725b99b315f3b8b489918ef109e156193951ec7e937b1652c0bd3bb1bf07"
              "3573df883d2c34f1ef451fd46b503f00", 16),
          int("c6858e06b70404e9cd9e3ecb662395b4429c648139053fb521f828af606b4d3dbaa14b5e77efe75928fe1dc127a2ffa8de"
              "3348b3c1856a429bf97e7e31c2e5bd66", 16),
          int("11839296a789a3bc0045c8a5fb42c7d1bd998f54449579b446817afbd17273e662c97ee72995ef42640c550b9013fad076"
              "1353c7086a272c24088be94769fd16650", 16),
          int("1fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffa51868783bf2f966b7fcc0148f709a5d"
              "03bb5c9b8899c47aebb6fb71e91386409", 16)),
)}

_Jacobian = tuple[int, int, int]
_INFINITY: _Jacobian = (1, 1, 0)


def _double(c: Curve, pt: _Jacobian) -> _Jacobian:
    x, y, z = pt
    if z == 0 or y == 0:
        return _INFINITY
    p = c.p
    delta = z * z % p
    gamma = y * y % p
    beta = x * gamma % p
    alpha = 3 * (x - delta) * (x + delta) % p  # a = -3
    x3 = (alpha * alpha - 8 * beta) % p
    z3 = ((y + z) * (y + z) - gamma - delta) % p
    y3 = (alpha * (4 * beta - x3) - 8 * gamma * gamma) % p
    return x3, y3, z3


def _add(c: Curve, a: _Jacobian, b: _Jacobian) -> _Jacobian:
    x1, y1, z1 = a
    x2, y2, z2 = b
    if z1 == 0:
        return b
    if z2 == 0:
        return a
    p = c.p
    z1z1 = z1 * z1 % p
    z2z2 = z2 * z2 % p
    u1 = x1 * z2z2 % p
    u2 = x2 * z1z1 % p
    s1 = y1 * z2 * z2z2 % p
    s2 = y2 * z1 * z1z1 % p
    h = (u2 - u1) % p
    r = (s2 - s1) % p
    if h == 0:
        return _double(c, a) if r == 0 else _INFINITY
    hh = h * h % p
    hhh = h * hh % p
    v = u1 * hh % p
    x3 = (r * r - hhh - 2 * v) % p
    y3 = (r * (v - x3) - s1 * hhh) % p
    z3 = z1 * z2 * h % p
    return x3, y3, z3


def _multiply(c: Curve, k: int, pt: _Jacobian, bits: int) -> _Jacobian:
    """k·pt by a Montgomery ladder over ``bits`` bits of k (k < 2^bits)."""
    r0, r1 = _INFINITY, pt
    for i in range(bits - 1, -1, -1):
        if (k >> i) & 1:
            r0, r1 = _add(c, r0, r1), _double(c, r1)
        else:
            r0, r1 = _double(c, r0), _add(c, r0, r1)
    return r0


def _affine(c: Curve, pt: _Jacobian) -> tuple[int, int] | None:
    x, y, z = pt
    if z == 0:
        return None
    zi = pow(z, -1, c.p)
    zi2 = zi * zi % c.p
    return x * zi2 % c.p, y * zi2 * zi % c.p


def _secret_multiply(c: Curve, k: int, pt: _Jacobian) -> _Jacobian:
    """k·pt for a secret k: the ladder runs on k + m·n, m random, over a fixed number of bits."""
    blinded = k + (secrets.randbits(64) | 1 << 64) * c.n
    return _multiply(c, blinded, pt, c.n.bit_length() + 66)


def shared_secret(c: Curve, d: int, point: tuple[int, int]) -> bytes:
    """ECDH (SEC 1, 3.3.1): the x coordinate of d·point. The cofactor is 1."""
    shared = _affine(c, _secret_multiply(c, d, (point[0], point[1], 1)))
    assert shared is not None  # the point is on the curve, whose order is prime
    return shared[0].to_bytes(c.size, "big")


def encode_point(c: Curve, point: tuple[int, int]) -> bytes:
    """The uncompressed SEC 1 encoding (2.3.3)."""
    return b"\x04" + point[0].to_bytes(c.size, "big") + point[1].to_bytes(c.size, "big")


def _generator(c: Curve) -> _Jacobian:
    return c.gx, c.gy, 1


def on_curve(c: Curve, x: int, y: int) -> bool:
    return 0 <= x < c.p and 0 <= y < c.p and (y * y - (x * x * x - 3 * x + c.b)) % c.p == 0


def decode_point(c: Curve, data: bytes) -> tuple[int, int]:
    """A point from its SEC 1 encoding (2.3.4): uncompressed or compressed."""
    size = c.size
    if len(data) == 1 + 2 * size and data[0] == 4:
        x, y = int.from_bytes(data[1:1 + size], "big"), int.from_bytes(data[1 + size:], "big")
    elif len(data) == 1 + size and data[0] in (2, 3):
        x = int.from_bytes(data[1:], "big")
        # p ≡ 3 (mod 4) for all three curves, so a square root is a power.
        y = pow((x * x * x - 3 * x + c.b) % c.p, (c.p + 1) // 4, c.p)
        if y & 1 != data[0] & 1:
            y = (c.p - y) % c.p
    else:
        raise ValueError("bad EC point")
    if not on_curve(c, x, y):
        raise ValueError("the EC point is not on the curve")
    return x, y


def curve_of(parameters: asn1.Node) -> Curve:
    """The named curve of EC parameters (RFC 5480, 2.1.1): only named curves are used."""
    if parameters.tag != asn1.OID:
        raise ValueError("only named EC curves are supported")
    curve = CURVES.get(parameters.to_oid())
    if curve is None:
        raise ValueError(f"the EC curve {parameters.to_oid()} is not supported (P-256, P-384 or P-521 are)")
    return curve


def public_key(spki: asn1.Node) -> tuple[Curve, int, int]:
    """The curve and point of a SubjectPublicKeyInfo whose algorithm is id-ecPublicKey."""
    curve = curve_of(spki.child(0, asn1.SEQUENCE).child(1))
    bits = spki.child(1, asn1.BIT_STRING).content
    if bits[:1] != b"\x00":
        raise Asn1Error("bad public key")
    x, y = decode_point(curve, bits[1:])
    return curve, x, y


class EcKey:
    """An EC private key: SEC 1 ECPrivateKey (RFC 5915), on its own or inside PKCS #8."""

    def __init__(self, der: bytes) -> None:
        try:
            node = asn1.parse(der)
            curve = None
            if node.child(1).tag == asn1.SEQUENCE:  # PKCS #8 PrivateKeyInfo
                algorithm = node.child(1)
                if algorithm.child(0, asn1.OID).to_oid() != EC_PUBLIC_KEY:
                    raise ValueError("not an EC key")
                curve = curve_of(algorithm.child(1))
                node = asn1.parse(node.child(2).to_octets())
            if node.child(0, asn1.INTEGER).to_int() != 1:
                raise Asn1Error("bad version")
            d = int.from_bytes(node.child(1, asn1.OCTET_STRING).content, "big")
            for extra in node.children()[2:]:
                if extra.tag == 0xA0:  # [0] parameters
                    named = curve_of(extra.child(0))
                    if curve is not None and named is not curve:
                        raise ValueError("the EC key names two curves")
                    curve = named
        except (Asn1Error, IndexError):
            raise ValueError("not an EC private key (SEC 1 or unencrypted PKCS #8)") from None
        if curve is None:
            raise ValueError("the EC private key does not name its curve")
        if not 0 < d < curve.n:
            raise ValueError("the EC private key is out of range")
        self.curve = curve
        self.d = d

    @classmethod
    def from_random(cls, curve: Curve, data: bytes) -> "EcKey":
        """A key from random bytes, 8 more than a scalar has (FIPS 186-4, B.4.1)."""
        key = cls.__new__(cls)
        key.curve = curve
        key.d = int.from_bytes(data, "big") % (curve.n - 1) + 1
        return key

    def public(self) -> tuple[int, int]:
        point = _affine(self.curve, _secret_multiply(self.curve, self.d, _generator(self.curve)))
        assert point is not None
        return point

    def sign(self, digest: str, message: bytes) -> bytes:
        """The DER ECDSA-Sig-Value (r, s) of ``message`` hashed with ``digest``."""
        c = self.curve
        h = hashlib.new(_HASHLIB[digest], message).digest()
        e = _bits2int(h, c.n)
        for k in _nonces(c.n, self.d, h, _HASHLIB[digest]):
            point = _affine(c, _secret_multiply(c, k, _generator(c)))
            assert point is not None
            r = point[0] % c.n
            if r == 0:
                continue
            s = pow(k, -1, c.n) * (e + r * self.d) % c.n
            if s == 0:
                continue
            signature = encode_signature(r, s)
            # A faulty computation must not leak the key.
            if not verify(c, self.public(), digest, message, signature):
                raise ValueError("ECDSA signing failed a self-check")
            return signature
        raise AssertionError("unreachable")


_HASHLIB = {"SHA-1": "sha1", "SHA-256": "sha256", "SHA-384": "sha384", "SHA-512": "sha512",
            "SHA3-256": "sha3_256", "SHA3-384": "sha3_384", "SHA3-512": "sha3_512"}


def _bits2int(data: bytes, n: int) -> int:
    """The leftmost bits of ``data``, as many as ``n`` has (RFC 6979, 2.3.2)."""
    value = int.from_bytes(data, "big")
    extra = len(data) * 8 - n.bit_length()
    return value >> extra if extra > 0 else value


def _nonces(n: int, x: int, h: bytes, hash_name: str):
    """The candidate nonces k of RFC 6979, 3.2, in order."""
    size = (n.bit_length() + 7) // 8

    def mac(key: bytes, data: bytes) -> bytes:
        return hmac.new(key, data, hash_name).digest()

    seed = x.to_bytes(size, "big") + (_bits2int(h, n) % n).to_bytes(size, "big")
    hlen = hashlib.new(hash_name).digest_size
    v = b"\x01" * hlen
    k = b"\x00" * hlen
    k = mac(k, v + b"\x00" + seed)
    v = mac(k, v)
    k = mac(k, v + b"\x01" + seed)
    v = mac(k, v)
    while True:
        t = b""
        while len(t) * 8 < n.bit_length():
            v = mac(k, v)
            t += v
        candidate = _bits2int(t, n)
        if 1 <= candidate < n:
            yield candidate
        k = mac(k, v + b"\x00")
        v = mac(k, v)


def encode_signature(r: int, s: int) -> bytes:
    return asn1.sequence(asn1.integer(r), asn1.integer(s))


def max_signature_size(c: Curve) -> int:
    """The longest DER (r, s) on curve ``c``: both as long as the order allows."""
    return len(encode_signature(c.n - 1 | 1 << (c.n.bit_length() - 1), c.n - 1))


def normalize_signature(c: Curve, signature: bytes) -> bytes:
    """A signature as DER: DER is kept, and r ‖ s, as tokens give it, is encoded."""
    if _decode_signature(signature) is not None:
        return signature
    if len(signature) == 2 * c.size:
        return encode_signature(int.from_bytes(signature[:c.size], "big"), int.from_bytes(signature[c.size:], "big"))
    raise ValueError("the ECDSA signature is neither DER nor r and s")


def _decode_signature(signature: bytes) -> tuple[int, int] | None:
    try:
        node = asn1.parse(signature)
        if node.tag != asn1.SEQUENCE or node.raw != signature or len(node.children()) != 2:
            return None
        r, s = (node.child(i, asn1.INTEGER).to_int() for i in range(2))
        return r, s
    except (Asn1Error, IndexError):
        return None


def verify(c: Curve, point: tuple[int, int], digest: str, message: bytes, signature: bytes) -> bool:
    """ECDSA verification (SEC 1, 4.1.4) of a DER signature."""
    decoded = _decode_signature(signature)
    if decoded is None:
        return False
    r, s = decoded
    if not (0 < r < c.n and 0 < s < c.n):
        return False
    e = _bits2int(hashlib.new(_HASHLIB[digest], message).digest(), c.n)
    w = pow(s, -1, c.n)
    bits = c.n.bit_length()
    total = _add(c, _multiply(c, e * w % c.n, _generator(c), bits),
                 _multiply(c, r * w % c.n, (point[0], point[1], 1), bits))
    affine = _affine(c, total)
    return affine is not None and affine[0] % c.n == r
