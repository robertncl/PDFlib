"""The structure tree that goes into a new document with the pages it describes.

Internal: used by :class:`pdflib.Assembler` and :class:`pdflib.Editor`. An element of a structure tree (ISO 32000-1:2008, 14.7)
is copied if some of its content is on a copied page, with the elements above it, and with only that
content. An element without any content, such as an empty table cell, goes with the content before it
in the element it is in, or else after it. An element that has content on other pages too is cut: it
does not keep its title, texts and attached files, nor a table's summary and user properties, as they
can say what is on the pages that are left out.

Each call that adds pages gets its own elements, so that the reading order of the result follows its
pages. What the trees name is kept apart: the later of two types, classes or IDs that have one name
but not one meaning gets a new name. The parent tree (14.7.4.4) is made anew.
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Callable, Union

from ._form_copier import _free
from .objects import (NULL, PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference,
                      PdfStream, PdfString)
from .redaction import _WORDS
from .structure import STANDARD_TYPES, resolve_role

if TYPE_CHECKING:
    from ._copier import PageCopier
    from .reader import PdfReader
    from .writer import PdfWriter

_MAX_NODES = 1_000_000  # in a tree: one with more is not copied
_MAX_DEPTH = 200
_MAX_TEXT = 200  # longer names, IDs and languages keep what they are, as many elements may share one
_MAX_LOOK = 100  # objects in an attribute class that is compared with another
_MAX_SPACES = 100  # namespaces
_MAX_HOLES = 5000  # places without content in the parent tree for each part, beyond those that are usual
_MAX_MCID = 0x7FFFFFFF


class _Element:
    __slots__ = ("dictionary", "number", "parent", "depth", "page", "end", "count")

    def __init__(self, dictionary: PdfDictionary, number: int | None, parent: int, depth: int, page: int | None) -> None:
        self.dictionary = dictionary
        self.number = number  # of its object
        self.parent = parent  # its index, or -1
        self.depth = depth
        self.page = page  # the object number of the page that its content is on
        self.end = 0  # the index after the last one in it
        self.count = 0  # how much content is in it


class _Content:
    __slots__ = ("parent", "page", "mcid", "target")

    def __init__(self, parent: int, page: int | None, mcid: int | None, target: int | None) -> None:
        self.parent = parent
        self.page = page
        self.mcid = mcid  # None if it is an object, such as an annotation
        self.target = target  # the object number of that object, or of the form that has the marked content


_Node = Union[_Element, _Content]


class TagTree:
    """The structure tree of a document, read once however many documents its pages go to."""

    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        r = reader.resolve
        self.nodes: list[_Node] = []  # each element before what is in it, in reading order
        self.count = 0  # how much content there is
        self.numbers: dict[int, int] = {}  # indexes of the elements by object number
        self.pages: dict[int, list[int]] = {}  # indexes of the content on each page, by object number
        self.followers: dict[int, list[int]] = {}  # elements without content, by the content they go with
        catalog = reader.catalog
        root = r(catalog.get("StructTreeRoot"))
        self.root = root if isinstance(root, PdfDictionary) else PdfDictionary()
        language = r(catalog.get("Lang"))
        self.language = language if isinstance(language, PdfString) and len(language.value) <= _MAX_TEXT else None
        role_map, class_map = r(self.root.get("RoleMap")), r(self.root.get("ClassMap"))
        self.role_map = role_map if isinstance(role_map, PdfDictionary) else PdfDictionary()
        self.class_map = class_map if isinstance(class_map, PdfDictionary) else PdfDictionary()
        spaces = r(self.root.get("Namespaces"))  # ISO 32000-2, 14.7.4
        self.spaces = [item.number for item in list(spaces)[:_MAX_SPACES] if isinstance(item, PdfReference)] if isinstance(
            spaces, PdfArray) else []
        self._roles: dict[str, str] = {}
        if self._read():
            self._place()
        else:
            self.nodes = []
            self.numbers = {}

    def _read(self) -> bool:
        """Read the nodes; False if there are too many."""
        r = self.reader.resolve
        count = 0
        seen: set[int] = set()  # the elements that are no objects of their own, by id
        stack: list[tuple[PdfObject | None, int, int | None]] = [(self.root.get("K"), -1, None)]
        while stack:
            item, parent, page = stack.pop()
            d = r(item)
            if isinstance(d, PdfArray):  # K: there are no arrays in it
                count += len(d)
                if count > _MAX_NODES:
                    return False
                stack.extend((kid, parent, page) for kid in reversed(d) if not isinstance(r(kid), PdfArray))
                continue
            if isinstance(d, PdfInteger) and parent >= 0 and 0 <= d.value <= _MAX_MCID:
                self.nodes.append(_Content(parent, page, d.value, None))
            if not isinstance(d, PdfDictionary):
                continue
            pg, kind = d.get("Pg"), r(d.get("Type"))
            own = pg.number if isinstance(pg, PdfReference) else page
            if kind == PdfName("MCR"):
                mcid, stream = r(d.get("MCID")), d.get("Stm")
                if isinstance(mcid, PdfInteger) and parent >= 0 and 0 <= mcid.value <= _MAX_MCID:
                    number = stream.number if isinstance(stream, PdfReference) else None
                    self.nodes.append(_Content(parent, own, mcid.value, number))
            elif kind == PdfName("OBJR"):
                target = d.get("Obj")
                if isinstance(target, PdfReference) and parent >= 0:
                    if own is None:
                        annotation = r(target)
                        on = annotation.get("P") if isinstance(annotation, PdfDictionary) else None
                        own = on.number if isinstance(on, PdfReference) else None
                    self.nodes.append(_Content(parent, own, None, target.number))
            elif isinstance(r(d.get("S")), PdfName):
                number = item.number if isinstance(item, PdfReference) else None
                above = self.nodes[parent] if parent >= 0 else None
                depth = above.depth + 1 if isinstance(above, _Element) else 0
                if depth >= _MAX_DEPTH or number in self.numbers or id(d) in seen:
                    continue
                if number is not None:
                    self.numbers[number] = len(self.nodes)
                seen.add(id(d))
                if "K" in d:
                    stack.append((d["K"], len(self.nodes), own))
                self.nodes.append(_Element(d, number, parent, depth, own))
        return True

    def _place(self) -> None:
        """Find what is on each page, and which content the elements without any go with."""
        nodes = self.nodes
        full = bytearray(len(nodes) + 1)  # whether a node has content; the last is the root
        full[-1] = 1
        following = [-1] * len(nodes)  # the first content after each node
        after = -1
        for i in range(len(nodes) - 1, -1, -1):
            node = nodes[i]
            following[i] = after
            if isinstance(node, _Content):
                full[i] = 1
                after = i
            else:
                node.end = max(node.end, i + 1)
            if node.parent >= 0:
                above = nodes[node.parent]
                assert isinstance(above, _Element)
                above.end = max(above.end, node.end if isinstance(node, _Element) else i + 1)
                above.count += node.count if isinstance(node, _Element) else 1
                full[node.parent] |= full[i]
            elif isinstance(node, _Element):
                self.count += node.count
        before = -1
        for i, node in enumerate(nodes):
            if isinstance(node, _Content):
                before = i
                if node.page is not None:
                    self.pages.setdefault(node.page, []).append(i)
            elif not full[i] and full[node.parent]:
                near = before if before > node.parent else following[i]
                if near >= 0:
                    self.followers.setdefault(near, []).append(i)

    def flag(self, key: str) -> bool:
        """An entry of the mark information dictionary (14.7.1)."""
        info = self.reader.resolve(self.reader.catalog.get("MarkInfo"))
        return isinstance(info, PdfDictionary) and self.reader.resolve(info.get(key)) == PdfBoolean(True)

    def role(self, name: str) -> str:
        found = self._roles.get(name)
        if found is None:
            found = self._roles[name] = resolve_role(self.reader, self.role_map, name)
        return found


class _Part:
    """The elements for pages that were added together: a copy of each page at most."""

    def __init__(self, source: "TagCopier", pages: dict[int, PdfReference], order: dict[int, int] | None) -> None:
        self.source = source
        self.pages = pages  # the copies, by the object numbers in the source
        self.order = order  # the places of the pages, if the source has them in another order
        self.content: list[int] = []  # indexes
        self.refs: dict[int, PdfReference] = {}  # the elements in the result, by index
        self.kids: dict[int, list[int]] = {}  # what each element here has, by index; -1: the elements at the top
        self.ids: dict[bytes, str] = {}  # new ones, by the old
        self.cut: set[int] = set()  # the elements here that have content on other pages too, by index
        # Attributes with new IDs, by the id of the old, with the old itself; None: as before.
        self.changed: dict[int, tuple[PdfObject, PdfReference | None]] = {}
        self.bare: dict[int, tuple[PdfObject, PdfReference | None]] = {}  # the same, for elements that are cut


class TagCopier:
    """The elements of one document that go into the result with their pages."""

    def __init__(self, merged: "MergedTags", copier: "PageCopier") -> None:
        self.merged = merged
        self.copier = copier
        self.tree = copier.reader._tag_tree()
        self._types: dict[str, PdfName | None] = {}  # new names; None: as before
        self._classes: dict[str, PdfName] = {}
        self._class_lists: dict[int, tuple[PdfObject, PdfReference | None]] = {}  # as _Part.changed

    def add(self, pages: list[tuple[int, int, PdfReference]]) -> None:
        """Choose the content on pages that are added together: each page's index, object number and copy."""
        copies: list[list[tuple[int, int, PdfReference]]] = []  # a page may be there more than once
        times: dict[int, int] = {}
        for entry in pages:
            times[entry[1]] = time = times.get(entry[1], -1) + 1
            if time == len(copies):
                copies.append([])
            copies[time].append(entry)
        for copy in copies:
            in_order = all(a[0] < b[0] for a, b in zip(copy, copy[1:]))
            part = _Part(self, {number: ref for _, number, ref in copy},
                         None if in_order else {number: place for place, (_, number, _) in enumerate(copy)})
            self._choose(part)
            if part.content:
                self.merged.parts.append(part)

    def _choose(self, part: _Part) -> None:
        elsewhere: list[_Content] = []  # not on the page itself
        for number, target in part.pages.items():
            for i in self.tree.pages.get(number, ()):
                node = self.tree.nodes[i]
                assert isinstance(node, _Content)
                if node.target is None:
                    if target.number not in self.merged.page_keys:
                        self.merged.page_keys[target.number] = self.merged.take_key()
                elif node.target in self._keys(node):
                    continue  # it is copied once, so only the first part has it
                else:
                    elsewhere.append(node)
                part.content.append(i)
        for node in elsewhere:
            if node.target not in self._keys(node):
                self._keys(node)[node.target] = self.merged.take_key()  # type: ignore[index]
        part.content.sort()

    def _keys(self, node: _Content) -> dict[int, int]:
        return self.copier.object_keys if node.mcid is None else self.copier.form_keys

    def arrange(self, part: _Part) -> None:
        """Find a part's elements, when the pages are copied."""
        nodes, order = self.tree.nodes, part.order
        if order is not None:  # the first pages first, so that an element is met with its first page
            part.content.sort(key=lambda i: (order[nodes[i].page], i))  # type: ignore[index]
        kept: dict[int, int] = {}  # each node's place: that of the first page it has content on
        for i in part.content:
            node = nodes[i]
            assert isinstance(node, _Content)
            if node.target is not None and node.target not in self.copier.keyed:
                continue  # the copy of the page does not have it
            place = order[node.page] if order is not None else 0  # type: ignore[index]
            for first in (i, *self.tree.followers.get(i, ())):
                at = first
                while at >= 0 and at not in kept:
                    kept[at] = place
                    at = nodes[at].parent
                if first != i:
                    kept.update((k, place) for k in range(first, nodes[first].end))  # type: ignore[union-attr]
        ids: dict[str, PdfReference] = {}
        for i in sorted(kept):
            node = nodes[i]
            part.kids.setdefault(node.parent, []).append(i)
            if isinstance(node, _Element):
                part.refs[i] = self.copier.register_object(node.number)
                name = self.copier.reader.resolve(node.dictionary.get("ID"))
                if isinstance(name, PdfString) and len(name.value) <= _MAX_TEXT:
                    ids.setdefault(name.value.decode("latin-1"), part.refs[i])
        if order is not None:
            for below in part.kids.values():
                below.sort(key=lambda i: (kept[i], i))
        part.cut = self._cut(part)
        self.merged.take_ids(ids, part)

    def _cut(self, part: _Part) -> set[int]:
        """The elements of a part that have content on other pages too. One without any content
        counts as the element it is in, or as cut if it says that it is on another page."""
        nodes = self.tree.nodes
        here = {-1: 0}  # how much content of each element is on the pages
        for number in part.pages:
            for i in self.tree.pages.get(number, ()):
                at = above = nodes[i].parent
                while at not in here:
                    here[at] = 0
                    at = nodes[at].parent
                here[above] += 1
        for i in sorted(here, reverse=True)[:-1]:  # without the root
            here[nodes[i].parent] += here[i]
        cut = {-1} if here[-1] < self.tree.count else set()
        for i in part.refs:  # each after the one it is in
            node = nodes[i]
            assert isinstance(node, _Element)
            page = node.dictionary.get("Pg")
            if (here.get(i, 0) < node.count if node.count else
                    node.parent in cut or isinstance(page, PdfReference) and page.number not in part.pages):
                cut.add(i)
        return cut

    def write(self, part: _Part) -> list[PdfReference]:
        """Write a part's elements, when all parts are arranged. Returns those at the top."""
        for i, ref in part.refs.items():  # of several copies of an element, the part's own is referred to
            self.copier.map_object(self.tree.nodes[i].number, ref)  # type: ignore[union-attr]
        for i, ref in part.refs.items():
            self.merged.writer.set(ref, self._copy(part, i, part.refs, part.kids.get(i, [])))
        self.copier._drain()
        return [part.refs[i] for i in part.kids.get(-1, [])]

    def _copy(self, part: _Part, i: int, refs: dict[int, PdfReference], kids: list[int]) -> PdfDictionary:
        node = self.tree.nodes[i]
        assert isinstance(node, _Element)
        copy, cut = self.copier._copy_direct, i in part.cut
        d = PdfDictionary()
        for key, value in node.dictionary.items():
            if key == "S":
                d["S"] = self._type(value, "NS" in node.dictionary)
            elif key == "ID":
                name = self.copier.reader.resolve(value)
                new = part.ids.get(name.value) if isinstance(name, PdfString) else None
                d["ID"] = _id(new) if new is not None else copy(value)
            elif key == "A":
                attributes = self._attributes(part, value, cut)
                d["A"] = attributes if attributes is not None else copy(value)
            elif key == "C":
                d["C"] = self._class_list(value) or copy(value)
            elif key not in ("P", "K", "Pg") and not (cut and key in _WORDS):
                d[key] = copy(value)
        d["P"] = refs[node.parent] if node.parent >= 0 else self.merged.root
        if node.parent < 0 and "Lang" not in d and self.merged.languages_differ and self.tree.language is not None:
            d["Lang"] = self.tree.language
        if node.page in part.pages:
            d["Pg"] = part.pages[node.page]
        items: list[object] = []
        for kid in kids:
            content = self.tree.nodes[kid]
            items.append(refs[kid] if isinstance(content, _Element) else self._content(part, content, node, refs[i]))
        if items:
            d["K"] = items[0] if len(items) == 1 else items
        return d

    def _content(self, part: _Part, content: _Content, element: _Element, ref: PdfReference) -> object:
        """What an element has for some content of its. Notes the element for the parent tree."""
        page = part.pages[content.page]  # type: ignore[index]
        parents = self.merged.parents
        if content.mcid is None:
            parents.setdefault(self.copier.object_keys[content.target], ref)  # type: ignore[index]
            return {"Type": PdfName("OBJR"), "Pg": page, "Obj": self.copier.copy_of(content.target)}
        key = self.merged.page_keys[page.number] if content.target is None else self.copier.form_keys[content.target]
        parents.setdefault(key, {}).setdefault(content.mcid, ref)  # type: ignore[union-attr]
        if content.target is not None:
            return {"Type": PdfName("MCR"), "Pg": page, "Stm": self.copier.copy_of(content.target), "MCID": content.mcid}
        if content.page == element.page:
            return content.mcid
        return {"Type": PdfName("MCR"), "Pg": page, "MCID": content.mcid}

    def _type(self, value: PdfObject, in_space: bool) -> PdfObject:
        """An element's type (14.7.3), with a new name if another document has it for something else.
        One in a namespace keeps its name: that says what it is."""
        name = self.copier.reader.resolve(value)
        assert isinstance(name, PdfName)
        if len(name.value) > _MAX_TEXT:
            return self.copier._copy_direct(value)
        if in_space:
            self.merged.add_role(name.value, self.tree.role(name.value))
            return self.copier._copy_direct(value)
        if name.value not in self._types:
            role = self.tree.role(name.value)
            if len(role) > _MAX_TEXT:
                role = name.value
            if role not in STANDARD_TYPES and role != name.value:  # another document can have a type of that name
                role = self.merged.type_name(role, role, self.tree)
            new = self.merged.type_name(name.value, role, self.tree)
            self._types[name.value] = PdfName(new) if new != name.value else None
        return self._types[name.value] or self.copier._copy_direct(value)

    def _class_list(self, value: PdfObject) -> PdfObject | None:
        """An element's attribute classes (14.7.5.2), a name or an array of names and revision numbers,
        if they have new names."""
        resolve = self.copier.reader.resolve
        old = resolve(value)
        if not isinstance(old, PdfArray):
            new = self._class(old) if isinstance(old, PdfName) else old
            return new if new is not old else None
        if id(old) not in self._class_lists:
            self._class_lists[id(old)] = (old, self._changed(old, lambda item: self._class(item) if isinstance(
                item, PdfName) else item if isinstance(item, PdfInteger) else NULL))
        return self._class_lists[id(old)][1]

    def _changed(self, array: PdfArray, now: Callable[[PdfObject], PdfObject]) -> PdfReference | None:
        """A new array of what ``now`` gives for each item, or None if that is the item itself for all. An item
        that stays is copied as it is in the array: many arrays can refer to one long name."""
        items = [self.copier.reader.resolve(item) for item in array]
        new = [now(item) for item in items]
        if all(a is b for a, b in zip(items, new)):
            return None
        return self.merged.writer.add(PdfArray([
            self.copier._copy_direct(entry) if a is b else b for entry, a, b in zip(array, items, new)]))

    def _class(self, name: PdfName) -> PdfName:
        if name.value not in self.tree.class_map or len(name.value) > _MAX_TEXT:
            return name
        if name.value not in self._classes:
            self._classes[name.value] = PdfName(self.merged.class_name(name.value, self))
        new = self._classes[name.value]
        return name if new == name else new

    def _attributes(self, part: _Part, value: PdfObject, cut: bool) -> PdfObject | None:
        """An element's attributes, a dictionary or an array (14.7.5), if they are not as before:
        see :meth:`_attribute`."""
        resolve = self.copier.reader.resolve
        old = resolve(value)
        if not part.ids and not cut:
            return None
        if not isinstance(old, PdfArray):
            return self._attribute(part, old, cut)
        done = part.bare if cut else part.changed
        if id(old) not in done:
            new = [self._attribute(part, resolve(item), cut) for item in old]
            ref = None
            if any(now is not None for now in new):
                items = []
                for i, item in enumerate(old):
                    if new[i] is NULL or i > 0 and new[i - 1] is NULL and isinstance(resolve(item), PdfInteger):
                        continue  # left out, with its revision number
                    items.append(new[i] if new[i] is not None else self.copier._copy_direct(item))
                ref = self.merged.writer.add(PdfArray(items))
            done[id(old)] = (old, ref)
        return done[id(old)][1]

    def _attribute(self, part: _Part, old: PdfObject, cut: bool) -> PdfObject | None:
        """Some attributes, if they have new Headers or are of an element that is cut and say what
        is in it. Then a table's summary and a field's description are left out, and user properties
        are NULL."""
        d = old.dictionary if cut and isinstance(old, PdfStream) else old
        if not isinstance(d, PdfDictionary):
            return None
        if cut and self.copier.reader.resolve(d.get("O")) == PdfName("UserProperties"):
            return NULL
        headers = self._headers(part, d)
        says = cut and ("Summary" in d or "Desc" in d)
        if headers is None and not says:
            return None
        done = part.bare if says else part.changed
        if id(old) not in done:
            without = (("Summary", "Desc") if says else ()) + (("Headers",) if headers is not None else ())
            copy = PdfDictionary({key: NULL if key in without else self.copier._copy_direct(v) for key, v in d.items()})
            if headers is not None:
                copy["Headers"] = headers
            done[id(old)] = (old, self.merged.writer.add(copy))
        return done[id(old)][1]

    def _headers(self, part: _Part, d: PdfDictionary) -> PdfReference | None:
        """The IDs of a cell's headers (14.8.5.7), if there are new ones."""
        headers = self.copier.reader.resolve(d.get("Headers"))
        if not part.ids or not isinstance(headers, PdfArray):
            return None
        if id(headers) not in part.changed:
            part.changed[id(headers)] = (headers, self._changed(headers, lambda item: NULL if not isinstance(
                item, PdfString) else _id(part.ids[item.value]) if item.value in part.ids else item))
        return part.changed[id(headers)][1]


