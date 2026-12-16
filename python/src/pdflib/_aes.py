"""AES (FIPS-197) in pure Python, for the standard security handler.

Python's standard library has no AES. This is the table-driven form of the
cipher: four 256-entry tables combine SubBytes, ShiftRows and MixColumns, and
decryption uses the "equivalent inverse cipher" (FIPS-197, 5.3.5). The tables
are computed at import from the field arithmetic rather than typed in.

It runs at about 1 MB a second, so when the optional ``cryptography`` package
is installed (``pip install pdflib[fast]``), CBC encryption and decryption use
it instead: a hundred times faster or more, and with the same results. Set
:data:`use_backend` to False to always use the code here.
"""

from __future__ import annotations

try:  # optional: a compiled AES
    from cryptography.hazmat.primitives.ciphers import Cipher as _Cipher
    from cryptography.hazmat.primitives.ciphers import algorithms as _algorithms
    from cryptography.hazmat.primitives.ciphers import modes as _modes
except ImportError:  # pragma: no cover - depends on the environment
    _Cipher = None

__all__ = ["AES", "cbc_encrypt", "cbc_decrypt", "use_backend"]

#: Whether CBC uses the ``cryptography`` package when it is installed.
use_backend: bool = _Cipher is not None


def _xtime(a: int) -> int:
    a <<= 1
    return a ^ 0x11B if a & 0x100 else a


def _mul(a: int, b: int) -> int:
    result = 0
    while b:
        if b & 1:
            result ^= a
        a = _xtime(a)
        b >>= 1
    return result


def _tables():
    exp = [0] * 255
    log = [0] * 256
    x = 1
    for i in range(255):  # 3 generates the multiplicative group of GF(2^8)
        exp[i] = x
        log[x] = i
        x ^= _xtime(x)
    sbox = [0] * 256
    for a in range(256):
        b = exp[(255 - log[a]) % 255] if a else 0  # multiplicative inverse
        s = b
        for shift in range(1, 5):
            s ^= ((b << shift) | (b >> (8 - shift))) & 0xFF
        sbox[a] = s ^ 0x63
    inv = [0] * 256
    for a, s in enumerate(sbox):
        inv[s] = a

    def rotations(t0):
        t1 = [((w >> 8) | (w << 24)) & 0xFFFFFFFF for w in t0]
        t2 = [((w >> 16) | (w << 16)) & 0xFFFFFFFF for w in t0]
        t3 = [((w >> 24) | (w << 8)) & 0xFFFFFFFF for w in t0]
        return t0, t1, t2, t3

    te = rotations([(_mul(s, 2) << 24) | (s << 16) | (s << 8) | _mul(s, 3) for s in sbox])
    td = rotations([(_mul(s, 14) << 24) | (_mul(s, 9) << 16) | (_mul(s, 13) << 8) | _mul(s, 11) for s in inv])
    return sbox, inv, te, td


_SBOX, _INV, (_TE0, _TE1, _TE2, _TE3), (_TD0, _TD1, _TD2, _TD3) = _tables()


