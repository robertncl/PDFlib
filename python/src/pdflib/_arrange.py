"""Pages that an :class:`~pdflib.Editor` moves, deletes and adds.

Internal. The page tree (ISO 32000-1:2008, 7.7.3) becomes one node with every
page, which then states itself what it inherited from the nodes between. What
belongs to a deleted page leaves the document with it: its annotations, their
form fields (12.7.3), the bookmarks (12.3.3) and named destinations (12.3.2.3)
that open it, and its content in the structure tree (14.7). Every other
reference to the page becomes null. Each page keeps its page label (12.4.2).
"""

from __future__ import annotations

from collections.abc import Callable
from typing import TYPE_CHECKING

from ._copier import INHERITABLE
from .document import _destination
from .errors import PdfSyntaxError
from .navigation import label_ranges, page_labels_tree, _Label
from .objects import NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, to_pdf
from .outline import MAX_DEPTH, MAX_ITEMS, _OutlineReader

if TYPE_CHECKING:
    from .reader import PdfReader

_MAX_NODES = 1_000_000  # read of the form, of a name or number tree, and of the structure tree
_MAX_INHERIT_DEPTH = 64
_MAX_NUMBER = 2**31 - 1  # of a page label
_WIDGET = PdfName("Widget")


class _Node:
    """A bookmark, a form field or a structure element, with what is in it."""

    __slots__ = ("dictionary", "ref", "parent", "kids", "page", "top", "lost", "changed", "gone", "visible")

    def __init__(self, dictionary: PdfDictionary, ref: PdfReference | None, parent: "_Node | None",
                 page: int | None = None) -> None:
        self.dictionary = dictionary
        self.ref = ref
        self.parent = parent
        self.kids: list[_Node | PdfObject] = []
        self.page = page  # an element's: the object number of the page its content is on; a bookmark's: the page's index
        self.top: float | None = None
        self.lost = False  # something in it is gone
        self.changed = False  # it is to be written again
        self.gone = False
        self.visible = 0  # a bookmark's: how many below it show when it is open


