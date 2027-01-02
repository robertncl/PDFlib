"""SLH-DSA, the stateless hash-based digital signature standard (FIPS 205), whose
safety rests on that of hash functions alone: signing and verifying.

Signing with one of the sets for small signatures (128s, 192s, 256s) takes
millions of hashes, which is some seconds in Python.
"""

from __future__ import annotations

import hashlib
import hmac
from dataclasses import dataclass
from struct import Struct
from typing import Callable

_WOTS_HASH, _WOTS_PK, _TREE, _FORS_TREE, _FORS_ROOTS, _WOTS_PRF, _FORS_PRF = range(7)
_WORDS = Struct(">III").pack


@dataclass(frozen=True)
class Parameters:
    """A parameter set (Table 2)."""

    name: str
    oid: str
    n: int
    h: int
    d: int
    a: int
    k: int
    m: int

    @property
    def shake(self) -> bool:
        return "SHAKE" in self.name

    @property
    def chains(self) -> int:
        return 2 * self.n + 3

    @property
    def public_size(self) -> int:
        return 2 * self.n

    @property
    def private_size(self) -> int:
        return 4 * self.n

    @property
    def signature_size(self) -> int:
        return (1 + self.k * (1 + self.a) + self.h + self.d * self.chains) * self.n


_SHAPES = (("128s", 16, 63, 7, 12, 14, 30), ("128f", 16, 66, 22, 6, 33, 34), ("192s", 24, 63, 7, 14, 17, 39),
           ("192f", 24, 66, 22, 8, 33, 42), ("256s", 32, 64, 8, 14, 22, 47), ("256f", 32, 68, 17, 9, 35, 49))
SETS = tuple(Parameters(f"SLH-DSA-{family}-{shape[0]}", f"2.16.840.1.101.3.4.3.{first + i}", *shape[1:])
             for family, first in (("SHA2", 20), ("SHAKE", 26)) for i, shape in enumerate(_SHAPES))


def _mgf1(name: str, seed: bytes, size: int) -> bytes:
    out = b""
    counter = 0
    while len(out) < size:
        out += hashlib.new(name, seed + counter.to_bytes(4, "big")).digest()
        counter += 1
    return out[:size]


class _Hashes:
    """The functions of section 11, for one public seed. Addresses are made of a head (layer and tree),
    a type and three words (4.2), in the short form for SHA-2 (11.2)."""

    def __init__(self, p: Parameters, seed: bytes) -> None:
        self.p = p
        self.seed = seed
        n = p.n
        self.short: Callable[[bytes], bytes]  # F and PRF
        self.long: Callable[[bytes], bytes]  # H and T
        if p.shake:
            shake = hashlib.shake_256(seed)

            def hashed(data: bytes) -> bytes:
                h = shake.copy()
                h.update(data)
                return h.digest(n)

            self.short = self.long = hashed
            self.types = [i.to_bytes(4, "big") for i in range(7)]
            return
        first = hashlib.sha256(seed + bytes(64 - n))
        second = first if n == 16 else hashlib.sha512(seed + bytes(128 - n))

        def short(data: bytes) -> bytes:
            h = first.copy()
            h.update(data)
            return h.digest()[:n]

        def long(data: bytes) -> bytes:
            h = second.copy()
            h.update(data)
            return h.digest()[:n]

        self.short, self.long = short, long
        self.types = [bytes((i,)) for i in range(7)]

    def head(self, layer: int, tree: int) -> bytes:
        if self.p.shake:
            return layer.to_bytes(4, "big") + tree.to_bytes(12, "big")
        return bytes((layer,)) + tree.to_bytes(8, "big")

    def message(self, r: bytes, root: bytes, data: bytes) -> tuple[bytes, int, int]:
        """The message's digest: for the FORS trees, and the tree and leaf of the hypertree
        (Algorithm 19, lines 6 to 10)."""
        p = self.p
        if p.shake:
            digest = hashlib.shake_256(r + self.seed + root + data).digest(p.m)
        else:
            name = "sha256" if p.n == 16 else "sha512"
            inner = hashlib.new(name, r + self.seed + root + data).digest()
            digest = _mgf1(name, r + self.seed + inner, p.m)
        height = p.h // p.d
        first = (p.k * p.a + 7) // 8
        second = first + (p.h - height + 7) // 8
        return (digest[:first], int.from_bytes(digest[first:second], "big") % (1 << p.h - height),
                int.from_bytes(digest[second:], "big") % (1 << height))

    def chain(self, x: bytes, start: int, end: int, head: bytes, leaf: int, i: int) -> bytes:
        """chain (Algorithm 5): ``head`` has the type too."""
        for j in range(start, end):
            x = self.short(head + _WORDS(leaf, i, j) + x)
        return x

    def climb(self, node: bytes, path: bytes, height: int, head: bytes, pair: int, index: int, first: int) -> bytes:
        """The root of a tree, from a leaf and the nodes beside the way up; ``first`` is the number of the
        tree's first leaf."""
        n = self.p.n
        index += first
        for j in range(height):
            beside = path[j * n:(j + 1) * n]
            pairing = beside + node if index & 1 else node + beside
            index >>= 1
            node = self.long(head + _WORDS(pair, j + 1, index) + pairing)
        return node


def _digits(data: bytes, bits: int, count: int) -> list[int]:
    """base_2b (Algorithm 4)."""
    n = int.from_bytes(data, "big")
    total = 8 * len(data)
    return [n >> total - bits * (i + 1) & (1 << bits) - 1 for i in range(count)]


def _steps(p: Parameters, message: bytes) -> list[int]:
    """How far along each chain the signature of ``message`` is (Algorithm 7, lines 1 to 7)."""
    digits = _digits(message, 4, 2 * p.n)
    checksum = 15 * len(digits) - sum(digits)
    return [*digits, checksum >> 8, checksum >> 4 & 15, checksum & 15]


