"""Actions: what a click on a link, opening a page or opening the document does (ISO 32000-1:2008, 12.6).

Make one with a function of :class:`Action`, and give it to a link, a bookmark, a page or the document::

    page.add_action_link(72, 700, 90, 16, Action.go_to_file("annex.pdf", page=2), "The annex")
    page.add_action_link(72, 670, 90, 16, Action.named("Print"), "Print this")
    doc.add_bookmark("Our web site", Action.uri("https://example.com"))
    page.on_open = Action.set_layers(show=[plan])
    doc.open_action = Action.go_to(page, top=500).then(Action.javascript("app.alert('Welcome');"))
    doc.add_script("helpers", "function twice(x) { return 2 * x; }")

:meth:`pdflib.PdfReader.actions` lists the actions of a file, so that one can see what an untrusted file would do
before it is opened in a viewer: the scripts it runs, the files it starts, the addresses it sends to. This library
runs none of them. The list does not have the scripts inside an XFA form, which are not PDF actions.

Untrusted files: each script and list is read once however much refers to it, and a document with more than
:data:`MAX_ACTIONS` actions is refused, so that none can hide behind others.
"""

from __future__ import annotations

from collections.abc import Callable, Iterable, Iterator, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

from .errors import PdfError, PdfSyntaxError
from .objects import PdfArray, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfStream, PdfString

if TYPE_CHECKING:
    from .document import Page
    from .layers import Layer
    from .reader import PdfReader

__all__ = ["Action", "ActionInfo", "MAX_ACTIONS"]

MAX_ACTIONS = 500_000
_MAX_LOOKED = 2_000_000  # actions, annotations, bookmarks and names looked at, in all
_MAX_SCRIPT = 50_000_000  # characters in all scripts together

_NAMES = ("NextPage", "PrevPage", "FirstPage", "LastPage", "Print")
_FORMATS = {"fdf": 0, "html": 1 << 2, "xfdf": 1 << 5, "pdf": 1 << 8}  # the bits of the flags (Table 237)


@dataclass(frozen=True)
class Context:
    """Gives the references of the pages and layers that an action names, when it is written."""

    page: Callable[["Page"], PdfReference]
    layer: Callable[["Layer"], PdfReference]


