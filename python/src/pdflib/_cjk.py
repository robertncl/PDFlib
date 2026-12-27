"""What readers have to know for Chinese, Japanese and Korean fonts (ISO
32000-1:2008): which characters (CIDs) the codes of the predefined CMaps stand
for (9.7.5.2, Table 118), and the text of the characters in Adobe's character
collections (9.7.3 and 9.10.2).

Both come from Adobe's files. tools/gen_cjk.py makes ``cjk.bin`` of them, and
says how that is built. A table is read when a font first needs it, then kept.
"""

from __future__ import annotations

import pkgutil
import zlib
from array import array
from bisect import bisect_right
from functools import lru_cache
from struct import unpack


@lru_cache(maxsize=None)
def _file() -> tuple[dict[tuple[str, str], list[str]], bytes]:
    """The words after each kind and name in the directory, and the tables."""
    data = pkgutil.get_data("pdflib", "cjk.bin")
    assert data is not None
    end = 4 + int.from_bytes(data[:4], "big")
    entries = {}
    for line in zlib.decompress(data[4:end]).decode("ascii").splitlines():
        kind, name, *words = line.split(" ")
        entries[kind, name] = words
    return entries, data[end:]


def _numbers(place: str, length: str) -> tuple[int, ...]:
    data = zlib.decompress(_file()[1][int(place) : int(place) + int(length)])
    count = len(data) // 4
    joined = bytearray(len(data))
    for i in range(4):
        joined[i::4] = data[i * count : (i + 1) * count]
    return unpack(f"<{count}I", joined)


def _signed(number: int) -> int:
    """A number that is written as an unsigned one, less the 1 that tells it from 0 for none."""
    number -= 1
    return number >> 1 ^ -(number & 1)


class Collection:
    """The text of the characters in a character collection."""

    def __init__(self, numbers: tuple[int, ...]) -> None:
        count = numbers[0]
        self._characters = array("I", [0]) * count
        following = 0
        for cid, number in enumerate(numbers[1 : count + 1]):
            if number:
                self._characters[cid] = character = following + _signed(number)
                if character < 0x110000:
                    following = character + 1
        self._texts = "".join(map(chr, numbers[count + 1 :])).split("\0")  # those of more than one character

    def text(self, cid: int) -> str:
        """The text of a character, or "" if it is not known."""
        character = self._characters[cid] if 0 <= cid < len(self._characters) else 0
        if character >= 0x110000:
            return self._texts[character - 0x110000]
        return chr(character) if character else ""


class Table:
    """The CIDs of the codes in a predefined CMap."""

    def __init__(self, collection: str, spaces: str, undefined: str, base: "Table | None", numbers: tuple[int, ...]) -> None:
        self.collection = collection
        #: Its code space ranges, each the first and last code.
        self.spaces = [pair.split("-") for pair in spaces.split(",")]
        #: The CMap that this one is based on.
        self.base = base
        self._undefined = int(undefined) if undefined != "-" else None
        self._starts, self._ends, self._cids = array("I"), array("I"), array("i")
        count = len(numbers) // 3
        code = following = 0
        for i in range(count):
            code += numbers[i]
            self._starts.append(code)
            self._ends.append(code + numbers[count + i])
            code += numbers[count + i] + 1
            cid = numbers[2 * count + i]
            if cid:
                following += _signed(cid)
                self._cids.append(following)
                following += numbers[count + i] + 1
            else:
                self._cids.append(-1)

    def cid(self, code: int) -> int | None:
        """The CID of a code, or None if it has none."""
        table: Table | None = self
        while table is not None:
            i = bisect_right(table._starts, code) - 1
            if i >= 0 and code <= table._ends[i]:
                if table._cids[i] < 0:
                    break
                return table._cids[i] + code - table._starts[i]
            table = table.base
        return self._undefined if code < 32 else None


@lru_cache(maxsize=None)
def _collection(name: str) -> Collection:
    return Collection(_numbers(*_file()[0]["text", name]))


@lru_cache(maxsize=None)
def _table(name: str) -> Table:
    collection, spaces, undefined, base, place, length = _file()[0]["cmap", name]
    return Table(collection, spaces, undefined, _table(base) if base != "-" else None, _numbers(place, length))


def collection(name: str) -> Collection | None:
    """The character collection with this name (its ``Ordering``), if it is known."""
    return _collection(name) if ("text", name) in _file()[0] else None


def table(name: str) -> Table | None:
    """The table of the predefined CMap with this name, if there is one."""
    return _table(name) if ("cmap", name) in _file()[0] else None
