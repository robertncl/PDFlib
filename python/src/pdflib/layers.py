"""Layers: optional content (ISO 32000-1:2008, 8.11) that a viewer can show
or hide, and print or not.

Make a layer with :meth:`pdflib.Document.add_layer` (or
:meth:`pdflib.Editor.add_layer`, to add one to an existing file) and draw in it
with :meth:`pdflib.Page.layer`::

    notes = doc.add_layer("Notes")
    draft = doc.add_layer("Draft stamp", visible=False, printable=True)
    with page.layer(draft):
        page.draw_text("DRAFT", 200, 400, size=80)

Each layer is an optional content group (8.11.2). The catalog's
OCProperties (8.11.4.3) lists them with one configuration: its ``Order``
array nests a layer under its ``parent`` in the viewer's list, ``OFF`` lists
the hidden layers, ``Locked`` those the user cannot show or hide, and
``RBGroups`` the radio groups, of which at most one layer shows at a time
(:meth:`pdflib.Document.add_layer_radio_group`). A layer with ``printable``
set has a Print usage (8.11.4.4) and the configuration an ``AS`` entry that
applies it when printing, so a layer can be printed but not shown, or the other
way round. PDF/A forbids ``AS`` (ISO 19005-2, 6.9), so ``printable`` cannot be
set there.

Annotations, links and form fields added while a layer is open on the page
belong to it too (their ``OC`` entry, 12.5.2): they show, hide and print with
it. :meth:`pdflib.Editor.set_layer_visible` and
:meth:`pdflib.Editor.set_layer_locked` change an existing file's layers.

Read the layers of a file with :meth:`pdflib.PdfReader.layers`. Untrusted
files: at most :data:`MAX_LAYERS` groups are read, and of the ``Order`` array
at most :data:`MAX_ORDER_ITEMS` items, :data:`MAX_ORDER_DEPTH` levels deep.
"""

from __future__ import annotations

import itertools
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Callable, Sequence

from .graphics import GraphicsScope
from .objects import PdfArray, PdfDictionary, PdfName, PdfObject, PdfReference, PdfString

if TYPE_CHECKING:
    from .document import Page
    from .reader import PdfReader

__all__ = ["Layer", "LayerInfo", "LayerScope", "MAX_LAYERS", "MAX_ORDER_DEPTH"]

MAX_LAYERS = 10_000
MAX_ORDER_DEPTH = 32
MAX_ORDER_ITEMS = 4 * MAX_LAYERS  # items of the Order arrays looked at, in all


class Layer:
    """An optional content group (8.11.2) of a document being made or edited:
    content drawn in it with :meth:`pdflib.Page.layer` shows or hides with it.

    ``visible`` is whether the viewer shows it when the document opens;
    ``printable``, if not None, whether it is printed, whatever is shown;
    ``locked`` stops the user from showing or hiding it; ``parent`` nests it
    under another layer in the viewer's list of layers."""

    def __init__(self, owner: object, name: str, visible: bool, printable: bool | None, locked: bool,
                 parent: "Layer | None") -> None:
        if not isinstance(name, str) or not name:
            raise ValueError("a layer needs a name")
        if printable is not None and not isinstance(printable, bool):
            raise TypeError("printable must be True, False or None")
        if parent is not None and (not isinstance(parent, Layer) or parent._owner is not owner):
            raise ValueError("a layer's parent must be a layer of the same document")
        self._owner = owner
        self.name = name
        self.visible = bool(visible)
        self.printable = printable
        self.locked = bool(locked)
        self.parent = parent

    def __repr__(self) -> str:
        return f"Layer({self.name!r})"


@dataclass
class LayerInfo:
    """A layer (optional content group) of a file, as :meth:`pdflib.PdfReader.layers` reads it."""

    name: str
    #: Whether the viewer shows it when the document opens (by the default configuration).
    visible: bool
    #: Whether the user is stopped from showing or hiding it.
    locked: bool = False
    #: Whether it is printed (its Print usage), or None if the file does not say.
    printable: bool | None = None
    #: The index, in the list :meth:`pdflib.PdfReader.layers` returns, of the layer this one is
    #: nested under in the viewer's list, or None.
    parent: int | None = None


