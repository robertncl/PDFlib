"""Parses PDF objects from bytes, implemented from ISO 32000-1:2008 sections
7.2 ("Lexical Conventions") and 7.3 ("Objects").

The parser accepts a few common deviations from the spec, as other readers
do: a stream keyword followed by a lone CR, a stream whose Length is wrong,
and a missing ``endobj``. An object that is damaged otherwise is an error; the
reader then reads it once more and leaves out what makes no sense
(:attr:`Parser.lenient`).
"""

from __future__ import annotations

import math
import re
from collections.abc import Callable

from .errors import PdfSyntaxError
from .objects import (
    FALSE,
    NULL,
    TRUE,
    PdfArray,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfReal,
    PdfReference,
    PdfStream,
    PdfString,
)

__all__ = ["Parser", "WHITESPACE", "DELIMITERS", "MAX_DEPTH"]

WHITESPACE = frozenset(b"\x00\t\n\x0c\r ")
DELIMITERS = frozenset(b"()<>[]{}/%")
_HEX = frozenset(b"0123456789abcdefABCDEF")
_INT_MIN, _INT_MAX = -(2**63), 2**63 - 1

#: Arrays and dictionaries nested deeper than this are rejected, so that
#: hostile input cannot exhaust the stack.
MAX_DEPTH = 256

LengthResolver = Callable[[PdfReference], PdfObject]


# Runs of bytes the lexer passes over, matched in C rather than a byte at a time:
# white space and comments; a token's regular characters; a name's characters up
# to a '#' escape; a literal string's bytes up to the next one that needs care;
# a hexadecimal string's digits and white space.
_SKIP_RUN = re.compile(  # some comments at a time: each takes memory
    rb"[\x00\t\n\x0c\r ]*(?:%[^\r\n]*[\x00\t\n\x0c\r ]*){0,500}")
_SKIPPED = b"\x00\t\n\x0c\r %"
_REGULAR_RUN = re.compile(rb"[^\x00\t\n\x0c\r ()<>\[\]{}/%]*")
_NAME_RUN = re.compile(rb"[^\x00\t\n\x0c\r ()<>\[\]{}/%#]*")
_STRING_RUN = re.compile(rb"[^\\()\r]*")
_HEX_RUN = re.compile(rb"[0-9a-fA-F\x00\t\n\x0c\r ]*")
_HEX_WHITESPACE = b"\x00\t\n\x0c\r "
_NOT_HEX = bytes(set(range(256)) - _HEX)
# A number with something else around it, such as --5, 1.2.3 or 20endobj.
_DAMAGED_NUMBER = re.compile(rb"[+-]*([0-9]*)(\.[0-9]*)?")
#: Words that an array or a dictionary cannot go on after.
_END_WORDS = (b"endobj", b"stream", b"endstream")