class Arranger:
    """Writes the pages of ``reader`` in ``order``: for each page, its index in the file
    (None for a new one) and its reference (None for one that is no object of its own).
    ``current`` gives an object as the edit leaves it, and ``put`` replaces one."""

    def __init__(self, reader: "PdfReader", order: list[tuple[int | None, PdfReference | None]],
                 current: Callable[[PdfObject | None], PdfObject], put: Callable[[PdfReference, PdfObject], None],
                 add: Callable[[object], PdfReference], copied: Callable[[PdfObject], None]) -> None:
        self.reader = reader
        self.order = order
        self.current = current
        self.put = put
        self.add = add
        self.copied = copied
        self.catalog_ref: PdfReference = reader.trailer["Root"]  # type: ignore[assignment]
        self.catalog = PdfDictionary(current(self.catalog_ref))  # type: ignore[arg-type]
        self.refs = reader.page_references
        kept = {source for source, _ in order}
        self.deleted = [i for i in range(len(self.refs)) if i not in kept]
        self.gone = {ref.number for i in self.deleted if (ref := self.refs[i]) is not None}  # the pages
        self.dropped: dict[int, PdfReference] = {}  # their annotations
        self.listed: set[int] = set()  # the annotations of the pages that stay
        self.keys: set[int] = set()  # of the deleted pages and annotations, in the parent tree
        self.destinations = _OutlineReader(reader)

    def write(self) -> None:
        self._write_labels()
        self._write_tree()
        if self.deleted:
            self._drop_annotations()
            for i in self.deleted:
                ref = self.refs[i]
                if ref is not None:
                    self.put(ref, NULL)
            self._prune_fields()
            self._prune_outline()
            self._prune_destinations()
            self._prune_structure()
        sources = [source for source, _ in self.order if source is not None]
        if sources != sorted(sources):
            self._order_structure()
        old = self.current(self.catalog_ref)
        assert isinstance(old, PdfDictionary)
        if len(old) != len(self.catalog) or any(self.catalog.get(key) is not value for key, value in old.items()):
            self.put(self.catalog_ref, self.catalog)

    def _save(self, entry: PdfObject | None, holder: PdfDictionary, key: str, value: PdfDictionary) -> None:
        """Replace the dictionary that ``holder`` has as ``key``, which is ``entry``."""
        if isinstance(entry, PdfReference):
            self.put(entry, value)
        else:
            holder[key] = value

    # -- the page tree ----------------------------------------------------------

    def _write_tree(self) -> None:
        entry = self.catalog.get("Pages")
        old = self.current(entry)
        if isinstance(entry, PdfReference) and isinstance(old, PdfDictionary) and entry.number not in {
                ref.number for ref in self.refs if ref is not None}:
            root, root_ref = PdfDictionary(old), entry
        else:  # damaged: the tree is no object of its own, or it is a page itself
            root, root_ref = PdfDictionary(), self.add(NULL)
            self.catalog["Pages"] = root_ref
        shared: dict[int, tuple[PdfObject, PdfReference]] = {}  # resources in the tree itself, by id
        kids: list[PdfObject] = []
        for source, ref in self.order:
            d = self.current(ref) if ref is not None else self.reader._page_dicts()[source]  # type: ignore[index]
            assert isinstance(d, PdfDictionary)
            parent = d.get("Parent")
            if ref is not None and isinstance(parent, PdfReference) and parent.number == root_ref.number:
                kids.append(ref)  # it still inherits what it did
                continue
            if ref is None:
                self.copied(d)
            d = PdfDictionary(d)
            if ref is None:
                d.pop("StructParents", None)  # it may be that of an equal page, and no element can name this one
            if source is None:  # a new page takes nothing from the tree
                if "CropBox" in root and "CropBox" not in d:
                    d["CropBox"] = d["MediaBox"]
                if "Rotate" in root and "Rotate" not in d:
                    d["Rotate"] = PdfInteger(0)
            else:
                for key in INHERITABLE:
                    value = None if key in d else self._inherited(d, key)
                    if value is None:
                        continue
                    if isinstance(value, PdfDictionary):
                        if id(value) not in shared:
                            self.copied(value)
                            shared[id(value)] = (value, self.add(value))
                        value = shared[id(value)][1]
                    else:
                        self.copied(value)
                    d[key] = value
            d["Parent"] = root_ref
            if ref is None:
                ref = self.add(d)
            else:
                self.put(ref, d)
            kids.append(ref)
        root["Type"] = PdfName("Pages")
        root["Kids"] = PdfArray(kids)
        root["Count"] = PdfInteger(len(kids))
        root.pop("Parent", None)
        self.put(root_ref, root)

    def _inherited(self, page: PdfDictionary, key: str) -> PdfObject | None:
        """What ``page`` has as ``key`` from the nodes above it, as it stands there."""
        seen: set[int] = set()
        node: PdfObject = page
        for _ in range(_MAX_INHERIT_DEPTH):
            parent = node.get("Parent") if isinstance(node, PdfDictionary) else None
            if not isinstance(parent, PdfReference) or parent.number in seen:
                return None
            seen.add(parent.number)
            node = self.reader.resolve(parent)
            if isinstance(node, PdfDictionary) and key in node:
                return node[key]
        return None

    # -- page labels ------------------------------------------------------------

    def _write_labels(self) -> None:
        entry = self.catalog.get("PageLabels")
        if not isinstance(self.reader.resolve(entry), PdfDictionary):
            return  # the pages are numbered from 1 wherever they are
        count = len(self.refs)
        ranges = label_ranges(self.reader, count)
        old: list[tuple[str | None, str, int]] = []  # each page's style, prefix and number
        for i, (first, style, prefix, start) in enumerate(ranges):
            end = ranges[i + 1][0] if i + 1 < len(ranges) else count
            old.extend((style, prefix, start + page - first) for page in range(first, end))
        labels: list[_Label] = []
        last: tuple[str | None, str, int] | None = None
        for position, (source, _) in enumerate(self.order):
            style, prefix, number = old[source] if source is not None else (None, "", 1)
            if last is None or (style, prefix) != last[:2] or style is not None and number != last[2] + 1:
                labels.append(_Label(position, style, prefix, min(number, _MAX_NUMBER) if style is not None else 1))
            last = (style, prefix, number)
        self._save(entry, self.catalog, "PageLabels", page_labels_tree(labels))

    # -- what belongs to deleted pages ------------------------------------------

    def _drop_annotations(self) -> None:
        read: dict[int, PdfObject] = {}  # the lists, by id: pages can share one

        def annotations(page: PdfDictionary) -> list[PdfObject]:
            value = self.current(page.get("Annots"))
            if not isinstance(value, PdfArray) or id(value) in read:
                return []
            read[id(value)] = value
            return list(value)

        def key(d: PdfObject, name: str) -> None:
            value = self.current(d.get(name)) if isinstance(d, PdfDictionary) else None
            if isinstance(value, PdfInteger):
                self.keys.add(value.value)

        for source, ref in self.order:
            page = self.current(ref) if ref is not None else self.reader._page_dicts()[source]  # type: ignore[index]
            for item in annotations(page):  # type: ignore[arg-type]
                if isinstance(item, PdfReference):
                    self.listed.add(item.number)
        for i in self.deleted:
            page = self.reader._page_dicts()[i]
            if self.refs[i] is not None:
                key(page, "StructParents")
            for item in annotations(page):
                if isinstance(item, PdfReference) and item.number in self.listed:
                    continue
                key(self.current(item), "StructParent")
                if isinstance(item, PdfReference):
                    self.dropped[item.number] = item
        for ref in self.dropped.values():
            self.put(ref, NULL)

    def _is_gone(self, obj: PdfObject | None) -> bool:
        return isinstance(obj, PdfReference) and obj.number in self.gone

    def _counter(self, what: str) -> Callable[[], None]:
        nodes = 0

        def count() -> None:
            nonlocal nodes
            nodes += 1
            if nodes > _MAX_NODES:
                raise PdfSyntaxError(f"the {what} has more than {_MAX_NODES} nodes: too many to delete pages")

        return count

    def _prune_fields(self) -> None:
        """Takes the fields of the deleted pages out of the form. A field that is on other pages too stays there."""
        entry = self.catalog.get("AcroForm")
        acro = self.current(entry)
        if not isinstance(acro, PdfDictionary):
            return
        count = self._counter("form")
        top = _Node(PdfDictionary({"Kids": acro.get("Fields", NULL)}), None, None)
        nodes = [top]
        stack = [top]
        seen: set[int] = set()
        while stack:
            node = stack.pop()
            kids = self.current(node.dictionary.get("Kids"))
            for item in kids if isinstance(kids, PdfArray) else ():
                count()
                ref = item if isinstance(item, PdfReference) else None
                if ref is not None and ref.number in self.dropped:
                    node.lost = True  # looked at below: it may hold other fields
                d = self.reader.resolve(item) if ref is not None and ref.number in self.dropped else self.current(item)
                if not isinstance(d, PdfDictionary) or ref is not None and ref.number in seen:
                    node.kids.append(item)
                    continue
                if ref is not None:
                    seen.add(ref.number)
                kid = _Node(d, ref, node)
                node.kids.append(kid)
                nodes.append(kid)
                stack.append(kid)
        for node in reversed(nodes):  # kids before the fields they are in
            had = len(node.kids)
            node.kids = [kid for kid in node.kids if not (isinstance(kid, _Node) and kid.gone)]
            node.lost = len(node.kids) < had
            if node is top:
                break
            d = node.dictionary
            if had:
                node.gone = not node.kids
            else:
                node.gone = node.ref is not None and node.ref.number in self.dropped or (
                    self.current(d.get("Subtype")) == _WIDGET and self._is_gone(d.get("P"))
                    and not (node.ref is not None and node.ref.number in self.listed))
            if node.gone:
                if node.ref is not None:
                    self.put(node.ref, NULL)
            elif node.lost or node.changed or node.ref is not None and node.ref.number in self.dropped:
                node.dictionary = PdfDictionary(d)
                node.dictionary["Kids"] = _written(node.kids)
                if node.ref is not None:
                    self.put(node.ref, node.dictionary)
                elif node.parent is not None:
                    node.parent.changed = True
        if not top.lost and not top.changed:
            return
        acro = PdfDictionary(acro)
        acro["Fields"] = _written(top.kids)
        order = self.current(acro.get("CO"))
        if isinstance(order, PdfArray):
            self.copied(order)
            acro["CO"] = PdfArray([item for item in order if self.current(item) is not NULL])
        self._save(entry, self.catalog, "AcroForm", acro)

    def _opens(self, value: PdfObject | None) -> int | None:
        """The index in the file of the page that a destination or an action opens."""
        value = self.reader.resolve(value)
        d = PdfDictionary({"Dest": value if value is not None else NULL})
        if isinstance(value, PdfDictionary):
            d["A"] = value
            if "D" in value and "S" not in value:  # a named destination (12.3.2.3)
                d["Dest"] = value["D"]
        return self.destinations._destination(d)[0]

    def _prune_outline(self) -> None:
        """Takes the bookmarks that open deleted pages out of the outline. One with other
        bookmarks below it stays, and opens the first one's page."""
        entry = self.catalog.get("Outlines")
        outlines = self.current(entry)
        if not isinstance(outlines, PdfDictionary):
            return
        deleted = set(self.deleted)
        top = _Node(outlines, entry if isinstance(entry, PdfReference) else None, None)
        nodes = [top]
        stack: list[tuple[_Node, int]] = [(top, 0)]
        seen: set[int] = set()
        while stack:
            node, depth = stack.pop()
            item = node.dictionary.get("First")
            while isinstance(item, PdfReference) and item.number not in seen:
                seen.add(item.number)
                d = self.current(item)
                if not isinstance(d, PdfDictionary):
                    break
                if len(nodes) > MAX_ITEMS or depth == MAX_DEPTH:
                    return  # too much to read: it stays as it is, but opens deleted pages no more
                kid = _Node(d, item, node)
                node.kids.append(kid)
                nodes.append(kid)
                stack.append((kid, depth + 1))
                item = d.get("Next")
            if item is not None and not isinstance(item, PdfReference):
                return  # not as an outline is made
        for node in reversed(nodes):  # those below before those above them
            had: list[_Node] = node.kids  # type: ignore[assignment]
            kids = [kid for kid in had if not kid.gone]
            node.lost = len(kids) < len(had)
            d = node.dictionary
            opened = False
            if node is not top:
                count = self.current(d.get("Count"))
                opened = isinstance(count, PdfInteger) and count.value > 0
                node.page, node.top = self.destinations._destination(d)
                opens_deleted = node.page in deleted
                if not kids and (opens_deleted or node.lost and "Dest" not in d and "A" not in d):
                    node.gone = True
                    self.put(node.ref, NULL)  # type: ignore[arg-type]
                    continue
                if opens_deleted:
                    d = PdfDictionary(d)
                    d.pop("A", None)
                    d.pop("Dest", None)
                    node.page, node.top = kids[0].page, kids[0].top
                    ref = self.refs[node.page] if node.page is not None else None
                    if ref is not None:
                        d["Dest"] = to_pdf(_destination(ref, node.top))
                    node.changed = True
            node.visible = 0
            for kid in kids:
                count = self.current(kid.dictionary.get("Count"))
                node.visible += 1 + (kid.visible if isinstance(count, PdfInteger) and count.value > 0 else 0)
            if node.lost or any(kid.lost for kid in kids):
                node.lost = True  # so those above count again too
                d = PdfDictionary(d)
                for key in ("First", "Last", "Count"):
                    d.pop(key, None)
                if kids:
                    d["First"], d["Last"] = kids[0].ref, kids[-1].ref
                    d["Count"] = PdfInteger(node.visible if opened or node is top else -node.visible)
                node.changed = True
            if len(kids) < len(had):
                for i, kid in enumerate(kids):
                    links = (("Prev", kids[i - 1].ref if i else None),
                             ("Next", kids[i + 1].ref if i + 1 < len(kids) else None))
                    if any(_number(kid.dictionary.get(key)) != _number(ref) for key, ref in links):
                        kid.dictionary = PdfDictionary(kid.dictionary)
                        for key, ref in links:
                            kid.dictionary.pop(key, None)
                            if ref is not None:
                                kid.dictionary[key] = ref
                        self.put(kid.ref, kid.dictionary)  # type: ignore[arg-type]
            node.kids = kids  # type: ignore[assignment]
            node.dictionary = d
            if node.changed and node is not top:
                self.put(node.ref, d)  # type: ignore[arg-type]
        if top.kids:
            if top.changed:
                self._save(entry, self.catalog, "Outlines", top.dictionary)
        elif top.lost:
            del self.catalog["Outlines"]
            if self.current(self.catalog.get("PageMode")) == PdfName("UseOutlines"):
                del self.catalog["PageMode"]

    def _pairs(self, root: PdfObject | None, key: str) -> list[tuple[PdfObject, PdfObject]]:
        return tree_pairs(self.current, root, key, self._counter("name tree" if key == "Names" else "number tree"))

    def _filter(self, holder: PdfDictionary, name: str, key: str,
                drop: Callable[[PdfObject, PdfObject], bool]) -> bool:
        """Take entries out of the name or number tree that ``holder`` has as ``name``, which
        becomes one node. Whether ``holder`` itself was changed."""
        entry = holder.get(name)
        if not isinstance(self.current(entry), PdfDictionary):
            return False
        pairs = self._pairs(entry, key)
        kept = [pair for pair in pairs if not drop(*pair)]
        if len(kept) == len(pairs):
            return False
        self._save(entry, holder, name, PdfDictionary({key: PdfArray([obj for pair in kept for obj in pair])}))
        return not isinstance(entry, PdfReference)

    def _prune_destinations(self) -> None:
        deleted = set(self.deleted)
        if self._opens(self.catalog.get("OpenAction")) in deleted:
            del self.catalog["OpenAction"]
        old = self.current(self.catalog.get("Dests"))
        if isinstance(old, PdfDictionary):
            kept = PdfDictionary({name: value for name, value in old.items() if self._opens(value) not in deleted})
            if len(kept) < len(old):
                self._save(self.catalog.get("Dests"), self.catalog, "Dests", kept)
        entry = self.catalog.get("Names")
        names = self.current(entry)
        if isinstance(names, PdfDictionary):
            names = PdfDictionary(names)
            if self._filter(names, "Dests", "Names", lambda _, value: self._opens(value) in deleted):
                self._save(entry, self.catalog, "Names", names)

    def _prune_structure(self) -> None:
        """Takes the content of the deleted pages out of the structure tree, with the elements it leaves empty."""
        entry = self.catalog.get("StructTreeRoot")
        root = self.current(entry)
        if not isinstance(root, PdfDictionary):
            return
        count = self._counter("structure tree")
        mcr, objr = PdfName("MCR"), PdfName("OBJR")
        top = _Node(root, entry if isinstance(entry, PdfReference) else None, None)
        nodes = [top]
        stack = [top]
        seen: set[int] = {entry.number} if isinstance(entry, PdfReference) else set()
        while stack:
            node = stack.pop()
            page = node.dictionary.get("Pg")
            if isinstance(page, PdfReference):
                node.page = page.number
            k = node.dictionary.get("K")
            value = self.current(k)
            for item in value if isinstance(value, PdfArray) else [k] if k is not None else []:
                count()
                obj = self.current(item)
                if isinstance(obj, PdfInteger):
                    if node.page in self.gone:
                        node.lost = True
                        continue
                elif isinstance(obj, PdfDictionary) and self.current(obj.get("Type")) in (mcr, objr):
                    page, target = obj.get("Pg"), obj.get("Obj")
                    if (page.number if isinstance(page, PdfReference) else node.page) in self.gone or (
                            isinstance(target, PdfReference) and target.number in self.dropped):
                        node.lost = True
                        continue
                elif isinstance(obj, PdfDictionary):
                    ref = item if isinstance(item, PdfReference) else None
                    if ref is None or ref.number not in seen:
                        if ref is not None:
                            seen.add(ref.number)
                        else:
                            self.copied(obj)  # an array that elements share is written with each of them
                        kid = _Node(obj, ref, node, node.page)
                        node.kids.append(kid)
                        nodes.append(kid)
                        stack.append(kid)
                        continue
                node.kids.append(item)
        removed: set[int] = set()
        for node in reversed(nodes):  # kids before the elements they are in
            kids = [kid for kid in node.kids if not (isinstance(kid, _Node) and kid.gone)]
            node.lost = node.lost or len(kids) < len(node.kids)
            if node.lost and not kids and node is not top:
                node.gone = True
                if node.ref is not None:
                    removed.add(node.ref.number)
                    self.put(node.ref, NULL)
                continue
            page_gone = self._is_gone(node.dictionary.get("Pg"))
            if not node.lost and not node.changed and not page_gone:
                continue
            d = node.dictionary = PdfDictionary(node.dictionary)
            if page_gone:
                del d["Pg"]
            d.pop("K", None)
            if kids:
                written = _written(kids)
                d["K"] = written[0] if len(written) == 1 else written
            if node.ref is not None:
                self.put(node.ref, d)
            elif node.parent is not None:
                node.parent.changed = True
        root = PdfDictionary(top.dictionary)

        def lost(value: PdfObject) -> bool:
            return isinstance(value, PdfReference) and value.number in removed

        changed = self._filter(root, "ParentTree", "Nums", lambda key, value: lost(value) or (
            isinstance(key := self.current(key), PdfInteger) and key.value in self.keys))
        changed = self._filter(root, "IDTree", "Names", lambda _, value: lost(value)) or changed
        if changed or top.changed or top.lost:
            self._save(entry, self.catalog, "StructTreeRoot", root)

    def _order_structure(self) -> None:
        """Puts the parts of the structure tree in the order of the pages they begin on."""
        root_entry = self.catalog.get("StructTreeRoot")
        parent_ref: PdfObject | None = root_entry
        parent = self.current(root_entry)
        kids: PdfObject = NULL
        for _ in range(MAX_DEPTH):  # down to where the document's parts are
            k = parent.get("K") if isinstance(parent, PdfDictionary) else None
            kids = self.current(k)
            only = kids[0] if isinstance(kids, PdfArray) and len(kids) == 1 else k
            if isinstance(kids, PdfArray) and len(kids) != 1 or not isinstance(only, PdfReference):
                break
            parent_ref, parent = only, self.current(only)
        if not isinstance(kids, PdfArray) or len(kids) < 2 or not isinstance(parent, PdfDictionary):
            return
        positions = {ref.number: i for i, (_, ref) in reversed(list(enumerate(self.order))) if ref is not None}
        budget = [_MAX_NODES]
        places: list[int] = []
        for kid in kids:
            place = self._first_page(kid, positions, budget)
            places.append(place if place is not None else places[-1] if places else -1)  # it goes with what is before it
        if places == sorted(places):
            return
        parent = PdfDictionary(parent)
        parent["K"] = PdfArray([kid for _, kid in sorted(zip(places, kids), key=lambda pair: pair[0])])
        self._save(parent_ref, self.catalog, "StructTreeRoot", parent)

    def _first_page(self, item: PdfObject, positions: dict[int, int], budget: list[int]) -> int | None:
        """The place of the first page that ``item``, a kid in the tree, has content on."""
        stack = [item]
        seen: set[int] = set()
        while stack and budget[0] > 0:
            budget[0] -= 1
            entry = stack.pop()
            if isinstance(entry, PdfReference):
                if entry.number in seen:
                    continue
                seen.add(entry.number)
            d = self.current(entry)
            if isinstance(d, PdfDictionary):
                page = d.get("Pg")
                if isinstance(page, PdfReference) and page.number in positions:
                    return positions[page.number]
                kids = self.current(d.get("K"))
                if isinstance(kids, PdfArray):
                    budget[0] -= len(kids)
                    stack.extend(reversed(kids))
                elif isinstance(kids, PdfDictionary):
                    stack.append(d["K"])
        return None


