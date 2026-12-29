"""Tagged PDF (ISO 32000-1 14.7 and 14.8): the structure tree, which gives a
document's content its reading order and its roles (paragraph, heading,
figure, table cell), for screen readers, reflow and text extraction.

In a tagged :class:`~pdflib.Document`, each drawing call becomes one structure
element, in the order of the calls: text a paragraph (``P``), an image a
``Figure``, a table a ``Table`` of ``TR`` rows of ``TH`` and ``TD`` cells.
Lines and rectangles are artifacts (decoration, not content), and so are
table borders and the header rows repeated on later pages.
:meth:`Page.mark` gives what it encloses another role (a heading, a figure
with alternate text); :meth:`Document.group` makes elements that hold
others (a list, a section).

Links, other annotations and form fields are in the tree too: each is held by
a ``Link``, ``Annot`` or ``Form`` element (14.7.4.3), made where the annotation
is added. A link added while a ``Link`` is open (by either method) goes in it,
together with its text.
"""

from __future__ import annotations

from bisect import bisect_right
from typing import TYPE_CHECKING, Any, Callable, Iterator, Sequence

from .errors import PdfSyntaxError
from .objects import (
    NULL, PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfString, to_pdf,
)

if TYPE_CHECKING:
    from .document import Page
    from .reader import PdfReader

_MAX_NODES = 1_000_000  # of an existing tree
_MAX_KEY = 2_000_000_000  # in its parent tree

#: The standard structure types (14.8.4), which need no role map.
STANDARD_TYPES = frozenset((
    "Document", "Part", "Art", "Sect", "Div", "BlockQuote", "Caption", "TOC", "TOCI", "Index", "NonStruct",
    "Private", "P", "H", "H1", "H2", "H3", "H4", "H5", "H6", "L", "LI", "Lbl", "LBody", "Table", "TR", "TH",
    "TD", "THead", "TBody", "TFoot", "Span", "Quote", "Note", "Reference", "BibEntry", "Code", "Link", "Annot",
    "Ruby", "RB", "RT", "RP", "Warichu", "WT", "WP", "Figure", "Formula", "Form",
))


def check_tag(tag: str, roles: dict[str, str], artifact: bool = True) -> None:
    if not isinstance(tag, str) or not (tag in STANDARD_TYPES or tag in roles or (artifact and tag == "Artifact")):
        raise ValueError(f"{tag!r} is not a standard structure type (14.8.4)"
                         + (" or Artifact" if artifact else "") + "; give a type of your own a role with add_role")


class _Element:
    """A structure element: its type, parent, and kids, which are elements,
    marked content: (page, MCID), or the places of annotations."""

    __slots__ = ("tag", "role", "parent", "kids", "alt", "attributes")

    def __init__(self, tag: str, parent: "_Element | None", alt: str | None = None,
                 attributes: dict[str, Any] | None = None, role: str | None = None) -> None:
        if alt is not None and not isinstance(alt, str):
            raise TypeError("alternate text is a string")
        self.tag = tag
        self.role = role if role is not None else tag  # the standard type it stands for
        self.parent = parent
        self.kids: list[_Element | _Place | tuple[Page, int]] = []
        self.alt = alt
        self.attributes = attributes
        if parent is not None:
            parent.kids.append(self)


class _Place:
    """An annotation's place in the structure tree: a kid of an element that
    refers to the annotation (an object reference, 14.7.4.3)."""

    __slots__ = ("page",)

    def __init__(self, page: "Page") -> None:
        self.page = page


def place(page: Any, tag: str, element: _Element | None = None) -> _Place | None:
    """The place in the structure tree of an annotation being added to
    ``page``, if its document is tagged: in ``element``, or in the ``tag``
    element open now, or in a new one. A ``Form`` or ``Annot`` holds one
    annotation; a ``Link`` may hold several, for text on several lines."""
    from .document import Page

    if not isinstance(page, Page) or not getattr(page.document, "_tagged", False):
        return None
    if element is None:
        element = page._marked or page.document._current_group()
        if element.role != tag or (tag != "Link" and any(isinstance(kid, _Place) for kid in element.kids)):
            element = _Element(tag, element)
    made = _Place(page)
    element.kids.append(made)
    return made


