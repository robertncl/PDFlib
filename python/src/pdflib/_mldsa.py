"""ML-DSA, the module-lattice-based digital signature standard (FIPS 204), which
quantum computers are not expected to break: keys, signing and verifying.

Polynomials are lists of 256 numbers modulo ``_Q``. Products are made of their
transforms (7.5). As the other private keys of this library, the key must not
be used where others can measure how long signing takes.
"""

from __future__ import annotations

from dataclasses import dataclass
from hashlib import shake_128, shake_256

_Q = 8380417
_D = 13  # bits dropped from t


@dataclass(frozen=True)
class Parameters:
    """A parameter set (Table 1)."""

    name: str
    oid: str
    k: int
    l: int  # noqa: E741
    eta: int
    tau: int
    strength: int  # lambda
    gamma1: int
    gamma2: int
    omega: int

    @property
    def beta(self) -> int:
        return self.tau * self.eta

    @property
    def public_size(self) -> int:
        return 32 + 320 * self.k

    @property
    def private_size(self) -> int:
        return 128 + 32 * ((self.k + self.l) * (2 * self.eta).bit_length() + _D * self.k)

    @property
    def signature_size(self) -> int:
        return self.strength // 4 + 32 * self.l * self.gamma1.bit_length() + self.omega + self.k


