"""A small DER encoder and BER decoder (ITU-T X.690), enough for the keys,
certificates and CMS messages of PDF signatures."""

from __future__ import annotations

import base64
import re

SEQUENCE = 0x30
SET = 0x31
INTEGER = 0x02
BIT_STRING = 0x03
OCTET_STRING = 0x04
NULL_TAG = 0x05
OID = 0x06

_MAX_DEPTH = 64
_MAX_PARTS = 100_000  # of one element
_MAX_OID = 128  # bytes; a number made from a UUID takes 19


class Asn1Error(ValueError):
    """The data is not the ASN.1 structure expected."""


# -- encoding --------------------------------------------------------------------


def tlv(tag: int, content: bytes) -> bytes:
    """One element: tag, definite length, content."""
    n = len(content)
    if n < 0x80:
        length = bytes([n])
    else:
        digits = n.to_bytes((n.bit_length() + 7) // 8, "big")
        length = bytes([0x80 | len(digits)]) + digits
    return bytes([tag]) + length + content


def sequence(*items: bytes) -> bytes:
    return tlv(SEQUENCE, b"".join(items))


def set_of(*items: bytes) -> bytes:
    return tlv(SET, sorted_content(items))


def sorted_content(items) -> bytes:
    """The elements of a SET OF in DER order: ascending as octet strings (11.6)."""
    return b"".join(sorted(items))


def integer(value: int) -> bytes:
    return tlv(INTEGER, value.to_bytes(value.bit_length() // 8 + 1, "big", signed=True))


def octets(value: bytes) -> bytes:
    return tlv(OCTET_STRING, value)


def null() -> bytes:
    return b"\x05\x00"


def oid(dotted: str) -> bytes:
    arcs = [int(a) for a in dotted.split(".")]
    out = bytearray()
    for arc in [arcs[0] * 40 + arcs[1], *arcs[2:]]:
        chunk = [arc & 0x7F]
        arc >>= 7
        while arc:
            chunk.append(0x80 | (arc & 0x7F))
            arc >>= 7
        out += bytes(reversed(chunk))
    return tlv(OID, bytes(out))


# -- decoding --------------------------------------------------------------------


class Node:
    """One decoded element. ``raw`` is its whole encoding, ``content`` what is
    inside. Its parts are decoded when they are asked for."""

    __slots__ = ("tag", "_data", "_start", "_inside", "_outside", "_end", "_depth", "_children")

    def __init__(self, tag: int, data: bytes, bounds: tuple[int, int, int, int], depth: int,
                 children: list[Node] | None) -> None:
        self.tag = tag
        self._data = data
        # In the data: where the element starts, its content starts, that ends, and the element ends.
        self._start, self._inside, self._outside, self._end = bounds
        self._depth = depth
        self._children = children

    @property
    def raw(self) -> bytes:
        return self._data[self._start:self._end]

    @property
    def content(self) -> bytes:
        return self._data[self._inside:self._outside]

    @property
    def constructed(self) -> bool:
        return bool(self.tag & 0x20)

    def children(self) -> list[Node]:
        if self._children is None:
            if not self.constructed:
                raise Asn1Error("a primitive element has no parts")
            children: list[Node] = []
            pos = self._inside
            while pos < self._outside:
                pos = _add_part(children, self._data, pos, self._outside, self._depth + 1)
            self._children = children
        return self._children

    def child(self, index: int, tag: int | None = None) -> Node:
        kids = self.children()
        if index >= len(kids):
            raise Asn1Error("an element is missing")
        kid = kids[index]
        if tag is not None and kid.tag != tag:
            raise Asn1Error(f"expected tag 0x{tag:02X}, found 0x{kid.tag:02X}")
        return kid

    def to_int(self) -> int:
        content = self.content
        if self.tag != INTEGER or not content:
            raise Asn1Error("not an integer")
        return int.from_bytes(content, "big", signed=True)

    def to_oid(self) -> str:
        content = self.content
        if self.tag != OID or not content or content[-1] & 0x80 or len(content) > _MAX_OID:
            raise Asn1Error("not an object identifier")
        arcs: list[int] = []
        value = 0
        for byte in content:
            value = (value << 7) | (byte & 0x7F)
            if not byte & 0x80:
                arcs.append(value)
                value = 0
        first = min(arcs[0] // 40, 2)
        return ".".join(str(a) for a in [first, arcs[0] - 40 * first, *arcs[1:]])

    def to_octets(self) -> bytes:
        """An OCTET STRING's value; a constructed (BER) one is joined from its parts."""
        if self.tag == OCTET_STRING:
            return self.content
        if self.tag == OCTET_STRING | 0x20:
            return b"".join(kid.to_octets() for kid in self.children())
        raise Asn1Error("not an octet string")


def parse(data: bytes) -> Node:
    """The first element of ``data``; anything after it is ignored (PDF pads
    a signature's Contents with zeros)."""
    return _parse_one(data, 0, len(data), 0)


def _add_part(parts: list[Node], data: bytes, pos: int, limit: int, depth: int) -> int:
    """Adds the element at ``pos`` to ``parts``, and returns where it ends."""
    if len(parts) == _MAX_PARTS:
        raise Asn1Error("an element has too many parts")
    parts.append(_parse_one(data, pos, limit, depth))
    return parts[-1]._end


def _parse_one(data: bytes, start: int, limit: int, depth: int) -> Node:
    """The element at ``start``, which ends before ``limit``."""
    if depth > _MAX_DEPTH:
        raise Asn1Error("elements are nested too deeply")
    if start + 2 > limit:
        raise Asn1Error("the data ends inside an element")
    tag = data[start]
    if tag & 0x1F == 0x1F:
        raise Asn1Error("high tag numbers are not used here")
    length = data[start + 1]
    pos = start + 2
    if length == 0x80:  # indefinite length (BER): parts up to an end-of-contents marker
        if not tag & 0x20:
            raise Asn1Error("a primitive element cannot have an indefinite length")
        children: list[Node] = []
        while True:
            if pos + 2 > limit:
                raise Asn1Error("the data ends inside an element")
            if data[pos] == 0 and data[pos + 1] == 0:
                return Node(tag, data, (start, start + 2, pos, pos + 2), depth, children)
            pos = _add_part(children, data, pos, limit, depth + 1)
    if length & 0x80:
        count = length & 0x7F
        if count > 4 or pos + count > limit:
            raise Asn1Error("bad length")
        length = int.from_bytes(data[pos:pos + count], "big")
        pos += count
    end = pos + length
    if end > limit:
        raise Asn1Error("the data ends inside an element")
    return Node(tag, data, (start, pos, end, end), depth, None)


# -- PEM -----------------------------------------------------------------------------

_PEM = re.compile(rb"-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \1-----", re.S)


def pem_blocks(text: bytes | str) -> list[tuple[str, bytes]]:
    """The (label, DER) blocks of PEM text (RFC 7468), in order."""
    if isinstance(text, str):
        text = text.encode("ascii", "replace")
    out = []
    for match in _PEM.finditer(text):
        body = re.sub(rb"\s+", b"", match.group(2))
        try:
            out.append((match.group(1).decode("ascii"), base64.b64decode(body, validate=True)))
        except ValueError as e:
            raise Asn1Error(f"bad base64 in a PEM block: {e}") from None
    return out