class AnnotationKeys:
    """The annotations in the structure tree as they are written: their keys in
    the parent tree (StructParent), after those of the pages, and references."""

    def __init__(self, first: int) -> None:
        self.next = first
        self.written: dict[int, tuple[int, PdfReference]] = {}  # id of the place -> key, annotation

    def write(self, place: _Place | None, annotation: Any, add: Callable[[Any], PdfReference]) -> PdfReference:
        """Add ``annotation``, a dictionary, with its key if it has a place."""
        if place is None:
            return add(annotation)
        annotation["StructParent"] = key = self.take()
        ref = add(annotation)
        self.written[id(place)] = (key, ref)
        return ref

    def take(self) -> int:
        self.next += 1
        return self.next - 1


class StructureGroup:
    """An open structure element made by :meth:`Document.group`: elements
    made until it is closed go inside it. Close it with :meth:`close`, or use
    it in a ``with`` statement."""

    def __init__(self, document: Tagging, element: _Element) -> None:
        self._document = document
        self._element = element
        self._open = True

    def close(self) -> None:
        if not self._open:
            return
        stack = self._document._groups
        if not stack or stack[-1] is not self._element:
            raise ValueError("close the groups opened inside this one first")
        stack.pop()
        self._open = False

    def __enter__(self) -> "StructureGroup":
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


class Tagging:
    """What a document and an editor share: whether they are tagged, and the
    structure elements made so far."""

    _tagged: bool
    _structure: _Element  # the element everything is in
    _groups: list[_Element]  # the groups open now
    _roles: dict[str, str]  # structure types of the document's own -> standard types

    def add_role(self, name: str, role: str) -> None:
        """Lets :meth:`Page.mark` and :meth:`group` take ``name``, a structure type
        of the document's own (such as ``"Chapter"``), which readers take as the
        standard type ``role`` (such as ``"Sect"``): the role map (14.7.3)."""
        if not isinstance(name, str) or not name or name in STANDARD_TYPES or name == "Artifact":
            raise ValueError("a structure type of your own needs a name that is not a standard one")
        if role not in STANDARD_TYPES:
            raise ValueError(f"{role!r} is not a standard structure type (14.8.4)")
        if self._roles.get(name, role) != role:
            raise ValueError(f"{name!r} has the role {self._roles[name]!r} already")
        self._roles[name] = role

    def group(self, tag: str, alt: str | None = None) -> StructureGroup:
        """In a tagged document, open a structure element of type ``tag`` (such
        as ``"Sect"``, ``"L"`` or ``"LI"``) that holds the elements made until
        the returned group is closed. Use it in a ``with`` statement::

            with doc.group("L"):
                with doc.group("LI"):
                    with page.mark("Lbl"):
                        page.draw_text("1.", 72, 700)
                    with page.mark("LBody"):
                        page.draw_text("First", 90, 700)
        """
        if not self._tagged:
            raise ValueError("the document is not tagged; set tagged first")
        check_tag(tag, self._roles, artifact=False)
        element = _Element(tag, self._current_group(), alt, role=self._roles.get(tag))
        self._groups.append(element)
        return StructureGroup(self, element)

    def _current_group(self) -> _Element:
        return self._groups[-1] if self._groups else self._structure


def check_open(tagging: Tagging, pages: Sequence["Page"]) -> None:
    """Raise ValueError if a group or marked content is still open."""
    if tagging._groups:
        raise ValueError("a structure group is still open; close it first")
    if any(page._marking for page in pages):
        raise ValueError("marked content is still open on a page; close it first")


class MarkedContent:
    """Content being marked by :meth:`Page.mark`: what is drawn on the page
    until it is closed belongs to one structure element (or is an artifact).
    Close it with :meth:`close`, or use it in a ``with`` statement."""

    def __init__(self, page: "Page") -> None:
        self._page = page
        self._open = True

    def close(self) -> None:
        if self._open:
            self._open = False
            end(self._page, True)

    def __enter__(self) -> "MarkedContent":
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def begin(page: Any, tag: str, alt: str | None = None, attributes: dict[str, Any] | None = None,
          parent: _Element | None = None) -> _Element | None | bool:
    """Open marked content for a new element of ``tag`` (or an artifact) on
    ``page``, if its document is tagged and nothing is being marked already.
    Returns False if nothing was opened, else the element (None for an
    artifact); the caller ends it with :func:`end`."""
    from .document import Page

    if not isinstance(page, Page) or not getattr(page.document, "_tagged", False) or page._marking:
        return False
    page._marking = True
    if tag == "Artifact":
        page.content.begin_marked_content("Artifact")
        return None
    element = _Element(tag, parent if parent is not None else page.document._current_group(), alt, attributes,
                       page.document._roles.get(tag))
    mcid = page._next_mcid
    page._next_mcid += 1
    element.kids.append((page, mcid))
    page._marked = element
    page.content.begin_marked_content(tag, mcid)
    return element


