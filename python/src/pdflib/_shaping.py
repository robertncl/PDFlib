"""Drawing a line of text that needs more than one glyph after another.

Text with letters written right to left or joined, or with combining marks, is
shaped as the Unicode Standard and the OpenType specification describe:

- the bidirectional algorithm gives the order of the line (see ``_unicode``);
- cursive letters, such as Arabic, get the form their neighbors call for (The
  Unicode Standard, 9.2: the ``isol``, ``fina``, ``medi`` and ``init`` features);
- scripts written in syllables, such as Devanagari, are put in the order they are
  drawn (see ``_syllables``);
- all GSUB lookup types apply, for the features ``ccmp``, ``locl``, ``rlig``,
  ``calt``, ``rclt``, ``liga`` and ``clig``, with lookup flags and the GDEF table;
- all GPOS lookup types apply, for ``kern``, ``mark``, ``mkmk``, ``curs``,
  ``dist``, ``abvm`` and ``blwm``.

A font is not trusted. Reads are bounds-checked, tables are read when a glyph
first needs them, and the work for a run of text is limited: a table that is
damaged, or asks for more, is left out, and the text drawn without it.
"""

from __future__ import annotations

import copy
import struct
import threading
from typing import TYPE_CHECKING, Callable

from . import _unicode as u
from ._layout import _ClassDef, _Coverage
from ._syllables import characters, is_syllabic, joined, new_tag, shape, syllables

if TYPE_CHECKING:
    from .content import ContentBuilder
    from .fonts import StandardFont
    from .truetype import TrueTypeFont, _Reader

#: Held while a run is shaped: a font's layout tables hold the run, and threads may share the font.
_SHAPING = threading.Lock()

_BASE_GLYPH, _LIGATURE_GLYPH, _MARK_GLYPH = 1, 2, 3
_MAX_NESTING = 6
_ZWNJ = 0x200C

#: Before the text of a glyph that is only a part of what draws it.
PART = "\0"

# Marks that are drawn nearest to the letter (UTR #53): hamzas and small letters.
_NEAREST = {0x0654, 0x0655, 0x0658, 0x06DC, 0x06E3, 0x06E7, 0x06E8, 0x08CA, 0x08CB, 0x08CD, 0x08CE, 0x08CF, 0x08D3,
            0x08F3}

# Places of Hebrew points, by combining class: shin and sin dots, dagesh, rafe and holam before the vowels
# below, of which patah and qamats come first.
_HEBREW_ORDER = {24: 1, 25: 2, 21: 3, 23: 4, 19: 5, 17: 6, 18: 7}

_FORMS = (b"isol", b"fina", b"medi", b"init")
_CURSIVE_STAGES = ((b"ccmp", b"locl"), (b"isol",), (b"fina",), (b"medi",), (b"init",), (b"rlig",), (b"calt", b"rclt"),
                   (b"liga", b"clig"))
_STAGES = ((b"ccmp", b"locl", b"rlig", b"calt", b"rclt", b"liga", b"clig"),)
_POSITIONING = (b"kern", b"mark", b"mkmk", b"curs", b"dist", b"abvm", b"blwm")


def _error(message: str) -> Exception:
    from .truetype import FontFormatError
    return FontFormatError(message)


class _Glyph:
    """A glyph of a run of text, in logical order."""

    __slots__ = ("glyph", "text", "kind", "form", "split", "ligature", "component", "part", "sequence",
                 "x", "y", "advance", "on", "chain", "chain_y", "followed", "start", "end",
                 "kind_of", "char", "syllable", "place", "mask", "ligated", "multiplied", "hidden")

    def __init__(self, glyph: int, text: str, kind: int, form: bytes, split: bool, start: int, end: int) -> None:
        self.glyph = glyph
        self.text = text  # what it stands for; empty for all but the first glyph of a character
        self.start, self.end = start, end  # the characters of the run it stands for, a part of them or all
        self.kind = kind  # its class in the GDEF table
        self.form = form  # the feature for its joining form, or empty
        self.split = split  # after a zero width non-joiner: not to be in a ligature with what is before
        self.ligature = 0  # number of the ligature it is, or is a mark on
        self.component = 0  # for a mark on a ligature, the component it is on, from 1; for a ligature, 0
        self.part = 0  # its place among the glyphs that replaced one glyph
        self.sequence = 0  # number of that replacement
        self.x = self.y = self.advance = 0  # in font units
        self.on: _Glyph | None = None  # the glyph a mark is placed on: x and y are from its origin
        self.chain: _Glyph | None = None  # the glyph whose height a cursive connection follows, by chain_y
        self.chain_y = 0
        self.followed = False  # whether a chain leads here
        # For scripts written in syllables, see _syllables: what its character is, that character, its
        # syllable, its place there, the features it is for, whether a ligature or a multiple
        # substitution made it, and whether it is only there to control the shaping.
        self.kind_of = self.char = self.syllable = self.place = self.mask = 0
        self.ligated = self.multiplied = self.hidden = False


class _Lookup:
    __slots__ = ("flag", "mark_set", "kind", "subtables", "candidates")

    def __init__(self, flag: int, mark_set: int, kind: int, subtables: list[int]) -> None:
        self.flag, self.mark_set, self.kind, self.subtables = flag, mark_set, kind, subtables
        self.candidates: dict[int, list[tuple[int, int]]] = {}  # glyph -> (subtable, coverage index)


class GlyphClasses:
    """The GDEF table: classes of glyphs, and sets of marks."""

    def __init__(self, r: "_Reader | None") -> None:
        self._r = r
        self.classes: _ClassDef | None = None
        self.attachment: _ClassDef | None = None
        self._sets = 0
        self._set_cache: dict[int, _Coverage | None] = {}
        if r is None or r.u16(0) != 1:
            return
        if r.u16(4):
            self.classes = _ClassDef(r, r.u16(4))
        if r.u16(10):
            self.attachment = _ClassDef(r, r.u16(10))
        if r.u16(2) >= 2:
            self._sets = r.u16(12)

    def in_set(self, index: int, glyph: int) -> bool:
        if index not in self._set_cache:
            r, at = self._r, self._sets
            found = None
            if at and r is not None and index < r.u16(at + 2):
                found = _Coverage(r, at + r.u32(at + 4 + 4 * index))
            self._set_cache[index] = found
        marks = self._set_cache[index]
        return marks is not None and marks.index(glyph) >= 0


