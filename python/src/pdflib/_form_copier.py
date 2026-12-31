"""Form fields that go into a new document with the pages they are on.

Internal: used by :class:`pdflib.Assembler` and :class:`pdflib.Editor`. A field (ISO 32000-1:2008, 12.7.3)
is copied if one of its widgets is on a copied page, with the fields above it
and with only those of its widgets. Fields at the top of two documents may have
the same name; the later one gets a new name, or the two would be one field
(12.7.3.2). Their fonts come along, and what they took from the form dictionary
itself (12.7.2) is written in them.

A signature that is already made covers the document it was made in, so its
field is not copied: the page shows its picture only, as a stamp (12.5.6.12).
"""

from __future__ import annotations

import re
from collections.abc import Container, Iterable
from typing import TYPE_CHECKING

from .errors import PdfError
from .objects import (NULL, PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfStream,
                      PdfString)
from .parser import Parser

if TYPE_CHECKING:
    from ._copier import PageCopier
    from .reader import PdfReader
    from .writer import PdfWriter

_MAX_DEPTH = 64
_MAX_NODES = 100_000
_MAX_KIDS = 5 * _MAX_NODES  # counting an array of kids for every field that names it
# In bytes. Longer names are not compared and longer default appearances not copied from the form: many
# fields may share one.
_MAX_TEXT = 1000
_NOT_FIELDS = (PdfName("Page"), PdfName("Pages"), PdfName("Catalog"))
_SIGNATURE = PdfName("Sig")
_BUTTON = PdfName("Btn")
_WHITESPACE = re.compile(rb"[\x00\t\n\x0c\r ]+")  # white-space characters (7.2.2)
_FIELD_KEYS = frozenset(("FT", "T", "TU", "TM", "Ff", "V", "DV", "Lock", "SV"))  # not of a widget itself
_WIDGET_KEYS = frozenset(("MK", "H", "DA", "Q", "DR", "A", "AA"))  # not of other annotations that are only seen
_STAMP = PdfName("Stamp")


class _Node:
    """A field, or a widget of one."""

    __slots__ = ("dictionary", "number", "parent", "place", "kids", "type", "filled", "signed")

    def __init__(self, dictionary: PdfDictionary, number: int | None, parent: int | None, place: int, kids: int,
                 type: PdfObject | None, filled: bool) -> None:
        self.dictionary = dictionary
        self.number = number  # of its object
        self.parent = parent  # its index
        self.place = place  # in the parent's kids
        self.kids = kids  # how many entries that array has
        self.type = type  # FT, its own or inherited
        self.filled = filled  # it has a value, its own or inherited
        self.signed = filled and type == _SIGNATURE


