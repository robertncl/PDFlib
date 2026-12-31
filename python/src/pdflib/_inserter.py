"""Pages of other documents that an :class:`~pdflib.Editor` puts into its own.

Internal. The pages are copied as :class:`~pdflib.Assembler` copies them, and what comes with them joins what
the document has: form fields its form (ISO 32000-1:2008, 12.7), structure elements its structure tree (14.7),
bookmarks its outline (12.3.3) and the settings of layers its configuration for them (8.11.4.3). Names that the document uses for something else are changed in the copies.
"""

from __future__ import annotations

from bisect import bisect_right
from collections.abc import Callable, Iterable, Sequence
from typing import TYPE_CHECKING, Any

from ._arrange import tree_pairs
from ._copier import PageCopier
from ._form_copier import MergedForm
from ._layer_copier import copied_settings
from ._tag_copier import MergedTags, _Content
from .assembler import _renumber
from .document import _destination, _write_outline_items
from .errors import PdfSyntaxError
from .forms import FieldLooks
from .objects import NULL, PdfArray, PdfBoolean, PdfDictionary, PdfInteger, PdfName, PdfObject, PdfReference, PdfString
from .outline import MAX_ITEMS, OutlineItem, _OutlineReader

if TYPE_CHECKING:
    from .layers import Settings
    from .reader import PdfReader
    from .structure import TreeEdit

_MAX_NODES = 1_000_000  # read of a name tree


class Insertion:
    """What one call of :meth:`Editor.insert_pages` asks for."""

    def __init__(self, reader: "PdfReader", bookmarks: bool, forms: bool, tags: bool, flattened: bool = False) -> None:
        self.reader = reader
        self.bookmarks = bookmarks
        self.forms = forms
        self.tags = tags
        self.flattened = flattened  # the widgets are drawn into the pages afterwards


class Writer:
    """What the copiers need of a :class:`~pdflib.PdfWriter`."""

    def __init__(self, reserve: Callable[[], PdfReference], set_: Callable[[PdfReference, object], None],
                 add: Callable[[object], PdfReference]) -> None:
        self.reserve = reserve
        self.set = set_
        self.add = add