SETS = (
    Parameters("ML-DSA-44", "2.16.840.1.101.3.4.3.17", 4, 4, 2, 39, 128, 1 << 17, (_Q - 1) // 88, 80),
    Parameters("ML-DSA-65", "2.16.840.1.101.3.4.3.18", 6, 5, 4, 49, 192, 1 << 19, (_Q - 1) // 32, 55),
    Parameters("ML-DSA-87", "2.16.840.1.101.3.4.3.19", 8, 7, 2, 60, 256, 1 << 19, (_Q - 1) // 32, 75),
)
_ZETAS = [pow(1753, int(f"{i:08b}"[::-1], 2), _Q) for i in range(256)]


def _ntt(w: list[int]) -> list[int]:
    """NTT (Algorithm 41). The numbers can be negative."""
    w = list(w)
    m = 0
    length = 128
    while length:
        for start in range(0, 256, 2 * length):
            m += 1
            z = _ZETAS[m]
            for j in range(start, start + length):
                t = z * w[j + length] % _Q
                w[j + length] = w[j] - t
                w[j] += t
        length //= 2
    return [x % _Q for x in w]


def _inverse_ntt(w: list[int]) -> list[int]:
    """The inverse of the NTT (Algorithm 42)."""
    w = list(w)
    m = 256
    length = 1
    while length < 256:
        for start in range(0, 256, 2 * length):
            m -= 1
            z = _ZETAS[m]
            for j in range(start, start + length):
                t = w[j]
                u = w[j + length]
                w[j] = t + u
                w[j + length] = z * (u - t) % _Q
        length *= 2
    return [x * 8347681 % _Q for x in w]


def _pack(w: list[int], bits: int) -> bytes:
    """SimpleBitPack (Algorithm 16)."""
    n = 0
    for x in reversed(w):
        n = n << bits | x
    return n.to_bytes(32 * bits, "little")


def _unpack(data: bytes, bits: int) -> list[int]:
    """SimpleBitUnpack (Algorithm 18)."""
    mask = (1 << bits) - 1
    out = []
    for i in range(0, 32 * bits, bits):  # eight numbers in each part
        n = int.from_bytes(data[i:i + bits], "little")
        for _ in range(8):
            out.append(n & mask)
            n >>= bits
    return out


def _centered(x: int) -> int:
    """x mod± q, with x from 0 to q - 1."""
    return x - _Q if x > _Q // 2 else x


def _norm(vector: list[list[int]]) -> int:
    return max(max(abs(_centered(x)) for x in w) for w in vector)


def _decompose(r: int, gamma2: int) -> tuple[int, int]:
    """Decompose (Algorithm 36), of r from 0 to q - 1."""
    low = r % (2 * gamma2)
    if low > gamma2:
        low -= 2 * gamma2
    if r - low == _Q - 1:
        return 0, low - 1
    return (r - low) // (2 * gamma2), low


def _sample_in_ball(p: Parameters, seed: bytes) -> list[int]:
    """SampleInBall (Algorithm 29)."""
    c = [0] * 256
    size = 256
    stream = shake_256(seed).digest(size)
    signs = int.from_bytes(stream[:8], "little")
    at = 8
    for i in range(256 - p.tau, 256):
        while True:
            if at == size:
                size *= 2
                stream = shake_256(seed).digest(size)
            j = stream[at]
            at += 1
            if j <= i:
                break
        c[i] = c[j]
        c[j] = -1 if signs & 1 else 1
        signs >>= 1
    return c


def _matrix(p: Parameters, rho: bytes) -> list[list[list[int]]]:
    """ExpandA and RejNTTPoly (Algorithms 32 and 30)."""
    out = []
    for r in range(p.k):
        row = []
        for s in range(p.l):
            h = shake_128(rho + bytes((s, r)))
            size = 840
            while True:
                data = h.digest(size)
                found = [z for z in (data[i] | data[i + 1] << 8 | (data[i + 2] & 0x7F) << 16
                                     for i in range(0, size, 3)) if z < _Q]
                if len(found) >= 256:
                    break
                size *= 2
            row.append(found[:256])
        out.append(row)
    return out


def _bounded(p: Parameters, seed: bytes) -> list[int]:
    """RejBoundedPoly (Algorithm 31)."""
    h = shake_256(seed)
    size = 256
    while True:
        out = []
        for byte in h.digest(size):
            for z in (byte & 15, byte >> 4):
                if p.eta == 2 and z < 15:
                    out.append(2 - z % 5)
                elif p.eta == 4 and z < 9:
                    out.append(4 - z)
        if len(out) >= 256:
            return out[:256]
        size *= 2


def _product(matrix: list[list[list[int]]], vector: list[list[int]]) -> list[list[int]]:
    """The matrix times the vector, all transformed (Algorithm 48)."""
    out = []
    for row in matrix:
        total = [0] * 256
        for a, b in zip(row, vector):
            total = [t + x * y for t, x, y in zip(total, a, b)]
        out.append([t % _Q for t in total])
    return out


def _times(c: list[int], vector: list[list[int]]) -> list[list[int]]:
    """A transformed polynomial times each of a transformed vector, not transformed any more."""
    return [_inverse_ntt([x * y % _Q for x, y in zip(c, w)]) for w in vector]


def _w1_bytes(p: Parameters, w1: list[list[int]]) -> bytes:
    """w1Encode (Algorithm 28)."""
    bits = ((_Q - 1) // (2 * p.gamma2) - 1).bit_length()
    return b"".join(_pack(w, bits) for w in w1)


def _hints(p: Parameters, data: bytes) -> list[list[int]] | None:
    """HintBitUnpack (Algorithm 21): the places of the ones in each polynomial."""
    out = []
    index = 0
    for end in data[p.omega:]:
        if end < index or end > p.omega:
            return None
        places = list(data[index:end])
        if any(a >= b for a, b in zip(places, places[1:])):
            return None
        out.append(places)
        index = end
    return None if any(data[index:p.omega]) else out


def generate(p: Parameters, seed: bytes) -> tuple[bytes, bytes]:
    """The public and the private key that a seed of 32 bytes makes (Algorithm 6)."""
    expanded = shake_256(seed + bytes((p.k, p.l))).digest(128)
    s = [_bounded(p, expanded[32:96] + i.to_bytes(2, "little")) for i in range(p.l + p.k)]
    return _keys(p, expanded[:32], expanded[96:], s)


def _keys(p: Parameters, rho: bytes, key: bytes, s: list[list[int]]) -> tuple[bytes, bytes]:
    """The keys of these parts (Algorithm 6 from line 5); ``s`` is s1 and s2."""
    t = [[(x + y) % _Q for x, y in zip(_inverse_ntt(w), e)]
         for w, e in zip(_product(_matrix(p, rho), [_ntt(w) for w in s[:p.l]]), s[p.l:])]
    half = 1 << _D - 1
    t1 = [[x + half - 1 >> _D for x in w] for w in t]
    public = rho + b"".join(_pack(w, 23 - _D) for w in t1)
    bits = (2 * p.eta).bit_length()
    private = rho + key + shake_256(public).digest(64) + b"".join(_pack([p.eta - x for x in w], bits) for w in s)
    for w, high in zip(t, t1):
        private += _pack([half - (x - (y << _D)) for x, y in zip(w, high)], _D)
    return public, private


def public_key(p: Parameters, private: bytes) -> bytes:
    """The public key that belongs to a private key."""
    rho, key, _, s1, s2, _ = _private_parts(p, private)
    public, same = _keys(p, rho, key, s1 + s2)
    if same != private or any(abs(x) > p.eta for w in s1 + s2 for x in w):
        raise ValueError("the private key is not consistent")
    return public


def _private_parts(p: Parameters, data: bytes) -> tuple[bytes, bytes, bytes, list, list, list]:
    """skDecode (Algorithm 25)."""
    size = 32 * (2 * p.eta).bit_length()
    at = 128
    s = []
    for _ in range(p.l + p.k):
        s.append([p.eta - x for x in _unpack(data[at:at + size], size // 32)])
        at += size
    t0 = []
    for _ in range(p.k):
        t0.append([(1 << _D - 1) - x for x in _unpack(data[at:at + 32 * _D], _D)])
        at += 32 * _D
    return data[:32], data[32:64], data[64:128], s[:p.l], s[p.l:], t0


def sign_internal(p: Parameters, private: bytes, formatted: bytes, random: bytes) -> bytes:
    """ML-DSA.Sign_internal (Algorithm 7). ``random`` is 32 bytes, zeros to sign without."""
    rho, key, tr, s1, s2, t0 = _private_parts(p, private)
    s1, s2, t0 = ([_ntt(w) for w in v] for v in (s1, s2, t0))
    matrix = _matrix(p, rho)
    mu = shake_256(tr + formatted).digest(64)
    rho2 = shake_256(key + random + mu).digest(64)
    bits = p.gamma1.bit_length()
    kappa = 0
    while True:
        y = [[p.gamma1 - x for x in _unpack(
            shake_256(rho2 + (kappa + r).to_bytes(2, "little")).digest(32 * bits), bits)] for r in range(p.l)]
        kappa += p.l
        w = [_inverse_ntt(v) for v in _product(matrix, [_ntt(v) for v in y])]
        w1 = [[_decompose(x, p.gamma2)[0] for x in v] for v in w]
        challenge = shake_256(mu + _w1_bytes(p, w1)).digest(p.strength // 4)
        c = _ntt(_sample_in_ball(p, challenge))
        z = [[(a + b) % _Q for a, b in zip(v, u)] for v, u in zip(y, _times(c, s1))]
        rest = [[(a - b) % _Q for a, b in zip(v, u)] for v, u in zip(w, _times(c, s2))]
        low = max(abs(_decompose(x, p.gamma2)[1]) for v in rest for x in v)
        if _norm(z) >= p.gamma1 - p.beta or low >= p.gamma2 - p.beta:
            continue
        ct0 = _times(c, t0)
        hints = [[i for i, (a, b, high) in enumerate(zip(v, u, h)) if _decompose((a + b) % _Q, p.gamma2)[0]
                  != _decompose(a, p.gamma2)[0]] for v, u, h in zip(rest, ct0, w1)]
        if _norm(ct0) < p.gamma2 and sum(map(len, hints)) <= p.omega:
            break
    out = challenge + b"".join(_pack([p.gamma1 - _centered(x) for x in v], bits) for v in z)
    places = bytes(i for v in hints for i in v)
    ends = []
    for v in hints:
        ends.append((ends[-1] if ends else 0) + len(v))
    return out + places.ljust(p.omega, b"\0") + bytes(ends)


def verify_internal(p: Parameters, public: bytes, formatted: bytes, signature: bytes) -> bool:
    """ML-DSA.Verify_internal (Algorithm 8)."""
    if len(public) != p.public_size or len(signature) != p.signature_size:
        return False
    at = p.strength // 4
    challenge = signature[:at]
    bits = p.gamma1.bit_length()
    z = []
    for _ in range(p.l):
        z.append([p.gamma1 - x for x in _unpack(signature[at:at + 32 * bits], bits)])
        at += 32 * bits
    hints = _hints(p, signature[at:])
    if hints is None or max(abs(x) for v in z for x in v) >= p.gamma1 - p.beta:
        return False
    t1 = [_ntt([x << _D for x in _unpack(public[i:i + 320], 10)]) for i in range(32, len(public), 320)]
    mu = shake_256(shake_256(public).digest(64) + formatted).digest(64)
    c = _ntt(_sample_in_ball(p, challenge))
    steps = (_Q - 1) // (2 * p.gamma2)
    w1 = []
    for product, t, places in zip(_product(_matrix(p, public[:32]), [_ntt(v) for v in z]), t1, hints):
        parts = [_decompose(x, p.gamma2) for x in
                 _inverse_ntt([(a - b * d) % _Q for a, b, d in zip(product, c, t)])]
        high = [x for x, _ in parts]
        for i in places:  # UseHint (Algorithm 40)
            high[i] = (high[i] + (1 if parts[i][1] > 0 else -1)) % steps
        w1.append(high)
    return shake_256(mu + _w1_bytes(p, w1)).digest(len(challenge)) == challenge


def sign(p: Parameters, private: bytes, message: bytes, random: bytes) -> bytes:
    """ML-DSA.Sign (Algorithm 2), without a context."""
    return sign_internal(p, private, b"\0\0" + message, random)


def verify(p: Parameters, public: bytes, message: bytes, signature: bytes) -> bool:
    """ML-DSA.Verify (Algorithm 3), without a context."""
    return verify_internal(p, public, b"\0\0" + message, signature)