class FormTree:
    """The form of a document, read once however many documents its pages go to."""

    def __init__(self, reader: "PdfReader") -> None:
        self.reader = reader
        self.nodes: list[_Node] = []  # each before its kids, in the order of the form
        self.index: dict[int, int] = {}  # in nodes, by object number
        acro = reader.resolve(reader.catalog.get("AcroForm"))
        form = acro if isinstance(acro, PdfDictionary) else PdfDictionary()
        resources = reader.resolve(form.get("DR"))
        fonts = reader.resolve(resources.get("Font")) if isinstance(resources, PdfDictionary) else None
        self.fonts = fonts if isinstance(fonts, PdfDictionary) else PdfDictionary()
        self.appearance = reader.resolve(form.get("DA"))
        self.align = reader.resolve(form.get("Q"))
        self.need_appearances = reader.resolve(form.get("NeedAppearances")) == PdfBoolean(True)
        self._names: dict[int, tuple[PdfObject, str | None]] = {}  # fonts by default appearance, by id
        self._read(form)
        self.calculated: dict[int, int] = {}  # places in the calculation order, by index in nodes
        order = reader.resolve(form.get("CO"))
        if self.nodes and isinstance(order, PdfArray):
            for place, item in enumerate(order):
                if isinstance(item, PdfReference) and item.number in self.index:
                    self.calculated.setdefault(self.index[item.number], place)

    def _read(self, form: PdfDictionary) -> None:
        resolve = self.reader.resolve
        fields = resolve(form.get("Fields"))
        if not isinstance(fields, PdfArray):
            return
        kids_read = len(fields)
        stack: list[tuple[PdfObject, int | None, int, int]] = [
            (item, None, place, 0) for place, item in reversed(list(enumerate(fields)))]
        while stack and len(self.nodes) < _MAX_NODES:
            item, parent, place, depth = stack.pop()
            number = item.number if isinstance(item, PdfReference) else None
            d = resolve(item)
            if number in self.index or not isinstance(d, PdfDictionary) or d.get("Type") in _NOT_FIELDS:
                continue
            above = self.nodes[parent] if parent is not None else None
            type = resolve(d["FT"]) if "FT" in d else above.type if above is not None else None
            filled = resolve(d["V"]) is not NULL if "V" in d else above is not None and above.filled
            kids = resolve(d.get("Kids"))
            count = len(kids) if isinstance(kids, PdfArray) else 0
            kids_read += count
            if kids_read > _MAX_KIDS:
                break
            if number is not None:
                self.index[number] = len(self.nodes)
            if isinstance(kids, PdfArray) and depth + 1 < _MAX_DEPTH:
                stack.extend((kid, len(self.nodes), i, depth + 1) for i, kid in reversed(list(enumerate(kids))))
            self.nodes.append(_Node(d, number, parent, place, count, type, filled))

    def font_name(self, appearance: PdfObject | None) -> str | None:
        """The resource name of the font in a default appearance string (12.7.3.3)."""
        if not isinstance(appearance, PdfString) or len(appearance.value) > _MAX_TEXT:
            return None
        found = self._names.get(id(appearance))
        if found is None:
            tokens = _tokens(appearance)
            at = _font_at(tokens)
            found = self._names[id(appearance)] = (appearance, _name(tokens[at]) if at is not None else None)
        return found[1]


def _tokens(appearance: PdfString) -> list[bytes]:
    return [token for token in _WHITESPACE.split(appearance.value) if token]


def _font_at(tokens: list[bytes]) -> int | None:
    """Where the name of the font is: ``/Name size Tf``, the last if there are more."""
    for i in range(len(tokens) - 1, 1, -1):
        if tokens[i] == b"Tf" and tokens[i - 2].startswith(b"/"):
            return i - 2
    return None


def _name(token: bytes) -> str | None:
    try:
        name = Parser(token).parse_object()
    except PdfError:
        return None
    return name.value if isinstance(name, PdfName) else None