class LayerScope(GraphicsScope):
    """Drawing in a layer until :meth:`close`. Use it in a ``with`` statement;
    it nests with :meth:`pdflib.Page.opacity` and the other graphics scopes."""

    def __init__(self, page: "Page", layer: Layer) -> None:
        super().__init__(page)
        self._marking = page._marking
        #: The layer drawn in.
        self.layer = layer

    def close(self) -> None:
        if not self._open:
            return
        page = self._page
        if page._scopes[-1] is not self:
            raise ValueError("close the graphics scopes opened after this one first")
        if page._marking and not self._marking:
            raise ValueError("close the marked content opened in the layer first")
        self._open = False
        page._scopes.pop()
        page.content.end_marked_content()


def begin(page: "Page", layer: Layer) -> LayerScope:
    """Open ``layer`` on ``page``: its resource name in the page's Properties, then ``/OC /name BDC``."""
    if not isinstance(layer, Layer):
        raise TypeError("layer must be a Layer from add_layer")
    if layer._owner is not page.document:
        raise ValueError("the layer belongs to another document")
    if page._marking:
        raise ValueError("a layer cannot start inside marked content; open it first")
    name = next((n for n, value in page.properties.items() if value is layer), None)
    if name is None:
        name = f"OC{len(page.properties) + 1}"
        page.properties[name] = layer
    page.content.begin_marked_content("OC", properties=name)
    return LayerScope(page, layer)


def current(page: "Page") -> Layer | None:
    """The innermost layer open on ``page``, which annotations, links and fields added now go in."""
    for scope in reversed(page._scopes):
        if isinstance(scope, LayerScope):
            return scope.layer
    return None


def check_radio_group(layers: Sequence[Layer], owner: object) -> list[Layer]:
    group = list(layers)
    if len(group) < 2:
        raise ValueError("a radio group needs at least two layers")
    if any(not isinstance(layer, Layer) or layer._owner is not owner for layer in group):
        raise ValueError("a radio group's layers must be layers of this document")
    if len({id(layer) for layer in group}) != len(group):
        raise ValueError("a layer is in the radio group twice")
    if sum(layer.visible for layer in group) > 1:
        raise ValueError("at most one layer of a radio group can be visible")
    return group


def write_groups(add: Callable[[Any], PdfReference], layers: list[Layer]) -> dict[int, PdfReference]:
    """Write each layer's group, in the order they were made; their references by id of the layer."""
    refs = {}
    for layer in layers:
        group: dict = {"Type": PdfName("OCG"), "Name": PdfString.text(layer.name)}
        if layer.printable is not None:
            group["Usage"] = {"Print": {"PrintState": PdfName("ON" if layer.printable else "OFF")}}
        refs[id(layer)] = add(group)
    return refs


def _order(layers: list[Layer], refs: dict[int, PdfReference]) -> list[PdfObject]:
    """The Order array (Table 101): each layer, followed by an array of the layers under it."""
    children: dict[int | None, list[Layer]] = {}
    for layer in layers:
        children.setdefault(id(layer.parent) if layer.parent is not None else None, []).append(layer)

    def items(parent: int | None) -> list[PdfObject]:
        out: list[PdfObject] = []
        for layer in children.get(parent, []):
            out.append(refs[id(layer)])
            if id(layer) in children:
                out.append(PdfArray(items(id(layer))))
        return out

    return items(None)


class Settings:
    """What a configuration dictionary (Table 101) says about ``groups``."""

    def __init__(self) -> None:
        self.groups: list[PdfReference] = []
        self.order: list[Any] = []
        self.shown: list[PdfReference] = []
        self.hidden: list[PdfReference] = []
        self.locked: list[PdfReference] = []
        self.radio_groups: list[list[PdfReference]] = []
        self.uses: list[dict[str, Any]] = []  # usage application dictionaries

    def add_to(self, d: PdfDictionary, resolve: Callable[[PdfObject | None], PdfObject | None]) -> None:
        """Add them to those of ``d``, whose values are read with ``resolve``."""
        off = resolve(d.get("BaseState")) == PdfName("OFF")  # an existing file's layers start hidden
        for key, items in (("ON", self.shown if off else []), ("Order", self.order), ("OFF", self.hidden),
                           ("Locked", self.locked), ("RBGroups", self.radio_groups), ("AS", self.uses)):
            if items:
                old = resolve(d.get(key))
                d[key] = PdfArray([*(old if isinstance(old, PdfArray) else ()), *items])  # type: ignore[misc]

    def properties(self) -> PdfDictionary:
        """The catalog's OCProperties for a document that has no other groups."""
        d = PdfDictionary({"Name": PdfString.text("Layers")})
        self.add_to(d, lambda obj: obj)
        return PdfDictionary({"OCGs": self.groups, "D": d})


