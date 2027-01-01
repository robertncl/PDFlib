"""Decoding of Brotli data (RFC 7932), for the BrotliDecode filter that the PDF
Association adds to PDF 2.0.

Data are a series of meta-blocks, each with prefix codes of its own. A meta-block
is commands: some literal bytes, and then a copy of earlier bytes or a word of a
dictionary that every decoder knows. The codes change with the place in the data
(block types) and with the bytes before (contexts).

``tools/gen_brotli.py`` makes ``brotli.bin``, with the dictionary and two tables.
"""

from __future__ import annotations

import pkgutil
import zlib
from functools import lru_cache
from typing import NamedTuple

from .errors import PdfSyntaxError

_ROOT = 8  # codes of more bits are not in the table of a code, but found by their length
_LONG = -1
_MAX_CODE = 15

# Words of 4 to 24 letters: how many there are, as a power of 2 (appendix A).
_WORD_BITS = (0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5)

# The first length of each code and its extra bits (sections 5 and 6).
_INSERT = tuple(zip((0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210,
                     22594),
                    (0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24)))
_COPY = tuple(zip((2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118),
                  (0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24)))
_COUNT = tuple(zip((1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497, 753, 1265,
                    2289, 4337, 8433, 16625),
                   (2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24)))
# The codes for the two lengths, by the upper bits of the command: first insert code, first copy code.
_CELLS = ((0, 0), (0, 8), (0, 0), (0, 8), (8, 0), (8, 8), (0, 16), (16, 0), (8, 16), (16, 8), (16, 16))
_COMMANDS = tuple((*_INSERT[_CELLS[c >> 6][0] + (c >> 3 & 7)], *_COPY[_CELLS[c >> 6][1] + (c & 7)])
                  for c in range(704))

# The order of the lengths of code lengths, and the code they are written in, by its next 4 bits: length and bits.
_LENGTH_ORDER = (1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15)
_LENGTH_CODE = ((0, 2), (4, 2), (3, 2), (2, 3), (0, 2), (4, 2), (3, 2), (1, 4)) + (
    (0, 2), (4, 2), (3, 2), (2, 3), (0, 2), (4, 2), (3, 2), (5, 4))

#: Steps that data may ask for beyond 32 for each of its bytes. A code may have no bits, so that a few bytes
#: could ask for hundreds of millions of steps. Encoders need fewer than 32 for a byte, and a few hundred more.
_FREE_STEPS = 100_000


class _Mistake(Exception):
    """The data cannot go on like this."""


class _End(Exception):
    """The data end too early."""


class _Data(NamedTuple):
    words: bytes
    transforms: list[tuple[bytes, int, bytes]]
    contexts: tuple[bytes, bytes, bytes]


@lru_cache(maxsize=None)
def _shared() -> _Data:
    packed = pkgutil.get_data("pdflib", "brotli.bin")
    assert packed is not None
    data = zlib.decompress(packed)
    transforms = []
    at = 122784
    while len(transforms) < 121:
        end = data.index(0, at)
        last = data.index(0, end + 2)
        transforms.append((data[at:end], data[end + 1], data[end + 2:last]))
        at = last + 1
    return _Data(data[:122784], transforms, (data[at:at + 256], data[at + 256:at + 512], data[at + 512:at + 768]))


#: A prefix code: what the next bits say, the mask for so many bits, and the codes that are longer. What a
#: code says is its symbol times 16 plus its number of bits.
_Code = tuple[list[int], int, dict[int, int]]


def _single(symbol: int) -> _Code:
    return [symbol << 4], 0, {}


def _code(lengths: dict[int, int] | list[int]) -> _Code:
    """The canonical code (section 3.2) with these lengths, by symbol; 0 is for none."""
    items = lengths.items() if isinstance(lengths, dict) else enumerate(lengths)
    symbols = sorted([(length, symbol) for symbol, length in items if length])
    bits = min(symbols[-1][0], _ROOT)
    size = 1 << bits
    table = [_LONG] * size
    longer = {}
    code = before = 0
    for length, symbol in symbols:
        code <<= length - before
        before = length
        mirrored = int(f"{code:0{length}b}"[::-1], 2)  # a code starts with its highest bit
        entry = symbol << 4 | length
        if length <= bits:
            table[mirrored::1 << length] = [entry] * (size >> length)
        else:
            longer[1 << length | mirrored] = entry
        code += 1
    return table, size - 1, longer


