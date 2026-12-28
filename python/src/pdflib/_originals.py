"""Lets the originals of what a redaction removed leave the file.

What a page draws under a redacted area is removed, or drawn from a copy
(``redaction``). Its original stays in the file as long as the resources
(ISO 32000-1, 7.8.3) of something else name it, and those often name more than
their content draws: many files have one dictionary of resources for all pages.
Here such names are taken off the resources of the pages, forms, patterns and
Type 3 fonts whose content does not use them, and off the page tree if no page
inherits them any more. A name that content might use stays.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from typing import TYPE_CHECKING

from .errors import PdfError, PdfSyntaxError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfStream
from .parser import _decode_name

if TYPE_CHECKING:
    from .reader import PdfReader

#: The resources that a redaction removes or copies.
KINDS = ("XObject", "Pattern", "ExtGState", "Shading")

#: The resources that content without resources of its own can be among.
LOOSE_KINDS = ("XObject", "Pattern", "Font")

#: How often a content stream may be compared with a list of resources, with the names that both have.
MAX_LOOKUPS = 5_000_000

_MAX_INHERIT_DEPTH = 64
_NAME = re.compile(rb"/([^\x00\t\n\x0c\r ()<>\[\]{}/%]*)")
_ESCAPE = re.compile(rb"#([0-9A-Fa-f]{2})")


def held_by(value: PdfObject | None, current: Callable[[PdfObject | None], PdfObject]) -> set[int]:
    """The numbers of the objects that a resource draws from: its own, a soft mask's form and a pattern's shading."""
    numbers = {value.number} if isinstance(value, PdfReference) else set()
    d = current(value)
    if isinstance(d, PdfDictionary):
        mask = d.get("SMask")
        group = current(mask)
        for part in (mask, group.get("G") if isinstance(group, PdfDictionary) else None, d.get("Shading")):
            if isinstance(part, PdfReference):
                numbers.add(part.number)
    return numbers


class _List:
    """The resources of one kind, such as XObjects, that name something that is gone."""

    def __init__(self, entries: PdfDictionary, held: set[str]) -> None:
        self.entries = entries
        self.held = held  # the names in question
        self.used: set[str] = set()  # by the content that has these resources
        self.read: set[int] = set()  # the content streams looked at, and arrays of them, by id
        self.ref: PdfReference | None = None  # without the names that are not used


class _Resources:
    def __init__(self, dictionary: PdfDictionary, lists: dict[str, _List]) -> None:
        self.dictionary = dictionary
        self.lists = lists  # by kind
        self.users: list[int] = []  # object numbers
        self.on_page = False  # whether a page has them


class Originals:
    """``gone`` has the object numbers of what was removed or copied. ``current`` gives an object as
    the edit leaves it, ``put`` replaces one, and ``add`` adds one."""

    def __init__(self, reader: "PdfReader", gone: set[int], current: Callable[[PdfObject | None], PdfObject],
                 put: Callable[[int, PdfObject], None], add: Callable[[object], PdfReference]) -> None:
        self.reader = reader
        self.gone = gone
        self.current = current
        self.put = put
        self.add = add
        self.pages = {ref.number for ref in reader.page_references if ref is not None}
        self.names: set[str] = set()  # all names in question
        self.lookups = 0
        self.read: dict[int, tuple[PdfStream, set[str] | None]] = {}  # those in each content stream, by id

    def drop(self) -> None:
        lists: dict[int, _List] = {}  # by the id of their entries
        found: dict[int, _Resources] = {}  # by the id of their dictionaries
        loose: list[PdfObject] = []  # forms, patterns and fonts without resources
        for number, obj in self._reachable():
            if number not in self.pages and not self._draws(obj):
                continue
            resources = self._resources(number, obj)
            if not isinstance(resources, PdfDictionary):
                if number not in self.pages:
                    loose.append(obj)
                continue
            if id(resources) not in found:
                of_kind: dict[str, _List] = {}
                for kind in KINDS:
                    entries = self.current(resources.get(kind))
                    if not isinstance(entries, PdfDictionary):
                        continue
                    if id(entries) not in lists:
                        lists[id(entries)] = _List(entries, {
                            name for name, value in entries.items()
                            if not self.gone.isdisjoint(held_by(value, self.current))})
                    if lists[id(entries)].held:
                        of_kind[kind] = lists[id(entries)]
                found[id(resources)] = _Resources(resources, of_kind)
            found[id(resources)].users.append(number)
            found[id(resources)].on_page |= number in self.pages
        for entry in lists.values():
            self.names |= entry.held
        if self.names:
            self._drop_names(list(lists.values()), list(found.values()), loose)
        self._drop_inherited()

    def _drop_names(self, lists: list[_List], found: list[_Resources], loose: list[PdfObject]) -> None:
        # Content without resources uses those of what draws it. If that is not a page, it may
        # be those of the page all the same (7.8.3), and then it could be any page.
        listed: dict[int, list[PdfObject]] = {}  # the loose content in the entries of some resources, by id
        by_page: set[int] = set()  # the ids of loose content that pages list
        by_other: set[int] = set()
        for resources in found:
            lists_here = list(resources.lists.values())
            for number in resources.users if lists_here else []:
                self._note(self.current(PdfReference(number)), lists_here)
            for kind in LOOSE_KINDS:
                entries = self.current(resources.dictionary.get(kind))
                if not isinstance(entries, PdfDictionary):
                    continue
                if id(entries) not in listed:
                    values = [self.current(value) for value in entries.values()]
                    listed[id(entries)] = [obj for obj in values if self._draws(obj) and self._resources(0, obj) is None]
                for obj in listed[id(entries)]:
                    self._count(1)
                    (by_page if resources.on_page else by_other).add(id(obj))
                    self._note(obj, lists_here)
        anywhere = _List(PdfDictionary(), self.names)
        for obj in loose:
            if id(obj) in by_other or id(obj) not in by_page:
                self._note(obj, [anywhere])
        for entry in lists:
            unused = entry.held - entry.used - anywhere.used
            if unused:
                entry.ref = self.add(PdfDictionary({n: v for n, v in entry.entries.items() if n not in unused}))
        for resources in found:
            changed = {kind: entry.ref for kind, entry in resources.lists.items() if entry.ref is not None}
            if not changed:
                continue
            dictionary = PdfDictionary(resources.dictionary)
            for kind, ref in changed.items():
                dictionary[kind] = ref
            shared = self.add(dictionary)
            for number in resources.users:
                obj = self.current(PdfReference(number))
                d = PdfDictionary(obj.dictionary if isinstance(obj, PdfStream) else obj)  # type: ignore[arg-type]
                d["Resources"] = shared
                self.put(number, PdfStream(obj.data, d) if isinstance(obj, PdfStream) else d)

    def _reachable(self) -> list[tuple[int, PdfObject]]:
        """The objects that the document uses, by number, but those that are gone, and what only they use:
        if something draws them after all, they keep what they have."""
        found: dict[int, PdfObject] = {}
        stack: list[PdfObject] = [self.reader.trailer["Root"]]
        while stack:
            obj = stack.pop()
            if isinstance(obj, PdfReference):
                if obj.number not in found and obj.number not in self.gone:
                    found[obj.number] = self.current(obj)
                    stack.append(found[obj.number])
            elif isinstance(obj, PdfDictionary):
                stack.extend(obj.values())
            elif isinstance(obj, PdfArray):
                stack.extend(obj)
            elif isinstance(obj, PdfStream):
                stack.extend(obj.dictionary.values())
        return sorted(found.items(), key=lambda item: item[0])

    def _draws(self, obj: PdfObject) -> bool:
        """Whether an object is a form, a tiling pattern or a Type 3 font."""
        if isinstance(obj, PdfStream):
            d = obj.dictionary
            return ("Resources" in d or self.current(d.get("Subtype")) == PdfName("Form")
                    or self.current(d.get("PatternType")) == PdfInteger(1))
        return isinstance(obj, PdfDictionary) and self.current(obj.get("Subtype")) == PdfName("Type3")

    def _resources(self, number: int, obj: PdfObject) -> PdfObject | None:
        """What a content stream, a page or a Type 3 font has as resources."""
        d = obj.dictionary if isinstance(obj, PdfStream) else obj
        for _ in range(_MAX_INHERIT_DEPTH):
            if not isinstance(d, PdfDictionary):
                break
            if "Resources" in d:
                return self.current(d["Resources"])
            if number not in self.pages or not isinstance(d.get("Parent"), PdfReference):
                break
            d = self.current(d["Parent"])
        return None

    def _note(self, obj: PdfObject, lists: list[_List]) -> None:
        """Note the names that the content of ``obj`` uses."""
        if not lists:
            return
        content = obj
        if isinstance(obj, PdfDictionary):
            content = self.current(obj.get("CharProcs" if "CharProcs" in obj else "Contents"))
        lists = [entry for entry in lists if id(content) not in entry.read]
        items = (list(content.values()) if isinstance(content, PdfDictionary)
                 else content if isinstance(content, PdfArray) else [content])
        for item in items:
            stream = self.current(item)
            if not isinstance(stream, PdfStream):
                continue
            for entry in lists:
                self._count(1)
                if id(stream) not in entry.read:
                    entry.read.add(id(stream))
                    names = self._names(stream)
                    self._count(len(entry.held) if names is None else min(len(names), len(entry.held)))
                    entry.used |= entry.held if names is None else entry.held & names
        for entry in lists:
            entry.read.add(id(content))

    def _count(self, lookups: int) -> None:
        self.lookups += lookups
        if self.lookups > MAX_LOOKUPS:
            raise PdfSyntaxError(f"it takes more than {MAX_LOOKUPS} lookups to find what still uses the redacted resources")

    def _names(self, stream: PdfStream) -> set[str] | None:
        """Which of the names in question a content stream has, if only in a string; None if it cannot be read."""
        if id(stream) not in self.read:
            names: set[str] | None = set()
            try:
                for match in _NAME.finditer(self.reader.decode_stream(stream)):
                    raw = _ESCAPE.sub(lambda m: bytes([int(m[1], 16)]), match[1]).replace(b"\0", b"")
                    name = _decode_name(raw)
                    if name in self.names:
                        names.add(name)  # type: ignore[union-attr]
            except PdfError:
                names = None
            self.read[id(stream)] = (stream, names)
        return self.read[id(stream)][1]

    def _drop_inherited(self) -> None:
        """Take resources that no page inherits off the page tree."""
        above: set[int] = set()  # the nodes above the pages
        walked: set[int] = set()  # those up to the first with resources
        used: set[int] = set()
        for page, ref in zip(self.reader.pages, self.reader.page_references):
            for seen, inherits in ((above, False), (walked, True)):
                node = page if ref is None else self.current(ref)
                while isinstance(node, PdfDictionary) and not (inherits and "Resources" in node):
                    parent = node.get("Parent")
                    if not isinstance(parent, PdfReference) or parent.number in seen:
                        break
                    seen.add(parent.number)
                    node = self.current(parent)
                    if inherits and isinstance(node, PdfDictionary) and "Resources" in node:
                        used.add(parent.number)
        for number in sorted(above - used - self.pages):
            node = self.current(PdfReference(number))
            if isinstance(node, PdfDictionary) and "Resources" in node:
                node = PdfDictionary(node)
                del node["Resources"]
                self.put(number, node)