class AES:
    """One AES key (16, 24 or 32 bytes), for encrypting and decrypting 16-byte blocks."""

    def __init__(self, key: bytes) -> None:
        if len(key) not in (16, 24, 32):
            raise ValueError("an AES key is 16, 24 or 32 bytes")
        nk = len(key) // 4
        self.rounds = nk + 6
        w = [int.from_bytes(key[4 * i : 4 * i + 4], "big") for i in range(nk)]
        rcon = 1
        s = _SBOX
        for i in range(nk, 4 * (self.rounds + 1)):
            t = w[i - 1]
            if i % nk == 0:
                t = ((s[(t >> 16) & 255] << 24) | (s[(t >> 8) & 255] << 16) | (s[t & 255] << 8) | s[t >> 24]) ^ (rcon << 24)
                rcon = _xtime(rcon)
            elif nk > 6 and i % nk == 4:
                t = (s[t >> 24] << 24) | (s[(t >> 16) & 255] << 16) | (s[(t >> 8) & 255] << 8) | s[t & 255]
            w.append(w[i - nk] ^ t)
        self._enc = w
        # Decryption keys: in reverse round order, with InvMixColumns applied to
        # the middle rounds (Td after S-box cancels the inverse S-box in Td).
        dec = []
        for r in range(self.rounds, -1, -1):
            words = w[4 * r : 4 * r + 4]
            if 0 < r < self.rounds:
                words = [_TD0[s[x >> 24]] ^ _TD1[s[(x >> 16) & 255]] ^ _TD2[s[(x >> 8) & 255]] ^ _TD3[s[x & 255]]
                         for x in words]
            dec.extend(words)
        self._dec = dec

    def encrypt_block(self, block: bytes) -> bytes:
        k = self._enc
        s0 = int.from_bytes(block[0:4], "big") ^ k[0]
        s1 = int.from_bytes(block[4:8], "big") ^ k[1]
        s2 = int.from_bytes(block[8:12], "big") ^ k[2]
        s3 = int.from_bytes(block[12:16], "big") ^ k[3]
        te0, te1, te2, te3 = _TE0, _TE1, _TE2, _TE3
        i = 4
        for _ in range(self.rounds - 1):
            s0, s1, s2, s3 = (
                te0[s0 >> 24] ^ te1[(s1 >> 16) & 255] ^ te2[(s2 >> 8) & 255] ^ te3[s3 & 255] ^ k[i],
                te0[s1 >> 24] ^ te1[(s2 >> 16) & 255] ^ te2[(s3 >> 8) & 255] ^ te3[s0 & 255] ^ k[i + 1],
                te0[s2 >> 24] ^ te1[(s3 >> 16) & 255] ^ te2[(s0 >> 8) & 255] ^ te3[s1 & 255] ^ k[i + 2],
                te0[s3 >> 24] ^ te1[(s0 >> 16) & 255] ^ te2[(s1 >> 8) & 255] ^ te3[s2 & 255] ^ k[i + 3],
            )
            i += 4
        s = _SBOX
        return b"".join(w.to_bytes(4, "big") for w in (
            ((s[s0 >> 24] << 24) | (s[(s1 >> 16) & 255] << 16) | (s[(s2 >> 8) & 255] << 8) | s[s3 & 255]) ^ k[i],
            ((s[s1 >> 24] << 24) | (s[(s2 >> 16) & 255] << 16) | (s[(s3 >> 8) & 255] << 8) | s[s0 & 255]) ^ k[i + 1],
            ((s[s2 >> 24] << 24) | (s[(s3 >> 16) & 255] << 16) | (s[(s0 >> 8) & 255] << 8) | s[s1 & 255]) ^ k[i + 2],
            ((s[s3 >> 24] << 24) | (s[(s0 >> 16) & 255] << 16) | (s[(s1 >> 8) & 255] << 8) | s[s2 & 255]) ^ k[i + 3],
        ))

    def decrypt_block(self, block: bytes) -> bytes:
        k = self._dec
        s0 = int.from_bytes(block[0:4], "big") ^ k[0]
        s1 = int.from_bytes(block[4:8], "big") ^ k[1]
        s2 = int.from_bytes(block[8:12], "big") ^ k[2]
        s3 = int.from_bytes(block[12:16], "big") ^ k[3]
        td0, td1, td2, td3 = _TD0, _TD1, _TD2, _TD3
        i = 4
        for _ in range(self.rounds - 1):
            s0, s1, s2, s3 = (
                td0[s0 >> 24] ^ td1[(s3 >> 16) & 255] ^ td2[(s2 >> 8) & 255] ^ td3[s1 & 255] ^ k[i],
                td0[s1 >> 24] ^ td1[(s0 >> 16) & 255] ^ td2[(s3 >> 8) & 255] ^ td3[s2 & 255] ^ k[i + 1],
                td0[s2 >> 24] ^ td1[(s1 >> 16) & 255] ^ td2[(s0 >> 8) & 255] ^ td3[s3 & 255] ^ k[i + 2],
                td0[s3 >> 24] ^ td1[(s2 >> 16) & 255] ^ td2[(s1 >> 8) & 255] ^ td3[s0 & 255] ^ k[i + 3],
            )
            i += 4
        v = _INV
        return b"".join(w.to_bytes(4, "big") for w in (
            ((v[s0 >> 24] << 24) | (v[(s3 >> 16) & 255] << 16) | (v[(s2 >> 8) & 255] << 8) | v[s1 & 255]) ^ k[i],
            ((v[s1 >> 24] << 24) | (v[(s0 >> 16) & 255] << 16) | (v[(s3 >> 8) & 255] << 8) | v[s2 & 255]) ^ k[i + 1],
            ((v[s2 >> 24] << 24) | (v[(s1 >> 16) & 255] << 16) | (v[(s0 >> 8) & 255] << 8) | v[s3 & 255]) ^ k[i + 2],
            ((v[s3 >> 24] << 24) | (v[(s2 >> 16) & 255] << 16) | (v[(s1 >> 8) & 255] << 8) | v[s0 & 255]) ^ k[i + 3],
        ))


def _backend(key: bytes, iv: bytes):
    if not use_backend or _Cipher is None:
        return None
    if len(key) not in (16, 24, 32):
        raise ValueError("an AES key is 16, 24 or 32 bytes")
    return _Cipher(_algorithms.AES(key), _modes.CBC(iv))


def cbc_encrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    """CBC mode without padding; ``data`` must be a multiple of 16 bytes."""
    if len(data) % 16:
        raise ValueError("CBC data must be a multiple of 16 bytes")
    backend = _backend(key, iv)
    if backend is not None:
        encryptor = backend.encryptor()
        return encryptor.update(data) + encryptor.finalize()
    cipher = AES(key)
    out = bytearray()
    previous = int.from_bytes(iv, "big")
    encrypt = cipher.encrypt_block
    for i in range(0, len(data), 16):
        block = encrypt((int.from_bytes(data[i : i + 16], "big") ^ previous).to_bytes(16, "big"))
        out += block
        previous = int.from_bytes(block, "big")
    return bytes(out)


def cbc_decrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    """CBC mode without padding; ``data`` must be a multiple of 16 bytes."""
    if len(data) % 16:
        raise ValueError("CBC data must be a multiple of 16 bytes")
    backend = _backend(key, iv)
    if backend is not None:
        decryptor = backend.decryptor()
        return decryptor.update(data) + decryptor.finalize()
    cipher = AES(key)
    out = bytearray()
    previous = int.from_bytes(iv, "big")
    decrypt = cipher.decrypt_block
    for i in range(0, len(data), 16):
        block = data[i : i + 16]
        out += (int.from_bytes(decrypt(block), "big") ^ previous).to_bytes(16, "big")
        previous = int.from_bytes(block, "big")
    return bytes(out)