class _Table:
    """What GSUB and GPOS have in common: features, lookups, and contextual lookups."""

    extension = context = chained = 0  # the lookup types that are these

    def __init__(self, r: "_Reader | None", classes: GlyphClasses, num_glyphs: int) -> None:
        self._r = r if r is not None and r.u16(0) == 1 else None
        self._gdef = classes
        self._num_glyphs = num_glyphs
        self._coverages: dict[int, _Coverage] = {}
        self._class_defs: dict[int, _ClassDef] = {}
        self.damaged = False  # it is not used any more
        self._lookups: dict[int, _Lookup] = {}
        self._features: dict[str, dict[bytes, list[int]]] = {}
        # The run being shaped
        self._run: list[_Glyph] = []
        self._work = 0
        self._form = b""
        self._bit = 0  # only glyphs with it in their mask
        self._inside = False  # only within a syllable
        self._old: set[str] = set()  # newer script tags the font has only the older one of
        self._numbers = 0

    # -- reading ----------------------------------------------------------------

    def _coverage(self, at: int) -> _Coverage:
        found = self._coverages.get(at)
        if found is None:
            found = self._coverages[at] = _Coverage(self._r, at)  # type: ignore[arg-type]
        return found

    def _class_def(self, at: int) -> _ClassDef:
        found = self._class_defs.get(at)
        if found is None:
            found = self._class_defs[at] = _ClassDef(self._r, at)  # type: ignore[arg-type]
        return found

    def features(self, script: str) -> dict[bytes, list[int]]:
        """The lookups of each feature for a script (its default language)."""
        found = self._features.get(script)
        if found is None:
            found = self._features[script] = self._read_features(script)
        return found

    def _read_features(self, script: str) -> dict[bytes, list[int]]:
        r = self._r
        out: dict[bytes, list[int]] = {}
        if r is None:
            return out
        script_list, feature_list = r.u16(4), r.u16(6)
        scripts: dict[bytes, int] = {}
        for i in range(r.u16(script_list)):
            scripts.setdefault(r.bytes(script_list + 2 + 6 * i, 4), script_list + r.u16(script_list + 6 + 6 * i))
        new = new_tag(script)
        if new != script and new.encode("ascii") not in scripts and script.encode("ascii") in scripts:
            self._old.add(new)
        for tag in (new.encode("ascii"), script.encode("ascii"), b"DFLT", b"dflt", b"latn"):
            if tag in scripts:
                at = scripts[tag]
                break
        else:
            return out
        if r.u16(at) == 0:
            return out
        at += r.u16(at)
        indexes = [r.u16(at + 6 + 2 * k) for k in range(r.take(r.u16(at + 4)))]
        required = r.u16(at + 2)
        if required != 0xFFFF:
            indexes.append(required)
        count = r.u16(feature_list)
        seen: set[int] = set()
        for f in indexes:
            if f >= count or f in seen:
                continue
            seen.add(f)
            feature = feature_list + r.u16(feature_list + 6 + 6 * f)
            lookups = [r.u16(feature + 4 + 2 * k) for k in range(r.take(r.u16(feature + 2)))]
            tag = r.bytes(feature_list + 2 + 6 * f, 4)
            if f == required and tag not in _KNOWN:
                tag = b"ccmp" if self.extension == 7 else b"dist"  # always applied
            out.setdefault(tag, []).extend(lookups)
        return out

    def _lookup(self, index: int) -> _Lookup | None:
        found = self._lookups.get(index)
        if found is not None:
            return found
        r = self._r
        lookups = r.u16(8)  # type: ignore[union-attr]
        if index >= r.u16(lookups):  # type: ignore[union-attr]
            return None
        at = lookups + r.u16(lookups + 2 + 2 * index)  # type: ignore[union-attr]
        kind, flag, count = r.u16(at), r.u16(at + 2), r.take(r.u16(at + 4))  # type: ignore[union-attr]
        subtables = [at + r.u16(at + 6 + 2 * k) for k in range(count)]  # type: ignore[union-attr]
        mark_set = r.u16(at + 6 + 2 * count) if flag & 0x10 else 0  # type: ignore[union-attr]
        if kind == self.extension:
            for k, sub in enumerate(subtables):
                actual = r.u16(sub + 2)  # type: ignore[union-attr]
                if r.u16(sub) != 1 or actual == self.extension or k and actual != kind:  # type: ignore[union-attr]
                    raise _error("a layout table's extension subtables do not agree")
                kind = actual
                subtables[k] = sub + r.u32(sub + 4)  # type: ignore[union-attr]
        found = self._lookups[index] = _Lookup(flag, mark_set, kind, subtables)
        return found

    def _candidates(self, lookup: _Lookup, glyph: int) -> list[tuple[int, int]]:
        """The subtables of a lookup that cover ``glyph``."""
        found = lookup.candidates.get(glyph)
        if found is None:
            r = self._r
            found = []
            self._step(len(lookup.subtables))
            for at in lookup.subtables:
                offset = at + 2
                if lookup.kind in (self.context, self.chained) and r.u16(at) == 3:  # type: ignore[union-attr]
                    if lookup.kind == self.context:
                        offset = at + 6
                    else:
                        offset = at + 4 + 2 * r.u16(at + 2) + 2  # type: ignore[union-attr]
                index = self._coverage(at + r.u16(offset)).index(glyph)  # type: ignore[union-attr]
                if index >= 0:
                    found.append((at, index))
            lookup.candidates[glyph] = found
        return found

    # -- applying lookups ----------------------------------------------------------

    def _begin(self, run: list[_Glyph]) -> None:
        self._run = run
        self._work = 65536 + 4096 * len(run)
        self._form = b""

    def _step(self, count: int = 1) -> None:
        self._work -= count
        if self._work < 0:
            raise _error("the font's layout tables take too much work")

    def _apply_lookups(self, chosen: dict[int, bytes]) -> None:
        """Apply lookups, in order, over the run; each to the glyphs with its form, if it has one."""
        for index in sorted(chosen):
            lookup = self._lookup(index)
            if lookup is None:
                continue
            self._form = chosen[index]
            run = self._run
            if lookup.kind == 8 and self.extension == 7:  # reverse chaining: from the end
                for i in range(len(run) - 1, -1, -1):
                    self._step()
                    if self._takes(i) and not self._skips(lookup, i):
                        self._apply(lookup, i, 0)
                continue
            i = 0
            while i < len(run):
                self._step()
                after = self._apply(lookup, i, 0) if self._takes(i) and not self._skips(lookup, i) else -1
                i = after if after >= 0 else i + 1

    def _takes(self, i: int) -> bool:
        g = self._run[i]
        return (not self._form or g.form == self._form) and (not self._bit or g.mask & self._bit != 0)

    def _skips(self, lookup: _Lookup, i: int) -> bool:
        """Whether the lookup's flags say to pass over glyph ``i``."""
        flag = lookup.flag
        if not flag & 0xFF1E:
            return False
        g = self._run[i]
        if g.kind == _BASE_GLYPH:
            return bool(flag & 2)
        if g.kind == _LIGATURE_GLYPH:
            return bool(flag & 4)
        if g.kind != _MARK_GLYPH:
            return False
        if flag & 8:
            return True
        if flag & 0x10:
            return not self._gdef.in_set(lookup.mark_set, g.glyph)
        if flag & 0xFF00:
            attachment = self._gdef.attachment
            return attachment is None or attachment.of(g.glyph) != flag >> 8
        return False

    def _next(self, lookup: _Lookup, i: int) -> int:
        syllable = self._run[i].syllable
        i += 1
        while i < len(self._run):
            self._step()
            if self._inside and self._run[i].syllable != syllable:
                return -1
            if not self._skips(lookup, i):
                return i
            i += 1
        return -1

    def _previous(self, lookup: _Lookup, i: int) -> int:
        syllable = self._run[i].syllable
        i -= 1
        while i >= 0:
            self._step()
            if self._inside and self._run[i].syllable != syllable:
                return -1
            if not self._skips(lookup, i):
                return i
            i -= 1
        return -1

    def _apply(self, lookup: _Lookup, i: int, depth: int) -> int:
        """Apply a lookup at glyph ``i``: where to go on, or -1 if it does not apply."""
        for at, index in self._candidates(lookup, self._run[i].glyph):
            self._step()
            if lookup.kind == self.context:
                after = self._context(lookup, at, index, i, depth)
            elif lookup.kind == self.chained:
                after = self._chained(lookup, at, index, i, depth)
            else:
                after = self._subtable(lookup, at, index, i)
            if after >= 0:
                return after
        return -1

    def _subtable(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        raise NotImplementedError

    # Contextual lookups: ``test`` is given a number from the font and a glyph.

    def _input(self, lookup: _Lookup, i: int, at: int, count: int, test: Callable[[int, int], bool]) -> list[int] | None:
        """The places of an input sequence: glyph ``i`` and ``count`` - 1 others, described from ``at``."""
        places = [i]
        first = self._run[i]
        for k in range(count - 1):
            i = self._next(lookup, i)
            if i < 0 or not self._takes(i) or not test(self._r.u16(at + 2 * k), self._run[i].glyph):  # type: ignore[union-attr]
                return None
            g = self._run[i]
            if first.ligature and first.component:  # marks on different parts of a ligature have nothing in common
                if g.ligature != first.ligature or g.component != first.component:
                    return None
            elif g.ligature and g.component and g.ligature != first.ligature:
                return None
            places.append(i)
        return places

    def _around(self, lookup: _Lookup, i: int, at: int, count: int, test: Callable[[int, int], bool],
                step: Callable[[_Lookup, int], int]) -> bool:
        for k in range(count):
            while True:
                i = step(lookup, i)
                if i < 0:
                    return False
                if test(self._r.u16(at + 2 * k), self._run[i].glyph):  # type: ignore[union-attr]
                    break
                if not self._run[i].hidden:
                    return False
        return True

    def _context(self, lookup: _Lookup, at: int, index: int, i: int, depth: int) -> int:
        r = self._r
        assert r is not None
        form = r.u16(at)
        if form == 3:
            count, records = r.u16(at + 2), r.u16(at + 4)
            places = self._input(lookup, i, at + 8, count, lambda v, g: self._coverage(at + v).index(g) >= 0)
            return -1 if places is None or not count else self._nested(places, at + 6 + 2 * count, records, depth)
        if form == 1:
            sets, test = at + 4, _same
        elif form == 2:
            classes = self._class_def(at + r.u16(at + 4))
            index = classes.of(self._run[i].glyph)
            sets, test = at + 6, lambda v, g: classes.of(g) == v
        else:
            raise _error(f"unknown context format {form}")
        if index >= r.u16(sets) or r.u16(sets + 2 + 2 * index) == 0:
            return -1
        rules = at + r.u16(sets + 2 + 2 * index)
        for k in range(r.u16(rules)):
            self._step()
            rule = rules + r.u16(rules + 2 + 2 * k)
            count, records = r.u16(rule), r.u16(rule + 2)
            if not count:
                continue
            places = self._input(lookup, i, rule + 4, count, test)
            if places is not None:
                return self._nested(places, rule + 2 + 2 * count, records, depth)
        return -1

    def _chained(self, lookup: _Lookup, at: int, index: int, i: int, depth: int) -> int:
        r = self._r
        assert r is not None
        form = r.u16(at)
        if form == 3:
            def test(v: int, g: int) -> bool:
                return self._coverage(at + v).index(g) >= 0
            return self._chain_rule(lookup, at + 2, i, depth, (test, test, test), 1)
        if form == 1:
            sets, tests = at + 4, (_same, _same, _same)
        elif form == 2:
            before, inside, behind = (self._class_def(at + r.u16(at + k)) for k in (4, 6, 8))
            index = inside.of(self._run[i].glyph)
            sets = at + 10
            tests = (lambda v, g: before.of(g) == v, lambda v, g: inside.of(g) == v, lambda v, g: behind.of(g) == v)
        else:
            raise _error(f"unknown chained context format {form}")
        if index >= r.u16(sets) or r.u16(sets + 2 + 2 * index) == 0:
            return -1
        rules = at + r.u16(sets + 2 + 2 * index)
        for k in range(r.u16(rules)):
            self._step()
            after = self._chain_rule(lookup, rules + r.u16(rules + 2 + 2 * k), i, depth, tests, 0)
            if after >= 0:
                return after
        return -1

    def _chain_rule(self, lookup: _Lookup, at: int, i: int, depth: int,
                    tests: tuple[Callable[[int, int], bool], ...], first: int) -> int:
        """A rule: glyphs before, the input (its first glyph too if ``first`` is 1), glyphs after, and what to do."""
        r = self._r
        assert r is not None
        before = r.u16(at)
        inside = at + 2 + 2 * before
        count = r.u16(inside)
        if not count:
            return -1
        behind = inside + 2 + 2 * (count - 1 + first)
        after = r.u16(behind)
        places = self._input(lookup, i, inside + 2 + 2 * first, count, tests[1])
        if places is None or not self._around(lookup, i, at + 2, before, tests[0], self._previous) \
                or not self._around(lookup, places[-1], behind + 2, after, tests[2], self._next):
            return -1
        actions = behind + 2 + 2 * after
        return self._nested(places, actions + 2, r.u16(actions), depth)

    def _nested(self, places: list[int], at: int, records: int, depth: int) -> int:
        """Apply the lookups of a contextual rule at places of its input."""
        r = self._r
        assert r is not None
        end = places[-1] + 1
        if depth >= _MAX_NESTING:
            return end
        for k in range(records):
            self._step()
            which, index = r.u16(at + 4 * k), r.u16(at + 4 * k + 2)
            if which >= len(places) or places[which] >= len(self._run):
                continue
            lookup = self._lookup(index)
            if lookup is None:
                continue
            length = len(self._run)
            self._apply(lookup, places[which], depth + 1)
            change = len(self._run) - length
            if change == 0:
                continue
            end = max(end + change, places[which])
            if change > 0:  # the new glyphs come after the one they replace part of
                at_place = places[which]
                places[which + 1:] = [at_place + n for n in range(1, change + 1)] + [p + change for p in places[which + 1:]]
            else:
                places[which + 1:] = [p + change for p in places[which + 1 - change:]]
        return end


def _same(value: int, glyph: int) -> bool:
    return value == glyph


class Substitutions(_Table):
    """The GSUB table."""

    extension, context, chained = 7, 5, 6

    def __init__(self, r: "_Reader | None", classes: GlyphClasses, num_glyphs: int) -> None:
        super().__init__(r, classes, num_glyphs)
        self._now: dict[bytes, list[int]] = {}  # the features of the script being shaped
        self._made: dict[tuple, bool] = {}
        self._longest = 0

    def apply(self, run: list[_Glyph], script: str, cursive: bool, ligatures: bool) -> list[_Glyph]:
        """Replace glyphs of a run; the glyphs that draw it."""
        features = self.features(script)
        self._begin(run)
        self._longest = 1024 + 32 * len(run)
        for stage in _CURSIVE_STAGES if cursive else _STAGES:
            chosen: dict[int, bytes] = {}
            for tag in stage:
                if ligatures or tag not in (b"liga", b"clig"):
                    for index in features.get(tag, ()):
                        chosen[index] = tag if tag in _FORMS else b""
            self._apply_lookups(chosen)
        return self._run

    # For scripts written in syllables

    def has_old_tag(self, tag: str) -> bool:
        """Whether the font follows the older specification of the script with (newer) tag ``tag``."""
        return tag in self._old

    def begin(self, run: list[_Glyph]) -> None:
        self._begin(run)
        self._longest = 1024 + 32 * len(run)

    def use(self, script: str) -> None:
        self._now = self.features(script)

    def stage(self, tags: list[tuple[bytes, int]], inside: bool, free: list[tuple[bytes, int]] | None = None) -> None:
        """Apply features, each to the glyphs with a bit in their mask (0: to all), together: in the
        order of their lookups. ``inside`` a syllable, but for those that are ``free``."""
        chosen: dict[int, tuple[int, bool]] = {}
        for features, within in ((tags, inside), (free or [], False)):
            for tag, bit in features:
                for index in self._now.get(tag, ()):
                    old = chosen.get(index)
                    chosen[index] = (bit, within) if old is None else (bit | old[0] if bit and old[0] else 0, within and old[1])
        for index in sorted(chosen):
            self._bit, self._inside = chosen[index]
            self._apply_lookups({index: b""})
        self._bit, self._inside = 0, False

    def end(self) -> list[_Glyph]:
        """The glyphs, without those that only controlled the shaping."""
        out: list[_Glyph] = []
        for g in self._run:
            if g.hidden:
                if out:
                    out[-1].end = max(out[-1].end, g.end)
            else:
                out.append(g)
        return out

    def makes(self, tag: bytes, glyphs: list[int]) -> bool:
        """Whether a feature replaces these glyphs, with nothing around them."""
        lookups = self._now.get(tag)
        if not lookups:
            return False
        key = (tag, *glyphs)
        found = self._made.get(key)
        if found is None:
            run, self._run = self._run, []
            found = False
            for index in lookups:
                lookup = self._lookup(index)
                self._run = [_Glyph(g, "", _BASE_GLYPH, b"", False, 0, 0) for g in glyphs]
                for g in self._run:
                    self._set(g, g.glyph)
                if lookup is not None and not self._skips(lookup, 0) \
                        and self._apply(lookup, 0, 0) == len(self._run):
                    found = True
                    break
            self._run = run
            self._made[key] = found
        return found

    def _classify(self, g: _Glyph, c: int) -> None:
        """The class of a glyph as the character map gives it."""
        if self._gdef.classes is not None:
            g.kind = self._gdef.classes.of(g.glyph)
        else:
            g.kind = _MARK_GLYPH if u.combining_class(c) or u.bidi_class(c) == u.NSM else _BASE_GLYPH

    def _set(self, g: _Glyph, glyph: int) -> None:
        g.glyph = glyph
        if self._gdef.classes is not None:
            g.kind = self._gdef.classes.of(glyph)

    def _subtable(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        g = run[i]
        kind, form = lookup.kind, r.u16(at)
        if kind == 1:
            if form == 1:
                new = (g.glyph + r.u16(at + 4)) & 0xFFFF
            elif form == 2 and index < r.u16(at + 4):
                new = r.u16(at + 6 + 2 * index)
            else:
                return -1
            if new >= self._num_glyphs:
                return -1
            self._set(g, new)
            return i + 1
        if kind in (2, 3):
            if form != 1 or index >= r.u16(at + 4):
                return -1
            sequence = at + r.u16(at + 6 + 2 * index)
            count = r.u16(sequence)
            if kind == 3:
                if not count:
                    return -1
                count = 1  # the first alternate
            if len(run) + count > self._longest:  # before they are read: subtables can share a long sequence
                return -1
            self._step(count)
            return self._multiple(i, [r.u16(sequence + 2 + 2 * k) for k in range(count)])
        if kind == 4:
            return self._ligature(lookup, at, index, i) if form == 1 else -1
        if kind == 8:
            return self._reverse(lookup, at, index, i) if form == 1 else -1
        return -1

    def _multiple(self, i: int, glyphs: list[int]) -> int:
        run = self._run
        g = run[i]
        if any(new >= self._num_glyphs for new in glyphs):
            return -1
        if not glyphs:
            if i + 1 < len(run):
                run[i + 1].text = g.text + run[i + 1].text
                run[i + 1].start = min(g.start, run[i + 1].start)
            elif i:
                run[i - 1].text += g.text
                run[i - 1].end = max(g.end, run[i - 1].end)
            del run[i]
            return i
        self._set(g, glyphs[0])
        if len(glyphs) > 1:
            self._numbers += 1
            more = []
            for k, new in enumerate(glyphs[1:]):
                part = _Glyph(new, "", g.kind, g.form, False, g.start, g.end)
                self._set(part, new)
                part.ligature, part.component = g.ligature, g.component
                part.part, part.sequence = k + 1, self._numbers
                part.kind_of, part.char, part.syllable = g.kind_of, g.char, g.syllable
                part.place, part.mask = g.place, g.mask
                part.ligated, part.multiplied, part.hidden = g.ligated, True, g.hidden
                more.append(part)
            g.part, g.sequence = 0, self._numbers
            g.multiplied = True
            run[i + 1:i + 1] = more
        return i + len(glyphs)

    def _ligature(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        if index >= r.u16(at + 4):
            return -1
        ligatures = at + r.u16(at + 6 + 2 * index)
        for k in range(r.u16(ligatures)):
            self._step()
            ligature = ligatures + r.u16(ligatures + 2 + 2 * k)
            new, count = r.u16(ligature), r.u16(ligature + 2)
            if new >= self._num_glyphs or not count:
                continue
            places = self._input(lookup, i, ligature + 4, count, _same)
            if places is None or any(run[p].split for p in range(i + 1, places[-1] + 1)):
                continue
            self._join(places, new)
            return i + 1 + (places[-1] - i) - (count - 1)
        return -1

    def _join(self, places: list[int], new: int) -> None:
        """Make the glyphs at ``places`` one; the marks between and after them note the part they are on."""
        run = self._run
        first = run[places[0]]
        if len(places) > 1:
            marks = all(run[p].kind == _MARK_GLYPH for p in places)
            if marks:  # marks that make one mark: it stays on what the first was on
                number, component = first.ligature, first.component
            else:
                self._numbers += 1
                number, component = self._numbers, 0
                parts = 0  # components so far
                for k, p in enumerate(places):
                    g = run[p]
                    old, size = g.ligature, _components(g)
                    end = places[k + 1] if k + 1 < len(places) else len(run)
                    for q in range(p + 1, end):
                        mark = run[q]
                        if mark.kind != _MARK_GLYPH or k + 1 == len(places) and not (old and mark.ligature == old):
                            if k + 1 == len(places):
                                break
                            continue
                        on = mark.component if old and mark.ligature == old and mark.component else size
                        mark.ligature, mark.component = number, parts + min(on, size)
                    parts += size
                first.part = -parts  # a ligature of this many components
            first.text = "".join(run[p].text for p in places)
            first.start, first.end = min(run[p].start for p in places), max(run[p].end for p in places)
            for p in reversed(places[1:]):
                del run[p]
            first.ligature, first.component = number, component
            first.ligated, first.multiplied, first.hidden = True, False, False
            if self._gdef.classes is None and not marks:
                first.kind = _LIGATURE_GLYPH
        self._set(first, new)

    def _reverse(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        r = self._r
        assert r is not None

        def test(v: int, g: int) -> bool:
            return self._coverage(at + v).index(g) >= 0

        before = r.u16(at + 4)
        behind = at + 6 + 2 * before
        after = r.u16(behind)
        glyphs = behind + 2 + 2 * after
        if index >= r.u16(glyphs) or not self._around(lookup, i, at + 6, before, test, self._previous) \
                or not self._around(lookup, i, behind + 2, after, test, self._next):
            return -1
        new = r.u16(glyphs + 2 + 2 * index)
        if new >= self._num_glyphs:
            return -1
        self._set(self._run[i], new)
        return i + 1


def _components(g: _Glyph) -> int:
    return -g.part if g.part < 0 else 1


class Positions(_Table):
    """The GPOS table."""

    extension, context, chained = 9, 7, 8

    def apply(self, run: list[_Glyph], script: str, rtl: bool, kerning: bool) -> None:
        features = self.features(script)
        self._begin(run)
        self._rtl = rtl
        chosen = {index: b"" for tag in _POSITIONING if kerning or tag != b"kern" for index in features.get(tag, ())}
        self._apply_lookups(chosen)

    def _value(self, g: _Glyph, at: int, form: int) -> None:
        """Move a glyph by a value record."""
        r = self._r
        assert r is not None
        if form & 1:
            g.x += r.i16(at)
            at += 2
        if form & 2:
            g.y += r.i16(at)
            at += 2
        if form & 4:
            g.advance += r.i16(at)

    def _anchor(self, at: int) -> tuple[int, int]:
        r = self._r
        assert r is not None
        if not 1 <= r.u16(at) <= 3:
            raise _error("unknown anchor format")
        return r.i16(at + 2), r.i16(at + 4)

    def _subtable(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        kind, form = lookup.kind, r.u16(at)
        if kind == 1:
            values = r.u16(at + 4)
            if form == 1:
                self._value(run[i], at + 6, values)
            elif form == 2 and index < r.u16(at + 6):
                self._value(run[i], at + 8 + index * 2 * _bits(values), values)
            else:
                return -1
            return i + 1
        if kind == 2:
            return self._pair(lookup, at, index, i, form)
        if form != 1:
            return -1
        if kind == 3:
            return self._cursive(lookup, at, index, i)
        if kind == 4:
            return self._mark_to_base(at, index, i)
        if kind == 5:
            return self._mark_to_ligature(at, index, i)
        if kind == 6:
            return self._mark_to_mark(lookup, at, index, i)
        return -1

    def _pair(self, lookup: _Lookup, at: int, index: int, i: int, form: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        j = self._next(lookup, i)
        if j < 0:
            return -1
        first, second = r.u16(at + 4), r.u16(at + 6)
        size1, size2 = 2 * _bits(first), 2 * _bits(second)
        glyph = run[j].glyph
        if form == 1:
            if index >= r.u16(at + 8):
                return -1
            pairs = at + r.u16(at + 10 + 2 * index)
            size = 2 + size1 + size2
            low, high = 0, r.u16(pairs) - 1
            while low <= high:
                middle = (low + high) // 2
                record = pairs + 2 + size * middle
                found = r.u16(record)
                if found < glyph:
                    low = middle + 1
                elif found > glyph:
                    high = middle - 1
                else:
                    break
            else:
                return -1
            values = record + 2
        elif form == 2:
            class1 = self._class_def(at + r.u16(at + 8)).of(run[i].glyph)
            class2 = self._class_def(at + r.u16(at + 10)).of(glyph)
            count1, count2 = r.u16(at + 12), r.u16(at + 14)
            if class1 >= count1 or class2 >= count2:
                return -1
            values = at + 16 + (size1 + size2) * (class1 * count2 + class2)
        else:
            return -1
        self._value(run[i], values, first)
        self._value(run[j], values + size1, second)
        return j + 1 if second else j

    def _cursive(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        """Connect the exit of the glyph before to the entry of glyph ``i``."""
        r, run = self._r, self._run
        assert r is not None
        if index >= r.u16(at + 4) or r.u16(at + 6 + 4 * index) == 0:
            return -1
        j = self._previous(lookup, i)
        if j < 0:
            return -1
        before = self._coverage(at + r.u16(at + 2)).index(run[j].glyph)
        if before < 0 or before >= r.u16(at + 4) or r.u16(at + 8 + 4 * before) == 0:
            return -1
        exit_x, exit_y = self._anchor(at + r.u16(at + 8 + 4 * before))
        entry_x, entry_y = self._anchor(at + r.u16(at + 6 + 4 * index))
        first, second = run[j], run[i]
        if self._rtl:
            move = exit_x + first.x
            first.advance -= move
            first.x -= move
            second.advance = entry_x + second.x
        else:
            first.advance = exit_x + first.x
            move = entry_x + second.x
            second.advance -= move
            second.x -= move
        # Which of the two keeps its height depends on the lookup's flag.
        if lookup.flag & 1:
            child, parent, rise = first, second, entry_y - exit_y
        else:
            child, parent, rise = second, first, exit_y - entry_y
        self._hang(child, parent, rise)
        return i + 1

    def _hang(self, child: _Glyph, parent: _Glyph, rise: int) -> None:
        """Make ``child`` follow the height of ``parent``; what it followed before now follows it."""
        ahead = parent.chain if child.followed else None
        while ahead is not None and ahead is not child:
            self._step()
            ahead = ahead.chain
        if ahead is child and parent.chain is not child:
            return  # it would follow itself
        node, new_parent, new_rise = child, parent, rise
        while node is not None:
            self._step()
            old_parent, old_rise = node.chain, node.chain_y
            node.chain, node.chain_y = new_parent, new_rise
            new_parent.followed = True
            if old_parent is None or old_parent is parent:
                break
            node, new_parent, new_rise = old_parent, node, -old_rise
        if parent.chain is child:
            parent.chain, parent.chain_y = None, 0

    def _attach(self, i: int, j: int, marks: int, mark_index: int, base_anchors: int, row: int, columns: int) -> int:
        """Put mark ``i`` on glyph ``j``: anchor ``row`` of the anchors at ``base_anchors``, in the mark's class."""
        r = self._r
        assert r is not None
        if mark_index >= r.u16(marks) or row >= r.u16(base_anchors) and columns:
            return -1
        record = marks + 2 + 4 * mark_index
        mark_class = r.u16(record)
        if mark_class >= columns:
            return -1
        offset = r.u16(base_anchors + 2 + 2 * (row * columns + mark_class))
        if offset == 0:
            return -1
        mark_x, mark_y = self._anchor(marks + r.u16(record + 2))
        base_x, base_y = self._anchor(base_anchors + offset)
        g = self._run[i]
        g.x, g.y, g.on = base_x - mark_x, base_y - mark_y, self._run[j]
        return i + 1

    def _letter_before(self, i: int) -> int:
        """The glyph before ``i`` that is not a mark."""
        i -= 1
        while i >= 0 and self._run[i].kind == _MARK_GLYPH:
            self._step()
            i -= 1
        return i

    def _mark_to_base(self, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        j = self._letter_before(i)
        # Of the glyphs that replaced one glyph, marks go on the first, unless a mark is among them.
        while j > 0 and run[j].part > 0 and run[j - 1].sequence == run[j].sequence \
                and run[j - 1].part == run[j].part - 1 and run[j - 1].kind != _MARK_GLYPH:
            self._step()
            if self._coverage(at + r.u16(at + 4)).index(run[j].glyph) >= 0:
                break  # but the font may place them on another
            j -= 1
        if j < 0:
            return -1
        base = self._coverage(at + r.u16(at + 4)).index(run[j].glyph)
        if base < 0:
            return -1
        return self._attach(i, j, at + r.u16(at + 8), index, at + r.u16(at + 10), base, r.u16(at + 6))

    def _mark_to_ligature(self, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        j = self._letter_before(i)
        if j < 0:
            return -1
        found = self._coverage(at + r.u16(at + 4)).index(run[j].glyph)
        ligatures = at + r.u16(at + 10)
        if found < 0 or found >= r.u16(ligatures):
            return -1
        ligature = ligatures + r.u16(ligatures + 2 + 2 * found)
        count = r.u16(ligature)
        if not count:
            return -1
        component = count
        if run[i].ligature and run[i].ligature == run[j].ligature and run[i].component:
            component = min(count, run[i].component)
        return self._attach(i, j, at + r.u16(at + 8), index, ligature, component - 1, r.u16(at + 6))

    def _mark_to_mark(self, lookup: _Lookup, at: int, index: int, i: int) -> int:
        r, run = self._r, self._run
        assert r is not None
        j = i - 1
        marks_only = _Lookup(lookup.flag & ~0xE, lookup.mark_set, lookup.kind, [])
        while j >= 0 and self._skips(marks_only, j):
            self._step()
            j -= 1
        if j < 0 or run[j].kind != _MARK_GLYPH:
            return -1
        a, b = run[i], run[j]
        if a.ligature == b.ligature:
            together = a.ligature == 0 or a.component == b.component
        else:  # one may be a ligature of marks itself
            together = a.ligature > 0 and a.component == 0 or b.ligature > 0 and b.component == 0
        if not together:
            return -1
        found = self._coverage(at + r.u16(at + 4)).index(b.glyph)
        if found < 0:
            return -1
        return self._attach(i, j, at + r.u16(at + 8), index, at + r.u16(at + 10), found, r.u16(at + 6))


_KNOWN = {tag for stage in _CURSIVE_STAGES for tag in stage} | set(_POSITIONING)


def _bits(value: int) -> int:
    return bin(value & 0xFF).count("1")


def has_parts(font: "TrueTypeFont", c: int) -> bool:
    """Whether the font has the letter and marks, or the vowel signs, that make up ``c``."""
    signs = (c + 0x1A, c - 1) if c in (0x0E33, 0x0EB3) else u.split(c)
    return bool(_parts(font, c)) or signs is not None and all(font.glyph(s) or has_parts(font, s) for s in signs)


class TextLine:
    """One line of text in a font, ready to draw.

    ``codes`` are its character codes, from left to right, and ``width`` its
    width, in thousandths of the font size. ``glyphs`` has each glyph with the
    text it stands for, if the text is complex; it is empty for simple text.
    """

    __slots__ = ("codes", "width", "glyphs", "_parts")

    def __init__(self, codes: bytes, width: int, parts: "list[tuple[int, str, list[bytes | int]]]",
                 glyphs: list[tuple[int, str]]) -> None:
        self.codes = codes
        self.width = width
        # What is shown together: its rise, what it says if its glyphs do not tell, and its codes with
        # the adjustments between them.
        self._parts = parts
        self.glyphs = glyphs

    @classmethod
    def simple(cls, font: "StandardFont | TrueTypeFont", codes: bytes) -> "TextLine":
        return cls(codes, font.code_width(codes), [(0, "", font.kerned(codes))] if codes else [], [])

    def show(self, c: "ContentBuilder", size: float) -> None:
        """Show the line at the text position; nothing for an empty line."""
        rise = 0
        said = ""
        for y, text, parts in self._parts:
            if text != said:
                if said:
                    c.end_marked_content()
                if text:
                    c.begin_actual_text(text[1:])
                said = text
            if y != rise:
                c.set_text_rise(y * size / 1000)
                rise = y
            c.show_kerned(parts)
        if said:
            c.end_marked_content()
        if rise:
            c.set_text_rise(0)


def has(font: "StandardFont | TrueTypeFont", c: int) -> bool:
    """Whether a paragraph in ``font`` can have character ``c``."""
    from .truetype import TrueTypeFont

    return font._has(c) if isinstance(font, TrueTypeFont) else u.is_ignorable(c) or font.can_encode(chr(c))


class Paragraph:
    """Complex text without line breaks: its characters, their order and their forms.
    ``base`` is its level: 0 from left to right, 1 from right to left, -1 as its first letter."""

    def __init__(self, font: "StandardFont | TrueTypeFont", text: str, strict: bool = True, base: int = -1) -> None:
        self.chars = [ord(c) for c in text]
        if strict:
            for c in self.chars:
                if not has(font, c):
                    raise ValueError(f"{font.name} has no glyph for {chr(c)!r} (U+{c:04X})")
        self._font = font
        self.levels, self._base = u.levels(self.chars, base)
        self._forms = _joining_forms(self.chars)
        self._scripts = _scripts(self.chars)
        self._split = 0
        self._syllables_at: set[int] | None = None  # where syllables start, once needed

    def _syllable_starts(self) -> set[int]:
        out = set()
        start = 0
        for i in range(1, len(self.chars) + 1):
            if i == len(self.chars) or self._scripts[i] != self._scripts[start]:
                found = syllables(self.chars[start:i], self._scripts[start])
                out.update(start + a for a, _, _ in found)
                if not found and is_syllabic(self._scripts[start]):  # Thai and Lao
                    out.update(range(start, i))
                start = i
        return out

    def _syllables(self, start: int, end: int, script: str, gsub: "Substitutions", said_by: list[str]) -> list[_Glyph]:
        """The glyphs of a run in a script written in syllables, in the order they are drawn."""
        from .truetype import FontFormatError, TrueTypeFont

        font = self._font
        assert isinstance(font, TrueTypeFont)
        chars = self.chars[start:end]
        said_by += map(chr, chars)
        made = characters(chars, script, font)

        def glyphs() -> list[_Glyph]:
            out = []
            told = 0  # characters whose text a glyph has
            for c, a, b in made:
                g = _Glyph(font.glyph(c), "".join(said_by[a:b]) if a >= told else "", _BASE_GLYPH, b"", False, a, b)
                told = max(told, b)
                gsub._classify(g, c)
                g.hidden = u.is_ignorable(c)
                out.append(g)
            return out

        def circle(at: int) -> _Glyph | None:
            if not font.glyph(0x25CC):
                return None
            g = _Glyph(font.glyph(0x25CC), "", _BASE_GLYPH, b"", False, at, at)
            gsub._classify(g, 0x25CC)
            return g

        run = glyphs()
        if gsub.damaged:
            return [g for g in run if not g.hidden]
        try:
            gsub.use(script)
            if script in ("thai", "lao "):
                gsub.begin(run)
                gsub.stage([(t, 0) for t in (b"locl", b"ccmp")], False)
                gsub.stage([(t, 0) for t in (b"rlig", b"calt", b"rclt", b"liga", b"clig")
                            if font.ligatures or t not in (b"liga", b"clig")], False)
                return gsub.end()
            run = shape(run, [c for c, _, _ in made], script, gsub, font.ligatures, circle)
        except FontFormatError:
            gsub.damaged = True
            return [g for g in glyphs() if not g.hidden]
        # A syllable whose glyphs are not in the order of its characters stands for them as a whole.
        first = 0
        for i in range(1, len(run) + 1):
            if i == len(run) or run[i].syllable != run[first].syllable:
                group = run[first:i]
                if any(a.start > b.start for a, b in zip(group, group[1:])):
                    low, high = min(g.start for g in group), max(g.end for g in group)
                    for g in group:
                        g.start, g.end = low, high
                first = i
        return run

    def in_font(self, font: "StandardFont | TrueTypeFont") -> "Paragraph":
        """The same text in another font."""
        other = copy.copy(self)
        other._font = font
        return other

    def can_break(self, i: int) -> bool:
        """Whether a word may be cut before character ``i``: not between a letter and its marks,
        or inside a syllable of a script written in them."""
        c = self.chars[i]
        if self._syllables_at is None:
            self._syllables_at = self._syllable_starts()
        return not u.combining_class(c) and not u.is_ignorable(c) and u.bidi_class(c) != u.NSM \
            and (i in self._syllables_at or not u.syllabic(c) or not is_syllabic(self._scripts[i])) \
            and not (self._scripts[i] in ("thai", "lao ") and i > 0 and joined(self.chars[i - 1], c))

    def longest(self, start: int, cuts: list[int], low: int, limit: float) -> tuple[int, TextLine]:
        """The last of ``cuts``, from ``low`` on, that a line from ``start`` can reach within
        ``limit``, and that line; ``low`` itself, if none does."""
        line, reach = self.line(start, cuts[low]), 1
        while low + reach < len(cuts):  # look twice as far each time, then between
            longer = self.line(start, cuts[low + reach])
            if longer.width > limit:
                break
            low, line, reach = low + reach, longer, 2 * reach
        high = min(low + reach, len(cuts)) - 1
        while low < high:
            middle = (low + high + 1) // 2
            longer = self.line(start, cuts[middle])
            if longer.width <= limit:
                low, line = middle, longer
            else:
                high = middle - 1
        return low, line

    def line(self, start: int, end: int) -> TextLine:
        """The characters from ``start`` to ``end`` as a line."""
        return self._runs(start, self.line_levels(start, end))

    def run(self, start: int, end: int, level: int) -> TextLine:
        """The characters from ``start`` to ``end``, which have one level, as part of a line."""
        return self._runs(start, [level] * (end - start))

    def line_levels(self, start: int, end: int) -> list[int]:
        """The levels of the characters from ``start`` to ``end`` as a line."""
        return u.line_levels(self.chars[start:end], self.levels[start:end], self._base)

    def _runs(self, start: int, levels: list[int]) -> TextLine:
        runs: list[tuple[int, int, int]] = []
        first = 0
        for i in range(1, len(levels) + 1):
            if i == len(levels) or levels[i] != levels[first] or self._scripts[start + i] != self._scripts[start + first]:
                runs.append((start + first, start + i, levels[first]))
                first = i
        from .truetype import TrueTypeFont

        placed: list[tuple[int, int, int, str]] = []  # glyph, x, y, and what the glyphs it is one of say
        glyphs: list[tuple[int, str]] = []
        pen = 0
        if not isinstance(self._font, TrueTypeFont):
            return TextLine.simple(self._font, self._font.encode("".join(
                chr(u.mirror(c) if level & 1 else c) for a, b, level in u.reorder(runs)
                for c in (reversed(self.chars[a:b]) if level & 1 else self.chars[a:b]) if not u.is_ignorable(c))))
        with _SHAPING:
            for a, b, level in u.reorder(runs):
                pen = self._shape(a, b, level & 1 == 1, pen, placed, glyphs)
        return self._line(placed, glyphs, pen)

    def _shape(self, start: int, end: int, rtl: bool, pen: int, placed: list[tuple[int, int, int, str]],
               glyphs: list[tuple[int, str]]) -> int:
        """Shape a run of one direction and script; the pen's position after it."""
        font = self._font
        from .truetype import FontFormatError, TrueTypeFont
        assert isinstance(font, TrueTypeFont)
        gdef, gsub, gpos = font._tables_for_shaping()
        run: list[_Glyph] = []
        said_by: list[str] = []  # the text of each character
        split = False
        cursive = False
        script = self._scripts[start]
        syllabic = is_syllabic(script)
        if syllabic:
            run = self._syllables(start, end, script, gsub, said_by)
        for c, text, form in () if syllabic else _ordered(self.chars[start:end], self._forms[start:end], font):
            if u.is_ignorable(c):
                split = split or c == _ZWNJ
                continue
            glyph = 0
            if rtl and u.mirror(c) != c:
                glyph = font.glyph(u.mirror(c))
                if glyph:
                    text = chr(u.mirror(c))
            glyph = glyph or font.glyph(c)
            if gdef.classes is not None:
                kind = gdef.classes.of(glyph)
            else:
                kind = _MARK_GLYPH if u.combining_class(c) else _BASE_GLYPH
            start_of = len(said_by) if text else max(len(said_by) - 1, 0)
            if text:
                said_by.append(text)
            run.append(_Glyph(glyph, text, kind, form, split, start_of, start_of + 1))
            split = False
            cursive = cursive or bool(form)
        original = [(g.glyph, g.text, g.kind, g.start) for g in run]
        try:
            if not gsub.damaged and not syllabic:
                run = gsub.apply(run, script, cursive, font.ligatures)
        except FontFormatError:  # the glyphs as they were
            gsub.damaged = True
            run = [_Glyph(glyph, text, kind, b"", False, at, at + 1) for glyph, text, kind, at in original]
        for g in run:
            g.advance = font._advances[g.glyph]
        try:
            if not gpos.damaged:
                gpos.apply(run, script, rtl, font.kerning)
        except FontFormatError:
            gpos.damaged = True
            for g in run:
                g.x = g.y = g.chain_y = 0
                g.advance = font._advances[g.glyph]
                g.on = g.chain = None
        if font.kerning and not rtl:
            self._kern(run)
        # Marks take no room. One that no anchor places stays where its glyph draws it, over what is before.
        for g in run:
            if g.kind == _MARK_GLYPH and (not syllabic or script in ("sinh", "mymr", "thai", "lao ")):
                if g.on is None and not rtl:
                    g.x -= g.advance
                g.advance = 0
        origins: dict[int, int] = {}
        visual = run[::-1] if rtl else run
        for g in visual:
            origins[id(g)] = pen
            pen += font._width(g.glyph) + font._scale(g.advance - font._advances[g.glyph])
        heights: dict[int, int] = {}
        places: dict[int, tuple[int, int]] = {}
        for g in run:  # what a mark is on comes before it
            y = font._scale(g.y) + _height(g, heights, font._scale)
            if g.on is None:
                places[id(g)] = origins[id(g)] + font._scale(g.x), y
            else:
                x0, y0 = places[id(g.on)]
                places[id(g)] = x0 + font._scale(g.x), y0 + y
        # Characters drawn as glyphs that do not each stand for some of them, in order, are marked with their text:
        # a letter in parts, which may be parts of other letters too, or a ligature with a mark inside.
        # Its base is drawn first, so that readers find it on the line and not where its dots are.
        said: dict[int, str] = {}
        order: list[_Glyph] = []
        start = reach = 0
        for i in range(len(run) + 1):
            if i == len(run) or run[i].start >= reach:
                if i - start > 1:  # the number tells it from the same letter next to it
                    self._split = 1 - self._split
                    text = "".join(said_by[run[start].start:reach])
                    for g in run[start:i]:
                        said[id(g)] = str(self._split) + text
                    order += reversed(run[start:i]) if rtl else run[start:i]
                else:
                    order += run[start:i]
                    if syllabic and i > start and run[start].text:
                        g = run[start]
                        g.text = "".join(t for t in said_by[g.start:g.end] if not u.is_ignorable(ord(t)))
                        if g.text and font._drawn_for(g.glyph, ord(g.text[0])) != g.text:
                            self._split = 1 - self._split  # it may stand for something else in another place
                            said[id(g)] = str(self._split) + g.text
                start = i
            if i < len(run):
                reach = max(reach, run[i].end)
        for g in reversed(order) if rtl else order:
            placed.append((g.glyph, *places[id(g)], said.get(id(g), "")))
            glyphs.append((g.glyph, PART + g.text if g.text and id(g) in said else g.text))
        return pen

    def _kern(self, run: list[_Glyph]) -> None:
        """Kern a run from the font's legacy kern table, if that is what the font has."""
        _, kerns = self._font._layout()
        if kerns.lookups or kerns.empty:
            return
        previous: _Glyph | None = None
        for g in run:
            if g.kind != _MARK_GLYPH:
                if previous is not None:
                    previous.advance += kerns.pair(previous.glyph, g.glyph)
                previous = g

    def _line(self, placed: list[tuple[int, int, int, str]], glyphs: list[tuple[int, str]], width: int) -> TextLine:
        parts: list[tuple[int, str, list[bytes | int]]] = []
        codes = bytearray()
        run = bytearray()
        items: list[bytes | int] = []
        pen = rise = 0
        said = ""
        for glyph, x, y, text in placed:
            if y != rise or x != pen or text != said:
                if run:
                    items.append(bytes(run))
                    run = bytearray()
                if y != rise or text != said:
                    if items:
                        parts.append((rise, said, items))
                        items = []
                    rise, said = y, text
                if x != pen:
                    items.append(pen - x)
            code = struct.pack(">H", glyph)
            run += code
            codes += code
            pen = x + self._font._width(glyph)
        if run:
            items.append(bytes(run))
            parts.append((rise, said, items))
        return TextLine(bytes(codes), width, parts, glyphs)


def _height(g: _Glyph, heights: dict[int, int], scale: Callable[[int], int]) -> int:
    """How far cursive connections raise a glyph."""
    path = []
    node: _Glyph | None = g
    while node is not None and id(node) not in heights:
        path.append(node)
        node = node.chain
    total = heights[id(node)] if node is not None else 0
    for node in reversed(path):
        total += scale(node.chain_y)
        heights[id(node)] = total
    return total


def _joining_forms(chars: list[int]) -> list[bytes]:
    """The feature for each letter's form: how it joins the letters around it."""
    types = [u.joining_type(c) for c in chars]
    joined = [0] * len(chars)  # 1 to the letter before, 2 to the letter after
    previous = -1
    for i, t in enumerate(types):
        if t == u.TRANSPARENT:
            continue
        if previous >= 0 and types[previous] in (u.LEFT, u.DUAL, u.CAUSING) and t in (u.RIGHT, u.DUAL, u.CAUSING):
            joined[previous] |= 2
            joined[i] |= 1
        previous = i
    return [_FORMS[j] if u.RIGHT <= t <= u.CAUSING else b"" for t, j in zip(types, _form_index(joined))]


def _form_index(joined: list[int]) -> list[int]:
    return [(0, 1, 3, 2)[j] for j in joined]


def _scripts(chars: list[int]) -> list[str]:
    """The script of each character; common ones take that of the one before, or else the one after."""
    out: list[str] = []
    current = ""
    for c in chars:
        tag = u.script_tag(c)
        if tag not in ("zyyy", "zinh"):
            if not current:
                out = [tag] * len(out)
            current = tag
        out.append(current)
    return out if current else ["DFLT"] * len(chars)


def _parts(font: "TrueTypeFont", c: int) -> list[int]:
    """A letter and the marks the font has in place of ``c``; empty if it has not."""
    marks: list[int] = []
    while not font.glyph(c):
        parts = u.decompose(c)
        if parts is None or not font.glyph(parts[1]):
            return []
        c = parts[0]
        marks.insert(0, parts[1])
    return [c, *marks]


def _in_order(marks: list[int]) -> list[int]:
    """Marks on one letter in the order they are drawn, from the letter outward:
    canonical order, but Arabic as UTR #53 has it, and Hebrew with the points
    that change the letter first."""
    def key(m: int) -> int:
        c = u.combining_class(m)
        if 10 <= c <= 25:
            return _HEBREW_ORDER.get(c, c)
        return 27 if c == 33 else c + 1 if 27 <= c <= 32 else c  # the shadda is under the vowel

    marks = sorted(marks, key=key)
    if not any(m in _NEAREST for m in marks):
        return marks
    # A hamza or small letter goes nearest, unless another mark of its class comes before it.
    near = []
    blocked = set()
    for m in marks:
        if m in _NEAREST and u.combining_class(m) not in blocked:
            near.append(m)
        else:
            blocked.add(u.combining_class(m))
    return near + _without(marks, near)


def _without(marks: list[int], taken: list[int]) -> list[int]:
    rest = list(marks)
    for m in taken:
        rest.remove(m)
    return rest


def _ordered(chars: list[int], forms: list[bytes], font: "TrueTypeFont") -> list[tuple[int, str, bytes]]:
    """Characters with the text they stand for and their forms: the marks of
    each letter in order, and a letter and mark as the one character the font
    has for them, or the reverse."""
    out: list[tuple[int, str, bytes]] = []
    i = 0
    while i < len(chars):
        end = i + 1
        while end < len(chars) and u.combining_class(chars[end]):
            end += 1
        c, form = chars[i], forms[i]
        marks = chars[i + 1:end]
        text = chr(c)
        if u.combining_class(c):  # marks without a letter
            marks = chars[i:end]
            text = ""
        elif not font.glyph(c):
            parts = _parts(font, c)
            if parts:  # the marks it is made of stand for nothing themselves
                out.append((parts[0], text, form))
                out += [(m, "", b"") for m in parts[1:]]
                text = ""
        marks = _in_order(marks)
        if text:
            last = 0
            rest = []
            for m in marks:
                whole = u.compose(c, m) if last != u.combining_class(m) else 0
                if whole and font.glyph(whole):
                    c = whole
                    text += chr(m)
                else:
                    last = u.combining_class(m)
                    rest.append(m)
            out.append((c, text, form))
            marks = rest
        out += [(m, chr(m), b"") for m in marks]
        i = end
    return out