class MergedTags:
    """The structure tree of the result, made of those of the documents that its pages are from."""

    def __init__(self, writer: "PdfWriter") -> None:
        self.writer = writer
        self.sources: dict[int, TagCopier] = {}  # by the id of their readers
        self.parts: list[_Part] = []  # in the order of the pages
        #: What the parent tree has for each key: an element, or the elements of marked content by MCID.
        self.parents: dict[int, PdfReference | dict[int, PdfReference]] = {}
        self.pages = 0  # how many are of tagged documents
        self.page_keys: dict[int, int] = {}  # by the object number of the page
        self.languages_differ = False
        self.root: PdfReference | None = None
        self._next_key = 0
        self._types: dict[str, str] = {}  # what those that are not standard stand for: themselves if nothing
        self._new_types: dict[tuple[str, str], str] = {}  # by the old name and what it stands for
        self._last_types: dict[str, int] = {}  # the number last given to a name
        self._classes: dict[str, tuple[TagTree, str]] = {}  # each one's document and its name there
        self._new_classes: dict[str, tuple[TagCopier, str]] = {}  # those of them that are copied
        self._last_classes: dict[str, int] = {}
        self._ids: dict[str, PdfReference | None] = {}  # a character for each byte
        self._last_ids: dict[str, int] = {}
        self._known_types: set[str] = set()  # those the document has that the elements join

    def join(self, tree: TagTree, first_key: int) -> None:
        """Say that the elements join those of a document, whose parent tree has no keys from ``first_key`` on."""
        self._next_key = first_key
        for name in tree.role_map:
            self._types[name] = tree.role(name)
        for node in tree.nodes:
            if isinstance(node, _Element):
                kind, name = tree.reader.resolve(node.dictionary.get("S")), tree.reader.resolve(node.dictionary.get("ID"))
                if isinstance(kind, PdfName) and kind.value not in STANDARD_TYPES:
                    self._types.setdefault(kind.value, kind.value)
                if isinstance(name, PdfString) and len(name.value) <= _MAX_TEXT:
                    self._ids[name.value.decode("latin-1")] = None
        self._known_types = set(self._types)
        self._classes = {name: (tree, name) for name in tree.class_map}

    def add(self, copier: "PageCopier", pages: list[tuple[int, int, PdfReference]]) -> None:
        """The elements for pages that are added together, before these are copied."""
        if id(copier.reader) not in self.sources:
            copier.tags = self.sources[id(copier.reader)] = TagCopier(self, copier)
        if self.sources[id(copier.reader)].tree.nodes:
            self.pages += len(pages)
            self.sources[id(copier.reader)].add(pages)

    def take_key(self) -> int:
        self._next_key += 1
        return self._next_key - 1

    def type_name(self, name: str, role: str, tree: TagTree) -> str:
        """The name in the result for a type that stands for ``role``, which is itself if that is nothing
        else. The names of standard types only stand for themselves here."""
        if name == role if name in STANDARD_TYPES else self._types.setdefault(name, role) == role:
            return name
        new = self._new_types.get((name, role))
        if new is None:
            new = self._new_types[name, role] = _free(name, self._last_types, self._types, tree.role_map)
            self._types[new] = role if role != name else new
        return new

    def add_role(self, name: str, role: str) -> None:
        """What a type in a namespace stands for, for readers that do not know namespaces."""
        if name not in STANDARD_TYPES and role in STANDARD_TYPES:
            self._types.setdefault(name, role)

    def class_name(self, name: str, source: TagCopier) -> str:
        """The name in the result for a class. Documents share one that has the same attributes in both."""
        new, other = name, self._classes.get(name)
        if other is not None:
            look = _look(source.tree, name)
            if other[0] is source.tree and other[1] == name or look is not None and look == _look(*other):
                return name
            new = _free(name, self._last_classes, self._classes, source.tree.class_map)
        self._classes[new] = (source.tree, name)
        self._new_classes[new] = (source, name)
        return new

    def take_ids(self, ids: dict[str, PdfReference], part: _Part) -> None:
        """Note the IDs of a part's elements (14.7.2), with new ones for those that another part has."""
        for name, ref in ids.items():
            new = name
            if name in self._ids:
                new = part.ids[name.encode("latin-1")] = _free(name, self._last_ids, self._ids, ids)
            self._ids[new] = ref

    def write(self, pages: int) -> dict[str, object]:
        """Write the tree when the ``pages`` pages of the result are copied. Returns the catalog's entries."""
        if not self.parts:
            return {}
        sources = [source for source in self.sources.values() if source.tree.nodes]
        # How the catalog describes the result holds for pages without tags too.
        everywhere = self.pages == pages
        languages = {source.tree.language.value if source.tree.language is not None else None for source in sources}
        self.languages_differ = not everywhere or len(languages) > 1
        self.root = self.writer.reserve()
        for part in self.parts:
            part.source.arrange(part)
        top = [ref for part in self.parts for ref in part.source.write(part)]
        tree: dict[str, object] = {"Type": PdfName("StructTreeRoot"), "K": top[0] if len(top) == 1 else top,
                                   "ParentTree": self.writer.add({"Nums": self.parent_entries()}),
                                   "ParentTreeNextKey": self._next_key}
        ids = self.new_ids()
        if ids:
            tree["IDTree"] = self.writer.add({"Names": [
                item for name in sorted(ids) for item in (_id(name), ids[name])]})
        roles = self.new_roles()
        if roles:
            tree["RoleMap"] = roles
        if self._new_classes:
            tree["ClassMap"] = self.new_classes()
        spaces = self.new_spaces()
        if spaces:
            tree["Namespaces"] = spaces
        self.writer.set(self.root, tree)
        entries: dict[str, object] = {"StructTreeRoot": self.root}
        flags = {key: True for key in ("Marked", "Suspects", "UserProperties")
                 if (all if key == "Marked" else any)(source.tree.flag(key) for source in sources)}
        if not everywhere:
            flags.pop("Marked", None)
        if flags:
            entries["MarkInfo"] = flags
        if not self.languages_differ and sources[0].tree.language is not None:
            entries["Lang"] = sources[0].tree.language
        return entries

    @property
    def next_key(self) -> int:
        return self._next_key

    def parent_entries(self) -> list[object]:
        """The keys and values of the parent tree, when the elements are written."""
        nums: list[object] = []
        spare = _MAX_HOLES * len(self.parts)
        for key in sorted(self.parents):
            entry = self.parents[key]
            if isinstance(entry, dict):
                length, plenty = max(entry) + 1, 16 * len(entry) + 256
                if length > plenty:  # a small file can use large numbers on each page
                    length = min(length, plenty + spare)
                    spare -= length - plenty
                nums += [key, [entry.get(mcid, NULL) for mcid in range(length)]]
            else:
                nums += [key, entry]
        return nums

    def new_ids(self) -> dict[str, PdfReference]:
        return {name: ref for name, ref in self._ids.items() if ref is not None}

    def new_roles(self) -> dict[str, PdfName]:
        return {name: PdfName(role) for name, role in self._types.items()
                if role != name and name not in self._known_types}

    def new_classes(self) -> dict[str, PdfObject]:
        return {name: source.copier._copy_direct(source.tree.class_map[own])
                for name, (source, own) in self._new_classes.items()}

    def new_spaces(self) -> list[PdfReference]:
        """The namespaces that elements are in. The last to be asked for: it ends the copying."""
        spaces: list[PdfReference] = []
        for source in self.sources.values():
            if not source.tree.nodes:
                continue
            source.copier._drain()
            for number in source.tree.spaces:
                ref = source.copier.copy_of(number)
                if ref is not None:
                    spaces.append(ref)
        return spaces


def _id(name: str) -> PdfString:
    return PdfString(name.encode("latin-1"))


def _look(tree: TagTree, name: str) -> bytes | None:
    """The bytes of a class's attributes, or None if they refer to other objects or are long."""
    value = tree.reader.resolve(tree.class_map[name])
    stack = [value]
    count = 0
    while stack:
        item = stack.pop()
        count += 1
        if isinstance(item, (PdfReference, PdfStream)) or count + len(stack) > _MAX_LOOK or isinstance(
                item, (PdfString, PdfName)) and len(item.value) > _MAX_TEXT:
            return None
        if isinstance(item, (PdfArray, PdfDictionary)):
            stack.extend(item.values() if isinstance(item, PdfDictionary) else item)
    return value.to_bytes()