def tree_pairs(current: Callable[[PdfObject | None], PdfObject], root: PdfObject | None, key: str,
               count: Callable[[], None]) -> list[tuple[PdfObject, PdfObject]]:
    """The keys and values of a name tree (``key`` is "Names") or a number tree ("Nums"), all of them (7.9.6)."""
    out: list[tuple[PdfObject, PdfObject]] = []
    stack = [root]
    seen: set[int] = set()
    while stack:
        entry = stack.pop()
        if isinstance(entry, PdfReference):
            if entry.number in seen:
                continue
            seen.add(entry.number)
        node = current(entry)
        if not isinstance(node, PdfDictionary):
            continue
        pairs, kids = current(node.get(key)), current(node.get("Kids"))
        if isinstance(pairs, PdfArray):
            for i in range(0, len(pairs) - 1, 2):
                count()
                out.append((pairs[i], pairs[i + 1]))
        if isinstance(kids, PdfArray):
            for kid in reversed(kids):
                count()
                stack.append(kid)
    return out


def _written(kids: "list[_Node | PdfObject]") -> PdfArray:
    return PdfArray([(kid.ref or kid.dictionary) if isinstance(kid, _Node) else kid for kid in kids])


def _number(obj: PdfObject | None) -> int | None:
    return obj.number if isinstance(obj, PdfReference) else None
