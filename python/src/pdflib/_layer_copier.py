"""Keeps the settings of the layers (optional content, ISO 32000-1:2008, 8.11) that copied pages use.

Internal: the public API is :class:`pdflib.Assembler` and :meth:`pdflib.Editor.insert_pages`.

The groups themselves are copied with the content, images and annotations that name them. Whether a group shows is
not said there but in the source's catalog: in the default configuration (8.11.4.3) of its OCProperties, without which
every group shows. So what it says about the groups that were copied goes into the configuration of the result: which
are hidden or locked, their places in the viewer's list with the groups and labels above them, the radio groups they
are in, and which of their usages apply when the document is shown, printed or exported.
"""

from __future__ import annotations

import itertools
from collections.abc import Iterable, Sequence
from typing import TYPE_CHECKING, Any

from .errors import PdfError
from .layers import MAX_ORDER_DEPTH, MAX_ORDER_ITEMS, Settings
from .objects import NULL, PdfArray, PdfDictionary, PdfName, PdfObject, PdfReference, PdfString

if TYPE_CHECKING:
    from ._copier import PageCopier
    from .reader import PdfReader

_VIEW = ["View"]
_MAX_NAMES = 32  # read of an array of names

# What a usage application dictionary (Table 103) can say: its event, and one of its categories.
_USES = [(event, category) for event in ("View", "Print", "Export") for category in (
    "CreatorInfo", "Language", "Export", "Zoom", "Print", "View", "User", "PageElement")]


class _Group:
    """What the default configuration says about a group."""

    __slots__ = ("place", "visible", "locked", "intents", "counts", "uses", "radio", "items")

    def __init__(self, place: int, visible: bool, intents: list[str], counts: bool) -> None:
        self.place = place  # in the list of all groups
        self.visible = visible
        self.locked = False
        self.intents = intents
        self.counts = counts  # whether the configuration is for one of its intents: otherwise it always shows
        self.uses: set[int] = set()  # indexes in _USES
        self.radio: list[int] = []  # the radio groups it is in
        self.items: list[int] = []  # its places in the viewer's list


class LayerTree:
    """The groups of a document and its default configuration, read once however many documents its pages go to.
    What cannot be read is taken as missing, as viewers do: the pages can still be copied."""

    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.groups: dict[int, _Group] = {}  # by object number
        # The viewer's list: for each item the index of the array it is in (-1 for the outermost), the reference to
        # its group (None for an array), and for an array the index of the group that it is under (or -1).
        self.order: list[tuple[int, PdfReference | None, int]] = []
        self.labels: dict[int, PdfObject] = {}  # of the arrays that have one
        self.config_intents = _VIEW  # what the configuration is for
        self._unreadable: set[int] = set()  # objects: tried only once
        r = self._read
        properties = r(reader.catalog.get("OCProperties"))
        listed = r(properties.get("OCGs")) if isinstance(properties, PdfDictionary) else None
        if not isinstance(properties, PdfDictionary) or not isinstance(listed, PdfArray):
            return
        found = r(properties.get("D"))
        config = found if isinstance(found, PdfDictionary) else PdfDictionary()
        shown = r(config.get("BaseState")) != PdfName("OFF")
        self.config_intents = intents = self._intents(config)
        for item in listed:
            if isinstance(item, PdfReference) and item.number not in self.groups:
                group = r(item)
                if isinstance(group, PdfDictionary):
                    own = self._intents(group)
                    self.groups[item.number] = _Group(len(self.groups), shown, own, counts(intents, own))
        for group in self._members(config.get("ON")):
            group.visible = True
        for group in self._members(config.get("OFF")):
            group.visible = False
        for group in self._members(config.get("Locked")):
            group.locked = True
        self._read_radio_groups(r(config.get("RBGroups")))
        self._read_uses(r(config.get("AS")))
        self._read_order(config.get("Order"))

    def _read(self, value: PdfObject | None) -> PdfObject:
        if isinstance(value, PdfReference):
            if value.number in self._unreadable:
                return NULL
            try:
                return self.reader.resolve(value)
            except PdfError:
                self._unreadable.add(value.number)
                return NULL
        return self.reader.resolve(value)

    def _intents(self, d: PdfDictionary) -> list[str]:
        """The names in the Intent of a group or configuration (Tables 98 and 101)."""
        return self._names(d["Intent"]) if "Intent" in d else _VIEW

    def _names(self, value: PdfObject | None) -> list[str]:
        value = self._read(value)
        items = [self._read(item) for item in itertools.islice(value, _MAX_NAMES)] if isinstance(
            value, PdfArray) else [value]
        return [item.value for item in items if isinstance(item, PdfName)]

    def _members(self, value: PdfObject | None) -> list[_Group]:
        value = self._read(value)
        return [self.groups[item.number] for item in value if isinstance(item, PdfReference) and (
            item.number in self.groups)] if isinstance(value, PdfArray) else []

    def _read_radio_groups(self, listed: PdfObject) -> None:
        seen: set[int] = set()
        for i, item in enumerate(listed if isinstance(listed, PdfArray) else ()):
            if isinstance(item, PdfReference):
                if item.number in seen:
                    continue
                seen.add(item.number)
            for group in self._members(item):
                if not group.radio or group.radio[-1] != i:
                    group.radio.append(i)

    def _read_uses(self, listed: PdfObject) -> None:
        r = self._read
        done: dict[int, set[int]] = {}  # the uses read of each array of groups
        seen: set[int] = set()
        for item in listed if isinstance(listed, PdfArray) else ():
            if isinstance(item, PdfReference):
                if item.number in seen:
                    continue
                seen.add(item.number)
            d = r(item)
            if not isinstance(d, PdfDictionary):
                continue
            event, categories, groups = r(d.get("Event")), self._names(d.get("Category")), d.get("OCGs")
            uses = {i for i, use in enumerate(_USES) if event == PdfName(use[0]) and use[1] in categories}
            if isinstance(groups, PdfReference):
                uses -= done.setdefault(groups.number, set())
                done[groups.number] |= uses
            if uses:
                for group in self._members(groups):
                    group.uses |= uses

    def _read_order(self, order: PdfObject | None) -> None:
        stack: list[tuple[PdfObject | None, int, int]] = [(order, -1, 0)]
        seen: set[int] = set()
        budget = MAX_ORDER_ITEMS  # items looked at, in all the arrays together
        while stack and budget > 0:
            array, index, depth = stack.pop()
            if isinstance(array, PdfReference):
                if array.number in seen:
                    continue
                seen.add(array.number)
            array = self._read(array)
            if not isinstance(array, PdfArray):
                continue
            above = -1
            for i, item in enumerate(itertools.islice(array, budget)):
                budget -= 1
                if isinstance(item, PdfReference) and item.number in self.groups:
                    above = len(self.order)
                    self.groups[item.number].items.append(above)
                    self.order.append((index, item, -1))
                    continue
                value = self._read(item)
                if isinstance(value, PdfArray) and depth < MAX_ORDER_DEPTH:
                    stack.append((item, len(self.order), depth + 1))
                    self.order.append((index, None, above))
                elif isinstance(value, PdfString) and i == 0 and index >= 0:
                    self.labels[index] = item
                above = -1

    def listed(self, numbers: Iterable[int]) -> list[int]:
        """The items of the viewer's list that these groups have, and what they are in: the arrays, and the group
        before an array without a label, as the groups in the array are under it."""
        kept: set[int] = set()
        for number in numbers:
            for i in self.groups[number].items:
                while i >= 0 and i not in kept:
                    kept.add(i)
                    parent, _, above = self.order[i]
                    if above >= 0 and i not in self.labels:
                        kept.add(above)
                    i = parent
        return sorted(kept)


