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

from typing import TYPE_CHECKING, Any, Callable, Iterator

from .objects import PdfDictionary, PdfName, PdfObject, PdfReference, PdfString

if TYPE_CHECKING:
    from .document import Document, Page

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

    def __init__(self, document: "Document", element: _Element) -> None:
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
    by_mcid: dict[int, dict[int, PdfReference]] = {}  # parent tree key -> MCID -> element
    notes: list[Any] = []  # the names in the IDTree: each Note's ID and element
    by_key: dict[int, PdfReference] = {}  # an annotation's parent tree key -> element
    for element in elements:
        d = PdfDictionary({"Type": PdfName("StructElem"), "S": PdfName(element.tag),
                           "P": refs[id(element.parent)] if element.parent is not None else tree_ref})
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
            if page is pg:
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
    parent_tree = add({"Nums": nums})
    tree: dict[str, Any] = {"Type": PdfName("StructTreeRoot"), "K": refs[id(root)], "ParentTree": parent_tree,
                            "ParentTreeNextKey": annotations.next}
    if notes:
        tree["IDTree"] = {"Names": notes}
    if roles:
        tree["RoleMap"] = {name: PdfName(role) for name, role in roles.items()}
    set_(tree_ref, tree)
    return tree_ref