class Parser:
    """Reads PDF objects from ``data``, starting at ``pos``.

    ``resolve`` is called to look up a stream's Length when it is an
    indirect reference. Without it, such streams are delimited by searching
    for ``endstream``.

    ``limit`` is where the data ends for this parser (all of it by default).
    The reader sets it to the start of the next object, so that a damaged
    object, such as an unterminated string, cannot make each of many objects
    scan the rest of the file.
    """

    def __init__(self, data: bytes, pos: int = 0, resolve: LengthResolver | None = None,
                 limit: int | None = None) -> None:
        self.data = data
        self.pos = pos
        self.resolve = resolve
        self.end = len(data) if limit is None else max(0, min(limit, len(data)))
        self._depth = 0
        #: How many more objects there may be in arrays and dictionaries, and escapes and parentheses in
        #: strings and names: what has to be read piece by piece.
        self.left = 1 << 62
        #: Whether this is a content stream, or a CMap: words in an array that are not objects are left out.
        self.content = False
        #: Whether to leave out what is not an object, for an object that cannot be read otherwise.
        self.lenient = False
        #: Whether :meth:`parse_indirect` came past the object's header.
        self.in_object = False

    def reset(self, pos: int) -> None:
        """Read again from ``pos``, in lenient mode. What may still be read stays what is left."""
        self.pos = pos
        self._depth = 0
        self.lenient = True

    # -- lexical level ---------------------------------------------------

    def error(self, message: str, offset: int | None = None) -> PdfSyntaxError:
        return PdfSyntaxError(message, self.pos if offset is None else offset)

    def skip_whitespace(self) -> None:
        """Skip white-space characters and comments (a '%' to the end of the line)."""
        data, end = self.data, self.end
        while self.pos < end and data[self.pos] in _SKIPPED:
            self.pos = _SKIP_RUN.match(data, self.pos, end).end()  # type: ignore[union-attr]

    def at_end(self) -> bool:
        self.skip_whitespace()
        return self.pos >= self.end

    def read_token(self) -> bytes:
        """Read a run of regular characters (a number or keyword); empty if none."""
        self.skip_whitespace()
        start = self.pos
        if start >= self.end:
            return b""
        self.pos = _REGULAR_RUN.match(self.data, start, self.end).end()
        return self.data[start : self.pos]

    def expect_keyword(self, keyword: bytes) -> None:
        start = self.pos
        token = self.read_token()
        if token != keyword:
            raise self.error(f"expected {keyword.decode()!r}, found {token[:20]!r}", start)

    def read_int(self) -> int:
        start = self.pos
        token = self.read_token()
        digits = token[1:] if token[:1] in (b"+", b"-") else token
        if not digits.isdigit():
            raise self.error(f"expected an integer, found {token[:20]!r}", start)
        digits = digits.lstrip(b"0")
        if len(digits) > 19:  # too long for 64 bits; int() of a huge token is slow
            raise self.error(f"integer out of range: {token[:20]!r}", start)
        value = int(digits or b"0")
        if token[:1] == b"-":
            value = -value
        if not _INT_MIN <= value <= _INT_MAX:
            raise self.error(f"integer out of range: {token[:20]!r}", start)
        return value

    # -- objects -----------------------------------------------------------

    def parse_object(self) -> PdfObject:
        """Parse one direct object (which may be an ``n g R`` reference)."""
        self.skip_whitespace()
        if self.pos >= self.end:
            raise self.error("unexpected end of data")
        c = self.data[self.pos]
        if c == 0x2F:  # /
            return self._parse_name()
        if c == 0x28:  # (
            return self._parse_literal_string()
        if c == 0x3C:  # <
            if self.pos + 1 < self.end and self.data[self.pos + 1] == 0x3C:
                return self._parse_dictionary()
            return self._parse_hex_string()
        if c == 0x5B:  # [
            return self._parse_array()
        if c in DELIMITERS:
            raise self.error(f"unexpected {chr(c)!r}")
        return self._parse_token_object()

    def _parse_token_object(self) -> PdfObject:
        start = self.pos
        token = self.read_token()
        if token == b"true":
            return TRUE
        if token == b"false":
            return FALSE
        if token == b"null":
            return NULL
        number = _parse_number(token)
        if number is None:
            raise self.error(f"unexpected {token[:20].decode('latin-1')!r}", start)
        if number is _OUT_OF_RANGE:
            raise self.error(f"number out of range: {token[:20].decode('latin-1')!r}", start)
        if isinstance(number, PdfInteger) and number.value > 0:
            ref = self._try_reference(number.value)
            if ref is not None:
                return ref
        return number

    def _parse_word(self) -> PdfObject | None:
        """An object in an array of a content stream, or None for a word that is
        not one: an operator, or a sign alone. There are no references."""
        token = self.read_token()
        if token in (b"true", b"false", b"null"):
            return TRUE if token == b"true" else FALSE if token == b"false" else NULL
        number = _parse_number(token)
        return PdfReal(0.0) if number is _OUT_OF_RANGE else number

    def parse_damaged(self) -> PdfObject | None:
        """In lenient mode: the object here, or None for something that is not one, which is passed over
        unless it is a word that ends the object."""
        self.skip_whitespace()
        if self.pos >= self.end:
            raise self.error("unexpected end of data")
        c = self.data[self.pos]
        if c in b"/(<[":
            return self.parse_object()
        if c in DELIMITERS:
            self.pos += 1
            return None
        start = self.pos
        token = self.read_token()
        if token in (b"true", b"false", b"null"):
            return TRUE if token == b"true" else FALSE if token == b"false" else NULL
        if token in _END_WORDS:
            self.pos = start
            return None
        number = _parse_number(token)
        if number is None:
            found = _DAMAGED_NUMBER.match(token)
            assert found is not None
            digits = found[1] + (found[2] or b"")
            if digits in (b"", b"."):
                return None
            if token[found.end() : found.end() + 1].isalpha():  # a word without white space before it
                self.pos = start + found.end()
            number = _parse_number((b"-" if b"-" in token[: found.start(1)] else b"") + digits)
        elif isinstance(number, PdfInteger) and number.value > 0:
            return self._try_reference(number.value) or number
        return PdfReal(0.0) if number is _OUT_OF_RANGE else number

    def _cut_off(self) -> bool:
        """In lenient mode, whether an array or a dictionary ends here for want of its own end."""
        if self.pos >= self.end:
            return True
        saved = self.pos
        token = self.read_token() if self.data[saved] in b"es" else b""
        self.pos = saved
        return token in _END_WORDS

    def _try_reference(self, number: int) -> PdfReference | None:
        """After an integer, look ahead for ``g R``; rewind if it is not there."""
        saved = self.pos
        generation = self.read_token()
        if self.lenient:  # the R may stick to the generation, or to what follows it
            found = re.match(rb"([0-9]{1,5})(R?)", generation)
            if found and (found[2] or found.end() == len(generation)) and int(found[1]) <= 65535 and number <= 2**31 - 1:
                if found[2]:
                    self.pos += found.end() - len(generation)
                    return PdfReference(number, int(found[1]))
                self.skip_whitespace()
                if self.data.startswith(b"R", self.pos, self.end):
                    self.pos += 1
                    return PdfReference(number, int(found[1]))
            self.pos = saved
            return None
        if generation.isdigit() and len(generation) <= 5 and int(generation) <= 65535 and self.read_token() == b"R":
            if number <= 2**31 - 1:
                return PdfReference(number, int(generation))
        self.pos = saved
        return None

    def _parse_name(self) -> PdfName:
        data, n = self.data, self.end
        start = self.pos
        self.pos += 1  # skip '/'
        raw = bytearray()
        while self.pos < n:
            end = _NAME_RUN.match(data, self.pos, n).end()
            raw += data[self.pos : end]
            self.pos = end
            if end >= n or data[end] != 0x23:
                break
            self._count()
            if end + 2 < n and data[end + 1] in _HEX and data[end + 2] in _HEX:  # '#' and two hex digits
                raw.append(int(data[end + 1 : end + 3], 16))
                self.pos += 3
            else:
                raw.append(0x23)
                self.pos += 1
        if 0 in raw and self.lenient:
            raw = raw.replace(b"\x00", b"")
        if 0 in raw:
            raise self.error("a name cannot contain a null byte (#00)", start)
        return PdfName(_decode_name(bytes(raw)))

    def _parse_literal_string(self) -> PdfString:
        data, n = self.data, self.end
        start = self.pos
        self.pos += 1  # skip '('
        out = bytearray()
        depth = 1
        while True:
            if self.pos < n:
                end = _STRING_RUN.match(data, self.pos, n).end()
                out += data[self.pos : end]
                self.pos = end
            if self.pos >= n:
                raise self.error("unterminated string", start)
            c = data[self.pos]
            self.pos += 1
            if c == 0x29 and depth == 1:
                return PdfString(bytes(out))
            self._count()
            if c == 0x5C:  # backslash
                if self.pos >= n:
                    raise self.error("unterminated string", start)
                e = data[self.pos]
                self.pos += 1
                if e in _SIMPLE_ESCAPES:
                    out.append(_SIMPLE_ESCAPES[e])
                elif 0x30 <= e <= 0x37:  # \ddd, one to three octal digits
                    value = e - 0x30
                    for _ in range(2):
                        if self.pos < n and 0x30 <= data[self.pos] <= 0x37:
                            value = value * 8 + data[self.pos] - 0x30
                            self.pos += 1
                        else:
                            break
                    out.append(value & 0xFF)  # high-order overflow is ignored
                elif e == 0x0D:  # backslash-EOL continues the line
                    if self.pos < n and data[self.pos] == 0x0A:
                        self.pos += 1
                elif e == 0x0A:
                    pass
                else:  # an unknown escape: the backslash is ignored
                    out.append(e)
            elif c == 0x28:
                depth += 1
                out.append(c)
            elif c == 0x29:
                depth -= 1
                out.append(c)
            elif c == 0x0D:  # any end-of-line marker reads as a single LF
                if self.pos < n and data[self.pos] == 0x0A:
                    self.pos += 1
                out.append(0x0A)
            else:
                out.append(c)

    def _parse_hex_string(self) -> PdfString:
        data, n = self.data, self.end
        start = self.pos
        self.pos += 1  # skip '<'
        if self.lenient:
            end = data.find(b">", self.pos, n)
            if end < 0:
                raise self.error("unterminated hex string", start)
            digits = data[self.pos : end].translate(None, _NOT_HEX)
            self.pos = end + 1
            return PdfString(bytes.fromhex((digits + b"0" * (len(digits) % 2)).decode("ascii")), hex=True)
        end = _HEX_RUN.match(data, self.pos, n).end() if self.pos < n else self.pos
        digits = bytearray(data[self.pos : end].translate(None, _HEX_WHITESPACE))
        self.pos = end
        if self.pos >= n:
            raise self.error("unterminated hex string", start)
        c = data[self.pos]
        if c != 0x3E:  # >
            raise self.error(f"invalid character {chr(c)!r} in hex string", self.pos)
        self.pos += 1
        if len(digits) % 2:
            digits.append(0x30)  # a missing final digit is taken as 0
        return PdfString(bytes.fromhex(digits.decode("ascii")), hex=True)

    def _count(self) -> None:
        self.left -= 1
        if self.left < 0:
            raise self.error("too much to read piece by piece")

    def _enter(self) -> None:
        self._depth += 1
        if self._depth > MAX_DEPTH:
            raise self.error("arrays and dictionaries nested too deeply")

    def _parse_array(self) -> PdfArray:
        self._enter()
        start = self.pos
        self.pos += 1  # skip '['
        array = PdfArray()
        while True:
            self.skip_whitespace()
            if self.lenient and (self._cut_off() or self.data.startswith(b">>", self.pos, self.end)):
                self._depth -= 1
                return array
            if self.pos >= self.end:
                raise self.error("unterminated array", start)
            c = self.data[self.pos]
            if c == 0x5D:  # ]
                self.pos += 1
                self._depth -= 1
                return array
            self._count()
            if self.lenient:
                item = self.parse_damaged()
                if item is not None:
                    array.append(item)
            elif not self.content or c in b"/(<[":
                array.append(self.parse_object())
            elif c in DELIMITERS:
                self.pos += 1
            else:
                word = self._parse_word()
                if word is not None:
                    array.append(word)

    def _parse_dictionary(self) -> PdfDictionary:
        self._enter()
        start = self.pos
        self.pos += 2  # skip '<<'
        dictionary = PdfDictionary()
        while True:
            self.skip_whitespace()
            if self.lenient and self._cut_off():
                self._depth -= 1
                return dictionary
            if self.pos >= self.end:
                raise self.error("unterminated dictionary", start)
            if self.data.startswith(b">>", self.pos, self.end):
                self.pos += 2
                self._depth -= 1
                return dictionary
            if self.data[self.pos] != 0x2F and self.lenient:
                self._count()
                self.parse_damaged()
                continue
            if self.data[self.pos] != 0x2F:
                raise self.error("dictionary key is not a name")
            self._count()
            key = self._parse_name()
            if self.lenient:
                if not self.at_end() and not self.data.startswith(b">>", self.pos, self.end):
                    value = self.parse_damaged()
                    if value is not None:
                        dictionary[key] = value
                continue
            dictionary[key] = self.parse_object()

    # -- indirect objects --------------------------------------------------

    def parse_indirect(self, expected: int | None = None) -> tuple[int, int, PdfObject]:
        """Parse ``n g obj ... endobj`` and return ``(n, g, object)``.

        With ``expected``, a header for another object number is an error,
        raised before the object itself is read.
        """
        start = self.pos
        number = self.read_int()
        generation = self.read_int()
        if not 0 <= number <= 2**31 - 1 or not 0 <= generation <= 65535:
            raise self.error("bad object number", start)
        if expected is not None and number != expected:
            raise self.error(f"expected object {expected}, found {number}", start)
        self.expect_keyword(b"obj")
        self.in_object = True
        if not self.lenient:
            obj = self.parse_object()
        else:
            found = None if self.at_end() else self.parse_damaged()
            obj = NULL if found is None else found
        saved = self.pos
        token = self.read_token()
        if token == b"stream":
            if not isinstance(obj, PdfDictionary):
                raise self.error("stream keyword after a non-dictionary", saved)
            obj = self._parse_stream_body(obj)
            saved = self.pos
            token = self.read_token()
        if token != b"endobj":
            self.pos = saved  # tolerate a missing endobj
        return number, generation, obj

    def _parse_stream_body(self, dictionary: PdfDictionary) -> PdfStream:
        data, n = self.data, self.end
        # The keyword is followed by CRLF or LF; a lone CR is tolerated.
        if data.startswith(b"\r\n", self.pos):
            self.pos += 2
        elif self.pos < n and data[self.pos] in (0x0A, 0x0D):
            self.pos += 1
        start = self.pos

        length = self._declared_length(dictionary)
        if length is not None and 0 <= length <= n - start:
            end = start + length
            check = Parser(data, end, limit=n)
            if check.read_token() == b"endstream":
                self.pos = check.pos
                return PdfStream(data[start:end], dictionary)

        # Length is missing or wrong: the data runs up to the endstream keyword.
        found = data.find(b"endstream", start, n)
        if found < 0:
            raise self.error("stream has no endstream", start)
        end = found
        if end > start and data[end - 1] == 0x0A:
            end -= 1
            if end > start and data[end - 1] == 0x0D:
                end -= 1
        elif end > start and data[end - 1] == 0x0D:
            end -= 1
        self.pos = found + len(b"endstream")
        return PdfStream(data[start:end], dictionary)

    def _declared_length(self, dictionary: PdfDictionary) -> int | None:
        length = dictionary.get("Length")
        if isinstance(length, PdfReference) and self.resolve is not None:
            length = self.resolve(length)
        return length.value if isinstance(length, PdfInteger) else None