def begin_part(page: Any, element: _Element) -> bool:
    """Open marked content on ``page`` that is one more part of ``element``,
    made earlier (a paragraph that goes on over lines and pages), if drawing
    on the page is tagged. Returns whether it opened; end it with :func:`end`."""
    if not tagging(page):
        return False
    page._marking = True
    mcid = page._next_mcid
    page._next_mcid += 1
    element.kids.append((page, mcid))
    page._marked = element
    page.content.begin_marked_content(element.tag, mcid)
    return True


def end(page: Any, opened: _Element | None | bool) -> None:
    if opened is not False:
        page._marking = False
        page._marked = None
        page.content.end_marked_content()


class _Marked:
    """``with marked(page, tag):`` — :func:`begin` and :func:`end`."""

    def __init__(self, page: Any, tag: str, alt: str | None = None, attributes: dict[str, Any] | None = None,
                 parent: _Element | None = None) -> None:
        self._args = (page, tag, alt, attributes, parent)
        self.element: _Element | None | bool = False

    def __enter__(self) -> "_Marked":
        self.element = begin(*self._args)
        return self

    def __exit__(self, *exc: object) -> None:
        end(self._args[0], self.element)


marked = _Marked


def tagging(page: Any) -> bool:
    """Whether drawing on ``page`` now makes structure elements."""
    from .document import Page

    return isinstance(page, Page) and getattr(page.document, "_tagged", False) and not page._marking


def preorder(element: _Element) -> Iterator[_Element]:
    """``element`` and all in it, each before its kids; without recursion, as groups may nest deeply."""
    stack = [element]
    while stack:
        element = stack.pop()
        yield element
        stack.extend(kid for kid in reversed(element.kids) if isinstance(kid, _Element))