class Inserter:
    """Copies the inserted ``pages`` into the document of ``reader``: for each its place there, its reference, what
    it was inserted with and its index in its own document, in order. ``kept`` are the pages the document keeps:
    the place of each and its index in the file."""

    def __init__(self, reader: "PdfReader", pages: Sequence[tuple[int, PdfReference, Insertion, int]],
                 kept: dict[int, int], writer: Writer, current: Callable[[PdfObject | None], PdfObject]) -> None:
        self.reader = reader
        self.pages = pages
        self.kept = kept
        self.writer = writer
        self.current = current
        #: What the inserted fields add to the form dictionary, or None if there are none.
        self.form: PdfDictionary | None = None
        self.tags: MergedTags | None = None
        self.copiers: dict[int, PageCopier] = {}  # by the id of the reader

    def copy_pages(self, names: Iterable[str], first_key: Callable[[], int]) -> None:
        """Copy the pages and their fields, and say which elements go with them. ``names`` are those of the
        fields that the edit adds, and ``first_key`` the first one its parent tree does not use."""
        copiers = self.copiers
        sources: dict[int, list[tuple[PdfDictionary, bool]]] = {}
        calls: dict[int, tuple[Insertion, list[tuple[int, int, PdfReference]]]] = {}
        for _, target, insertion, index in self.pages:
            source = insertion.reader
            if id(source) not in copiers:
                copiers[id(source)] = PageCopier(source, self.writer)  # type: ignore[arg-type]
                if insertion.flattened:
                    copiers[id(source)].looks = FieldLooks(source, self.writer.add)
            ref, page = source._walk_pages()[index]
            copiers[id(source)].register_page(ref, target)
            sources.setdefault(id(source), []).append((page, insertion.forms))
            if insertion.tags and ref is not None:
                calls.setdefault(id(insertion), (insertion, []))[1].append((index, ref.number, target))
        own = copiers.get(id(self.reader))
        if own is not None:
            own.within = True
            for index in self.kept.values():  # links on the copies go to the pages that are there
                ref = self.reader._walk_pages()[index][0]
                if ref is not None:
                    own.register_page(ref, ref)
        form = MergedForm(self.writer)  # type: ignore[arg-type]
        for key, listed in sources.items():
            if any(forms for _, forms in listed):
                if not form.sources:
                    form.join(self.reader._form_tree(), names)
                copiers[key].fields = form.add(copiers[key], listed)
        page_keys: dict[int, int] = {}
        if calls and isinstance(self.reader.resolve(self.reader.catalog.get("StructTreeRoot")), PdfDictionary):
            tree = self.reader._tag_tree()
            if not tree.nodes and tree.root.get("K") is not None and self.reader.resolve(tree.root["K"]) != PdfArray():
                raise PdfSyntaxError("the structure tree cannot be read, so nothing can be added to it: "
                                     "insert the pages without their tags")
            self.tags = MergedTags(self.writer)  # type: ignore[arg-type]
            self.tags.join(tree, first_key())
            for insertion, entries in calls.values():
                self.tags.add(copiers[id(insertion.reader)], entries)
            page_keys = self.tags.page_keys
        for _, target, insertion, index in self.pages:
            copiers[id(insertion.reader)].copy_page(insertion.reader._walk_pages()[index][1], target, NULL,
                                                    page_keys.get(target.number))
            page = self.current(target)
            assert isinstance(page, PdfDictionary)
            if "Resources" not in page:
                page["Resources"] = PdfDictionary()  # none, whatever the pages of this document inherit
        self.form = form.write_fields()

    def join_form(self, form: PdfDictionary) -> None:
        """Add what the inserted fields need to a form dictionary, beside the fields themselves."""
        assert self.form is not None
        if "DR" in self.form:
            resources = self.current(form.get("DR"))
            resources = PdfDictionary(resources) if isinstance(resources, PdfDictionary) else PdfDictionary()
            fonts = self.current(resources.get("Font"))
            fonts = PdfDictionary(fonts) if isinstance(fonts, PdfDictionary) else PdfDictionary()
            fonts.update(self.form["DR"]["Font"])  # type: ignore[index]
            resources["Font"] = fonts
            form["DR"] = resources
        if "CO" in self.form:
            order = self.current(form.get("CO"))
            form["CO"] = PdfArray([*(order if isinstance(order, PdfArray) else ()), *self.form["CO"]])  # type: ignore[misc]
        if "NeedAppearances" in self.form:
            form["NeedAppearances"] = self.form["NeedAppearances"]
        if "SigFlags" in self.form:
            flags = self.current(form.get("SigFlags"))
            form["SigFlags"] = PdfInteger((flags.value if isinstance(flags, PdfInteger) else 0) | 1)

    # -- the structure tree -----------------------------------------------------

    def write_tags(self, edit: "TreeEdit") -> tuple[list[tuple[int | None, PdfReference]], list[Any]]:
        """Write the structure elements, when all else is copied. Returns those at the top, each with the place of
        the page it begins on, and what they add to the parent tree."""
        tags = self.tags
        assert tags is not None
        language = self.reader._tag_tree().language
        tags.languages_differ = "Lang" in edit.parent or any(
            source.tree.language is not None and (language is None or source.tree.language.value != language.value)
            for source in tags.sources.values())
        tags.root = edit.parent_ref
        places = {target.number: place for place, target, _, _ in self.pages}
        for part in tags.parts:
            part.source.arrange(part)
        top: list[tuple[int | None, PdfReference]] = []
        for part in tags.parts:
            refs = part.source.write(part)
            first: dict[int, int] = {}  # the place of the first page that each element at the top has content on
            highest = part.kids.get(-1, [])
            starts = sorted(highest)
            for i in part.content:
                content = part.source.tree.nodes[i]
                assert isinstance(content, _Content)
                at = starts[max(0, bisect_right(starts, i) - 1)] if starts else -1
                place = places[part.pages[content.page].number]  # type: ignore[index]
                first[at] = min(place, first.get(at, place))
            top += [(first.get(i), ref) for i, ref in zip(highest, refs)]
        nums = tags.parent_entries()
        ids = tags.new_ids()
        if ids:
            self._add_ids(edit, ids)
        edit.add_entries("RoleMap", tags.new_roles())
        edit.add_entries("ClassMap", tags.new_classes())
        spaces = tags.new_spaces()
        if spaces:
            old = self.current(edit.tree.get("Namespaces"))
            edit.tree["Namespaces"] = PdfArray([*(old if isinstance(old, PdfArray) else ()), *spaces])
        return top, nums

    def _add_ids(self, edit: "TreeEdit", ids: dict[str, PdfReference]) -> None:
        """Add to the tree of the elements' IDs, which becomes one node."""
        count = 0

        def step() -> None:
            nonlocal count
            count += 1
            if count > _MAX_NODES:
                raise PdfSyntaxError(f"the name tree has more than {_MAX_NODES} nodes: too many to add to")

        entry = edit.tree.get("IDTree")
        pairs = [(key.value, value) for old, value in tree_pairs(self.current, entry, "Names", step)
                 if isinstance(key := self.current(old), PdfString)]
        pairs += [(name.encode("latin-1"), ref) for name, ref in ids.items()]
        pairs.sort(key=lambda pair: pair[0])
        edit.tree["IDTree"] = self.writer.add({"Names": [
            item for name, value in pairs for item in (PdfString(name), value)]})

    def marks(self, catalog: PdfDictionary) -> PdfDictionary | None:
        """The mark information dictionary (14.7.1) with what is true of the inserted elements too, if that is new."""
        assert self.tags is not None
        old = self.current(catalog.get("MarkInfo"))
        new = PdfDictionary(old) if isinstance(old, PdfDictionary) else PdfDictionary()
        for key in ("Suspects", "UserProperties"):
            if any(source.tree.flag(key) for source in self.tags.sources.values()):
                new[key] = PdfBoolean(True)
        return new if new != (old if isinstance(old, PdfDictionary) else PdfDictionary()) else None

    def layers(self) -> Settings | None:
        """What the layers that were copied need in the document's configuration, when all else is copied."""
        return copied_settings(self.copiers.values(), self.reader._layer_tree().config_intents)

    # -- the outline ------------------------------------------------------------

    def write_outline(self, catalog_ref: PdfReference, put: Callable[[PdfReference, PdfObject], None]) -> None:
        """Add the bookmarks of the inserted pages, those of each call together: after the last bookmark at the top
        of the outline that opens a page before them, or before all."""
        calls: dict[int, tuple[Insertion, dict[int, int]]] = {}
        for place, _, insertion, index in self.pages:
            if insertion.bookmarks:
                calls.setdefault(id(insertion), (insertion, {}))[1].setdefault(index, place)
        read: dict[int, list[OutlineItem]] = {}
        groups: list[tuple[int, list[OutlineItem]]] = []
        for insertion, places in calls.values():
            source = insertion.reader
            if id(source) not in read:
                read[id(source)] = source.outline()
            items = _renumber(read[id(source)], places)
            if items:
                groups.append((min(places.values()), items))
        if not groups:
            return
        groups.sort(key=lambda group: group[0])
        catalog = self.current(catalog_ref)
        assert isinstance(catalog, PdfDictionary)
        entry = catalog.get("Outlines")
        old = self.current(entry)
        root = PdfDictionary(old) if isinstance(old, PdfDictionary) else PdfDictionary({"Type": PdfName("Outlines")})
        if isinstance(entry, PdfReference) and isinstance(old, PdfDictionary):
            root_ref = entry
        else:
            root_ref = self.writer.reserve()
            catalog = PdfDictionary(catalog)
            catalog["Outlines"] = root_ref
            put(catalog_ref, catalog)
        existing, starts = self._top_bookmarks(root)
        gaps: dict[int, list[OutlineItem]] = {}
        for place, items in groups:
            before = bisect_right(starts, place)
            gaps.setdefault(before, []).extend(items)
        targets = {place: target for place, target, _, _ in self.pages}
        shown = 0
        for at, items in gaps.items():
            before_ref = existing[at - 1] if at else None
            after_ref = existing[at] if at < len(existing) else None
            refs, count = _write_outline_items(
                self.writer, items, lambda item: _destination(targets[item.page], item.top), root_ref, before_ref, after_ref)
            shown += count
            for ref, key, value in ((before_ref, "Next", refs[0]), (after_ref, "Prev", refs[-1])):
                if ref is not None:
                    neighbour = PdfDictionary(self.current(ref))  # type: ignore[arg-type]
                    neighbour[key] = value
                    put(ref, neighbour)
            if before_ref is None:
                root["First"] = refs[0]
            if after_ref is None:
                root["Last"] = refs[-1]
        number = self.current(root.get("Count"))
        root["Count"] = PdfInteger(shown + (
            number.value if isinstance(number, PdfInteger) and 0 < number.value < 2**31 else len(existing)))
        put(root_ref, root)

    def _top_bookmarks(self, root: PdfDictionary) -> tuple[list[PdfReference], list[int]]:
        """The bookmarks at the top of the outline, and for each the last place of a page that it or one before it
        opens (-1 if there is none)."""
        found: list[PdfReference] = []
        last: list[int] = []
        destinations = _OutlineReader(self.reader)
        places = {index: place for place, index in self.kept.items()}
        seen: set[int] = set()
        item = root.get("First")
        while isinstance(item, PdfReference) and item.number not in seen and len(found) < MAX_ITEMS:
            seen.add(item.number)
            d = self.current(item)
            if not isinstance(d, PdfDictionary):
                break
            page = destinations._destination(d)[0]
            place = places.get(page, -1) if page is not None else -1
            found.append(item)
            last.append(max(place, last[-1]) if last else place)
            item = d.get("Next")
        return found, last