class Action:
    """What a click or an event does. Make one with one of the functions here, and actions that follow it with
    :meth:`then`. An action can be used in several places of one document."""

    def __init__(self, kind: str, entries: Callable[[Context], dict[str, Any]], *, address: str | None = None,
                 command: str | None = None, pages: Sequence["Page"] = (), layers: Sequence["Layer"] = (),
                 following: Sequence["Action"] = ()) -> None:
        #: The type of the action, as the file has it: ``"URI"``, ``"JavaScript"``...
        self.kind = kind
        self._entries = entries
        self._address = address  # what describes a link that has no other description
        self.command = command  # of a named action
        self._pages = tuple(pages)
        self._layers = tuple(layers)
        self._following = tuple(following)

    def __repr__(self) -> str:
        return f"Action({self.kind!r})"

    def then(self, *actions: "Action") -> "Action":
        """This action, and ``actions`` after it (12.6.2, Next)."""
        if any(not isinstance(action, Action) for action in actions):
            raise TypeError("an action can be followed by actions only")
        return Action(self.kind, self._entries, address=self._address, command=self.command, pages=self._pages,
                      layers=self._layers, following=(*self._following, *actions))

    # -- the types of actions ---------------------------------------------------

    @staticmethod
    def uri(address: str) -> "Action":
        """Open an address, such as that of a web page (12.6.4.7): printable ASCII, other characters percent-encoded."""
        if not address or any(not 0x20 <= ord(c) <= 0x7E for c in address):
            raise ValueError("a link's URI is printable ASCII; percent-encode other characters")
        return Action("URI", lambda _: {"URI": PdfString(address.encode("ascii"))}, address=address)

    @staticmethod
    def go_to(page: "Page", top: float | None = None) -> "Action":
        """Go to a page of the document (12.6.4.2): with ``top``, to that height of it."""
        from .document import _check_top, _destination

        top = _check_top(top)
        return Action("GoTo", lambda context: {"D": _destination(context.page(page), top)}, pages=[page])

    @staticmethod
    def go_to_file(file: str, page: int = 0, top: float | None = None, new_window: bool | None = None) -> "Action":
        """Go to a page of another PDF file (12.6.4.3), by its index from zero. ``file`` is a path from where this
        file is, with ``/`` between folders. ``new_window`` says whether to open it in a window of its own; None
        leaves that to the viewer."""
        from .document import _check_top

        if isinstance(page, bool) or not isinstance(page, int) or not 0 <= page < 1 << 31:
            raise ValueError("a page of another file is its index, from zero")
        top = _check_top(top)
        view: list[Any] = [page, PdfName("Fit")] if top is None else [page, PdfName("XYZ"), None, top, None]
        return Action("GoToR", lambda _: {"F": _file(file), "D": view, **_window(new_window)}, address=_path(file))

    @staticmethod
    def launch(file: str, new_window: bool | None = None) -> "Action":
        """Open a file with the application that it is for (12.6.4.5); viewers ask the user first, or refuse.
        ``file`` and ``new_window`` are as for :meth:`go_to_file`."""
        return Action("Launch", lambda _: {"F": _file(file), **_window(new_window)}, address=_path(file))

    @staticmethod
    def named(name: str) -> "Action":
        """Do what a command of the viewer does (12.6.4.11): ``"NextPage"``, ``"PrevPage"``, ``"FirstPage"``,
        ``"LastPage"``, or ``"Print"``, which the standard does not name but viewers know."""
        if name not in _NAMES:
            raise ValueError(f"a named action is one of {', '.join(_NAMES)}, got {name!r}")
        return Action("Named", lambda _: {"N": PdfName(name)}, command=name)

    @staticmethod
    def javascript(code: str) -> "Action":
        """Run a script (12.6.4.16), if the viewer runs scripts; many do not."""
        if not isinstance(code, str) or not code:
            raise ValueError("a script needs code")
        return Action("JavaScript", lambda _: {"JS": PdfString.text(code)})

    @staticmethod
    def submit_form(address: str, format: str = "fdf", fields: Iterable[str] | None = None, *, exclude: bool = False,
                    include_empty: bool = False) -> "Action":
        """Send the values of the form to an address (12.7.5.2) as ``"fdf"``, ``"xfdf"``, ``"html"`` (as a web page's
        form does) or ``"pdf"`` (the whole file). ``fields`` are the full names of those to send, or with ``exclude``
        of those not to send; without it, all are sent. ``include_empty`` sends those without a value too."""
        Action.uri(address)
        if format not in _FORMATS:
            raise ValueError(f"a form is sent as one of {', '.join(_FORMATS)}, got {format!r}")
        flags = _FORMATS[format] | (1 << 1 if include_empty else 0)
        names = _names(fields, exclude)
        return Action("SubmitForm", lambda _: {
            "F": {"Type": PdfName("Filespec"), "FS": PdfName("URL"), "F": PdfString(address.encode("ascii"))},
            **names, **_flags(flags | exclude)}, address=address)

    @staticmethod
    def reset_form(fields: Iterable[str] | None = None, *, exclude: bool = False) -> "Action":
        """Give the fields their default values again (12.7.5.3): those with the full names ``fields``, or with
        ``exclude`` all but those; without it, all."""
        names = _names(fields, exclude)
        return Action("ResetForm", lambda _: {**names, **_flags(int(exclude))})

    @staticmethod
    def hide(fields: Iterable[str], hidden: bool = True) -> "Action":
        """Hide form fields, by their full names, or show them (12.6.4.10)."""
        names = [PdfString.text(name) for name in _list(fields)]
        if not names:
            raise ValueError("name the fields to hide or show")
        return Action("Hide", lambda _: {"T": names, "H": bool(hidden)})

    @staticmethod
    def set_layers(show: Iterable["Layer"] = (), hide: Iterable["Layer"] = (), toggle: Iterable["Layer"] = ()) -> "Action":
        """Show and hide layers of the document, and change those in ``toggle`` from the one to the other (12.6.4.12)."""
        states = [(state, list(layers)) for state, layers in (("ON", show), ("OFF", hide), ("Toggle", toggle))]
        layers = [layer for _, listed in states for layer in listed]
        if not layers:
            raise ValueError("name the layers to show or hide")
        return Action("SetOCGState", lambda context: {"State": [
            item for state, listed in states if listed
            for item in (PdfName(state), *(context.layer(layer) for layer in listed))]}, layers=layers)

    # -- writing ----------------------------------------------------------------

    def _all(self) -> Iterator["Action"]:
        """This action and those after it."""
        stack = [self]
        while stack:
            action = stack.pop()
            yield action
            stack.extend(reversed(action._following))

    def _check(self, owner: Any) -> None:
        """Raise ValueError unless the pages and layers it names are ``owner``'s."""
        for action in self._all():
            for page in action._pages:
                owner._check_page(page)
            if any(getattr(layer, "_owner", None) is not owner for layer in action._layers):
                raise ValueError("the layer belongs to another document")

    def _dictionary(self, context: Context) -> PdfDictionary:
        d = PdfDictionary({"S": PdfName(self.kind), **self._entries(context)})
        if self._following:
            following = [action._dictionary(context) for action in self._following]
            d["Next"] = following[0] if len(following) == 1 else following
        return d