def _write_elements(elements: Sequence[_Element], refs: dict[int, PdfReference],
                    set_: Callable[[PdfReference, PdfObject], None], page_refs: dict[int, PdfReference],
                    parent_keys: dict[int, int], annotations: AnnotationKeys, note_ids: bool = False,
                    streams: dict[int, PdfReference] | None = None) -> tuple[list[Any], list[Any]]:
    """Write ``elements``, whose references (and those of the elements they
    are in) are in ``refs`` by id; return their entries in the parent tree,
    and in the ID tree. ``streams`` are the forms that content drawn on a page
    being edited is in, by id of the page."""
    by_mcid: dict[int, dict[int, PdfReference]] = {}  # parent tree key -> MCID -> element
    notes: list[Any] = []  # the names in the IDTree: each Note's ID and element
    by_key: dict[int, PdfReference] = {}  # an annotation's parent tree key -> element
    for element in elements:
        d = PdfDictionary({"Type": PdfName("StructElem"), "S": PdfName(element.tag),
                           "P": refs[id(element.parent)]})
        pg = next((kid[0] for kid in element.kids if isinstance(kid, tuple)), None)
        if note_ids and element.role == "Note":
            d["ID"] = PdfString(b"note-%08d" % (len(notes) // 2 + 1))  # in the order of the names, as the tree must be
            notes += [d["ID"], refs[id(element)]]
        if pg is not None:
            d["Pg"] = page_refs[id(pg)]
        kids: list[Any] = []
        for kid in element.kids:
            if isinstance(kid, _Element):
                kids.append(refs[id(kid)])
                continue
            if isinstance(kid, _Place):
                key, annotation = annotations.written[id(kid)]
                by_key[key] = refs[id(element)]
                kids.append({"Type": PdfName("OBJR"), "Pg": page_refs[id(kid.page)], "Obj": annotation})
                continue
            page, mcid = kid
            by_mcid.setdefault(parent_keys[id(page)], {})[mcid] = refs[id(element)]
            if streams is not None and id(page) in streams:
                kids.append({"Type": PdfName("MCR"), "Pg": page_refs[id(page)], "Stm": streams[id(page)], "MCID": mcid})
            elif page is pg:
                kids.append(mcid)
            else:
                kids.append({"Type": PdfName("MCR"), "Pg": page_refs[id(page)], "MCID": mcid})
        if kids:
            d["K"] = kids[0] if len(kids) == 1 else kids
        if element.alt is not None:
            d["Alt"] = PdfString.text(element.alt)
        if element.attributes:
            d["A"] = PdfDictionary({k: PdfName(v) if isinstance(v, str) else v
                                    for k, v in element.attributes.items()})
        set_(refs[id(element)], d)
    nums: list[Any] = []
    for key in sorted(by_mcid):
        mcids = by_mcid[key]
        nums += [key, [mcids[m] for m in range(len(mcids))]]
    for key in sorted(by_key):  # after the pages' keys
        nums += [key, by_key[key]]
    return nums, notes


def write_structure(root: _Element, reserve: Callable[[], PdfReference], set_: Callable[[PdfReference, PdfObject], None],
                    add: Callable[[PdfObject], PdfReference], page_refs: dict[int, PdfReference],
                    parent_keys: dict[int, int], annotations: AnnotationKeys, note_ids: bool = False,
                    roles: dict[str, str] | None = None) -> PdfReference:
    """Write the structure tree root, the elements (in pre-order) and the
    parent tree; return the root's reference. ``note_ids`` gives each Note an ID, as PDF/UA asks;
    ``roles`` is the role map (14.7.3)."""
    tree_ref = reserve()
    elements = list(preorder(root))
    refs = {id(e): reserve() for e in elements}
    refs[id(None)] = tree_ref
    nums, notes = _write_elements(elements, refs, set_, page_refs, parent_keys, annotations, note_ids)
    parent_tree = add({"Nums": nums})
    tree: dict[str, Any] = {"Type": PdfName("StructTreeRoot"), "K": refs[id(root)], "ParentTree": parent_tree,
                            "ParentTreeNextKey": annotations.next}
    if notes:
        tree["IDTree"] = {"Names": notes}
    if roles:
        tree["RoleMap"] = {name: PdfName(role) for name, role in roles.items()}
    set_(tree_ref, tree)
    return tree_ref


class TreeEdit:
    """The structure tree a document has, while elements are added to it: in the document's one ``Document``
    element, if that is how it is made, or else at the top of the tree."""

    def __init__(self, reader: "PdfReader", roles: dict[str, str], reserve: Callable[[], PdfReference],
                 set_: Callable[[PdfReference, PdfObject], None], add: Callable[[PdfObject], PdfReference],
                 current: Callable[[PdfObject | None], PdfObject], replace: Callable[[PdfReference, PdfObject], None]) -> None:
        self._set = set_
        self._add = add
        self._current = current
        self._replace = replace
        catalog_ref = reader.trailer["Root"]
        self._entry = current(catalog_ref).get("StructTreeRoot")  # type: ignore[union-attr]
        self.tree = PdfDictionary(current(self._entry))  # type: ignore[arg-type]
        if isinstance(self._entry, PdfReference):
            self._tree_ref = self._entry
        else:  # a root that is no object of its own becomes one
            self._tree_ref = reserve()
            catalog = PdfDictionary(current(catalog_ref))  # type: ignore[arg-type]
            catalog["StructTreeRoot"] = self._tree_ref
            replace(catalog_ref, catalog)  # type: ignore[arg-type]
        self._kids = self._items(self.tree.get("K"))
        self.parent, self.parent_ref = self.tree, self._tree_ref  # what the elements are added to
        if len(self._kids) == 1 and isinstance(self._kids[0], PdfReference):
            top = current(self._kids[0])
            name = current(top.get("S")) if isinstance(top, PdfDictionary) else None
            if isinstance(name, PdfName) and (name.value == "Document" or roles.get(name.value) == "Document"):
                self.parent, self.parent_ref = PdfDictionary(top), self._kids[0]  # type: ignore[arg-type]
                self._kids = self._items(self.parent.get("K"))

    def _items(self, k: PdfObject | None) -> list[PdfObject]:
        value = self._current(k)
        return list(value) if isinstance(value, PdfArray) else [] if k is None or value is NULL else [k]

    def _first_page(self, item: PdfObject, pages: dict[int, int], budget: list[int]) -> int | None:
        """The index of the first page that ``item``, a kid in the tree, has content on."""
        stack = [item]
        seen: set[int] = set()
        while stack and budget[0] > 0:
            budget[0] -= 1
            entry = stack.pop()
            if isinstance(entry, PdfReference):
                if entry.number in seen:
                    continue
                seen.add(entry.number)
            d = self._current(entry)
            if isinstance(d, PdfDictionary):
                pg = d.get("Pg")
                if isinstance(pg, PdfReference) and pg.number in pages:
                    return pages[pg.number]
                kids = self._current(d.get("K"))
                if isinstance(kids, PdfArray):
                    budget[0] -= len(kids)
                    stack.extend(reversed(kids))
                elif isinstance(kids, PdfDictionary):
                    stack.append(d["K"])
        return None

    def place(self, elements: Sequence[tuple[int | None, PdfReference]], numbers: dict[int, int]) -> None:
        """Add elements, each after what was there of its page: the index of the page that it begins on, if it is
        on one, and the element. ``numbers`` are the indexes of all pages by object number."""
        if not elements:
            return
        kids = self._kids
        budget = [_MAX_NODES]
        firsts = [self._first_page(kid, numbers, budget) for kid in kids]
        # The place after the last kid that begins on each page or before it; new elements keep their order.
        starts = sorted((page, i) for i, page in enumerate(firsts) if page is not None)
        last: list[int] = []
        for _, i in starts:
            last.append(max(i, last[-1]) if last else i)
        placed: dict[int, list[PdfObject]] = {}
        for page, element in elements:
            at = len(kids)
            if page is not None and starts:
                before = bisect_right(starts, (page, len(kids)))
                at = last[before - 1] + 1 if before else starts[0][1]
            placed.setdefault(at, []).append(element)
        self.parent["K"] = PdfArray([new for i in range(len(kids) + 1)
                                     for new in (*placed.get(i, ()), *kids[i:i + 1])])

    def add_entries(self, key: str, entries: "dict[str, Any]") -> None:
        """Add to a dictionary of the tree, such as the role map."""
        if entries:
            old = self._current(self.tree.get(key))
            new = PdfDictionary(old) if isinstance(old, PdfDictionary) else PdfDictionary()
            for name, value in entries.items():
                new[name] = value
            self.tree[key] = new

    def add_parents(self, nums: Sequence[object], next_key: int) -> None:
        """Add to the parent tree: keys that are above those it has, each with its value."""
        if not nums:
            return
        old_ref = self.tree.get("ParentTree")
        old = self._current(old_ref)
        parents = PdfDictionary(old) if isinstance(old, PdfDictionary) else PdfDictionary()
        if isinstance(self._current(parents.get("Kids")), PdfArray):
            parents["Kids"] = PdfArray([*self._items(parents["Kids"]), self._add(to_pdf({"Limits": [nums[0], nums[-2]],
                                                                                         "Nums": nums}))])
        else:
            parents["Nums"] = to_pdf([*self._items(parents.get("Nums")), *nums])
        if isinstance(old_ref, PdfReference) and isinstance(old, PdfDictionary):
            self._replace(old_ref, parents)
        else:
            self.tree["ParentTree"] = parents
        self.tree["ParentTreeNextKey"] = PdfInteger(next_key)

    def write(self) -> None:
        if self.parent is not self.tree:
            self._replace(self.parent_ref, self.parent)
        if self._tree_ref is self._entry:
            self._replace(self._tree_ref, self.tree)
        else:
            self._set(self._tree_ref, self.tree)


class StructureEdit:
    """Adds the elements an :class:`~pdflib.Editor` makes to the structure tree a document has."""

    def __init__(self, tagging: Tagging, file_roles: dict[str, str], first_key: int) -> None:
        self.tagging = tagging
        self.file_roles = file_roles
        #: The key in the parent tree of each page's drawing over or under it, by id.
        self.parent_keys: dict[int, int] = {}
        #: The forms of that drawing, by id of the page.
        self.streams: dict[int, PdfReference] = {}
        self.keys = AnnotationKeys(first_key)

    def key(self, page: "Page") -> int:
        """A key in the parent tree for the marked content drawn on ``page``."""
        self.parent_keys[id(page)] = key = self.keys.take()
        return key

    def write(self, tree: TreeEdit, reserve: Callable[[], PdfReference], set_: Callable[[PdfReference, PdfObject], None],
              page_refs: dict[int, PdfReference], indexes: dict[int, int]) -> tuple[
                  list[tuple[int | None, PdfReference]], list[Any]]:
        """Write the new elements. Returns those at the top, as :meth:`TreeEdit.place` takes them, and what they
        add to the parent tree. ``page_refs`` and ``indexes`` are the edited pages' references and indexes by id."""
        root = self.tagging._structure
        elements = list(preorder(root))[1:]
        refs = {id(e): reserve() for e in elements}
        refs[id(root)] = tree.parent_ref
        nums, _ = _write_elements(elements, refs, set_, page_refs, self.parent_keys, self.keys, streams=self.streams)
        top: list[tuple[int | None, PdfReference]] = []
        for element in root.kids:
            assert isinstance(element, _Element)
            page = next((indexes[id(kid[0] if isinstance(kid, tuple) else kid.page)] for e in preorder(element)
                         for kid in e.kids if not isinstance(kid, _Element)), None)
            top.append((page, refs[id(element)]))
        tree.add_entries("RoleMap", self.new_roles())
        return top, nums

    def new_roles(self) -> dict[str, PdfName]:
        return {name: PdfName(role) for name, role in self.tagging._roles.items() if name not in self.file_roles}


def next_key(reader: "PdfReader") -> int:
    """The first key the parent tree of a document does not use (14.7.4.4)."""
    r = reader.resolve
    root = r(reader.catalog.get("StructTreeRoot"))
    assert isinstance(root, PdfDictionary)
    given = r(root.get("ParentTreeNextKey"))
    highest = given.value - 1 if isinstance(given, PdfInteger) and 0 < given.value <= _MAX_KEY else -1
    stack: list[PdfObject | None] = [root.get("ParentTree")]
    seen: set[int] = set()
    nodes = 0
    while stack:
        entry = stack.pop()
        if isinstance(entry, PdfReference):
            if entry.number in seen:
                continue
            seen.add(entry.number)
        node = r(entry)
        if not isinstance(node, PdfDictionary):
            continue
        kids, nums = r(node.get("Kids")), r(node.get("Nums"))
        nodes += 1
        if isinstance(kids, PdfArray):
            nodes += len(kids)
            stack.extend(kids)
        if isinstance(nums, PdfArray):
            nodes += len(nums)
            for i in range(0, len(nums), 2):
                key = r(nums[i])
                if isinstance(key, PdfInteger):
                    highest = max(highest, key.value)
        if nodes > _MAX_NODES:
            raise PdfSyntaxError(f"the parent tree has more than {_MAX_NODES} entries")
    if highest >= _MAX_KEY:
        raise PdfSyntaxError("the parent tree leaves no room for new keys")
    return highest + 1


def file_roles(reader: "PdfReader") -> dict[str, str]:
    """The document's role map: its own structure types, with the standard types they stand for."""
    root = reader.resolve(reader.catalog.get("StructTreeRoot"))
    role_map = reader.resolve(root.get("RoleMap")) if isinstance(root, PdfDictionary) else None
    out: dict[str, str] = {}
    if isinstance(role_map, PdfDictionary):
        for name in role_map:
            found = resolve_role(reader, role_map, name)
            if name not in STANDARD_TYPES and found in STANDARD_TYPES:
                out[name] = found
    return out


def resolve_role(reader: "PdfReader", role_map: PdfDictionary, name: str) -> str:
    """The standard type ``name`` stands for (14.7.3), or the last name its chain leads to; itself if that
    is a loop. A file can use the name of a standard type for something else, so that is looked up as well."""
    found, seen = name, {name}
    while len(seen) <= 32:
        mapped = reader.resolve(role_map.get(found))
        if not isinstance(mapped, PdfName) or mapped.value == found:
            break
        if mapped.value in seen:
            return name
        found = mapped.value
        seen.add(found)
    return found
