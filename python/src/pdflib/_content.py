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
from .parser import _OUT_OF_RANGE, Parser, _decode_name, _parse_number

#: The most objects before one operator, with those in arrays and dictionaries, and
#: with what else is read piece by piece: escapes and parentheses in strings and
#: names, and stray delimiters. Operators take six operands at most, and strings of
#: text come in arrays of hundreds; a small file can hold a hundred million.
MAX_OPERANDS = 1 << 20

# A token with the white space and comments after it. (Those before it would make
# the expression try every way to divide them when the token is of no known kind.)
_ENDS = rb"(?![^\x00\t\n\x0c\r ()<>\[\]{}/%])"
_INTEGER, _REAL, _OPERATOR, _LITERAL, _HEX, _NAME, _OPEN, _CLOSE, _STRAY = range(1, 10)
_TOKEN = re.compile(
    rb"(?:([+-]?[0-9]{1,18})" + _ENDS +
    rb"|([+-]?(?:[0-9]{1,30}\.[0-9]*|\.[0-9]+))" + _ENDS +
    rb"|([A-Za-z'\"][A-Za-z0-9*]*)" + _ENDS +
    rb"|\(([^\\()\r]*(?:\\[^\r][^\\()\r]*){0,250})\)"
    rb"|<([0-9A-Fa-f\x00\t\n\x0c\r ]*)>"
    rb"|/([^\x00\t\n\x0c\r ()<>\[\]{}/%#]*)" + _ENDS +
    rb"|(\[)|(\])|([)>{}])"
    rb"|[\x00-\xff])"  # anything else, so that matches follow each other
    rb"[\x00\t\n\x0c\r ]*(?:%[^\r\n]*[\x00\t\n\x0c\r ]*){0,100}")  # some comments: each takes memory
_NOT_OPERATORS = frozenset((b"true", b"false", b"null", b"BI"))
_AT_ONCE = 1 << 16  # tokens between looks at the number of operands
_END_IMAGE = re.compile(rb"EI(?<=[\x00\t\n\x0c\r ]EI)(?=[\x00\t\n\x0c\r ]|\Z)")


def operations(data: bytes) -> Iterator[tuple[str, list[PdfObject], int, int, int]]:
    """Yield ``(operator, operands, start, end, size)`` for each operation.

    ``start`` and ``end`` say where it is in ``data``, from its first operand (or
    its operator) to the end of its operator, or of the image data for ``BI``;
    ``size`` is how many objects the operands are, with those inside them, and
    what else counts for :data:`MAX_OPERANDS`. Inline
    images (``BI ... ID ... EI``) are one ``BI`` operation whose operand is the
    image dictionary. Reading stops quietly at malformed data, as viewers do.
    """
    parser = Parser(data)
    parser.content = True
    operands: list[PdfObject] = []
    items: list[PdfObject] | None = None  # of the array that is open
    opened = 0  # where it starts
    inside = within = 0  # what counts besides the operands, and besides the items of the array
    parser.skip_whitespace()
    pos, n = parser.pos, len(data)
    start = pos
    obj: PdfObject
    while pos < n:
        if len(operands) + inside + (len(items) + within if items is not None else 0) > MAX_OPERANDS:
            return
        for token in islice(_TOKEN.finditer(data, pos), _AT_ONCE):
            kind = token.lastindex
            if kind == _INTEGER:
                obj = PdfInteger(int(token[1]))
            elif kind == _REAL:
                obj = PdfReal(float(token[2]))
            elif kind == _OPERATOR and token[3] not in _NOT_OPERATORS:
                if items is not None:
                    within += 1  # no place for an operator: left out
                    continue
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
                    parser.left = MAX_OPERANDS
                    obj = parser.parse_object()
                    if items is None:
                        inside += MAX_OPERANDS - parser.left
                    else:
                        within += MAX_OPERANDS - parser.left
                    if inside + within > MAX_OPERANDS:
                        return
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
                items, opened, within = [], token.start(), 0
                continue
            elif kind == _CLOSE and items is not None:
                array = PdfArray()
                array._items = items
                inside += len(items) + within
                items = None
                operands.append(array)
                continue
            elif kind == _STRAY and items is not None:
                within += 1
                continue
            elif kind == _STRAY or kind == _CLOSE:
                inside += 1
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
        parser.skip_whitespace()  # comments after many others
        if parser.pos > pos:
            if start == pos:
                start = parser.pos
            pos = parser.pos
            continue
        parser.left = left = MAX_OPERANDS - len(operands) - inside
        try:
            c = data[pos]
            if c in b"/(<[":
                operands.append(parser.parse_object())
                inside += left - parser.left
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
    # One white-space byte follows ID. The data ends at EI with white space before it, and
    # white space or the end after it.
    end = _END_IMAGE.search(data, parser.pos + 1)
    parser.pos = end.end() if end is not None else len(data)
    return image
