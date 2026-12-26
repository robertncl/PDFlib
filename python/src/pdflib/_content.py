"""The operations of a content stream (ISO 32000-1:2008, 7.8.2): an operator and
the operands before it. CMaps (9.7.5) are written the same way.

Reading page content is most of the work of extracting text, so the usual kinds
of token are matched by one regular expression, and only what it does not know
(escapes in names, dictionaries, inline images, stray characters) goes through
:class:`Parser`.
"""

from __future__ import annotations

import re
from binascii import Error as _HexError
from binascii import unhexlify
from itertools import islice
from typing import Iterator

from .errors import PdfError, PdfSyntaxError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReal, PdfString
from .parser import _OUT_OF_RANGE, _SKIP_RUN, Parser, _decode_name, _parse_number

#: The most objects before one operator, with those in arrays and dictionaries.
#: Operators take six at most, and strings of text come in arrays of hundreds; a
#: small file can hold a hundred million.
MAX_OPERANDS = 1 << 20

# A token with the white space and comments after it. (Those before it would make
# the expression try every way to divide them when the token is of no known kind.)
_ENDS = rb"(?![^\x00\t\n\x0c\r ()<>\[\]{}/%])"
_INTEGER, _REAL, _OPERATOR, _LITERAL, _HEX, _NAME, _OPEN, _CLOSE = range(1, 9)
_TOKEN = re.compile(
    rb"(?:([+-]?[0-9]{1,18})" + _ENDS +
    rb"|([+-]?(?:[0-9]{1,30}\.[0-9]*|\.[0-9]+))" + _ENDS +
    rb"|([A-Za-z'\"][A-Za-z0-9*]*)" + _ENDS +
    rb"|\(([^\\()\r]*(?:\\[^\r][^\\()\r]*){0,250})\)"
    rb"|<([0-9A-Fa-f\x00\t\n\x0c\r ]*)>"
    rb"|/([^\x00\t\n\x0c\r ()<>\[\]{}/%#]*)" + _ENDS +
    rb"|(\[)|(\])"
    rb"|[\x00-\xff])"  # anything else, so that matches follow each other
    rb"(?:[\x00\t\n\x0c\r ]+|%[^\r\n]*)*")
_NOT_OPERATORS = frozenset((b"true", b"false", b"null", b"BI"))
_AT_ONCE = 1 << 16  # tokens between looks at the number of operands


def operations(data: bytes) -> Iterator[tuple[str, list[PdfObject], int, int, int]]:
    """Yield ``(operator, operands, start, end, size)`` for each operation.

    ``start`` and ``end`` say where it is in ``data``, from its first operand (or
    its operator) to the end of its operator, or of the image data for ``BI``;
    ``size`` is how many objects the operands are, with those inside them. Inline
    images (``BI ... ID ... EI``) are one ``BI`` operation whose operand is the
    image dictionary. Reading stops quietly at malformed data, as viewers do.
    """
    parser = Parser(data)
    operands: list[PdfObject] = []
    items: list[PdfObject] | None = None  # of the array that is open
    opened = inside = 0  # where it starts, and how many objects the arrays before it have
    pos, n = _SKIP_RUN.match(data).end(), len(data)  # type: ignore[union-attr]
    start = pos
    obj: PdfObject
    while pos < n:
        if len(operands) + inside + (len(items) if items is not None else 0) > MAX_OPERANDS:
            return
        for token in islice(_TOKEN.finditer(data, pos), _AT_ONCE):
            kind = token.lastindex
            if kind == _INTEGER:
                obj = PdfInteger(int(token[1]))
            elif kind == _REAL:
                obj = PdfReal(float(token[2]))
            elif kind == _OPERATOR and items is None and token[3] not in _NOT_OPERATORS:
                size = len(operands) + inside
                if size > MAX_OPERANDS:
                    return
                yield token[3].decode("ascii"), operands, start, token.end(3), size
                operands = []
                inside = 0
                start = token.end()
                continue
            elif kind == _LITERAL:
                text = token[4]
                if b"\\" in text:
                    parser.pos = token.start()
                    obj = parser.parse_object()
                else:
                    obj = PdfString(text)
            elif kind == _HEX:
                try:
                    obj = PdfString(unhexlify(token[5]), hex=True)
                except _HexError:  # white space, or an odd number of digits
                    parser.pos = token.start()
                    obj = parser.parse_object()
            elif kind == _NAME:
                obj = PdfName(_decode_name(token[6]))
            elif kind == _OPEN and items is None:
                items, opened = [], token.start()
                continue
            elif kind == _CLOSE and items is not None:
                array = PdfArray()
                array._items = items
                inside += len(items)
                items = None
                operands.append(array)
                continue
            else:  # for the parser; an array from its start
                pos = opened if items is not None else token.start()
                items = None
                break
            if items is None:
                operands.append(obj)
            else:
                items.append(obj)
        else:
            pos = token.end()
            continue

        parser.pos = pos
        parser.left = left = MAX_OPERANDS - len(operands) - inside
        try:
            c = data[pos]
            if c in b"/(<[":
                operands.append(parser.parse_object())
                inside += left - parser.left
            elif c in b")>]{}":
                parser.pos += 1  # a stray delimiter
            else:
                word = parser.read_token()
                number = _parse_number(word)
                if number is not None:
                    operands.append(PdfReal(0.0) if number is _OUT_OF_RANGE else number)
                elif word in (b"true", b"false", b"null"):
                    operands.append(Parser(word).parse_object())
                else:
                    size = len(operands) + inside
                    if size > MAX_OPERANDS:
                        return
                    if word == b"BI":
                        image = _inline_image(parser)
                        yield "BI", [image], start, parser.pos, size + left - parser.left
                    else:
                        yield word.decode("latin-1"), operands, start, parser.pos, size
                    operands = []
                    inside = 0
                    start = -1
            parser.skip_whitespace()
        except PdfError:
            return
        pos = parser.pos
        if start < 0:
            start = pos


def _inline_image(parser: Parser) -> PdfDictionary:
    """Read an inline image's dictionary and skip its data, up to and including EI (8.9.7)."""
    data = parser.data
    image = PdfDictionary()
    while True:
        parser.skip_whitespace()
        if parser.pos >= len(data):
            raise PdfSyntaxError("inline image without ID")
        if data[parser.pos] == 0x2F:  # a key
            parser._count()
            key = parser.parse_object()
            image[key.value] = parser.parse_object()  # type: ignore[union-attr]
            continue
        token = parser.read_token()
        if token != b"ID":
            raise PdfSyntaxError("inline image without ID")
        break
    pos = parser.pos + 1  # one white-space byte follows ID
    # The data ends at EI with white space before it and white space or the end after it.
    while True:
        found = data.find(b"EI", pos)
        if found < 0:
            parser.pos = len(data)
            return image
        before = data[found - 1] if found > 0 else 0x20
        after = data[found + 2] if found + 2 < len(data) else 0x20
        if before in b"\x00\t\n\x0c\r " and after in b"\x00\t\n\x0c\r ":
            parser.pos = found + 2
            return image
        pos = found + 1