class FormCopier:
    """The fields of one document that go into the result with their pages."""

    def __init__(self, form: "MergedForm", copier: "PageCopier", pages: Iterable[tuple[PdfDictionary, bool]]) -> None:
        self.copier = copier
        self.tree = tree = copier.reader._form_tree()
        self.kept: set[int] = set()
        self.shown: set[int] = set()  # widgets on pages that are copied without their fields
        read: dict[tuple[int, bool], PdfArray] = {}  # by id: pages can share the array
        for page, with_fields in pages:
            annots = copier.reader.resolve(page.get("Annots")) if tree.nodes else NULL
            if not isinstance(annots, PdfArray) or (id(annots), with_fields) in read:
                continue
            read[id(annots), with_fields] = annots
            for item in annots:
                i = tree.index.get(item.number) if isinstance(item, PdfReference) else None
                if i is not None and not with_fields:
                    self.shown.add(i)
                    continue
                while i is not None and i not in self.kept and not tree.nodes[i].signed:
                    self.kept.add(i)
                    i = tree.nodes[i].parent
        self.top: list[int] = []
        self.kids: dict[int, list[int]] = {}
        for i in sorted(self.kept):
            parent = tree.nodes[i].parent
            (self.top if parent is None else self.kids.setdefault(parent, [])).append(i)
        self.above: dict[int, PdfReference] = {}  # the fields that have kids, written when the pages are
        for i in sorted(self.kids):
            self.above[i] = copier.register_object(tree.nodes[i].number)
        self.changes: dict[int, dict[str, PdfObject]] = {}  # what is different in the copies
        self._rename(form)
        self._use_fonts(form)
        for i, kids in self.kids.items():
            if tree.nodes[i].type == _BUTTON and tree.nodes[i].kids != len(kids):
                self._keep_options(i, kids)

    def _change(self, i: int, key: str, value: PdfObject) -> None:
        self.changes.setdefault(i, {})[key] = value

    def _rename(self, form: "MergedForm") -> None:
        """New names for the fields at the top that are called as one of another document."""
        resolve = self.copier.reader.resolve
        names: dict[int, str] = {}
        for i in self.top:
            name = resolve(self.tree.nodes[i].dictionary.get("T"))
            if isinstance(name, PdfString) and len(name.value) <= _MAX_TEXT:
                names[i] = name.to_text()
        own = set(names.values())
        renamed: dict[str, PdfString] = {}
        new: set[str] = set()
        for i, text in names.items():
            if text in form.names:
                if text not in renamed:
                    name = _free(text, form.last_names, form.names, own)
                    renamed[text] = PdfString.text(name)
                    new.add(name)
                self._change(i, "T", renamed[text])
        form.names |= own | new

    def _use_fonts(self, form: "MergedForm") -> None:
        """The fonts of the kept fields, and what fields at the top took from the form dictionary."""
        tree = self.tree
        resolve = self.copier.reader.resolve
        names: dict[str, str] = {}  # in the result, by the name here
        appearances: dict[int, PdfString] = {}  # changed ones, by the id of the old one
        for i in sorted(self.kept):
            node = tree.nodes[i]
            appearance = resolve(node.dictionary.get("DA"))
            if node.parent is None:
                if appearance is NULL and isinstance(tree.appearance, PdfString) and len(tree.appearance.value) <= _MAX_TEXT:
                    appearance = tree.appearance
                    self._change(i, "DA", appearance)
                if "Q" not in node.dictionary and (isinstance(tree.align, PdfInteger) or form.aligned):
                    self._change(i, "Q", tree.align if isinstance(tree.align, PdfInteger) else PdfInteger(0))
            name = tree.font_name(appearance)
            if name is None or name not in tree.fonts:
                continue
            if name not in names:
                names[name] = form.font(name, self)
            if names[name] != name:
                assert isinstance(appearance, PdfString)
                if id(appearance) not in appearances:
                    tokens = _tokens(appearance)
                    tokens[_font_at(tokens)] = PdfName(names[name]).to_bytes()  # type: ignore[index]
                    appearances[id(appearance)] = PdfString(b" ".join(tokens))
                self._change(i, "DA", appearances[id(appearance)])

    def _keep_options(self, i: int, kids: list[int]) -> None:
        """The options of a button that loses widgets. They are in the order of its widgets, and the
        widgets' states may be called by their place in it (12.7.4.2.3, 12.7.4.2.4): 0, 1 and so on."""
        resolve = self.copier.reader.resolve
        node = self.tree.nodes[i]
        widgets = [self.tree.nodes[kid] for kid in kids]
        options = resolve(node.dictionary.get("Opt"))
        if not isinstance(options, PdfArray) or len(options) != node.kids:
            return
        # Buttons may share the array. A long option is not copied for each: they keep the whole array.
        own = [options[widget.place] for widget in widgets]
        if not all(isinstance(o, PdfReference) or (isinstance(o, PdfString) and len(o.value) <= _MAX_TEXT) for o in own):
            return
        self._change(i, "Opt", PdfArray(own))
        names = {str(widget.place): str(place) for place, widget in enumerate(widgets)}
        looks = [self._look(widget, names) for widget in widgets]
        if not all(looks):
            return  # the states are called otherwise
        for kid, widget, look in zip(kids, widgets, looks):
            self._change(kid, "AP", look)  # type: ignore[arg-type]
            state = resolve(widget.dictionary.get("AS"))
            if isinstance(state, PdfName) and state.value in names:
                self._change(kid, "AS", PdfName(names[state.value]))
        for key in ("V", "DV"):
            value = resolve(node.dictionary.get(key))
            if isinstance(value, PdfName):
                self._change(i, key, PdfName(names.get(value.value, "Off")))  # the chosen one may be left out

    def _look(self, widget: _Node, names: dict[str, str]) -> PdfDictionary | None:
        """The widget's appearances with the new names of its states, or None if it has no state called
        by its place, or more than a button needs: many widgets may share them."""
        resolve = self.copier.reader.resolve
        look = resolve(widget.dictionary.get("AP"))
        if not isinstance(look, PdfDictionary) or len(look) > 3:
            return None
        out = PdfDictionary()
        for key, value in look.items():
            states = resolve(value)
            if key not in ("N", "R", "D"):
                return None
            if isinstance(value, PdfReference) and not isinstance(states, PdfDictionary):
                out[key] = value  # a stream
                continue
            if not isinstance(states, PdfDictionary) or len(states) > 2 or not all(isinstance(form, PdfReference) and len(name) <= _MAX_TEXT
                                          for name, form in states.items()):
                return None
            out[key] = PdfDictionary({names.get(name, name): form for name, form in states.items()})
        normal = resolve(look.get("N"))
        return out if isinstance(normal, PdfDictionary) and str(widget.place) in normal else None

    def left_out(self, number: int) -> bool:
        """Whether the object is a field, or a widget, that is not copied."""
        i = self.tree.index.get(number)
        return i is not None and i not in self.kept and i not in self.shown and not self.tree.nodes[i].signed

    def copy(self, number: int) -> PdfObject | None:
        """The copy of a widget on a copied page, or None if the object is none."""
        i = self.tree.index.get(number)
        return self._copy(i) if i is not None else None

    def _copy(self, i: int) -> PdfObject:
        node = self.tree.nodes[i]
        d = PdfDictionary()
        picture = node.signed and self._has_picture(node.dictionary)
        for key, value in node.dictionary.items():
            if key not in ("Kids", "Parent") and not (node.signed and key in _FIELD_KEYS) \
                    and not (picture and key in _WIDGET_KEYS):
                d[key] = value
        if picture:  # it has no field any more, and some viewers do not draw a widget without one
            d["Subtype"] = _STAMP
        for key, value in self.changes.get(i, {}).items():
            d[key] = value
        copy = self.copier._copy_direct(d)
        assert isinstance(copy, PdfDictionary)
        if i in self.kept:
            if node.parent is not None:
                copy["Parent"] = self.above[node.parent]
            if i in self.kids:
                copy["Kids"] = self.references(self.kids[i])
        return copy

    def _has_picture(self, widget: PdfDictionary) -> bool:
        """Whether the widget of a signature shows something: a stamp without an appearance is drawn as a viewer likes."""
        resolve = self.copier.reader.resolve
        look = resolve(widget.get("AP"))
        return isinstance(look, PdfDictionary) and isinstance(resolve(look.get("N")), PdfStream)

    def references(self, nodes: Iterable[int]) -> list[PdfReference]:
        found = (self.above.get(i) or self.copier.copy_of(self.tree.nodes[i].number) for i in nodes)
        return [ref for ref in found if ref is not None]