def check_action(action: "Action | None", owner: Any) -> "Action | None":
    """The action, if it can be used in the document ``owner``."""
    if action is not None:
        if not isinstance(action, Action):
            raise TypeError("make an action with one of the functions of Action")
        action._check(owner)
    return action


class Acting:
    """The actions of a document as a whole; :class:`~pdflib.Document` and :class:`~pdflib.Editor` have them."""

    def _start_actions(self) -> None:
        self._open_action: Action | None = None
        self._scripts: dict[str, str] = {}  # by name

    @property
    def open_action(self) -> Action | None:
        """What happens when a viewer opens the document, such as going to one of its pages: see
        :mod:`pdflib.actions`. In an editor it is None until it is set, whatever the file has."""
        return self._open_action

    @open_action.setter
    def open_action(self, action: Action | None) -> None:
        self._open_action = check_action(action, self)

    def add_script(self, name: str, code: str) -> None:
        """Add a script that viewers which run scripts run when they open the document (12.6.4.16), before the
        open action: for functions that the scripts of links and pages use. They run in the order of their names.
        In an editor, it takes the place of a script of the file that has the name."""
        if not isinstance(name, str) or not name:
            raise ValueError("a script of the document needs a name")
        Action.javascript(code)
        if name in self._scripts:
            raise ValueError(f"the document already has a script called {name!r}")
        self._scripts[name] = code


def page_events(page: "Page", context: Context) -> dict[str, PdfDictionary]:
    """The additional actions (12.6.3) of a page."""
    return {key: action._dictionary(context) for key, action in (("O", page._on_open), ("C", page._on_close))
            if action is not None}


def script_names(scripts: dict[str, str], others: Iterable[tuple[bytes, PdfObject]] = ()) -> list[Any]:
    """The names and actions of a JavaScript name tree (7.7.4), in the order that it needs. ``others`` are those that
    the document has: one with the name of a new one is left out."""
    entries: list[tuple[bytes, Any]] = [
        (PdfString.text(name).value, {"S": PdfName("JavaScript"), "JS": PdfString.text(code)})
        for name, code in scripts.items()]
    new = {name for name, _ in entries}
    entries += [other for other in others if other[0] not in new]
    entries.sort(key=lambda entry: entry[0])
    return [item for name, action in entries for item in (PdfString(name), action)]