def configuration(layers: list[Layer], radio_groups: list[list[Layer]], refs: dict[int, PdfReference],
                  pdfa: bool, base: PdfDictionary | None = None,
                  resolve: Callable[[PdfObject | None], PdfObject | None] = lambda obj: obj) -> PdfDictionary:
    """The default configuration dictionary (Table 101) for ``layers``, added to ``base`` (an
    existing file's, which is kept, its values read with ``resolve``) if given."""
    if pdfa and any(layer.printable is not None for layer in layers):
        raise ValueError("PDF/A does not allow a layer's printing to differ from its showing (no AS entry)")
    d = PdfDictionary(base) if base is not None else PdfDictionary({"Name": PdfString.text("Layers")})
    settings = Settings()
    settings.order = _order(layers, refs)
    settings.shown = [refs[id(layer)] for layer in layers if layer.visible]
    settings.hidden = [refs[id(layer)] for layer in layers if not layer.visible]
    settings.locked = [refs[id(layer)] for layer in layers if layer.locked]
    settings.radio_groups = [[refs[id(layer)] for layer in group] for group in radio_groups]
    printed = [refs[id(layer)] for layer in layers if layer.printable is not None]
    if printed:
        settings.uses = [{"Event": PdfName("Print"), "OCGs": printed, "Category": [PdfName("Print")]}]
    settings.add_to(d, resolve)
    return d


def write_properties(add: Callable[[Any], PdfReference], layers: list[Layer], radio_groups: list[list[Layer]],
                     pdfa: bool) -> tuple[dict[int, PdfReference], PdfDictionary]:
    """The groups, and the catalog's OCProperties for a new document."""
    refs = write_groups(add, layers)
    ocgs = PdfArray([refs[id(layer)] for layer in layers])
    return refs, PdfDictionary({"OCGs": ocgs, "D": configuration(layers, radio_groups, refs, pdfa)})


def properties_resources(properties: dict[str, Layer], refs: dict[int, PdfReference]) -> PdfDictionary:
    """A page's Properties resources: resource name -> group."""
    return PdfDictionary({name: refs[id(layer)] for name, layer in properties.items()})


def change_states(config: PdfDictionary, changes: Sequence[tuple[PdfReference, str, bool]],
                  resolve: Callable[[PdfObject | None], PdfObject | None]) -> PdfDictionary:
    """An existing file's configuration dictionary with ``changes`` made in order: each a
    group, ``"visible"`` or ``"locked"``, and the new value. Showing a layer of a radio
    group hides the others in it."""
    d = PdfDictionary(config)

    def members(key: str) -> list[PdfObject]:
        found = resolve(d.get(key))
        return list(itertools.islice(found, MAX_ORDER_ITEMS)) if isinstance(found, PdfArray) else []

    def same(item: PdfObject, ref: PdfReference) -> bool:
        return isinstance(item, PdfReference) and item.number == ref.number

    def put(key: str, ref: PdfReference, present: bool) -> None:
        items = members(key)
        kept = [item for item in items if not same(item, ref)]
        if present:
            kept.append(ref)
        if kept == items:
            return
        if kept:
            d[key] = PdfArray(kept)
        elif key in d:
            del d[key]

    def show(ref: PdfReference, visible: bool) -> None:
        if visible:
            put("OFF", ref, False)
            if resolve(d.get("BaseState")) == PdfName("OFF"):
                put("ON", ref, True)
        else:
            put("ON", ref, False)
            if resolve(d.get("BaseState")) != PdfName("OFF"):
                put("OFF", ref, True)

    for ref, what, value in changes:
        if what == "locked":
            put("Locked", ref, value)
            continue
        show(ref, value)
        if value:
            for group in members("RBGroups"):
                group = resolve(group)
                if isinstance(group, PdfArray) and any(same(item, ref) for item in group):
                    for item in itertools.islice(group, MAX_LAYERS):
                        if isinstance(item, PdfReference) and not same(item, ref):
                            show(item, False)
    return d


# -- reading ------------------------------------------------------------------