class MergedForm:
    """The form of the result, made of those of the documents that its pages are from."""

    def __init__(self, writer: "PdfWriter") -> None:
        self.writer = writer
        self.sources: list[FormCopier] = []
        self.names: set[str] = set()  # of the fields at the top
        self.last_names: dict[str, int] = {}  # the number last given to a name
        self._last_fonts: dict[str, int] = {}
        # Each one's document, with the fonts of its form, and its name there.
        self._fonts: dict[str, tuple[FormTree, str]] = {}
        self.new_fonts: dict[str, tuple[FormCopier, str]] = {}  # those of them that are copied
        self.aligned = False  # the form has an alignment for all fields that have none

    def join(self, tree: "FormTree", names: Iterable[str]) -> None:
        """Say that the fields join those of a document, and new ones with these ``names``."""
        self.names.update(names)
        for node in tree.nodes:
            name = tree.reader.resolve(node.dictionary.get("T")) if node.parent is None else None
            if isinstance(name, PdfString) and len(name.value) <= _MAX_TEXT:
                self.names.add(name.to_text())
        self._fonts.update((name, (tree, name)) for name in tree.fonts)
        self.aligned = isinstance(tree.align, PdfInteger)

    def add(self, copier: "PageCopier", pages: Iterable[tuple[PdfDictionary, bool]]) -> FormCopier:
        """The fields on ``pages``, before these are copied: each page with whether its fields are kept."""
        self.sources.append(FormCopier(self, copier, pages))
        return self.sources[-1]

    def font(self, name: str, source: FormCopier) -> str:
        """The name in the result for a font of a document. Documents share a standard font."""
        other = self._fonts.get(name)
        if other is not None:
            look = _font_look(source.tree.reader, source.tree.fonts[name])
            if other[0] is source.tree and other[1] == name or look is not None and look == _font_look(
                    other[0].reader, other[0].fonts[other[1]]):
                return name
            new = _free(name, self._last_fonts, self._fonts, source.tree.fonts)
        else:
            new = name
        self._fonts[new] = (source.tree, name)
        self.new_fonts[new] = (source, name)
        return new

    def write(self) -> PdfReference | None:
        """Write the fields when the pages are copied. Returns the form dictionary, or None if there are no fields."""
        form = self.write_fields()
        return self.writer.add(form) if form is not None else None

    def write_fields(self) -> PdfDictionary | None:
        """As :meth:`write`, for a form dictionary that the caller writes."""
        fields: list[PdfReference] = []
        order: list[PdfReference] = []
        signatures = need_appearances = False
        for source in self.sources:
            if not source.kept:
                continue
            for i, ref in source.above.items():
                self.writer.set(ref, source._copy(i))
            fields += source.references(source.top)
            calculated = source.tree.calculated
            if calculated:
                order += source.references(sorted((i for i in source.kept if i in calculated), key=calculated.__getitem__))
            nodes = source.tree.nodes
            signatures = signatures or any(nodes[i].type == _SIGNATURE for i in source.kept)
            need_appearances = need_appearances or source.tree.need_appearances
        if not fields:
            return None
        form = PdfDictionary({"Fields": fields})
        if self.new_fonts:
            form["DR"] = {"Font": {name: source.copier._copy_direct(source.tree.fonts[own])
                                   for name, (source, own) in self.new_fonts.items()}}
        for source in self.sources:
            source.copier._drain()
        if order:
            form["CO"] = order
        if need_appearances:
            form["NeedAppearances"] = True
        if signatures:
            form["SigFlags"] = 1  # SignaturesExist (Table 219)
        return form