def _list(names: Iterable[str]) -> list[str]:
    if isinstance(names, str):
        raise TypeError("give a list of names")
    return list(names)


def _names(fields: Iterable[str] | None, exclude: bool) -> dict[str, Any]:
    """The Fields of an action on a form: which it is for, or all."""
    if fields is None:
        if exclude:
            raise ValueError("name the fields to exclude")
        return {}
    names = _list(fields)
    if not names:
        raise ValueError("name at least one field, or leave the fields out for all of them")
    return {"Fields": [PdfString.text(name) for name in names]}


def _flags(flags: int) -> dict[str, Any]:
    return {"Flags": flags} if flags else {}


def _path(file: str) -> str:
    if not isinstance(file, str) or not file:
        raise ValueError("the action needs the path of a file")
    return file


def _file(file: str) -> dict[str, Any]:
    """A file specification (7.11.3)."""
    return {"Type": PdfName("Filespec"), "F": PdfString.text(file), "UF": PdfString.text(file)}


def _window(new_window: bool | None) -> dict[str, Any]:
    return {} if new_window is None else {"NewWindow": bool(new_window)}


# -- reading --------------------------------------------------------------------


@dataclass(frozen=True, slots=True)
class ActionInfo:
    """An action of a file, as :meth:`pdflib.PdfReader.actions` lists it."""

    #: What has it: ``"document"``, ``"script"`` (a script of the document, run when it opens), ``"page"``,
    #: ``"annotation"`` (such as a link), ``"field"`` or ``"bookmark"``.
    place: str
    #: What makes it happen: ``"open"``, ``"click"``, or another event, such as ``"close"``, ``"keystroke"`` or
    #: ``"will_print"``.
    trigger: str
    #: Its type, as the file has it: ``"URI"``, ``"GoTo"``, ``"JavaScript"``, ``"Launch"``...
    kind: str
    #: The index of the page that it is on, or None.
    page: int | None = None
    #: The full name of the field, the title of the bookmark or the name of the script; else None.
    name: str | None = None
    #: The address, the path of the file, the code of the script or the command that it is about, if any. None for
    #: a script whose stream cannot be read.
    value: str | None = None
    #: The index of the page that it goes to: of this document, or for ``"GoToR"`` of the other file.
    target: int | None = None
    #: Its dictionary in the file.
    dictionary: PdfDictionary = field(default_factory=PdfDictionary, repr=False, compare=False)


# The events of an additional-actions dictionary (Tables 194 to 197), in the order they are listed.
_EVENTS = {
    "annotation": (("E", "enter"), ("X", "exit"), ("D", "press"), ("U", "release"), ("Fo", "focus"), ("Bl", "blur"),
                   ("PO", "page_open"), ("PC", "page_close"), ("PV", "page_shown"), ("PI", "page_hidden")),
    "field": (("K", "keystroke"), ("F", "format"), ("V", "validate"), ("C", "calculate")),
    "page": (("O", "open"), ("C", "close")),
    "document": (("WC", "will_close"), ("WS", "will_save"), ("DS", "did_save"), ("WP", "will_print"), ("DP", "did_print")),
}
_WIDGET_EVENTS = _EVENTS["annotation"] + _EVENTS["field"]


class _Seen:
    """The objects seen, kept so that their ids stay theirs."""

    def __init__(self) -> None:
        self._objects: dict[int, PdfObject] = {}

    def add(self, obj: PdfObject) -> bool:
        """Add an object; whether it is new."""
        before = len(self._objects)
        self._objects[id(obj)] = obj
        return len(self._objects) > before