class _Bits:
    """Reads bits, the lowest of each byte first. What comes after the data reads as zeros until :meth:`check`."""

    def __init__(self, data: bytes) -> None:
        self.data = data
        self.pos = 0  # the next byte to take
        self.held = 0
        self.count = 0  # of the bits held

    def fill(self) -> None:
        self.held |= int.from_bytes(self.data[self.pos:self.pos + 4], "little") << self.count
        self.count += 32
        self.pos += 4

    def check(self) -> None:
        if self.pos > len(self.data) and 8 * self.pos - self.count > 8 * len(self.data):
            raise _End

    def read(self, bits: int) -> int:
        """Up to 24 bits."""
        if self.count < bits:
            self.fill()
        value = self.held & (1 << bits) - 1
        self.held >>= bits
        self.count -= bits
        self.check()
        return value

    def symbol(self, code: _Code) -> int:
        if self.count < _MAX_CODE:
            self.fill()
        table, mask, longer = code
        entry = table[self.held & mask]
        if entry < 0:
            entry = _long(self.held, longer)
        length = entry & 15
        self.held >>= length
        self.count -= length
        self.check()
        return entry >> 4

    def align(self) -> None:
        """Skip to the next byte; the bits before it must be zeros."""
        if self.read(self.count & 7):
            raise _Mistake

    def bytes(self, size: int) -> bytes:
        """So many bytes, or all that are left, from the start of one."""
        start = self.pos - self.count // 8
        self.pos = start + size
        self.held = self.count = 0
        return self.data[start:start + size]


def _long(held: int, longer: dict[int, int]) -> int:
    for length in range(_ROOT + 1, _MAX_CODE + 1):
        entry = longer.get(1 << length | held & (1 << length) - 1)
        if entry is not None:
            return entry
    raise _Mistake  # never: codes are complete


class _Blocks:
    """The types and lengths of the blocks of literals, commands or distances (section 6)."""

    def __init__(self, decoder: "_Decoder") -> None:
        self._bits = decoder.bits
        self.types = decoder.count()
        self.type = 0
        self._before = 1
        self.left = 1 << 30  # longer than any meta-block
        if self.types > 1:
            self._type_code = decoder.code(self.types + 2)
            self._count_code = decoder.code(26)
            self.left = self._length()

    def _length(self) -> int:
        first, extra = _COUNT[self._bits.symbol(self._count_code)]
        return first + self._bits.read(extra)

    def switch(self) -> None:
        """The next block starts."""
        if self.types == 1:
            raise _Mistake
        symbol = self._bits.symbol(self._type_code)
        kind = self._before if symbol == 0 else (self.type + 1) % self.types if symbol == 1 else symbol - 2
        self._before, self.type = self.type, kind
        self.left = self._length()