def counts(intents: Sequence[str], own: Sequence[str]) -> bool:
    """Whether a configuration for ``intents`` says something about a group with its ``own`` (8.11.2.3)."""
    return "All" in intents or any(name in intents for name in own)


def copied_settings(copiers: Iterable["PageCopier"], intents: Sequence[str] = _VIEW) -> Settings | None:
    """What a configuration for ``intents`` has to say about the groups that were copied, or None if there are none.
    The groups above them in the viewer's list are copied too."""
    out = Settings()
    uses: dict[int, list[PdfReference]] = {}
    for copier in copiers:
        tree = copier.reader._layer_tree()
        used = tree.groups.keys() & copier.copied()  # looks up the numbers of the shorter one
        items = tree.listed(used)
        arrays: dict[int, list[Any]] = {-1: out.order}
        for i in items:
            parent, ref, _ = tree.order[i]
            if ref is None:
                arrays[i] = [copier.copy_object(tree.labels[i])] if i in tree.labels else []
                arrays[parent].append(arrays[i])
            elif isinstance(copy := copier.copy_object(ref), PdfReference):
                used.add(ref.number)
                arrays[parent].append(copy)
        radio: dict[int, list[PdfReference]] = {}
        for number in sorted(used, key=lambda number: tree.groups[number].place):
            group, copied = tree.groups[number], copier.copy_of(number)
            assert copied is not None
            out.groups.append(copied)
            if group.locked:
                out.locked.append(copied)
            for i in group.radio:
                radio.setdefault(i, []).append(copied)
            (out.shown if group.visible or not group.counts else out.hidden).append(copied)
            if group.counts:
                for use in group.uses:
                    uses.setdefault(use, []).append(copied)
                if intents and not counts(intents, group.intents):  # it would always show in the result
                    changed = copier.copy_object(tree.reader.get(PdfReference(number)))
                    assert isinstance(changed, PdfDictionary)
                    changed["Intent"] = [PdfName(name) for name in (*group.intents, intents[0])]
                    copier.writer.set(copied, changed)
        out.radio_groups += [refs for _, refs in sorted(radio.items()) if len(refs) > 1]
    out.uses = [{"Event": PdfName(_USES[i][0]), "OCGs": refs, "Category": [PdfName(_USES[i][1])]}
                for i, refs in sorted(uses.items())]
    return out if out.groups else None