class _ActionReader:
    def __init__(self, reader: "PdfReader") -> None:
        from .outline import _OutlineReader

        self.reader = reader
        self.destinations = _OutlineReader(reader)
        self.out: list[ActionInfo] = []
        self.looked = 0
        self.script = 0  # characters in the scripts read
        self.texts: dict[int, tuple[PdfObject, str | None]] = {}  # by the id of their object

    def read(self) -> list[ActionInfo]:
        r = self.reader.resolve
        catalog = self.reader.catalog
        opening = r(catalog.get("OpenAction"))
        if isinstance(opening, PdfDictionary):
            self._actions(opening, "document", "open")
        elif isinstance(opening, (PdfArray, PdfName, PdfString)):
            self.out.append(ActionInfo("document", "open", "GoTo", target=self._target({"Dest": opening})))
        self._events(catalog, _EVENTS["document"], "document")
        self._scripts()
        self._pages_and_fields()
        self._bookmarks()
        return self.out

    def _look(self, count: int = 1) -> None:
        """Count things that are looked at."""
        self.looked += count
        if self.looked > _MAX_LOOKED or len(self.out) > MAX_ACTIONS:
            raise PdfSyntaxError(
                f"the document has more than {MAX_ACTIONS} actions or {_MAX_LOOKED} places to look for them")

    def _events(self, holder: PdfDictionary, events: tuple[tuple[str, str], ...], place: str, page: int | None = None,
                name: str | None = None) -> None:
        additional = self.reader.resolve(holder.get("AA"))
        if isinstance(additional, PdfDictionary):
            for key, trigger in events:
                if key in additional:
                    self._actions(additional[key], place, trigger, page, name)

    def _actions(self, first: PdfObject | None, place: str, trigger: str, page: int | None = None,
                 name: str | None = None) -> None:
        """An action and those after it, in the order they happen."""
        stack = [first]
        seen = _Seen()
        while stack:
            self._look()
            d = self.reader.resolve(stack.pop())
            if not isinstance(d, PdfDictionary) or not seen.add(d):
                continue
            kind = self.reader.resolve(d.get("S"))
            if isinstance(kind, PdfName):
                value, target = self._about(kind.value, d)
                self.out.append(ActionInfo(place, trigger, kind.value, page, name, value, target, d))
            following = self.reader.resolve(d.get("Next"))
            if isinstance(following, PdfArray):
                self._look(len(following))
                stack.extend(reversed(following))
            elif following is not None:
                stack.append(following)

    def _about(self, kind: str, d: PdfDictionary) -> tuple[str | None, int | None]:
        """The text that an action is about, and the page that it goes to."""
        r = self.reader.resolve
        if kind == "URI":
            return self._text(d.get("URI")), None
        if kind in ("JavaScript", "Rendition"):
            return self._text(d.get("JS")), None
        if kind == "GoTo":
            return None, self._target({"Dest": d.get("D")})
        if kind == "Named":
            name = r(d.get("N"))
            return name.value if isinstance(name, PdfName) else None, None
        if kind in ("GoToR", "GoToE", "Launch", "SubmitForm", "ImportData", "Thread"):
            value = self._path(d.get("F"))
            if value is None and kind == "Launch":
                windows = r(d.get("Win"))
                value = self._text(windows.get("F")) if isinstance(windows, PdfDictionary) else None
            view = r(d.get("D")) if kind == "GoToR" else None
            page = r(view[0]) if isinstance(view, PdfArray) and len(view) else None
            return value, page.value if isinstance(page, PdfInteger) and 0 <= page.value < 1 << 31 else None
        return None, None

    def _target(self, d: dict[str, PdfObject | None]) -> int | None:
        return self.destinations._destination(PdfDictionary({k: v for k, v in d.items() if v is not None}))[0]

    def _path(self, value: PdfObject | None) -> str | None:
        """The path or address of a file specification: a string or a dictionary (7.11)."""
        spec = self.reader.resolve(value)
        if not isinstance(spec, PdfDictionary):
            return self._text(value)
        texts = (self._text(spec.get(key)) for key in ("UF", "F", "Unix", "Mac", "DOS"))
        return next((text for text in texts if text is not None), None)

    def _text(self, value: PdfObject | None) -> str | None:
        """A string, or the text of a stream, read once however much shares it."""
        obj = self.reader.resolve(value)
        if not isinstance(obj, (PdfString, PdfStream)):
            return None
        if id(obj) not in self.texts:
            try:
                text = (obj if isinstance(obj, PdfString) else PdfString(self.reader.decode_stream(obj))).to_text()
            except PdfError:
                text = None  # damaged, or in a filter that is not known: the action is listed without it
            self.script += len(text or "")
            if self.script > _MAX_SCRIPT:
                raise PdfSyntaxError(f"the document's scripts have more than {_MAX_SCRIPT} characters")
            self.texts[id(obj)] = (obj, text)
        return self.texts[id(obj)][1]

    # -- where they are ---------------------------------------------------------

    def _scripts(self) -> None:
        """The scripts of the document (12.6.4.16): the JavaScript name tree."""
        r = self.reader.resolve
        names = r(self.reader.catalog.get("Names"))
        stack = [names.get("JavaScript")] if isinstance(names, PdfDictionary) else []
        seen = _Seen()
        while stack:
            self._look()
            node = r(stack.pop())
            if not isinstance(node, PdfDictionary) or not seen.add(node):
                continue
            pairs, kids = r(node.get("Names")), r(node.get("Kids"))
            if isinstance(pairs, PdfArray) and seen.add(pairs):
                for i in range(0, len(pairs) - 1, 2):
                    self._actions(pairs[i + 1], "script", "open", None, self._text(pairs[i]))
            if isinstance(kids, PdfArray) and seen.add(kids):
                stack.extend(reversed(kids))

    def _pages_and_fields(self) -> None:
        """What pages and their annotations do, then what those fields do that are not annotations of a page."""
        from .forms import _field_nodes

        r = self.reader.resolve
        seen = _Seen()
        nodes = _field_nodes(self.reader)
        names: dict[int, str] = {}  # the fields' by the object numbers of their widgets
        for node in nodes:
            for ref, _ in node.widgets:
                if ref is not None:
                    names.setdefault(ref.number, node.name)
        for index, page in enumerate(self.reader._page_dicts()):
            self._look()
            self._events(page, _EVENTS["page"], "page", index)
            annotations = r(page.get("Annots"))
            if not isinstance(annotations, PdfArray) or not seen.add(annotations):
                continue
            for item in annotations:
                self._look()
                d = r(item)
                if not isinstance(d, PdfDictionary) or not seen.add(d):
                    continue
                name = names.get(item.number) if isinstance(item, PdfReference) else None
                field = r(d.get("Subtype")) == PdfName("Widget")
                place = "field" if field else "annotation"
                if "A" in d:
                    self._actions(d["A"], place, "click", index, name)
                self._events(d, _WIDGET_EVENTS if field else _EVENTS["annotation"], place, index, name)

        for node in nodes:
            if seen.add(node.dictionary):
                self._events(node.dictionary, _EVENTS["field"], "field", None, node.name)

    def _bookmarks(self) -> None:
        r = self.reader.resolve
        outlines = r(self.reader.catalog.get("Outlines"))
        stack = [outlines.get("First")] if isinstance(outlines, PdfDictionary) else []
        seen = _Seen()
        while stack:
            self._look()
            item = r(stack.pop())
            if not isinstance(item, PdfDictionary) or not seen.add(item):
                continue
            if "A" in item:
                self._actions(item["A"], "bookmark", "click", None, self._text(item.get("Title")))
            stack += [item.get("Next"), item.get("First")]


def read_actions(reader: "PdfReader") -> list[ActionInfo]:
    return _ActionReader(reader).read()