def verify_internal(p: Parameters, public: bytes, message: bytes, signature: bytes) -> bool:
    """slh_verify_internal (Algorithm 20)."""
    n = p.n
    if len(public) != p.public_size or len(signature) != p.signature_size:
        return False
    hashes = _Hashes(p, public[:n])
    digest, tree, leaf = hashes.message(signature[:n], public[n:], message)
    at = n
    # The FORS public key (Algorithm 17).
    head = hashes.head(0, tree)
    trees = head + hashes.types[_FORS_TREE]
    roots = b""
    for i, index in enumerate(_digits(digest, p.a, p.k)):
        first = i << p.a
        node = hashes.short(trees + _WORDS(leaf, 0, first + index) + signature[at:at + n])
        roots += hashes.climb(node, signature[at + n:at + (p.a + 1) * n], p.a, trees, leaf, index, first)
        at += (p.a + 1) * n
    node = hashes.long(head + hashes.types[_FORS_ROOTS] + _WORDS(leaf, 0, 0) + roots)
    # The hypertree (Algorithms 13, 11 and 8).
    height = p.h // p.d
    for layer in range(p.d):
        head = hashes.head(layer, tree)
        ends = b""
        for i, step in enumerate(_steps(p, node)):
            ends += hashes.chain(signature[at:at + n], step, 15, head + hashes.types[_WOTS_HASH], leaf, i)
            at += n
        node = hashes.long(head + hashes.types[_WOTS_PK] + _WORDS(leaf, 0, 0) + ends)
        node = hashes.climb(node, signature[at:at + height * n], height, head + hashes.types[_TREE], 0, leaf, 0)
        at += height * n
        leaf = tree & (1 << height) - 1
        tree >>= height
    return node == public[n:]


def _tree(hashes: _Hashes, leaves: list[bytes], head: bytes, pair: int, first: int,
          index: int) -> tuple[bytes, bytes]:
    """A tree's root, and the nodes beside the way from the leaf ``index`` to it."""
    path = b""
    height = 0
    while len(leaves) > 1:
        path += leaves[index ^ 1]
        height += 1
        first >>= 1
        index >>= 1
        leaves = [hashes.long(head + _WORDS(pair, height, first + i) + leaves[2 * i] + leaves[2 * i + 1])
                  for i in range(len(leaves) // 2)]
    return leaves[0], path


def _xmss(hashes: _Hashes, secret: bytes, layer: int, tree: int, leaf: int, message: bytes) -> tuple[bytes, bytes]:
    """The root of a tree of the hypertree, and the signature of ``message`` with its key ``leaf``
    (Algorithms 6, 7, 9 and 10)."""
    p = hashes.p
    head = hashes.head(layer, tree)
    chained, prf = head + hashes.types[_WOTS_HASH], head + hashes.types[_WOTS_PRF]
    steps = _steps(p, message)
    signature = b""
    leaves = []
    for pair in range(1 << p.h // p.d):
        ends = b""
        for i in range(p.chains):
            x = hashes.short(prf + _WORDS(pair, i, 0) + secret)
            done = 0
            if pair == leaf:
                done = steps[i]
                x = hashes.chain(x, 0, done, chained, pair, i)
                signature += x
            ends += hashes.chain(x, done, 15, chained, pair, i)
        leaves.append(hashes.long(head + hashes.types[_WOTS_PK] + _WORDS(pair, 0, 0) + ends))
    root, path = _tree(hashes, leaves, head + hashes.types[_TREE], 0, 0, leaf)
    return root, signature + path


def sign_internal(p: Parameters, private: bytes, message: bytes, random: bytes | None) -> bytes:
    """slh_sign_internal (Algorithm 19). ``random`` is n bytes, or None to sign without."""
    n = p.n
    secret, prf, seed, root = (private[i:i + n] for i in range(0, 4 * n, n))
    hashes = _Hashes(p, seed)
    data = (random if random is not None else seed) + message
    if p.shake:
        r = hashlib.shake_256(prf + data).digest(n)
    else:
        r = hmac.new(prf, data, "sha256" if n == 16 else "sha512").digest()[:n]
    digest, tree, leaf = hashes.message(r, root, message)
    out = r
    # FORS (Algorithms 14 to 17).
    head = hashes.head(0, tree)
    trees, secrets = head + hashes.types[_FORS_TREE], head + hashes.types[_FORS_PRF]
    roots = b""
    for i, index in enumerate(_digits(digest, p.a, p.k)):
        first = i << p.a
        values = [hashes.short(secrets + _WORDS(leaf, 0, j) + secret) for j in range(first, first + (1 << p.a))]
        leaves = [hashes.short(trees + _WORDS(leaf, 0, first + j) + x) for j, x in enumerate(values)]
        top, path = _tree(hashes, leaves, trees, leaf, first, index)
        out += values[index] + path
        roots += top
    node = hashes.long(head + hashes.types[_FORS_ROOTS] + _WORDS(leaf, 0, 0) + roots)
    # The hypertree (Algorithm 12).
    height = p.h // p.d
    for layer in range(p.d):
        node, signature = _xmss(hashes, secret, layer, tree, leaf, node)
        out += signature
        leaf = tree & (1 << height) - 1
        tree >>= height
    return out


def sign(p: Parameters, private: bytes, message: bytes, random: bytes | None) -> bytes:
    """slh_sign (Algorithm 22), without a context."""
    return sign_internal(p, private, b"\0\0" + message, random)


def verify(p: Parameters, public: bytes, message: bytes, signature: bytes) -> bool:
    """slh_verify (Algorithm 24), without a context."""
    return verify_internal(p, public, b"\0\0" + message, signature)