def _free(name: str, last: dict[str, int], taken: Container[str], own: Container[str]) -> str:
    """``name`` with the first number, from 2, that neither the result nor the document has."""
    number = last.get(name, 1) + 1
    while f"{name}_{number}" in taken or f"{name}_{number}" in own:
        number += 1
    last[name] = number
    return f"{name}_{number}"


def _font_look(reader: "PdfReader", font: PdfObject) -> list[PdfObject] | None:
    """What a font without a program or widths of its own looks like (9.6.2), or None for any other font."""
    font = reader.resolve(font)
    if not isinstance(font, PdfDictionary) or any(
            key in font for key in ("FontDescriptor", "DescendantFonts", "CharProcs", "Widths", "ToUnicode")):
        return None
    encoding = reader.resolve(font.get("Encoding"))
    look = [reader.resolve(font.get("Subtype")), reader.resolve(font.get("BaseFont"))]
    if isinstance(encoding, PdfDictionary):
        look.append(reader.resolve(encoding.get("BaseEncoding")))
        differences = reader.resolve(encoding.get("Differences"))
        look += [reader.resolve(item) for item in differences] if isinstance(differences, PdfArray) else [differences]
    else:
        look.append(encoding)
    return look if all(item is NULL or isinstance(item, (PdfName, PdfInteger)) for item in look) else None