def _groups(reader: "PdfReader", properties: PdfObject | None) -> tuple[list[PdfObject], dict[int, int], list[LayerInfo]]:
    """The groups of OCProperties' OCGs, without repeats: each as the array has it (a
    reference, or a direct dictionary), the index of each by object number (or id), and
    each one's name and print state."""
    refs: list[PdfObject] = []
    index: dict[int, int] = {}  # object number (or id, for a direct dictionary) -> index
    infos: list[LayerInfo] = []
    if not isinstance(properties, PdfDictionary):
        return refs, index, infos
    groups = reader.resolve(properties.get("OCGs"))
    if not isinstance(groups, PdfArray):
        return refs, index, infos
    for item in itertools.islice(groups, MAX_LAYERS):
        group = reader.resolve(item)
        key = item.number if isinstance(item, PdfReference) else id(group)
        if not isinstance(group, PdfDictionary) or key in index:
            continue
        name = reader.resolve(group.get("Name"))
        printable = None
        usage = reader.resolve(group.get("Usage"))
        if isinstance(usage, PdfDictionary):
            printing = reader.resolve(usage.get("Print"))
            if isinstance(printing, PdfDictionary):
                state = reader.resolve(printing.get("PrintState"))
                if isinstance(state, PdfName) and state.value in ("ON", "OFF"):
                    printable = state.value == "ON"
        index[key] = len(infos)
        refs.append(item)
        infos.append(LayerInfo(name.to_text() if isinstance(name, PdfString) else "", True, False, printable))
    return refs, index, infos


def layer_refs(reader: "PdfReader") -> list[PdfObject]:
    """The groups in the order :func:`read_layers` lists them."""
    return _groups(reader, reader.resolve(reader.catalog.get("OCProperties")))[0]


def read_layers(reader: "PdfReader") -> list[LayerInfo]:
    properties = reader.resolve(reader.catalog.get("OCProperties"))
    _, index, infos = _groups(reader, properties)
    if not infos:
        return infos
    assert isinstance(properties, PdfDictionary)
    config = reader.resolve(properties.get("D"))
    if not isinstance(config, PdfDictionary):
        return infos

    def members(key: str) -> list[int]:
        found = reader.resolve(config.get(key))
        out = []
        if isinstance(found, PdfArray):
            for item in itertools.islice(found, MAX_LAYERS):
                position = _position(item, index)
                if position is not None:
                    out.append(position)
        return out

    base = reader.resolve(config.get("BaseState"))
    if isinstance(base, PdfName) and base.value == "OFF":
        for info in infos:
            info.visible = False
    for position in members("ON"):
        infos[position].visible = True
    for position in members("OFF"):
        infos[position].visible = False
    for position in members("Locked"):
        infos[position].locked = True
    _read_order(reader, reader.resolve(config.get("Order")), index, infos)
    return infos


def _position(item: PdfObject, index: dict[int, int]) -> int | None:
    return index.get(item.number) if isinstance(item, PdfReference) else None


def _above(infos: list[LayerInfo], layer: int, start: int) -> bool:
    """Whether ``layer`` is ``start`` or above it, so that nesting ``layer`` under ``start``
    would make a loop (a chain too long to follow counts as one)."""
    position: int | None = start
    for _ in range(MAX_ORDER_DEPTH * 2):
        if position is None:
            return False
        if position == layer:
            return True
        position = infos[position].parent
    return True


def _read_order(reader: "PdfReader", order: PdfObject, index: dict[int, int], infos: list[LayerInfo]) -> None:
    """Find each layer's parent: in the Order array, a group followed by an array has the
    groups in that array under it (a label string first makes the array a plain heading)."""
    stack: list[tuple[PdfObject, int | None, int]] = [(order, None, 0)]
    seen: set[int] = set()
    budget = MAX_ORDER_ITEMS  # items looked at, in all the arrays together
    while stack and budget > 0:
        array, parent, depth = stack.pop()
        if isinstance(array, PdfReference):
            if array.number in seen:
                continue
            seen.add(array.number)
            array = reader.resolve(array)
        if not isinstance(array, PdfArray) or depth > MAX_ORDER_DEPTH:
            continue
        budget -= 1
        items = list(itertools.islice(array, budget))
        budget -= len(items)
        previous: int | None = None
        nested: list[tuple[PdfObject, int | None, int]] = []
        for item in items:
            position = _position(item, index)
            if position is not None:
                if parent is not None and infos[position].parent is None and not _above(infos, position, parent):
                    infos[position].parent = parent
                previous = position
                continue
            resolved = reader.resolve(item) if isinstance(item, PdfReference) else item
            if isinstance(resolved, PdfArray):
                inner = reader.resolve(resolved[0]) if len(resolved) else None
                label = isinstance(inner, PdfString)
                nested.append((item, parent if label else previous, depth + 1))
            previous = None
        stack.extend(reversed(nested))