_SIMPLE_ESCAPES = {
    ord("n"): 0x0A,
    ord("r"): 0x0D,
    ord("t"): 0x09,
    ord("b"): 0x08,
    ord("f"): 0x0C,
    ord("("): 0x28,
    ord(")"): 0x29,
    ord("\\"): 0x5C,
}


_OUT_OF_RANGE = object()


def _parse_number(token: bytes):  # -> PdfInteger | PdfReal | None | _OUT_OF_RANGE
    """Parse ``[+-]digits[.digits]`` (either side of the point may be empty, not both).

    Returns None if the token is not a number, and ``_OUT_OF_RANGE`` if it is
    too large for a double.
    """
    body = token[1:] if token[:1] in (b"+", b"-") else token
    whole, dot, fraction = body.partition(b".")
    if not (whole or fraction) or (whole and not whole.isdigit()) or (fraction and not fraction.isdigit()):
        return None
    digits = whole.lstrip(b"0")
    if not dot and len(digits) <= 19:  # int() of a long token is slow, and limited
        value = int(digits or b"0")
        if token[:1] == b"-":
            value = -value
        if _INT_MIN <= value <= _INT_MAX:
            return PdfInteger(value)
    # A real, or an integer too large for 64 bits (read as a real, as in Java and .NET).
    value = float(token)
    if not math.isfinite(value):
        return _OUT_OF_RANGE
    return PdfReal(value)


def _decode_name(raw: bytes) -> str:
    """Names are byte sequences, normally UTF-8. Other bytes are kept as Latin-1."""
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        return raw.decode("latin-1")