class _Decoder:
    def __init__(self, data: bytes, max_size: int) -> None:
        self.bits = _Bits(data)
        self.max_size = max_size
        self.out = bytearray()
        self.steps = _FREE_STEPS + 32 * len(data)  # that are left
        self.last = [4, 11, 15, 16]  # distances, from the last

    def spend(self, steps: int) -> None:
        self.steps -= steps
        if self.steps < 0:
            raise PdfSyntaxError("BrotliDecode data that ask for too many steps")

    def run(self) -> None:
        bits = self.bits
        window = 16
        if bits.read(1):
            window = 17 + bits.read(3)
            if window == 17:
                window = bits.read(3)
                if window == 1:
                    raise _Mistake
                window = 17 if window == 0 else 8 + window
        self.window = (1 << window) - 16
        last = False
        while not last:
            self.spend(1)
            last = bits.read(1) == 1
            if last and bits.read(1):
                return
            nibbles = 4 + bits.read(2)
            if nibbles == 7:  # no data, but what is not for the decoder
                if bits.read(1):
                    raise _Mistake
                size = bits.read(2)
                length = bits.read(8 * size) + 1 if size else 0
                if size > 1 and (length - 1) >> 8 * (size - 1) == 0:
                    raise _Mistake
                bits.align()
                if len(bits.bytes(length)) < length:
                    raise _End
                continue
            length = bits.read(16) | (bits.read(4 * nibbles - 16) << 16)
            if nibbles > 4 and length >> 4 * nibbles - 4 == 0:
                raise _Mistake
            length += 1
            if len(self.out) + length > self.max_size:
                raise PdfSyntaxError(f"decoded stream data exceeds {self.max_size} bytes")
            if not last and bits.read(1):
                bits.align()
                part = bits.bytes(length)
                self.out += part
                if len(part) < length:
                    raise _End
                continue
            self.commands(len(self.out) + length)

    def count(self) -> int:
        """A number from 1 to 256: of block types or of codes (section 9.2)."""
        if not self.bits.read(1):
            return 1
        extra = self.bits.read(3)
        return (1 << extra) + 1 + self.bits.read(extra)

    def code(self, size: int) -> _Code:
        """A prefix code of ``size`` symbols (sections 3.4 and 3.5)."""
        bits = self.bits
        skip = bits.read(2)
        if skip == 1:
            symbols: list[int] = []
            for _ in range(bits.read(2) + 1):
                symbol = bits.read((size - 1).bit_length())
                if symbol >= size or symbol in symbols:
                    raise _Mistake
                symbols.append(symbol)
            self.spend(len(symbols))
            if len(symbols) == 1:
                return _single(symbols[0])
            lengths = (1, 1) if len(symbols) == 2 else (1, 2, 2) if len(symbols) == 3 else (
                1, 2, 3, 3) if bits.read(1) else (2, 2, 2, 2)
            return _code(dict(zip(symbols, lengths)))
        # The lengths are written in a code of their own, of which these are the lengths.
        own: dict[int, int] = {}
        room = 32
        for symbol in _LENGTH_ORDER[skip:]:
            if bits.count < 4:
                bits.fill()
            length, used = _LENGTH_CODE[bits.held & 15]
            bits.read(used)
            if length:
                own[symbol] = length
                room -= 32 >> length
                if room <= 0:
                    break
        if room < 0 or room > 0 and len(own) != 1:
            raise _Mistake
        code = _single(next(iter(own))) if len(own) == 1 else _code(own)
        found: list[int] = []
        room = 1 << _MAX_CODE
        before, repeated, repeat = 8, 0, 0
        while room > 0 and len(found) < size:
            symbol = bits.symbol(code)
            if symbol < 16:
                found.append(symbol)
                if symbol:
                    before = symbol
                    room -= 1 << _MAX_CODE >> symbol
            else:  # the length before once more, or none, several times
                if repeated != symbol:
                    repeat = 0
                extra = symbol - 14
                more = ((repeat - 2) << extra if repeat else 0) + 3 + bits.read(extra) - repeat
                repeat += more
                if len(found) + more > size:
                    raise _Mistake
                if symbol == 16:
                    found += [before] * more
                    room -= more << _MAX_CODE - before
                else:
                    found += [0] * more
            repeated = symbol
        if room:
            raise _Mistake
        self.spend(len(found) - found.count(0))
        return _code(found)

    def context_map(self, size: int) -> tuple[int, list[int]]:
        """How many codes there are, and the one for each context (section 7.3)."""
        bits = self.bits
        codes = self.count()
        if codes == 1:
            return 1, [0] * size
        most = bits.read(4) + 1 if bits.read(1) else 0
        code = self.code(codes + most)
        runs: list[tuple[int, int]] = []  # a value and how often
        found = 0
        while found < size:
            symbol = bits.symbol(code)
            if symbol > most:
                runs.append((symbol - most, 1))
                found += 1
                continue
            times = (1 << symbol) + bits.read(symbol)
            runs.append((0, times))
            found += times
        if found > size:
            raise _Mistake
        self.spend(size // 4 + len(runs))
        out: list[int] = []
        front = list(range(256)) if bits.read(1) else None
        for value, times in runs:
            if front is not None:
                if value:
                    front.insert(0, front.pop(value))
                value = front[0]
            out += [value] * times
        return codes, out

    def word(self, length: int, number: int) -> bytes:
        """A word of the dictionary, transformed (section 8)."""
        if not 4 <= length <= 24:
            raise _Mistake
        bits = _WORD_BITS[length]
        shared = _shared()
        if number >> bits >= len(shared.transforms):
            raise _Mistake
        start = sum([n << _WORD_BITS[n] for n in range(4, length)]) + length * (number & (1 << bits) - 1)
        word = shared.words[start:start + length]
        before, kind, after = shared.transforms[number >> bits]
        if 1 <= kind <= 2:  # capitals, as far as UTF-8 lets this be guessed
            letters = bytearray(word)
            i = 0
            while i < length and (i == 0 or kind == 2):
                c = letters[i]
                if c < 192:
                    if 97 <= c <= 122:
                        letters[i] = c ^ 32
                    i += 1
                elif c < 224:
                    if i + 1 < length:
                        letters[i + 1] ^= 32
                    i += 2
                else:
                    if i + 2 < length:
                        letters[i + 2] ^= 5
                    i += 3
            word = bytes(letters)
        elif 3 <= kind <= 11:
            word = word[kind - 2:]
        elif kind >= 12:
            word = word[:max(0, length - (kind - 11))]
        return before + word + after

    def commands(self, end: int) -> None:
        """A compressed meta-block, until there are ``end`` bytes (section 9.3)."""
        bits, out = self.bits, self.out
        literals, inserts, distances = _Blocks(self), _Blocks(self), _Blocks(self)
        postfix = bits.read(2)
        direct = bits.read(4) << postfix
        modes = [bits.read(2) for _ in range(literals.types)]
        literal_codes, literal_map = self.context_map(64 * literals.types)
        distance_codes, distance_map = self.context_map(4 * distances.types)
        all_literal = [self.code(256) for _ in range(literal_codes)]
        insert_codes = [self.code(704) for _ in range(inserts.types)]
        distance_code = [self.code(16 + direct + (48 << postfix)) for _ in range(distance_codes)]
        # For each type of literals the codes by context, or the only one.
        by_context = []
        for i in range(literals.types):
            used = literal_map[64 * i:64 * i + 64]
            by_context.append([all_literal[k] for k in (used[:1] if min(used) == max(used) else used)])
        while len(out) < end:
            self.spend(4)
            if inserts.left == 0:
                inserts.switch()
            inserts.left -= 1
            command = bits.symbol(insert_codes[inserts.type])
            insert, insert_bits, copy, copy_bits = _COMMANDS[command]
            if insert_bits:
                insert += bits.read(insert_bits)
            if copy_bits:
                copy += bits.read(copy_bits)
            if insert > end - len(out):
                raise _Mistake
            while insert:
                if literals.left == 0:
                    literals.switch()
                run = min(insert, literals.left)
                insert -= run
                literals.left -= run
                codes = by_context[literals.type]
                if len(codes) == 1 and not codes[0][1]:  # a code without bits
                    out += bytes((codes[0][0][0] >> 4,)) * run
                else:
                    self.literals(run, codes, modes[literals.type])
            if len(out) >= end:
                break
            if command < 128:
                symbol = 0
            else:
                if distances.left == 0:
                    distances.switch()
                distances.left -= 1
                symbol = bits.symbol(distance_code[distance_map[4 * distances.type + min(copy, 5) - 2]])
            last = self.last
            if symbol < 4:
                distance = last[symbol]
            elif symbol < 16:
                near = (symbol - 4 if symbol < 10 else symbol - 10)
                distance = last[symbol >= 10] + (near // 2 + 1) * (1 if near % 2 else -1)
                if distance <= 0:
                    raise _Mistake
            elif symbol < 16 + direct:
                distance = symbol - 15
            else:
                symbol -= 16 + direct
                extra = 1 + (symbol >> postfix + 1)
                offset = (2 + (symbol >> postfix & 1) << extra) - 4 + bits.read(extra)
                distance = (offset << postfix) + (symbol & (1 << postfix) - 1) + direct + 1
                symbol = 16
            size = len(out)
            farthest = min(size, self.window)
            if distance > farthest:
                word = self.word(copy, distance - farthest - 1)
                if len(word) > end - size:
                    raise _Mistake
                out += word
                continue
            if symbol:
                last.insert(0, distance)
                del last[4]
            if copy > end - size:
                raise _Mistake
            if distance >= copy:
                out += out[size - distance:size - distance + copy]
            else:
                out += (out[size - distance:] * (copy // distance + 1))[:copy]

    def literals(self, run: int, codes: list[_Code], mode: int) -> None:
        """So many literals of one type."""
        self.spend(run)
        bits, out = self.bits, self.out
        data, pos, held, count, size = bits.data, bits.pos, bits.held, bits.count, len(bits.data)
        by_context = len(codes) > 1
        table, mask, longer = codes[0]
        one = out[-1] if out else 0
        two = out[-2] if len(out) > 1 else 0
        text, text_before, number = _shared().contexts
        for _ in range(run):
            if count < 15:
                held |= int.from_bytes(data[pos:pos + 4], "little") << count
                count += 32
                pos += 4
            if by_context:
                if mode == 2:
                    context = text[one] | text_before[two]
                elif mode == 0:
                    context = one & 63
                elif mode == 1:
                    context = one >> 2
                else:
                    context = number[one] << 3 | number[two]
                table, mask, longer = codes[context]
            entry = table[held & mask]
            if entry < 0:
                entry = _long(held, longer)
            length = entry & 15
            held >>= length
            count -= length
            if pos > size and 8 * (pos - size) > count:
                raise _End
            two = one
            one = entry >> 4
            out.append(one)
        bits.pos, bits.held, bits.count = pos, held, count


def decode(data: bytes, max_size: int) -> bytes:
    """The bytes that Brotli data stand for, at most ``max_size``.

    Of data that are cut off, or that have a mistake in them, it is what comes before;
    PdfSyntaxError if there is nothing before a mistake."""
    if not data:
        return b""
    decoder = _Decoder(data, max_size)
    try:
        decoder.run()
    except _End:
        pass
    except _Mistake:
        if not decoder.out:
            raise PdfSyntaxError("corrupt BrotliDecode data") from None
    return bytes(decoder.out)
